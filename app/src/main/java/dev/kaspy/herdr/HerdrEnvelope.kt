package dev.kaspy.herdr

import org.json.JSONArray
import org.json.JSONObject

internal data class HerdrError(val code:String, val message:String)

/** One reader for the Herdr CLI/watcher reply envelope: `{"id":…,"result":…}` or `{"error":…}`. */
internal object HerdrEnvelope {
    fun parse(json:String)=JSONObject(json)

    fun error(root:JSONObject):HerdrError? = root.optJSONObject("error")?.let {error ->
        HerdrError(error.optString("code").take(80),(error.opt("message") as? String)?.take(512).orEmpty())
    }

    fun result(root:JSONObject?,type:String):JSONObject? =
        root?.takeIf {error(it)==null}?.optJSONObject("result")?.takeIf {it.opt("type")==type}

    fun snapshot(root:JSONObject):JSONObject? = result(root,"session_snapshot")?.optJSONObject("snapshot")

    fun bounded(array:JSONArray?,limit:Int):JSONArray? = array?.takeIf {it.length()<=limit}

    fun legacyRoot(root:JSONObject):JSONObject? = root.takeIf {it.optBoolean("pocket_legacy",false)}
}
