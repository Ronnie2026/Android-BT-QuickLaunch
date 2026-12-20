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
- The unified MCP bridge connects to tesla-cn at https://tls-agent.benbenyu.top/mcp. Map `172.27.46.183 tls-agent.benbenyu.top` in /etc/hosts on ECS, retaining TLS verification and SNI. Inject `TESLA_MCP_BEARER_TOKEN` on the server only. Update the environment and restart after rotation. Each call initializes and discovers tools first, with a 120-second transport timeout. Only `structuredContent` is parsed. Approval never triggers automatic replay. Acceptance does not confirm in-car navigation. Writes require an explicit request. Place, distance and route questions never authorize dispatch.
- `tesla_list_vehicles(page)`, `tesla_vehicle_status(vin)` and `tesla_get_location(vin)` read the list, state and location without waking. Use `tesla_wake_vehicle` only for explicit wake requests. An explicit VIN takes precedence over `TESLA_DEFAULT_VIN`. Without either, upstream selects a vehicle only for single-vehicle configurations.
- `tesla_navigate_stops` takes 1–10 ordered stops with a name, either `location` (longitude,latitude) or numeric `lat` and `lon`, and per-stop `coord_type` (default gcj02 for Amap, wgs84 for raw GPS). Upstream converts to WGS-84 and handles waking. Pass `auto_wake=false` to disable waking. Legacy `wake_if_asleep` is supported. One stop uses `tesla_navigate_gps` with order 1 (replace), 2 (prepend) or 3 (append). Multiple stops use one `tesla_navigate_gps_stops` call in the supplied order.
- Report acceptance only for `status=accepted` with no conflicting stop results. Android stores pending arguments locally and resumes with the original arguments and ID when the user explicitly requests continuation after approval. Other clients must retain the original arguments and ID, honoring `duplicate_of`. Check the car after timeouts, unknown delivery or partial failure. Never replay automatically. Update the bridge before Android. Run offline checks with `python mcpserver/test_tesla_bridge.py`.
- On Windows, run `./test-tesla-loopback.ps1 -HhPython C:/path/to/hh/Scripts/python.exe` from the repository root. Install this directory's requirements.txt in the dedicated HH environment. The sibling python-tesla-fleet-api-cn checkout needs its own .venv. The script uses local .tools to compile the client and connects both services over loopback HTTP with a fake vehicle, in-memory approval records and a temporary database. It skips production credentials.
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
