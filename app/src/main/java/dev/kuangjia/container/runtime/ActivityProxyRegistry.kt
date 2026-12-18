package dev.kuangjia.container.runtime

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageInfo
import android.os.Bundle
import dev.kuangjia.container.store.LaunchPurpose
import dev.kuangjia.container.store.LauncherCatalog
import dev.kuangjia.container.store.ActivityDeclarations
import dev.kuangjia.container.store.ModulePolicy
import dev.kuangjia.container.store.apkFiles

/** One route/validation boundary for manager, SDK start calls and immutable Activity senders. */
object ActivityProxyRegistry {
    internal data class Envelope(val proxy: String, val packageName: String, val purpose: LaunchPurpose,
        val entry: String, val process: String, val component: String, val original: Intent, val outer: Intent)
    internal data class Resolved(val envelope: Envelope, val info: ActivityInfo, val target: String,
        val key: ActivityProxyPool.Key, val bucket: Int, val mode: Int)
    private val restoring = ThreadLocal<Envelope?>()
    private val pool by lazy { ActivityProxyPool(ActivityProxyPool.file(GuestRuntime.host)) }

    fun route(intent: Intent): Intent {
        SettingsShutdown.requireOpen()
        val component = intent.component
        if (component?.packageName == GuestRuntime.host.packageName && ProxyActivity.isProxy(component.className)) {
            // SDK delegate chains may submit the already-routed envelope. Validate instead of wrapping twice.
            validateCurrent(readEnvelope(component.className, intent))
            return intent
        }
        if (component == null) {
            diagnostic { RuntimeLog.line("ACTIVITY_ROUTE system implicit action=${intent.action} package=${intent.`package`} scheme=${intent.scheme} flags=${intent.flags}") }
            return intent
        }
        val identity = GuestProcesses.currentIdentityOrNull() ?: return intent
        if (component.packageName != identity.packageName) return intent
        val entry = checkNotNull(GuestRuntime.entryName()) { "Activity routing requires an explicit session entry" }
        require(intent.`package` == null || intent.`package` == identity.packageName) { "Guest Activity Intent package conflicts with component" }
        val declared = GuestProcesses.activity(GuestRuntime.info, component.className)
        GuestProcesses.requireLocal(declared, identity.processName)
        val target = targetInfo(GuestRuntime.info, declared)
        // An enabled activity-alias may intentionally target a disabled Activity; the alias is the launcher gate.
        check(declared.enabled && declared.applicationInfo.enabled) { "Guest Activity is disabled" }
        val bucket = bucket(target)
        val mode = mode(target)
        requireSupported(declared, intent)
        requireSupported(target, intent)
        val key = ActivityProxyPool.Key(identity.packageName, GuestRuntime.launchPurpose, identity.processName, target.name)
        val slot = pool.allocate(key, bucket, mode)
        val proxy = ComponentName(GuestRuntime.host.packageName, slot.className)
        val outer = Intent(intent).replaceExtras(null as Bundle?)
            .setPackage(if (intent.`package` == null) null else GuestRuntime.host.packageName).setComponent(proxy)
            .putExtra(GuestRuntime.PACKAGE, key.packageName).putExtra(GuestRuntime.PURPOSE, key.purpose.name)
            .putExtra(GuestRuntime.ENTRY, entry).putExtra(GuestRuntime.PROCESS, key.process)
            .putExtra(GuestRuntime.COMPONENT, component.className).putExtra(GuestRuntime.ORIGINAL, Intent(intent))
        validateCurrent(readEnvelope(slot.className, outer))
        diagnostic { RuntimeLog.line("ACTIVITY_ROUTE guest component=${component.flattenToShortString()} target=${target.name} proxy=${slot.className} flags=${intent.flags} orientation=${target.screenOrientation} declaredLaunchMode=${target.launchMode}") }
        return outer
    }

    internal fun readEnvelope(proxy: String, intent: Intent, hostPackage: String = GuestRuntime.host.packageName): Envelope {
        check(ProxyActivity.isProxy(proxy) && intent.component == ComponentName(hostPackage, proxy)) { "Activity proxy component mismatch" }
        intent.setExtrasClassLoader(Intent::class.java.classLoader)
        check(intent.`package` == null || intent.`package` == hostPackage ||
            (ProxyActivity.isLegacyProxy(proxy) && intent.`package` == intent.getStringExtra(GuestRuntime.PACKAGE))) {
            "Activity proxy outer package mismatch"
        }
        fun text(key: String): String = intent.getStringExtra(key)?.takeIf { it.isNotBlank() }
            ?: error("Missing Activity envelope field: $key")
        val name = text(GuestRuntime.PACKAGE)
        require(ModulePolicy.safePackage(name) && name != hostPackage) { "Invalid Activity envelope package" }
        val purpose = LaunchPurpose.valueOf(text(GuestRuntime.PURPOSE))
        val entry = text(GuestRuntime.ENTRY)
        val process = text(GuestRuntime.PROCESS)
        val component = text(GuestRuntime.COMPONENT)
        val original = intent.getParcelableExtra<Intent>(GuestRuntime.ORIGINAL) ?: error("Missing Activity envelope original Intent")
        check(original.component == ComponentName(name, component)) { "Activity envelope original target mismatch" }
        check(original.`package` == null || original.`package` == name) { "Activity envelope original package mismatch" }
        check(original.selector == null) { "Activity selectors are not supported" }
        check(!ProxyActivity.isProxy(component)) { "Nested Activity proxy is not supported" }
        return Envelope(proxy, name, purpose, entry, process, component, original, intent)
    }

    /** Must run before guest code. A saved launcher preference is never a restoration source. */
    internal fun checkBeforePreparation(envelope: Envelope) {
        ActivityProxyPool.parse(envelope.proxy)?.let {
            val row = pool.owner(envelope.proxy)
            check(row.key.packageName == envelope.packageName && row.key.purpose == envelope.purpose && row.key.process == envelope.process) {
                "Activity envelope does not own its proxy"
            }
        }
        GuestProcesses.currentIdentityOrNull()?.let { identity ->
            check(identity.packageName == envelope.packageName && identity.processName == envelope.process &&
                GuestRuntime.launchPurpose == envelope.purpose && GuestRuntime.entryName() == envelope.entry) {
                "Activity envelope does not match the active session"
            }
        }
    }

    internal fun <T> withRestoration(envelope: Envelope, action: () -> T): T {
        val previous = restoring.get()
        restoring.set(envelope)
        return try { action() } finally {
            if (previous == null) restoring.remove() else restoring.set(previous)
        }
    }

    /** GuestRuntime calls this after its single PackageInfo parse and before activating guest code. */
    fun validatePreparation(info: PackageInfo, purpose: LaunchPurpose, entry: String?, process: String) {
        val restored = restoring.get() ?: return // Service/receiver/manager preparation keeps its existing entry policy.
        val chosen = checkNotNull(entry) { "Restored Activity preparation requires an explicit entry" }
        val declaredEntry = GuestProcesses.activity(info, chosen)
        GuestProcesses.requireLocal(declaredEntry, process)
        check(declaredEntry.enabled && declaredEntry.applicationInfo.enabled && declaredEntry.exported) { "Restored Activity entry is disabled or not exported" }
        val apk = checkNotNull(info.applicationInfo).apkFiles()
        // Only inspect the category relevant to this purpose. MODULE_SETTINGS retains its existing
        // launcher fallback, with eligibility taken from the same parsed ActivityInfo snapshot.
        val entryResources = GuestRuntime.host.packageManager.getResourcesForApplication(info.applicationInfo!!)
        val categories = if (purpose == LaunchPurpose.MODULE_SETTINGS) {
            val settings = LauncherCatalog.inspect(apk, info.activities.orEmpty(), entryResources, LauncherCatalog.MODULE_SETTINGS).entries
            if (settings.isNotEmpty()) settings else LauncherCatalog.inspect(apk, info.activities.orEmpty(), entryResources).entries
        } else LauncherCatalog.inspect(apk, info.activities.orEmpty(), entryResources).entries
        check(categories.any { it.name == chosen }) { "Restored Activity entry is no longer a launch entry: $chosen" }
        validate(restored, info, purpose, chosen, process)
    }

    internal fun validateCurrent(envelope: Envelope): Resolved {
        val identity = checkNotNull(GuestProcesses.currentIdentityOrNull()) { "Activity session is not active" }
        check(identity.packageName == envelope.packageName) { "Activity envelope guest package changed" }
        return validate(envelope, GuestRuntime.info, GuestRuntime.launchPurpose,
            checkNotNull(GuestRuntime.entryName()) { "Activity session entry is missing" }, identity.processName)
    }

    internal fun resolve(envelope: Envelope, info: PackageInfo, purpose: LaunchPurpose, entry: String, process: String): Resolved {
        check(info.packageName == envelope.packageName && purpose == envelope.purpose && entry == envelope.entry && process == envelope.process) {
            "Activity envelope session identity mismatch"
        }
        val declaredEntry = GuestProcesses.activity(info, entry)
        GuestProcesses.requireLocal(declaredEntry, process)
        check(declaredEntry.enabled && declaredEntry.exported && declaredEntry.applicationInfo.enabled) { "Activity session entry is disabled or not exported" }
        requireOriginalTarget(envelope.original, ComponentName(envelope.packageName, envelope.component))
        val declared = GuestProcesses.activity(info, envelope.component)
        GuestProcesses.requireLocal(declared, process)
        val target = targetInfo(info, declared)
        // An enabled activity-alias may intentionally target a disabled Activity; the alias is the launcher gate.
        check(declared.enabled && declared.applicationInfo.enabled) { "Guest Activity is disabled" }
        requireSupported(declared, envelope.original)
        requireSupported(target, envelope.original)
        return Resolved(envelope, declared, target.name,
            ActivityProxyPool.Key(info.packageName, purpose, process, target.name), bucket(target), mode(target))
    }

    private fun validate(envelope: Envelope, info: PackageInfo, purpose: LaunchPurpose, entry: String, process: String): Resolved {
        val resolved = resolve(envelope, info, purpose, entry, process)
        val slot = ActivityProxyPool.parse(envelope.proxy)
        if (slot != null) {
            val row = pool.owner(envelope.proxy)
            check(row.key == resolved.key && slot.bucket == resolved.bucket && slot.mode == resolved.mode) { "Activity proxy mapping mismatch" }
        } else {
            // Old tasks may still name one of the original 32 components. They require the full
            // envelope and their old attribute mapping; new routes never allocate these components.
            val target = targetInfo(info, resolved.info)
            check(ProxyActivity.select(target.screenOrientation, target.configChanges).name == envelope.proxy) { "Legacy Activity proxy mapping mismatch" }
        }
        return resolved
    }

    internal fun requireSameActivity(bound: Resolved, incoming: Resolved) {
        check(bound.envelope.proxy == incoming.envelope.proxy && bound.key == incoming.key &&
            bound.envelope.entry == incoming.envelope.entry && bound.bucket == incoming.bucket && bound.mode == incoming.mode) {
            "Activity onNewIntent would be delivered to a different target or session"
        }
    }

    /** ActivityThread's internal relaunch customIntent is already paired with a validated record
     * envelope. Preserve setIntent/onNewIntent edits only when the canonical owner still matches. */
    internal fun restoreCustomIntent(bound: Resolved, intent: Intent): Intent {
        if (ProxyActivity.isProxy(intent.component?.className)) {
            val incoming = validateCurrent(readEnvelope(bound.envelope.proxy, intent))
            requireSameActivity(bound, incoming)
            return Intent(incoming.envelope.original)
        }
        val component = checkNotNull(intent.component) { "Relaunch custom Intent has no target" }
        check(component.packageName == bound.key.packageName) { "Relaunch custom Intent package changed" }
        val incoming = validateCurrent(bound.envelope.copy(component = component.className, original = intent))
        requireSameActivity(bound, incoming)
        return Intent(intent)
    }

    internal fun requireOriginalTarget(original: Intent, expected: ComponentName) {
        check(original.component == expected && (original.`package` == null || original.`package` == expected.packageName) && original.selector == null) {
            "SDK changed the Activity original Intent target"
        }
    }

    internal fun targetInfo(info: PackageInfo, declared: ActivityInfo): ActivityInfo {
        val name = declared.targetActivity ?: declared.name
        return ActivityDeclarations.resolve(info.activities.orEmpty(), info.packageName, name)
            ?.takeIf { it.targetActivity == null }
            ?: error("Missing canonical Activity target: $name")
    }
    internal fun bucket(info: ActivityInfo): Int {
        require(info.screenOrientation in -1..14) { "Unsupported Activity orientation: ${info.screenOrientation}" }
        val mask = ActivityInfo.CONFIG_ORIENTATION or ActivityInfo.CONFIG_SCREEN_SIZE
        return (info.screenOrientation + 1) * 2 + if (info.configChanges and mask == mask) 1 else 0
    }
    internal fun mode(info: ActivityInfo): Int = when (info.launchMode) {
        ActivityInfo.LAUNCH_MULTIPLE -> 0
        ActivityInfo.LAUNCH_SINGLE_TOP -> 1
        ActivityInfo.LAUNCH_SINGLE_TASK -> 2
        else -> 0 // Keep the prior standard proxy behavior for modes outside the single-task model.
    }
    internal fun requireSupported(info: ActivityInfo, intent: Intent) {
        check(intent.selector == null) { "Activity selectors are not supported" }
        // Android still applies the caller's original flags to the dedicated component. Manifest
        // affinity and special task properties outside this model remain host-owned, as before.
        if (info.launchMode !in ActivityInfo.LAUNCH_MULTIPLE..ActivityInfo.LAUNCH_SINGLE_TASK ||
            info.documentLaunchMode != ActivityInfo.DOCUMENT_LAUNCH_NONE || info.taskAffinity != info.applicationInfo.taskAffinity) {
            diagnostic { RuntimeLog.line("ACTIVITY_TASK_LIMIT component=${info.name} declaredLaunchMode=${info.launchMode} declaredDocumentMode=${info.documentLaunchMode}") }
        }
    }
    private inline fun diagnostic(action: () -> Unit) { runCatching(action) }
}
