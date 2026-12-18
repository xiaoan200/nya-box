package dev.kuangjia.container.store

import org.json.JSONArray
import org.json.JSONObject

/** A bounded projection of android.bundle.BuildApksResult (commands.proto / targeting.proto).
 * Both index formats feed the same selector. Unknown targeting must never turn into a wildcard. */
internal object BundleWire {
    private enum class Kind { STRING, INT, BOOL, WRAPPED, ENTRY, VARIANT, SET, MODULE, APK, SPLIT, STANDALONE,
        VARIANT_TARGET, APK_TARGET, MODULE_TARGET, SDK_RUNTIME, FEATURE_MATCH, FEATURE,
        SDK_RANGE, SDK, ABI_RANGE, ABI, MULTI_RANGE, MULTI, DPI_RANGE, DPI, LANGUAGE, ASSET_SET, ASSET }
    private data class Field(val name: String, val kind: Kind, val repeated: Boolean = false)
    private fun one(name: String, kind: Kind) = Field(name, kind)
    private fun many(name: String, kind: Kind) = Field(name, kind, true)
    private fun choices(kind: Kind) = mapOf(1 to many("value", kind), 2 to many("alternatives", kind))
    private val fields = mapOf(
        Kind.ENTRY to mapOf(1 to many("variant", Kind.VARIANT), 3 to many("assetSliceSet", Kind.ASSET_SET), 4 to one("packageName", Kind.STRING)),
        Kind.VARIANT to mapOf(1 to one("targeting", Kind.VARIANT_TARGET), 2 to many("apkSet", Kind.SET), 3 to one("variantNumber", Kind.INT)),
        Kind.SET to mapOf(1 to one("moduleMetadata", Kind.MODULE), 2 to many("apkDescription", Kind.APK)),
        Kind.MODULE to mapOf(1 to one("name", Kind.STRING), 2 to one("onDemandDeprecated", Kind.BOOL), 3 to one("isInstant", Kind.BOOL),
            4 to many("dependencies", Kind.STRING), 5 to one("targeting", Kind.MODULE_TARGET), 6 to one("deliveryType", Kind.INT),
            7 to one("moduleType", Kind.INT)),
        Kind.APK to mapOf(1 to one("targeting", Kind.APK_TARGET), 2 to one("path", Kind.STRING),
            3 to one("splitApkMetadata", Kind.SPLIT), 4 to one("standaloneApkMetadata", Kind.STANDALONE)),
        Kind.SPLIT to mapOf(1 to one("splitId", Kind.STRING), 2 to one("isMasterSplit", Kind.BOOL)),
        Kind.STANDALONE to mapOf(1 to many("fusedModuleName", Kind.STRING), 3 to one("splitId", Kind.STRING)),
        Kind.VARIANT_TARGET to mapOf(1 to one("sdkVersionTargeting", Kind.SDK_RANGE), 2 to one("abiTargeting", Kind.ABI_RANGE),
            3 to one("screenDensityTargeting", Kind.DPI_RANGE), 4 to one("multiAbiTargeting", Kind.MULTI_RANGE), 6 to one("sdkRuntimeTargeting", Kind.SDK_RUNTIME)),
        Kind.APK_TARGET to mapOf(1 to one("abiTargeting", Kind.ABI_RANGE), 3 to one("languageTargeting", Kind.LANGUAGE),
            4 to one("screenDensityTargeting", Kind.DPI_RANGE), 5 to one("sdkVersionTargeting", Kind.SDK_RANGE), 7 to one("multiAbiTargeting", Kind.MULTI_RANGE)),
        Kind.MODULE_TARGET to mapOf(1 to one("sdkVersionTargeting", Kind.SDK_RANGE), 2 to many("deviceFeatureTargeting", Kind.FEATURE_MATCH)),
        Kind.FEATURE_MATCH to mapOf(1 to one("requiredFeature", Kind.FEATURE)),
        Kind.FEATURE to mapOf(1 to one("featureName", Kind.STRING), 2 to one("featureVersion", Kind.INT)),
        Kind.SDK_RUNTIME to mapOf(1 to one("requiresSdkRuntime", Kind.BOOL)),
        Kind.SDK_RANGE to choices(Kind.SDK), Kind.SDK to mapOf(1 to one("min", Kind.WRAPPED)),
        Kind.ABI_RANGE to choices(Kind.ABI), Kind.ABI to mapOf(1 to one("alias", Kind.INT)),
        Kind.MULTI_RANGE to choices(Kind.MULTI), Kind.MULTI to mapOf(1 to many("abi", Kind.ABI)),
        Kind.DPI_RANGE to choices(Kind.DPI), Kind.DPI to mapOf(1 to one("densityAlias", Kind.INT), 2 to one("densityDpi", Kind.INT)),
        Kind.LANGUAGE to choices(Kind.STRING),
        Kind.ASSET_SET to mapOf(1 to one("assetModuleMetadata", Kind.ASSET)),
        Kind.ASSET to mapOf(2 to one("onDemandDeprecated", Kind.BOOL), 4 to one("deliveryType", Kind.INT)),
        Kind.WRAPPED to mapOf(1 to one("value", Kind.INT))
    )
    private val extensible = setOf(Kind.ENTRY, Kind.VARIANT, Kind.STANDALONE, Kind.ASSET_SET, Kind.ASSET)

    fun decode(data: ByteArray): JSONObject = Reader(data).message(Kind.ENTRY, data.size)

    private class Reader(private val data: ByteArray) {
        private var offset = 0
        private var remaining = 100_000
        private fun smallInt(end: Int): Int {
            var result = 0
            for (shift in 0..28 step 7) {
                require(offset < end) { "toc.pb 数值截断" }
                val byte = data[offset++].toInt() and 255
                require(shift < 28 || byte < 8) { "toc.pb 整数溢出" }
                result = result or ((byte and 127) shl shift)
                if (byte < 128) return result
            }
            error("toc.pb 数值无效")
        }
        fun message(kind: Kind, end: Int): JSONObject {
            val result = JSONObject()
            val spec = fields.getValue(kind)
            while (offset < end) {
                require(--remaining >= 0) { "toc.pb 节点过多" }
                val tag = smallInt(end)
                val id = tag ushr 3; val wire = tag and 7
                require(id > 0) { "toc.pb 字段号无效" }
                val field = spec[id]
                val size = when (wire) {
                    0 -> 0
                    1 -> 8
                    2 -> smallInt(end)
                    5 -> 4
                    else -> error("toc.pb 未支持的编码 $wire")
                }
                require(size <= end - offset) { "toc.pb 字段越界" }
                val limit = offset + size
                if (field == null) {
                    if (kind !in extensible && !(kind == Kind.APK && id == 10)) {
                        result.put("unsupported:$id", true)
                    }
                    if (wire == 0) smallInt(end) else offset = limit
                    continue
                }
                val scalar = field.kind == Kind.INT || field.kind == Kind.BOOL
                require(wire == (if (scalar) 0 else 2)) { "toc.pb 字段类型不符：${field.name}" }
                val value: Any = when (field.kind) {
                    Kind.INT -> smallInt(end)
                    Kind.BOOL -> smallInt(end).also { require(it <= 1) } == 1
                    Kind.STRING -> {
                        require(size <= 4096) { "toc.pb 字符串过长" }
                        data.decodeToString(offset, limit, throwOnInvalidSequence = true).also { offset = limit }
                    }
                    Kind.WRAPPED -> message(Kind.WRAPPED, limit).number("value")
                    else -> message(field.kind, limit)
                }
                if (field.repeated) {
                    val array = result.optJSONArray(field.name) ?: JSONArray().also { result.put(field.name, it) }
                    require(array.length() < 4096) { "toc.pb 列表过长" }
                    array.put(value)
                } else {
                    require(!result.has(field.name)) { "toc.pb 字段重复：${field.name}" }
                    result.put(field.name, value)
                }
            }
            return result
        }
    }
}
