package dev.kuangjia.container.runtime

import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Resources
import android.content.res.XmlResourceParser
import android.os.PatternMatcher
import android.util.TypedValue
import org.xmlpull.v1.XmlPullParser

/** A snapshot of supported filters from the selected imported APK, not from the installed host. */
internal class ServiceIntentCatalog private constructor(private val filters: Map<String, List<IntentFilter>>) {
    /** A missing, unsupported or ambiguous filter is never turned into a guest proxy request. */
    fun resolve(intent: Intent, packageName: String, services: Array<out ServiceInfo>, resolvedType: () -> String?): ServiceInfo? {
        if (intent.component != null || intent.`package` != packageName || intent.selector != null) return null
        val action = intent.action ?: return null // No action is not an action-only wildcard.
        val candidates = services.filter { service ->
            service.packageName == packageName && service.enabled && service.applicationInfo.enabled &&
                filters[service.name]?.any { it.hasAction(action) } == true
        }
        if (candidates.isEmpty()) return null
        val type = resolvedType()
        // Do not synthesize a priority winner for two components. Multiple matching filters of
        // one component are fine; filters with different actions/data are never merged.
        var target: ServiceInfo? = null
        for (service in candidates) {
            if (!filters.getValue(service.name).any { filter ->
                filter.match(action, type, intent.scheme, intent.data, intent.categories, "GuestService") >= 0
            }) continue
            check(target == null) { "Ambiguous implicit Service in imported package $packageName" }
            target = service
        }
        return target
    }

    companion object {
        val EMPTY = ServiceIntentCatalog(emptyMap())
        private const val ANDROID = "http://schemas.android.com/apk/res/android"
        private val FILTER_METADATA = setOf("label", "icon", "logo", "banner", "priority", "order", "autoVerify")
        private val NAME = setOf("name")
        private val DATA = setOf("mimeType", "scheme", "host", "port", "path", "pathPrefix", "pathPattern")

        fun read(resources: Resources, cookies: List<Int>, packageName: String): ServiceIntentCatalog {
            val merged = linkedMapOf<String, List<IntentFilter>>()
            for (cookie in cookies) {
                for ((name, filters) in read(resources, cookie, packageName).filters) {
                    require(merged.put(name, filters) == null) { "Duplicate Service declaration across splits: $name" }
                }
            }
            return ServiceIntentCatalog(merged)
        }

        fun read(resources: Resources, cookie: Int, packageName: String): ServiceIntentCatalog {
            check(cookie > 0) { "No APK cookie for Service manifest" }
            return resources.assets.openXmlResourceParser(cookie, "AndroidManifest.xml").use { xml ->
                while (xml.eventType != XmlPullParser.START_TAG && xml.eventType != XmlPullParser.END_DOCUMENT) xml.next()
                check(xml.name == "manifest" && xml.namespace.isNullOrEmpty() && xml.getAttributeValue(null, "package") == packageName) {
                    "Service manifest package mismatch"
                }
                val filters = linkedMapOf<String, List<IntentFilter>>()
                val names = hashSetOf<String>()
                xml.children {
                    if (plainTag("application")) children {
                        if (plainTag("service")) {
                            val rawName = value(resources, "name")
                            val name = when {
                                rawName.isNullOrEmpty() -> null
                                rawName.startsWith('.') -> packageName + rawName
                                '.' !in rawName -> "$packageName.$rawName"
                                else -> rawName
                            }
                            if (name != null) {
                                check(names.add(name)) { "Duplicate Service manifest declaration" }
                                val declared = mutableListOf<IntentFilter>()
                                children { if (plainTag("intent-filter")) readFilter(resources)?.let { declared += it } }
                                if (declared.isNotEmpty()) filters[name] = declared
                            }
                        }
                    }
                }
                ServiceIntentCatalog(filters)
            }
        }

        private fun XmlResourceParser.readFilter(resources: Resources): IntentFilter? {
            var supported = only(FILTER_METADATA)
            val filter = IntentFilter()
            children {
                if (supported) supported = try {
                    when {
                        plainTag("action") && only(NAME) -> filter.addAction(literalName())
                        plainTag("category") && only(NAME) -> filter.addCategory(literalName())
                        plainTag("data") && only(DATA) -> readData(resources, filter)
                        else -> throw IllegalArgumentException("Unsupported Service filter element or constraint")
                    }
                    // These declarations must be leaves. Do not silently discard nested restrictions.
                    var leaf = true
                    children { leaf = false }
                    leaf
                } catch (_: IntentFilter.MalformedMimeTypeException) {
                    false
                } catch (_: IllegalArgumentException) {
                    false
                } catch (_: Resources.NotFoundException) {
                    false
                }
            }
            if (!supported || filter.countActions() == 0) return null
            // IntentFilter would silently ignore these constraints without their prerequisites.
            if (filter.countDataAuthorities() != 0 && filter.countDataSchemes() == 0 ||
                filter.countDataPaths() != 0 && filter.countDataAuthorities() == 0) return null
            return filter
        }

        private fun XmlResourceParser.readData(resources: Resources, filter: IntentFilter) {
            value(resources, "mimeType")?.let(filter::addDataType)
            value(resources, "scheme")?.let(filter::addDataScheme)
            val host = value(resources, "host")
            val port = value(resources, "port")
            require(port == null || (host != null && port.toIntOrNull()?.let { it in 0..65535 } == true)) { "Invalid Service filter port" }
            if (host != null) filter.addDataAuthority(host, port)
            value(resources, "path")?.let { filter.addDataPath(it, PatternMatcher.PATTERN_LITERAL) }
            value(resources, "pathPrefix")?.let { filter.addDataPath(it, PatternMatcher.PATTERN_PREFIX) }
            value(resources, "pathPattern")?.let { filter.addDataPath(it, PatternMatcher.PATTERN_SIMPLE_GLOB) }
        }

        private fun XmlResourceParser.value(resources: Resources, name: String): String? {
            val raw = getAttributeValue(ANDROID, name) ?: return null
            val id = getAttributeResourceValue(ANDROID, name, 0)
            if (id == 0) {
                require(raw.isNotEmpty() && !raw.startsWith('@') && !raw.startsWith('?')) { "Unresolved Service filter value" }
                return raw
            }
            val value = TypedValue()
            resources.getValue(id, value, true)
            require(value.type == TypedValue.TYPE_STRING && value.changingConfigurations == 0) { "Unsupported Service filter resource" }
            return value.string.toString().also { require(it.isNotEmpty()) }
        }

        private fun XmlResourceParser.literalName(): String {
            val name = getAttributeValue(ANDROID, "name")
            require(!name.isNullOrEmpty() && !name.startsWith('@') && !name.startsWith('?') &&
                getAttributeResourceValue(ANDROID, "name", 0) == 0) { "Invalid Service filter name" }
            return name
        }

        private fun XmlResourceParser.plainTag(tag: String) = name == tag && namespace.isNullOrEmpty()
        private fun XmlResourceParser.only(names: Set<String>): Boolean = (0 until attributeCount).all {
            getAttributeNamespace(it) == ANDROID && getAttributeName(it) in names
        }

        /** Consume only immediate children, whether the caller understands them or not. */
        private inline fun XmlResourceParser.children(visit: XmlResourceParser.() -> Unit) {
            val parent = depth
            while (true) {
                when (next()) {
                    XmlPullParser.END_DOCUMENT -> error("Unterminated Service manifest element")
                    XmlPullParser.END_TAG -> if (depth == parent) return
                    XmlPullParser.START_TAG -> if (depth == parent + 1) visit()
                }
            }
        }
    }
}
