package io.github.ccch1mneyyy.dsh_app.nativemedia

/**
 * One microphone in the app: the composer's dictation (voice/VoicePlugin) or a plugin's listening
 * ([NativeMediaPlugin]), never both. Dictation wins: starting it makes a listening plugin stop
 * first, and a plugin cannot start while dictation runs. Main thread only.
 *
 * The wake word's own capture is a third reader that never keeps the microphone while
 * [busy]; [observe] tells it when to step aside.
 */
object MicArbiter {
    /** A plugin's listening; [yieldMic] stops it (synchronously) because dictation starts. */
    fun interface Holder {
        fun yieldMic()
    }

    private var plugin: Holder? = null
    private var dictation = 0
    private val unfinished = HashSet<Int>()
    private val observers = mutableSetOf<() -> Unit>()

    /** A dictation is running (or still closing). */
    var dictating = false
        private set

    /** Someone other than the wake word holds the microphone. */
    val busy: Boolean get() = dictating || plugin != null

    /** Calls [block] whenever [busy] may have changed; call the returned function to stop. */
    fun observe(block: () -> Unit): () -> Unit {
        observers += block
        return { observers -= block }
    }

    private fun changed() {
        for (observer in observers.toList()) observer()
    }

    /** Dictation starts; returns its token for [endDictation]. A listening plugin stops first. */
    fun beginDictation(): Int {
        val holder = plugin
        plugin = null
        holder?.yieldMic()
        dictating = true
        changed()
        return (++dictation).also { unfinished += it }
    }

    /** Each dictation keeps its claim until its own recorder has finished closing. */
    fun endDictation(token: Int) {
        unfinished.remove(token)
        dictating = unfinished.isNotEmpty()
        changed()
    }

    /** A plugin may listen: false while dictation runs. */
    fun acquire(holder: Holder): Boolean {
        if (dictating) return false
        plugin = holder
        changed()
        return true
    }

    fun release(holder: Holder) {
        if (plugin === holder) {
            plugin = null
            changed()
        }
    }

    /** Tests only. */
    internal fun reset() {
        plugin = null
        unfinished.clear()
        dictating = false
        changed()
    }
}
