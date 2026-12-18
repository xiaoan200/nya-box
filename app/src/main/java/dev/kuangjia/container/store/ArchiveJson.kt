package dev.kuangjia.container.store

import android.util.JsonReader
import android.util.JsonToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.StringReader

/** The archive index is untrusted. Android's JSONObject(String) is lenient and accepts duplicate keys. */
internal object ArchiveJson {
    fun parse(bytes: ByteArray, protoNames: Boolean = false): JSONObject {
        val text = bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
        return JsonReader(StringReader(text)).use { reader ->
            reader.isLenient = false
            var left = 100_000
            fun read(depth: Int): Any {
                require(depth <= 32 && --left >= 0) { "归档 JSON 层数或节点数超限" }
                return when (reader.peek()) {
                    JsonToken.BEGIN_OBJECT -> {
                        reader.beginObject()
                        val obj = JSONObject()
                        while (reader.hasNext()) {
                            val raw = reader.nextName()
                            require(raw.length <= 1024) { "归档 JSON 键过长" }
                            val name = if (protoNames) snake.replace(raw) { it.value[1].uppercaseChar().toString() } else raw
                            require(!obj.has(name)) { "归档描述包含重复字段：${name.take(80)}" }
                            obj.put(name, read(depth + 1))
                        }
                        reader.endObject(); obj
                    }
                    JsonToken.BEGIN_ARRAY -> {
                        reader.beginArray()
                        val array = JSONArray()
                        while (reader.hasNext()) array.put(read(depth + 1))
                        reader.endArray(); array
                    }
                    JsonToken.STRING -> reader.nextString()
                    JsonToken.NUMBER -> reader.nextString().let { value ->
                        value.toLongOrNull() ?: value.toDoubleOrNull()?.takeIf { it.isFinite() } ?: error("归档描述中的数字无效")
                    }
                    JsonToken.BOOLEAN -> reader.nextBoolean()
                    JsonToken.NULL -> { reader.nextNull(); JSONObject.NULL }
                    else -> error("归档描述格式无效")
                }
            }
            val result = read(0)
            require(result is JSONObject && reader.peek() == JsonToken.END_DOCUMENT) { "归档描述必须为单个对象" }
            result
        }
    }
    private val snake = Regex("_[a-z]")
}

internal fun JSONObject.items(key: String): List<Any> {
    if (!has(key)) return emptyList()
    val array = getJSONArray(key)
    require(array.length() <= 4096) { "归档 $key 数量超限" }
    return List(array.length()) { array.get(it) }
}
internal fun JSONObject.objects(key: String) = items(key).map { it as? JSONObject ?: error("归档 $key 要求对象列表") }
internal fun JSONObject.strings(key: String) = items(key).map { it as? String ?: error("归档 $key 要求字符串列表") }
internal fun JSONObject.text(key: String, fallback: String = ""): String =
    if (!has(key)) fallback else get(key) as? String ?: error("归档 $key 应为字符串")
internal fun JSONObject.child(key: String): JSONObject = if (has(key)) getJSONObject(key) else JSONObject()
internal fun JSONObject.number(key: String, fallback: Int = 0): Int {
    if (!has(key)) return fallback
    return get(key).toString().toIntOrNull()?.takeIf { it >= 0 } ?: error("归档 $key 不是有效非负整数")
}
internal fun JSONObject.flag(key: String): Boolean = if (!has(key)) false else get(key) as? Boolean ?: error("归档 $key 应为布尔值")
