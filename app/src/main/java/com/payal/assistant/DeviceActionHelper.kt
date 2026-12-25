package com.payal.assistant

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Ported from Ayra's DeviceActionExecutor + OfflineCommandProcessor:
 * executes real Android phone controls from [ACTION:TYPE|ARG] tags and handles
 * instant 0ms local voice/chat macros without network delay.
 */
object DeviceActionHelper {

    private val actionRegex = Regex("\\[ACTION:([A-Z_]+)\\|([^\\]]+)\\]")

    fun processAndStripActions(
        context: Context,
        rawReply: String,
        onMemorySaved: ((category: String, item: String) -> Unit)? = null
    ): String {
        val matches = actionRegex.findAll(rawReply).toList()
        matches.forEach { match ->
            val type = match.groupValues[1].trim().uppercase(Locale.ROOT)
            val arg = match.groupValues[2].trim()
            runCatching { executeAction(context, type, arg, onMemorySaved) }
        }
        return rawReply.replace(actionRegex, "").replace(Regex("\\s{2,}"), " ").trim()
    }

    fun tryFastLocalCommand(
        context: Context,
        rawText: String,
        nickname: String,
        onMemorySaved: ((category: String, item: String) -> Unit)? = null
    ): String? {
        val lower = rawText.lowercase(Locale.getDefault()).trim()
        val user = nickname.ifBlank { "Jaan" }

        if (lower.contains("good night") || lower.contains("sone ja raha") || lower.contains("so jaao")) {
            processAndStripActions(context, "[ACTION:TORCH|off] [ACTION:VOLUME|down]", onMemorySaved)
            return "Good night $user... torch band kar di aur volume dheema kar diya hai. Sweet dreams."
        }

        if (lower.contains("study mode") || lower.contains("padhai mode")) {
            processAndStripActions(context, "[ACTION:TIMER|2700|Payal Study] [ACTION:VOLUME|down]", onMemorySaved)
            return "Study mode active $user! 45 minute ka focus timer laga diya hai, ab dhyan se padho."
        }

        if ((lower.contains("torch") || lower.contains("flashlight")) &&
            (lower.contains("on") || lower.contains("jala") || lower.contains("chalu"))
        ) {
            processAndStripActions(context, "[ACTION:TORCH|on]", onMemorySaved)
            return "Torch jala di hai, $user."
        }
        if ((lower.contains("torch") || lower.contains("flashlight")) &&
            (lower.contains("off") || lower.contains("band") || lower.contains("bujha"))
        ) {
            processAndStripActions(context, "[ACTION:TORCH|off]", onMemorySaved)
            return "Torch band kar di hai, $user."
        }

        if (lower.contains("volume")) {
            when {
                lower.contains("up") || lower.contains("badha") || lower.contains("tez") -> {
                    processAndStripActions(context, "[ACTION:VOLUME|up]", onMemorySaved)
                    return "Volume badha diya hai $user."
                }
                lower.contains("down") || lower.contains("kam") || lower.contains("dheema") -> {
                    processAndStripActions(context, "[ACTION:VOLUME|down]", onMemorySaved)
                    return "Volume kam kar diya hai $user."
                }
                lower.contains("mute") || lower.contains("silent") -> {
                    processAndStripActions(context, "[ACTION:VOLUME|mute]", onMemorySaved)
                    return "Volume mute kar diya hai $user."
                }
                lower.contains("max") || lower.contains("full") -> {
                    processAndStripActions(context, "[ACTION:VOLUME|max]", onMemorySaved)
                    return "Volume full kar diya hai $user."
                }
            }
        }

        if (lower == "pause" || lower.contains("gaana roko") || lower.contains("music pause")) {
            processAndStripActions(context, "[ACTION:MEDIA_CONTROL|pause]", onMemorySaved)
            return "Music pause kar diya hai $user."
        }
        if (lower.contains("next song") || lower.contains("agla gaana")) {
            processAndStripActions(context, "[ACTION:MEDIA_CONTROL|next]", onMemorySaved)
            return "Agla gaana laga diya $user."
        }

        if (lower == "time" || lower.contains("time kya hua") || lower.contains("kitne baje")) {
            val t = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date())
            return "Abhi $t ho rahe hain, $user."
        }
        if (lower.contains("aaj ki tarikh") || lower.contains("date kya hai")) {
            val d = SimpleDateFormat("EEEE, dd MMMM yyyy", Locale.getDefault()).format(Date())
            return "Aaj $d hai, $user."
        }

        if (lower.contains("battery kitni") || lower.contains("battery percentage") || lower.contains("charge kitna")) {
            val bm = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = bm?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = bm?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            if (level >= 0 && scale > 0) {
                val pct = (level * 100) / scale
                return "Phone ki battery abhi $pct percent hai, $user."
            }
        }

        // Open known apps directly in Live voice or offline mode
        val openVerbs = listOf("open ", "kholo", "khol ", "launch ", "chalao ")
        if (openVerbs.any { lower.contains(it) }) {
            val knownApps = listOf("youtube", "whatsapp", "instagram", "chrome", "maps", "gmail", "spotify", "telegram", "settings")
            val hit = knownApps.firstOrNull { lower.contains(it) }
            if (hit != null) {
                processAndStripActions(context, "[ACTION:OPEN_APP|$hit]", onMemorySaved)
                return "$hit khol diya hai, $user."
            }
        }

        return null
    }

    private fun executeAction(
        context: Context,
        type: String,
        arg: String,
        onMemorySaved: ((String, String) -> Unit)?
    ) {
        when (type) {
            "OPEN_APP" -> openApp(context, arg)
            "TORCH" -> toggleTorch(context, arg.equals("on", true) || arg.equals("true", true))
            "ALARM" -> setAlarm(context, arg)
            "TIMER" -> setTimer(context, arg)
            "SEARCH" -> context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=${Uri.encode(arg)}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            "PLAY_MEDIA" -> playMedia(context, arg)
            "CALL" -> {
                val digits = arg.filter { it.isDigit() || it == '+' }
                val uri = Uri.parse("tel:${Uri.encode(digits.ifBlank { arg })}")
                context.startActivity(Intent(Intent.ACTION_DIAL, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            "WHATSAPP_MSG" -> sendWhatsAppMessage(context, arg)
            "OPEN_CAMERA" -> {
                val act = if (arg.contains("video", true)) MediaStore.ACTION_VIDEO_CAPTURE else MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA
                context.startActivity(Intent(act).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            "MEDIA_CONTROL" -> controlMedia(context, arg)
            "VOLUME" -> adjustVolume(context, arg)
            "NAVIGATE" -> navigateTo(context, arg)
            "OPEN_SETTINGS" -> openSettingsPanel(context, arg)
            "SAVE_MEMORY" -> onMemorySaved?.invoke("memory", arg)
            "SAVE_PERSON" -> onMemorySaved?.invoke("person", arg)
            "SAVE_NOTE" -> onMemorySaved?.invoke("note", arg)
            "ADD_EXPENSE" -> onMemorySaved?.invoke("expense", arg)
            "ADD_ROUTINE" -> {
                onMemorySaved?.invoke("routine", arg)
                val first = arg.split("|", limit = 2).firstOrNull().orEmpty()
                if (first.contains(":")) setAlarm(context, first.trim())
            }
        }
    }

    private fun openApp(context: Context, appQuery: String) {
        val lower = appQuery.lowercase(Locale.ROOT).trim()
        if (lower == "settings") {
            context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        val known = mapOf(
            "youtube" to "com.google.android.youtube",
            "whatsapp" to "com.whatsapp",
            "instagram" to "com.instagram.android",
            "chrome" to "com.android.chrome",
            "maps" to "com.google.android.apps.maps",
            "gmail" to "com.google.android.gm",
            "spotify" to "com.spotify.music",
            "telegram" to "org.telegram.messenger"
        )
        val pm = context.packageManager
        known[lower]?.let { pkg ->
            pm.getLaunchIntentForPackage(pkg)?.let {
                context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            }
        }
        val mainIntent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val match = pm.queryIntentActivities(mainIntent, 0).firstOrNull {
            it.loadLabel(pm).toString().lowercase(Locale.ROOT).contains(lower)
        }
        if (match != null) {
            pm.getLaunchIntentForPackage(match.activityInfo.packageName)?.let {
                context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }

    private fun toggleTorch(context: Context, enable: Boolean) {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        for (id in cm.cameraIdList) {
            val chars = cm.getCameraCharacteristics(id)
            val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            val lens = chars.get(CameraCharacteristics.LENS_FACING)
            if (hasFlash && lens == CameraCharacteristics.LENS_FACING_BACK) {
                cm.setTorchMode(id, enable)
                break
            }
        }
    }

    private fun setAlarm(context: Context, hhmm: String) {
        val parts = hhmm.split(":")
        val h = parts.getOrNull(0)?.trim()?.toIntOrNull()?.coerceIn(0, 23) ?: return
        val m = parts.getOrNull(1)?.trim()?.toIntOrNull()?.coerceIn(0, 59) ?: 0
        val i = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, h)
            putExtra(AlarmClock.EXTRA_MINUTES, m)
            putExtra(AlarmClock.EXTRA_MESSAGE, "Payal Alarm")
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(i)
    }

    private fun setTimer(context: Context, arg: String) {
        val parts = arg.split("|", limit = 2)
        val sec = parts.getOrNull(0)?.trim()?.toIntOrNull()?.coerceAtLeast(1) ?: 60
        val label = parts.getOrNull(1)?.trim()?.ifBlank { "Payal Timer" } ?: "Payal Timer"
        val i = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, sec)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(i)
    }

    private fun playMedia(context: Context, query: String) {
        val searchIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
            putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
            putExtra(SearchManager.QUERY, query)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (runCatching { context.startActivity(searchIntent) }.isFailure) {
            val yt = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(query)}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(yt)
        }
    }

    private fun sendWhatsAppMessage(context: Context, arg: String) {
        val parts = arg.split("|", limit = 2)
        val target = parts.getOrNull(0)?.trim().orEmpty()
        val msg = parts.getOrNull(1)?.trim().orEmpty()
        val digits = target.filter { it.isDigit() }
        val uri = if (digits.length >= 6) {
            Uri.parse("https://wa.me/$digits?text=${Uri.encode(msg)}")
        } else {
            Uri.parse("https://api.whatsapp.com/send?text=${Uri.encode(msg)}")
        }
        context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun controlMedia(context: Context, cmd: String) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val code = when (cmd.lowercase(Locale.ROOT).trim()) {
            "next", "skip" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous", "prev" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "pause", "stop" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        }
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    private fun adjustVolume(context: Context, cmd: String) {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        when (cmd.lowercase(Locale.ROOT).trim()) {
            "up", "high" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            "down", "low" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            "mute", "silent" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
            "unmute" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
            "max", "full" -> am.setStreamVolume(AudioManager.STREAM_MUSIC, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC), AudioManager.FLAG_SHOW_UI)
        }
    }

    private fun navigateTo(context: Context, dest: String) {
        val nav = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=${Uri.encode(dest)}")).apply {
            setPackage("com.google.android.apps.maps")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(nav) }.onFailure {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse("https://maps.google.com/?q=${Uri.encode(dest)}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    private fun openSettingsPanel(context: Context, panel: String) {
        val action = when (panel.lowercase(Locale.ROOT).trim()) {
            "wifi", "wi-fi" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth", "bt" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "location", "gps" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "battery" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
