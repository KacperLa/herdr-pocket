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
