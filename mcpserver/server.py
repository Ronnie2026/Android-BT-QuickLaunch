#!/usr/bin/env python3
"""
Unified Streamable HTTP MCP Server for BT-QuickLaunch powered by official
Python MCP SDK (MCPServer / FastMCP v2) + Starlette + Uvicorn.

Tools provided:
  - Memory: save_memory, get_memory, delete_memory
  - Reminders & Bark: get_current_time, send_bark, create_reminder, list_reminders, delete_reminder
  - Amap (Gaode): amap_weather, amap_poi_search, amap_geocode, amap_driving_route
"""

import datetime
import json
import os
import re
import sqlite3
import threading
import time
import urllib.parse
import urllib.request

import uvicorn
from mcp.server.mcpserver import MCPServer
from starlette.middleware.base import BaseHTTPMiddleware
from starlette.requests import Request
from starlette.responses import JSONResponse

HOST = os.environ.get("MCP_HOST", "0.0.0.0")
PORT = int(os.environ.get("MCP_PORT", "8765"))
AUTH_TOKEN = os.environ.get("MCP_AUTH_TOKEN", "").strip()
AMAP_API_KEY = os.environ.get("AMAP_API_KEY", "").strip()
BARK_ENDPOINT = os.environ.get("BARK_ENDPOINT", "").strip().rstrip("/")
DATA_DIR = os.environ.get("MCP_DATA_DIR", os.path.join(os.path.dirname(__file__), "data"))
DB_PATH = os.path.join(DATA_DIR, "memory.db")

TZ_CN = datetime.timezone(datetime.timedelta(hours=8))
DB_LOCK = threading.Lock()


def init_db() -> None:
    os.makedirs(DATA_DIR, exist_ok=True)
    with DB_LOCK:
        conn = sqlite3.connect(DB_PATH)
        try:
            conn.execute(
                """
                CREATE TABLE IF NOT EXISTS memories (
                    key TEXT PRIMARY KEY,
                    content TEXT NOT NULL,
                    category TEXT NOT NULL DEFAULT 'general',
                    updated_at INTEGER NOT NULL
                )
                """
            )
            conn.execute(
                """
                CREATE TABLE IF NOT EXISTS reminders (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    title TEXT NOT NULL,
                    body TEXT NOT NULL DEFAULT '',
                    trigger_at INTEGER NOT NULL,
                    repeat TEXT NOT NULL DEFAULT 'none',
                    sent INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                )
                """
            )
            conn.commit()
        finally:
            conn.close()


def http_get_json(url: str) -> dict:
    req = urllib.request.Request(url, headers={"User-Agent": "bt-quicklaunch-mcp/2.0"})
    with urllib.request.urlopen(req, timeout=6) as resp:
        return json.loads(resp.read().decode("utf-8"))


def push_bark(title: str, body: str, group: str = "BTQuickLaunch", ttl: int = 600) -> dict:
    if not BARK_ENDPOINT:
        raise ValueError("服务端未配置 BARK_ENDPOINT")
    t = urllib.parse.quote(title or "提醒", safe="")
    b = urllib.parse.quote(body or title or "定时提醒", safe="")
    qs = urllib.parse.urlencode({"group": group or "BTQuickLaunch", "ttl": str(ttl)})
    return http_get_json(f"{BARK_ENDPOINT}/{t}/{b}?{qs}")


def format_cn_time(ts: int) -> str:
    return datetime.datetime.fromtimestamp(ts, tz=TZ_CN).strftime("%Y-%m-%d %H:%M:%S")


def parse_cn_time(text: str) -> int:
    s = text.strip()
    for fmt in ("%Y-%m-%d %H:%M:%S", "%Y-%m-%d %H:%M", "%Y/%m/%d %H:%M:%S", "%Y/%m/%d %H:%M"):
        try:
            dt = datetime.datetime.strptime(s, fmt).replace(tzinfo=TZ_CN)
            return int(dt.timestamp())
        except ValueError:
            pass
    raise ValueError(f"时间格式不支持: {text}，请使用 YYYY-MM-DD HH:MM")


def reminder_scheduler_loop() -> None:
    while True:
        try:
            now = int(time.time())
            with DB_LOCK:
                conn = sqlite3.connect(DB_PATH)
                try:
                    due_rows = conn.execute(
                        "SELECT id, title, body, trigger_at, repeat FROM reminders WHERE sent = 0 AND trigger_at <= ?",
                        (now,),
                    ).fetchall()
                finally:
                    conn.close()

            for rid, title, body, trigger_at, repeat in due_rows:
                try:
                    if BARK_ENDPOINT:
                        push_bark(title, body or title, group="日程提醒", ttl=600)
                        print(f"[REMINDER] Fired Bark id={rid} title={title}", flush=True)
                except Exception as e:
                    print(f"[REMINDER] Bark failed id={rid} err={e}", flush=True)
                    continue

                with DB_LOCK:
                    conn = sqlite3.connect(DB_PATH)
                    try:
                        if repeat == "daily":
                            conn.execute("UPDATE reminders SET trigger_at = ? WHERE id = ?", (trigger_at + 86400, rid))
                        elif repeat == "weekly":
                            conn.execute("UPDATE reminders SET trigger_at = ? WHERE id = ?", (trigger_at + 7 * 86400, rid))
                        else:
                            conn.execute("UPDATE reminders SET sent = 1 WHERE id = ?", (rid,))
                        conn.commit()
                    finally:
                        conn.close()
        except Exception as e:
            print(f"[REMINDER] Loop error: {e}", flush=True)
        time.sleep(10)


mcp = MCPServer("bt-quicklaunch-unified-mcp", version="2.0.0")


# ---- Memory Tools ----

@mcp.tool()
def save_memory(key: str, content: str, category: str = "general") -> str:
    """写入或更新一条长期记忆（如用户的家庭住址、公司地址、偏好、车牌号或备忘事项）。"""
    k = key.strip()
    c = content.strip()
    cat = category.strip() or "general"
    if not k or not c:
        raise ValueError("key 和 content 不能为空")
    now = int(time.time())
    with DB_LOCK:
        conn = sqlite3.connect(DB_PATH)
        try:
            conn.execute(
                """
                INSERT INTO memories (key, content, category, updated_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(key) DO UPDATE SET
                    content = excluded.content,
                    category = excluded.category,
                    updated_at = excluded.updated_at
                """,
                (k, c, cat, now),
            )
            conn.commit()
        finally:
            conn.close()
    return json.dumps({"ok": True, "key": k, "category": cat, "content": c}, ensure_ascii=False)


@mcp.tool()
def get_memory(query: str = "", category: str = "") -> str:
    """读取或搜索已保存的长期记忆（如查询用户的家庭地址、公司地址或历史备忘）。"""
    q = query.strip()
    cat = category.strip()
    with DB_LOCK:
        conn = sqlite3.connect(DB_PATH)
        try:
            sql = "SELECT key, content, category, updated_at FROM memories WHERE 1=1"
            params: list = []
            if cat:
                sql += " AND category = ?"
                params.append(cat)
            if q:
                like = f"%{q}%"
                sql += " AND (key LIKE ? OR content LIKE ? OR category LIKE ?)"
                params.extend([like, like, like])
            sql += " ORDER BY updated_at DESC LIMIT 20"
            rows = conn.execute(sql, params).fetchall()
        finally:
            conn.close()
    items = [{"key": r[0], "content": r[1], "category": r[2], "updated_at": r[3]} for r in rows]
    return json.dumps({"count": len(items), "memories": items}, ensure_ascii=False)


@mcp.tool()
def delete_memory(key: str) -> str:
    """按 key 删除不再需要的长期记忆。"""
    k = key.strip()
    if not k:
        raise ValueError("key 不能为空")
    with DB_LOCK:
        conn = sqlite3.connect(DB_PATH)
        try:
            cur = conn.execute("DELETE FROM memories WHERE key = ?", (k,))
            conn.commit()
            deleted = cur.rowcount
        finally:
            conn.close()
    return json.dumps({"ok": deleted > 0, "deleted": deleted, "key": k}, ensure_ascii=False)


# ---- Bark & Reminder Tools ----

@mcp.tool()
def get_current_time() -> str:
    """获取当前北京时间（用于计算明天、下周等定时提醒的具体日期时间）。"""
    now_dt = datetime.datetime.now(tz=TZ_CN)
    weekdays = ["星期一", "星期二", "星期三", "星期四", "星期五", "星期六", "星期日"]
    return json.dumps(
        {
            "datetime": now_dt.strftime("%Y-%m-%d %H:%M:%S"),
            "weekday": weekdays[now_dt.weekday()],
            "timezone": "Asia/Shanghai (UTC+8)",
        },
        ensure_ascii=False,
    )


@mcp.tool()
def send_bark(title: str, body: str, group: str = "BTQuickLaunch") -> str:
    """立即向用户手机发送一条 Bark 推送通知。"""
    t = title.strip() or "通知"
    b = body.strip() or t
    g = group.strip() or "BTQuickLaunch"
    res = push_bark(t, b, group=g)
    return json.dumps({"ok": True, "title": t, "body": b, "bark_response": res}, ensure_ascii=False)


@mcp.tool()
def create_reminder(
    title: str,
    trigger_time: str = "",
    delay_minutes: float | None = None,
    body: str = "",
    repeat: str = "none",
) -> str:
    """创建云端定时提醒或日程，到点自动通过 Bark 推送到用户手机。可用 delay_minutes（如 10 分钟后）或 trigger_time（北京时间 YYYY-MM-DD HH:MM）。"""
    t = title.strip()
    if not t:
        raise ValueError("title 不能为空")
    rep = repeat.strip().lower()
    if rep not in ("none", "daily", "weekly"):
        rep = "none"

    now = int(time.time())
    if delay_minutes is not None:
        trigger_at = now + max(1, int(float(delay_minutes) * 60))
    elif trigger_time.strip():
        trigger_at = parse_cn_time(trigger_time)
    else:
        raise ValueError("请提供 trigger_time (YYYY-MM-DD HH:MM) 或 delay_minutes")

    b = body.strip() or t
    with DB_LOCK:
        conn = sqlite3.connect(DB_PATH)
        try:
            cur = conn.execute(
                "INSERT INTO reminders (title, body, trigger_at, repeat, sent, created_at) VALUES (?, ?, ?, ?, 0, ?)",
                (t, b, trigger_at, rep, now),
            )
            conn.commit()
            rid = cur.lastrowid
        finally:
            conn.close()
    return json.dumps(
        {"ok": True, "id": rid, "title": t, "trigger_at_cn": format_cn_time(trigger_at), "repeat": rep},
        ensure_ascii=False,
    )


@mcp.tool()
def list_reminders(include_sent: bool = False) -> str:
    """查看待触发或历史定时提醒列表。"""
    with DB_LOCK:
        conn = sqlite3.connect(DB_PATH)
        try:
            sql = "SELECT id, title, body, trigger_at, repeat, sent FROM reminders"
            if not include_sent:
                sql += " WHERE sent = 0"
            sql += " ORDER BY trigger_at ASC LIMIT 20"
            rows = conn.execute(sql).fetchall()
        finally:
            conn.close()
    items = [
        {"id": r[0], "title": r[1], "body": r[2], "trigger_at_cn": format_cn_time(r[3]), "repeat": r[4], "sent": bool(r[5])}
        for r in rows
    ]
    return json.dumps({"count": len(items), "reminders": items}, ensure_ascii=False)


@mcp.tool()
def delete_reminder(id: int) -> str:
    """按 id 删除或取消指定的定时提醒。"""
    with DB_LOCK:
        conn = sqlite3.connect(DB_PATH)
        try:
            cur = conn.execute("DELETE FROM reminders WHERE id = ?", (int(id),))
            conn.commit()
            deleted = cur.rowcount
        finally:
            conn.close()
    return json.dumps({"ok": deleted > 0, "deleted": deleted, "id": int(id)}, ensure_ascii=False)


# ---- Amap (Gaode) Tools ----

def require_amap_key() -> str:
    if not AMAP_API_KEY:
        raise ValueError("服务端未配置 AMAP_API_KEY")
    return AMAP_API_KEY


def amap_resolve_location(text: str, city: str = "") -> str:
    text = text.strip()
    if re.match(r"^-?\d+(\.\d+)?,-?\d+(\.\d+)?$", text):
        return text
    key = require_amap_key()
    q = urllib.parse.urlencode({"address": text, "city": city, "key": key})
    data = http_get_json(f"https://restapi.amap.com/v3/geocode/geo?{q}")
    geocodes = data.get("geocodes") or []
    if geocodes and geocodes[0].get("location"):
        return geocodes[0]["location"]
    q2 = urllib.parse.urlencode({"keywords": text, "city": city, "offset": 1, "key": key})
    poi = http_get_json(f"https://restapi.amap.com/v3/place/text?{q2}")
    pois = poi.get("pois") or []
    if pois and pois[0].get("location"):
        return pois[0]["location"]
    raise ValueError(f"无法解析地点坐标: {text}")


@mcp.tool()
def amap_weather(city: str) -> str:
    """通过高德地图查询指定城市的实时天气及未来3天预报（含今天、明天）。"""
    key = require_amap_key()
    c = city.strip() or "上海"
    adcode = c
    if not c.isdigit():
        dq = urllib.parse.urlencode({"keywords": c, "subdistrict": 0, "key": key})
        ddata = http_get_json(f"https://restapi.amap.com/v3/config/district?{dq}")
        districts = ddata.get("districts") or []
        if districts and districts[0].get("adcode"):
            adcode = districts[0]["adcode"]
    q_live = urllib.parse.urlencode({"city": adcode, "extensions": "base", "key": key})
    q_fc = urllib.parse.urlencode({"city": adcode, "extensions": "all", "key": key})
    live_data = http_get_json(f"https://restapi.amap.com/v3/weather/weatherInfo?{q_live}")
    fc_data = http_get_json(f"https://restapi.amap.com/v3/weather/weatherInfo?{q_fc}")
    lives = live_data.get("lives") or []
    casts = ((fc_data.get("forecasts") or [{}])[0]).get("casts") or []
    return json.dumps(
        {"city": (lives[0].get("city") if lives else c), "live": lives[0] if lives else None, "forecasts": casts[:3]},
        ensure_ascii=False,
    )


@mcp.tool()
def amap_poi_search(keywords: str, city: str = "") -> str:
    """通过高德地图搜索地点、商户、停车场、加油站、餐厅等 POI 信息。"""
    key = require_amap_key()
    kw = keywords.strip()
    if not kw:
        raise ValueError("keywords 不能为空")
    q = urllib.parse.urlencode({"keywords": kw, "city": city.strip(), "offset": 5, "key": key})
    data = http_get_json(f"https://restapi.amap.com/v3/place/text?{q}")
    if data.get("status") != "1":
        raise RuntimeError(f"高德 POI 搜索失败: {data.get('info')}")
    pois = [
        {"name": p.get("name"), "address": p.get("address"), "location": p.get("location"), "type": p.get("type"), "tel": p.get("tel")}
        for p in (data.get("pois") or [])[:5]
    ]
    return json.dumps({"count": len(pois), "pois": pois}, ensure_ascii=False)


@mcp.tool()
def amap_geocode(address: str, city: str = "") -> str:
    """通过高德地图将中文地址转换为经纬度坐标与行政区信息。"""
    key = require_amap_key()
    addr = address.strip()
    if not addr:
        raise ValueError("address 不能为空")
    q = urllib.parse.urlencode({"address": addr, "city": city.strip(), "key": key})
    data = http_get_json(f"https://restapi.amap.com/v3/geocode/geo?{q}")
    if data.get("status") != "1":
        raise RuntimeError(f"高德地理编码失败: {data.get('info')}")
    results = [
        {
            "formatted_address": g.get("formatted_address"),
            "location": g.get("location"),
            "province": g.get("province"),
            "city": g.get("city"),
            "district": g.get("district"),
            "adcode": g.get("adcode"),
        }
        for g in (data.get("geocodes") or [])[:3]
    ]
    return json.dumps({"results": results}, ensure_ascii=False)


@mcp.tool()
def amap_driving_route(origin: str, destination: str, city: str = "") -> str:
    """通过高德地图规划两点之间的驾车路线，返回距离（公里）、预计耗时（分钟）和过路费。"""
    key = require_amap_key()
    o = origin.strip()
    d = destination.strip()
    c = city.strip()
    if not o or not d:
        raise ValueError("origin 和 destination 不能为空")
    orig_loc = amap_resolve_location(o, c)
    dest_loc = amap_resolve_location(d, c)
    q = urllib.parse.urlencode({"origin": orig_loc, "destination": dest_loc, "key": key})
    data = http_get_json(f"https://restapi.amap.com/v3/direction/driving?{q}")
    if data.get("status") != "1":
        raise RuntimeError(f"高德驾车路线失败: {data.get('info')}")
    paths = (data.get("route") or {}).get("paths") or []
    if not paths:
        return json.dumps({"ok": False, "message": "未找到可用驾车路线"}, ensure_ascii=False)
    best = paths[0]
    return json.dumps(
        {
            "origin": o,
            "destination": d,
            "distance_km": round(int(best.get("distance", 0)) / 1000.0, 1),
            "duration_min": round(int(best.get("duration", 0)) / 60.0),
            "tolls_yuan": best.get("tolls"),
            "traffic_lights": best.get("traffic_lights"),
        },
        ensure_ascii=False,
    )


class BearerAuthMiddleware(BaseHTTPMiddleware):
    async def dispatch(self, request: Request, call_next):
        if AUTH_TOKEN and request.url.path.rstrip("/") != "/health":
            if request.headers.get("authorization", "") != f"Bearer {AUTH_TOKEN}":
                return JSONResponse({"error": "Unauthorized"}, status_code=401)
        return await call_next(request)


async def health_endpoint(request: Request) -> JSONResponse:
    return JSONResponse(
        {
            "status": "ok",
            "service": "bt-quicklaunch-mcp",
            "framework": "mcp-2.x-MCPServer+uvicorn",
            "amap_configured": bool(AMAP_API_KEY),
            "bark_configured": bool(BARK_ENDPOINT),
        }
    )


def build_app():
    app = mcp.streamable_http_app(
        streamable_http_path="/mcp",
        json_response=True,
        stateless_http=True,
        host="0.0.0.0",
    )
    app.add_route("/health", health_endpoint, methods=["GET"])
    if AUTH_TOKEN:
        app.add_middleware(BearerAuthMiddleware)
    return app


if __name__ == "__main__":
    init_db()
    threading.Thread(target=reminder_scheduler_loop, daemon=True).start()
    print(
        f"BT-QuickLaunch Official MCP Server (MCPServer + Uvicorn) listening on http://{HOST}:{PORT}/mcp "
        f"(amap={bool(AMAP_API_KEY)}, bark={bool(BARK_ENDPOINT)})",
        flush=True,
    )
    uvicorn.run(build_app(), host=HOST, port=PORT, log_level="info")
