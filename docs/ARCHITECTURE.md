# Architecture

[简体中文](ARCHITECTURE.zh-CN.md)

All code lives in `launcher-app/src/com/benbenyu/btquicklaunch`.

| Class | Role |
|---|---|
| `MainActivity` | Adaptive landscape/portrait home screen, four app slots, ordering, wallpaper, themes, brightness, settings |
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
| `VoiceAssistantService` / `WakeWordEngine` / `VoiceprintWakeEngine` / `OfflineAsrEngine` / `OfflineTtsEngine` / `BundledVoiceAssets` | Android 11 microphone foreground service, bundled & offline `sherpa-onnx` wake-word spotting, personal Log-Mel DTW wake-word template matching, Paraformer ASR, and VITS TTS playback |
| `ArkAgentClient` / `McpClient` / `LocalAgentTools` | Volcano Engine Ark (Doubao) Chat Completions agent loop, Streamable HTTP & HTTP+SSE MCP client, and fast local app-launch/device tools |
| `VoiceAssistantConfig` / `VoiceOverlayPanel` / `VoiceAssistantSettingsUi` / `SiriTonePlayer` | Voice assistant & MCP server configuration, floating/desktop status card with Siri edge-glow marquee, iOS-style chimes, and settings UI |
| `DeviceConfig` | Device-specific constants (keyboard address) |

`phone-config/92-btquicklaunch.sh` is a Magisk `service.d` script that restores the default home, battery whitelist and accessibility service at boot.

`phone-config/grant-home.sh` is a record of a device-specific Magisk grant (it hardcodes a UID); do not reuse it as is.
