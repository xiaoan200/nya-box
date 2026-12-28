package dev.kuangjia.container.runtime

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.content.ComponentName
import android.os.Bundle

/** One ordered registration snapshot, shared by queries, initialization and acquisition.
 * Like AOSP ComponentResolver, an authority is claimed by its first declaration, even
 * when disabled or remote. Never mutate the PackageManager's archive declarations.
 */
internal class ProviderMetadata @JvmOverloads constructor(declarations: Array<out ProviderInfo>,
    private val report: (String) -> Unit = { RuntimeLog.line(it) }) {
    private class Entry(val info: ProviderInfo) { val authorities = linkedSetOf<String>() }
    private val byComponent = linkedMapOf<ComponentName, Entry>()
    private val byAuthority = linkedMapOf<String, Entry>()
    @Volatile private var remoteProviderHostProcess: String? = null
    private val localizedAuthorities = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    init {
        declarations.forEach { provider ->
            val component = ComponentName(provider.packageName, provider.name)
            val entry = byComponent.getOrPut(component) { Entry(copy(provider, true)) }
            provider.authority.orEmpty().split(';').filter { it.isNotEmpty() }.forEach { authority ->
                val owner = byAuthority[authority]
                if (owner == null) {
                    byAuthority[authority] = entry
                    entry.authorities += authority
                } else {
                    // Diagnostic failures must not turn a skipped duplicate into a crash.
                    runCatching { report("PROVIDER_AUTHORITY_DUPLICATE authority=$authority " +
                        "kept=${owner.info.packageName}/${owner.info.name} keptProcess=${owner.info.processName} " +
                        "skipped=${provider.packageName}/${provider.name} skippedProcess=${provider.processName} " +
                        "sameComponent=${owner === entry}") }
                }
            }
        }
        byComponent.values.forEach { entry -> entry.info.authority = entry.authorities.joinToString(";").ifEmpty { null } }
    }
    fun contains(authority: String) = byAuthority.containsKey(authority)
    /** Includes components that lost all authorities, with a null effective authority. */
    fun declarations(): Array<ProviderInfo> = byComponent.values.map { copy(it.info, true) }.toTypedArray()
    fun initializationCandidates(): List<ProviderInfo> = byComponent.values
        .filter { it.authorities.isNotEmpty() && enabled(it.info) }.map { copy(it.info, true) }
    fun resolve(authority: String, flags: Long): ProviderInfo? {
        return query(byAuthority[authority]?.info, flags)
    }
    fun resolveComponent(component: ComponentName, flags: Long): ProviderInfo? = query(byComponent[component]?.info, flags)
    /** This container has one physical guest process; remote providers can be hosted there on demand. */
    fun hostRemoteProvidersInProcess(processName: String) {
        require(processName.isNotBlank()) { "Guest provider host process must not be blank" }
        remoteProviderHostProcess = processName
    }
    /** Known disabled/unavailable guest authorities must never fall through to the host. */
    fun forAccess(authority: String, processName: String): ProviderInfo? {
        val provider = resolve(authority, 0) ?: return null
        if (!GuestProcesses.isLocal(provider, processName)) {
            if (remoteProviderHostProcess == processName) {
                if (localizedAuthorities.putIfAbsent(authority, true) == null) runCatching {
                    report("PROVIDER_ACCESS_LOCALIZED authority=$authority declaredProcess=${GuestProcesses.component(provider)} runtimeProcess=$processName")
                }
                return copy(provider, true).apply { this.processName = processName }
            }
            val reason = "Remote guest provider access is not supported: ${provider.name} authority=$authority process=${GuestProcesses.component(provider)} current=$processName"
            // Repeated on every access; the endfield session logged 14 identical lines and buried
            // the real evidence. Report each authority once and keep a running count instead.
            val first = reported.putIfAbsent(authority, true) == null
            runCatching {
                if (first) report("PROVIDER_ACCESS_UNSUPPORTED $reason")
                else report("PROVIDER_ACCESS_UNSUPPORTED_SUMMARY authority=$authority count=${accesses.incrementAndGet()}")
            }
            throw UnsupportedOperationException(reason)
        }
        return provider
    }
    private val reported = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private val accesses = java.util.concurrent.atomic.AtomicInteger()
    private fun enabled(provider: ProviderInfo) = provider.enabled && provider.applicationInfo.enabled
    private fun query(original: ProviderInfo?, flags: Long): ProviderInfo? {
        if (original == null) return null
        val includeDisabled = flags and PackageManager.MATCH_DISABLED_COMPONENTS.toLong() != 0L
        if (!includeDisabled && !enabled(original)) return null
        return copy(original, flags and PackageManager.GET_META_DATA.toLong() != 0L)
    }
    private fun copy(original: ProviderInfo, metadata: Boolean): ProviderInfo {
        return ProviderInfo(original).apply {
            applicationInfo = ApplicationInfo(original.applicationInfo).apply {
                metaData = if (metadata) original.applicationInfo.metaData?.let { Bundle(it) } else null
            }
            metaData = if (metadata) original.metaData?.let { Bundle(it) } else null
        }
    }
}
