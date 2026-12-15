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
import android.media.ToneGenerator;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import java.util.ArrayList;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Foreground microphone service running offline sherpa-onnx wake-word detection, Android speech
 * recognition, local launcher commands, and Volcano Engine Ark + MCP agent execution.
 */
public class VoiceAssistantService extends Service {
  static final String ACTION_START = "com.benbenyu.btquicklaunch.VOICE_START";
  static final String ACTION_STOP = "com.benbenyu.btquicklaunch.VOICE_STOP";
  static final String ACTION_RELOAD = "com.benbenyu.btquicklaunch.VOICE_RELOAD";
  static final String ACTION_TRIGGER = "com.benbenyu.btquicklaunch.VOICE_TRIGGER";
  static final String ACTION_TEXT_QUERY = "com.benbenyu.btquicklaunch.VOICE_TEXT_QUERY";
  static final String EXTRA_QUERY_TEXT = "query_text";

  static final String BROADCAST_STATE = "com.benbenyu.btquicklaunch.VOICE_STATE";
  static final String EXTRA_STATUS = "status";
  static final String EXTRA_USER_TEXT = "user_text";
  static final String EXTRA_TOOL_TEXT = "tool_text";
  static final String EXTRA_REPLY_TEXT = "reply_text";
  static final String EXTRA_VISIBLE = "visible";

  private static final String CHANNEL_ID = "bt_voice_assistant";
  private static final int NOTIFICATION_ID = 1901;

  private final Handler main = new Handler(Looper.getMainLooper());
  private final ExecutorService agentPool = Executors.newSingleThreadExecutor();
  private final ExecutorService ttsPool = Executors.newSingleThreadExecutor();
  private final WakeWordEngine kws = new WakeWordEngine();
  private final OfflineAsrEngine offlineAsr = new OfflineAsrEngine();
  private final OfflineTtsEngine offlineTts = new OfflineTtsEngine();

  private SharedPreferences prefs;
  private VoiceOverlayPanel overlay;
  private SpeechRecognizer recognizer;
  private TextToSpeech tts;
  private volatile boolean ttsReady = false;

  private volatile boolean running = false;
  private volatile boolean kwsPaused = false;
  private Thread kwsThread;

  private String lastStatus = "";
  private String lastUser = "";
  private String lastTool = "";
  private String lastReply = "";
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
                startVoiceSession("手动继续");
              }

              @Override
              public void onDismiss() {
                hideUiAndResumeKws();
              }
            });
    initTts();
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
      restartKwsLoop();
      return START_STICKY;
    }
    if (ACTION_TRIGGER.equals(action)) {
      startVoiceSession("快捷键触发");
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
    startKwsLoopIfNeeded();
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
    stopKwsLoop();
    offlineAsr.release();
    offlineTts.release();
    ttsPool.shutdownNow();
    if (overlay != null) overlay.hide();
    if (recognizer != null) {
      try {
        recognizer.destroy();
      } catch (Throwable ignored) {
      }
      recognizer = null;
    }
    if (tts != null) {
      try {
        tts.stop();
        tts.shutdown();
      } catch (Throwable ignored) {
      }
      tts = null;
    }
    agentPool.shutdownNow();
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

  private void initTts() {
    try {
      tts =
          new TextToSpeech(
              this,
              status -> {
                if (status == TextToSpeech.SUCCESS && tts != null) {
                  int res = tts.setLanguage(Locale.SIMPLIFIED_CHINESE);
                  ttsReady =
                      res != TextToSpeech.LANG_MISSING_DATA
                          && res != TextToSpeech.LANG_NOT_SUPPORTED;
                  AppLog.write("TTS_INIT status=" + status + " ready=" + ttsReady + " langRes=" + res, null);
                  tts.setOnUtteranceProgressListener(
                      new UtteranceProgressListener() {
                        @Override
                        public void onStart(String utteranceId) {}

                        @Override
                        public void onDone(String utteranceId) {
                          scheduleAutoHide(4500);
                        }

                        @Override
                        public void onError(String utteranceId) {
                          scheduleAutoHide(4500);
                        }
                      });
                }
              });
    } catch (Throwable t) {
      AppLog.write("TTS_INIT_ERR " + t.getMessage(), t);
    }
  }

  private boolean hasMicPermission() {
    return Build.VERSION.SDK_INT < 23
        || checkSelfPermission(Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED;
  }

  private synchronized void restartKwsLoop() {
    stopKwsLoop();
    startKwsLoopIfNeeded();
    ensureForeground();
  }

  private synchronized void startKwsLoopIfNeeded() {
    if (running) return;
    if (!VoiceAssistantConfig.isEnabled(prefs)
        || !VoiceAssistantConfig.isWakeWordEnabled(prefs)
        || !WakeWordEngine.isModelReady(this)
        || !hasMicPermission()) {
      return;
    }
    running = true;
    kwsPaused = false;
    kwsThread = new Thread(this::kwsWorkerLoop, "va-kws-loop");
    kwsThread.start();
  }

  private synchronized void stopKwsLoop() {
    running = false;
    if (kwsThread != null) {
      kwsThread.interrupt();
      try {
        kwsThread.join(600);
      } catch (InterruptedException ignored) {
      }
      kwsThread = null;
    }
    kws.release();
  }

  private void kwsWorkerLoop() {
    if (!kws.init(this, prefs)) {
      running = false;
      return;
    }
    int sampleRate = 16000;
    int minBuf =
        AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
    int bufSize = Math.max(minBuf, sampleRate / 5 * 2);
    short[] chunk = new short[1600]; // 100ms per read

    while (running) {
      if (kwsPaused) {
        try {
          Thread.sleep(120);
        } catch (InterruptedException e) {
          break;
        }
        continue;
      }
      AudioRecord recorder = null;
      try {
        recorder =
            new AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufSize);
        if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
          Thread.sleep(1000);
          continue;
        }
        recorder.startRecording();
        while (running && !kwsPaused) {
          int read = recorder.read(chunk, 0, chunk.length);
          if (read > 0) {
            String hit = kws.acceptAudio(chunk, read);
            if (!hit.isEmpty()) {
              AppLog.write("KWS_TRIGGERED keyword=" + hit, null);
              kwsPaused = true;
              main.post(() -> startVoiceSession("已唤醒: " + hit));
              break;
            }
          }
        }
      } catch (InterruptedException e) {
        break;
      } catch (Throwable t) {
        AppLog.write("KWS_REC_ERR " + t.getMessage(), t);
        try {
          Thread.sleep(1000);
        } catch (InterruptedException e) {
          break;
        }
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
      }
    }
    kws.release();
  }

  private void startVoiceSession(String reason) {
    main.removeCallbacks(autoHideTask);
    kwsPaused = true;
    offlineTts.stop();
    if (tts != null) {
      try {
        tts.stop();
      } catch (Throwable ignored) {
      }
    }
    if (!hasMicPermission()) {
      publishState(true, "缺少麦克风权限", "", "", "请在桌面或设置中授予录音权限");
      scheduleAutoHide(3500);
      return;
    }

    playWakeBeep();
    lastUser = "";
    lastTool = "";
    lastReply = "";
    publishState(true, "聆听中… (" + reason + ")", "", "", "");

    // Wait 320ms so wake beep finishes cleanly before AudioRecord samples noise floor.
    main.postDelayed(this::beginSpeechRecognition, 320);
  }

  private void beginSpeechRecognition() {
    if (OfflineAsrEngine.isModelReady(this)) {
      agentPool.execute(this::recordAndRecognizeOffline);
      return;
    }
    if (!SpeechRecognizer.isRecognitionAvailable(this)) {
      publishState(
          true,
          "未安装语音识别引擎",
          "",
          "",
          "当前系统无内置语音识别服务，请在「设置 -> 语音助手与 MCP」下载离线语音识别模型 (~74MB)");
      scheduleAutoHide(5000);
      return;
    }
    if (recognizer != null) {
      try {
        recognizer.destroy();
      } catch (Throwable ignored) {
      }
    }
    recognizer = SpeechRecognizer.createSpeechRecognizer(this);
    recognizer.setRecognitionListener(
        new RecognitionListener() {
          @Override
          public void onReadyForSpeech(Bundle params) {
            publishState(true, "请说话…", lastUser, lastTool, lastReply);
          }

          @Override
          public void onBeginningOfSpeech() {}

          @Override
          public void onRmsChanged(float rmsdB) {}

          @Override
          public void onBufferReceived(byte[] buffer) {}

          @Override
          public void onEndOfSpeech() {
            publishState(true, "识别中…", lastUser, lastTool, lastReply);
          }

          @Override
          public void onError(int error) {
            AppLog.write("ASR_ERROR code=" + error, null);
            publishState(true, "未听清 (" + error + ")", lastUser, "", "请重试或点击继续对话");
            scheduleAutoHide(2800);
          }

          @Override
          public void onResults(Bundle results) {
            ArrayList<String> list =
                results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
            String text = (list != null && !list.isEmpty()) ? list.get(0).trim() : "";
            if (text.isEmpty()) {
              publishState(true, "未识别到内容", "", "", "");
              scheduleAutoHide(2500);
              return;
            }
            processUserQuery(text);
          }

          @Override
          public void onPartialResults(Bundle partialResults) {
            ArrayList<String> list =
                partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
            if (list != null && !list.isEmpty()) {
              lastUser = list.get(0);
              publishState(true, "聆听中…", lastUser, lastTool, lastReply);
            }
          }

          @Override
          public void onEvent(int eventType, Bundle params) {}
        });

    Intent in = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
    in.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
    in.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN");
    in.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
    in.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
    recognizer.startListening(in);
  }

  private void recordAndRecognizeOffline() {
    if (!offlineAsr.ensureInit(this)) {
      main.post(
          () -> {
            publishState(true, "识别引擎初始化失败", "", "", "请检查离线识别模型文件是否完整");
            scheduleAutoHide(3500);
          });
      return;
    }

    int sampleRate = 16000;
    int minBuf =
        AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
    int bufSize = Math.max(minBuf, sampleRate / 5 * 2);
    short[] chunk = new short[1600]; // 100ms

    java.io.ByteArrayOutputStream pcmOut = new java.io.ByteArrayOutputStream();
    AudioRecord recorder = null;
    try {
      recorder =
          new AudioRecord(
              MediaRecorder.AudioSource.VOICE_RECOGNITION,
              sampleRate,
              AudioFormat.CHANNEL_IN_MONO,
              AudioFormat.ENCODING_PCM_16BIT,
              bufSize);
      if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
        main.post(
            () -> {
              publishState(true, "麦克风打开失败", "", "", "请检查录音权限或占用情况");
              scheduleAutoHide(3000);
            });
        return;
      }
      recorder.startRecording();
      main.post(() -> publishState(true, "请说话…（离线识别）", "", "", ""));

      boolean speechStarted = false;
      int silentChunks = 0;
      int totalChunks = 0;
      double noiseFloor = 240.0;

      while (totalChunks < 90) { // max 9 seconds
        int read = recorder.read(chunk, 0, chunk.length);
        if (read <= 0) continue;
        totalChunks++;

        double sumSq = 0;
        for (int i = 0; i < read; i++) {
          sumSq += chunk[i] * (double) chunk[i];
          pcmOut.write(chunk[i] & 0xff);
          pcmOut.write((chunk[i] >> 8) & 0xff);
        }
        double rms = Math.sqrt(sumSq / read);
        if (!speechStarted && totalChunks <= 3) {
          noiseFloor = Math.max(150.0, Math.min(600.0, (noiseFloor + rms) * 0.5));
        }
        double threshold = Math.max(280.0, noiseFloor * 1.8);

        if (rms >= threshold) {
          if (!speechStarted) {
            speechStarted = true;
            main.post(() -> publishState(true, "正在听你说…", "", "", ""));
          }
          silentChunks = 0;
        } else if (speechStarted) {
          silentChunks++;
          if (silentChunks >= 9) break; // ~0.9s silence after speech
        } else if (totalChunks >= 45) { // ~4.5s waiting for speech start
          break;
        }
      }

      if (!speechStarted) {
        AppLog.write("ASR_NO_SPEECH noiseFloor=" + (int) noiseFloor, null);
        main.post(
            () -> {
              publishState(true, "未检测到说话", "", "", "请再试一次");
              scheduleAutoHide(2500);
            });
        return;
      }

      byte[] bytes = pcmOut.toByteArray();
      float[] samples = new float[bytes.length / 2];
      for (int i = 0; i < samples.length; i++) {
        short s = (short) ((bytes[i * 2] & 0xff) | ((bytes[i * 2 + 1] & 0xff) << 8));
        samples[i] = s / 32768.0f;
      }

      main.post(() -> publishState(true, "离线识别中…", "", "", ""));
      long t0 = android.os.SystemClock.elapsedRealtime();
      final String text = offlineAsr.recognize(samples, sampleRate);
      long asrMs = android.os.SystemClock.elapsedRealtime() - t0;
      AppLog.write("ASR_RESULT ms=" + asrMs + " text=" + text, null);
      if (text.isEmpty()) {
        main.post(
            () -> {
              publishState(true, "未听清", "", "", "请再说一次");
              scheduleAutoHide(2500);
            });
        return;
      }
      main.post(() -> processUserQuery(text));
    } catch (Throwable t) {
      AppLog.write("OFFLINE_ASR_ERR " + t.getMessage(), t);
      main.post(
          () -> {
            publishState(true, "识别异常", "", "", t.getMessage());
            scheduleAutoHide(3500);
          });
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
    }
  }

  private void processUserQuery(String text) {
    main.removeCallbacks(autoHideTask);
    kwsPaused = true;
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
      ttsPool.execute(
          () -> {
            offlineTts.speakBlocking(VoiceAssistantService.this, text);
            scheduleAutoHide(3500);
          });
      return;
    }
    if (!ttsReady || tts == null) {
      scheduleAutoHide(4500);
      return;
    }
    main.post(
        () -> {
          try {
            Bundle params = new Bundle();
            params.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC);
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, params, "va_reply_" + System.currentTimeMillis());
          } catch (Throwable t) {
            scheduleAutoHide(4500);
          }
        });
  }

  private void playWakeBeep() {
    try {
      ToneGenerator tg = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 75);
      tg.startTone(ToneGenerator.TONE_PROP_ACK, 140);
      main.postDelayed(tg::release, 250);
    } catch (Throwable ignored) {
    }
  }

  private void scheduleAutoHide(long delayMs) {
    main.removeCallbacks(autoHideTask);
    main.postDelayed(autoHideTask, delayMs);
  }

  private void hideUiAndResumeKws() {
    main.removeCallbacks(autoHideTask);
    publishState(false, "", "", "", "");
    kws.reset();
    kwsPaused = false;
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
