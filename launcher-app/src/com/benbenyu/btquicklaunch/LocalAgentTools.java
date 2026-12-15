package com.benbenyu.btquicklaunch;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.BatteryManager;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Local device control tools exposed both for instant offline command matching and as OpenAI
 * function-calling tools for the cloud Ark (Doubao) agent.
 */
final class LocalAgentTools {
  static final String EXTRA_VOICE_SLOT = "voice_launch_slot";
  static final String EXTRA_VOICE_PKG = "voice_launch_pkg";
  static final String EXTRA_VOICE_AUTO_SPEAK = "voice_launch_auto_speak";

  private static final String[] DEFAULT_NAMES = {"豆包", "Grok", "Gemini", "ChatGPT"};
  private static final String[] DEFAULT_PKGS = {
    "com.larus.nova", "ai.x.grok", "com.google.android.apps.bard", "com.openai.chatgpt"
  };

  static final class DirectResult {
    final boolean handled;
    final String reply;

    DirectResult(boolean handled, String reply) {
      this.handled = handled;
      this.reply = reply;
    }
  }

  /** Fast-path matching for deterministic local launcher commands without hitting cloud LLM. */
  static DirectResult tryLocalDirectCommand(Context c, String utterance) {
    if (utterance == null) return new DirectResult(false, "");
    String raw = utterance.trim();
    if (raw.isEmpty()) return new DirectResult(false, "");
    String norm = raw.toLowerCase(Locale.ROOT).replaceAll("[\\s，。！？,.!?]+", "");

    if (norm.equals("回到桌面") || norm.equals("回桌面") || norm.equals("返回桌面") || norm.equals("主页")) {
      goHome(c);
      return new DirectResult(true, "已回到桌面");
    }
    if (norm.equals("清理后台") || norm.equals("清后台") || norm.equals("关闭后台") || norm.equals("杀后台")) {
      cleanBackground(c);
      return new DirectResult(true, "正在清理后台应用");
    }

    if (norm.startsWith("打开") || norm.startsWith("启动") || norm.startsWith("进入")) {
      String target = norm.substring(2);
      if (!target.isEmpty() && target.length() <= 16) {
        int slot = matchSlot(c.getSharedPreferences("home", 0), target);
        if (slot >= 0) {
          String appName = slotName(c.getSharedPreferences("home", 0), slot);
          launchSlot(c, slot);
          return new DirectResult(true, "正在打开" + appName);
        }
        String pkg = findInstalledAppByName(c, target);
        if (pkg != null) {
          launchPackage(c, pkg, false);
          return new DirectResult(true, "正在打开" + target);
        }
      }
    }
    return new DirectResult(false, "");
  }

  static JSONArray buildToolDefinitions() throws Exception {
    JSONArray tools = new JSONArray();

    tools.put(
        toolDef(
            "launch_desktop_app",
            "启动手机桌面或本机已安装的指定应用（如豆包、ChatGPT、Gemini、Grok、导航或音乐等）。",
            new JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    new JSONObject()
                        .put(
                            "target",
                            new JSONObject()
                                .put("type", "string")
                                .put("description", "应用名称、包名或桌面位置编号（1到4）"))
                        .put(
                            "with_voice",
                            new JSONObject()
                                .put("type", "boolean")
                                .put("description", "是否自动进入应用语音通话（仅支持的应用有效，默认 true）")))
                .put("required", new JSONArray().put("target"))));

    tools.put(
        toolDef(
            "clean_background",
            "清理手机后台运行的应用以释放内存。",
            new JSONObject().put("type", "object").put("properties", new JSONObject())));

    tools.put(
        toolDef(
            "go_home",
            "返回 BT QuickLaunch 车载主桌面。",
            new JSONObject().put("type", "object").put("properties", new JSONObject())));

    tools.put(
        toolDef(
            "get_device_status",
            "获取当前车载终端设备状态，包括桌面四个应用位配置、手机电量、网络和代理状态。",
            new JSONObject().put("type", "object").put("properties", new JSONObject())));

    return tools;
  }

  static boolean isLocalTool(String name) {
    return "launch_desktop_app".equals(name)
        || "clean_background".equals(name)
        || "go_home".equals(name)
        || "get_device_status".equals(name);
  }

  static String executeTool(Context c, String name, JSONObject args) {
    try {
      if ("launch_desktop_app".equals(name)) {
        String target = args == null ? "" : args.optString("target", "").trim();
        boolean withVoice = args == null || args.optBoolean("with_voice", true);
        if (target.isEmpty()) return "错误：未指定要打开的应用 target";
        SharedPreferences p = c.getSharedPreferences("home", 0);
        int slot = matchSlot(p, target.toLowerCase(Locale.ROOT));
        if (slot >= 0) {
          if (withVoice) {
            launchSlot(c, slot);
          } else {
            launchPackage(c, slotPkg(p, slot), false);
          }
          return "已触发启动桌面应用位置 " + (slot + 1) + "（" + slotName(p, slot) + "）";
        }
        String pkg = findInstalledAppByName(c, target);
        if (pkg != null) {
          launchPackage(c, pkg, withVoice);
          return "已启动应用：" + target + " (" + pkg + ")";
        }
        return "未在桌面或本机找到匹配应用：" + target;
      }
      if ("clean_background".equals(name)) {
        cleanBackground(c);
        return "已发送清理后台指令";
      }
      if ("go_home".equals(name)) {
        goHome(c);
        return "已返回 BT QuickLaunch 桌面";
      }
      if ("get_device_status".equals(name)) {
        return buildDeviceStatusJson(c).toString();
      }
    } catch (Exception e) {
      return "执行本机工具失败：" + e.getMessage();
    }
    return "未知本机工具：" + name;
  }

  private static JSONObject toolDef(String name, String description, JSONObject parameters)
      throws Exception {
    JSONObject fn = new JSONObject();
    fn.put("name", name);
    fn.put("description", description);
    fn.put("parameters", parameters);
    JSONObject tool = new JSONObject();
    tool.put("type", "function");
    tool.put("function", fn);
    return tool;
  }

  static int matchSlot(SharedPreferences p, String targetNorm) {
    if (targetNorm.equals("1") || targetNorm.contains("第一个") || targetNorm.contains("位置1") || targetNorm.contains("位置一"))
      return 0;
    if (targetNorm.equals("2") || targetNorm.contains("第二个") || targetNorm.contains("位置2") || targetNorm.contains("位置二"))
      return 1;
    if (targetNorm.equals("3") || targetNorm.contains("第三个") || targetNorm.contains("位置3") || targetNorm.contains("位置三"))
      return 2;
    if (targetNorm.equals("4") || targetNorm.contains("第四个") || targetNorm.contains("位置4") || targetNorm.contains("位置四"))
      return 3;

    for (int i = 0; i < 4; i++) {
      String name = slotName(p, i).toLowerCase(Locale.ROOT);
      String pkg = slotPkg(p, i).toLowerCase(Locale.ROOT);
      if (targetNorm.equals(name) || targetNorm.equals(pkg)) return i;
      if (name.contains(targetNorm) || targetNorm.contains(name)) return i;
      if (pkg.contains("chatgpt") && (targetNorm.contains("gpt") || targetNorm.contains("chatgpt")))
        return i;
      if (pkg.contains("larus.nova") && (targetNorm.contains("豆包") || targetNorm.contains("doubao")))
        return i;
      if (pkg.contains("bard") && (targetNorm.contains("gemini") || targetNorm.contains("杰米尼")))
        return i;
      if (pkg.contains("grok") && targetNorm.contains("grok")) return i;
    }
    return -1;
  }

  private static String slotName(SharedPreferences p, int i) {
    String v = p.getString(i + "name", "");
    return v.isEmpty() ? DEFAULT_NAMES[i] : v;
  }

  private static String slotPkg(SharedPreferences p, int i) {
    String v = p.getString(i + "pkg", "");
    return v.isEmpty() ? DEFAULT_PKGS[i] : v;
  }

  private static void launchSlot(Context c, int slot) {
    Intent in = new Intent(c, MainActivity.class);
    in.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    in.putExtra(EXTRA_VOICE_SLOT, slot);
    c.startActivity(in);
  }

  private static void launchPackage(Context c, String pkg, boolean autoSpeak) {
    Intent in = new Intent(c, MainActivity.class);
    in.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    in.putExtra(EXTRA_VOICE_PKG, pkg);
    in.putExtra(EXTRA_VOICE_AUTO_SPEAK, autoSpeak);
    c.startActivity(in);
  }

  private static void cleanBackground(Context c) {
    Intent in = new Intent(c, MainActivity.class);
    in.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    in.putExtra("button_action", 3);
    c.startActivity(in);
  }

  private static void goHome(Context c) {
    Intent in = new Intent(c, MainActivity.class);
    in.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    c.startActivity(in);
  }

  private static String findInstalledAppByName(Context c, String query) {
    PackageManager pm = c.getPackageManager();
    Intent main = new Intent(Intent.ACTION_MAIN, null);
    main.addCategory(Intent.CATEGORY_LAUNCHER);
    List<ResolveInfo> apps = pm.queryIntentActivities(main, 0);
    String q = query.toLowerCase(Locale.ROOT);
    for (ResolveInfo info : apps) {
      String pkg = info.activityInfo.packageName;
      if (pkg.equalsIgnoreCase(query)) return pkg;
      CharSequence labelCs = info.loadLabel(pm);
      String label = labelCs == null ? "" : labelCs.toString().toLowerCase(Locale.ROOT);
      if (label.equals(q) || label.contains(q) || q.contains(label)) {
        return pkg;
      }
    }
    return null;
  }

  private static JSONObject buildDeviceStatusJson(Context c) throws Exception {
    SharedPreferences p = c.getSharedPreferences("home", 0);
    JSONObject root = new JSONObject();
    JSONArray slots = new JSONArray();
    for (int i = 0; i < 4; i++) {
      JSONObject s = new JSONObject();
      s.put("slot", i + 1);
      s.put("name", slotName(p, i));
      s.put("package", slotPkg(p, i));
      slots.put(s);
    }
    root.put("desktop_apps", slots);

    Intent bat = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
    if (bat != null) {
      int level = bat.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
      int scale = bat.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
      int pct = scale > 0 ? (level * 100 / scale) : -1;
      root.put("battery_percent", pct);
    }
    ProxyGuard.Status net = ProxyGuard.check(c);
    root.put("network_connected", net.baseNetwork);
    root.put("proxy_ready", net.proxyRunning());
    return root;
  }
}
