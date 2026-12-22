package com.benbenyu.btquicklaunch;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.RandomAccessFile;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Zero-dependency structured JSONL logger (Schema v1).
 *
 * <p>Writes UTF-8 JSONL files under {@code <baseDir>/<stream>/yyyy-MM-dd.jsonl} so that a root
 * collector or Tailscale puller can mirror them to {@code /data/adb/telemetry/<stream>/} and ingest
 * them idempotently into SQLite.
 *
 * <p>Copy this single class into other Android apps and pass a unique {@code appId} to {@link
 * #init(File, String, String, String)}.
 */
final class TelemetryLog {
  static final int SCHEMA_VERSION = 1;
  static final long MAX_FILE_BYTES = 2L * 1024 * 1024;
  static final long KEEP_TAIL_BYTES = 1024 * 1024;
  static final long RETENTION_DAYS = 7L;
  static final int MAX_STACK_CHARS = 2000;

  private static File baseDir;
  private static String deviceId = "unknown";
  private static String appId = "btquicklaunch";
  private static String appVersion = "0.0.0";

  private TelemetryLog() {}

  static synchronized void init(File dir, String devId, String app, String ver) {
    baseDir = dir;
    deviceId = nonEmpty(devId, "unknown");
    appId = sanitizeStream(nonEmpty(app, "app"));
    appVersion = nonEmpty(ver, "0.0.0");
    if (baseDir != null) {
      baseDir.mkdirs();
    }
  }

  static void info(String type, String event, Map<String, Object> data) {
    write(appId, "INFO", type, event, null, "ok", null, data);
  }

  static void warn(String type, String event, String status, Map<String, Object> data) {
    write(appId, "WARN", type, event, null, status, null, data);
  }

  static void metric(String stream, String event, Map<String, Object> data) {
    write(stream, "INFO", "metric", event, null, "ok", null, data);
  }

  static void error(String type, String event, Throwable err, Map<String, Object> data) {
    Map<String, Object> payload =
        data == null ? new LinkedHashMap<String, Object>() : new LinkedHashMap<String, Object>(data);
    if (err != null) {
      payload.put("error_class", err.getClass().getSimpleName());
      String msg = err.getMessage();
      if (msg != null) payload.put("error_msg", truncate(msg, 300));
      payload.put("stack", truncate(stackTrace(err), MAX_STACK_CHARS));
    }
    write(appId, "ERROR", type, event, null, "error", null, payload);
  }

  static void fatal(String event, Throwable err, Map<String, Object> data) {
    Map<String, Object> payload =
        data == null ? new LinkedHashMap<String, Object>() : new LinkedHashMap<String, Object>(data);
    if (err != null) {
      payload.put("error_class", err.getClass().getSimpleName());
      String msg = err.getMessage();
      if (msg != null) payload.put("error_msg", truncate(msg, 300));
      payload.put("stack", truncate(stackTrace(err), MAX_STACK_CHARS));
    }
    write(appId, "FATAL", "lifecycle", event, null, "error", null, payload);
  }

  static synchronized void write(
      String stream,
      String level,
      String type,
      String event,
      Long durationMs,
      String status,
      String traceId,
      Map<String, Object> data) {
    if (baseDir == null) return;
    try {
      String safeStream = sanitizeStream(nonEmpty(stream, appId));
      File streamDir = new File(baseDir, safeStream);
      if (!streamDir.exists() && !streamDir.mkdirs()) return;

      Date now = new Date();
      String day = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(now);
      File file = new File(streamDir, day + ".jsonl");

      if (file.length() > MAX_FILE_BYTES) {
        rotateTail(file);
      }

      String line =
          buildJsonLine(
                  now,
                  deviceId,
                  appId,
                  appVersion,
                  currentPid(),
                  level,
                  type,
                  event,
                  durationMs,
                  status,
                  traceId,
                  data)
              + "\n";

      try (FileOutputStream out = new FileOutputStream(file, true)) {
        out.write(line.getBytes(StandardCharsets.UTF_8));
      }

      pruneOld(streamDir);
    } catch (Throwable ignored) {
    }
  }

  static String buildJsonLine(
      Date now,
      String devId,
      String app,
      String ver,
      int pid,
      String level,
      String type,
      String event,
      Long durationMs,
      String status,
      String traceId,
      Map<String, Object> data) {
    StringBuilder sb = new StringBuilder(256);
    sb.append('{');
    sb.append("\"schema\":").append(SCHEMA_VERSION);
    sb.append(",\"event_id\":").append(jsonString(UUID.randomUUID().toString()));
    sb.append(",\"ts\":").append(jsonString(formatIso8601(now)));
    sb.append(",\"device_id\":").append(jsonString(devId));
    sb.append(",\"app\":").append(jsonString(app));
    sb.append(",\"app_ver\":").append(jsonString(ver));
    sb.append(",\"pid\":").append(pid);
    sb.append(",\"level\":").append(jsonString(nonEmpty(level, "INFO")));
    sb.append(",\"type\":").append(jsonString(nonEmpty(type, "action")));
    sb.append(",\"event\":").append(jsonString(nonEmpty(event, "unknown")));
    sb.append(",\"duration_ms\":");
    if (durationMs == null) sb.append("null");
    else sb.append(durationMs.longValue());
    sb.append(",\"status\":");
    if (status == null) sb.append("null");
    else sb.append(jsonString(status));
    sb.append(",\"trace_id\":");
    if (traceId == null) sb.append("null");
    else sb.append(jsonString(traceId));
    sb.append(",\"data\":").append(jsonValue(data == null ? new LinkedHashMap<String, Object>() : data));
    sb.append('}');
    return sb.toString();
  }

  private static void rotateTail(File file) {
    try (RandomAccessFile raf = new RandomAccessFile(file, "rw")) {
      long len = raf.length();
      if (len <= KEEP_TAIL_BYTES) return;
      byte[] tail = new byte[(int) KEEP_TAIL_BYTES];
      raf.seek(len - tail.length);
      raf.readFully(tail);
      int start = 0;
      for (int i = 0; i < tail.length; i++) {
        if (tail[i] == '\n') {
          start = i + 1;
          break;
        }
      }
      int writeLen = tail.length - start;
      raf.seek(0);
      raf.write(tail, start, writeLen);
      raf.setLength(writeLen);
    } catch (Throwable ignored) {
    }
  }

  private static void pruneOld(File streamDir) {
    File[] files = streamDir.listFiles();
    if (files == null) return;
    long cutoff = System.currentTimeMillis() - RETENTION_DAYS * 86400_000L;
    for (File f : files) {
      if (f.getName().matches("[0-9]{4}-[0-9]{2}-[0-9]{2}\\.jsonl") && f.lastModified() < cutoff) {
        f.delete();
      }
    }
  }

  private static String formatIso8601(Date d) {
    String raw = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.ROOT).format(d);
    if (raw.length() >= 5) {
      return raw.substring(0, raw.length() - 2) + ":" + raw.substring(raw.length() - 2);
    }
    return raw;
  }

  private static int currentPid() {
    try {
      return android.os.Process.myPid();
    } catch (Throwable ignored) {
      return -1;
    }
  }

  private static String sanitizeStream(String s) {
    String clean = s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]", "-");
    if (clean.isEmpty() || clean.startsWith(".")) return "app";
    return clean;
  }

  private static String nonEmpty(String s, String fallback) {
    return (s == null || s.trim().isEmpty()) ? fallback : s.trim();
  }

  private static String truncate(String s, int max) {
    if (s == null) return "";
    return s.length() <= max ? s : s.substring(0, max);
  }

  private static String stackTrace(Throwable err) {
    StringWriter w = new StringWriter();
    err.printStackTrace(new PrintWriter(w));
    return w.toString();
  }

  @SuppressWarnings("unchecked")
  private static String jsonValue(Object v) {
    if (v == null) return "null";
    if (v instanceof Boolean) return v.toString();
    if (v instanceof Number) {
      if (v instanceof Double) {
        double d = (Double) v;
        if (Double.isNaN(d) || Double.isInfinite(d)) return "null";
      } else if (v instanceof Float) {
        float f = (Float) v;
        if (Float.isNaN(f) || Float.isInfinite(f)) return "null";
      }
      return v.toString();
    }
    if (v instanceof Map) {
      StringBuilder sb = new StringBuilder();
      sb.append('{');
      boolean first = true;
      for (Map.Entry<Object, Object> e : ((Map<Object, Object>) v).entrySet()) {
        if (!first) sb.append(',');
        first = false;
        sb.append(jsonString(String.valueOf(e.getKey()))).append(':').append(jsonValue(e.getValue()));
      }
      sb.append('}');
      return sb.toString();
    }
    if (v instanceof Iterable) {
      StringBuilder sb = new StringBuilder();
      sb.append('[');
      boolean first = true;
      for (Object item : (Iterable<Object>) v) {
        if (!first) sb.append(',');
        first = false;
        sb.append(jsonValue(item));
      }
      sb.append(']');
      return sb.toString();
    }
    return jsonString(String.valueOf(v));
  }

  static String jsonString(String s) {
    if (s == null) return "null";
    StringBuilder sb = new StringBuilder(s.length() + 2);
    sb.append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"':
          sb.append("\\\"");
          break;
        case '\\':
          sb.append("\\\\");
          break;
        case '\b':
          sb.append("\\b");
          break;
        case '\f':
          sb.append("\\f");
          break;
        case '\n':
          sb.append("\\n");
          break;
        case '\r':
          sb.append("\\r");
          break;
        case '\t':
          sb.append("\\t");
          break;
        default:
          if (c < 0x20) {
            sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
          } else {
            sb.append(c);
          }
      }
    }
    sb.append('"');
    return sb.toString();
  }
}
