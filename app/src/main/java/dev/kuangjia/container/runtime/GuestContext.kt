package dev.kuangjia.container.runtime

import android.app.Application
import android.content.*
import android.content.pm.ApplicationInfo
import android.content.res.AssetManager
import android.content.res.Configuration
import android.content.res.Resources
import android.database.sqlite.SQLiteDatabase
import android.database.DatabaseErrorHandler
import android.os.Bundle
import android.view.LayoutInflater
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

open class GuestContext(base: Context, private val info: ApplicationInfo, private val loader: ClassLoader,
                   private val guestResources: Resources) : ContextWrapper(base) {
    @Volatile private var application: Application? = null
    private val themeLock = Any()
    private var themeResource = info.theme
    private var guestTheme: Resources.Theme? = null
    private val notifications by lazy { GuestNotifications.manager(this) }
    // Application-level code (toast styles, dialog builders, SDKs) resolves layouts through this
    // context. Falling through to the host ContextImpl would inflate guest resource IDs against
    // the container's table, which fails with Resources$NotFoundException.
    private val inflater by lazy { LayoutInflater.from(baseContext).cloneInContext(this) }

    override fun getSystemService(name: String): Any? = when (name) {
        LAYOUT_INFLATER_SERVICE -> inflater
        NOTIFICATION_SERVICE -> notifications
        else -> super.getSystemService(name)
    }

    // ContextWrapper delegates themes to its base. That base still owns host assets,
    // so XML attributes would otherwise be resolved in a different resource table.
    override fun getTheme(): Resources.Theme = synchronized(themeLock) {
        guestTheme ?: run {
            themeResource = selectTheme(themeResource, info.targetSdkVersion)
            initializeTheme()
        }
    }
    override fun setTheme(resid: Int) {
        synchronized(themeLock) {
            if (themeResource != resid) {
                themeResource = resid
                initializeTheme()
            }
        }
    }
    private fun initializeTheme(): Resources.Theme {
        val first = guestTheme == null
        val theme = guestTheme ?: guestResources.newTheme().also { guestTheme = it }
        theme.applyStyle(themeResource, true)
        if (first) runCatching {
            RuntimeLog.line("THEME_INITIALIZED package=${info.packageName} context=${javaClass.name} " +
                "style=0x${themeResource.toString(16)} resources=${guestResources.javaClass.name} " +
                "sameResources=${theme.resources === guestResources}")
        }
        return theme
    }
    companion object {
        // Resources.selectDefaultTheme semantics, expressed with public style IDs.
        // targetSdk (including old APKs) determines the default, not the host SDK.
        internal fun selectTheme(declared: Int, targetSdk: Int): Int = if (declared != 0) declared else when {
            targetSdk < 11 -> android.R.style.Theme
            targetSdk < 14 -> android.R.style.Theme_Holo
            targetSdk < 24 -> android.R.style.Theme_DeviceDefault
            else -> android.R.style.Theme_DeviceDefault_Light_DarkActionBar
        }
    }
    open fun bindApplication(instance: Application) {
        check(application == null) { "Guest Application has already been registered" }
        application = instance
    }
    internal open fun currentApplicationOrNull(): Application? = application
    open fun clearApplication() { application = null }
    private fun directory(name: String) = File(info.dataDir, name).apply { mkdirs() }
    /** One root for every guest external tree; paths below it stay inside the guest data directory. */
    private fun external(name: String) = directory("external/$name")
    override fun getPackageName() = info.packageName
    override fun getApplicationInfo() = info
    // Isolated splits are rejected on import. Non-isolated splits share this guest context.
    override fun createContextForSplit(splitName: String): Context = this
    override fun getPackageCodePath() = info.sourceDir
    override fun getPackageResourcePath() = info.publicSourceDir
    override fun getClassLoader() = loader
    override fun getResources() = guestResources
    override fun getAssets(): AssetManager = guestResources.assets
    override fun getApplicationContext(): Context = checkNotNull(currentApplicationOrNull()) { "Guest Application is not registered in the current lifecycle state" }
    override fun getDataDir() = File(info.dataDir)
    override fun getFilesDir() = directory("files")
    override fun getCacheDir() = directory("cache")
    override fun getCodeCacheDir() = directory("code_cache")
    override fun getNoBackupFilesDir() = directory("no_backup")
    // Platform parity: the type argument may be a nested relative path ("download/voice"), and an
    // external directory that cannot be created is reported as null, not as an exception.
    override fun getExternalFilesDir(type: String?): File? = GuestStorage.ensureDirectory(external("files"), type)
    override fun getExternalFilesDirs(type: String?): Array<File>? = getExternalFilesDir(type)?.let { arrayOf(it) }
    override fun getExternalCacheDir(): File? = external("cache")
    override fun getExternalCacheDirs(): Array<File>? = getExternalCacheDir()?.let { arrayOf(it) }
    // These two returned the host application's OBB/media trees before: a guest that resolved
    // getObbDir() wrote into another package's directory and could never read it back consistently.
    override fun getObbDir(): File = external("obb")
    override fun getObbDirs(): Array<File> = arrayOf(obbDir)
    override fun getExternalMediaDirs(): Array<File>? = external("media").let { if (it.isDirectory || it.mkdirs()) arrayOf(it) else null }
    override fun getDir(name: String, mode: Int): File =
        GuestStorage.resolve(File(info.dataDir), "app_$name").apply { mkdirs() }
    override fun getFileStreamPath(name: String): File = GuestStorage.resolve(filesDir, name)
    override fun openFileInput(name: String) = storage("openFileInput") { FileInputStream(getFileStreamPath(name)) }
    override fun openFileOutput(name: String, mode: Int) = storage("openFileOutput") { FileOutputStream(getFileStreamPath(name), mode and MODE_APPEND != 0) }
    private fun <T> storage(operation: String, action: () -> T): T = try { action() } catch(t: Throwable) {
        RuntimeLog.line("STORAGE_FAILURE package=${info.packageName} operation=$operation type=${t.javaClass.name}"); throw t
    }
    override fun deleteFile(name: String) = getFileStreamPath(name).delete()
    override fun fileList(): Array<String> = filesDir.list() ?: emptyArray()
    private fun databasePath(name: String, operation: String, createParent: Boolean): File {
        val file = DatabasePaths.resolve(dataDir, name, operation)
        if (createParent) {
            val parent = file.parentFile!!
            check(parent.isDirectory || parent.mkdirs() || parent.isDirectory) { "$operation: cannot create database parent" }
        }
        return file
    }
    override fun getDatabasePath(name: String): File = databasePath(name, "getDatabasePath", true)
    override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?): SQLiteDatabase =
        openOrCreateDatabase(name, mode, factory, null)
    override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?, errorHandler: DatabaseErrorHandler?): SQLiteDatabase {
        val supported = MODE_ENABLE_WRITE_AHEAD_LOGGING or MODE_NO_LOCALIZED_COLLATORS
        require(mode and supported.inv() == 0) { "openOrCreateDatabase: unsupported database mode $mode" }
        val path = databasePath(name, "openOrCreateDatabase", true)
        var flags = SQLiteDatabase.CREATE_IF_NECESSARY
        if (mode and MODE_ENABLE_WRITE_AHEAD_LOGGING != 0) flags = flags or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING
        if (mode and MODE_NO_LOCALIZED_COLLATORS != 0) flags = flags or SQLiteDatabase.NO_LOCALIZED_COLLATORS
        return SQLiteDatabase.openDatabase(path.path, factory, flags, errorHandler)
    }
    override fun deleteDatabase(name: String) = SQLiteDatabase.deleteDatabase(databasePath(name, "deleteDatabase", false))
    override fun databaseList(): Array<String> {
        val parent = databasePath(".directory-check", "databaseList", false).parentFile!!
        return parent.list() ?: emptyArray()
    }
    // Hidden-API setup is required; unsupported cache/lock layouts fail visibly.
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
        val file = PreferenceFiles.resolve(dataDir, name)
        check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs() || file.parentFile!!.isDirectory) { "Cannot create preferences directory" }
        val settings = GuestRuntime.launchPurpose == dev.kuangjia.container.store.LaunchPurpose.MODULE_SETTINGS
        // Legacy shared prefs remain private inside this container; never chmod files.
        val effective = if(settings && info.metaData?.getBoolean("xposedsharedprefs",false) == true) mode and (MODE_WORLD_READABLE or MODE_WORLD_WRITEABLE).inv() else mode
        return PreferenceFiles.open(baseContext, file, effective, settings)
    }
    override fun deleteSharedPreferences(name: String): Boolean = PreferenceFiles.delete(baseContext, dataDir, name)
    override fun moveSharedPreferencesFrom(sourceContext: Context, name: String): Boolean {
        // Applications and theme wrappers around the *same guest* are valid sources.
        // A host Context/unknown storage root must never resolve a same-named host file.
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Context, Boolean>())
        var source = sourceContext
        while (source !is GuestContext && source is ContextWrapper && seen.add(source)) source = source.baseContext
        if (source !is GuestContext || source.packageName != packageName) return false
        return PreferenceFiles.move(source.baseContext, source.dataDir, baseContext, dataDir, name)
    }
    override fun startActivity(intent: Intent) = startActivity(intent, null)
    override fun startActivity(intent: Intent, options: Bundle?) = baseContext.startActivity(GuestRuntime.routeActivity(intent), options)
    override fun startService(service: Intent): ComponentName? = GuestServices.start(baseContext, service, false)
    override fun startForegroundService(service: Intent): ComponentName? = GuestServices.start(baseContext, service, true)
    override fun stopService(service: Intent): Boolean = GuestServices.stop(baseContext, service)
    override fun bindService(service: Intent, connection: ServiceConnection, flags: Int) =
        GuestServices.submit(service, "BIND", { it }, { baseContext.bindService(it.envelope, connection, flags) },
            { baseContext.bindService(service, connection, flags) }, notFound = false)
    @android.annotation.TargetApi(29)
    override fun bindService(service: Intent, flags: Int, executor: java.util.concurrent.Executor, connection: ServiceConnection) =
        GuestServices.submit(service, "BIND_EXECUTOR", { it }, { baseContext.bindService(it.envelope, flags, executor, connection) },
            { baseContext.bindService(service, flags, executor, connection) }, notFound = false)
    @android.annotation.TargetApi(34)
    override fun bindService(service: Intent, connection: ServiceConnection, flags: Context.BindServiceFlags) =
        GuestServices.submit(service, "BIND_FLAGS", { it }, { baseContext.bindService(it.envelope, connection, flags) },
            { baseContext.bindService(service, connection, flags) }, notFound = false)
    @android.annotation.TargetApi(34)
    override fun bindService(service: Intent, flags: Context.BindServiceFlags, executor: java.util.concurrent.Executor, connection: ServiceConnection) =
        GuestServices.submit(service, "BIND_FLAGS_EXECUTOR", { it }, { baseContext.bindService(it.envelope, flags, executor, connection) },
            { baseContext.bindService(service, flags, executor, connection) }, notFound = false)
    override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter): Intent? =
        registerReceiver(receiver, filter, null, null, 0)
    override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, flags: Int): Intent? =
        registerReceiver(receiver, filter, null, null, flags)
    override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, broadcastPermission: String?, scheduler: android.os.Handler?): Intent? =
        registerReceiver(receiver, filter, broadcastPermission, scheduler, 0)
    override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, broadcastPermission: String?, scheduler: android.os.Handler?, flags: Int): Intent? {
        val effective = ReceiverFlags.normalize(flags, android.os.Build.VERSION.SDK_INT)
        if (effective != flags) runCatching { RuntimeLog.line("RECEIVER_FLAGS_COMPAT package=${info.packageName} receiver=${receiver?.javaClass?.name} flags=$flags effective=$effective") }
        return GuestBroadcasts.register(this, baseContext, info.packageName, receiver, filter, broadcastPermission, scheduler, effective)
    }
    override fun unregisterReceiver(receiver: BroadcastReceiver?) = GuestBroadcasts.unregister(this, baseContext, receiver)
    override fun sendBroadcast(intent: Intent) {
        if (GuestRuntime.broadcast(intent)) return
        if (GuestBroadcasts.deliver(this, info.packageName, intent, null)) return
        baseContext.sendBroadcast(intent)
    }
    override fun sendBroadcast(intent: Intent, receiverPermission: String?) {
        if (GuestRuntime.broadcast(intent, receiverPermission)) return
        if (GuestBroadcasts.deliver(this, info.packageName, intent, receiverPermission)) return
        baseContext.sendBroadcast(intent, receiverPermission)
    }
    override fun createConfigurationContext(overrideConfiguration: Configuration): Context {
        val platformContext = baseContext.createConfigurationContext(overrideConfiguration)
        val platformResources = platformContext.resources
        val configuredResources = if (guestResources is android.content.res.XResources) {
            android.content.res.XResources(guestResources.assets, platformResources.displayMetrics,
                platformResources.configuration, info.sourceDir, info.packageName)
        } else {
            Resources(guestResources.assets, platformResources.displayMetrics, platformResources.configuration)
        }
        return newConfigurationContext(configuredResources)
    }
    protected open fun newConfigurationContext(resources: Resources): GuestContext =
        GuestContext(this, info, loader, resources).also { configured ->
            currentApplicationOrNull()?.let(configured::bindApplication)
        }
    override fun createPackageContext(packageName: String, flags: Int): Context {
        if (packageName == info.packageName) return this
        return GuestRuntime.modulePackageContexts.find(packageName) ?: super.createPackageContext(packageName, flags)
    }
}
