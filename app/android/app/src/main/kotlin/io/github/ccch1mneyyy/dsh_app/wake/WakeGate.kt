package io.github.ccch1mneyyy.dsh_app.wake

/**
 * Why the wake microphone is paused right now: a call/dictation ([MicArbiter]
 * covers those) or the moment a wake is opening the app. Main thread only, like
 * [io.github.ccch1mneyyy.dsh_app.nativemedia.MicArbiter].
 */
object WakeGate {
    private val reasons = linkedSetOf<String>()
    private var listener: (() -> Unit)? = null

    fun listener(block: (() -> Unit)?) {
        listener = block
    }

    fun pause(reason: String) {
        if (reasons.add(reason)) listener?.invoke()
    }

    fun resume(reason: String) {
        if (reasons.remove(reason)) listener?.invoke()
    }

    fun blocked(): Boolean = reasons.isNotEmpty()
}
