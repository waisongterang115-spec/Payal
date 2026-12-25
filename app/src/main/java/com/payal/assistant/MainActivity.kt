package com.payal.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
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
import androidx.webkit.WebViewAssetLoader
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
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
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
    private var activeSocket: WebSocket? = null
    private var mediaPlayer: MediaPlayer? = null
    private var currentTempFile: File? = null
    @Volatile private var speechCancelled = false

    private val micPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startNativeMic()
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.parseColor("#020609")
        window.navigationBarColor = Color.parseColor("#020609")

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale("hi", "IN")
                tts?.setPitch(1.10f)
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
            setBackgroundColor(Color.parseColor("#020609"))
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
        mainHandler.post {
            runCatching {
                webView.evaluateJavascript("window.onNativeTtsComplete && window.onNativeTtsComplete();", null)
            }
        }
    }

    private fun stopAudioPlayback() {
        speechCancelled = true
        runCatching { activeSocket?.cancel() }
        activeSocket = null
        mainHandler.post {
            runCatching {
                mediaPlayer?.let { mp -> if (mp.isPlaying) mp.stop(); mp.release() }
            }
            mediaPlayer = null
            currentTempFile?.delete()
            currentTempFile = null
            runCatching { tts?.stop() }
        }
    }

    private fun speakEdgeHuman(text: String) {
        stopAudioPlayback()
        speechCancelled = false
        val requestId = UUID.randomUUID().toString().replace("-", "")
        val gec = generateSecMsGec()
        val url = "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1" +
            "?TrustedClientToken=$TRUSTED_CLIENT_TOKEN" +
            "&Sec-MS-GEC=$gec" +
            "&Sec-MS-GEC-Version=$SEC_MS_GEC_VERSION" +
            "&ConnectionId=$requestId"

        val req = Request.Builder()
            .url(url)
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0")
            .build()

        val audioBuffer = ByteArrayOutputStream()
        var settled = false
        val watchdog = Runnable {
            if (!settled && !speechCancelled) {
                settled = true
                runCatching { activeSocket?.cancel() }
                speakOfflineFallback(text)
            }
        }
        mainHandler.postDelayed(watchdog, 4500L)

        activeSocket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (speechCancelled) { webSocket.close(1000, "Cancel"); return }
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
                if (speechCancelled) return
                val data = bytes.toByteArray()
                if (data.size < 2) return
                val headerLen = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
                val headerEnd = 2 + headerLen
                if (headerEnd <= data.size && String(data, 2, headerLen, Charsets.UTF_8).contains("Path:audio")) {
                    audioBuffer.write(data, headerEnd, data.size - headerEnd)
                }
            }

            override fun onMessage(webSocket: WebSocket, msgText: String) {
                if (speechCancelled || !msgText.contains("Path:turn.end") || settled) return
                settled = true
                mainHandler.removeCallbacks(watchdog)
                webSocket.close(1000, "Done")
                val mp3 = audioBuffer.toByteArray()
                if (mp3.isNotEmpty()) playMp3Bytes(mp3) else speakOfflineFallback(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!settled && !speechCancelled) {
                    settled = true
                    mainHandler.removeCallbacks(watchdog)
                    speakOfflineFallback(text)
                }
            }
        })
    }

    private fun playMp3Bytes(mp3Bytes: ByteArray) {
        if (speechCancelled) return
        val tempFile = File(cacheDir, "payal_voice_${System.currentTimeMillis()}.mp3")
        runCatching { tempFile.writeBytes(mp3Bytes) }.onFailure { speakOfflineFallback(""); return }
        mainHandler.post {
            if (speechCancelled) { tempFile.delete(); return@post }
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
                        currentTempFile = null
                        notifyTtsFinished()
                    }
                    setOnErrorListener { mp, _, _ ->
                        mp.release()
                        if (mediaPlayer === mp) mediaPlayer = null
                        tempFile.delete()
                        notifyTtsFinished()
                        true
                    }
                    prepare()
                    start()
                }
            }.onFailure { notifyTtsFinished() }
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

    private fun generateSecMsGec(): String {
        val unixSeconds = System.currentTimeMillis() / 1000L
        var ticks = unixSeconds + 11644473600L
        ticks -= (ticks % 300L)
        val winTicks = ticks * 10_000_000L
        val digest = MessageDigest.getInstance("SHA-256").digest("$winTicks$TRUSTED_CLIENT_TOKEN".toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02X".format(it) }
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
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    webView.evaluateJavascript("window.onNativeMicState && window.onNativeMicState(false);", null)
                }
                override fun onError(error: Int) {
                    webView.evaluateJavascript("window.onNativeMicState && window.onNativeMicState(false);", null)
                }
                override fun onResults(results: Bundle?) {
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
        fun speakHumanNeural(text: String) {
            speakEdgeHuman(text)
        }

        @JavascriptInterface
        fun stopAudio() {
            stopAudioPlayback()
        }

        @JavascriptInterface
        fun speakOffline(text: String) {
            speakOfflineFallback(text)
        }
    }

    override fun onDestroy() {
        stopAudioPlayback()
        runCatching { speechRecognizer?.destroy() }
        runCatching { tts?.shutdown() }
        super.onDestroy()
    }

    companion object {
        private const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
        private const val SEC_MS_GEC_VERSION = "1-131.0.2903.51"
    }
}
