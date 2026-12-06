package dev.kaspy.herdr

internal sealed interface SshOperationResult {
    data class Listed(val event: SshSession.Event.OperationList) : SshOperationResult
    data class Failed(val message: String, val tooLarge: Boolean = false, val rejectedJumpPin:String?=null) : SshOperationResult
    data class Switched(val event: SshSession.Event.OperationSwitched) : SshOperationResult
}

/**
 * One-shot handlers keyed by SSH operation id. Main thread only, not thread-safe.
 *
 * [handle] removes a handler before invoking it, so a handler may register the next operation
 * re-entrantly and a result is never delivered twice.
 */
internal class SshOperationRegistry {
    private val handlers = LinkedHashMap<Long, (SshOperationResult) -> Unit>()

    val size: Int get() = handlers.size

    /** False when the id is already registered; a registered handler is never replaced. */
    fun register(id: Long, handler: (SshOperationResult) -> Unit): Boolean {
        if (handlers.containsKey(id)) return false
        handlers[id] = handler
        return true
    }

    /** Removes and returns the handler for [id] without invoking it. */
    fun take(id: Long): ((SshOperationResult) -> Unit)? = handlers.remove(id)

    /** Removes the handler for [id] and invokes it; false when no handler is registered. */
    fun handle(id: Long, result: SshOperationResult): Boolean {
        val handler = handlers.remove(id) ?: return false
        handler(result)
        return true
    }

    /** Drops all handlers without invoking them. */
    fun clear() {
        handlers.clear()
    }
}
