#!/system/bin/sh
while [ "$(getprop sys.boot_completed)" != "1" ]; do sleep 5; done
sleep 8
PKG=com.benbenyu.btquicklaunch
SERVICE=$PKG/com.benbenyu.btquicklaunch.ButtonService
DEVICE_ID="${TELEMETRY_DEVICE_ID:-oneplus-7t-core}"
TELEMETRY_ROOT=/data/adb/telemetry
WATCHDOG_DIR="$TELEMETRY_ROOT/watchdog"
SYNC_STATE_DIR="$TELEMETRY_ROOT/.sync_state"
APP_TELEMETRY_DIR="/data/data/$PKG/files/telemetry"

mkdir -p "$WATCHDOG_DIR" "$SYNC_STATE_DIR" 2>/dev/null || true

write_schema_manifest() {
 mkdir -p "$TELEMETRY_ROOT/watchdog" "$TELEMETRY_ROOT/phone-sensors" "$TELEMETRY_ROOT/btquicklaunch" 2>/dev/null || true

 # 1. Root manifest: global envelope & directory contract ONLY (shared by all apps)
 cat > "$TELEMETRY_ROOT/_schema.json" <<'EOF'
{
  "schema": 1,
  "title": "Unified Android Device Telemetry — Global Envelope (Schema v1)",
  "updated_at": "2026-12-22",
  "background": {
    "device_id": "oneplus-7t-core",
    "device_model": "OnePlus 7T (HD1900), Android 11, Magisk Root",
    "role": "Always-on dedicated Android terminal running multiple custom apps.",
    "transport": "Pull-only over Tailscale SSH by an external collector. Do not open public ports on the phone."
  },
  "layout": {
    "root": "/data/adb/telemetry",
    "data_pattern": "/data/adb/telemetry/<stream>/yyyy-MM-dd.jsonl",
    "stream_schema_pattern": "/data/adb/telemetry/<stream>/_schema.json",
    "rule": "Each stream/app owns and maintains ONLY its own <stream>/_schema.json and <stream>/*.jsonl so apps never overwrite each other.",
    "format": "UTF-8 JSONL (one complete JSON object per line, terminated by \\n)",
    "rotation": "When a file exceeds 2 MB, it is truncated to keep the trailing ~1 MB aligned to a newline boundary.",
    "retention_days": 7
  },
  "reader_contract": {
    "incremental": "Track per-file byte offset and a hash of the first 256 bytes (or file size) to detect rotation/truncation.",
    "safety": "Only parse lines ending with \\n so partial writes are deferred to the next pull.",
    "deduplication": "Use event_id as PRIMARY KEY (idempotent INSERT OR IGNORE).",
    "privacy": "Streams must never contain secrets, tokens, SMS bodies, or raw voice transcripts."
  },
  "envelope_fields": {
    "schema": "integer — always 1 for this specification.",
    "event_id": "string — globally unique ID (UUID or <prefix>-<epoch>-<pid>-<rand>) for idempotent deduplication.",
    "ts": "string — ISO-8601 timestamp with timezone offset (e.g. 2026-12-22T15:52:24+08:00).",
    "device_id": "string — stable device identifier (default: oneplus-7t-core).",
    "app": "string — lowercase producer/app name.",
    "app_ver": "string — producer version string.",
    "pid": "integer — producer process ID.",
    "level": "string — DEBUG | INFO | WARN | ERROR | FATAL.",
    "type": "string — lifecycle | keepalive | metric | action | error.",
    "event": "string — dotted lowercase event name (<module>.<action>).",
    "duration_ms": "integer|null — optional operation duration in milliseconds.",
    "status": "string|null — optional outcome (ok, repaired, reported, error).",
    "trace_id": "string|null — optional correlation ID across steps.",
    "data": "object — event-specific payload defined in <stream>/_schema.json."
  }
}
EOF

 # 2. watchdog stream schema
 cat > "$TELEMETRY_ROOT/watchdog/_schema.json" <<'EOF'
{
  "schema": 1,
  "stream": "watchdog",
  "owner": "Ronnie2026/Android-BT-QuickLaunch",
  "producer": "phone-config/92_btquicklaunch_accessibility_watchdog.sh (root)",
  "description": "Magisk boot initialization and 30s accessibility service keepalive loop.",
  "events": {
    "watchdog.boot_init": "Initial boot setup done (Magisk policy, default home, battery whitelist, permissions, Bluetooth, accessibility). data={pkg, uid}.",
    "watchdog.accessibility_restored": "ButtonService was missing from secure enabled_accessibility_services and re-added. data={service, reason}.",
    "watchdog.accessibility_rebind": "ButtonService ServiceRecord was absent from dumpsys activity services; toggled setting to force rebind. data={service, reason}.",
    "watchdog.heartbeat": "Alive heartbeat emitted every 10 loops (~5 min). data={loop}."
  }
}
EOF

 # 3. phone-sensors stream schema
 cat > "$TELEMETRY_ROOT/phone-sensors/_schema.json" <<'EOF'
{
  "schema": 1,
  "stream": "phone-sensors",
  "owner": "Ronnie2026/Android-BT-QuickLaunch",
  "producer": "PhoneTelemetryCollector.java (inside btquicklaunch)",
  "description": "Low-power global machine-level snapshot emitted every 300s (5 minutes).",
  "events": {
    "device.snapshot": {
      "battery": {
        "level_pct": "percent (0-100)",
        "charging": "boolean",
        "plug_type": "ac | usb | wireless | none",
        "temp_c": "Celsius",
        "voltage_mv": "millivolts",
        "current_ma": "milliamps (BatteryManager CURRENT_NOW)",
        "power_w": "watts (abs(current_ma/1000 * voltage_mv/1000))",
        "health": "Android BatteryManager health int (2=GOOD, 3=OVERHEAT, 4=DEAD, 5=OVER_VOLTAGE, 7=COLD)"
      },
      "thermal": {
        "cpu_max_c": "max valid thermal zone temperature in Celsius from /sys/class/thermal/thermal_zone*/temp",
        "zone_count": "number of readable thermal zones in 0..130 C"
      },
      "bluetooth": {
        "supported": "boolean",
        "enabled": "boolean",
        "state": "Android BluetoothAdapter state int (10=OFF, 11=TURNING_ON, 12=ON, 13=TURNING_OFF)",
        "bonded_count": "number of paired Bluetooth devices"
      },
      "location": {
        "note": "Uses cached lastKnownLocation only to avoid active GPS battery drain; may be {} when no cached fix exists.",
        "lat": "WGS-84 latitude (degrees)",
        "lon": "WGS-84 longitude (degrees)",
        "acc_m": "estimated horizontal accuracy (meters)",
        "provider": "gps | network | passive",
        "age_sec": "seconds since fix timestamp",
        "speed_mps": "optional speed (m/s)"
      },
      "posture": {
        "note": "One-shot TYPE_ACCELEROMETER reading, unregistered immediately after 1 sample or 1.5s timeout.",
        "ax": "m/s^2",
        "ay": "m/s^2",
        "az": "m/s^2",
        "pitch_deg": "degrees",
        "roll_deg": "degrees",
        "orientation": "flat_up | flat_down | landscape_left | landscape_right | portrait | portrait_inverted"
      }
    }
  }
}
EOF

 # 4. btquicklaunch stream schema
 cat > "$TELEMETRY_ROOT/btquicklaunch/_schema.json" <<'EOF'
{
  "schema": 1,
  "stream": "btquicklaunch",
  "owner": "Ronnie2026/Android-BT-QuickLaunch",
  "producer": "HomeApplication.java + TelemetryLog.java",
  "description": "BT QuickLaunch launcher lifecycle and crash events.",
  "events": {
    "app.start": "Application.onCreate started. data={version}.",
    "app.exit": "Historical process exit from Android 11+ ApplicationExitInfo. data={reason, status, exit_ts_ms}. Common reasons: 1=EXIT_SELF, 2=SIGNALED, 3=LOW_MEMORY, 4=APP_CRASH, 5=APP_CRASH_NATIVE, 6=ANR, 7=INITIALIZATION_FAILURE, 10=USER_REQUESTED (includes adb install -r/force-stop).",
    "app.fatal": "Uncaught exception before process termination. data={thread, error_class, error_msg, stack (truncated to 2000 chars)}."
  }
}
EOF
}

write_schema_manifest

now_iso() {
 offset="$(date +%z 2>/dev/null || echo +0000)"
 offset="${offset%??}:${offset#???}"
 echo "$(date +%Y-%m-%dT%H:%M:%S)${offset}"
}

log_event() {
 level="$1"
 event="$2"
 status="$3"
 data_json="$4"
 day="$(date +%Y-%m-%d)"
 out="$WATCHDOG_DIR/$day.jsonl"
 mkdir -p "$WATCHDOG_DIR" 2>/dev/null || true
 ts="$(now_iso)"
 rand="$(awk 'BEGIN{srand(); print int(rand()*1000000)}' 2>/dev/null || echo 0)"
 eid="wd-$(date +%s)-$$-$rand"
 line="{\"schema\":1,\"event_id\":\"$eid\",\"ts\":\"$ts\",\"device_id\":\"$DEVICE_ID\",\"app\":\"watchdog\",\"app_ver\":\"1.0\",\"pid\":$$,\"level\":\"$level\",\"type\":\"keepalive\",\"event\":\"$event\",\"duration_ms\":null,\"status\":\"$status\",\"trace_id\":null,\"data\":$data_json}"
 printf '%s\n' "$line" >> "$out" 2>/dev/null || true
 size="$(wc -c < "$out" 2>/dev/null || echo 0)"
 if [ "$size" -gt 2097152 ] 2>/dev/null; then
  tmp="$out.tmp"
  tail -c 1048576 "$out" | tail -n +2 > "$tmp" 2>/dev/null && mv -f "$tmp" "$out" 2>/dev/null || rm -f "$tmp" 2>/dev/null
 fi
}

sync_app_telemetry() {
 [ -d "$APP_TELEMETRY_DIR" ] || return 0
 for stream_dir in "$APP_TELEMETRY_DIR"/*; do
  [ -d "$stream_dir" ] || continue
  stream="$(basename "$stream_dir")"
  case "$stream" in ''|'.'*|*'/'*) continue ;; esac
  dest_dir="$TELEMETRY_ROOT/$stream"
  mkdir -p "$dest_dir" 2>/dev/null || true
  if [ -f "$stream_dir/_schema.json" ]; then
   cp -f "$stream_dir/_schema.json" "$dest_dir/_schema.json" 2>/dev/null || true
  fi
  for src in "$stream_dir"/*.jsonl; do
   [ -f "$src" ] || continue
   fname="$(basename "$src")"
   dst="$dest_dir/$fname"
   state_file="$SYNC_STATE_DIR/${stream}_${fname}.offset"
   src_size="$(wc -c < "$src" 2>/dev/null || echo 0)"
   last_off=0
   [ -f "$state_file" ] && last_off="$(cat "$state_file" 2>/dev/null || echo 0)"
   if [ "$src_size" -lt "$last_off" ] 2>/dev/null; then
    last_off=0
   fi
   if [ "$src_size" -gt "$last_off" ] 2>/dev/null; then
    start=$((last_off + 1))
    tail -c +"$start" "$src" >> "$dst" 2>/dev/null && printf '%s' "$src_size" > "$state_file" 2>/dev/null || true
   fi
  done
 done
}

prune_telemetry() {
 find "$TELEMETRY_ROOT" -name '*.jsonl' -mtime +7 -delete 2>/dev/null || true
 find "$SYNC_STATE_DIR" -name '*.offset' -mtime +8 -delete 2>/dev/null || true
}

APP_UID=$(stat -c %u "/data/data/$PKG" 2>/dev/null || dumpsys package "$PKG" | awk -F= '/userId=/{print $2; exit}' | tr -d ' \r')
[ -n "$APP_UID" ] && magisk --sqlite "REPLACE INTO policies (uid,policy,until,logging,notification) VALUES ($APP_UID,2,0,1,0);" 2>/dev/null || true
cmd package set-home-activity $PKG/.MainActivity
dumpsys deviceidle whitelist +$PKG
dumpsys deviceidle whitelist +com.github.metacubex.clash.meta
pm grant $PKG android.permission.RECEIVE_SMS 2>/dev/null || true
pm grant $PKG android.permission.READ_SMS 2>/dev/null || true
pm grant $PKG android.permission.READ_PHONE_STATE 2>/dev/null || true
pm grant $PKG android.permission.RECORD_AUDIO 2>/dev/null || true
pm grant $PKG android.permission.ACCESS_FINE_LOCATION 2>/dev/null || true
cmd appops set $PKG SYSTEM_ALERT_WINDOW allow 2>/dev/null || true
cmd appops set $PKG RUN_IN_BACKGROUND allow 2>/dev/null || true
cmd appops set $PKG RUN_ANY_IN_BACKGROUND allow 2>/dev/null || true
cmd appops set $PKG WAKE_LOCK allow 2>/dev/null || true
svc bluetooth enable
settings --user 0 put secure accessibility_enabled 1
am start --user 0 -a android.intent.action.MAIN -c android.intent.category.HOME -n $PKG/.MainActivity
log_event "INFO" "watchdog.boot_init" "ok" "{\"pkg\":\"$PKG\",\"uid\":\"${APP_UID:-unknown}\"}"
loop_count=0
while true; do
 loop_count=$((loop_count + 1))
 enabled="$(settings --user 0 get secure enabled_accessibility_services)"
 case ":$enabled:" in *":$SERVICE:"*|*":$PKG/.ButtonService:"*) ;; *)
  case "$enabled" in null|'') enabled="$SERVICE" ;; *) enabled="$enabled:$SERVICE" ;; esac
  settings --user 0 put secure enabled_accessibility_services "$enabled"
  log_event "WARN" "watchdog.accessibility_restored" "repaired" "{\"service\":\"ButtonService\",\"reason\":\"missing_from_settings\"}" ;; esac
 if ! dumpsys activity services $PKG | grep -q 'ServiceRecord{.*com.benbenyu.btquicklaunch/.ButtonService'; then
  clean="$(settings --user 0 get secure enabled_accessibility_services | tr ':' '\n' | grep -v "^$PKG/" | paste -sd ':' -)"
  settings --user 0 put secure enabled_accessibility_services "$clean"
  sleep 1
  if [ -n "$clean" ]; then
   settings --user 0 put secure enabled_accessibility_services "$clean:$SERVICE"
  else
   settings --user 0 put secure enabled_accessibility_services "$SERVICE"
  fi
  log_event "WARN" "watchdog.accessibility_rebind" "repaired" "{\"service\":\"ButtonService\",\"reason\":\"service_not_running\"}"
 fi
 sync_app_telemetry
 if [ $((loop_count % 10)) -eq 0 ]; then
  log_event "INFO" "watchdog.heartbeat" "ok" "{\"loop\":$loop_count}"
 fi
 if [ $((loop_count % 120)) -eq 0 ]; then
  prune_telemetry
 fi
 sleep 30
done
