package dev.kuangjia.container.store

import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile

/** Only an outer archive is enumerated. An actual APK can legitimately contain other APK assets. */
internal object ArchiveImport {
    private const val MAX_ENTRIES = 4096
    private const val MAX_DESCRIPTOR = 8L * 1024 * 1024
    private val catalogs = setOf("toc.pb", "toc.json", "manifest.json", "info.json")
    private val nested = setOf("apks", "apkm", "xapk", "zip", "aab", "rar", "7z")

    internal fun select(zip: ZipFile, device: ArchiveDevice): ArchiveSelection {
        require(zip.size() in 1..MAX_ENTRIES) { "归档为空或超过 $MAX_ENTRIES 个条目" }
        val paths = hashSetOf<String>()
        val apks = linkedSetOf<String>()
        var descriptor: ZipEntry? = null
        for (entry in zip.entries()) {
            val path = entry.name.removeSuffix("/")
            require(safePath(path) && paths.add(path.lowercase(Locale.ROOT))) { "归档路径无效或重复：${path.take(96)}" }
            if (entry.isDirectory) continue
            val leaf = path.substringAfterLast('/').lowercase(Locale.ROOT)
            val suffix = leaf.substringAfterLast('.', "")
            when {
                leaf in catalogs -> {
                    require(descriptor == null) { "归档有多份目录说明，无法确定安装集合" }
                    descriptor = entry
                }
                suffix == "apk" -> apks.add(path)
                suffix == "obb" || path.startsWith("Android/obb/", true) -> error("此归档包含 OBB 扩展数据，暂不支持直接导入")
                suffix in nested || leaf == "bundleconfig.pb" -> error("不支持嵌套归档或 AAB，请选择一份完整安装包")
            }
        }
        require(apks.isNotEmpty()) { "归档内没有 APK，请选择未加密的 APKS、XAPK 或 APKM" }
        val index = descriptor
        val selection = if (index == null) {
            ArchiveSelection("APK 集合", apks.map { ArchiveMember(it) })
        } else {
            val file = index.name.substringAfterLast('/').lowercase(Locale.ROOT)
            val prefix = index.name.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
            require(apks.all { it.startsWith(prefix) }) { "归档中存在目录说明以外的 APK" }
            val data = descriptorBytes(zip, index)
            val relative = apks.map { it.removePrefix(prefix) }.toSet()
            val result = when (file) {
                "toc.pb", "toc.json" -> {
                    val root = if (file == "toc.pb") BundleWire.decode(data) else ArchiveJson.parse(data, protoNames = true)
                    BundleCatalog(device).select(root)
                }
                else -> flat(ArchiveJson.parse(data), relative, file == "manifest.json")
            }
            result.copy(members = result.members.map { ref ->
                require(safePath(ref.path) && ref.path in relative) { "${result.type} 缺少或错误引用 APK：${ref.path.take(96)}" }
                ref.copy(path = prefix + ref.path)
            })
        }
        require(selection.members.size in 1..ApkSet.MAX_PARTS) { "所选归档的 APK 数量无效，最多 ${ApkSet.MAX_PARTS} 件" }
        require(selection.members.distinctBy { it.path }.size == selection.members.size) { "归档重复引用 APK" }
        var bytes = 0L
        for (ref in selection.members) {
            val entry = checkNotNull(zip.getEntry(ref.path))
            require(entry.size in 1..ApkSet.MAX_APK && entry.size <= ApkSet.MAX_SET - bytes && entry.crc >= 0 && entry.compressedSize in 1..ApkSet.MAX_SET) { "归档单件大小或整组大小无效" }
            require(entry.method == ZipEntry.DEFLATED || entry.method == ZipEntry.STORED) { "不支持的 APK 压缩方式" }
            bytes += entry.size
        }
        return selection
    }

    private fun safePath(path: String) = path.length in 1..1024 && path.none { it == '\\' || it == ':' || it.isISOControl() } &&
        path.split('/').all { it.isNotEmpty() && it != "." && it != ".." }

    private fun descriptorBytes(zip: ZipFile, entry: ZipEntry): ByteArray {
        require(entry.size in 1..MAX_DESCRIPTOR && entry.crc >= 0) { "归档目录为空或超过 8 MiB" }
        val bytes = ByteArray(entry.size.toInt())
        zip.getInputStream(entry).use { input ->
            java.io.DataInputStream(input).readFully(bytes)
            require(input.read() == -1) { "归档描述长度不符" }
        }
        require(CRC32().apply { update(bytes) }.value == entry.crc) { "归档描述校验失败" }
        return bytes
    }

    private fun flat(info: JSONObject, paths: Set<String>, xapk: Boolean): ArchiveSelection {
        val type = if (xapk) "XAPK" else "APKM"
        require(info.length() != 0) { "$type 目录说明为空" }
        if (info.has("expansions") && !info.isNull("expansions")) {
            require(info.items("expansions").isEmpty()) { "$type 声明了外部扩展数据，暂不支持" }
        }
        if (xapk && info.has("xapk_version")) require(info.number("xapk_version") in 1..2) { "不支持此 XAPK 格式版本" }
        val packageValues = listOf("package_name", "pname", "packageName").filter { info.has(it) }.map { info.text(it) }.distinct()
        require(packageValues.size <= 1 && packageValues.none { it.isBlank() }) { "$type 包名声明冲突或为空" }
        val versions = listOf("version_code", "versioncode", "versionCode").filter { info.has(it) }.map {
            info.get(it).toString().toLongOrNull()?.takeIf { code -> code >= 0 } ?: error("$type 的版本号无效")
        }.distinct()
        require(versions.size <= 1) { "$type 版本号声明冲突" }
        val list = info.objects("split_apks")
        val members = if (list.isNotEmpty()) {
            val declared = list.map { part ->
                val id = if (part.has("id")) part.text("id").let { if (it == "base") "" else it } else null
                ArchiveMember(part.text("file"), id)
            }
            require(declared.size == paths.size && declared.map { it.path }.toSet() == paths) {
                "$type 声明的分包与归档内容不一致，请检查缺件或多余 APK"
            }
            declared
        } else {
            require(paths.size == 1 || !info.has("split_apks")) { "$type 声明的拆分 APK 列表为空" }
            if (xapk) require(paths.size == 1 || info.has("split_configs")) { "多成员 XAPK 缺少分包目录" }
            paths.map { ArchiveMember(it) }
        }
        val names = if (info.has("split_configs")) {
            val ids = info.strings("split_configs")
            require(ids.size == members.size - 1 && ids.none { it.isBlank() } && ids.distinct().size == ids.size) { "$type 配置分包数量不符" }
            ids.toSet()
        } else null
        return ArchiveSelection(type, members, packageValues.singleOrNull().orEmpty(), versions.singleOrNull(), names)
    }

    private fun checkMember(plan: ArchiveSelection, ref: ArchiveMember, manifest: PartManifest) {
        require(plan.pkg.isEmpty() || plan.pkg == manifest.pkg) { "${plan.type} 包名与 APK 清单不符" }
        require(plan.version == null || plan.version == manifest.version) { "${plan.type} 版本与 APK 清单不符" }
        require(ref.split == null || ref.split == manifest.name) { "${ref.path.take(96)} 的拆分名与 APK 清单不符" }
        if (ref.owner != null) {
            val module = if (manifest.feature) manifest.name else manifest.configFor ?: "base"
            require(module == ref.owner) { "分包所属功能与 APKS 目录不符：${manifest.name}" }
        }
    }

    /** The caller owns the private staging directory, including cleanup after an interrupted read. */
    @Suppress("UsableSpace")
    fun expand(context: Context, staged: ApkImport.Staged, stage: File, progress: (String) -> Unit): List<ApkImport.Copy> {
        val outer = staged.file
        try {
            val pieces = ZipFile(outer).use { zip ->
                if (zip.getEntry("AndroidManifest.xml") != null) {
                    require(staged.size <= ApkSet.MAX_APK) { "单个 APK 超过 4 GiB" }
                    return listOf(ApkImport.inspect(context, staged))
                }
                val device = ArchiveDevice.current(context)
                val plan = select(zip, device)
                progress("正在解包 ${plan.type} · 已选 ${plan.members.size} 个 APK…")
                runCatching {
                    dev.kuangjia.container.runtime.RuntimeLog.line("ARCHIVE_SELECTED type=${plan.type} entries=${zip.size()} " +
                        "selected=${plan.members.size} sdk=${device.sdk} abi=${device.abi} density=${device.density}")
                }
                if (plan.members.size > 1) require(Build.VERSION.SDK_INT >= 36) { "此归档含多个 APK，逐件验签需要 Android 16+" }
                val total = plan.members.sumOf { checkNotNull(zip.getEntry(it.path)).size }
                val available = stage.usableSpace
                require(available <= 0 || total <= available) { "解包空间不足，需要 $total 字节，可用 $available 字节" }
                val extracted = plan.members.mapIndexed { i, ref ->
                    val entry = checkNotNull(zip.getEntry(ref.path))
                    try {
                        val raw = ApkImport.write({ zip.getInputStream(entry) }, File(stage, "input-${i + 1}.apk"), entry.size, entry)
                        ApkImport.inspect(context, raw).also { checkMember(plan, ref, it.meta) }
                    } catch (e: Exception) {
                        throw IllegalArgumentException("${plan.type} 成员 ${ref.path.take(96)} 读取失败：${e.message}", e)
                    }
                }
                plan.expectedNames?.let { expected ->
                    require(extracted.map { it.meta.name }.filter { it.isNotEmpty() }.toSet() == expected) { "${plan.type} 分包名与清单不一致" }
                }
                extracted
            }
            // Keep the archive out of the directory handed to the platform package parser.
            Files.delete(outer.toPath())
            return pieces
        } catch (e: ZipException) {
            throw IllegalArgumentException("无法读取 ZIP/APK，文件可能加密、损坏或压缩方式不支持", e)
        } catch (e: IOException) {
            throw IllegalArgumentException("读取归档或 APK 失败：${e.message}", e)
        } catch (e: org.json.JSONException) {
            throw IllegalArgumentException("归档目录 JSON 损坏：${e.message}", e)
        }
    }
}
