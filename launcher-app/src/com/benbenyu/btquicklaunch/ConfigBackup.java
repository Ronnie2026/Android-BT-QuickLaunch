package com.benbenyu.btquicklaunch;

import android.content.*;
import android.net.Uri;
import java.io.*;
import java.util.*;
import java.util.zip.*;
import org.json.*;

final class ConfigBackup {
  static void write(Context c, SharedPreferences p, Uri uri) throws Exception {
    JSONObject json = new JSONObject(p.getAll());
    Map<String, byte[]> assets = new HashMap<>();
    for (int i = 0; i < 4; i++) {
      String path = p.getString(i + "icon", "");
      if (!path.isEmpty()) {
        try (InputStream in = new FileInputStream(path)) {
          String name = "icon" + i + ".png";
          assets.put(name, read(in, 4 * 1024 * 1024));
          json.put(i + "icon", name);
        }
      }
    }
    String wallpaper = p.getString("wallpaper", "");
    if (!wallpaper.isEmpty())
      try (InputStream in = c.getContentResolver().openInputStream(Uri.parse(wallpaper))) {
        assets.put("wallpaper", read(in, 16 * 1024 * 1024));
        json.put("wallpaper", "wallpaper");
      }
    try (ZipOutputStream zip = new ZipOutputStream(c.getContentResolver().openOutputStream(uri))) {
      zip.putNextEntry(new ZipEntry("config.json"));
      zip.write(json.toString().getBytes("UTF-8"));
      zip.closeEntry();
      for (Map.Entry<String, byte[]> e : assets.entrySet()) {
        zip.putNextEntry(new ZipEntry(e.getKey()));
        zip.write(e.getValue());
        zip.closeEntry();
      }
    }
  }

  static byte[] read(InputStream in, int max) throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] b = new byte[8192];
    int n;
    while ((n = in.read(b)) != -1) {
      if (out.size() + n > max) throw new IOException("备份文件过大");
      out.write(b, 0, n);
    }
    return out.toByteArray();
  }

  static void restore(Context c, SharedPreferences p, Uri uri) throws Exception {
    Map<String, byte[]> files = new HashMap<>();
    int total = 0;
    try (ZipInputStream zip = new ZipInputStream(c.getContentResolver().openInputStream(uri))) {
      ZipEntry entry;
      while ((entry = zip.getNextEntry()) != null) {
        String name = entry.getName();
        if (!name.matches("config.json|icon[0-3].png|wallpaper") || files.containsKey(name))
          throw new IOException("无效备份");
        byte[] data = read(zip, 16 * 1024 * 1024);
        total += data.length;
        if (total > 32 * 1024 * 1024) throw new IOException("备份过大");
        files.put(name, data);
      }
    }
    if (!files.containsKey("config.json")) throw new IOException("配置缺失");
    JSONObject j = new JSONObject(new String(files.get("config.json"), "UTF-8"));
    Map<String, Object> values = new HashMap<>();
    Iterator<String> keys = j.keys();
    while (keys.hasNext()) {
      String key = keys.next();
      if (!key.matches(
          "[0-3](name|pkg|before|delay|voice|icon)|gpt_voice_mode|background|wallpaper|brightness|breathing|paper_theme|paper_dark|idle_power|keep_screen_on|wifi_beacon_sleep|wifi_beacon_ssid|wifi_beacon_timeout|show_mobile_signal|show_wifi|show_bluetooth|show_hid_battery|show_power|show_net_speed|show_memory|show_vpn_status|show_accessibility_status|show_bt_audio|show_temperature|proxy_guard|proxy_on_boot|proxy_require_jp|proxy_allowed_regions|proxy_apps|sms_bark_enabled|sms_bark_endpoint|sms_webhook_enabled|sms_webhook_url|sms_bark_source|sms_bark_ttl|auto_update_check|update_source_mode|update_gitee_repo|disable_ime|bt_connect_sound|reminder_enabled|reminder_media|reminder_keyboard_connected|reminder_keyboard_disconnected|reminder_keyboard_low|reminder_phone_low|clean_success_sound|clean_success_tone|reminder_tone|reminder_(keyboard_(connected|disconnected|low)|phone_low)_(media|tone)|va_enabled|va_wake_word_enabled|va_wake_words|va_kws_threshold|va_personal_wake_enabled|va_personal_wake_dist|va_ark_endpoint|va_ark_api_key|va_ark_model|va_asr_endpoint|va_asr_api_key|va_asr_model|va_tts_endpoint|va_tts_api_key|va_tts_model|va_tts_voice|va_system_prompt|va_tts_enabled|va_overlay_enabled|va_use_proxy_guard|va_mcp_servers"))
        continue;
      Object value = j.get(key);
      boolean boolKey =
          key.matches("reminder_(enabled|keyboard_connected|keyboard_disconnected|keyboard_low|phone_low)|show_(mobile_signal|wifi|bluetooth|hid_battery|power|net_speed|memory|vpn_status|accessibility_status|bt_audio|temperature)|va_(enabled|wake_word_enabled|personal_wake_enabled|tts_enabled|overlay_enabled|use_proxy_guard)") || key.equals("clean_success_sound") || key.matches("[0-3]voice") || (key.equals("proxy_guard") || key.equals("proxy_on_boot") || key.equals("proxy_require_jp")) || key.equals("breathing") || key.equals("paper_theme") || key.equals("paper_dark") || key.equals("idle_power") || key.equals("keep_screen_on") || key.equals("wifi_beacon_sleep") || key.equals("sms_bark_enabled") || key.equals("sms_webhook_enabled") || key.equals("auto_update_check") || key.equals("disable_ime") || key.equals("bt_connect_sound");
      boolean intKey =
          key.endsWith("delay") || key.equals("background") || key.equals("brightness") || key.equals("wifi_beacon_timeout") || key.equals("sms_bark_ttl") || key.equals("update_source_mode") || key.equals("va_kws_threshold") || key.equals("va_personal_wake_dist");
      if (boolKey && !(value instanceof Boolean)
          || intKey && !(value instanceof Integer)
          || (!boolKey && !intKey && !(value instanceof String))) throw new IOException("配置字段类型无效");
      if (key.endsWith("_tone")
          && !SystemTonePlayer.allowed(value.toString())) throw new IOException("Only bundled system tones are supported");
      if (key.equals("gpt_voice_mode") && !value.equals("direct") && !value.equals("dot"))
        throw new IOException("GPT 语音模式配置无效");
      if (key.endsWith("_media") && !value.equals("voice") && !value.equals("tone"))
        throw new IOException("Invalid reminder media");
      if (key.equals("background") && ((Integer) value < 0 || (Integer) value > 8)
          || key.equals("brightness") && ((Integer) value < 0 || (Integer) value > 100)
          || key.equals("wifi_beacon_timeout") && ((Integer) value < 1 || (Integer) value > 30)
          || key.equals("sms_bark_ttl") && ((Integer) value < 60 || (Integer) value > 86400)
          || key.equals("update_source_mode") && ((Integer) value < 0 || (Integer) value > 1)
          || key.equals("va_kws_threshold") && ((Integer) value < 10 || (Integer) value > 95)
          || key.endsWith("delay") && ((Integer) value < 1000 || (Integer) value > 10000))
        throw new IOException("配置数值超出范围");
      int maxLen = (key.equals("va_mcp_servers") || key.equals("va_system_prompt") || key.equals("va_wake_words")) ? 16384 : 1024;
      if (value instanceof String && value.toString().length() > maxLen)
        throw new IOException("配置文本过长");
      if (key.equals("sms_bark_endpoint")
          && !value.toString().isEmpty()
          && SmsBarkForwarder.normalizeEndpoint(value.toString()).isEmpty())
        throw new IOException("Bark 地址配置无效");
      if (key.equals("sms_webhook_url")
          && !value.toString().isEmpty()
          && SmsBarkForwarder.normalizeWebhookUrl(value.toString()).isEmpty())
        throw new IOException("Webhook 地址配置无效");
      if (key.equals("proxy_allowed_regions")
          && !value.toString().matches("([A-Za-z]{2}(\\s*,\\s*[A-Za-z]{2})*)?"))
        throw new IOException("节点区域配置无效");
      if (key.equals("update_gitee_repo")
          && !value.toString().matches("([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)?"))
        throw new IOException("仓库地址无效");
      if (key.endsWith("pkg") || key.endsWith("before")) {
        if (!(value instanceof String)
            || (!value.equals("") && !value.toString().matches("[A-Za-z0-9_.]+")))
          throw new IOException("应用配置无效");
      }
      if (key.endsWith("icon") || key.equals("wallpaper")) {
        String asset = value.toString();
        if (asset.isEmpty()) {
          values.put(key, "");
          continue;
        }
        if (!files.containsKey(asset)) throw new IOException("图片缺失");
        File target = new File(c.getFilesDir(), "restored-" + UUID.randomUUID() + ".png");
        try (FileOutputStream out = new FileOutputStream(target)) {
          out.write(files.get(asset));
        }
        value =
            key.equals("wallpaper") ? Uri.fromFile(target).toString() : target.getAbsolutePath();
      }
      if (!(value instanceof String || value instanceof Boolean || value instanceof Integer))
        throw new IOException("配置类型无效");
      values.put(key, value);
    }
    SharedPreferences.Editor editor = p.edit();
    for (int i = 0; i < 4; i++)
      for (String field : new String[] {"name", "pkg", "before", "delay", "voice", "icon"})
        editor.remove(i + field);
    editor.remove("wallpaper");
    for (Map.Entry<String, Object> e : values.entrySet()) {
      Object v = e.getValue();
      if (v instanceof Boolean) editor.putBoolean(e.getKey(), (Boolean) v);
      else if (v instanceof Integer) editor.putInt(e.getKey(), (Integer) v);
      else editor.putString(e.getKey(), v.toString());
    }
    if (!editor.commit()) throw new IOException("配置保存失败");
  }
}
