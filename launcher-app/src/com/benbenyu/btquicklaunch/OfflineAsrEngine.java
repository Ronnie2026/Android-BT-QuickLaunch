package com.benbenyu.btquicklaunch;

import android.content.Context;
import com.k2fsa.sherpa.onnx.OfflineModelConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizer;
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OfflineRecognizerResult;
import com.k2fsa.sherpa.onnx.OfflineStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Offline speech-to-text (ASR) engine backed by sherpa-onnx Paraformer-zh-small, eliminating
 * dependency on Google/system SpeechRecognizer services.
 */
final class OfflineAsrEngine {
  static final String MODEL_URL =
      "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/"
          + "sherpa-onnx-paraformer-zh-small-2024-03-09.tar.bz2";

  interface ProgressCallback {
    void onProgress(String status);
  }

  private OfflineRecognizer recognizer;

  static File modelDir(Context c) {
    return new File(c.getFilesDir(), "asr-model");
  }

  static boolean isModelReady(Context c) {
    File dir = modelDir(c);
    if (findModelFile(dir) == null || !new File(dir, "tokens.txt").isFile()) {
      BundledVoiceAssets.ensureExtracted(c, "asr", dir);
    }
    return findModelFile(dir) != null && new File(dir, "tokens.txt").isFile();
  }

  synchronized boolean ensureInit(Context c) {
    if (recognizer != null) return true;
    if (!isModelReady(c)) return false;
    try {
      File dir = modelDir(c);
      File model = findModelFile(dir);
      File tokens = new File(dir, "tokens.txt");

      OfflineRecognizerConfig config = new OfflineRecognizerConfig();
      OfflineModelConfig modelCfg = config.getModelConfig();
      modelCfg.getParaformer().setModel(model.getAbsolutePath());
      modelCfg.setTokens(tokens.getAbsolutePath());
      modelCfg.setNumThreads(2);
      modelCfg.setProvider("cpu");
      modelCfg.setModelType("paraformer");
      modelCfg.setDebug(false);

      recognizer = new OfflineRecognizer(null, config);
      AppLog.write("ASR_INIT ok model=" + model.getName(), null);
      return true;
    } catch (Throwable t) {
      AppLog.write("ASR_INIT_ERR " + t.getMessage(), t);
      release();
      return false;
    }
  }

  synchronized String recognize(float[] samples, int sampleRate) {
    if (recognizer == null || samples == null || samples.length == 0) return "";
    OfflineStream stream = null;
    try {
      stream = recognizer.createStream();
      stream.acceptWaveform(samples, sampleRate);
      recognizer.decode(stream);
      OfflineRecognizerResult res = recognizer.getResult(stream);
      return res != null && res.getText() != null ? res.getText().trim() : "";
    } catch (Throwable t) {
      AppLog.write("ASR_DECODE_ERR " + t.getMessage(), t);
      return "";
    } finally {
      if (stream != null) {
        try {
          stream.release();
        } catch (Throwable ignored) {
        }
      }
    }
  }

  synchronized void release() {
    if (recognizer != null) {
      try {
        recognizer.release();
      } catch (Throwable ignored) {
      }
      recognizer = null;
    }
  }

  static void downloadAndInstallModel(Context c, ProgressCallback cb) throws Exception {
    File cacheArchive = new File(c.getCacheDir(), "asr-model.tar.bz2");
    File unpackTmp = new File(c.getCacheDir(), "asr-unpack");
    deleteRecursive(unpackTmp);
    unpackTmp.mkdirs();

    if (cb != null) cb.onProgress("正在下载离线语音识别模型 (~74MB)…");
    HttpURLConnection conn = (HttpURLConnection) new URL(MODEL_URL).openConnection();
    conn.setConnectTimeout(15000);
    conn.setReadTimeout(120000);
    conn.setInstanceFollowRedirects(true);
    int code = conn.getResponseCode();
    if (code < 200 || code >= 300) {
      conn.disconnect();
      throw new IOException("下载失败 HTTP " + code);
    }
    try (InputStream in = conn.getInputStream();
        FileOutputStream out = new FileOutputStream(cacheArchive)) {
      byte[] buf = new byte[16384];
      int n;
      long total = 0;
      while ((n = in.read(buf)) != -1) {
        out.write(buf, 0, n);
        total += n;
        if (cb != null && total % (2 * 1024 * 1024) < 16384) {
          cb.onProgress("已下载 " + (total / 1024 / 1024) + " MB…");
        }
      }
    } finally {
      conn.disconnect();
    }

    if (cb != null) cb.onProgress("正在解压模型文件…");
    String cmd =
        "tar -xjf '"
            + cacheArchive.getAbsolutePath()
            + "' -C '"
            + unpackTmp.getAbsolutePath()
            + "' || busybox tar -xjf '"
            + cacheArchive.getAbsolutePath()
            + "' -C '"
            + unpackTmp.getAbsolutePath()
            + "'";
    Process p = new ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start();
    int exit = p.waitFor();
    if (exit != 0) {
      Process su = new ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start();
      exit = su.waitFor();
    }
    if (exit != 0) {
      throw new IOException("解压失败 (exit=" + exit + ")");
    }

    File targetDir = modelDir(c);
    deleteRecursive(targetDir);
    targetDir.mkdirs();
    copyModelFilesRecursive(unpackTmp, targetDir);
    cacheArchive.delete();
    deleteRecursive(unpackTmp);

    if (!isModelReady(c)) {
      throw new IOException("解压完成但未找到完整的 onnx/tokens 模型文件");
    }
    if (cb != null) cb.onProgress("离线识别模型安装完成");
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

  private static void copyModelFilesRecursive(File src, File dstDir) throws IOException {
    File[] children = src.listFiles();
    if (children == null) return;
    for (File f : children) {
      if (f.isDirectory()) {
        copyModelFilesRecursive(f, dstDir);
      } else {
        String name = f.getName();
        if (name.endsWith(".onnx") || name.equals("tokens.txt")) {
          try (FileInputStream in = new FileInputStream(f);
              FileOutputStream out = new FileOutputStream(new File(dstDir, name))) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
          }
        }
      }
    }
  }

  private static void deleteRecursive(File f) {
    if (f == null || !f.exists()) return;
    if (f.isDirectory()) {
      File[] children = f.listFiles();
      if (children != null) {
        for (File c : children) deleteRecursive(c);
      }
    }
    f.delete();
  }
}
