package dev.kuangjia.container.store

import android.content.Context
import android.os.Build
import dev.kuangjia.container.runtime.NativeLibraryCache
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry

/** Open each source exactly once. A second installed-package snapshot also binds the copied bytes. */
internal class ImportSource(
    val open: List<() -> InputStream>,
    val progress: (String) -> Unit = {},
    val verify: (PackageRecord) -> Unit = {}
)

internal object ApkImport {
    data class Staged(val file: File, val size: Long, val sha256: String)
    data class Copy(val file: File, val meta: PartManifest, val part: ApkPart)
    private const val BUFFER = 128 * 1024

    fun write(source: () -> InputStream, to: File, limit: Long, expected: ZipEntry? = null): Staged {
        val crc = if (expected != null) CRC32() else null
        val hash = MessageDigest.getInstance("SHA-256")
        var total = 0L
        source().use { input ->
            require(to.createNewFile()) { "无法创建 APK 暂存文件" }
            FileOutputStream(to).use { out ->
                // Android 14+: make the inode read-only while the original writable handle is open.
                check(to.setReadOnly() && !to.canWrite()) { "无法将 APK 设为只读" }
                val buffer = ByteArray(BUFFER)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    check(n != 0) { "读取 APK 未取得数据" }
                    require(n <= limit - total) { if (expected != null) "归档成员超出声明大小" else "单个 APK 限制 4 GiB，归档和整组各限制 8 GiB" }
                    total += n
                    crc?.update(buffer, 0, n)
                    hash.update(buffer, 0, n); out.write(buffer, 0, n)
                }
                out.fd.sync()
            }
        }
        require(total > 0) { "选择了空文件" }
        if (expected != null) require(total == expected.size && crc?.value == expected.crc) {
            "归档成员长度或 CRC 不符：${expected.name.take(96)}"
        }
        return Staged(to, total, hash.digest().hexDigest())
    }

    fun inspect(context: Context, staged: Staged): Copy {
        val meta = PackageArchive.manifest(context, staged.file)
        return Copy(staged.file, meta, ApkPart(meta.name, staged.size, staged.sha256, meta.feature))
    }

    fun prepare(context: Context, root: File, stage: File, source: ImportSource): PackageRecord {
        require(source.open.size in 1..ApkSet.MAX_PARTS) { "每次请选择 1 至 ${ApkSet.MAX_PARTS} 个 APK" }
        if (source.open.size > 1) check(Build.VERSION.SDK_INT >= 36) { "当前系统缺少拆分包逐件验签接口，需要 Android 16+" }
        var remaining = ApkSet.MAX_SET
        val copies = if (source.open.size == 1) {
            val staged = write(source.open.single(), File(stage, "input-0.apk"), remaining)
            ArchiveImport.expand(context, staged, stage, source.progress)
        } else source.open.mapIndexed { i, open ->
            try {
                val raw = write(open, File(stage, "input-$i.apk"), minOf(ApkSet.MAX_APK, remaining))
                remaining -= raw.size
                inspect(context, raw)
            } catch (e: Exception) {
                throw IllegalArgumentException("第 ${i + 1}/${source.open.size} 个 APK 无法读取：${e.message}", e)
            }
        }
        val sorted = copies.sortedBy { it.part.name }
        val manifests = sorted.map { it.meta }
        PackageArchive.validate(manifests)
        val set = if (sorted.size > 1) ApkSet(sorted.map { it.part }) else null
        val files = sorted.mapIndexed { index, item ->
            val file = File(stage, ApkSet.filename(index))
            Files.move(item.file.toPath(), file.toPath(), ATOMIC_MOVE)
            file
        }
        source.progress("正在校验 ${files.size} 个 APK 的签名与组件…")
        val info = PackageArchive.parse(context.packageManager, files.first(), set)
        val signers = PackageArchive.verify(info, files, manifests)
        val ai = checkNotNull(info.applicationInfo)
        val scan = ModuleMetadata.inspect(context, ai, files, manifests)
        val abi = ArchiveDevice.processAbi()
        require(scan.abis.isEmpty() || abi != null && abi in scan.abis) { "缺少当前设备的 ${abi ?: "64 位"} 原生库分包" }
        if (set != null && abi != null) NativeLibraryCache.preflight(files, abi, root)
        val sha = sorted.first().part.digest
        val dest = File(root, "${info.packageName}/${set?.id ?: sha}/base.apk")
        val record = PackageRecord(info.packageName, ai.loadLabel(context.packageManager)?.toString() ?: info.packageName,
            info.versionName.orEmpty(), info.longVersionCode, sha, signers, scan.abis, dest.absolutePath, scan.module, apkSet = set)
        source.verify(record)
        if (set != null) {
            val marker = File(stage, MARKER)
            FileOutputStream(marker).use { out -> out.write(set.json().toString().toByteArray()); out.fd.sync() }
            check(marker.setReadOnly()) { "无法保护拆分包目录记录" }
        }
        return record
    }

    const val MARKER = "members.json"
    fun publish(root: File, stage: File, record: PackageRecord): Boolean {
        val parent = File(root, record.name)
        val dir = File(parent, record.setId)
        check(!Files.isSymbolicLink(root.toPath()) && !Files.isSymbolicLink(parent.toPath())) { "安装包父目录无效" }
        if (!parent.exists()) Files.createDirectory(parent.toPath())
        check(Files.isDirectory(parent.toPath(), NOFOLLOW_LINKS) && dir.canonicalFile.parentFile == parent.canonicalFile) { "安装包目录不安全" }
        if (!Files.exists(dir.toPath(), NOFOLLOW_LINKS)) {
            Files.move(stage.toPath(), dir.toPath(), ATOMIC_MOVE)
            return true
        }
        // A digest-named directory may have been altered since the last import.
        PackageArtifacts.validate(root, listOf(record))
        val buffer = ByteArray(BUFFER)
        record.files.forEachIndexed { index, file ->
            val hasher = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    hasher.update(buffer, 0, n)
                }
            }
            check(hasher.digest().hexDigest() == (record.apkSet?.parts?.get(index)?.digest ?: record.sha256)) { "已有安装包内容异常：${file.name}，未覆盖" }
            check(!file.canWrite() || file.setReadOnly()) { "无法将 APK 设为只读" }
        }
        return false
    }
}
