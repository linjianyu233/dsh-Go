package io.github.ccch1mneyyy.dsh_app.wake

import android.content.Context

/**
 * The wake word's own settings, kept natively so the boot receiver and the
 * service read them without a Flutter engine.
 */
object WakeWordState {
    private const val PREFS = "wake"
    private const val ENABLED = "enabled"
    private const val WORDS = "words"

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(ENABLED, false)

    fun setEnabled(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(ENABLED, on).apply()
    }

    /** One entry per line; the first is what the notification names. */
    fun words(context: Context): List<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(WORDS, DEFAULT_WORD)
            ?.split('\n')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.takeIf { it.isNotEmpty() }
            ?: listOf(DEFAULT_WORD)

    fun setWords(context: Context, words: List<String>) {
        val kept = words.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_WORDS)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(WORDS, (kept.ifEmpty { listOf(DEFAULT_WORD) }).joinToString("\n"))
            .apply()
    }

    const val DEFAULT_WORD = "贝贝大王"
    const val MAX_WORDS = 8
}
