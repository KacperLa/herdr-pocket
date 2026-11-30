package dev.kaspy.herdr

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import org.json.JSONObject

/*
 * Lucid wire contract shared by the SSH transport, discovery, and the chat UI.
 * Android-free so the standalone transport fixture can compile and test it.
 */

internal val lucidPaneId=Regex("[A-Za-z0-9]{1,40}:p[A-Za-z0-9]{1,40}")
internal data class LucidAdvertisement(val paneId:String,val label:String,val socketPath:String,val herdrSession:String?=null)
internal val lucidIndexedSocketName=Regex("p2-([0-9a-f]{20})\\.sock")

/** Stable 20-hex socket key for one Herdr session and pane. */
internal fun lucidPaneIndex(session:String?,paneId:String):String? {
    if(!lucidPaneId.matches(paneId)) return null
    val scope=session ?: "default"
    if(TuiAgents.parseSession(scope)!=scope) return null
    val raw="lucid-pocket-v2\u0000$scope\u0000$paneId".toByteArray(Charsets.UTF_8)
    return java.security.MessageDigest.getInstance("SHA-256").digest(raw).take(10)
        .joinToString("") {it.toUByte().toString(16).padStart(2,'0')}
}

internal fun lucidIndexedSocketKey(path:String):String? =
    lucidIndexedSocketName.matchEntire(path.substringAfterLast('/'))?.groupValues?.get(1)

internal const val LUCID_DESCRIPTION_MAX_BYTES=1024

internal fun isLucidRegistrySocketName(name:String):Boolean = lucidIndexedSocketName.matches(name)

internal fun lucidRegistryDir(home:String):String? =
    if(!home.startsWith("/") || home.any(Char::isISOControl) ||
        home.trimEnd('/').split('/').any {it=="." || it==".."}) null
    else "${home.trimEnd('/')}/.lucid-pocket"

/** Absolute registry socket path, bounded to the UNIX socket address limit. */
internal fun lucidSocketPath(home:String,name:String):String? {
    if(!isLucidRegistrySocketName(name)) return null
    val dir=lucidRegistryDir(home) ?: return null
    return "$dir/$name".takeIf {it.toByteArray(Charsets.UTF_8).size<=103}
}

internal fun parseLucidDescription(row:JSONObject,socketPath:String):LucidAdvertisement? {
    if(row.opt("version")!=1) return null
    val id=row.opt("paneId") as? String ?: return null
    val label=row.opt("label") as? String ?: return null
    if(!lucidPaneId.matches(id) || label.length>100) return null
    val session=if(row.has("herdrSession")) (row.opt("herdrSession") as? String)
        ?.takeIf {TuiAgents.parseSession(it)==it} ?: return null else null
    return LucidAdvertisement(id,lucidSafeDisplay(label,100).ifBlank {"Lucid ACP"},socketPath,session)
}

internal class LucidTunnel(val input:InputStream,val output:OutputStream,private val disconnect:()->Unit) : AutoCloseable {
    private val closed=java.util.concurrent.atomic.AtomicBoolean()
    override fun close() {if(closed.compareAndSet(false,true)) disconnect()}
}

/** One newline-delimited JSON record. */
internal fun readLucidRecord(input:InputStream,maxBytes:Int=410000):JSONObject? {
    val bytes=ByteArrayOutputStream()
    while(true) {
        val next=input.read()
        if(next==-1) return if(bytes.size()==0) null else throw IOException("Incomplete Lucid event")
        if(next==10) return JSONObject(bytes.toString("UTF-8"))
        if(bytes.size()>=maxBytes) throw IOException("Lucid event is too large")
        bytes.write(next)
    }
}

internal fun lucidSafeDisplay(text:String,max:Int=16000)=text.take(max).filterNot {
    (it.isISOControl() && it!='\n' && it!='\t') || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069'
}


internal data class LucidBashApproval(val command:String,val cwd:String)

internal fun lucidBashApproval(row:JSONObject):LucidBashApproval? {
    val shell=row.optJSONObject("shell") ?: return null
    val command=shell.opt("command") as? String ?: return null
    val cwd=shell.opt("cwd") as? String ?: return null
    // Never display a sanitized or truncated substitute for a command we can approve.
    fun reviewable(value:String,max:Int,multiLine:Boolean):Boolean =
        value.isNotBlank() && value.length<=max && value.none { ch ->
            !(multiLine && ch=='\n') && (ch.isISOControl() || ch.category in setOf(
                CharCategory.FORMAT,CharCategory.LINE_SEPARATOR,CharCategory.PARAGRAPH_SEPARATOR))
        }
    if(!reviewable(command,8000,true) || !reviewable(cwd,1024,false) || !cwd.startsWith("/")) return null
    return LucidBashApproval(command,cwd)
}
