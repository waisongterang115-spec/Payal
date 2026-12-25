package com.payal.assistant

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * True real-time bidirectional Gemini Live Native Audio WebSocket client
 * using gemini-2.5-flash-native-audio-preview-12-2025 for maximum human-like warmth.
 */
class GeminiLiveClient(
    private val onState: (connected: Boolean, speaking: Boolean, status: String) -> Unit,
    private val onTranscript: (text: String, isUser: Boolean) -> Unit,
    private val onError: (String) -> Unit
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private var webSocket: WebSocket? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private val pcmQueue = LinkedBlockingQueue<ByteArray>()
    private var playbackThread: Thread? = null
    private var recordThread: Thread? = null
    @Volatile private var active = false
    @Volatile private var speaking = false
    private val assistantOutBuf = StringBuilder()

    fun start(apiKey: String, voiceName: String, nickname: String, mood: String) {
        stop()
        if (apiKey.isBlank()) {
            onError("Gemini API Key daalein (⚙ Voice/API) — Live Voice ke liye zaroori hai.")
            return
        }
        active = true
        onState(false, false, "CONNECTING GEMINI LIVE...")

        val sysPrompt = """
            You are PAYAL, a deeply expressive, warm, Stonic-style Indian Hinglish AI companion talking live with $nickname.
            Current Mood: $mood.
            Voice & Feeling rules:
            - Speak natural, intimate Hinglish with warm emotions, gentle chuckles ("Hehe..."), soft pauses, and genuine care.
            - Keep replies concise (1-3 heartfelt sentences) so it feels like a real phone call.
            - Respond naturally to tone and emotions — never sound robotic.
        """.trimIndent()

        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        val req = Request.Builder().url(url).build()

        webSocket = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                val setup = JSONObject().apply {
                    put("setup", JSONObject().apply {
                        put("model", LIVE_MODEL)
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
                        put("inputAudioTranscription", JSONObject())
                        put("outputAudioTranscription", JSONObject())
                        put("realtimeInputConfig", JSONObject().apply {
                            put("automaticActivityDetection", JSONObject().apply {
                                put("endOfSpeechSensitivity", "END_SENSITIVITY_HIGH")
                                put("silenceDurationMs", 320)
                            })
                            put("activityHandling", "START_OF_ACTIVITY_INTERRUPTS")
                        })
                        put("contextWindowCompression", JSONObject().apply {
                            put("slidingWindow", JSONObject())
                        })
                        put("systemInstruction", JSONObject().apply {
                            put("parts", JSONArray().put(JSONObject().put("text", sysPrompt)))
                        })
                    })
                }
                ws.send(setup.toString())
            }

            override fun onMessage(ws: WebSocket, text: String) {
                handleServerJson(text)
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                handleServerJson(bytes.utf8())
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                val wasActive = active
                stopHardware()
                if (wasActive && code != 1000) {
                    onError("Gemini Live closed ($code): $reason")
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                val msg = t.message ?: response?.message ?: "Connection failed"
                stopHardware()
                onError("Gemini Live error: $msg")
            }
        })
    }

    private fun handleServerJson(raw: String) {
        runCatching {
            val json = JSONObject(raw)
            if (json.has("setupComplete")) {
                onState(true, false, "GEMINI LIVE CONNECTED")
                startAudioTrack()
                startAudioRecord()
                return
            }

            val sc = json.optJSONObject("serverContent") ?: return

            sc.optJSONObject("inputTranscription")?.optString("text")?.let { u ->
                if (u.isNotBlank()) onTranscript("You: $u", true)
            }
            sc.optJSONObject("outputTranscription")?.optString("text")?.let { out ->
                if (out.isNotBlank()) {
                    assistantOutBuf.append(out)
                    onTranscript(assistantOutBuf.toString().trim(), false)
                }
            }

            if (sc.optBoolean("interrupted", false)) {
                speaking = false
                pcmQueue.clear()
                assistantOutBuf.clear()
                onState(true, false, "GEMINI LIVE LISTENING")
                return
            }

            if (sc.optBoolean("turnComplete", false)) {
                speaking = false
                assistantOutBuf.clear()
                onState(true, false, "GEMINI LIVE LISTENING")
            }

            val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts") ?: return
            for (i in 0 until parts.length()) {
                val p = parts.optJSONObject(i) ?: continue
                val inline = p.optJSONObject("inlineData") ?: continue
                val mime = inline.optString("mimeType")
                val b64 = inline.optString("data")
                if (mime.startsWith("audio/pcm") && b64.isNotEmpty()) {
                    if (!speaking) {
                        speaking = true
                        onState(true, true, "GEMINI LIVE SPEAKING")
                    }
                    pcmQueue.offer(Base64.decode(b64, Base64.DEFAULT))
                }
            }
        }
    }

    private fun startAudioTrack() {
        val sr = 24000
        val minBuf = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(4096)
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sr)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build().apply { play() }

        playbackThread = Thread {
            while (active) {
                val chunk = runCatching { pcmQueue.poll(120, TimeUnit.MILLISECONDS) }.getOrNull() ?: continue
                runCatching { audioTrack?.write(chunk, 0, chunk.size) }
            }
        }.apply { start() }
    }

    @SuppressLint("MissingPermission")
    private fun startAudioRecord() {
        val sr = 16000
        val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(3200)
        audioRecord = runCatching {
            AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2)
        }.getOrNull()
        if (audioRecord == null || audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { audioRecord?.release() }
            audioRecord = runCatching {
                AudioRecord(MediaRecorder.AudioSource.MIC, sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2)
            }.getOrNull()
        }
        val rec = audioRecord ?: run {
            onError("Microphone open nahi ho paaya")
            return
        }
        if (AcousticEchoCanceler.isAvailable()) {
            runCatching { echoCanceler = AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } }
        }
        if (NoiseSuppressor.isAvailable()) {
            runCatching { noiseSuppressor = NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true } }
        }
        runCatching { rec.startRecording() }

        recordThread = Thread {
            val buf = ByteArray(2048)
            while (active) {
                val n = rec.read(buf, 0, buf.size)
                if (n > 0) {
                    val b64 = Base64.encodeToString(buf, 0, n, Base64.NO_WRAP)
                    val payload = JSONObject().apply {
                        put("realtimeInput", JSONObject().apply {
                            put("audio", JSONObject().apply {
                                put("mimeType", "audio/pcm;rate=16000")
                                put("data", b64)
                            })
                        })
                    }
                    webSocket?.send(payload.toString())
                }
            }
        }.apply { start() }
    }

    private fun stopHardware() {
        active = false
        speaking = false
        pcmQueue.clear()
        runCatching { recordThread?.interrupt() }
        runCatching { playbackThread?.interrupt() }
        recordThread = null
        playbackThread = null
        runCatching { echoCanceler?.release() }; echoCanceler = null
        runCatching { noiseSuppressor?.release() }; noiseSuppressor = null
        runCatching { audioRecord?.stop(); audioRecord?.release() }; audioRecord = null
        runCatching { audioTrack?.stop(); audioTrack?.release() }; audioTrack = null
    }

    fun stop() {
        active = false
        runCatching { webSocket?.close(1000, "Stopped") }
        webSocket = null
        stopHardware()
        onState(false, false, "PAYAL IS LISTENING")
    }

    companion object {
        private const val LIVE_MODEL = "models/gemini-2.5-flash-native-audio-preview-12-2025"
    }
}
