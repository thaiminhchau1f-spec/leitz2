package com.leitz.voiceai

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import androidx.media3.ui.PlayerView
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.hypot

class MainActivity : AppCompatActivity(), LocationListener {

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
    private var locationManager: LocationManager? = null

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private var currentLat = 10.7756
    private var currentLng = 106.7019
    private var currentLimit = 50
    private var currentRoadName = "chưa xác định"
    private var wazeSyncedOnce = false
    private var lastRoadFetchTime = 0L
    private var lastRoadFetchLat = 0.0
    private var lastRoadFetchLng = 0.0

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
        private const val REQ_PERMS = 101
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

        if (!prefs.contains("api_key")) {
            prefs.edit().putString("api_key", VoiceControlService.DEFAULT_API_KEY).apply()
        }

        switchWakeWord.isChecked = prefs.getBoolean("wake_enabled", true)
        switchWakeWord.setOnCheckedChangeListener { _, isChecked ->
            sendServiceAction(VoiceControlService.ACTION_TOGGLE_WAKE) {
                putExtra(VoiceControlService.EXTRA_WAKE_ENABLED, isChecked)
            }
        }

        setupWebView()
        setupPlayer()
        setupButtons()
        bindVoiceBridge()
        startClock()

        val accState = if (NhiMyAccessibilityService.isConnected()) "Trợ năng: BẬT" else "Trợ năng: CHƯA BẬT"
        addMessage(
            "Nhi My v4.0",
            "Sẵn sàng ($accState)! Gọi 'Nhi ơi' / 'My ơi' ngay cả khi đang mở TikTok, YouTube, Zalo:\n• Lướt TikTok: 'lướt tiếp', 'clip trước', 'thả tim', 'tạm dừng'\n• YouTube: 'phát nhạc bolero trên YouTube', 'xem clip...'\n• Soạn giọng Miền Tây: 'soạn tin ...' hoặc nhấn giữ nút nổi 🎙️ Nhi My."
        )

        ensurePermissionsAndStart()
        handleAssistIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAssistIntent(intent)
    }

    private fun handleAssistIntent(intent: Intent?) {
        val act = intent?.action ?: return
        if (act == Intent.ACTION_ASSIST || act == Intent.ACTION_VOICE_COMMAND) {
            sendServiceAction(VoiceControlService.ACTION_LISTEN_NOW)
        }
    }

    private fun bindVoiceBridge() {
        VoiceBridge.onStatusChanged = { status ->
            runOnUiThread { tvWakeStatus.text = status }
        }
        VoiceBridge.onChatMessage = { sender, text ->
            runOnUiThread { addMessage(sender, text) }
        }
        VoiceBridge.onShowChatTab = {
            runOnUiThread { showRightTab(isCam = false) }
        }
        VoiceBridge.onShowWazePoint = { lat, lng, label ->
            runOnUiThread {
                loadWazeAt(lat, lng, 14)
                tvRoadInfo.text = "Waze Live • $label"
            }
        }
        VoiceBridge.onStartRtspScan = {
            runOnUiThread { startRtspAutoScan() }
        }
    }

    private fun sendServiceAction(action: String, extras: (Intent.() -> Unit)? = null) {
        val intent = Intent(this, VoiceControlService::class.java).apply {
            this.action = action
            extras?.invoke(this)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(this, intent)
            } else {
                startService(intent)
            }
        } catch (_: Exception) {
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        webMap.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
        }
        webMap.webViewClient = WebViewClient()
        loadWazeAt(currentLat, currentLng, 13)
    }

    private fun loadWazeAt(lat: Double, lng: Double, zoom: Int = 14) {
        val url = "https://embed.waze.com/iframe?zoom=$zoom&lat=$lat&lon=$lng&pin=1"
        webMap.loadUrl(url)
    }

    private fun setupPlayer() {
        exoPlayer = ExoPlayer.Builder(this).build().also { player ->
            rtspPlayerView.player = player
            player.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_READY) {
                        isScanningRtsp = false
                        camOverlay.visibility = View.GONE
                        tvCamBadge.text = "● CAM XE LIVE"
                        tvCamBadge.setTextColor(0xFF4ADE80.toInt())
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    if (isScanningRtsp) {
                        tryNextRtspCandidate()
                    } else {
                        camOverlay.visibility = View.VISIBLE
                        tvCamStatus.text = "Mất tín hiệu Cam Xe. Kiểm tra Wi-Fi Viidure rồi bấm Tự dò lại."
                        tvCamBadge.text = "● CAM OFFLINE"
                        tvCamBadge.setTextColor(0xFFF87171.toInt())
                    }
                }
            })
        }
    }

    private fun startRtspAutoScan() {
        showRightTab(isCam = true)
        scanQueue.clear()
        val savedRtsp = prefs.getString("rtsp_url", "")?.trim().orEmpty()
        if (savedRtsp.isNotEmpty()) scanQueue.add(savedRtsp)
        defaultRtspCandidates.forEach { if (!scanQueue.contains(it)) scanQueue.add(it) }
        scanIndex = 0
        isScanningRtsp = true
        camOverlay.visibility = View.VISIBLE
        tryNextRtspCandidate()
    }

    private fun tryNextRtspCandidate() {
        if (scanIndex >= scanQueue.size) {
            isScanningRtsp = false
            camOverlay.visibility = View.VISIBLE
            tvCamStatus.text = "Chưa thấy luồng RTSP. Hãy kết nối Wi-Fi cam Viidure (hoặc nhập link RTSP trong Cài đặt)."
            tvCamBadge.text = "● CHƯA CÓ CAM"
            tvCamBadge.setTextColor(0xFFFBBF24.toInt())
            return
        }
        val url = scanQueue[scanIndex]
        scanIndex++
        tvCamStatus.text = "Đang dò Cam Xe ($scanIndex/${scanQueue.size}):\n$url"
        tvCamBadge.text = "● ĐANG DÒ CAM..."
        tvCamBadge.setTextColor(0xFFFBBF24.toInt())
        try {
            exoPlayer?.stop()
            exoPlayer?.setMediaItem(MediaItem.fromUri(url))
            exoPlayer?.prepare()
            exoPlayer?.playWhenReady = true
            prefs.edit().putString("last_tried_rtsp", url).apply()
        } catch (_: Exception) {
            tryNextRtspCandidate()
        }
    }

    private fun showRightTab(isCam: Boolean) {
        if (isCam) {
            panelRtspCam.visibility = View.VISIBLE
            scrollChat.visibility = View.GONE
            tabCamLive.setBackgroundColor(0xFF0EA5E9.toInt())
            tabCamLive.setTextColor(0xFF000000.toInt())
            tabChatAI.setBackgroundColor(0xFF1E293B.toInt())
            tabChatAI.setTextColor(0xFFCBD5E1.toInt())
        } else {
            panelRtspCam.visibility = View.GONE
            scrollChat.visibility = View.VISIBLE
            tabChatAI.setBackgroundColor(0xFF0EA5E9.toInt())
            tabChatAI.setTextColor(0xFF000000.toInt())
            tabCamLive.setBackgroundColor(0xFF1E293B.toInt())
            tabCamLive.setTextColor(0xFFCBD5E1.toInt())
        }
    }

    private fun setupButtons() {
        tabCamLive.setOnClickListener { showRightTab(isCam = true) }
        tabChatAI.setOnClickListener { showRightTab(isCam = false) }
        findViewById<Button>(R.id.btnAutoScanCam).setOnClickListener { startRtspAutoScan() }

        findViewById<Button>(R.id.btnExpressway).setOnClickListener {
            loadWazeAt(10.6380, 106.4850, 11)
            tvRoadInfo.text = "Waze Live • Cao tốc TP.HCM – Trung Lương – Mỹ Thuận"
        }

        findViewById<Button>(R.id.btnRecenterMap).setOnClickListener {
            loadWazeAt(currentLat, currentLng, 15)
            tvRoadInfo.text = "Waze Live • Vị trí hiện tại ($currentRoadName)"
        }

        findViewById<Button>(R.id.btnSettings).setOnClickListener { showSettingsDialog() }

        findViewById<Button>(R.id.btnNormalPhone).setOnClickListener {
            val sharpIntent = packageManager.getLaunchIntentForPackage("jp.co.sharp.android.launcher3")
            if (sharpIntent != null) {
                startActivity(sharpIntent)
            } else {
                val home = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                startActivity(Intent.createChooser(home, "Chọn màn hình điện thoại"))
            }
        }

        findViewById<Button>(R.id.btnListenNow).setOnClickListener {
            sendServiceAction(VoiceControlService.ACTION_LISTEN_NOW)
        }

        findViewById<Button>(R.id.btnDictateAudio).setOnClickListener {
            sendServiceAction(VoiceControlService.ACTION_DICTATE_AUDIO)
        }

        findViewById<Button>(R.id.btnStopVoice).setOnClickListener {
            sendServiceAction(VoiceControlService.ACTION_STOP_SPEAKING)
        }

        findViewById<Button>(R.id.dockVietmap).setOnClickListener { launchApp("vn.vietmap.live", "Vietmap Live") }
        findViewById<Button>(R.id.dockGMap).setOnClickListener { launchApp("com.google.android.apps.maps", "Google Maps") }
        findViewById<Button>(R.id.dockWYN).setOnClickListener { launchApp("com.wynauto.wyn", "WYN") }
        findViewById<Button>(R.id.dockWaze).setOnClickListener { launchApp("com.waze", "Waze") }
        findViewById<Button>(R.id.dockCamXe).setOnClickListener { launchApp("com.vidure.app", "Viidure") }
        findViewById<Button>(R.id.dockLily).setOnClickListener { launchApp("com.sensornotes.xiaozhi", "Lily 3D") }
        findViewById<Button>(R.id.dockZalo).setOnClickListener { launchApp("com.zing.zalo", "Zalo") }
        findViewById<Button>(R.id.dockYouTube).setOnClickListener { launchApp("com.google.android.youtube", "YouTube") }
        findViewById<Button>(R.id.dockTikTok).setOnClickListener {
            if (packageManager.getLaunchIntentForPackage("com.ss.android.ugc.trill") != null) {
                launchApp("com.ss.android.ugc.trill", "TikTok")
            } else {
                launchApp("com.zhiliaoapp.musically", "TikTok")
            }
        }
    }

    private fun launchApp(pkg: String, label: String) {
        val intent = packageManager.getLaunchIntentForPackage(pkg)
        if (intent != null) {
            startActivity(intent)
        } else {
            Toast.makeText(this, "Máy chưa cài $label", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showSettingsDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null)
        val etKey = view.findViewById<EditText>(R.id.etApiKey)
        val etRtsp = view.findViewById<EditText>(R.id.etRtspUrl)
        etKey.setText(prefs.getString("api_key", VoiceControlService.DEFAULT_API_KEY))
        etRtsp.setText(prefs.getString("rtsp_url", ""))

        AlertDialog.Builder(this)
            .setTitle("Cài đặt Nhi My Car AI v4.0")
            .setView(view)
            .setPositiveButton("Lưu") { _, _ ->
                prefs.edit()
                    .putString("api_key", etKey.text.toString().trim())
                    .putString("rtsp_url", etRtsp.text.toString().trim())
                    .apply()
                Toast.makeText(this, "Đã lưu cài đặt!", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun ensurePermissionsAndStart() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), REQ_PERMS)
        } else {
            startGpsTracking()
            sendServiceAction(VoiceControlService.ACTION_START)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS) {
            startGpsTracking()
            sendServiceAction(VoiceControlService.ACTION_START)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startGpsTracking() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        locationManager = getSystemService(LOCATION_SERVICE) as LocationManager
        try {
            locationManager?.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1500L, 2f, this)
            locationManager?.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 5000L, 10f, this)
            val last = locationManager?.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: locationManager?.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            if (last != null) onLocationChanged(last)
        } catch (_: Exception) {
        }
    }

    override fun onLocationChanged(location: Location) {
        currentLat = location.latitude
        currentLng = location.longitude
        val kmh = (location.speed * 3.6f).toInt().coerceAtLeast(0)
        tvSpeed.text = kmh.toString()

        VoiceBridge.currentLat = currentLat
        VoiceBridge.currentLng = currentLng
        VoiceBridge.currentSpeedKmh = kmh

        if (!wazeSyncedOnce) {
            wazeSyncedOnce = true
            loadWazeAt(currentLat, currentLng, 15)
        }

        if (kmh > currentLimit + 4) {
            tvSpeed.setTextColor(0xFFEF4444.toInt())
        } else {
            tvSpeed.setTextColor(0xFFFFFFFF.toInt())
        }

        val now = System.currentTimeMillis()
        val movedDist = hypot(currentLat - lastRoadFetchLat, currentLng - lastRoadFetchLng) * 111000.0
        if (now - lastRoadFetchTime > 12000 || movedDist > 90) {
            lastRoadFetchTime = now
            lastRoadFetchLat = currentLat
            lastRoadFetchLng = currentLng
            fetchRoadAndSignals(currentLat, currentLng)
        }
    }

    private fun fetchRoadAndSignals(lat: Double, lng: Double) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val q = "[out:json][timeout:6];(way(around:45,$lat,$lng)[\"highway\"];node(around:120,$lat,$lng)[\"highway\"=\"traffic_signals\"];);out tags;"
                    val url = URL("https://overpass-api.de/api/interpreter?data=" + URLEncoder.encode(q, "UTF-8"))
                    val conn = (url.openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 6000
                        readTimeout = 6000
                    }
                    val code = conn.responseCode
                    val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
                    conn.disconnect()
                    if (code !in 200..299 || body.isBlank()) return@withContext null

                    val elements = JSONObject(body).optJSONArray("elements") ?: return@withContext null
                    var roadName = ""
                    var limit = 50
                    var hasTrafficSignal = false

                    for (i in 0 until elements.length()) {
                        val el = elements.getJSONObject(i)
                        val tags = el.optJSONObject("tags") ?: continue
                        if (tags.optString("highway") == "traffic_signals") {
                            hasTrafficSignal = true
                        }
                        if (el.optString("type") == "way") {
                            val name = tags.optString("name", "")
                            if (name.isNotEmpty() && roadName.isEmpty()) roadName = name
                            val maxStr = tags.optString("maxspeed", "")
                            val parsed = maxStr.filter { it.isDigit() }.toIntOrNull()
                            if (parsed != null && parsed in 20..120) {
                                limit = parsed
                            } else {
                                when (tags.optString("highway")) {
                                    "motorway" -> limit = 100
                                    "trunk" -> limit = 80
                                    "primary" -> limit = 60
                                    "residential" -> limit = 40
                                }
                            }
                        }
                    }
                    Triple(roadName.ifEmpty { "Đường hiện tại" }, limit, hasTrafficSignal)
                } catch (_: Exception) {
                    null
                }
            }

            if (result != null) {
                val (road, limit, hasSignal) = result
                currentRoadName = road
                currentLimit = limit
                VoiceBridge.currentRoadName = road
                VoiceBridge.currentLimitKmh = limit
                tvLimitSign.text = limit.toString()
                tvRoadInfo.text = "Waze Live • $road • Giới hạn $limit km/h"
                tvTrafficSignal.visibility = if (hasSignal) View.VISIBLE else View.GONE
            }
        }
    }

    private fun startClock() {
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        val r = object : Runnable {
            override fun run() {
                tvClock.text = fmt.format(Date())
                handler.postDelayed(this, 10000)
            }
        }
        handler.post(r)
    }

    private fun addMessage(sender: String, text: String) {
        val isUser = sender == "Bạn"
        val tv = TextView(this).apply {
            this.text = "$sender: $text"
            textSize = 13f
            setTextColor(0xFFF8FAFC.toInt())
            setPadding(24, 16, 24, 16)
            setBackgroundResource(if (isUser) R.drawable.bg_bubble_user else R.drawable.bg_bubble_ai)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = 10
                gravity = if (isUser) Gravity.END else Gravity.START
            }
        }
        chatContainer.addView(tv)
        scrollChat.post { scrollChat.fullScroll(View.FOCUS_DOWN) }
    }

    override fun onDestroy() {
        VoiceBridge.onStatusChanged = null
        VoiceBridge.onChatMessage = null
        VoiceBridge.onShowChatTab = null
        VoiceBridge.onShowWazePoint = null
        VoiceBridge.onStartRtspScan = null
        exoPlayer?.release()
        exoPlayer = null
        locationManager?.removeUpdates(this)
        scope.cancel()
        super.onDestroy()
    }
}
