package dev.kuangjia.container.runtime

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Parcel
import dev.kuangjia.container.hook.NativeBridge
import io.github.libxposed.api.XposedInterface.Chain
import java.lang.reflect.Method

/** One namespace for foreground, ordinary updates, cancellation and channels. */
internal class GuestNotifications(
    private val host: Context,
    private val guest: Context,
    private val identity: GuestProcesses.Identity,
    internal val namespace: NotificationNamespace,
    private val diagnostic: DownloadRuntime.Diagnostics
) {
    private val packageName get() = identity.packageName
    private val hostPackage get() = identity.physical.hostPackageName
    private val user get() = identity.physical.uid / 100000

    fun foreground(id: Int, notification: Notification): Pair<Int, Notification> {
        require(id != 0) { "Foreground notification ID must not be zero" }
        return namespace.notice(packageName, null, id).systemId to copy(notification)
    }

    fun intercept(method: Method, chain: Chain): Any? {
        val args = chain.args
        fun ours(index: Int) = args[index] == packageName
        fun copyPackages(vararg indices: Int): Array<Any?> = args.toTypedArray().also { copy ->
            indices.forEach { if (copy[it] == packageName) copy[it] = hostPackage }
        }
        when (method.name) {
            "enqueueNotificationWithTag" -> {
                if (!ours(0) || args[5] != user) return chain.proceed()
                val copy = copyPackages(0, 1)
                val row = namespace.notice(packageName, args[2] as String?, args[3] as Int)
                copy[2] = null; copy[3] = row.systemId; copy[4] = copy(args[4] as Notification)
                val result = chain.proceed(copy)
                diagnostic.count("NOTIFICATION_UPDATE")
                return result
            }
            "cancelNotificationWithTag" -> {
                val tagIndex = if (args.size == 5) 2 else 1
                if (!ours(0) || args.last() != user) return chain.proceed()
                val copy = if (tagIndex == 2) copyPackages(0, 1) else copyPackages(0)
                copy[tagIndex] = null
                copy[tagIndex + 1] = namespace.notice(packageName, args[tagIndex] as String?, args[tagIndex + 1] as Int).systemId
                val result = chain.proceed(copy)
                diagnostic.count("NOTIFICATION_CANCEL")
                return result
            }
            "cancelAllNotifications" -> {
                if (!ours(0) || args[1] != user) return chain.proceed()
                // Calling the host-wide cancelAll would remove other guests' completed notices.
                val cancel = chain.thisObject!!.javaClass.declaredMethods.single { it.name == "cancelNotificationWithTag" }
                for (row in namespace.noticesFor(packageName)) {
                    val values = if (cancel.parameterCount == 5) arrayOf(hostPackage, hostPackage, null, row.systemId, user)
                        else arrayOf(hostPackage, null, row.systemId, user)
                    DownloadRuntime.invoke(cancel, chain.thisObject, *values)
                }
                diagnostic.count("NOTIFICATION_CANCEL_ALL")
                return null
            }
            "createNotificationChannels" -> {
                if (!ours(0)) return chain.proceed()
                val copy = copyPackages(0)
                val channels = list(args[1]!!).map { value ->
                    val channel = value as NotificationChannel
                    require(channel.group == null && (Build.VERSION.SDK_INT < 30 || channel.parentChannelId == null)) {
                        "Grouped/conversation notification channels are outside the dataSync adapter"
                    }
                    channelCopy(channel, namespace.channel(packageName, channel.id).systemId)
                }
                copy[1] = slice(args[1]!!.javaClass, channels)
                val result = chain.proceed(copy)
                diagnostic.count("NOTIFICATION_CHANNEL_CREATE")
                return result
            }
            "getNotificationChannel" -> {
                val pkgIndex = if (args.size == 4) 2 else 0
                val idIndex = args.lastIndex
                if (!ours(pkgIndex) || (args.size == 4 && args[1] != user)) return chain.proceed()
                val originalId = args[idIndex] as? String ?: return chain.proceed()
                val copy = copyPackages(0, pkgIndex)
                copy[idIndex] = namespace.channel(packageName, originalId).systemId
                val result = chain.proceed(copy) as NotificationChannel?
                diagnostic.count("NOTIFICATION_CHANNEL_QUERY")
                return result?.let { channelCopy(it, originalId) }
            }
            "getNotificationChannels" -> {
                val pkgIndex = if (args.size == 3) 1 else 0
                if (!ours(pkgIndex) || (args.size == 3 && args[2] != user)) return chain.proceed()
                val result = chain.proceed(copyPackages(0, pkgIndex)) ?: return null
                val channels = list(result).mapNotNull { value ->
                    val channel = value as NotificationChannel
                    namespace.originalChannel(packageName, channel.id)?.let { channelCopy(channel, it) }
                }
                diagnostic.count("NOTIFICATION_CHANNEL_QUERY")
                return slice(result.javaClass, channels)
            }
            "deleteNotificationChannel" -> {
                if (!ours(0)) return chain.proceed()
                val copy = copyPackages(0)
                copy[1] = namespace.channel(packageName, args[1] as String).systemId
                val result = chain.proceed(copy)
                diagnostic.count("NOTIFICATION_CHANNEL_DELETE")
                return result
            }
            else -> error("Unknown notification adapter: ${method.name}")
        }
    }

    /** Clone first. SystemUI cannot open a resource in the host's private imported APK. */
    internal fun copy(source: Notification, depth: Int = 0): Notification {
        check(depth < 3) { "Recursive notification publicVersion" }
        require(source.contentView == null && source.bigContentView == null && source.headsUpContentView == null) {
            "Custom RemoteViews notifications are not supported by the dataSync adapter"
        }
        val result = source.clone()
        result.extras = Bundle(result.extras ?: Bundle()).apply {
            putParcelable("android.appInfo", ApplicationInfo(host.applicationInfo))
        }
        val small = result.smallIcon ?: result.icon.takeIf { it != 0 }?.let { Icon.createWithResource(guest, it) }
        requireNotNull(small) { "Notification has no small icon" }
        val smallCopy = icon(small)
        Reflection.set(result, "mSmallIcon", smallCopy)
        result.icon = if (smallCopy.type == Icon.TYPE_RESOURCE) smallCopy.resId else 0
        result.extras.putParcelable(Notification.EXTRA_SMALL_ICON, smallCopy)
        result.getLargeIcon()?.let {
            val large = icon(it)
            Reflection.set(result, "mLargeIcon", large)
            result.extras.putParcelable(Notification.EXTRA_LARGE_ICON, large)
        }
        (result.extras.get(Notification.EXTRA_LARGE_ICON_BIG) as? Icon)?.let {
            result.extras.putParcelable(Notification.EXTRA_LARGE_ICON_BIG, icon(it))
        }
        result.actions?.forEach { action ->
            action.getIcon()?.let { Reflection.set(action, "mIcon", icon(it)); action.icon = 0 }
        }
        val channel = requireNotNull(result.channelId) { "Notification channel is required" }
        Reflection.set(result, "mChannelId", namespace.channel(packageName, channel).systemId)
        result.group?.let {
            Reflection.set(result, "mGroupKey", "kg.g." + PendingIntentIntents.key(packageName, android.content.Intent(it)))
        }
        result.publicVersion = source.publicVersion?.let { copy(it, depth + 1) }
        return result
    }

    private fun icon(source: Icon): Icon {
        if (source.type in setOf(Icon.TYPE_BITMAP, Icon.TYPE_ADAPTIVE_BITMAP, Icon.TYPE_DATA)) return source
        require(source.type == Icon.TYPE_RESOURCE) { "URI notification icons are outside the dataSync adapter" }
        if (source.resPackage == "android" || source.resPackage == hostPackage) return source
        require(source.resPackage.isEmpty() || source.resPackage == packageName) { "Notification icon is outside the current guest" }
        val drawable = requireNotNull(source.loadDrawable(guest)) { "Guest notification icon could not be loaded" }.mutate()
        val naturalWidth = drawable.intrinsicWidth.takeIf { it > 0 } ?: 96
        val naturalHeight = drawable.intrinsicHeight.takeIf { it > 0 } ?: 96
        val ratio = minOf(1f, 256f / maxOf(naturalWidth, naturalHeight))
        val bitmap = Bitmap.createBitmap(maxOf(1, (naturalWidth * ratio).toInt()), maxOf(1, (naturalHeight * ratio).toInt()), Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, bitmap.width, bitmap.height)
        drawable.draw(Canvas(bitmap))
        return Icon.createWithBitmap(bitmap)
    }

    companion object {
        // Keep SDK-installed sService proxies intact; only give the platform manager its
        // actual guest Context. The two constructor shapes are explicit platform variants.
        @SuppressLint("SoonBlockedPrivateApi")
        fun manager(context: Context): NotificationManager {
            check(NativeBridge.ensureHiddenApiExemptions()) { "Notification context requires Hidden API exemption" }
            val constructors = NotificationManager::class.java.declaredConstructors
            val single = constructors.singleOrNull { it.parameterTypes.contentEquals(arrayOf(Context::class.java)) }
            val constructor = single ?: constructors.singleOrNull {
                it.parameterTypes.contentEquals(arrayOf(Context::class.java, Handler::class.java))
            } ?: error("Unsupported NotificationManager constructor")
            constructor.isAccessible = true
            return (if (single != null) constructor.newInstance(context) else constructor.newInstance(context, null)) as NotificationManager
        }

        internal fun channelCopy(source: NotificationChannel, id: String): NotificationChannel {
            val parcel = Parcel.obtain()
            return try {
                source.writeToParcel(parcel, 0); parcel.setDataPosition(0)
                NotificationChannel.CREATOR.createFromParcel(parcel).also { Reflection.set(it, "mId", id) }
            } finally { parcel.recycle() }
        }

        private fun list(value: Any): List<*> = DownloadRuntime.invoke(value.javaClass.getMethod("getList"), value) as List<*>
        private fun slice(type: Class<*>, values: List<*>): Any = type.getConstructor(List::class.java).newInstance(values)

        fun validate(method: Method) {
            val names = method.parameterTypes.map { it.name }
            val shapes = when (method.name) {
                "enqueueNotificationWithTag" -> listOf(listOf("java.lang.String", "java.lang.String", "java.lang.String", "int", "android.app.Notification", "int"))
                "cancelNotificationWithTag" -> listOf(listOf("java.lang.String", "java.lang.String", "java.lang.String", "int", "int"), listOf("java.lang.String", "java.lang.String", "int", "int"))
                "cancelAllNotifications" -> listOf(listOf("java.lang.String", "int"))
                "createNotificationChannels" -> listOf(listOf("java.lang.String", "android.content.pm.ParceledListSlice"))
                "getNotificationChannel" -> listOf(listOf("java.lang.String", "int", "java.lang.String", "java.lang.String"), listOf("java.lang.String", "java.lang.String"))
                "getNotificationChannels" -> listOf(listOf("java.lang.String", "java.lang.String", "int"), listOf("java.lang.String"))
                "deleteNotificationChannel" -> listOf(listOf("java.lang.String", "java.lang.String"))
                else -> emptyList()
            }
            check(names in shapes) { "Unsupported notification Binder signature: $method" }
        }
    }
}
