package com.benbenyu.btquicklaunch;

import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Configuration and persistence helpers for the Voice Assistant, Volcano Engine Ark (Doubao),
 * and remote MCP servers.
 */
final class VoiceAssistantConfig {
  static final String PREF_ENABLED = "va_enabled";
  static final String PREF_ARK_ENDPOINT = "va_ark_endpoint";
  static final String PREF_ARK_API_KEY = "va_ark_api_key";
  static final String PREF_ARK_MODEL = "va_ark_model";
  static final String PREF_SYSTEM_PROMPT = "va_system_prompt";
  static final String PREF_TTS_ENABLED = "va_tts_enabled";
  static final String PREF_OVERLAY_ENABLED = "va_overlay_enabled";
  static final String PREF_USE_PROXY_GUARD = "va_use_proxy_guard";
  static final String PREF_MCP_SERVERS = "va_mcp_servers";

  static final String PREF_ASR_ENDPOINT = "va_asr_endpoint";
  static final String PREF_ASR_API_KEY = "va_asr_api_key";
  static final String PREF_ASR_MODEL = "va_asr_model";

  static final String PREF_TTS_ENDPOINT = "va_tts_endpoint";
  static final String PREF_TTS_API_KEY = "va_tts_api_key";
  static final String PREF_TTS_MODEL = "va_tts_model";
  static final String PREF_TTS_VOICE = "va_tts_voice";

  static final String DEFAULT_ASR_ENDPOINT =
      "https://openspeech.bytedance.com/api/v3/sauc/bigmodel_nostream";
  static final String DEFAULT_ASR_MODEL = "volc.seedasr.sauc.duration";
  static final String DEFAULT_TTS_ENDPOINT =
      "https://openspeech.bytedance.com/api/v3/tts/unidirectional";
  static final String DEFAULT_TTS_MODEL = "seed-tts-2.0";
  static final String DEFAULT_TTS_VOICE = "zh_female_vv_uranus_bigtts";

  static final String DEFAULT_ARK_ENDPOINT =
      "https://ark.cn-beijing.volces.com/api/v3/chat/completions";
  static final String DEFAULT_ARK_MODEL = "doubao-1-5-pro-32k-250115";
  static final String DEFAULT_SYSTEM_PROMPT =
      "你是运行在车载安卓终端 BT QuickLaunch 上的语音助手。"
          + "请用简短、口语化的中文回复（适合语音播报），避免长篇大论和 Markdown 格式。"
          + "仅当用户明确要求打开应用、清理后台、调音量、锁屏或查询设备状态时，才调用对应的本机工具；"
          + "当需要外部能力时，调用已配置的 MCP 工具。"
          + "当用户说导航去“家”“爸爸家”“弟弟家”“公司”等未指明具体地址的地点时，先调用 get_memory 查询；"
          + "若记忆里没有，主动询问用户大概位置或小区名；用户回答后，必须先调用高德 MCP 工具 amap_poi_search 核实精确详细地址，并简短列出第1个和第2个候选地址让用户选择“选1还是2”（若只有一个明确结果也可简要确认）；"
          + "用户确认选择后，调用 save_memory 将选中的精确详细地址存入记忆，再调用 navigate_amap 拉起高德地图导航。"
          + "若没有配置对应 MCP 工具（例如查询实时天气），请直接简短回答或告知暂未接入对应工具，绝不要擅自打开 ChatGPT 或其他应用。";

  static final String TRANSPORT_AUTO = "auto";
  static final String TRANSPORT_STREAMABLE_HTTP = "streamable_http";
  static final String TRANSPORT_SSE = "sse";

  static final class McpServerConfig {
    String id;
    String name;
    String url;
    String transport;
    boolean enabled;
    Map<String, String> headers = new LinkedHashMap<>();

    JSONObject toJson() throws Exception {
      JSONObject o = new JSONObject();
      o.put("id", id == null ? "" : id);
      o.put("name", name == null ? "" : name);
      o.put("url", url == null ? "" : url);
      o.put("transport", normalizeTransport(transport));
      o.put("enabled", enabled);
      JSONObject h = new JSONObject();
      for (Map.Entry<String, String> e : headers.entrySet()) {
        if (e.getKey() != null && !e.getKey().trim().isEmpty()) {
          h.put(e.getKey().trim(), e.getValue() == null ? "" : e.getValue());
        }
      }
      o.put("headers", h);
      return o;
    }

    static McpServerConfig fromJson(JSONObject o) {
      McpServerConfig c = new McpServerConfig();
      c.id = o.optString("id", "").trim();
      if (c.id.isEmpty()) c.id = "mcp_" + Math.abs((o.optString("url", "") + System.nanoTime()).hashCode());
      c.name = o.optString("name", "").trim();
      c.url = o.optString("url", "").trim();
      c.transport = normalizeTransport(o.optString("transport", TRANSPORT_AUTO));
      c.enabled = o.optBoolean("enabled", true);
      JSONObject h = o.optJSONObject("headers");
      if (h != null) {
        Iterator<String> it = h.keys();
        while (it.hasNext()) {
          String k = it.next();
          String v = h.optString(k, "");
          if (!k.trim().isEmpty()) c.headers.put(k.trim(), v);
        }
      }
      return c;
    }
  }

  static String normalizeTransport(String raw) {
    if (TRANSPORT_STREAMABLE_HTTP.equals(raw)) return TRANSPORT_STREAMABLE_HTTP;
    if (TRANSPORT_SSE.equals(raw)) return TRANSPORT_SSE;
    return TRANSPORT_AUTO;
  }

  static boolean isEnabled(SharedPreferences p) {
    return p.getBoolean(PREF_ENABLED, false);
  }

  static String getArkEndpoint(SharedPreferences p) {
    String v = p.getString(PREF_ARK_ENDPOINT, DEFAULT_ARK_ENDPOINT).trim();
    return v.isEmpty() ? DEFAULT_ARK_ENDPOINT : v;
  }

  static String getArkApiKey(SharedPreferences p) {
    return p.getString(PREF_ARK_API_KEY, "").trim();
  }

  static String getArkModel(SharedPreferences p) {
    String v = p.getString(PREF_ARK_MODEL, DEFAULT_ARK_MODEL).trim();
    return v.isEmpty() ? DEFAULT_ARK_MODEL : v;
  }

  static String getSystemPrompt(SharedPreferences p) {
    String v = p.getString(PREF_SYSTEM_PROMPT, DEFAULT_SYSTEM_PROMPT).trim();
    return v.isEmpty() ? DEFAULT_SYSTEM_PROMPT : v;
  }

  static boolean isTtsEnabled(SharedPreferences p) {
    return p.getBoolean(PREF_TTS_ENABLED, true);
  }

  static boolean isOverlayEnabled(SharedPreferences p) {
    return p.getBoolean(PREF_OVERLAY_ENABLED, true);
  }

  static boolean useProxyGuard(SharedPreferences p) {
    return p.getBoolean(PREF_USE_PROXY_GUARD, false);
  }

  static List<McpServerConfig> getMcpServers(SharedPreferences p) {
    List<McpServerConfig> list = new ArrayList<>();
    String raw = p.getString(PREF_MCP_SERVERS, "[]");
    if (raw == null || raw.trim().isEmpty()) return list;
    try {
      JSONArray arr = new JSONArray(raw);
      for (int i = 0; i < arr.length(); i++) {
        JSONObject obj = arr.optJSONObject(i);
        if (obj == null) continue;
        McpServerConfig cfg = McpServerConfig.fromJson(obj);
        if (!cfg.url.isEmpty()) list.add(cfg);
      }
    } catch (Exception ignored) {
    }
    return list;
  }

  static void saveMcpServers(SharedPreferences p, List<McpServerConfig> list) {
    JSONArray arr = new JSONArray();
    for (McpServerConfig c : list) {
      if (c == null || c.url == null || c.url.trim().isEmpty()) continue;
      try {
        arr.put(c.toJson());
      } catch (Exception ignored) {
      }
    }
    p.edit().putString(PREF_MCP_SERVERS, arr.toString()).apply();
  }

  static String formatHeadersText(Map<String, String> headers) {
    if (headers == null || headers.isEmpty()) return "";
    StringBuilder sb = new StringBuilder();
    for (Map.Entry<String, String> e : headers.entrySet()) {
      if (sb.length() > 0) sb.append('\n');
      sb.append(e.getKey()).append(": ").append(e.getValue());
    }
    return sb.toString();
  }

  static Map<String, String> parseHeadersText(String text) {
    Map<String, String> map = new LinkedHashMap<>();
    if (text == null) return map;
    for (String line : text.split("\n")) {
      int idx = line.indexOf(':');
      if (idx <= 0) continue;
      String k = line.substring(0, idx).trim();
      String v = line.substring(idx + 1).trim();
      if (!k.isEmpty()) map.put(k, v);
    }
    return map;
  }

  static String getAsrEndpoint(SharedPreferences p) {
    String v = p.getString(PREF_ASR_ENDPOINT, DEFAULT_ASR_ENDPOINT).trim();
    return v.isEmpty() ? DEFAULT_ASR_ENDPOINT : v;
  }

  static String getAsrApiKey(SharedPreferences p) {
    String v = p.getString(PREF_ASR_API_KEY, "").trim();
    return v.isEmpty() ? getArkApiKey(p) : v;
  }

  static String getAsrModel(SharedPreferences p) {
    String v = p.getString(PREF_ASR_MODEL, DEFAULT_ASR_MODEL).trim();
    return v.isEmpty() ? DEFAULT_ASR_MODEL : v;
  }

  static String getTtsEndpoint(SharedPreferences p) {
    return p.getString(PREF_TTS_ENDPOINT, DEFAULT_TTS_ENDPOINT).trim();
  }

  static String getTtsApiKey(SharedPreferences p) {
    String v = p.getString(PREF_TTS_API_KEY, "").trim();
    return v.isEmpty() ? getAsrApiKey(p) : v;
  }

  static String getTtsModel(SharedPreferences p) {
    String v = p.getString(PREF_TTS_MODEL, DEFAULT_TTS_MODEL).trim();
    return v.isEmpty() ? DEFAULT_TTS_MODEL : v;
  }

  static String getTtsVoice(SharedPreferences p) {
    String v = p.getString(PREF_TTS_VOICE, DEFAULT_TTS_VOICE).trim();
    return v.isEmpty() ? DEFAULT_TTS_VOICE : v;
  }
}
