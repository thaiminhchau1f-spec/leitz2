package com.leitz.voiceai

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.LayoutInflater
import android.view.WindowManager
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
import java.util.Locale

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var tvStatus: TextView
    private lateinit var chatContainer: LinearLayout
    private lateinit var scrollChat: ScrollView
    private lateinit var btnMic: Button
    private lateinit var switchHandsFree: SwitchMaterial

    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var isListening = false

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val history = mutableListOf<Pair<String, String>>() // role ("user"/"model") to text

    private val prefs by lazy { getSharedPreferences("leitz_voice_ai_prefs", Context.MODE_PRIVATE) }

    companion object {
        private const val REQ_AUDIO = 1001
        private const val KEY_API = "gemini_api_key"
        private const val KEY_PROMPT = "system_prompt"
        private const val DEFAULT_PROMPT =
            "Bạn là trợ lý giọng nói tiếng Việt tên Lily trên ô tô của chủ nhân. " +
            "Hãy trả lời ngắn gọn, tự nhiên, thân thiện (1 đến 3 câu), không dùng ký tự markdown hay dấu sao để đọc thành tiếng thật mượt."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        chatContainer = findViewById(R.id.chatContainer)
        scrollChat = findViewById(R.id.scrollChat)
        btnMic = findViewById(R.id.btnMic)
        switchHandsFree = findViewById(R.id.switchHandsFree)

        tts = TextToSpeech(this, this)
        setupRecognizer()

        btnMic.setOnClickListener {
            if (isListening) {
                stopListening()
            } else {
                checkPermissionAndListen()
            }
        }

        findViewById<Button>(R.id.btnStopSpeech).setOnClickListener {
            tts?.stop()
            stopListening()
            tvStatus.text = "Đã dừng nói — Sẵn sàng nghe lệnh mới"
        }

        findViewById<Button>(R.id.btnClear).setOnClickListener {
            history.clear()
            chatContainer.removeAllViews()
            addMessage("AI", "Đã làm mới cuộc trò chuyện. Bạn cần mình giúp gì nào?")
        }

        findViewById<Button>(R.id.btnSettings).setOnClickListener {
            showSettingsDialog()
        }

        findViewById<Button>(R.id.btnQuickApps).setOnClickListener {
            launchAppByPackage("vn.vietmap.live", "Vietmap Live")
                || launchAppByPackage("com.google.android.apps.maps", "Google Maps")
        }

        addMessage("AI", "Xin chào! Bấm nút NÓI để hỏi bất cứ điều gì, hoặc nói 'Mở Vietmap', 'Mở Google Maps', 'Mở Waze', 'Mở WYN', 'Mở Cam xe', 'Mở Zalo'.")
        if (getApiKey().isBlank()) {
            tvStatus.text = "Mẹo: Bấm 'Cài đặt' góc trên phải để dán Gemini API Key miễn phí"
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val res = tts?.setLanguage(Locale("vi", "VN"))
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                tts?.language = Locale.getDefault()
            }
            tts?.setSpeechRate(1.05f)
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onError(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) {
                    runOnUiThread {
                        tvStatus.text = "Sẵn sàng nghe lệnh tiếp theo"
                        if (switchHandsFree.isChecked) {
                            checkPermissionAndListen()
                        }
                    }
                }
            })
        }
    }

    private fun setupRecognizer() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            tvStatus.text = "Thiết bị chưa bật Google Speech Recognition"
            return
        }
        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this)
        speechRecognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                isListening = true
                btnMic.text = "DỪNG"
                tvStatus.text = "Đang nghe tiếng Việt..."
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                isListening = false
                btnMic.text = "NÓI"
                tvStatus.text = "Đang xử lý giọng nói..."
            }
            override fun onError(error: Int) {
                isListening = false
                btnMic.text = "NÓI"
                tvStatus.text = "Không nghe rõ (mã $error) — bấm NÓI để thử lại"
            }
            override fun onResults(results: Bundle?) {
                isListening = false
                btnMic.text = "NÓI"
                val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val spoken = list?.firstOrNull()?.trim().orEmpty()
                if (spoken.isNotEmpty()) {
                    handleUserSpeech(spoken)
                } else {
                    tvStatus.text = "Chưa nghe thấy nội dung"
                }
            }
            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
    }

    private fun checkPermissionAndListen() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO)
            return
        }
        tts?.stop()
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        speechRecognizer?.startListening(intent)
    }

    private fun stopListening() {
        isListening = false
        btnMic.text = "NÓI"
        speechRecognizer?.stopListening()
    }

    private fun handleUserSpeech(text: String) {
        addMessage("Bạn", text)

        // 1. Check built-in Vietnamese voice commands for quick car app launching
        val lower = text.lowercase(Locale("vi", "VN"))
        if (lower.contains("mở vietmap") || lower.contains("mo vietmap")) {
            speakAndLaunch("Đang mở Vietmap Live", "vn.vietmap.live", "Vietmap Live"); return
        }
        if (lower.contains("mở google map") || lower.contains("mở bản đồ") || lower.contains("google maps")) {
            speakAndLaunch("Đang mở Google Maps", "com.google.android.apps.maps", "Google Maps"); return
        }
        if (lower.contains("mở waze") || lower.contains("mo waze")) {
            speakAndLaunch("Đang mở Waze", "com.waze", "Waze"); return
        }
        if (lower.contains("mở wyn") || lower.contains("mở win")) {
            speakAndLaunch("Đang mở WYN cảnh báo tốc độ", "com.wynauto.wyn", "WYN"); return
        }
        if (lower.contains("mở cam") || lower.contains("camera hành trình") || lower.contains("viidure")) {
            speakAndLaunch("Đang mở camera hành trình", "com.vidure.app", "Viidure"); return
        }
        if (lower.contains("mở zalo")) {
            speakAndLaunch("Đang mở Zalo", "com.zing.zalo", "Zalo"); return
        }

        // 2. Otherwise ask Gemini AI
        val apiKey = getApiKey()
        if (apiKey.isBlank()) {
            val msg = "Bạn chưa nhập Gemini API Key. Hãy bấm nút Cài đặt ở góc trên bên phải để dán khóa miễn phí vào nhé."
            addMessage("AI", msg)
            speak(msg)
            return
        }

        tvStatus.text = "Trợ lý AI đang suy nghĩ..."
        history.add("user" to text)
        if (history.size > 16) history.removeAt(0)

        scope.launch {
            val reply = askGemini(apiKey, getSystemPrompt(), history)
            history.add("model" to reply)
            addMessage("AI", reply)
            tvStatus.text = "Đang đọc câu trả lời..."
            speak(reply)
        }
    }

    private fun speakAndLaunch(phrase: String, pkg: String, label: String) {
        addMessage("AI", phrase)
        speak(phrase)
        if (!launchAppByPackage(pkg, label)) {
            val err = "Không tìm thấy ứng dụng $label trên máy."
            addMessage("AI", err)
            speak(err)
        }
    }

    private fun launchAppByPackage(pkg: String, label: String): Boolean {
        val intent = packageManager.getLaunchIntentForPackage(pkg) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
        Toast.makeText(this, "Đang mở $label", Toast.LENGTH_SHORT).show()
        return true
    }

    private suspend fun askGemini(
        apiKey: String,
        systemPrompt: String,
        messages: List<Pair<String, String>>
    ): String = withContext(Dispatchers.IO) {
        try {
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$apiKey")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15000
                readTimeout = 20000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }

            val contentsArr = JSONArray()
            for ((role, content) in messages) {
                val partObj = JSONObject().put("text", content)
                val msgObj = JSONObject()
                    .put("role", role)
                    .put("parts", JSONArray().put(partObj))
                contentsArr.put(msgObj)
            }

            val sysObj = JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))
            val body = JSONObject()
                .put("system_instruction", sysObj)
                .put("contents", contentsArr)

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body.toString()) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val raw = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }

            if (code !in 200..299) {
                return@withContext "Lỗi kết nối AI (mã $code). Vui lòng kiểm tra lại API Key hoặc mạng."
            }

            val json = JSONObject(raw)
            val candidates = json.optJSONArray("candidates")
            val text = candidates?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.optJSONObject(0)
                ?.optString("text")
                ?.replace("*", "")
                ?.trim()

            text?.ifBlank { "Mình chưa nhận được câu trả lời." } ?: "Mình chưa nhận được câu trả lời."
        } catch (e: Exception) {
            "Không kết nối được máy chủ AI: ${e.localizedMessage ?: "lỗi mạng"}"
        }
    }

    private fun speak(text: String) {
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "utter_${System.currentTimeMillis()}")
    }

    private fun addMessage(sender: String, message: String) {
        val tv = TextView(this).apply {
            text = "$sender: $message"
            textSize = 15f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            setPadding(28, 20, 28, 20)
            background = ContextCompat.getDrawable(
                this@MainActivity,
                if (sender == "Bạn") R.drawable.bg_bubble_user else R.drawable.bg_bubble_ai
            )
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = 16
                if (sender == "Bạn") leftMargin = 60 else rightMargin = 60
            }
            layoutParams = lp
            gravity = Gravity.START
        }
        chatContainer.addView(tv)
        scrollChat.post { scrollChat.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun showSettingsDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null)
        val etKey = view.findViewById<EditText>(R.id.etApiKey)
        val etPrompt = view.findViewById<EditText>(R.id.etSystemPrompt)
        etKey.setText(getApiKey())
        etPrompt.setText(getSystemPrompt())

        AlertDialog.Builder(this)
            .setTitle("Cài đặt Trợ lý AI")
            .setView(view)
            .setPositiveButton("Lưu") { _, _ ->
                prefs.edit()
                    .putString(KEY_API, etKey.text.toString().trim())
                    .putString(KEY_PROMPT, etPrompt.text.toString().trim().ifBlank { DEFAULT_PROMPT })
                    .apply()
                tvStatus.text = "Đã lưu cài đặt — Bấm NÓI để bắt đầu!"
                Toast.makeText(this, "Đã lưu cài đặt", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun getApiKey(): String = prefs.getString(KEY_API, "") ?: ""
    private fun getSystemPrompt(): String = prefs.getString(KEY_PROMPT, DEFAULT_PROMPT) ?: DEFAULT_PROMPT

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_AUDIO && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            checkPermissionAndListen()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        speechRecognizer?.destroy()
        tts?.shutdown()
    }
}
