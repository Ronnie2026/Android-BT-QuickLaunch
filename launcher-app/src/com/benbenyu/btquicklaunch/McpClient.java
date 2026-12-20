package com.benbenyu.btquicklaunch;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Lightweight MCP (Model Context Protocol) JSON-RPC 2.0 client over Streamable HTTP and Legacy
 * HTTP+SSE transports.
 */
final class McpClient {
  private static final int CONNECT_TIMEOUT_MS = 10000;
  private static final int READ_TIMEOUT_MS = 25000;
  private static final long SESSION_TTL_MS = 600_000L;
  private static final AtomicInteger NEXT_ID = new AtomicInteger(1);

  private static final class CachedSession {
    final String sessionId;
    final long updatedAtMs;

    CachedSession(String sessionId, long updatedAtMs) {
      this.sessionId = sessionId;
      this.updatedAtMs = updatedAtMs;
    }
  }

  private static final java.util.Map<String, CachedSession> SESSION_CACHE =
      new java.util.HashMap<>();

  private static String serverKey(VoiceAssistantConfig.McpServerConfig server) {
    return (server.url == null ? "" : server.url.trim()) + "|" + server.transport;
  }

  private static String getCachedSession(VoiceAssistantConfig.McpServerConfig server) {
    String key = serverKey(server);
    long now = System.currentTimeMillis();
    synchronized (SESSION_CACHE) {
      CachedSession cs = SESSION_CACHE.get(key);
      if (cs != null && now - cs.updatedAtMs < SESSION_TTL_MS) {
        return cs.sessionId;
      }
      SESSION_CACHE.remove(key);
      return null;
    }
  }

  private static void saveCachedSession(
      VoiceAssistantConfig.McpServerConfig server, String sid) {
    if (sid == null || sid.trim().isEmpty()) return;
    synchronized (SESSION_CACHE) {
      SESSION_CACHE.put(serverKey(server), new CachedSession(sid.trim(), System.currentTimeMillis()));
    }
  }

  private static void clearCachedSession(VoiceAssistantConfig.McpServerConfig server) {
    synchronized (SESSION_CACHE) {
      SESSION_CACHE.remove(serverKey(server));
    }
  }

  static final class McpTool {
    final String name;
    final String description;
    final JSONObject inputSchema;

    McpTool(String name, String description, JSONObject inputSchema) {
      this.name = name;
      this.description = description == null ? "" : description;
      this.inputSchema = inputSchema == null ? new JSONObject() : inputSchema;
    }
  }

  static List<McpTool> listTools(VoiceAssistantConfig.McpServerConfig server) throws Exception {
    if (server == null || server.url == null || server.url.trim().isEmpty()) {
      throw new IllegalArgumentException("MCP Server URL 不能为空");
    }
    String mode = VoiceAssistantConfig.normalizeTransport(server.transport);
    boolean preferSse =
        VoiceAssistantConfig.TRANSPORT_SSE.equals(mode)
            || (VoiceAssistantConfig.TRANSPORT_AUTO.equals(mode)
                && server.url.trim().toLowerCase().endsWith("/sse"));
    if (preferSse) {
      return executeOverSse(server, null, null);
    }
    try {
      return executeOverStreamableHttp(server, null, null);
    } catch (HttpFallbackException fallback) {
      if (VoiceAssistantConfig.TRANSPORT_AUTO.equals(mode)) {
        return executeOverSse(server, null, null);
      }
      throw fallback;
    }
  }

  static boolean isVehicleCommand(String name) {
    return "tesla_navigate_stops".equals(name) || "tesla_wake_vehicle".equals(name);
  }

  private static boolean isCommandRequest(JSONObject payload) {
    JSONObject params = payload.optJSONObject("params");
    return params != null && isVehicleCommand(params.optString("name"));
  }

  static String callTool(
      VoiceAssistantConfig.McpServerConfig server, String toolName, JSONObject arguments)
      throws Exception {
    if (server == null || server.url == null || server.url.trim().isEmpty()) {
      throw new IllegalArgumentException("MCP Server URL 不能为空");
    }
    String mode = VoiceAssistantConfig.normalizeTransport(server.transport);
    boolean preferSse =
        VoiceAssistantConfig.TRANSPORT_SSE.equals(mode)
            || (VoiceAssistantConfig.TRANSPORT_AUTO.equals(mode)
                && server.url.trim().toLowerCase().endsWith("/sse"));
    if (preferSse) {
      AtomicReference<String> out = new AtomicReference<>("");
      executeOverSse(server, toolName, new ToolCallCarrier(arguments, out));
      return out.get();
    }
    try {
      AtomicReference<String> out = new AtomicReference<>("");
      executeOverStreamableHttp(server, toolName, new ToolCallCarrier(arguments, out));
      return out.get();
    } catch (HttpFallbackException fallback) {
      if (!isVehicleCommand(toolName) && VoiceAssistantConfig.TRANSPORT_AUTO.equals(mode)) {
        AtomicReference<String> out = new AtomicReference<>("");
        executeOverSse(server, toolName, new ToolCallCarrier(arguments, out));
        return out.get();
      }
      throw fallback;
    }
  }

  private static final class ToolCallCarrier {
    final JSONObject arguments;
    final AtomicReference<String> resultOut;

    ToolCallCarrier(JSONObject arguments, AtomicReference<String> resultOut) {
      this.arguments = arguments == null ? new JSONObject() : arguments;
      this.resultOut = resultOut;
    }
  }

  private static final class HttpFallbackException extends Exception {
    HttpFallbackException(String message) {
      super(message);
    }
  }

  private static List<McpTool> executeOverStreamableHttp(
      VoiceAssistantConfig.McpServerConfig server, String callToolName, ToolCallCarrier carrier)
      throws Exception {
    // Fast-path: reuse cached MCP session to avoid 2 extra initialize round-trips per tool call.
    if (callToolName != null && carrier != null) {
      String cachedSid = isVehicleCommand(callToolName) ? null : getCachedSession(server);
      // Empty means a successful stateless discovery. Only reuse it for the
      // read-only vehicle list. Never emit a synthetic Mcp-Session-Id header.
      if ("".equals(cachedSid) && !"tesla_list_vehicles".equals(callToolName)) cachedSid = null;
      if (cachedSid != null) {
        try {
          AtomicReference<String> sidRef = new AtomicReference<>(cachedSid.isEmpty() ? null : cachedSid);
          JSONObject callReq = buildCallToolRequest(callToolName, carrier.arguments);
          JSONObject callResp = postStreamable(server, callReq, sidRef, true);
          checkRpcError(callResp, "tools/call");
          saveCachedSession(server, sidRef.get());
          carrier.resultOut.set(extractToolResultText(callResp.optJSONObject("result"), callToolName));
          return null;
        } catch (Exception ignored) {
          clearCachedSession(server);
        }
      }
    }

    AtomicReference<String> sessionId = new AtomicReference<>(null);
    JSONObject initReq = buildInitializeRequest();
    JSONObject initResp = postStreamable(server, initReq, sessionId, true);
    checkRpcError(initResp, "initialize");

    JSONObject initializedNote = new JSONObject();
    initializedNote.put("jsonrpc", "2.0");
    initializedNote.put("method", "notifications/initialized");
    try {
      postStreamable(server, initializedNote, sessionId, false);
    } catch (Exception ignored) {
    }
    saveCachedSession(server, sessionId.get());

    if (callToolName != null && carrier != null) {
      JSONObject callReq = buildCallToolRequest(callToolName, carrier.arguments);
      JSONObject callResp = postStreamable(server, callReq, sessionId, true);
      checkRpcError(callResp, "tools/call");
      saveCachedSession(server, sessionId.get());
      carrier.resultOut.set(extractToolResultText(callResp.optJSONObject("result"), callToolName));
      return null;
    }

    JSONObject listReq = buildListToolsRequest();
    JSONObject listResp = postStreamable(server, listReq, sessionId, true);
    checkRpcError(listResp, "tools/list");
    saveCachedSession(server, sessionId.get());
    List<McpTool> discovered = parseTools(listResp.optJSONObject("result"));
    if (sessionId.get() == null) {
      for (McpTool tool : discovered) {
        if ("tesla_list_vehicles".equals(tool.name)) {
          synchronized (SESSION_CACHE) {
            SESSION_CACHE.put(serverKey(server), new CachedSession("", System.currentTimeMillis()));
          }
          break;
        }
      }
    }
    return discovered;
  }

  private static JSONObject postStreamable(
      VoiceAssistantConfig.McpServerConfig server,
      JSONObject payload,
      AtomicReference<String> sessionId,
      boolean expectResponse)
      throws Exception {
    HttpURLConnection conn = DirectNet.openConnection(server.url.trim());
    try {
      conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
      conn.setReadTimeout(isCommandRequest(payload) ? 130000 : READ_TIMEOUT_MS);
      if (isCommandRequest(payload)) {
        conn.setInstanceFollowRedirects(false);
        conn.setFixedLengthStreamingMode(payload.toString().getBytes(StandardCharsets.UTF_8).length);
      }
      conn.setRequestMethod("POST");
      conn.setDoOutput(true);
      conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
      conn.setRequestProperty("Accept", "application/json, text/event-stream");
      applyHeaders(conn, server.headers);
      if (sessionId.get() != null && !sessionId.get().isEmpty()) {
        conn.setRequestProperty("Mcp-Session-Id", sessionId.get());
      }

      byte[] bodyBytes = payload.toString().getBytes(StandardCharsets.UTF_8);
      try (OutputStream os = conn.getOutputStream()) {
        os.write(bodyBytes);
      }

      int code = conn.getResponseCode();
      String respSession = conn.getHeaderField("Mcp-Session-Id");
      if (respSession != null && !respSession.trim().isEmpty()) {
        sessionId.set(respSession.trim());
      }
      if (code == 404 || code == 405) {
        throw new HttpFallbackException("HTTP " + code + "，尝试回退到 SSE 传输");
      }
      if (code < 200 || code >= 300) {
        String err = readStream(conn.getErrorStream());
        throw new IOException("MCP HTTP 错误 " + code + (err.isEmpty() ? "" : ": " + err));
      }
      if (!expectResponse || code == 202 || code == 204) {
        return new JSONObject();
      }

      String contentType = conn.getContentType();
      if (contentType != null && contentType.toLowerCase().contains("text/event-stream")) {
        int targetId = payload.optInt("id", -1);
        JSONObject found = readSseUntilId(conn.getInputStream(), targetId);
        if (found == null) throw new IOException("MCP SSE 响应未包含目标 JSON-RPC 结果");
        return found;
      }
      String text = readStream(conn.getInputStream());
      if (text.trim().isEmpty()) return new JSONObject();
      return new JSONObject(text);
    } finally {
      conn.disconnect();
    }
  }

  private static List<McpTool> executeOverSse(
      VoiceAssistantConfig.McpServerConfig server, String callToolName, ToolCallCarrier carrier)
      throws Exception {
    final HttpURLConnection sseConn = DirectNet.openConnection(server.url.trim());
    sseConn.setConnectTimeout(CONNECT_TIMEOUT_MS);
    sseConn.setReadTimeout(isVehicleCommand(callToolName) ? 130000 : READ_TIMEOUT_MS);
    sseConn.setRequestMethod("GET");
    sseConn.setRequestProperty("Accept", "text/event-stream");
    applyHeaders(sseConn, server.headers);

    int code = sseConn.getResponseCode();
    if (code < 200 || code >= 300) {
      String err = readStream(sseConn.getErrorStream());
      sseConn.disconnect();
      throw new IOException("MCP SSE 连接失败 (" + code + "): " + err);
    }

    final CountDownLatch endpointLatch = new CountDownLatch(1);
    final AtomicReference<String> postEndpoint = new AtomicReference<>();
    final AtomicReference<Exception> readerError = new AtomicReference<>();
    final Map<Integer, JSONObject> responses = new java.util.concurrent.ConcurrentHashMap<>();
    final AtomicReference<CountDownLatch> waitingLatch = new AtomicReference<>();
    final AtomicInteger waitingId = new AtomicInteger(-1);

    Thread reader =
        new Thread(
            () -> {
              try (BufferedReader br =
                  new BufferedReader(
                      new InputStreamReader(sseConn.getInputStream(), StandardCharsets.UTF_8))) {
                String eventName = "message";
                StringBuilder dataBuf = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) {
                  if (line.isEmpty()) {
                    String data = dataBuf.toString().trim();
                    dataBuf.setLength(0);
                    if (!data.isEmpty()) {
                      if ("endpoint".equalsIgnoreCase(eventName)) {
                        String resolved = resolveEndpointUrl(server.url.trim(), data);
                        postEndpoint.set(resolved);
                        endpointLatch.countDown();
                      } else {
                        try {
                          JSONObject msg = new JSONObject(data);
                          if (msg.has("id")) {
                            int id = msg.optInt("id", -1);
                            responses.put(id, msg);
                            if (id == waitingId.get()) {
                              CountDownLatch latch = waitingLatch.get();
                              if (latch != null) latch.countDown();
                            }
                          }
                        } catch (Exception ignored) {
                        }
                      }
                    }
                    eventName = "message";
                  } else if (line.startsWith("event:")) {
                    eventName = line.substring(6).trim();
                  } else if (line.startsWith("data:")) {
                    if (dataBuf.length() > 0) dataBuf.append('\n');
                    dataBuf.append(line.substring(5).trim());
                  }
                }
              } catch (Exception e) {
                readerError.set(e);
                endpointLatch.countDown();
                CountDownLatch latch = waitingLatch.get();
                if (latch != null) latch.countDown();
              }
            },
            "mcp-sse-reader");
    reader.start();

    try {
      if (!endpointLatch.await(10, TimeUnit.SECONDS) || postEndpoint.get() == null) {
        Exception err = readerError.get();
        throw new IOException(
            "未收到 MCP SSE endpoint 事件" + (err != null ? ": " + err.getMessage() : ""));
      }
      String postUrl = postEndpoint.get();

      JSONObject initReq = buildInitializeRequest();
      JSONObject initResp =
          sendSseRpc(server, postUrl, initReq, responses, waitingId, waitingLatch);
      checkRpcError(initResp, "initialize");

      JSONObject initializedNote = new JSONObject();
      initializedNote.put("jsonrpc", "2.0");
      initializedNote.put("method", "notifications/initialized");
      postJsonOnly(server, postUrl, initializedNote);

      if (callToolName != null && carrier != null) {
        JSONObject callReq = buildCallToolRequest(callToolName, carrier.arguments);
        JSONObject callResp =
            sendSseRpc(server, postUrl, callReq, responses, waitingId, waitingLatch);
        checkRpcError(callResp, "tools/call");
        carrier.resultOut.set(extractToolResultText(callResp.optJSONObject("result"), callToolName));
        return null;
      }

      JSONObject listReq = buildListToolsRequest();
      JSONObject listResp =
          sendSseRpc(server, postUrl, listReq, responses, waitingId, waitingLatch);
      checkRpcError(listResp, "tools/list");
      return parseTools(listResp.optJSONObject("result"));
    } finally {
      sseConn.disconnect();
    }
  }

  private static JSONObject sendSseRpc(
      VoiceAssistantConfig.McpServerConfig server,
      String postUrl,
      JSONObject req,
      Map<Integer, JSONObject> responses,
      AtomicInteger waitingId,
      AtomicReference<CountDownLatch> waitingLatch)
      throws Exception {
    int id = req.getInt("id");
    CountDownLatch latch = new CountDownLatch(1);
    waitingId.set(id);
    waitingLatch.set(latch);

    String directBody = postJsonOnly(server, postUrl, req);
    if (directBody != null && !directBody.trim().isEmpty()) {
      try {
        JSONObject direct = new JSONObject(directBody);
        if (direct.optInt("id", -1) == id) return direct;
      } catch (Exception ignored) {
      }
    }
    if (responses.containsKey(id)) return responses.get(id);
    latch.await(isCommandRequest(req) ? 75 : 20, TimeUnit.SECONDS);
    JSONObject resp = responses.get(id);
    if (resp == null) throw new IOException("等待 MCP 响应超时 (id=" + id + ")");
    return resp;
  }

  private static String postJsonOnly(
      VoiceAssistantConfig.McpServerConfig server, String postUrl, JSONObject payload)
      throws Exception {
    HttpURLConnection conn = DirectNet.openConnection(postUrl);
    try {
      conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
      conn.setReadTimeout(isCommandRequest(payload) ? 130000 : READ_TIMEOUT_MS);
      if (isCommandRequest(payload)) {
        conn.setInstanceFollowRedirects(false);
        conn.setFixedLengthStreamingMode(payload.toString().getBytes(StandardCharsets.UTF_8).length);
      }
      conn.setRequestMethod("POST");
      conn.setDoOutput(true);
      conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
      applyHeaders(conn, server.headers);
      try (OutputStream os = conn.getOutputStream()) {
        os.write(payload.toString().getBytes(StandardCharsets.UTF_8));
      }
      int code = conn.getResponseCode();
      if (code < 200 || code >= 300) {
        String err = readStream(conn.getErrorStream());
        throw new IOException("MCP POST 失败 (" + code + "): " + err);
      }
      return readStream(conn.getInputStream());
    } finally {
      conn.disconnect();
    }
  }

  private static String resolveEndpointUrl(String baseUrl, String endpointData) throws Exception {
    String trimmed = endpointData.trim();
    if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return trimmed;
    URI base = URI.create(baseUrl);
    return base.resolve(trimmed).toString();
  }

  private static JSONObject readSseUntilId(InputStream in, int targetId) throws Exception {
    if (in == null) return null;
    try (BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
      StringBuilder dataBuf = new StringBuilder();
      String line;
      while ((line = br.readLine()) != null) {
        if (line.isEmpty()) {
          String data = dataBuf.toString().trim();
          dataBuf.setLength(0);
          if (!data.isEmpty()) {
            try {
              JSONObject obj = new JSONObject(data);
              if (targetId < 0 || obj.optInt("id", -1) == targetId) return obj;
            } catch (Exception ignored) {
            }
          }
        } else if (line.startsWith("data:")) {
          if (dataBuf.length() > 0) dataBuf.append('\n');
          dataBuf.append(line.substring(5).trim());
        }
      }
      if (dataBuf.length() > 0) {
        try {
          JSONObject obj = new JSONObject(dataBuf.toString().trim());
          if (targetId < 0 || obj.optInt("id", -1) == targetId) return obj;
        } catch (Exception ignored) {
        }
      }
    }
    return null;
  }

  private static JSONObject buildInitializeRequest() throws Exception {
    JSONObject req = new JSONObject();
    req.put("jsonrpc", "2.0");
    req.put("id", NEXT_ID.getAndIncrement());
    req.put("method", "initialize");
    JSONObject params = new JSONObject();
    params.put("protocolVersion", "2025-03-26");
    params.put("capabilities", new JSONObject());
    JSONObject clientInfo = new JSONObject();
    clientInfo.put("name", "BT-QuickLaunch");
    clientInfo.put("version", "1.8.8");
    params.put("clientInfo", clientInfo);
    req.put("params", params);
    return req;
  }

  private static JSONObject buildListToolsRequest() throws Exception {
    JSONObject req = new JSONObject();
    req.put("jsonrpc", "2.0");
    req.put("id", NEXT_ID.getAndIncrement());
    req.put("method", "tools/list");
    req.put("params", new JSONObject());
    return req;
  }

  private static JSONObject buildCallToolRequest(String toolName, JSONObject arguments)
      throws Exception {
    JSONObject req = new JSONObject();
    req.put("jsonrpc", "2.0");
    req.put("id", NEXT_ID.getAndIncrement());
    req.put("method", "tools/call");
    JSONObject params = new JSONObject();
    params.put("name", toolName);
    params.put("arguments", arguments == null ? new JSONObject() : arguments);
    req.put("params", params);
    return req;
  }

  private static void checkRpcError(JSONObject resp, String op) throws IOException {
    if (resp == null) throw new IOException("MCP " + op + " 返回空响应");
    JSONObject err = resp.optJSONObject("error");
    if (err != null) {
      throw new IOException(
          "MCP " + op + " 错误 (" + err.optInt("code", -1) + "): " + err.optString("message", ""));
    }
  }

  private static List<McpTool> parseTools(JSONObject result) {
    List<McpTool> list = new ArrayList<>();
    if (result == null) return list;
    JSONArray arr = result.optJSONArray("tools");
    if (arr == null) return list;
    for (int i = 0; i < arr.length(); i++) {
      JSONObject t = arr.optJSONObject(i);
      if (t == null) continue;
      String name = t.optString("name", "").trim();
      if (name.isEmpty()) continue;
      list.add(
          new McpTool(name, t.optString("description", ""), t.optJSONObject("inputSchema")));
    }
    return list;
  }

  private static String extractToolResultText(JSONObject result, String toolName) {
    if (result == null) return "";
    if (isVehicleCommand(toolName) && result.optBoolean("isError", false)) return "[工具错误]";
    JSONObject structured = result.optJSONObject("structuredContent");
    if (isVehicleCommand(toolName) && structured != null && structured.has("status")) return structured.toString();
    StringBuilder sb = new StringBuilder();
    JSONArray content = result.optJSONArray("content");
    if (content != null) {
      for (int i = 0; i < content.length(); i++) {
        JSONObject item = content.optJSONObject(i);
        if (item == null) continue;
        String text = item.optString("text", "");
        if (!text.isEmpty()) {
          if (sb.length() > 0) sb.append('\n');
          sb.append(text);
        }
      }
    }
    if (sb.length() == 0) return result.toString();
    if (result.optBoolean("isError", false)) return "[工具错误] " + sb;
    return sb.toString();
  }

  private static void applyHeaders(HttpURLConnection conn, Map<String, String> headers) {
    if (headers == null) return;
    for (Map.Entry<String, String> e : headers.entrySet()) {
      if (e.getKey() != null && !e.getKey().trim().isEmpty() && e.getValue() != null) {
        conn.setRequestProperty(e.getKey().trim(), e.getValue());
      }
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
