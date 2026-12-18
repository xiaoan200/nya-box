package dev.kuangjia.container.store

import android.content.Context
import android.content.pm.PackageInfo
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.nio.file.Files

enum class InterfaceFamily { LEGACY, MODERN }
enum class LaunchPurpose { APPLICATION, MODULE_SETTINGS }
data class ModuleSpec @JvmOverloads constructor(val entries: List<String>, val minApi: Int, val targetApi: Int,
                      val staticScope: Boolean, val declared: Set<String>,
                      val family: InterfaceFamily = if (targetApi == 82) InterfaceFamily.LEGACY else InterfaceFamily.MODERN)
data class PackageRecord(val name: String, val label: String, val version: String, val code: Long,
                         val sha256: String, val signers: List<String>, val abis: List<String>,
                         val apk: String, val module: ModuleSpec?, val enabled: Boolean = false,
                         val selected: Set<String> = emptySet(), val previousSha256: String? = null,
                         val apkSet: ApkSet? = null, val previousSet: ApkSet? = null) {
    val setId get() = apkSet?.id ?: sha256
    val previousSetId get() = previousSet?.id ?: previousSha256
    val files: List<File> get() = apkSet?.files(checkNotNull(File(apk).parentFile)) ?: listOf(File(apk))
    init {
        require(apkSet == null || apkSet.parts.first().digest == sha256) { "基础包摘要不符" }
        require(previousSet == null || previousSha256 == null) { "恢复基线冲突" }
    }
    /** Retain the last known baseline until the user explicitly reimports that version. */
    internal fun previousForImport(incoming: String): String? = when (incoming) {
        setId -> previousSetId
        previousSetId -> setId
        else -> previousSetId ?: setId
    }
    fun json() = JSONObject().apply {
        put("name", name); put("label", label); put("version", version); put("code", code)
        put("sha256", sha256); put("signers", JSONArray(signers)); put("abis", JSONArray(abis))
        put("apk", apk); put("enabled", enabled); put("selected", JSONArray(selected.toList()))
        previousSha256?.let { put("previousSha256", it) }
        apkSet?.let { put("apkSet", it.json()) }
        previousSet?.let { put("previousSet", it.json()) }
        module?.let { put("module", JSONObject().apply {
            put("entries", JSONArray(it.entries)); put("minApi", it.minApi); put("targetApi", it.targetApi)
            put("family", it.family.name)
            put("staticScope", it.staticScope); put("declared", JSONArray(it.declared.toList()))
        }) }
    }
    companion object {
        private fun strings(a: JSONArray) = (0 until a.length()).map { a.getString(it) }
        fun from(j: JSONObject): PackageRecord {
            val m = j.optJSONObject("module")
            return PackageRecord(j.getString("name"), j.getString("label"), j.getString("version"),
                j.getLong("code"), j.getString("sha256"), strings(j.getJSONArray("signers")),
                strings(j.getJSONArray("abis")), j.getString("apk"), m?.let {
                    ModuleSpec(strings(it.getJSONArray("entries")), it.getInt("minApi"), it.getInt("targetApi"),
                        it.getBoolean("staticScope"), strings(it.getJSONArray("declared")).toSet(),
                        if (it.has("family")) InterfaceFamily.valueOf(it.getString("family")) else if (it.getInt("targetApi") == 82) InterfaceFamily.LEGACY else InterfaceFamily.MODERN)
                }, j.getBoolean("enabled"), strings(j.getJSONArray("selected")).toSet(),
                if (j.has("previousSha256")) j.getString("previousSha256") else null,
                if (j.has("apkSet")) ApkSet.from(j.getJSONObject("apkSet")) else null,
                if (j.has("previousSet")) ApkSet.from(j.getJSONObject("previousSet")) else null)
        }
    }
}

/** Only the control process mutates records; the guest reads a snapshot after Binder PREPARE. */
class PackageStore(private val context: Context) {
    private val root = File(context.filesDir, "packages").apply { mkdirs() }
    private val records = AtomicFile(File(root, "index.json"))
    internal var lastImportCleanup = ArtifactCleanup(); private set
    fun list(): List<PackageRecord> = synchronized(storeLock) { readRecords() }
    private fun readRecords(): List<PackageRecord> {
        if (!records.baseFile.exists() && !File(root, "index.json.bak").exists()) return emptyList()
        val array = JSONArray(records.openRead().bufferedReader().use { it.readText() })
        return (0 until array.length()).map { PackageRecord.from(array.getJSONObject(it)) }
    }
    fun find(name: String) = list().firstOrNull { it.name == name } ?: error("应用未导入：$name")
    internal fun runtimeId(name: String): String {
        val records = list()
        val current = records.single { it.name == name }
        val selected = records.filter { record -> record.module?.let {
            ModulePolicy.accepts(it, record.enabled, record.selected, name)
        } == true }
        val key = current.setId + selected.joinToString("") { ":${it.name}:${it.setId}" }
        return java.security.MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).hexDigest()
    }
    private val entryPreferences get() = context.getSharedPreferences("launch-entries", Context.MODE_PRIVATE)
    @JvmOverloads fun launchers(name: String, purpose: LaunchPurpose = LaunchPurpose.APPLICATION): List<LaunchEntry> {
        val record=find(name)
        cachedLaunchers(record,purpose)?.let {
            dev.kuangjia.container.runtime.RuntimeLog.line("LAUNCHER_CACHE_HIT package=$name purpose=$purpose entries=${it.size}")
            return it
        }
        val apk=record.files
        val header="version=${dev.kuangjia.container.BuildConfig.VERSION_NAME} package=$name apkSha256=${record.sha256} setId=${record.setId} time=${System.currentTimeMillis()}"
        try {
            val info=parse(record)
            val resources=runCatching { context.packageManager.getResourcesForApplication(info.applicationInfo!!) }.getOrNull()
            require(purpose != LaunchPurpose.MODULE_SETTINGS || record.module != null) { "不是模块" }
            val settings = if (purpose == LaunchPurpose.MODULE_SETTINGS) LauncherCatalog.inspect(apk,info.activities.orEmpty(),resources,LauncherCatalog.MODULE_SETTINGS) else null
            val result=if (settings != null && settings.entries.isNotEmpty()) settings else LauncherCatalog.inspect(apk,info.activities.orEmpty(),resources)
            saveInspection(name,"$header\n${result.details}")
            saveLauncherCache(record,purpose,result.entries)
            return result.entries
        } catch(e: Exception) {
            saveInspection(name,"$header\nresult=PARSE_FAILED ${e.javaClass.name}: ${e.message}")
            throw e
        }
    }
    // Labels depend on the display configuration even when the immutable APK set is unchanged.
    private fun launcherConfiguration(): String = context.resources.configuration.let {
        "${it.locales.toLanguageTags()}:${it.densityDpi}:${it.uiMode}"
    }
    private fun launcherCache(record: PackageRecord, purpose: LaunchPurpose) =
        File(root,"${record.name}/launchers-${purpose.name.lowercase(java.util.Locale.ROOT)}.json")
    private fun cachedLaunchers(record: PackageRecord, purpose: LaunchPurpose): List<LaunchEntry>? = try {
        val file=launcherCache(record,purpose)
        if(!file.isFile) null else {
            val json=JSONObject(file.readText())
            if (json.optString("setId", json.optString("sha256")) != record.setId ||
                json.optString("configuration") != launcherConfiguration()) null else {
                val entries=json.getJSONArray("entries")
                (0 until entries.length()).map { index ->
                    val entry=entries.getJSONObject(index)
                    LaunchEntry(entry.getString("name"),entry.getString("target"),entry.getString("label"))
                }
            }
        }
    } catch(_: Exception) { null }
    private fun saveLauncherCache(record: PackageRecord, purpose: LaunchPurpose, entries: List<LaunchEntry>) {
        runCatching {
            val file=launcherCache(record,purpose)
            val temp=File(file.parentFile,"${file.name}.tmp")
            temp.writeText(JSONObject().put("sha256",record.sha256).put("setId",record.setId).put("purpose",purpose.name)
                .put("configuration",launcherConfiguration())
                .put("entries",JSONArray(entries.map {
                    JSONObject().put("name",it.name).put("target",it.target).put("label",it.label)
                })).toString())
            check(temp.renameTo(file)) { "无法写入启动入口缓存" }
        }
    }
    private fun saveInspection(name: String, text: String) {
        // Diagnostic I/O must never determine whether an application can launch.
        runCatching {
            require(ModulePolicy.safePackage(name))
            val file=AtomicFile(File(context.filesDir,"launcher-diagnostics/$name.txt").apply { parentFile!!.mkdirs() })
            val stream=file.startWrite()
            try { stream.write(text.toByteArray()); file.finishWrite(stream) } catch(e: Exception) { file.failWrite(stream); throw e }
        }
    }
    fun launcherReport(): String = list().filter { it.module==null }.joinToString("\n\n") { record ->
        runCatching { File(context.filesDir,"launcher-diagnostics/${record.name}.txt").readText() }
            .getOrElse { "package=${record.name} 尚未检查启动入口" }
    }
    private fun entryKey(name: String, purpose: LaunchPurpose) = if(purpose == LaunchPurpose.APPLICATION) name else "$name:settings"
    @JvmOverloads fun selectedEntry(name: String, entries: List<LaunchEntry> = launchers(name), purpose: LaunchPurpose = LaunchPurpose.APPLICATION): String? {
        val key=entryKey(name,purpose)
        val previous=entryPreferences.getString(key,null)
        val valid=LauncherCatalog.retain(previous,entries.map { it.name })
        if(previous != valid) entryPreferences.edit().remove(key).commit()
        return valid
    }
    @JvmOverloads fun selectEntry(name: String, entry: String, purpose: LaunchPurpose = LaunchPurpose.APPLICATION) {
        require(launchers(name,purpose).any { it.name==entry }) { "启动入口已失效" }
        check(entryPreferences.edit().putString(entryKey(name,purpose),entry).commit())
    }
    private fun save(items: List<PackageRecord>) {
        val stream = records.startWrite()
        try {
            stream.write(JSONArray(items.map { it.json() }).toString(2).toByteArray())
            records.finishWrite(stream)
            check(readRecords() == items) { "安装包索引提交未完成" }
        }
        catch (t: Throwable) { records.failWrite(stream); throw t }
    }
    fun configure(name: String, enabled: Boolean, selected: Set<String>) = synchronized(storeLock) {
        val items = list(); val record = items.single { it.name == name }
        val spec = record.module ?: error("不是模块")
        require(!spec.staticScope || spec.declared.containsAll(selected)) { "选择超出模块静态作用域" }
        require(selected.all { pkg -> items.any { it.name == pkg && it.module == null } }) { "作用域应用未导入" }
        save(items.map { if (it.name == name) it.copy(enabled = enabled, selected = selected) else it })
    }
    fun remove(name: String) = synchronized(storeLock) {
        PackageArtifactUse.acquire(context).use {
            require(ModulePolicy.safePackage(name))
            entryPreferences.edit().remove(name).remove(entryKey(name,LaunchPurpose.MODULE_SETTINGS)).commit()
            save(list().filterNot { it.name == name }.map { it.copy(selected = it.selected - name) })
            File(root, name).deleteRecursively()
            File(context.filesDir, "guests/$name").deleteRecursively()
        }
    }
    fun importApk(input: InputStream): PackageRecord {
        var opened = false
        try { return importSet(ImportSource(listOf({ opened = true; input }))) {} }
        catch (t: Throwable) {
            if (!opened) try { input.close() } catch (e: Throwable) { t.addSuppressed(e) }
            throw t
        }
    }

    private fun checkUpdate(record: PackageRecord, previous: PackageRecord?) {
        if (previous == null) return
        require(previous.signers.toSet() == record.signers.toSet()) { "更新签名与已导入版本不一致" }
        require((previous.module == null) == (record.module == null)) { "不能在更新时切换应用和模块类型" }
        PackageArtifacts.validate(root, listOf(previous))
    }

    internal fun importSet(source: ImportSource, stop: () -> Unit): PackageRecord {
        lastImportCleanup = ArtifactCleanup()
        check(!Files.isSymbolicLink(root.toPath())) { "无效的安装包目录" }
        val stage = PackageArtifacts.beginStage(root)
        var failure: Throwable? = null
        try {
            val incoming = ApkImport.prepare(context, root, stage, source)
            val previous = list().firstOrNull { it.name == incoming.name }
            checkUpdate(incoming, previous)
            // No store lock while waiting for a guest's settings-save acknowledgement.
            stop()
            return synchronized(storeLock) {
                PackageArtifactUse.acquire(context).use {
                    val items = readRecords()
                    check(items.firstOrNull { it.name == incoming.name } == previous) { "导入期间索引已变化，请重试" }
                    source.verify(incoming)
                    val retained = previous?.previousForImport(incoming.setId)
                    val retainedSet = if (retained == previous?.setId) previous?.apkSet else previous?.previousSet
                    val module = incoming.module
                    val record = incoming.copy(enabled = previous?.enabled ?: false,
                        selected = previous?.selected.orEmpty().filter { module != null && (!module.staticScope || it in module.declared) }.toSet(),
                        previousSha256 = retained.takeIf { retainedSet == null }, previousSet = retainedSet)
                    val created = ApkImport.publish(root, stage, record)
                    try {
                        PackageArtifacts.validate(root, listOf(record))
                        save(items.filterNot { it.name == record.name } + record)
                    } catch (original: Throwable) {
                        if (created) try {
                            check(records.baseFile.exists() || File(root, "index.json.bak").exists()) { "索引状态不确定，保留已发布文件" }
                            val protected = PackageArtifacts.validate(root, readRecords())
                            val cleanup = PackageArtifacts.discardVersion(root, File(record.apk).parentFile!!, protected)
                            if (cleanup.failures.isNotEmpty()) original.addSuppressed(IllegalStateException(cleanup.summary()))
                        } catch (cleanup: Exception) { original.addSuppressed(cleanup) }
                        throw original
                    }
                    val purpose = if (module == null) LaunchPurpose.APPLICATION else LaunchPurpose.MODULE_SETTINGS
                    try { selectedEntry(record.name, launchers(record.name, purpose), purpose) }
                    catch (e: Exception) { runCatching { dev.kuangjia.container.runtime.RuntimeLog.line("IMPORTED_ENTRY_UNAVAILABLE package=${record.name} type=${e.javaClass.name}") } }
                    record
                }
            }
        } catch (t: Throwable) {
            failure = t
            throw t
        } finally {
            lastImportCleanup = PackageArtifacts.finishStage(root, stage)
            if (lastImportCleanup.failures.isNotEmpty()) {
                val cleanup = IllegalStateException(lastImportCleanup.summary())
                failure?.addSuppressed(cleanup)
                runCatching { dev.kuangjia.container.runtime.RuntimeLog.line("APK_TEMP_CLEANUP_FAILED ${cleanup.message}") }
            }
        }
    }
    internal fun cleanupArtifacts(): ArtifactCleanup = synchronized(storeLock) {
        PackageArtifactUse.acquire(context).use {
            // A missing index is not proof that every artifact is unreferenced.
            check(records.baseFile.exists() || File(root, "index.json.bak").exists()) { "安装包索引缺失，未清理" }
            PackageArtifacts.clean(root, readRecords(), File(context.filesDir, "guests"))
        }
    }
    fun parse(file: File): PackageInfo = PackageArchive.parse(context.packageManager, file)
    internal fun parse(record: PackageRecord): PackageInfo {
        val info = PackageArchive.parse(context.packageManager, File(record.apk), record.apkSet)
        check(info.packageName == record.name && info.longVersionCode == record.code &&
            PackageArchive.signers(info.signingInfo).toSet() == record.signers.toSet()) { "安装包与索引身份不符" }
        return info
    }
    companion object {
        private val storeLock = Any()
    }
}
