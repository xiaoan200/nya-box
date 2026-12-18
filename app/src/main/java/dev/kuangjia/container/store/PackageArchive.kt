package dev.kuangjia.container.store

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.SigningInfo
import android.content.res.XmlResourceParser
import android.os.Build
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.zip.ZipFile

internal data class PartManifest(
    val pkg: String, val version: Long, val name: String, val feature: Boolean,
    val parent: String?, val configFor: String?, val isolated: Boolean, val required: Boolean,
    val needs: Set<String>, val provides: Set<String>, val hasCode: Boolean,
    val components: Set<String>, val moduleMarker: Boolean
)

internal object PackageArchive {
    private const val ANDROID = "http://schemas.android.com/apk/res/android"
    private const val MANIFEST = "AndroidManifest.xml"
    @Suppress("DEPRECATION")
    private const val FULL = PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES or
        PackageManager.GET_PROVIDERS or PackageManager.GET_RECEIVERS or PackageManager.GET_META_DATA or
        PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES or
        PackageManager.GET_PERMISSIONS or PackageManager.MATCH_DISABLED_COMPONENTS
    private val componentTags = setOf("activity", "activity-alias", "service", "provider", "receiver")

    // A one-file resource view makes this lookup unambiguous even when all members have a manifest.
    fun <T> withManifest(context: Context, file: File, read: (XmlResourceParser) -> T): T {
        if (Build.VERSION.SDK_INT >= 35) return context.packageManager.parseAndroidManifest(file) { read(it) }
        val descriptor = ApplicationInfo().apply {
            packageName = context.packageName
            sourceDir = file.path; publicSourceDir = file.path
        }
        return context.packageManager.getResourcesForApplication(descriptor).assets
            .openXmlResourceParser(MANIFEST).use(read)
    }

    fun manifest(context: Context, file: File): PartManifest {
        ZipFile(file).use { zip ->
            val manifest = zip.getEntry(MANIFEST) ?: error("缺少 APK 清单：归档请一次单选一个，不要和 APK 混选或嵌套")
            require(manifest.size in 8..(8L * 1024 * 1024)) { "安装包清单大小异常" }
        }
        return withManifest(context, file) { xml ->
            // XmlBlock.next() may emit START_DOCUMENT even for a freshly opened parser.
            while (xml.eventType != XmlPullParser.START_TAG && xml.eventType != XmlPullParser.END_DOCUMENT) xml.next()
            require(xml.eventType == XmlPullParser.START_TAG && xml.name == "manifest" && xml.namespace.isNullOrEmpty()) { "无效的 APK 清单" }
            fun attr(key: String) = xml.getAttributeValue(ANDROID, key)
            // bundletool 1.17.1 also emits split types in the distribution namespace.
            fun types(key: String) = listOfNotNull(attr(key), xml.getAttributeValue("http://schemas.android.com/apk/distribution", key))
                .flatMap { it.split(',') }.map(String::trim).filter(String::isNotEmpty).toSet()
            val pkg = xml.getAttributeValue(null, "package") ?: error("APK 未声明包名")
            require(ModulePolicy.safePackage(pkg) && pkg != context.packageName) { "无效的包名或尝试导入宿主自身：$pkg" }
            val version = (xml.getAttributeIntValue(ANDROID, "versionCodeMajor", 0).toLong() shl 32) or
                (xml.getAttributeIntValue(ANDROID, "versionCode", 0).toLong() and 0xffffffffL)
            val name = xml.getAttributeValue(null, "split").orEmpty()
            val feature = xml.getAttributeBooleanValue(ANDROID, "isFeatureSplit", false)
            val config = xml.getAttributeValue(null, "configForSplit")?.takeIf { it.isNotEmpty() }
            val isolated = xml.getAttributeBooleanValue(ANDROID, "isolatedSplits", false)
            var required = xml.getAttributeBooleanValue(ANDROID, "isSplitRequired", false)
            val needs = types("requiredSplitTypes"); val provides = types("splitTypes")
            var parent: String? = null
            var code = name.isEmpty() || feature
            var marker = false
            var applicationDepth: Int? = null
            val components = linkedSetOf<String>()
            while (xml.next() != XmlPullParser.END_DOCUMENT) {
                if (xml.eventType == XmlPullParser.END_TAG) {
                    if (xml.name == "application" && xml.depth == applicationDepth) applicationDepth = null
                    continue
                }
                if (xml.eventType != XmlPullParser.START_TAG || !xml.namespace.isNullOrEmpty()) continue
                when {
                    xml.depth == 2 && xml.name == "uses-split" -> {
                        require(parent == null) { "重复的 uses-split：$name" }
                        parent = attr("name")?.takeIf { it.isNotEmpty() } ?: error("$name 未声明功能依赖名")
                    }
                    xml.depth == 2 && xml.name == "application" -> {
                        applicationDepth = xml.depth
                        code = xml.getAttributeBooleanValue(ANDROID, "hasCode", true)
                        required = required || xml.getAttributeBooleanValue(ANDROID, "isSplitRequired", false)
                    }
                    applicationDepth != null && xml.depth == applicationDepth + 1 && xml.name in componentTags -> {
                        val raw = attr("name")
                        if (!raw.isNullOrEmpty() && !raw.startsWith('@')) components += "${xml.name}:${LauncherCatalog.qualify(pkg, raw)}"
                    }
                    applicationDepth != null && xml.depth == applicationDepth + 1 &&
                        xml.name == "meta-data" && attr("name") == "xposedmodule" ->
                        marker = xml.getAttributeBooleanValue(ANDROID, "value", false)
                }
            }
            PartManifest(pkg, version, name, feature, parent, config, isolated, required, needs, provides, code, components, marker)
        }
    }

    fun validate(parts: List<PartManifest>) {
        require(parts.size in 1..ApkSet.MAX_PARTS && parts.count { it.name.isEmpty() } == 1) { "请同时选择同一应用的一个基础包和所有必需分包" }
        val base = parts.single { it.name.isEmpty() }
        require(parts.all { it.pkg == base.pkg && it.version == base.version }) { "混入了不同包名或版本的 APK" }
        val names = parts.associateBy { it.name }
        require(names.size == parts.size) { "拆分包名称重复" }
        require(!base.feature && base.parent == null && base.configFor == null) { "基础包标识无效" }
        require(parts.size == 1 || parts.none { it.isolated }) { "此应用需要隔离式功能分包，当前不支持" }
        require(!base.required || parts.size > 1) { "该应用需要拆分 APK，请同时选择所需分包" }
        val provided = parts.flatMap { it.provides }.toSet()
        for (p in parts) {
            val missing = p.needs - provided
            require(missing.isEmpty()) { "${p.name.ifEmpty { "基础包" }} 缺少必需分包类型：${missing.joinToString()}" }
            if (p.name.isEmpty()) continue
            if (p.feature) {
                require(p.configFor == null) { "功能包 ${p.name} 不能同时是配置包" }
                val seen = hashSetOf(p.name)
                var next = p.parent
                while (next != null) {
                    require(seen.add(next)) { "功能包循环依赖：$next" }
                    val dependency = names[next]?.takeIf { it.feature } ?: error("缺少依赖功能包：$next")
                    next = dependency.parent
                }
                require(!p.required || parts.any { it.configFor == p.name }) { "缺少 ${p.name} 的必需配置包" }
            } else {
                require(p.parent == null && (p.configFor == null || names[p.configFor]?.feature == true)) { "配置包 ${p.name} 缺少对应功能：${p.configFor}" }
                require(p.components.isEmpty()) { "配置包不得声明组件：${p.name}" }
            }
        }
    }

    fun signers(signing: SigningInfo?): List<String> = signing?.apkContentsSigners.orEmpty().map {
        MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).hexDigest()
    }.sorted().also { require(it.isNotEmpty()) { "无法验证 APK 签名" } }

    private fun componentKey(kind: String, packageName: String, name: String) =
        "$kind:" + LauncherCatalog.qualify(packageName, name)

    private fun activityKey(packageName: String, info: android.content.pm.ActivityInfo) =
        componentKey(if (info.targetActivity == null) "activity" else "activity-alias", packageName, info.name)

    private fun componentKeys(info: PackageInfo): Set<String> = buildSet {
        val pkg = info.packageName ?: return@buildSet
        info.activities.orEmpty().forEach { add(activityKey(pkg, it)) }
        info.services.orEmpty().forEach { add(componentKey("service", pkg, it.name)) }
        info.receivers.orEmpty().forEach { add(componentKey("receiver", pkg, it.name)) }
        info.providers.orEmpty().forEach { add(componentKey("provider", pkg, it.name)) }
    }

    @Suppress("DEPRECATION")
    fun parse(pm: PackageManager, base: File, apkSet: ApkSet? = null, details: Boolean = false): PackageInfo {
        val dir = base.absoluteFile.parentFile ?: error("安装包缺少父目录")
        val files = apkSet?.files(dir) ?: listOf(base)
        if (apkSet != null) {
            check(Build.VERSION.SDK_INT >= 36) { "拆分包逐件验签需 Android 16 或更高版本；普通单 APK 不受影响" }
            require(base == files.first() && !Files.isSymbolicLink(dir.toPath())) { "拆分包路径无效" }
            require(dir.listFiles()?.filter { it.name.endsWith(".apk", true) }?.toSet() == files.toSet()) { "拆分包目录成员不符，请重新导入整组" }
            files.forEachIndexed { i, file ->
                check(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() == apkSet.parts[i].bytes && file.canRead()) {
                    "拆分成员缺失或大小不符：${apkSet.parts[i].name.ifEmpty { "base" }}"
                }
            }
        }
        val path = if (apkSet == null) base.path else dir.path
        val flags = if (details) PackageManager.GET_ACTIVITIES or PackageManager.MATCH_DISABLED_COMPONENTS else FULL
        val info = pm.getPackageArchiveInfo(path, flags) ?: error(if (apkSet == null) "无法解析 APK" else "系统无法完整解析或验签此组 APK，请检查签名与依赖")
        val ai = checkNotNull(info.applicationInfo) { "缺少应用信息" }
        if (apkSet != null) {
            val names = apkSet.parts.drop(1).map { it.name }
            val paths = files.drop(1).map { it.path }
            // Accept equivalent /data/data and /data/user/0 spellings only for the exact same files.
            check(info.splitNames.orEmpty().toList() == names && ai.splitNames.orEmpty().toList() == names &&
                ai.apkFiles().map { it.canonicalFile } == files.map { it.canonicalFile } &&
                info.splitRevisionCodes?.size == names.size) { "系统返回的拆分成员不完整或路径错位" }
            ai.splitSourceDirs = paths.toTypedArray()
            ai.splitPublicSourceDirs = paths.toTypedArray()
        } else require(info.splitNames.isNullOrEmpty() && ai.splitSourceDirs.isNullOrEmpty()) { "请导入完整拆分包" }
        ai.sourceDir = base.path; ai.publicSourceDir = base.path
        return info
    }

    fun verify(info: PackageInfo, files: List<File>, manifests: List<PartManifest>): List<String> {
        val ai = checkNotNull(info.applicationInfo)
        val base = manifests.first()
        require(info.packageName == base.pkg && info.longVersionCode == base.version) { "安装包身份不符" }
        val certs = signers(info.signingInfo)
        require(files.size > 1 || ai.metaData?.getBoolean("com.android.vending.splits.required", false) != true) { "该应用需要 split APK，请选择完整安装包" }
        if (files.size == 1) return certs
        if (Build.VERSION.SDK_INT < 36) error("当前系统无法对拆分成员逐一验签")
        require(ai.minSdkVersion <= Build.VERSION.SDK_INT) { "此应用需要 Android API ${ai.minSdkVersion}" }
        val scheme = if (ai.targetSdkVersion >= 30) SigningInfo.VERSION_SIGNING_BLOCK_V2 else SigningInfo.VERSION_JAR
        val declared = componentKeys(info)
        files.forEachIndexed { index, file ->
            val part = manifests[index]
            val label = part.name.ifEmpty { "base" }
            val verified = try { PackageManager.getVerifiedSigningInfo(file.path, scheme) }
                catch (e: Exception) { throw IllegalArgumentException("$label 验签失败：${e.message}", e) }
            require(signers(verified) == certs) { "拆分包签名与基础包不一致：$label" }
            check(declared.containsAll(part.components)) { "系统解析遗漏组件：$label ${(part.components - declared).first()}" }
        }
        return certs
    }
}
