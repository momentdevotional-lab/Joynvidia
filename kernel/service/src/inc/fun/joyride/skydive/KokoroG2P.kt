package inc.`fun`.joyride.skydive

import android.content.Context
import android.util.Log
import java.io.File
import org.json.JSONObject

/**
 * Greedy English G2P producing Kokoro-compatible IPA phonemes.
 *
 * Kokoro v1.0 takes IPA (not ARPAbet) tokens and knows nothing about stress or timing,
 * so this deliberately emits only phonemes plus occasional word breaks. It is rule-based
 * rather than dictionary-based: a local dictionary is compiled in for the irregular words
 * that a voice assistant actually says, everything else falls through to orthography rules.
 *
 * Deliberately dependency-free and deterministic so it runs on any thread.
 */
public object KokoroG2P {

    /** Kokoro's IPA vocabulary, indexed by token id (see hexgrad/Kokoro-82M config.json). */
    private const val PHONEMES =
        "$;:,.!?—…\"()“” ̃ʣʥʦʨᵝꭧAIOQSTWYᵊabcdefhijklmnopqrstuvwxyzɑɐɒæβɔɕçɖðʤəɚɛ" +
        "ɜɟɡɥɨɪʝɯɰŋɳɲɴøɸθœɹɾɻʁɽʂʃʈʧʊʋʌɣɤχʎʒʔˈˌː"

    private val TOKEN_IDS: Map<Char, Int> = PHONEMES.mapIndexed { i, c -> c to i }.toMap()

    private const val BE = "bˈiː"

    private val IRREGULAR: Map<String, String> = mapOf(
        "a" to "ə", "an" to "ən", "the" to "ðə", "to" to "tə", "of" to "əv",
        "i" to "ˈaɪ", "u" to "jˈuː", "one" to "wˈʌn",
        "and" to "ænd", "or" to "ɔːɹ", "are" to "ɑːɹ", "was" to "wʌz", "were" to "wɜːɹ",
        "is" to "ɪz", "am" to "æm", "been" to "bˈɪn", "be" to BE, "do" to "dˈuː",
        "does" to "dʌz", "done" to "dʌn", "done." to "dʌn", "have" to "hæv", "has" to "hæz",
        "had" to "hæd", "said" to "sˈɛd", "says" to "sɛz", "say" to "sˈeɪ", "one" to "wˈʌn",
        "once" to "wˈʌns", "two" to "tˈuː", "three" to "θɹˈiː", "four" to "fˈɔːɹ",
        "five" to "fˈaɪv", "six" to "sˈɪks", "seven" to "sˈɛvən", "nine" to "nˈaɪn",
        "ten" to "tˈɛn", "zero" to "zˈɪɹoʊ", "hundred" to "hˈʌndɹəd", "thousand" to "θˈaʊzənd",
        "who" to "hˈuː", "what" to "wˈʌt", "where" to "wˈɛɹ", "when" to "wˈɛn",
        "why" to "wˈaɪ", "how" to "hˈaʊ", "your" to "jˈɔːɹ", "you" to "jˈuː",
        "you're" to "jˈʊɹ", "youre" to "jˈʊɹ", "yours" to "jˈɔːɹz", "i'm" to "ˈaɪm",
        "im" to "ˈaɪm", "i'll" to "ˈaɪl", "ill" to "ˈɪl", "i've" to "ˈaɪv",
        "there" to "ðˈɛɹ", "their" to "ðˈɛɹ", "they're" to "ðˈɛɹ", "they" to "ðˈeɪ",
        "them" to "ðˈɛm", "then" to "ðˈɛn", "than" to "ðˈæn", "that" to "ðˈæt",
        "this" to "ðˈɪs", "these" to "ðˈiːz", "those" to "ðˈoʊz", "through" to "θɹˈuː",
        "thought" to "θˈɔːt", "thing" to "θˈɪŋ", "things" to "θˈɪŋz", "the" to "ðə",
        "sure" to "ʃˈʊɹ", "should" to "ʃˈʊd", "would" to "wˈʊd", "could" to "kˈʊd",
        "enough" to "ɪnˈʌf", "laugh" to "lˈæf", "night" to "nˈaɪt", "light" to "lˈaɪt",
        "right" to "ɹˈaɪt", "might" to "mˈaɪt", "sight" to "sˈaɪt", "tight" to "tˈaɪt",
        "write" to "ɹˈaɪt", "eight" to "ˈeɪt", "weight" to "wˈeɪt", "height" to "hˈaɪt",
        "knight" to "nˈaɪt", "water" to "wˈɔːɾɚ", "little" to "lˈɪɾəl", "better" to "bˈɛɾɚ",
        "butter" to "bˈʌɾɚ", "letter" to "lˈɛɾɚ", "matter" to "mˈæɾɚ", "later" to "lˈeɪɾɚ",
        "city" to "sˈɪɾi", "very" to "vˈɛɹi", "every" to "ˈɛvɹi", "only" to "ˈoʊnli",
        "many" to "mˈɛni", "any" to "ˈɛni", "already" to "ɔːɹˈɛdi", "again" to "əɡˈɛn",
        "against" to "əɡˈɛnst", "because" to "bɪkˈɔːz", "people" to "pˈiːpəl",
        "please" to "plˈiːz", "sorry" to "sˈɑːɹi", "hello" to "həlˈoʊ", "bye" to "bˈaɪ",
        "goodbye" to "ɡʊdbˈaɪ", "yes" to "jˈɛs", "okay" to "oʊkˈeɪ", "ok" to "oʊkˈeɪ",
        "thanks" to "θˈæŋks", "thank" to "θˈæŋk", "done" to "dˈʌn", "doing" to "dˈuːɪŋ",
        "nothing" to "nˈʌθɪŋ", "something" to "sˈʌmθɪŋ", "anything" to "ˈɛniθɪŋ",
        "everything" to "ˈɛvɹiθɪŋ", "opened" to "ˈoʊpənd",         "opened" to "ˈoʊpənd", "open" to "ˈoʊpən",
        // Everyday words where letter rules would sound wrong.
        "nano" to "nˈænoʊ", "hi" to "hˈaɪ", "hey" to "hˈeɪ", "whatsapp" to "wˈʌtsæp",
        "spotify" to "spˈɑːtɪfaɪ", "youtube" to "jˈuːtjuːb", "google" to "ɡˈuːɡəl",
        "gmail" to "ɡˈeɪməl", "chrome" to "kɹˈoʊm", "instagram" to "ˈɪnstəɡɹæm",
        "facebook" to "fˈeɪsbʊk", "tiktok" to "tˈɪktɑːk", "telegram" to "tˈɛlɪɡɹæm",
        "snapchat" to "snˈæpʧæt", "netflix" to "nˈɛtflɪks", "phone" to "foʊn",
        "battery" to "bˈæɾɚi", "percent" to "pɜːɹsˈɛnt", "open" to "ˈoʊpən",
        "opening" to "ˈoʊpənɪŋ", "close" to "kloʊz", "closing" to "kloʊzɪŋ",
        "scroll" to "skɹoʊl", "scrolling" to "skɹoʊlɪŋ", "tap" to "tæp", "tapping" to "tæpɪŋ",
        "swipe" to "swaɪp", "swiping" to "swaɪpɪŋ", "search" to "sɜːɹʧ",
        "searching" to "sɜːɹʧɪŋ", "type" to "taɪp", "typing" to "taɪpɪŋ", "call" to "kɔːl",
        "calling" to "kɔːlɪŋ", "camera" to "kˈæmɹə", "flashlight" to "flˈæʃlaɪt",
        "volume" to "vˈɑːljuːm", "brightness" to "bɹˈaɪtnəs", "settings" to "sˈɛtɪŋz",
        "music" to "mjˈuːzɪk", "video" to "vˈɪɾioʊ", "photo" to "fˈoʊɾoʊ",
        "photos" to "fˈoʊɾoʊz", "nearest" to "nˈɪɹəst", "coffee" to "kˈɔːfi", "shop" to "ʃɑːp",
        "store" to "stɔːɹ", "restaurant" to "ɹˈɛstɹənt", "weather" to "wˈɛðɚ",
        "calendar" to "kˈælɪndɚ", "alarm" to "əlɑːɹm", "timer" to "tˈaɪmɚ",
        "navigation" to "nˌævɪɡˈeɪʃən", "directions" to "dɚˈɛkʃənz", "email" to "ˈiːmeɪl",
        "application" to "ˌæplɪkˈeɪʃən", "apps" to "æps", "app" to "æp", "screen" to "skɹiːn",
        "button" to "bˈʌtən", "icon" to "ˈaɪkɑːn", "toggle" to "tˈɑːɡəl",
        "enable" to "ɪnˈeɪbəl", "disable" to "dɪsˈeɪbəl", "flash" to "flæʃ", "on" to "ɑːn",
        "off" to "ɔːf", "android" to "ˈændɹɔɪd", "okay" to "oʊkˈeɪ", "sorry" to "sˈɑːɹi",
        "error" to "ˈɛɹɚ", "turning" to "tɜːɹnɪŋ", "sending" to "sˈɛndɪŋ", "saved" to "sˈeɪvd",
        "found" to "faʊnd", "looking" to "lˈʊkɪŋ", "checking" to "ʧˈɛkɪŋ",
        "waiting" to "wˈeɪɾɪŋ", "working" to "wɜːɹkɪŋ", "connected" to "kənˈɛktɪd",
        "unavailable" to "ˌʌnəvˈeɪləbəl", "double" to "dˈʌbəl", "press" to "prɛs",
        "hold" to "hoʊld", "forward" to "fˈɔːɹwɚd", "home" to "hoʊm",
        "going" to "ɡˈoʊɪŋ", "gonna" to "ɡˈɑːnə", "wanna" to "wˈɑːnə",
        "gotta" to "ɡˈɑːɾə", "messages" to "mˈɛsɪʤəz", "going." to "ɡˈoʊɪŋ"
    )

    private val LETTERS: Map<Char, String> = mapOf(
        'a' to "ˈeɪ", 'b' to "bˈiː", 'c' to "sˈiː", 'd' to "dˈiː", 'e' to "ˈiː", 'f' to "ˈɛf",
        'g' to "ʤˈiː", 'h' to "ˈeɪʧ", 'i' to "ˈaɪ", 'j' to "ʤˈeɪ", 'k' to "kˈeɪ", 'l' to "ˈɛl",
        'm' to "ˈɛm", 'n' to "ˈɛn", 'o' to "ˈoʊ", 'p' to "pˈiː", 'q' to "kjˈuː", 'r' to "ˈɑːɹ",
        's' to "ˈɛs", 't' to "tˈiː", 'u' to "jˈuː", 'v' to "vˈiː", 'w' to "dˈʌbəljˈuː",
        'x' to "ˈɛks", 'y' to "wˈaɪ", 'z' to "zˈiː"
    )

    private val DIGITS = arrayOf(
        "zˈɪɹoʊ", "wˈʌn", "tˈuː", "θɹˈiː", "fˈɔːɹ", "fˈaɪv", "sˈɪks", "sˈɛvən", "ˈeɪt", "nˈaɪn"
    )
    private val TEENS = arrayOf(
        "tˈɛn", "ɪlˈɛvən", "twˈɛlv", "θɜːɹtˈiːn", "fɔːɹtˈiːn", "fˈɪftiːn",
        "sˈɪkstiːn", "sˈɛvəntiːn", "ˈeɪtiːn", "nˈaɪntiːn"
    )
    private val TENS = arrayOf(
        "", "", "twˈɛnti", "θˈɜːɹti", "fˈɔːɹti", "fˈɪfti", "sˈɪksti", "sˈɛvənti", "ˈeɪti", "nˈaɪnti"
    )

    /** Turn text into Kokoro token ids. Returns null when nothing pronounceable remains. */
    fun tokens(text: String): IntArray? {
        val ids = ArrayList<Int>(text.length * 2)
        for (word in words(text)) {
            for (c in phonemes(word)) TOKEN_IDS[c]?.let { ids.add(it) }
            if (ids.isNotEmpty()) ids.add(TOKEN_IDS[' ']!!)
        }
        if (ids.isEmpty()) return null
        return ids.toIntArray()
    }

    private fun words(text: String): List<String> =
        text.lowercase().replace(Regex("[^a-z0-9'\\s.,!?;:—-]"), " ")
            .split(Regex("[\\s\\u2014]+")).filter { it.isNotEmpty() }

    private fun phonemes(word: String): String {
        val trailing = word.lastOrNull()?.takeIf { it in ".,!?;:" }?.toString() ?: ""
        val core = word.trim('.', ',', '?', '!', ';', ':')
        if (core.isEmpty()) return ""
        if (core.all { it.isDigit() }) return number(core) + trailing
        IRREGULAR[core]?.let { return it + trailing }
        // Letter-by-letter for anything unpronounceable by rules ("xyz", "abc1").
        if (core.none { it in "aeiou" }) return core.mapNotNull { LETTERS[it] }.joinToString("") + trailing
        return collapse(rules(core)) + trailing
    }

    private fun number(digits: String): String {
        if (digits.length > 6) return digits.map { DIGITS[it - '0'] + " " }.joinToString("").trim()
        val n = digits.toInt()
        if (n < 10) return DIGITS[n]
        if (n < 20) return TEENS[n - 10]
        if (n < 100) {
            val t = TENS[n / 10]
            return if (n % 10 == 0) t else t + DIGITS[n % 10]
        }
        if (n < 1000) return DIGITS[n / 100] + " hˈʌndɹəd " + if (n % 100 == 0) "" else "ənd " + number((n % 100).toString())
        return digits.map { DIGITS[it - '0'] + " " }.joinToString("").trim()
    }

    private val voiced = "bdgʤvðzʒmnŋlɹwj".toSet()
    private val vowels = "aeiouæɑɒɔɜəɚɛɪʊʌɐᵊɑːiːuːɜːɔːɔɪaɪaʊeɪoʊ".toSet()

    private fun isVowel(c: Char) = vowels.contains(c)

    /** Suffix stripping: returns (stem, suffix) so inflections stay pronounceable. */
    private fun rules(word: String): String {
        var stem = word
        var suffix = ""
        when {
            stem.length > 4 && stem.endsWith("ies") -> { stem = stem.dropLast(3) + "y"; suffix = "z" }
            stem.length > 4 && stem.endsWith("ied") -> { stem = stem.dropLast(3) + "y"; suffix = "d" }
            stem.length > 3 && stem.endsWith("sses") -> { stem = stem.dropLast(2) }
            stem.length > 3 && stem.endsWith("es") && (
                stem.dropLast(2).endsWith("s") || stem.dropLast(2).endsWith("x") ||
                    stem.dropLast(2).endsWith("ch") || stem.dropLast(2).endsWith("sh") ||
                    stem.dropLast(2).endsWith("z")) -> { stem = stem.dropLast(2); suffix = "ɪz" }
            stem.length > 3 && stem.endsWith("es") -> stem = stem.dropLast(1)
            stem.length > 3 && stem.endsWith("s") && !stem.endsWith("ss") && !stem.endsWith("us") -> {
                stem = stem.dropLast(1); suffix = "s"
            }
            stem.length > 4 && stem.endsWith("ied") -> { stem = stem.dropLast(1); suffix = "d" }
            stem.length > 3 && stem.endsWith("ed") -> {
                // "opened" -> open + d, "pressed" -> press + t, "liked" -> like + t
                val trimmed = stem.dropLast(2)
                if (trimmed.endsWith("t") || trimmed.endsWith("d")) { stem = trimmed; suffix = "ɪd" }
                else if (trimmed.endsWith("k") || trimmed.endsWith("p") || trimmed.endsWith("s") ||
                    trimmed.endsWith("f") || trimmed.endsWith("x") || trimmed.endsWith("c") ||
                    trimmed.endsWith("sh")) { stem = trimmed; suffix = "t" }
                else { stem = trimmed; suffix = "d" }
            }
            stem.length > 4 && stem.endsWith("ing") -> {
                stem = stem.dropLast(3); suffix = "ɪŋ"
            }
            stem.length > 4 && stem.endsWith("ly") -> { stem = stem.dropLast(2); suffix = "li" }
            else -> suffix = ""
        }
        if (stem.isEmpty()) return rules(word)
        return body(stem) + suffix
    }

    /** Letter-to-phoneme pass. Consumes the stem left to right. */
    private fun body(s: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < s.length) {
            val rest = s.substring(i)
            val next = if (i + 1 < s.length) s[i + 1] else ' '
            when {
                rest.startsWith("ch") -> { out.append("ʧ"); i += 2 }
                rest.startsWith("tch") -> { out.append("ʧ"); i += 3 }
                rest.startsWith("sh") -> { out.append("ʃ"); i += 2 }
                rest.startsWith("th") -> { out.append("θ"); i += 2 }
                rest.startsWith("ph") -> { out.append("f"); i += 2 }
                rest.startsWith("wh") -> { out.append("w"); i += 2 }
                rest.startsWith("gh") -> { out.append("ɡ"); i += 2 }
                rest.startsWith("ck") -> { out.append("k"); i += 2 }
                rest.startsWith("ng") -> { out.append("ŋ"); i += 2 }
                rest.startsWith("qu") -> { out.append("kw"); i += 2 }
                rest.startsWith("oo") -> { out.append("uː"); i += 2 }
                rest.startsWith("ee") -> { out.append("iː"); i += 2 }
                rest.startsWith("ea") -> { out.append("iː"); i += 2 }
                rest.startsWith("ai") || rest.startsWith("ay") -> { out.append("eɪ"); i += 2 }
                rest.startsWith("oi") || rest.startsWith("oy") -> { out.append("ɔɪ"); i += 2 }
                rest.startsWith("ou") -> { out.append("aʊ"); i += 2 }
                rest.startsWith("ow") -> { out.append("oʊ"); i += 2 }
                rest.startsWith("au") || rest.startsWith("aw") -> { out.append("ɔː"); i += 2 }
                rest.startsWith("oa") -> { out.append("oʊ"); i += 2 }
                rest.startsWith("ue") -> { out.append("uː"); i += 2 }
                rest.startsWith("ie") -> { out.append("iː"); i += 2 }
                rest.startsWith("ar") -> { out.append("ɑːɹ"); i += 2 }
                rest.startsWith("er") || rest.startsWith("ir") || rest.startsWith("ur") -> { out.append("ɜːɹ"); i += 2 }
                rest.startsWith("or") -> { out.append("ɔːɹ"); i += 2 }
                s[i] == 'e' && i == s.length - 1 && s.length > 2 -> { i += 1 } // silent final e
                s[i] in "aeiou" -> {
                    // Magic e / long vowel check: consonant then final e.
                    val long = (rest.length == 2 && next.isLetter() && !isVowel(next) && i + 2 < s.length &&
                        s[i + 2] == 'e') || (rest.length == 3 && i + 3 == s.length && s[i + 2] == 'e')
                    if (long) {
                        out.append(
                            when (s[i]) {
                                'a' -> "eɪ"; 'e' -> "iː"; 'i' -> "aɪ"; 'o' -> "oʊ"; else -> "jˈuː"
                            }
                        )
                        i += 2
                        if (i < s.length && s[i] == 'e') i += 1
                    } else {
                        out.append(s[i])
                        i += 1
                    }
                }
                rest.startsWith("ci") || rest.startsWith("ce") -> { out.append("s"); i += 1 }
                rest.startsWith("c") -> { out.append(if (next in "eiy") "s" else "k"); i += 1 }
                rest.startsWith("x") -> { out.append("ks"); i += 1 }
                rest.startsWith("y") -> { out.append(if (i == 0 || !isVowel(s[i - 1])) "j" else "i"); i += 1 }
                rest.startsWith("j") -> { out.append("ʤ"); i += 1 }
                // g before e/i/y is the soft "j" sound: gi-ve, gen-tle, gym.
                s[i] == 'g' && next in "eiy" -> { out.append("ʤ"); i += 1 }
                rest.startsWith("z") -> { out.append("z"); i += 1 }
                else -> { out.append(s[i]); i += 1 }
            }
        }
        return out.toString()
    }

    /** Collapse doubled consonants that would otherwise be spoken twice ("tt" -> "t"). */
    private fun collapse(s: String): String {
        val out = StringBuilder()
        for (c in s) {
            if (out.isNotEmpty() && out.last() == c && c in voiced) continue
            out.append(c)
        }
        return out.toString()
    }
}