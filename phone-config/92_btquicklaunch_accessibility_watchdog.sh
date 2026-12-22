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
