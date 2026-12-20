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
    if (args.length == 1 && "tesla".equals(args[0])) {
      testMcpStreamableHttpRoundTrip();
      System.out.println("PASS offline Tesla MCP transport");
      return;
    }
    String query = "查一下特斯拉车辆列表，我的车在线吗？";
    String cars = "{'response':[{'state':'offline'}],'next_page':null}";
    check("你的特斯拉目前离线。".equals(ArkAgentClient.vehicleOnlineReply(query, cars)), "offline reply");
    check(ArkAgentClient.vehicleOnlineReply(query + "还有多少电", cars) == null, "compound request");
    check(ArkAgentClient.vehicleOnlineReply(query, cars.replace("offline", "unknown")) == null, "unknown state");
    check(ArkAgentClient.vehicleOnlineReply(query, cars.replace("null", "2")) == null, "pagination");
    check(ArkAgentClient.vehicleOnlineReply(query, "{'response':[{},{}]}") == null, "multiple vehicles");
    JSONObject schema = new JSONObject("{'title':'demoArguments','properties':{"
        + "'title':{'title':'Title','type':'string','description':'subject'},"
        + "'max_count':{'title':'Max Count','minimum':1},'x':{'title':'Latitude'}},'required':['title']}");
    JSONObject compact = ArkAgentClient.compactSchema(schema, "demo");
    JSONObject fields = compact.getJSONObject("properties");
    check(schema.has("title") && !compact.has("title"), "preserve cached source");
    check(fields.getJSONObject("title").getString("description").equals("subject")
        && !fields.getJSONObject("title").has("title")
        && fields.getJSONObject("max_count").getInt("minimum") == 1
        && !fields.getJSONObject("max_count").has("title")
        && fields.getJSONObject("x").getString("title").equals("Latitude")
        && compact.getJSONArray("required").getString(0).equals("title"), "preserve tool semantics");
    testConfigAndHeaders();
    testLocalToolsSchema();
    testDefaultSlotsMatching();
    testCloudSpeechWavHeader();
    testMcpStreamableHttpRoundTrip();
    System.out.println("PASS VoiceAssistantConfig, LocalAgentTools, CloudSpeechClient, and McpClient Streamable HTTP");
  }

  private static void testDefaultSlotsMatching() {
    android.content.SharedPreferences emptyPrefs =
        (android.content.SharedPreferences)
            java.lang.reflect.Proxy.newProxyInstance(
                android.content.SharedPreferences.class.getClassLoader(),
                new Class<?>[] {android.content.SharedPreferences.class},
                (proxy, method, args) -> {
                  if ("getString".equals(method.getName()) && args != null && args.length >= 2) {
                    return args[1];
                  }
                  return null;
                });
    check(LocalAgentTools.matchSlot(emptyPrefs, "gpt") == 0, "GPT maps to default slot 0");
    check(LocalAgentTools.matchSlot(emptyPrefs, "高德地图") == 2, "Amap maps to default slot 2");
    check(LocalAgentTools.matchSlot(emptyPrefs, "豆包") == 3, "Doubao maps to default slot 3");
  }

  private static void testCloudSpeechWavHeader() {
    byte[] pcm = new byte[320];
    byte[] wav = CloudSpeechClient.INSTANCE.pcm16ToWav(pcm, 16000, 1);
    check(wav.length == 44 + pcm.length, "WAV length = 44 + pcm");
    check(wav[0] == 'R' && wav[1] == 'I' && wav[2] == 'F' && wav[3] == 'F', "RIFF header");
    check(wav[8] == 'W' && wav[9] == 'A' && wav[10] == 'V' && wav[11] == 'E', "WAVE header");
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
    check(tools.length() == 8, "8 local tools defined");
    check(LocalAgentTools.isLocalTool("launch_desktop_app"), "launch_desktop_app recognized");
    check(LocalAgentTools.isLocalTool("clean_background"), "clean_background recognized");
    check(LocalAgentTools.isLocalTool("adjust_volume"), "adjust_volume recognized");
    check(LocalAgentTools.isLocalTool("lock_screen"), "lock_screen recognized");
    check(LocalAgentTools.isLocalTool("navigate_amap"), "navigate_amap recognized");
    check(LocalAgentTools.isLocalTool("get_device_status"), "get_device_status recognized");
    check(LocalAgentTools.isLocalTool("dismiss_assistant"), "dismiss_assistant recognized");
    LocalAgentTools.DirectResult r = LocalAgentTools.tryLocalDirectCommand(null, "让它滚蛋");
    check(r.handled && LocalAgentTools.consumeDismissed(), "dismiss utterance handled locally");
  }

  private static void testMcpStreamableHttpRoundTrip() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    int port = server.getAddress().getPort();
    java.util.concurrent.atomic.AtomicInteger writes = new java.util.concurrent.atomic.AtomicInteger();
    java.util.concurrent.atomic.AtomicInteger posts = new java.util.concurrent.atomic.AtomicInteger();
    server.createContext(
        "/mcp",
        exchange -> {
          try {
            boolean stateless = exchange.getRequestURI().getPath().endsWith("/stateless");
            if (stateless) {
              posts.incrementAndGet();
              if (exchange.getRequestHeaders().containsKey("Mcp-Session-Id")) throw new java.io.IOException();
            }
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
              if (!stateless) exchange.getResponseHeaders().add("Mcp-Session-Id", "sess-test-1");
            } else if ("tools/list".equals(method)) {
              JSONArray list =
                  new JSONArray()
                      .put(
                          new JSONObject()
                              .put("name", stateless ? "tesla_list_vehicles" : "get_weather")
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
            } else if ("tools/call".equals(method)
                && McpClient.isVehicleCommand(req.getJSONObject("params").getString("name"))) {
              int count = writes.incrementAndGet();
              if (count >= 3) {
                exchange.sendResponseHeaders(503, -1);
                exchange.close();
                return;
              }
              resp.put("result", new JSONObject()
                  .put("isError", count == 2)
                  .put("structuredContent", new JSONObject().put("status", "pending"))
                  .put("content", new JSONArray().put(new JSONObject().put("text", "accepted"))));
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
      String tool = "tesla_navigate_stops";
      srv.transport = VoiceAssistantConfig.TRANSPORT_AUTO;
      String pending = McpClient.callTool(srv, tool, new JSONObject());
      check("pending".equals(new JSONObject(pending).getString("status")), "structured status");
      String error = McpClient.callTool(srv, "tesla_wake_vehicle", new JSONObject());
      check("[工具错误]".equals(error), "isError wins over structured and text content");
      boolean failed = false;
      try {
        McpClient.callTool(srv, tool, new JSONObject());
      } catch (Exception expected) {
        failed = true;
      }
      check(failed && writes.get() == 3, "no session retry or automatic transport fallback");
      srv.url += "/stateless";
      srv.transport = VoiceAssistantConfig.TRANSPORT_STREAMABLE_HTTP;
      McpClient.listTools(srv);
      check(posts.get() == 3, "stateless discovery");
      McpClient.callTool(srv, "tesla_list_vehicles", new JSONObject());
      check(posts.get() == 4, "one POST for stateless vehicle list");
      McpClient.callTool(srv, "get_weather", new JSONObject());
      check(posts.get() == 7, "other tools keep full handshake");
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
