# Cloud Custom MCP Server (`mcpserver`)

[简体中文](README.zh-CN.md)

Lightweight Streamable HTTP MCP server for BT-QuickLaunch powered by the official Python `mcp` SDK (`MCPServer` / FastMCP v2) + `uvicorn`.

## Provided Tools
- `save_place(nickname, address, lat, lon, aliases, coord_type)` / `list_places(query)` / `delete_place(id_or_nickname)`: Structured favorite-places library (id, nickname, `#`-separated aliases, detailed address, Amap GCJ-02 `lat/lon` **and** standard WGS-84 GPS `wgs_lat/wgs_lon`, converted automatically in both directions).
- `save_memory(key, content, category)`: Store or update persistent general memories (preferences, notes) in SQLite.
- `get_memory(query, category)`: Search or list stored memories.
- `delete_memory(key)`: Delete a memory by key.
- `amap_weather(city)`: Query live & 3-day weather via Amap Web API (`AMAP_API_KEY`).
- `amap_poi_search(keywords, city)`: Search Amap POIs (returns full province/city/district + street address).
- `amap_geocode(address, city)`: Convert Chinese address to coordinates.
- `amap_regeo(location, coord_type)`: Reverse-geocode coordinates (`gcj02` or phone `wgs84`) into a detailed address and nearby POIs.
- `amap_driving_route(origin, destination, city)`: Plan driving route with distance, duration, and tolls.
- `tesla_vehicle_status()` / `tesla_navigate_stops(stops, wake_if_asleep)`: Bridge to the local `tesla-cn-mcp` service (`TESLA_MCP_URL`, default `http://127.0.0.1:8000/mcp`, optional `TESLA_DEFAULT_VIN`). Dispatches 1–10 ordered waypoints (e.g. coffee → mall → home) to the car; Amap GCJ-02 input is converted to WGS-84 before sending.
- `get_current_time()`: Get current Beijing time (UTC+8).
- `send_bark(title, body, group)`: Send an immediate Bark push notification.
- `create_reminder(title, trigger_time, delay_minutes, body, repeat)`: Schedule a cloud reminder (`none`/`daily`/`weekly`) pushed via Bark when due.
- `list_reminders(include_sent)` / `delete_reminder(id)`: List or cancel scheduled reminders.

## Web Console
Open `http://<your-server-ip>:8765/` (mobile-friendly, light theme, QR-code button for phone access):
- **Places & Memory**: Search Amap POIs on a standard/satellite map, click or drag a pin for exact coordinates, nickname and save; edit/delete places and general memories.
- **MCP Tools**: List every tool and enable/disable it individually (disabled tools disappear from `tools/list` immediately).
- **Reminders**: Create/list/delete Bark reminders.
- **Call Logs**: Time, tool name, arguments, status/duration and result summary of every tool call (latest 500 kept).
- **Amap / Bark Test**: One-click connectivity checks.
- `GET /api/memories/sync?hash=<sha256>`: Hash-based incremental sync endpoint used by the phone-side cache (covers memories, places and disabled tools).

> The web console pages (`/`, `/health`) are not protected by `MCP_AUTH_TOKEN`; keep the service on a private network (e.g. Tailscale).

## Run Locally or on Cloud VPS
```bash
cd mcpserver
export AMAP_API_KEY="your-amap-web-key"
export BARK_ENDPOINT="https://api.day.app/your-bark-key"
# Optional Bearer token for public cloud deployment:
export MCP_AUTH_TOKEN="your-secret-token"
python3 server.py
```

Or with Docker:
```bash
docker build -t bt-quicklaunch-mcp ./mcpserver
docker run -d -p 8765:8765 -e MCP_AUTH_TOKEN="your-secret-token" -v $(pwd)/mcp_data:/app/data bt-quicklaunch-mcp
```

## Connect in BT-QuickLaunch
1. Open **Settings -> 豆包语音助手与 MCP 工具 -> + 添加 MCP Server**.
2. URL: `http://<your-server-ip>:8765/mcp` (or `https://.../mcp` behind reverse proxy).
3. Transport: **Streamable HTTP** (or **auto**).
4. Headers (if `MCP_AUTH_TOKEN` is set): `Authorization: Bearer your-secret-token`.
