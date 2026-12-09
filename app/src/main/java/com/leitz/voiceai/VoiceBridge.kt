package com.leitz.voiceai

object VoiceBridge {
    @Volatile var currentLat: Double = 10.7756
    @Volatile var currentLng: Double = 106.7019
    @Volatile var currentSpeedKmh: Int = 0
    @Volatile var currentLimitKmh: Int = 50
    @Volatile var currentRoadName: String = "chưa xác định"

    var onStatusChanged: ((String) -> Unit)? = null
    var onChatMessage: ((sender: String, text: String) -> Unit)? = null
    var onShowChatTab: (() -> Unit)? = null
    var onShowWazePoint: ((lat: Double, lng: Double, label: String) -> Unit)? = null
    var onStartRtspScan: (() -> Unit)? = null

    fun postStatus(status: String) {
        onStatusChanged?.invoke(status)
    }

    fun postChat(sender: String, text: String) {
        onChatMessage?.invoke(sender, text)
    }
}
