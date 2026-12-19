package com.benbenyu.btquicklaunch;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Looper;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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

  static final String[] DEFAULT_NAMES = {"GPT", "DIIPlay", "高德地图", "豆包"};
  static final String[] DEFAULT_PKGS = {
    "com.openai.chatgpt", "com.shihab.diplay", "com.autonavi.minimap", "com.larus.nova"
  };

  private static volatile boolean appSwitchedFlag = false;
  private static volatile boolean dismissedFlag = false;

  static boolean consumeAppSwitched() {
    boolean v = appSwitchedFlag;
    appSwitchedFlag = false;
    return v;
  }

  static boolean consumeDismissed() {
    boolean v = dismissedFlag;
    dismissedFlag = false;
    return v;
  }

  static final class DirectResult {
    final boolean handled;
    final String reply;

    DirectResult(boolean handled, String reply) {
      this.handled = handled;
      this.reply = reply;
    }
  }

  /**
   * Multi-strategy local NLU fast-path for deterministic device controls (apps, volume, lock
   * screen, memory clean, home) with 0ms latency and zero cloud tokens. Unmatched utterances fall
   * through to cloud LLM + MCP.
   */
  static DirectResult tryLocalDirectCommand(Context c, String utterance) {
    if (utterance == null) return new DirectResult(false, "");
    String raw = utterance.trim();
    if (raw.isEmpty()) return new DirectResult(false, "");
    String norm = normalizeUtterance(raw);
    if (norm.isEmpty()) return new DirectResult(false, "");

    // 0. Dismiss / exit voice assistant immediately
    appSwitchedFlag = false;
    dismissedFlag = false;
    if (isDismissUtterance(norm)) {
      dismissedFlag = true;
      return new DirectResult(true, "");
    }

    // 1. Home / Back to launcher
    if (matchesAny(norm, "回到桌面", "回桌面", "返回桌面", "主屏幕", "主页", "桌面")) {
      goHome(c);
      return new DirectResult(true, "已回到桌面");
    }

    // 2. Clean background / memory
    if (matchesAny(norm, "清理后台", "清后台", "关闭后台", "杀后台", "清理内存", "清内存", "释放内存")) {
      cleanBackground(c);
      return new DirectResult(true, "正在清理后台应用");
    }

    // 3. Lock screen / sleep
    if (matchesAny(norm, "锁屏", "锁定屏幕", "关闭屏幕", "关屏", "息屏", "熄屏", "屏幕关", "休眠")) {
      boolean ok = lockScreen();
      return new DirectResult(true, ok ? "已锁屏" : "锁屏需要 Root 权限");
    }

    // 4. Volume control (mute / unmute / set percent / up / down)
    DirectResult volResult = tryLocalVolumeCommand(c, norm);
    if (volResult != null) return volResult;

    // 5. Launch app (supports "打开高德", "把高德打开", "启动第二个应用", etc.)
    String target = extractAppTarget(norm);
    if (target != null && !target.isEmpty() && target.length() <= 20) {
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
    return new DirectResult(false, "");
  }

  private static boolean isDismissUtterance(String norm) {
    if (matchesAny(
        norm,
        "退下",
        "退下吧",
        "滚",
        "滚蛋",
        "滚吧",
        "走开",
        "停止",
        "停",
        "停下",
        "暂停",
        "退出",
        "关闭",
        "关掉",
        "闭嘴",
        "别说了",
        "不要说了",
        "安静",
        "不用了",
        "不需要",
        "不需要了",
        "算了",
        "没事了",
        "没事",
        "取消",
        "结束",
        "结束对话",
        "再见",
        "拜拜",
        "歇着吧",
        "回去吧",
        "下线")) {
      return true;
    }
    if (norm.length() <= 10) {
      return norm.contains("滚蛋")
          || norm.contains("退下")
          || norm.contains("闭嘴")
          || norm.contains("别说了")
          || norm.contains("不要说了")
          || norm.contains("不用了")
          || norm.contains("没事了")
          || norm.contains("退出语音")
          || norm.contains("停止语音")
          || norm.contains("关闭语音");
    }
    return false;
  }

  private static String normalizeUtterance(String raw) {
    String s = raw.toLowerCase(Locale.ROOT).replaceAll("[\\s，。！？,.!?、~～]+", "");
    // Strip common polite filler prefixes/suffixes iteratively
    String[] prefixes = {"请", "帮我", "帮忙", "麻烦", "给我", "能否", "可以", "把"};
    boolean changed = true;
    while (changed) {
      changed = false;
      for (String p : prefixes) {
        if (s.startsWith(p) && s.length() > p.length()) {
          s = s.substring(p.length());
          changed = true;
        }
      }
    }
    String[] suffixes = {"好吗", "谢谢", "可以吗", "吧", "啊", "呀", "呢", "一下", "一点", "一点点"};
    changed = true;
    while (changed) {
      changed = false;
      for (String suf : suffixes) {
        if (s.endsWith(suf) && s.length() > suf.length()) {
          s = s.substring(0, s.length() - suf.length());
          changed = true;
        }
      }
    }
    return s;
  }

  private static boolean matchesAny(String norm, String... candidates) {
    for (String c : candidates) {
      if (norm.equals(c)) return true;
    }
    return false;
  }

  private static DirectResult tryLocalVolumeCommand(Context c, String norm) {
    if (matchesAny(norm, "静音", "声音关掉", "关闭声音", "别出声", "消音")) {
      return new DirectResult(true, adjustVolume(c, "mute", -1));
    }
    if (matchesAny(norm, "取消静音", "恢复声音", "打开声音", "开启声音")) {
      return new DirectResult(true, adjustVolume(c, "unmute", -1));
    }
    boolean mentionsVolume =
        norm.contains("音量") || norm.contains("声音") || norm.contains("媒体音量");
    if (!mentionsVolume) return null;

    Matcher pctMatcher = Pattern.compile("(\\d{1,3})").matcher(norm);
    if (pctMatcher.find()
        && (norm.contains("到") || norm.contains("为") || norm.contains("成") || norm.contains("设"))) {
      int pct = Integer.parseInt(pctMatcher.group(1));
      return new DirectResult(true, adjustVolume(c, "set", pct));
    }
    if (norm.contains("大")
        || norm.contains("高")
        || norm.contains("加")
        || norm.contains("升")
        || norm.contains("响")
        || norm.contains("太小")
        || norm.contains("听不清")) {
      return new DirectResult(true, adjustVolume(c, "up", -1));
    }
    if (norm.contains("小")
        || norm.contains("低")
        || norm.contains("减")
        || norm.contains("降")
        || norm.contains("轻")
        || norm.contains("太大")
        || norm.contains("太吵")) {
      return new DirectResult(true, adjustVolume(c, "down", -1));
    }
    return null;
  }

  private static String extractAppTarget(String norm) {
    String[] verbs = {"打开", "启动", "进入", "开启", "运行"};
    for (String v : verbs) {
      if (norm.startsWith(v)) {
        String rest = norm.substring(v.length());
        return rest.endsWith("打开") ? rest.substring(0, rest.length() - 2) : rest;
      }
      if (norm.endsWith(v) && norm.length() > v.length()) {
        return norm.substring(0, norm.length() - v.length());
      }
    }
    return null;
  }

  static JSONArray buildToolDefinitions() throws Exception {
    JSONArray tools = new JSONArray();

    tools.put(
        toolDef(
            "launch_desktop_app",
            "仅当用户明确要求打开或启动某个具体应用（如“打开高德”“启动豆包”）时调用；"
                + "严禁在用户查询天气、时间、百科等通用问题时擅自打开其他 AI 应用。",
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
                                .put("description", "是否自动进入应用语音通话；仅在用户明确说“打电话/语音通话”时传 true，默认 false")))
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
            "adjust_volume",
            "调节手机媒体音量：支持调大(up)、调小(down)、静音(mute)、取消静音(unmute)或设置音量百分比(set)。",
            new JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    new JSONObject()
                        .put(
                            "action",
                            new JSONObject()
                                .put("type", "string")
                                .put("enum", new JSONArray().put("up").put("down").put("mute").put("unmute").put("set")))
                        .put(
                            "percent",
                            new JSONObject()
                                .put("type", "integer")
                                .put("description", "仅 action=set 时使用，0 到 100")))
                .put("required", new JSONArray().put("action"))));

    tools.put(
        toolDef(
            "lock_screen",
            "立即锁屏并熄灭手机屏幕。",
            new JSONObject().put("type", "object").put("properties", new JSONObject())));

    tools.put(
        toolDef(
            "navigate_amap",
            "仅当用户明确说出“用高德地图/打开手机高德APP导航”时调用，用于拉起手机端高德地图APP；普通导航默认走特斯拉车机 MCP (tesla_navigate_stops)。",
            new JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    new JSONObject()
                        .put(
                            "destination",
                            new JSONObject()
                                .put("type", "string")
                                .put("description", "真实具体的目的地名称或详细地址（不要传“家/爸爸家”等代词，应先查记忆替换为具体地址）"))
                        .put(
                            "lat",
                            new JSONObject()
                                .put("type", "number")
                                .put("description", "目的地高德 GCJ-02 纬度（如 31.230416）；传入 lat/lon 可直接进入驾车导航"))
                        .put(
                            "lon",
                            new JSONObject()
                                .put("type", "number")
                                .put("description", "目的地高德 GCJ-02 经度（如 121.473701）；传入 lat/lon 可直接进入驾车导航")))
                .put("required", new JSONArray().put("destination"))));

    tools.put(
        toolDef(
            "get_device_status",
            "获取当前车载终端设备状态，包括桌面四个应用位配置、手机电量、网络代理状态及当前 GPS 经纬度坐标（用于查附近地点、当地天气或驾车路线起点）。",
            new JSONObject().put("type", "object").put("properties", new JSONObject())));

    tools.put(
        toolDef(
            "dismiss_assistant",
            "当用户表示退出、停止、退下、闭嘴、不用了、算了、没事了或告别时调用，立即安静退出语音助手。",
            new JSONObject().put("type", "object").put("properties", new JSONObject())));

    return tools;
  }

  static boolean isLocalTool(String name) {
    return "launch_desktop_app".equals(name)
        || "clean_background".equals(name)
        || "go_home".equals(name)
        || "adjust_volume".equals(name)
        || "lock_screen".equals(name)
        || "navigate_amap".equals(name)
        || "get_device_status".equals(name)
        || "dismiss_assistant".equals(name);
  }

  static String executeTool(Context c, String name, JSONObject args) {
    try {
      if ("launch_desktop_app".equals(name)) {
        String target = args == null ? "" : args.optString("target", "").trim();
        boolean withVoice = args != null && args.optBoolean("with_voice", false);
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
      if ("adjust_volume".equals(name)) {
        String action = args == null ? "up" : args.optString("action", "up");
        int pct = args == null ? -1 : args.optInt("percent", -1);
        return adjustVolume(c, action, pct);
      }
      if ("lock_screen".equals(name)) {
        return lockScreen() ? "已锁屏" : "锁屏失败：需要 Root 权限";
      }
      if ("navigate_amap".equals(name)) {
        String dest = args == null ? "" : args.optString("destination", "").trim();
        if (dest.isEmpty()) return "错误：未指定导航目的地 destination";
        double lat = args != null && args.has("lat") ? args.optDouble("lat", Double.NaN) : Double.NaN;
        double lon = args != null && args.has("lon") ? args.optDouble("lon", Double.NaN) : Double.NaN;
        return navigateAmap(c, dest, lat, lon);
      }
      if ("get_device_status".equals(name)) {
        return buildDeviceStatusJson(c).toString();
      }
      if ("dismiss_assistant".equals(name)) {
        dismissedFlag = true;
        return "已退出";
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
      if (pkg.contains("anthropic.claude") && (targetNorm.contains("claude") || targetNorm.contains("克劳德")))
        return i;
      if (pkg.contains("bard") && (targetNorm.contains("gemini") || targetNorm.contains("杰米尼")))
        return i;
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
    appSwitchedFlag = true;
    Intent in = new Intent(c, MainActivity.class);
    in.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    in.putExtra(EXTRA_VOICE_SLOT, slot);
    c.startActivity(in);
  }

  private static void launchPackage(Context c, String pkg, boolean autoSpeak) {
    appSwitchedFlag = true;
    Intent in = new Intent(c, MainActivity.class);
    in.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    in.putExtra(EXTRA_VOICE_PKG, pkg);
    in.putExtra(EXTRA_VOICE_AUTO_SPEAK, autoSpeak);
    c.startActivity(in);
  }

  private static void cleanBackground(Context c) {
    appSwitchedFlag = true;
    Intent in = new Intent(c, MainActivity.class);
    in.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    in.putExtra("button_action", 3);
    c.startActivity(in);
  }

  private static void goHome(Context c) {
    appSwitchedFlag = true;
    Intent in = new Intent(c, MainActivity.class);
    in.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    c.startActivity(in);
  }

  private static String adjustVolume(Context c, String action, int percent) {
    AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
    if (am == null) return "无法获取音频服务";
    int stream = AudioManager.STREAM_MUSIC;
    int max = am.getStreamMaxVolume(stream);
    int cur = am.getStreamVolume(stream);
    if ("mute".equals(action)) {
      am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI);
      return "已静音";
    }
    if ("unmute".equals(action)) {
      am.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI);
      return "已恢复声音";
    }
    if ("set".equals(action) && percent >= 0) {
      int clamped = Math.max(0, Math.min(100, percent));
      int target = Math.round(max * (clamped / 100f));
      am.setStreamVolume(stream, target, AudioManager.FLAG_SHOW_UI);
      return "音量已调至 " + clamped + "%";
    }
    if ("down".equals(action)) {
      int step = Math.max(1, max / 8);
      int next = Math.max(0, cur - step);
      am.setStreamVolume(stream, next, AudioManager.FLAG_SHOW_UI);
      int pct = max > 0 ? Math.round(next * 100f / max) : 0;
      return "音量已调小至 " + pct + "%";
    }
    int step = Math.max(1, max / 8);
    int next = Math.min(max, cur + step);
    am.setStreamVolume(stream, next, AudioManager.FLAG_SHOW_UI);
    int pct = max > 0 ? Math.round(next * 100f / max) : 0;
    return "音量已调大至 " + pct + "%";
  }

  private static boolean lockScreen() {
    try {
      Process p = new ProcessBuilder("su", "-c", "input keyevent KEYCODE_SLEEP").start();
      if (!p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
        p.destroy();
        return false;
      }
      boolean ok = p.exitValue() == 0;
      if (ok) appSwitchedFlag = true;
      return ok;
    } catch (Throwable t) {
      return false;
    }
  }

  private static String navigateAmap(Context c, String destination, double lat, double lon) {
    appSwitchedFlag = true;
    boolean hasCoords =
        !Double.isNaN(lat)
            && !Double.isNaN(lon)
            && Math.abs(lat) > 0.001
            && Math.abs(lon) > 0.001
            && lat >= -90.0
            && lat <= 90.0
            && lon >= -180.0
            && lon <= 180.0;
    try {
      String uriStr =
          hasCoords
              ? ("androidamap://navi?sourceApplication=btquicklaunch&poiname="
                  + Uri.encode(destination)
                  + "&lat="
                  + lat
                  + "&lon="
                  + lon
                  + "&dev=0&style=2")
              : ("androidamap://route?sourceApplication=btquicklaunch&dname="
                  + Uri.encode(destination)
                  + "&dev=0&t=0");
      Intent in = new Intent(Intent.ACTION_VIEW, Uri.parse(uriStr));
      in.setPackage("com.autonavi.minimap");
      in.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
      c.startActivity(in);
      return hasCoords
          ? ("已开启高德地图直接导航至：" + destination)
          : ("已打开高德地图规划路线至：" + destination);
    } catch (Throwable t) {
      launchPackage(c, "com.autonavi.minimap", false);
      return "已打开高德地图，请确认目的地：" + destination;
    }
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
    root.put("network_connected", ProxyGuard.baseNetwork(c));
    JSONObject loc = readLastLocationJson(c);
    if (loc != null) root.put("location", loc);
    return root;
  }

  private static final long MAX_LOCATION_AGE_SEC = 180L;
  private static final long FRESH_FIX_TIMEOUT_MS = 3500L;
  private static volatile Location prewarmedLocation = null;
  private static volatile long prewarmStartedAtMs = 0L;

  /**
   * Asynchronously refreshes a fresh GPS/Network fix when voice capture starts, so that by the
   * time the user finishes speaking and the LLM invokes get_device_status, a fresh coordinate is
   * already cached (0ms wait instead of 3.5s).
   */
  static void prewarmLocationAsync(final Context c) {
    if (c == null) return;
    long now = System.currentTimeMillis();
    Location prev = prewarmedLocation;
    if (prev != null && (now - prev.getTime()) / 1000L <= 60L) return;
    if (now - prewarmStartedAtMs < 5000L) return;
    prewarmStartedAtMs = now;
    Thread t =
        new Thread(
            () -> {
              try {
                if (c.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                    != PackageManager.PERMISSION_GRANTED) return;
                LocationManager lm =
                    (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
                if (lm == null) return;
                boolean gps = false;
                boolean net = false;
                try {
                  gps = lm.isProviderEnabled(LocationManager.GPS_PROVIDER);
                } catch (Throwable ignored) {
                }
                try {
                  net = lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
                } catch (Throwable ignored) {
                }
                if (!gps && !net) return;
                Location fresh = requestFreshLocation(lm, gps, net);
                if (fresh != null) {
                  prewarmedLocation = fresh;
                }
              } catch (Throwable ignored) {
              }
            },
            "loc-prewarm");
    t.setDaemon(true);
    t.start();
  }

  private static JSONObject readLastLocationJson(Context c) {
    try {
      if (c.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
          != PackageManager.PERMISSION_GRANTED) {
        return new JSONObject()
            .put("available", false)
            .put("weak_signal", true)
            .put("reason", "未授予手机定位权限");
      }
      LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
      if (lm == null) {
        return new JSONObject()
            .put("available", false)
            .put("weak_signal", true)
            .put("reason", "定位服务不可用");
      }
      boolean gpsEnabled = false;
      boolean netEnabled = false;
      try {
        gpsEnabled = lm.isProviderEnabled(LocationManager.GPS_PROVIDER);
      } catch (Throwable ignored) {
      }
      try {
        netEnabled = lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
      } catch (Throwable ignored) {
      }
      if (!gpsEnabled && !netEnabled) {
        return new JSONObject()
            .put("available", false)
            .put("weak_signal", true)
            .put("reason", "系统定位开关未开启");
      }

      long now = System.currentTimeMillis();
      Location bestCached = prewarmedLocation;
      for (String provider :
          new String[] {
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
          }) {
        try {
          Location cand = lm.getLastKnownLocation(provider);
          if (cand != null && (bestCached == null || cand.getTime() > bestCached.getTime())) {
            bestCached = cand;
          }
        } catch (Throwable ignored) {
        }
      }

      long cachedAgeSec =
          bestCached == null ? Long.MAX_VALUE : Math.max(0L, (now - bestCached.getTime()) / 1000L);
      Location chosen = null;
      if (bestCached != null && cachedAgeSec <= MAX_LOCATION_AGE_SEC) {
        chosen = bestCached;
      } else {
        chosen = requestFreshLocation(lm, gpsEnabled, netEnabled);
        if (chosen != null) prewarmedLocation = chosen;
      }

      if (chosen == null) {
        long staleMin = bestCached == null ? -1L : Math.max(1L, cachedAgeSec / 60L);
        String msg =
            staleMin > 0
                ? ("当前定位信号弱，无法获取实时GPS位置（上次缓存已过期约" + staleMin + "分钟，已丢弃）")
                : "当前定位信号弱，无法获取实时GPS位置";
        AppLog.write("LOC_WEAK_SIGNAL staleMin=" + staleMin, null);
        return new JSONObject()
            .put("available", false)
            .put("weak_signal", true)
            .put("reason", msg);
      }

      JSONObject obj = new JSONObject();
      obj.put("available", true);
      obj.put("weak_signal", false);
      obj.put("provider", chosen.getProvider());
      obj.put("lat", Math.round(chosen.getLatitude() * 1_000_000.0) / 1_000_000.0);
      obj.put("lon", Math.round(chosen.getLongitude() * 1_000_000.0) / 1_000_000.0);
      obj.put("amap_location", obj.getDouble("lon") + "," + obj.getDouble("lat"));
      obj.put("accuracy_m", Math.round(chosen.getAccuracy()));
      long ageSec = Math.max(0L, (System.currentTimeMillis() - chosen.getTime()) / 1000L);
      obj.put("age_sec", ageSec);
      AppLog.write(
          "LOC_OK provider="
              + chosen.getProvider()
              + " ageSec="
              + ageSec
              + " acc="
              + Math.round(chosen.getAccuracy()),
          null);
      return obj;
    } catch (Throwable t) {
      AppLog.write("LOC_ERR " + t.getMessage(), t);
      try {
        return new JSONObject()
            .put("available", false)
            .put("weak_signal", true)
            .put("reason", "获取定位异常");
      } catch (Throwable ignored) {
        return null;
      }
    }
  }

  private static Location requestFreshLocation(
      LocationManager lm, boolean gpsEnabled, boolean netEnabled) {
    final AtomicReference<Location> result = new AtomicReference<>();
    final CountDownLatch latch = new CountDownLatch(1);
    final LocationListener listener =
        new LocationListener() {
          @Override
          public void onLocationChanged(Location location) {
            if (location != null && result.compareAndSet(null, location)) {
              latch.countDown();
            }
          }

          @Override
          public void onStatusChanged(String provider, int status, Bundle extras) {}

          @Override
          public void onProviderEnabled(String provider) {}

          @Override
          public void onProviderDisabled(String provider) {}
        };
    try {
      Looper looper = Looper.getMainLooper();
      if (gpsEnabled) {
        try {
          lm.requestSingleUpdate(LocationManager.GPS_PROVIDER, listener, looper);
        } catch (Throwable ignored) {
        }
      }
      if (netEnabled) {
        try {
          lm.requestSingleUpdate(LocationManager.NETWORK_PROVIDER, listener, looper);
        } catch (Throwable ignored) {
        }
      }
      latch.await(FRESH_FIX_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    } catch (Throwable ignored) {
    } finally {
      try {
        lm.removeUpdates(listener);
      } catch (Throwable ignored) {
      }
    }
    return result.get();
  }
}
