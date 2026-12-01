package dev.kaspy.herdr

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveVoiceSettingsUpgradeTest {
    @Test fun upgradeDeletesOnlyRetiredSettingsAndIsIdempotent() {
        val kept=mapOf("live_profile" to "FOSS_LIVE","live_relay_endpoint" to "https://voice.example",
            "live_bearer" to "fixture_encrypted_key",
            "unrelated" to 8)
        val preferences=(kept+mapOf("live_extractor_endpoint" to "https://old.example",
            "live_extractor_model" to "old-model","live_extractor_bearer" to "old_encrypted_key",
            "live_share_codex_progress" to true,"live_require_review" to true,"live_extractor_disable_thinking" to true,"live_extract_bottom_v1_fixturePane" to 2)).toMutableMap()
        var edits=0
        val prefs=stub(SharedPreferences::class.java) { _,name,_ ->
            when(name) {
                "getAll" -> preferences.toMap()
                "edit" -> {
                    edits++
                    val remove=mutableSetOf<String>()
                    stub(SharedPreferences.Editor::class.java) { editor,method,args ->
                        when(method) {
                            "remove" -> editor.also {remove.add(args[0] as String)}
                            "apply" -> remove.forEach(preferences::remove)
                            else -> error("Unexpected editor operation: $method")
                        }
                    }
                }
                else -> error("Unexpected preference operation: $name")
            }
        }
        PocketLiveVoice.removeRetiredSettings(prefs)
        assertEquals(kept,preferences)
        PocketLiveVoice.removeRetiredSettings(prefs)
        assertEquals(1,edits)
    }

    @Test fun savedKeyScopeRequiresSameEndpointAndBearerProfile() {
        val foss=LiveVoiceProfile.FOSS_LIVE
        val gpt=LiveVoiceProfile.GPT_LIVE
        val ticket=LiveVoiceProfile.RELAY_TICKET
        val saved=LiveVoiceProtocol.normalizeEndpoint("https://voice.example/v1/live/sessions")
        assertTrue(PocketLiveVoice.sameLiveKeyScope(foss,saved,foss,saved))
        assertFalse(PocketLiveVoice.sameLiveKeyScope(gpt,saved,foss,saved))
        assertFalse(PocketLiveVoice.sameLiveKeyScope(foss,"wss://another.example",foss,saved))
        assertFalse(PocketLiveVoice.sameLiveKeyScope(foss,null,foss,null))
        assertFalse(PocketLiveVoice.sameLiveKeyScope(ticket,saved,ticket,saved))
    }

    @Test fun autosaveRequiresCompleteSettingsAndLeavesUnchangedConnectionAlone() {
        val foss=LiveVoiceProfile.FOSS_LIVE
        val relay=LiveVoiceProfile.RELAY_TICKET
        val url=LiveVoiceProtocol.normalizeEndpoint("https://voice.example")
        assertEquals(LiveVoiceConnectionStatus.INVALID_URL,
            liveVoiceConnectionStatus(foss,null,"fixture-key",false,false))
        assertEquals(LiveVoiceConnectionStatus.MISSING_KEY,
            liveVoiceConnectionStatus(foss,url,"",false,false))
        assertEquals(LiveVoiceConnectionStatus.INVALID_KEY,
            liveVoiceConnectionStatus(foss,url,"bad key",true,true))
        assertEquals(LiveVoiceConnectionStatus.UNCHANGED,
            liveVoiceConnectionStatus(foss,url,"",true,true))
        assertEquals(LiveVoiceConnectionStatus.READY,
            liveVoiceConnectionStatus(foss,url,"replacement-key",true,true))
        assertEquals(LiveVoiceConnectionStatus.READY,
            liveVoiceConnectionStatus(foss,url,"fixture-key",false,false))
        assertEquals(LiveVoiceConnectionStatus.READY,
            liveVoiceConnectionStatus(relay,url,"",false,false))
        assertEquals(LiveVoiceConnectionStatus.UNCHANGED,
            liveVoiceConnectionStatus(relay,url,"",false,true))
    }

    @Test fun taskSettingsAutosaveRejectsInvalidKeyAndKeepsUnchangedSettings() {
        val url=LiveTaskComposer.endpoint("https://tasks.example/v1")
        assertEquals(LiveTaskSettingsStatus.INVALID_URL,
            liveTaskSettingsStatus(null,"mock-model","valid-key",false,false))
        assertEquals(LiveTaskSettingsStatus.INVALID_MODEL,
            liveTaskSettingsStatus(url,"bad model","valid-key",false,false))
        assertEquals(LiveTaskSettingsStatus.MISSING_KEY,
            liveTaskSettingsStatus(url,"mock-model","",false,false))
        assertEquals(LiveTaskSettingsStatus.INVALID_KEY,
            liveTaskSettingsStatus(url,"mock-model","Bearer bad key",true,true))
        assertEquals(LiveTaskSettingsStatus.INVALID_KEY,
            liveTaskSettingsStatus(url,"mock-model","line1\nline2",false,false))
        assertEquals(LiveTaskSettingsStatus.UNCHANGED,
            liveTaskSettingsStatus(url,"mock-model","",true,true))
        assertEquals(LiveTaskSettingsStatus.READY,
            liveTaskSettingsStatus(url,"next-model","",true,false))
        assertEquals(LiveTaskSettingsStatus.READY,
            liveTaskSettingsStatus(url,"mock-model","replacement-key",true,true))
    }

    @Test fun clearStoredSettingsRemovesLiveAndTaskKeysOnly() {
        val kept=mapOf("unrelated" to 8,"host_key" to "keep")
        val preferences=(kept+mapOf(
            "live_profile" to "FOSS_LIVE",
            "live_relay_endpoint" to "wss://voice.example/v1/live/sessions",
            "live_bearer" to "fixture_live_key",
            "live_task_endpoint" to "https://tasks.example/v1/chat/completions",
            "live_task_model" to "mock-model",
            "live_task_bearer" to "fixture_task_key",
        )).toMutableMap()
        val prefs=stub(SharedPreferences::class.java) { _,name,_ ->
            when(name) {
                "edit" -> {
                    val remove=mutableSetOf<String>()
                    stub(SharedPreferences.Editor::class.java) { editor,method,args ->
                        when(method) {
                            "remove" -> editor.also {remove.add(args[0] as String)}
                            "commit" -> true.also {remove.forEach(preferences::remove)}
                            else -> error("Unexpected editor operation: $method")
                        }
                    }
                }
                else -> error("Unexpected preference operation: $name")
            }
        }
        assertTrue(PocketLiveVoice.clearStoredSettings(prefs))
        assertEquals(kept,preferences)
    }

    @Test fun interimStopNoticesAreLimitedToFossLive() {
        assertTrue(supportsLiveStopNotices(LiveVoiceProfile.FOSS_LIVE))
        assertFalse(supportsLiveStopNotices(LiveVoiceProfile.GPT_LIVE))
        assertFalse(supportsLiveStopNotices(LiveVoiceProfile.RELAY_TICKET))
    }

    private fun <T:Any> stub(type:Class<T>,call:(Any,String,Array<out Any?>)->Any?):T =
        checkNotNull(type.cast(Proxy.newProxyInstance(type.classLoader,arrayOf(type)) { receiver,method,args ->
            call(receiver,method.name,args ?: emptyArray())
        }))
}
