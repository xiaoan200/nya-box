package dev.kuangjia.container

import android.content.Context
import dev.kuangjia.container.store.PackageArchive
import android.content.res.Configuration
import android.graphics.drawable.Drawable
import dev.kuangjia.container.store.LauncherCatalog
import dev.kuangjia.container.store.PackageRecord
import java.io.File

/** Display metadata only. Import and launch validation remain owned by PackageStore. */
internal class ManagerItemDetails(private val context: Context) {
    data class Value(val title: String, val icon: Drawable?, val entry: String?)
    private data class Key(val setId: String, val path: String, val stamps: List<Pair<Long, Long>>,
                           val module: Boolean, val configuration: Configuration)
    private data class Cached(val key: Key, val value: Value)
    // Accessed only by ManagerModel's single detail worker; no Activity or View is retained.
    private val cache = mutableMapOf<String, Cached>()

    fun retain(records: List<PackageRecord>) { cache.keys.retainAll(records.map { it.name }.toSet()) }

    private fun key(record: PackageRecord): Key {
        val stamps = record.files.map { file ->
            check(file.isFile && file.length() > 0) { "安装包文件不可用：${file.name}" }
            file.length() to file.lastModified()
        }
        return Key(record.setId, record.apk, stamps, record.module != null,
            Configuration(context.resources.configuration))
    }

    fun read(record: PackageRecord): Value {
        val stamp = key(record)
        cache[record.name]?.takeIf { it.key == stamp }?.let { return it.value }
        val pm = context.packageManager
        // GET_SIGNING_CERTIFICATES causes certificate collection. A label/icon/list count needs
        // neither that nor services/providers/permissions; share this one parse with the catalog.
        val info = PackageArchive.parse(pm, File(record.apk), record.apkSet, details = true)
        check(info.packageName == record.name) { "安装包名称与索引不一致" }
        val application = checkNotNull(info.applicationInfo)
        val title = application.loadLabel(pm).toString().takeIf { it.isNotBlank() } ?: record.label
        val icon = application.loadIcon(pm)
        val entry = if (record.module != null) null else {
            val resources = pm.getResourcesForApplication(application)
            val entries = LauncherCatalog.inspect(record.files, info.activities.orEmpty(), resources).entries
            if (entries.isEmpty()) "没有可用的桌面入口" else "${entries.size} 个启动入口"
        }
        check(stamp == key(record)) { "安装包或显示配置已变化" }
        return Value(title, icon, entry).also { cache[record.name] = Cached(stamp, it) }
    }
}
