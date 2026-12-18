package dev.kuangjia.container.store

import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.util.Locale

/** Selection uses the application configuration, never the manager's UI-scale preview. */
internal data class ArchiveDevice(
    val sdk: Int, val abi: String?, val density: Int, val languages: Set<String>,
    val hasFeature: (String, Int) -> Boolean = { _, _ -> false }
) {
    companion object {
        fun current(context: Context): ArchiveDevice {
            val config = context.applicationContext.resources.configuration
            val locales = config.locales
            return ArchiveDevice(Build.VERSION.SDK_INT, processAbi(), config.densityDpi,
                (0 until locales.size()).map { language(locales[it].language) }.toSet(),
                context.packageManager::hasSystemFeature)
        }
        fun processAbi(): String? {
            val host = when (System.getProperty("os.arch")) {
                "aarch64", "arm64" -> "arm64-v8a"
                "amd64", "x86_64" -> "x86_64"
                else -> null
            }
            return host?.takeIf { it in Build.SUPPORTED_64_BIT_ABIS }
                ?: Build.SUPPORTED_64_BIT_ABIS.firstOrNull { it == "arm64-v8a" || it == "x86_64" }
        }
        fun language(tag: String): String = when (val code = tag.substringBefore('-').substringBefore('_').lowercase(Locale.ROOT)) {
            "he" -> "iw"
            "id" -> "in"
            "yi" -> "ji"
            else -> code
        }
    }
}

internal data class ArchiveMember(val path: String, val split: String? = null, val owner: String? = null)
internal data class ArchiveSelection(val type: String, val members: List<ArchiveMember>, val pkg: String = "",
                                     val version: Long? = null, val expectedNames: Set<String>? = null)

/** Match the chosen variant before considering any of its APKs. Paths never establish identity. */
internal class BundleCatalog(private val device: ArchiveDevice) {
    private val abiNames = listOf("UNSPECIFIED_CPU_ARCHITECTURE", "ARMEABI", "ARMEABI_V7A", "ARM64_V8A", "X86", "X86_64", "MIPS", "MIPS64", "RISCV64")
    private val densityNames = listOf("DENSITY_UNSPECIFIED", "NODPI", "LDPI", "MDPI", "TVDPI", "HDPI", "XHDPI", "XXHDPI", "XXXHDPI")
    private val dpiValues = listOf(0, 65535, 120, 160, 213, 240, 320, 480, 640)
    private val abi = when (device.abi) { "arm64-v8a" -> 3; "x86_64" -> 5; else -> -1 }

    private fun JSONObject.only(vararg keys: String) {
        val invalid = keys().asSequence().firstOrNull { it !in keys }
        require(invalid == null) { "APKS 含未支持的选型条件：${invalid?.take(80)}，请提供设备专用安装包" }
    }
    private fun JSONObject.enum(key: String, names: List<String>): Int {
        if (!has(key)) return 0
        val raw = get(key).toString()
        return (raw.toIntOrNull() ?: names.indexOf(raw)).also { require(it in names.indices) { "未知 $key：${raw.take(64)}" } }
    }
    private fun abiValue(value: JSONObject): Int {
        value.only("alias")
        return value.enum("alias", abiNames).also { require(it != 0) { "缺少 ABI 标识" } }
    }
    private fun dpi(value: JSONObject): Int {
        value.only("densityDpi", "densityAlias")
        require(value.has("densityDpi") xor value.has("densityAlias")) { "密度目标不明确" }
        return if (value.has("densityDpi")) value.number("densityDpi").also { require(it in 1..65535) }
            else dpiValues[value.enum("densityAlias", densityNames)].also { require(it > 0) }
    }
    private fun sdk(value: JSONObject): Int {
        value.only("min")
        return if (value.optJSONObject("min") != null) value.getJSONObject("min").number("value") else value.number("min")
    }
    private fun matches(dimension: String, spec: JSONObject): Boolean {
        if (spec.length() == 0) return true
        if (dimension == "sdkRuntimeTargeting") {
            spec.only("requiresSdkRuntime")
            return !spec.flag("requiresSdkRuntime")
        }
        spec.only("value", "alternatives")
        if (dimension == "languageTargeting") {
            val languages = spec.strings("value").map(ArchiveDevice::language)
            val other = spec.strings("alternatives").map(ArchiveDevice::language)
            return if (languages.isNotEmpty()) languages.any { it in device.languages } else device.languages.any { it !in other }
        }
        val values = spec.objects("value"); val alternatives = spec.objects("alternatives")
        if (values.isEmpty() && alternatives.isEmpty()) return true
        return when (dimension) {
            "sdkVersionTargeting" -> {
                require(values.size <= 1) { "重复的 SDK 下限" }
                val lower = values.singleOrNull()?.let(::sdk) ?: 0
                lower <= device.sdk && alternatives.map(::sdk).none { it > lower && it <= device.sdk }
            }
            "abiTargeting" -> if (values.isEmpty()) alternatives.none { abiValue(it) == abi } else values.any { abiValue(it) == abi }
            "multiAbiTargeting" -> {
                fun fits(v: JSONObject): Boolean {
                    v.only("abi")
                    val choices = v.objects("abi").map(::abiValue)
                    return choices.isNotEmpty() && choices.all { it == abi }
                }
                if (values.isEmpty()) alternatives.none(::fits) else values.any(::fits)
            }
            "screenDensityTargeting" -> {
                val own = values.map(::dpi); val other = alternatives.map(::dpi)
                val best = bestDensity(own + other, device.density)
                best in own
            }
            else -> error("不支持 APKS 设备条件：$dimension")
        }
    }
    private fun targeting(t: JSONObject, variant: Boolean): Boolean {
        if (variant) t.only("sdkVersionTargeting", "abiTargeting", "multiAbiTargeting", "screenDensityTargeting", "sdkRuntimeTargeting")
        else t.only("sdkVersionTargeting", "abiTargeting", "languageTargeting", "screenDensityTargeting", "multiAbiTargeting")
        return t.keys().asSequence().all { matches(it, t.getJSONObject(it)) }
    }
    private fun applies(meta: JSONObject): Boolean {
        val t = meta.child("targeting")
        t.only("sdkVersionTargeting", "deviceFeatureTargeting")
        if (!matches("sdkVersionTargeting", t.child("sdkVersionTargeting"))) return false
        return t.objects("deviceFeatureTargeting").all { condition ->
            condition.only("requiredFeature")
            val f = condition.getJSONObject("requiredFeature")
            f.only("featureName", "featureVersion")
            val name = f.text("featureName"); require(name.isNotBlank()) { "空的设备特性" }
            device.hasFeature(name, f.number("featureVersion"))
        }
    }
    private fun installTime(meta: JSONObject): Boolean = when (meta.enum("deliveryType", listOf("UNKNOWN_DELIVERY_TYPE", "INSTALL_TIME", "ON_DEMAND", "FAST_FOLLOW"))) {
        0 -> !meta.flag("onDemandDeprecated")
        1 -> true
        else -> false
    }
    private fun variant(root: JSONObject): JSONObject {
        val candidates = root.objects("variant").filter { v ->
            val groups = v.objects("apkSet")
            groups.isNotEmpty() && groups.any { group ->
                !group.getJSONObject("moduleMetadata").flag("isInstant") && group.objects("apkDescription").any {
                    it.has("splitApkMetadata") || it.has("standaloneApkMetadata")
                }
            } && targeting(v.child("targeting"), true)
        }
        require(candidates.isNotEmpty()) { "此 APKS 没有匹配的应用版本（SDK ${device.sdk} / ${device.abi} / ${device.density}dpi）" }
        return candidates.singleOrNull() ?: error("APKS 存在多个匹配版本，不能混装")
    }
    fun select(root: JSONObject): ArchiveSelection {
        require(root.objects("assetSliceSet").none { installTime(it.getJSONObject("assetModuleMetadata")) }) { "不支持依赖安装时资源包的 APKS" }
        val groups = variant(root).objects("apkSet")
        val modules = groups.associateBy { it.getJSONObject("moduleMetadata").text("name") }
        require(modules.size == groups.size && "base" in modules && modules.keys.none { it.isBlank() }) { "APKS 缺少基础模块或模块名称冲突" }
        val chosen = linkedSetOf<String>()
        val pending = hashSetOf<String>()
        fun include(name: String) {
            if (name in chosen) return
            require(pending.size < 64 && pending.add(name)) { "APKS 功能依赖过深或循环：$name" }
            val module = modules[name]?.getJSONObject("moduleMetadata") ?: error("APKS 缺少依赖模块：$name")
            module.only("name", "deliveryType", "isInstant", "dependencies", "targeting", "moduleType", "onDemandDeprecated")
            require(module.enum("moduleType", listOf("UNKNOWN_MODULE_TYPE", "FEATURE_MODULE", "ML_MODULE", "SDK_MODULE")) <= 1 &&
                !module.flag("isInstant") && applies(module)) { "功能模块不适用于当前设备：$name" }
            for (dependency in module.strings("dependencies")) include(dependency)
            pending.remove(name)
            chosen.add(name)
        }
        include("base")
        for ((name, group) in modules) {
            val meta = group.getJSONObject("moduleMetadata")
            if (name != "base" && installTime(meta) && !meta.flag("isInstant") && applies(meta)) include(name)
        }
        val result = mutableListOf<ArchiveMember>()
        for (name in chosen) {
            val all = modules.getValue(name).objects("apkDescription")
            val selected = all.filter { targeting(it.child("targeting"), false) }
            require(all.isNotEmpty() && selected.isNotEmpty()) { "APKS 模块 $name 缺少适用的 APK" }
            val standalones = selected.filter { it.has("standaloneApkMetadata") }
            if (standalones.isNotEmpty()) {
                require(chosen.size == 1 && selected.size == 1 && !selected.single().has("splitApkMetadata")) { "独立包和拆分包不能混用" }
                val apk = selected.single()
                apk.only("targeting", "path", "standaloneApkMetadata", "signingDescription")
                require(apk.getJSONObject("standaloneApkMetadata").text("splitId").isEmpty()) { "独立功能包不能代替主应用" }
                result += ArchiveMember(apk.text("path"), "", "base")
                continue
            }
            require(selected.count { it.child("splitApkMetadata").flag("isMasterSplit") } == 1) { "APKS 模块 $name 缺少唯一的主 APK" }
            // A language split is optional. A missing matching ABI must never silently yield a base-only install.
            for (key in listOf("abiTargeting", "multiAbiTargeting", "screenDensityTargeting")) {
                if (all.any { it.child("targeting").has(key) }) require(selected.any { it.child("targeting").has(key) }) {
                    "APKS 模块 $name 无匹配配置：$key / ${device.abi}"
                }
            }
            for (apk in selected) {
                apk.only("targeting", "path", "splitApkMetadata", "signingDescription")
                val meta = apk.getJSONObject("splitApkMetadata")
                meta.only("isMasterSplit", "splitId")
                val split = meta.text("splitId")
                require(if (meta.flag("isMasterSplit")) split == (if (name == "base") "" else name) else split.isNotBlank()) { "APKS 的主包或配置名不符：$name" }
                result += ArchiveMember(apk.text("path"), split, name)
            }
        }
        require(result.map { it.path }.distinct().size == result.size && result.map { it.split }.distinct().size == result.size) { "APKS 目录重复引用了同一 APK 或 split" }
        require(!root.has("packageName") || root.text("packageName").isNotBlank()) { "APKS 声明的包名为空" }
        return ArchiveSelection("APKS", result, root.text("packageName"))
    }

    companion object {
        /** As in bundletool, prefer downscaling to an equal amount of upscaling. */
        fun bestDensity(options: List<Int>, requested: Int): Int {
            val target = if (requested in 1..65533) requested else 160
            val candidates = options.distinct().sorted()
            require(candidates.isNotEmpty()) { "缺少密度目标" }
            if (65534 in candidates) return 65534
            val lower = candidates.lastOrNull { it <= target } ?: return candidates.first()
            val higher = candidates.firstOrNull { it >= target } ?: return lower
            return if ((2L * lower - target) * higher > target.toLong() * target) lower else higher
        }
    }
}
