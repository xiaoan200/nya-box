package dev.kuangjia.container.runtime

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import dev.kuangjia.container.store.LaunchPurpose
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.lang.reflect.Method
import java.security.MessageDigest

/** Maps safe explicit guest senders to host-owned proxies while preserving PendingIntent identity. */
internal object PendingIntentIntents {
    data class Signature(val intents: Int, val flags: Int, val user: Int, val feature: Int?)

    private const val TYPE_BROADCAST = 1
    private const val TYPE_ACTIVITY = 2
    private const val FLAG_MUTABLE = 1 shl 25
    private const val BROADCAST_ACTION = "dev.kuangjia.PENDING_BROADCAST"

    fun signature(method: Method): Signature {
        val feature = method.name == "getIntentSenderWithFeature"
        check(feature || method.name == "getIntentSender")
        val parameters = mutableListOf<Class<*>>(Int::class.javaPrimitiveType!!, String::class.java)
        if (feature) parameters += String::class.java
        parameters += listOf(IBinder::class.java, String::class.java, Int::class.javaPrimitiveType!!,
            Array<Intent>::class.java, Array<String>::class.java, Int::class.javaPrimitiveType!!,
            Bundle::class.java, Int::class.javaPrimitiveType!!)
        check(method.parameterTypes.contentEquals(parameters.toTypedArray())) { "Unsupported PendingIntent Binder signature: $method" }
        return Signature(if (feature) 6 else 5, if (feature) 8 else 7, if (feature) 10 else 9, if (feature) 2 else null)
    }

    fun map(arguments: List<Any?>, signature: Signature, identity: GuestProcesses.Identity,
            routeActivity: (Intent) -> Intent,
            canRouteBroadcast: (Intent) -> Boolean = { false },
            broadcastEntry: String? = null): Array<Any?>? = when (arguments.firstOrNull()) {
        TYPE_ACTIVITY -> mapActivity(arguments, signature, identity, routeActivity)
        TYPE_BROADCAST -> mapBroadcast(arguments, signature, identity, canRouteBroadcast, broadcastEntry)
        else -> null
    }

    private fun mapActivity(arguments: List<Any?>, signature: Signature, identity: GuestProcesses.Identity,
                            route: (Intent) -> Intent): Array<Any?>? {
        if (arguments.getOrNull(0) != TYPE_ACTIVITY || arguments.getOrNull(1) != identity.packageName) return null
        val flags = arguments[signature.flags] as Int
        if (flags and PendingIntent.FLAG_IMMUTABLE == 0 || flags and FLAG_MUTABLE != 0) return null
        if (arguments[signature.user] != identity.physical.uid / 100000) return null
        val intents = arguments[signature.intents] as? Array<*> ?: return null
        if (intents.isEmpty() || intents.any { it !is Intent || it.component?.packageName != identity.packageName }) return null
        val routed = intents.map { value ->
            val original = Intent(value as Intent)
            // Extras, flags and session IDs are deliberately not identity fields. In particular,
            // UPDATE_CURRENT can replace extras and NO_CREATE must find an earlier session's key.
            route(original).apply {
                setPackage(identity.physical.hostPackageName)
                action = "dev.kuangjia.PENDING_ACTIVITY"
                setDataAndType(Uri.parse("kuangjia-pending://activity/${key(identity.packageName, original)}"), null)
                if (Build.VERSION.SDK_INT >= 29) identifier = null
            }
        }.toTypedArray()
        return mappedArguments(arguments, signature, identity, routed,
            (arguments[signature.intents + 1] as? Array<*>)?.clone())
    }

    private fun mapBroadcast(arguments: List<Any?>, signature: Signature, identity: GuestProcesses.Identity,
                             canRouteBroadcast: (Intent) -> Boolean, entry: String?): Array<Any?>? {
        if (arguments.getOrNull(0) != TYPE_BROADCAST || arguments.getOrNull(1) != identity.packageName) return null
        val flags = arguments.getOrNull(signature.flags) as? Int ?: return null
        if (flags and PendingIntent.FLAG_IMMUTABLE == 0 || flags and FLAG_MUTABLE != 0) return null
        if (arguments.getOrNull(signature.user) != identity.physical.uid / 100000) return null
        val intents = arguments.getOrNull(signature.intents) as? Array<*> ?: return null
        val original = intents.singleOrNull() as? Intent ?: return null
        val resolvedType = ((arguments.getOrNull(signature.intents + 1) as? Array<*>)?.singleOrNull()) as? String
        if (original.selector != null || original.flags and Intent.FLAG_RECEIVER_REGISTERED_ONLY != 0 ||
            original.component?.packageName != identity.packageName || !canRouteBroadcast(original)) return null

        val wrapped = Intent().apply {
            setClassName(identity.physical.hostPackageName, ProxyReceiver::class.java.name)
            setPackage(identity.physical.hostPackageName)
            action = BROADCAST_ACTION
            data = Uri.parse("kuangjia-pending://broadcast/${broadcastKey(identity.packageName, original, resolvedType)}")
            setFlags(original.flags and Intent.FLAG_RECEIVER_FOREGROUND)
            putExtra(GuestRuntime.PACKAGE, identity.packageName)
            putExtra(GuestRuntime.PURPOSE, LaunchPurpose.APPLICATION.name)
            if (entry != null) putExtra(GuestRuntime.ENTRY, entry)
            putExtra(GuestRuntime.PROCESS, identity.processName)
            if (resolvedType != null) putExtra(GuestRuntime.RESOLVED_TYPE, resolvedType)
            putExtra(GuestRuntime.ORIGINAL, Intent(original))
        }
        return mappedArguments(arguments, signature, identity, arrayOf(wrapped), arrayOfNulls<String>(1))
    }

    private fun mappedArguments(arguments: List<Any?>, signature: Signature, identity: GuestProcesses.Identity,
                                intents: Array<Intent>, resolvedTypes: Any?): Array<Any?> = arguments.toTypedArray().also {
        it[1] = identity.physical.hostPackageName
        signature.feature?.let { index -> it[index] = null }
        it[signature.intents] = intents
        it[signature.intents + 1] = resolvedTypes
    }

    fun broadcastFallbackReason(arguments: List<Any?>, signature: Signature, identity: GuestProcesses.Identity,
                                canRouteBroadcast: (Intent) -> Boolean): String? {
        if (arguments.getOrNull(0) != TYPE_BROADCAST || arguments.getOrNull(1) != identity.packageName) return null
        val flags = arguments.getOrNull(signature.flags) as? Int ?: return "invalid_flags"
        if (flags and PendingIntent.FLAG_IMMUTABLE == 0 || flags and FLAG_MUTABLE != 0) return "mutable_sender"
        if (arguments.getOrNull(signature.user) != identity.physical.uid / 100000) return "different_user"
        val intents = arguments.getOrNull(signature.intents) as? Array<*> ?: return "missing_intents"
        val original = intents.singleOrNull() as? Intent ?: return "multiple_or_invalid_intents"
        if (original.selector != null) return "selector_not_supported"
        if (original.flags and Intent.FLAG_RECEIVER_REGISTERED_ONLY != 0) return "registered_only_receiver"
        if (original.component?.packageName != identity.packageName) return "receiver_not_explicit_guest"
        if (!canRouteBroadcast(original)) return "receiver_not_declared_or_disabled"
        return "unsupported_sender"
    }

    fun key(packageName: String, intent: Intent): String {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            fun field(value: String?) {
                if (value == null) out.writeInt(-1) else {
                    val encoded = value.toByteArray(Charsets.UTF_8)
                    out.writeInt(encoded.size); out.write(encoded)
                }
            }
            field(packageName); field(intent.action); field(intent.dataString); field(intent.type)
            field(intent.`package`); field(intent.component?.flattenToString())
            field(if (Build.VERSION.SDK_INT >= 29) intent.identifier else null)
            val categories = intent.categories.orEmpty().sorted()
            out.writeInt(categories.size); categories.forEach(::field)
        }
        return MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    fun broadcastKey(packageName: String, intent: Intent, resolvedType: String? = null): String {
        if (resolvedType == null) return key(packageName, intent)
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            fun field(value: String?) {
                if (value == null) out.writeInt(-1) else {
                    val encoded = value.toByteArray(Charsets.UTF_8)
                    out.writeInt(encoded.size); out.write(encoded)
                }
            }
            field(key(packageName, intent)); field(resolvedType)
        }
        return MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
