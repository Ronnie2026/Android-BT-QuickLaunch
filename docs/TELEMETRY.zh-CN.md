# 统一遥测日志规范（Schema v1）

[English (default)](TELEMETRY.md)

本文档定义 `oneplus-7t-core`（`100.86.219.49`）上多 App 共用的 JSONL 遥测格式与目录规范，由云端经 Tailscale SSH 定时拉取并入库 SQLite。

## 职责分工与目录结构

`Android-BT-QuickLaunch` 负责全局机器级数据（`phone-sensors`、`watchdog`）及本 App 事件（`btquicklaunch`）；其余 App 只需按相同 Schema v1 规范写入各自目录即可。

```text
/data/adb/telemetry/
  ├─ _schema.json                     # 全局公共信封、目录规范与读取契约（不绑定具体 App）
  ├─ phone-sensors/
  │   ├─ _schema.json                 # phone-sensors 专属字段、单位与枚举
  │   └─ yyyy-MM-dd.jsonl
  ├─ watchdog/
  │   ├─ _schema.json                 # watchdog 专属事件说明
  │   └─ yyyy-MM-dd.jsonl
  ├─ btquicklaunch/
  │   ├─ _schema.json                 # btquicklaunch 专属事件说明
  │   └─ yyyy-MM-dd.jsonl
  └─ <other-app>/
      ├─ _schema.json                 # 其他 App 各自维护自己的 _schema.json，互不覆盖
      └─ yyyy-MM-dd.jsonl
```

根目录 `_schema.json` 只约定公共信封与读取契约；每个数据流目录各自维护 `<stream>/_schema.json`，避免多个 App 互相覆盖字段定义。

### 非 Root 应用落盘方式

普通 Android App UID 无法直接写入 `/data/adb/telemetry/`。本项目中：

- `TelemetryLog` 写入应用私有目录 `/data/data/com.benbenyu.btquicklaunch/files/telemetry/<stream>/yyyy-MM-dd.jsonl`（无 `su` 调用开销）。
- 以 Root 运行的 `phone-config/92_btquicklaunch_accessibility_watchdog.sh` 每 120 秒通过 `/data/adb/telemetry/.sync_state/` 记录字节偏移，将新增内容增量同步到 `/data/adb/telemetry/<stream>/yyyy-MM-dd.jsonl`。
- 单文件超过 `2 MB` 时截断保留最后 `1 MB`（对齐到换行符），本地保留 `7 天`。

## JSONL 统一信封（Schema v1）

每行必须是一条以 `\n` 结尾的完整 UTF-8 JSON 对象：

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

### 字段说明

| 字段 | 类型 | 说明 |
|---|---|---|
| `schema` | integer | 协议版本，固定为 `1`。 |
| `event_id` | string | 全局唯一 ID（UUID 或 `<prefix>-<ts>-<pid>-<rand>`），云端 SQLite 主键幂等去重。 |
| `ts` | string | 带时区偏移的 ISO-8601 时间戳（如 `2026-12-22T15:45:06.123+08:00`）。 |
| `device_id` | string | 设备标识，默认 `oneplus-7t-core`。 |
| `app` | string | 小写应用/流名称（如 `btquicklaunch`、`watchdog`、`<other-app>`）。 |
| `app_ver` | string | 应用版本号。 |
| `pid` | integer | 进程 ID。 |
| `level` | string | `DEBUG` / `INFO` / `WARN` / `ERROR` / `FATAL`。 |
| `type` | string | 分类：`lifecycle` / `keepalive` / `metric` / `action` / `error`。 |
| `event` | string | 小写点分隔稳定事件名：`<模块>.<动作>`（如 `watchdog.rebind`、`device.snapshot`、`app.exit`）。 |
| `duration_ms` | integer \| null | 可选耗时（毫秒）。 |
| `status` | string \| null | 可选结果状态（`ok`、`repaired`、`reported`、`error`）。 |
| `trace_id` | string \| null | 可选链路追踪 ID。 |
| `data` | object | 事件专属明细。**严禁写入密钥、Token、短信全文或语音对话原文。** |

## 本仓库已接入的数据流

### 1. `watchdog`（`phone-config/92_btquicklaunch_accessibility_watchdog.sh`）

- `watchdog.boot_init`：开机初始化完成（Magisk 授权、默认桌面、白名单、权限、蓝牙、无障碍）。
- `watchdog.accessibility_restored`：无障碍服务从 `enabled_accessibility_services` 中丢失并被补回。
- `watchdog.accessibility_rebind`：`dumpsys activity services` 未检测到 `ServiceRecord` 时执行重绑。
- `watchdog.heartbeat`：每 5 个循环（约 10 分钟）写一次存活心跳。

### 2. `phone-sensors`（`PhoneTelemetryCollector.java`）

默认每 **5 分钟** 采集一次 `type="metric"`、`event="device.snapshot"`（低功耗，不持续唤醒传感器或 GPS）：

- `battery`：`level_pct`、`charging`、`plug_type`、`temp_c`、`voltage_mv`、`current_ma`、`power_w`、`health`
- `thermal`：`cpu_max_c`、`zone_count`（读取 `/sys/class/thermal/thermal_zone*/temp`）
- `bluetooth`：`supported`、`enabled`、`state`、`bonded_count`
- `location`：最后已知定位（`lat`、`lon`、`acc_m`、`provider`、`age_sec`、可选 `speed_mps`，不主动开 GPS 搜星）
- `posture`：单次加速度计采样（`ax`、`ay`、`az`、`pitch_deg`、`roll_deg`、`orientation`），读到一帧或超时 1.5 秒立即注销监听

### 3. `btquicklaunch`（`HomeApplication.java` + `TelemetryLog.java`）

- `app.start`（`lifecycle` / `INFO`）
- `app.exit`（`lifecycle` / `WARN`，Android 11+ `ApplicationExitInfo`）
- `app.fatal`（`lifecycle` / `FATAL`，堆栈截断至 2000 字符）

## 维护要求

任何遥测日志格式、事件名、载荷字段、单位、枚举值、轮转/保留策略或数据流发生变动时，必须在**同一提交**中同步更新 `phone-config/92_btquicklaunch_accessibility_watchdog.sh` 里对应的 `<stream>/_schema.json`（公共信封变动则更新根目录 `/data/adb/telemetry/_schema.json`），以及 `docs/TELEMETRY.md` 与 `docs/TELEMETRY.zh-CN.md`。

## 外部读取对接说明

本仓库只负责按规范写入 `/data/adb/telemetry/*/*.jsonl`，读取与入库由外部程序负责。外部拉取器可按文件字节偏移增量读取（建议同时校验文件前 256 字节或大小变化以识别轮转/截断），仅解析以 `\n` 结尾的完整行，并以 `event_id` 作为主键幂等去重。

## 其他 App 接入方式

将 `launcher-app/src/com/benbenyu/btquicklaunch/TelemetryLog.java` 复制到目标 App，初始化时传入各自的 `app` 名称（`TelemetryLog.init(new File(getFilesDir(), "telemetry"), "oneplus-7t-core", "<other-app>", version)`），并统一输出到 `/data/adb/telemetry/<other-app>/`（非 Root App 由统一同步脚本镜像）。
