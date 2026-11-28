package io.github.ccch1mneyyy.dsh_app.wake

/**
 * Chinese wake words → sherpa-onnx KWS token lines, with the platform's ICU
 * Han-Latin transliteration (no asset, no network). The format matches the
 * tokens in the bundled KWS model: each syllable is its initial and its
 * tone-marked final, separated by spaces, then `@` and the original word.
 */
object WakePinyin {
    private val INITIALS = arrayOf(
        "zh", "ch", "sh", "b", "p", "m", "f", "d", "t", "n", "l",
        "g", "k", "h", "j", "q", "x", "r", "z", "c", "s", "y", "w",
    )
    private const val VOWELS = "aoeiuü"
    private val MARKS = arrayOf("āáǎà", "ōóǒò", "ēéěè", "īíǐì", "ūúǔù", "ǖǘǚǜ")

    /** Returns the keywords file text and the words that could not be converted. */
    fun keywords(words: List<String>): Pair<String, List<String>> {
        val out = StringBuilder()
        val failed = mutableListOf<String>()
        for (raw in words) {
            val word = raw.trim()
            if (word.isEmpty()) continue
            val tokens = tokens(word)
            if (tokens.isEmpty()) {
                failed += word
                continue
            }
            out.append(tokens).append(" @").append(word).append('\n')
        }
        return out.toString() to failed
    }

    private fun tokens(word: String): String {
        val latin = try {
            android.icu.text.Transliterator.getInstance("Han-Latin").transliterate(word).trim()
        } catch (_: Throwable) {
            return ""
        }
        if (latin.isEmpty()) return ""
        val sb = StringBuilder()
        for (syl in latin.split(Regex("\\s+"))) {
            var s = syl.replace("'", "").replace("’", "")
            if (s.isEmpty()) continue
            var tone = 0
            val last = s.last()
            if (last in '1'..'4') {
                tone = last - '0'
                s = s.dropLast(1)
            }
            s = s.replace('v', 'ü').lowercase()
            var initial = ""
            for (candidate in INITIALS) {
                if (s.startsWith(candidate)) {
                    initial = candidate
                    break
                }
            }
            var fin = s.substring(initial.length)
            if (tone > 0 && fin.none { it.code > 127 }) fin = mark(fin, tone)
            if (initial.isNotEmpty()) sb.append(initial).append(' ')
            sb.append(fin).append(' ')
        }
        return sb.toString().trim()
    }

    private fun mark(fin: String, tone: Int): String {
        if (tone !in 1..4 || fin.isEmpty()) return fin
        val idx = when {
            fin.indexOf('a') >= 0 -> fin.indexOf('a')
            fin.indexOf('o') >= 0 -> fin.indexOf('o')
            fin.indexOf('e') >= 0 -> fin.indexOf('e')
            else -> maxOf(fin.lastIndexOf('u'), fin.lastIndexOf('i'), fin.lastIndexOf('ü'))
        }
        if (idx < 0) return fin
        val slot = VOWELS.indexOf(fin[idx])
        if (slot < 0) return fin
        val marked = MARKS[slot][tone - 1]
        return fin.substring(0, idx) + marked + fin.substring(idx + 1)
    }
}
