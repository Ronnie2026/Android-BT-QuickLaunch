package com.benbenyu.btquicklaunch;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Cloud inference agent powered by Volcano Engine Ark (Doubao) Chat Completions API with local
 * launcher tools and remote MCP tool execution.
 */
final class ArkAgentClient {
  private static volatile String unsupportedAffinityEndpoint;
  private static final int MAX_TOOL_ROUNDS = 6;
  private static final int CONNECT_TIMEOUT_MS = 10000;
  private static final int READ_TIMEOUT_MS = 45000;
  private static final long HISTORY_TTL_MS = 180_000L;
  private static final int MAX_HISTORY_PAIRS = 4;
  private static final long MCP_TOOLS_CACHE_TTL_MS = 900_000L;

  private static final class CachedTools {
    final long fetchedAtMs;
    final List<McpClient.McpTool> tools;

    CachedTools(long fetchedAtMs, List<McpClient.McpTool> tools) {
      this.fetchedAtMs = fetchedAtMs;
      this.tools = tools;
    }
  }

  private static final Map<String, CachedTools> MCP_TOOLS_CACHE = new HashMap<>();

  static void clearToolsCache() {
    synchronized (MCP_TOOLS_CACHE) {
      MCP_TOOLS_CACHE.clear();
    }
  }

  static void warmupToolsAsync(final SharedPreferences p) {
    if (p == null) return;
    Thread t =
        new Thread(
            () -> {
              try {
                List<VoiceAssistantConfig.McpServerConfig> servers =
                    VoiceAssistantConfig.getMcpServers(p);
                for (VoiceAssistantConfig.McpServerConfig srv : servers) {
                  if (!srv.enabled) continue;
                  try {
                    getCachedOrFetchTools(srv);
                  } catch (Exception e) {
                    AppLog.write("MCP_WARMUP_ERR server=" + srv.url + " err=" + e.getMessage(), null);
                  }
                }
              } catch (Throwable ignored) {
              }
            },
            "mcp-warmup");
    t.setDaemon(true);
    t.start();
  }
  private static final List<String[]> RECENT_HISTORY = new ArrayList<>();
  private static long lastTurnAtMs = 0L;

  private static volatile boolean carNavDispatched = false;

  static boolean consumeCarNavDispatched() {
    boolean v = carNavDispatched;
    carNavDispatched = false;
    return v;
  }

  interface Listener {
    default void onTiming(String stage) {}

    void onStatus(String statusText);

    void onToolCall(String toolDisplayName);
  }

  static final class RemoteToolBinding {
    final VoiceAssistantConfig.McpServerConfig server;
    final String originalToolName;

    RemoteToolBinding(VoiceAssistantConfig.McpServerConfig server, String originalToolName) {
      this.server = server;
      this.originalToolName = originalToolName;
    }
  }

  static String runTurn(
      Context c, SharedPreferences p, String userText, Listener listener) throws Exception {
    carNavDispatched = false;
    String apiKey = VoiceAssistantConfig.getArkApiKey(p);
    if (apiKey.isEmpty()) {
      throw new IllegalStateException("请先在设置中配置火山方舟 API Key");
    }
    String endpoint = VoiceAssistantConfig.getArkEndpoint(p);
    String model = VoiceAssistantConfig.getArkModel(p);
    String systemPrompt =
        VoiceAssistantConfig.getSystemPrompt(p) + LocalMemoryCache.formatAddressContext(p);

    if (listener != null) listener.onStatus("正在加载工具与思考…");

    JSONArray tools = LocalAgentTools.buildToolDefinitions();
    int localCount = tools.length();
    Map<String, RemoteToolBinding> remoteTools = new HashMap<>();
    List<VoiceAssistantConfig.McpServerConfig> servers = VoiceAssistantConfig.getMcpServers(p);
    int enabledServers = 0;
    for (VoiceAssistantConfig.McpServerConfig srv : servers) if (srv.enabled) enabledServers++;
    int serverIdx = 0;
    for (VoiceAssistantConfig.McpServerConfig srv : servers) {
      serverIdx++;
      if (!srv.enabled) continue;
      try {
        List<McpClient.McpTool> mcpTools = getCachedOrFetchTools(srv);
        for (McpClient.McpTool mt : mcpTools) {
          if (mt.name.startsWith("tesla_navigate_") && !McpClient.isVehicleCommand(mt.name)) continue;
          String safeName = sanitizeToolName(mt.name, serverIdx, remoteTools);
          remoteTools.put(safeName, new RemoteToolBinding(srv, mt.name));

          JSONObject fn = new JSONObject();
          fn.put("name", safeName);
          String prefix = (enabledServers > 1 && srv.name != null && !srv.name.isEmpty()) ? "[" + srv.name + "] " : "";
          fn.put("description", prefix + mt.description);
          JSONObject schema = compactSchema(mt.inputSchema, mt.name);
          if (schema == null || !schema.has("type")) {
            schema = new JSONObject().put("type", "object").put("properties", new JSONObject());
          }
          if (McpClient.isVehicleCommand(mt.name)) {
            JSONObject properties = schema.getJSONObject("properties");
            properties.remove("request_id");
            properties.put("resume", new JSONObject().put("type", "boolean")
                .put("description", "仅在用户明确要求核准后继续原请求时为true，忽略其他参数"));
            schema.remove("required");
          }
          fn.put("parameters", schema);

          JSONObject toolObj = new JSONObject();
          toolObj.put("type", "function");
          toolObj.put("function", fn);
          tools.put(toolObj);
        }
      } catch (Exception e) {
        AppLog.write("MCP_LIST_ERR server=" + srv.url + " err=" + e.getMessage(), e);
      }
    }

    JSONArray messages = new JSONArray();
    messages.put(new JSONObject().put("role", "system").put("content", systemPrompt));
    StringBuilder turnPoiNotes = new StringBuilder();
    synchronized (RECENT_HISTORY) {
      long now = System.currentTimeMillis();
      if (now - lastTurnAtMs > HISTORY_TTL_MS) {
        RECENT_HISTORY.clear();
      }
      for (String[] pair : RECENT_HISTORY) {
        messages.put(new JSONObject().put("role", "user").put("content", pair[0]));
        messages.put(new JSONObject().put("role", "assistant").put("content", pair[1]));
      }
    }
    messages.put(new JSONObject().put("role", "user").put("content", userText));

    for (int round = 0; round < MAX_TOOL_ROUNDS; round++) {
      if (listener != null) {
        listener.onStatus(round == 0 ? "豆包思考中…" : "整理工具结果并继续推理…");
      }
      JSONObject body = new JSONObject();
      body.put("model", model);
      body.put("messages", messages);
      // Affinity hint only. Keep the same prefix across turns, never send an account identifier.
      if ((endpoint.equals(VoiceAssistantConfig.DEFAULT_ARK_ENDPOINT)
          || endpoint.equals("https://ark.cn-beijing.volces.com/api/coding/v3/chat/completions"))
          && !endpoint.equals(unsupportedAffinityEndpoint)) {
        body.put("prompt_cache_key", "btquicklaunch-voice-v1");
      }
      body.put("max_tokens", 256);
      body.put("thinking", new JSONObject().put("type", "disabled"));
      if (tools.length() > 0) {
        body.put("tools", tools);
        body.put("tool_choice", "auto");
      }

      if (listener != null) listener.onTiming("llm_" + round + "_start");
      long llmStart = android.os.SystemClock.elapsedRealtime();
      JSONObject resp;
      try {
        resp = postChatCompletions(endpoint, apiKey, body, localCount);
      } catch (IOException e) {
        if (e.getMessage() != null && e.getMessage().contains("400") && body.has("thinking")) {
          if (body.has("prompt_cache_key")) {
            body.remove("prompt_cache_key");
            unsupportedAffinityEndpoint = endpoint;
          } else {
            body.remove("thinking");
          }
          resp = postChatCompletions(endpoint, apiKey, body, localCount);
        } else {
          throw e;
        }
      }
      long llmMs = android.os.SystemClock.elapsedRealtime() - llmStart;
      if (listener != null) listener.onTiming("llm_" + round + "_done");
      JSONArray choices = resp.optJSONArray("choices");
      if (choices == null || choices.length() == 0) {
        throw new IOException("火山方舟返回空 choices: " + resp);
      }
      JSONObject message = choices.getJSONObject(0).getJSONObject("message");
      messages.put(message);

      JSONArray toolCalls = message.optJSONArray("tool_calls");
      AppLog.write(
          "ARK_LLM round="
              + round
              + " ms="
              + llmMs
              + " tool_calls="
              + (toolCalls == null ? 0 : toolCalls.length()),
          null);
      if (toolCalls == null || toolCalls.length() == 0) {
        String content = message.optString("content", "").trim();
        String finalReply = content.isEmpty() ? "已完成操作" : content;
        String historyReply =
            turnPoiNotes.length() > 0
                ? finalReply + "\n[上轮高德搜索候选坐标，仅作下轮确认后直接下发参考，勿播报]\n" + turnPoiNotes
                : finalReply;
        synchronized (RECENT_HISTORY) {
          lastTurnAtMs = System.currentTimeMillis();
          RECENT_HISTORY.add(new String[] {userText, historyReply});
          while (RECENT_HISTORY.size() > MAX_HISTORY_PAIRS) {
            RECENT_HISTORY.remove(0);
          }
        }
        return finalReply;
      }

      final int curRound = round;
      final int tcCount = toolCalls.length();
      // Vehicle writes are terminal. Never run alongside another tool or let the model retry.
      for (int i = 0; i < tcCount; i++) {
        JSONObject fn = toolCalls.getJSONObject(i).optJSONObject("function");
        if (fn == null) continue;
        RemoteToolBinding binding = remoteTools.get(fn.optString("name"));
        if (binding == null || !McpClient.isVehicleCommand(binding.originalToolName)) continue;
        if (tcCount != 1) return "车辆指令不能与其他操作同时执行，本次未下发。";
        if (listener != null) listener.onToolCall("车机指令");
        String stage = "tesla_" + round + "_" + i;
        if (listener != null) listener.onTiming(stage + "_start");
        String answer;
        try {
          answer = vehicleCommand(c.getSharedPreferences("tesla_approvals", Context.MODE_PRIVATE), binding, fn);
        } finally {
          if (listener != null) listener.onTiming(stage + "_done");
        }
        synchronized (RECENT_HISTORY) {
          lastTurnAtMs = System.currentTimeMillis();
          RECENT_HISTORY.add(new String[] {userText, answer});
          while (RECENT_HISTORY.size() > MAX_HISTORY_PAIRS) RECENT_HISTORY.remove(0);
        }
        return answer;
      }
      final JSONObject[] toolMsgs = new JSONObject[tcCount];
      if (tcCount == 1) {
        toolMsgs[0] =
            executeSingleToolCall(
                c, p, curRound, 0, toolCalls.getJSONObject(0), remoteTools, listener, turnPoiNotes);
      } else {
        final java.util.concurrent.CountDownLatch latch =
            new java.util.concurrent.CountDownLatch(tcCount);
        for (int i = 0; i < tcCount; i++) {
          final int idx = i;
          final JSONObject tc = toolCalls.getJSONObject(i);
          Thread worker =
              new Thread(
                  () -> {
                    try {
                      toolMsgs[idx] =
                          executeSingleToolCall(
                              c, p, curRound, idx, tc, remoteTools, listener, turnPoiNotes);
                    } catch (Throwable t) {
                      try {
                        JSONObject errMsg = new JSONObject();
                        errMsg.put("role", "tool");
                        errMsg.put("tool_call_id", tc.optString("id", "call_" + curRound + "_" + idx));
                        errMsg.put("content", "工具执行异常: " + t.getMessage());
                        toolMsgs[idx] = errMsg;
                      } catch (Throwable ignored) {
                      }
                    } finally {
                      latch.countDown();
                    }
                  },
                  "va-tool-" + idx);
          worker.setDaemon(true);
          worker.start();
        }
        latch.await(30, java.util.concurrent.TimeUnit.SECONDS);
      }
      if (round == 0 && tcCount == 1 && toolMsgs[0] != null) {
        JSONObject fn = toolCalls.getJSONObject(0).optJSONObject("function");
        RemoteToolBinding binding = fn == null ? null : remoteTools.get(fn.optString("name"));
        if (binding != null && "tesla_list_vehicles".equals(binding.originalToolName)) {
          String quick = vehicleOnlineReply(userText, toolMsgs[0].optString("content"));
          if (quick != null) {
            if (listener != null) listener.onTiming("local_status");
            synchronized (RECENT_HISTORY) {
              lastTurnAtMs = System.currentTimeMillis();
              RECENT_HISTORY.add(new String[] {userText, quick});
              while (RECENT_HISTORY.size() > MAX_HISTORY_PAIRS) RECENT_HISTORY.remove(0);
            }
            return quick;
          }
        }
      }
      for (JSONObject tm : toolMsgs) {
        if (tm != null) messages.put(tm);
      }
    }
    return "工具调用轮次已达上限，请简化指令后再试。";
  }

  static String vehicleOnlineReply(String text, String raw) {
    String query = text.replaceAll("[，。？！、,.?! ]", "");
    if (!query.matches("(请)?(帮我)?(查一下|查查|查询|看看|看一下)?(特斯拉)?(车辆列表)?(我的|我)?(特斯拉)?(车|车辆|车子)?(现在|目前)?(是否在线|在线吗|在线么|在线不在线|在不在线|在线状态)")) return null;
    try {
      JSONObject data = new JSONObject(raw);
      JSONArray cars = data.optJSONArray("response");
      if (data.has("error") || data.has("status") || !data.optBoolean("ok", true)
          || !data.isNull("next_page") || cars == null || cars.length() != 1) return null;
      switch (cars.getJSONObject(0).optString("state")) {
        case "online": return "你的特斯拉目前在线。";
        case "offline": return "你的特斯拉目前离线。";
        case "asleep": return "你的特斯拉目前处于休眠状态。";
        default: return null;
      }
    } catch (Exception ignored) {
      return null;
    }
  }

  static synchronized String vehicleCommand(SharedPreferences pending, RemoteToolBinding binding, JSONObject fn) {
    String name = binding.originalToolName;
    String key = java.util.UUID.nameUUIDFromBytes(
        (binding.server.id + "|" + binding.server.url + "|" + name)
            .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    String uncertain = "无法确认指令是否送达，请检查车机，避免重复下发。";
    try {
      JSONObject args = new JSONObject(fn.getString("arguments"));
      String saved = pending.getString(key, "");
      if (args.optBoolean("resume", false)) {
        if (saved.isEmpty()) return "没有待继续的车辆请求。";
        args = new JSONObject(saved);
      } else {
        if (!saved.isEmpty()) return "已有待核准请求，请先核实原请求，确认后说继续导航或继续唤醒。";
        args.remove("resume");
        args.put("request_id", java.util.UUID.randomUUID().toString());
        if ("tesla_navigate_stops".equals(name) && args.optJSONArray("stops") == null)
          return "请先确认导航目的地。";
      }
      // Consume before sending. A timeout or crash must never leave a replayable request.
      if (!saved.isEmpty() && !pending.edit().remove(key).commit()) return "无法继续原请求。";
      JSONObject result = new JSONObject(McpClient.callTool(binding.server, name, args));
      String status = result.optString("status");
      if ("pending".equals(status) || "approved".equals(status)) {
        args.put("request_id", result.optString("duplicate_of", result.getString("request_id")));
        if (result.has("vin")) args.put("vin", result.getString("vin"));
        if (!pending.edit().putString(key, args.toString()).commit())
          return "请求尚未执行，无法保存核准信息。";
      } else if ("accepted".equals(status)) {
        if (!result.optBoolean("ok", false)) return uncertain;
        carNavDispatched = "tesla_navigate_stops".equals(name);
      } else if (!"unknown".equals(status) && !"expired".equals(status) && !"rejected".equals(status)) {
        return uncertain;
      }
      return result.optString("reply", uncertain);
    } catch (Exception ignored) {
      return uncertain;
    }
  }

  private static JSONObject executeSingleToolCall(
      Context c,
      SharedPreferences p,
      int round,
      int idx,
      JSONObject tc,
      Map<String, RemoteToolBinding> remoteTools,
      Listener listener,
      StringBuilder turnPoiNotes)
      throws Exception {
    String callId = tc.optString("id", "call_" + round + "_" + idx);
    JSONObject fn = tc.optJSONObject("function");
    String fnName = fn == null ? "" : fn.optString("name", "");
    String argStr = fn == null ? "{}" : fn.optString("arguments", "{}");
    JSONObject args;
    try {
      args = argStr.trim().isEmpty() ? new JSONObject() : new JSONObject(argStr);
    } catch (Exception ignored) {
      args = new JSONObject();
    }

    String result;
    if (LocalAgentTools.isLocalTool(fnName)) {
      if (listener != null) listener.onToolCall("本机: " + fnName);
      result = LocalAgentTools.executeTool(c, fnName, args);
    } else if (remoteTools.containsKey(fnName)) {
      RemoteToolBinding binding = remoteTools.get(fnName);
      String srvLabel =
          (binding.server.name != null && !binding.server.name.isEmpty())
              ? binding.server.name
              : "MCP";
      if (listener != null) listener.onToolCall(srvLabel + ": " + binding.originalToolName);
      try {
        String stage = (binding.originalToolName.startsWith("tesla_") ? "tesla_" : "mcp_")
            + round + "_" + idx;
        if (listener != null) listener.onTiming(stage + "_start");
        long mcpStart = android.os.SystemClock.elapsedRealtime();
        try {
          result = McpClient.callTool(binding.server, binding.originalToolName, args);
        } finally {
          if (listener != null) listener.onTiming(stage + "_done");
        }
        AppLog.write(
            "MCP_CALL tool="
                + binding.originalToolName
                + " ms="
                + (android.os.SystemClock.elapsedRealtime() - mcpStart),
            null);
        if ("amap_poi_search".equals(binding.originalToolName) && result != null) {
          synchronized (turnPoiNotes) {
            appendPoiCandidateSummary(turnPoiNotes, args.optString("keywords", ""), result);
          }
        }
        if ("save_memory".equals(binding.originalToolName)
            || "delete_memory".equals(binding.originalToolName)
            || "save_place".equals(binding.originalToolName)
            || "delete_place".equals(binding.originalToolName)) {
          LocalMemoryCache.syncAsync(c, p, true);
        }
      } catch (Exception e) {
        invalidateToolsCache(binding.server);
        result = "MCP 工具调用失败: " + e.getMessage();
      }
    } else {
      result = "未找到工具: " + fnName;
    }

    JSONObject toolMsg = new JSONObject();
    toolMsg.put("role", "tool");
    toolMsg.put("tool_call_id", callId);
    toolMsg.put("content", result == null ? "" : result);
    return toolMsg;
  }

  private static void appendPoiCandidateSummary(
      StringBuilder out, String keywords, String rawResult) {
    if (out == null || rawResult == null || rawResult.trim().isEmpty()) return;
    try {
      JSONObject obj = new JSONObject(rawResult);
      JSONArray pois = obj.optJSONArray("pois");
      if (pois == null || pois.length() == 0) return;
      int limit = Math.min(pois.length(), 4);
      if (keywords != null && !keywords.trim().isEmpty()) {
        out.append("搜索「").append(keywords.trim()).append("」:\n");
      }
      for (int i = 0; i < limit; i++) {
        JSONObject p = pois.optJSONObject(i);
        if (p == null) continue;
        String name = p.optString("name", "").trim();
        String loc = p.optString("location", "").trim();
        String addr = p.optString("address", "").trim();
        if (name.isEmpty() || loc.isEmpty()) continue;
        out.append("- ").append(name).append(" | location=").append(loc);
        if (!addr.isEmpty()) out.append(" | addr=").append(addr);
        out.append('\n');
      }
    } catch (Throwable ignored) {
    }
  }

  private static List<McpClient.McpTool> getCachedOrFetchTools(
      VoiceAssistantConfig.McpServerConfig srv) throws Exception {
    String key = (srv.url == null ? "" : srv.url.trim()) + "|" + srv.transport;
    long now = System.currentTimeMillis();
    synchronized (MCP_TOOLS_CACHE) {
      CachedTools cached = MCP_TOOLS_CACHE.get(key);
      if (cached != null && now - cached.fetchedAtMs < MCP_TOOLS_CACHE_TTL_MS) {
        return cached.tools;
      }
    }
    long t0 = System.currentTimeMillis();
    List<McpClient.McpTool> fresh = McpClient.listTools(srv);
    AppLog.write(
        "MCP_LIST_OK server="
            + srv.url
            + " count="
            + fresh.size()
            + " ms="
            + (System.currentTimeMillis() - t0),
        null);
    synchronized (MCP_TOOLS_CACHE) {
      MCP_TOOLS_CACHE.put(key, new CachedTools(System.currentTimeMillis(), fresh));
    }
    return fresh;
  }

  private static void invalidateToolsCache(VoiceAssistantConfig.McpServerConfig srv) {
    if (srv == null) return;
    String key = (srv.url == null ? "" : srv.url.trim()) + "|" + srv.transport;
    synchronized (MCP_TOOLS_CACHE) {
      MCP_TOOLS_CACHE.remove(key);
    }
  }

  // Strip generated JSON Schema labels only. Keep descriptions, constraints,
  // property names (including "title"), defaults and the discovery cache intact.
  static JSONObject compactSchema(JSONObject input, String name) throws Exception {
    if (input == null) return null;
    JSONObject schema = new JSONObject(input.toString());
    String title = schema.optString("title", "");
    if (title.equals(name + "Arguments") || title.equals(name + "Input")) schema.remove("title");
    JSONObject properties = schema.optJSONObject("properties");
    if (properties != null) {
      java.util.Iterator<String> keys = properties.keys();
      while (keys.hasNext()) {
        String field = keys.next();
        JSONObject spec = properties.optJSONObject(field);
        if (spec != null && field.replace('_', ' ').equalsIgnoreCase(spec.optString("title", ""))) {
          spec.remove("title");
        }
      }
    }
    return schema;
  }

  private static String sanitizeToolName(
      String original, int serverIdx, Map<String, RemoteToolBinding> existing) {
    String clean = original.replaceAll("[^A-Za-z0-9_-]", "_");
    if (clean.isEmpty()) clean = "tool";
    if (!existing.containsKey(clean) && !LocalAgentTools.isLocalTool(clean)) {
      return clean.length() <= 64 ? clean : clean.substring(0, 64);
    }
    String prefixed = "mcp" + serverIdx + "_" + clean;
    if (prefixed.length() > 64) prefixed = prefixed.substring(0, 64);
    int n = 2;
    String candidate = prefixed;
    while (existing.containsKey(candidate) || LocalAgentTools.isLocalTool(candidate)) {
      String suffix = "_" + n++;
      int maxBase = Math.max(1, 64 - suffix.length());
      candidate = prefixed.substring(0, Math.min(prefixed.length(), maxBase)) + suffix;
    }
    return candidate;
  }

  private static JSONObject postChatCompletions(String endpoint, String apiKey, JSONObject body, int localCount)
      throws Exception {
    HttpURLConnection conn = DirectNet.openConnection(endpoint);
    try {
      conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
      conn.setReadTimeout(READ_TIMEOUT_MS);
      conn.setRequestMethod("POST");
      conn.setDoOutput(true);
      conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
      conn.setRequestProperty("Authorization", "Bearer " + apiKey);
      byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
      try (OutputStream os = conn.getOutputStream()) {
        os.write(payload);
      }
      int code = conn.getResponseCode();
      if (code < 200 || code >= 300) {
        String err = readStream(conn.getErrorStream());
        throw new IOException("火山方舟 API 错误 (" + code + "): " + err);
      }
      String respText = readStream(conn.getInputStream());
      JSONObject response = new JSONObject(respText);
      JSONObject usage = response.optJSONObject("usage");
      JSONObject details = usage == null ? null : usage.optJSONObject("prompt_tokens_details");
      JSONArray tools = body.optJSONArray("tools");
      JSONArray remote = new JSONArray();
      for (int i = localCount; tools != null && i < tools.length(); i++) remote.put(tools.opt(i));
      String metrics = "ARK_USAGE bytes=" + payload.length
          + " affinity=" + (body.has("prompt_cache_key") ? 1 : 0)
          + " tools=" + (tools == null ? 0 : tools.length())
          + " toolBytes=" + (tools == null ? 0 : tools.toString().getBytes(StandardCharsets.UTF_8).length)
          + " mcp=" + remote.length()
          + " mcpBytes=" + (remote.length() == 0 ? 0 : remote.toString().getBytes(StandardCharsets.UTF_8).length)
          + " prompt=" + (usage == null ? -1 : usage.optInt("prompt_tokens", -1))
          + " cached=" + (details == null ? -1 : details.optInt("cached_tokens", -1))
          + " output=" + (usage == null ? -1 : usage.optInt("completion_tokens", -1));
      android.util.Log.i("BTArkUsage", metrics);
      AppLog.write(metrics, null);
      return response;
    } finally {
      conn.disconnect();
    }
  }

  private static String readStream(InputStream in) throws IOException {
    if (in == null) return "";
    try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
      StringBuilder sb = new StringBuilder();
      char[] buf = new char[2048];
      int n;
      while ((n = br.read(buf)) != -1) sb.append(buf, 0, n);
      return sb.toString();
    }
  }
}
