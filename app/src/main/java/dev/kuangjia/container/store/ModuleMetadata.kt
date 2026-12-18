package dev.kuangjia.container.store

import android.content.Context
import android.content.pm.ApplicationInfo
import java.io.File
import java.util.Properties
import java.util.zip.ZipFile

internal object ModuleMetadata {
    private const val LEGACY = "assets/xposed_init"
    private const val JAVA = "META-INF/xposed/java_init.list"
    private const val NATIVE = "META-INF/xposed/native_init.list"
    private const val PROP = "META-INF/xposed/module.prop"
    private const val SCOPE = "META-INF/xposed/scope.list"
    private val metadata = setOf(LEGACY, JAVA, PROP, SCOPE, NATIVE)
    private val dex = Regex("classes(?:[2-9]|[1-9][0-9]+)?[.]dex")
    private val className = Regex("[A-Za-z_$][A-Za-z0-9_$]*(?:[.][A-Za-z_$][A-Za-z0-9_$]*)+")
    data class Scan(val module: ModuleSpec?, val abis: List<String>)

    private fun ZipFile.text(path: String): String {
        val entry = getEntry(path) ?: return ""
        require(entry.size in 0..65536) { "$path 超过 64 KiB" }
        val bytes = ByteArray(entry.size.toInt())
        getInputStream(entry).use { input ->
            java.io.DataInputStream(input).readFully(bytes)
            require(input.read() == -1) { "$path 长度不符" }
        }
        return bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
    }
    private fun ZipFile.lines(path: String) = text(path).lineSequence().map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith('#') }.distinct().toList()
    private fun ZipFile.entriesAt(path: String): List<String> = lines(path).also { names ->
        require(names.isNotEmpty() && names.all { it.length <= 512 && className.matches(it) }) { "$path 模块入口为空或类名无效" }
    }

    fun inspect(context: Context, ai: ApplicationInfo, files: List<File>, manifests: List<PartManifest>): Scan {
        val abis = sortedSetOf<String>()
        val modern = mutableSetOf<ModuleSpec>()
        val legacy = mutableSetOf<List<String>>()
        var native = false
        files.forEachIndexed { i, file ->
            ZipFile(file).use { zip ->
                val manifest = manifests[i]
                val seen = hashSetOf<String>()
                var hasDex = false
                val partAbis = hashSetOf<String>()
                for (entry in zip.entries()) {
                    val path = entry.name
                    if (path in metadata || path == "AndroidManifest.xml") require(seen.add(path)) { "APK 中存在重复声明：$path" }
                    if (path.startsWith("classes") && dex.matches(path)) hasDex = true
                    if (path.startsWith("lib/") && path.endsWith(".so")) partAbis.add(path.substringAfter('/').substringBefore('/'))
                }
                if (i != 0 && !manifest.feature) {
                    require(!hasDex && seen.none { it in metadata }) { "配置分包不能声明代码或模块入口：${manifest.name}" }
                }
                if (i != 0 && manifest.feature) require(hasDex == manifest.hasCode) { "功能包 ${manifest.name} 的代码与 hasCode 声明不符" }
                abis.addAll(partAbis)
                if (JAVA in seen) {
                    val props = Properties().apply { load(zip.text(PROP).reader()) }
                    val min = props.getProperty("minApiVersion")?.trim()?.toIntOrNull() ?: error("缺少 minApiVersion")
                    val target = props.getProperty("targetApiVersion")?.trim()?.toIntOrNull() ?: error("缺少 targetApiVersion")
                    require(ModulePolicy.supported(InterfaceFamily.MODERN, min, target)) { "现代模块当前接受 API 100（2024注解接口）/101/102" }
                    val fixed = props.getProperty("staticScope", "false").trim().lowercase().toBooleanStrictOrNull() ?: error("无效的 staticScope")
                    modern += ModuleSpec(zip.entriesAt(JAVA), min, target, fixed, zip.lines(SCOPE).toSet(), InterfaceFamily.MODERN)
                } else require(PROP !in seen && SCOPE !in seen) { "现代模块声明缺少同一成员中的 java_init.list" }
                if (NATIVE in seen) native = true
                if (LEGACY in seen) legacy += zip.lines(LEGACY)
            }
        }
        require(modern.size <= 1) { "多个分包的 Modern 入口、版本或作用域冲突" }
        modern.singleOrNull()?.let { return Scan(it, abis.toList()) }
        if (legacy.isEmpty()) {
            require(!native) { "仅声明原生入口的模块暂不支持" }
            require(manifests.none { it.moduleMarker }) { "Legacy 模块缺少 assets/xposed_init" }
            return Scan(null, abis.toList())
        }
        val entries = legacy.singleOrNull() ?: error("多个分包的 Legacy 入口冲突")
        require(entries.isNotEmpty() && entries.all { it.length <= 512 && className.matches(it) }) { "Legacy 模块入口为空或类名无效" }
        val resources = context.packageManager.getResourcesForApplication(ai)
        val levels = files.indices.filter { it == 0 || manifests[it].feature }.mapNotNull { i ->
            PackageArchive.withManifest(context, files[i]) { LegacyMetadata.declared(ai.packageName, resources, it) }
        }.distinct()
        require(levels.size <= 1) { "多个分包的 xposedminversion 冲突" }
        return Scan(ModuleSpec(entries, levels.singleOrNull() ?: 1, LegacyMetadata.LEVEL, false, emptySet(), InterfaceFamily.LEGACY), abis.toList())
    }
}
