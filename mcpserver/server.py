#!/usr/bin/env python3
"""
Unified Streamable HTTP MCP Server for BT-QuickLaunch.
Zero external dependencies (Python 3 stdlib + SQLite).

Tools provided:
  - Memory: save_memory, get_memory, delete_memory
  - Reminders & Bark: send_bark, create_reminder, list_reminders, delete_reminder, get_current_time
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
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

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
    req = urllib.request.Request(url, headers={"User-Agent": "bt-quicklaunch-mcp/1.1"})
    with urllib.request.urlopen(req, timeout=6) as resp:
        return json.loads(resp.read().decode("utf-8"))


def push_bark(title: str, body: str, group: str = "BTQuickLaunch", ttl: int = 600) -> dict:
    if not BARK_ENDPOINT:
        raise ValueError("服务端未配置 BARK_ENDPOINT")
    t = urllib.parse.quote(title or "提醒", safe="")
    b = urllib.parse.quote(body or title or "定时提醒", safe="")
    qs = urllib.parse.urlencode({"group": group or "BTQuickLaunch", "ttl": str(ttl)})
    url = f"{BARK_ENDPOINT}/{t}/{b}?{qs}"
    return http_get_json(url)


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
            due_rows = []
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


# ---- Memory Tools ----

def tool_save_memory(args: dict) -> str:
    key = str(args.get("key", "")).strip()
    content = str(args.get("content", "")).strip()
    category = str(args.get("category", "general")).strip() or "general"
    if not key or not content:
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
                (key, content, category, now),
            )
            conn.commit()
        finally:
            conn.close()
    return json.dumps({"ok": True, "key": key, "category": category, "content": content}, ensure_ascii=False)


def tool_get_memory(args: dict) -> str:
    query = str(args.get("query", "")).strip()
    category = str(args.get("category", "")).strip()
    with DB_LOCK:
        conn = sqlite3.connect(DB_PATH)
        try:
            sql = "SELECT key, content, category, updated_at FROM memories WHERE 1=1"
            params = []
            if category:
                sql += " AND category = ?"
                params.append(category)
            if query:
                like = f"%{query}%"
                sql += " AND (key LIKE ? OR content LIKE ? OR category LIKE ?)"
                params.extend([like, like, like])
            sql += " ORDER BY updated_at DESC LIMIT 20"
            rows = conn.execute(sql, params).fetchall()
        finally:
            conn.close()
    items = [
        {"key": r[0], "content": r[1], "category": r[2], "updated_at": r[3]}
        for r in rows
    ]
    return json.dumps({"count": len(items), "memories": items}, ensure_ascii=False)


def tool_delete_memory(args: dict) -> str:
    key = str(args.get("key", "")).strip()
    if not key:
        raise ValueError("key 不能为空")
    with DB_LOCK:
        conn = sqlite3.connect(DB_PATH)
        try:
            cur = conn.execute("DELETE FROM memories WHERE key = ?", (key,))
            conn.commit()
            deleted = cur.rowcount
        finally:
            conn.close()
    return json.dumps({"ok": deleted > 0, "deleted": deleted, "key": key}, ensure_ascii=False)


# ---- Bark & Reminder Tools ----

def tool_get_current_time(args: dict) -> str:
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


def tool_send_bark(args: dict) -> str:
    title = str(args.get("title", "通知")).strip() or "通知"
    body = str(args.get("body", "")).strip() or title
    group = str(args.get("group", "BTQuickLaunch")).strip() or "BTQuickLaunch"
    res = push_bark(title, body, group=group)
    return json.dumps({"ok": True, "title": title, "body": body, "bark_response": res}, ensure_ascii=False)


def tool_create_reminder(args: dict) -> str:
    title = str(args.get("title", "")).strip()
    body = str(args.get("body", "")).strip()
    trigger_time = str(args.get("trigger_time", "")).strip()
    delay_minutes = args.get("delay_minutes")
    repeat = str(args.get("repeat", "none")).strip().lower() or "none"
    if repeat not in ("none", "daily", "weekly"):
        repeat = "none"
    if not title:
        raise ValueError("title 不能为空")

    now = int(time.time())
    if delay_minutes is not None and str(delay_minutes).strip() != "":
        trigger_at = now + max(1, int(float(delay_minutes) * 60))
    elif trigger_time:
        trigger_at = parse_cn_time(trigger_time)
    else:
        raise ValueError("请提供 trigger_time (YYYY-MM-DD HH:MM) 或 delay_minutes")

    with DB_LOCK:
        conn = sqlite3.connect(DB_PATH)
        try:
            cur = conn.execute(
                "INSERT INTO reminders (title, body, trigger_at, repeat, sent, created_at) VALUES (?, ?, ?, ?, 0, ?)",
                (title, body or title, trigger_at, repeat, now),
            )
            conn.commit()
            rid = cur.lastrowid
        finally:
            conn.close()
    return json.dumps(
        {
            "ok": True,
            "id": rid,
            "title": title,
            "trigger_at_cn": format_cn_time(trigger_at),
            "repeat": repeat,
        },
        ensure_ascii=False,
    )


def tool_list_reminders(args: dict) -> str:
    include_sent = bool(args.get("include_sent", False))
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
        {
            "id": r[0],
            "title": r[1],
            "body": r[2],
            "trigger_at_cn": format_cn_time(r[3]),
            "repeat": r[4],
            "sent": bool(r[5]),
        }
        for r in rows
    ]
    return json.dumps({"count": len(items), "reminders": items}, ensure_ascii=False)


def tool_delete_reminder(args: dict) -> str:
    rid = args.get("id")
    if rid is None:
        raise ValueError("id 不能为空")
    with DB_LOCK:
        conn = sqlite3.connect(DB_PATH)
        try:
            cur = conn.execute("DELETE FROM reminders WHERE id = ?", (int(rid),))
            conn.commit()
            deleted = cur.rowcount
        finally:
            conn.close()
    return json.dumps({"ok": deleted > 0, "deleted": deleted, "id": int(rid)}, ensure_ascii=False)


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


def tool_amap_geocode(args: dict) -> str:
    key = require_amap_key()
    address = str(args.get("address", "")).strip()
    city = str(args.get("city", "")).strip()
    if not address:
        raise ValueError("address 不能为空")
    q = urllib.parse.urlencode({"address": address, "city": city, "key": key})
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


def tool_amap_poi_search(args: dict) -> str:
    key = require_amap_key()
    keywords = str(args.get("keywords", "")).strip()
    city = str(args.get("city", "")).strip()
    if not keywords:
        raise ValueError("keywords 不能为空")
    q = urllib.parse.urlencode({"keywords": keywords, "city": city, "offset": 5, "key": key})
    data = http_get_json(f"https://restapi.amap.com/v3/place/text?{q}")
    if data.get("status") != "1":
        raise RuntimeError(f"高德 POI 搜索失败: {data.get('info')}")
    pois = [
        {
            "name": p.get("name"),
            "address": p.get("address"),
            "location": p.get("location"),
            "type": p.get("type"),
            "tel": p.get("tel"),
        }
        for p in (data.get("pois") or [])[:5]
    ]
    return json.dumps({"count": len(pois), "pois": pois}, ensure_ascii=False)


def tool_amap_driving_route(args: dict) -> str:
    key = require_amap_key()
    origin = str(args.get("origin", "")).strip()
    destination = str(args.get("destination", "")).strip()
    city = str(args.get("city", "")).strip()
    if not origin or not destination:
        raise ValueError("origin 和 destination 不能为空")
    orig_loc = amap_resolve_location(origin, city)
    dest_loc = amap_resolve_location(destination, city)
    q = urllib.parse.urlencode({"origin": orig_loc, "destination": dest_loc, "key": key})
    data = http_get_json(f"https://restapi.amap.com/v3/direction/driving?{q}")
    if data.get("status") != "1":
        raise RuntimeError(f"高德驾车路线失败: {data.get('info')}")
    paths = ((data.get("route") or {}).get("paths") or [])
    if not paths:
        return json.dumps({"ok": False, "message": "未找到可用驾车路线"}, ensure_ascii=False)
    best = paths[0]
    dist_km = round(int(best.get("distance", 0)) / 1000.0, 1)
    dur_min = round(int(best.get("duration", 0)) / 60.0)
    return json.dumps(
        {
            "origin": origin,
            "destination": destination,
            "distance_km": dist_km,
            "duration_min": dur_min,
            "tolls_yuan": best.get("tolls"),
            "traffic_lights": best.get("traffic_lights"),
        },
        ensure_ascii=False,
    )


def tool_amap_weather(args: dict) -> str:
    key = require_amap_key()
    city = str(args.get("city", "上海")).strip() or "上海"
    adcode = city
    if not city.isdigit():
        dq = urllib.parse.urlencode({"keywords": city, "subdistrict": 0, "key": key})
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
        {
            "city": (lives[0].get("city") if lives else city),
            "live": lives[0] if lives else None,
            "forecasts": casts[:3],
        },
        ensure_ascii=False,
    )


TOOLS = [
    {
        "name": "save_memory",
        "description": "写入或更新一条长期记忆（如用户的家庭住址、公司地址、偏好、车牌号或备忘事项）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "key": {"type": "string", "description": "记忆键名，如 家、公司、车牌、偏好"},
                "content": {"type": "string", "description": "记忆具体内容"},
                "category": {"type": "string", "description": "分类，如 address、preference、note"},
            },
            "required": ["key", "content"],
        },
    },
    {
        "name": "get_memory",
        "description": "读取或搜索已保存的长期记忆（如查询用户的家庭地址、公司地址或历史备忘）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "query": {"type": "string", "description": "搜索关键词，留空则返回最近记忆"},
                "category": {"type": "string", "description": "可选分类过滤"},
            },
        },
    },
    {
        "name": "delete_memory",
        "description": "按 key 删除不再需要的长期记忆。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "key": {"type": "string", "description": "要删除的记忆键名"},
            },
            "required": ["key"],
        },
    },
    {
        "name": "get_current_time",
        "description": "获取当前北京时间（用于计算明天、下周等定时提醒的具体日期时间）。",
        "inputSchema": {"type": "object", "properties": {}},
    },
    {
        "name": "send_bark",
        "description": "立即向用户手机发送一条 Bark 推送通知。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "title": {"type": "string", "description": "推送标题"},
                "body": {"type": "string", "description": "推送正文内容"},
                "group": {"type": "string", "description": "分组名，默认 BTQuickLaunch"},
            },
            "required": ["title", "body"],
        },
    },
    {
        "name": "create_reminder",
        "description": "创建云端定时提醒或日程，到点自动通过 Bark 推送到用户手机。可用 delay_minutes（如 10 分钟后）或 trigger_time（北京时间 YYYY-MM-DD HH:MM）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "title": {"type": "string", "description": "提醒标题，如 开会、吃药、续费"},
                "body": {"type": "string", "description": "可选详细说明"},
                "trigger_time": {"type": "string", "description": "北京时间 YYYY-MM-DD HH:MM"},
                "delay_minutes": {"type": "number", "description": "多少分钟后提醒（与 trigger_time 二选一）"},
                "repeat": {"type": "string", "enum": ["none", "daily", "weekly"], "description": "重复周期：none/daily/weekly"},
            },
            "required": ["title"],
        },
    },
    {
        "name": "list_reminders",
        "description": "查看待触发或历史定时提醒列表。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "include_sent": {"type": "boolean", "description": "是否包含已触发的提醒，默认 false"},
            },
        },
    },
    {
        "name": "delete_reminder",
        "description": "按 id 删除或取消指定的定时提醒。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "id": {"type": "integer", "description": "提醒 ID"},
            },
            "required": ["id"],
        },
    },
    {
        "name": "amap_weather",
        "description": "通过高德地图查询指定城市的实时天气及未来3天预报（含今天、明天）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "city": {"type": "string", "description": "城市名或区县名，如 上海、浦东新区、北京"},
            },
            "required": ["city"],
        },
    },
    {
        "name": "amap_poi_search",
        "description": "通过高德地图搜索地点、商户、停车场、加油站、餐厅等 POI 信息。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "keywords": {"type": "string", "description": "搜索关键词，如 虹桥机场、加油站"},
                "city": {"type": "string", "description": "可选城市名限定"},
            },
            "required": ["keywords"],
        },
    },
    {
        "name": "amap_geocode",
        "description": "通过高德地图将中文地址转换为经纬度坐标与行政区信息。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "address": {"type": "string", "description": "结构化地址"},
                "city": {"type": "string", "description": "可选城市名"},
            },
            "required": ["address"],
        },
    },
    {
        "name": "amap_driving_route",
        "description": "通过高德地图规划两点之间的驾车路线，返回距离（公里）、预计耗时（分钟）和过路费。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "origin": {"type": "string", "description": "起点地名或经纬度(lon,lat)"},
                "destination": {"type": "string", "description": "终点地名或经纬度(lon,lat)"},
                "city": {"type": "string", "description": "可选城市名辅助解析地名"},
            },
            "required": ["origin", "destination"],
        },
    },
]

TOOL_HANDLERS = {
    "save_memory": tool_save_memory,
    "get_memory": tool_get_memory,
    "delete_memory": tool_delete_memory,
    "get_current_time": tool_get_current_time,
    "send_bark": tool_send_bark,
    "create_reminder": tool_create_reminder,
    "list_reminders": tool_list_reminders,
    "delete_reminder": tool_delete_reminder,
    "amap_weather": tool_amap_weather,
    "amap_poi_search": tool_amap_poi_search,
    "amap_geocode": tool_amap_geocode,
    "amap_driving_route": tool_amap_driving_route,
}


class McpHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt: str, *args) -> None:
        print(f"[MCP] {self.address_string()} - {fmt % args}", flush=True)

    def _send_json(self, code: int, payload: dict, headers: dict = None) -> None:
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        if headers:
            for k, v in headers.items():
                self.send_header(k, v)
        self.end_headers()
        self.wfile.write(body)

    def _check_auth(self) -> bool:
        if not AUTH_TOKEN:
            return True
        auth = self.headers.get("Authorization", "")
        if auth == f"Bearer {AUTH_TOKEN}":
            return True
        self._send_json(401, {"error": "Unauthorized"})
        return False

    def do_GET(self) -> None:
        if self.path.rstrip("/") == "/health":
            self._send_json(
                200,
                {
                    "status": "ok",
                    "service": "bt-quicklaunch-mcp",
                    "amap_configured": bool(AMAP_API_KEY),
                    "bark_configured": bool(BARK_ENDPOINT),
                    "tools": len(TOOLS),
                },
            )
            return
        self._send_json(405, {"error": "Use POST /mcp for Streamable HTTP JSON-RPC"})

    def do_POST(self) -> None:
        if self.path.split("?")[0].rstrip("/") != "/mcp":
            self._send_json(404, {"error": "Not found"})
            return
        if not self._check_auth():
            return

        length = int(self.headers.get("Content-Length", "0") or "0")
        raw = self.rfile.read(length) if length > 0 else b"{}"
        try:
            req = json.loads(raw.decode("utf-8"))
        except Exception as e:
            self._send_json(400, {"jsonrpc": "2.0", "id": None, "error": {"code": -32700, "message": str(e)}})
            return

        req_id = req.get("id")
        method = req.get("method", "")
        params = req.get("params") or {}
        session_id = self.headers.get("Mcp-Session-Id") or str(uuid.uuid4())

        if method.startswith("notifications/"):
            self.send_response(202)
            self.send_header("Content-Length", "0")
            self.send_header("Mcp-Session-Id", session_id)
            self.end_headers()
            return

        if method == "initialize":
            self._send_json(
                200,
                {
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "result": {
                        "protocolVersion": "2024-11-05",
                        "capabilities": {"tools": {}},
                        "serverInfo": {"name": "bt-quicklaunch-unified-mcp", "version": "1.2.0"},
                    },
                },
                {"Mcp-Session-Id": session_id},
            )
            return

        if method == "tools/list":
            self._send_json(
                200,
                {"jsonrpc": "2.0", "id": req_id, "result": {"tools": TOOLS}},
                {"Mcp-Session-Id": session_id},
            )
            return

        if method == "tools/call":
            name = params.get("name", "")
            args = params.get("arguments") or {}
            handler = TOOL_HANDLERS.get(name)
            if handler is None:
                self._send_json(
                    200,
                    {
                        "jsonrpc": "2.0",
                        "id": req_id,
                        "result": {"content": [{"type": "text", "text": f"未知工具: {name}"}], "isError": True},
                    },
                    {"Mcp-Session-Id": session_id},
                )
                return
            try:
                text = handler(args)
                self._send_json(
                    200,
                    {
                        "jsonrpc": "2.0",
                        "id": req_id,
                        "result": {"content": [{"type": "text", "text": text}], "isError": False},
                    },
                    {"Mcp-Session-Id": session_id},
                )
            except Exception as e:
                self._send_json(
                    200,
                    {
                        "jsonrpc": "2.0",
                        "id": req_id,
                        "result": {"content": [{"type": "text", "text": f"执行失败: {e}"}], "isError": True},
                    },
                    {"Mcp-Session-Id": session_id},
                )
            return

        self._send_json(
            200,
            {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32601, "message": f"Method not found: {method}"}},
            {"Mcp-Session-Id": session_id},
        )


if __name__ == "__main__":
    init_db()
    t = threading.Thread(target=reminder_scheduler_loop, daemon=True)
    t.start()
    srv = ThreadingHTTPServer((HOST, PORT), McpHandler)
    print(
        f"BT-QuickLaunch Unified MCP Server listening on http://{HOST}:{PORT}/mcp "
        f"(amap={bool(AMAP_API_KEY)}, bark={bool(BARK_ENDPOINT)})",
        flush=True,
    )
    srv.serve_forever()
