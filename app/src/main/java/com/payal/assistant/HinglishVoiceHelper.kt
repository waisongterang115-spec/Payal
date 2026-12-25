package com.payal.assistant

import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Locale
import kotlin.math.sqrt

/**
 * Ported from Ayra's HumanVoiceHelper + WeatherHelper:
 * cleans speech tags, maps Hinglish words to natural Devanagari for Edge-TTS v2,
 * formats clean Gemini TTS director instructions, computes audio RMS energy, and fetches weather.
 */
object HinglishVoiceHelper {

    private val actionTagRegex = Regex("\\[ACTION:[A-Z_]+\\|[^\\]]+\\]")

    private val hinglishToDevanagari = mapOf(
        "hai" to "है", "hain" to "हैं", "hoon" to "हूँ", "hun" to "हूँ",
        "ho" to "हो", "haan" to "हाँ", "han" to "हाँ", "nahi" to "नहीं",
        "nahin" to "नहीं", "na" to "ना", "kya" to "क्या", "kyu" to "क्यूँ",
        "kyun" to "क्यूँ", "kyunki" to "क्योंकि", "kaise" to "कैसे", "kaisi" to "कैसी",
        "kaisa" to "कैसा", "kab" to "कब", "kahan" to "कहाँ", "kaun" to "कौन",
        "kitna" to "कितना", "main" to "मैं", "mein" to "में", "me" to "में",
        "mujhe" to "मुझे", "mera" to "मेरा", "meri" to "मेरी", "mere" to "मेरे",
        "hum" to "हम", "tum" to "तुम", "tumhe" to "तुम्हें", "tumhara" to "तुम्हारा",
        "tumhari" to "तुम्हारी", "tumhein" to "तुम्हें", "aap" to "आप",
        "aapka" to "आपका", "aapki" to "आपकी", "tera" to "तेरा", "teri" to "तेरी",
        "aur" to "और", "ya" to "या", "lekin" to "लेकिन", "par" to "पर",
        "agar" to "अगर", "toh" to "तो", "to" to "तो", "fir" to "फिर",
        "phir" to "फिर", "bhi" to "भी", "abhi" to "अभी", "aaj" to "आज",
        "kal" to "कल", "subah" to "सुबह", "shaam" to "शाम", "raat" to "रात",
        "achha" to "अच्छा", "accha" to "अच्छा", "theek" to "ठीक", "thik" to "ठीक",
        "bilkul" to "बिल्कुल", "bahut" to "बहुत", "bohot" to "बहुत", "zyada" to "ज़्यादा",
        "thoda" to "थोड़ा", "kuchh" to "कुछ", "kuch" to "कुछ", "sab" to "सब",
        "baat" to "बात", "karo" to "करो", "karna" to "करना", "karte" to "करते",
        "karti" to "करती", "kar" to "कर", "batao" to "बताओ", "batana" to "बताना",
        "suno" to "सुनो", "dekho" to "देखो", "chalo" to "चलो", "bol" to "बोल",
        "bolo" to "बोलो", "raha" to "रहा", "rahi" to "रही", "rahe" to "रहे",
        "gaya" to "गया", "gayi" to "गयी", "gaye" to "गये", "hua" to "हुआ",
        "hui" to "हुई", "hue" to "हुए", "dost" to "दोस्त", "yaar" to "यार",
        "bhai" to "भाई", "dil" to "दिल", "pyaar" to "प्यार", "pyara" to "प्यारा",
        "jaan" to "जान", "babu" to "बाबू", "ji" to "जी", "ka" to "का",
        "ki" to "की", "ke" to "के", "ko" to "को", "se" to "से", "ne" to "ने",
        "mat" to "मत", "jaise" to "जैसे", "waise" to "वैसे", "yahan" to "यहाँ",
        "wahan" to "वहाँ", "samjha" to "समझा", "samjhi" to "समझी", "waqt" to "वक़्त",
        "pyaari" to "प्यारी", "yaad" to "याद", "khush" to "ख़ुश", "udaas" to "उदास",
        "gaana" to "गाना", "padhai" to "पढ़ाई", "mausam" to "मौसम", "kaam" to "काम",
        "ghar" to "घर", "paani" to "पानी", "neend" to "नींद", "sapna" to "सपना",
        "duniya" to "दुनिया", "zindagi" to "ज़िंदगी", "shukriya" to "शुक्रिया",
        "aakhir" to "आख़िर", "mil" to "मिल", "saath" to "साथ", "lag" to "लग",
        "rahe" to "रहे", "paas" to "पास", "baitho" to "बैठो", "ho" to "हो"
    )

    fun cleanForSpeech(text: String): String {
        return text
            .replace(actionTagRegex, "")
            .replace(Regex("```[\\s\\S]*?```"), "Code screen par hai.")
            .replace(Regex("https?://\\S+"), "")
            .replace(Regex("[*_`#~>]"), "")
            .replace("•", ",")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    fun convertHinglishForNaturalTts(text: String): String {
        val cleaned = cleanForSpeech(text)
        return cleaned.split(Regex("(?<=\\s)|(?=\\s)")).joinToString("") { token ->
            val match = Regex("^([^A-Za-z]*)([A-Za-z]+)([^A-Za-z]*)$").find(token)
            if (match != null) {
                val word = match.groupValues[2]
                val repl = hinglishToDevanagari[word.lowercase(Locale.ROOT)]
                if (repl != null) "${match.groupValues[1]}$repl${match.groupValues[3]}" else token
            } else {
                token
            }
        }
    }

    fun buildGeminiTtsPrompt(text: String, styleCue: String): String {
        val cleaned = cleanForSpeech(text)
        val style = styleCue.ifBlank {
            "Read warmly with a soft smile, natural breathy pauses, and expressive Indian Hinglish female emotion"
        }
        // Prompt structured so Gemini TTS delivers Hinglish naturally without reading the cue aloud
        return "$style. Read ONLY the text inside quotes naturally in warm Hinglish:\n\"$cleaned\""
    }

    fun computeNormalizedRms(pcm16: ByteArray, length: Int): Float {
        if (length < 2) return 0.08f
        var sumSq = 0.0
        var i = 0
        while (i + 1 < length) {
            val sample = ((pcm16[i + 1].toInt() shl 8) or (pcm16[i].toInt() and 0xFF)).toShort().toDouble()
            sumSq += sample * sample
            i += 2
        }
        val rms = sqrt(sumSq / (length / 2).coerceAtLeast(1))
        return ((rms - 120.0) / 2400.0).toFloat().coerceIn(0.08f, 1.0f)
    }

    fun fetchWeatherSummary(client: OkHttpClient): String {
        return runCatching {
            val req = Request.Builder()
                .url("https://wttr.in/?format=%t|%C|%h")
                .header("User-Agent", "curl/8.0")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use ""
                val text = resp.body?.string()?.trim().orEmpty()
                val parts = text.split("|")
                if (parts.size >= 3) {
                    val temp = parts[0].trim().removePrefix("+")
                    val cond = parts[1].trim().take(18)
                    val hum = parts[2].trim()
                    "$temp, $cond (Humidity $hum)"
                } else ""
            }
        }.getOrDefault("")
    }
}
