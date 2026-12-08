package com.leitz.voiceai

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import androidx.media3.ui.PlayerView
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.hypot

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener, LocationListener {

    private lateinit var tvClock: TextView
    private lateinit var tvWakeStatus: TextView
    private lateinit var tvRoadInfo: TextView
    private lateinit var tvTrafficSignal: TextView
    private lateinit var tvSpeed: TextView
    private lateinit var tvLimitSign: TextView
    private lateinit var webMap: WebView
    private lateinit var panelRtspCam: FrameLayout
    private lateinit var rtspPlayerView: PlayerView
    private lateinit var camOverlay: LinearLayout
    private lateinit var tvCamStatus: TextView
    private lateinit var tvCamBadge: TextView
    private lateinit var chatContainer: LinearLayout
    private lateinit var scrollChat: ScrollView
    private lateinit var switchWakeWord: SwitchMaterial
    private lateinit var tabCamLive: Button
    private lateinit var tabChatAI: Button

    private var exoPlayer: ExoPlayer? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var locationManager: LocationManager? = null

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val history = mutableListOf<Pair<String, String>>()

    private var isListening = false
    private var isSpeaking = false
    private var awaitingDirectCommand = false

    private var currentLat = 10.7756
    private var currentLng = 106.7019
    private var currentLimit = 50
    private var currentRoadName = "chưa xác định"
    private var wazeSyncedOnce = false
    private var lastRoadFetchTime = 0L
    private var lastRoadFetchLat = 0.0
    private var lastRoadFetchLng = 0.0
    private var lastOverspeedAlert = 0L
    private var lastSignalAlert = 0L

    // Auto-scan RTSP candidates for Viidure / Novatek / Allwinner / Hisilicon dashcams
    private val defaultRtspCandidates = listOf(
        "rtsp://192.168.1.254/xxx.mov",
        "rtsp://192.168.169.1/livestream/12",
        "rtsp://192.168.1.254/live",
        "rtsp://192.168.1.254:554/xxx.mov",
        "rtsp://192.168.1.1:554/livestream/12",
        "rtsp://192.168.0.1:554/live"
    )
    private var scanQueue = mutableListOf<String>()
    private var scanIndex = 0
    private var isScanningRtsp = false

    private val prefs by lazy { getSharedPreferences("nhimy_car_ai_v3", Context.MODE_PRIVATE) }

    companion object {
        private const val REQ_PERMS = 3001
        private const val KEY_API = "gemini_api_key"
        private const val KEY_WAKE = "wake_word"
        private const val KEY_RTSP = "saved_rtsp_url"
        private const val DEFAULT_API_KEY = "AQ.Ab8RN6KxsTQ4jrEwYrvvnh_dpBjihuZ5Lmf1OqxiwO7fnZafdw"
        private const val DEFAULT_WAKE_WORDS = "nhi,my,mi,nhi my,nhi mi"
        private const val SYSTEM_PROMPT =
            "Bạn là Nhi My, trợ lý giọng nói AI thông minh, duyên dáng và am hiểu giao thông Việt Nam trên xe ô tô của chủ nhân. " +
            "Hãy đối đáp tự nhiên, thông minh, có chiều sâu nhưng súc tích (2-4 câu) để dễ nghe khi đang lái xe; " +
            "tận dụng thông tin vị trí/tốc độ/thời gian hiện tại và tìm kiếm web trực tiếp khi được hỏi về tin tức, thời tiết, đường xá, giá xăng hoặc địa điểm. " +
            "Tuyệt đối không dùng dấu sao, markdown hay danh sách gạch đầu dòng để giọng đọc thật mượt."
    }

    private val clockRunnable = object : Runnable {
        override fun run() {
            val t = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
            tvClock.text = "● $t  NHI MY AI"
            handler.postDelayed(this, 10000)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        tvClock = findViewById(R.id.tvClock)
        tvWakeStatus = findViewById(R.id.tvWakeStatus)
        tvRoadInfo = findViewById(R.id.tvRoadInfo)
        tvTrafficSignal = findViewById(R.id.tvTrafficSignal)
        tvSpeed = findViewById(R.id.tvSpeed)
        tvLimitSign = findViewById(R.id.tvLimitSign)
        webMap = findViewById(R.id.webMap)
        panelRtspCam = findViewById(R.id.panelRtspCam)
        rtspPlayerView = findViewById(R.id.rtspPlayerView)
        camOverlay = findViewById(R.id.camOverlay)
        tvCamStatus = findViewById(R.id.tvCamStatus)
        tvCamBadge = findViewById(R.id.tvCamBadge)
        chatContainer = findViewById(R.id.chatContainer)
        scrollChat = findViewById(R.id.scrollChat)
        switchWakeWord = findViewById(R.id.switchWakeWord)
        tabCamLive = findViewById(R.id.tabCamLive)
        tabChatAI = findViewById(R.id.tabChatAI)

        // Setup Waze Live Map WebView
        webMap.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        }
        webMap.webViewClient = WebViewClient()
        loadWazeMap(currentLat, currentLng, 13)

        // Setup Media3 ExoPlayer for Viidure RTSP
        initExoPlayer()

        // Setup TTS & SpeechRecognizer
        tts = TextToSpeech(this, this)
        setupRecognizer()

        // Right Panel Tabs
        tabCamLive.setOnClickListener { showRightTab(isCam = true) }
        tabChatAI.setOnClickListener { showRightTab(isCam = false) }

        findViewById<Button>(R.id.btnAutoScanCam).setOnClickListener { startRtspAutoScan() }
        findViewById<Button>(R.id.btnExpressway).setOnClickListener {
            loadWazeMap(10.4250, 106.1500, 11)
            tvRoadInfo.text = "Đang soi Cao tốc Trung Lương – Mỹ Thuận"
        }
        findViewById<Button>(R.id.btnRecenterMap).setOnClickListener {
            loadWazeMap(currentLat, currentLng, 14)
        }
        findViewById<Button>(R.id.btnSettings).setOnClickListener { showSettingsDialog() }
        findViewById<Button>(R.id.btnNormalPhone).setOnClickListener {
            launchApp("jp.co.sharp.android.launcher3", "Màn hình điện thoại")
        }
        findViewById<Button>(R.id.btnListenNow).setOnClickListener {
            awaitingDirectCommand = true
            tts?.stop()
            isSpeaking = false
            startListening(forceDirect = true)
        }
        findViewById<Button>(R.id.btnStopVoice).setOnClickListener {
            tts?.stop()
            isSpeaking = false
            awaitingDirectCommand = false
            stopListening()
            tvWakeStatus.text = "Đã tạm dừng giọng nói"
        }

        switchWakeWord.setOnCheckedChangeListener { _, checked ->
            if (checked) {
                tvWakeStatus.text = "Đang nghe gọi 'Nhi ơi / My ơi'..."
                scheduleWakeListen(300)
            } else {
                stopListening()
                tvWakeStatus.text = "Đã tắt nghe gọi tự động"
            }
        }

        // Bottom Car Dock
        findViewById<Button>(R.id.dockVietmap).setOnClickListener { launchApp("vn.vietmap.live", "Vietmap Live") }
        findViewById<Button>(R.id.dockGMap).setOnClickListener { launchApp("com.google.android.apps.maps", "Google Maps") }
        findViewById<Button>(R.id.dockWYN).setOnClickListener { launchApp("com.wynauto.wyn", "WYN") }
        findViewById<Button>(R.id.dockWaze).setOnClickListener { launchApp("com.waze", "Waze") }
        findViewById<Button>(R.id.dockCamXe).setOnClickListener { launchApp("com.vidure.app", "Viidure") }
        findViewById<Button>(R.id.dockLily).setOnClickListener { launchApp("com.sensornotes.xiaozhi", "Lily 3D") }
        findViewById<Button>(R.id.dockZalo).setOnClickListener { launchApp("com.zing.zalo", "Zalo") }

        addMessage("Nhi My", "Chào anh! Gọi 'Nhi ơi', 'My ơi' hoặc 'Nhi My ơi' để hỏi đáp, soi cao tốc, mở Vietmap/WYN/Lily 3D hoặc dò Cam Xe Viidure.")
        handler.post(clockRunnable)
        requestNeededPermissions()
    }

    private fun showRightTab(isCam: Boolean) {
        if (isCam) {
            panelRtspCam.visibility = View.VISIBLE
            scrollChat.visibility = View.GONE
            tabCamLive.setBackgroundColor(ContextCompat.getColor(this, R.color.leica_red))
            tabChatAI.setBackgroundColor(ContextCompat.getColor(this, R.color.surface_elevated))
        } else {
            panelRtspCam.visibility = View.GONE
            scrollChat.visibility = View.VISIBLE
            tabChatAI.setBackgroundColor(ContextCompat.getColor(this, R.color.leica_red))
            tabCamLive.setBackgroundColor(ContextCompat.getColor(this, R.color.surface_elevated))
        }
    }

    private fun initExoPlayer() {
        exoPlayer = ExoPlayer.Builder(this).build().apply {
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY) {
                        val activeUrl = scanQueue.getOrNull(scanIndex)
                        if (!activeUrl.isNullOrBlank()) {
                            prefs.edit().putString(KEY_RTSP, activeUrl).apply()
                        }
                        isScanningRtsp = false
                        camOverlay.visibility = View.GONE
                        tvCamBadge.visibility = View.VISIBLE
                        tvCamBadge.text = "● CAM XE LIVE"
                        Toast.makeText(this@MainActivity, "Đã kết nối Cam hành trình!", Toast.LENGTH_SHORT).show()
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (isScanningRtsp) {
                        scanIndex++
                        tryNextRtspCandidate()
                    } else {
                        camOverlay.visibility = View.VISIBLE
                        tvCamBadge.visibility = View.GONE
                        tvCamStatus.text = "Mất tín hiệu Cam Xe — Bấm để dò lại"
                    }
                }
            })
        }
        rtspPlayerView.player = exoPlayer
    }

    private fun startRtspAutoScan() {
        showRightTab(isCam = true)
        scanQueue.clear()
        val saved = prefs.getString(KEY_RTSP, "")?.trim().orEmpty()
        if (saved.isNotEmpty()) scanQueue.add(saved)
        for (u in defaultRtspCandidates) {
            if (!scanQueue.contains(u)) scanQueue.add(u)
        }
        scanIndex = 0
        isScanningRtsp = true
        camOverlay.visibility = View.VISIBLE
        tvCamBadge.visibility = View.GONE
        tryNextRtspCandidate()
    }

    private fun tryNextRtspCandidate() {
        if (scanIndex >= scanQueue.size) {
            isScanningRtsp = false
            tvCamStatus.text = "Không tìm thấy luồng RTSP.\nHãy đảm bảo đã nối Wi-Fi cam hành trình rồi thử lại (hoặc bấm nút Viidure bên dưới)."
            return
        }
        val url = scanQueue[scanIndex]
        tvCamStatus.text = "Đang tự dò Cam Xe (${scanIndex + 1}/${scanQueue.size})...\n$url"
        try {
            val mediaSource = RtspMediaSource.Factory()
                .setTimeoutMs(3500L)
                .createMediaSource(MediaItem.fromUri(url))
            exoPlayer?.stop()
            exoPlayer?.setMediaSource(mediaSource)
            exoPlayer?.prepare()
            exoPlayer?.playWhenReady = true
        } catch (_: Exception) {
            scanIndex++
            tryNextRtspCandidate()
        }
    }

    private fun loadWazeMap(lat: Double, lng: Double, zoom: Int) {
        val url = "https://embed.waze.com/iframe?zoom=$zoom&lat=${"%.5f".format(Locale.US, lat)}&lon=${"%.5f".format(Locale.US, lng)}&pin=1"
        webMap.loadUrl(url)
    }

    private fun requestNeededPermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), REQ_PERMS)
        } else {
            startGpsTracking()
            scheduleWakeListen(800)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startGpsTracking() {
        try {
            locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            locationManager?.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 1f, this)
            locationManager?.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 5000L, 10f, this)
        } catch (_: Exception) {}
    }

    override fun onLocationChanged(location: Location) {
        currentLat = location.latitude
        currentLng = location.longitude
        val kmh = if (location.hasSpeed()) (location.speed * 3.6f).toInt() else 0
        tvSpeed.text = kmh.toString()

        if (!wazeSyncedOnce) {
            wazeSyncedOnce = true
            loadWazeMap(currentLat, currentLng, 14)
        }

        if (kmh > currentLimit && System.currentTimeMillis() - lastOverspeedAlert > 8000L) {
            lastOverspeedAlert = System.currentTimeMillis()
            speak("Chú ý, bạn đang vượt tốc độ giới hạn $currentLimit ki lô mét trên giờ")
        }

        fetchAutoRoadAndSignals(currentLat, currentLng)
    }

    private fun fetchAutoRoadAndSignals(lat: Double, lng: Double) {
        val now = System.currentTimeMillis()
        val dist = hypot(lat - lastRoadFetchLat, lng - lastRoadFetchLng) * 111000.0
        if (now - lastRoadFetchTime < 14000L && dist < 100.0) return
        lastRoadFetchTime = now
        lastRoadFetchLat = lat
        lastRoadFetchLng = lng

        scope.launch(Dispatchers.IO) {
            try {
                val q = "[out:json][timeout:6];(way(around:35,${"%.5f".format(Locale.US, lat)},${"%.5f".format(Locale.US, lng)})[highway];node(around:120,${"%.5f".format(Locale.US, lat)},${"%.5f".format(Locale.US, lng)})[highway=traffic_signals];);out tags 5;"
                val url = URL("https://overpass-api.de/api/interpreter?data=" + URLEncoder.encode(q, "UTF-8"))
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 6000
                    readTimeout = 6000
                }
                if (conn.responseCode in 200..299) {
                    val raw = conn.inputStream.bufferedReader().use { it.readText() }
                    val els = JSONObject(raw).optJSONArray("elements") ?: return@launch
                    var foundRoad: JSONObject? = null
                    var hasTrafficLight = false
                    for (i in 0 until els.length()) {
                        val el = els.optJSONObject(i) ?: continue
                        val type = el.optString("type")
                        val tags = el.optJSONObject("tags") ?: continue
                        if (type == "way" && foundRoad == null) foundRoad = tags
                        if (type == "node" && tags.optString("highway") == "traffic_signals") hasTrafficLight = true
                    }

                    withContext(Dispatchers.Main) {
                        if (foundRoad != null) {
                            val name = foundRoad.optString("name").ifBlank { foundRoad.optString("ref", "Tuyến đường hiện tại") }
                            val maxStr = foundRoad.optString("maxspeed", "").replace(Regex("[^0-9]"), "")
                            val hw = foundRoad.optString("highway", "")
                            val limit = maxStr.toIntOrNull()?.takeIf { it in 20..130 } ?: when (hw) {
                                "motorway" -> 100
                                "trunk", "primary" -> 60
                                "secondary", "tertiary" -> 50
                                else -> 40
                            }
                            currentLimit = limit
                            tvLimitSign.text = limit.toString()
                            currentRoadName = name
                            tvRoadInfo.text = "$name • Tự động $limit km/h"
                        }

                        if (hasTrafficLight) {
                            tvTrafficSignal.visibility = View.VISIBLE
                            if (System.currentTimeMillis() - lastSignalAlert > 30000L && (tvSpeed.text.toString().toIntOrNull() ?: 0) >= 15) {
                                lastSignalAlert = System.currentTimeMillis()
                                speak("Phía trước có đèn tín hiệu giao thông")
                            }
                        } else {
                            tvTrafficSignal.visibility = View.GONE
                        }
                    }
                }
            } catch (_: Exception) {}
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val res = tts?.setLanguage(Locale("vi", "VN"))
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts?.language = Locale.getDefault()
            }
            tts?.setSpeechRate(1.08f)
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) { isSpeaking = true }
                override fun onError(utteranceId: String?) {
                    isSpeaking = false
                    scheduleWakeListen(500)
                }
                override fun onDone(utteranceId: String?) {
                    isSpeaking = false
                    runOnUiThread {
                        if (awaitingDirectCommand) {
                            startListening(forceDirect = true)
                        } else if (switchWakeWord.isChecked) {
                            scheduleWakeListen(400)
                        }
                    }
                }
            })
        }
    }

    private fun setupRecognizer() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        speechRecognizer?.destroy()
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
        speechRecognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                isListening = true
                tvWakeStatus.text = if (awaitingDirectCommand) "Nhi My đang nghe lệnh..." else "Đang chờ gọi 'Nhi ơi / My ơi'..."
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { isListening = false }
            override fun onError(error: Int) {
                isListening = false
                if (switchWakeWord.isChecked && !isSpeaking) scheduleWakeListen(700)
            }
            override fun onResults(results: Bundle?) {
                isListening = false
                val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                if (spoken.isNotEmpty()) processVoiceInput(spoken)
                else if (switchWakeWord.isChecked && !isSpeaking) scheduleWakeListen(500)
            }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
    }

    private fun scheduleWakeListen(delayMs: Long) {
        handler.postDelayed({
            if (!isListening && !isSpeaking && switchWakeWord.isChecked && !isFinishing) {
                startListening(forceDirect = false)
            }
        }, delayMs)
    }

    private fun startListening(forceDirect: Boolean) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        if (isListening || isSpeaking) return
        if (forceDirect) awaitingDirectCommand = true
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            }
            speechRecognizer?.startListening(intent)
        } catch (_: Exception) {
            setupRecognizer()
            scheduleWakeListen(1000)
        }
    }

    private fun stopListening() {
        isListening = false
        try { speechRecognizer?.stopListening() } catch (_: Exception) {}
    }

    private fun processVoiceInput(raw: String) {
        val lower = raw.lowercase(Locale("vi", "VN"))
        val customWakes = getWakeWord().lowercase(Locale("vi", "VN"))
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }
        val wakeList = (customWakes + listOf("nhi my", "nhi mi", "nhi ơi", "my ơi", "mi ơi", "nhi", "my", "mi")).distinct()
        val hasWake = wakeList.any { w -> Regex("(?i)(^|\\s)${Regex.escape(w)}(\\s|$|[,!?])").containsMatchIn(lower) }

        if (!awaitingDirectCommand && !hasWake) {
            scheduleWakeListen(400)
            return
        }

        val cmd = raw.replace(Regex("(?i)(ê|chào|hey|ok|bé)?\\s*(nhi\\s*my|nhi\\s*mi|nhi|my|mi)\\s*(ơi|à|nhé|nha)?[,\\s]*"), "").trim()
        if (cmd.isEmpty()) {
            awaitingDirectCommand = true
            showRightTab(isCam = false)
            addMessage("Nhi My", "Dạ, Nhi My đang nghe đây!")
            speak("Dạ, em nghe!")
            return
        }

        awaitingDirectCommand = false
        addMessage("Bạn", cmd)
        executeCommand(cmd)
    }

    private fun executeCommand(cmd: String) {
        val lower = cmd.lowercase(Locale("vi", "VN"))
        when {
            lower.contains("dò cam") || lower.contains("kết nối cam") -> {
                speak("Đang tự động dò camera hành trình")
                startRtspAutoScan()
                return
            }
            lower.contains("vietmap") -> { speakAndLaunch("Đang mở Vietmap Live", "vn.vietmap.live", "Vietmap Live"); return }
            lower.contains("google map") || lower.contains("bản đồ") -> { speakAndLaunch("Đang mở Google Maps", "com.google.android.apps.maps", "Google Maps"); return }
            lower.contains("waze") -> { speakAndLaunch("Đang mở Waze", "com.waze", "Waze"); return }
            lower.contains("wyn") || lower.contains("win") -> { speakAndLaunch("Đang mở WYN", "com.wynauto.wyn", "WYN"); return }
            lower.contains("lily") || lower.contains("biển báo") -> { speakAndLaunch("Đang mở bản đồ 3D Lily", "com.sensornotes.xiaozhi", "Lily 3D"); return }
            lower.contains("viidure") || lower.contains("cam xe") -> { speakAndLaunch("Đang mở Viidure", "com.vidure.app", "Viidure"); return }
            lower.contains("zalo") -> { speakAndLaunch("Đang mở Zalo", "com.zing.zalo", "Zalo"); return }
            lower.startsWith("dẫn đường") || lower.startsWith("chỉ đường") || lower.contains("đi đến ") || lower.contains("đi tới ") -> {
                val dest = cmd.replace(Regex("(?i)^(dẫn đường|chỉ đường|đi)\s*(đến|tới|về|ra|vào)?\s*"), "").trim()
                if (dest.isNotEmpty()) {
                    navigateToDestination(dest)
                    return
                }
            }
            lower.startsWith("soi ") || lower.contains("xem kẹt xe") || lower.contains("kiểm tra kẹt xe") || lower.contains("kẹt xe ở ") -> {
                val place = cmd.replace(Regex("(?i)(soi|xem|kiểm tra)\s*(kẹt xe|giao thông|đường)?\s*(ở|tại|đoạn|khu vực)?\s*"), "").trim()
                if (place.isNotEmpty()) {
                    searchAndShowOnWaze(place)
                    return
                }
            }
            lower.contains("tốc độ") -> {
                val msg = "Tốc độ hiện tại là ${tvSpeed.text} ki lô mét trên giờ, giới hạn $currentLimit."
                showRightTab(isCam = false)
                addMessage("Nhi My", msg)
                speak(msg)
                return
            }
        }

        showRightTab(isCam = false)
        val apiKey = getApiKey()
        if (apiKey.isBlank()) {
            val msg = "Bạn chưa nhập Gemini API Key trong Cài đặt."
            addMessage("Nhi My", msg)
            speak(msg)
            return
        }

        tvWakeStatus.text = "Nhi My đang trả lời..."
        history.add("user" to cmd)
        if (history.size > 20) history.removeAt(0)

        scope.launch {
            val reply = askGemini(apiKey, SYSTEM_PROMPT, history)
            history.add("model" to reply)
            addMessage("Nhi My", reply)
            speak(reply)
        }
    }

    private fun speakAndLaunch(phrase: String, pkg: String, label: String) {
        addMessage("Nhi My", phrase)
        speak(phrase)
        launchApp(pkg, label)
    }

    private fun launchApp(pkg: String, label: String) {
        val intent = packageManager.getLaunchIntentForPackage(pkg)
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        } else {
            Toast.makeText(this, "Chưa cài $label", Toast.LENGTH_SHORT).show()
        }
    }

    private fun navigateToDestination(dest: String) {
        val msg = "Đang bật dẫn đường Google Maps tới $dest"
        showRightTab(isCam = false)
        addMessage("Nhi My", msg)
        speak(msg)
        try {
            val uri = Uri.parse("google.navigation:q=" + URLEncoder.encode(dest, "UTF-8"))
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage("com.google.android.apps.maps")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (_: Exception) {
            launchApp("com.google.android.apps.maps", "Google Maps")
        }
    }

    private fun searchAndShowOnWaze(place: String) {
        showRightTab(isCam = false)
        addMessage("Nhi My", "Đang dò tình trạng kẹt xe tại $place...")
        speak("Đang soi kẹt xe khu vực $place")
        scope.launch(Dispatchers.IO) {
            try {
                val query = URLEncoder.encode("$place, Vietnam", "UTF-8")
                val url = URL("https://nominatim.openstreetmap.org/search?format=json&countrycodes=vn&limit=1&q=$query")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                    setRequestProperty("User-Agent", "NhiMyCarAI/3.1 (Android)")
                }
                val raw = conn.inputStream.bufferedReader().use { it.readText() }
                val arr = JSONArray(raw)
                if (arr.length() > 0) {
                    val obj = arr.getJSONObject(0)
                    val lat = obj.getDouble("lat")
                    val lon = obj.getDouble("lon")
                    val display = obj.optString("display_name", place).split(",").take(2).joinToString(",")
                    withContext(Dispatchers.Main) {
                        loadWazeMap(lat, lon, 12)
                        tvRoadInfo.text = "Waze Live: $display"
                        addMessage("Nhi My", "Đã đưa bản đồ Waze Kẹt Xe đến $display.")
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        val err = "Em chưa tìm thấy địa điểm $place trên bản đồ."
                        addMessage("Nhi My", err)
                        speak(err)
                    }
                }
            } catch (_: Exception) {
                withContext(Dispatchers.Main) {
                    addMessage("Nhi My", "Không kết nối được dịch vụ tìm địa điểm.")
                }
            }
        }
    }

    private suspend fun askGemini(apiKey: String, sysPrompt: String, msgs: List<Pair<String, String>>): String =
        withContext(Dispatchers.IO) {
            val nowStr = SimpleDateFormat("HH:mm dd/MM/yyyy", Locale.getDefault()).format(Date())
            val liveContext = " [Ngữ cảnh xe hiện tại: $nowStr, đang ở đường $currentRoadName (tọa độ ${"%.4f".format(Locale.US, currentLat)}, ${"%.4f".format(Locale.US, currentLng)}), tốc độ ${tvSpeed.text} km/h, giới hạn $currentLimit km/h.]"
            val fullSys = sysPrompt + liveContext

            fun callApi(useSearch: Boolean): Pair<Int, String> {
                val url = URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$apiKey")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 15000
                    readTimeout = 22000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                }
                val contents = JSONArray()
                for ((r, t) in msgs) {
                    contents.put(JSONObject().put("role", r).put("parts", JSONArray().put(JSONObject().put("text", t))))
                }
                val body = JSONObject()
                    .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", fullSys))))
                    .put("contents", contents)
                if (useSearch) {
                    body.put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
                }
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
                val code = conn.responseCode
                val raw = (if (code in 200..299) conn.inputStream else conn.errorStream).bufferedReader().use { it.readText() }
                return code to raw
            }

            try {
                var (code, raw) = callApi(useSearch = true)
                if (code !in 200..299) {
                    val retry = callApi(useSearch = false)
                    code = retry.first
                    raw = retry.second
                }
                if (code !in 200..299) return@withContext "Lỗi kết nối AI mã $code. Kiểm tra lại API Key trong Cài đặt."
                JSONObject(raw).optJSONArray("candidates")?.optJSONObject(0)
                    ?.optJSONObject("content")?.optJSONArray("parts")?.optJSONObject(0)
                    ?.optString("text")?.replace("*", "")?.trim().orEmpty()
                    .ifBlank { "Em chưa rõ câu hỏi." }
            } catch (_: Exception) {
                "Không có kết nối mạng để hỏi AI."
            }
        }

    private fun speak(text: String) {
        isSpeaking = true
        stopListening()
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "utt_${System.currentTimeMillis()}")
    }

    private fun addMessage(sender: String, msg: String) {
        val tv = TextView(this).apply {
            text = "$sender: $msg"
            textSize = 13f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            setPadding(18, 12, 18, 12)
            background = ContextCompat.getDrawable(
                this@MainActivity,
                if (sender == "Bạn") R.drawable.bg_bubble_user else R.drawable.bg_bubble_ai
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 8 }
            gravity = Gravity.START
        }
        chatContainer.addView(tv)
        scrollChat.post { scrollChat.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun showSettingsDialog() {
        val v = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null)
        val etKey = v.findViewById<EditText>(R.id.etApiKey)
        val etRtsp = v.findViewById<EditText>(R.id.etRtspUrl)
        val etWake = v.findViewById<EditText>(R.id.etWakeWord)
        etKey.setText(getApiKey())
        etRtsp.setText(prefs.getString(KEY_RTSP, "") ?: "")
        etWake.setText(getWakeWord())

        AlertDialog.Builder(this)
            .setTitle("Cài đặt Nhi My Car AI v3")
            .setView(v)
            .setPositiveButton("Lưu") { _, _ ->
                prefs.edit()
                    .putString(KEY_API, etKey.text.toString().trim())
                    .putString(KEY_RTSP, etRtsp.text.toString().trim())
                    .putString(KEY_WAKE, etWake.text.toString().trim().ifBlank { DEFAULT_WAKE_WORDS })
                    .apply()
                Toast.makeText(this, "Đã lưu cài đặt", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun getApiKey() = prefs.getString(KEY_API, DEFAULT_API_KEY) ?: DEFAULT_API_KEY
    private fun getWakeWord() = prefs.getString(KEY_WAKE, DEFAULT_WAKE_WORDS) ?: DEFAULT_WAKE_WORDS

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS) {
            startGpsTracking()
            scheduleWakeListen(600)
        }
    }

    override fun onResume() {
        super.onResume()
        if (switchWakeWord.isChecked) scheduleWakeListen(600)
    }

    override fun onPause() {
        super.onPause()
        stopListening()
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        scope.cancel()
        exoPlayer?.release()
        speechRecognizer?.destroy()
        tts?.shutdown()
        locationManager?.removeUpdates(this)
    }
}
