package com.benbenyu.btquicklaunch;

import android.content.Context;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Personal wake-word template matcher using 16-band Log-Mel spectral features and constrained DTW
 * (Dynamic Time Warping) so users can record their own voice wake words with high personal
 * accuracy regardless of speaking speed or volume.
 */
final class VoiceprintWakeEngine {
  private static final int SAMPLE_RATE = 16000;
  private static final int FFT_SIZE = 512;
  private static final int HOP_SIZE = 256; // 16ms hop
  private static final int NUM_BANDS = 16;
  private static final double MIN_HZ = 120.0;
  private static final double MAX_HZ = 6800.0;

  private static final double[][] MEL_FILTERS = buildMelFilterBank();

  static final class Template {
    final String label;
    final float[][] frames; // [T][NUM_BANDS]

    Template(String label, float[][] frames) {
      this.label = label;
      this.frames = frames;
    }
  }

  private final List<Template> templates = new ArrayList<>();

  static File templateFile(Context c) {
    return new File(c.getFilesDir(), "personal_wake_templates.json");
  }

  synchronized int load(Context c) {
    templates.clear();
    File f = templateFile(c);
    if (!f.isFile()) return 0;
    try (FileInputStream in = new FileInputStream(f)) {
      byte[] buf = new byte[(int) f.length()];
      int read = 0;
      while (read < buf.length) {
        int n = in.read(buf, read, buf.length - read);
        if (n < 0) break;
        read += n;
      }
      JSONArray arr = new JSONArray(new String(buf, 0, read, StandardCharsets.UTF_8));
      for (int i = 0; i < arr.length(); i++) {
        JSONObject o = arr.optJSONObject(i);
        if (o == null) continue;
        String label = o.optString("label", "个人唤醒词");
        JSONArray fArr = o.optJSONArray("frames");
        if (fArr == null || fArr.length() < 10) continue;
        float[][] frames = new float[fArr.length()][NUM_BANDS];
        for (int t = 0; t < fArr.length(); t++) {
          JSONArray row = fArr.getJSONArray(t);
          for (int b = 0; b < NUM_BANDS; b++) {
            frames[t][b] = (float) row.getDouble(b);
          }
        }
        templates.add(new Template(label, frames));
      }
    } catch (Exception e) {
      AppLog.write("VP_LOAD_ERR " + e.getMessage(), e);
    }
    return templates.size();
  }

  static synchronized int countTemplates(Context c) {
    VoiceprintWakeEngine tmp = new VoiceprintWakeEngine();
    return tmp.load(c);
  }

  static synchronized void clearTemplates(Context c) {
    File f = templateFile(c);
    if (f.exists()) f.delete();
  }

  static synchronized void saveTemplate(Context c, String label, short[] pcm16) throws Exception {
    float[][] feats = extractNormalizedFeatures(pcm16);
    if (feats == null || feats.length < 12) {
      throw new IllegalArgumentException("录音有效语音过短，请再录一次");
    }
    VoiceprintWakeEngine existing = new VoiceprintWakeEngine();
    existing.load(c);
    existing.templates.add(new Template(label == null ? "个人唤醒词" : label, feats));

    JSONArray arr = new JSONArray();
    for (Template tp : existing.templates) {
      JSONObject o = new JSONObject();
      o.put("label", tp.label);
      JSONArray fArr = new JSONArray();
      for (float[] row : tp.frames) {
        JSONArray r = new JSONArray();
        for (float v : row) r.put(Math.round(v * 1000.0) / 1000.0);
        fArr.put(r);
      }
      o.put("frames", fArr);
      arr.put(o);
    }
    try (FileOutputStream fos = new FileOutputStream(templateFile(c))) {
      fos.write(arr.toString().getBytes(StandardCharsets.UTF_8));
    }
  }

  synchronized boolean hasTemplates() {
    return !templates.isEmpty();
  }

  /**
   * Matches a trimmed candidate PCM segment against stored personal wake templates.
   * Returns matched label if normalized DTW distance is below maxDist, otherwise empty string.
   */
  synchronized String match(short[] pcm16, float maxDist) {
    if (templates.isEmpty()) return "";
    float[][] query = extractNormalizedFeatures(pcm16);
    if (query == null || query.length < 12) return "";

    double bestDist = Double.MAX_VALUE;
    String bestLabel = "";
    for (Template tp : templates) {
      // Reject extreme duration mismatch (> 1.8x)
      double ratio = query.length / (double) tp.frames.length;
      if (ratio < 0.52 || ratio > 1.85) continue;
      double d = dtwDistance(query, tp.frames);
      if (d < bestDist) {
        bestDist = d;
        bestLabel = tp.label;
      }
    }
    if (bestDist <= maxDist) {
      AppLog.write(
          "VP_MATCH label="
              + bestLabel
              + " dist="
              + String.format(java.util.Locale.ROOT, "%.3f", bestDist),
          null);
      return bestLabel;
    }
    return "";
  }

  static short[] trimSilence(short[] pcm) {
    if (pcm == null || pcm.length < 1600) return new short[0];
    int win = 320; // 20ms
    int nFrames = pcm.length / win;
    double[] rms = new double[nFrames];
    double maxRms = 0;
    for (int f = 0; f < nFrames; f++) {
      double sum = 0;
      int base = f * win;
      for (int i = 0; i < win; i++) {
        double s = pcm[base + i];
        sum += s * s;
      }
      rms[f] = Math.sqrt(sum / win);
      if (rms[f] > maxRms) maxRms = rms[f];
    }
    if (maxRms < 60.0) return new short[0];
    double thresh = Math.max(45.0, maxRms * 0.16);
    int start = -1;
    int end = -1;
    for (int f = 0; f < nFrames; f++) {
      if (rms[f] >= thresh) {
        if (start < 0) start = f;
        end = f;
      }
    }
    if (start < 0 || end - start < 6) return new short[0];
    int sIdx = Math.max(0, (start - 1) * win);
    int eIdx = Math.min(pcm.length, (end + 2) * win);
    short[] trimmed = new short[eIdx - sIdx];
    System.arraycopy(pcm, sIdx, trimmed, 0, trimmed.length);
    return trimmed;
  }

  static float[][] extractNormalizedFeatures(short[] rawPcm) {
    short[] pcm = trimSilence(rawPcm);
    if (pcm.length < FFT_SIZE) return null;
    int numFrames = (pcm.length - FFT_SIZE) / HOP_SIZE + 1;
    if (numFrames < 8 || numFrames > 220) return null;

    float[][] feats = new float[numFrames][NUM_BANDS];
    double[] real = new double[FFT_SIZE];
    double[] imag = new double[FFT_SIZE];

    for (int f = 0; f < numFrames; f++) {
      int offset = f * HOP_SIZE;
      for (int i = 0; i < FFT_SIZE; i++) {
        double hann = 0.5 * (1.0 - Math.cos(2.0 * Math.PI * i / (FFT_SIZE - 1)));
        real[i] = (pcm[offset + i] / 32768.0) * hann;
        imag[i] = 0.0;
      }
      fft(real, imag);
      int half = FFT_SIZE / 2 + 1;
      for (int b = 0; b < NUM_BANDS; b++) {
        double energy = 0.0;
        double[] filter = MEL_FILTERS[b];
        for (int k = 1; k < half; k++) {
          if (filter[k] == 0.0) continue;
          double magSq = real[k] * real[k] + imag[k] * imag[k];
          energy += magSq * filter[k];
        }
        feats[f][b] = (float) Math.log1p(energy * 100.0);
      }
    }

    // Utterance-level CMVN (mean=0, std=1 per band) for volume/channel invariance
    for (int b = 0; b < NUM_BANDS; b++) {
      double sum = 0.0;
      for (int f = 0; f < numFrames; f++) sum += feats[f][b];
      double mean = sum / numFrames;
      double varSum = 0.0;
      for (int f = 0; f < numFrames; f++) {
        double d = feats[f][b] - mean;
        varSum += d * d;
      }
      double std = Math.sqrt(varSum / numFrames) + 1e-5;
      for (int f = 0; f < numFrames; f++) {
        feats[f][b] = (float) ((feats[f][b] - mean) / std);
      }
    }
    return feats;
  }

  static double dtwDistance(float[][] a, float[][] b) {
    int n = a.length;
    int m = b.length;
    int band = Math.max(12, Math.abs(n - m) + Math.max(n, m) / 4);
    double[][] dp = new double[n + 1][m + 1];
    for (int i = 0; i <= n; i++) {
      for (int j = 0; j <= m; j++) dp[i][j] = 1e9;
    }
    dp[0][0] = 0.0;
    for (int i = 1; i <= n; i++) {
      int jStart = Math.max(1, i * m / n - band);
      int jEnd = Math.min(m, i * m / n + band);
      for (int j = jStart; j <= jEnd; j++) {
        double cost = frameDist(a[i - 1], b[j - 1]);
        double prev = Math.min(dp[i - 1][j], Math.min(dp[i][j - 1], dp[i - 1][j - 1]));
        dp[i][j] = cost + prev;
      }
    }
    return dp[n][m] / (n + m);
  }

  private static double frameDist(float[] x, float[] y) {
    double sum = 0.0;
    for (int i = 0; i < NUM_BANDS; i++) {
      double d = x[i] - y[i];
      sum += d * d;
    }
    return Math.sqrt(sum / NUM_BANDS);
  }

  private static void fft(double[] real, double[] imag) {
    int n = real.length;
    for (int i = 1, j = 0; i < n; i++) {
      int bit = n >> 1;
      for (; (j & bit) != 0; bit >>= 1) j ^= bit;
      j ^= bit;
      if (i < j) {
        double tr = real[i];
        real[i] = real[j];
        real[j] = tr;
        double ti = imag[i];
        imag[i] = imag[j];
        imag[j] = ti;
      }
    }
    for (int len = 2; len <= n; len <<= 1) {
      double ang = -2.0 * Math.PI / len;
      double wlenR = Math.cos(ang);
      double wlenI = Math.sin(ang);
      for (int i = 0; i < n; i += len) {
        double wR = 1.0;
        double wI = 0.0;
        for (int j = 0; j < len / 2; j++) {
          int u = i + j;
          int v = u + len / 2;
          double vr = real[v] * wR - imag[v] * wI;
          double vi = real[v] * wI + imag[v] * wR;
          real[v] = real[u] - vr;
          imag[v] = imag[u] - vi;
          real[u] += vr;
          imag[u] += vi;
          double nextR = wR * wlenR - wI * wlenI;
          wI = wR * wlenI + wI * wlenR;
          wR = nextR;
        }
      }
    }
  }

  private static double[][] buildMelFilterBank() {
    int half = FFT_SIZE / 2 + 1;
    double[][] bank = new double[NUM_BANDS][half];
    double minMel = hzToMel(MIN_HZ);
    double maxMel = hzToMel(MAX_HZ);
    double[] binFreqs = new double[NUM_BANDS + 2];
    for (int i = 0; i < binFreqs.length; i++) {
      double mel = minMel + (maxMel - minMel) * i / (NUM_BANDS + 1);
      binFreqs[i] = melToHz(mel);
    }
    for (int b = 0; b < NUM_BANDS; b++) {
      double left = binFreqs[b];
      double center = binFreqs[b + 1];
      double right = binFreqs[b + 2];
      for (int k = 0; k < half; k++) {
        double hz = k * (SAMPLE_RATE / (double) FFT_SIZE);
        if (hz >= left && hz <= center) {
          bank[b][k] = (hz - left) / Math.max(1e-6, center - left);
        } else if (hz > center && hz <= right) {
          bank[b][k] = (right - hz) / Math.max(1e-6, right - center);
        }
      }
    }
    return bank;
  }

  private static double hzToMel(double hz) {
    return 2595.0 * Math.log10(1.0 + hz / 700.0);
  }

  private static double melToHz(double mel) {
    return 700.0 * (Math.pow(10.0, mel / 2595.0) - 1.0);
  }
}
