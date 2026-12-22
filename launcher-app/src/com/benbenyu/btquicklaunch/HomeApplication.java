package com.benbenyu.btquicklaunch;

public class HomeApplication extends android.app.Application {
  public void onCreate() {
    super.onCreate();
    DirectNet.init(this);
    String appVersion = AppUpdater.currentVersion(this);
    AppLog.init(new java.io.File(getFilesDir(), "logs"), getApplicationInfo().uid);
    TelemetryLog.init(
        new java.io.File(getFilesDir(), "telemetry"),
        "oneplus-7t-core",
        "btquicklaunch",
        appVersion);
    final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
    Thread.setDefaultUncaughtExceptionHandler(
        (thread, error) -> {
          AppLog.write("FATAL thread=" + thread.getName(), error);
          java.util.Map<String, Object> fatalData = new java.util.LinkedHashMap<>();
          fatalData.put("thread", thread.getName());
          TelemetryLog.fatal("app.fatal", error, fatalData);
          if (previous != null) previous.uncaughtException(thread, error);
          else {
            android.os.Process.killProcess(android.os.Process.myPid());
            System.exit(10);
          }
        });
    AppLog.write("APP_START version=" + appVersion, null);
    java.util.Map<String, Object> startData = new java.util.LinkedHashMap<>();
    startData.put("version", appVersion);
    TelemetryLog.info("lifecycle", "app.start", startData);
    PhoneTelemetryCollector.start(this);
    SmsBarkForwarder.ensureWatching(this);
    try {
      getPackageManager().getApplicationInfo("com.larus.nova", 0);
      android.content.SharedPreferences slots = getSharedPreferences("home", 0);
      if (!slots.getBoolean("doubao_voice_v1", false)) {
        android.content.SharedPreferences.Editor migration = slots.edit();
        for (int i = 0; i < 4; i++)
          if ("com.larus.nova".equals(slots.getString(i + "pkg", "")))
            migration.putBoolean(i + "voice", true);
        migration.putBoolean("doubao_voice_v1", true).apply();
      }
    } catch (Exception ignored) {
    }
    if (android.os.Build.VERSION.SDK_INT >= 30)
      try {
        android.app.ActivityManager am =
            (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
        java.util.List<android.app.ApplicationExitInfo> exits =
            am.getHistoricalProcessExitReasons(getPackageName(), 0, 5);
        android.content.SharedPreferences p = getSharedPreferences("diagnostics", 0);
        long last = p.getLong("last_exit", 0), latest = last;
        for (android.app.ApplicationExitInfo e : exits)
          if (e.getTimestamp() > last) {
            AppLog.write(
                "PREVIOUS_EXIT reason="
                    + e.getReason()
                    + " status="
                    + e.getStatus()
                    + " at="
                    + e.getTimestamp(),
                null);
            java.util.Map<String, Object> exitData = new java.util.LinkedHashMap<>();
            exitData.put("reason", e.getReason());
            exitData.put("status", e.getStatus());
            exitData.put("exit_ts_ms", e.getTimestamp());
            TelemetryLog.warn("lifecycle", "app.exit", "reported", exitData);
            latest = Math.max(latest, e.getTimestamp());
            if (e.getReason() == android.app.ApplicationExitInfo.REASON_ANR)
              try (java.io.InputStream in = e.getTraceInputStream()) {
                if (in != null) {
                  byte[] data = new byte[16384];
                  int n = in.read(data);
                  if (n > 0) AppLog.write("ANR_TRACE " + new String(data, 0, n, "UTF-8"), null);
                }
              } catch (Exception ignored) {
              }
          }
        p.edit().putLong("last_exit", latest).apply();
      } catch (Exception ignored) {
      }
  }
}
