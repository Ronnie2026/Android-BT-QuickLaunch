package com.benbenyu.btquicklaunch;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Local phone-side cache for cloud MCP memories/addresses with SHA-256 hash verification,
 * timestamp tracking, and periodic background synchronization.
 */
final class LocalMemoryCache {
  static final String PREF_CACHE_JSON = "va_mem_cache_json";
  static final String PREF_PLACES_JSON = "va_places_cache_json";
  static final String PREF_CACHE_HASH = "va_mem_cache_hash";
  static final String PREF_CACHE_TS = "va_mem_cache_ts";
  static final long SYNC_INTERVAL_MS = 30 * 60_000L;

  private static final ExecutorService SYNC_POOL = Executors.newSingleThreadExecutor();

  private LocalMemoryCache() {}

  static void syncAsync(final Context c, final SharedPreferences p, final boolean force) {
    if (c == null || p == null) return;
    final Context appCtx = c.getApplicationContext();
    SYNC_POOL.execute(
        () -> {
          try {
            syncBlocking(appCtx, p, force);
          } catch (Throwable t) {
            AppLog.write("MEM_SYNC_ERR " + t.getMessage(), null);
          }
        });
  }

  static void syncBlocking(Context c, SharedPreferences p, boolean force) throws Exception {
    long now = System.currentTimeMillis();
    long lastTs = p.getLong(PREF_CACHE_TS, 0L);
    if (!force && lastTs > 0L && now - lastTs < SYNC_INTERVAL_MS) {
      return;
    }

    List<VoiceAssistantConfig.McpServerConfig> servers = VoiceAssistantConfig.getMcpServers(p);
    VoiceAssistantConfig.McpServerConfig target = null;
    for (VoiceAssistantConfig.McpServerConfig s : servers) {
      if (s.enabled && s.url != null && !s.url.trim().isEmpty()) {
        target = s;
        break;
      }
    }
    if (target == null) return;

    String localHash = p.getString(PREF_CACHE_HASH, "");
    if (trySyncDigestEndpoint(target, localHash, p, now)) {
      return;
    }

    // Fallback to MCP get_memory(query="") when older server doesn't expose /api/memories/sync
    String raw = McpClient.callTool(target, "get_memory", new JSONObject().put("query", ""));
    if (raw == null || raw.trim().isEmpty()) return;
    JSONObject obj = new JSONObject(raw);
    JSONArray arr = obj.optJSONArray("memories");
    if (arr == null) return;
    String freshHash = sha256Hex(arr.toString());
    if (!freshHash.equals(localHash)) {
      p.edit()
          .putString(PREF_CACHE_JSON, arr.toString())
          .putString(PREF_CACHE_HASH, freshHash)
          .putLong(PREF_CACHE_TS, now)
          .apply();
      AppLog.write("MEM_CACHE_UPDATED via=mcp count=" + arr.length() + " hash=" + shortHash(freshHash), null);
    } else {
      p.edit().putLong(PREF_CACHE_TS, now).apply();
      AppLog.write("MEM_CACHE_HIT via=mcp hash=" + shortHash(freshHash), null);
    }
  }

  private static boolean trySyncDigestEndpoint(
      VoiceAssistantConfig.McpServerConfig srv, String localHash, SharedPreferences p, long now) {
    try {
      String base = srv.url.trim();
      if (base.endsWith("/mcp")) base = base.substring(0, base.length() - 4);
      else if (base.endsWith("/sse")) base = base.substring(0, base.length() - 4);
      if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
      String syncUrl =
          base + "/api/memories/sync?hash=" + URLEncoder.encode(localHash, "UTF-8");

      HttpURLConnection conn = (HttpURLConnection) new URL(syncUrl).openConnection();
      String body;
      try {
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(8000);
        conn.setRequestMethod("GET");
        if (srv.headers != null) {
          for (Map.Entry<String, String> e : srv.headers.entrySet()) {
            if (e.getKey() != null && !e.getKey().trim().isEmpty()) {
              conn.setRequestProperty(e.getKey().trim(), e.getValue() == null ? "" : e.getValue());
            }
          }
        }
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
          return false;
        }
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br =
            new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
          String line;
          while ((line = br.readLine()) != null) sb.append(line);
        }
        body = sb.toString();
      } finally {
        conn.disconnect();
      }

      JSONObject resp = new JSONObject(body);
      String srvHash = resp.optString("hash", "");
      boolean changed = resp.optBoolean("changed", true);
      if (!changed && !srvHash.isEmpty()) {
        p.edit().putLong(PREF_CACHE_TS, now).putString(PREF_CACHE_HASH, srvHash).apply();
        AppLog.write("MEM_CACHE_HIT via=sync hash=" + shortHash(srvHash), null);
        return true;
      }
      JSONArray arr = resp.optJSONArray("memories");
      JSONArray placesArr = resp.optJSONArray("places");
      if (arr != null || placesArr != null) {
        ArkAgentClient.clearToolsCache();
        if (srvHash.isEmpty()) {
          srvHash = sha256Hex((arr == null ? "[]" : arr.toString()) + "|" + (placesArr == null ? "[]" : placesArr.toString()));
        }
        SharedPreferences.Editor ed =
            p.edit()
                .putString(PREF_CACHE_HASH, srvHash)
                .putLong(PREF_CACHE_TS, now);
        if (arr != null) ed.putString(PREF_CACHE_JSON, arr.toString());
        if (placesArr != null) ed.putString(PREF_PLACES_JSON, placesArr.toString());
        ed.apply();
        int pCount = placesArr == null ? 0 : placesArr.length();
        int mCount = arr == null ? 0 : arr.length();
        AppLog.write("MEM_CACHE_UPDATED via=sync places=" + pCount + " mem=" + mCount + " hash=" + shortHash(srvHash), null);
        return true;
      }
    } catch (Throwable ignored) {
    }
    return false;
  }

  static String formatAddressContext(SharedPreferences p) {
    if (p == null) return "";
    StringBuilder sb = new StringBuilder();
    String placesRaw = p.getString(PREF_PLACES_JSON, "");
    if (placesRaw != null && !placesRaw.trim().isEmpty()) {
      try {
        JSONArray parr = new JSONArray(placesRaw);
        if (parr.length() > 0) {
          sb.append("\n【本机已同步的收藏地点库（可直接用于 tesla_navigate_stops）】\n");
          int limit = Math.min(parr.length(), 40);
          for (int i = 0; i < limit; i++) {
            JSONObject pl = parr.optJSONObject(i);
            if (pl == null) continue;
            int id = pl.optInt("id", i + 1);
            String nick = pl.optString("nickname", "").trim();
            String addr = pl.optString("address", "").trim();
            String aliases = pl.optString("aliases", "").trim();
            boolean hasLat = pl.has("lat") && !pl.isNull("lat");
            boolean hasLon = pl.has("lon") && !pl.isNull("lon");
            if (!nick.isEmpty() && !addr.isEmpty()) {
              sb.append("- #").append(id).append(" 昵称=").append(nick);
              if (!aliases.isEmpty()) sb.append(" (别名:").append(aliases).append(')');
              sb.append(" | 地址=").append(addr);
              if (hasLat && hasLon) {
                sb.append(" | gcj02_lat=").append(pl.optDouble("lat")).append(", gcj02_lon=").append(pl.optDouble("lon"));
              }
              if (pl.has("wgs_lat") && !pl.isNull("wgs_lat") && pl.has("wgs_lon") && !pl.isNull("wgs_lon")) {
                sb.append(" | wgs84_gps=").append(pl.optDouble("wgs_lat")).append(",").append(pl.optDouble("wgs_lon"));
              }
              sb.append('\n');
            }
          }
        }
      } catch (Throwable ignored) {
      }
    }
    String raw = p.getString(PREF_CACHE_JSON, "");
    if (raw != null && !raw.trim().isEmpty()) {
      try {
        JSONArray arr = new JSONArray(raw);
        if (arr.length() > 0) {
          sb.append("\n【本机已同步的云端备忘记忆】\n");
          int limit = Math.min(arr.length(), 30);
          for (int i = 0; i < limit; i++) {
            JSONObject item = arr.optJSONObject(i);
            if (item == null) continue;
            String k = item.optString("key", "").trim();
            String c = item.optString("content", "").trim();
            if (!k.isEmpty() && !c.isEmpty()) {
              sb.append("- ").append(k).append("：").append(c).append('\n');
            }
          }
        }
      } catch (Throwable ignored) {
      }
    }
    return sb.toString();
  }

  static String sha256Hex(String input) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
      StringBuilder hex = new StringBuilder(digest.length * 2);
      for (byte b : digest) {
        String h = Integer.toHexString(0xff & b);
        if (h.length() == 1) hex.append('0');
        hex.append(h);
      }
      return hex.toString();
    } catch (Throwable t) {
      return String.valueOf(input.hashCode());
    }
  }

  private static String shortHash(String h) {
    return h != null && h.length() > 8 ? h.substring(0, 8) : String.valueOf(h);
  }
}
