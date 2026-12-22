# Unified Telemetry Specification (Schema v1)

[简体中文](TELEMETRY.zh-CN.md)

This document defines the unified JSONL telemetry format and storage layout for `oneplus-7t-core` (`100.86.219.49`), pulled periodically over Tailscale SSH into a cloud SQLite database.

## Ownership & Directory Layout

`Android-BT-QuickLaunch` owns the global device streams and its own app stream. Other Android apps on the device only need to write their own stream following Schema v1.

```text
/data/adb/telemetry/
  ├─ _schema.json                     # Global envelope, directory layout & reader contract (shared)
  ├─ phone-sensors/
  │   ├─ _schema.json                 # phone-sensors field units & enums
  │   └─ yyyy-MM-dd.jsonl
  ├─ watchdog/
  │   ├─ _schema.json                 # watchdog events
  │   └─ yyyy-MM-dd.jsonl
  ├─ btquicklaunch/
  │   ├─ _schema.json                 # btquicklaunch events
  │   └─ yyyy-MM-dd.jsonl
  └─ <other-app>/
      ├─ _schema.json                 # <other-app> maintains its own schema independently
      └─ yyyy-MM-dd.jsonl
```

The root `_schema.json` only describes the shared envelope and reader contract. Each stream directory owns its own `<stream>/_schema.json` so multiple apps never overwrite each other's definitions.

### Non-root App Writes

Regular Android app UIDs cannot write directly to `/data/adb/telemetry/`. In `Android-BT-QuickLaunch`:

- `TelemetryLog` writes UTF-8 JSONL to `/data/data/com.benbenyu.btquicklaunch/files/telemetry/<stream>/yyyy-MM-dd.jsonl`.
- `phone-config/92_btquicklaunch_accessibility_watchdog.sh` (running as root) mirrors new bytes into `/data/adb/telemetry/<stream>/yyyy-MM-dd.jsonl` every 120 seconds using byte-offset state files under `/data/adb/telemetry/.sync_state/`.
- Files rotate at `2 MB` (keeping the last `1 MB` aligned to a newline) and are pruned after `7 days`.

## JSONL Envelope (Schema v1)

Each line must be one complete UTF-8 JSON object ending with `\n`:

```json
{
  "schema": 1,
  "event_id": "0195a3f1-7c2b-7e4a-8c3e-2d1b6f9a0e42",
  "ts": "2026-12-22T15:45:06.123+08:00",
  "device_id": "oneplus-7t-core",
  "app": "btquicklaunch",
  "app_ver": "1.9.0",
  "pid": 12345,
  "level": "INFO",
  "type": "lifecycle",
  "event": "app.start",
  "duration_ms": null,
  "status": "ok",
  "trace_id": null,
  "data": {
    "version": "1.9.0"
  }
}
```

### Required & Standard Fields

| Field | Type | Description |
|---|---|---|
| `schema` | integer | Always `1` for this specification. |
| `event_id` | string | Globally unique ID (UUID or `<prefix>-<ts>-<pid>-<rand>`) used for idempotent SQLite deduplication (`PRIMARY KEY`). |
| `ts` | string | ISO-8601 timestamp with timezone offset (e.g. `2026-12-22T15:45:06.123+08:00`). |
| `device_id` | string | Stable device identifier (default `oneplus-7t-core`). |
| `app` | string | App/stream short name in lowercase (`btquicklaunch`, `watchdog`, or `<other-app>`). |
| `app_ver` | string | App version string. |
| `pid` | integer | Process ID. |
| `level` | string | `DEBUG`, `INFO`, `WARN`, `ERROR`, or `FATAL`. |
| `type` | string | Category: `lifecycle`, `keepalive`, `metric`, `action`, or `error`. |
| `event` | string | Stable dotted lowercase name: `<module>.<action>` (e.g. `watchdog.rebind`, `device.snapshot`, `app.exit`). |
| `duration_ms` | integer \| null | Optional operation duration in milliseconds. |
| `status` | string \| null | Optional outcome (`ok`, `repaired`, `reported`, `error`). |
| `trace_id` | string \| null | Optional correlation ID for multi-step flows. |
| `data` | object | Stream/event-specific payload. Never store secrets, tokens, SMS bodies, or raw voice transcripts. |

## Built-in Streams in This Repository

### 1. `watchdog` (`phone-config/92_btquicklaunch_accessibility_watchdog.sh`)

- `watchdog.boot_init`: Boot-time setup completed (Magisk policy, default home, whitelist, permissions, Bluetooth, accessibility).
- `watchdog.accessibility_restored`: `ButtonService` was missing from `enabled_accessibility_services` and re-added.
- `watchdog.accessibility_rebind`: `ServiceRecord` was missing from `dumpsys activity services` and toggled to rebind.
- `watchdog.heartbeat`: Emitted every 5 loops (~10 minutes).

### 2. `phone-sensors` (`PhoneTelemetryCollector.java`)

Emits `type="metric"`, `event="device.snapshot"` every **5 minutes** with low power impact:

- `battery`: `level_pct`, `charging`, `plug_type`, `temp_c`, `voltage_mv`, `current_ma`, `power_w`, `health`
- `thermal`: `cpu_max_c`, `zone_count` (from `/sys/class/thermal/thermal_zone*/temp`)
- `bluetooth`: `supported`, `enabled`, `state`, `bonded_count`
- `location`: last known fix (`lat`, `lon`, `acc_m`, `provider`, `age_sec`, optional `speed_mps`; no active GPS wake)
- `posture`: one-shot accelerometer sample (`ax`, `ay`, `az`, `pitch_deg`, `roll_deg`, `orientation`), unregistered immediately after one reading or 1.5s timeout

### 3. `btquicklaunch` (`HomeApplication.java` + `TelemetryLog.java`)

- `app.start` (`lifecycle` / `INFO`)
- `app.exit` (`lifecycle` / `WARN`, from `ApplicationExitInfo` on Android 11+)
- `app.fatal` (`lifecycle` / `FATAL`, stack truncated to 2000 chars)

## Maintenance Rule

Whenever any telemetry log format, event name, payload field, unit, enum value, rotation/retention rule, or stream changes, update the corresponding `<stream>/_schema.json` (or the root `/data/adb/telemetry/_schema.json` for global envelope changes) in `phone-config/92_btquicklaunch_accessibility_watchdog.sh` together with `docs/TELEMETRY.md` and `docs/TELEMETRY.zh-CN.md` in the same commit.

## External Reader Notes

External pullers/ingesters can read `/data/adb/telemetry/*/*.jsonl` incrementally (for example, by tracking per-file byte offset and checking the first 256 bytes for rotation/truncation). Parse only complete newline-terminated lines and deduplicate by `event_id` (`PRIMARY KEY`).

## Integrating Other Apps

Copy `launcher-app/src/com/benbenyu/btquicklaunch/TelemetryLog.java` into the target app, call `TelemetryLog.init(new File(getFilesDir(), "telemetry"), "oneplus-7t-core", "<other-app>", version)`, and emit events using the same envelope. Ensure a root sync step (or the puller) collects that app's JSONL files into `/data/adb/telemetry/<other-app>/`.
