package com.leitz.voiceai

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

class VoiceControlService : Service(), TextToSpeech.OnInitListener {

    companion object {
        const val ACTION_START = "com.leitz.voiceai.ACTION_START"
        const val ACTION_LISTEN_NOW = "com.leitz.voiceai.ACTION_LISTEN_NOW"
        const val ACTION_DICTATE_AUDIO = "com.leitz.voiceai.ACTION_DICTATE_AUDIO"
        const val ACTION_STOP_SPEAKING = "com.leitz.voiceai.ACTION_STOP_SPEAKING"
        const val ACTION_TOGGLE_WAKE = "com.leitz.voiceai.ACTION_TOGGLE_WAKE"
        const val EXTRA_WAKE_ENABLED = "wake_enabled"
        const val DEFAULT_API_KEY = "AQ.Ab8RN6KxsTQ4jrEwYrvvnh_dpBjihuZ5Lmf1OqxiwO7fnZafdw"

        private const val CHANNEL_ID = "nhimy_voice_channel"
        private const val NOTIF_ID = 4001

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val history = mutableListOf<Pair<String, String>>()
    private val prefs by lazy { getSharedPreferences("nhimy_car_ai_v3", Context.MODE_PRIVATE) }

    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var windowManager: WindowManager? = null
    private var floatingView: TextView? = null

    private var mediaRecorder: MediaRecorder? = null
    private var audioFile: File? = null
    private var isRecordingAudio = false

    private var isListening = false
    private var isSpeaking = false
    private var awaitingDirectCommand = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        createNotificationChannel()
        tts = TextToSpeech(this, this)
        setupFloatingBubble()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundSafe()

        when (intent?.action) {
            ACTION_LISTEN_NOW -> triggerDirectCommand()
            ACTION_DICTATE_AUDIO -> {
                if (isRecordingAudio) stopAudioDictationAndProcess()
                else startAudioDictation()
            }
            ACTION_STOP_SPEAKING -> {
                tts?.stop()
                isSpeaking = false
                if (isRecordingAudio) cancelAudioRecording()
                updateStatus("Đã im lặng • Đang nghe nền 'Nhi ơi / My ơi'")
                if (isWakeEnabled()) scheduleNextListen(500)
            }
            ACTION_TOGGLE_WAKE -> {
                val enabled = intent.getBooleanExtra(EXTRA_WAKE_ENABLED, true)
                prefs.edit().putBoolean("wake_enabled", enabled).apply()
                if (enabled) {
                    updateStatus("Đang nghe nền 'Nhi ơi / My ơi'...")
                    scheduleNextListen(300)
                } else {
                    stopListening()
                    updateStatus("Đã tắt nghe nền tự động")
                }
            }
            else -> {
                if (isWakeEnabled()) {
                    updateStatus("Đang nghe nền 'Nhi ơi / My ơi'...")
                    scheduleNextListen(500)
                } else {
                    updateStatus("Chạm nút nổi hoặc Gọi Nhi My ngay")
                }
            }
        }
        return START_STICKY
    }

    private fun startForegroundSafe() {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Nhi My Car AI v4.0")
            .setContentText("Đang nghe lệnh 'Nhi ơi / My ơi' xuyên app & soạn giọng Miền Tây")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pi)
            .setOngoing(true)
            .setSilent(true)
            .build()

        try {
            val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && hasMic) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (_: Exception) {
            try {
                startForeground(NOTIF_ID, notification)
            } catch (_: Exception) {
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Nhi My Voice Control",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Giữ trợ lý giọng nói Nhi My nghe nền khi mở TikTok, YouTube, Zalo"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(channel)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupFloatingBubble() {
        if (!Settings.canDrawOverlays(this)) return
        if (floatingView != null) return

        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val density = resources.displayMetrics.density
        val padH = (12 * density).toInt()
        val padV = (8 * density).toInt()

        val pill = TextView(this).apply {
            text = "🎙️ Nhi My"
            textSize = 12f
            setTextColor(Color.WHITE)
            setPadding(padH, padV, padH, padV)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC0F172A"))
                cornerRadius = 24 * density
                setStroke((1.5f * density).toInt(), Color.parseColor("#38BDF8"))
            }
        }

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = (12 * density).toInt()
            y = (110 * density).toInt()
        }

        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false
        var longPressed = false

        val longPressRunnable = Runnable {
            longPressed = true
            if (isRecordingAudio) stopAudioDictationAndProcess()
            else startAudioDictation()
        }

        pill.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    longPressed = false
                    handler.postDelayed(longPressRunnable, 550)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (touchX - event.rawX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 12 || abs(dy) > 12) {
                        moved = true
                        handler.removeCallbacks(longPressRunnable)
                        params.x = initX + dx
                        params.y = initY + dy
                        try {
                            windowManager?.updateViewLayout(pill, params)
                        } catch (_: Exception) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPressRunnable)
                    if (!moved && !longPressed) {
                        if (isRecordingAudio) stopAudioDictationAndProcess()
                        else triggerDirectCommand()
                    }
                    true
                }
                else -> false
            }
        }

        try {
            windowManager?.addView(pill, params)
            floatingView = pill
        } catch (_: Exception) {
        }
    }

    private fun updateBubbleLabel(label: String, borderHex: String = "#38BDF8") {
        handler.post {
            floatingView?.let { pill ->
                pill.text = label
                val density = resources.displayMetrics.density
                pill.background = GradientDrawable().apply {
                    setColor(Color.parseColor("#CC0F172A"))
                    cornerRadius = 24 * density
                    setStroke((1.5f * density).toInt(), Color.parseColor(borderHex))
                }
            }
        }
    }

    private fun updateStatus(msg: String) {
        VoiceBridge.postStatus(msg)
    }

    private fun isWakeEnabled(): Boolean = prefs.getBoolean("wake_enabled", true)
    private fun getApiKey(): String = prefs.getString("api_key", DEFAULT_API_KEY)?.trim().orEmpty()

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            tts?.language = Locale("vi", "VN")
            tts?.setSpeechRate(1.06f)
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    isSpeaking = true
                }

                override fun onDone(utteranceId: String?) {
                    isSpeaking = false
                    handler.post {
                        updateBubbleLabel("🎙️ Nhi My")
                        if (isWakeEnabled() && !isRecordingAudio) scheduleNextListen(400)
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    isSpeaking = false
                    handler.post {
                        updateBubbleLabel("🎙️ Nhi My")
                        if (isWakeEnabled() && !isRecordingAudio) scheduleNextListen(500)
                    }
                }
            })
        }
    }

    fun speak(text: String) {
        val clean = text.replace(Regex("[*#_`~]"), "").trim()
        if (clean.isEmpty()) return
        stopListening()
        isSpeaking = true
        updateBubbleLabel("🔊 Đang nói", "#22C55E")
        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, "nhimy_v4_${System.currentTimeMillis()}")
        }
        tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, params, "nhimy_v4_${System.currentTimeMillis()}")
    }

    private fun triggerDirectCommand() {
        if (isRecordingAudio) {
            stopAudioDictationAndProcess()
            return
        }
        tts?.stop()
        isSpeaking = false
        awaitingDirectCommand = true
        updateBubbleLabel("🎧 Đang nghe...", "#F59E0B")
        updateStatus("Đang nghe lệnh trực tiếp...")
        startListeningOnce()
    }

    private fun scheduleNextListen(delayMs: Long) {
        handler.removeCallbacks(restartListenRunnable)
        handler.postDelayed(restartListenRunnable, delayMs)
    }

    private val restartListenRunnable = Runnable {
        if (isWakeEnabled() && !isSpeaking && !isListening && !isRecordingAudio) {
            startListeningOnce()
        }
    }

    private fun stopListening() {
        handler.removeCallbacks(restartListenRunnable)
        isListening = false
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        }
        speechRecognizer = null
    }

    private fun startListeningOnce() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            updateStatus("Chưa có quyền Micro")
            return
        }
        if (isSpeaking || isRecordingAudio) return
        stopListening()

        try {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
            speechRecognizer?.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    isListening = true
                    if (awaitingDirectCommand) {
                        updateStatus("Đang nghe lệnh của bạn...")
                        updateBubbleLabel("🎧 Nói đi...", "#F59E0B")
                    } else {
                        updateStatus("Đang nghe nền 'Nhi ơi / My ơi'...")
                        updateBubbleLabel("🎙️ Nhi My", "#38BDF8")
                    }
                }

                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}

                override fun onError(error: Int) {
                    isListening = false
                    awaitingDirectCommand = false
                    updateBubbleLabel("🎙️ Nhi My", "#38BDF8")
                    if (isWakeEnabled() && !isSpeaking && !isRecordingAudio) {
                        val backoff = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 1200L else 550L
                        scheduleNextListen(backoff)
                    }
                }

                override fun onResults(results: Bundle?) {
                    isListening = false
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val heard = matches?.firstOrNull()?.trim().orEmpty()
                    updateBubbleLabel("🎙️ Nhi My", "#38BDF8")
                    if (heard.isNotEmpty()) {
                        handleHeardSpeech(heard)
                    } else if (isWakeEnabled() && !isSpeaking) {
                        scheduleNextListen(450)
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "vi-VN")
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            }
            speechRecognizer?.startListening(intent)
        } catch (_: Exception) {
            isListening = false
            if (isWakeEnabled()) scheduleNextListen(1200)
        }
    }

    private fun handleHeardSpeech(heard: String) {
        val lower = heard.lowercase(Locale("vi", "VN"))
        val wakePatterns = listOf("nhi my ơi", "nhi mi ơi", "nhi ơi", "my ơi", "mi ơi", "ê nhi", "ê my")

        if (awaitingDirectCommand) {
            awaitingDirectCommand = false
            processUserCommand(heard)
            return
        }

        val matchedWake = wakePatterns.firstOrNull { lower.contains(it) }
        if (matchedWake != null) {
            val idx = lower.indexOf(matchedWake)
            val afterWake = heard.substring((idx + matchedWake.length).coerceAtMost(heard.length))
                .trim(' ', ',', '.', '?', '!', ':')
            if (afterWake.isEmpty()) {
                awaitingDirectCommand = true
                updateStatus("Dạ, Nhi My nghe đây!")
                VoiceBridge.postChat("Nhi My", "Dạ em nghe đây, bạn nói lệnh đi!")
                speak("Dạ em nghe")
            } else {
                processUserCommand(afterWake)
            }
        } else {
            if (isWakeEnabled() && !isSpeaking) scheduleNextListen(350)
        }
    }

    private fun stripWakeWords(raw: String): String {
        var cleaned = raw.trim()
        val leadRegex = Regex("(?i)^((nhi\\s*my|nhi\\s*mi|nhi|my|mi)\\s*(ơi|oi)|ê\\s*(nhi|my|mi))[,\\.\\s!?]*")
        val trailRegex = Regex("(?i)[,\\.\\s!?]*((nhi\\s*my|nhi\\s*mi|nhi|my|mi)\\s*(ơi|oi))+$")
        repeat(3) {
            cleaned = cleaned.replace(leadRegex, "").replace(trailRegex, "").trim(' ', ',', '.', '?', '!', ':')
        }
        return cleaned
    }

    private fun processUserCommand(rawCmd: String) {
        val cmd = stripWakeWords(rawCmd).ifEmpty { rawCmd.trim() }
        VoiceBridge.postChat("Bạn", cmd)
        val lower = cmd.lowercase(Locale("vi", "VN")).trim()
        val acc = NhiMyAccessibilityService.instance

        // === TIER 1: INSTANT OFFLINE REFLEX (< 0.5s) ===
        when {
            // Audio-direct Mekong Delta dictation
            lower == "soạn văn bản" || lower == "ghi âm soạn tin" || lower == "bật soạn văn bản" -> {
                startAudioDictation()
                return
            }

            // Inline smart Mekong Delta dictation
            lower.startsWith("soạn tin") || lower.startsWith("soạn văn bản") ||
                lower.startsWith("soạn lịch sự") || lower.startsWith("gõ chữ") ||
                lower.startsWith("nhắn tin") -> {
                val formal = lower.contains("lịch sự") || lower.contains("công việc") || lower.contains("sếp") || lower.contains("khách")
                val rawText = cmd.replace(
                    Regex("(?i)^(soạn tin|soạn văn bản|soạn lịch sự|gõ chữ|nhắn tin)\\s*(lịch sự|công việc|ngắn gọn)?\\s*:?\\s*"),
                    ""
                ).trim()
                if (rawText.isEmpty()) {
                    startAudioDictation()
                } else {
                    polishAndFillMekongText(rawText, formal)
                }
                return
            }

            // TikTok / Reels / Shorts instant swipe & interaction
            lower.contains("lướt tiếp") || lower.contains("qua clip") || lower.contains("lướt lên") ||
                lower.contains("video tiếp") || lower == "lướt" || lower == "tiếp" || lower == "tiếp theo" -> {
                if (acc != null) {
                    acc.swipeUp()
                    updateStatus("Đã lướt tiếp")
                    if (isWakeEnabled()) scheduleNextListen(450)
                } else {
                    speak("Bạn chưa bật quyền Trợ năng cho Nhi My.")
                }
                return
            }
            lower.contains("clip trước") || lower.contains("lướt xuống") || lower.contains("video trước") || lower.contains("quay lại clip") -> {
                if (acc != null) {
                    acc.swipeDown()
                    updateStatus("Đã lướt về clip trước")
                    if (isWakeEnabled()) scheduleNextListen(450)
                } else {
                    speak("Bạn chưa bật quyền Trợ năng cho Nhi My.")
                }
                return
            }
            lower.contains("vuốt trái") -> {
                acc?.swipeLeft()
                if (isWakeEnabled()) scheduleNextListen(450)
                return
            }
            lower.contains("vuốt phải") -> {
                acc?.swipeRight()
                if (isWakeEnabled()) scheduleNextListen(450)
                return
            }
            lower.contains("thả tim") || lower.contains("bấm tim") || lower.contains("like clip") -> {
                if (acc != null) {
                    acc.doubleTapCenter()
                    updateStatus("Đã thả tim")
                    if (isWakeEnabled()) scheduleNextListen(450)
                } else {
                    speak("Chưa bật Trợ năng.")
                }
                return
            }
            lower.contains("tạm dừng") || lower.contains("dừng clip") || lower.contains("phát tiếp") || lower == "dừng lại" -> {
                acc?.tapCenter()
                if (isWakeEnabled()) scheduleNextListen(450)
                return
            }

            // System navigation
            lower == "quay lại" || lower == "trở lại" || lower == "thoát ra" -> {
                acc?.performBack()
                if (isWakeEnabled()) scheduleNextListen(450)
                return
            }
            lower.contains("về màn hình chính") || lower.contains("về trang chủ") || lower == "về nhà" -> {
                acc?.performHome()
                if (isWakeEnabled()) scheduleNextListen(450)
                return
            }
            lower.contains("về nhi my") || lower.contains("mở nhi my") -> {
                bringMainActivityToFront()
                speak("Đã mở màn hình Nhi My")
                return
            }
            lower.contains("đa nhiệm") -> {
                acc?.performRecents()
                if (isWakeEnabled()) scheduleNextListen(450)
                return
            }

            // Volume controls
            lower.contains("to lên") || lower.contains("tăng âm lượng") || lower.contains("mở loa to") -> {
                adjustVolume(AudioManager.ADJUST_RAISE, 2)
                speak("Đã tăng âm lượng")
                return
            }
            lower.contains("nhỏ lại") || lower.contains("nhỏ tiếng") || lower.contains("giảm âm lượng") -> {
                adjustVolume(AudioManager.ADJUST_LOWER, 2)
                speak("Đã giảm âm lượng")
                return
            }
            lower.contains("tắt tiếng") || lower.contains("tắt loa") -> {
                adjustVolume(AudioManager.ADJUST_MUTE, 1)
                updateStatus("Đã tắt tiếng")
                if (isWakeEnabled()) scheduleNextListen(450)
                return
            }
            lower.contains("bật tiếng") || lower.contains("mở tiếng") -> {
                adjustVolume(AudioManager.ADJUST_UNMUTE, 1)
                speak("Đã bật lại âm lượng")
                return
            }

            // Click button by text label
            lower == "bấm gửi" || lower == "gửi đi" || lower == "nhấn gửi" -> {
                val ok = acc?.clickByText("Gửi") == true || acc?.clickByText("Send") == true
                if (ok) speak("Đã bấm gửi") else speak("Không thấy nút gửi trên màn hình")
                return
            }
            lower.contains("bỏ qua quảng cáo") || lower == "bấm bỏ qua" -> {
                val ok = acc?.clickByText("Bỏ qua") == true || acc?.clickByText("Skip") == true
                if (ok) updateStatus("Đã bỏ qua quảng cáo") else speak("Không thấy nút bỏ qua")
                if (ok && isWakeEnabled()) scheduleNextListen(450)
                return
            }
            lower.startsWith("bấm vào ") || lower.startsWith("nhấn vào ") || lower.startsWith("bấm ") -> {
                val label = cmd.replace(Regex("(?i)^(bấm vào|nhấn vào|bấm|nhấn)\\s+"), "").trim()
                if (label.isNotEmpty()) {
                    val ok = acc?.clickByText(label) == true
                    if (ok) speak("Đã bấm $label") else speak("Không tìm thấy nút $label trên màn hình")
                    return
                }
            }

            // YouTube play / search / open
            lower.contains("youtube") || lower.startsWith("xem clip ") || lower.startsWith("phát nhạc ") || lower.startsWith("mở bài ") -> {
                handleYouTubeCommand(cmd, lower)
                return
            }

            // TikTok search / open
            lower.contains("tiktok") || lower.contains("tik tok") -> {
                handleTikTokCommand(cmd, lower)
                return
            }

            // Car HUD commands preserved from v3.1
            lower.contains("dò cam") || lower.contains("kết nối cam") -> {
                bringMainActivityToFront()
                VoiceBridge.onStartRtspScan?.invoke()
                speak("Đang tự động dò camera hành trình")
                return
            }
            lower.contains("dẫn đường") || lower.contains("chỉ đường") || lower.contains("đi đến ") || lower.contains("đi tới ") || lower.startsWith("về ") -> {
                val dest = cmd.replace(Regex("(?i)^.*?(dẫn đường|chỉ đường|đi đến|đi tới|về)\\s*(đến|tới|về|ra|vào)?\\s*"), "").trim()
                if (dest.isNotEmpty()) {
                    navigateToDestination(dest)
                    return
                }
            }
            lower.startsWith("soi ") || lower.contains("xem kẹt xe") || lower.contains("kiểm tra kẹt xe") || lower.contains("kẹt xe ở ") -> {
                val place = cmd.replace(Regex("(?i)(soi|xem|kiểm tra)\\s*(kẹt xe|giao thông|đường)?\\s*(ở|tại|đoạn|khu vực)?\\s*"), "").trim()
                if (place.isNotEmpty()) {
                    searchAndShowOnWaze(place)
                    return
                }
            }
            lower.contains("tốc độ") -> {
                val msg = "Tốc độ hiện tại là ${VoiceBridge.currentSpeedKmh} ki lô mét trên giờ, giới hạn ${VoiceBridge.currentLimitKmh}."
                VoiceBridge.postChat("Nhi My", msg)
                speak(msg)
                return
            }
            lower.startsWith("mở ") -> {
                val appQuery = cmd.replace(Regex("(?i)^mở\\s+(app|ứng dụng)?\\s*"), "").trim()
                if (appQuery.isNotEmpty() && launchAppByName(appQuery)) {
                    return
                }
            }
        }

        // === TIER 2: GEMINI SMART AI PLANNER & CONVERSATION ===
        askGeminiSmartAgent(cmd)
    }

    private fun handleYouTubeCommand(cmd: String, lower: String) {
        val autoPlay = lower.startsWith("phát ") || lower.contains("phát nhạc") || lower.startsWith("mở bài ")
        val query = cmd
            .replace(Regex("(?i)(mở|xem|tìm|phát|kiếm)\\s*(clip|video|nhạc|bài|trên)?\\s*"), "")
            .replace(Regex("(?i)(trên\\s*)?youtube"), "")
            .trim()

        if (query.isEmpty()) {
            launchPackageOrSpeak("com.google.android.youtube", "YouTube")
            return
        }

        if (autoPlay) {
            try {
                val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                    putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
                    putExtra(android.app.SearchManager.QUERY, query)
                    setPackage("com.google.android.youtube")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
                speak("Đang phát $query trên YouTube")
                return
            } catch (_: Exception) {
            }
        }

        try {
            val intent = Intent(Intent.ACTION_SEARCH).apply {
                setPackage("com.google.android.youtube")
                putExtra("query", query)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            speak("Đang tìm $query trên YouTube")
        } catch (_: Exception) {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val webIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=$encoded")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(webIntent)
            speak("Đang mở kết quả $query trên YouTube")
        }
    }

    private fun handleTikTokCommand(cmd: String, lower: String) {
        val query = cmd
            .replace(Regex("(?i)(mở|xem|tìm|lướt|kiếm)\\s*(clip|video|trên)?\\s*"), "")
            .replace(Regex("(?i)(trên\\s*)?tik\\s*tok"), "")
            .trim()

        val tiktokPkg = listOf("com.ss.android.ugc.trill", "com.zhiliaoapp.musically")
            .firstOrNull { packageManager.getLaunchIntentForPackage(it) != null }

        if (query.isEmpty()) {
            if (tiktokPkg != null) {
                launchPackageOrSpeak(tiktokPkg, "TikTok")
            } else {
                speak("Máy chưa cài ứng dụng TikTok.")
            }
            return
        }

        val encoded = URLEncoder.encode(query, "UTF-8")
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.tiktok.com/search?q=$encoded")).apply {
                if (tiktokPkg != null) setPackage(tiktokPkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            speak("Đang tìm $query trên TikTok")
        } catch (_: Exception) {
            if (tiktokPkg != null) launchPackageOrSpeak(tiktokPkg, "TikTok")
            else speak("Máy chưa cài ứng dụng TikTok.")
        }
    }

    private fun launchAppByName(rawName: String): Boolean {
        val q = normalizeVi(rawName)
        val knownMap = listOf(
            listOf("vietmap") to Pair("vn.vietmap.live", "Vietmap Live"),
            listOf("google map", "ban do", "gg map") to Pair("com.google.android.apps.maps", "Google Maps"),
            listOf("waze") to Pair("com.waze", "Waze"),
            listOf("wyn", "win") to Pair("com.wynauto.wyn", "WYN"),
            listOf("lily", "bien bao") to Pair("com.sensornotes.xiaozhi", "Lily 3D"),
            listOf("viidure", "cam xe") to Pair("com.vidure.app", "Viidure"),
            listOf("zalo") to Pair("com.zing.zalo", "Zalo"),
            listOf("youtube", "du tup") to Pair("com.google.android.youtube", "YouTube"),
            listOf("tiktok", "tik tok") to Pair("com.ss.android.ugc.trill", "TikTok")
        )
        for ((keys, target) in knownMap) {
            if (keys.any { q.contains(it) }) {
                if (target.first == "com.ss.android.ugc.trill" && packageManager.getLaunchIntentForPackage(target.first) == null) {
                    launchPackageOrSpeak("com.zhiliaoapp.musically", "TikTok")
                } else {
                    launchPackageOrSpeak(target.first, target.second)
                }
                return true
            }
        }

        // Dynamic scan of all installed launchable apps
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val apps = packageManager.queryIntentActivities(mainIntent, 0)
        for (ri in apps) {
            val label = ri.loadLabel(packageManager)?.toString().orEmpty()
            val labelNorm = normalizeVi(label)
            if (labelNorm.isNotEmpty() && (labelNorm == q || labelNorm.contains(q) || q.contains(labelNorm))) {
                launchPackageOrSpeak(ri.activityInfo.packageName, label)
                return true
            }
        }
        return false
    }

    private fun launchPackageOrSpeak(pkg: String, label: String) {
        val intent = packageManager.getLaunchIntentForPackage(pkg)
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            speak("Đang mở $label")
        } else {
            speak("Máy chưa cài $label")
        }
    }

    private fun adjustVolume(direction: Int, steps: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        repeat(steps) {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
        }
    }

    private fun bringMainActivityToFront() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        }
        startActivity(intent)
    }

    private fun navigateToDestination(destination: String) {
        val encoded = Uri.encode(destination)
        val uri = Uri.parse("google.navigation:q=$encoded&mode=d")
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            setPackage("com.google.android.apps.maps")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(intent)
            speak("Đang mở Google Maps dẫn đường đến $destination")
        } catch (_: Exception) {
            val fallback = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/maps/dir/?api=1&destination=$encoded")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(fallback)
            speak("Đang dẫn đường đến $destination")
        }
    }

    private fun searchAndShowOnWaze(placeQuery: String) {
        updateStatus("Đang dò vị trí $placeQuery...")
        scope.launch {
            val result = withContext(Dispatchers.IO) { geocodeVietnamPlace(placeQuery) }
            if (result != null) {
                val (lat, lng, displayName) = result
                bringMainActivityToFront()
                VoiceBridge.onShowWazePoint?.invoke(lat, lng, displayName)
                val msg = "Đã mở Waze soi kẹt xe khu vực $displayName."
                VoiceBridge.postChat("Nhi My", msg)
                speak(msg)
            } else {
                val msg = "Không tìm thấy địa điểm $placeQuery trên bản đồ."
                VoiceBridge.postChat("Nhi My", msg)
                speak(msg)
            }
        }
    }

    private fun geocodeVietnamPlace(place: String): Triple<Double, Double, String>? {
        return try {
            val encoded = URLEncoder.encode("$place, Vietnam", "UTF-8")
            val url = URL("https://nominatim.openstreetmap.org/search?format=json&limit=1&countrycodes=vn&q=$encoded")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("User-Agent", "NhiMyCarAI/4.0")
                connectTimeout = 8000
                readTimeout = 8000
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            conn.disconnect()
            if (code !in 200..299 || body.isBlank()) return null
            val arr = JSONArray(body)
            if (arr.length() == 0) return null
            val obj = arr.getJSONObject(0)
            val lat = obj.getString("lat").toDouble()
            val lon = obj.getString("lon").toDouble()
            val shortName = obj.optString("display_name", place).split(",").take(2).joinToString(", ").trim()
            Triple(lat, lon, shortName.ifEmpty { place })
        } catch (_: Exception) {
            null
        }
    }

    // === MEKONG DELTA AUDIO-DIRECT DICTATION (MediaRecorder -> Gemini inline_data) ===
    private fun startAudioDictation() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            speak("Chưa có quyền micro để ghi âm.")
            return
        }
        stopListening()
        tts?.stop()
        isSpeaking = false

        try {
            val outFile = File(cacheDir, "nhimy_dictate.m4a")
            if (outFile.exists()) outFile.delete()
            audioFile = outFile

            val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(this)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            recorder.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioSamplingRate(16000)
                setAudioEncodingBitRate(64000)
                setOutputFile(outFile.absolutePath)
                prepare()
                start()
            }
            mediaRecorder = recorder
            isRecordingAudio = true
            updateBubbleLabel("🔴 Đang ghi (chạm dừng)", "#EF4444")
            updateStatus("Đang ghi âm giọng Miền Tây (tối đa 8 giây)...")
            Toast.makeText(this, "Đang ghi âm soạn văn bản... Nói xong bấm nút đỏ hoặc đợi 8 giây", Toast.LENGTH_SHORT).show()

            handler.removeCallbacks(autoStopAudioRunnable)
            handler.postDelayed(autoStopAudioRunnable, 8000)
        } catch (e: Exception) {
            cancelAudioRecording()
            speak("Không bật được ghi âm lúc này.")
        }
    }

    private val autoStopAudioRunnable = Runnable {
        if (isRecordingAudio) stopAudioDictationAndProcess()
    }

    private fun cancelAudioRecording() {
        handler.removeCallbacks(autoStopAudioRunnable)
        isRecordingAudio = false
        try {
            mediaRecorder?.stop()
        } catch (_: Exception) {
        }
        try {
            mediaRecorder?.release()
        } catch (_: Exception) {
        }
        mediaRecorder = null
        updateBubbleLabel("🎙️ Nhi My", "#38BDF8")
    }

    private fun stopAudioDictationAndProcess() {
        handler.removeCallbacks(autoStopAudioRunnable)
        isRecordingAudio = false
        try {
            mediaRecorder?.stop()
        } catch (_: Exception) {
        }
        try {
            mediaRecorder?.release()
        } catch (_: Exception) {
        }
        mediaRecorder = null
        updateBubbleLabel("✨ Đang soạn...", "#A855F7")
        updateStatus("Gemini đang nghe giọng Miền Tây và chuẩn hóa văn bản...")

        val file = audioFile
        if (file == null || !file.exists() || file.length() < 1000) {
            updateBubbleLabel("🎙️ Nhi My", "#38BDF8")
            speak("Đoạn ghi âm ngắn quá, bạn thử lại nhé.")
            return
        }

        val apiKey = getApiKey()
        if (apiKey.isBlank()) {
            updateBubbleLabel("🎙️ Nhi My", "#38BDF8")
            speak("Chưa có Gemini API Key.")
            return
        }

        scope.launch {
            val polished = withContext(Dispatchers.IO) {
                transcribeMekongAudioWithGemini(apiKey, file)
            }
            updateBubbleLabel("🎙️ Nhi My", "#38BDF8")
            if (polished != null && polished.isNotBlank()) {
                deliverDictatedText(polished)
            } else {
                speak("Xin lỗi, không nghe rõ đoạn ghi âm vừa rồi.")
            }
        }
    }

    private fun transcribeMekongAudioWithGemini(apiKey: String, file: File): String? {
        return try {
            val b64 = Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
            val useExpressFirst = apiKey.startsWith("AQ.")
            val prompt = "Bạn là thư ký am hiểu giọng nói người Miền Tây Nam Bộ (Việt Nam). Hãy nghe đoạn ghi âm này và chuyển thành văn bản tiếng Việt chuẩn chính tả, sửa triệt để các lỗi phát âm vùng miền (dấu hỏi/ngã, âm cuối -n/-ng, -t/-c, v/d/gi, từ khẩu ngữ địa phương) thành câu tự nhiên, rõ nghĩa, có dấu chấm phẩy và viết hoa đúng chuẩn. CHỈ trả về đúng đoạn văn bản đã soạn, không thêm lời giải thích hay dấu ngoặc kép."

            val parts = JSONArray().apply {
                put(JSONObject().put("text", prompt))
                put(
                    JSONObject().put(
                        "inline_data",
                        JSONObject()
                            .put("mime_type", "audio/mp4")
                            .put("data", b64)
                    )
                )
            }
            val payload = JSONObject().apply {
                put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
                put("generationConfig", JSONObject().put("temperature", 0.2).put("maxOutputTokens", 400))
            }
            callGeminiSmart(apiKey, payload, useExpressFirst).first
        } catch (_: Exception) {
            null
        }
    }

    private fun polishAndFillMekongText(rawText: String, formal: Boolean) {
        val apiKey = getApiKey()
        if (apiKey.isBlank()) {
            deliverDictatedText(rawText)
            return
        }
        updateBubbleLabel("✨ Đang soạn...", "#A855F7")
        updateStatus("Đang chuẩn hóa văn bản giọng Miền Tây...")

        scope.launch {
            val polished = withContext(Dispatchers.IO) {
                try {
                    val useExpressFirst = apiKey.startsWith("AQ.")
                    val tone = if (formal) "lịch sự, chuyên nghiệp để gửi đối tác hoặc công việc" else "tự nhiên, thân thiện để nhắn tin Zalo"
                    val prompt = "Người dùng là người Miền Tây Nam Bộ nói giọng địa phương nên Google Voice nhận diện có thể sai dấu hỏi/ngã, sai âm cuối -n/-ng, -t/-c, v/d hoặc thiếu dấu câu. Hãy chỉnh lại câu sau thành văn bản tiếng Việt chuẩn chính tả, $tone, giữ đúng ý người nói. CHỈ trả về đúng câu văn bản kết quả, không giải thích:\n$rawText"
                    val payload = JSONObject().apply {
                        put(
                            "contents",
                            JSONArray().put(
                                JSONObject()
                                    .put("role", "user")
                                    .put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                            )
                        )
                        put("generationConfig", JSONObject().put("temperature", 0.2).put("maxOutputTokens", 300))
                    }
                    callGeminiSmart(apiKey, payload, useExpressFirst).first
                } catch (_: Exception) {
                    null
                }
            }
            updateBubbleLabel("🎙️ Nhi My", "#38BDF8")
            deliverDictatedText(polished?.takeIf { it.isNotBlank() } ?: rawText)
        }
    }

    private fun deliverDictatedText(text: String) {
        val clean = text.trim().trim('"')
        val acc = NhiMyAccessibilityService.instance
        val filled = acc?.inputTextSmart(clean) == true
        if (!filled) {
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("NhiMyDictation", clean))
            } catch (_: Exception) {
            }
        }
        VoiceBridge.postChat("Soạn tin", clean)
        val statusMsg = if (filled) {
            "Đã điền vào ô chat: $clean. Bạn nói bấm gửi để gửi đi."
        } else {
            "Đã chép sẵn văn bản: $clean."
        }
        updateStatus(if (filled) "Đã điền vào ô nhập chữ" else "Đã chép vào bộ nhớ tạm")
        speak(statusMsg)
    }

    // === TIER 2: GEMINI SMART AI PLANNER & CONVERSATION ===
    private fun askGeminiSmartAgent(userCmd: String) {
        val apiKey = getApiKey()
        if (apiKey.isBlank()) {
            speak("Bạn chưa nhập Gemini API Key trong Cài đặt.")
            return
        }

        updateBubbleLabel("✨ AI nghĩ...", "#A855F7")
        updateStatus("Nhi My đang xử lý...")

        scope.launch {
            val screenLabels = NhiMyAccessibilityService.instance?.getVisibleLabels(15).orEmpty()
            val replyText = withContext(Dispatchers.IO) {
                queryGeminiPlanner(apiKey, userCmd, screenLabels)
            }
            updateBubbleLabel("🎙️ Nhi My", "#38BDF8")
            handleGeminiPlannerOutput(replyText)
        }
    }

    private fun queryGeminiPlanner(apiKey: String, userText: String, screenLabels: List<String>): String {
        val nowStr = SimpleDateFormat("HH:mm dd/MM/yyyy", Locale("vi", "VN")).format(Date())
        val systemText = buildString {
            append("Bạn là Nhi My, trợ lý AI thông minh điều khiển điện thoại Android trên ô tô tại Việt Nam, hiểu rất rõ giọng địa phương Miền Tây Nam Bộ. ")
            append("Thời gian: $nowStr. Đường hiện tại: ${VoiceBridge.currentRoadName} (${VoiceBridge.currentSpeedKmh} km/h). ")
            if (screenLabels.isNotEmpty()) {
                append("Các nút đang hiện trên màn hình: ${screenLabels.joinToString(", ")}. ")
            }
            append("Nếu người dùng muốn ĐIỀU KHIỂN điện thoại (mở app, xem YouTube/TikTok, lướt, bấm nút, tăng/giảm âm lượng, soạn văn bản, dẫn đường, soi kẹt xe), HÃY TRẢ VỀ DUY NHẤT 1 JSON dạng: ")
            append("{\"actions\":[{\"type\":\"...\",\"arg\":\"...\"}],\"reply\":\"câu xác nhận ngắn tiếng Việt\"}. ")
            append("Các type hợp lệ: swipe_up, swipe_down, tap_center, double_tap, back, home, volume_up, volume_down, mute, click_text, open_app, youtube_search, youtube_play, tiktok_open, tiktok_search, navigate, waze_traffic, dictate_text, scan_cam. ")
            append("Nếu người dùng chỉ HỎI ĐÁP trò chuyện, tin tức, thời tiết, kẹt xe, kiến thức, hãy trả lời tự nhiên bằng tiếng Việt ngắn gọn 1-3 câu để đọc qua loa xe, không trả về JSON.")
        }

        val contents = JSONArray()
        for ((role, text) in history.takeLast(12)) {
            contents.put(
                JSONObject()
                    .put("role", role)
                    .put("parts", JSONArray().put(JSONObject().put("text", text)))
            )
        }
        contents.put(
            JSONObject()
                .put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", userText)))
        )

        val useExpressFirst = apiKey.startsWith("AQ.")
        val payloadWithSearch = JSONObject().apply {
            put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemText))))
            put("contents", contents)
            put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
            put("generationConfig", JSONObject().put("temperature", 0.4).put("maxOutputTokens", 350))
        }

        var (raw, errInfo) = callGeminiSmart(apiKey, payloadWithSearch, useExpressFirst)
        if (raw == null) {
            val payloadNoSearch = JSONObject().apply {
                put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemText))))
                put("contents", contents)
                put("generationConfig", JSONObject().put("temperature", 0.4).put("maxOutputTokens", 350))
            }
            val res2 = callGeminiSmart(apiKey, payloadNoSearch, useExpressFirst)
            raw = res2.first
            errInfo = res2.second
        }

        if (raw == null) return "Lỗi kết nối Gemini ($errInfo). Bạn kiểm tra lại mạng hoặc đổi API Key trong Cài đặt nhé."

        history.add("user" to userText)
        history.add("model" to raw)
        if (history.size > 20) {
            history.removeAt(0)
            history.removeAt(0)
        }
        return raw
    }

    private fun handleGeminiPlannerOutput(rawOutput: String) {
        val cleaned = rawOutput.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        if (cleaned.startsWith("{") && cleaned.contains("\"actions\"")) {
            try {
                val obj = JSONObject(cleaned)
                val actions = obj.optJSONArray("actions") ?: JSONArray()
                val reply = obj.optString("reply", "Đã thực hiện.")
                if (actions.length() > 0) {
                    VoiceBridge.postChat("Nhi My", reply)
                    scope.launch {
                        for (i in 0 until actions.length()) {
                            val act = actions.getJSONObject(i)
                            executePlannedAction(act.optString("type"), act.optString("arg"))
                            if (i < actions.length() - 1) delay(750)
                        }
                        if (reply.isNotBlank()) speak(reply)
                    }
                    return
                }
            } catch (_: Exception) {
            }
        }

        VoiceBridge.postShowChatTabSafe()
        VoiceBridge.postChat("Nhi My", rawOutput)
        speak(rawOutput)
    }

    private fun executePlannedAction(type: String, arg: String) {
        val acc = NhiMyAccessibilityService.instance
        when (type) {
            "swipe_up" -> acc?.swipeUp()
            "swipe_down" -> acc?.swipeDown()
            "tap_center" -> acc?.tapCenter()
            "double_tap" -> acc?.doubleTapCenter()
            "back" -> acc?.performBack()
            "home" -> acc?.performHome()
            "volume_up" -> adjustVolume(AudioManager.ADJUST_RAISE, 2)
            "volume_down" -> adjustVolume(AudioManager.ADJUST_LOWER, 2)
            "mute" -> adjustVolume(AudioManager.ADJUST_MUTE, 1)
            "click_text" -> if (arg.isNotBlank()) acc?.clickByText(arg)
            "open_app" -> if (arg.isNotBlank()) launchAppByName(arg)
            "youtube_search" -> handleYouTubeCommand("tìm $arg trên youtube", "tìm $arg trên youtube")
            "youtube_play" -> handleYouTubeCommand("phát $arg trên youtube", "phát $arg trên youtube")
            "tiktok_open" -> handleTikTokCommand("mở tiktok", "mở tiktok")
            "tiktok_search" -> handleTikTokCommand("tìm $arg trên tiktok", "tìm $arg trên tiktok")
            "navigate" -> if (arg.isNotBlank()) navigateToDestination(arg)
            "waze_traffic" -> if (arg.isNotBlank()) searchAndShowOnWaze(arg)
            "dictate_text" -> if (arg.isNotBlank()) deliverDictatedText(arg)
            "scan_cam" -> {
                bringMainActivityToFront()
                VoiceBridge.onStartRtspScan?.invoke()
            }
        }
    }

    private fun callGeminiSmart(apiKey: String, payload: JSONObject, preferVertexExpress: Boolean): Pair<String?, String> {
        val aiStudioUrl = "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent"
        val vertexExpressUrl = "https://aiplatform.googleapis.com/v1/publishers/google/models/gemini-2.5-flash:generateContent"
        val urls = if (preferVertexExpress) listOf(vertexExpressUrl, aiStudioUrl) else listOf(aiStudioUrl, vertexExpressUrl)

        var lastErr = "no_response"
        for (urlStr in urls) {
            val (text, err) = postGeminiEndpoint(URL(urlStr), apiKey, payload)
            if (text != null) return Pair(text, "")
            lastErr = err
        }
        return Pair(null, lastErr)
    }

    private fun postGeminiEndpoint(endpoint: URL, apiKey: String, payload: JSONObject): Pair<String?, String> {
        return try {
            val conn = (endpoint.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("x-goog-api-key", apiKey)
                connectTimeout = 15000
                readTimeout = 25000
                doOutput = true
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(payload.toString()) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            conn.disconnect()
            if (code !in 200..299 || body.isBlank()) {
                val shortReason = try {
                    JSONObject(body).optJSONObject("error")?.optString("status", "HTTP $code").orEmpty()
                } catch (_: Exception) {
                    "HTTP $code"
                }
                return Pair(null, "HTTP $code $shortReason".trim())
            }

            val root = JSONObject(body)
            val candidates = root.optJSONArray("candidates") ?: return Pair(null, "empty_candidates")
            if (candidates.length() == 0) return Pair(null, "no_candidates")
            val parts = candidates.getJSONObject(0).optJSONObject("content")?.optJSONArray("parts") ?: return Pair(null, "no_parts")
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                sb.append(parts.getJSONObject(i).optString("text", ""))
            }
            val res = sb.toString().trim().takeIf { it.isNotEmpty() }
            if (res != null) Pair(res, "") else Pair(null, "empty_text")
        } catch (e: Exception) {
            Pair(null, e.javaClass.simpleName)
        }
    }

    private fun normalizeVi(input: String): String {
        val lower = input.lowercase(Locale("vi", "VN")).replace("đ", "d")
        val decomposed = Normalizer.normalize(lower, Normalizer.Form.NFD)
        return decomposed.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "").trim()
    }

    private fun VoiceBridge.postShowChatTabSafe() {
        onShowChatTab?.invoke()
    }

    override fun onDestroy() {
        isRunning = false
        stopListening()
        cancelAudioRecording()
        tts?.stop()
        tts?.shutdown()
        scope.cancel()
        floatingView?.let {
            try {
                windowManager?.removeView(it)
            } catch (_: Exception) {
            }
        }
        floatingView = null
        super.onDestroy()
    }
}
