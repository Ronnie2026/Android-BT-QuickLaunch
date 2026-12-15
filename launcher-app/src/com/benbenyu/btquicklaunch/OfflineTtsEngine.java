package com.benbenyu.btquicklaunch;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import com.k2fsa.sherpa.onnx.GeneratedAudio;
import com.k2fsa.sherpa.onnx.OfflineTts;
import com.k2fsa.sherpa.onnx.OfflineTtsConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig;
import java.io.File;

/**
 * Offline Chinese TTS engine backed by sherpa-onnx VITS + AudioTrack, eliminating dependency on
 * system TTS engines.
 */
final class OfflineTtsEngine {
  private OfflineTts tts;
  private AudioTrack currentTrack;
  private volatile boolean stopped = false;

  static File modelDir(Context c) {
    return new File(c.getFilesDir(), "tts-model");
  }

  static boolean isModelReady(Context c) {
    File dir = modelDir(c);
    if (!hasModelFiles(dir)) {
      BundledVoiceAssets.ensureExtracted(c, "tts", dir);
    }
    return hasModelFiles(dir);
  }

  private static boolean hasModelFiles(File dir) {
    return findModelFile(dir) != null
        && new File(dir, "tokens.txt").isFile()
        && new File(dir, "lexicon.txt").isFile();
  }

  synchronized boolean ensureInit(Context c) {
    if (tts != null) return true;
    if (!isModelReady(c)) return false;
    try {
      File dir = modelDir(c);
      File model = findModelFile(dir);
      File lexicon = new File(dir, "lexicon.txt");
      File tokens = new File(dir, "tokens.txt");

      OfflineTtsConfig config = new OfflineTtsConfig();
      OfflineTtsModelConfig modelCfg = config.getModel();
      OfflineTtsVitsModelConfig vits = modelCfg.getVits();
      vits.setModel(model.getAbsolutePath());
      vits.setLexicon(lexicon.getAbsolutePath());
      vits.setTokens(tokens.getAbsolutePath());
      modelCfg.setNumThreads(2);
      modelCfg.setProvider("cpu");
      modelCfg.setDebug(false);

      StringBuilder fsts = new StringBuilder();
      for (String name : new String[] {"phone.fst", "date.fst", "number.fst", "rule.fst"}) {
        File f = new File(dir, name);
        if (f.isFile()) {
          if (fsts.length() > 0) fsts.append(',');
          fsts.append(f.getAbsolutePath());
        }
      }
      if (fsts.length() > 0) config.setRuleFsts(fsts.toString());

      tts = new OfflineTts(null, config);
      AppLog.write("OFFLINE_TTS_INIT ok model=" + model.getName(), null);
      return true;
    } catch (Throwable t) {
      AppLog.write("OFFLINE_TTS_INIT_ERR " + t.getMessage(), t);
      release();
      return false;
    }
  }

  void speakBlocking(Context c, String text) {
    if (text == null || text.trim().isEmpty()) return;
    if (!ensureInit(c)) return;
    stopped = false;
    try {
      GeneratedAudio audio = tts.generate(text.trim(), 66, 1.05f);
      if (stopped || audio == null || audio.getSamples() == null || audio.getSamples().length == 0) {
        return;
      }
      float[] samples = audio.getSamples();
      int sr = audio.getSampleRate();
      short[] pcm = new short[samples.length];
      for (int i = 0; i < samples.length; i++) {
        float v = Math.max(-1f, Math.min(1f, samples[i]));
        pcm[i] = (short) (v * 32767f);
      }

      int minBuf =
          AudioTrack.getMinBufferSize(
              sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
      AudioTrack track =
          new AudioTrack.Builder()
              .setAudioAttributes(
                  new AudioAttributes.Builder()
                      .setUsage(AudioAttributes.USAGE_MEDIA)
                      .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                      .build())
              .setAudioFormat(
                  new AudioFormat.Builder()
                      .setSampleRate(sr)
                      .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                      .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                      .build())
              .setBufferSizeInBytes(Math.max(minBuf, pcm.length * 2))
              .setTransferMode(AudioTrack.MODE_STATIC)
              .build();
      synchronized (this) {
        currentTrack = track;
      }
      track.write(pcm, 0, pcm.length);
      if (!stopped) {
        track.play();
        long durationMs = (long) (pcm.length * 1000.0 / sr) + 150L;
        long deadline = System.currentTimeMillis() + durationMs;
        while (!stopped && System.currentTimeMillis() < deadline) {
          Thread.sleep(60);
        }
      }
      try {
        track.stop();
      } catch (Throwable ignored) {
      }
      track.release();
      synchronized (this) {
        if (currentTrack == track) currentTrack = null;
      }
    } catch (Throwable t) {
      AppLog.write("OFFLINE_TTS_PLAY_ERR " + t.getMessage(), t);
    }
  }

  synchronized void stop() {
    stopped = true;
    if (currentTrack != null) {
      try {
        currentTrack.stop();
      } catch (Throwable ignored) {
      }
      try {
        currentTrack.release();
      } catch (Throwable ignored) {
      }
      currentTrack = null;
    }
  }

  synchronized void release() {
    stop();
    if (tts != null) {
      try {
        tts.release();
      } catch (Throwable ignored) {
      }
      tts = null;
    }
  }

  private static File findModelFile(File dir) {
    File[] files = dir.listFiles();
    if (files == null) return null;
    File fallback = null;
    for (File f : files) {
      String n = f.getName();
      if (f.isFile() && n.endsWith(".onnx")) {
        if (n.contains("int8")) return f;
        fallback = f;
      }
    }
    return fallback;
  }
}
