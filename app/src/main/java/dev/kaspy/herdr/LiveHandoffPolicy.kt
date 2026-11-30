package dev.kaspy.herdr

/** Only fresh caller input may hand work off. Approvals stay in Lucid chat. */
internal object LiveHandoffPolicy {
    enum class Rejection { NO_FRESH_CALLER_INPUT, INVALID_PROMPT, APPROVAL_LIKE }

    private val answerLike = Regex(
        """(?i)^(?:(?:y|yes|n|no|ok|okay|sure|proceed|continue|confirm|accept|reject|cancel|approve|deny|allow|always|never)(?:\b.*)?|[0-9][.!?]?)$"""
    )

    fun rejection(freshCallerInput:Boolean,draft:String):Rejection? = when {
        !freshCallerInput -> Rejection.NO_FRESH_CALLER_INPUT
        !LucidVoicePrompt.valid(draft) -> Rejection.INVALID_PROMPT
        answerLike.matches(draft) -> Rejection.APPROVAL_LIKE
        else -> null
    }
}

/** FOSS-Live reports a committed caller turn even in native audio mode without text. */
internal class LiveVoiceCallerInput {
    private var fresh: LiveVoiceProtocol.Event.InputCommit? = null
    private var lastEnd = -1L

    fun record(commit: LiveVoiceProtocol.Event.InputCommit) {
        if (commit.end <= lastEnd) return
        lastEnd = commit.end
        fresh = commit
    }

    fun claimAt(offset: Long?): Boolean {
        val commit = fresh ?: return false
        if (offset == null || offset - commit.end !in 0L..45_000L) return false
        fresh = null
        return true
    }
}

/** Match deliberate controls, not a task that merely mentions stopping, or a permission answer. */
internal sealed interface LiveTaskControl {
    data object Stop:LiveTaskControl
    data class Correct(val prompt:String):LiveTaskControl

    companion object {
        private const val CURRENT = "(?:(?:the |this |that |my )?(?:current |active |running |previous |voice )?(?:task|request|turn|work)|it|that|this)"
        private val stop=Regex("""(?i)^(?:please,? )?(?:(?:stop|cancel|abort)(?: $CURRENT)?|stop (?:doing|working on) (?:it|that|this))(?: please)?[.!?]?$""")
        private val correction=Regex("""(?i)^(?:please,? )?(?:(?:change|correct|revise|update|replace) $CURRENT (?:to|with)|(?:stop|cancel) $CURRENT and instead) (.+)$""")
        private val instead=Regex("""(?i)^actually[, ]+(.+?)[, ]+instead[.!?]?$""")

        fun parse(draft:String):LiveTaskControl? {
            if(stop.matches(draft)) return Stop
            val prompt=(correction.matchEntire(draft) ?: instead.matchEntire(draft))
                ?.groupValues?.get(1)?.trim() ?: return null
            return Correct(prompt)
        }
    }
}
