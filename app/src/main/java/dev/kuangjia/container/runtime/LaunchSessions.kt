package dev.kuangjia.container.runtime

import android.app.ActivityManager
import android.content.Context
import android.os.*
import dev.kuangjia.container.BuildConfig
import dev.kuangjia.container.store.PackageStore
import org.json.JSONObject
import java.io.File
import java.util.UUID

object LaunchSessions {
    private val watched=java.util.concurrent.ConcurrentHashMap<String,IBinder>()
    private fun root(context: Context)=File(context.filesDir,"sessions").apply { mkdirs() }
    private fun directory(context: Context,id: String): File { require(id.matches(Regex("[a-zA-Z0-9-]+"))); return File(root(context),id).apply { mkdirs() } }
    fun requiresSettingsFlush(context: Context): Boolean {
        val latest=File(root(context),"latest")
        if(!latest.exists()) return false // Older releases could not run module settings.
        val id=latest.readText().trim()
        val metadata=JSONObject(File(directory(context,id),"session.json").readText())
        return metadata.optString("purpose") == dev.kuangjia.container.store.LaunchPurpose.MODULE_SETTINGS.name
    }
    internal fun latestPackage(context: Context): String? {
        val latest = File(root(context), "latest")
        if (!latest.exists()) return null
        return JSONObject(File(directory(context, latest.readText().trim()), "session.json").readText()).getString("package")
    }
    /** Reads existing metadata only; opening the manager must never create or prepare a guest. */
    data class Snapshot(val id: String, val start: Long, val pid: Int?, val packageName: String,
                        val purpose: dev.kuangjia.container.store.LaunchPurpose, val entry: String = "", val runtimeId: String = "")
    fun readLatestSnapshot(context: Context): Snapshot? {
        val base = File(context.filesDir, "sessions")
        val latest = File(base, "latest")
        if (!latest.exists()) return null
        val id = latest.readText().trim()
        require(id.matches(Regex("[a-zA-Z0-9-]+"))) { "Invalid session ID" }
        val directory = File(base, id)
        val metadata = JSONObject(File(directory, "session.json").readText())
        check(metadata.getString("id") == id) { "Session metadata does not match" }
        val pid = File(directory, "pid").takeIf { it.exists() }?.readText()?.trim()?.toInt()
        return Snapshot(id, metadata.getLong("start"), pid, metadata.getString("package"),
            dev.kuangjia.container.store.LaunchPurpose.valueOf(metadata.optString("purpose",
                dev.kuangjia.container.store.LaunchPurpose.APPLICATION.name)), metadata.optString("entry"), metadata.optString("runtimeId"))
    }
    @Synchronized @JvmOverloads fun begin(context: Context,pkg: String,entry: String,purpose: dev.kuangjia.container.store.LaunchPurpose = dev.kuangjia.container.store.LaunchPurpose.APPLICATION): String {
        val id=UUID.randomUUID().toString(); val record=PackageStore(context).find(pkg)
        val metadata=JSONObject().put("id",id).put("start",System.currentTimeMillis()).put("package",pkg).put("entry",entry)
            .put("purpose",purpose.name).put("container",BuildConfig.VERSION_NAME).put("containerCode",BuildConfig.VERSION_CODE)
            .put("gameVersion",record.version).put("gameSha256",record.sha256)
            .put("gameSetId",record.setId).put("runtimeId",PackageStore(context).runtimeId(pkg))
        File(directory(context,id),"session.json").writeText(metadata.toString())
        File(root(context),"latest").writeText(id)
        RuntimeLog.session(context,id,"control")
        RuntimeLog.line("SESSION_START $metadata")
        return id
    }
    fun guest(context: Context,id: String) {
        if(id.isBlank()) return
        val dir=directory(context,id)
        File(dir,"pid").writeText(Process.myPid().toString())
        RuntimeLog.session(context,id,"guest")
        RuntimeLog.line("SESSION_GUEST id=$id pid=${Process.myPid()} version=${BuildConfig.VERSION_NAME} code=${BuildConfig.VERSION_CODE}")
        RuntimeLog.line("DEVICE sdk=${Build.VERSION.SDK_INT} abis=${Build.SUPPORTED_ABIS.joinToString()}\n${dev.kuangjia.container.hook.NativeBridge.diagnostics()}")
        runCatching { SessionDiagnostics.start(dir,id) }.onFailure {
            RuntimeLog.line("SESSION_DIAGNOSTICS_UNAVAILABLE type=${it.javaClass.name}")
        }
    }
    fun attach(context: Context,id: String,binder: IBinder) {
        val app=context.applicationContext
        watched[id]=binder
        binder.linkToDeath({
            watched.remove(id)
            val handler=Handler(Looper.getMainLooper())
            for(delay in listOf(500L,2000L,5000L)) handler.postDelayed({ collect(app,id) },delay)
        },0)
    }
    fun requestedStop(context: Context,pids: List<Int>) {
        val latest=File(root(context),"latest").takeIf { it.exists() }?.readText() ?: return
        val dir=directory(context,latest)
        val pid=File(dir,"pid").takeIf { it.exists() }?.readText()?.toIntOrNull()
        if(pid in pids) File(dir,"stop-requested").writeText(System.currentTimeMillis().toString())
    }
    @JvmOverloads fun matches(pid: Int, process: String, time: Long, expectedPid: Int, expectedProcess: String, start: Long, before: Long = Long.MAX_VALUE) =
        pid==expectedPid && process==expectedProcess && time>=start && time<before
    @Synchronized fun collect(context: Context,id: String) {
        runCatching {
            val dir=SessionHistory.existing(File(context.filesDir,"sessions"),id) ?: return
            val output=File(dir,"exit.txt")
            val pid=File(dir,"pid").takeIf { it.exists() }?.readText()?.toIntOrNull()
            if(pid==null) { output.writeText("退出原因不可取得：未登记 guest PID"); return }
            val stopped=File(dir,"stop-requested").exists()
            val start=JSONObject(File(dir,"session.json").readText()).getLong("start")
            val before=history(context).mapNotNull { next -> runCatching {
                JSONObject(File(directory(context,next),"session.json").readText()).getLong("start")
            }.getOrNull() }.filter { it>start }.minOrNull() ?: Long.MAX_VALUE
            if(Build.VERSION.SDK_INT<30) { output.writeText("退出原因不可取得：系统低于 Android 11; stopRequested=$stopped"); return }
            val record=context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(context.packageName,pid,16)
                .firstOrNull { matches(it.pid,it.processName,it.timestamp,pid,"${context.packageName}:guest",start,before) }
            if(record==null) {
                if(!output.exists() || !output.readText().startsWith("session=$id pid=$pid reason="))
                    output.writeText("系统退出记录尚不可取得（进程可能仍在运行） pid=$pid stopRequested=$stopped")
                return
            }
            val reason=when(record.reason) {
                android.app.ApplicationExitInfo.REASON_CRASH -> "JAVA_CRASH"
                android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "NATIVE_CRASH"
                android.app.ApplicationExitInfo.REASON_ANR -> "ANR"
                android.app.ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
                android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
                android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
                android.app.ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
                android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
                android.app.ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
                android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
                android.app.ApplicationExitInfo.REASON_OTHER -> "OTHER"
                else -> "SYSTEM_OR_OTHER"
            }
            val detail=exitDetail(record.reason)
            val description = runCatching { record.description }.getOrNull()
            val trace = runCatching { record.traceInputStream?.use { input ->
                val text = SessionLog.readBounded(input, 65536).toString(Charsets.UTF_8)
                if (input.read() < 0) text else "$text\n[系统 trace 已截断]"
            } }.getOrNull() ?: "trace 不可取得"
            output.writeText("session=$id pid=$pid reason=$reason code=${record.reason} status=${record.status} time=${record.timestamp} stopRequested=$stopped$detail\n${formatDescription(description)}\n$trace")
        }.onFailure { RuntimeLog.line("EXIT_DIAGNOSTICS_UNAVAILABLE error=${it.javaClass.name}") }
    }
    internal fun exitDetail(reason: Int): String = when(reason) {
        android.app.ApplicationExitInfo.REASON_OTHER -> " (REASON_OTHER: system termination for other reasons; status does not establish normal exit or successful back navigation; stopRequested only records the container's own stop request)"
        else -> ""
    }
    internal fun formatDescription(description: String?): String {
        if (description.isNullOrBlank()) return "systemDescription=不可取得"
        val bounded = SessionLog.limitText(description, 2048, " [描述已截断]")
        // Keep this a single report field. The text is evidence, not a reason code.
        return "systemDescription=" + bounded.map { if (it.isISOControl()) ' ' else it }.joinToString("")
    }
    fun latest(context: Context): String {
        val id=File(root(context),"latest").takeIf { it.exists() }?.readText() ?: return "launcher-inspection\n${PackageStore(context).launcherReport()}\n\n暂无启动会话"
        return report(context,id)
    }
    fun refreshLatest(context: Context) {
        File(root(context),"latest").takeIf { it.exists() }?.readText()?.let { collect(context,it) }
    }
    @Synchronized fun history(context: Context): List<String> {
        val base=File(context.filesDir,"sessions")
        return base.listFiles().orEmpty().filter { SessionHistory.existing(base,it.name)!=null }
            .sortedByDescending { File(it,"session.json").lastModified() }.map { it.name }
    }
    @Synchronized internal fun clearHistory(context: Context): SessionHistory.Result {
        val processes=context.getSystemService(ActivityManager::class.java).runningAppProcesses
            ?: error("当前运行状态暂不可确认，未清理")
        val guestRunning=processes.any { it.uid==Process.myUid() && it.processName=="${context.packageName}:guest" }
        val active=watched.filterValues { it.isBinderAlive }.keys
        return SessionHistory.clear(File(context.filesDir,"sessions"),active,guestRunning,RuntimeLog::clearSession)
    }
    @Synchronized fun report(context: Context,id: String): String {
        collect(context,id)
        val dir=SessionHistory.existing(File(context.filesDir,"sessions"),id) ?: return "该会话已清理或不存在"
        return "launcher-inspection (current inventory)\n${PackageStore(context).launcherReport()}\n\n" +
            (listOf("session.json", "control.log", "guest.log", "exit.txt") + SessionDiagnostics.logNames).joinToString("\n\n") { name ->
                val file = File(dir, name)
                val text = if (name in SessionDiagnostics.logNames && !file.exists()) "暂无记录（旧会话或尚未采样，不代表运行正常）"
                    else if (name.endsWith(".log")) SessionLog(file).read()
                    else if (file.exists()) file.readText() else "暂无记录"
                "$name\n$text"
            }
    }
}
