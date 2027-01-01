# 项目状态

[English (default)](STATUS.md)

[语音与 Tesla 交接](HANDOFF.zh-CN.md)

**Tesla MCP**  ECS 已验证内网 TLS、鉴权、8 项工具发现和只读车辆列表。未测试真车写操作。

**方舟复测**  同一固定语音，原版 4 轮、精简工具 4 轮、再加缓存路由提示 6 轮，平均总耗时分别为 3910.5、4044.25、3509.5 ms。缓存命中轮次分别为 3、0、5。首轮输入 5270 → 4648 Token，21 个远程工具占用 2595 → 1973 Token（用相同消息减去仅带本地工具的对照请求）。结果含首轮和网络波动，不保证固定收益。

**语音延迟**  Windows 运行 `./voice-latency.ps1` 实时查看，添加 `-Snapshot` 查看缓冲记录。OnePlus 7T 固定中文合成语音按 100 ms 实时输入，绕过麦克风，实际调用 ASR、豆包、车辆列表及流式 TTS。三轮从最后人声块到播放标记分别为 6521、5823、6110 ms。仅限本次环境，不含声学输出延迟。 第一阶段优化后，同一音频六轮分别为 3854、3443、4999、3782、4632、3710 ms，均值由 6151 降至 4070 ms。六轮均实际调用车辆列表并本地组织回复。仅测试单车在线查询，不代表导航耗时。

版本 1.9.1，包名 `com.benbenyu.btquicklaunch`。目标设备：一加 7T（Android 11、Magisk）。

## v1.9.1 新版 ChatGPT DOT 通话适配与代理自启优化
- **适配 ChatGPT `1.2026.363` DOT 通话按钮（`ButtonService.java`、`VoiceTargetChecks.java`）**：新版 ChatGPT 将 DOT 页面右上角电话按钮的无障碍描述由精确 `通话` / `Call` 改为 `呼叫 <助手名>`（如 `呼叫 若妮`）/ `Call <name>`。新增 `ButtonService.isGptCallDesc()` 匹配规则（仍限定在屏幕上三分之一区域，并排除 `正在呼叫…`、`Call ended` 与聊天页 `开始语音对话`）。
- **代理冷启动真实探活与网络恢复自启（`ProxyGuard.java`、`MainActivity.java`）**：当受保护应用在本次启动中刚冷拉起 Clash Meta 时，改为经本地代理端口执行 `cdn-cgi/trace` 真实外网连通探测（建链期间最多自动重试 3 次），避免应用抢跑；同时通过 `ConnectivityManager.NetworkCallback` 监听非 VPN 基础网络恢复，开机未联网时联网后在桌面可见（或下次 `onResume`）时自动后台拉起 Clash。

## v1.9.0 Tesla MCP 对接

Android 按命令状态和逐站结果播报，单独执行车辆指令，等待核准时保留原请求。桥接服务负责单站和多站分流。已通过本机 HTTP 验证 Android 客户端代码、HH 桥接和上游 Tesla MCP 服务的通信。车辆接口、Android 偏好存储和上游磁盘存储使用模拟实现，实车验证通过手机上的 APK 客户端发出一次三站请求，自动唤醒后车辆仍离线，三站均未发送。尚未验证车机显示。

## v1.8.9 更新说明
- **顶部状态栏自适应单行与桌面 UI 修复（`MainActivity`、`MemoryIndicator`、`VoiceOverlayPanel`、`HomeApplication`）**：移除竖屏固定两行拆分，新增 `AdaptiveStatusBar`（以单行自然宽度测量，超出可用宽度时以右上角为锚点等比缩放并同步保持点击热区，横竖屏均单行不换行）；为 `MemoryIndicator` 与 `vpnRegionBadge` 强制 `singleLine`；移除 `VoiceOverlayPanel` 中冗余的「退出关闭」与「继续对话」按钮（点击空白处即退出）；移除 `HomeApplication.onCreate()` 中遗留的无标记迁移循环，修复 2 号位（`com.tencent.qqmusic`）冷启动被覆盖回豆包的问题。
- **语音助手直连免代理网络（`DirectNet`、`ArkAgentClient`、`McpClient`、`LocalMemoryCache`、`CloudSpeechClient.kt`、`VoiceAssistantService.kt`）**：新增 `DirectNet`，将语音助手全部 HTTP/WebSocket 请求显式绑定至非 VPN 物理网络（`Proxy.NO_PROXY`，Wi-Fi 优先于蜂窝），绕开 Clash 代理并移除语音 ASR/LLM 前置 `ProxyGuard` 门控。
- **豆包 Seed-TTS 2.0 流式边下边播（`CloudSpeechClient.kt`、`VoiceAssistantService.kt`）**：将火山引擎 Seed-TTS 2.0 从整段 MP3 下载后 `MediaPlayer` 播放升级为 24 kHz 16-bit 单声道 PCM 流式边下边播（`AudioTrack` `MODE_STREAM`、`USAGE_ASSISTANT` + `CONTENT_TYPE_SPEECH`），支持播放中途打断取消，真机首音延迟由 ~1.6 秒降至 **~570 ms**。
- **语音全链路延迟优化与实时 GPS 精准定位（`VoiceAssistantService.kt`、`LocalAgentTools`、`ArkAgentClient`、`McpClient`、`VoiceAssistantConfig`、`mcpserver/server.py`）**：
  - `VoiceAssistantService.kt` 新增动态 `noiseFloor` 噪声底跟踪、未开口本地静默丢弃（`!speechStarted` 不发云端 ASR）、0.4 s 尾静音截断、120 ms 唤醒消音与首尾静音裁剪。
  - `LocalAgentTools` 废除仅读陈旧 `getLastKnownLocation()` 的做法，改为 3 分钟新鲜度校验 + 3.5 秒主动 GPS/网络单次定位（`requestSingleUpdate`）+ 采音开始即后台预热定位（`prewarmLocationAsync`）；无法获取实时定位时返回 `weak_signal=true` 提示信号弱，绝不使用过期坐标。同步更新 `VoiceAssistantConfig` 提示词强制查实时定位并在搜附近时携带 `location` 与 `coord_type='wgs84'`。
  - `McpClient` 新增 10 分钟 `Mcp-Session-Id` 会话复用（单次工具调用由 3 次往返降至 1 次 POST）；`ArkAgentClient` 新增 15 分钟工具列表后台预热（`warmupToolsAsync()`）、`max_tokens=256` 及多工具并发执行（`CountDownLatch`）。
  - 优化并部署阿里云 ECS `mcpserver/server.py`：`amap_weather` 增加 adcode 与 5 分钟天气缓存并并发拉取 `base`/`all`；`amap_poi_search` 支持可选 `location`、`radius` 与 `coord_type`（`wgs84` 自动转 `gcj02`），调用高德 `/v3/place/around` 按距离排序返回。
- **Kotlin 云端语音助手与统一 ECS MCP 服务端（`VoiceAssistantService.kt`、`CloudSpeechClient.kt`、`VoiceOverlayPanel`、`ArkAgentClient`、`McpClient`、`LocalAgentTools`、`LocalMemoryCache`、`mcpserver/`）**：移除内置 `sherpa-onnx` 离线模型（APK 瘦身至 ~1.7 MB，消除 24 小时 `AudioIn` 唤醒锁耗电）；支持桌面底部「点击说话」按钮与蓝牙 1/2/3 键长按 800 ms 唤醒、16 kHz 按需采音与 Siri 波形/跑马灯、火山 Seed-ASR 2.0 WebSocket 与 Seed-TTS 2.0 流式播报（兼容 OpenAI 与系统 TTS 兜底）、本地直达指令（音量、锁屏、高德导航、打开应用、清后台、回桌面）、3 分钟短期上下文、`LocalMemoryCache`（时间戳 + SHA-256），以及基于官方 Python `mcp` 2.x + `uvicorn` + SQLite 的 18 工具云端 MCP 服务（含结构化 GCJ-02/WGS-84 收藏地点库、记忆、Bark 定时提醒、高德工具、特斯拉多途径点 `tesla_navigate_stops` 桥接与手机端 Web 控制台）。
- **真机验证**：一加 7T（Android 11、Magisk）实机回归通过：横竖屏截图确认顶部状态栏单行自适应不换行、2 号位 QQ 音乐冷启动持久保留；语音与 MCP 直连不走代理（受保护海外应用 `PROXY_NODE_LOCAL` 日本节点校验保持正常）；实时 GPS 获取正常（`LOC_OK provider=network ageSec=0 acc=30`）；未说话本地静默丢弃（`speech=false`）；豆包流式 TTS 实测 `CLOUD_TTS_FIRST_CHUNK ms=570`、`CLOUD_TTS_STREAM_DONE ms=6552`，播完衔接追问监听正常。

## v1.8.8 更新说明
- 适配新版 ChatGPT 首页（基于 `com.openai.chatgpt` `1.2026.321` 实机无障碍树分析）：移除旧版 `https://chatgpt.com/voice` 深层链接与 `开始语音对话` 触发规则；改为启动 ChatGPT 后，在未选中时自动点击底部中间 `dot` 标签，待右上角 `通话`（`Call`）按钮位置稳定 350 ms 后点击进入通话，并在接通后自动开启免提（支持 ChatGPT 应用内 DOT 通话界面的 `更改音频输出` / `扬声器` / `免提`，以及系统通话界面离开 `正在呼叫…` 后的 `免提`）。
- 改进 `ProxyGuard` 节点区域校验：优先通过 `su -M` 直接读取 Clash Meta 本地的 `service.xml` 与 `profiles` 数据库（附 3 秒内存缓存），并将 Clash 拉起复检间隔缩短至 600 ms、优化 `ButtonService` 稳定等待调度；同时在 `ProxyGuard.ensureBatteryWhitelist()` 与 `phone-config/92-btquicklaunch.sh` 中将 `com.github.metacubex.clash.meta` 加入电池优化白名单。
- 已构建并签名 `dist\BT-QuickLaunch-v1.8.8.apk` 安装至一加 7T，实机冷/热启动端到端复测通过（本地代理+节点校验约 248 ms，热启动点击 `通话` 约 1.52 s、冷启动约 4.17 s，接通后 `VOICE_SPEAKER_CLICKED` → `VOICE_SPEAKER_ON`）。

## v1.8.7 更新说明

- **软路由（原生 mihomo）兼容**：目标设备现以原生 mihomo/clash 内核作为透明代理网关运行（iptables 重定向，无 VPN 网络或 tun 接口），并叠加 AdGuard Home；Clash Meta 应用已安装但未运行。此前 `ProxyGuard` 只认 VPN 传输或应用进程，导致 `VPN隧道=否 Clash进程=否`、状态栏就绪徽标消失、受保护应用启动被拦截，并反复尝试拉起 Clash Meta 应用（存在与原生监听 7890/7891 端口冲突的风险）。进程检查现同时接受原生 `mihomo`/`clash` 进程，就绪徽标与受保护应用启动恢复。
- `ProxyGuard.start()` 在原生内核存活时不再拉起 Clash Meta 应用（记录 `PROXY_SKIP_NATIVE`），避免与原生监听端口冲突。
- 守卫／拦截提示文案改为引用“Clash Meta / mihomo 控制面板”，不再只提应用。
- `NetIndicators` 网速槽位宽度改为按实际网速文字自适应（20–54dp，按 6dp 步进量化，每秒刷新），替代固定 54dp 槽位；竖屏下网速较短（如 `↑0B/s`）时不再在蓝牙／设置图标前留出大段空白。
- 移除状态栏蓝牙音频（`A2DP`/`SCO`）耳机图标及 **通用设置 -> 状态展示** 中的 **显示蓝牙音频连接** 开关（信息价值不大），并一并移除 `AudioDeviceCallback` 注册与轮询；`ConfigBackup` 仍接受 `show_bt_audio` 键，旧备份文件可正常导入，该键不再生效。
- 验证：通过真机 `app_process` QA 检查（ProxyGuardChecks、SmsBarkChecks、ReminderChecks、VoiceTargetChecks、SystemToneUriChecks、ReminderEventChecks、ProcessStateChecks、WifiBeaconChecks、NetIndicatorsChecks、PowerIndicatorChecks；`HidStateChecks` 因既有低电量播报问题被杀，与本次无关）；adb 真机验证原生内核下 `PROXY_CHECK` 报告 基础网络=是 本地端口=是 Clash进程=是（隧道=否 为透明代理的预期值），`proxyRunning()` 为真，出口探测返回 `JP` 且徽标绿色“日本”，启动时不再尝试拉起 Clash Meta 应用。实体按键的守卫启动（按键注入会被 ButtonService 过滤）未在自动化中重跑。

## v1.8.6 更新说明
- **双通道短信转发（Bark + Webhook）**：新增 `SmsBarkForwarder` 与高优先级 `SmsForwardReceiver`（支持长短信多 PDU 拼接、`ContentObserver` 监听及 60 秒收件箱兜底扫描），采用严格单调递增的数据库主键 `_id > lastInboxId` 游标与 10 分钟去重窗口，彻底避免重复推送。在 **通用设置 -> 短信转发** 中支持独立配置 Bark（iOS 推送）与 Webhook 通道，分别提供 **开启 / 关闭 / 测试** 按钮及来源标记（默认 `来自安卓助理的通知`），内置通道级持久化重试队列（`sms_bark_queue.json`）、`PARTIAL_WAKE_LOCK`、指数退避与网络恢复自动补发，并在 `HomeApplication`、`ButtonService` 与 `phone-config/92-btquicklaunch.sh` 中补齐短信权限、电池白名单与后台保活。
- **竖屏模式兼容与设置页错乱修复**：`MainActivity` 改为 `fullUser` 自适应方向并处理 `onConfigurationChanged` 重绘；竖屏下自动切换为 2×2 桌面网格与两行右对齐状态栏，启动应用设置改为可滚动列表、壁纸选择改为 2 列网格。修复 `IosUi.disclosureRow()` 在竖屏下右侧长摘要挤压左侧标题导致错乱的问题（为右侧摘要设置 `14sp`、`46%` 屏宽上限 `maxWidth` 及末尾省略），并将事件提醒弹窗单选文字调整为 `14sp`。
- **配置备份与日志改进**：`ConfigBackup` 接入 `sms_bark_enabled`、`sms_bark_endpoint`、`sms_webhook_enabled`、`sms_webhook_url`、`sms_bark_source`、`sms_bark_ttl` 备份及 URL/范围校验；`HomeApplication` 启动日志改用 `AppUpdater.currentVersion(this)` 动态读取版本号。
- **验证结果**：本地 7 项 JVM 检查（`SmsBarkChecks`、`ProxyGuardChecks`、`PowerIndicatorChecks`、`WifiBeaconChecks`、`NetIndicatorsChecks`、`ProcessStateChecks`、`SystemToneUriChecks`）全部通过；一加 7T（Android 11、Magisk）真机验证横竖屏桌面及 **事件提醒** 排版正常、Bark 真实推送正常且无 3 分钟重复发送、无障碍服务绑定正常、当日日志零报错、渲染掉帧率 `0.19%`。真机 `app_process` 回归 11/12 通过（`HidStateChecks` 第 47 行因 `HidConnectionManager.keyboardLowAnnounced` 既有低电量防重复逻辑断言失败，与本次改动无关）。

## v1.8.5 更新说明
- 将状态栏出口区域后台探测拆分至独立 `regionWorker`、`uiHandler` 与 `AtomicBoolean`，与应用启动 `networkWorker` 及 `cancelLaunch()` 隔离，修复并发队列丢弃导致启动无响应、`busy`/`vpnRegionChecking` 永久卡死以及 `cancelLaunch()` 误删蓝牙音频与自动更新回调的问题。
- 改进 `ProxyGuard.checkExitCountry()`：本地 Clash 代理端口（`127.0.0.1:7890/7891`）监听时优先显式经代理端口探测出口国家，回退直连，避免 Clash 分应用 VPN 未勾选桌面时误测为直连（`CN` 或不通）而误拦截。
- 修复启用 VPN 保护的非 GPT 应用位跳过前置应用（`before`）与等待延迟（`delay`）的问题，并在修改安全节点范围或重绘桌面时即时同步状态栏区域徽标。
- 在 `ConfigBackup` 中补齐 `keep_screen_on`、`auto_update_check`、`update_source_mode`、`update_gitee_repo` 备份支持及 `proxy_allowed_regions` 国家码格式校验；补全 `proxyInterceptDialog`、`WifiBeaconGuard.destroy()` 与 `MainActivity.onDestroy()` 生命周期清理。
- 新增 `ProxyGuardChecks` 单元测试，并将 `ARCHITECTURE`、`PROJECT_CONTEXT` 双语文档同步至 `v1.8.4`。

## v1.8.4 更新说明

- 在顶部状态栏 VPN 图标旁新增实时代理节点区域展示（如 `日本`、`美国`、`英国`、`新加坡` 等）：代理开启时显示当前出口国家中文名称（位于安全节点范围内显示绿色，超出范围或节点不通时高亮红色提示），点击可立即刷新节点状态。

## v1.8.3 更新说明

- 在 `ProxyGuard` 与 `MainActivity` 中新增 **“启动前校验出口节点（防飘号）”** 与 **“安全节点范围”**（默认仅允许 `日本 (JP)`，支持在设置中多选美国、新加坡、台湾、香港、韩国、英国、德国等常用区域）：启动受保护的海外 AI 应用前，依次校验本地 Clash VPN、外网连通性（优先 `chatgpt.com/cdn-cgi/trace`）与出口国家码是否在安全节点范围内；若节点不通或不在允许区域，直接拦截并提示一键打开 Clash 切换节点。

## v1.8.2 更新说明

- 默认关闭 `FLAG_KEEP_SCREEN_ON`（改为省电策略中的 **“桌面保持屏幕常亮”** 可选开关，默认关闭），无论是否插电或直供电，不用时均交由系统自动息屏锁屏省电。

## v1.8.0 封版说明
- 改进 `NetIndicators`：在非飞行模式且检测到可用 SIM 卡时，持续展示蜂窝信号强度（0～4 格）与网络制式（`5G`/`4G`/`3G`/`2G`），支持与 Wi-Fi 共存以及纯数据域驻网（语音域 `OUT_OF_SERVICE` 但数据域 `IN_SERVICE`）。
- 新增 Android 11 `TelephonyDisplayInfo`（5G NSA/SA）与 `ServiceState.getNetworkRegistrationInfoList()` 兜底、默认数据卡解析、无服务 `×` 标记，以及基于系统底层 `TrafficStats` 的实时上下行网速显示（桌面可见时每秒采样刷新）。
- 在 `MainActivity` 中补充首次进入桌面时的 `READ_PHONE_STATE` 运行时权限申请及授权后即时刷新。
- 将右上角设置齿轮的点击行为改为弹出带图标的 2 选 1 菜单（**系统经典桌面** / **应用设置**），方便快捷切换回系统经典桌面。
- 新增 `WifiBeaconGuard`，并在 **通用设置 -> 省电策略** 下整合两条策略：（1）无动静 2 分钟屏幕变暗；（2）Wi-Fi 离开自动锁屏休眠（桌面每 60 秒扫描附近 SSID，无需连接；支持从附近 Wi-Fi 列表点选；支持 2/3/5 分钟超时；超时且无媒体播放或近期操作时先弹出 5 秒倒计时确认，无响应再执行 `KEYCODE_SLEEP`；相关设置已接入 `ConfigBackup`）。
- 在电池图标旁新增 `PowerIndicator`，支持显示实时功耗（`W`）、电流（`mA`）、电压（`V`）与电池温度（`°C`，≥42.0°C 高温变色提醒），并补充 `PowerIndicatorChecks`。
- 新增右上角 VPN/Clash 代理状态、无障碍按键服务绑定状态以及蓝牙音频（`A2DP`/`SCO`）连接状态图标。
- 在 **通用设置 -> 状态展示** 中新增 11 项独立开关（移动网络信号、Wi-Fi、上行下行速度、VPN 代理、按键服务、蓝牙音频、蓝牙、HID 蓝牙与电量、功耗、电池温度、内存占用），关闭后同步停止对应轮询并已接入 `ConfigBackup`。
- 新增 `WifiBeaconChecks` 与 `NetIndicatorsChecks`（与 `ProcessStateChecks` 均通过）；已在一加 7T 真机（中国广电 `46015` 4G）验证信号格数与 `dumpsys telephony.registry` 一致（4/4 格），补充 `cbnet` APN 后实测 `ping` 平均延迟 33.0 ms、0% 丢包、下行约 2.78 MB/s，并截图确认实时 `↑`/`↓` 网速显示正常。

## v1.7.9 更新说明

- 将清理成功提示层文字改为英文 `Apps Cleared`。

## v1.7.8 更新说明

- 将清理成功提示层文字从“搞定了”改为“后台清理成功”。

## v1.7.7 更新说明

- 将清理成功后的派大星“搞定了”提示层停留时间从 3 秒（+200ms 淡出）缩短为 700 毫秒快速闪现（+150ms 淡出），配合提示音即时反馈、不遮挡后续操作。

## v1.7.6 更新说明

- 移除 `MainActivity.onCreate` 中硬编码的开机自启 ChatGPT 逻辑（`boot_count` 判断），手机重启后安静停留在桌面，不再在未唤醒的情况下自动跳入 ChatGPT；若开启了“桌面启动时自动开启 Clash”，仍会正常在后台启动代理。

## v1.7.5 封版说明

- 在 **通用设置 -> 软件更新** 中新增应用内自动更新（`AppUpdater.java` + `UpdateApkProvider.java`），默认从 **GitHub Releases**（`Ronnie2026/Android-BT-QuickLaunch`）检测并下载安装包，支持手动切换更新源，失败时不自动切源。
- 启动自动检查延迟 6 秒在后台线程执行（每 6 小时最多一次），不影响冷/热启动速度。
- 下载完成后先通过 `PackageManager.getPackageArchiveInfo` 校验安装包有效性再拉起系统安装器；检测或下载失败时明确提示并支持一键打开 GitHub Releases 页面手动下载。
- 修复 `HidConnectionManager` 低电量语音滞回防重与 `su` 输出重定向，补充 `MainActivity` 后台回调生命周期保护，并修复浅色电子书主题下的文字对比度。

## v1.7.0 验证

- 内置静态 XML 壁纸，默认黑色，保留系统图片选择；修复“石墨”错误打开图片选择器的索引问题。
- 新增黑色与普通护眼电子书主题，兼容旧纸白主题偏好，主题设置支持备份恢复。
- 新增内存芯片图标和整机占用比例，桌面可见且屏幕可交互时每 10 秒刷新，熄屏／Activity 暂停停止轮询。
- 豆包和 Gemini 等待按钮边界稳定，最多点击三次，并确认通话控件后结束；识别当前豆包挂断与 Gemini Live 文案。
- 设备界面验证覆盖两种电子书模式、内存显示、图片选择器打开／取消及熄屏恢复。
- 启动测试确认豆包冷／热启动进入通话，Gemini 横屏进入 Live；已在通话时不重复点击。
- VoiceTargetChecks、ProcessStateChecks、ReminderEventChecks、SystemToneUriChecks、DeviceChecks、HidStateChecks、ReminderChecks 针对发布版类文件全部通过；备份检查包含黑色电子书设置。
- Grok Bot 是独立应用，本版没有自动语音入口集成。

## 已在设备验证

- 构建、签名和覆盖安装。
- 完整重启后默认桌面保留，无障碍及开机脚本恢复。
- 双击启动与三键清理（输入层模拟）。
- 配置导出／导入往返、非法文件拒绝及大小限制。
- 崩溃记录及上次退出原因。
- 系统接受 Root HID 桥接连接。

## v1.6.0 验证

- 新增按事件编辑器，与实际事件定义一致，显示已保存摘要，支持草稿试听、保存与取消。
- 橙色活跃圆环附着图标视图并按包名匹配，替代依赖布局的下划线。
- ReminderEventChecks 覆盖独立事件选择、真实资源关联、旧设置兼容和总开关。
- 备份检查包含各事件的媒体类型及音效字段。
- ProcessStateChecks、ReminderEventChecks、DeviceChecks、ReminderChecks、HidStateChecks 在设备通过。
- 实际界面草稿试听播放了所选音效；取消未修改原断开提醒设置。
- 截图确认后台豆包有橙色圆环，清理成功后圆环消失。

## v1.5.0 验证

- APK 内置八段 AOSP OGG，播放仅使用这些资源，不依赖 MediaStore 或外部文件。
- SystemToneUriChecks 通过固定 ID 校验及外部／路径／网络拒绝测试；DeviceChecks 通过音效备份恢复和非法外部选择拒绝测试。
- ReminderChecks 解析全部八段音效；SystemToneInstrumentation 在应用进程中验证所选音效播放、默认兜底与清理。
- 设备验证选择窗口的试听／保存／取消。
- 豆包电话按钮自动化通过：观察到资源 ID com.larus.nova:id/real_time_call，日志记录 com.larus.nova 的 VOICE_CLICKED。账号额度耗尽提示可作为进入入口的证据，不声称完成通话。
- VoiceTargetChecks 验证豆包控件匹配、包名隔离及原 GPT／Gemini 入口。
- 清理返回退出码 0 并显示成功覆盖层；实体三键组合也触发了该路径。
- 成功层显示派大星、“搞定了”和默认开启的可选系统确认短音；失败保留错误提示，不显示成功。
- 桌面与设置图标统一圆形遮罩，高德已在设备目视检查。
- 日志确认清理成功音效；新音效开关通过备份恢复测试。
- 最终构建的 VoiceTargetChecks、DeviceChecks、HidStateChecks、ReminderChecks 通过。

## v1.3.0 验证

- APK 构建与 v2／v3 签名校验通过，更新已安装到目标设备。
- HidStateChecks 覆盖初始连接、中间状态、HID／ACL 广播、重试预算耗尽、低电量边界与关闭清理。
- 回连执行器阻塞时，ACL 断开处理约 1 毫秒；这是软件事件响应，不是键盘物理断电检测时间。
- 物理断电后 3～5 秒内端到端提醒尚未验证，取决于蓝牙协议栈发现链路丢失。
- ReminderChecks 通过手机电量阈值／充电规则、去重、总开关和独立开关、音频解析及队列清理。
- VoiceInstrumentation 在目标应用进程中完整播放四段语音。
- 含代理应用列表和全部提醒设置的备份恢复通过；格式错误设置仍被拒绝。
- v1.3.0 新增四段内置离线语音、默认开启的语音提醒及提示音选择、独立开关和自适应图标。
- 实体键盘连接／断开测试确认开启响铃后可听到提醒；语音走媒体通道，显式检查响铃模式并提供振动兜底。
- 当时设备日志：控制器断开原因 8（连接超时），ACL 广播时间 23:26:36.101，播报开始 23:26:36.511，应用响应 410 毫秒。该键盘从物理断电到提醒仍约 10 秒。
- Magisk 看护改为匹配真实 ServiceRecord，而非过期 ConnectionRecord；测试结束必须确认无障碍实际绑定。
- 长时间播放及耗电仍需手工验证。

## 尚未完整验证

- 多小时稳定性、电池与发热、蓝牙掉线统计。
- 键盘休眠／关机／超出距离后的回连。
- 两分钟空闲调暗，以及触摸／HID／媒体事件恢复。
- 真实断网、代理故障和 VPN 切换下的 ChatGPT 流程。
- 最终构建的重启与强行停止恢复。
- 配合真实 SIM 的 Wi-Fi／SIM 信号状态。
- 其他 Android 版本和 ROM。

## 包名变更说明

本仓库之前的版本使用 `com.yijia.home`。新包名会作为**新应用**安装，需要重新设置默认桌面、启用无障碍并授予 Root。
