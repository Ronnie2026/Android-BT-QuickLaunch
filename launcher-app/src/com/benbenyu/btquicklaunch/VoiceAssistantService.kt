package com.benbenyu.btquicklaunch

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * On-demand foreground voice service triggered by Bluetooth middle-key or UI button long-press.
 * Captures 16kHz PCM audio with live Siri marquee waveform, sends WAV to cloud ASR, routes
 * local device actions vs. cloud Ark + MCP tool calling, and plays natural cloud TTS (with
 * system TextToSpeech fallback). Zero background mic or ONNX models at idle.
 */
class VoiceAssistantService : Service() {
  companion object {
    const val ACTION_START = "com.benbenyu.btquicklaunch.VOICE_START"
    const val ACTION_STOP = "com.benbenyu.btquicklaunch.VOICE_STOP"
    const val ACTION_RELOAD = "com.benbenyu.btquicklaunch.VOICE_RELOAD"
    const val ACTION_PAUSE_MIC = "com.benbenyu.btquicklaunch.VOICE_PAUSE_MIC"
    const val ACTION_TRIGGER = "com.benbenyu.btquicklaunch.VOICE_TRIGGER"
    const val ACTION_FINISH_CAPTURE = "com.benbenyu.btquicklaunch.VOICE_FINISH_CAPTURE"
    const val ACTION_INTERRUPT = "com.benbenyu.btquicklaunch.VOICE_INTERRUPT"
    const val ACTION_TEXT_QUERY = "com.benbenyu.btquicklaunch.VOICE_TEXT_QUERY"
    const val EXTRA_QUERY_TEXT = "query_text"

    const val BROADCAST_STATE = "com.benbenyu.btquicklaunch.VOICE_STATE"
    const val BROADCAST_LEVEL = "com.benbenyu.btquicklaunch.VOICE_LEVEL"
    const val EXTRA_AUDIO_LEVEL = "audio_level"
    const val EXTRA_STATUS = "status"
    const val EXTRA_USER_TEXT = "user_text"
    const val EXTRA_TOOL_TEXT = "tool_text"
    const val EXTRA_REPLY_TEXT = "reply_text"
    const val EXTRA_VISIBLE = "visible"

    private const val CHANNEL_ID = "bt_voice_assistant"
    private const val NOTIFICATION_ID = 1901
    private const val SAMPLE_RATE = 16_000

    @Volatile private var activeCapturing = false
    @Volatile private var activeProcessing = false
    @Volatile private var activeSpeaking = false
    @Volatile private var lastDismissedAtMs = 0L

    @JvmStatic
    fun wasDismissedRecently(windowMs: Long): Boolean {
      return SystemClock.uptimeMillis() - lastDismissedAtMs < windowMs
    }

    @JvmStatic
    fun isCapturing(): Boolean = activeCapturing

    @JvmStatic
    fun isSpeakingOrProcessing(): Boolean = activeProcessing || activeSpeaking

    @JvmStatic
    fun isSessionActive(): Boolean = activeCapturing || activeProcessing || activeSpeaking

    @JvmStatic
    fun syncServiceState(c: Context) {
      val p = c.getSharedPreferences("home", 0)
      val intent = Intent(c, VoiceAssistantService::class.java)
      if (VoiceAssistantConfig.isEnabled(p)) {
        intent.action = ACTION_START
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(intent) else c.startService(intent)
      } else {
        intent.action = ACTION_STOP
        c.stopService(intent)
      }
    }

    @JvmStatic
    fun triggerListening(c: Context) {
      val intent = Intent(c, VoiceAssistantService::class.java).apply { action = ACTION_TRIGGER }
      if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(intent) else c.startService(intent)
    }

    @JvmStatic
    fun finishListening(c: Context) {
      if (!activeCapturing) return
      val intent = Intent(c, VoiceAssistantService::class.java).apply { action = ACTION_FINISH_CAPTURE }
      if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(intent) else c.startService(intent)
    }

    @JvmStatic
    fun interruptOrFinish(c: Context): Boolean {
      if (activeCapturing) {
        finishListening(c)
        return true
      }
      if (activeProcessing || activeSpeaking) {
        val intent = Intent(c, VoiceAssistantService::class.java).apply { action = ACTION_INTERRUPT }
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(intent) else c.startService(intent)
        return true
      }
      return false
    }

    @JvmStatic
    fun interruptPlayback(c: Context) {
      if (!activeProcessing && !activeSpeaking) return
      val intent = Intent(c, VoiceAssistantService::class.java).apply { action = ACTION_INTERRUPT }
      if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(intent) else c.startService(intent)
    }

    @JvmStatic
    fun pauseMic(c: Context) {
      val p = c.getSharedPreferences("home", 0)
      if (!isSessionActive() && !VoiceAssistantConfig.isEnabled(p)) return
      val intent = Intent(c, VoiceAssistantService::class.java).apply { action = ACTION_PAUSE_MIC }
      if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(intent) else c.startService(intent)
    }

    @JvmStatic
    fun runTextQuery(c: Context, text: String) {
      val intent = Intent(c, VoiceAssistantService::class.java).apply {
        action = ACTION_TEXT_QUERY
        putExtra(EXTRA_QUERY_TEXT, text)
      }
      if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(intent) else c.startService(intent)
    }
  }

  private val main = Handler(Looper.getMainLooper())
  private val workerPool = Executors.newSingleThreadExecutor()
  private val ttsPool = Executors.newSingleThreadExecutor()
  private val sessionSeq = AtomicLong(0L)
  private data class SpeechEnd(val id: Long, val time: Long)
  @Volatile private var speechEnd: SpeechEnd? = null

  // One monotonic time base across capture, worker, HTTP and playback callbacks.
  private fun mark(id: Long, stage: String) {
    val end = speechEnd ?: return
    if (id != end.id || id != sessionSeq.get()) return
    val elapsed = SystemClock.elapsedRealtime() - end.time
    val event = "VOICE_LATENCY id=$id stage=$stage elapsedMs=$elapsed"
    android.util.Log.i("BTVoiceTime", event)
    AppLog.write(event, null)
  }

  private lateinit var prefs: SharedPreferences
  private var overlay: VoiceOverlayPanel? = null
  private var systemTts: TextToSpeech? = null
  @Volatile private var systemTtsReady = false
  @Volatile private var systemTtsSessionId = -1L
  private var mediaPlayer: MediaPlayer? = null
  @Volatile private var streamTrack: AudioTrack? = null

  @Volatile private var capturing = false
  @Volatile private var abortCapture = false
  @Volatile private var pendingAutoFollowUp = false
  @Volatile private var appSwitchedInTurn = false
  private var captureThread: Thread? = null
  private var screenWakeLock: PowerManager.WakeLock? = null
  private var cpuWakeLock: PowerManager.WakeLock? = null
  private var focusRequest: AudioFocusRequest? = null
  private var hasAudioFocus = false

  private var lastStatus = ""
  private var lastUser = ""
  private var lastTool = ""
  private var lastReply = ""
  private var lastLevelBroadcastAt = 0L
  private val autoHideTask = Runnable { hideUi() }
  private val memorySyncTask = object : Runnable {
    override fun run() {
      if (VoiceAssistantConfig.isEnabled(prefs)) {
        LocalMemoryCache.syncAsync(this@VoiceAssistantService, prefs, false)
      }
      main.postDelayed(this, LocalMemoryCache.SYNC_INTERVAL_MS)
    }
  }

  override fun onCreate() {
    super.onCreate()
    prefs = getSharedPreferences("home", 0)
    overlay = VoiceOverlayPanel(
      this,
      object : VoiceOverlayPanel.Actions {
        override fun onDismiss() {
          hideUi()
        }
      }
    )
    initSystemTts()
    LocalMemoryCache.syncAsync(this, prefs, false)
    ArkAgentClient.warmupToolsAsync(prefs)
    main.postDelayed(memorySyncTask, LocalMemoryCache.SYNC_INTERVAL_MS)
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    ensureForeground()
    when (intent?.action ?: ACTION_START) {
      ACTION_STOP -> {
        sessionSeq.incrementAndGet()
        activeProcessing = false
        pendingAutoFollowUp = false
        stopCaptureLoop()
        stopAllPlayback()
        abandonAudioFocus()
        releaseCpuWakeLock()
        stopSelf()
        return START_NOT_STICKY
      }
      ACTION_PAUSE_MIC -> {
        sessionSeq.incrementAndGet()
        activeProcessing = false
        pendingAutoFollowUp = false
        stopCaptureLoop()
        stopAllPlayback()
        abandonAudioFocus()
        releaseCpuWakeLock()
        overlay?.setThinking(false)
        publishState(false, "", "", "", "")
        return START_STICKY
      }
      ACTION_FINISH_CAPTURE -> {
        finishCaptureNow()
        return START_STICKY
      }
      ACTION_RELOAD -> {
        ArkAgentClient.clearToolsCache()
        LocalMemoryCache.syncAsync(this, prefs, true)
        return START_STICKY
      }
      ACTION_INTERRUPT -> {
        sessionSeq.incrementAndGet()
        activeProcessing = false
        pendingAutoFollowUp = false
        stopCaptureLoop()
        stopAllPlayback()
        abandonAudioFocus()
        releaseCpuWakeLock()
        overlay?.setThinking(false)
        publishState(false, "", "", "", "")
        return START_STICKY
      }
      ACTION_TRIGGER -> {
        startCaptureSession("按键唤醒")
        return if (VoiceAssistantConfig.isEnabled(prefs)) START_STICKY else START_NOT_STICKY
      }
      ACTION_TEXT_QUERY -> {
        val q = intent?.getStringExtra(EXTRA_QUERY_TEXT)?.trim().orEmpty()
        if (q.isNotEmpty()) {
          val sid = sessionSeq.incrementAndGet()
          pendingAutoFollowUp = false
          stopCaptureLoop()
          stopAllPlayback()
          activeProcessing = true
          acquireCpuWakeLock()
          processUserQuery(sid, q)
        }
        return if (VoiceAssistantConfig.isEnabled(prefs)) START_STICKY else START_NOT_STICKY
      }
      else -> {
        if (!VoiceAssistantConfig.isEnabled(prefs)) {
          stopSelf()
          return START_NOT_STICKY
        }
        return START_STICKY
      }
    }
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onDestroy() {
    super.onDestroy()
    sessionSeq.incrementAndGet()
    main.removeCallbacks(autoHideTask)
    main.removeCallbacks(memorySyncTask)
    stopCaptureLoop()
    stopAllPlayback()
    abandonAudioFocus()
    releaseScreenWakeLock()
    releaseCpuWakeLock()
    overlay?.hide()
    systemTts?.let {
      try {
        it.stop()
        it.shutdown()
      } catch (_: Throwable) {}
    }
    systemTts = null
    workerPool.shutdownNow()
    ttsPool.shutdownNow()
  }

  private fun ensureForeground() {
    val nm = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager
    if (Build.VERSION.SDK_INT >= 26 && nm != null) {
      val ch = NotificationChannel(CHANNEL_ID, "语音助手后台服务", NotificationManager.IMPORTANCE_LOW).apply {
        setShowBadge(false)
      }
      nm.createNotificationChannel(ch)
    }
    val pi = PendingIntent.getActivity(
      this,
      0,
      Intent(this, MainActivity::class.java),
      if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
      else PendingIntent.FLAG_UPDATE_CURRENT
    )
    val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL_ID)
    else @Suppress("DEPRECATION") Notification.Builder(this)
    val notif = builder
      .setContentTitle("BT QuickLaunch 语音助手")
      .setContentText("已就绪（长按 1/2/3 键 0.8 秒或底部按钮唤醒）")
      .setSmallIcon(android.R.drawable.ic_btn_speak_now)
      .setContentIntent(pi)
      .setOngoing(true)
      .build()
    if (Build.VERSION.SDK_INT >= 30) {
      startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
    } else {
      startForeground(NOTIFICATION_ID, notif)
    }
  }

  private fun initSystemTts() {
    try {
      systemTts = TextToSpeech(this) { status ->
        if (status == TextToSpeech.SUCCESS) {
          val res = systemTts?.setLanguage(Locale.SIMPLIFIED_CHINESE) ?: TextToSpeech.LANG_NOT_SUPPORTED
          systemTtsReady = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
          systemTts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
              if (systemTtsSessionId != sessionSeq.get()) return
              mark(systemTtsSessionId, "system_start")
              activeSpeaking = true
            }
            override fun onDone(utteranceId: String?) {
              val sid = systemTtsSessionId
              if (sid != sessionSeq.get()) return
              activeSpeaking = false
              val followUp = pendingAutoFollowUp
              pendingAutoFollowUp = false
              if (followUp && !appSwitchedInTurn) {
                main.post {
                  if (sid == sessionSeq.get() && activeProcessing) {
                    startCaptureSession("请继续说", isFollowUp = true)
                  }
                }
                return
              }
              activeProcessing = false
              abandonAudioFocus()
              releaseCpuWakeLock()
              if (!appSwitchedInTurn) scheduleAutoHide(3500)
            }
            override fun onError(utteranceId: String?) {
              if (systemTtsSessionId != sessionSeq.get()) return
              mark(systemTtsSessionId, "system_error")
              activeSpeaking = false
              activeProcessing = false
              pendingAutoFollowUp = false
              abandonAudioFocus()
              releaseCpuWakeLock()
              scheduleAutoHide(3500)
            }
          })
        }
      }
    } catch (_: Throwable) {}
  }

  private fun hasMicPermission(): Boolean =
    Build.VERSION.SDK_INT < 23 ||
      checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

  private fun startCaptureSession(reason: String, isFollowUp: Boolean = false) {
    val sid = sessionSeq.incrementAndGet()
    main.removeCallbacks(autoHideTask)
    pendingAutoFollowUp = false
    if (!isFollowUp) appSwitchedInTurn = false
    stopAllPlayback()
    stopCaptureLoop()
    if (!hasMicPermission()) {
      SiriTonePlayer.playErrorChime()
      publishState(true, "缺少麦克风权限", "", "", "请在桌面或设置中授予录音权限")
      scheduleAutoHide(3500)
      return
    }
    acquireCpuWakeLock()
    requestAudioFocus(exclusive = true)
    wakeScreen()
    SiriTonePlayer.playWakeChime()
    overlay?.setThinking(false)
    if (!isFollowUp) {
      lastUser = ""
      lastTool = ""
      lastReply = ""
    }
    publishState(true, if (isFollowUp) "请继续说…" else "请说话… ($reason)", lastUser, lastTool, lastReply)

    abortCapture = false
    capturing = true
    activeCapturing = true
    activeProcessing = true
    LocalAgentTools.prewarmLocationAsync(this)
    captureThread = Thread({ runCaptureOnce(sid, isFollowUp) }, "va-cloud-capture").apply { start() }
  }

  private fun finishCaptureNow() {
    if (!capturing) return
    abortCapture = false
    capturing = false
    activeCapturing = false
  }

  @Synchronized
  private fun stopCaptureLoop() {
    abortCapture = true
    capturing = false
    activeCapturing = false
    captureThread?.let { t ->
      t.interrupt()
      try {
        t.join(600)
      } catch (_: InterruptedException) {}
    }
    captureThread = null
  }

  private fun runCaptureOnce(sessionId: Long, isFollowUp: Boolean) {
    val minBuf = AudioRecord.getMinBufferSize(
      SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
    )
    val bufSize = max(minBuf, SAMPLE_RATE / 5 * 2)
    val chunk = ShortArray(1600) // 100ms
    var recorder: AudioRecord? = null
    var live: CloudSpeechClient.LiveAsr? = null
    var uploaded = 0

    try {
      val sources = intArrayOf(
        MediaRecorder.AudioSource.VOICE_RECOGNITION,
        MediaRecorder.AudioSource.MIC,
        MediaRecorder.AudioSource.DEFAULT
      )
      for (src in sources) {
        val candidate = AudioRecord(
          src, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize
        )
        if (candidate.state == AudioRecord.STATE_INITIALIZED) {
          recorder = candidate
          AppLog.write("AUDIO_REC_OPEN source=$src", null)
          break
        }
        try { candidate.release() } catch (_: Throwable) {}
      }
      if (recorder == null) {
        if (sessionId == sessionSeq.get()) {
          activeProcessing = false
          SiriTonePlayer.playErrorChime()
          abandonAudioFocus()
          releaseCpuWakeLock()
          main.post {
            if (sessionId != sessionSeq.get()) return@post
            publishState(true, "麦克风打开失败", "", "", "请检查录音权限或占用")
            scheduleAutoHide(3000)
          }
        }
        return
      }

      recorder.startRecording()
      val allowedAt = SystemClock.elapsedRealtime() + 120L
      val pcmOut = ByteArrayOutputStream()
      var speechStarted = false
      var firstSpeechOffset = -1
      var lastVoiceMs = 0L
      var lastSpeechOffset = 0
      var speechChunks = 0
      var silentChunks = 0
      var totalChunks = 0
      var noiseFloor = 80.0
      var maxRms = 0.0
      var peakSpeechRms = 0.0

      while (capturing && sessionId == sessionSeq.get()) {
        val read = recorder.read(chunk, 0, chunk.size)
        if (read <= 0) {
          Thread.sleep(20)
          continue
        }
        if (SystemClock.elapsedRealtime() < allowedAt) continue

        totalChunks++
        var sumSq = 0.0
        for (i in 0 until read) {
          val s = chunk[i].toInt()
          sumSq += s.toDouble() * s.toDouble()
          pcmOut.write(s and 0xff)
          pcmOut.write((s shr 8) and 0xff)
        }
        val rms = sqrt(sumSq / read)
        if (rms > maxRms) maxRms = rms
        val normDenom = max(800.0, noiseFloor * 3.0)
        val level = max(0.08, min(1.0, (rms - noiseFloor * 0.5) / normDenom)).toFloat()
        publishAudioLevel(level)

        if (!speechStarted) {
          if (totalChunks <= 3) {
            noiseFloor = max(40.0, min(4000.0, (noiseFloor + rms) * 0.5))
          } else if (rms < max(135.0, noiseFloor * 1.7)) {
            noiseFloor = max(40.0, min(4000.0, noiseFloor * 0.85 + rms * 0.15))
          }
        }
        val startThreshold = max(135.0, noiseFloor * 1.85)
        if (rms >= startThreshold) {
          if (!speechStarted) {
            speechStarted = true
            firstSpeechOffset = max(0, pcmOut.size() - read * 2 * 2) // keep ~200ms lead-in
            val endpoint = VoiceAssistantConfig.getAsrEndpoint(prefs)
            val key = VoiceAssistantConfig.getAsrApiKey(prefs)
            if (endpoint.contains("openspeech.bytedance.com", ignoreCase = true) && key.isNotBlank()) {
              live = CloudSpeechClient.LiveAsr(endpoint, key, VoiceAssistantConfig.getAsrModel(prefs))
              uploaded = firstSpeechOffset
            }
            peakSpeechRms = rms
            main.post {
              if (sessionId == sessionSeq.get()) publishState(true, "正在听你说…", "", "", "")
            }
          } else if (rms > peakSpeechRms) {
            peakSpeechRms = rms
          }
          lastSpeechOffset = pcmOut.size()
          lastVoiceMs = SystemClock.elapsedRealtime()
          speechChunks++
          silentChunks = 0
        } else if (speechStarted) {
          val endThreshold = max(135.0, max(noiseFloor * 1.55, peakSpeechRms * 0.32))
          if (rms >= endThreshold) {
            lastSpeechOffset = pcmOut.size()
            lastVoiceMs = SystemClock.elapsedRealtime()
            speechChunks++
            silentChunks = 0
          } else {
            if (rms < peakSpeechRms * 0.25) {
              noiseFloor = max(40.0, min(4000.0, noiseFloor * 0.90 + rms * 0.10))
            }
            silentChunks++
            if (speechChunks >= 3 && silentChunks >= 4) break // ~0.4s silence ends utterance
          }
        } else if (totalChunks >= (if (isFollowUp) 25 else 35)) {
          break // 2.5s follow-up or 3.5s initial waiting for speech
        }
        // Keep a nonempty tail for the final WebSocket frame. Silence beyond
        // lastSpeechOffset may still be trimmed by endpoint detection.
        while (live != null && uploaded + 6400 < lastSpeechOffset) {
          live.send(pcmOut.toByteArray().copyOfRange(uploaded, uploaded + 6400), false)
          uploaded += 6400
        }
        if (totalChunks >= 100) break // max 10s
      }

      if (abortCapture || sessionId != sessionSeq.get()) return
      capturing = false
      activeCapturing = false
      val rawPcm = pcmOut.toByteArray()
      val trimStart = if (firstSpeechOffset > 0 && firstSpeechOffset < rawPcm.size) firstSpeechOffset else 0
      val trimEnd = if (lastSpeechOffset > trimStart) min(rawPcm.size, lastSpeechOffset + 3200) else rawPcm.size
      val pcmBytes =
        if (trimStart > 0 || trimEnd < rawPcm.size) rawPcm.copyOfRange(trimStart, trimEnd) else rawPcm
      AppLog.write(
        "ASR_CAPTURE raw=${rawPcm.size} sent=${pcmBytes.size} speech=$speechStarted noiseFloor=${noiseFloor.toInt()} maxRms=${maxRms.toInt()}",
        null
      )

      if (!speechStarted || maxRms < 30.0 || pcmBytes.size < 3200) {
        activeProcessing = false
        abandonAudioFocus()
        releaseCpuWakeLock()
        if (isFollowUp) {
          main.post {
            if (sessionId == sessionSeq.get()) hideUi()
          }
          return
        }
        SiriTonePlayer.playErrorChime()
        main.post {
          if (sessionId != sessionSeq.get()) return@post
          publishState(true, "未检测到说话", "", "", "请靠近麦克风再试一次")
          scheduleAutoHide(2500)
        }
        return
      }

      if (sessionId != sessionSeq.get() || lastVoiceMs == 0L) return
      speechEnd = SpeechEnd(sessionId, lastVoiceMs)
      mark(sessionId, "capture_done")
      SiriTonePlayer.playCaptureDoneChime()
      live?.let { stream ->
        while (uploaded < trimEnd) {
          val end = min(uploaded + 6400, trimEnd)
          stream.send(rawPcm.copyOfRange(uploaded, end), end == trimEnd)
          uploaded = end
        }
      }
      submitAudioToCloudAsr(sessionId, pcmBytes, live)
      live = null
    } catch (_: InterruptedException) {
    } catch (t: Throwable) {
      AppLog.write("AUDIO_CAPTURE_ERR ${t.message}", t)
      if (sessionId == sessionSeq.get()) {
        activeProcessing = false
        SiriTonePlayer.playErrorChime()
        abandonAudioFocus()
        releaseCpuWakeLock()
      }
    } finally {
      live?.cancel()
      capturing = false
      activeCapturing = false
      recorder?.let {
        try { it.stop() } catch (_: Throwable) {}
        try { it.release() } catch (_: Throwable) {}
      }
    }
  }

  private fun submitAudioToCloudAsr(sessionId: Long, pcmBytes: ByteArray, live: CloudSpeechClient.LiveAsr?) {
    if (sessionId != sessionSeq.get()) return
    overlay?.setThinking(true)
    main.post {
      if (sessionId == sessionSeq.get()) publishState(true, "云端识别中…", "", "", "")
    }

    workerPool.execute {
      if (sessionId != sessionSeq.get()) return@execute
      try {
        val t0 = SystemClock.elapsedRealtime()
        mark(sessionId, "asr_start")
        val streamed = try { live?.finish() } catch (_: Exception) {
          mark(sessionId, "asr_fallback")
          null
        }
        if (sessionId != sessionSeq.get()) return@execute
        val text = streamed ?: CloudSpeechClient.transcribePcm(
          VoiceAssistantConfig.getAsrEndpoint(prefs),
          VoiceAssistantConfig.getAsrApiKey(prefs),
          VoiceAssistantConfig.getAsrModel(prefs),
          pcmBytes
        )
        if (sessionId != sessionSeq.get()) return@execute
        val ms = SystemClock.elapsedRealtime() - t0
        mark(sessionId, "asr_done")
        AppLog.write("CLOUD_ASR_OK ms=$ms len=${text.length}", null)
        if (text.isBlank()) {
          activeProcessing = false
          SiriTonePlayer.playErrorChime()
          abandonAudioFocus()
          releaseCpuWakeLock()
          overlay?.setThinking(false)
          main.post {
            if (sessionId != sessionSeq.get()) return@post
            publishState(true, "未听清", "", "", "请再说一次")
            scheduleAutoHide(2500)
          }
          return@execute
        }
        main.post {
          if (sessionId == sessionSeq.get()) processUserQuery(sessionId, text)
        }
      } catch (e: Exception) {
        if (sessionId != sessionSeq.get()) return@execute
        overlay?.setThinking(false)
        AppLog.write("CLOUD_ASR_ERR ${e.message}", e)
        SiriTonePlayer.playErrorChime()
        val friendly = formatFriendlyError(e)
        main.post {
          if (sessionId != sessionSeq.get()) return@post
          publishState(true, "云端识别失败", "", "", friendly)
          speakReply(sessionId, friendly, allowCloud = isNetworkConnected())
        }
      }
    }
  }

  private fun processUserQuery(sessionId: Long, text: String) {
    if (sessionId != sessionSeq.get()) return
    main.removeCallbacks(autoHideTask)
    appSwitchedInTurn = false
    lastUser = text
    lastTool = ""
    lastReply = ""
    publishState(true, "处理中…", lastUser, "", "")

    val direct = LocalAgentTools.tryLocalDirectCommand(this, text)
    if (direct.handled) {
      if (LocalAgentTools.consumeDismissed()) {
        hideUi()
        return
      }
      val switched = LocalAgentTools.consumeAppSwitched()
      appSwitchedInTurn = switched
      overlay?.setThinking(false)
      if (switched) {
        overlay?.hide()
        publishState(false, "", "", "", "")
      } else {
        lastTool = "本机直达"
        lastReply = direct.reply
        publishState(true, "已执行", lastUser, lastTool, lastReply)
      }
      speakReply(sessionId, direct.reply, allowCloud = isNetworkConnected(), autoFollowUp = false)
      return
    }

    overlay?.setThinking(true)
    workerPool.execute {
      if (sessionId != sessionSeq.get()) return@execute
      try {
        val reply = ArkAgentClient.runTurn(
          this,
          prefs,
          text,
          object : ArkAgentClient.Listener {
            override fun onTiming(stage: String) = mark(sessionId, stage)

            override fun onStatus(statusText: String) {
              if (sessionId == sessionSeq.get() && !appSwitchedInTurn) {
                publishState(true, statusText, lastUser, lastTool, lastReply)
              }
            }

            override fun onToolCall(toolDisplayName: String) {
              if (sessionId == sessionSeq.get()) {
                if (toolDisplayName.contains("navigate_amap")
                  || toolDisplayName.contains("launch_desktop_app")
                  || toolDisplayName.contains("go_home")
                  || toolDisplayName.contains("clean_background")
                  || toolDisplayName.contains("lock_screen")) {
                  appSwitchedInTurn = true
                  main.post {
                    overlay?.hide()
                    publishState(false, "", "", "", "")
                  }
                }
                lastTool = if (lastTool.isEmpty()) toolDisplayName else "$lastTool -> $toolDisplayName"
                if (!appSwitchedInTurn) {
                  publishState(true, "调用工具…", lastUser, lastTool, lastReply)
                }
              }
            }
          }
        )
        if (sessionId != sessionSeq.get()) return@execute
        if (LocalAgentTools.consumeDismissed()) {
          main.post { if (sessionId == sessionSeq.get()) hideUi() }
          return@execute
        }
        if (LocalAgentTools.consumeAppSwitched()) appSwitchedInTurn = true
        if (ArkAgentClient.consumeCarNavDispatched()) appSwitchedInTurn = true
        overlay?.setThinking(false)
        mark(sessionId, "agent_done")
        lastReply = reply
        AppLog.write("AGENT_OK len=${reply.length} switched=$appSwitchedInTurn", null)
        if (appSwitchedInTurn) {
          overlay?.hide()
          publishState(false, "", "", "", "")
        } else {
          publishState(true, "豆包回复", lastUser, lastTool, lastReply)
        }
        speakReply(sessionId, reply, allowCloud = true, autoFollowUp = !appSwitchedInTurn)
      } catch (e: Exception) {
        if (sessionId != sessionSeq.get()) return@execute
        overlay?.setThinking(false)
        AppLog.write("AGENT_ERR ${e.message}", e)
        SiriTonePlayer.playErrorChime()
        val friendly = formatFriendlyError(e)
        lastReply = friendly
        publishState(true, "执行失败", lastUser, lastTool, friendly)
        speakReply(sessionId, friendly, allowCloud = isNetworkConnected(), autoFollowUp = false)
      }
    }
  }

  private fun speakReply(
    sessionId: Long,
    text: String?,
    allowCloud: Boolean = true,
    autoFollowUp: Boolean = false
  ) {
    if (sessionId != sessionSeq.get()) return
    if (!VoiceAssistantConfig.isTtsEnabled(prefs) || text.isNullOrBlank()) {
      activeProcessing = false
      pendingAutoFollowUp = false
      abandonAudioFocus()
      releaseCpuWakeLock()
      if (!appSwitchedInTurn) scheduleAutoHide(4500)
      return
    }
    mark(sessionId, "tts_start")
    pendingAutoFollowUp = autoFollowUp
    requestAudioFocus(exclusive = false)
    val ttsEndpoint = VoiceAssistantConfig.getTtsEndpoint(prefs)
    val ttsKey = VoiceAssistantConfig.getTtsApiKey(prefs)
    if (allowCloud && ttsEndpoint.isNotEmpty() && ttsKey.isNotEmpty()) {
      publishAudioLevel(0.45f)
      if (CloudSpeechClient.supportsStreamingVolcTts(ttsEndpoint)) {
        ttsPool.execute {
          if (sessionId != sessionSeq.get()) return@execute
          val streamed = streamVolcTtsAndPlay(sessionId, ttsEndpoint, ttsKey, text)
          if (!streamed && sessionId == sessionSeq.get()) {
            speakWithSystemTts(sessionId, text)
          }
        }
        return
      }
      ttsPool.execute {
        if (sessionId != sessionSeq.get()) return@execute
        try {
          val ttsStart = SystemClock.elapsedRealtime()
          val outFile = File(cacheDir, "cloud_tts_${System.currentTimeMillis()}.mp3")
          val ok = CloudSpeechClient.synthesizeToFile(
            ttsEndpoint,
            ttsKey,
            VoiceAssistantConfig.getTtsModel(prefs),
            VoiceAssistantConfig.getTtsVoice(prefs),
            text,
            outFile
          )
          AppLog.write(
            "CLOUD_TTS_OK ok=$ok ms=${SystemClock.elapsedRealtime() - ttsStart} bytes=${if (ok) outFile.length() else 0}",
            null
          )
          if (sessionId != sessionSeq.get()) {
            try { outFile.delete() } catch (_: Throwable) {}
            return@execute
          }
          if (ok) {
            main.post { playCloudAudioFile(sessionId, outFile, text) }
            return@execute
          }
        } catch (e: Exception) {
          AppLog.write("CLOUD_TTS_ERR ${e.message}", e)
        }
        if (sessionId == sessionSeq.get()) speakWithSystemTts(sessionId, text)
      }
      return
    }
    speakWithSystemTts(sessionId, text)
  }

  private fun streamVolcTtsAndPlay(
    sessionId: Long,
    ttsEndpoint: String,
    ttsKey: String,
    text: String
  ): Boolean {
    val sampleRate = 24_000
    val ttsStart = SystemClock.elapsedRealtime()
    var track: AudioTrack? = null
    var startedAudio = false
    var totalBytes = 0L
    try {
      val minBuf = AudioTrack.getMinBufferSize(
        sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
      )
      val bufSize = max(minBuf * 2, sampleRate / 5 * 2) // ~200ms buffer for smooth playback
      val ok = CloudSpeechClient.streamVolcPcm(
        endpoint = ttsEndpoint,
        apiKey = ttsKey,
        model = VoiceAssistantConfig.getTtsModel(prefs),
        voice = VoiceAssistantConfig.getTtsVoice(prefs),
        text = text,
        sampleRate = sampleRate,
        isCancelled = { sessionId != sessionSeq.get() },
        onChunk = { pcm ->
          if (sessionId != sessionSeq.get()) return@streamVolcPcm
          if (track == null) {
            mark(sessionId, "tts_pcm")
            val attrs = AudioAttributes.Builder()
              .setUsage(AudioAttributes.USAGE_ASSISTANT)
              .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
              .build()
            val fmt = AudioFormat.Builder()
              .setSampleRate(sampleRate)
              .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
              .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
              .build()
            val created = AudioTrack.Builder()
              .setAudioAttributes(attrs)
              .setAudioFormat(fmt)
              .setBufferSizeInBytes(bufSize)
              .setTransferMode(AudioTrack.MODE_STREAM)
              .build()
            created.setPlaybackPositionUpdateListener(object : AudioTrack.OnPlaybackPositionUpdateListener {
              override fun onMarkerReached(track: AudioTrack) = mark(sessionId, "playback")
              override fun onPeriodicNotification(track: AudioTrack) {}
            }, main)
            created.notificationMarkerPosition = 1
            created.play()
            track = created
            streamTrack = created
            startedAudio = true
            activeSpeaking = true
            AppLog.write(
              "CLOUD_TTS_FIRST_CHUNK ms=${SystemClock.elapsedRealtime() - ttsStart} bytes=${pcm.size}",
              null
            )
          }
          var off = 0
          while (off < pcm.size && sessionId == sessionSeq.get()) {
            val written = track?.write(pcm, off, pcm.size - off) ?: break
            if (written <= 0) break
            off += written
            totalBytes += written
          }
        }
      )

      if (!ok || sessionId != sessionSeq.get()) {
        releaseStreamTrack(track)
        return startedAudio
      }

      val totalFrames = (totalBytes / 2L).toInt()
      val drainDeadline = SystemClock.elapsedRealtime() + max(1500L, (totalFrames * 1000L / sampleRate) + 1200L)
      while (sessionId == sessionSeq.get() && SystemClock.elapsedRealtime() < drainDeadline) {
        val pos = try { track?.playbackHeadPosition ?: totalFrames } catch (_: Throwable) { totalFrames }
        if (pos >= totalFrames - 240) break
        Thread.sleep(25)
      }
      releaseStreamTrack(track)
      AppLog.write(
        "CLOUD_TTS_STREAM_DONE ms=${SystemClock.elapsedRealtime() - ttsStart} totalBytes=$totalBytes",
        null
      )

      if (sessionId != sessionSeq.get()) return true
      activeSpeaking = false
      publishAudioLevel(0.10f)
      val followUp = pendingAutoFollowUp
      pendingAutoFollowUp = false
      if (followUp && !appSwitchedInTurn) {
        main.post {
          if (sessionId == sessionSeq.get()) startCaptureSession("请继续说", isFollowUp = true)
        }
        return true
      }
      activeProcessing = false
      abandonAudioFocus()
      releaseCpuWakeLock()
      if (!appSwitchedInTurn) scheduleAutoHide(3500)
      return true
    } catch (e: Exception) {
      releaseStreamTrack(track)
      AppLog.write("CLOUD_TTS_STREAM_ERR started=$startedAudio ${e.message}", e)
      if (startedAudio && sessionId == sessionSeq.get()) {
        activeSpeaking = false
        activeProcessing = false
        pendingAutoFollowUp = false
        publishAudioLevel(0.10f)
        abandonAudioFocus()
        releaseCpuWakeLock()
        scheduleAutoHide(3500)
        return true
      }
      return false
    }
  }

  private fun releaseStreamTrack(target: AudioTrack? = null) {
    val t = target ?: streamTrack
    if (t != null) {
      if (streamTrack === t) streamTrack = null
      try { t.pause() } catch (_: Throwable) {}
      try { t.flush() } catch (_: Throwable) {}
      try { t.stop() } catch (_: Throwable) {}
      try { t.release() } catch (_: Throwable) {}
    }
  }

  private fun playCloudAudioFile(sessionId: Long, file: File, fallbackText: String) {
    if (sessionId != sessionSeq.get()) {
      try { file.delete() } catch (_: Throwable) {}
      return
    }
    stopCloudPlayer(keepFile = file)
    var mp: MediaPlayer? = null
    try {
      mp = MediaPlayer().apply {
        setAudioAttributes(
          AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        )
        setDataSource(file.absolutePath)
        setOnCompletionListener { player ->
          try { file.delete() } catch (_: Throwable) {}
          if (mediaPlayer === player) mediaPlayer = null
          try { player.release() } catch (_: Throwable) {}
          if (sessionId != sessionSeq.get()) return@setOnCompletionListener
          activeSpeaking = false
          publishAudioLevel(0.10f)
          val followUp = pendingAutoFollowUp
          pendingAutoFollowUp = false
          if (followUp && !appSwitchedInTurn) {
            main.post {
              if (sessionId == sessionSeq.get()) startCaptureSession("请继续说", isFollowUp = true)
            }
            return@setOnCompletionListener
          }
          activeProcessing = false
          abandonAudioFocus()
          releaseCpuWakeLock()
          if (!appSwitchedInTurn) scheduleAutoHide(3500)
        }
        setOnErrorListener { player, _, _ ->
          try { file.delete() } catch (_: Throwable) {}
          if (mediaPlayer === player) mediaPlayer = null
          try { player.release() } catch (_: Throwable) {}
          if (sessionId != sessionSeq.get()) return@setOnErrorListener true
          activeSpeaking = false
          activeProcessing = false
          pendingAutoFollowUp = false
          publishAudioLevel(0.10f)
          abandonAudioFocus()
          releaseCpuWakeLock()
          scheduleAutoHide(3500)
          true
        }
        prepare()
        activeSpeaking = true
        start()
        mark(sessionId, "media_start")
      }
      mediaPlayer = mp
    } catch (e: Throwable) {
      try { mp?.release() } catch (_: Throwable) {}
      if (mediaPlayer === mp) mediaPlayer = null
      activeSpeaking = false
      AppLog.write("TTS_PLAY_ERR ${e.message}", e)
      try { file.delete() } catch (_: Throwable) {}
      speakWithSystemTts(sessionId, fallbackText)
    }
  }

  private fun speakWithSystemTts(sessionId: Long, text: String) {
    if (sessionId != sessionSeq.get()) return
    if (!systemTtsReady || systemTts == null) {
      activeSpeaking = false
      activeProcessing = false
      abandonAudioFocus()
      releaseCpuWakeLock()
      scheduleAutoHide(4500)
      return
    }
    main.post {
      if (sessionId != sessionSeq.get()) return@post
      try {
        val params = Bundle().apply {
          putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
        }
        activeSpeaking = true
        systemTtsSessionId = sessionId
        systemTts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, "va_reply_${System.currentTimeMillis()}")
      } catch (_: Throwable) {
        activeSpeaking = false
        activeProcessing = false
        abandonAudioFocus()
        releaseCpuWakeLock()
        scheduleAutoHide(4500)
      }
    }
  }

  private fun stopCloudPlayer(keepFile: File? = null) {
    activeSpeaking = false
    mediaPlayer?.let {
      try { if (it.isPlaying) it.stop() } catch (_: Throwable) {}
      try { it.release() } catch (_: Throwable) {}
    }
    mediaPlayer = null
    cacheDir.listFiles { f ->
      f.name.startsWith("cloud_tts_") && f.name.endsWith(".mp3") &&
        (keepFile == null || f.absolutePath != keepFile.absolutePath)
    }?.forEach { try { it.delete() } catch (_: Throwable) {} }
  }

  private fun stopAllPlayback() {
    releaseStreamTrack()
    stopCloudPlayer()
    try { systemTts?.stop() } catch (_: Throwable) {}
    activeSpeaking = false
  }

  private fun scheduleAutoHide(delayMs: Long) {
    main.removeCallbacks(autoHideTask)
    main.postDelayed(autoHideTask, delayMs)
  }

  private fun hideUi() {
    lastDismissedAtMs = SystemClock.uptimeMillis()
    sessionSeq.incrementAndGet()
    activeProcessing = false
    pendingAutoFollowUp = false
    main.removeCallbacks(autoHideTask)
    stopCaptureLoop()
    stopAllPlayback()
    abandonAudioFocus()
    releaseScreenWakeLock()
    releaseCpuWakeLock()
    overlay?.setThinking(false)
    publishState(false, "", "", "", "")
  }

  private fun requestAudioFocus(exclusive: Boolean) {
    val am = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
    val gainType = if (exclusive) AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE
    else AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
    if (Build.VERSION.SDK_INT >= 26) {
      abandonAudioFocus()
      val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
      val req = AudioFocusRequest.Builder(gainType)
        .setAudioAttributes(attrs)
        .setAcceptsDelayedFocusGain(false)
        .setOnAudioFocusChangeListener { change ->
          if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            stopAllPlayback()
          }
        }
        .build()
      focusRequest = req
      hasAudioFocus = am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    } else {
      @Suppress("DEPRECATION")
      hasAudioFocus = am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, gainType) ==
        AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }
  }

  private fun abandonAudioFocus() {
    if (!hasAudioFocus) return
    val am = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
    if (Build.VERSION.SDK_INT >= 26) {
      focusRequest?.let { try { am.abandonAudioFocusRequest(it) } catch (_: Throwable) {} }
      focusRequest = null
    } else {
      @Suppress("DEPRECATION")
      try { am.abandonAudioFocus(null) } catch (_: Throwable) {}
    }
    hasAudioFocus = false
  }

  private fun isNetworkConnected(): Boolean {
    return try {
      val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
      if (Build.VERSION.SDK_INT >= 23) {
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
      } else {
        @Suppress("DEPRECATION")
        cm.activeNetworkInfo?.isConnected == true
      }
    } catch (_: Throwable) {
      true
    }
  }

  private fun formatFriendlyError(t: Throwable): String {
    val msg = t.message.orEmpty()
    return when {
      t is SocketTimeoutException || msg.contains("timeout", ignoreCase = true) -> "识别超时，请再试一次"
      t is UnknownHostException || !isNetworkConnected() ||
        msg.contains("connect", ignoreCase = true) || msg.contains("Network", ignoreCase = true) -> "网络未连接"
      msg.contains("代理未就绪") -> "代理未就绪"
      msg.contains("401") || msg.contains("403") || msg.contains("API Key") -> "请检查接口密钥配置"
      else -> "服务暂时不可用"
    }
  }

  @Suppress("DEPRECATION")
  private fun wakeScreen() {
    try {
      val pm = getSystemService(POWER_SERVICE) as? PowerManager ?: return
      releaseScreenWakeLock()
      screenWakeLock = pm.newWakeLock(
        PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
        "btquicklaunch:voice_wake"
      ).apply { acquire(15_000L) }
    } catch (_: Throwable) {}
  }

  private fun releaseScreenWakeLock() {
    screenWakeLock?.let {
      try { if (it.isHeld) it.release() } catch (_: Throwable) {}
    }
    screenWakeLock = null
  }

  private fun acquireCpuWakeLock() {
    try {
      val pm = getSystemService(POWER_SERVICE) as? PowerManager ?: return
      releaseCpuWakeLock()
      cpuWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "btquicklaunch:voice_cpu")
        .apply { acquire(90_000L) }
    } catch (_: Throwable) {}
  }

  private fun releaseCpuWakeLock() {
    cpuWakeLock?.let {
      try { if (it.isHeld) it.release() } catch (_: Throwable) {}
    }
    cpuWakeLock = null
  }

  private fun publishAudioLevel(level: Float) {
    if (VoiceAssistantConfig.isOverlayEnabled(prefs)) {
      overlay?.setAudioLevel(level)
    }
    val now = SystemClock.elapsedRealtime()
    if (now - lastLevelBroadcastAt >= 70L) {
      lastLevelBroadcastAt = now
      sendBroadcast(Intent(BROADCAST_LEVEL).apply {
        setPackage(packageName)
        putExtra(EXTRA_AUDIO_LEVEL, level)
      })
    }
  }

  private fun publishState(
    visible: Boolean, status: String?, user: String?, tool: String?, reply: String?
  ) {
    lastStatus = status.orEmpty()
    lastUser = user.orEmpty()
    lastTool = tool.orEmpty()
    lastReply = reply.orEmpty()

    if (VoiceAssistantConfig.isOverlayEnabled(prefs)) {
      if (visible) overlay?.show(lastStatus, lastUser, lastTool, lastReply)
      else overlay?.hide()
    }

    sendBroadcast(Intent(BROADCAST_STATE).apply {
      setPackage(packageName)
      putExtra(EXTRA_VISIBLE, visible)
      putExtra(EXTRA_STATUS, lastStatus)
      putExtra(EXTRA_USER_TEXT, lastUser)
      putExtra(EXTRA_TOOL_TEXT, lastTool)
      putExtra(EXTRA_REPLY_TEXT, lastReply)
    })
  }
}
