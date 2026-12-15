package com.benbenyu.btquicklaunch;

import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

public final class VoiceAssistantChecks {
  public static void main(String[] args) throws Exception {
    testConfigAndHeaders();
    testLocalToolsSchema();
    testMcpStreamableHttpRoundTrip();
    testVoiceprintDtwMatching();
    System.out.println("PASS VoiceAssistantConfig, LocalAgentTools, VoiceprintWakeEngine, and McpClient Streamable HTTP");
  }

  private static void testVoiceprintDtwMatching() {
    // Same spectral contour at different speeds/volumes vs different frequency
    short[] ref = synthToneSeq(new double[] {400, 900, 600}, 12000, 8000);
    short[] sameDiffSpeed = synthToneSeq(new double[] {400, 900, 600}, 15000, 4000);
    short[] diffWord = synthToneSeq(new double[] {2200, 350, 2600}, 12000, 8000);

    float[][] fRef = VoiceprintWakeEngine.extractNormalizedFeatures(ref);
    float[][] fSame = VoiceprintWakeEngine.extractNormalizedFeatures(sameDiffSpeed);
    float[][] fDiff = VoiceprintWakeEngine.extractNormalizedFeatures(diffWord);

    check(fRef != null && fSame != null && fDiff != null, "features extracted");
    double dSame = VoiceprintWakeEngine.dtwDistance(fRef, fSame);
    double dDiff = VoiceprintWakeEngine.dtwDistance(fRef, fDiff);
    check(dSame < dDiff, "same contour DTW distance (" + dSame + ") < different (" + dDiff + ")");
  }

  private static short[] synthToneSeq(double[] freqs, int totalSamples, double amp) {
    short[] out = new short[totalSamples];
    int seg = totalSamples / freqs.length;
    for (int i = 0; i < totalSamples; i++) {
      double f = freqs[Math.min(freqs.length - 1, i / seg)];
      out[i] = (short) (Math.sin(2.0 * Math.PI * f * i / 16000.0) * amp);
    }
    return out;
  }

  private static void testConfigAndHeaders() throws Exception {
    Map<String, String> parsed =
        VoiceAssistantConfig.parseHeadersText("Authorization: Bearer tok123\nX-Env: prod\n");
    check("Bearer tok123".equals(parsed.get("Authorization")), "Authorization header parsed");
    check("prod".equals(parsed.get("X-Env")), "X-Env header parsed");

    VoiceAssistantConfig.McpServerConfig cfg = new VoiceAssistantConfig.McpServerConfig();
    cfg.id = "s1";
    cfg.name = "Home";
    cfg.url = "http://127.0.0.1:8080/mcp";
    cfg.transport = "unknown_mode";
    cfg.enabled = true;
    cfg.headers = parsed;

    JSONObject json = cfg.toJson();
    VoiceAssistantConfig.McpServerConfig restored =
        VoiceAssistantConfig.McpServerConfig.fromJson(json);
    check(VoiceAssistantConfig.TRANSPORT_AUTO.equals(restored.transport), "unknown transport normalized to auto");
    check("Home".equals(restored.name), "server name roundtrip");
    check("Bearer tok123".equals(restored.headers.get("Authorization")), "headers roundtrip");
  }

  private static void testLocalToolsSchema() throws Exception {
    JSONArray tools = LocalAgentTools.buildToolDefinitions();
    check(tools.length() == 4, "4 local tools defined");
    check(LocalAgentTools.isLocalTool("launch_desktop_app"), "launch_desktop_app recognized");
    check(LocalAgentTools.isLocalTool("clean_background"), "clean_background recognized");
  }

  private static void testMcpStreamableHttpRoundTrip() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    int port = server.getAddress().getPort();
    server.createContext(
        "/mcp",
        exchange -> {
          try {
            byte[] reqBytes = readAll(exchange.getRequestBody());
            String reqStr = new String(reqBytes, StandardCharsets.UTF_8);
            JSONObject req = new JSONObject(reqStr);
            String method = req.optString("method", "");
            int id = req.optInt("id", -1);
            if ("notifications/initialized".equals(method)) {
              exchange.sendResponseHeaders(202, -1);
              exchange.close();
              return;
            }
            JSONObject resp = new JSONObject();
            resp.put("jsonrpc", "2.0");
            resp.put("id", id);
            if ("initialize".equals(method)) {
              resp.put(
                  "result",
                  new JSONObject()
                      .put("protocolVersion", "2025-03-26")
                      .put("capabilities", new JSONObject()));
              exchange.getResponseHeaders().add("Mcp-Session-Id", "sess-test-1");
            } else if ("tools/list".equals(method)) {
              JSONArray list =
                  new JSONArray()
                      .put(
                          new JSONObject()
                              .put("name", "get_weather")
                              .put("description", "查询城市天气")
                              .put(
                                  "inputSchema",
                                  new JSONObject()
                                      .put("type", "object")
                                      .put(
                                          "properties",
                                          new JSONObject()
                                              .put("city", new JSONObject().put("type", "string")))));
              resp.put("result", new JSONObject().put("tools", list));
            } else if ("tools/call".equals(method)) {
              String city = req.getJSONObject("params").getJSONObject("arguments").optString("city");
              JSONArray content =
                  new JSONArray().put(new JSONObject().put("type", "text").put("text", city + " 晴 22°C"));
              resp.put("result", new JSONObject().put("content", content));
            }
            byte[] out = resp.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            try (OutputStream os = exchange.getResponseBody()) {
              os.write(out);
            }
          } catch (Exception e) {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
          }
        });
    server.start();
    try {
      VoiceAssistantConfig.McpServerConfig srv = new VoiceAssistantConfig.McpServerConfig();
      srv.url = "http://127.0.0.1:" + port + "/mcp";
      srv.transport = VoiceAssistantConfig.TRANSPORT_STREAMABLE_HTTP;
      srv.enabled = true;

      List<McpClient.McpTool> tools = McpClient.listTools(srv);
      check(tools.size() == 1 && "get_weather".equals(tools.get(0).name), "tools/list returned get_weather");

      String res = McpClient.callTool(srv, "get_weather", new JSONObject().put("city", "上海"));
      check("上海 晴 22°C".equals(res), "tools/call returned expected weather text: " + res);
    } finally {
      server.stop(0);
    }
  }

  private static byte[] readAll(InputStream in) throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] buf = new byte[1024];
    int n;
    while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
    return out.toByteArray();
  }

  private static void check(boolean cond, String msg) {
    if (!cond) throw new AssertionError(msg);
  }
}
