package com.benbenyu.btquicklaunch;

import android.app.*;
import android.content.*;
import android.content.pm.*;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.util.*;

public class MainActivity extends Activity {
  FrameLayout desktopRoot, cleanFeedback;
  SystemTonePlayer cleanTone, tonePreview;
  OfflineVoiceAlerts voicePreview;
  final Handler feedbackHandler = new Handler();
  IdlePower idlePower;
  WifiBeaconGuard wifiBeaconGuard;
  Runnable pendingWifiBeaconAction;
  NetIndicators networkIndicators;
  MemoryIndicator memoryIndicator;
  PowerIndicator powerIndicator;
  CircularIconView[] activityIcons = new CircularIconView[4];
  Handler statusHandler = new Handler();
  boolean desktopVisible = false, statusChecking = false, statusRefreshRequested = false;
  final Runnable statusTick = () -> refreshProcesses();

  void refreshProcesses() {
    if (!desktopVisible) return;
    if (statusChecking) { statusRefreshRequested = true; return; }
    statusChecking = true;
    String[] packages = new String[4];
    for (int i = 0; i < 4; i++) packages[i] = get(i, "pkg", pkgs[i]);
    new Thread(
            () -> {
              Set<String> running = java.util.concurrent.ConcurrentHashMap.newKeySet();
              boolean valid = false;
              java.lang.Process proc = null;
              try {
                proc =
                    new ProcessBuilder("su", "-c", "ps -A -o NAME")
                        .redirectErrorStream(true)
                        .start();
                final java.lang.Process child = proc;
                Thread reader =
                    new Thread(
                        () -> {
                          try {
                            java.io.BufferedReader r =
                                new java.io.BufferedReader(
                                    new java.io.InputStreamReader(child.getInputStream()));
                            String line;
                            while ((line = r.readLine()) != null) running.add(line.trim());
                          } catch (Exception ignored) {
                          }
                        });
                reader.start();
                if (proc.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) {
                  reader.join(500);
                  valid = proc.exitValue() == 0 && !reader.isAlive();
                } else proc.destroy();
              } catch (Exception ignored) {
              }
              final boolean ok = valid;
              final ProxyGuard.Status proxyStatus =
                  p.getBoolean("show_vpn_status", true) ? ProxyGuard.check(this, false) : null;
              statusHandler.post(
                  () -> {
                    statusChecking = false;
                    if (!desktopVisible) return;
                    if (vpnIcon != null && proxyStatus != null) {
                      boolean ready = proxyStatus.ready();
                      boolean becameReady = !lastVpnReady && ready;
                      lastVpnReady = ready;
                      vpnIcon.connected = ready;
                      vpnIcon.invalidate();
                      vpnIcon.setContentDescription(ready ? "VPN 代理已就绪" : "VPN 代理未就绪");
                      updateVpnRegionBadge(ready, becameReady);
                    }
                    updateAccessibilityBadge();
                    for (int i = 0; i < 4; i++) {
                      if (!packages[i].equals(get(i, "pkg", pkgs[i]))) continue;
                      boolean active = false;
                      if (ok) active = processActive(running, packages[i]);
                      if (activityIcons[i] != null) {
                        activityIcons[i].setAppState(active, ok, p.getBoolean("breathing", true));
                        activityIcons[i].setContentDescription(get(i, "name", names[i]) + "，"
                            + (!ok ? "后台状态检测失败" : active ? "后台运行中" : "未运行"));
                      }
                    }
                    long delay = statusRefreshRequested ? 0 : idlePower!=null&&idlePower.dimmed ? 30000 : 5000;
                    statusRefreshRequested = false;
                    statusHandler.removeCallbacks(statusTick);
                    statusHandler.postDelayed(statusTick, delay);
                  });
            })
        .start();
  }

  static boolean processActive(Set<String> processes, String pkg) {
    if (pkg == null || pkg.isEmpty()) return false;
    for (String process : processes)
      if (process.equals(pkg) || process.startsWith(pkg + ":")) return true;
    return false;
  }

  String packagesIndex(String[] a, int i) {
    return a[i];
  }

  StatusGlyph batteryText;
  boolean batteryRegistered;
  final BroadcastReceiver batteryReceiver =
      new BroadcastReceiver() {
        public void onReceive(Context c, Intent in) {
          if (batteryText == null) return;
          int level = in.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1),
              scale = in.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100);
          int percent = level < 0 ? -1 : level * 100 / Math.max(1, scale);
          boolean charging = in.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, 0) != 0;
          batteryText.level = Math.max(0, percent);
          batteryText.charging = charging;
          batteryText.invalidate();
          batteryText.setContentDescription("电量 " + percent + "%" + (charging ? "，正在充电" : ""));
          int voltageMv = in.getIntExtra(android.os.BatteryManager.EXTRA_VOLTAGE, 0);
          int tempDeciC = in.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0);
          if (powerIndicator != null && (voltageMv > 0 || tempDeciC > 0)) {
            powerIndicator.updateBattery(voltageMv, tempDeciC);
          }
        }
      };
  StatusGlyph bluetoothIcon, vpnIcon, accessibilityIcon;
  TextView vpnRegionBadge;
  AlertDialog proxyInterceptDialog;
  volatile boolean lastVpnReady = false;
  volatile String lastVpnCountry = "";
  volatile boolean lastVpnReachable = false;
  long lastVpnRegionCheckAt = 0L;
  final java.util.concurrent.atomic.AtomicBoolean vpnRegionChecking =
      new java.util.concurrent.atomic.AtomicBoolean(false);

  void updateVpnRegionBadge(boolean ready, boolean forceRefresh) {
    if (vpnRegionBadge == null) return;
    boolean showVpn = p.getBoolean("show_vpn_status", true);
    if (!showVpn || !ready) {
      vpnRegionBadge.setVisibility(View.GONE);
      if (!ready) {
        lastVpnCountry = "";
        lastVpnReachable = false;
        lastVpnRegionCheckAt = 0L;
      }
      return;
    }
    vpnRegionBadge.setVisibility(View.VISIBLE);
    boolean paper = lightPaper();
    if (lastVpnReachable && !lastVpnCountry.isEmpty()) {
      boolean safe = ProxyGuard.isAllowedRegion(p, lastVpnCountry);
      vpnRegionBadge.setText(ProxyGuard.countryDisplayName(lastVpnCountry));
      vpnRegionBadge.setTextColor(
          safe ? (paper ? 0xff1d7a46 : 0xff62d492) : (paper ? 0xffc93b3b : 0xfff06b66));
    } else if (!lastVpnReachable && lastVpnRegionCheckAt > 0L) {
      vpnRegionBadge.setText("不通");
      vpnRegionBadge.setTextColor(paper ? 0xffc93b3b : 0xfff06b66);
    } else {
      vpnRegionBadge.setText("检测中");
      vpnRegionBadge.setTextColor(paper ? 0xff454545 : 0xffb5bdc9);
    }
    long now = SystemClock.elapsedRealtime();
    if (forceRefresh || lastVpnRegionCheckAt == 0L || now - lastVpnRegionCheckAt >= 60_000L) {
      refreshVpnRegionNow(false);
    }
  }

  void refreshVpnRegionNow(boolean notifyToast) {
    try {
      regionWorker.execute(
          () -> {
            ProxyGuard.ExitIpResult exit = null;
            try {
              exit = ProxyGuard.checkExitCountry(this);
            } finally {
              final ProxyGuard.ExitIpResult result =
                  exit != null ? exit : new ProxyGuard.ExitIpResult(false, "", "", "探测异常");
              vpnRegionChecking.set(false);
              uiHandler.post(
                  () -> {
                    if (isDestroyed() || isFinishing()) return;
                    lastVpnRegionCheckAt = SystemClock.elapsedRealtime();
                    lastVpnReachable = result.reachable;
                    lastVpnCountry = result.country;
                    updateVpnRegionBadge(vpnIcon != null && vpnIcon.connected, false);
                    if (notifyToast) {
                      String msg =
                          result.reachable
                              ? ("VPN 已连接 · 节点区域："
                                  + ProxyGuard.countryDisplayName(result.country)
                                  + " ("
                                  + result.country
                                  + ")")
                              : ("VPN 已开启，但外网节点不通：" + result.error);
                      Toast.makeText(this, msg, 0).show();
                    }
                  });
            }
          });
    } catch (java.util.concurrent.RejectedExecutionException ignored) {
      vpnRegionChecking.set(false);
    }
  }

  void updateAccessibilityBadge() {
    if (accessibilityIcon == null) return;
    boolean bound = ButtonService.isBound(this);
    accessibilityIcon.connected = bound;
    accessibilityIcon.invalidate();
    accessibilityIcon.setContentDescription(bound ? "按键无障碍服务已绑定" : "按键无障碍服务未绑定，点击设置");
  }
  android.hardware.input.InputManager inputManager;
  final android.hardware.input.InputManager.InputDeviceListener deviceListener =
      new android.hardware.input.InputManager.InputDeviceListener() {
        public void onInputDeviceAdded(int id) {
          updateBluetooth();
        }

        public void onInputDeviceRemoved(int id) {
          updateBluetooth();
        }

        public void onInputDeviceChanged(int id) {
          updateBluetooth();
        }
      };

  void updateBluetooth() {
    if (bluetoothIcon == null) return;
    boolean connected = false;
    int hidState = HidConnectionManager.currentState;
    if (hidState >= 0) {
      connected = hidState == android.bluetooth.BluetoothProfile.STATE_CONNECTED;
    } else {
      for (int id : android.view.InputDevice.getDeviceIds()) {
        android.view.InputDevice d = android.view.InputDevice.getDevice(id);
        if (d != null && d.isExternal() && d.getName().equalsIgnoreCase(DeviceConfig.KEYBOARD_NAME)) {
          connected = true;
          break;
        }
      }
    }
    bluetoothIcon.connected = connected;
    bluetoothIcon.showBattery = p.getBoolean("show_hid_battery", true);
    bluetoothIcon.level = connected ? HidConnectionManager.batteryLevel : -1;
    bluetoothIcon.setVisibility(p.getBoolean("show_bluetooth", true) ? View.VISIBLE : View.GONE);
    bluetoothIcon.invalidate();
    bluetoothIcon.setContentDescription(
        connected
            ? ("蓝牙键盘已连接"
                + (bluetoothIcon.level >= 0 ? (" 电量 " + bluetoothIcon.level + "%") : ""))
            : "蓝牙键盘已断开");
  }

  protected void onResume() {
    super.onResume();
    if(idlePower==null)idlePower=new IdlePower(this);idlePower.start();
    if (wifiBeaconGuard == null) wifiBeaconGuard = new WifiBeaconGuard(this);
    wifiBeaconGuard.start();
    if (networkIndicators != null) networkIndicators.start();
    if (memoryIndicator != null && p.getBoolean("show_memory", true)) memoryIndicator.start();
    if (powerIndicator != null
        && (p.getBoolean("show_power", true) || p.getBoolean("show_temperature", true))) {
      powerIndicator.start();
    }
    desktopVisible = true;
    statusHandler.removeCallbacks(statusTick);
    statusHandler.post(statusTick);
    if (!batteryRegistered) {
      registerReceiver(batteryReceiver, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
      batteryRegistered = true;
    }
    inputManager = (android.hardware.input.InputManager) getSystemService(INPUT_SERVICE);
    inputManager.registerInputDeviceListener(deviceListener, new Handler());
    HidConnectionManager.onStateChanged = () -> runOnUiThread(this::updateBluetooth);
    updateBluetooth();
    updateAccessibilityBadge();
    getWindow().getDecorView().setSystemUiVisibility(5894);
    updateKeepScreenOn();
    applyBrightness();
    if (VoiceAssistantConfig.isEnabled(p)) {
      VoiceAssistantService.syncServiceState(this);
    }
    if (pendingAutoProxy) {
      pendingAutoProxy = false;
      ensureProxyOnStart("NET_PROXY_START");
    }
  }

  protected void onPause() {
    stopTonePreview();
    clearCleanFeedback();
    if (gearMenuDialog != null && gearMenuDialog.isShowing()) gearMenuDialog.dismiss();
    if (proxyInterceptDialog != null && proxyInterceptDialog.isShowing()) proxyInterceptDialog.dismiss();
    if(idlePower!=null)idlePower.stop();
    if (wifiBeaconGuard != null) wifiBeaconGuard.stop();
    if (networkIndicators != null) networkIndicators.stop();
    if (memoryIndicator != null) memoryIndicator.stop();
    if (powerIndicator != null) powerIndicator.stop();
    desktopVisible = false;
    for (CircularIconView icon : activityIcons) if (icon != null) icon.stopPulse();
    statusHandler.removeCallbacks(statusTick);
    if (batteryRegistered) {
      unregisterReceiver(batteryReceiver);
      batteryRegistered = false;
    }
    if (inputManager != null) inputManager.unregisterInputDeviceListener(deviceListener);
    HidConnectionManager.onStateChanged = null;
    super.onPause();
  }

  android.content.SharedPreferences p;
  Handler h = new Handler(Looper.getMainLooper());
  final Handler uiHandler = new Handler(Looper.getMainLooper());
  final java.util.concurrent.ThreadPoolExecutor networkWorker =
      new java.util.concurrent.ThreadPoolExecutor(
          1,
          1,
          0L,
          java.util.concurrent.TimeUnit.MILLISECONDS,
          new java.util.concurrent.ArrayBlockingQueue<Runnable>(4),
          new java.util.concurrent.ThreadPoolExecutor.DiscardOldestPolicy());
  final java.util.concurrent.ExecutorService regionWorker =
      java.util.concurrent.Executors.newSingleThreadExecutor();
  static final int REQ_PHONE_STATE_PERM = 101;
  static final int REQ_WIFI_BEACON_LOCATION_PERM = 102;
  static final int REQ_SMS_PERM = 103;
  int launchGeneration = 0;
  boolean cleaning = false;
  int queuedSlot = -1;
  boolean busy = false;
  long lastCleanTap = 0;
  volatile boolean pendingAutoProxy = false;
  long lastAutoProxyAt = 0;
  android.net.ConnectivityManager.NetworkCallback proxyNetCallback;
  String[] names = LocalAgentTools.DEFAULT_NAMES, pkgs = LocalAgentTools.DEFAULT_PKGS;

  String get(int i, String k, String d) {
    return p.getString(i + k, d);
  }

  int dp(int x) {
    return (int) (x * getResources().getDisplayMetrics().density);
  }

  public void onCreate(Bundle b) {
    super.onCreate(b);
    getWindow().setFlags(1024, 1024);
    setShowWhenLocked(true);
    getWindow().getDecorView().setSystemUiVisibility(5894);
    p = getSharedPreferences("home", 0);
    updateKeepScreenOn();
    if (b == null && p.getBoolean("disable_ime", true)) ImeGuard.apply(this, p, true, false);
    draw();
    registerVoiceStateReceiver();
    registerProxyNetworkCallback();
    if (getIntent().hasExtra("button_action")
        || getIntent().hasExtra(LocalAgentTools.EXTRA_VOICE_SLOT)
        || getIntent().hasExtra(LocalAgentTools.EXTRA_VOICE_PKG)) {
      button(getIntent());
    } else if (b == null) {
      ensureProxyOnStart("BOOT_PROXY_START");
      ensurePhoneStatePermission();
    }
    if (b == null && p.getBoolean(AppUpdater.PREF_AUTO_CHECK, true)) {
      uiHandler.postDelayed(() -> AppUpdater.autoCheckIfDue(this, p), 6000);
    }
  }

  public void onBackPressed() {}

  void ensureWifiBeaconLocationPermission(Runnable onGranted) {
    if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
        == PackageManager.PERMISSION_GRANTED) {
      if (onGranted != null) onGranted.run();
      return;
    }
    pendingWifiBeaconAction = onGranted;
    requestPermissions(
        new String[] {android.Manifest.permission.ACCESS_FINE_LOCATION},
        REQ_WIFI_BEACON_LOCATION_PERM);
  }

  void pickWifiBeaconSsid(final TextView ssidVal) {
    if (wifiBeaconGuard == null) wifiBeaconGuard = new WifiBeaconGuard(this);
    if (!wifiBeaconGuard.isLocationEnabled()) {
      Toast.makeText(this, "请先开启系统位置信息（定位）开关", 1).show();
    }
    List<String> ssids = wifiBeaconGuard.scanNearbySsids();
    if (ssids.isEmpty()) {
      showManualSsidDialog(ssidVal, "未扫描到附近 Wi-Fi（请确认热点已开启并打开系统定位），可手动输入：");
      return;
    }
    String current = WifiBeaconGuard.normalizeSsid(p.getString(WifiBeaconGuard.PREF_SSID, ""));
    int checked = ssids.indexOf(current);
    final String[] items = ssids.toArray(new String[0]);
    new AlertDialog.Builder(this)
        .setTitle("选择附近 Wi-Fi 信标")
        .setSingleChoiceItems(
            items,
            checked,
            (d, which) -> {
              String chosen = items[which];
              p.edit().putString(WifiBeaconGuard.PREF_SSID, chosen).apply();
              ssidVal.setText(chosen);
              wifiBeaconGuard.resetTimer();
              d.dismiss();
            })
        .setNeutralButton("手动输入", (d, w) -> showManualSsidDialog(ssidVal, "输入目标 Wi-Fi SSID："))
        .setNegativeButton("取消", null)
        .show();
  }

  void showManualSsidDialog(final TextView ssidVal, String message) {
    final EditText input = new EditText(this);
    input.setSingleLine(true);
    input.setText(WifiBeaconGuard.normalizeSsid(p.getString(WifiBeaconGuard.PREF_SSID, "")));
    input.setSelection(input.getText().length());
    new AlertDialog.Builder(this)
        .setTitle("目标 Wi-Fi SSID")
        .setMessage(message)
        .setView(input)
        .setPositiveButton(
            "保存",
            (d, w) -> {
              String next = WifiBeaconGuard.normalizeSsid(input.getText().toString());
              p.edit().putString(WifiBeaconGuard.PREF_SSID, next).apply();
              ssidVal.setText(next.isEmpty() ? "未选择" : next);
              if (wifiBeaconGuard != null) wifiBeaconGuard.resetTimer();
            })
        .setNegativeButton("取消", null)
        .show();
  }

  void pickWifiBeaconTimeout(final TextView timeoutVal) {
    final int[] options = {2, 3, 5};
    String[] labels = {"2 分钟", "3 分钟", "5 分钟"};
    int cur = WifiBeaconGuard.clampTimeoutMinutes(p.getInt(WifiBeaconGuard.PREF_TIMEOUT_MIN, 3));
    int checked = cur == 2 ? 0 : cur == 5 ? 2 : 1;
    new AlertDialog.Builder(this)
        .setTitle("离开超时")
        .setSingleChoiceItems(
            labels,
            checked,
            (d, which) -> {
              int val = options[which];
              p.edit().putInt(WifiBeaconGuard.PREF_TIMEOUT_MIN, val).apply();
              timeoutVal.setText(val + " 分钟");
              if (wifiBeaconGuard != null) wifiBeaconGuard.resetTimer();
              d.dismiss();
            })
        .setNegativeButton("取消", null)
        .show();
  }

  void ensurePhoneStatePermission() {
    if (checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE)
        == PackageManager.PERMISSION_GRANTED) return;
    if (p.getBoolean("asked_phone_state_perm", false)) return;
    p.edit().putBoolean("asked_phone_state_perm", true).apply();
    requestPermissions(
        new String[] {android.Manifest.permission.READ_PHONE_STATE}, REQ_PHONE_STATE_PERM);
  }

  public void onRequestPermissionsResult(
      int requestCode, String[] permissions, int[] grantResults) {
    super.onRequestPermissionsResult(requestCode, permissions, grantResults);
    if (requestCode == REQ_PHONE_STATE_PERM && networkIndicators != null) {
      networkIndicators.refreshFromPermission();
    } else if (requestCode == REQ_WIFI_BEACON_LOCATION_PERM) {
      Runnable pending = pendingWifiBeaconAction;
      pendingWifiBeaconAction = null;
      if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
        if (wifiBeaconGuard != null) wifiBeaconGuard.resetTimer();
        if (pending != null) pending.run();
      } else {
        Toast.makeText(this, "需要定位权限才能扫描附近 Wi-Fi SSID", 1).show();
      }
    } else if (requestCode == REQ_SMS_PERM) {
      boolean granted = true;
      for (int r : grantResults) {
        if (r != PackageManager.PERMISSION_GRANTED) granted = false;
      }
      if (granted && grantResults.length > 0) {
        SmsBarkForwarder.onPreferencesUpdated(this);
        Toast.makeText(this, "短信读取与监听权限已开启", 0).show();
      } else {
        Toast.makeText(this, "需要短信权限才能自动接收并转发到 Bark", 1).show();
      }
    }
  }

  void ensureSmsPermissions() {
    boolean rx =
        checkSelfPermission(android.Manifest.permission.RECEIVE_SMS)
            == PackageManager.PERMISSION_GRANTED;
    boolean rd =
        checkSelfPermission(android.Manifest.permission.READ_SMS)
            == PackageManager.PERMISSION_GRANTED;
    if (rx && rd) return;
    requestPermissions(
        new String[] {
          android.Manifest.permission.RECEIVE_SMS, android.Manifest.permission.READ_SMS
        },
        REQ_SMS_PERM);
  }

  boolean isPortrait() {
    return getResources().getConfiguration().orientation
        == android.content.res.Configuration.ORIENTATION_PORTRAIT;
  }

  public void onConfigurationChanged(android.content.res.Configuration newConfig) {
    super.onConfigurationChanged(newConfig);
    boolean wasGearOpen = gearMenuDialog != null && gearMenuDialog.isShowing();
    if (wasGearOpen) gearMenuDialog.dismiss();
    boolean wasSettingsOpen = settingsDialog != null && settingsDialog.isShowing();
    if (wasSettingsOpen) settingsDialog.dismiss();
    draw(newConfig.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT);
    if (wasSettingsOpen) settingsPanel();
    else if (wasGearOpen) showGearMenu();
    getWindow().getDecorView().setSystemUiVisibility(5894);
  }

  void editSmsBarkEndpoint(final TextView outVal, final Runnable onSaved) {
    final EditText input = new EditText(this);
    input.setSingleLine(true);
    input.setHint("https://api.day.app/<你的Key> 或直接填 Key");
    input.setText(p.getString(SmsBarkForwarder.PREF_ENDPOINT, ""));
    input.setSelection(input.getText().length());
    new AlertDialog.Builder(this)
        .setTitle("1. Bark 推送配置（苹果手机推送通道）")
        .setMessage("填入 Bark 推送地址（如 https://api.day.app/xxxx）或直接输入设备 Key：")
        .setView(input)
        .setPositiveButton(
            "保存",
            (d, w) -> {
              String raw = input.getText().toString().trim();
              if (raw.isEmpty()) {
                p.edit().putString(SmsBarkForwarder.PREF_ENDPOINT, "").apply();
                outVal.setText(SmsBarkForwarder.maskEndpoint(""));
                if (onSaved != null) onSaved.run();
                return;
              }
              String norm = SmsBarkForwarder.normalizeEndpoint(raw);
              if (norm.isEmpty()) {
                Toast.makeText(this, "Bark 地址或 Key 格式无效", 1).show();
                return;
              }
              p.edit().putString(SmsBarkForwarder.PREF_ENDPOINT, norm).apply();
              outVal.setText(SmsBarkForwarder.maskEndpoint(norm));
              SmsBarkForwarder.onPreferencesUpdated(this);
              if (onSaved != null) onSaved.run();
            })
        .setNegativeButton("取消", null)
        .show();
  }

  void editSmsWebhookUrl(final TextView outVal, final Runnable onSaved) {
    final EditText input = new EditText(this);
    input.setSingleLine(true);
    input.setHint("https://example.com/webhook");
    input.setText(p.getString(SmsBarkForwarder.PREF_WEBHOOK_URL, ""));
    input.setSelection(input.getText().length());
    new AlertDialog.Builder(this)
        .setTitle("2. Webhook 推送配置")
        .setMessage("填入接收短信通知的 HTTP/HTTPS Webhook 地址（自动兼容飞书/企微/钉钉及通用 JSON）：")
        .setView(input)
        .setPositiveButton(
            "保存",
            (d, w) -> {
              String raw = input.getText().toString().trim();
              if (raw.isEmpty()) {
                p.edit().putString(SmsBarkForwarder.PREF_WEBHOOK_URL, "").apply();
                outVal.setText(SmsBarkForwarder.maskWebhookUrl(""));
                if (onSaved != null) onSaved.run();
                return;
              }
              String norm = SmsBarkForwarder.normalizeWebhookUrl(raw);
              if (norm.isEmpty()) {
                Toast.makeText(this, "Webhook URL 格式无效（需以 http:// 或 https:// 开头）", 1).show();
                return;
              }
              p.edit().putString(SmsBarkForwarder.PREF_WEBHOOK_URL, norm).apply();
              outVal.setText(SmsBarkForwarder.maskWebhookUrl(norm));
              SmsBarkForwarder.onPreferencesUpdated(this);
              if (onSaved != null) onSaved.run();
            })
        .setNegativeButton("取消", null)
        .show();
  }

  TextView createActionPill(String label, boolean paper) {
    TextView btn = new TextView(this);
    btn.setText(label);
    btn.setTextSize(13);
    btn.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
    btn.setGravity(Gravity.CENTER);
    btn.setPadding(dp(12), dp(6), dp(12), dp(6));
    btn.setTextColor(IosUi.textPrimary(paper));
    btn.setBackground(IosUi.roundRect(IosUi.pillColor(paper), 8, this));
    return btn;
  }

  void updateChannelButtons(
      boolean enabled,
      boolean configured,
      boolean paper,
      TextView stateLabel,
      TextView btnOn,
      TextView btnOff) {
    boolean active = enabled && configured;
    stateLabel.setText(
        enabled ? (configured ? "当前：已开启" : "当前：已开启（待填地址）") : "当前：已关闭");
    stateLabel.setTextColor(
        active
            ? (paper ? 0xff1d7a46 : 0xff62d492)
            : enabled ? (paper ? 0xffb36b00 : 0xfff5a623) : IosUi.textSecondary(paper));
    btnOn.setBackground(
        IosUi.roundRect(enabled ? IosUi.accent(paper) : IosUi.pillColor(paper), 8, this));
    btnOn.setTextColor(enabled ? 0xffffffff : IosUi.textPrimary(paper));
    btnOff.setBackground(
        IosUi.roundRect(
            !enabled ? (paper ? 0xff6c6c70 : 0xff48484a) : IosUi.pillColor(paper), 8, this));
    btnOff.setTextColor(!enabled ? 0xffffffff : IosUi.textSecondary(paper));
  }

  void editSmsBarkSource(final TextView outVal) {
    final EditText input = new EditText(this);
    input.setSingleLine(true);
    input.setText(SmsBarkForwarder.resolveSourceTag(p));
    input.setSelection(input.getText().length());
    new AlertDialog.Builder(this)
        .setTitle("推送来源标记")
        .setMessage("会同时作为 Bark 通知副标题、分组（group）及正文尾注展示：")
        .setView(input)
        .setPositiveButton(
            "保存",
            (d, w) -> {
              String next = input.getText().toString().trim();
              if (next.isEmpty()) next = SmsBarkForwarder.DEFAULT_SOURCE;
              p.edit().putString(SmsBarkForwarder.PREF_SOURCE, next).apply();
              outVal.setText(next);
            })
        .setNegativeButton("取消", null)
        .show();
  }

  protected void onNewIntent(Intent in) {
    super.onNewIntent(in);
    setIntent(in);
    if (in.hasExtra("button_action")
        || in.hasExtra(LocalAgentTools.EXTRA_VOICE_SLOT)
        || in.hasExtra(LocalAgentTools.EXTRA_VOICE_PKG)) button(in);
    else cancelLaunch();
  }

  void button(Intent in) {
    cancelLaunch();
    if (in.hasExtra(LocalAgentTools.EXTRA_VOICE_SLOT)) {
      int slot = in.getIntExtra(LocalAgentTools.EXTRA_VOICE_SLOT, -1);
      in.removeExtra(LocalAgentTools.EXTRA_VOICE_SLOT);
      if (slot >= 0 && slot < 4) launch(slot);
      return;
    }
    if (in.hasExtra(LocalAgentTools.EXTRA_VOICE_PKG)) {
      String pkg = in.getStringExtra(LocalAgentTools.EXTRA_VOICE_PKG);
      boolean autoSpeak = in.getBooleanExtra(LocalAgentTools.EXTRA_VOICE_AUTO_SPEAK, false);
      in.removeExtra(LocalAgentTools.EXTRA_VOICE_PKG);
      in.removeExtra(LocalAgentTools.EXTRA_VOICE_AUTO_SPEAK);
      if (pkg != null && !pkg.isEmpty()) open(pkg, autoSpeak);
      return;
    }
    int n = in.getIntExtra("button_action", -1);
    in.removeExtra("button_action");
    if (n == 3) clean();
    else if (n >= 0 && n < 3) launch(n);
  }

  TextView text(String s, int size) {
    TextView t = new TextView(this);
    t.setText(s);
    t.setTextSize(size);
    t.setTextColor(lightPaper() ? 0xff252525 : 0xffcccccc);
    t.setPadding(dp(12), dp(12), dp(12), dp(12));
    return t;
  }

  public boolean dispatchTouchEvent(android.view.MotionEvent e){if(e.getActionMasked()==android.view.MotionEvent.ACTION_DOWN&&idlePower!=null)idlePower.activity("touch");return super.dispatchTouchEvent(e);}
  FrameLayout createDesktopSlotCell(final int n, boolean portrait) {
    FrameLayout cell = new FrameLayout(this);
    if (n < 4 && get(n, "pkg", pkgs[n]).trim().isEmpty()) {
      cell.setVisibility(View.GONE);
      return cell;
    }
    ImageView icon = n < 4 ? new CircularIconView(this) : new ImageView(this);
    icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
    icon.setContentDescription(n == 4 ? "清后台" : get(n, "name", names[n]));
    try {
      if (n == 4) throw new Exception();
      icon.setImageDrawable(slotIcon(n));
    } catch (Exception e) {
      icon.setImageResource(
          n == 4
              ? android.R.drawable.ic_menu_close_clear_cancel
              : android.R.drawable.sym_def_app_icon);
    }
    if (p.getBoolean("paper_theme", false)) {
      android.graphics.ColorMatrix mono = new android.graphics.ColorMatrix();
      mono.setSaturation(0);
      icon.setColorFilter(new android.graphics.ColorMatrixColorFilter(mono));
    }
    FrameLayout.LayoutParams ip = new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER);
    if (portrait) {
      int m = n == 4 ? dp(18) : dp(22);
      ip.setMargins(m, m, m, m);
    } else {
      ip.setMargins(dp(18), dp(30), dp(18), dp(30));
    }
    cell.addView(icon, ip);
    if (n < 4) activityIcons[n] = (CircularIconView) icon;
    cell.setOnLongClickListener(
        v -> {
          if (n < 4) reorder(n);
          else clean();
          return true;
        });
    cell.setOnClickListener(
        v -> {
          if (n == 4) {
            long now = android.os.SystemClock.elapsedRealtime();
            if (lastCleanTap != 0 && now - lastCleanTap < 450) {
              lastCleanTap = 0;
              clean();
            } else lastCleanTap = now;
          } else launch(n);
        });
    return cell;
  }

  /** Single-row status bar that auto-scales uniformly when content exceeds available width. */
  static final class AdaptiveStatusBar extends ViewGroup {
    final LinearLayout row;

    AdaptiveStatusBar(Context context) {
      super(context);
      setClipChildren(false);
      setClipToPadding(false);
      row = new LinearLayout(context);
      row.setOrientation(LinearLayout.HORIZONTAL);
      row.setGravity(Gravity.CENTER_VERTICAL | Gravity.RIGHT);
      row.setClipChildren(false);
      row.setClipToPadding(false);
      addView(row, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT));
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
      int width = MeasureSpec.getSize(widthMeasureSpec);
      int height = MeasureSpec.getSize(heightMeasureSpec);
      int availW = Math.max(0, width - getPaddingLeft() - getPaddingRight());
      int availH = Math.max(0, height - getPaddingTop() - getPaddingBottom());
      row.measure(
          MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED),
          MeasureSpec.makeMeasureSpec(availH, MeasureSpec.EXACTLY));
      int naturalW = row.getMeasuredWidth();
      int naturalH = row.getMeasuredHeight();
      float scale = (availW > 0 && naturalW > availW) ? ((float) availW / (float) naturalW) : 1f;
      row.setPivotX(naturalW);
      row.setPivotY(naturalH / 2f);
      row.setScaleX(scale);
      row.setScaleY(scale);
      setMeasuredDimension(width, height);
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
      int naturalW = row.getMeasuredWidth();
      int naturalH = row.getMeasuredHeight();
      int right = (r - l) - getPaddingRight();
      int top = getPaddingTop() + Math.max(0, ((b - t) - getPaddingTop() - getPaddingBottom() - naturalH) / 2);
      row.layout(right - naturalW, top, right, top + naturalH);
    }
  }

  void draw() {
    draw(isPortrait());
  }

  void draw(boolean portrait) {
    clearCleanFeedback();
    for (CircularIconView icon : activityIcons) if (icon != null) icon.stopPulse();
    if (networkIndicators != null) networkIndicators.stop();
    FrameLayout root = new FrameLayout(this);
    desktopRoot = root;
    root.setBackgroundColor(Color.BLACK);
    setContentView(root);
    background(root);
    if (!portrait) {
      LinearLayout row = new LinearLayout(this);
      row.setGravity(Gravity.CENTER);
      row.setPadding(dp(16), dp(52), dp(16), dp(76));
      root.addView(row, new FrameLayout.LayoutParams(-1, -1));
      for (int i = 0; i < 5; i++) {
        row.addView(createDesktopSlotCell(i, false), new LinearLayout.LayoutParams(0, -1, 1));
      }
    } else {
      LinearLayout col = new LinearLayout(this);
      col.setOrientation(LinearLayout.VERTICAL);
      col.setGravity(Gravity.CENTER);
      col.setPadding(dp(20), dp(60), dp(20), dp(84));
      root.addView(col, new FrameLayout.LayoutParams(-1, -1));
      for (int r = 0; r < 2; r++) {
        LinearLayout line = new LinearLayout(this);
        line.setGravity(Gravity.CENTER);
        col.addView(line, new LinearLayout.LayoutParams(-1, 0, 1f));
        for (int c = 0; c < 2; c++) {
          line.addView(
              createDesktopSlotCell(r * 2 + c, true), new LinearLayout.LayoutParams(0, -1, 1f));
        }
      }
      FrameLayout cleanHolder = new FrameLayout(this);
      LinearLayout.LayoutParams chLp = new LinearLayout.LayoutParams(-1, dp(112));
      chLp.topMargin = dp(8);
      col.addView(cleanHolder, chLp);
      FrameLayout cleanCell = createDesktopSlotCell(4, true);
      cleanHolder.addView(cleanCell, new FrameLayout.LayoutParams(dp(112), dp(112), Gravity.CENTER));
    }

    AdaptiveStatusBar adaptiveStatus = new AdaptiveStatusBar(this);
    adaptiveStatus.setPadding(dp(10), 0, dp(12), 0);
    FrameLayout.LayoutParams statusParams =
        new FrameLayout.LayoutParams(-1, dp(36), Gravity.TOP | Gravity.RIGHT);
    statusParams.topMargin = dp(10);
    root.addView(adaptiveStatus, statusParams);
    LinearLayout statusBar = adaptiveStatus.row;
    LinearLayout resourceBar = statusBar;

    boolean paper = lightPaper();
    if (memoryIndicator != null) memoryIndicator.stop();
    if (powerIndicator != null) powerIndicator.stop();
    boolean showMemory = p.getBoolean("show_memory", true);
    memoryIndicator = new MemoryIndicator(this, paper);
    memoryIndicator.setVisibility(showMemory ? View.VISIBLE : View.GONE);
    LinearLayout.LayoutParams memoryParams = new LinearLayout.LayoutParams(-2, dp(36));
    memoryParams.rightMargin = dp(8);
    resourceBar.addView(memoryIndicator, memoryParams);
    if (desktopVisible && showMemory) memoryIndicator.start();

    vpnIcon = new StatusGlyph(this, 4);
    vpnIcon.paper = paper;
    vpnIcon.connected = lastVpnReady;
    boolean showVpn = p.getBoolean("show_vpn_status", true);
    vpnIcon.setVisibility(showVpn ? View.VISIBLE : View.GONE);
    vpnIcon.setContentDescription(lastVpnReady ? "VPN 代理已就绪" : "VPN 代理未就绪");
    LinearLayout.LayoutParams vpnParams = new LinearLayout.LayoutParams(dp(30), dp(36));
    vpnParams.rightMargin = dp(2);
    statusBar.addView(vpnIcon, vpnParams);

    vpnRegionBadge = new TextView(this);
    vpnRegionBadge.setSingleLine(true);
    vpnRegionBadge.setTextSize(11);
    vpnRegionBadge.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
    vpnRegionBadge.setGravity(Gravity.CENTER_VERTICAL);
    vpnRegionBadge.setPadding(dp(2), 0, dp(4), 0);
    vpnRegionBadge.setVisibility(View.GONE);
    statusBar.addView(vpnRegionBadge, new LinearLayout.LayoutParams(-2, dp(36)));
    updateVpnRegionBadge(lastVpnReady, false);

    View.OnClickListener vpnClick =
        v -> {
          if (!vpnIcon.connected) {
            Toast.makeText(this, "VPN 代理未连接，请在“通用设置”检测或启动 Clash", 0).show();
            return;
          }
          refreshVpnRegionNow(true);
        };
    vpnIcon.setOnClickListener(vpnClick);
    vpnRegionBadge.setOnClickListener(vpnClick);

    accessibilityIcon = new StatusGlyph(this, 5);
    accessibilityIcon.paper = paper;
    accessibilityIcon.setVisibility(
        p.getBoolean("show_accessibility_status", true) ? View.VISIBLE : View.GONE);
    LinearLayout.LayoutParams accParams = new LinearLayout.LayoutParams(dp(30), dp(36));
    accParams.rightMargin = dp(2);
    statusBar.addView(accessibilityIcon, accParams);
    accessibilityIcon.setOnClickListener(
        v -> {
          if (ButtonService.isBound(this)) {
            Toast.makeText(this, "按键无障碍服务运行正常", 0).show();
          } else {
            try {
              startActivity(
                  new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                      .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Exception ignored) {
            }
          }
        });

    networkIndicators = new NetIndicators(this);
    statusBar.addView(networkIndicators, new LinearLayout.LayoutParams(0, dp(36)));

    batteryText = new StatusGlyph(this, 0);
    batteryText.paper = paper;
    LinearLayout.LayoutParams batteryParams = new LinearLayout.LayoutParams(dp(36), dp(36));
    batteryParams.leftMargin = dp(4);
    resourceBar.addView(batteryText, batteryParams);

    boolean showPower = p.getBoolean("show_power", true);
    boolean showTemp = p.getBoolean("show_temperature", true);
    powerIndicator = new PowerIndicator(this, paper);
    powerIndicator.setDisplayOptions(showPower, showTemp);
    LinearLayout.LayoutParams powerParams = new LinearLayout.LayoutParams(-2, dp(36));
    powerParams.leftMargin = dp(2);
    powerParams.rightMargin = dp(2);
    resourceBar.addView(powerIndicator, powerParams);
    if (desktopVisible && (showPower || showTemp)) powerIndicator.start();

    bluetoothIcon = new StatusGlyph(this, 1);
    bluetoothIcon.paper = paper;
    bluetoothIcon.showBattery = p.getBoolean("show_hid_battery", true);
    bluetoothIcon.setVisibility(p.getBoolean("show_bluetooth", true) ? View.VISIBLE : View.GONE);
    LinearLayout.LayoutParams btParams = new LinearLayout.LayoutParams(dp(36), dp(36));
    btParams.leftMargin = dp(2);
    statusBar.addView(bluetoothIcon, btParams);

    StatusGlyph gear = new StatusGlyph(this, 2);
    gear.paper = paper;
    gear.setContentDescription("桌面设置");
    LinearLayout.LayoutParams gp = new LinearLayout.LayoutParams(dp(36), dp(36));
    gp.leftMargin = dp(4);
    statusBar.addView(gear, gp);
    if (desktopVisible) networkIndicators.start();
    Intent battery = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
    if (battery != null) batteryReceiver.onReceive(this, battery);
    updateBluetooth();
    updateAccessibilityBadge();

    LinearLayout voiceBar = new LinearLayout(this);
    voiceBar.setOrientation(LinearLayout.HORIZONTAL);
    voiceBar.setGravity(Gravity.CENTER);
    voiceBar.setBackground(IosUi.roundRect(0xffff8a2b, 24, this));
    voiceBar.setPadding(dp(20), 0, dp(22), 0);
    voiceBar.setContentDescription("点击唤醒语音助手");
    StatusGlyph micGlyph = new StatusGlyph(this, 6);
    micGlyph.paper = false;
    LinearLayout.LayoutParams micLp = new LinearLayout.LayoutParams(dp(24), dp(24));
    micLp.rightMargin = dp(8);
    voiceBar.addView(micGlyph, micLp);
    TextView micLabel = new TextView(this);
    micLabel.setText("点击说话");
    micLabel.setTextSize(15);
    micLabel.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
    micLabel.setTextColor(Color.WHITE);
    voiceBar.addView(micLabel);
    FrameLayout.LayoutParams vbLp =
        new FrameLayout.LayoutParams(dp(portrait ? 240 : 280), dp(48), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
    vbLp.bottomMargin = dp(portrait ? 20 : 16);
    root.addView(voiceBar, vbLp);

    View idleShade=new View(this);idleShade.setBackgroundColor(Color.BLACK);idleShade.setAlpha(0f);idleShade.setClickable(false);root.addView(idleShade,new FrameLayout.LayoutParams(-1,-1));if(idlePower==null)idlePower=new IdlePower(this);idlePower.attach(idleShade);
    attachDesktopVoiceCard(root);
    voiceBar.setOnClickListener(
        v -> {
          v.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP);
          if (VoiceAssistantService.interruptOrFinish(this)) {
            return;
          }
          if (VoiceAssistantService.wasDismissedRecently(350L)) {
            return;
          }
          VoiceAssistantService.triggerListening(this);
        });
    gear.setOnClickListener(v -> showGearMenu());
    if (desktopVisible) { statusHandler.removeCallbacks(statusTick); statusHandler.post(statusTick); }
    if (p.getBoolean("paper_theme", false)) {
      android.graphics.ColorMatrix gray = new android.graphics.ColorMatrix();
      gray.setSaturation(0);
      if (p.getBoolean("paper_dark", false)) {
        android.graphics.ColorMatrix dim = new android.graphics.ColorMatrix();
        dim.setScale(.60f, .60f, .60f, 1f);
        gray.postConcat(dim);
      }
      android.graphics.Paint filter = new android.graphics.Paint();
      filter.setColorFilter(new android.graphics.ColorMatrixColorFilter(gray));
      root.setLayerType(View.LAYER_TYPE_HARDWARE, filter);
    }
  }

  int pendingIcon = -1;

  void detailPage(String title) {
    cancelLaunch();
    if (settingsDialog == null || !settingsDialog.isShowing()) settingsPanel();
    settingsContent.removeAllViews();
    boolean paper = lightPaper();
    LinearLayout header = new LinearLayout(this);
    header.setGravity(Gravity.CENTER_VERTICAL);
    header.setPadding(0, 0, 0, dp(8));
    TextView back = new TextView(this);
    back.setText("‹ 返回");
    back.setTextSize(16);
    back.setTextColor(IosUi.accent(paper));
    back.setPadding(dp(8), dp(8), dp(14), dp(8));
    back.setOnClickListener(v -> settingsPanel());
    header.addView(back);
    TextView titleView = new TextView(this);
    titleView.setText(title);
    titleView.setTextSize(18);
    titleView.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
    titleView.setTextColor(IosUi.textPrimary(paper));
    header.addView(titleView);
    settingsContent.addView(header);
  }

  void option(String name, Runnable action) {
    boolean paper = lightPaper();
    LinearLayout card = IosUi.card(this, paper);
    card.addView(IosUi.disclosureRow(this, name, "", paper, false, action));
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
    lp.setMargins(dp(4), dp(4), dp(4), dp(4));
    settingsContent.addView(card, lp);
  }

  void iconMenu(int slot) {
    detailPage("位置 " + (slot + 1) + " · 图标外观");
    option(
        "从相册选择图标",
        () -> {
          pendingIcon = slot;
          try {
            startActivityForResult(
                new Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .setType("image/*")
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION),
                92);
          } catch (Exception e) {
            Toast.makeText(this, "无法打开相册", 0).show();
          }
        });
    option(
        "恢复应用默认图标",
        () -> {
          p.edit().remove(slot + "icon").apply();
          draw();
          settingsPanel();
        });
    option("应用启动设置", () -> configure(slot));
  }

  android.graphics.drawable.Drawable slotIcon(int slot) {
    String file = p.getString(slot + "icon", "");
    if (!file.isEmpty()) {
      android.graphics.drawable.Drawable custom =
          android.graphics.drawable.Drawable.createFromPath(file);
      if (custom != null) return custom;
    }
    try {
      return getPackageManager().getApplicationIcon(get(slot, "pkg", pkgs[slot]));
    } catch (Exception e) {
      return getResources().getDrawable(android.R.drawable.sym_def_app_icon);
    }
  }

  int settingsTab = 0;
  Dialog settingsDialog, gearMenuDialog;

  void showGearMenu() {
    cancelLaunch();
    if (gearMenuDialog != null && gearMenuDialog.isShowing()) gearMenuDialog.dismiss();
    if (proxyInterceptDialog != null && proxyInterceptDialog.isShowing()) proxyInterceptDialog.dismiss();
    boolean paper = lightPaper();
    Dialog d = new Dialog(this);
    d.requestWindowFeature(Window.FEATURE_NO_TITLE);
    d.setCanceledOnTouchOutside(true);
    gearMenuDialog = d;

    LinearLayout card = new LinearLayout(this);
    card.setOrientation(LinearLayout.VERTICAL);
    card.setBackground(IosUi.roundRect(IosUi.cardColor(paper), 14, this));
    card.setMinimumWidth(dp(240));

    String[] labels = {"系统经典桌面", "应用设置"};
    int[] icons = {3, 2};
    Runnable[] actions = {this::openClassicHome, this::settingsPanel};
    for (int i = 0; i < labels.length; i++) {
      if (i > 0) {
        View div = new View(this);
        div.setBackgroundColor(IosUi.dividerColor(paper));
        card.addView(div, new LinearLayout.LayoutParams(-1, Math.max(1, dp(1))));
      }
      final Runnable action = actions[i];
      LinearLayout row = new LinearLayout(this);
      row.setGravity(Gravity.CENTER_VERTICAL);
      row.setPadding(dp(18), dp(15), dp(22), dp(15));

      StatusGlyph glyph = new StatusGlyph(this, icons[i]);
      glyph.paper = paper;
      LinearLayout.LayoutParams gp = new LinearLayout.LayoutParams(dp(22), dp(22));
      gp.rightMargin = dp(12);
      row.addView(glyph, gp);

      TextView item = new TextView(this);
      item.setText(labels[i]);
      item.setTextSize(16);
      item.setTextColor(IosUi.textPrimary(paper));
      row.addView(item, new LinearLayout.LayoutParams(0, -2, 1f));

      row.setOnClickListener(
          v -> {
            d.dismiss();
            action.run();
          });
      card.addView(row, new LinearLayout.LayoutParams(-1, -2));
    }

    d.setContentView(card);
    if (d.getWindow() != null) {
      d.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
    }
    d.show();
  }
  LinearLayout settingsContent;

  void settingsPanel() {
    cancelLaunch();
    if (settingsDialog != null && settingsDialog.isShowing()) settingsDialog.dismiss();
    final Dialog dialog = new Dialog(this){public boolean dispatchTouchEvent(android.view.MotionEvent e){if(e.getActionMasked()==android.view.MotionEvent.ACTION_DOWN&&idlePower!=null)idlePower.activity("settings_touch");return super.dispatchTouchEvent(e);}};
    settingsDialog = dialog;
    boolean paper = lightPaper();
    LinearLayout panel = new LinearLayout(this);
    panel.setOrientation(1);
    panel.setPadding(dp(16), dp(10), dp(16), dp(10));
    panel.setBackgroundColor(IosUi.bg(paper));

    LinearLayout topBar = new LinearLayout(this);
    topBar.setGravity(Gravity.CENTER_VERTICAL);
    topBar.setPadding(dp(4), dp(2), dp(4), dp(10));

    LinearLayout seg = new LinearLayout(this);
    seg.setPadding(dp(3), dp(3), dp(3), dp(3));
    seg.setBackground(IosUi.roundRect(IosUi.pillColor(paper), 12, this));
    String[] titles = {"启动应用", "壁纸", "通用设置"};
    for (int i = 0; i < 3; i++) {
      final int n = i;
      TextView tab = new TextView(this);
      tab.setText(titles[i]);
      tab.setTextSize(15);
      tab.setTypeface(i == settingsTab ? android.graphics.Typeface.DEFAULT_BOLD : android.graphics.Typeface.DEFAULT);
      tab.setGravity(Gravity.CENTER);
      tab.setTextColor(i == settingsTab ? IosUi.textPrimary(paper) : IosUi.textSecondary(paper));
      if (i == settingsTab)
        tab.setBackground(IosUi.roundRect(paper ? 0xffffffff : 0xff48484a, 9, this));
      seg.addView(tab, new LinearLayout.LayoutParams(0, dp(36), 1));
      tab.setOnClickListener(
          v -> {
            stopTonePreview();
            settingsTab = n;
            for (int j = 0; j < 3; j++) {
              TextView t = (TextView) seg.getChildAt(j);
              t.setTypeface(j == n ? android.graphics.Typeface.DEFAULT_BOLD : android.graphics.Typeface.DEFAULT);
              t.setTextColor(j == n ? IosUi.textPrimary(paper) : IosUi.textSecondary(paper));
              t.setBackground(
                  j == n ? IosUi.roundRect(paper ? 0xffffffff : 0xff48484a, 9, this) : null);
            }
            settingsContent.removeAllViews();
            if (n == 0) fillApps(settingsContent, dialog);
            else if (n == 1) fillWallpapers(settingsContent);
            else fillOther(settingsContent);
          });
    }
    topBar.addView(seg, new LinearLayout.LayoutParams(0, -2, 1));
    TextView done = new TextView(this);
    done.setText("完成");
    done.setTextSize(16);
    done.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
    done.setTextColor(IosUi.accent(paper));
    done.setPadding(dp(18), dp(8), dp(6), dp(8));
    done.setOnClickListener(v -> dialog.dismiss());
    topBar.addView(done);
    panel.addView(topBar);

    settingsContent = new LinearLayout(this);
    settingsContent.setOrientation(1);
    panel.addView(settingsContent, new LinearLayout.LayoutParams(-1, 0, 1));
    if (settingsTab == 0) fillApps(settingsContent, dialog);
    else if (settingsTab == 1) fillWallpapers(settingsContent);
    else fillOther(settingsContent);
    dialog.setOnDismissListener(ignored -> stopTonePreview());
    dialog.setContentView(panel);
    dialog.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
    dialog.show();
    dialog.getWindow().setLayout(-1, -1);
    dialog.getWindow().getDecorView().setSystemUiVisibility(5894);
  }

  LinearLayout createAppSlotSettingCard(final int n, Dialog dialog, boolean paper) {
    LinearLayout card = new LinearLayout(this);
    card.setGravity(Gravity.CENTER_VERTICAL);
    card.setPadding(dp(18), dp(10), dp(14), dp(10));
    card.setBackground(IosUi.roundRect(IosUi.cardColor(paper), 18, this));
    ImageView icon = new CircularIconView(this);
    icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
    try {
      icon.setImageDrawable(slotIcon(n));
    } catch (Exception ignored) {
      icon.setImageResource(android.R.drawable.sym_def_app_icon);
    }
    if (paper) {
      android.graphics.ColorMatrix gray = new android.graphics.ColorMatrix();
      gray.setSaturation(0);
      icon.setColorFilter(new android.graphics.ColorMatrixColorFilter(gray));
    }
    card.addView(icon, new LinearLayout.LayoutParams(dp(50), dp(50)));
    LinearLayout info = new LinearLayout(this);
    info.setOrientation(1);
    info.setPadding(dp(14), 0, dp(8), 0);
    card.addView(info, new LinearLayout.LayoutParams(0, -2, 1));
    TextView label = new TextView(this);
    label.setText("位置 " + (n + 1) + " · " + get(n, "name", names[n]));
    label.setTextSize(17);
    label.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
    label.setTextColor(IosUi.textPrimary(paper));
    info.addView(label);
    String pkgName = get(n, "pkg", pkgs[n]);
    TextView hint = new TextView(this);
    hint.setText(
        supportsVoice(pkgName) && p.getBoolean(n + "voice", true)
            ? (needsProxy(n, pkgName) ? "VPN 检测 · 自动语音" : "自动进入语音通话")
            : needsProxy(n, pkgName) ? "VPN 检测 · 点击更换" : "点击更换应用");
    hint.setTextSize(13);
    hint.setTextColor(IosUi.textSecondary(paper));
    hint.setPadding(0, dp(2), 0, 0);
    info.addView(hint);
    card.setOnClickListener(
        v -> {
          dialog.dismiss();
          pick(n, false);
        });
    TextView more = new TextView(this);
    more.setText("⋯");
    more.setTextSize(20);
    more.setGravity(Gravity.CENTER);
    more.setTextColor(IosUi.accent(paper));
    more.setBackground(IosUi.roundRect(IosUi.pillColor(paper), 16, this));
    more.setContentDescription("位置" + (n + 1) + "高级设置");
    more.setOnClickListener(
        v -> {
          dialog.dismiss();
          iconMenu(n);
        });
    card.addView(more, new LinearLayout.LayoutParams(dp(36), dp(36)));
    return card;
  }

  void fillApps(LinearLayout grid, Dialog dialog) {
    boolean paper = lightPaper();
    if (isPortrait()) {
      ScrollView scroll = new ScrollView(this);
      LinearLayout list = new LinearLayout(this);
      list.setOrientation(LinearLayout.VERTICAL);
      scroll.addView(list, new FrameLayout.LayoutParams(-1, -2));
      grid.addView(scroll, new LinearLayout.LayoutParams(-1, -1));
      for (int n = 0; n < 4; n++) {
        LinearLayout card = createAppSlotSettingCard(n, dialog, paper);
        card.setMinimumHeight(dp(96));
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(-1, -2);
        cp.setMargins(dp(4), dp(6), dp(4), dp(6));
        list.addView(card, cp);
      }
      return;
    }
    for (int row = 0; row < 2; row++) {
      LinearLayout line = new LinearLayout(this);
      grid.addView(line, new LinearLayout.LayoutParams(-1, 0, 1));
      for (int col = 0; col < 2; col++) {
        final int n = row * 2 + col;
        LinearLayout card = createAppSlotSettingCard(n, dialog, paper);
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(0, -1, 1);
        cp.setMargins(dp(5), dp(5), dp(5), dp(5));
        line.addView(card, cp);
      }
    }
  }

  void paperStyle(View view) {
    if (view instanceof TextView) {
      ((TextView) view).setTextColor(0xff252525);
      if (view.getBackground() != null) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xffd6d3cb);
        bg.setCornerRadius(dp(12));
        view.setBackground(bg);
      }
    } else if (view instanceof ImageView) {
      android.graphics.ColorMatrix gray = new android.graphics.ColorMatrix();
      gray.setSaturation(0);
      ((ImageView) view).setColorFilter(new android.graphics.ColorMatrixColorFilter(gray));
    } else if (view.getBackground() != null) {
      GradientDrawable bg = new GradientDrawable();
      bg.setColor(0xffe5e2d9);
      bg.setCornerRadius(dp(18));
      view.setBackground(bg);
    }
    if (view instanceof android.view.ViewGroup) {
      android.view.ViewGroup group = (android.view.ViewGroup) view;
      for (int j = 0; j < group.getChildCount(); j++) paperStyle(group.getChildAt(j));
    }
  }

  void openClassicHome() {
    if (settingsDialog != null && settingsDialog.isShowing()) settingsDialog.dismiss();
    Intent query = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
    java.util.List<android.content.pm.ResolveInfo> homes =
        getPackageManager().queryIntentActivities(query, 0);
    for (android.content.pm.ResolveInfo info : homes) {
      String pkg = info.activityInfo.packageName;
      if (pkg.equals(getPackageName()) || pkg.equals("com.android.settings")) continue;
      Intent in =
          new Intent(Intent.ACTION_MAIN)
              .addCategory(Intent.CATEGORY_HOME)
              .setClassName(pkg, info.activityInfo.name)
              .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
      try {
        startActivity(in);
        return;
      } catch (Exception ignored) {
      }
    }
    try {
      startActivity(
          new Intent(android.provider.Settings.ACTION_HOME_SETTINGS)
              .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    } catch (Exception e) {
      Toast.makeText(this, "未找到系统经典桌面", 1).show();
    }
  }

  void updateKeepScreenOn() {
    boolean keepOn = p != null && p.getBoolean("keep_screen_on", false);
    if (keepOn) getWindow().addFlags(128);
    else getWindow().clearFlags(128);
  }

  void applyBrightness() {
    android.view.WindowManager.LayoutParams attrs = getWindow().getAttributes();
    int value = p.getInt("brightness", 0);
    attrs.screenBrightness = value == 0 ? -1f : Math.max(.05f, value / 100f);
    getWindow().setAttributes(attrs);
  }

  void fillOther(LinearLayout content) {
    boolean paper = lightPaper();
    ScrollView scroll = new ScrollView(this);
    LinearLayout body = new LinearLayout(this);
    body.setOrientation(1);
    body.setPadding(0, 0, 0, dp(24));
    scroll.addView(body);
    content.addView(scroll);

    body.addView(IosUi.header(this, "外观与显示", paper));
    LinearLayout appCard = IosUi.card(this, paper);
    String[] paperModes = {"关闭", "黑色电子书主题", "普通护眼模式电子书主题"};
    int paperMode = !p.getBoolean("paper_theme", false) ? 0 : p.getBoolean("paper_dark", false) ? 1 : 2;
    appCard.addView(IosUi.disclosureRow(this, "电子书主题", paperModes[paperMode], paper, false,
        () -> new AlertDialog.Builder(this)
            .setTitle("电子书主题")
            .setSingleChoiceItems(paperModes, paperMode, (dialog, which) -> {
              p.edit().putBoolean("paper_theme", which != 0).putBoolean("paper_dark", which == 1).apply();
              dialog.dismiss();
              draw();
              settingsPanel();
            }).setNegativeButton("取消", null).show()));
    body.addView(IosUi.footer(this,
        "黑色电子书：纯黑背景、柔灰图标，适合夜间。普通护眼电子书：暖纸色背景，适合白天。两种均为静态显示；屏幕仍会发光，可配合桌面亮度和自动调暗。", paper));
    appCard.addView(IosUi.divider(this, paper));
    appCard.addView(
        IosUi.switchRow(
            this,
            "后台活跃图标呼吸动画",
            p.getBoolean("breathing", true),
            paper,
            null,
            (v, on) -> {
              p.edit().putBoolean("breathing", on).apply();
              draw();
            }));
    appCard.addView(IosUi.divider(this, paper));
    LinearLayout brightRow = new LinearLayout(this);
    brightRow.setOrientation(1);
    brightRow.setPadding(dp(16), dp(12), dp(16), dp(12));
    LinearLayout brightTop = new LinearLayout(this);
    brightTop.setGravity(Gravity.CENTER_VERTICAL);
    TextView brightTitle = new TextView(this);
    brightTitle.setText("桌面亮度");
    brightTitle.setTextSize(16);
    brightTitle.setTextColor(IosUi.textPrimary(paper));
    brightTop.addView(brightTitle, new LinearLayout.LayoutParams(0, -2, 1));
    int curB = p.getInt("brightness", 0);
    TextView brightVal = new TextView(this);
    brightVal.setText(curB == 0 ? "跟随系统" : curB + "%");
    brightVal.setTextSize(15);
    brightVal.setTextColor(IosUi.textSecondary(paper));
    brightTop.addView(brightVal);
    brightRow.addView(brightTop);
    SeekBar slider = new SeekBar(this);
    slider.setMax(100);
    slider.setProgress(curB);
    slider.setPadding(0, dp(8), 0, 0);
    brightRow.addView(slider);
    slider.setOnSeekBarChangeListener(
        new SeekBar.OnSeekBarChangeListener() {
          public void onStartTrackingTouch(SeekBar v) {}

          public void onStopTrackingTouch(SeekBar v) {}

          public void onProgressChanged(SeekBar v, int n, boolean user) {
            if (user) {
              p.edit().putInt("brightness", n).apply();
              applyBrightness();
              brightVal.setText(n == 0 ? "跟随系统" : n + "%");
            }
          }
        });
    appCard.addView(brightRow);
    body.addView(appCard);
    body.addView(IosUi.footer(this, "图标橙色圆环表示应用后台运行中；灰色圆环表示检测失败；没有圆环表示未运行。状态按应用包名匹配，交换位置后仍会跟随应用。", paper));

    body.addView(IosUi.header(this, "省电策略", paper));
    LinearLayout beaconCard = IosUi.card(this, paper);
    beaconCard.addView(
        IosUi.switchRow(
            this,
            "1. 无动静 2 分钟屏幕变暗",
            p.getBoolean("idle_power", true),
            paper,
            null,
            (v, on) -> {
              p.edit().putBoolean("idle_power", on).apply();
              if (idlePower != null) {
                idlePower.setDim(false);
                idlePower.activity("setting");
              }
            }));
    beaconCard.addView(IosUi.divider(this, paper));
    beaconCard.addView(
        IosUi.switchRow(
            this,
            "3. 桌面保持屏幕常亮",
            p.getBoolean("keep_screen_on", false),
            paper,
            null,
            (v, on) -> {
              p.edit().putBoolean("keep_screen_on", on).apply();
              updateKeepScreenOn();
            }));
    beaconCard.addView(IosUi.divider(this, paper));
    beaconCard.addView(
        IosUi.switchRow(
            this,
            "2. Wi-Fi 离开自动锁屏休眠",
            p.getBoolean(WifiBeaconGuard.PREF_ENABLED, false),
            paper,
            null,
            (v, on) -> {
              p.edit().putBoolean(WifiBeaconGuard.PREF_ENABLED, on).apply();
              if (wifiBeaconGuard != null) wifiBeaconGuard.resetTimer();
              if (on) {
                ensureWifiBeaconLocationPermission(null);
                if (wifiBeaconGuard != null && !wifiBeaconGuard.isLocationEnabled()) {
                  Toast.makeText(this, "请开启系统定位开关，否则无法扫描附近 Wi-Fi", 1).show();
                }
              }
            }));
    beaconCard.addView(IosUi.divider(this, paper));
    String savedSsid = WifiBeaconGuard.normalizeSsid(p.getString(WifiBeaconGuard.PREF_SSID, ""));
    LinearLayout ssidRow =
        IosUi.disclosureRow(
            this, "目标 Wi-Fi SSID", savedSsid.isEmpty() ? "未选择" : savedSsid, paper, false, () -> {});
    TextView ssidVal = (TextView) ssidRow.getChildAt(1);
    ssidRow.setOnClickListener(v -> ensureWifiBeaconLocationPermission(() -> pickWifiBeaconSsid(ssidVal)));
    beaconCard.addView(ssidRow);
    beaconCard.addView(IosUi.divider(this, paper));
    int savedTimeout = WifiBeaconGuard.clampTimeoutMinutes(p.getInt(WifiBeaconGuard.PREF_TIMEOUT_MIN, 3));
    LinearLayout timeoutRow =
        IosUi.disclosureRow(this, "离开超时", savedTimeout + " 分钟", paper, false, () -> {});
    TextView timeoutVal = (TextView) timeoutRow.getChildAt(1);
    timeoutRow.setOnClickListener(v -> pickWifiBeaconTimeout(timeoutVal));
    beaconCard.addView(timeoutRow);
    body.addView(beaconCard);
    body.addView(
        IosUi.footer(
            this,
            "策略 1 会在无操作 2 分钟后调暗桌面；策略 2 每 60 秒扫描附近 Wi-Fi（无需连接），连续超时未检测到目标 SSID 且无媒体播放或近期操作时，先弹出 5 秒倒计时询问，无响应则自动熄屏进入深度休眠；按蓝牙键盘快捷键可随时唤醒。",
            paper));

    body.addView(IosUi.header(this, "状态展示", paper));
    LinearLayout statusCard = IosUi.card(this, paper);
    String[][] statusItems = {
      {"show_mobile_signal", "显示移动网络信号"},
      {"show_wifi", "显示 Wi-Fi"},
      {"show_net_speed", "显示上行下行速度"},
      {"show_vpn_status", "显示 VPN 代理状态"},
      {"show_accessibility_status", "显示按键服务状态"},
      {"show_bluetooth", "显示蓝牙"},
      {"show_hid_battery", "显示 HID 蓝牙与电量"},
      {"show_power", "显示功耗"},
      {"show_temperature", "显示电池温度"},
      {"show_memory", "显示内存占用"}
    };
    for (int idx = 0; idx < statusItems.length; idx++) {
      if (idx > 0) statusCard.addView(IosUi.divider(this, paper));
      final String key = statusItems[idx][0];
      statusCard.addView(
          IosUi.switchRow(
              this,
              statusItems[idx][1],
              p.getBoolean(key, true),
              paper,
              null,
              (v, on) -> {
                p.edit().putBoolean(key, on).apply();
                draw();
              }));
    }
    body.addView(statusCard);
    body.addView(IosUi.footer(this, "关闭不需要的状态展示项可减少状态栏占用与对应轮询开销。", paper));

    body.addView(IosUi.header(this, "输入法与语音", paper));
    LinearLayout imeCard = IosUi.card(this, paper);
    imeCard.addView(
        IosUi.switchRow(
            this,
            "完全禁用输入法（纯语音）",
            p.getBoolean("disable_ime", true),
            paper,
            () ->
                new AlertDialog.Builder(this)
                    .setTitle("完全禁用输入法")
                    .setMessage(
                        "开启后（默认开启）：\n"
                            + "• 自动禁用系统所有软键盘输入法，保持纯粹的语音交互体验。\n"
                            + "• 防止进入 Gemini / ChatGPT 等应用时自动弹出输入法，避免键盘遮挡底部的语音按钮，大幅提高自动模拟点击进入语音模式的成功率。\n\n"
                            + "需要打字时：\n"
                            + "• 临时关闭此开关即可自动恢复原输入法，进入应用后即可正常使用键盘。")
                    .setPositiveButton("知道了", null)
                    .show(),
            (v, on) -> {
              p.edit().putBoolean("disable_ime", on).apply();
              ImeGuard.apply(this, p, on, true);
            }));
    body.addView(imeCard);
    body.addView(IosUi.footer(this, "禁用输入法有助于提高按钮模拟点击的成功率，避免输入法弹出遮挡语音按钮。", paper));

    body.addView(IosUi.header(this, "事件提醒", paper));
    body.addView(IosUi.footer(this, "先选择事件，再设置声音。每个事件独立选择；试听的是当前窗口的选择，点保存后才生效。", paper));
    LinearLayout reminderCard = IosUi.card(this, paper);
    final java.util.Map<ReminderEvent, TextView> summaries = new java.util.HashMap<>();
    reminderCard.addView(IosUi.switchRow(this, "蓝牙与电量提醒总开关", p.getBoolean("reminder_enabled", true), paper, null,
        (v, on) -> {
          p.edit().putBoolean("reminder_enabled", on).apply();
          stopTonePreview();
          ButtonService.remindersChanged();
          for (ReminderEvent event : summaries.keySet()) summaries.get(event).setText(event.summary(p));
          if (on) ButtonService.refreshPhoneBattery();
        }));
    for (ReminderEvent event : ReminderEvent.ALL) {
      reminderCard.addView(IosUi.divider(this, paper));
      LinearLayout eventRow = IosUi.disclosureRow(this, event.title, event.summary(p), paper, false, () -> {});
      TextView value = (TextView) eventRow.getChildAt(1);
      value.setMaxLines(2);
      summaries.put(event, value);
      eventRow.setOnClickListener(v -> configureReminder(event, value));
      reminderCard.addView(eventRow);
    }
    body.addView(reminderCard);
    body.addView(IosUi.footer(this, "请开启响铃模式；静音／振动时仅震动。语音使用媒体音量，提示音使用通知音量。清理成功提示音独立于总开关，关闭声音仍显示派大星。电量低于 30% 时提醒，手机充电时不提醒。", paper));

    body.addView(IosUi.header(this, "网络与 VPN 代理", paper));
    LinearLayout netCard = IosUi.card(this, paper);
    netCard.addView(
        IosUi.switchRow(
            this,
            "启动应用前检测 VPN",
            p.getBoolean("proxy_guard", true),
            paper,
            null,
            (v, on) -> p.edit().putBoolean("proxy_guard", on).apply()));
    netCard.addView(IosUi.divider(this, paper));
    netCard.addView(
        IosUi.switchRow(
            this,
            "桌面启动时自动开启 Clash",
            p.getBoolean("proxy_on_boot", true),
            paper,
            null,
            (v, on) -> p.edit().putBoolean("proxy_on_boot", on).apply()));
    netCard.addView(IosUi.divider(this, paper));
    netCard.addView(
        IosUi.switchRow(
            this,
            "启动前校验出口节点（防飘号）",
            p.getBoolean(ProxyGuard.PREF_REQUIRE_JP, true),
            paper,
            null,
            (v, on) -> p.edit().putBoolean(ProxyGuard.PREF_REQUIRE_JP, on).apply()));
    netCard.addView(IosUi.divider(this, paper));
    LinearLayout regionRow =
        IosUi.disclosureRow(
            this,
            "安全节点范围",
            ProxyGuard.allowedRegionsSummary(p),
            paper,
            false,
            () -> {});
    TextView regionVal = (TextView) regionRow.getChildAt(1);
    regionVal.setMaxLines(2);
    regionRow.setOnClickListener(v -> pickProxyRegions(regionVal));
    netCard.addView(regionRow);
    netCard.addView(IosUi.divider(this, paper));
    netCard.addView(
        IosUi.disclosureRow(
            this,
            "需检测 VPN 的应用",
            ProxyGuard.configuredApps(p).size() + " 项",
            paper,
            false,
            this::pickProxyApps));
    netCard.addView(IosUi.divider(this, paper));
    LinearLayout diagRow =
        IosUi.disclosureRow(this, "立即检测本地 VPN 状态", "点击检测", paper, true, () -> {});
    TextView diagVal = (TextView) diagRow.getChildAt(1);
    diagRow.setOnClickListener(v -> proxyDiagnose(diagVal));
    netCard.addView(diagRow);
    body.addView(netCard);
    body.addView(
        IosUi.footer(
            this,
            "默认保护 ChatGPT / Grok / Gemini：先确认 Clash VPN 运行，再探测外网连通性与出口 IP 是否在安全节点范围内（默认日本 JP），异常时拦截进入并提示切换节点。",
            paper));

    body.addView(IosUi.header(this, "语音助手与 MCP", paper));
    LinearLayout vaCard = IosUi.card(this, paper);
    String vaSummary = VoiceAssistantConfig.isEnabled(p)
        ? "已开启 · 按键/按钮唤醒"
        : "未开启";
    vaCard.addView(
        IosUi.disclosureRow(
            this,
            "豆包语音助手与 MCP 工具",
            vaSummary,
            paper,
            false,
            () -> VoiceAssistantSettingsUi.show(this, p, paper)));
    body.addView(vaCard);
    body.addView(
        IosUi.footer(
            this,
            "支持离线唤醒词、语音启动本机应用，以及基于火山方舟豆包与远程 MCP Server 的 Agent 工具调用。",
            paper));

    body.addView(IosUi.header(this, "短信转发", paper));
    LinearLayout smsCard = IosUi.card(this, paper);

    // 1. Bark channel (Apple push channel)
    LinearLayout barkUrlRow =
        IosUi.disclosureRow(
            this,
            "1. Bark 推送（苹果手机通道）",
            SmsBarkForwarder.maskEndpoint(p.getString(SmsBarkForwarder.PREF_ENDPOINT, "")),
            paper,
            false,
            () -> {});
    final TextView barkUrlVal = (TextView) barkUrlRow.getChildAt(1);
    smsCard.addView(barkUrlRow);

    LinearLayout barkActionRow = new LinearLayout(this);
    barkActionRow.setGravity(Gravity.CENTER_VERTICAL);
    barkActionRow.setPadding(dp(16), dp(4), dp(16), dp(12));
    final TextView barkState = new TextView(this);
    barkState.setTextSize(13);
    barkActionRow.addView(barkState, new LinearLayout.LayoutParams(0, -2, 1f));
    final TextView barkBtnOn = createActionPill("开启", paper);
    final TextView barkBtnOff = createActionPill("关闭", paper);
    final TextView barkBtnTest = createActionPill("测试", paper);
    LinearLayout.LayoutParams pillGap1 = new LinearLayout.LayoutParams(-2, -2);
    pillGap1.leftMargin = dp(8);
    LinearLayout.LayoutParams pillGap2 = new LinearLayout.LayoutParams(-2, -2);
    pillGap2.leftMargin = dp(8);
    barkActionRow.addView(barkBtnOn);
    barkActionRow.addView(barkBtnOff, pillGap1);
    barkActionRow.addView(barkBtnTest, pillGap2);
    smsCard.addView(barkActionRow);

    final Runnable refreshBarkUi =
        () -> {
          boolean en = p.getBoolean(SmsBarkForwarder.PREF_ENABLED, false);
          boolean cfg =
              !SmsBarkForwarder.normalizeEndpoint(p.getString(SmsBarkForwarder.PREF_ENDPOINT, ""))
                  .isEmpty();
          updateChannelButtons(en, cfg, paper, barkState, barkBtnOn, barkBtnOff);
        };
    refreshBarkUi.run();
    barkUrlRow.setOnClickListener(v -> editSmsBarkEndpoint(barkUrlVal, refreshBarkUi));
    barkBtnOn.setOnClickListener(
        v -> {
          p.edit().putBoolean(SmsBarkForwarder.PREF_ENABLED, true).apply();
          ensureSmsPermissions();
          SmsBarkForwarder.onPreferencesUpdated(this);
          refreshBarkUi.run();
          if (SmsBarkForwarder.normalizeEndpoint(p.getString(SmsBarkForwarder.PREF_ENDPOINT, ""))
              .isEmpty()) {
            editSmsBarkEndpoint(barkUrlVal, refreshBarkUi);
          }
        });
    barkBtnOff.setOnClickListener(
        v -> {
          p.edit().putBoolean(SmsBarkForwarder.PREF_ENABLED, false).apply();
          refreshBarkUi.run();
        });
    barkBtnTest.setOnClickListener(
        v -> {
          if (SmsBarkForwarder.normalizeEndpoint(p.getString(SmsBarkForwarder.PREF_ENDPOINT, ""))
              .isEmpty()) {
            editSmsBarkEndpoint(barkUrlVal, refreshBarkUi);
            return;
          }
          barkBtnTest.setText("发送中…");
          barkBtnTest.setEnabled(false);
          SmsBarkForwarder.sendTestBark(
              this,
              msg -> {
                if (!isDestroyed() && !isFinishing()) {
                  barkBtnTest.setText("测试");
                  barkBtnTest.setEnabled(true);
                  Toast.makeText(this, msg, 1).show();
                }
              });
        });

    smsCard.addView(IosUi.divider(this, paper));

    // 2. Webhook channel
    LinearLayout webhookUrlRow =
        IosUi.disclosureRow(
            this,
            "2. Webhook 推送",
            SmsBarkForwarder.maskWebhookUrl(p.getString(SmsBarkForwarder.PREF_WEBHOOK_URL, "")),
            paper,
            false,
            () -> {});
    final TextView webhookUrlVal = (TextView) webhookUrlRow.getChildAt(1);
    smsCard.addView(webhookUrlRow);

    LinearLayout webhookActionRow = new LinearLayout(this);
    webhookActionRow.setGravity(Gravity.CENTER_VERTICAL);
    webhookActionRow.setPadding(dp(16), dp(4), dp(16), dp(12));
    final TextView webhookState = new TextView(this);
    webhookState.setTextSize(13);
    webhookActionRow.addView(webhookState, new LinearLayout.LayoutParams(0, -2, 1f));
    final TextView webhookBtnOn = createActionPill("开启", paper);
    final TextView webhookBtnOff = createActionPill("关闭", paper);
    final TextView webhookBtnTest = createActionPill("测试", paper);
    LinearLayout.LayoutParams wGap1 = new LinearLayout.LayoutParams(-2, -2);
    wGap1.leftMargin = dp(8);
    LinearLayout.LayoutParams wGap2 = new LinearLayout.LayoutParams(-2, -2);
    wGap2.leftMargin = dp(8);
    webhookActionRow.addView(webhookBtnOn);
    webhookActionRow.addView(webhookBtnOff, wGap1);
    webhookActionRow.addView(webhookBtnTest, wGap2);
    smsCard.addView(webhookActionRow);

    final Runnable refreshWebhookUi =
        () -> {
          boolean en = p.getBoolean(SmsBarkForwarder.PREF_WEBHOOK_ENABLED, false);
          boolean cfg =
              !SmsBarkForwarder.normalizeWebhookUrl(
                      p.getString(SmsBarkForwarder.PREF_WEBHOOK_URL, ""))
                  .isEmpty();
          updateChannelButtons(en, cfg, paper, webhookState, webhookBtnOn, webhookBtnOff);
        };
    refreshWebhookUi.run();
    webhookUrlRow.setOnClickListener(v -> editSmsWebhookUrl(webhookUrlVal, refreshWebhookUi));
    webhookBtnOn.setOnClickListener(
        v -> {
          p.edit().putBoolean(SmsBarkForwarder.PREF_WEBHOOK_ENABLED, true).apply();
          ensureSmsPermissions();
          SmsBarkForwarder.onPreferencesUpdated(this);
          refreshWebhookUi.run();
          if (SmsBarkForwarder.normalizeWebhookUrl(
                  p.getString(SmsBarkForwarder.PREF_WEBHOOK_URL, ""))
              .isEmpty()) {
            editSmsWebhookUrl(webhookUrlVal, refreshWebhookUi);
          }
        });
    webhookBtnOff.setOnClickListener(
        v -> {
          p.edit().putBoolean(SmsBarkForwarder.PREF_WEBHOOK_ENABLED, false).apply();
          refreshWebhookUi.run();
        });
    webhookBtnTest.setOnClickListener(
        v -> {
          if (SmsBarkForwarder.normalizeWebhookUrl(
                  p.getString(SmsBarkForwarder.PREF_WEBHOOK_URL, ""))
              .isEmpty()) {
            editSmsWebhookUrl(webhookUrlVal, refreshWebhookUi);
            return;
          }
          webhookBtnTest.setText("发送中…");
          webhookBtnTest.setEnabled(false);
          SmsBarkForwarder.sendTestWebhook(
              this,
              msg -> {
                if (!isDestroyed() && !isFinishing()) {
                  webhookBtnTest.setText("测试");
                  webhookBtnTest.setEnabled(true);
                  Toast.makeText(this, msg, 1).show();
                }
              });
        });

    smsCard.addView(IosUi.divider(this, paper));
    LinearLayout barkSourceRow =
        IosUi.disclosureRow(
            this,
            "来源标记",
            SmsBarkForwarder.resolveSourceTag(p),
            paper,
            false,
            () -> {});
    TextView barkSourceVal = (TextView) barkSourceRow.getChildAt(1);
    barkSourceRow.setOnClickListener(v -> editSmsBarkSource(barkSourceVal));
    smsCard.addView(barkSourceRow);
    body.addView(smsCard);
    body.addView(
        IosUi.footer(
            this,
            "Bark 与 Webhook 两个渠道可独立配置并支持同时开启；采用高优先级短信广播 + 收件箱观察者双通道去重、按渠道持久化重试队列与唤醒锁保活，断网恢复自动补发。",
            paper));

    body.addView(IosUi.header(this, "软件更新", paper));
    LinearLayout updateCard = IosUi.card(this, paper);
    updateCard.addView(
        IosUi.switchRow(
            this,
            "启动时自动检查更新",
            p.getBoolean(AppUpdater.PREF_AUTO_CHECK, true),
            paper,
            null,
            (v, on) -> p.edit().putBoolean(AppUpdater.PREF_AUTO_CHECK, on).apply()));
    updateCard.addView(IosUi.divider(this, paper));
    updateCard.addView(
        IosUi.disclosureRow(
            this,
            "立即检查更新",
            "当前 v" + AppUpdater.currentVersion(this),
            paper,
            true,
            () -> AppUpdater.check(this, p, false)));
    updateCard.addView(IosUi.divider(this, paper));
    LinearLayout sourceRow =
        IosUi.disclosureRow(
            this,
            "更新下载源",
            AppUpdater.sourceLabel(p),
            paper,
            false,
            () -> {});
    TextView sourceVal = (TextView) sourceRow.getChildAt(1);
    String[] sourceChoices = {
      "GitHub（默认）",
      "Gitee（低频备用）"
    };
    sourceRow.setOnClickListener(
        v ->
            new AlertDialog.Builder(this)
                .setTitle("选择更新下载源")
                .setSingleChoiceItems(
                    sourceChoices,
                    AppUpdater.sourceMode(p),
                    (dialog, which) -> {
                      p.edit().putInt(AppUpdater.PREF_SOURCE_MODE, which).apply();
                      sourceVal.setText(AppUpdater.sourceLabel(p));
                      dialog.dismiss();
                    })
                .setNegativeButton("取消", null)
                .show());
    updateCard.addView(sourceRow);
    body.addView(updateCard);
    body.addView(
        IosUi.footer(
            this,
            "默认从 GitHub Releases 检测并下载最新安装包；失败时不自动切换源。",
            paper));

    body.addView(IosUi.header(this, "系统与备份", paper));
    LinearLayout sysCard = IosUi.card(this, paper);
    sysCard.addView(
        IosUi.disclosureRow(this, "进入系统经典桌面", "临时操作其他应用", paper, false, this::openClassicHome));
    sysCard.addView(IosUi.divider(this, paper));
    sysCard.addView(
        IosUi.disclosureRow(
            this,
            "导出运行与崩溃日志",
            "",
            paper,
            false,
            () ->
                startActivityForResult(
                    new Intent(Intent.ACTION_CREATE_DOCUMENT)
                        .setType("text/plain")
                        .putExtra(
                            Intent.EXTRA_TITLE,
                            new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT)
                                    .format(new java.util.Date())
                                + ".log")
                        .addCategory(Intent.CATEGORY_OPENABLE),
                    95)));
    sysCard.addView(IosUi.divider(this, paper));
    sysCard.addView(
        IosUi.disclosureRow(
            this,
            "导出配置备份",
            "",
            paper,
            false,
            () ->
                startActivityForResult(
                    new Intent(Intent.ACTION_CREATE_DOCUMENT)
                        .setType("application/zip")
                        .putExtra(Intent.EXTRA_TITLE, "SimpleHome-backup.zip")
                        .addCategory(Intent.CATEGORY_OPENABLE),
                    93)));
    sysCard.addView(IosUi.divider(this, paper));
    sysCard.addView(
        IosUi.disclosureRow(
            this,
            "导入配置备份",
            "",
            paper,
            false,
            () ->
                startActivityForResult(
                    new Intent(Intent.ACTION_OPEN_DOCUMENT)
                        .setType("application/zip")
                        .addCategory(Intent.CATEGORY_OPENABLE),
                    94)));
    sysCard.addView(IosUi.divider(this, paper));
    sysCard.addView(IosUi.disclosureRow(this, "图片来源与许可", "派大星", paper, false,
        () -> new AlertDialog.Builder(this).setTitle("图片来源与许可")
            .setMessage("派大星图片：Nickelodeon / NickRewind\n来源：Wikimedia Commons，Patrick Star character.png\n许可：Creative Commons Attribution 3.0 Unported\n原始图片未修改，仅在界面中缩放显示。")
            .setPositiveButton("查看来源", (d, w) -> openCreditLink("https://commons.wikimedia.org/wiki/File:Patrick_Star_character.png"))
            .setNeutralButton("查看许可", (d, w) -> openCreditLink("https://creativecommons.org/licenses/by/3.0/"))
            .setNegativeButton("关闭", null).show()));
    sysCard.addView(IosUi.divider(this, paper));
    sysCard.addView(IosUi.disclosureRow(this, "系统音效来源与许可", "Android AOSP", paper, false,
        () -> new AlertDialog.Builder(this).setTitle("内置系统音效")
            .setMessage("8 段 Android AOSP 系统提示音已复制到应用资源中，全部离线播放，不访问其他手机的系统音频文件。\n许可：Apache License 2.0。\n原始 OGG 文件未修改，完整许可随 APK 提供。")
            .setPositiveButton("查看来源", (d, w) -> openCreditLink("https://android.googlesource.com/platform/frameworks/base/+/1cdfff555f4a21f71ccc978290e2e212e2f8b168/data/sounds/notifications/ogg/"))
            .setNeutralButton("查看许可", (d, w) -> openCreditLink("https://www.apache.org/licenses/LICENSE-2.0"))
            .setNegativeButton("关闭", null).show()));
    body.addView(sysCard);

    TextView ver = IosUi.footer(this, "BT QuickLaunch 1.7.0 · 双击 1 / 2 / 3 启动 · 三键清理", paper);
    ver.setGravity(Gravity.CENTER);
    ver.setPadding(0, dp(18), 0, dp(8));
    body.addView(ver);
  }

  void stopTonePreview() {
    if (voicePreview != null) { voicePreview.close(); voicePreview = null; }
    if (tonePreview != null) { tonePreview.close(); tonePreview = null; }
  }

  void previewTone(String toneId) {
    if (tonePreview == null) tonePreview = new SystemTonePlayer(this, new Handler());
    tonePreview.play(toneId, android.media.ToneGenerator.TONE_PROP_ACK);
    if (!ReminderAudio.ringing(this)) Toast.makeText(this, "当前静音／振动模式，试听仅震动；请开启响铃模式", 1).show();
  }

  void configureReminder(ReminderEvent event, TextView summary) {
    stopTonePreview();
    LinearLayout panel = new LinearLayout(this);
    panel.setOrientation(LinearLayout.VERTICAL);
    panel.setPadding(dp(24), dp(8), dp(24), dp(8));
    TextView description = new TextView(this);
    description.setText(event == ReminderEvent.CLEAN ? "清理命令全部成功后触发。声音关闭时仍显示派大星和“搞定了”。"
        : "此设置只对应“" + event.title + "”事件，不影响其他事件。");
    if (event != ReminderEvent.CLEAN && !p.getBoolean("reminder_enabled", true))
      description.append("\n注意：总开关当前关闭，保存后仍需打开总开关才会实际提醒。");
    description.setTextSize(15);
    panel.addView(description);
    RadioGroup modes = new RadioGroup(this);
    modes.setOrientation(LinearLayout.HORIZONTAL);
    String[] choices = event == ReminderEvent.CLEAN ? new String[] {"关闭提示音", "内置提示音"}
        : new String[] {"关闭", "语音播报", "内置提示音"};
    for (int i = 0; i < choices.length; i++) {
      RadioButton radio = new RadioButton(this);
      radio.setId(100 + i);
      radio.setText(choices[i]);
      radio.setTextSize(14);
      modes.addView(radio, new RadioGroup.LayoutParams(0, -2, 1));
    }
    int initial = !p.getBoolean(event.key, true) ? 0 : event == ReminderEvent.CLEAN ? 1
        : event.media(p).equals("voice") ? 1 : 2;
    modes.check(100 + initial);
    panel.addView(modes);
    TextView speech = new TextView(this);
    speech.setText("将播报：" + (event.speech == null ? "" : event.speech));
    speech.setTextSize(17);
    speech.setPadding(0, dp(12), 0, dp(12));
    panel.addView(speech);
    java.util.List<SystemTonePlayer.Entry> tones = SystemTonePlayer.list(this);
    String[] titles = new String[tones.size()];
    int selected = 0;
    for (int i = 0; i < tones.size(); i++) {
      titles[i] = tones.get(i).title;
      if (tones.get(i).id.equals(event.tone(p))) selected = i;
    }
    Spinner sound = new Spinner(this);
    sound.setAdapter(new ArrayAdapter<String>(this, android.R.layout.simple_spinner_dropdown_item, titles));
    sound.setSelection(selected);
    panel.addView(sound, new LinearLayout.LayoutParams(-1, dp(48)));
    Button preview = new Button(this);
    preview.setText("试听当前选择");
    panel.addView(preview);
    Runnable update = () -> {
      int mode = modes.getCheckedRadioButtonId() - 100;
      boolean voice = event != ReminderEvent.CLEAN && mode == 1;
      speech.setVisibility(voice ? View.VISIBLE : View.GONE);
      sound.setVisibility(mode > 0 && !voice ? View.VISIBLE : View.GONE);
      preview.setEnabled(mode > 0);
    };
    modes.setOnCheckedChangeListener((group, id) -> { stopTonePreview(); update.run(); });
    sound.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
      public void onItemSelected(android.widget.AdapterView<?> parent, View v, int position, long id) { stopTonePreview(); }
      public void onNothingSelected(android.widget.AdapterView<?> parent) {}
    });
    preview.setOnClickListener(v -> {
      stopTonePreview();
      int mode = modes.getCheckedRadioButtonId() - 100;
      if (event != ReminderEvent.CLEAN && mode == 1) {
        voicePreview = new OfflineVoiceAlerts(this, new Handler());
        voicePreview.play(event.asset);
        if (!ReminderAudio.ringing(this)) Toast.makeText(this, "当前为静音／振动模式，仅震动", 0).show();
      } else previewTone(tones.get(sound.getSelectedItemPosition()).id);
    });
    update.run();
    ScrollView scroll = new ScrollView(this);
    scroll.addView(panel);
    AlertDialog dialog = new AlertDialog.Builder(this).setTitle(event.title + " · 提醒设置")
        .setView(scroll).setPositiveButton("保存", (d, which) -> {
          int mode = modes.getCheckedRadioButtonId() - 100;
          android.content.SharedPreferences.Editor editor = p.edit().putBoolean(event.key, mode > 0);
          if (mode > 0) {
            if (event != ReminderEvent.CLEAN) editor.putString(event.mediaKey(), mode == 1 ? "voice" : "tone");
            editor.putString(event.toneKey(), tones.get(sound.getSelectedItemPosition()).id);
          }
          editor.apply();
          summary.setText(event.summary(p));
          ButtonService.remindersChanged();
          if (event == ReminderEvent.CLEAN) releaseCleanTone();
          if (event == ReminderEvent.PHONE_LOW && mode > 0) ButtonService.refreshPhoneBattery();
        }).setNegativeButton("取消", null).create();
    dialog.setOnDismissListener(d -> stopTonePreview());
    dialog.show();
  }

  void openCreditLink(String url) {
    try { startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))); }
    catch (Exception error) { Toast.makeText(this, "未找到可用浏览器", 0).show(); }
  }

  void fillWallpapers(LinearLayout content) {
    String[] labels = {"纯黑 · 默认静态", "纯白 · 静态", "墨绿 · 静态", "蓝紫 · 静态", "青黑 · 静态", "石墨 · 静态", "曜石 · 静态", "深海 · 静态", "烟金 · 静态", "从系统选择图片"};
    ScrollView scroll = new ScrollView(this);
    LinearLayout gallery = new LinearLayout(this);
    gallery.setOrientation(1);
    scroll.addView(gallery);
    content.addView(scroll, new LinearLayout.LayoutParams(-1, -1));
    int cols = isPortrait() ? 2 : 3;
    int rows = (labels.length + cols - 1) / cols;
    for (int r = 0; r < rows; r++) {
      LinearLayout row = new LinearLayout(this);
      gallery.addView(row, new LinearLayout.LayoutParams(-1, dp(150)));
      for (int c = 0; c < cols; c++) {
        int index = r * cols + c;
        if (index >= labels.length) {
          row.addView(new View(this), new LinearLayout.LayoutParams(0, -1, 1));
          continue;
        }
        final int n = index;
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(1);
        tile.setPadding(dp(6), dp(6), dp(6), dp(6));
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -1, 1);
        size.setMargins(dp(4), dp(4), dp(4), dp(4));
        row.addView(tile, size);
        FrameLayout preview = new FrameLayout(this);
        if (n < 9) preview.setBackgroundResource(staticWallpaperResource(n));
        else {
          preview.setBackgroundColor(0xff252c35);
          String path = p.getString("wallpaper", "");
          if (!path.isEmpty())
            try {
              ImageView image = new ImageView(this);
              image.setImageURI(android.net.Uri.parse(path));
              image.setScaleType(ImageView.ScaleType.CENTER_CROP);
              image.setAlpha(0.32f);
              preview.addView(image, new FrameLayout.LayoutParams(-1, -1));
            } catch (Exception ignored) {
            }
          else {
            TextView add = text("＋", 28);
            add.setGravity(Gravity.CENTER);
            preview.addView(add, new FrameLayout.LayoutParams(-1, -1));
          }
        }
        tile.addView(preview, new LinearLayout.LayoutParams(-1, 0, 1));
        boolean chosen =
            p.getString("wallpaper", "").isEmpty() ? p.getInt("background", 0) == n : n == 9;
        TextView label = text(labels[n] + (chosen ? "  ✓" : ""), 14);
        label.setGravity(Gravity.CENTER);
        label.setTextColor(chosen ? 0xff55d796 : 0xffa9b5c4);
        label.setPadding(0, dp(4), 0, 0);
        tile.addView(label, new LinearLayout.LayoutParams(-1, dp(28)));
        tile.setOnClickListener(
            v -> {
              if (n == 9) {
                try {
                  startActivityForResult(
                      new Intent(Intent.ACTION_OPEN_DOCUMENT)
                          .setType("image/*")
                          .addCategory(Intent.CATEGORY_OPENABLE)
                          .addFlags(
                              Intent.FLAG_GRANT_READ_URI_PERMISSION
                                  | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION),
                      91);
                } catch (Exception e) {
                  Toast.makeText(this, "无法打开相册", 0).show();
                }
              } else {
                p.edit().putInt("background", n).remove("wallpaper").apply();
                draw();
                settingsContent.removeAllViews();
                fillWallpapers(settingsContent);
              }
            });
      }
    }
  }

  static final String PREF_GPT_VOICE_MODE = "gpt_voice_mode";
  static final String GPT_VOICE_DIRECT = "direct";
  static final String GPT_VOICE_DOT = "dot";
  static final String GPT_VOICE_DEEPLINK = "https://chat.com/c?mode=voice";

  boolean isGptDirectVoiceMode() {
    return !GPT_VOICE_DOT.equals(p.getString(PREF_GPT_VOICE_MODE, GPT_VOICE_DIRECT));
  }

  String gptVoiceModeLabel() {
    return isGptDirectVoiceMode() ? "官方直达（极速）" : "DOT 通话模式";
  }

  boolean supportsVoice(String pkg) {
    return "com.openai.chatgpt".equals(pkg) || "com.google.android.apps.bard".equals(pkg)
        || "com.larus.nova".equals(pkg);
  }

  void open(String pkg, boolean voice) {
    if (voice && "com.openai.chatgpt".equals(pkg) && isGptDirectVoiceMode()) {
      VoiceAssistantService.pauseMic(this);
      try {
        Intent in =
            new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(GPT_VOICE_DEEPLINK))
                .setPackage(pkg)
                .putExtra(
                    "com.openai.feature.shortcut.impl.ShortcutInitializer.EXTRA_SHORTCUT",
                    "launcher_shortcut")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        AppLog.write("VOICE_DIRECT pkg=" + pkg, null);
        startActivity(in);
        return;
      } catch (Exception e) {
        AppLog.write("VOICE_DIRECT_FALLBACK err=" + e.getClass().getSimpleName(), null);
      }
    }
    if (voice && supportsVoice(pkg)) {
      VoiceAssistantService.pauseMic(this);
      ButtonService.requestVoice(pkg);
    }
    try {
      Intent in = getPackageManager().getLaunchIntentForPackage(pkg);
      if (in == null) throw new Exception();
      startActivity(in.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    } catch (Exception e) {
      Toast.makeText(this, "无法打开应用，请在右上角设置中重新选择", 1).show();
    }
  }

  void launch(int i) {
    VoiceAssistantService.pauseMic(this);
    if (cleaning) {
      queuedSlot = i;
      return;
    }
    AppLog.write("LAUNCH slot=" + i + " package=" + get(i, "pkg", pkgs[i]), null);
    cancelLaunch();
    busy = true;
    final int generation = launchGeneration;
    final String pkg = get(i, "pkg", pkgs[i]);
    if (needsProxy(i, pkg)) {
      guardedLaunch(i, generation, pkg, false, 0);
      return;
    }
    openConfiguredSlot(i, generation, pkg);
  }

  void openConfiguredSlot(int i, int generation, String pkg) {
    if (pkg.equals("com.openai.chatgpt")) {
      busy = false;
      open(pkg, p.getBoolean(i + "voice", true));
      return;
    }
    String before = get(i, "before", "");
    if (!before.isEmpty()) open(before, false);
    h.postDelayed(
        () -> {
          if (generation != launchGeneration) return;
          busy = false;
          open(pkg, supportsVoice(pkg) && p.getBoolean(i + "voice", true));
        },
        before.isEmpty() ? 0 : p.getInt(i + "delay", 3000));
  }

  /** Overseas apps (GPT / Grok / Gemini / user-configured) check the network first when the guard is on. */
  boolean needsProxy(int i, String pkg) {
    return p.getBoolean("proxy_guard", true) && ProxyGuard.shouldGuard(p, pkg);
  }

  static final int PROXY_RETRIES = 8, NETWORK_WAITS = 3, COLD_PROBE_RETRIES = 3;

  /**
   * Launch flow:
   * baseNetwork && proxyRunning -> verify exit region (when enabled) and open configured slot.
   * When Clash was just cold-started in this launch, perform a live external probe before opening
   * the target app so the app does not race ahead of proxy tunnel initialization.
   * Device offline -> wait a few times.
   * VPN/proxy missing -> start Clash Meta once and re-check.
   * GPT never forces a voice call when VPN/network is down; other apps still open after a warning.
   */
  void guardedLaunch(int i, int generation, String pkg, boolean started, int attempt) {
    try {
      networkWorker.execute(
          () -> {
            ProxyGuard.Status s = ProxyGuard.check(this);
            h.post(
                () -> {
                  if (generation != launchGeneration || isDestroyed()) return;
                  boolean gpt = pkg.equals("com.openai.chatgpt");
                  if (s.ready()) {
                    if (!p.getBoolean(ProxyGuard.PREF_REQUIRE_JP, true)) {
                      if (started) {
                        h.postDelayed(
                            () -> {
                              if (generation == launchGeneration && !isDestroyed()) {
                                openConfiguredSlot(i, generation, pkg);
                              }
                            },
                            1500);
                      } else {
                        openConfiguredSlot(i, generation, pkg);
                      }
                    } else {
                      verifyExitJpAndOpen(i, generation, pkg, started, 0);
                    }
                    return;
                  }
                  if (!s.baseNetwork) {
                    if (attempt < NETWORK_WAITS) {
                      if (attempt == 0) Toast.makeText(this, "等待网络连接…", 0).show();
                      retryGuarded(i, generation, pkg, started, attempt + 1, 2000);
                    } else failGuarded(pkg, gpt, "设备未联网，请检查 Wi-Fi 或移动数据");
                    return;
                  }
                  if (!started) {
                    if (!ProxyGuard.installed(this)) {
                      failGuarded(pkg, gpt, "未检测到 VPN 代理，且未安装 Clash Meta");
                      return;
                    }
                    Toast.makeText(this, "未检测到 VPN，正在启动 Clash Meta…", 0).show();
                    ProxyGuard.start(this);
                    retryGuarded(i, generation, pkg, true, 1, 600);
                    return;
                  }
                  if (attempt < PROXY_RETRIES) {
                    retryGuarded(i, generation, pkg, true, attempt + 1, 600);
                    return;
                  }
                  failGuarded(pkg, gpt, "未检测到 Clash Meta / mihomo 代理运行，请手动检查");
                });
          });
    } catch (java.util.concurrent.RejectedExecutionException e) {
      busy = false;
    }
  }

  void pickProxyRegions(TextView out) {
    String[][] opts = ProxyGuard.REGION_OPTIONS;
    String[] labels = new String[opts.length];
    boolean[] checked = new boolean[opts.length];
    java.util.LinkedHashSet<String> cur = ProxyGuard.allowedRegions(p);
    for (int i = 0; i < opts.length; i++) {
      labels[i] = opts[i][1];
      checked[i] = cur.contains(opts[i][0]);
    }
    new AlertDialog.Builder(this)
        .setTitle("安全节点范围（可多选）")
        .setMultiChoiceItems(opts.length > 0 ? labels : new String[0], checked, (d, which, isChecked) -> checked[which] = isChecked)
        .setPositiveButton(
            "保存",
            (d, w) -> {
              java.util.LinkedHashSet<String> next = new java.util.LinkedHashSet<>();
              for (int i = 0; i < opts.length; i++) if (checked[i]) next.add(opts[i][0]);
              if (next.isEmpty()) {
                Toast.makeText(this, "至少保留一个区域，已恢复默认日本 (JP)", 0).show();
                next.add("JP");
              }
              ProxyGuard.setAllowedRegions(p, next);
              out.setText(ProxyGuard.allowedRegionsSummary(p));
              updateVpnRegionBadge(lastVpnReady, false);
            })
        .setNeutralButton(
            "仅日本 (JP)",
            (d, w) -> {
              java.util.LinkedHashSet<String> jp = new java.util.LinkedHashSet<>();
              jp.add("JP");
              ProxyGuard.setAllowedRegions(p, jp);
              out.setText(ProxyGuard.allowedRegionsSummary(p));
              updateVpnRegionBadge(lastVpnReady, false);
            })
        .setNegativeButton("取消", null)
        .show();
  }

  void verifyExitJpAndOpen(
      int i, int generation, String pkg, boolean coldStarted, int probeAttempt) {
    if (probeAttempt == 0) {
      Toast.makeText(
              this,
              coldStarted ? "Clash 已启动，正在确认代理连通…" : "正在校验出口节点区域…",
              0)
          .show();
    }
    try {
      networkWorker.execute(
          () -> {
            ProxyGuard.ExitIpResult exit = ProxyGuard.checkExitCountry(this, coldStarted);
            h.post(
                () -> {
                  if (isDestroyed() || isFinishing()) return;
                  lastVpnRegionCheckAt = SystemClock.elapsedRealtime();
                  lastVpnReachable = exit.reachable;
                  lastVpnCountry = exit.country;
                  updateVpnRegionBadge(vpnIcon != null && vpnIcon.connected, false);
                  if (generation != launchGeneration) return;
                  if (exit.reachable && ProxyGuard.isAllowedRegion(p, exit.country)) {
                    openConfiguredSlot(i, generation, pkg);
                    return;
                  }
                  if (coldStarted && !exit.reachable && probeAttempt < COLD_PROBE_RETRIES) {
                    h.postDelayed(
                        () -> {
                          if (generation == launchGeneration && !isDestroyed()) {
                            verifyExitJpAndOpen(i, generation, pkg, true, probeAttempt + 1);
                          }
                        },
                        1000);
                    return;
                  }
                  busy = false;
                  String allowed = ProxyGuard.allowedRegionsSummary(p);
                  String title = exit.reachable ? "节点区域不符" : "代理节点不通";
                  String msg =
                      exit.reachable
                          ? ("当前节点："
                              + ProxyGuard.countryDisplayName(exit.country)
                              + " ("
                              + exit.country
                              + ")\n允许区域："
                              + allowed
                              + "\n已拦截打开，请前往 Clash 切换节点")
                          : ("当前无法连接外网（"
                              + exit.error
                              + "）\n已拦截打开，请切换可用节点");
                  if (proxyInterceptDialog != null && proxyInterceptDialog.isShowing()) {
                    proxyInterceptDialog.dismiss();
                  }
                  proxyInterceptDialog =
                      IosUi.showCarAlert(
                              this,
                              lightPaper(),
                              title,
                              msg,
                              0xffff9f0a,
                              "打开 Clash",
                              () -> ProxyGuard.openClashUi(this),
                              "关闭",
                              null,
                              true,
                              null)
                          .dialog;
                });
          });
    } catch (java.util.concurrent.RejectedExecutionException e) {
      busy = false;
    }
  }

  void retryGuarded(int i, int generation, String pkg, boolean started, int attempt, long delay) {
    h.postDelayed(
        () -> {
          if (generation == launchGeneration) guardedLaunch(i, generation, pkg, started, attempt);
        },
        delay);
  }

  void failGuarded(String pkg, boolean gpt, String reason) {
    AppLog.write("GUARD_NETWORK_FAILED pkg=" + pkg + " reason=" + reason, null);
    busy = false;
    if (gpt) {
      Toast.makeText(this, reason + "（未进入语音通话）", 1).show();
    } else {
      Toast.makeText(this, reason, 1).show();
      open(pkg, false);
    }
  }

  /** On desktop start or network recovery: if the VPN/proxy is not running, start Clash Meta. */
  void ensureProxyOnStart(final String logTag) {
    if (!p.getBoolean("proxy_on_boot", true) || !ProxyGuard.installed(this)) return;
    long now = SystemClock.elapsedRealtime();
    if ("NET_PROXY_START".equals(logTag) && now - lastAutoProxyAt < 30000L) return;
    lastAutoProxyAt = now;
    try {
      networkWorker.execute(
          () -> {
            ProxyGuard.ensureBatteryWhitelist();
            ProxyGuard.Status s = ProxyGuard.check(this);
            uiHandler.post(
                () -> {
                  if (isDestroyed() || cleaning || s.proxyRunning() || !s.baseNetwork) return;
                  AppLog.write(logTag, null);
                  ProxyGuard.start(this);
                });
          });
    } catch (java.util.concurrent.RejectedExecutionException ignored) {
    }
  }

  void registerProxyNetworkCallback() {
    if (proxyNetCallback != null) return;
    try {
      android.net.ConnectivityManager cm =
          (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
      if (cm == null) return;
      android.net.NetworkRequest req =
          new android.net.NetworkRequest.Builder()
              .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
              .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
              .build();
      proxyNetCallback =
          new android.net.ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(android.net.Network network) {
              uiHandler.post(
                  () -> {
                    if (isDestroyed() || !p.getBoolean("proxy_on_boot", true)) return;
                    if (desktopVisible) {
                      ensureProxyOnStart("NET_PROXY_START");
                    } else {
                      pendingAutoProxy = true;
                    }
                  });
            }
          };
      cm.registerNetworkCallback(req, proxyNetCallback);
    } catch (Exception ignored) {
      proxyNetCallback = null;
    }
  }

  void unregisterProxyNetworkCallback() {
    if (proxyNetCallback == null) return;
    try {
      android.net.ConnectivityManager cm =
          (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
      if (cm != null) cm.unregisterNetworkCallback(proxyNetCallback);
    } catch (Exception ignored) {
    } finally {
      proxyNetCallback = null;
    }
  }

  void proxyDiagnose(TextView out) {
    out.setText("检测中…");
    new Thread(
            () -> {
              ProxyGuard.Status s = ProxyGuard.check(this);
              String extra = "";
              if (s.ready() && p.getBoolean(ProxyGuard.PREF_REQUIRE_JP, true)) {
                ProxyGuard.ExitIpResult exit = ProxyGuard.checkExitCountry(this);
                extra = "  出口=" + (exit.reachable ? exit.country : "不通");
              }
              final String text = s.summary() + extra;
              runOnUiThread(() -> {
                if (!isDestroyed() && !isFinishing()) out.setText(text);
              });
            })
        .start();
  }

  protected void onDestroy() {
    if (settingsDialog != null && settingsDialog.isShowing()) settingsDialog.dismiss();
    if (gearMenuDialog != null && gearMenuDialog.isShowing()) gearMenuDialog.dismiss();
    if (proxyInterceptDialog != null && proxyInterceptDialog.isShowing()) proxyInterceptDialog.dismiss();
    if (idlePower != null) idlePower.stop();
    if (wifiBeaconGuard != null) wifiBeaconGuard.destroy();
    if (networkIndicators != null) networkIndicators.stop();
    if (memoryIndicator != null) memoryIndicator.stop();
    if (powerIndicator != null) powerIndicator.stop();
    stopTonePreview();
    unregisterVoiceStateReceiver();
    unregisterProxyNetworkCallback();
    cancelLaunch();
    uiHandler.removeCallbacksAndMessages(null);
    networkWorker.shutdownNow();
    regionWorker.shutdownNow();
    statusHandler.removeCallbacksAndMessages(null);
    super.onDestroy();
  }

  void configure(int i) {
    detailPage("位置 " + (i + 1) + " · 启动设置");
    boolean paper = lightPaper();
    option("更换目标应用", () -> pick(i, false));
    String slotPkg = get(i, "pkg", pkgs[i]);
    boolean gpt = slotPkg.equals("com.openai.chatgpt");
    LinearLayout card = IosUi.card(this, paper);
    card.addView(
        IosUi.switchRow(
            this,
            "启动前检测 VPN，未开启则自动启用 Clash Meta",
            ProxyGuard.shouldGuard(p, slotPkg),
            paper,
            null,
            (v, on) -> {
              ProxyGuard.setGuarded(p, slotPkg, on);
              draw();
            }));
    if (supportsVoice(slotPkg)) {
      card.addView(IosUi.divider(this, paper));
      String voiceTitle =
          gpt
              ? "打开 ChatGPT 后自动进入语音模式"
              : "com.larus.nova".equals(slotPkg)
                  ? "打开豆包后自动点击右上角电话，进入通话模式"
                  : "自动进入 Gemini Live 语音（会先收起键盘）";
      card.addView(
          IosUi.switchRow(
              this,
              voiceTitle,
              p.getBoolean(i + "voice", true),
              paper,
              null,
              (v, on) -> {
                p.edit().putBoolean(i + "voice", on).apply();
                draw();
              }));
      if (gpt) {
        card.addView(IosUi.divider(this, paper));
        LinearLayout modeRow =
            IosUi.disclosureRow(this, "默认语音模式", gptVoiceModeLabel(), paper, false, () -> {});
        TextView modeSummary = (TextView) modeRow.getChildAt(1);
        modeRow.setOnClickListener(
            v -> {
              String[] items = {
                "官方直达语音（推荐，极速且默认外放）",
                "DOT 通话模式（自动点 DOT + 呼叫 + 免提）"
              };
              int checked = isGptDirectVoiceMode() ? 0 : 1;
              new AlertDialog.Builder(this)
                  .setTitle("ChatGPT 默认语音模式")
                  .setSingleChoiceItems(
                      items,
                      checked,
                      (d, which) -> {
                        String val = which == 0 ? GPT_VOICE_DIRECT : GPT_VOICE_DOT;
                        p.edit().putString(PREF_GPT_VOICE_MODE, val).apply();
                        if (modeSummary != null) modeSummary.setText(gptVoiceModeLabel());
                        d.dismiss();
                      })
                  .setNegativeButton("取消", null)
                  .show();
            });
        card.addView(modeRow);
      }
    }
    LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
    cardLp.setMargins(dp(4), dp(8), dp(4), dp(4));
    settingsContent.addView(card, cardLp);
    if (!p.getBoolean("proxy_guard", true))
      settingsContent.addView(IosUi.footer(this, "提示：“通用设置 → 网络与 VPN 代理”总开关已关闭，此项暂不生效。", paper));
    if (gpt)
      settingsContent.addView(
          IosUi.footer(this, "GPT 特殊规则：先检查设备联网与 VPN；未开启则启动 Clash 并复检；复检失败不会强行进入通话。", paper));
    if (!gpt) {
      option("设置前置应用", () -> pick(i, true));
      option(
          "取消前置应用",
          () -> {
            p.edit().putString(i + "before", "").apply();
            Toast.makeText(this, "前置应用已取消", 0).show();
          });
      TextView delay = text("前置等待时间：" + (p.getInt(i + "delay", 3000) / 1000) + " 秒", 15);
      settingsContent.addView(delay);
      SeekBar bar = new SeekBar(this);
      bar.setMax(9);
      bar.setProgress(Math.max(0, Math.min(9, p.getInt(i + "delay", 3000) / 1000 - 1)));
      settingsContent.addView(bar);
      bar.setOnSeekBarChangeListener(
          new SeekBar.OnSeekBarChangeListener() {
            public void onStartTrackingTouch(SeekBar b) {}

            public void onStopTrackingTouch(SeekBar b) {}

            public void onProgressChanged(SeekBar b, int v, boolean user) {
              if (user) {
                p.edit().putInt(i + "delay", (v + 1) * 1000).apply();
                delay.setText("前置等待时间：" + (v + 1) + " 秒");
              }
            }
          });
    }
  }

  void reorder(int from) {
    detailPage("交换应用位置");
    for (int j = 0; j < 4; j++) {
      final int to = j;
      option(
          "位置 " + (j + 1) + " · " + get(j, "name", names[j]),
          () -> {
            if (to == from) return;
            String aIcon = p.getString(from + "icon", ""), bIcon = p.getString(to + "icon", "");
            String aName = get(from, "name", names[from]), bName = get(to, "name", names[to]);
            String aPkg = get(from, "pkg", pkgs[from]), bPkg = get(to, "pkg", pkgs[to]);
            String
                aBefore = get(from, "before", from == 0 ? "com.github.metacubex.clash.meta" : ""),
                bBefore = get(to, "before", to == 0 ? "com.github.metacubex.clash.meta" : "");
            boolean av = p.getBoolean(from + "voice", from == 0),
                bv = p.getBoolean(to + "voice", to == 0);
            int ad = p.getInt(from + "delay", 3000), bd = p.getInt(to + "delay", 3000);
            p.edit()
                .putString(from + "icon", bIcon)
                .putString(to + "icon", aIcon)
                .putString(from + "name", bName)
                .putString(to + "name", aName)
                .putString(from + "pkg", bPkg)
                .putString(to + "pkg", aPkg)
                .putString(from + "before", bBefore)
                .putString(to + "before", aBefore)
                .putBoolean(from + "voice", bv)
                .putBoolean(to + "voice", av)
                .putInt(from + "delay", bd)
                .putInt(to + "delay", ad)
                .apply();
            draw();
            settingsPanel();
          });
    }
  }

  void wallpapers() {
    new AlertDialog.Builder(this)
        .setTitle("背景与壁纸")
        .setItems(
            new String[] {"纯黑（默认）", "纯白", "暗夜精灵 · 墨绿", "午夜星雾 · 蓝紫", "幽谷微光 · 青黑", "从相册选择"},
            (d, w) -> {
              if (w == 5) {
                try {
                  startActivityForResult(
                      new Intent(Intent.ACTION_OPEN_DOCUMENT)
                          .setType("image/*")
                          .addCategory(Intent.CATEGORY_OPENABLE)
                          .addFlags(
                              Intent.FLAG_GRANT_READ_URI_PERMISSION
                                  | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION),
                      91);
                } catch (Exception e) {
                  Toast.makeText(this, "没有可用的相册或文件选择器", 1).show();
                }
              } else {
                p.edit().putInt("background", w).remove("wallpaper").apply();
                draw();
              }
            })
        .show();
  }

  void background(FrameLayout root) {
    if (p.getBoolean("paper_theme", false)) {
      root.setBackgroundColor(p.getBoolean("paper_dark", false) ? Color.BLACK : 0xffe5e2d9);
      return;
    }
    int b = p.getInt("background", 0);
    root.setBackgroundResource(staticWallpaperResource(b));
    String uri = p.getString("wallpaper", "");
    if (!uri.isEmpty()) {
      try {
        android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        java.io.InputStream in = getContentResolver().openInputStream(android.net.Uri.parse(uri));
        android.graphics.BitmapFactory.decodeStream(in, null, o);
        in.close();
        o.inSampleSize = 1;
        while (o.outWidth / o.inSampleSize > 2400 || o.outHeight / o.inSampleSize > 2400)
          o.inSampleSize *= 2;
        o.inJustDecodeBounds = false;
        in = getContentResolver().openInputStream(android.net.Uri.parse(uri));
        android.graphics.Bitmap bm = android.graphics.BitmapFactory.decodeStream(in, null, o);
        in.close();
        if (bm == null) throw new Exception();
        ImageView wall = new ImageView(this);
        wall.setScaleType(ImageView.ScaleType.CENTER_CROP);
        wall.setImageBitmap(bm);
        wall.setAlpha(0.32f);
        root.addView(wall, new FrameLayout.LayoutParams(-1, -1));
      } catch (Exception e) {
        p.edit().remove("wallpaper").apply();
        Toast.makeText(this, "壁纸不可用，已恢复背景", 0).show();
      }
    }
  }

  int staticWallpaperResource(int index) {
    int safe = index >= 0 && index <= 8 ? index : 0;
    return getResources().getIdentifier("wallpaper_static_" + safe, "drawable", getPackageName());
  }

  boolean lightPaper() {
    return p != null && p.getBoolean("paper_theme", false) && !p.getBoolean("paper_dark", false);
  }

  protected void onActivityResult(int r, int c, Intent data) {
    super.onActivityResult(r, c, data);
    if (r == 95 && c == RESULT_OK && data != null && data.getData() != null) {
      new Thread(
              () -> {
                try {
                  java.io.File file =
                      new java.io.File(
                          getFilesDir(),
                          "logs/"
                              + new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT)
                                  .format(new java.util.Date())
                              + ".log");
                  try (java.io.InputStream in = new java.io.FileInputStream(file);
                      java.io.OutputStream out =
                          getContentResolver().openOutputStream(data.getData())) {
                    byte[] buffer = new byte[8192];
                    int n;
                    while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
                  }
                  runOnUiThread(() -> Toast.makeText(this, "日志已导出", 0).show());
                } catch (Exception ex) {
                  runOnUiThread(() -> Toast.makeText(this, "日志导出失败", 1).show());
                }
              })
          .start();
      return;
    }
    if ((r == 93 || r == 94) && c == RESULT_OK && data != null && data.getData() != null) {
      cancelLaunch();
      new Thread(
              () -> {
                try {
                  if (r == 93) ConfigBackup.write(this, p, data.getData());
                  else ConfigBackup.restore(this, p, data.getData());
                  runOnUiThread(
                      () -> {
                        draw();
                        settingsPanel();
                        Toast.makeText(this, r == 93 ? "备份已导出" : "配置已恢复", 0).show();
                      });
                } catch (Exception ex) {
                  runOnUiThread(() -> Toast.makeText(this, "备份操作失败：" + ex.getMessage(), 1).show());
                }
              })
          .start();
      return;
    }
    if (r == 92 && c == RESULT_OK && data != null && data.getData() != null && pendingIcon >= 0) {
      try {
        int slot = pendingIcon;
        java.io.InputStream in = getContentResolver().openInputStream(data.getData());
        android.graphics.BitmapFactory.Options options =
            new android.graphics.BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        android.graphics.BitmapFactory.decodeStream(in, null, options);
        in.close();
        options.inSampleSize = 1;
        while (options.outWidth / options.inSampleSize > 512
            || options.outHeight / options.inSampleSize > 512) options.inSampleSize *= 2;
        options.inJustDecodeBounds = false;
        in = getContentResolver().openInputStream(data.getData());
        android.graphics.Bitmap bitmap =
            android.graphics.BitmapFactory.decodeStream(in, null, options);
        in.close();
        if (bitmap == null) throw new Exception();
        java.io.File out =
            new java.io.File(getFilesDir(), "icon-" + java.util.UUID.randomUUID() + ".png");
        java.io.FileOutputStream stream = new java.io.FileOutputStream(out);
        bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, stream);
        stream.close();
        p.edit().putString(slot + "icon", out.getAbsolutePath()).apply();
        draw();
        settingsPanel();
      } catch (Exception ex) {
        Toast.makeText(this, "无法读取图标图片", 1).show();
      }
      pendingIcon = -1;
      return;
    }
    if (r == 91 && c == RESULT_OK && data != null && data.getData() != null) {
      try {
        getContentResolver()
            .takePersistableUriPermission(data.getData(), Intent.FLAG_GRANT_READ_URI_PERMISSION);
        p.edit().putString("wallpaper", data.getData().toString()).putInt("background", 0).apply();
        draw();
        if (settingsDialog != null && settingsDialog.isShowing()) {
          settingsContent.removeAllViews();
          fillWallpapers(settingsContent);
        }
      } catch (Exception e) {
        Toast.makeText(this, "无法读取这张图片，请重新选择", 1).show();
      }
    }
  }

  void cancelLaunch() {
    stopTonePreview();
    clearCleanFeedback();
    AppLog.write("CANCEL generation=" + launchGeneration, null);
    queuedSlot=-1;
    launchGeneration++;
    h.removeCallbacksAndMessages(null);
    busy = false;
    ButtonService.cancelVoice();
  }

  void clearCleanFeedback() {
    FrameLayout old = cleanFeedback;
    cleanFeedback = null;
    feedbackHandler.removeCallbacksAndMessages(null);
    releaseCleanTone();
    if (old != null) {
      old.animate().cancel();
      if (old.getParent() instanceof android.view.ViewGroup)
        ((android.view.ViewGroup) old.getParent()).removeView(old);
    }
  }

  void releaseCleanTone() {
    if (cleanTone != null) { cleanTone.close(); cleanTone = null; }
  }

  void playCleanSuccessTone() {
    if (!ReminderEvent.CLEAN.enabled(p)) return;
    if (!ReminderAudio.ringing(this)) { ReminderAudio.vibrate(this); return; }
    if (cleanTone == null) cleanTone = new SystemTonePlayer(this, feedbackHandler);
    cleanTone.play(ReminderEvent.CLEAN.tone(p), android.media.ToneGenerator.TONE_PROP_ACK);
    AppLog.write("CLEAN_SUCCESS_TONE requested", null);
  }

  void showCleanFeedback() {
    clearCleanFeedback();
    if (!desktopVisible || desktopRoot == null) return;
    if (idlePower != null) idlePower.activity("clean_success");
    final FrameLayout overlay = new FrameLayout(this);
    cleanFeedback = overlay;
    overlay.setContentDescription("Apps Cleared");
    final LinearLayout successContent = new LinearLayout(this);
    successContent.setOrientation(LinearLayout.VERTICAL);
    successContent.setGravity(Gravity.CENTER);
    successContent.setPadding(dp(20), dp(16), dp(20), dp(16));
    ImageView patrick = new ImageView(this);
    patrick.setScaleType(ImageView.ScaleType.FIT_CENTER);
    patrick.setContentDescription("派大星");
    patrick.setImageResource(getResources().getIdentifier("cleanup_patrick", "drawable", getPackageName()));
    successContent.addView(patrick, new LinearLayout.LayoutParams(-1, 0, 1));
    final TextView message = new TextView(this);
    message.setText("Apps Cleared");
    message.setTextSize(64);
    message.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
    message.setTextColor(0xffb6f4dc);
    message.setGravity(Gravity.CENTER);
    successContent.addView(message, new LinearLayout.LayoutParams(-1, -2));
    successContent.setVisibility(View.VISIBLE);
    overlay.addView(successContent, new FrameLayout.LayoutParams(-1, -1));
    desktopRoot.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
    overlay.setBackgroundColor(0xff0a1418);
    playCleanSuccessTone();
    AppLog.write("CLEAN_FEEDBACK shown", null);
    feedbackHandler.postDelayed(() -> {
      if (cleanFeedback != overlay) return;
      overlay.animate().alpha(0f).setDuration(150).withEndAction(() -> {
        if (cleanFeedback == overlay) clearCleanFeedback();
      }).start();
    }, 700);
  }

  void clean() {
    VoiceAssistantService.pauseMic(this);
    if (cleaning) return;
    cleaning = true;
    queuedSlot = -1;
    AppLog.write("CLEAN_REQUEST", null);
    cancelLaunch();
    new Thread(
            () -> {
              try {
                Set<String> targets = new HashSet<>(Arrays.asList(pkgs));
                targets.add("mark.via");
                for (int i = 0; i < 4; i++) targets.add(get(i, "pkg", pkgs[i]));
                StringBuilder cmd = new StringBuilder("result=0; ");
                for (String pkg : targets)
                  if (pkg.matches("[a-zA-Z0-9_.]+")
                      && !Arrays.asList(
                              "com.benbenyu.btquicklaunch",
                              "com.github.metacubex.clash.meta")
                          .contains(pkg)) cmd.append("am force-stop ").append(pkg).append(" || result=1; ");
                java.lang.Process process = new ProcessBuilder("su", "-c", cmd.append("exit $result").toString()).start();
                if (!process.waitFor(8, java.util.concurrent.TimeUnit.SECONDS)) {
                  process.destroy();
                  throw new Exception("清理超时");
                }
                int result = process.exitValue();
                AppLog.write("CLEAN_RESULT exit=" + result, null);
                runOnUiThread(() -> {
                  if (isDestroyed() || isFinishing()) return;
                  if (result == 0) {
                    statusHandler.removeCallbacks(statusTick);
                    statusHandler.post(statusTick);
                    showCleanFeedback();
                  }
                  else Toast.makeText(this, "清理失败，请检查 Root 授权", 1).show();
                });
              } catch (Exception e) {
                AppLog.write("CLEAN_FAILED", e);
                runOnUiThread(() -> {
                  if (!isDestroyed() && !isFinishing())
                    Toast.makeText(this, "清理失败，请查看日志或 Root 授权", 1).show();
                });
              } finally {
                runOnUiThread(
                    () -> {
                      cleaning = false;
                      int next = queuedSlot;
                      queuedSlot = -1;
                      if (next >= 0 && !isDestroyed() && !isFinishing()) launch(next);
                    });
              }
            })
        .start();
  }

  void pick(int i, boolean before) {
    cancelLaunch();
    settingsTab = 0;
    if (settingsDialog == null || !settingsDialog.isShowing()) settingsPanel();
    settingsContent.removeAllViews();
    TextView title = text(before ? "选择前置应用" : "位置 " + (i + 1) + " · 选择应用", 20);
    settingsContent.addView(title);
    EditText search = new EditText(this);
    search.setSingleLine();
    search.setTextColor(IosUi.textPrimary(lightPaper()));
    search.setHintTextColor(0xff919cab);
    search.setHint("搜索应用");
    settingsContent.addView(search);
    List<ResolveInfo> apps =
        getPackageManager()
            .queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0);
    Collections.sort(
        apps,
        (x, y) ->
            x.loadLabel(getPackageManager())
                .toString()
                .compareToIgnoreCase(y.loadLabel(getPackageManager()).toString()));
    ListView list = new ListView(this);
    settingsContent.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
    ArrayList<ResolveInfo> filtered = new ArrayList<>();
    BaseAdapter adapter =
        new BaseAdapter() {
          public int getCount() {
            return filtered.size();
          }

          public Object getItem(int pos) {
            return filtered.get(pos);
          }

          public long getItemId(int pos) {
            return pos;
          }

          public View getView(int pos, View reuse, android.view.ViewGroup parent) {
            ResolveInfo app = filtered.get(pos);
            LinearLayout row = new LinearLayout(MainActivity.this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(12), dp(8), dp(12), dp(8));
            ImageView icon = new CircularIconView(MainActivity.this);
            icon.setImageDrawable(app.loadIcon(getPackageManager()));
            icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            row.addView(icon, new LinearLayout.LayoutParams(dp(36), dp(36)));
            row.addView(text(app.loadLabel(getPackageManager()).toString(), 16));
            return row;
          }
        };
    list.setAdapter(adapter);
    Runnable filter =
        () -> {
          filtered.clear();
          String q = search.getText().toString().toLowerCase(java.util.Locale.ROOT);
          for (ResolveInfo app : apps)
            if (!app.activityInfo.packageName.equals(getPackageName())
                && app.loadLabel(getPackageManager())
                    .toString()
                    .toLowerCase(java.util.Locale.ROOT)
                    .contains(q)) filtered.add(app);
          adapter.notifyDataSetChanged();
        };
    search.addTextChangedListener(
        new android.text.TextWatcher() {
          public void beforeTextChanged(CharSequence c, int st, int count, int after) {}

          public void onTextChanged(CharSequence c, int st, int beforeCount, int count) {
            filter.run();
          }

          public void afterTextChanged(android.text.Editable e) {}
        });
    filter.run();
    list.setOnItemClickListener(
        (parent, view, pos, id) -> {
          ResolveInfo app = filtered.get(pos);
          p.edit().putString(i + (before ? "before" : "pkg"), app.activityInfo.packageName).apply();
          if (!before)
            p.edit()
                .remove(i + "icon")
                .putString(i + "name", app.loadLabel(getPackageManager()).toString())
                .putBoolean(i + "voice", supportsVoice(app.activityInfo.packageName))
                .apply();
          ((android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE))
              .hideSoftInputFromWindow(search.getWindowToken(), 0);
          draw();
          settingsPanel();
        });
  }

  void pickProxyApps() {
    settingsTab = 2;
    detailPage("需检测代理的应用（点击切换）");
    EditText search = new EditText(this);
    search.setSingleLine();
    search.setTextColor(lightPaper() ? 0xff252525 : 0xffcccccc);
    search.setHintTextColor(0xff919cab);
    search.setHint("搜索已安装应用（新安装的应用也会自动出现在此）");
    settingsContent.addView(search);
    List<ResolveInfo> apps =
        getPackageManager()
            .queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0);
    Collections.sort(
        apps,
        (x, y) -> {
          boolean gx = ProxyGuard.shouldGuard(p, x.activityInfo.packageName);
          boolean gy = ProxyGuard.shouldGuard(p, y.activityInfo.packageName);
          if (gx != gy) return gx ? -1 : 1;
          return x.loadLabel(getPackageManager())
              .toString()
              .compareToIgnoreCase(y.loadLabel(getPackageManager()).toString());
        });
    ListView list = new ListView(this);
    settingsContent.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
    ArrayList<ResolveInfo> filtered = new ArrayList<>();
    BaseAdapter adapter =
        new BaseAdapter() {
          public int getCount() {
            return filtered.size();
          }

          public Object getItem(int pos) {
            return filtered.get(pos);
          }

          public long getItemId(int pos) {
            return pos;
          }

          public View getView(int pos, View reuse, android.view.ViewGroup parent) {
            ResolveInfo app = filtered.get(pos);
            String pkg = app.activityInfo.packageName;
            boolean on = ProxyGuard.shouldGuard(p, pkg);
            LinearLayout row = new LinearLayout(MainActivity.this);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(12), dp(8), dp(12), dp(8));
            ImageView icon = new CircularIconView(MainActivity.this);
            icon.setImageDrawable(app.loadIcon(getPackageManager()));
            icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
            row.addView(icon, new LinearLayout.LayoutParams(dp(36), dp(36)));
            LinearLayout col = new LinearLayout(MainActivity.this);
            col.setOrientation(1);
            col.setPadding(dp(12), 0, dp(12), 0);
            TextView title = new TextView(MainActivity.this);
            title.setText(app.loadLabel(getPackageManager()).toString());
            title.setTextSize(16);
            title.setTextColor(lightPaper() ? 0xff252525 : 0xffcccccc);
            col.addView(title);
            TextView sub = new TextView(MainActivity.this);
            sub.setText(pkg);
            sub.setTextSize(11);
            sub.setTextColor(0xff919cab);
            col.addView(sub);
            row.addView(col, new LinearLayout.LayoutParams(0, -2, 1));
            TextView badge = new TextView(MainActivity.this);
            badge.setText(on ? "已启用 ✓" : "未启用");
            badge.setTextSize(14);
            badge.setTextColor(on ? 0xff55d796 : 0xff7f8a99);
            row.addView(badge);
            return row;
          }
        };
    list.setAdapter(adapter);
    Runnable filter =
        () -> {
          filtered.clear();
          String q = search.getText().toString().toLowerCase(java.util.Locale.ROOT);
          for (ResolveInfo app : apps) {
            String pkg = app.activityInfo.packageName;
            if (pkg.equals(getPackageName()) || pkg.equals(ProxyGuard.CLASH)) continue;
            String label = app.loadLabel(getPackageManager()).toString().toLowerCase(java.util.Locale.ROOT);
            if (label.contains(q) || pkg.toLowerCase(java.util.Locale.ROOT).contains(q))
              filtered.add(app);
          }
          adapter.notifyDataSetChanged();
        };
    search.addTextChangedListener(
        new android.text.TextWatcher() {
          public void beforeTextChanged(CharSequence c, int st, int count, int after) {}

          public void onTextChanged(CharSequence c, int st, int beforeCount, int count) {
            filter.run();
          }

          public void afterTextChanged(android.text.Editable e) {}
        });
    filter.run();
    list.setOnItemClickListener(
        (parent, view, pos, id) -> {
          String pkg = filtered.get(pos).activityInfo.packageName;
          boolean next = !ProxyGuard.shouldGuard(p, pkg);
          ProxyGuard.setGuarded(p, pkg, next);
          adapter.notifyDataSetChanged();
          draw();
        });
  }

  private LinearLayout desktopVoiceCard;
  private VoiceOverlayPanel.SiriEdgeGlowView desktopGlowView;
  private VoiceOverlayPanel.SiriWaveformView desktopWaveView;
  private TextView desktopVoiceStatus;
  private TextView desktopVoiceBody;
  private BroadcastReceiver voiceStateReceiver;
  private boolean voiceReceiverRegistered = false;

  void attachDesktopVoiceCard(FrameLayout root) {
    boolean paper = lightPaper();
    desktopGlowView = new VoiceOverlayPanel.SiriEdgeGlowView(this);
    desktopGlowView.setVisibility(View.GONE);
    desktopGlowView.setClickable(true);
    desktopGlowView.setOnClickListener(v -> VoiceAssistantService.interruptOrFinish(this));
    root.addView(desktopGlowView, new FrameLayout.LayoutParams(-1, -1));

    desktopVoiceCard = new LinearLayout(this);
    desktopVoiceCard.setOrientation(LinearLayout.VERTICAL);
    desktopVoiceCard.setPadding(dp(14), dp(12), dp(14), dp(12));
    desktopVoiceCard.setBackground(IosUi.roundRect(paper ? 0xF2FFFFFF : 0xEB1C1C1E, 16, this));
    desktopVoiceCard.setVisibility(View.GONE);
    desktopVoiceCard.setOnClickListener(v -> VoiceAssistantService.interruptOrFinish(this));

    desktopVoiceStatus = new TextView(this);
    desktopVoiceStatus.setTextSize(13);
    desktopVoiceStatus.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
    desktopVoiceStatus.setTextColor(IosUi.accent(paper));
    desktopVoiceCard.addView(desktopVoiceStatus);

    desktopWaveView = new VoiceOverlayPanel.SiriWaveformView(this);
    LinearLayout.LayoutParams dwp = new LinearLayout.LayoutParams(-1, dp(34));
    dwp.topMargin = dp(4);
    desktopVoiceCard.addView(desktopWaveView, dwp);

    desktopVoiceBody = new TextView(this);
    desktopVoiceBody.setTextSize(14);
    desktopVoiceBody.setTextColor(IosUi.textPrimary(paper));
    desktopVoiceBody.setPadding(0, dp(4), 0, 0);
    desktopVoiceBody.setMaxLines(6);
    desktopVoiceCard.addView(desktopVoiceBody);

    FrameLayout.LayoutParams vp = new FrameLayout.LayoutParams(dp(340), -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
    vp.topMargin = dp(48);
    root.addView(desktopVoiceCard, vp);
  }

  void registerVoiceStateReceiver() {
    if (voiceReceiverRegistered) return;
    voiceStateReceiver =
        new BroadcastReceiver() {
          @Override
          public void onReceive(Context c, Intent in) {
            if (VoiceAssistantService.BROADCAST_LEVEL.equals(in.getAction())) {
              float lvl = in.getFloatExtra(VoiceAssistantService.EXTRA_AUDIO_LEVEL, 0.12f);
              if (desktopGlowView != null) desktopGlowView.setAudioLevel(lvl);
              if (desktopWaveView != null) desktopWaveView.setAudioLevel(lvl);
              return;
            }
            if (desktopVoiceCard == null) return;
            boolean show =
                in.getBooleanExtra(VoiceAssistantService.EXTRA_VISIBLE, false)
                    && (!VoiceOverlayPanel.canDrawOverlays(MainActivity.this)
                        || !VoiceAssistantConfig.isOverlayEnabled(p));
            if (!show) {
              if (desktopGlowView != null) {
                desktopGlowView.stopAnim();
                desktopGlowView.setVisibility(View.GONE);
              }
              if (desktopWaveView != null) desktopWaveView.stopAnim();
              desktopVoiceCard.setVisibility(View.GONE);
              return;
            }
            if (desktopGlowView != null) {
              desktopGlowView.setVisibility(View.VISIBLE);
              desktopGlowView.startAnim();
            }
            if (desktopWaveView != null) desktopWaveView.startAnim();
            desktopVoiceCard.setVisibility(View.VISIBLE);
            String st = in.getStringExtra(VoiceAssistantService.EXTRA_STATUS);
            String usr = in.getStringExtra(VoiceAssistantService.EXTRA_USER_TEXT);
            String tool = in.getStringExtra(VoiceAssistantService.EXTRA_TOOL_TEXT);
            String rep = in.getStringExtra(VoiceAssistantService.EXTRA_REPLY_TEXT);
            desktopVoiceStatus.setText(st == null ? "" : st);
            StringBuilder sb = new StringBuilder();
            if (usr != null && !usr.isEmpty()) sb.append("你：").append(usr);
            if (tool != null && !tool.isEmpty()) {
              if (sb.length() > 0) sb.append('\n');
              sb.append("工具：").append(tool);
            }
            if (rep != null && !rep.isEmpty()) {
              if (sb.length() > 0) sb.append('\n');
              sb.append(rep);
            }
            desktopVoiceBody.setText(sb.toString());
          }
        };
    IntentFilter filter = new IntentFilter(VoiceAssistantService.BROADCAST_STATE);
    filter.addAction(VoiceAssistantService.BROADCAST_LEVEL);
    registerReceiver(voiceStateReceiver, filter);
    voiceReceiverRegistered = true;
  }

  void unregisterVoiceStateReceiver() {
    if (!voiceReceiverRegistered || voiceStateReceiver == null) return;
    try {
      unregisterReceiver(voiceStateReceiver);
    } catch (Exception ignored) {
    }
    voiceReceiverRegistered = false;
  }
}
