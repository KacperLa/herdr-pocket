package dev.kaspy.herdr

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import org.json.JSONArray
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

private const val MAX_LUCID_CHAT_RECORD = 8 * 1024 * 1024

/** A v3 chat record; large records carry a bounded UTF-8 byte length. */
internal fun readLucidChatRecord(input:InputStream):JSONObject? {
    val row=readLucidRecord(input) ?: return null
    if(row.optString("type")!="largeRecord") return row
    val size=row.optInt("bytes")
    if(size !in 400001..MAX_LUCID_CHAT_RECORD) throw IOException("Invalid Lucid record size")
    val payload=input.readNBytes(size)
    if(payload.size!=size || input.read()!=10) throw IOException("Incomplete Lucid record")
    return JSONObject(payload.toString(Charsets.UTF_8))
}

internal fun lucidSafeDisplay(text:String,max:Int=16000)=text.take(max).filterNot {
    (it.isISOControl() && it!='\n' && it!='\t') || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069'
}


internal data class LucidApprovalOption(val id:String,val name:String,val kind:String)

/**
 * A pending approval as the card renders it. A card is [Actionable] only with a cancel label and
 * at least one choice that has both an ID and a display name; any other shape is [Unusable] and
 * stays read-only so a partial prompt never shows an ambiguous button.
 */
internal sealed interface LucidApprovalCardModel {
    val title:String
    val description:String
    val detail:String

    data class Actionable(override val title:String,override val description:String,override val detail:String,
        val options:List<LucidApprovalOption>,val cancelLabel:String):LucidApprovalCardModel

    data class Unusable(override val title:String,override val description:String,
        override val detail:String):LucidApprovalCardModel
}

/** A string field's value; missing, explicit null and other JSON types do not pass. */
private fun JSONObject.lucidString(name:String):String? = opt(name) as? String

private fun lucidApprovalOption(value:Any?):LucidApprovalOption? {
    val option=value as? JSONObject ?: return null
    val id=option.lucidString("id")?.takeIf {it.isNotBlank()} ?: return null
    val name=option.lucidString("name")?.takeIf {it.isNotBlank()} ?: return null
    return LucidApprovalOption(id,name,option.lucidString("kind").orEmpty())
}

internal fun readLucidApprovalCard(row:JSONObject):LucidApprovalCardModel {
    val unusable=LucidApprovalCardModel.Unusable(
        row.lucidString("title").orEmpty(),
        row.lucidString("description").orEmpty(),
        row.lucidString("detail").orEmpty(),
    )
    val cancelLabel=row.lucidString("cancelLabel")?.takeIf {it.isNotBlank()} ?: return unusable
    val rawOptions=row.opt("options")
    if(rawOptions==null || rawOptions==JSONObject.NULL) return unusable
    val array=rawOptions as? JSONArray ?: return unusable
    val options=(0 until array.length()).map {lucidApprovalOption(array.opt(it)) ?: return unusable}
    if(options.isEmpty()) return unusable
    return LucidApprovalCardModel.Actionable(unusable.title,unusable.description,unusable.detail,
        options,cancelLabel)
}
