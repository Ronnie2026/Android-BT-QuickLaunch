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
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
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
import java.util.Locale
import java.util.concurrent.Executors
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

  private lateinit var prefs: SharedPreferences
  private var overlay: VoiceOverlayPanel? = null
  private var systemTts: TextToSpeech? = null
  @Volatile private var systemTtsReady = false
  private var mediaPlayer: MediaPlayer? = null

  @Volatile private var capturing = false
  private var captureThread: Thread? = null
  private var screenWakeLock: PowerManager.WakeLock? = null

  private var lastStatus = ""
  private var lastUser = ""
  private var lastTool = ""
  private var lastReply = ""
  private var lastLevelBroadcastAt = 0L
  private val autoHideTask = Runnable { hideUi() }

  override fun onCreate() {
    super.onCreate()
    prefs = getSharedPreferences("home", 0)
    overlay = VoiceOverlayPanel(
      this,
      object : VoiceOverlayPanel.Actions {
        override fun onSpeakAgain() {
          startCaptureSession("继续对话")
        }

        override fun onDismiss() {
          hideUi()
        }
      }
    )
    initSystemTts()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    ensureForeground()
    when (intent?.action ?: ACTION_START) {
      ACTION_STOP -> {
        stopCaptureLoop()
        stopSelf()
        return START_NOT_STICKY
      }
      ACTION_PAUSE_MIC -> {
        stopCaptureLoop()
        return START_STICKY
      }
      ACTION_TRIGGER -> {
        startCaptureSession("按键唤醒")
        return START_STICKY
      }
      ACTION_TEXT_QUERY -> {
        val q = intent?.getStringExtra(EXTRA_QUERY_TEXT)?.trim().orEmpty()
        if (q.isNotEmpty()) processUserQuery(q)
        return START_STICKY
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
    main.removeCallbacks(autoHideTask)
    stopCaptureLoop()
    stopAllPlayback()
    releaseScreenWakeLock()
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
      .setContentText("已就绪（长按中键或右上角按钮唤醒）")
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
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) = scheduleAutoHide(4000)
            override fun onError(utteranceId: String?) = scheduleAutoHide(4000)
          })
        }
      }
    } catch (_: Throwable) {}
  }

  private fun hasMicPermission(): Boolean =
    Build.VERSION.SDK_INT < 23 ||
      checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

  private fun startCaptureSession(reason: String) {
    main.removeCallbacks(autoHideTask)
    stopAllPlayback()
    if (!hasMicPermission()) {
      publishState(true, "缺少麦克风权限", "", "", "请在桌面或设置中授予录音权限")
      scheduleAutoHide(3500)
      return
    }
    stopCaptureLoop()
    wakeScreen()
    SiriTonePlayer.playWakeChime()
    overlay?.setThinking(false)
    lastUser = ""
    lastTool = ""
    lastReply = ""
    publishState(true, "请说话… ($reason)", "", "", "")

    capturing = true
    captureThread = Thread({ runCaptureOnce() }, "va-cloud-capture").apply { start() }
  }

  @Synchronized
  private fun stopCaptureLoop() {
    capturing = false
    captureThread?.let { t ->
      t.interrupt()
      try {
        t.join(600)
      } catch (_: InterruptedException) {}
    }
    captureThread = null
  }

  private fun runCaptureOnce() {
    val minBuf = AudioRecord.getMinBufferSize(
      SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
    )
    val bufSize = max(minBuf, SAMPLE_RATE / 5 * 2)
    val chunk = ShortArray(1600) // 100ms
    var recorder: AudioRecord? = null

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
        main.post {
          publishState(true, "麦克风打开失败", "", "", "请检查录音权限或占用")
          scheduleAutoHide(3000)
        }
        return
      }

      recorder.startRecording()
      val allowedAt = SystemClock.elapsedRealtime() + 240L
      val pcmOut = ByteArrayOutputStream()
      var speechStarted = false
      var silentChunks = 0
      var totalChunks = 0
      var noiseFloor = 80.0
      var maxRms = 0.0

      while (capturing) {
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
        val level = max(0.08, min(1.0, (rms - 40.0) / 1200.0)).toFloat()
        publishAudioLevel(level)

        if (!speechStarted && totalChunks <= 3) {
          noiseFloor = max(40.0, min(350.0, (noiseFloor + rms) * 0.5))
        }
        val threshold = max(100.0, noiseFloor * 1.6)
        if (rms >= threshold) {
          if (!speechStarted) {
            speechStarted = true
            main.post { publishState(true, "正在听你说…", "", "", "") }
          }
          silentChunks = 0
        } else if (speechStarted) {
          silentChunks++
          if (silentChunks >= 9) break // ~0.9s silence ends utterance
        } else if (totalChunks >= 45) {
          break // ~4.5s waiting for speech
        }
        if (totalChunks >= 100) break // max 10s
      }

      if (!capturing) return
      capturing = false
      val pcmBytes = pcmOut.toByteArray()
      AppLog.write("ASR_CAPTURE bytes=${pcmBytes.size} maxRms=${maxRms.toInt()}", null)

      if (maxRms < 30.0 || pcmBytes.size < 3200) {
        SiriTonePlayer.playErrorChime()
        main.post {
          publishState(true, "未检测到说话", "", "", "请靠近麦克风再试一次")
          scheduleAutoHide(2500)
        }
        return
      }

      SiriTonePlayer.playCaptureDoneChime()
      submitAudioToCloudAsr(pcmBytes)
    } catch (_: InterruptedException) {
    } catch (t: Throwable) {
      AppLog.write("AUDIO_CAPTURE_ERR ${t.message}", t)
    } finally {
      capturing = false
      recorder?.let {
        try { it.stop() } catch (_: Throwable) {}
        try { it.release() } catch (_: Throwable) {}
      }
    }
  }

  private fun submitAudioToCloudAsr(pcmBytes: ByteArray) {
    overlay?.setThinking(true)
    main.post { publishState(true, "云端识别中…", "", "", "") }

    workerPool.execute {
      try {
        if (VoiceAssistantConfig.useProxyGuard(prefs)) {
          val net = ProxyGuard.check(this)
          if (!net.ready()) {
            throw IllegalStateException("网络或代理未就绪（${net.summary()}）")
          }
        }
        val t0 = SystemClock.elapsedRealtime()
        val text = CloudSpeechClient.transcribePcm(
          VoiceAssistantConfig.getAsrEndpoint(prefs),
          VoiceAssistantConfig.getAsrApiKey(prefs),
          VoiceAssistantConfig.getAsrModel(prefs),
          pcmBytes
        )
        val ms = SystemClock.elapsedRealtime() - t0
        AppLog.write("CLOUD_ASR_OK ms=$ms text=$text", null)
        if (text.isBlank()) {
          overlay?.setThinking(false)
          main.post {
            publishState(true, "未听清", "", "", "请再说一次")
            scheduleAutoHide(2500)
          }
          return@execute
        }
        main.post { processUserQuery(text) }
      } catch (e: Exception) {
        overlay?.setThinking(false)
        AppLog.write("CLOUD_ASR_ERR ${e.message}", e)
        main.post {
          publishState(true, "云端识别失败", "", "", e.message ?: "请检查 ASR 配置")
          speakReply("抱歉，${e.message}")
        }
      }
    }
  }

  private fun processUserQuery(text: String) {
    main.removeCallbacks(autoHideTask)
    lastUser = text
    lastTool = ""
    lastReply = ""
    publishState(true, "处理中…", lastUser, "", "")

    val direct = LocalAgentTools.tryLocalDirectCommand(this, text)
    if (direct.handled) {
      overlay?.setThinking(false)
      lastTool = "本机直达"
      lastReply = direct.reply
      publishState(true, "已执行", lastUser, lastTool, lastReply)
      speakReply(direct.reply)
      return
    }

    overlay?.setThinking(true)
    workerPool.execute {
      try {
        val reply = ArkAgentClient.runTurn(
          this,
          prefs,
          text,
          object : ArkAgentClient.Listener {
            override fun onStatus(statusText: String) {
              publishState(true, statusText, lastUser, lastTool, lastReply)
            }

            override fun onToolCall(toolDisplayName: String) {
              lastTool = if (lastTool.isEmpty()) toolDisplayName else "$lastTool -> $toolDisplayName"
              publishState(true, "调用工具…", lastUser, lastTool, lastReply)
            }
          }
        )
        overlay?.setThinking(false)
        lastReply = reply
        AppLog.write("AGENT_OK len=${reply.length}", null)
        publishState(true, "豆包回复", lastUser, lastTool, lastReply)
        speakReply(reply)
      } catch (e: Exception) {
        overlay?.setThinking(false)
        AppLog.write("AGENT_ERR ${e.message}", e)
        lastReply = e.message ?: "执行失败"
        publishState(true, "执行失败", lastUser, lastTool, lastReply)
        speakReply("抱歉，${e.message}")
      }
    }
  }

  private fun speakReply(text: String?) {
    if (!VoiceAssistantConfig.isTtsEnabled(prefs) || text.isNullOrBlank()) {
      scheduleAutoHide(4500)
      return
    }
    val ttsEndpoint = VoiceAssistantConfig.getTtsEndpoint(prefs)
    val ttsKey = VoiceAssistantConfig.getTtsApiKey(prefs)
    if (ttsEndpoint.isNotEmpty() && ttsKey.isNotEmpty()) {
      publishAudioLevel(0.45f)
      ttsPool.execute {
        try {
          val outFile = File(cacheDir, "cloud_tts_${System.currentTimeMillis()}.mp3")
          val ok = CloudSpeechClient.synthesizeToFile(
            ttsEndpoint,
            ttsKey,
            VoiceAssistantConfig.getTtsModel(prefs),
            VoiceAssistantConfig.getTtsVoice(prefs),
            text,
            outFile
          )
          if (ok) {
            main.post { playCloudAudioFile(outFile) }
            return@execute
          }
        } catch (e: Exception) {
          AppLog.write("CLOUD_TTS_ERR ${e.message}", e)
        }
        speakWithSystemTts(text)
      }
      return
    }
    speakWithSystemTts(text)
  }

  private fun playCloudAudioFile(file: File) {
    stopCloudPlayer()
    try {
      val mp = MediaPlayer().apply {
        setAudioAttributes(
          AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        )
        setDataSource(file.absolutePath)
        setOnCompletionListener {
          try { file.delete() } catch (_: Throwable) {}
          publishAudioLevel(0.10f)
          scheduleAutoHide(3500)
        }
        setOnErrorListener { _, _, _ ->
          try { file.delete() } catch (_: Throwable) {}
          publishAudioLevel(0.10f)
          scheduleAutoHide(3500)
          true
        }
        prepare()
        start()
      }
      mediaPlayer = mp
    } catch (e: Throwable) {
      AppLog.write("TTS_PLAY_ERR ${e.message}", e)
      scheduleAutoHide(3500)
    }
  }

  private fun speakWithSystemTts(text: String) {
    if (!systemTtsReady || systemTts == null) {
      scheduleAutoHide(4500)
      return
    }
    main.post {
      try {
        val params = Bundle().apply {
          putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
        }
        systemTts?.speak(text, TextToSpeech.QUEUE_FLUSH, params, "va_reply_${System.currentTimeMillis()}")
      } catch (_: Throwable) {
        scheduleAutoHide(4500)
      }
    }
  }

  private fun stopCloudPlayer() {
    mediaPlayer?.let {
      try { if (it.isPlaying) it.stop() } catch (_: Throwable) {}
      try { it.release() } catch (_: Throwable) {}
    }
    mediaPlayer = null
    cacheDir.listFiles { f -> f.name.startsWith("cloud_tts_") && f.name.endsWith(".mp3") }
      ?.forEach { try { it.delete() } catch (_: Throwable) {} }
  }

  private fun stopAllPlayback() {
    stopCloudPlayer()
    try { systemTts?.stop() } catch (_: Throwable) {}
  }

  private fun scheduleAutoHide(delayMs: Long) {
    main.removeCallbacks(autoHideTask)
    main.postDelayed(autoHideTask, delayMs)
  }

  private fun hideUi() {
    main.removeCallbacks(autoHideTask)
    stopCaptureLoop()
    releaseScreenWakeLock()
    overlay?.setThinking(false)
    publishState(false, "", "", "", "")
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
