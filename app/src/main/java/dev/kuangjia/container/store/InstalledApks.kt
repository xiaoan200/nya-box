package dev.kuangjia.container.store

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import java.io.File

internal data class InstalledApk(val name: String, val label: String, val version: String,
                                 val code: Long, val updated: Long, val path: String,
                                 val icon: Drawable?, val system: Boolean, val split: Boolean,
                                 val names: List<String> = emptyList(), val paths: List<String> = emptyList()) {
    val supported get() = !split || android.os.Build.VERSION.SDK_INT >= 36 && paths.isNotEmpty() && paths.size == names.size
    val description: String get() = when {
        !split -> "单 APK"
        android.os.Build.VERSION.SDK_INT < 36 -> "拆分包需 Android 16+"
        !supported -> "缺少分包路径，请刷新或多选完整文件"
        else -> "基础包 + ${names.size} 个拆分包"
    }
}

/** Installed packages are sources only; PackageStore still owns APK validation and classification. */
internal object InstalledApks {
    fun list(context: Context): List<InstalledApk> {
        val pm = context.packageManager
        return pm.getInstalledPackages(PackageManager.GET_META_DATA).mapNotNull { info ->
            val ai = info.applicationInfo ?: return@mapNotNull null
            if (info.packageName == context.packageName) return@mapNotNull null
            val label = runCatching { ai.loadLabel(pm).toString() }.getOrNull()?.takeIf { it.isNotBlank() } ?: info.packageName
            val icon = runCatching { ai.loadIcon(pm) }.getOrNull()
            InstalledApk(info.packageName, label, info.versionName.orEmpty(), info.longVersionCode,
                info.lastUpdateTime, ai.sourceDir.orEmpty(), icon,
                ai.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0,
                hasSplits(info), info.splitNames.orEmpty().toList(), ai.splitSourceDirs.orEmpty().toList())
        }.sortedWith(compareBy<InstalledApk, String>(String.CASE_INSENSITIVE_ORDER) { it.label }.thenBy { it.name })
    }

    fun hasSplits(info: PackageInfo): Boolean = !info.splitNames.isNullOrEmpty() ||
        !info.applicationInfo?.splitSourceDirs.isNullOrEmpty() ||
        info.applicationInfo?.metaData?.getBoolean("com.android.vending.splits.required", false) == true

    fun requireSource(info: PackageInfo, selected: InstalledApk, hostPackage: String): List<File> {
        require(info.packageName == selected.name && info.packageName != hostPackage) { "应用来源已失效，请刷新列表" }
        val ai = checkNotNull(info.applicationInfo) { "无法读取已安装应用信息，请刷新列表" }
        val paths = ai.splitSourceDirs.orEmpty().toList()
        val names = info.splitNames.orEmpty().toList()
        require(names.size == paths.size && names.distinct().size == names.size &&
            (!hasSplits(info) || paths.isNotEmpty())) { "缺少拆分成员，请重新选择完整安装包" }
        check(info.longVersionCode == selected.code && info.lastUpdateTime == selected.updated && ai.sourceDir == selected.path &&
            paths == selected.paths && names == selected.names && selected.split == hasSplits(info)) { "应用已更新，请刷新列表后重新选择" }
        val files = listOf(File(selected.path)) + paths.map(::File)
        require(files.all { it.isAbsolute } && files.distinct().size == files.size) { "已安装应用的 APK 路径无效，请刷新列表" }
        return files
    }

    fun open(context: Context, selected: InstalledApk): ImportSource {
        @Suppress("DEPRECATION")
        fun current(): PackageInfo = try {
            context.packageManager.getPackageInfo(selected.name, PackageManager.GET_META_DATA or PackageManager.GET_SIGNING_CERTIFICATES)
        } catch (e: PackageManager.NameNotFoundException) {
            throw IllegalStateException("应用已卸载或不可见，请刷新列表", e)
        }
        val info = current()
        val files = requireSource(info, selected, context.packageName)
        val certs = PackageArchive.signers(info.signingInfo)
        return ImportSource(files.map { file -> {
            check(file.isFile && file.canRead()) { "无法读取 ${file.name}，请刷新或使用文件管理器" }
            file.inputStream()
        } }) { record ->
            val latest = current()
            requireSource(latest, selected, context.packageName)
            check(record.name == selected.name && record.code == selected.code && record.signers == certs &&
                PackageArchive.signers(latest.signingInfo) == certs && record.apkSet?.parts.orEmpty().drop(1).map { it.name } == selected.names) {
                "应用或拆分包在导入时发生变化，请刷新列表"
            }
        }
    }

    fun filter(items: List<InstalledApk>, query: String, showSystem: Boolean): List<InstalledApk> {
        val text = query.trim()
        return items.filter { (showSystem || !it.system) &&
            (text.isEmpty() || it.label.contains(text, true) || it.name.contains(text, true)) }
    }
}

/** Late results cannot reopen a cancelled picker or replace a newer refresh. */
internal class InstalledAppSelection {
    var isOpen = false; private set
    var loading = false; private set
    var items = emptyList<InstalledApk>(); private set
    var error: String? = null; private set
    var query = ""
    var showSystem = false
    private var request = 0L

    fun open(): Long {
        isOpen = true; query = ""; showSystem = false; items = emptyList()
        return refresh()
    }
    fun refresh(): Long {
        check(isOpen)
        loading = true; error = null
        return ++request
    }
    fun finish(token: Long, result: Result<List<InstalledApk>>) {
        if (!isOpen || request != token) return
        loading = false
        result.onSuccess { items = it }.onFailure { items = emptyList(); error = "读取已安装应用失败：${it.message ?: it.javaClass.simpleName}" }
    }
    fun close() { isOpen = false; loading = false; request++ }
    fun visible() = InstalledApks.filter(items, query, showSystem)
}
