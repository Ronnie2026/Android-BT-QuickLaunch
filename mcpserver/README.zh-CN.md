# 云端自定义 MCP 服务（`mcpserver`）

[English](README.md)

面向 BT-QuickLaunch 的 Streamable HTTP MCP 服务端，基于官方 Python `mcp` SDK（`MCPServer` / FastMCP v2）+ `uvicorn` 构建，用于云端持久化记忆、Bark 定时提醒与高德地图工具。

## 内置工具
- `save_place(nickname, address, lat, lon, aliases, coord_type)` / `list_places(query)` / `delete_place(id_or_nickname)`：结构化收藏地点库（编号 id、昵称、以 `#` 分隔的别名、详细地址、高德 GCJ-02 `lat/lon` **以及**标准 WGS-84 GPS `wgs_lat/wgs_lon`，服务端自动双向换算）。
- `save_memory(key, content, category)`：写入或更新一条通用长期记忆（个人偏好、备忘），持久化到 SQLite。
- `get_memory(query, category)`：按关键词或分类检索记忆（空查询返回最近记忆）。
- `delete_memory(key)`：按 `key` 删除记忆。
- `amap_weather(city)`：通过高德地图 API 查询实时天气及未来 3 天预报（需配置 `AMAP_API_KEY`）。
- `amap_poi_search(keywords, city)`：通过高德地图搜索地点（返回含省市区的完整街道地址）。
- `amap_geocode(address, city)`：将中文地址转换为高德经纬度坐标。
- `amap_regeo(location, coord_type)`：逆地理编码，将经纬度（`gcj02` 或手机 `wgs84`）解析为详细地址与附近 POI。
- `amap_driving_route(origin, destination, city)`：规划两点驾车路线，返回距离、耗时和过路费。
- `tesla_vehicle_status()` / `tesla_navigate_stops(stops, wake_if_asleep)`：桥接本机 `tesla-cn-mcp` 服务（`TESLA_MCP_URL`，默认 `http://127.0.0.1:8000/mcp`，可选 `TESLA_DEFAULT_VIN`），按顺序向车机下发 1–10 个导航点（如 咖啡店 → 商场 → 家）；高德 GCJ-02 输入会先转换为 WGS-84 再发送。
- `get_current_time()`：获取当前北京时间（用于计算相对日程时间）。
- `send_bark(title, body, group)`：立即向手机发送 Bark 推送通知。
- `create_reminder(title, trigger_time, delay_minutes, body, repeat)`：创建云端定时提醒（`none`/`daily`/`weekly`），到点自动 Bark 推送。
- `list_reminders(include_sent)` / `delete_reminder(id)`：查看或删除定时提醒。

## Web 管理控制台
浏览器打开 `http://<你的服务器IP>:8765/`（适配手机、亮色主题，右上角提供二维码扫码访问）：
- **地址库与记忆**：高德 POI 搜索并在标准/卫星地图上点选或拖动红点精确选点，起昵称保存；支持编辑、删除收藏地点与通用记忆。
- **MCP 工具管理**：列出全部工具并可逐个启用/停用（停用后立即从 `tools/list` 中消失）。
- **定时提醒**：新建、查看、删除 Bark 提醒。
- **调用日志**：记录每次工具调用的时间、工具名、参数、状态/耗时与返回摘要（保留最近 500 条）。
- **高德 / Bark 测试**：一键连通性检测。
- `GET /api/memories/sync?hash=<sha256>`：基于哈希的增量同步接口，供手机端本地缓存使用（覆盖记忆、收藏地点与已停用工具）。

> 控制台页面（`/`、`/health`）不受 `MCP_AUTH_TOKEN` 保护，请仅部署在内网（如 Tailscale）中。

## 本地或云服务器启动
```bash
cd mcpserver
export AMAP_API_KEY="你的高德Web服务Key"
export BARK_ENDPOINT="https://api.day.app/你的BarkKey"
# 公网部署建议设置鉴权 Token：
export MCP_AUTH_TOKEN="your-secret-token"
python3 server.py
```

Docker 部署：
```bash
docker build -t bt-quicklaunch-mcp ./mcpserver
docker run -d -p 8765:8765 -e MCP_AUTH_TOKEN="your-secret-token" -v $(pwd)/mcp_data:/app/data bt-quicklaunch-mcp
```

## 在手机端接入
1. 打开桌面 **设置 → 豆包语音助手与 MCP 工具 → + 添加 MCP Server**。
2. URL 填写：`http://<你的服务器IP>:8765/mcp`（或反代后的 `https://.../mcp`）。
3. 传输模式选择 **Streamable HTTP**（或 **自动识别 auto**）。
4. 若设置了 `MCP_AUTH_TOKEN`，在 Headers 填写：`Authorization: Bearer your-secret-token`。
