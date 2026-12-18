package dev.kuangjia.container.store

import android.content.pm.ActivityInfo
import android.content.res.Resources
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

data class LaunchEntry(val name: String, val target: String, val label: String)
data class LauncherInspection(val entries: List<LaunchEntry>, val details: String)

/** Reads only MAIN/LAUNCHER declarations; eligibility comes from PackageManager's parsed ActivityInfo. */
object LauncherCatalog {
    const val MODULE_SETTINGS = "de.robv.android.xposed.category.MODULE_SETTINGS"
    fun eligible(enabled: Boolean, appEnabled: Boolean, exported: Boolean) = enabled && appEnabled && exported
    fun retain(selected: String?, names: List<String>): String? = selected?.takeIf { it in names }
    @JvmOverloads fun list(file: File, activities: Array<out ActivityInfo>, resources: Resources? = null): List<LaunchEntry> = inspect(file, activities, resources).entries
    @JvmOverloads fun inspect(file: File, activities: Array<out ActivityInfo>, resources: Resources?, category: String = "android.intent.category.LAUNCHER") =
        inspect(listOf(file), activities, resources, category)
    internal fun inspect(files: List<File>, activities: Array<out ActivityInfo>, resources: Resources?, category: String = "android.intent.category.LAUNCHER"): LauncherInspection {
        val names = files.flatMapTo(linkedSetOf()) { file ->
            ZipFile(file).use { zip ->
                val entry = zip.getEntry("AndroidManifest.xml") ?: error("Missing manifest: ${file.name}")
                require(entry.size in 8..(8 * 1024 * 1024)) { "Manifest too large" }
                val bytes = ByteArray(entry.size.toInt())
                zip.getInputStream(entry).use { input ->
                    java.io.DataInputStream(input).readFully(bytes)
                    require(input.read() == -1) { "Invalid manifest length" }
                }
                parseNames(bytes, category) { resources?.getString(it) }
            }
        }
        val declarations = ActivityDeclarations.unique(activities)
        val notes = names.map { name ->
            val a = declarations.firstOrNull { qualify(it.packageName, name) == it.name }
            if (a == null) "candidate=$name rejected=missing_ActivityInfo" else
                "candidate=$name component=${a.name} target=${a.targetActivity} enabled=${a.enabled} appEnabled=${a.applicationInfo?.enabled} exported=${a.exported}"
        }
        val entries = declarations.filter { activity ->
            eligible(activity.enabled, activity.applicationInfo.enabled, activity.exported) &&
                names.any { qualify(activity.packageName, it) == activity.name }
        }.map { LaunchEntry(it.name, it.targetActivity?.let { target -> qualify(it.packageName, target) } ?: it.name,
            runCatching { it.nonLocalizedLabel?.toString() ?: if (it.labelRes != 0) resources?.getString(it.labelRes) else null }.getOrNull() ?: it.name.substringAfterLast('.')) }
            .sortedBy { it.name }
        return LauncherInspection(entries, (notes + "result=${if(entries.isEmpty()) "NO_ELIGIBLE_ENTRY" else "READY"} candidates=${names.size} entries=${entries.size}").joinToString("\n"))
    }
    fun qualify(pkg: String, name: String) = if (name.startsWith('.')) pkg + name else if ('.' !in name) "$pkg.$name" else name
    @JvmOverloads fun launchNames(bytes: ByteArray, category: String = "android.intent.category.LAUNCHER"): Set<String> = parseNames(bytes, category) { null }
    private fun parseNames(bytes: ByteArray, category: String, resolve: (Int) -> String?): Set<String> {
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var stage = "header"
        var pos = 0
        try {
        fun range(at: Int, size: Int, end: Int = bytes.size) { require(at >= 0 && size >= 0 && at <= end && size <= end-at) { "out of bounds" } }
        fun u16(at: Int) = b.getShort(at).toInt() and 65535
        range(0,8)
        require(u16(0) == 3) { "Unsupported manifest encoding" }
        require(b.getInt(4) == bytes.size && u16(2) >= 8) { "Invalid document size" }
        var strings = emptyList<String>(); pos = u16(2)
        var resourceIds = emptyList<Int>()
        val stack = mutableListOf<String>()
        var filterDepth = -1
        var component: String? = null; var main = false; var launcher = false; var filter = false
        val result = linkedSetOf<String>()
        while (pos < bytes.size) {
            stage = "chunk"; range(pos,8)
            val type = u16(pos); val size = b.getInt(pos + 4)
            val header = u16(pos+2)
            require(header >= 8 && size >= header && size <= bytes.size - pos) { "Invalid manifest chunk" }
            if (type == 1) {
                stage = "string_pool"; require(header >= 28)
                val count = b.getInt(pos+8); val flags = b.getInt(pos+16); val start = pos+b.getInt(pos+20)
                require(count >= 0 && count <= (size-u16(pos+2))/4)
                require(start >= pos+header+count*4 && start <= pos+size)
                strings = (0 until count).map { index ->
                    val offset=b.getInt(pos+header+index*4); require(offset >= 0 && offset < pos+size-start)
                    var p = start+offset
                    fun length8(): Int { range(p,1,pos+size); val first=bytes[p++].toInt() and 255; return if(first and 128 == 0) first else { range(p,1,pos+size); ((first and 127) shl 8) or (bytes[p++].toInt() and 255) } }
                    if(flags and 256 != 0) { length8(); val n=length8(); range(p,n+1,pos+size); require(bytes[p+n].toInt()==0); String(bytes,p,n,Charsets.UTF_8) }
                    else { range(p,2,pos+size); var n=u16(p); p+=2; if(n and 32768 != 0) { range(p,2,pos+size); n=((n and 32767) shl 16) or u16(p); p+=2 }; require(n>=0 && n <= (pos+size-p-2)/2); require(u16(p+n*2)==0); String(bytes,p,n*2,Charsets.UTF_16LE) }
                }
            } else if (type == 0x180) {
                stage = "resource_map"; require((size-header)%4 == 0)
                resourceIds=(0 until (size-header)/4).map { b.getInt(pos+header+it*4) }
            } else if (type == 0x102) {
                stage = "start_element"; require(header >= 16); range(pos+header,20,pos+size)
                val ext=pos+header
                val tag = strings[b.getInt(ext+4)]
                val attributeStart=ext+u16(ext+8); val attributeSize=u16(ext+10); val count=u16(ext+12)
                require(u16(ext+8)>=20 && attributeSize>=20); range(attributeStart,attributeSize*count,pos+size)
                var name: String? = null
                val parent=stack.lastOrNull()
                val needsName=(tag in setOf("activity","activity-alias") && parent=="application") || (tag in setOf("action","category") && filter && stack.size==filterDepth+1)
                repeat(count) { index ->
                    val p=attributeStart+index*attributeSize
                    require(attributeSize >= 20 && p+20 <= pos+size)
                    val key=b.getInt(p+4); val ns=b.getInt(p); val id=resourceIds.getOrNull(key) ?: 0
                    if(needsName && (id==0x01010003 || (id==0 && ns>=0 && strings[ns]=="http://schemas.android.com/apk/res/android" && strings[key]=="name"))) {
                        stage = "android:name:$tag"
                        val raw=b.getInt(p+8)
                        val data=b.getInt(p+16)
                        name=when(bytes[p+15].toInt() and 255) {
                            3 -> strings[data]
                            1 -> resolve(data) ?: error("Unresolved name resource 0x${data.toUInt().toString(16)}")
                            else -> if(raw >= 0) strings[raw] else error("Unsupported name value")
                        }
                        require(!name.isNullOrBlank())
                    }
                }
                when(tag) {
                    "activity", "activity-alias" -> if(parent=="application") component=name ?: error("Missing component name")
                    "intent-filter" -> if(parent in setOf("activity","activity-alias")) { filter=component != null; filterDepth=stack.size; main=false; launcher=false }
                    "action" -> if(filter && stack.size==filterDepth+1 && name=="android.intent.action.MAIN") main=true
                    "category" -> if(filter && stack.size==filterDepth+1 && name==category) launcher=true
                }
                stack += tag
            } else if(type == 0x103) {
                stage = "end_element"; require(header >= 16); range(pos+header,8,pos+size)
                val tag=strings[b.getInt(pos+header+4)]
                require(stack.lastOrNull()==tag) { "Unbalanced XML" }; stack.removeAt(stack.lastIndex)
                when(tag) {
                    "intent-filter" -> if(stack.size==filterDepth) { if(filter && main && launcher) component?.let { result.add(it) }; filter=false; filterDepth=-1 }
                    "activity", "activity-alias" -> if(stack.lastOrNull()=="application") component=null
                }
            }
            pos += size
        }
        require(stack.isEmpty() && strings.isNotEmpty()) { "Incomplete XML" }
        return result
        } catch(e: Exception) { throw IllegalArgumentException("启动清单解析失败 stage=$stage offset=$pos: ${e.message}",e) }
    }
}
