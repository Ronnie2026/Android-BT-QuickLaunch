package com.benbenyu.btquicklaunch;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Location;
import android.location.LocationManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Low-power machine-level telemetry collector owned by BT QuickLaunch.
 *
 * <p>Writes periodic {@code device.snapshot} events to stream {@code phone-sensors}
 * ({@code telemetry/phone-sensors/yyyy-MM-dd.jsonl}) containing:
 *
 * <ul>
 *   <li>location (last known fix; zero active GPS drain)
 *   <li>battery (level, charging, temperature, voltage, current, power)
 *   <li>thermal (max CPU/SoC zone temperature from sysfs)
 *   <li>bluetooth (enabled, state, bonded count)
 *   <li>posture (one-shot accelerometer pitch/roll/orientation)
 * </ul>
 */
final class PhoneTelemetryCollector {
  static final String STREAM = "phone-sensors";
  static final long INITIAL_DELAY_SEC = 15L;
  static final long INTERVAL_SEC = 300L; // 5 minutes

  private static final AtomicBoolean started = new AtomicBoolean(false);
  private static ScheduledExecutorService scheduler;

  private PhoneTelemetryCollector() {}

  static void start(Context appContext) {
    if (!started.compareAndSet(false, true)) return;
    final Context ctx = appContext.getApplicationContext();
    scheduler =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              Thread t = new Thread(r, "PhoneTelemetry");
              t.setDaemon(true);
              return t;
            });
    scheduler.scheduleAtFixedRate(
        () -> {
          try {
            collectAndWrite(ctx);
          } catch (Throwable ignored) {
          }
        },
        INITIAL_DELAY_SEC,
        INTERVAL_SEC,
        TimeUnit.SECONDS);
  }

  static void collectAndWrite(Context ctx) {
    Map<String, Object> data = new LinkedHashMap<String, Object>();
    data.put("battery", readBattery(ctx));
    data.put("thermal", readThermal());
    data.put("bluetooth", readBluetooth());
    data.put("location", readLastLocation(ctx));
    data.put("posture", readPostureOneShot(ctx));
    TelemetryLog.metric(STREAM, "device.snapshot", data);
  }

  private static Map<String, Object> readBattery(Context ctx) {
    Map<String, Object> out = new LinkedHashMap<String, Object>();
    try {
      Intent intent = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
      if (intent != null) {
        int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        if (level >= 0 && scale > 0) {
          out.put("level_pct", round1(level * 100.0 / scale));
        }
        int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        boolean charging =
            status == BatteryManager.BATTERY_STATUS_CHARGING
                || status == BatteryManager.BATTERY_STATUS_FULL;
        out.put("charging", charging);
        int plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        out.put("plug_type", plugName(plugged));
        int tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
        if (tempTenths != Integer.MIN_VALUE) {
          out.put("temp_c", round1(tempTenths / 10.0));
        }
        int voltageMv = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1);
        if (voltageMv > 0) {
          out.put("voltage_mv", voltageMv);
        }
        out.put("health", intent.getIntExtra(BatteryManager.EXTRA_HEALTH, -1));
      }
      BatteryManager bm = (BatteryManager) ctx.getSystemService(Context.BATTERY_SERVICE);
      if (bm != null) {
        int currentUa = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
        if (currentUa != Integer.MIN_VALUE && currentUa != 0) {
          double currentMa = currentUa / 1000.0;
          out.put("current_ma", round1(currentMa));
          Object vObj = out.get("voltage_mv");
          if (vObj instanceof Number) {
            double v = ((Number) vObj).doubleValue() / 1000.0;
            out.put("power_w", round2(Math.abs(currentMa / 1000.0 * v)));
          }
        }
      }
    } catch (Throwable ignored) {
    }
    return out;
  }

  private static Map<String, Object> readThermal() {
    Map<String, Object> out = new LinkedHashMap<String, Object>();
    try {
      File thermalDir = new File("/sys/class/thermal");
      File[] zones = thermalDir.listFiles();
      if (zones == null) return out;
      double maxC = Double.NaN;
      int zoneCount = 0;
      for (File z : zones) {
        if (!z.getName().startsWith("thermal_zone")) continue;
        File tempFile = new File(z, "temp");
        if (!tempFile.canRead()) continue;
        String raw = readFirstLine(tempFile);
        if (raw == null || raw.isEmpty()) continue;
        double val;
        try {
          val = Double.parseDouble(raw.trim());
        } catch (NumberFormatException ignored) {
          continue;
        }
        double c = val > 200.0 ? val / 1000.0 : val;
        if (c > 0.0 && c < 130.0) {
          zoneCount++;
          if (Double.isNaN(maxC) || c > maxC) {
            maxC = c;
          }
        }
      }
      if (!Double.isNaN(maxC)) {
        out.put("cpu_max_c", round1(maxC));
      }
      out.put("zone_count", zoneCount);
    } catch (Throwable ignored) {
    }
    return out;
  }

  private static Map<String, Object> readBluetooth() {
    Map<String, Object> out = new LinkedHashMap<String, Object>();
    try {
      BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
      if (adapter == null) {
        out.put("supported", false);
        return out;
      }
      out.put("supported", true);
      out.put("enabled", adapter.isEnabled());
      out.put("state", adapter.getState());
      Set<BluetoothDevice> bonded = adapter.getBondedDevices();
      out.put("bonded_count", bonded == null ? 0 : bonded.size());
    } catch (Throwable ignored) {
    }
    return out;
  }

  private static Map<String, Object> readLastLocation(Context ctx) {
    Map<String, Object> out = new LinkedHashMap<String, Object>();
    try {
      LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
      if (lm == null) return out;
      String[] providers =
          new String[] {
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER
          };
      Location best = null;
      for (String p : providers) {
        try {
          Location loc = lm.getLastKnownLocation(p);
          if (loc == null) continue;
          if (best == null || loc.getTime() > best.getTime()) {
            best = loc;
          }
        } catch (SecurityException ignored) {
        }
      }
      if (best != null) {
        out.put("lat", round6(best.getLatitude()));
        out.put("lon", round6(best.getLongitude()));
        out.put("acc_m", round1(best.getAccuracy()));
        out.put("provider", best.getProvider());
        long ageSec = Math.max(0L, (System.currentTimeMillis() - best.getTime()) / 1000L);
        out.put("age_sec", ageSec);
        if (best.hasSpeed()) {
          out.put("speed_mps", round2(best.getSpeed()));
        }
      }
    } catch (Throwable ignored) {
    }
    return out;
  }

  private static Map<String, Object> readPostureOneShot(Context ctx) {
    Map<String, Object> out = new LinkedHashMap<String, Object>();
    HandlerThread ht = null;
    SensorManager sm = null;
    SensorEventListener listener = null;
    try {
      sm = (SensorManager) ctx.getSystemService(Context.SENSOR_SERVICE);
      if (sm == null) return out;
      Sensor accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
      if (accel == null) return out;

      final float[] sample = new float[3];
      final AtomicBoolean got = new AtomicBoolean(false);
      final CountDownLatch latch = new CountDownLatch(1);
      final SensorManager smRef = sm;
      listener =
          new SensorEventListener() {
            @Override
            public void onSensorChanged(SensorEvent event) {
              if (got.compareAndSet(false, true)) {
                sample[0] = event.values[0];
                sample[1] = event.values[1];
                sample[2] = event.values[2];
                try {
                  smRef.unregisterListener(this);
                } catch (Throwable ignored) {
                }
                latch.countDown();
              }
            }

            @Override
            public void onAccuracyChanged(Sensor sensor, int accuracy) {}
          };

      ht = new HandlerThread("PostureOnce");
      ht.start();
      Handler handler = new Handler(ht.getLooper());
      boolean ok = sm.registerListener(listener, accel, SensorManager.SENSOR_DELAY_NORMAL, handler);
      if (ok) {
        latch.await(1500L, TimeUnit.MILLISECONDS);
      }
      if (got.get()) {
        double ax = sample[0];
        double ay = sample[1];
        double az = sample[2];
        double norm = Math.sqrt(ax * ax + ay * ay + az * az);
        if (norm > 0.1) {
          double pitch = Math.toDegrees(Math.atan2(-ay, Math.sqrt(ax * ax + az * az)));
          double roll = Math.toDegrees(Math.atan2(ax, az));
          out.put("ax", round2(ax));
          out.put("ay", round2(ay));
          out.put("az", round2(az));
          out.put("pitch_deg", round1(pitch));
          out.put("roll_deg", round1(roll));
          out.put("orientation", classifyPosture(ax, ay, az));
        }
      }
    } catch (Throwable ignored) {
    } finally {
      if (sm != null && listener != null) {
        try {
          sm.unregisterListener(listener);
        } catch (Throwable ignored) {
        }
      }
      if (ht != null) {
        if (Build.VERSION.SDK_INT >= 18) ht.quitSafely();
        else ht.quit();
      }
    }
    return out;
  }

  static String classifyPosture(double ax, double ay, double az) {
    double absX = Math.abs(ax);
    double absY = Math.abs(ay);
    double absZ = Math.abs(az);
    if (absZ >= absX && absZ >= absY) {
      return az >= 0 ? "flat_up" : "flat_down";
    }
    if (absX >= absY) {
      return ax >= 0 ? "landscape_left" : "landscape_right";
    }
    return ay >= 0 ? "portrait" : "portrait_inverted";
  }

  private static String plugName(int plugged) {
    switch (plugged) {
      case BatteryManager.BATTERY_PLUGGED_AC:
        return "ac";
      case BatteryManager.BATTERY_PLUGGED_USB:
        return "usb";
      case BatteryManager.BATTERY_PLUGGED_WIRELESS:
        return "wireless";
      default:
        return "none";
    }
  }

  private static String readFirstLine(File f) {
    try (BufferedReader r = new BufferedReader(new FileReader(f))) {
      return r.readLine();
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static double round1(double v) {
    return Math.round(v * 10.0) / 10.0;
  }

  private static double round2(double v) {
    return Math.round(v * 100.0) / 100.0;
  }

  private static double round6(double v) {
    return Math.round(v * 1_000_000.0) / 1_000_000.0;
  }
}
