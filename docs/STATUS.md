# Project status

[简体中文](STATUS.zh-CN.md)

[Voice and Tesla handoff](HANDOFF.md)

**Tesla MCP**  ECS verification covered private TLS, authentication, discovery of eight tools and the read-only vehicle list. No live vehicle writes were tested.

**Ark retest**  Same audio, baseline (4 trials), compact tools (4) and compact tools with cache affinity (6) averaged 3910.5, 4044.25 and 3509.5 ms end to end. Hits numbered 3, 0 and 5 respectively. First-turn input fell from 5270 to 4648 tokens. The 21 remote tools accounted for 2595 then 1973 tokens by subtraction against identical messages with only local tools. Results include first requests and network variability. Gains are not guaranteed.

**Voice latency**  On Windows run `./voice-latency.ps1` live or add `-Snapshot` for buffered events. OnePlus 7T trials fed synthesized Mandarin in real-time 100 ms chunks, bypassing the mic. Live ASR, Doubao, vehicle list and streaming TTS produced 6521, 5823 and 6110 ms from the last voice chunk to the playback marker. These measurements are environment-specific and exclude acoustic output delay. After phase one, six runs with the same audio took 3854, 3443, 4999, 3782, 4632 and 3710 ms. Mean latency decreased from 6151 to 4070 ms. All six queried the live vehicle list and formatted the answer locally. This measures single-car connectivity queries only, not navigation.

Version 1.9.1, package `com.benbenyu.btquicklaunch`. Target device: OnePlus 7T (Android 11, Magisk).

## v1.9.1 ChatGPT DOT call adaptation & proxy startup reliability
- **ChatGPT `1.2026.363` DOT call button fix (`ButtonService.java`, `VoiceTargetChecks.java`)**: Newer ChatGPT builds label the top-right DOT call button as `呼叫 <assistant name>` (e.g. `呼叫 若妮`) / `Call <name>` instead of exact `通话` / `Call`. Added `ButtonService.isGptCallDesc()` (still constrained to the top third of the screen and excluding active/ended dialing labels and the chat-tab `开始语音对话` button).
- **Proxy cold-start live probe & network-recovery auto-start (`ProxyGuard.java`, `MainActivity.java`)**: When Clash Meta is cold-started during a guarded launch, `ProxyGuard.checkExitCountry(c, true)` now runs a live external `cdn-cgi/trace` probe (retrying up to 3 times while the tunnel settles) instead of relying solely on local SQLite node metadata. `MainActivity` also monitors non-VPN internet recovery via `ConnectivityManager.NetworkCallback` to auto-start Clash when `proxy_on_boot` is enabled and network comes up after boot.

## v1.9.0 Tesla MCP integration

Android reports command and stop outcomes, isolates vehicle writes and retains pending requests for approval. The bridge selects single or multi-stop GPS tools. Loopback HTTP tests connected Android client code, the HH bridge and the upstream Tesla MCP service. Vehicle APIs, Android preferences and upstream disk storage were simulated. A live three-stop request from the installed APK client reached the bridge. The vehicle remained offline after automatic wake and all stops were skipped. In-car display remains unverified.

## v1.8.9 update
- **Adaptive single-row status bar & desktop UI fixes (`MainActivity`, `MemoryIndicator`, `VoiceOverlayPanel`, `HomeApplication`)**: Replaced the fixed 2-row portrait status bar split with `AdaptiveStatusBar` (measures single-row intrinsic width and scales uniformly around top-right pivot when wider than available space, preserving touch hit-targets across both landscape and portrait); enforced `singleLine` on `MemoryIndicator` and `vpnRegionBadge`; removed redundant "退出关闭" / "继续对话" buttons from `VoiceOverlayPanel` (tapping outside dismisses); removed the legacy unflagged migration loop in `HomeApplication.onCreate()` that overwrote Slot 2 (`com.tencent.qqmusic`) back to Doubao on every cold start.
- **Direct non-VPN voice networking (`DirectNet`, `ArkAgentClient`, `McpClient`, `LocalMemoryCache`, `CloudSpeechClient.kt`, `VoiceAssistantService.kt`)**: Added `DirectNet` to bind voice assistant HTTP/WebSocket traffic directly to the non-VPN physical network (`Proxy.NO_PROXY`, Wi-Fi preferred over cellular), bypassing Clash VPN proxies and removing `ProxyGuard` gates from voice ASR/LLM calls.
- **Streaming Doubao Seed-TTS 2.0 (`CloudSpeechClient.kt`, `VoiceAssistantService.kt`)**: Upgraded Volcengine Seed-TTS 2.0 playback from full-file MP3 download + `MediaPlayer` to streaming 24 kHz 16-bit mono PCM + `AudioTrack` (`MODE_STREAM`, `USAGE_ASSISTANT`, `CONTENT_TYPE_SPEECH`) with mid-stream interruption support, cutting time-to-first-audio from ~1.6 s down to **~570 ms** on device.
- **Full-pipeline voice latency & live GPS accuracy (`VoiceAssistantService.kt`, `LocalAgentTools`, `ArkAgentClient`, `McpClient`, `VoiceAssistantConfig`, `mcpserver/server.py`)**:
  - Added dynamic `noiseFloor` VAD tracking, local silence discard when `!speechStarted`, 0.4 s tail-silence cutoff, 120 ms wake blanking, and leading/trailing PCM silence trimming in `VoiceAssistantService.kt`.
  - Replaced stale `getLastKnownLocation()`-only coordinates in `LocalAgentTools` with a 3-minute freshness check, 3.5 s active GPS/network fix (`requestSingleUpdate`), capture-start background GPS pre-warming (`prewarmLocationAsync`), and explicit `weak_signal=true` reporting instead of guessing stale coordinates; updated `VoiceAssistantConfig` prompt to enforce live GPS checks and pass `location` + `coord_type='wgs84'` for nearby searches.
  - Added 10-minute `Mcp-Session-Id` session reuse in `McpClient` (1 POST per tool call instead of 3 round-trips), 15-minute `warmupToolsAsync()`, `max_tokens=256`, and parallel multi-tool execution (`CountDownLatch`) in `ArkAgentClient`.
  - Optimized `mcpserver/server.py` (deployed on Aliyun ECS) with `amap_weather` adcode + 5-min result caching and concurrent `base`/`all` requests, and upgraded `amap_poi_search` with optional `location`, `radius`, and `coord_type` (`wgs84` → `gcj02`) calling Amap `/v3/place/around` sorted by distance.
- **Kotlin Cloud Voice Assistant & Unified ECS MCP (`VoiceAssistantService.kt`, `CloudSpeechClient.kt`, `VoiceOverlayPanel`, `ArkAgentClient`, `McpClient`, `LocalAgentTools`, `LocalMemoryCache`, `mcpserver/`)**: Removed bundled `sherpa-onnx` offline models (shrinking APK to ~1.7 MB and eliminating 24/7 `AudioIn` wakelock drain); switched to manual wake (bottom **"点击说话"** bar or 800 ms long-press on Bluetooth keys 1/2/3 when enabled), on-demand 16 kHz PCM capture with Siri waveform/breathing-thinking marquee, Volcengine Seed-ASR 2.0 WebSocket & Seed-TTS 2.0 streaming PCM (with OpenAI-compatible and Android `TextToSpeech` fallbacks), deterministic local commands (`adjust_volume`, `lock_screen`, `navigate_amap`, app launch, background clear, home), 3-minute multi-turn context, `LocalMemoryCache` (timestamp + SHA-256), and unified Python `mcp` 2.x + `uvicorn` + SQLite ECS server (18 tools including structured GCJ-02/WGS-84 places library, memories, Bark reminders, Amap tools, Tesla multi-waypoint `tesla_navigate_stops` bridge, and mobile-friendly web console).
- **Hardening & Verification**: Verified on OnePlus 7T (Android 11, Magisk) across landscape/portrait screenshots (adaptive single-row status bar, Slot 2 QQ Music surviving `force-stop` cold start), direct non-VPN voice/MCP routing (`PROXY_NODE_LOCAL` JP intact for guarded apps), fresh GPS (`LOC_OK provider=network ageSec=0 acc=30`), local silence discard (`speech=false`), and streaming TTS (`CLOUD_TTS_FIRST_CHUNK ms=570`, `CLOUD_TTS_STREAM_DONE ms=6552`, clean follow-up listening).

## v1.8.8 update
- Updated ChatGPT automatic voice entry for the redesigned ChatGPT home screen (verified against `com.openai.chatgpt` `1.2026.321` UI hierarchy): removed the legacy `https://chatgpt.com/voice` deep link and `开始语音对话` trigger, and updated `ButtonService` to tap the middle `dot` tab when unselected, wait for the top-right `通话` (`Call`) button bounds to stabilize, tap it, and then enable speakerphone once the call is active (`更改音频输出` / `扬声器` / `免提` inside ChatGPT's DOT call screen, or `免提` in `com.oneplus.dialer` after leaving `正在呼叫…`).
- Updated `ProxyGuard` to read Clash Meta's active node region locally via `su -M` (`service.xml` + `profiles` DB with 3 s in-memory cache), tightened auto-start polling to 600 ms and voice stability retry scheduling, and added `com.github.metacubex.clash.meta` to the battery optimization whitelist (`ProxyGuard.ensureBatteryWhitelist()` + `phone-config/92-btquicklaunch.sh`).
- Built and signed `dist\BT-QuickLaunch-v1.8.8.apk`, installed on the target OnePlus 7T, and verified end-to-end cold/warm launches (`PROXY_CHECK` + `PROXY_NODE_LOCAL` in ~248 ms, `VOICE_REQUEST` -> `VOICE_CLICKED` in ~1.52 s warm / ~4.17 s cold, and `VOICE_SPEAKER_CLICKED` -> `VOICE_SPEAKER_ON`).

## v1.8.7 update
- **Soft-router (native mihomo) compatibility**: The target device now runs a native root-managed mihomo/clash core as a transparent proxy (iptables redirection, no VPN network or tun interface) alongside AdGuard Home; the Clash Meta app is installed but not running. `ProxyGuard` previously required a VPN transport or the app process, so it reported `VPN隧道=否 Clash进程=否`, hid the ready badge, blocked guarded launches, and kept trying to start the Clash Meta app (risking port conflicts with the native listener on 7890/7891). The process check now also accepts a native `mihomo`/`clash` binary, restoring the ready badge and guarded launches.
- `ProxyGuard.start()` no longer launches the Clash Meta app while a native core is alive (`PROXY_SKIP_NATIVE`), avoiding port conflicts on 7890/7891.
- Guard/intercept messages now reference "Clash Meta / mihomo 控制面板" instead of only the app.
- `NetIndicators` now fits the speed slot width to the actual speed text (clamped 20-54dp, quantized to 6dp steps, refreshed every second) instead of a fixed 54dp slot, removing the large trailing gap before the Bluetooth/gear icons in portrait when the speed text is short (e.g. `↑0B/s`).
- Removed the Bluetooth audio (`A2DP`/`SCO`) headphone badge from the status bar and its **显示蓝牙音频连接** toggle in General Settings -> 状态展示 (low informational value); `AudioDeviceCallback` registration and polling were removed with it. `show_bt_audio` stays accepted in `ConfigBackup` so older backup files still import, with the key now inert.
- Verification: passed all on-device `app_process` QA checks (ProxyGuardChecks, SmsBarkChecks, ReminderChecks, VoiceTargetChecks, SystemToneUriChecks, ReminderEventChecks, ProcessStateChecks, WifiBeaconChecks, NetIndicatorsChecks, PowerIndicatorChecks; `HidStateChecks` was killed by the pre-existing low-battery-announce issue, unrelated) and verified on the device (adb): `PROXY_CHECK` under the native core reports 基础网络=是 本地端口=是 Clash进程=是 (隧道=否 is expected for transparent proxy) so `proxyRunning()` is true, the exit probe returns `JP` with a green 日本 badge, and startup no longer tries to start the Clash Meta app. A physical-key guarded launch (injected key events are filtered by ButtonService) was not re-run in automation.

## v1.8.6 update
- **Dual-channel SMS forwarding (Bark + Webhook)**: Added `SmsBarkForwarder` and high-priority `SmsForwardReceiver` (multipart PDU assembly, `ContentObserver`, and 60 s inbox reconciliation) using a strictly monotonic `_id > lastInboxId` cursor and 10-minute deduplication window to prevent duplicate sends. Added a **短信转发** section in General Settings with independent Bark (iOS push) and Webhook configuration, per-channel **开启 / 关闭 / 测试** controls, custom source tag (`来自安卓助理的通知` by default), persistent per-channel retry queue (`sms_bark_queue.json`), `PARTIAL_WAKE_LOCK`, exponential backoff, network-restore flush, and background keep-alive wiring in `HomeApplication`, `ButtonService`, and `phone-config/92-btquicklaunch.sh`.
- **Portrait mode & Settings UI fixes**: Switched `MainActivity` to `fullUser` orientation with `onConfigurationChanged` redraw; added portrait 2×2 desktop grid with a 2-row right-aligned status bar, scrollable portrait app-slot settings, and a 2-column portrait wallpaper grid. Fixed `IosUi.disclosureRow()` portrait layout corruption (e.g., **事件提醒** rows) by constraining the summary label (`14sp`, `maxWidth` at 46% screen width, end ellipsize) and set `configureReminder()` radio options to `14sp`.
- **Backup & logging**: Added `sms_bark_enabled`, `sms_bark_endpoint`, `sms_webhook_enabled`, `sms_webhook_url`, `sms_bark_source`, and `sms_bark_ttl` with URL/range validation to `ConfigBackup`, and updated `HomeApplication` `APP_START` logging to read `AppUpdater.currentVersion(this)` dynamically.
- **Verification**: Passed all 7 local JVM checks (`SmsBarkChecks`, `ProxyGuardChecks`, `PowerIndicatorChecks`, `WifiBeaconChecks`, `NetIndicatorsChecks`, `ProcessStateChecks`, `SystemToneUriChecks`) and verified on OnePlus 7T (Android 11, Magisk): portrait/landscape UI and **事件提醒** layout, live Bark delivery without 3-minute repeats, `ButtonService` accessibility binding, 0 errors in daily log, and `0.19%` frame jank. Device `app_process` checks passed 11/12 (`HidStateChecks` line 47 failed due to pre-existing `HidConnectionManager.keyboardLowAnnounced` behavior across disconnect, unrelated to v1.8.6 changes).

## v1.8.5 update
- Isolated background status-bar region probing (`regionWorker` + `uiHandler` + `AtomicBoolean`) from app-launch `networkWorker` / `cancelLaunch()` so status polling never drops queued launches or permanently wedges `vpnRegionChecking` / `busy`, and protected `AudioDeviceCallback` / `autoCheckIfDue` from launch cancellation.
- Updated `ProxyGuard.checkExitCountry()` to probe through the local Clash HTTP/mixed port (`127.0.0.1:7890/7891`) when open before falling back to the default route, avoiding false `CN`/unreachable blocks under per-app VPN mode.
- Restored prerequisite-app (`before`) and wait-delay (`delay`) handling for VPN-guarded non-GPT slots (`openConfiguredSlot`), and immediately refreshed the status-bar region badge on region-setting changes and desktop redraws.
- Added `keep_screen_on`, `auto_update_check`, `update_source_mode`, and `update_gitee_repo` to `ConfigBackup` with format/range checks (including ISO country-code validation for `proxy_allowed_regions`), managed `proxyInterceptDialog` lifecycle, and shut down `WifiBeaconGuard` / indicators cleanly in `MainActivity.onDestroy()`.
- Added `ProxyGuardChecks` and synced bilingual `ARCHITECTURE` / `PROJECT_CONTEXT` docs to `v1.8.4`.

## v1.8.4 update
- Added live proxy exit-region badge (`日本` / `美国` / `英国` / `新加坡`, etc.) next to the status bar VPN icon whenever VPN is active; highlights in green when within configured Safe Node Regions and red if outside or unreachable, with tap-to-refresh.

## v1.8.3 update
- Added **Exit node region guard & Safe Node Regions** (`proxy_require_jp`, default on; `proxy_allowed_regions`, default `JP`) to `ProxyGuard` and `MainActivity`: before launching protected AI apps, verifies Clash VPN is up, external network is reachable (`chatgpt.com/cdn-cgi/trace` with fallback), and exit country matches the configured safe regions (JP by default, selectable for US/SG/TW/HK/KR/GB/DE); blocks launch with a one-tap **Open Clash** prompt if unreachable or outside allowed regions.

## v1.8.2 update
- Disabled `FLAG_KEEP_SCREEN_ON` by default (replaced with optional **Keep screen on** switch `keep_screen_on`, default off) so Android's system screen-off/lock timeout saves power whenever idle, even when plugged in.

## v1.8.0 release summary
- Improved `NetIndicators` so cellular signal bars (0–4) and network generation (`5G`/`4G`/`3G`/`2G`) stay visible whenever a SIM is ready and airplane mode is off, including alongside Wi-Fi and on data-only registration (PS `IN_SERVICE` even when CS voice is `OUT_OF_SERVICE`).
- Added Android 11 `TelephonyDisplayInfo` (5G NSA/SA) and `ServiceState.getNetworkRegistrationInfoList()` fallbacks, active default-data subscription resolution, an out-of-service `×` indicator, and live uplink/downlink traffic speed (`TrafficStats.getTotalTxBytes()` / `getTotalRxBytes()`, sampled every 1 s while visible).
- Added first-launch `READ_PHONE_STATE` runtime permission request and callback refresh in `MainActivity`.
- Changed the top-right settings gear tap in `MainActivity` to open a 2-option menu with icons (**系统经典桌面** / **应用设置**) for quick access to the classic launcher.
- Added `WifiBeaconGuard` and grouped power-saving strategies under **General Settings -> 省电策略**: (1) 2-minute idle dimming, and (2) Wi-Fi SSID beacon auto-sleep (60 s foreground Wi-Fi scan without connecting; selectable nearby SSID list; 2/3/5-minute timeout; 5-second countdown confirmation dialog before `KEYCODE_SLEEP`; non-intrusive during active media or recent interaction; preferences included in `ConfigBackup`).
- Added `PowerIndicator` next to the battery icon to display live wattage (`W`), current (`mA`), voltage (`V`), and temperature (`°C` with ≥42.0 °C highlight), plus `PowerIndicatorChecks`.
- Added top-right status badges for VPN/Clash readiness, `ButtonService` accessibility binding, and Bluetooth audio (`A2DP`/`SCO`) connection.
- Added a **状态展示** section in General Settings with 11 toggle switches (`show_mobile_signal`, `show_wifi`, `show_net_speed`, `show_vpn_status`, `show_accessibility_status`, `show_bt_audio`, `show_bluetooth`, `show_hid_battery`, `show_power`, `show_temperature`, `show_memory`), stopping hidden indicators' polling and synced in `ConfigBackup`.
- Added `WifiBeaconChecks` and `NetIndicatorsChecks` (passed alongside `ProcessStateChecks`); verified on OnePlus 7T (China Broadnet `46015` 4G, 4/4 bars matching `dumpsys telephony.registry`; after adding `cbnet` APN, `ping` avg 33.0 ms with 0% loss, ~2.78 MB/s HTTP download, and live `↑`/`↓` speed display confirmed via screenshot).

## v1.7.9 update
- Updated cleanup success overlay caption to `Apps Cleared`.

## v1.7.8 update
- Updated cleanup success overlay caption to `后台清理成功`.

## v1.7.7 update
- Shortened Patrick Star cleanup success overlay from 3,000 ms (+200 ms fade) to a quick 700 ms flash (+150 ms fade) alongside the confirmation tone.

## v1.7.6 update
- Removed the hardcoded boot-time auto-launch of ChatGPT (`boot_count` check in `MainActivity.onCreate`) so rebooting stays on the home launcher instead of jumping into ChatGPT without user input; `ensureProxyOnStart()` still runs when enabled.

## v1.7.5 release summary
- Added in-app auto-update (`AppUpdater.java` + `UpdateApkProvider.java`) in **General Settings -> Software Update**, defaulting to **GitHub Releases** (`Ronnie2026/Android-BT-QuickLaunch`) with manual source selection (no automatic fallback on failure).
- Startup auto-check is deferred by 6 seconds on a background thread (at most once every 6 hours) so app launch speed is unaffected.
- Downloaded APKs are verified via `PackageManager.getPackageArchiveInfo` before launching the system package installer, and failures guide the user to the GitHub Releases page with a one-tap link.
- Hardened `HidConnectionManager` low-battery hysteresis and `su` output redirection, added lifecycle guards to `MainActivity` background UI callbacks, and fixed light e-book theme text contrast.

## v1.7.0 validation
- Bundled static XML wallpapers default to black; system image selection remains available. Corrected the gallery tile index that previously opened the picker for Graphite.
- Added black and normal eye-comfort e-book themes, preserving the previous paper-theme preference. Theme selections include backup/restore support.
- Added a chip icon with whole-device RAM usage, refreshed every ten seconds while visible and interactive; polling stops on screen-off and activity pause.
- Doubao and Gemini wait for stable button bounds, attempt at most three clicks, and confirm call controls before stopping. Current Doubao hangup and Gemini Live labels are recognized.
- Device UI tests confirmed both e-book modes, memory display, image-picker opening/cancel, and screen-off recovery.
- Device launch tests confirmed Doubao cold/warm call entry and Gemini landscape Live entry; already-active calls are recognized without repeating the click.
- VoiceTargetChecks, ProcessStateChecks, ReminderEventChecks, SystemToneUriChecks, DeviceChecks, HidStateChecks and ReminderChecks passed against the release classes. Backup checks include the black e-book setting.
- Grok Bot is a separate app and has no automatic voice-entry integration in this release.

## Verified on device
- Build, signing, install over existing version
- Default home survives a full reboot; accessibility service and boot script recover
- Double-press launch and three-key clear (input-level simulation)
- Config export / import round trip, invalid file rejected, size limit
- Crash capture and previous-exit-reason logging
- Root HID bridge connection accepted by the system

## v1.6.0 validation
- Added per-event editors with matching production definitions, saved summaries, draft preview, Save and Cancel.
- Orange active-state rings are attached to app icon views and matched by package, replacing layout-sensitive underlines.
- ReminderEventChecks cover independent event choices, actual asset associations, legacy shared choices and master-switch behavior.
- Backup checks include per-event media and tone fields.
- ProcessStateChecks, ReminderEventChecks, DeviceChecks, ReminderChecks and HidStateChecks passed on device.
- Actual UI draft preview played the chosen tone; Cancel left the existing disconnection setting unchanged.
- Device screenshots confirmed an orange ring on background Doubao and no ring after successful cleanup.

## v1.5.0 validation
- Eight AOSP OGG sounds are bundled in the APK; runtime playback uses only these assets, with no MediaStore or external file dependency.
- SystemToneUriChecks passed fixed-ID validation and external/path/network rejection; DeviceChecks passed sound-selection backup round-trip and invalid external selection rejection.
- ReminderChecks parsed all eight bundled sound files. SystemToneInstrumentation passed actual selected-sound playback, default fallback and cleanup in the application process.
- The selection dialog was checked on device with preview/save/cancel controls.
- Doubao phone-button automation passed: the observed resource ID is com.larus.nova:id/real_time_call, and the device log confirmed VOICE_CLICKED for com.larus.nova. Account quota exhaustion is an accepted proof of entry; a completed call is not claimed.
- VoiceTargetChecks passed Doubao control matching, package isolation, and existing GPT/Gemini trigger checks.
- Device cleanup returned exit code 0 and displayed the success overlay; physical three-key input also triggered this path.
- The success overlay now shows Patrick Star and the native Chinese caption 搞定了 with an optional system confirmation tone, enabled by default. Failure keeps the existing error message and never shows success.

- Home and settings app icons now use one circular display mask; Amap was visually checked on device.
- Cleanup success tone was observed in device logs; the new sound switch passed the configuration backup round-trip.
- VoiceTargetChecks, DeviceChecks, HidStateChecks and ReminderChecks passed with the final build.

## v1.3.0 validation
- APK build and v2/v3 signature verification passed; update installed on the target device.
- Device-side HidStateChecks cover initial attachment, intermediate states, HID/ACL broadcasts, exhausted retry budgets, low-battery boundaries and shutdown cleanup.
- An ACL disconnect was processed in approximately 1 ms while the reconnect executor was blocked; this measures software event handling, not keyboard power-off detection.
- End-to-end notification within 3–5 seconds of physical keyboard power-off remains unverified and depends on the Bluetooth stack detecting link loss.

- ReminderChecks passed phone threshold/charging rules, deduplication, master and individual switches, audio parsing and queue cleanup.
- VoiceInstrumentation played all four bundled clips to completion inside the target app process.
- Config backup round-trip passed with proxy app lists and all reminder settings; malformed settings remain rejected.
- v1.3.0 adds four bundled offline voice clips, default-on voice reminders with tone selection, individual switches and an adaptive launcher icon.
- Physical keyboard cycling confirmed audible reminders after enabling ring mode; speech uses media audio with an explicit ring-mode gate and vibration fallback.
- Latest device log: controller disconnect reason 8 (connection timeout), ACL broadcast at 23:26:36.101 and speech start at 23:26:36.511 (410 ms application response). Physical power-off to notification still takes about 10 seconds on this keyboard.
- Magisk watchdog now matches a real ServiceRecord rather than stale ConnectionRecord text; test teardown must confirm the accessibility service is bound.
- Long-run playback and battery drain still require manual validation.

## Not yet fully verified
- Multi-hour stability, battery and heat; Bluetooth drop statistics
- Keyboard reconnect after sleep / power-off / out of range
- Idle dim (2 min) and restore by touch / HID / media events
- ChatGPT flow under real network loss, proxy failure, VPN switching
- Reboot and force-stop recovery with the final build
- Wi-Fi / SIM signal states with a real SIM
- Other Android versions and ROMs

## Important note on the package rename
Releases before this repository used package `com.yijia.home`. The renamed app installs as a **new app**: set it as default home, enable its accessibility service and grant Root again.
