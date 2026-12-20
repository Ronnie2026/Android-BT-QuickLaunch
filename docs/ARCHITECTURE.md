# Architecture

[简体中文](ARCHITECTURE.zh-CN.md)

All code lives in `launcher-app/src/com/benbenyu/btquicklaunch`.

| Class | Role |
|---|---|
| `MainActivity` | Adaptive landscape/portrait home screen (with `AdaptiveStatusBar` single-row scaling), four app slots, ordering, wallpaper, themes, brightness, settings |
| `ButtonService` | Accessibility key filter for the configured keyboard; double-press, three-key chord, voice button detection |
| `SmsBarkForwarder` / `SmsForwardReceiver` | Dual-channel SMS forwarding (Bark + Webhook) with multipart PDU assembly, `_id` cursor dedup, persistent retry queue, and network-restore flush |
| `ProxyGuard` | Local network, VPN interface, Clash Meta app or native mihomo/clash core (soft-router transparent proxy) process/port checks, plus optional exit-country probe via the local proxy port |
| `HidConnectionManager` | Handles HID/ACL broadcasts and notification sounds, polls state every second, and reconnects on a separate executor |
| `RootHidProvider` / `RootHidConnect` | Restricted root bridge that performs the HID connect; provider is not exported and checks caller UID |
| `IdlePower` | Dims the home window after 2 minutes idle; resets on touch, HID, media playback |
| `WifiBeaconGuard` | Foreground 60 s Wi-Fi SSID beacon watcher; shows a 5-second countdown and sleeps via Root when absent past timeout |
| `ImeGuard` | Disables/restores system soft keyboards so IME popups do not block voice controls |
| `IosUi` | iOS-style grouped cards, switches, disclosure rows, dividers, and footers for Settings |
| `CircularIconView` | Uniform circular display mask for home and settings app icons |
| `MemoryIndicator` | Top-right whole-device RAM usage chip icon and percentage indicator |
| `PowerIndicator` | Top-right battery wattage, current (mA), and voltage (V) indicator sampled every 2 seconds while foregrounded |
| `NightWallpaper` | Bundled static XML dark and e-book wallpapers |
| `NetIndicators` / `StatusGlyph` | Wi-Fi / mobile / battery / Bluetooth status icons |
| `ReminderEvent` / `ReminderAudio` | Per-event reminder definitions, sound/voice routing, and summary formatting |
| `SystemTonePlayer` | Bundled AOSP OGG playback and draft preview inside Settings |
| `ConfigBackup` | ZIP config export / import with typed validation and limits |
| `AppLog` / `HomeApplication` | Daily logs, 14-day cleanup, crash and previous exit reasons |
| `OfflineVoiceAlerts` | Bounded offline audio queue, connection-event priority, playback timeout and lifecycle cleanup |
| `AppUpdater` / `UpdateApkProvider` | In-app GitHub Releases update check, APK download verification, and scoped `content://` installer bridge |
| `VoiceAssistantService` / `CloudSpeechClient` | Kotlin Android 11 on-demand microphone foreground service (long-press any of keys 1/2/3 or bottom mic bar), Volcengine Seed-ASR 2.0 WebSocket & Seed-TTS 2.0 streaming PCM (`AudioTrack`) playback (with OpenAI-compatible & system TTS fallbacks) |
| `DirectNet` | Binds voice assistant HTTP/WebSocket traffic directly to the non-VPN physical network (`Proxy.NO_PROXY`, Wi-Fi preferred over cellular) |
| `ArkAgentClient` / `McpClient` / `LocalAgentTools` | Volcano Engine Ark (Doubao) Chat Completions agent loop (parallel multi-tool execution, tool warmup), Streamable HTTP (`Mcp-Session-Id` reuse) & HTTP+SSE MCP client, and fast local device/GPS tools |
| `VoiceAssistantConfig` / `VoiceOverlayPanel` / `VoiceAssistantSettingsUi` / `SiriTonePlayer` | Voice assistant & MCP server configuration, floating/desktop status card with Siri edge-glow marquee, iOS-style chimes, and settings UI |
| `LocalMemoryCache` | Phone-side cache of the cloud favorite-places library and memories (SharedPreferences + timestamp + SHA-256 hash), refreshed every 30 min or after `save_*`/`delete_*` tool calls via the hash-based `/api/memories/sync` endpoint; injected into the Ark system prompt and clears the MCP tool-list cache when changed |
| `mcpserver/` | Cloud unified MCP server (Python `mcp` 2.x + `uvicorn` + SQLite) with places library (GCJ-02 + WGS-84), memories, Amap tools, Bark reminders, a `tesla-cn-mcp` bridge for read-only queries, explicit wake and single/multi-stop GPS navigation with upstream coordinate conversion and automatic wake, per-tool enable switches, call logs and a mobile-friendly web console |
| `DeviceConfig` | Device-specific constants (keyboard MAC address and name) |

`phone-config/92-btquicklaunch.sh` is a Magisk `service.d` script that restores the default home, battery whitelist and accessibility service at boot.

`phone-config/grant-home.sh` dynamically resolves the UID for `com.benbenyu.btquicklaunch` and grants Magisk root.
