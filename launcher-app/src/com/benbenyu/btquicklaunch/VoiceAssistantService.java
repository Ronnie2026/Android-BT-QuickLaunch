package com.benbenyu.btquicklaunch;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import java.io.ByteArrayOutputStream;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Foreground microphone service running a single continuous AudioRecord pipeline for offline
 * sherpa-onnx wake-word detection, Paraformer offline ASR, local launcher commands, and Doubao
 * Ark + MCP execution with offline VITS TTS playback.
 */
public class VoiceAssistantService extends Service {
  static final String ACTION_START = "com.benbenyu.btquicklaunch.VOICE_START";
  static final String ACTION_STOP = "com.benbenyu.btquicklaunch.VOICE_STOP";
  static final String ACTION_RELOAD = "com.benbenyu.btquicklaunch.VOICE_RELOAD";
  static final String ACTION_PAUSE_MIC = "com.benbenyu.btquicklaunch.VOICE_PAUSE_MIC";
  static final String ACTION_TRIGGER = "com.benbenyu.btquicklaunch.VOICE_TRIGGER";
  static final String ACTION_TEXT_QUERY = "com.benbenyu.btquicklaunch.VOICE_TEXT_QUERY";
  static final String EXTRA_QUERY_TEXT = "query_text";

  static final String BROADCAST_STATE = "com.benbenyu.btquicklaunch.VOICE_STATE";
  static final String BROADCAST_LEVEL = "com.benbenyu.btquicklaunch.VOICE_LEVEL";
  static final String EXTRA_AUDIO_LEVEL = "audio_level";
  static final String EXTRA_STATUS = "status";
  static final String EXTRA_USER_TEXT = "user_text";
  static final String EXTRA_TOOL_TEXT = "tool_text";
  static final String EXTRA_REPLY_TEXT = "reply_text";
  static final String EXTRA_VISIBLE = "visible";

  private static final String CHANNEL_ID = "bt_voice_assistant";
  private static final int NOTIFICATION_ID = 1901;

  private static final int MODE_KWS = 0;
  private static final int MODE_ASR = 1;
  private static final int MODE_BUSY = 2;

  private final Handler main = new Handler(Looper.getMainLooper());
  private final ExecutorService agentPool = Executors.newSingleThreadExecutor();
  private final ExecutorService ttsPool = Executors.newSingleThreadExecutor();
  private final WakeWordEngine kws = new WakeWordEngine();
  private final VoiceprintWakeEngine voiceprintWake = new VoiceprintWakeEngine();
  private final OfflineAsrEngine offlineAsr = new OfflineAsrEngine();
  private final OfflineTtsEngine offlineTts = new OfflineTtsEngine();

  private SharedPreferences prefs;
  private VoiceOverlayPanel overlay;
  private TextToSpeech systemTts;
  private volatile boolean systemTtsReady = false;

  private volatile boolean running = false;
  private volatile int audioMode = MODE_KWS;
  private volatile long asrStartAllowedAt = 0L;
  private Thread audioThread;
  private PowerManager.WakeLock screenWakeLock;

  private String lastStatus = "";
  private String lastUser = "";
  private String lastTool = "";
  private String lastReply = "";
  private long lastLevelBroadcastAt = 0L;
  private final Runnable autoHideTask = this::hideUiAndResumeKws;

  static void syncServiceState(Context c) {
    SharedPreferences p = c.getSharedPreferences("home", 0);
    Intent in = new Intent(c, VoiceAssistantService.class);
    if (VoiceAssistantConfig.isEnabled(p)) {
      in.setAction(ACTION_START);
      if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(in);
      else c.startService(in);
    } else {
      in.setAction(ACTION_STOP);
      c.stopService(in);
    }
  }

  static void triggerListening(Context c) {
    Intent in = new Intent(c, VoiceAssistantService.class);
    in.setAction(ACTION_TRIGGER);
    if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(in);
    else c.startService(in);
  }

  static void runTextQuery(Context c, String text) {
    Intent in = new Intent(c, VoiceAssistantService.class);
    in.setAction(ACTION_TEXT_QUERY);
    in.putExtra(EXTRA_QUERY_TEXT, text);
    if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(in);
    else c.startService(in);
  }

  @Override
  public void onCreate() {
    super.onCreate();
    prefs = getSharedPreferences("home", 0);
    overlay =
        new VoiceOverlayPanel(
            this,
            new VoiceOverlayPanel.Actions() {
              @Override
              public void onSpeakAgain() {
                enterAsrSession("手动继续");
              }

              @Override
              public void onDismiss() {
                hideUiAndResumeKws();
              }
            });
    initSystemTts();
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    ensureForeground();
    String action = intent == null ? ACTION_START : intent.getAction();
    if (ACTION_STOP.equals(action)) {
      stopSelf();
      return START_NOT_STICKY;
    }
    if (ACTION_RELOAD.equals(action)) {
      restartAudioLoop();
      return START_STICKY;
    }
    if (ACTION_PAUSE_MIC.equals(action)) {
      stopAudioLoop();
      return START_STICKY;
    }
    if (ACTION_TRIGGER.equals(action)) {
      startAudioLoopIfNeeded();
      enterAsrSession("快捷键触发");
      return START_STICKY;
    }
    if (ACTION_TEXT_QUERY.equals(action) && intent != null) {
      String q = intent.getStringExtra(EXTRA_QUERY_TEXT);
      if (q != null && !q.trim().isEmpty()) {
        processUserQuery(q.trim());
      }
      return START_STICKY;
    }
    if (!VoiceAssistantConfig.isEnabled(prefs)) {
      stopSelf();
      return START_NOT_STICKY;
    }
    startAudioLoopIfNeeded();
    return START_STICKY;
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }

  @Override
  public void onDestroy() {
    super.onDestroy();
    main.removeCallbacks(autoHideTask);
    stopAudioLoop();
    releaseScreenWakeLock();
    offlineAsr.release();
    offlineTts.release();
    if (overlay != null) overlay.hide();
    if (systemTts != null) {
      try {
        systemTts.stop();
        systemTts.shutdown();
      } catch (Throwable ignored) {
      }
      systemTts = null;
    }
    agentPool.shutdownNow();
    ttsPool.shutdownNow();
  }

  private void ensureForeground() {
    NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
    if (Build.VERSION.SDK_INT >= 26 && nm != null) {
      NotificationChannel ch =
          new NotificationChannel(CHANNEL_ID, "语音助手后台服务", NotificationManager.IMPORTANCE_LOW);
      ch.setShowBadge(false);
      nm.createNotificationChannel(ch);
    }
    Intent openApp = new Intent(this, MainActivity.class);
    PendingIntent pi =
        PendingIntent.getActivity(
            this,
            0,
            openApp,
            Build.VERSION.SDK_INT >= 23
                ? PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
                : PendingIntent.FLAG_UPDATE_CURRENT);

    Notification.Builder b =
        Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(this, CHANNEL_ID)
            : new Notification.Builder(this);
    b.setContentTitle("BT QuickLaunch 语音助手")
        .setContentText(
            WakeWordEngine.isModelReady(this) && VoiceAssistantConfig.isWakeWordEnabled(prefs)
                ? "正在监听唤醒词…"
                : "语音助手已就绪（可通过快捷触发）")
        .setSmallIcon(android.R.drawable.ic_btn_speak_now)
        .setContentIntent(pi)
        .setOngoing(true);
    Notification notif = b.build();
    if (Build.VERSION.SDK_INT >= 30) {
      startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
    } else {
      startForeground(NOTIFICATION_ID, notif);
    }
  }

  private void initSystemTts() {
    try {
      systemTts =
          new TextToSpeech(
              this,
              status -> {
                if (status == TextToSpeech.SUCCESS && systemTts != null) {
                  int res = systemTts.setLanguage(Locale.SIMPLIFIED_CHINESE);
                  systemTtsReady =
                      res != TextToSpeech.LANG_MISSING_DATA
                          && res != TextToSpeech.LANG_NOT_SUPPORTED;
                  systemTts.setOnUtteranceProgressListener(
                      new UtteranceProgressListener() {
                        @Override
                        public void onStart(String utteranceId) {}

                        @Override
                        public void onDone(String utteranceId) {
                          scheduleAutoHide(4000);
                        }

                        @Override
                        public void onError(String utteranceId) {
                          scheduleAutoHide(4000);
                        }
                      });
                }
              });
    } catch (Throwable ignored) {
    }
  }

  private boolean hasMicPermission() {
    return Build.VERSION.SDK_INT < 23
        || checkSelfPermission(Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED;
  }

  private synchronized void restartAudioLoop() {
    stopAudioLoop();
    startAudioLoopIfNeeded();
    ensureForeground();
  }

  private synchronized void startAudioLoopIfNeeded() {
    if (running) return;
    if (!VoiceAssistantConfig.isEnabled(prefs) || !hasMicPermission()) return;
    running = true;
    audioMode =
        (VoiceAssistantConfig.isWakeWordEnabled(prefs) && WakeWordEngine.isModelReady(this))
            ? MODE_KWS
            : MODE_BUSY;
    audioThread = new Thread(this::unifiedAudioLoop, "va-audio-loop");
    audioThread.start();
  }

  private synchronized void stopAudioLoop() {
    running = false;
    if (audioThread != null) {
      audioThread.interrupt();
      try {
        audioThread.join(700);
      } catch (InterruptedException ignored) {
      }
      audioThread = null;
    }
    kws.release();
  }

  private void unifiedAudioLoop() {
    boolean kwsEnabled =
        VoiceAssistantConfig.isWakeWordEnabled(prefs) && kws.init(this, prefs);
    boolean vpEnabled =
        VoiceAssistantConfig.isWakeWordEnabled(prefs)
            && VoiceAssistantConfig.isPersonalWakeEnabled(prefs)
            && voiceprintWake.load(this) > 0;
    float vpMaxDist = VoiceAssistantConfig.getPersonalWakeDist(prefs);
    offlineAsr.ensureInit(this);

    int sampleRate = 16000;
    int minBuf =
        AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
    int bufSize = Math.max(minBuf, sampleRate / 5 * 2);
    short[] chunk = new short[1600]; // 100ms

    AudioRecord recorder = null;
    try {
      int[] sources = {
        MediaRecorder.AudioSource.VOICE_RECOGNITION,
        MediaRecorder.AudioSource.MIC,
        MediaRecorder.AudioSource.DEFAULT
      };
      for (int src : sources) {
        AudioRecord candidate =
            new AudioRecord(
                src,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize);
        if (candidate.getState() == AudioRecord.STATE_INITIALIZED) {
          recorder = candidate;
          AppLog.write("AUDIO_REC_OPEN source=" + src, null);
          break;
        }
        AppLog.write("AUDIO_REC_INIT_FAIL source=" + src + " state=" + candidate.getState(), null);
        try {
          candidate.release();
        } catch (Throwable ignored) {
        }
      }
      if (recorder == null) {
        running = false;
        return;
      }
      recorder.startRecording();
      AppLog.write("AUDIO_LOOP_STARTED kws=" + kwsEnabled, null);

      ByteArrayOutputStream asrPcm = new ByteArrayOutputStream();
      boolean speechStarted = false;
      int silentChunks = 0;
      int asrChunks = 0;
      double noiseFloor = 80.0;
      double maxRms = 0.0;

      ByteArrayOutputStream vpPcm = new ByteArrayOutputStream();
      boolean vpActive = false;
      int vpSilent = 0;
      int vpChunks = 0;

      while (running) {
        int read = recorder.read(chunk, 0, chunk.length);
        if (read <= 0) {
          Thread.sleep(20);
          continue;
        }

        int mode = audioMode;
        if (mode == MODE_KWS) {
          asrPcm.reset();
          speechStarted = false;
          silentChunks = 0;
          asrChunks = 0;
          maxRms = 0.0;
          String triggered = "";
          if (kwsEnabled) {
            triggered = kws.acceptAudio(chunk, read);
          }
          if (triggered.isEmpty() && vpEnabled) {
            double sumSq = 0;
            for (int i = 0; i < read; i++) sumSq += chunk[i] * (double) chunk[i];
            double rms = Math.sqrt(sumSq / read);
            if (rms >= 85.0) {
              if (!vpActive) {
                vpActive = true;
                vpPcm.reset();
                vpChunks = 0;
              }
              vpSilent = 0;
            } else if (vpActive) {
              vpSilent++;
            }
            if (vpActive) {
              for (int i = 0; i < read; i++) {
                vpPcm.write(chunk[i] & 0xff);
                vpPcm.write((chunk[i] >> 8) & 0xff);
              }
              vpChunks++;
              if (vpSilent >= 3 || vpChunks >= 22) {
                byte[] segBytes = vpPcm.toByteArray();
                vpPcm.reset();
                vpActive = false;
                vpSilent = 0;
                vpChunks = 0;
                if (segBytes.length >= 6400) {
                  short[] seg = new short[segBytes.length / 2];
                  for (int i = 0; i < seg.length; i++) {
                    seg[i] =
                        (short) ((segBytes[i * 2] & 0xff) | ((segBytes[i * 2 + 1] & 0xff) << 8));
                  }
                  triggered = voiceprintWake.match(seg, vpMaxDist);
                }
              }
            }
          } else {
            vpPcm.reset();
            vpActive = false;
            vpSilent = 0;
            vpChunks = 0;
          }
          if (!triggered.isEmpty()) {
            final String hit = triggered;
            AppLog.write("KWS_TRIGGERED keyword=" + hit, null);
            main.post(() -> enterAsrSession("已唤醒: " + hit));
          }
          continue;
        }

        if (mode == MODE_ASR) {
          if (SystemClock.elapsedRealtime() < asrStartAllowedAt) {
            asrPcm.reset();
            speechStarted = false;
            silentChunks = 0;
            asrChunks = 0;
            noiseFloor = 80.0;
            maxRms = 0.0;
            continue;
          }
          asrChunks++;
          double sumSq = 0;
          for (int i = 0; i < read; i++) {
            sumSq += chunk[i] * (double) chunk[i];
            asrPcm.write(chunk[i] & 0xff);
            asrPcm.write((chunk[i] >> 8) & 0xff);
          }
          double rms = Math.sqrt(sumSq / read);
          if (rms > maxRms) maxRms = rms;
          float level = (float) Math.max(0.08, Math.min(1.0, (rms - 40.0) / 1200.0));
          publishAudioLevel(level);
          if (!speechStarted && asrChunks <= 3) {
            noiseFloor = Math.max(40.0, Math.min(350.0, (noiseFloor + rms) * 0.5));
          }
          double threshold = Math.max(100.0, noiseFloor * 1.6);

          if (rms >= threshold) {
            if (!speechStarted) {
              speechStarted = true;
              main.post(() -> publishState(true, "正在听你说…", "", "", ""));
            }
            silentChunks = 0;
          } else if (speechStarted) {
            silentChunks++;
            if (silentChunks >= 9) { // ~0.9s silence ends utterance
              finishAsrCapture(asrPcm.toByteArray(), sampleRate, maxRms, noiseFloor);
              asrPcm.reset();
              speechStarted = false;
              silentChunks = 0;
              asrChunks = 0;
              maxRms = 0.0;
            }
          } else if (asrChunks >= 45) { // ~4.5s waiting for speech
            finishAsrCapture(asrPcm.toByteArray(), sampleRate, maxRms, noiseFloor);
            asrPcm.reset();
            speechStarted = false;
            silentChunks = 0;
            asrChunks = 0;
            maxRms = 0.0;
          }

          if (asrChunks >= 85) { // max ~8.5s capture
            finishAsrCapture(asrPcm.toByteArray(), sampleRate, maxRms, noiseFloor);
            asrPcm.reset();
            speechStarted = false;
            silentChunks = 0;
            asrChunks = 0;
            maxRms = 0.0;
          }
        }
      }
    } catch (InterruptedException ignored) {
    } catch (Throwable t) {
      AppLog.write("AUDIO_LOOP_ERR " + t.getMessage(), t);
    } finally {
      if (recorder != null) {
        try {
          recorder.stop();
        } catch (Throwable ignored) {
        }
        try {
          recorder.release();
        } catch (Throwable ignored) {
        }
      }
      kws.release();
    }
  }

  private void finishAsrCapture(byte[] bytes, int sampleRate, double maxRms, double noiseFloor) {
    audioMode = MODE_BUSY;
    AppLog.write(
        "ASR_CAPTURE bytes=" + bytes.length + " maxRms=" + (int) maxRms + " floor=" + (int) noiseFloor,
        null);
    if (maxRms < 30.0 || bytes.length < 3200) {
      SiriTonePlayer.playErrorChime();
      main.post(
          () -> {
            publishState(true, "未检测到说话", "", "", "请靠近麦克风再试一次");
            scheduleAutoHide(2500);
          });
      return;
    }
    SiriTonePlayer.playCaptureDoneChime();
    main.post(() -> publishState(true, "离线识别中…", "", "", ""));
    agentPool.execute(
        () -> {
          if (!offlineAsr.ensureInit(this)) {
            main.post(
                () -> {
                  publishState(true, "识别引擎未就绪", "", "", "请检查离线识别模型");
                  scheduleAutoHide(3000);
                });
            return;
          }
          float[] samples = new float[bytes.length / 2];
          for (int i = 0; i < samples.length; i++) {
            short s = (short) ((bytes[i * 2] & 0xff) | ((bytes[i * 2 + 1] & 0xff) << 8));
            samples[i] = s / 32768.0f;
          }
          long t0 = SystemClock.elapsedRealtime();
          String text = offlineAsr.recognize(samples, sampleRate);
          long ms = SystemClock.elapsedRealtime() - t0;
          AppLog.write("ASR_RESULT ms=" + ms + " maxRms=" + (int) maxRms + " text=" + text, null);
          if (text.isEmpty()) {
            main.post(
                () -> {
                  publishState(true, "未听清", "", "", "请再说一次");
                  scheduleAutoHide(2500);
                });
            return;
          }
          main.post(() -> processUserQuery(text));
        });
  }

  private void enterAsrSession(String reason) {
    main.removeCallbacks(autoHideTask);
    offlineTts.stop();
    if (systemTts != null) {
      try {
        systemTts.stop();
      } catch (Throwable ignored) {
      }
    }
    if (!hasMicPermission()) {
      publishState(true, "缺少麦克风权限", "", "", "请在桌面或设置中授予录音权限");
      scheduleAutoHide(3500);
      return;
    }
    if (!OfflineAsrEngine.isModelReady(this)) {
      publishState(true, "离线识别模型未就绪", "", "", "请在设置中下载离线语音识别模型");
      scheduleAutoHide(3500);
      return;
    }

    wakeScreen();
    playWakeBeep();
    lastUser = "";
    lastTool = "";
    lastReply = "";
    asrStartAllowedAt = SystemClock.elapsedRealtime() + 260L;
    audioMode = MODE_ASR;
    publishState(true, "请说话… (" + reason + ")", "", "", "");
  }

  private void processUserQuery(String text) {
    main.removeCallbacks(autoHideTask);
    audioMode = MODE_BUSY;
    lastUser = text;
    lastTool = "";
    lastReply = "";
    publishState(true, "处理中…", lastUser, "", "");

    LocalAgentTools.DirectResult direct = LocalAgentTools.tryLocalDirectCommand(this, text);
    if (direct.handled) {
      lastTool = "本机快捷指令";
      lastReply = direct.reply;
      publishState(true, "已执行", lastUser, lastTool, lastReply);
      speakReply(direct.reply);
      return;
    }

    agentPool.execute(
        () -> {
          try {
            String reply =
                ArkAgentClient.runTurn(
                    VoiceAssistantService.this,
                    prefs,
                    text,
                    new ArkAgentClient.Listener() {
                      @Override
                      public void onStatus(String statusText) {
                        publishState(true, statusText, lastUser, lastTool, lastReply);
                      }

                      @Override
                      public void onToolCall(String toolDisplayName) {
                        lastTool =
                            lastTool.isEmpty()
                                ? toolDisplayName
                                : (lastTool + " -> " + toolDisplayName);
                        publishState(true, "调用工具…", lastUser, lastTool, lastReply);
                      }
                    });
            lastReply = reply;
            AppLog.write("AGENT_OK len=" + (reply == null ? 0 : reply.length()), null);
            publishState(true, "豆包回复", lastUser, lastTool, lastReply);
            speakReply(reply);
          } catch (Exception e) {
            AppLog.write("AGENT_ERR " + e.getMessage(), e);
            lastReply = e.getMessage();
            publishState(true, "执行失败", lastUser, lastTool, lastReply);
            speakReply("抱歉，" + e.getMessage());
          }
        });
  }

  private void speakReply(String text) {
    if (!VoiceAssistantConfig.isTtsEnabled(prefs) || text == null || text.trim().isEmpty()) {
      scheduleAutoHide(4500);
      return;
    }
    if (OfflineTtsEngine.isModelReady(this)) {
      publishAudioLevel(0.45f);
      ttsPool.execute(
          () -> {
            offlineTts.speakBlocking(VoiceAssistantService.this, text);
            publishAudioLevel(0.10f);
            scheduleAutoHide(3500);
          });
      return;
    }
    if (!systemTtsReady || systemTts == null) {
      scheduleAutoHide(4500);
      return;
    }
    main.post(
        () -> {
          try {
            Bundle params = new Bundle();
            params.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC);
            systemTts.speak(
                text, TextToSpeech.QUEUE_FLUSH, params, "va_reply_" + System.currentTimeMillis());
          } catch (Throwable t) {
            scheduleAutoHide(4500);
          }
        });
  }

  private void playWakeBeep() {
    SiriTonePlayer.playWakeChime();
  }

  private void scheduleAutoHide(long delayMs) {
    main.removeCallbacks(autoHideTask);
    main.postDelayed(autoHideTask, delayMs);
  }

  private void hideUiAndResumeKws() {
    main.removeCallbacks(autoHideTask);
    releaseScreenWakeLock();
    publishState(false, "", "", "", "");
    kws.reset();
    audioMode =
        (VoiceAssistantConfig.isWakeWordEnabled(prefs) && WakeWordEngine.isModelReady(this))
            ? MODE_KWS
            : MODE_BUSY;
  }

  @SuppressWarnings("deprecation")
  private void wakeScreen() {
    try {
      PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
      if (pm == null) return;
      releaseScreenWakeLock();
      screenWakeLock =
          pm.newWakeLock(
              PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
              "btquicklaunch:voice_wake");
      screenWakeLock.acquire(15000L);
    } catch (Throwable ignored) {
    }
  }

  private void releaseScreenWakeLock() {
    if (screenWakeLock != null) {
      try {
        if (screenWakeLock.isHeld()) screenWakeLock.release();
      } catch (Throwable ignored) {
      }
      screenWakeLock = null;
    }
  }

  private void publishAudioLevel(float level) {
    if (VoiceAssistantConfig.isOverlayEnabled(prefs) && overlay != null) {
      overlay.setAudioLevel(level);
    }
    long now = SystemClock.elapsedRealtime();
    if (now - lastLevelBroadcastAt >= 70L) {
      lastLevelBroadcastAt = now;
      Intent bc = new Intent(BROADCAST_LEVEL);
      bc.setPackage(getPackageName());
      bc.putExtra(EXTRA_AUDIO_LEVEL, level);
      sendBroadcast(bc);
    }
  }

  private void publishState(
      boolean visible, String status, String user, String tool, String reply) {
    lastStatus = status == null ? "" : status;
    lastUser = user == null ? "" : user;
    lastTool = tool == null ? "" : tool;
    lastReply = reply == null ? "" : reply;

    if (VoiceAssistantConfig.isOverlayEnabled(prefs)) {
      if (visible) overlay.show(lastStatus, lastUser, lastTool, lastReply);
      else overlay.hide();
    }

    Intent bc = new Intent(BROADCAST_STATE);
    bc.setPackage(getPackageName());
    bc.putExtra(EXTRA_VISIBLE, visible);
    bc.putExtra(EXTRA_STATUS, lastStatus);
    bc.putExtra(EXTRA_USER_TEXT, lastUser);
    bc.putExtra(EXTRA_TOOL_TEXT, lastTool);
    bc.putExtra(EXTRA_REPLY_TEXT, lastReply);
    sendBroadcast(bc);
  }
}
