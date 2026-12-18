package dev.kuangjia.container.store

import android.content.pm.ApplicationInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest

/** Names come from the manifest, never from a URI or a ZIP path. Empty name means base. */
data class ApkPart(val name: String, val bytes: Long, val digest: String, val feature: Boolean = false) {
    fun json(): JSONObject = JSONObject().put("name", name).put("bytes", bytes).put("digest", digest).put("feature", feature)
}

/** A null set in old records represents a single base; its file hash remains its identity. */
data class ApkSet(val parts: List<ApkPart>) {
    init {
        require(parts.size in 2..MAX_PARTS && parts.first().name.isEmpty() && !parts.first().feature) { "拆分索引缺少基础包" }
        require(parts.zipWithNext().all { (a, b) -> a.name < b.name }) { "拆分索引名称重复或未排序" }
        require(parts.all { it.name.length <= 255 && it.bytes in 1..MAX_APK && hash.matches(it.digest) } &&
            parts.sumOf { it.bytes } <= MAX_SET) { "拆分包成员记录无效" }
    }

    val id: String = ByteArrayOutputStream().use { bytes ->
        DataOutputStream(bytes).use { out ->
            out.writeBytes("nya-apk-set-v1")
            out.writeInt(parts.size)
            parts.forEach { p ->
                out.writeByte(if (p.name.isEmpty()) 0 else if (p.feature) 1 else 2)
                val name = p.name.toByteArray(Charsets.UTF_8)
                out.writeInt(name.size); out.write(name); out.writeLong(p.bytes)
                for (i in p.digest.indices step 2) out.writeByte(p.digest.substring(i, i + 2).toInt(16))
            }
        }
        MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()).hexDigest()
    }
    fun files(dir: File): List<File> = parts.indices.map { File(dir, filename(it)) }
    fun json(): JSONObject = JSONObject().put("schemaVersion", 1).put("setId", id).put("parts", JSONArray(parts.map { it.json() }))
    companion object {
        const val MAX_PARTS = 256
        const val MAX_APK = 4L * 1024 * 1024 * 1024
        const val MAX_SET = 8L * 1024 * 1024 * 1024
        private val hash = Regex("[a-f0-9]{64}")
        fun filename(index: Int): String = if (index == 0) "base.apk" else "s${index.toString().padStart(4, '0')}.apk"
        fun from(obj: JSONObject): ApkSet {
            require(obj.getInt("schemaVersion") == 1) { "未知分包索引版本" }
            val array = obj.getJSONArray("parts")
            require(array.length() in 2..MAX_PARTS)
            return ApkSet(List(array.length()) { i ->
                val p = array.getJSONObject(i)
                ApkPart(p.getString("name"), p.getLong("bytes"), p.getString("digest"), p.getBoolean("feature"))
            }).also { require(it.id == obj.getString("setId")) { "分包集合摘要不符" } }
        }
    }
}

internal fun ByteArray.hexDigest(): String = joinToString("") { "%02x".format(it.toInt() and 255) }
internal fun ApplicationInfo.apkFiles(): List<File> = listOf(File(sourceDir)) + splitSourceDirs.orEmpty().map(::File)
internal fun ApplicationInfo.snapshot(): ApplicationInfo = ApplicationInfo(this).also {
    // The framework copy constructor shares these mutable arrays with the original.
    it.splitNames = splitNames?.clone()
    it.splitSourceDirs = splitSourceDirs?.clone()
    it.splitPublicSourceDirs = splitPublicSourceDirs?.clone()
}
