# Android-BT-QuickLaunch

[中文说明](README.zh-CN.md)

A minimal Android home screen (launcher) that turns a **Bluetooth keyboard / keypad** into a hardware shortcut panel for launching the apps you choose.

Reuse a **second-hand Android phone or spare smartphone** as an **in-car AI voice terminal**: Bluetooth keyboard shortcuts provide one-button app launch and automatic voice entry for ChatGPT, Gemini and Doubao. The phone acts as a client for AI assistants and Agent workflows; this launcher does not itself run an autonomous Agent.

中文场景关键词：二手手机、旧手机再利用、蓝牙键盘、小键盘、一键启动、车载桌面、语音助手、AI Agent 终端。

## Background

Old Android phones are cheap, capable and usually sit in a drawer. This project turns one into a **smart in-car terminal** for voice chat and AI-agent use: a dedicated device ("an agent's agent client") that you control with a few physical buttons instead of a touchscreen while driving.

The phone runs this launcher as its default home screen. A paired Bluetooth keypad then opens the right app with one press: an AI voice assistant, a navigation app, a music app and so on, with no menus in between.

## Screenshots

| Home Launcher | App Slots Settings | General Settings |
| :---: | :---: | :---: |
| ![Home Launcher](docs/images/home.png) | ![App Slots Settings](docs/images/settings-apps.png) | ![General Settings](docs/images/settings-general.png) |

## Features

- Adaptive landscape and portrait home screen with four configurable app slots (4-column row in landscape, 2×2 grid in portrait); long-press to swap slots
- Built-in Kotlin cloud voice assistant (on-demand 16 kHz mic capture with zero idle wakelock; long-press any of keys 1/2/3 for 800 ms or the bottom microphone bar): Volcengine Seed-ASR 2.0 WebSocket & Seed-TTS 2.0 HTTP (with OpenAI-compatible and system TTS fallbacks), instant local device commands, Volcano Engine Ark (Doubao) tool calling, phone-side places/memory cache, and configurable remote MCP servers (Streamable HTTP & HTTP+SSE)
- Dual-channel SMS forwarding (Bark for iOS push + custom Webhook): independent enable/disable/test controls in General Settings, simultaneous delivery, `_id`-based deduplication, and persistent retry queue with wake-lock protection
- Bluetooth keypad shortcuts: double-press key 1/2/3 to open the first three slots; long-press (800 ms) any of keys 1/2/3 to wake the voice assistant when enabled; press all three keys to clear background apps and return home
- ChatGPT / Gemini / Claude proxy guard with local network and VPN/proxy checks: recognizes the Clash Meta app or a native mihomo/clash core (soft-router transparent proxy), starts Clash Meta when needed and re-checks, and optionally verifies the active exit-node region (reading Clash Meta local metadata via `su -M` first, with external trace fallback via the local proxy port)
- Successful background cleanup displays Patrick Star with an `Apps Cleared` caption and an optional system confirmation tone; triggered by holding/double-tapping X or pressing all three keyboard keys.
- Doubao automatically clicks its phone control after launch, using accessibility nodes in its portrait interface. Account quota limits still apply.
- Doubao waits for a stable phone-button location after rotation and confirms the call screen before stopping; up to three attempts alternate node clicks and gestures at the detected button.
- Gemini Live uses the detected button bounds for a gesture click and confirms current Live controls before stopping, with bounded retries; no fixed screen coordinates.
- Background app indicator, battery / Wi-Fi / mobile / Bluetooth status icons (including BLE keyboard battery level when reported via GATT)
- Color and e-paper style themes, custom wallpapers and icons
- Bundled static XML wallpapers default to pure black, require no decoded bitmap or animation, and remain available offline. System image selection is optional.
- Top-right whole-device RAM usage refreshes every 10 seconds while the home screen is visible and the display is on; tap for capacity details. Available RAM includes reclaimable memory.
- E-book themes offer black (monochrome dimmed icons on pure black) and normal eye-comfort (warm paper) modes, plus off. Previous paper-theme settings retain the normal mode. RAM is shown with a chip icon and percentage.
- Reminder settings are organized by event: each event shows its saved voice or tone, with selection and draft preview in one dialog. Cancel keeps the saved setting; legacy shared choices remain defaults until overridden.
- An orange ring around an app icon indicates its background process is running. State follows the package when slots are reordered; cleanup requests an immediate refresh.
- Eight bundled Android AOSP notification sounds support selection and preview for general tone reminders and cleanup success independently; offline app assets only, with no external imports or device media-provider dependency.
- App icons use a uniform circular display mask, including custom icons; original image files stay unchanged.
- Adaptive launcher icon with a car/Bluetooth mark
- Idle dimming after 2 minutes to reduce OLED burn-in
- Fast HID reconnect on disconnect (3 retries, then passive wait during keyboard sleep)
- Keyboard connection/disconnection sounds follow HID/ACL broadcasts, with 1-second polling as fallback; root reconnect runs separately. Sudden power-off detection still depends on the Bluetooth stack timeout.
- Reminder audio requires ring mode; silent/vibrate modes use vibration only. Enable ring mode and check media volume to hear speech.
- Offline reminders for keyboard connected/disconnected, keyboard battery below 30% at connection/disconnection, and phone battery below 30% while not charging. Settings provide a master switch, individual switches and tone/voice selection; enabled with voice by default.
- Config export / import (ZIP), daily log export, crash logging, and one-tap entry to the classic system launcher in Settings
- In-app auto-update in Settings (`GitHub Releases` by default, deferred 6s background check so startup speed is unaffected, APK package verification before install, and one-tap link to Releases on failure)

## Requirements and limitations

> This project is tuned for one device and is **not** a general-purpose launcher yet.

- Developed and tested on a OnePlus 7T (HD1900), Android 11, rooted with Magisk
- Root is required for clearing background apps and for actively reconnecting the HID keyboard (uses a hidden Android 11 Bluetooth HID interface)
- The accessibility service is used to read key events from the keyboard and to find ChatGPT voice buttons, so ChatGPT UI updates may need adaptation
- The keyboard address is set in [`DeviceConfig.java`](launcher-app/src/com/benbenyu/btquicklaunch/DeviceConfig.java); change it to your own keyboard
- Most UI strings are currently Chinese; localization is planned
- **China Broadnet (`46015`) SIM note**: Older Android 11 ROMs (including OnePlus 7T) may omit the built-in China Broadnet APN; if 4G bars show but mobile data stays disconnected, manually add an APN in Android **Settings -> Mobile network -> Access Point Names** (`Name: 中国广电`, `APN: cbnet`, `APN type: default,supl`) and select it

See [docs/STATUS.md](docs/STATUS.md) for what has and has not been verified.

## Build

Requirements: Windows PowerShell (or macOS bash), JDK 17, Kotlin compiler (`build-home.ps1` downloads `kotlinc` automatically if missing; macOS uses `brew install kotlin`), Android SDK platform 30 and build-tools (or the local `.tools` cache).

```powershell
# Windows
.\build-home.ps1
```

```bash
# macOS
./build-mac.sh
```

Output: `dist/BT-QuickLaunch-v<version>.apk`. A local signing key is generated in `.keys/` on first build. Keep it private and reuse it so updates can install over each other.

## Install

```bash
adb install -r dist/BT-QuickLaunch-v1.8.8.apk
adb shell cmd package set-home-activity com.benbenyu.btquicklaunch/.MainActivity
```

Then enable the accessibility service, pair the keyboard, and optionally install `phone-config/92_btquicklaunch_accessibility_watchdog.sh` to `/data/adb/service.d/` (mode 755) for boot-time recovery.

## Repository layout

For project background, actual button-recognition rules, reliability limits and iteration guidance, read [Project context](docs/PROJECT_CONTEXT.md). Current matching uses accessibility resource IDs **and descriptions**, not OCR or fixed-coordinate recognition; visible node text is not currently used by the voice matcher.

Before development, read [AGENTS.md](AGENTS.md) and [CONTRIBUTING.md](CONTRIBUTING.md), then project context, architecture and status. English is the default; each document has a separate Simplified Chinese counterpart and both must be updated in the same commit.

| Documentation | English (default) | 简体中文 |
|---|---|---|
| Project context and iteration | [EN](docs/PROJECT_CONTEXT.md) | [CN](docs/PROJECT_CONTEXT.zh-CN.md) |
| Architecture | [EN](docs/ARCHITECTURE.md) | [CN](docs/ARCHITECTURE.zh-CN.md) |
| Status and validation | [EN](docs/STATUS.md) | [CN](docs/STATUS.zh-CN.md) |
| Offline reminders | [EN](docs/VOICE_ALERTS.md) | [CN](docs/VOICE_ALERTS.zh-CN.md) |

| Path | Content |
|---|---|
| `launcher-app/` | Android app sources (Java + Kotlin), manifest, resources, device checks |
| `mcpserver/` | Companion Python `mcp` 2.x + `uvicorn` cloud MCP server (places, memories, Amap, Bark reminders, Tesla nav bridge, web console) |
| `phone-config/` | Magisk boot script and device QA scripts |
| `build-home.ps1` / `build-mac.sh` | Windows and macOS build & sign scripts |
| `release.ps1` | Automated GitHub Release publisher (with optional `-IncludeGitee`) |
| `docs/` | Architecture, project status, and README screenshots (`docs/images/`) |
| `CONTRIBUTING.md` | Contribution rules (READMEs must stay in sync) |

## License

Source code: [MIT](LICENSE). Third-party assets: [notices and attribution](THIRD_PARTY_NOTICES.md).
