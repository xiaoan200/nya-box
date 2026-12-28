package dev.kuangjia.container.runtime

import android.app.*
import android.content.*
import android.content.pm.*
import android.content.res.AssetManager
import android.content.res.Resources
import android.os.*
import dalvik.system.DexClassLoader
import dev.kuangjia.container.hook.*
import dev.kuangjia.container.store.*
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.*
import java.io.File
import java.io.RandomAccessFile
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

object GuestRuntime {
    const val PACKAGE = "dev.kuangjia.package"
    const val COMPONENT = "dev.kuangjia.component"
    const val ORIGINAL = "dev.kuangjia.original"
    const val PURPOSE = "dev.kuangjia.purpose"
    const val ENTRY = "dev.kuangjia.entry"
    const val PROCESS = "dev.kuangjia.process"
    const val RESOLVED_TYPE = "dev.kuangjia.resolved_type"
    var launchPurpose = LaunchPurpose.APPLICATION; private set
    lateinit var host: Application; private set
    lateinit var context: GuestContext; private set
    lateinit var info: PackageInfo; private set
    private lateinit var initialLoader: ClassLoader
    val loader: ClassLoader get() = applicationRecord?.classLoader ?: initialLoader
    lateinit var resources: Resources; private set
    @Volatile private var applicationRecord: GuestApplicationRecord? = null
    private var threadContext: GuestThreadContext? = null
    // Held for this guest process lifetime. A system-restored Activity can prepare independently of the manager.
    private var artifactUse: RandomAccessFile? = null
    val application: Application get() = checkNotNull(currentApplicationOrNull()) { "Guest Application is not registered in the current lifecycle state" }
    private var active: String? = null
    val processName: String get() = GuestProcesses.currentProcessName
    private var initialEntry: String? = null
    private var ready = false
    private var installed = false
    private var initFailure: Throwable? = null
    private lateinit var providerMetadata: ProviderMetadata
    private val moduleSplits = java.util.concurrent.ConcurrentHashMap<String, List<String>>()
    private val localizedReceivers = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    internal val modulePackageContexts = GuestPackageContextRegistry()
    @JvmStatic fun moduleResourceSplits(path: String): Array<String> {
        if (moduleSplits.isEmpty()) return emptyArray()
        return moduleSplits[File(path).canonicalPath].orEmpty().toTypedArray()
    }
    private val providers = mutableMapOf<ComponentName, ContentProvider>()
    private class ProviderInitialization(val epoch: Long) {
        val completed = CountDownLatch(1)
        @Volatile var ownerThread: Thread? = null
        @Volatile var provider: ContentProvider? = null
        @Volatile var failure: Throwable? = null
    }
    private val providerLock = Any()
    private val providerInitializations = mutableMapOf<ComponentName, ProviderInitialization>()
    private var providerEpoch = 0L
    private val providerMainHandler by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { Handler(Looper.getMainLooper()) }
    private val modules = java.util.concurrent.CopyOnWriteArrayList<XposedModule>()
    private val modulePackages = java.util.IdentityHashMap<XposedModule, String>()
    private val api100Frameworks = mutableListOf<Api100Framework>()
    private val frameworks = mutableListOf<ModuleFramework>()
    internal fun entryName(): String? = initialEntry
    fun install(app: Application) {
        host = app
        try {
            GuestProcesses.capturePhysical(app.packageName)
            RuntimeLog.line("DEVICE manufacturer=${Build.MANUFACTURER} model=${Build.MODEL} Android=${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT} process64=${Process.is64Bit()} abis=${Build.SUPPORTED_ABIS.joinToString()} art=${NativeBridge.runtimeImage()}")
            app.registerComponentCallbacks(object : ComponentCallbacks {
                override fun onConfigurationChanged(configuration: android.content.res.Configuration) {
                    if (this@GuestRuntime::resources.isInitialized) {
                        resources.updateConfiguration(configuration, app.resources.displayMetrics)
                    }
                }
                override fun onLowMemory() {}
            })
            // Core dispatch must be ready even when Android restores a proxy without PREPARE.
            GuestInstrumentation.install()
            installed = true
            RuntimeLog.line("RUNTIME_READY sdk=${Build.VERSION.SDK_INT} abi=${Build.SUPPORTED_ABIS.joinToString()} core_activity_dispatch=ready")
        } catch (failure: Throwable) {
            initFailure = failure
            RuntimeLog.error("RUNTIME_BLOCKED", failure)
        }
    }
    internal fun requireInstalled() {
        if (!installed) throw IllegalStateException("原生运行时不可用：Android ${Build.VERSION.RELEASE} / SDK ${Build.VERSION.SDK_INT}", initFailure)
    }
    fun currentApplicationOrNull(): Application? = if (this::context.isInitialized) context.currentApplicationOrNull() else null
    private val api100Loader by lazy { Api100ClassLoader.create(host, bridgeLoader) }
    private val bridgeLoader by lazy { HostBridgeClassLoader(host.classLoader) }
    private fun appInfo(record: PackageRecord): ApplicationInfo =
        appInfo(record, PackageStore(host).parse(record).applicationInfo ?: error("Missing applicationInfo"))

    /**
     * Applies the container's runtime paths to an already-parsed [ApplicationInfo].
     *
     * `prepare` used to parse the APK twice for one launch (`packageInfo` and then `appInfo`), and
     * `PackageStore.parse` is `getPackageArchiveInfo` — for the 1.69 GB com.hypergryph.endfield
     * APK that is seconds per call on the guest main thread while the management UI waits. The
     * parse now happens once per launch; callers that only have a record use the overload above.
     */
    private fun appInfo(record: PackageRecord, parsed: ApplicationInfo): ApplicationInfo {
        val files = record.files.map { RuntimeApkPath.resolve(it, File(host.applicationInfo.dataDir), host.packageName, Process.myUid()) }
        val apk = files.first()
        val data = File(host.filesDir, "guests/${record.name}")
        val abi = NativeBridge.processAbi()
        require(record.abis.isEmpty() || abi in record.abis) { "Native ABI mismatch: process=$abi, APK=${record.abis}" }
        val actual = NativeLibraryCache.extract(data, record.files, record.setId, abi)
        return parsed.apply {
            sourceDir = apk.path; publicSourceDir = apk.path; dataDir = data.path
            if (files.size > 1) {
                splitSourceDirs = files.drop(1).map { it.path }.toTypedArray()
                splitPublicSourceDirs = splitSourceDirs!!.clone()
            }
            nativeLibraryDir = actual.path; uid = Process.myUid()
        }
    }
    fun extractNativeLibraries(data: File, apk: File, sha256: String, abi: String): File =
        NativeLibraryCache.extract(data, apk, sha256, abi)

    fun nativeDirectory(data: File, sha256: String, abi: String): File =
        NativeLibraryCache.directory(data, sha256, abi)
    private fun packageInfo(record: PackageRecord): PackageInfo {
        val parsed = PackageStore(host).parse(record)
        val ai = appInfo(record, parsed.applicationInfo ?: error("Missing applicationInfo"))
        parsed.applicationInfo = ai
        parsed.activities.orEmpty().forEach { it.applicationInfo = ai }
        parsed.services.orEmpty().forEach { it.applicationInfo = ai }
        parsed.providers.orEmpty().forEach { it.applicationInfo = ai }
        parsed.receivers.orEmpty().forEach { it.applicationInfo = ai }
        val registry = ProviderMetadata(parsed.providers.orEmpty()) { if (record.name == active) RuntimeLog.line(it) }
        parsed.providers = registry.declarations()
        if (record.name == active) providerMetadata = registry
        return parsed
    }
    fun windowResources(metrics: android.util.DisplayMetrics, configuration: android.content.res.Configuration): Resources =
        if (resources is android.content.res.XResources) android.content.res.XResources(resources.assets, metrics, configuration, info.applicationInfo!!.sourceDir, info.packageName)
        else Resources(resources.assets, metrics, configuration)
    /** True when prepare() will take the no-op path and keep the parsed guest state. */
    internal fun isPrepared(name: String, purpose: LaunchPurpose): Boolean =
        active == name && ready && purpose == launchPurpose
    @JvmOverloads fun prepare(name: String, purpose: LaunchPurpose = launchPurpose, entry: String? = null, expectedProcess: String? = null,
                              progress: ((String) -> Unit)? = null) {
        requireInstalled()
        if (active == name && ready) {
            check(purpose == launchPurpose)
            check(expectedProcess == null || expectedProcess == processName) { "Restored guest process identity changed" }
            if (entry != null) GuestProcesses.requireLocal(GuestProcesses.activity(info, entry), processName)
            SettingsShutdown.requireOpen(); return
        }
        check(active == null) { "Guest process must be restarted before switching or retrying a package" }
        val use = PackageArtifactUse.acquire(host)
        val store: PackageStore
        val record: PackageRecord
        try {
            store = PackageStore(host)
            record = store.find(name)
            require((record.module != null) == (purpose == LaunchPurpose.MODULE_SETTINGS)) { "APK type does not match launch purpose" }
        } catch (failure: Throwable) {
            try { use.close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
            throw failure
        }
        artifactUse = use
        launchPurpose = purpose
        active = name
        localizedReceivers.clear()
        var stage = "MODULE_SCOPE"
        val clock = SystemClock.elapsedRealtime()
        // A launch of a large APK spends most of its wall time inside this function on the guest
        // main thread. Without a per-stage heartbeat the management UI can only show one frozen
        // string and its timeout, which is indistinguishable from a hang. Every stage therefore
        // emits one PREPARE_STAGE line (with elapsed time) and, when a caller supplied a
        // progress callback, one progress message the control process can display.
        fun enter(next: String) {
            stage = next
            val elapsed = SystemClock.elapsedRealtime() - clock
            RuntimeLog.line("PREPARE_STAGE package=$name stage=$next elapsedMs=$elapsed")
            if (progress != null) runCatching { progress(next) }
        }
        try {
            // Core dispatch is installed at process startup, independently of module scope.
            val modulesSelected = purpose == LaunchPurpose.APPLICATION && store.list().any { acceptsModule(it, name) }
            RuntimeLog.line("MODULE_SCOPE package=$name modulesSelected=$modulesSelected")
            enter("PACKAGE_SETUP")
            info = packageInfo(record)
            val ai = info.applicationInfo!!
            runCatching { RuntimeLog.line("APK_SET_READY package=$name setId=${record.setId} parts=${record.files.size} splits=${ai.splitNames.orEmpty().joinToString()}") }
            val logicalProcess = GuestProcesses.initial(info, entry)
            check(expectedProcess == null || expectedProcess == logicalProcess) { "Restored guest process identity changed: expected=$expectedProcess declared=$logicalProcess" }
            ActivityProxyRegistry.validatePreparation(info, purpose, entry, logicalProcess)
            initialEntry = entry
            enter("PROCESS_QUERIES")
            GuestProcesses.activate(name, logicalProcess)
            providerMetadata.hostRemoteProvidersInProcess(logicalProcess)
            enter("APPLICATION_QUERY")
            GuestApplicationQueries.install()
            enter("SETTINGS_IDENTITY")
            GuestSettingsIdentity.install()
            enter("NOTIFICATION_QUERY")
            NotificationQueries.install()
            enter("WINDOW_IDENTITY")
            GuestWindowIdentity.install()
            RuntimeLog.line("GUEST_PROCESS package=$name default=${GuestProcesses.application(ai)} logical=$processName entry=$entry physical=${GuestProcesses.physicalProcessName} pid=${Process.myPid()}")
            enter("PACKAGE_RUNTIME")
            val assets = AssetManager::class.java.getDeclaredConstructor().newInstance()
            val add = AssetManager::class.java.getDeclaredMethod("addAssetPath", String::class.java)
            val cookies = ai.apkFiles().map { file ->
                val cookie = add.invoke(assets, file.path) as Int
                check(cookie > 0) { "无法加载资源：${file.name}" }
                cookie
            }
            check(cookies.distinct().size == cookies.size) { "重复的 APK 资源路径" }
            val legacySelected = purpose == LaunchPurpose.APPLICATION && store.list().any { r -> r.module?.let { it.family == InterfaceFamily.LEGACY && acceptsModule(r, name) } == true }
            resources = if (legacySelected) android.content.res.XResources(assets, host.resources.displayMetrics, host.resources.configuration, ai.sourceDir, name)
                else Resources(assets, host.resources.displayMetrics, host.resources.configuration)
            initialLoader = DexClassLoader(dexPath(ai, "guest"), File(ai.dataDir, "code_cache").apply { mkdirs() }.path, ai.nativeLibraryDir, bridgeLoader)
            enter("THREAD_CONTEXT")
            // LoadedApk sets this before creating Application; SPI lookup and new threads use it.
            val threadBinding = GuestThreadContext(Looper.getMainLooper().thread)
            threadContext = threadBinding
            threadBinding.bind(loader)
            runCatching { RuntimeLog.line("THREAD_CONTEXT_READY package=$name owner=guest-main loader=guest-dex lifetime=guest-process") }
            HostBridgeClassLoader.logPolicy(name, "application")
            RuntimeLog.line("NATIVE_SEARCH_PATH package=$name abi=${NativeBridge.processAbi()} directory=${ai.nativeLibraryDir}")
            val applicationContext = GuestApplicationContext(host, ai, loader, resources)
            context = applicationContext
            enter("STORAGE_VOLUMES")
            GuestStorageVolumes.install(File(ai.dataDir))
            enter("DOWNLOAD_ADAPTER")
            DownloadRuntime.install(host, context, record.setId, cookies)
            enter("NETWORK_POLICY")
            GuestNetworkPolicy.install(context)
            NetworkDiagnostics.install(host,ai)
            // OkHttp is what the guest's own download stacks use; the platform adapter above
            // cannot see it. Observation only, installed before any guest code runs.
            GuestHttpObserver.install(loader)
            installPackageHooks()
            enter("MODULE_CALLBACKS")
            if(purpose == LaunchPurpose.APPLICATION) loadModules(store.list(), name)
            else RuntimeLog.line("MODULE_SETTINGS_NO_CALLBACKS package=$name")
            // API 101 requires package-ready before Application creation, not after onCreate.
            val param = readyParam(name)
            modules.toList().forEach {
                if (it in modules) {
                    ModuleInitialization.run(modulePackages.getValue(it), it.javaClass.name, "onPackageReady") { it.onPackageReady(param) }
                    RuntimeLog.line("MODULE_CALLBACK_COMPLETE entry=${it.javaClass.name} callback=onPackageReady")
                }
            }
            enter("APPLICATION_CONSTRUCT")
            applicationRecord = GuestApplicationRecord.create(applicationContext, ai, loader, resources)
            val instance = loader.loadClass(ai.className ?: Application::class.java.name)
                .asSubclass(Application::class.java).getDeclaredConstructor().newInstance()
            context.bindApplication(instance)
            if(purpose == LaunchPurpose.MODULE_SETTINGS) SettingsShutdown.install(instance)
            enter("APPLICATION_ATTACH")
            // newApplication attaches before returning. Publish the real instance first so
            // guest attachBaseContext can already obtain its own Application from the base.
            Application::class.java.getDeclaredMethod("attach", Context::class.java).apply { isAccessible = true }
                .invoke(instance, context)
            RuntimeLog.line("APPLICATION_ATTACHED $name")
            GuestInstrumentation.observeCurrent("application-attached")
            enter("PROVIDERS_CREATE")
            installProviders()
            enter("APPLICATION_ON_CREATE")
            GuestInstrumentation.callApplicationOnCreate(application)
            ready = true
            // Started last, so its own startup cannot be mistaken for guest work. Diagnostics only.
            MainThreadWatchdog.start(name)
            enter("READY")
            RuntimeLog.line("PACKAGE_READY $name modulePackages=${frameworks.size} activeModernCallbacks=${modules.size} api100Entries=${api100Frameworks.size}")
        } catch (t: Throwable) {
            var original = t
            while (original is InvocationTargetException && original.targetException != null) original = original.targetException
            try { applicationRecord?.close() } catch (cleanup: Throwable) { original.addSuppressed(cleanup) }
            finally { applicationRecord = null }
            if (this::context.isInitialized) context.clearApplication()
            ready = false
            try { GuestBroadcasts.clearAll() } catch (cleanup: Throwable) { original.addSuppressed(cleanup) }
            try { SettingsShutdown.clear() } catch (cleanup: Throwable) { original.addSuppressed(cleanup) }
            try { GuestApplicationQueries.clear() } catch (cleanup: Throwable) { original.addSuppressed(cleanup) }
            try { GuestSettingsIdentity.clear() } catch (cleanup: Throwable) { original.addSuppressed(cleanup) }
            try { GuestInstrumentation.clearActivities() } catch (cleanup: Throwable) { original.addSuppressed(cleanup) }
            frameworks.forEach { framework ->
                try { framework.rollback() } catch (cleanup: Throwable) { original.addSuppressed(cleanup) }
            }
            api100Frameworks.forEach { try { it.rollback() } catch (cleanup: Throwable) { original.addSuppressed(cleanup) } }
            api100Frameworks.clear()
            moduleSplits.clear()
            localizedReceivers.clear()
            modulePackageContexts.clear()
            try { LegacyModules.clear() } catch (cleanup: Throwable) { original.addSuppressed(cleanup) }
            frameworks.clear(); modules.clear(); modulePackages.clear(); clearProviderState()
            try { DownloadRuntime.clear() } catch (cleanup: Throwable) { original.addSuppressed(cleanup) }
            try { GuestStorageVolumes.clear() } catch (cleanup: Throwable) { original.addSuppressed(cleanup) }
            try { GuestNetworkPolicy.clear() } catch (cleanup: Throwable) { original.addSuppressed(cleanup) }
            try { GuestWindowIdentity.clear() } catch (cleanup: Throwable) { original.addSuppressed(cleanup) }
            try { NotificationQueries.clear() } catch (cleanup: Throwable) { original.addSuppressed(cleanup) }
            try { GuestProcesses.clearQueries() } catch (cleanup: Throwable) { original.addSuppressed(cleanup) }
            try { threadContext?.close() } catch (cleanup: Throwable) { original.addSuppressed(cleanup) }
            finally { threadContext = null }
            try { artifactUse?.close() } catch (cleanup: Throwable) { original.addSuppressed(cleanup) }
            finally { artifactUse = null }
            RuntimeLog.line("APPLICATION_REFERENCES_CLEARED $name; guest restart required")
            RuntimeLog.error("PREPARE_FAILED $name stage=$stage", original)
            throw original
        }
    }
    /**
     * ART refuses DexClassLoader paths this process can still modify. Imports are stored read-only,
     * but a package file replaced by hand keeps its own mode; normalize it before the platform
     * reports a bare "Writable dex file" SecurityException.
     */
    private fun dexPath(ai: ApplicationInfo, role: String): String = ai.apkFiles().joinToString(File.pathSeparator) { file ->
        val path = file.path
        if (file.canWrite() && file.setReadOnly())
            RuntimeLog.line("DEX_FILE_READ_ONLY_REPAIRED role=$role path=$path writable=${file.canWrite()}")
        check(!file.canWrite()) { "$role APK 可写，系统会拒绝 DexClassLoader：$path" }
        path
    }
    private fun loadModules(records: List<PackageRecord>, target: String) {
        records.filter { acceptsModule(it, target) }.forEach { record ->
            val entryNames = record.module!!.entries.joinToString(",")
            val moduleInfo = ModuleInitialization.run(record.name, entryNames, "APK_SETUP") { appInfo(record) }
            if (record.module!!.family == InterfaceFamily.LEGACY) {
                moduleInfo.splitSourceDirs?.let { moduleSplits[File(moduleInfo.sourceDir).canonicalPath] = it.toList() }
            }
            val moduleParent = if (record.module!!.targetApi == 100) api100Loader else if (record.module.targetApi == 102) HostBridgeClassLoader(host.classLoader, true) else bridgeLoader
            val cl = ModuleInitialization.run(record.name, entryNames, "CLASS_LOADER") {
                DexClassLoader(dexPath(moduleInfo, "module:${record.name}"), File(moduleInfo.dataDir, "code_cache").apply { mkdirs() }.path, moduleInfo.nativeLibraryDir, moduleParent)
            }
            val moduleContext = ModuleInitialization.run(record.name, entryNames, "PACKAGE_CONTEXT") {
                val moduleAssets = AssetManager::class.java.getDeclaredConstructor().newInstance()
                val addAssetPath = AssetManager::class.java.getDeclaredMethod("addAssetPath", String::class.java)
                moduleInfo.apkFiles().forEach { apk ->
                    val cookie = addAssetPath.invoke(moduleAssets, apk.path) as Int
                    check(cookie > 0) { "无法加载模块资源：${apk.name}" }
                }
                GuestModuleContext(host, moduleInfo, cl,
                    Resources(moduleAssets, host.resources.displayMetrics, host.resources.configuration))
            }
            ModuleInitialization.run(record.name, entryNames, "PACKAGE_CONTEXT_REGISTER") {
                modulePackageContexts.register(moduleContext)
            }
            runCatching { RuntimeLog.line("MODULE_CONTEXT_BOUND package=${record.name} source=${moduleInfo.sourceDir} native=${moduleInfo.nativeLibraryDir} loader=${cl.javaClass.name}") }
            HostBridgeClassLoader.logPolicy(record.name, "module", record.module.targetApi)
            RuntimeLog.line("NATIVE_SEARCH_PATH package=${record.name} abi=${NativeBridge.processAbi()} directory=${moduleInfo.nativeLibraryDir}")
            val framework = ModuleFramework(moduleInfo)
            frameworks.add(framework)
            record.module!!.entries.forEach { entry ->
                if (record.module.targetApi == 100) {
                    val adapter = Api100Framework(api100Loader, moduleInfo)
                    api100Frameworks.add(adapter)
                    val type = ModuleInitialization.run(record.name, entry, "loadClass") { cl.loadClass(entry) }
                    adapter.load(type, target, processName, info.applicationInfo!!, loader)
                    RuntimeLog.line("MODULE_CALLBACK_COMPLETE package=${record.name} entry=$entry api=100 nativeAndMenu=unverified")
                    return@forEach
                }
                if (record.module.family == InterfaceFamily.LEGACY) {
                    val type = ModuleInitialization.run(record.name, entry, "loadClass") { cl.loadClass(entry) }
                    LegacyModules.load(type, moduleInfo.sourceDir, record.name)
                    RuntimeLog.line("MODULE_CALLBACK_COMPLETE package=${record.name} entry=$entry family=LEGACY declaredMin=${record.module.minApi} basicLevel=${LegacyMetadata.LEVEL} nativeAndMenu=unverified")
                    return@forEach
                }
                val module = ModuleInitialization.run(record.name, entry, "construct") {
                    cl.loadClass(entry).getDeclaredConstructor().newInstance() as XposedModule
                }
                val detached = java.util.concurrent.atomic.AtomicBoolean(false)
                ModuleInitialization.run(record.name, entry, "attachFramework") {
                    module.attachFramework(framework) { synchronized(modules) { detached.set(true); modules.remove(module) } }
                }
                ModuleInitialization.run(record.name, entry, "onModuleLoaded") { module.onModuleLoaded(object : ModuleLoadedParam {
                    override fun isSystemServer() = false
                    override fun getProcessName() = this@GuestRuntime.processName
                }) }
                if (!detached.get() && Build.VERSION.SDK_INT >= 29) ModuleInitialization.run(record.name, entry, "onPackageLoaded") { module.onPackageLoaded(readyParam(target)) }
                else if (!detached.get() && Build.VERSION.SDK_INT < 29 && module.javaClass.methods.any { it.name == "onPackageLoaded" && it.declaringClass == module.javaClass }) {
                    throw ModuleInitialization.failure(record.name, entry, "onPackageLoaded", UnsupportedOperationException("此模块依赖 Android 10+ 的 onPackageLoaded 回调；Android 9 尚不兼容"))
                }
                synchronized(modules) { if (!detached.get()) { modules.add(module); modulePackages[module] = record.name } }
                RuntimeLog.line("MODULE_CALLBACK_COMPLETE package=${record.name} version=${record.version} sha256=${record.sha256} setId=${record.setId} entry=$entry api=${record.module.targetApi} callbacks=${if (Build.VERSION.SDK_INT >= 29) "onModuleLoaded,onPackageLoaded" else "onModuleLoaded"} nativeAndMenu=unverified")
            }
        }
    }
    /** The single module-scope decision shared by ART hooks, resources and module callbacks. */
    private fun acceptsModule(record: PackageRecord, target: String): Boolean =
        record.module?.let { ModulePolicy.accepts(it, record.enabled, record.selected, target) } == true
    private fun readyParam(name: String) = object : PackageReadyParam {
        override fun getPackageName() = name
        override fun getApplicationInfo() = info.applicationInfo!!.snapshot()
        override fun isFirstPackage() = true
        override fun getDefaultClassLoader() = loader
        override fun getClassLoader() = loader
        override fun getAppComponentFactory() = AppComponentFactory()
    }
    private fun installPackageHooks() {
        val pmClass = host.packageManager.javaClass
        val records = PackageStore(host).list().associateBy { it.name }
        // FileProvider consults PackageManager by authority while initializing. Transport
        // registration alone cannot answer that query, because the APK is not system-installed.
        pmClass.declaredMethods.filter { it.name == "resolveContentProvider" || it.name == "resolveContentProviderAsUser" }.forEach { method ->
            HookEngine.builder(method).setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH).intercept { chain ->
                val authority = chain.args.firstOrNull() as? String
                // Preserve system behavior for non-guest authorities and explicit other-user queries.
                val user = if (method.name == "resolveContentProviderAsUser") chain.args.getOrNull(2) as? Int else null
                if (authority == null || !providerMetadata.contains(authority) || (user != null && user != Process.myUid() / 100000)) chain.proceed()
                else {
                    val flagArgument = chain.args.getOrNull(1)
                    val flags = when {
                        flagArgument is Number -> flagArgument.toLong()
                        Build.VERSION.SDK_INT >= 33 && flagArgument is PackageManager.ComponentInfoFlags -> flagArgument.value
                        else -> throw UnsupportedOperationException("Unsupported provider flag type: ${flagArgument?.javaClass}")
                    }
                    providerMetadata.resolve(authority, flags)
                }
            }
        }
        // ProviderInfo.loadXmlMetaData calls getXml; resource IDs belong to the guest APK.
        pmClass.declaredMethods.filter { it.name == "getXml" || it.name == "getResourcesForApplication" }.forEach { method ->
            HookEngine.builder(method).setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH).intercept { chain ->
                val first = chain.args.firstOrNull()
                val pkg = when (first) { is String -> first; is ApplicationInfo -> first.packageName; else -> null }
                if (pkg != active) chain.proceed()
                else if (method.name == "getResourcesForApplication") resources
                else {
                    try { resources.getXml((chain.args[1] as Number).toInt()) }
                    catch (_: Resources.NotFoundException) { null }
                }
            }
        }
        pmClass.declaredMethods.filter { it.name in setOf("getApplicationInfo", "getPackageInfo", "getActivityInfo", "getServiceInfo", "getProviderInfo", "getReceiverInfo", "getLaunchIntentForPackage") }.forEach { method ->
            HookEngine.builder(method).setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH).intercept { chain ->
                val first = chain.args.firstOrNull()
                val pkg = when (first) { is String -> first; is ComponentName -> first.packageName; else -> null }
                val record = records[pkg]
                if (record == null) chain.proceed() else when (method.name) {
                    "getApplicationInfo" -> if (pkg == active) checkNotNull(info.applicationInfo).snapshot() else appInfo(record)
                    "getPackageInfo" -> {
                        val raw=chain.args.getOrNull(1)
                        val flags=when { raw is Number -> raw.toLong(); Build.VERSION.SDK_INT>=33 && raw is PackageManager.PackageInfoFlags -> raw.value; else -> 0L }
                        PackageSnapshot.copy(if (pkg == active) info else packageInfo(record), flags) { permission -> host.checkSelfPermission(permission)==PackageManager.PERMISSION_GRANTED }
                    }
                    "getLaunchIntentForPackage" -> if (pkg == active) launchIntent() else null
                    else -> {
                        val name = (first as ComponentName).className
                        val parsed = if (pkg == active) info else packageInfo(record)
                        val component = when (method.name) {
                            "getActivityInfo" -> ActivityDeclarations.resolve(parsed.activities.orEmpty(), pkg!!, name)
                            "getServiceInfo" -> parsed.services?.find { it.name == name }
                            "getProviderInfo" -> {
                                val raw = chain.args.getOrNull(1)
                                val flags = when { raw is Number -> raw.toLong(); Build.VERSION.SDK_INT >= 33 && raw is PackageManager.ComponentInfoFlags -> raw.value; else -> 0L }
                                val registry = if (pkg == active) providerMetadata else ProviderMetadata(parsed.providers.orEmpty())
                                registry.resolveComponent(first, flags)
                            }
                            else -> parsed.receivers?.find { it.name == name }
                        }
                        component ?: throw PackageManager.NameNotFoundException(name)
                    }
                }
            }
        }
    }
    fun selectLaunchEntry(name: String, purpose: LaunchPurpose): String {
        val store=PackageStore(host)
        val entries=store.launchers(name,purpose)
        return store.selectedEntry(name, entries,purpose) ?: entries.singleOrNull()?.name
            ?: error(if(entries.isEmpty()) "APK 没有启用的可导出启动入口" else "存在多个启动入口，请在管理页选择")
    }
    fun launchIntent(): Intent {
        val chosen=initialEntry ?: selectLaunchEntry(info.packageName,launchPurpose)
        RuntimeLog.line("LAUNCH_ENTRY package=${info.packageName} component=$chosen")
        val settingsEntry=launchPurpose == LaunchPurpose.MODULE_SETTINGS && LauncherCatalog.inspect(info.applicationInfo!!.apkFiles(),info.activities.orEmpty(),resources,LauncherCatalog.MODULE_SETTINGS).entries.any { it.name==chosen }
        return Intent(Intent.ACTION_MAIN).addCategory(if(settingsEntry) LauncherCatalog.MODULE_SETTINGS else Intent.CATEGORY_LAUNCHER)
            .setComponent(ComponentName(info.packageName, chosen)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    @JvmOverloads
    fun originalIntent(intent: Intent, targetLoader: ClassLoader = loader): Intent {
        // ActivityThread assigns the proxy/host loader. It does not repair the extras
        // loader of our nested original Intent after that Intent is unparcelled.
        intent.setExtrasClassLoader(targetLoader)
        val original = intent.getParcelableExtra<Intent>(ORIGINAL) ?: intent
        original.setExtrasClassLoader(targetLoader)
        if (original !== intent && original.type == null) {
            intent.getStringExtra(RESOLVED_TYPE)?.let { original.setDataAndType(original.data, it) }
        }
        return original
    }
    fun routeActivity(intent: Intent): Intent = ActivityProxyRegistry.route(intent)
    internal fun canRouteBroadcastPendingIntent(intent: Intent): Boolean {
        val component = intent.component ?: return false
        if (component.packageName != active) return false
        if (intent.`package` != null && intent.`package` != component.packageName) return false
        val declaration = info.receivers.orEmpty().firstOrNull { it.name == component.className } ?: return false
        return declaration.enabled && declaration.applicationInfo.enabled
    }
    @JvmOverloads fun broadcast(intent: Intent, receiverPermission: String? = null): Boolean {
        val component = intent.component ?: return false
        if (component.packageName != active) return false
        val declaration = info.receivers.orEmpty().firstOrNull { it.name == component.className } ?: return true
        if (!declaration.enabled || !declaration.applicationInfo.enabled ||
            !GuestBroadcasts.hasPermission(host, receiverPermission)) return true
        // A manifest component's permission gate permits its own UID. This differs from
        // the required sender permission of a dynamically registered receiver.
        if (!GuestProcesses.isLocal(declaration, processName))
            if (localizedReceivers.add(declaration.name))
                RuntimeLog.line("RECEIVER_PROCESS_LOCALIZED ${declaration.name} declared=${GuestProcesses.component(declaration)} runtime=$processName")
        val receiver = loader.loadClass(declaration.name).getDeclaredConstructor().newInstance() as BroadcastReceiver
        receiver.onReceive(context, Intent(intent))
        RuntimeLog.line("RECEIVER_DELIVERED ${declaration.name}")
        return true
    }
    private fun installProviders() {
        installProviderRouting()
        providerMetadata.initializationCandidates().forEach { providerInfo ->
            if (!GuestProcesses.isLocal(providerInfo, processName)) {
                RuntimeLog.line("PROVIDER_DEFERRED ${providerInfo.name} process=${providerInfo.processName} authority=${providerInfo.authority}; single guest process will host on demand")
                return@forEach
            }
            providerForAccess(providerInfo)
        }
    }

    /** Attach on the guest main thread, like ActivityThread.installProvider, and share concurrent opens. */
    private fun providerForAccess(providerInfo: ProviderInfo): ContentProvider {
        val component = ComponentName(providerInfo.packageName, providerInfo.name)
        val (request, initializer) = synchronized(providerLock) {
            providers[component]?.let { return it }
            providerInitializations[component]?.let { it to false } ?: run {
                ProviderInitialization(providerEpoch).also { providerInitializations[component] = it } to true
            }
        }

        if (initializer) {
            val attach = Runnable {
                request.ownerThread = Thread.currentThread()
                try {
                    synchronized(providerLock) {
                        check(request.epoch == providerEpoch) { "Guest Provider initialization was abandoned" }
                    }
                    val provider = loader.loadClass(providerInfo.name).getDeclaredConstructor().newInstance() as ContentProvider
                    // The bound guest Application supplies the same guest identity to local and hosted providers.
                    val providerContext = application
                    RuntimeLog.line("PROVIDER_ATTACH ${providerInfo.name} process=${providerInfo.processName} context=${providerContext.javaClass.name}")
                    provider.attachInfo(providerContext, providerInfo)
                    synchronized(providerLock) {
                        check(request.epoch == providerEpoch) { "Guest Provider initialization was abandoned" }
                        providers[component] = provider
                    }
                    request.provider = provider
                    RuntimeLog.line("PROVIDER_ATTACHED ${providerInfo.name}")
                } catch (failure: Throwable) {
                    if (request.failure == null) request.failure = failure
                } finally {
                    synchronized(providerLock) {
                        if (providerInitializations[component] === request) providerInitializations.remove(component)
                    }
                    request.completed.countDown()
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) attach.run()
            else if (!providerMainHandler.post(attach)) {
                request.failure = IllegalStateException("Guest main looper rejected Provider initialization")
                synchronized(providerLock) { if (providerInitializations[component] === request) providerInitializations.remove(component) }
                request.completed.countDown()
            }
        } else if (Looper.myLooper() == Looper.getMainLooper()) {
            val reason = if (request.ownerThread === Thread.currentThread()) "recursive" else "already queued"
            throw IllegalStateException("Guest Provider initialization is $reason: ${providerInfo.name}")
        }

        val completed = try { request.completed.await(15, TimeUnit.SECONDS) }
        catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("Guest Provider initialization was interrupted: ${providerInfo.name}", interrupted)
        }
        if (!completed)
            throw IllegalStateException("Guest Provider initialization timed out: ${providerInfo.name}")
        request.failure?.let { throw IllegalStateException("Guest Provider initialization failed: ${providerInfo.name} (${it.javaClass.name})", it) }
        return request.provider ?: synchronized(providerLock) { providers[component] }
            ?: throw IllegalStateException("Guest Provider initialization completed without a provider: ${providerInfo.name}")
    }

    private fun clearProviderState() {
        synchronized(providerLock) {
            providerEpoch++
            providers.clear()
            providerInitializations.values.forEach { request ->
                if (request.failure == null) request.failure = IllegalStateException("Guest process initialization was abandoned")
                request.completed.countDown()
            }
            providerInitializations.clear()
        }
    }

    private fun installProviderRouting() {
        val resolver = context.contentResolver.javaClass
        resolver.declaredMethods.filter { it.name in setOf("acquireProvider", "acquireExistingProvider", "acquireUnstableProvider") }.forEach { method ->
            HookEngine.builder(method).setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH).intercept { chain ->
                val authority = chain.args.filterIsInstance<String>().lastOrNull()
                if (authority == null || !providerMetadata.contains(authority)) return@intercept chain.proceed()
                val declaration = providerMetadata.forAccess(authority, processName) ?: return@intercept null
                val provider = providerForAccess(declaration)
                ContentProvider::class.java.getDeclaredMethod("getIContentProvider").apply { isAccessible = true }.invoke(provider)
            }
        }
        resolver.declaredMethods.filter { it.name in setOf("releaseProvider", "releaseUnstableProvider") }.forEach { method ->
            HookEngine.builder(method).setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH).intercept { chain ->
                val ours = synchronized(providerLock) {
                    providers.values.any { ContentProvider::class.java.getDeclaredMethod("getIContentProvider").apply { isAccessible = true }.invoke(it) === chain.args.firstOrNull() }
                }
                if (ours) true else chain.proceed()
            }
        }
    }
}
