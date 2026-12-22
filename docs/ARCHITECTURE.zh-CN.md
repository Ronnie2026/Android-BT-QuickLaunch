# 架构

[English (default)](ARCHITECTURE.md)

**Tesla MCP**  Android → 统一 MCP → tesla-cn。上游凭据仅保留在 ECS。

**方舟用量**  `voice-latency.ps1` 同时显示 ARK_USAGE。bytes 为实际发送的 UTF-8 JSON 请求体长度（不含 HTTP 头）；toolBytes 和 mcpBytes 为全部工具和远程工具数组分别序列化的长度。prompt、cached 和 output 分别是方舟返回的输入、缓存输入和输出 Token 数，-1 表示未报告。仅 cached 大于零代表命中。affinity=1 只表示请求携带路由提示。正式版不发送计量探针，不记录请求内容。

**语音加速**  火山 ASR 在检测到人声后异步上传 200 ms PCM 分包，静音判断后发送末包。只使用最终结果，异常时回退到完整录音识别。asr_start 至 asr_done 反映录音结束后等待识别的时间。无状态 MCP 成功发现工具后，10 分钟内仅车辆列表可跳过重复握手，不伪造会话头。豆包首轮只调用车辆列表且仅询问单车在线状态时，本地播报在线、离线或休眠（local_status）。多车、分页、未知状态或复合问题仍交给豆包。车辆写操作不走该优化。

**语音耗时**  在应用日志中搜索 `VOICE_LATENCY` 或使用 `adb logcat -s BTVoiceTime:I`。同一进程内按 id 分组，elapsedMs 从最后一个判定为人声的 100 ms 音频块结束时累计，使用单调时钟。相邻时间相减得到各阶段耗时。llm 按轮次、tesla/mcp 按轮次和调用序号区分，重叠时间不可相加。tts_pcm 表示收到音频，playback 表示 AudioTrack 第一帧标记回调，不含扬声器或蓝牙实际出声延迟。media_start、system_start 仅表示备用播放器启动。

源码位于 `launcher-app/src/com/benbenyu/btquicklaunch`。

| 类 | 职责 |
|---|---|
| `MainActivity` | 横竖屏自适应桌面（含 `AdaptiveStatusBar` 单行自适应缩放状态栏）、四个应用位、排序、壁纸、主题、亮度和设置 |
| `ButtonService` | 指定键盘的无障碍按键过滤、双击、三键组合及语音按钮检测 |
| `SmsBarkForwarder`／`SmsForwardReceiver` | Bark 与 Webhook 双通道短信自动转发，含长短信拼接、`_id` 游标去重、本地持久化重试队列与网络恢复补发 |
| `ProxyGuard` | 本地网络、VPN 接口、Clash Meta 应用或原生 mihomo/clash 内核（软路由透明代理）进程／端口检查，以及可选经本地代理端口的出口国家探测 |
| `HidConnectionManager` | 处理 HID／ACL 广播和提醒音，每秒轮询状态，独立执行器回连 |
| `RootHidProvider`／`RootHidConnect` | 受限 Root HID 连接桥接；Provider 不导出，并检查调用 UID |
| `IdlePower` | 桌面空闲两分钟后调暗，触摸、HID 和媒体播放可重置 |
| `WifiBeaconGuard` | 桌面每 60 秒扫描目标 Wi-Fi SSID 信标；连续超时未检测到时弹出 5 秒倒计时并调用 Root 熄屏休眠 |
| `ImeGuard` | 禁用或恢复系统软键盘输入法，防止弹出键盘遮挡语音按钮 |
| `IosUi` | 设置页 iOS 风格分组卡片、开关、跳转行、分割线与页脚说明 |
| `CircularIconView` | 桌面与设置页应用图标的统一圆形遮罩视图 |
| `MemoryIndicator` | 右上角整机内存芯片图标与占用比例显示 |
| `PowerIndicator` | 右上角实时功耗（W）、电流（mA）与电压（V）显示，仅桌面可见时每 2 秒采样 |
| `NightWallpaper` | 内置静态 XML 暗色与电子书壁纸 |
| `NetIndicators`／`StatusGlyph` | Wi-Fi、移动网络、电量和蓝牙图标 |
| `ReminderEvent`／`ReminderAudio` | 按事件定义的提醒规则、语音／提示音路由与摘要格式化 |
| `SystemTonePlayer` | 内置 AOSP OGG 提示音播放及设置页草稿试听 |
| `ConfigBackup` | ZIP 配置导出／导入，提供类型校验和大小限制 |
| `AppLog`／`HomeApplication` | 每日日志、14 天清理、崩溃与上次退出原因 |
| `OfflineVoiceAlerts` | 有上限的离线音频队列、连接事件优先、播放超时和生命周期清理 |
| `AppUpdater`／`UpdateApkProvider` | 应用内 GitHub Releases 检查更新、APK 校验下载与受限 `content://` 安装桥接 |
| `VoiceAssistantService`／`CloudSpeechClient` | Kotlin 编写的 Android 11 按需麦克风前台服务（蓝牙 1/2/3 任意键或桌面底部麦克风条触发），接入火山引擎 Seed-ASR 2.0 流式识别与 Seed-TTS 2.0 流式 PCM（`AudioTrack`）边下边播（兼容 OpenAI 语音接口与系统 TTS 兜底） |
| `DirectNet` | 将语音助手 HTTP/WebSocket 请求直接绑定至非 VPN 物理网络（`Proxy.NO_PROXY`，Wi-Fi 优先于蜂窝） |
| `ArkAgentClient`／`McpClient`／`LocalAgentTools` | 火山方舟豆包推理 Agent 循环（多工具并发执行、工具预热）、Streamable HTTP（`Mcp-Session-Id` 会话复用）与 HTTP+SSE MCP 客户端，以及本机快捷控制与实时 GPS 工具 |
| `VoiceAssistantConfig`／`VoiceOverlayPanel`／`VoiceAssistantSettingsUi`／`SiriTonePlayer` | 语音助手与 MCP 配置模型、Siri 边缘流光跑马灯与状态卡片、iPhone 风格双音提示音及设置管理界面 |
| `LocalMemoryCache` | 云端收藏地点库与记忆的手机端缓存（SharedPreferences + 时间戳 + SHA-256 哈希），每 30 分钟或执行 `save_*`／`delete_*` 工具后通过基于哈希的 `/api/memories/sync` 接口刷新；注入豆包系统提示词，数据变化时同步清空 MCP 工具列表缓存 |
| `mcpserver/` | 云端统一 MCP 服务（Python `mcp` 2.x + `uvicorn` + SQLite）：收藏地点库（GCJ-02 + WGS-84）、记忆、高德工具、Bark 提醒、通过 `tesla-cn-mcp` 查询车辆、单独唤醒及单站/多站 GPS 导航（上游负责坐标转换及自动唤醒）、工具级启停开关、调用日志，以及适配手机的 Web 控制台 |
| `DeviceConfig` | 设备专属常量（键盘 MAC 地址与名称） |

`phone-config/92_btquicklaunch_accessibility_watchdog.sh` 是 Magisk `service.d` 脚本，开机恢复默认桌面、电池白名单和无障碍服务。

`phone-config/grant-home.sh` 按包名 `com.benbenyu.btquicklaunch` 动态解析 UID 并授予 Magisk Root 权限。
