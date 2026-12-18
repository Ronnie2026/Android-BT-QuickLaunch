# 云端自定义 MCP 服务（`mcpserver`）

[English](README.md)

面向 BT-QuickLaunch 的 Streamable HTTP MCP 服务端，基于官方 Python `mcp` SDK（`MCPServer` / FastMCP v2）+ `uvicorn` 构建，用于云端持久化记忆、Bark 定时提醒与高德地图工具。

## 内置工具
- `save_memory(key, content, category)`：写入或更新一条长期记忆（如家庭住址、公司地址、个人偏好、备忘），持久化到 SQLite。
- `get_memory(query, category)`：按关键词或分类检索记忆（空查询返回最近记忆）。
- `delete_memory(key)`：按 `key` 删除记忆。
- `amap_weather(city)`：通过高德地图 API 查询实时天气及未来 3 天预报（需配置 `AMAP_API_KEY`）。
- `amap_poi_search(keywords, city)`：通过高德地图搜索周边地点、停车场、加油站等 POI。
- `amap_geocode(address, city)`：将中文地址转换为高德经纬度坐标。
- `amap_driving_route(origin, destination, city)`：规划两点驾车路线，返回距离、耗时和过路费。
- `get_current_time()`：获取当前北京时间（用于计算相对日程时间）。
- `send_bark(title, body, group)`：立即向手机发送 Bark 推送通知。
- `create_reminder(title, trigger_time, delay_minutes, body, repeat)`：创建云端定时提醒（`none`/`daily`/`weekly`），到点自动 Bark 推送。
- `list_reminders(include_sent)` / `delete_reminder(id)`：查看或删除定时提醒。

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
