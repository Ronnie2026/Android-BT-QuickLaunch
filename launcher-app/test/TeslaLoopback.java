package com.benbenyu.btquicklaunch;

import android.content.SharedPreferences;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import org.json.JSONObject;

/** Test driver for mcpserver/simulate_tesla.py. Only connects to loopback. */
public final class TeslaLoopback {
  public static void main(String[] args) throws Exception {
    Map<String, String> data = new HashMap<>();
    SharedPreferences prefs = (SharedPreferences) Proxy.newProxyInstance(
        TeslaLoopback.class.getClassLoader(),
        new Class<?>[] {SharedPreferences.class, SharedPreferences.Editor.class},
        (proxy, method, values) -> {
          switch (method.getName()) {
            case "getString": return data.getOrDefault(values[0], (String) values[1]);
            case "putString": data.put((String) values[0], (String) values[1]); return proxy;
            case "remove": data.remove(values[0]); return proxy;
            case "edit": return proxy;
            case "commit": return true;
            default: throw new UnsupportedOperationException(method.getName());
          }
        });
    VoiceAssistantConfig.McpServerConfig srv = new VoiceAssistantConfig.McpServerConfig();
    srv.url = "http://127.0.0.1:" + Integer.parseInt(args[0]) + "/mcp";
    srv.transport = VoiceAssistantConfig.TRANSPORT_AUTO;
    srv.id = "loopback";
    BufferedReader in = new BufferedReader(new InputStreamReader(System.in, "UTF-8"));
    String line;
    while ((line = in.readLine()) != null) {
      JSONObject request = new JSONObject(line);
      String name = request.getString("tool");
      JSONObject params = request.getJSONObject("args");
      if ("list".equals(name)) {
        JSONObject tools = new JSONObject();
        for (McpClient.McpTool tool : McpClient.listTools(srv)) tools.put(tool.name, true);
        System.out.println(tools);
      } else if (request.optBoolean("voice")) {
        String text = ArkAgentClient.vehicleCommand(prefs,
            new ArkAgentClient.RemoteToolBinding(srv, name),
            new JSONObject().put("arguments", params.toString()));
        System.out.println(new JSONObject().put("text", text)
            .put("dispatched", ArkAgentClient.consumeCarNavDispatched()));
      } else {
        System.out.println(new JSONObject(McpClient.callTool(srv, name, params)));
      }
    }
  }
}
