package dev.kuangjia.container

import android.app.*
import android.content.*
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import dev.kuangjia.container.runtime.*
import dev.kuangjia.container.store.*
import java.io.File
import java.util.concurrent.Executors

data class ManagerItem(val record: PackageRecord, val title: String, val icon: Drawable?, val entry: String)
data class EntryChoice(val name: String, val labels: List<String>, val components: List<String>, val purpose: LaunchPurpose = LaunchPurpose.APPLICATION)

/** Owns operations across Activity recreation. Never retains an Activity or a View. */
class ManagerModel(app: Application) : AndroidViewModel(app) {
    private companion object {
        /**
         * The first launch of a large engine inflates its whole `lib/<abi>` set before the guest
         * Application exists: com.hypergryph.endfield 1.6.4 extracts 549 MB libil2cpp plus 30 MB
         * libunity on that path. A 30 s budget reported a false "启动超时" while extraction was
         * still running healthily, so the wait covers the real work; the extraction itself logs
         * NATIVE_EXTRACT with byte counts and elapsed time.
         */
        const val PREPARE_TIMEOUT_MS = 180_000L
    }
    private val context = app
    private val store = PackageStore(app)
    private val worker = Executors.newSingleThreadExecutor()
    private val detailWorker = Executors.newSingleThreadExecutor()
    private val itemDetails = ManagerItemDetails(app)
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var cleared = false
    @Volatile private var inventoryGeneration = 0L
    private var connection: ServiceConnection? = null
    private var finishLaunch: ((String?) -> Unit)? = null
    val changed = MutableLiveData(0)
    var items = emptyList<ManagerItem>(); private set
    private var itemsLoaded = false
    private var itemsFailed = false
    internal val inventory: HomeInventory get() = HomeInventory.from(items.map { it.record }, itemsLoaded, itemsFailed)
    internal var runState = ManagerRunState(); private set
    private var exitRefreshPending = false
    var busy = false; private set
    var message = ""; private set
    var page = ManagerPage.HOME
    var sampleInput = false
    var choice: EntryChoice? = null
    var pendingStart: Intent? = null; private set
    var detail: String? = null; private set
    var detailTitle = "诊断日志"; private set
    var history = emptyList<String>(); private set
    var showHistory = false
    var exportText: String? = null
    internal val searches = mapOf(ManagerPage.APPS to ManagerSearch(), ManagerPage.MODULES to ManagerSearch())
    val scrollStates = mutableMapOf<ManagerPage, Parcelable?>()
    fun notifyUi() { if (!cleared) changed.value = (changed.value ?: 0) + 1 }
    private fun post(action: () -> Unit) { main.post { if (!cleared) action() } }
    private fun readItems(): List<ManagerItem> = store.list().map { record ->
        val entry = if (record.module != null) "已选择 ${record.selected.size} 个应用 · ${if (record.module.family == InterfaceFamily.LEGACY) "Legacy 最低 ${record.module.minApi}" else "API ${record.module.targetApi}"}"
            else "启动时检查入口"
        ManagerItem(record,record.label,null,entry)
    }
    private fun publishItems(rows: List<ManagerItem>) {
        val previous=items.associateBy { it.record.name }
        items=rows.map { row ->
            previous[row.record.name]?.takeIf { it.record.setId==row.record.setId && it.record.apk==row.record.apk }
                ?.let { old -> row.copy(title=old.title,icon=old.icon,entry=if(row.record.module==null) old.entry else row.entry) } ?: row
        }
        itemsLoaded=true; itemsFailed=false
    }
    private fun loadItemDetails() {
        val generation=inventoryGeneration
        val records=items.map { it.record }
        detailWorker.execute {
            if(cleared || generation!=inventoryGeneration) return@execute
            itemDetails.retain(records)
            for(record in records) {
                if(cleared || generation!=inventoryGeneration) return@execute
                val details=runCatching { itemDetails.read(record) }.getOrElse {
                    ManagerItemDetails.Value(record.label,null,"入口信息读取失败：${it.message}")
                }
                post {
                    if(generation!=inventoryGeneration) return@post
                    val index=items.indexOfFirst { it.record.name==record.name && it.record.setId==record.setId && it.record.apk==record.apk }
                    if(index<0) return@post
                    val current=items[index]
                    val updated=current.copy(title=details.title,icon=details.icon,entry=details.entry.takeIf { current.record.module==null } ?: current.entry)
                    if(updated!=current) {
                        items=items.toMutableList().apply { set(index,updated) }
                        notifyUi()
                    }
                }
            }
        }
    }
    internal val installedApps = InstalledAppSelection()
    private fun operation(text: String, reload: Boolean = true, finished: ((Result<String>) -> Unit)? = null, action: () -> String) {
        if (busy || cleared) return
        if (reload) inventoryGeneration++ // Discard display work belonging to the previous index.
        busy=true; message=text; notifyUi()
        worker.execute {
            var inventoryReadFailed=false
            val result=runCatching {
                val text=action()
                val rows=if(reload) try { readItems() } catch(failure: Throwable) { inventoryReadFailed=true; throw failure } else null
                text to rows
            }
            post {
                busy=false
                result.onSuccess { (text,rows) -> message=text; if(rows!=null) publishItems(rows) }
                    .onFailure { RuntimeLog.error("CONTROL_FAILED",it); message="操作失败：${it.message}"; if(inventoryReadFailed) itemsFailed=true }
                finished?.invoke(result.map { it.first })
                notifyUi()
                if(result.getOrNull()?.second!=null) loadItemDetails()
                refreshExitInfo()
            }
        }
    }
    fun refresh() = operation("正在读取…", true) { "" }
    fun ensureLoaded() { if(!itemsLoaded && !busy) refresh() }
    fun refreshExitInfo() {
        if(cleared || exitRefreshPending) return
        exitRefreshPending=true
        worker.execute {
            runCatching { LaunchSessions.refreshLatest(context) }.onFailure { RuntimeLog.error("EXIT_REFRESH_FAILED",it) }
            val state = readRunState()
            post { exitRefreshPending=false; if(runState != state) { runState=state; notifyUi() } }
        }
    }
    private fun readRunState(): ManagerRunState = try {
        val processes = context.getSystemService(ActivityManager::class.java).runningAppProcesses?.map {
            HomeProcess(it.pid, it.uid, it.processName)
        }
        val session = runCatching { LaunchSessions.readLatestSnapshot(context) }
            .onFailure { RuntimeLog.line("HOME_SESSION_UNAVAILABLE type=${it.javaClass.name}") }.getOrNull()
        ManagerRunState.observe(processes, Process.myUid(), "${context.packageName}:guest", session)
    } catch (failure: Exception) {
        RuntimeLog.line("HOME_PROCESS_UNAVAILABLE type=${failure.javaClass.name}")
        ManagerRunState()
    }
    fun importApks(uris: List<Uri>) = importSource {
        require(uris.size in 1..ApkSet.MAX_PARTS) { "每次最多选择 ${ApkSet.MAX_PARTS} 个 APK 或一个归档" }
        require(uris.distinct().size == uris.size) { "重复选择了同一文件" }
        ImportSource(uris.map { uri -> { context.contentResolver.openInputStream(uri) ?: error("无法读取所选安装包或归档") } },
            progress = { status -> post { message = status; notifyUi() } })
    }
    private fun importSource(open: () -> ImportSource) = operation("正在读取、解包并校验安装包…") {
        val record = store.importSet(open(), ::stopGuest)
        val cleanup = store.lastImportCleanup + cleanupStoppedArtifacts()
        post { page=ManagerPage.imported(record.module!=null) }
        "已导入 ${record.name}（${record.files.size} 个 APK）" + (if(record.module!=null) "；请检查开关和作用域" else "") +
            "；" + cleanup.summary()
    }
    internal fun showInstalledApps() {
        if (busy || cleared) return
        val token = installedApps.open()
        loadInstalledApps(token)
    }
    internal fun refreshInstalledApps() {
        if (busy || cleared || !installedApps.isOpen) return
        loadInstalledApps(installedApps.refresh())
    }
    private fun loadInstalledApps(token: Long) {
        operation("正在读取已安装应用…", false, { result ->
            if (result.isFailure) installedApps.finish(token, Result.failure(result.exceptionOrNull()!!))
        }) {
            val rows = InstalledApks.list(context)
            post { installedApps.finish(token, Result.success(rows)) }
            ""
        }
    }
    internal fun closeInstalledApps() { installedApps.close(); notifyUi() }
    internal fun filterInstalledApps(query: String, showSystem: Boolean) {
        installedApps.query = query; installedApps.showSystem = showSystem; notifyUi()
    }
    internal fun importInstalledApk(selected: InstalledApk) {
        if (busy || cleared || !installedApps.isOpen || installedApps.loading || !selected.supported) return
        // Publish the closed picker together with operation's busy state before any APK I/O.
        installedApps.close()
        importSource { InstalledApks.open(context, selected) }
    }
    fun configure(record: PackageRecord, enabled: Boolean, selected: Set<String>) = operation("正在保存模块设置…") {
        stopGuest(); store.configure(record.name,enabled,selected); "模块设置已保存，重启目标应用生效"
    }
    fun remove(record: PackageRecord) = operation("正在卸载…") { stopGuest(); store.remove(record.name); "已卸载 ${record.name}" }
    fun stop() = operation("正在停止应用…",false) { stopGuest(); "运行中的应用已停止" }
    fun cleanOldApks() = operation("正在清理旧版本文件…", false) {
        stopGuest()
        cleanupStoppedArtifacts().summary()
    }
    private fun cleanupStoppedArtifacts(): ArtifactCleanup = try {
        val processes = context.getSystemService(ActivityManager::class.java).runningAppProcesses
            ?: error("无法确认运行进程，未清理")
        check(processes.none { it.processName == "${context.packageName}:guest" && it.uid == Process.myUid() }) {
            "应用进程仍在运行，未清理"
        }
        store.cleanupArtifacts()
    } catch (failure: Exception) {
        RuntimeLog.error("APK_CLEANUP_FAILED", failure)
        ArtifactCleanup(failures = listOf(failure.message ?: failure.javaClass.simpleName))
    }
    fun diagnostics(id: String? = null) = operation("正在读取诊断…",false) {
        LaunchSessions.refreshLatest(context)
        val report=if(id==null) LaunchSessions.latest(context) else LaunchSessions.report(context,id)
        post { detailTitle=if(id==null) "最近一次诊断" else "历史诊断"; detail=report }
        ""
    }
    fun histories() = operation("正在读取历史…",false) {
        val sessions=LaunchSessions.history(context)
        post { history=sessions; showHistory=true }; ""
    }
    fun clearHistories() = operation("正在清理历史会话…",false) {
        val result=LaunchSessions.clearHistory(context)
        val remaining=LaunchSessions.history(context)
        post { history=remaining; showHistory=false }
        result.summary()
    }
    fun closeDetail() { detail=null; notifyUi() }
    fun export(uri: Uri) {
        val text=exportText ?: run { message="导出内容已失效，请重新打开诊断"; notifyUi(); return }
        operation("正在导出…",false) {
            (context.contentResolver.openOutputStream(uri) ?: error("无法写入文件")).bufferedWriter().use { it.write(text) }
            post { exportText=null }; "完整诊断已导出"
        }
    }
    /** The guest process hosts one prepared identity; only a matching session may be reused. */
    private fun sameGuestRunning(name: String, purpose: LaunchPurpose, entry: String): Boolean {
        if(purpose!=LaunchPurpose.APPLICATION) return false
        val latest = runCatching { LaunchSessions.readLatestSnapshot(context) }.getOrNull() ?: return false
        val alive = context.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty()
            .any { it.processName == "${context.packageName}:guest" && it.uid == Process.myUid() && it.pid == latest.pid }
        return alive && latest.packageName == name && latest.purpose == LaunchPurpose.APPLICATION &&
            latest.entry == entry && latest.runtimeId == store.runtimeId(name)
    }
    private fun stopGuest() {
        val targets=context.getSystemService(ActivityManager::class.java).runningAppProcesses.orEmpty()
            .filter { it.processName=="${context.packageName}:guest" && it.uid==Process.myUid() }
        if(targets.isNotEmpty() && LaunchSessions.requiresSettingsFlush(context)) quiesceGuest(targets.map { it.pid })
        LaunchSessions.requestedStop(context,targets.map { it.pid }); targets.forEach { Process.killProcess(it.pid) }
        val deadline=SystemClock.elapsedRealtime()+5000
        while(targets.any { File("/proc/${it.pid}").exists() } && SystemClock.elapsedRealtime()<deadline) Thread.sleep(50)
        check(targets.none { File("/proc/${it.pid}").exists() }) { "应用进程尚未停止，未修改安装包" }
        DownloadRuntime.cancelStoppedSession(context)
    }
    /** Worker waits while main delivers Binder ACK; never kill on timeout or a mismatched PID. */
    private fun quiesceGuest(pids: List<Int>) {
        val latch=java.util.concurrent.CountDownLatch(1)
        val error=java.util.concurrent.atomic.AtomicReference<String?>("未收到配置保存确认")
        val complete=java.util.concurrent.atomic.AtomicBoolean(false)
        val reply=Messenger(object: Handler(Looper.getMainLooper()) {
            override fun handleMessage(msg: Message) {
                if(!complete.compareAndSet(false,true)) return
                error.set(if(msg.what==GuestService.QUIESCE && msg.data.getBoolean("ok") && msg.data.getInt("pid") in pids) null else msg.data.getString("error") ?: "运行进程已变化；切换已中止")
                latch.countDown()
            }
        })
        val binding=object: ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if(complete.get()) return
                try { Messenger(binder).send(Message.obtain().apply { what=GuestService.QUIESCE; replyTo=reply }) }
                catch(t: Throwable) { error.set(t.toString()); complete.set(true); latch.countDown() }
            }
            override fun onServiceDisconnected(name: ComponentName) { error.set("保存确认前进程断开，切换已中止"); complete.set(true); latch.countDown() }
            override fun onNullBinding(name: ComponentName) { error.set("无法确认配置写入"); complete.set(true); latch.countDown() }
        }
        var bound=false
        try {
            bound=context.bindService(Intent(context,GuestService::class.java),binding,Context.BIND_AUTO_CREATE)
            check(bound) { "无法等待模块设置保存；切换已中止" }
            check(latch.await(10,java.util.concurrent.TimeUnit.SECONDS)) { "等待配置保存超时；未停止进程" }
            check(error.get()==null) { error.get().orEmpty() }
        } finally { complete.set(true); if(bound) context.unbindService(binding) }
    }
    fun launch(name: String, choose: Boolean = false, component: String? = null, purpose: LaunchPurpose = LaunchPurpose.APPLICATION) {
        if(busy || cleared) return
        busy=true; message="正在准备启动…"; notifyUi()
        worker.execute {
            try {
                val entries=store.launchers(name,purpose); check(entries.isNotEmpty()) { "没有启用的可导出入口（模块设置或桌面）" }
                val selected=component ?: if(choose) null else store.selectedEntry(name,entries,purpose) ?: entries.singleOrNull()?.name
                if(selected==null) post { busy=false; message="请选择启动入口"; choice=EntryChoice(name,entries.map { "${it.label}\n${it.name}" },entries.map { it.name },purpose); notifyUi() }
                else {
                    check(entries.any { it.name==selected }) { "入口已失效" }
                    store.selectEntry(name,selected,purpose)
                    // Same app, same purpose, live process: GuestRuntime.prepare returns early and
                    // the parsed APK/native state stays warm. Killing here made every launch cold.
                    if (!sameGuestRunning(name, purpose, selected)) stopGuest()
                    val session=LaunchSessions.begin(context,name,selected,purpose)
                    post { bind(name,session,purpose,selected) }
                }
            } catch(t: Throwable) { post { busy=false; message="启动失败：${t.message}"; notifyUi() } }
        }
    }
    private fun bind(name: String, session: String, purpose: LaunchPurpose, entry: String) {
        val sample=sampleInput; sampleInput=false
        var complete=false
        lateinit var timeout: Runnable
        fun finish(error: String?) {
            if(complete) return
            complete=true; main.removeCallbacks(timeout)
            connection?.let { runCatching { context.unbindService(it) } }; connection=null
            finishLaunch=null; pendingStart=null; busy=false
            message=error ?: "启动请求已提交，请以游戏实际画面为准"; notifyUi()
        }
        timeout=Runnable { finish("启动超时，请停止应用并查看诊断") }; finishLaunch=::finish
        // An absolute deadline cannot distinguish a slow first extraction from a hang. The timer
        // is rearmed on every guest stage, so it only fires after the guest has gone silent.
        fun rearm() { main.removeCallbacks(timeout); main.postDelayed(timeout, PREPARE_TIMEOUT_MS) }
        val reply=Messenger(object: Handler(Looper.getMainLooper()) {
            override fun handleMessage(msg: Message) {
                if(complete || cleared) return
                if(msg.what==GuestService.PROGRESS) {
                    // Progress never completes the launch; the final reply carries the Intent.
                    val stage=msg.data.getString("stage").orEmpty()
                    if(stage.isNotEmpty()) { message="正在准备：${stageLabel(stage)}"; rearm(); notifyUi() }
                    return
                }
                val intent=msg.data.getParcelable<Intent>("intent")
                if(msg.data.getBoolean("ok") && intent!=null) { pendingStart=intent; notifyUi() }
                else finish(msg.data.getString("error") ?: "启动失败")
            }
        })
        connection=object: ServiceConnection {
            override fun onServiceConnected(component: ComponentName, binder: IBinder) {
                if(complete || cleared) return
                runCatching {
                    LaunchSessions.attach(context,session,binder)
                    Messenger(binder).send(Message.obtain().apply { what=GuestService.PREPARE; replyTo=reply; data=Bundle().apply {
                        putString("package",name); putString("session",session); putBoolean("sampleInput",sample)
                        putString("purpose",purpose.name)
                        putString("entry",entry)
                    } })
                }.onFailure { finish(it.toString()) }
            }
            override fun onServiceDisconnected(name: ComponentName) = finish("运行进程已退出，请查看诊断")
            override fun onBindingDied(name: ComponentName) = finish("运行进程绑定失效")
            override fun onNullBinding(name: ComponentName) = finish("运行时未返回 Binder")
        }
        try {
            if(!context.bindService(Intent(context,GuestService::class.java),connection!!,Context.BIND_AUTO_CREATE)) finish("无法绑定运行时")
            if(!complete) rearm()
        } catch(t: Throwable) { finish(t.toString()) }
    }
    fun delivered(error: String?) { finishLaunch?.invoke(error) }
    override fun onCleared() {
        cleared=true; inventoryGeneration++; main.removeCallbacksAndMessages(null)
        connection?.let { runCatching { context.unbindService(it) } }; connection=null; finishLaunch=null
        detailWorker.shutdownNow(); worker.shutdown(); super.onCleared()
    }
    /** Guest stage names are diagnostics vocabulary; the UI shows what the guest is doing. */
    private fun stageLabel(stage: String): String = when(stage) {
        "MODULE_SCOPE" -> "检查模块作用域"
        "ACTIVITY_DISPATCH" -> "安装 Activity 调度"
        "PACKAGE_SETUP" -> "解析安装包与原生库"
        "PROCESS_QUERIES" -> "适配进程身份"
        "APPLICATION_QUERY" -> "绑定当前应用查询"
        "SETTINGS_IDENTITY" -> "适配系统设置读取身份"
        "NOTIFICATION_QUERY" -> "适配通知查询"
        "PACKAGE_RUNTIME" -> "加载资源与类加载器"
        "THREAD_CONTEXT" -> "绑定应用线程加载器"
        "STORAGE_VOLUMES" -> "适配外部目录存储卷查询"
        "DOWNLOAD_ADAPTER" -> "安装下载适配"
        "NETWORK_POLICY" -> "解析明文网络策略"
        "MODULE_CALLBACKS" -> "执行模块回调"
        "APPLICATION_CONSTRUCT" -> "创建 Application"
        "APPLICATION_ATTACH" -> "绑定 Application 上下文"
        "PROVIDERS_CREATE" -> "初始化 Provider"
        "APPLICATION_ON_CREATE" -> "执行 Application.onCreate"
        "READY" -> "准备完成"
        else -> stage
    }
}
