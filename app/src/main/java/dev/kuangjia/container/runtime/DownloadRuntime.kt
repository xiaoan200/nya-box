package dev.kuangjia.container.runtime

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import dev.kuangjia.container.hook.HookEngine
import io.github.libxposed.api.XposedInterface.*
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Session-scoped Binder adapters; no service singleton replacement or second hook engine. */
internal object DownloadRuntime {
    @Volatile private var session: Session? = null
    fun current(): Session? = session?.takeIf { it.active && GuestProcesses.currentIdentityOrNull() === it.identity }
    fun requireSession(): Session = checkNotNull(current()) { "Download/service session is not active; restart guest" }

    @Synchronized fun install(host: Context, guest: Context, apkSha256: String, apkCookies: List<Int>) {
        val identity = checkNotNull(GuestProcesses.currentIdentityOrNull()) { "Download adapter requires guest identity" }
        session?.let { check(it.active && it.identity === identity && it.apkSha256 == apkSha256) { "Download session cannot change" }; return }
        val next = Session(identity, host, guest, apkSha256 = apkSha256, apkCookies = apkCookies)
        next.install { method, hook -> HookEngine.builder(method, next).setExceptionMode(ExceptionMode.PASSTHROUGH).intercept(hook) }
        session = next
    }

    @Synchronized fun clear() {
        val previous = session ?: return
        try { previous.close() } finally { session = null }
    }

    class Session(val identity: GuestProcesses.Identity, host: Context, private val guest: Context,
                  private val currentIdentity: () -> GuestProcesses.Identity? = GuestProcesses::currentIdentityOrNull,
                  val diagnostic: Diagnostics = Diagnostics(), val apkSha256: String, apkCookies: List<Int> = emptyList()) {
        val serviceDispatchId = UUID.randomUUID().toString()
        val ordinarySlots = ServiceProxySlots(ServiceProxySlots.file(host))
        val services = GuestServices.Registry(identity)
        val serviceIntents = try {
            Result.success(if (apkCookies.isEmpty()) ServiceIntentCatalog.EMPTY
                else ServiceIntentCatalog.read(guest.resources, apkCookies, identity.packageName))
        } catch (failure: Exception) {
            // The parsing failure belongs only to guest-scoped implicit requests.
            diagnostic.failure("SERVICE_MANIFEST", failure)
            Result.failure(IllegalStateException("Cannot resolve Services from the imported APK manifest", failure))
        }
        val notifications = GuestNotifications(host, guest, identity, NotificationNamespace(NotificationNamespace.file(host)), diagnostic)
        fun resolveServiceType(intent: Intent): String? = intent.resolveTypeIfNeeded(guest.contentResolver)
        @Volatile var active = false; private set
        private var attempted = false
        private val handles = mutableListOf<HookHandle>()

        fun install(register: (Method, Hooker) -> HookHandle) {
            check(!attempted) { "Download binding must not be installed twice" }
            attempted = true
            try {
                val am = Class.forName("android.app.IActivityManager\$Stub\$Proxy")
                val nm = Class.forName("android.app.INotificationManager\$Stub\$Proxy")
                val pending = setOf("getIntentSender") + if (Build.VERSION.SDK_INT >= 30) setOf("getIntentSenderWithFeature") else emptySet()
                val service = setOf("setServiceForeground", "stopServiceToken") + if (Build.VERSION.SDK_INT >= 29) setOf("getForegroundServiceType") else emptySet()
                val notification = setOf("enqueueNotificationWithTag", "cancelNotificationWithTag", "cancelAllNotifications",
                    "createNotificationChannels", "getNotificationChannel", "getNotificationChannels", "deleteNotificationChannel")
                val methods = (pending + service).map { name -> am.declaredMethods.single { it.name == name } } +
                    notification.map { name -> nm.declaredMethods.single { it.name == name } }
                for (method in methods) {
                    val signature = if (method.name in pending) PendingIntentIntents.signature(method) else null
                    if (method.name in service) GuestServices.validate(method)
                    if (method.name in notification) GuestNotifications.validate(method)
                    handles += register(method, Hooker { chain ->
                        if (!active || currentIdentity() !== identity) return@Hooker chain.proceed()
                        try {
                            when {
                                signature != null -> {
                                    val mapped = PendingIntentIntents.map(chain.args, signature, identity,
                                        GuestRuntime::routeActivity, GuestRuntime::canRouteBroadcastPendingIntent,
                                        GuestRuntime.entryName())
                                    if (mapped == null) {
                                        PendingIntentIntents.broadcastFallbackReason(chain.args, signature, identity,
                                            GuestRuntime::canRouteBroadcastPendingIntent)?.let { reason ->
                                            diagnostic.count("PENDING_BROADCAST_UNMAPPED_$reason")
                                        }
                                        chain.proceed()
                                    } else {
                                        val result = chain.proceed(mapped)
                                        val kind = if (chain.args.firstOrNull() == 1) "BROADCAST" else "ACTIVITY"
                                        diagnostic.count("PENDING_${kind}_${if (result == null) "ABSENT" else "RETURNED"}")
                                        result
                                    }
                                }
                                method.name in service -> GuestServices.intercept(this, method, chain)
                                else -> notifications.intercept(method, chain)
                            }
                        } catch (failure: Throwable) {
                            diagnostic.failure("BINDER_${method.name}", failure)
                            throw failure
                        }
                    })
                }
                active = true
                diagnostic.event("DOWNLOAD_ADAPTER_READY package=${identity.packageName} host=${identity.physical.hostPackageName} pid=${identity.physical.pid} foregroundDataSyncOnly=true standardNotificationsOnly=true")
            } catch (failure: Throwable) {
                try { close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }

        fun close() {
            var failure: Throwable? = null
            try { GuestServices.destroyAll(this) } catch (error: Throwable) { failure = error }
            active = false
            services.close()
            val installed = handles.toList(); handles.clear()
            installed.asReversed().forEach { handle ->
                try { handle.unhook() } catch (error: Throwable) {
                    if (failure == null) failure = error else failure!!.addSuppressed(error)
                }
            }
            diagnostic.flush()
            failure?.let { throw it }
        }
    }

    class Diagnostics(private val output: (String) -> Unit = RuntimeLog::line) {
        private class Counter { val count = AtomicInteger(); @Volatile var reportedAt = 0L }
        private val counters = ConcurrentHashMap<String, Counter>()
        fun event(message: String) { runCatching { output(message) } }
        fun count(stage: String) {
            runCatching {
                val counter = counters.getOrPut(stage) { Counter() }
                val count = counter.count.incrementAndGet()
                val now = SystemClock.elapsedRealtime()
                if (count == 1 || now - counter.reportedAt >= 30000) {
                    counter.reportedAt = now
                    output("DOWNLOAD_SUMMARY stage=$stage count=$count")
                }
            }
        }
        fun failure(stage: String, failure: Throwable) {
            runCatching {
                // Exception messages can contain Notification.toString() or request data.
                // Keep types and the complete causal stack, never notification text/extras.
                val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
                val text = StringBuilder("DOWNLOAD_FAILURE stage=$stage")
                var cause: Throwable? = failure
                while (cause != null && seen.add(cause)) {
                    text.append('\n').append(cause.javaClass.name)
                    cause.stackTrace.forEach { text.append("\n at ").append(it) }
                    cause = cause.cause
                }
                output(text.toString())
            }
        }
        fun flush() { runCatching { counters.forEach { (stage, value) -> output("DOWNLOAD_SUMMARY final stage=$stage count=${value.count.get()}") }; counters.clear() } }
    }

    fun invoke(method: Method, receiver: Any?, vararg arguments: Any?): Any? {
        method.isAccessible = true
        try { return method.invoke(receiver, *arguments) }
        catch (failure: InvocationTargetException) { throw failure.targetException }
    }

    /** Called in the control process only after the old guest PID is confirmed gone. */
    fun cancelStoppedSession(context: Context) {
        val pkg = LaunchSessions.latestPackage(context) ?: return
        val file = NotificationNamespace.file(context)
        if (!file.exists() && !java.io.File(file.path + ".bak").exists()) return
        val notices = NotificationNamespace(file).noticesFor(pkg)
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        notices.forEach { manager.cancel(it.systemId) }
        runCatching { RuntimeLog.line("DOWNLOAD_SESSION_STOP package=$pkg notificationIds=${notices.size} guestPidGone=true") }
    }
}
