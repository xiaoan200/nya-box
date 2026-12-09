package dev.kuangjia.container.runtime

import android.annotation.SuppressLint
import android.os.Build
import android.os.Bundle
import android.os.Parcel
import android.os.Parcelable
import dev.kuangjia.container.hook.HookEngine
import dev.kuangjia.container.hook.NativeBridge
import io.github.libxposed.api.XposedInterface.*
import java.util.concurrent.atomic.AtomicBoolean

/** Keep settings reads at the real Binder UID without changing the guest's logical Context. */
internal object GuestSettingsIdentity {
    private const val PROXY = "android.content.ContentProviderProxy"
    private val reads = setOf("GET_global", "GET_secure", "GET_system")
    private var binding: Binding? = null

    // Existing JNI exemptions permit this precise Binder adapter. Missing/OEM signatures still fail prepare.
    @SuppressLint("BlockedPrivateApi")
    @Synchronized fun install() {
        if (Build.VERSION.SDK_INT < 31) return
        check(NativeBridge.ensureHiddenApiExemptions()) { "Settings identity requires Hidden API access" }
        val identity = checkNotNull(GuestProcesses.currentIdentityOrNull()) { "Settings identity requires an active guest" }
        check(identity.physical.uid == android.os.Process.myUid() && identity.physical.pid == android.os.Process.myPid()) {
            "Settings identity does not belong to this process"
        }
        binding?.let { check(it.isBoundTo(identity)) { "Settings identity session cannot change" }; return }
        val next = Binding(identity, GuestProcesses::currentIdentityOrNull, sourceMethods = SourceMethods.read())
        next.install { hook ->
            val method = Class.forName(PROXY).getDeclaredMethod("call", Class.forName("android.content.AttributionSource"),
                String::class.java, String::class.java, String::class.java, Bundle::class.java).apply { isAccessible=true }
            check(method.returnType == Bundle::class.java) { "Unsupported settings provider call: $method" }
            HookEngine.builder(method, this).setExceptionMode(ExceptionMode.PASSTHROUGH).intercept(hook)
        }
        binding = next
    }

    @Synchronized fun clear() {
        val previous = binding
        binding = null
        previous?.close()
    }

    /** Copy the platform's complete wire state without invoking its Binder-only unparcel path. */
    internal class SourceMethods private constructor(private val type: Class<*>,
            private val state: java.lang.reflect.Method, private val stateType: Class<*>,
            private val packageName: java.lang.reflect.Field, private val uid: java.lang.reflect.Field,
            private val pid: java.lang.reflect.Field, private val creator: Parcelable.Creator<*>,
            private val constructor: java.lang.reflect.Constructor<*>, private val sdk: Int) {
        fun mapped(source: Any?, authority: Any?, method: Any?, identity: GuestProcesses.Identity,
                   extras: Bundle?): Any? {
            if (source == null || !type.isInstance(source) || authority != "settings" || method !in reads) return null
            if (extras?.containsKey("_user") == true && extras.get("_user") != identity.physical.uid / 100000) return null
            val original = state.invoke(source)
            check(stateType.isInstance(original)) { "Unsupported attribution source state" }
            if (packageName.get(original) != identity.packageName || uid.getInt(original) != identity.physical.uid ||
                !acceptsPid(pid.getInt(original), identity.physical.pid, sdk)) return null
            // API31-33 expose pid only in AttributionSourceState. Their withPackageName rebuilds
            // from a subset of fields, dropping a nondefault token and an explicit pid. Copy the
            // actual version's Parcelable instead, retaining all fields (including future ones).
            val parcel = Parcel.obtain()
            val copy = try {
                (original as Parcelable).writeToParcel(parcel, 0)
                parcel.setDataPosition(0)
                creator.createFromParcel(parcel).also {
                    check(stateType.isInstance(it) && it !== original) { "Invalid attribution state copy" }
                }
            } finally { parcel.recycle() }
            packageName.set(copy, identity.physical.hostPackageName)
            return constructor.newInstance(copy)
        }
        companion object {
            // Reflection is validated once after the same Hidden API bootstrap as the Binder proxy.
            @SuppressLint("BlockedPrivateApi")
            fun read(): SourceMethods {
                check(NativeBridge.ensureHiddenApiExemptions()) { "Settings source copy requires Hidden API access" }
                return resolve(Class.forName("android.content.AttributionSource"), Build.VERSION.SDK_INT)
            }
            // Parameterized only for signature fixtures; production always resolves the platform class.
            internal fun resolve(type: Class<*>, sdk: Int): SourceMethods {
                check(sdk >= 31) { "AttributionSource requires API31" }
                val state = type.getDeclaredMethod("asState").apply { isAccessible = true }
                val stateType = state.returnType
                check(Parcelable::class.java.isAssignableFrom(stateType)) { "Attribution state is not Parcelable" }
                fun field(name: String, expected: Class<*>) = stateType.getField(name).apply {
                    check(this.type == expected) { "Unsupported attribution state field: $name" }
                    isAccessible = true
                }
                val creator = stateType.getField("CREATOR").get(null) as? Parcelable.Creator<*>
                    ?: error("Missing attribution state creator")
                return SourceMethods(type, state, stateType, field("packageName", String::class.java),
                    field("uid", Int::class.javaPrimitiveType!!), field("pid", Int::class.javaPrimitiveType!!),
                    creator, type.getDeclaredConstructor(stateType).apply { isAccessible = true }, sdk)
            }
        }
    }
    // Before API34, normal platform-created sources carry the unspecified PID (-1). The caller's
    // live session, real process UID/PID, logical package, authority and user remain independently checked.
    internal fun acceptsPid(sourcePid: Int, processPid: Int, sdk: Int): Boolean =
        sourcePid == processPid || (sdk in 31..33 && sourcePid == -1)
    internal fun mapped(source: Any?, authority: Any?, method: Any?, identity: GuestProcesses.Identity,
                        extras: Bundle? = null): Any? = SourceMethods.read().mapped(source,authority,method,identity,extras)


    internal class Binding(private val identity: GuestProcesses.Identity,
                           private val currentIdentity: () -> GuestProcesses.Identity?,
                           private val sourceMethods: SourceMethods = SourceMethods.read(),
                           private val diagnostic: (String) -> Unit = RuntimeLog::line) {
        @Volatile private var active = false
        private var attempted = false
        private var handle: HookHandle? = null
        private val observed = AtomicBoolean()

        fun isBoundTo(value: GuestProcesses.Identity) = active && identity === value
        fun install(register: (Hooker) -> HookHandle) {
            check(!attempted) { "Settings identity must not be installed twice" }
            attempted = true
            try {
                handle = register(Hooker { chain ->
                    if (!active || currentIdentity() !== identity) return@Hooker chain.proceed()
                    val source = try {
                        sourceMethods.mapped(chain.args.getOrNull(0), chain.args.getOrNull(1),
                            chain.args.getOrNull(2), identity, chain.args.getOrNull(4) as? Bundle)
                    } catch (failure: Exception) {
                        runCatching { diagnostic("SETTINGS_IDENTITY_UNAVAILABLE type=${failure.javaClass.name}") }
                        return@Hooker chain.proceed()
                    } ?: return@Hooker chain.proceed()
                    val args = chain.args.toTypedArray().also { it[0] = source }
                    if (observed.compareAndSet(false, true)) runCatching {
                        diagnostic("SETTINGS_IDENTITY_MAPPED package=${identity.packageName} host=${identity.physical.hostPackageName} " +
                            "pid=${identity.physical.pid} uid=${identity.physical.uid} readOnly=true")
                    }
                    chain.proceed(args)
                })
                active = true
                runCatching { diagnostic("SETTINGS_IDENTITY_READY proxy=$PROXY authority=settings scope=read-only") }
            } catch (failure: Throwable) {
                try { close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }
        fun close() {
            active = false
            val previous = handle
            handle = null
            previous?.unhook()
        }
    }
}
