package com.benbenyu.btquicklaunch;

import android.content.Context;
import android.content.SharedPreferences;
import com.k2fsa.sherpa.onnx.KeywordSpotter;
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig;
import com.k2fsa.sherpa.onnx.KeywordSpotterResult;
import com.k2fsa.sherpa.onnx.OnlineModelConfig;
import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Offline wake-word (keyword spotting) engine backed by sherpa-onnx Zipformer KWS model.
 */
final class WakeWordEngine {
  static final String MODEL_URL =
      "https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/"
          + "sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01-mobile.tar.bz2";

  static final String DEFAULT_KEYWORDS_TEXT =
      "n ǐ h ǎo d òu b āo @你好豆包\n"
          + "x iǎo zh ù sh ǒu @小助手\n"
          + "n ǐ h ǎo x iǎo zh ì @你好小智";

  interface ProgressCallback {
    void onProgress(String status);
  }

  private KeywordSpotter spotter;
  private OnlineStream stream;

  static File modelDir(Context c) {
    return new File(c.getFilesDir(), "kws-model");
  }

  static boolean isModelReady(Context c) {
    File dir = modelDir(c);
    if (!hasModelFiles(dir)) {
      BundledVoiceAssets.ensureExtracted(c, "kws", dir);
    }
    return hasModelFiles(dir);
  }

  private static boolean hasModelFiles(File dir) {
    return findFile(dir, "encoder", ".onnx") != null
        && findFile(dir, "decoder", ".onnx") != null
        && findFile(dir, "joiner", ".onnx") != null
        && new File(dir, "tokens.txt").isFile();
  }

  synchronized boolean init(Context c, SharedPreferences p) {
    release();
    if (!isModelReady(c)) return false;
    try {
      File dir = modelDir(c);
      File encoder = findFile(dir, "encoder", ".onnx");
      File decoder = findFile(dir, "decoder", ".onnx");
      File joiner = findFile(dir, "joiner", ".onnx");
      File tokens = new File(dir, "tokens.txt");
      File keywords = ensureKeywordsFile(c, p);

      KeywordSpotterConfig config = new KeywordSpotterConfig();
      OnlineModelConfig modelCfg = config.getModelConfig();
      OnlineTransducerModelConfig transducer = modelCfg.getTransducer();
      transducer.setEncoder(encoder.getAbsolutePath());
      transducer.setDecoder(decoder.getAbsolutePath());
      transducer.setJoiner(joiner.getAbsolutePath());
      modelCfg.setTokens(tokens.getAbsolutePath());
      modelCfg.setNumThreads(2);
      modelCfg.setProvider("cpu");
      modelCfg.setDebug(false);

      config.setKeywordsFile(keywords.getAbsolutePath());
      config.setKeywordsThreshold(VoiceAssistantConfig.getKwsThreshold(p));
      config.setKeywordsScore(1.5f);
      config.setMaxActivePaths(4);

      spotter = new KeywordSpotter(null, config);
      stream = spotter.createStream("");
      AppLog.write("KWS_INIT ok threshold=" + config.getKeywordsThreshold(), null);
      return true;
    } catch (Throwable t) {
      AppLog.write("KWS_INIT_ERR " + t.getMessage(), t);
      release();
      return false;
    }
  }

  synchronized String acceptAudio(short[] pcm16, int count) {
    if (spotter == null || stream == null || count <= 0) return "";
    float[] samples = new float[count];
    for (int i = 0; i < count; i++) {
      samples[i] = pcm16[i] / 32768.0f;
    }
    stream.acceptWaveform(samples, 16000);
    while (spotter.isReady(stream)) {
      spotter.decode(stream);
    }
    KeywordSpotterResult res = spotter.getResult(stream);
    if (res != null && res.getKeyword() != null && !res.getKeyword().trim().isEmpty()) {
      String hit = res.getKeyword().trim();
      spotter.reset(stream);
      return hit;
    }
    return "";
  }

  synchronized void reset() {
    if (spotter != null && stream != null) {
      try {
        spotter.reset(stream);
      } catch (Throwable ignored) {
      }
    }
  }

  synchronized void release() {
    if (stream != null) {
      try {
        stream.release();
      } catch (Throwable ignored) {
      }
      stream = null;
    }
    if (spotter != null) {
      try {
        spotter.release();
      } catch (Throwable ignored) {
      }
      spotter = null;
    }
  }

  static File ensureKeywordsFile(Context c, SharedPreferences p) throws IOException {
    File dir = modelDir(c);
    if (!dir.exists()) dir.mkdirs();
    File kwFile = new File(dir, "keywords.txt");
    String raw = p.getString(VoiceAssistantConfig.PREF_WAKE_WORDS, "").trim();
    String candidate = raw.isEmpty() || !raw.contains(" ") ? DEFAULT_KEYWORDS_TEXT : raw;
    java.util.Set<String> validTokens = loadValidTokens(new File(dir, "tokens.txt"));
    StringBuilder filtered = new StringBuilder();
    for (String line : candidate.split("\n")) {
      String trimmed = line.trim();
      if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
      if (isValidKeywordLine(trimmed, validTokens)) {
        filtered.append(trimmed).append('\n');
      } else {
        AppLog.write("KWS_SKIP_INVALID_LINE " + trimmed, null);
      }
    }
    if (filtered.length() == 0) {
      filtered.append(DEFAULT_KEYWORDS_TEXT).append('\n');
    }
    try (FileOutputStream fos = new FileOutputStream(kwFile)) {
      fos.write(filtered.toString().getBytes(StandardCharsets.UTF_8));
    }
    return kwFile;
  }

  private static java.util.Set<String> loadValidTokens(File tokensFile) {
    java.util.Set<String> set = new java.util.HashSet<>();
    if (!tokensFile.isFile()) return set;
    try (java.io.BufferedReader br =
        new java.io.BufferedReader(
            new java.io.InputStreamReader(new FileInputStream(tokensFile), StandardCharsets.UTF_8))) {
      String line;
      while ((line = br.readLine()) != null) {
        String t = line.trim();
        if (t.isEmpty()) continue;
        int sp = t.indexOf(' ');
        set.add(sp > 0 ? t.substring(0, sp) : t);
      }
    } catch (Exception ignored) {
    }
    return set;
  }

  private static boolean isValidKeywordLine(String line, java.util.Set<String> validTokens) {
    if (validTokens.isEmpty()) return true;
    int at = line.indexOf('@');
    String body = (at >= 0 ? line.substring(0, at) : line).trim();
    if (body.isEmpty()) return false;
    for (String tok : body.split("\\s+")) {
      if (!validTokens.contains(tok)) return false;
    }
    return true;
  }

  static void downloadAndInstallModel(Context c, ProgressCallback cb) throws Exception {
    File cacheArchive = new File(c.getCacheDir(), "kws-model.tar.bz2");
    File unpackTmp = new File(c.getCacheDir(), "kws-unpack");
    deleteRecursive(unpackTmp);
    unpackTmp.mkdirs();

    if (cb != null) cb.onProgress("正在下载中文唤醒词模型 (~14MB)…");
    HttpURLConnection conn = (HttpURLConnection) new URL(MODEL_URL).openConnection();
    conn.setConnectTimeout(15000);
    conn.setReadTimeout(60000);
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
        if (cb != null && total % (512 * 1024) < 16384) {
          cb.onProgress("已下载 " + (total / 1024 / 1024) + " MB…");
        }
      }
    } finally {
      conn.disconnect();
    }

    if (cb != null) cb.onProgress("正在解压模型文件…");
    int exit = runTarExtract(cacheArchive.getAbsolutePath(), unpackTmp.getAbsolutePath());
    if (exit != 0) {
      throw new IOException(
          "系统 tar 解压失败 (exit=" + exit + ")，请手动解压后放入 " + modelDir(c).getAbsolutePath());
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
    if (cb != null) cb.onProgress("模型安装完成");
  }

  private static int runTarExtract(String archivePath, String destDir) throws Exception {
    String cmd =
        "tar -xjf '" + archivePath + "' -C '" + destDir + "' || busybox tar -xjf '"
            + archivePath + "' -C '" + destDir + "'";
    Process p = new ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start();
    int code = p.waitFor();
    if (code != 0) {
      Process su =
          new ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start();
      code = su.waitFor();
    }
    return code;
  }

  private static void copyModelFilesRecursive(File src, File dstDir) throws IOException {
    File[] children = src.listFiles();
    if (children == null) return;
    for (File f : children) {
      if (f.isDirectory()) {
        copyModelFilesRecursive(f, dstDir);
      } else {
        String name = f.getName();
        if (name.endsWith(".onnx") || name.equals("tokens.txt") || name.equals("keywords.txt")) {
          copyFile(f, new File(dstDir, name));
        }
      }
    }
  }

  private static void copyFile(File src, File dst) throws IOException {
    try (FileInputStream in = new FileInputStream(src);
        FileOutputStream out = new FileOutputStream(dst)) {
      byte[] buf = new byte[16384];
      int n;
      while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
    }
  }

  private static File findFile(File dir, String contains, String suffix) {
    File[] files = dir.listFiles();
    if (files == null) return null;
    File fallback = null;
    for (File f : files) {
      String n = f.getName();
      if (f.isFile() && n.contains(contains) && n.endsWith(suffix)) {
        if (n.contains("int8")) return f;
        fallback = f;
      }
    }
    return fallback;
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
