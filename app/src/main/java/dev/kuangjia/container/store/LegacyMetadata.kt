package dev.kuangjia.container.store

import android.content.res.Resources
import org.xmlpull.v1.XmlPullParser

/** Read the typed manifest attribute, not Bundle's ambiguous integer/resource representation. */
object LegacyMetadata {
    const val LEVEL = 93
    fun read(packageName: String, resources: Resources, xml: android.content.res.XmlResourceParser): Int =
        declared(packageName, resources, xml) ?: 1

    internal fun declared(packageName: String, resources: Resources, xml: android.content.res.XmlResourceParser): Int? {
        var declaration = "missing (default 1)"
        try {
            var result: Int? = null
            var inApplication = false
            while (xml.next() != XmlPullParser.END_DOCUMENT) {
                if (xml.eventType == XmlPullParser.START_TAG && xml.name == "application") inApplication = true
                if (xml.eventType == XmlPullParser.END_TAG && xml.name == "application") inApplication = false
                if (inApplication && xml.depth == 3 && xml.eventType == XmlPullParser.START_TAG && xml.name == "meta-data" &&
                    xml.getAttributeValue(ANDROID, "name") == "xposedminversion") {
                    val attribute = if (xml.getAttributeValue(ANDROID, "resource") != null) "resource" else "value"
                    declaration = xml.getAttributeValue(ANDROID, attribute) ?: "null"
                    val ref = xml.getAttributeResourceValue(ANDROID, attribute, 0)
                    val value = if (ref != 0) {
                        val typed = android.util.TypedValue()
                        resources.getValue(ref, typed, true)
                        when (typed.type) {
                            android.util.TypedValue.TYPE_STRING -> typed.string.toString()
                            android.util.TypedValue.TYPE_INT_DEC, android.util.TypedValue.TYPE_INT_HEX -> typed.data.toString()
                            else -> error("资源不是整数或数字字符串")
                        }
                    } else {
                        val integer = xml.getAttributeIntValue(ANDROID, attribute, -1)
                        if (integer >= 0) integer.toString() else declaration
                    }
                    val parsed = parseMinimum(value)
                    require(result == null || result == parsed) { "最低版本声明冲突" }
                    result = parsed
                }
            }
            return result
        } catch (e: Exception) {
            throw invalid(packageName, declaration, e)
        }
    }

    fun validate(packageName: String, declaration: String, value: String): Int = try {
        parseMinimum(value)
    } catch (e: IllegalArgumentException) {
        throw invalid(packageName, declaration, e)
    }

    private val version = Regex("([0-9]+)[+]?")
    private fun parseMinimum(value: String): Int {
        val digits = version.matchEntire(value.trim())?.groupValues?.get(1)
            ?: throw IllegalArgumentException("最低版本格式无效，应为正整数或数字加一个 +")
        val minimum = digits.toIntOrNull() ?: throw IllegalArgumentException("最低版本数值溢出")
        require(minimum > 0) { "最低版本必须大于 0" }
        require(minimum <= LEVEL) { "需要 Legacy $minimum，当前基础等级 $LEVEL" }
        return minimum
    }

    private fun invalid(packageName: String, declaration: String, cause: Exception): IllegalArgumentException {
        val detail = if (cause is Resources.NotFoundException) "最低版本资源无法解析" else cause.message ?: cause.javaClass.simpleName
        return IllegalArgumentException("Legacy 模块 $packageName xposedminversion=${declaration.take(128)}：$detail", cause)
    }
    private const val ANDROID = "http://schemas.android.com/apk/res/android"
}
