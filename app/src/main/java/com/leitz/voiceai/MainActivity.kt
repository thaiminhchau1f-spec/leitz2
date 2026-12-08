package com.leitz.voiceai

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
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
import android.view.WindowManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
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
    private lateinit var tvSpeed: TextView
    private lateinit var tvLimitSign: TextView
    private lateinit var webMap: WebView
    private lateinit var chatContainer: LinearLayout
    private lateinit var scrollChat: ScrollView
    private lateinit var switchWakeWord: SwitchMaterial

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
    private var wazeSyncedOnce = false
    private var lastRoadFetchTime = 0L
    private var lastRoadFetchLat = 0.0
    private var lastRoadFetchLng = 0.0
    private var lastOverspeedAlert = 0L

    private val prefs by lazy { getSharedPreferences("leitz_car_ai_v2", Context.MODE_PRIVATE) }

    companion object {
        private const val REQ_PERMS = 2001
        private const val KEY_API = "gemini_api_key"
        private const val KEY_WAKE = "wake_word"
        private const val KEY_PROMPT = "system_prompt"
        private const val DEFAULT_API_KEY = "AQ.Ab8RN6KxsTQ4jrEwYrvvnh_dpBjihuZ5Lmf1OqxiwO7fnZafdw"
        private const val DEFAULT_WAKE_WORDS = "nhi,my,mi,nhi my,nhi mi"
        private const val DEFAULT_PROMPT =
            "Bạn là trợ lý giọng nói ô tô tiếng Việt tên Nhi My. " +
            "Trả lời cực kỳ ngắn gọn, tự nhiên, ấm áp (1-2 câu) để đọc thành tiếng khi đang lái xe, không dùng ký tự đặc biệt hay dấu sao."
    }

    private val clockRunnable = object : Runnable {
        override fun run() {
            val t = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
            tvClock.text = "● $t  NHI MY CAR AI"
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
        tvSpeed = findViewById(R.id.tvSpeed)
        tvLimitSign = findViewById(R.id.tvLimitSign)
        webMap = findViewById(R.id.webMap)
        chatContainer = findViewById(R.id.chatContainer)
        scrollChat = findViewById(R.id.scrollChat)
        switchWakeWord = findViewById(R.id.switchWakeWord)

        // Setup Waze Live Map WebView
        webMap.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        }
        webMap.webViewClient = WebViewClient()
        loadWazeMap(currentLat, currentLng, 13)

        // Setup TTS & SpeechRecognizer
        tts = TextToSpeech(this, this)
        setupRecognizer()

        // Top & Right Buttons
        findViewById<Button>(R.id.btnExpressway).setOnClickListener {
            loadWazeMap(10.4250, 106.1500, 11)
            tvRoadInfo.text = "Đang soi Cao tốc Trung Lương – Mỹ Thuận"
        }
        findViewById<Button>(R.id.btnRecenterMap).setOnClickListener {
            loadWazeMap(currentLat, currentLng, 14)
            Toast.makeText(this, "Đã về vị trí GPS hiện tại", Toast.LENGTH_SHORT).show()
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
        findViewById<Button>(R.id.dockCamXe).setOnClickListener { launchApp("com.vidure.app", "Cam Xe Viidure") }
        findViewById<Button>(R.id.dockDroidCam).setOnClickListener { launchApp("com.helge.droiddashcam", "Droid Dashcam") }
        findViewById<Button>(R.id.dockZalo).setOnClickListener { launchApp("com.zing.zalo", "Zalo") }

        addMessage("Nhi My", "Sẵn sàng lái xe! Chỉ cần gọi 'Lily ơi, mở Vietmap', 'Lily ơi, soi cao tốc', 'Lily ơi, mở cam xe' hoặc hỏi bất cứ điều gì — không cần chạm màn hình.")
        handler.post(clockRunnable)
        requestNeededPermissions()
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

        fetchAutoSpeedLimit(currentLat, currentLng)
    }

    private fun fetchAutoSpeedLimit(lat: Double, lng: Double) {
        val now = System.currentTimeMillis()
        val dist = hypot(lat - lastRoadFetchLat, lng - lastRoadFetchLng) * 111000.0
        if (now - lastRoadFetchTime < 15000L && dist < 120.0) return
        lastRoadFetchTime = now
        lastRoadFetchLat = lat
        lastRoadFetchLng = lng

        scope.launch(Dispatchers.IO) {
            try {
                val q = "[out:json][timeout:6];way(around:35,${"%.5f".format(Locale.US, lat)},${"%.5f".format(Locale.US, lng)})[highway];out tags 1;"
                val url = URL("https://overpass-api.de/api/interpreter?data=" + URLEncoder.encode(q, "UTF-8"))
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 6000
                    readTimeout = 6000
                }
                if (conn.responseCode in 200..299) {
                    val raw = conn.inputStream.bufferedReader().use { it.readText() }
                    val els = JSONObject(raw).optJSONArray("elements")
                    val tags = els?.optJSONObject(0)?.optJSONObject("tags")
                    if (tags != null) {
                        val name = tags.optString("name").ifBlank { tags.optString("ref", "Tuyến đường hiện tại") }
                        val maxStr = tags.optString("maxspeed", "").replace(Regex("[^0-9]"), "")
                        val hw = tags.optString("highway", "")
                        val limit = maxStr.toIntOrNull()?.takeIf { it in 20..130 } ?: when (hw) {
                            "motorway" -> 100
                            "trunk", "primary" -> 60
                            "secondary", "tertiary" -> 50
                            else -> 40
                        }
                        currentLimit = limit
                        withContext(Dispatchers.Main) {
                            tvLimitSign.text = limit.toString()
                            tvRoadInfo.text = "$name • Giới hạn tự động $limit km/h"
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
                if (switchWakeWord.isChecked && !isSpeaking) {
                    scheduleWakeListen(700)
                }
            }
            override fun onResults(results: Bundle?) {
                isListening = false
                val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
                if (spoken.isNotEmpty()) {
                    processVoiceInput(spoken)
                } else if (switchWakeWord.isChecked && !isSpeaking) {
                    scheduleWakeListen(500)
                }
            }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
    }

    private fun scheduleWakeListen(delayMs: Long) {
        handler.removeCallbacksAndMessages("wake")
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
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val wakeList = (customWakes + listOf("nhi my", "nhi mi", "nhi ơi", "my ơi", "mi ơi", "nhi", "my", "mi")).distinct()
        val hasWake = wakeList.any { w -> Regex("(?i)(^|\\s)${Regex.escape(w)}(\\s|$|[,!?])").containsMatchIn(lower) }

        if (!awaitingDirectCommand && !hasWake) {
            scheduleWakeListen(400)
            return
        }

        var cmd = raw.replace(Regex("(?i)(ê|chào|hey|ok|bé)?\\s*(nhi\\s*my|nhi\\s*mi|nhi|my|mi)\\s*(ơi|à|nhé|nha)?[,\\s]*"), "").trim()
        if (cmd.isEmpty()) {
            awaitingDirectCommand = true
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
            lower.contains("vietmap") -> { speakAndLaunch("Đang mở Vietmap Live", "vn.vietmap.live", "Vietmap Live"); return }
            lower.contains("google map") || lower.contains("bản đồ") -> { speakAndLaunch("Đang mở Google Maps", "com.google.android.apps.maps", "Google Maps"); return }
            lower.contains("waze") -> { speakAndLaunch("Đang mở Waze", "com.waze", "Waze"); return }
            lower.contains("wyn") || lower.contains("win") -> { speakAndLaunch("Đang mở WYN", "com.wynauto.wyn", "WYN"); return }
            lower.contains("cam phụ") || lower.contains("droid") -> { speakAndLaunch("Đang mở camera phụ", "com.helge.droiddashcam", "Droid Dashcam"); return }
            lower.contains("cam") || lower.contains("viidure") -> { speakAndLaunch("Đang mở camera hành trình", "com.vidure.app", "Viidure"); return }
            lower.contains("zalo") -> { speakAndLaunch("Đang mở Zalo", "com.zing.zalo", "Zalo"); return }
            lower.contains("cao tốc") || lower.contains("trung lương") || lower.contains("cà mau") -> {
                loadWazeMap(10.4250, 106.1500, 11)
                tvRoadInfo.text = "Đang soi Cao tốc Trung Lương – Mỹ Thuận"
                addMessage("Nhi My", "Đã mở bản đồ kẹt xe Cao tốc Trung Lương – Mỹ Thuận.")
                speak("Đã mở bản đồ kẹt xe cao tốc Trung Lương Mỹ Thuận.")
                return
            }
            lower.contains("tốc độ") -> {
                val msg = "Tốc độ hiện tại là ${tvSpeed.text} ki lô mét trên giờ, giới hạn $currentLimit."
                addMessage("Nhi My", msg)
                speak(msg)
                return
            }
        }

        val apiKey = getApiKey()
        if (apiKey.isBlank()) {
            val msg = "Bạn chưa nhập Gemini API Key trong mục Cài đặt."
            addMessage("Nhi My", msg)
            speak(msg)
            return
        }

        tvWakeStatus.text = "Nhi My đang trả lời..."
        history.add("user" to cmd)
        if (history.size > 12) history.removeAt(0)

        scope.launch {
            val reply = askGemini(apiKey, getSystemPrompt(), history)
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

    private suspend fun askGemini(apiKey: String, sysPrompt: String, msgs: List<Pair<String, String>>): String =
        withContext(Dispatchers.IO) {
            try {
                val url = URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$apiKey")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 15000
                    readTimeout = 20000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                }
                val contents = JSONArray()
                for ((r, t) in msgs) {
                    contents.put(JSONObject().put("role", r).put("parts", JSONArray().put(JSONObject().put("text", t))))
                }
                val body = JSONObject()
                    .put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", sysPrompt))))
                    .put("contents", contents)
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }
                val code = conn.responseCode
                val raw = (if (code in 200..299) conn.inputStream else conn.errorStream).bufferedReader().use { it.readText() }
                if (code !in 200..299) return@withContext "Lỗi kết nối AI mã $code."
                JSONObject(raw).optJSONArray("candidates")?.optJSONObject(0)
                    ?.optJSONObject("content")?.optJSONArray("parts")?.optJSONObject(0)
                    ?.optString("text")?.replace("*", "")?.trim().orEmpty()
                    .ifBlank { "Mình chưa rõ câu hỏi." }
            } catch (e: Exception) {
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
            setPadding(20, 14, 20, 14)
            background = ContextCompat.getDrawable(
                this@MainActivity,
                if (sender == "Bạn") R.drawable.bg_bubble_user else R.drawable.bg_bubble_ai
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 10 }
            gravity = Gravity.START
        }
        chatContainer.addView(tv)
        scrollChat.post { scrollChat.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun showSettingsDialog() {
        val v = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null)
        val etKey = v.findViewById<EditText>(R.id.etApiKey)
        val etWake = v.findViewById<EditText>(R.id.etWakeWord)
        val etPrompt = v.findViewById<EditText>(R.id.etSystemPrompt)
        etKey.setText(getApiKey())
        etWake.setText(getWakeWord())
        etPrompt.setText(getSystemPrompt())

        AlertDialog.Builder(this)
            .setTitle("Cài đặt Leitz Car AI")
            .setView(v)
            .setPositiveButton("Lưu") { _, _ ->
                prefs.edit()
                    .putString(KEY_API, etKey.text.toString().trim())
                    .putString(KEY_WAKE, etWake.text.toString().trim().ifBlank { DEFAULT_WAKE_WORDS })
                    .putString(KEY_PROMPT, etPrompt.text.toString().trim().ifBlank { DEFAULT_PROMPT })
                    .apply()
                Toast.makeText(this, "Đã lưu cài đặt", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun getApiKey() = prefs.getString(KEY_API, DEFAULT_API_KEY) ?: DEFAULT_API_KEY
    private fun getWakeWord() = prefs.getString(KEY_WAKE, DEFAULT_WAKE_WORDS) ?: DEFAULT_WAKE_WORDS
    private fun getSystemPrompt() = prefs.getString(KEY_PROMPT, DEFAULT_PROMPT) ?: DEFAULT_PROMPT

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
        speechRecognizer?.destroy()
        tts?.shutdown()
        locationManager?.removeUpdates(this)
    }
}
