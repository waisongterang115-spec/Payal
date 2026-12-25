package com.payal.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewAssetLoader
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity() {

    private lateinit var webView: WebView
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .build()

    private var activeSocket: WebSocket? = null
    private var mediaPlayer: MediaPlayer? = null
    private var audioTrack: AudioTrack? = null
    private var currentTempFile: File? = null
    @Volatile private var speechSeq = 0
    private var geminiLiveClient: GeminiLiveClient? = null
    private var pendingLiveArgs: Array<String>? = null

    private val allowedVoices = setOf(
        "Sulafat", "Aoede", "Kore", "Leda", "Zephyr", "Despina",
        "Vindemiatrix", "Pulcherrima", "Callirrhoe", "Autonoe",
        "Erinome", "Gacrux", "Laomedeia"
    )

    private val micPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val liveArgs = pendingLiveArgs
        pendingLiveArgs = null
        if (granted) {
            if (liveArgs != null) {
                startGeminiLiveInternal(liveArgs[0], liveArgs[1], liveArgs[2], liveArgs[3], liveArgs[4])
            } else {
                startNativeMic()
            }
        } else if (liveArgs != null) {
            val q = JSONObject.quote("Microphone permission zaroori hai Live Voice ke liye.")
            webView.evaluateJavascript("window.onGeminiLiveError && window.onGeminiLiveError($q);", null)
        }
    }

    private fun applySystemBarTheme(isDark: Boolean) {
        val bgHex = if (isDark) "#0B132B" else "#EEF4FB"
        val c = Color.parseColor(bgHex)
        window.statusBarColor = c
        window.navigationBarColor = c
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isDark
            isAppearanceLightNavigationBars = !isDark
        }
        if (::webView.isInitialized) {
            webView.setBackgroundColor(c)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applySystemBarTheme(isDark = false)

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale("hi", "IN")
                tts?.setPitch(1.12f)
                tts?.setSpeechRate(0.93f)
                ttsReady = true
            }
        }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { notifyTtsFinished() }
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) { notifyTtsFinished() }
        })

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#EEF4FB"))
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                mediaPlaybackRequiresUserGesture = false
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            }
            addJavascriptInterface(PayalBridge(), "AndroidPayal")
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView,
                    request: WebResourceRequest
                ): WebResourceResponse? {
                    return assetLoader.shouldInterceptRequest(request.url)
                }
            }
            loadUrl("https://appassets.androidplatform.net/assets/payal/index.html")
        }

        setContentView(webView)
    }

    private fun notifyTtsFinished() {
        notifyAmplitude(0.08f, false)
        mainHandler.post {
            runCatching {
                webView.evaluateJavascript("window.onNativeTtsComplete && window.onNativeTtsComplete();", null)
            }
        }
    }

    private fun notifyAmplitude(level: Float, isPayalSpeaking: Boolean) {
        mainHandler.post {
            runCatching {
                webView.evaluateJavascript("window.onPayalAmplitude && window.onPayalAmplitude($level, $isPayalSpeaking);", null)
            }
        }
    }

    private fun notifyMemorySaved(category: String, item: String) {
        mainHandler.post {
            runCatching {
                val c = JSONObject.quote(category)
                val v = JSONObject.quote(item)
                webView.evaluateJavascript("window.onPayalMemorySaved && window.onPayalMemorySaved($c, $v);", null)
            }
        }
    }

    private fun stopAudioPlayback(): Int {
        val nextSeq = ++speechSeq
        runCatching { activeSocket?.cancel() }
        activeSocket = null
        notifyAmplitude(0.08f, false)
        mainHandler.post {
            runCatching { mediaPlayer?.let { mp -> if (mp.isPlaying) mp.stop(); mp.release() } }
            mediaPlayer = null
            runCatching { audioTrack?.stop(); audioTrack?.release() }
            audioTrack = null
            currentTempFile?.delete()
            currentTempFile = null
            runCatching { tts?.stop() }
        }
        return nextSeq
    }

    private fun speakSmartInternal(text: String, apiKey: String, voiceName: String, styleCue: String) {
        val mySeq = stopAudioPlayback()
        val cleaned = HinglishVoiceHelper.cleanForSpeech(text)
        if (cleaned.isBlank()) { notifyTtsFinished(); return }
        val targetVoice = if (voiceName in allowedVoices) voiceName else "Sulafat"

        Thread {
            // Tier 1: Real Human-Like Gemini TTS (24kHz PCM via AudioTrack)
            if (apiKey.isNotBlank()) {
                val prompt = HinglishVoiceHelper.buildGeminiTtsPrompt(cleaned, styleCue)
                val (pcm, errMsg) = fetchGeminiTtsPcm(apiKey, prompt, targetVoice)
                if (speechSeq != mySeq) return@Thread
                if (pcm != null && pcm.isNotEmpty()) {
                    notifyVoiceEngine("GEMINI TTS • $targetVoice")
                    playPcm24k(pcm, mySeq)
                    return@Thread
                } else if (!errMsg.isNullOrBlank()) {
                    notifyVoiceEngine("GEMINI ERR ($errMsg) → SWARA")
                }
            } else {
                notifyVoiceEngine("SWARA NEURAL VOICE")
            }

            // Tier 2: Edge-TTS v2 (hi-IN-SwaraNeural + Devanagari Hinglish map for natural accent)
            if (speechSeq != mySeq) return@Thread
            val naturalHindiText = HinglishVoiceHelper.convertHinglishForNaturalTts(cleaned)
            speakEdgeHumanV2(naturalHindiText, mySeq)
        }.start()
    }

    private fun notifyVoiceEngine(label: String) {
        mainHandler.post {
            runCatching {
                val quoted = JSONObject.quote(label)
                webView.evaluateJavascript("window.onNativeVoiceEngine && window.onNativeVoiceEngine($quoted);", null)
            }
        }
    }

    private fun fetchGeminiTtsPcm(apiKey: String, styledPrompt: String, voiceName: String): Pair<ByteArray?, String?> {
        return runCatching {
            val body = JSONObject().apply {
                put("contents", JSONArray().put(JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().put("text", styledPrompt)))
                }))
                put("generationConfig", JSONObject().apply {
                    put("responseModalities", JSONArray().put("AUDIO"))
                    put("speechConfig", JSONObject().apply {
                        put("voiceConfig", JSONObject().apply {
                            put("prebuiltVoiceConfig", JSONObject().apply {
                                put("voiceName", voiceName.ifBlank { "Sulafat" })
                            })
                        })
                    })
                })
            }
            val req = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash-preview-tts:generateContent?key=${apiKey.trim()}")
                .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val apiMsg = runCatching {
                        JSONObject(raw).optJSONObject("error")?.optString("message").orEmpty()
                    }.getOrDefault("")
                    val shortMsg = if (apiMsg.isNotBlank()) "HTTP ${resp.code}: ${apiMsg.take(42)}" else "HTTP ${resp.code}"
                    return@use null to shortMsg
                }
                if (raw.isBlank()) return@use null to "Empty"
                val b64 = JSONObject(raw).optJSONArray("candidates")
                    ?.optJSONObject(0)?.optJSONObject("content")
                    ?.optJSONArray("parts")?.optJSONObject(0)
                    ?.optJSONObject("inlineData")?.optString("data").orEmpty()
                if (b64.isNotEmpty()) Base64.decode(b64, Base64.DEFAULT) to null else null to "NoAudio"
            }
        }.getOrElse { null to (it.message?.take(42) ?: "Network") }
    }

    private fun playPcm24k(pcmBytes: ByteArray, mySeq: Int) {
        if (speechSeq != mySeq) return
        val sampleRate = 24000
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        audioTrack = track
        runCatching {
            track.play()
            var offset = 0
            var chunkCounter = 0
            while (offset < pcmBytes.size && speechSeq == mySeq) {
                val len = minOf(4096, pcmBytes.size - offset)
                if (chunkCounter++ % 2 == 0) {
                    val slice = pcmBytes.copyOfRange(offset, offset + len)
                    notifyAmplitude(HinglishVoiceHelper.computeNormalizedRms(slice, len), true)
                }
                track.write(pcmBytes, offset, len)
                offset += len
            }
        }
        runCatching { track.stop(); track.release() }
        if (audioTrack === track) audioTrack = null
        if (speechSeq == mySeq) notifyTtsFinished()
    }

    private fun playVoicePreviewInternal(voiceName: String) {
        val clean = if (voiceName in allowedVoices) voiceName else "Sulafat"
        stopAudioPlayback()
        mainHandler.post {
            runCatching {
                val afd = assets.openFd("payal/voices/friday_${clean}.ogg")
                mediaPlayer?.release()
                mediaPlayer = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                    afd.close()
                    setOnCompletionListener { mp ->
                        mp.release()
                        if (mediaPlayer === mp) mediaPlayer = null
                    }
                    setOnErrorListener { mp, _, _ ->
                        mp.release()
                        if (mediaPlayer === mp) mediaPlayer = null
                        true
                    }
                    prepare()
                    start()
                }
                notifyVoiceEngine("PREVIEW • $clean")
            }
        }
    }

    private fun speakEdgeHumanV2(text: String, mySeq: Int) {
        val requestId = UUID.randomUUID().toString().replace("-", "")
        val gec = EdgeGecV2.generateSecMsGecV2()
        val muid = EdgeGecV2.generateMuid()
        val url = "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1" +
            "?TrustedClientToken=${EdgeGecV2.TRUSTED_CLIENT_TOKEN}" +
            "&Sec-MS-GEC=$gec" +
            "&Sec-MS-GEC-Version=${EdgeGecV2.SEC_MS_GEC_VERSION}" +
            "&ConnectionId=$requestId"

        val req = Request.Builder()
            .url(url)
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
            .header("Cookie", "muid=$muid;")
            .header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/${EdgeGecV2.CHROMIUM_MAJOR}.0.0.0 Safari/537.36 " +
                    "Edg/${EdgeGecV2.CHROMIUM_MAJOR}.0.0.0"
            )
            .build()

        val audioBuffer = ByteArrayOutputStream()
        var settled = false
        val watchdog = Runnable {
            if (!settled && speechSeq == mySeq) {
                settled = true
                runCatching { activeSocket?.cancel() }
                tryGoogleTranslateFemaleTts(text, mySeq)
            }
        }
        mainHandler.postDelayed(watchdog, 5500L)

        activeSocket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (speechSeq != mySeq) { webSocket.close(1000, "Cancel"); return }
                val ts = edgeTimestamp()
                webSocket.send(
                    "X-Timestamp:$ts\r\nContent-Type:application/json; charset=utf-8\r\nPath:speech.config\r\n\r\n" +
                        """{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":"false","wordBoundaryEnabled":"false"},"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}"""
                )
                val escaped = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                    .replace("...", "<break time='260ms'/>").replace("—", "<break time='180ms'/>")
                val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='hi-IN'>" +
                    "<voice name='hi-IN-SwaraNeural'><prosody rate='-4%' pitch='+4Hz'>$escaped</prosody></voice></speak>"
                webSocket.send("X-RequestId:$requestId\r\nContent-Type:application/ssml+xml\r\nX-Timestamp:$ts\r\nPath:ssml\r\n\r\n$ssml")
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (speechSeq != mySeq) return
                val data = bytes.toByteArray()
                if (data.size < 2) return
                val headerLen = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
                val headerEnd = 2 + headerLen
                if (headerEnd <= data.size && String(data, 2, headerLen, Charsets.UTF_8).contains("Path:audio")) {
                    audioBuffer.write(data, headerEnd, data.size - headerEnd)
                }
            }

            override fun onMessage(webSocket: WebSocket, msgText: String) {
                if (speechSeq != mySeq || !msgText.contains("Path:turn.end") || settled) return
                settled = true
                mainHandler.removeCallbacks(watchdog)
                webSocket.close(1000, "Done")
                val mp3 = audioBuffer.toByteArray()
                if (mp3.isNotEmpty()) playMp3Bytes(mp3, mySeq) else tryGoogleTranslateFemaleTts(text, mySeq)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!settled && speechSeq == mySeq) {
                    settled = true
                    mainHandler.removeCallbacks(watchdog)
                    tryGoogleTranslateFemaleTts(text, mySeq)
                }
            }
        })
    }

    private fun tryGoogleTranslateFemaleTts(text: String, mySeq: Int) {
        if (speechSeq != mySeq) return
        Thread {
            val mp3 = runCatching {
                val q = URLEncoder.encode(text.take(200), "UTF-8")
                val req = Request.Builder()
                    .url("https://translate.google.com/translate_tts?ie=UTF-8&q=$q&tl=hi&client=tw-ob")
                    .header("Referer", "https://translate.google.com/")
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36")
                    .build()
                client.newCall(req).execute().use { resp -> if (resp.isSuccessful) resp.body?.bytes() else null }
            }.getOrNull()
            if (speechSeq != mySeq) return@Thread
            if (mp3 != null && mp3.isNotEmpty()) playMp3Bytes(mp3, mySeq) else speakOfflineFallback(text)
        }.start()
    }

    private fun playMp3Bytes(mp3Bytes: ByteArray, mySeq: Int) {
        if (speechSeq != mySeq) return
        val tempFile = File(cacheDir, "payal_voice_${System.currentTimeMillis()}.mp3")
        runCatching { tempFile.writeBytes(mp3Bytes) }.onFailure { speakOfflineFallback(""); return }
        mainHandler.post {
            if (speechSeq != mySeq) { tempFile.delete(); return@post }
            currentTempFile = tempFile
            runCatching {
                mediaPlayer?.release()
                mediaPlayer = MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    setDataSource(tempFile.absolutePath)
                    setOnCompletionListener { mp ->
                        mp.release()
                        if (mediaPlayer === mp) mediaPlayer = null
                        tempFile.delete()
                        if (currentTempFile === tempFile) currentTempFile = null
                        if (speechSeq == mySeq) notifyTtsFinished()
                    }
                    setOnErrorListener { mp, _, _ ->
                        mp.release()
                        if (mediaPlayer === mp) mediaPlayer = null
                        tempFile.delete()
                        if (speechSeq == mySeq) notifyTtsFinished()
                        true
                    }
                    prepare()
                    start()
                }
            }.onFailure { if (speechSeq == mySeq) notifyTtsFinished() }
        }
    }

    private fun speakOfflineFallback(text: String) {
        if (ttsReady && text.isNotBlank()) {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "payal_tts")
        } else {
            notifyTtsFinished()
        }
    }

    private fun edgeTimestamp(): String {
        val sdf = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date())
    }

    private fun startNativeMic() {
        runOnUiThread {
            if (speechRecognizer == null) {
                speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
            }
            speechRecognizer?.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    webView.evaluateJavascript("window.onNativeMicState && window.onNativeMicState(true);", null)
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {
                    val norm = ((rmsdB + 2f) / 12f).coerceIn(0.08f, 1.0f)
                    notifyAmplitude(norm, false)
                }
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    notifyAmplitude(0.08f, false)
                    webView.evaluateJavascript("window.onNativeMicState && window.onNativeMicState(false);", null)
                }
                override fun onError(error: Int) {
                    notifyAmplitude(0.08f, false)
                    webView.evaluateJavascript("window.onNativeMicState && window.onNativeMicState(false);", null)
                }
                override fun onResults(results: Bundle?) {
                    notifyAmplitude(0.08f, false)
                    webView.evaluateJavascript("window.onNativeMicState && window.onNativeMicState(false);", null)
                    val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                    if (spoken.isNotBlank()) {
                        val quoted = JSONObject.quote(spoken)
                        webView.evaluateJavascript("window.onNativeSpeechResult && window.onNativeSpeechResult($quoted);", null)
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
            }
            runCatching { speechRecognizer?.startListening(intent) }
        }
    }

    private fun startGeminiLiveInternal(
        apiKey: String,
        voiceName: String,
        nickname: String,
        mood: String,
        contextSummary: String
    ) {
        stopAudioPlayback()
        if (geminiLiveClient == null) {
            geminiLiveClient = GeminiLiveClient(
                context = applicationContext,
                onState = { connected, speaking, status ->
                    mainHandler.post {
                        val s = JSONObject.quote(status)
                        webView.evaluateJavascript("window.onGeminiLiveState && window.onGeminiLiveState($connected, $speaking, $s);", null)
                    }
                },
                onTranscript = { txt, isUser ->
                    mainHandler.post {
                        val q = JSONObject.quote(txt)
                        webView.evaluateJavascript("window.onGeminiLiveTranscript && window.onGeminiLiveTranscript($q, $isUser);", null)
                    }
                },
                onAmplitude = { level, isPayal ->
                    notifyAmplitude(level, isPayal)
                },
                onMemorySaved = { cat, item ->
                    notifyMemorySaved(cat, item)
                },
                onError = { err ->
                    mainHandler.post {
                        val q = JSONObject.quote(err)
                        webView.evaluateJavascript("window.onGeminiLiveError && window.onGeminiLiveError($q);", null)
                    }
                }
            )
        }
        val cleanVoice = if (voiceName in allowedVoices) voiceName else "Sulafat"
        geminiLiveClient?.start(apiKey.trim(), cleanVoice, nickname, mood, contextSummary)
    }

    inner class PayalBridge {
        @JavascriptInterface
        fun startMic() {
            val granted = ContextCompat.checkSelfPermission(
                this@MainActivity,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) startNativeMic() else micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }

        @JavascriptInterface
        fun startGeminiLive(
            apiKey: String,
            voiceName: String,
            nickname: String,
            mood: String,
            contextSummary: String
        ) {
            val granted = ContextCompat.checkSelfPermission(
                this@MainActivity,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                startGeminiLiveInternal(apiKey, voiceName, nickname, mood, contextSummary)
            } else {
                pendingLiveArgs = arrayOf(apiKey, voiceName, nickname, mood, contextSummary)
                micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }

        @JavascriptInterface
        fun sendGeminiLiveText(text: String): Boolean {
            return geminiLiveClient?.sendClientText(text) == true
        }

        @JavascriptInterface
        fun stopGeminiLive() {
            geminiLiveClient?.stop()
        }

        @JavascriptInterface
        fun speakSmart(text: String, apiKey: String, voiceName: String, styleCue: String) {
            speakSmartInternal(text, apiKey, voiceName, styleCue)
        }

        @JavascriptInterface
        fun playVoicePreview(voiceName: String) {
            playVoicePreviewInternal(voiceName)
        }

        @JavascriptInterface
        fun executePhoneAction(rawReply: String): String {
            return DeviceActionHelper.processAndStripActions(this@MainActivity, rawReply) { cat, item ->
                notifyMemorySaved(cat, item)
            }
        }

        @JavascriptInterface
        fun tryOfflineCommand(rawText: String, nickname: String): String {
            return DeviceActionHelper.tryFastLocalCommand(this@MainActivity, rawText, nickname) { cat, item ->
                notifyMemorySaved(cat, item)
            }.orEmpty()
        }

        @JavascriptInterface
        fun fetchWeatherAsync() {
            Thread {
                val summary = HinglishVoiceHelper.fetchWeatherSummary(client)
                if (summary.isNotBlank()) {
                    mainHandler.post {
                        runCatching {
                            val q = JSONObject.quote(summary)
                            webView.evaluateJavascript("window.onPayalWeather && window.onPayalWeather($q);", null)
                        }
                    }
                }
            }.start()
        }

        @JavascriptInterface
        fun setSystemBarTheme(isDark: Boolean) {
            mainHandler.post { applySystemBarTheme(isDark) }
        }

        @JavascriptInterface
        fun stopAudio() {
            stopAudioPlayback()
        }
    }

    override fun onDestroy() {
        geminiLiveClient?.stop()
        stopAudioPlayback()
        runCatching { speechRecognizer?.destroy() }
        runCatching { tts?.shutdown() }
        super.onDestroy()
    }
}
