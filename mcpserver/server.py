#!/usr/bin/env python3
"""
Unified Streamable HTTP MCP Server for BT-QuickLaunch powered by official
Python MCP SDK (MCPServer / FastMCP v2) + Starlette + Uvicorn.

Tools provided:
  - Places: save_place, list_places, delete_place (id, nickname, address, lat, lon)
  - Memory: save_memory, get_memory, delete_memory
  - Reminders & Bark: get_current_time, send_bark, create_reminder, list_reminders, delete_reminder
  - Amap (Gaode): amap_weather, amap_poi_search, amap_geocode, amap_regeo, amap_driving_route
"""

import datetime
import hashlib
import hmac
import json
import math
import os
import re
import sqlite3
import threading
import time
import urllib.parse
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor

import uvicorn
from mcp.server.mcpserver import MCPServer
from starlette.concurrency import run_in_threadpool
from starlette.middleware.base import BaseHTTPMiddleware
from starlette.requests import Request
from starlette.responses import HTMLResponse, JSONResponse

HOST = os.environ.get("MCP_HOST", "0.0.0.0")
PORT = int(os.environ.get("MCP_PORT", "8765"))
AUTH_TOKEN = os.environ.get("MCP_AUTH_TOKEN", "").strip()
AMAP_API_KEY = os.environ.get("AMAP_API_KEY", "").strip()
BARK_ENDPOINT = os.environ.get("BARK_ENDPOINT", "").strip().rstrip("/")
DATA_DIR = os.environ.get("MCP_DATA_DIR", os.path.join(os.path.dirname(__file__), "data"))
DB_PATH = os.path.join(DATA_DIR, "memory.db")
TESLA_MCP_URL = "https://tls-agent.benbenyu.top/mcp"
TESLA_DEFAULT_VIN = os.environ.get("TESLA_DEFAULT_VIN", "").strip()
TESLA_MCP_BEARER_TOKEN = os.environ.get("TESLA_MCP_BEARER_TOKEN", "").strip()


def _transform_lat(x: float, y: float) -> float:
    ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * math.sqrt(abs(x))
    ret += (20.0 * math.sin(6.0 * x * math.pi) + 20.0 * math.sin(2.0 * x * math.pi)) * 2.0 / 3.0
    ret += (20.0 * math.sin(y * math.pi) + 40.0 * math.sin(y / 3.0 * math.pi)) * 2.0 / 3.0
    ret += (160.0 * math.sin(y / 12.0 * math.pi) + 320.0 * math.sin(y * math.pi / 30.0)) * 2.0 / 3.0
    return ret


def _transform_lon(x: float, y: float) -> float:
    ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * math.sqrt(abs(x))
    ret += (20.0 * math.sin(6.0 * x * math.pi) + 20.0 * math.sin(2.0 * x * math.pi)) * 2.0 / 3.0
    ret += (20.0 * math.sin(x * math.pi) + 40.0 * math.sin(x / 3.0 * math.pi)) * 2.0 / 3.0
    ret += (150.0 * math.sin(x / 12.0 * math.pi) + 300.0 * math.sin(x / 30.0 * math.pi)) * 2.0 / 3.0
    return ret


def gcj02_to_wgs84(lon: float, lat: float) -> tuple[float, float]:
    """Convert Amap GCJ-02 (lon, lat) to standard WGS-84 GPS (lon, lat)."""
    if not (72.004 <= lon <= 137.8347 and 0.8293 <= lat <= 55.8271):
        return round(lon, 6), round(lat, 6)
    a = 6378245.0
    ee = 0.00669342162296594323
    dlat = _transform_lat(lon - 105.0, lat - 35.0)
    dlon = _transform_lon(lon - 105.0, lat - 35.0)
    radlat = lat / 180.0 * math.pi
    magic = math.sin(radlat)
    magic = 1 - ee * magic * magic
    sqrtmagic = math.sqrt(magic)
    dlat = (dlat * 180.0) / ((a * (1 - ee)) / (magic * sqrtmagic) * math.pi)
    dlon = (dlon * 180.0) / (a / sqrtmagic * math.cos(radlat) * math.pi)
    return round(lon - dlon, 6), round(lat - dlat, 6)


def wgs84_to_gcj02(lon: float, lat: float) -> tuple[float, float]:
    """Convert standard WGS-84 GPS (lon, lat) to Amap GCJ-02 (lon, lat)."""
    if not (72.004 <= lon <= 137.8347 and 0.8293 <= lat <= 55.8271):
        return round(lon, 6), round(lat, 6)
    a = 6378245.0
    ee = 0.00669342162296594323
    dlat = _transform_lat(lon - 105.0, lat - 35.0)
    dlon = _transform_lon(lon - 105.0, lat - 35.0)
    radlat = lat / 180.0 * math.pi
    magic = math.sin(radlat)
    magic = 1 - ee * magic * magic
    sqrtmagic = math.sqrt(magic)
    dlat = (dlat * 180.0) / ((a * (1 - ee)) / (magic * sqrtmagic) * math.pi)
    dlon = (dlon * 180.0) / (a / sqrtmagic * math.cos(radlat) * math.pi)
    return round(lon + dlon, 6), round(lat + dlat, 6)

TZ_CN = datetime.timezone(datetime.timedelta(hours=8))
DB_LOCK = threading.Lock()


def _open_db() -> sqlite3.Connection:
    conn = sqlite3.connect(DB_PATH, timeout=10)
    conn.execute("PRAGMA busy_timeout=5000")
    return conn


def init_db() -> None:
    os.makedirs(DATA_DIR, exist_ok=True)
    with DB_LOCK:
        conn = _open_db()
        try:
            conn.execute("PRAGMA journal_mode=WAL")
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
            conn.execute(
                """
                CREATE TABLE IF NOT EXISTS places (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    nickname TEXT NOT NULL UNIQUE,
                    address TEXT NOT NULL,
                    lat REAL,
                    lon REAL,
                    wgs_lat REAL,
                    wgs_lon REAL,
                    aliases TEXT NOT NULL DEFAULT '',
                    updated_at INTEGER NOT NULL
                )
                """
            )
            cols = {r[1] for r in conn.execute("PRAGMA table_info(places)").fetchall()}
            if "wgs_lat" not in cols:
                conn.execute("ALTER TABLE places ADD COLUMN wgs_lat REAL")
            if "wgs_lon" not in cols:
                conn.execute("ALTER TABLE places ADD COLUMN wgs_lon REAL")
            conn.execute(
                """
                CREATE TABLE IF NOT EXISTS disabled_tools (
                    name TEXT PRIMARY KEY
                )
                """
            )
            conn.execute(
                """
                CREATE TABLE IF NOT EXISTS tool_logs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    tool_name TEXT NOT NULL,
                    args_json TEXT NOT NULL DEFAULT '{}',
                    status TEXT NOT NULL DEFAULT 'ok',
                    result_preview TEXT NOT NULL DEFAULT '',
                    duration_ms INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                )
                """
            )
            # Migrate legacy home_address if places is empty
            p_cnt = conn.execute("SELECT COUNT(*) FROM places").fetchone()[0]
            if p_cnt == 0:
                leg = conn.execute(
                    "SELECT key, content, updated_at FROM memories WHERE key = 'home_address' OR category = 'address'"
                ).fetchall()
                for k, c, ts in leg:
                    nick = "家" if k == "home_address" else k
                    aliases = "home_address#家里#回家" if k == "home_address" else ""
                    conn.execute(
                        "INSERT OR IGNORE INTO places (nickname, address, lat, lon, aliases, updated_at) VALUES (?, ?, NULL, NULL, ?, ?)",
                        (nick, c, aliases, ts),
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
                conn = _open_db()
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
                    conn = _open_db()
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


# ---- Places (Structured Favorite Addresses) ----

@mcp.tool()
def save_place(
    nickname: str,
    address: str,
    lat: float | None = None,
    lon: float | None = None,
    aliases: str = "",
    coord_type: str = "gcj02",
) -> str:
    """保存或更新一个结构化收藏地点（含编号 id、昵称如“家/公司/停车点”、详细地址和双坐标系经纬度）。coord_type 可传 'gcj02'（高德，默认）或 'wgs84'（手机GPS），服务端会自动双向换算存储。"""
    nick = nickname.strip()
    addr = address.strip()
    al = "#".join(x.strip() for x in re.split(r"[#,，、]+", aliases) if x.strip())
    if not nick or not addr:
        raise ValueError("nickname 和 address 不能为空")
    wgs_lat: float | None = None
    wgs_lon: float | None = None
    if lat is not None and lon is not None and str(coord_type).strip().lower() == "wgs84":
        wgs_lat, wgs_lon = round(float(lat), 6), round(float(lon), 6)
        g_lon, g_lat = wgs84_to_gcj02(wgs_lon, wgs_lat)
        lat, lon = g_lat, g_lon
    if (lat is None or lon is None) and AMAP_API_KEY:
        try:
            resolved = amap_resolve_location(addr)
            parts = resolved.split(",")
            if len(parts) == 2:
                lon = float(parts[0])
                lat = float(parts[1])
        except Exception:
            pass
    if lat is not None and lon is not None and (wgs_lat is None or wgs_lon is None):
        wgs_lon, wgs_lat = gcj02_to_wgs84(lon, lat)
    now = int(time.time())
    with DB_LOCK:
        conn = _open_db()
        try:
            conn.execute(
                """
                INSERT INTO places (nickname, address, lat, lon, wgs_lat, wgs_lon, aliases, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(nickname) DO UPDATE SET
                    address = excluded.address,
                    lat = COALESCE(excluded.lat, places.lat),
                    lon = COALESCE(excluded.lon, places.lon),
                    wgs_lat = COALESCE(excluded.wgs_lat, places.wgs_lat),
                    wgs_lon = COALESCE(excluded.wgs_lon, places.wgs_lon),
                    aliases = CASE WHEN excluded.aliases != '' THEN excluded.aliases ELSE places.aliases END,
                    updated_at = excluded.updated_at
                """,
                (nick, addr, lat, lon, wgs_lat, wgs_lon, al, now),
            )
            conn.commit()
            row = conn.execute(
                "SELECT id, nickname, address, lat, lon, wgs_lat, wgs_lon, aliases FROM places WHERE nickname = ?", (nick,)
            ).fetchone()
        finally:
            conn.close()
    return json.dumps(
        {
            "ok": True,
            "id": row[0],
            "nickname": row[1],
            "address": row[2],
            "lat": row[3],
            "lon": row[4],
            "wgs_lat": row[5],
            "wgs_lon": row[6],
            "aliases": row[7],
        },
        ensure_ascii=False,
    )


@mcp.tool()
def list_places(query: str = "") -> str:
    """列出或搜索结构化收藏地点（返回编号 id、昵称 nickname、详细地址、高德 GCJ-02 lat/lon 及标准 GPS wgs_lat/wgs_lon）。"""
    q = query.strip()
    with DB_LOCK:
        conn = _open_db()
        try:
            if q:
                like = f"%{q}%"
                rows = conn.execute(
                    "SELECT id, nickname, address, lat, lon, wgs_lat, wgs_lon, aliases, updated_at FROM places WHERE nickname LIKE ? OR address LIKE ? OR aliases LIKE ? ORDER BY id ASC LIMIT 50",
                    (like, like, like),
                ).fetchall()
                if not rows:
                    rows = conn.execute(
                        "SELECT id, nickname, address, lat, lon, wgs_lat, wgs_lon, aliases, updated_at FROM places ORDER BY id ASC LIMIT 50"
                    ).fetchall()
            else:
                rows = conn.execute(
                    "SELECT id, nickname, address, lat, lon, wgs_lat, wgs_lon, aliases, updated_at FROM places ORDER BY id ASC LIMIT 50"
                ).fetchall()
        finally:
            conn.close()
    places = [
        {
            "id": r[0],
            "nickname": r[1],
            "address": r[2],
            "lat": r[3],
            "lon": r[4],
            "wgs_lat": r[5],
            "wgs_lon": r[6],
            "aliases": r[7],
            "updated_at": r[8],
        }
        for r in rows
    ]
    return json.dumps({"count": len(places), "places": places}, ensure_ascii=False)


@mcp.tool()
def delete_place(id_or_nickname: str) -> str:
    """按编号 id 或昵称 nickname 删除收藏地点。"""
    val = str(id_or_nickname).strip()
    if not val:
        raise ValueError("id_or_nickname 不能为空")
    with DB_LOCK:
        conn = _open_db()
        try:
            if val.isdigit():
                cur = conn.execute("DELETE FROM places WHERE id = ?", (int(val),))
            else:
                cur = conn.execute("DELETE FROM places WHERE nickname = ?", (val,))
            conn.commit()
            deleted = cur.rowcount
        finally:
            conn.close()
    return json.dumps({"ok": deleted > 0, "deleted": deleted}, ensure_ascii=False)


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
        conn = _open_db()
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
        conn = _open_db()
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
            exact_match = True
            if q and not rows:
                # Fallback to listing recent memories so verb-prefixed queries like "回家" still see "家"
                rows = conn.execute(
                    "SELECT key, content, category, updated_at FROM memories ORDER BY updated_at DESC LIMIT 20"
                ).fetchall()
                exact_match = False
        finally:
            conn.close()
    items = [{"key": r[0], "content": r[1], "category": r[2], "updated_at": r[3]} for r in rows]
    return json.dumps({"count": len(items), "exact_match": exact_match, "memories": items}, ensure_ascii=False)


@mcp.tool()
def delete_memory(key: str) -> str:
    """按 key 删除不再需要的长期记忆。"""
    k = key.strip()
    if not k:
        raise ValueError("key 不能为空")
    with DB_LOCK:
        conn = _open_db()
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
        conn = _open_db()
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
        conn = _open_db()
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
        conn = _open_db()
        try:
            cur = conn.execute("DELETE FROM reminders WHERE id = ?", (int(id),))
            conn.commit()
            deleted = cur.rowcount
        finally:
            conn.close()
    return json.dumps({"ok": deleted > 0, "deleted": deleted, "id": int(id)}, ensure_ascii=False)


# ---- Tesla Car MCP Bridge (Multi-Waypoint GPS Navigation) ----

class _NoTeslaRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args):
        raise RuntimeError("Tesla MCP redirect refused")


def _tesla_rpc(payload: dict, session_id: str | None = None) -> tuple[dict, str | None]:
    headers = {
        "Content-Type": "application/json",
        "Accept": "application/json, text/event-stream",
    }
    if not TESLA_MCP_BEARER_TOKEN:
        raise RuntimeError("Missing Tesla MCP credentials")
    headers["Authorization"] = f"Bearer {TESLA_MCP_BEARER_TOKEN}"
    if session_id:
        headers["Mcp-Session-Id"] = session_id
    req = urllib.request.Request(
        TESLA_MCP_URL,
        data=json.dumps(payload).encode("utf-8"),
        headers=headers,
        method="POST",
    )
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), _NoTeslaRedirect())
    with opener.open(req, timeout=120) as resp:
        new_sid = resp.headers.get("Mcp-Session-Id") or session_id
        raw = resp.read().decode("utf-8").strip()
        if not raw:
            return {}, new_sid
        ct = (resp.headers.get("Content-Type") or "").lower()
        if "text/event-stream" in ct or raw.startswith("event:") or raw.startswith("data:"):
            for line in raw.splitlines():
                if line.startswith("data:"):
                    chunk = line[5:].strip()
                    if chunk and chunk.startswith("{"):
                        obj = json.loads(chunk)
                        if obj.get("id") == payload.get("id") and "id" in obj:
                            return obj, new_sid
            return {}, new_sid
        return json.loads(raw), new_sid


def call_tesla_mcp(tool_name: str, arguments: dict) -> dict:
    init, sid = _tesla_rpc(
        {
            "jsonrpc": "2.0",
            "id": 1,
            "method": "initialize",
            "params": {
                "protocolVersion": "2025-03-26",
                "capabilities": {},
                "clientInfo": {"name": "bt-quicklaunch-bridge", "version": "1.0"},
            },
        }
    )
    if init.get("id") != 1 or "error" in init or not init.get("result"):
        raise RuntimeError("Tesla MCP 初始化失败")
    _tesla_rpc({"jsonrpc": "2.0", "method": "notifications/initialized"}, sid)
    listing, sid = _tesla_rpc({"jsonrpc": "2.0", "id": 2, "method": "tools/list"}, sid)
    allowed = {"tesla_list_vehicles", "tesla_get_vehicle_state", "tesla_get_location",
               "tesla_wake_vehicle", "tesla_navigate_gps", "tesla_navigate_gps_stops"}
    if listing.get("id") != 2 or "error" in listing or tool_name not in allowed or not any(
        t.get("name") == tool_name for t in listing["result"]["tools"]
    ):
        raise RuntimeError("Tesla MCP tool unavailable")
    params = {"name": tool_name, "arguments": {k: v for k, v in arguments.items() if v is not None}}
    resp, _ = _tesla_rpc({"jsonrpc": "2.0", "id": 3, "method": "tools/call", "params": params}, sid)
    res = resp.get("result") or {}
    if resp.get("id") != 3 or "error" in resp or res.get("isError"):
        raise RuntimeError("Tesla MCP 调用失败")
    data = res.get("structuredContent")
    if isinstance(data, dict) and data and TESLA_MCP_BEARER_TOKEN not in json.dumps(data, ensure_ascii=False):
        return data
    raise ValueError("Tesla MCP 返回格式异常")


def _tesla_query(tool, **args):
    try:
        return json.dumps(call_tesla_mcp(tool, args), ensure_ascii=False)
    except Exception:
        return json.dumps({"ok": False, "message": "查询失败，请检查车辆选择及权限。"}, ensure_ascii=False)


@mcp.tool()
def tesla_list_vehicles(page: int = 1) -> str:
    """列出可用车辆和在线状态，不唤醒。多车先请用户确定目标，按 next_page 翻页。"""
    return _tesla_query("tesla_list_vehicles", page=page)


@mcp.tool()
def tesla_vehicle_status(vin: str = "") -> str:
    """查询电量、空调和车锁，数据可能缓存，不主动唤醒。"""
    return _tesla_query("tesla_get_vehicle_state", vin=vin or TESLA_DEFAULT_VIN or None)


@mcp.tool()
def tesla_get_location(vin: str = "") -> str:
    """仅在用户要求时查询车辆位置，不主动唤醒。"""
    return _tesla_query("tesla_get_location", vin=vin or TESLA_DEFAULT_VIN or None)


_TESLA_REASONS = {
    "vehicle_offline_after_wake": "车辆暂时没有唤醒成功，导航尚未下发，请检查车辆网络。",
    "vehicle_offline": "车辆目前离线，请检查车辆状态。",
    "virtual_key_not_paired": "车辆未能验证虚拟钥匙，请检查钥匙配对及授权。",
    "command_rejected": "车辆拒绝了指令。",
    "delivery_unknown": "无法确认指令是否送达，请检查车机，避免重复下发。",
}


def _tesla_command(tool, vin, request_id, **args):
    rid = request_id or uuid.uuid4().hex
    if not re.fullmatch(r"[a-zA-Z0-9_-]{16,128}", rid):
        raise ValueError("请求编号格式错误")
    args.update(vin=vin or TESLA_DEFAULT_VIN or None, request_id=rid)
    try:
        result = call_tesla_mcp(tool, args)
        if not isinstance(result, dict):
            raise ValueError("车辆指令返回格式异常")
    except Exception:
        result = {"status": "unknown"}

    nav = tool != "tesla_wake_vehicle"
    replies = {
        "accepted": "导航指令已被接受，请以车机显示为准。" if nav else "已发送唤醒请求，车辆是否上线请查询状态。",
        "pending": "请等待人工核准，核准后说继续导航。" if nav else "请等待人工核准，核准后说继续唤醒。",
        "approved": "已核准，尚未确认执行。",
        "expired": "请求已过期，需要重新发起。",
        "rejected": "指令未获接受。",
        "unknown": _TESLA_REASONS["delivery_unknown"],
    }
    status = result.get("status")
    if not isinstance(status, str) or status not in replies:
        status = "unknown"
    reason = result.get("reason")
    if reason == "delivery_unknown" or (status == "accepted" and str(reason) in _TESLA_REASONS):
        status = "unknown"
    rows = result.get("stops")
    summary = []
    if isinstance(rows, list):
        for index, row in enumerate(rows, 1):
            state = row.get("status") if isinstance(row, dict) else None
            label = {"accepted": "已接受", "rejected": "被拒绝", "skipped": "未发送"}.get(str(state), "结果未知")
            summary.append(f"第{index}站{label}")
    if status == "accepted" and rows is not None and (
        not isinstance(rows, list) or len(rows) != len(args.get("stops", [None]))
        or any(not isinstance(row, dict) or row.get("status") != "accepted" for row in rows)
    ):
        status = "unknown"
    reply = replies[status]
    if status == "unknown" and reason in ("vehicle_offline", "virtual_key_not_paired"):
        reply = _TESLA_REASONS[reason] + reply
    if status == "rejected":
        reply = _TESLA_REASONS.get(str(reason), reply)
        if reason == "vehicle_offline_after_wake" and not nav:
            reply = "车辆唤醒后仍未上线，请检查车辆网络。"
    if summary and status in ("unknown", "rejected"):
        reply = "，".join(summary) + "。" + reply
    out = {k: result[k] for k in ("vehicle_state", "reason", "stops", "duplicate_of") if k in result}
    # Only expose locally formatted messages to clients. Upstream text is untrusted.
    if result.get("message"):
        out["message"] = reply
    if status in ("pending", "approved") and args["vin"]:
        out["vin"] = args["vin"]
    out.update(status=status, ok=status == "accepted", reply=reply,
               request_id=result.get("duplicate_of") or result.get("request_id") or rid)
    return json.dumps(out, ensure_ascii=False)


@mcp.tool()
def tesla_wake_vehicle(vin: str = "", request_id: str = "") -> str:
    """仅在明确要求单独唤醒时调用。导航已自动唤醒。"""
    return _tesla_command("tesla_wake_vehicle", vin, request_id)


def _tesla_points(stops, order):
    if not 1 <= len(stops) <= 10 or order not in (1, 2, 3) or (len(stops) > 1 and order != 1):
        raise ValueError("站数或导航顺序参数错误")
    points = []
    for stop in stops:
        coord = stop.get("coord_type", "gcj02")
        if coord not in ("gcj02", "wgs84"):
            raise ValueError("请确认坐标来源")
        if "location" in stop:
            if "lat" in stop or "lon" in stop or not isinstance(stop["location"], str):
                raise ValueError("坐标格式冲突")
            try:
                lon, lat = map(float, stop["location"].split(","))
            except ValueError:
                raise ValueError("请按经度、纬度填写坐标") from None
        else:
            lat, lon = stop.get("lat"), stop.get("lon")
        if type(lat) not in (int, float) or type(lon) not in (int, float) or not (
            -90 <= lat <= 90 and -180 <= lon <= 180
        ):
            raise ValueError("经纬度无效")
        points.append(dict(name=str(stop.get("name") or "目的地"), lat=lat, lon=lon, coord_type=coord))
    return points


@mcp.tool()
def tesla_navigate_stops(stops: list[dict], wake_if_asleep: bool = True, vin: str = "",
                         order: int = 1, request_id: str = "", auto_wake: bool | None = None) -> str:
    """确认导航后一次传入1至10站，每站 name、location(经度,纬度)或数值 lat 和 lon、coord_type(高德 gcj02，GPS wgs84)。单站 order 默认1替换，明确前插2或追加3。禁止自动重发。"""
    try:
        points = _tesla_points(stops, order)
    except ValueError as error:
        return json.dumps({"ok": False, "status": "rejected", "reason": "invalid_arguments",
                           "reply": f"{error}，导航未下发。"}, ensure_ascii=False)
    opts = dict(target_coord="wgs84", auto_wake=wake_if_asleep if auto_wake is None else auto_wake)
    if len(points) == 1:
        return _tesla_command("tesla_navigate_gps", vin, request_id, order=order, **points[0], **opts)
    return _tesla_command("tesla_navigate_gps_stops", vin, request_id, stops=points,
                          coord_type=points[0]["coord_type"], **opts)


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


_ADCODE_CACHE: dict[str, str] = {}
_WEATHER_CACHE: dict[str, tuple[float, str]] = {}
_WEATHER_CACHE_TTL_SEC = 300.0
_AMAP_CACHE_LOCK = threading.Lock()


@mcp.tool()
def amap_weather(city: str) -> str:
    """通过高德地图查询指定城市的实时天气及未来3天预报（含今天、明天）。"""
    key = require_amap_key()
    c = city.strip() or "上海"
    now = time.time()
    with _AMAP_CACHE_LOCK:
        cached_weather = _WEATHER_CACHE.get(c)
        if cached_weather and now - cached_weather[0] < _WEATHER_CACHE_TTL_SEC:
            return cached_weather[1]
        adcode = c if c.isdigit() else _ADCODE_CACHE.get(c, "")

    if not adcode:
        dq = urllib.parse.urlencode({"keywords": c, "subdistrict": 0, "key": key})
        ddata = http_get_json(f"https://restapi.amap.com/v3/config/district?{dq}")
        districts = ddata.get("districts") or []
        adcode = districts[0]["adcode"] if (districts and districts[0].get("adcode")) else c
        if adcode and adcode != c:
            with _AMAP_CACHE_LOCK:
                _ADCODE_CACHE[c] = adcode

    q_live = urllib.parse.urlencode({"city": adcode, "extensions": "base", "key": key})
    q_fc = urllib.parse.urlencode({"city": adcode, "extensions": "all", "key": key})
    with ThreadPoolExecutor(max_workers=2) as pool:
        f_live = pool.submit(http_get_json, f"https://restapi.amap.com/v3/weather/weatherInfo?{q_live}")
        f_fc = pool.submit(http_get_json, f"https://restapi.amap.com/v3/weather/weatherInfo?{q_fc}")
        live_data = f_live.result()
        fc_data = f_fc.result()

    lives = live_data.get("lives") or []
    casts = ((fc_data.get("forecasts") or [{}])[0]).get("casts") or []
    result = json.dumps(
        {"city": (lives[0].get("city") if lives else c), "live": lives[0] if lives else None, "forecasts": casts[:3]},
        ensure_ascii=False,
    )
    with _AMAP_CACHE_LOCK:
        _WEATHER_CACHE[c] = (time.time(), result)
    return result


@mcp.tool()
def amap_poi_search(
    keywords: str,
    city: str = "",
    location: str = "",
    radius: int = 5000,
    coord_type: str = "gcj02",
) -> str:
    """通过高德地图搜索地点、商户、停车场、加油站、餐厅等 POI 信息。传 location='经度,纬度' 时自动按距离搜索附近 POI（手机 GPS 坐标需传 coord_type='wgs84'）。"""
    key = require_amap_key()
    kw = keywords.strip()
    if not kw:
        raise ValueError("keywords 不能为空")

    loc_raw = (location or "").strip()
    if loc_raw and "," in loc_raw:
        parts = [x.strip() for x in loc_raw.split(",", 1)]
        lon, lat = float(parts[0]), float(parts[1])
        if (coord_type or "gcj02").strip().lower() == "wgs84":
            lon, lat = wgs84_to_gcj02(lon, lat)
        safe_radius = max(500, min(50000, int(radius or 5000)))
        q = urllib.parse.urlencode(
            {
                "keywords": kw,
                "location": f"{lon:.6f},{lat:.6f}",
                "radius": safe_radius,
                "sortrule": "distance",
                "offset": 5,
                "key": key,
            }
        )
        data = http_get_json(f"https://restapi.amap.com/v3/place/around?{q}")
    else:
        q = urllib.parse.urlencode({"keywords": kw, "city": city.strip(), "offset": 5, "key": key})
        data = http_get_json(f"https://restapi.amap.com/v3/place/text?{q}")

    if data.get("status") != "1":
        raise RuntimeError(f"高德 POI 搜索失败: {data.get('info')}")
    pois = []
    for p in (data.get("pois") or [])[:5]:
        raw_addr = str(p.get("address") or "").strip()
        prefix = ""
        for part in (p.get("pname"), p.get("cityname"), p.get("adname")):
            ps = str(part or "").strip()
            if ps and ps not in prefix and ps not in raw_addr:
                prefix += ps
        full_addr = (prefix + raw_addr) or str(p.get("name") or "")
        item = {
            "name": p.get("name"),
            "address": full_addr,
            "location": p.get("location"),
            "type": p.get("type"),
            "tel": p.get("tel"),
        }
        dist = p.get("distance")
        if dist not in (None, "", []):
            item["distance_m"] = dist
        pois.append(item)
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
def amap_regeo(location: str, coord_type: str = "gcj02") -> str:
    """通过高德地图逆地理编码，将经纬度坐标（lon,lat）解析为当前详细街道地址及附近 POI（用于记住当前位置/停车点）。若传入手机原生 GPS，请设 coord_type='wgs84'，服务端会自动转成 GCJ-02 并同时返回双坐标系。"""
    key = require_amap_key()
    loc = location.strip()
    if not re.match(r"^-?\d+(\.\d+)?,-?\d+(\.\d+)?$", loc):
        raise ValueError("location 格式须为 '经度,纬度'（例如 121.473701,31.230416）")
    parts = loc.split(",")
    lon_v, lat_v = float(parts[0]), float(parts[1])
    if str(coord_type).strip().lower() == "wgs84":
        wgs_lon, wgs_lat = round(lon_v, 6), round(lat_v, 6)
        gcj_lon, gcj_lat = wgs84_to_gcj02(wgs_lon, wgs_lat)
    else:
        gcj_lon, gcj_lat = round(lon_v, 6), round(lat_v, 6)
        wgs_lon, wgs_lat = gcj02_to_wgs84(gcj_lon, gcj_lat)
    gcj_loc = f"{gcj_lon},{gcj_lat}"
    q = urllib.parse.urlencode({"location": gcj_loc, "extensions": "all", "radius": 200, "key": key})
    data = http_get_json(f"https://restapi.amap.com/v3/geocode/regeo?{q}")
    if data.get("status") != "1":
        raise RuntimeError(f"高德逆地理编码失败: {data.get('info')}")
    regeo = data.get("regeocode") or {}
    pois = [
        {"name": p.get("name"), "address": p.get("address"), "location": p.get("location"), "distance": p.get("distance")}
        for p in (regeo.get("pois") or [])[:3]
    ]
    return json.dumps(
        {
            "formatted_address": regeo.get("formatted_address"),
            "location": gcj_loc,
            "gcj02_lat": gcj_lat,
            "gcj02_lon": gcj_lon,
            "wgs84_lat": wgs_lat,
            "wgs84_lon": wgs_lon,
            "nearby_pois": pois,
        },
        ensure_ascii=False,
    )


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
        path = request.url.path.rstrip("/") or "/"
        if AUTH_TOKEN and path not in ("/health", "/"):
            auth_header = request.headers.get("authorization", "")
            if not hmac.compare_digest(auth_header, f"Bearer {AUTH_TOKEN}"):
                return JSONResponse({"error": "Unauthorized"}, status_code=401)
        return await call_next(request)


async def admin_page(request: Request) -> HTMLResponse:
    return HTMLResponse(ADMIN_HTML)


def _query_memories(q: str) -> list:
    with DB_LOCK:
        conn = _open_db()
        try:
            if q:
                like = f"%{q}%"
                rows = conn.execute(
                    "SELECT key, content, category, updated_at FROM memories WHERE key LIKE ? OR content LIKE ? OR category LIKE ? ORDER BY updated_at DESC LIMIT 200",
                    (like, like, like),
                ).fetchall()
            else:
                rows = conn.execute(
                    "SELECT key, content, category, updated_at FROM memories ORDER BY updated_at DESC LIMIT 200"
                ).fetchall()
        finally:
            conn.close()
    return [
        {"key": r[0], "content": r[1], "category": r[2], "updated_at": r[3], "updated_cn": format_cn_time(r[3])}
        for r in rows
    ]


async def api_list_memories(request: Request) -> JSONResponse:
    q = request.query_params.get("q", "").strip()
    items = await run_in_threadpool(_query_memories, q)
    return JSONResponse({"memories": items})


def compute_memories_hash(items: list | dict) -> str:
    canonical = json.dumps(items, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def _build_sync_payload(client_hash: str) -> dict:
    with DB_LOCK:
        conn = _open_db()
        try:
            m_rows = conn.execute(
                "SELECT key, content, category, updated_at FROM memories ORDER BY key ASC LIMIT 200"
            ).fetchall()
            p_rows = conn.execute(
                "SELECT id, nickname, address, lat, lon, wgs_lat, wgs_lon, aliases, updated_at FROM places ORDER BY id ASC LIMIT 100"
            ).fetchall()
            disabled_rows = conn.execute("SELECT name FROM disabled_tools ORDER BY name ASC").fetchall()
        finally:
            conn.close()
    items = [{"key": r[0], "content": r[1], "category": r[2], "updated_at": r[3]} for r in m_rows]
    places = [
        {
            "id": r[0],
            "nickname": r[1],
            "address": r[2],
            "lat": r[3],
            "lon": r[4],
            "wgs_lat": r[5],
            "wgs_lon": r[6],
            "aliases": r[7],
            "updated_at": r[8],
        }
        for r in p_rows
    ]
    disabled = [r[0] for r in disabled_rows]
    srv_hash = compute_memories_hash({"memories": items, "places": places, "disabled_tools": disabled})
    now_ts = int(time.time())
    if client_hash and client_hash == srv_hash:
        return {"changed": False, "hash": srv_hash, "ts": now_ts}
    return {"changed": True, "hash": srv_hash, "ts": now_ts, "memories": items, "places": places, "disabled_tools": disabled}


async def api_sync_memories(request: Request) -> JSONResponse:
    client_hash = request.query_params.get("hash", "").strip()
    payload = await run_in_threadpool(_build_sync_payload, client_hash)
    return JSONResponse(payload)


def _query_places(q: str) -> list:
    with DB_LOCK:
        conn = _open_db()
        try:
            if q:
                like = f"%{q}%"
                rows = conn.execute(
                    "SELECT id, nickname, address, lat, lon, wgs_lat, wgs_lon, aliases, updated_at FROM places WHERE nickname LIKE ? OR address LIKE ? OR aliases LIKE ? ORDER BY id ASC LIMIT 100",
                    (like, like, like),
                ).fetchall()
            else:
                rows = conn.execute(
                    "SELECT id, nickname, address, lat, lon, wgs_lat, wgs_lon, aliases, updated_at FROM places ORDER BY id ASC LIMIT 100"
                ).fetchall()
        finally:
            conn.close()
    return [
        {
            "id": r[0],
            "nickname": r[1],
            "address": r[2],
            "lat": r[3],
            "lon": r[4],
            "wgs_lat": r[5],
            "wgs_lon": r[6],
            "aliases": r[7],
            "updated_at": r[8],
            "updated_cn": format_cn_time(r[8]),
        }
        for r in rows
    ]


async def api_list_places(request: Request) -> JSONResponse:
    q = request.query_params.get("q", "").strip()
    items = await run_in_threadpool(_query_places, q)
    return JSONResponse({"places": items})


async def api_save_place(request: Request) -> JSONResponse:
    try:
        body = await request.json()
        lat = body.get("lat")
        lon = body.get("lon")
        res = await run_in_threadpool(
            lambda: json.loads(
                save_place(
                    nickname=body.get("nickname", ""),
                    address=body.get("address", ""),
                    lat=float(lat) if lat not in (None, "") else None,
                    lon=float(lon) if lon not in (None, "") else None,
                    aliases=body.get("aliases", ""),
                )
            )
        )
        return JSONResponse(res)
    except Exception as e:
        return JSONResponse({"ok": False, "error": str(e)}, status_code=400)


async def api_delete_place(request: Request) -> JSONResponse:
    try:
        body = await request.json()
        res = await run_in_threadpool(
            lambda: json.loads(delete_place(str(body.get("id", "") or body.get("nickname", ""))))
        )
        return JSONResponse(res)
    except Exception as e:
        return JSONResponse({"ok": False, "error": str(e)}, status_code=400)


async def api_save_memory(request: Request) -> JSONResponse:
    try:
        body = await request.json()
        res = await run_in_threadpool(
            lambda: json.loads(save_memory(body.get("key", ""), body.get("content", ""), body.get("category", "address")))
        )
        return JSONResponse(res)
    except Exception as e:
        return JSONResponse({"ok": False, "error": str(e)}, status_code=400)


async def api_delete_memory(request: Request) -> JSONResponse:
    try:
        body = await request.json()
        res = await run_in_threadpool(lambda: json.loads(delete_memory(body.get("key", ""))))
        return JSONResponse(res)
    except Exception as e:
        return JSONResponse({"ok": False, "error": str(e)}, status_code=400)


async def api_list_reminders(request: Request) -> JSONResponse:
    res = await run_in_threadpool(lambda: json.loads(list_reminders(include_sent=True)))
    return JSONResponse(res)


async def api_create_reminder(request: Request) -> JSONResponse:
    try:
        body = await request.json()
        delay = body.get("delay_minutes")
        res = await run_in_threadpool(
            lambda: json.loads(
                create_reminder(
                    title=body.get("title", ""),
                    trigger_time=body.get("trigger_time", ""),
                    delay_minutes=float(delay) if delay not in (None, "") else None,
                    body=body.get("body", ""),
                    repeat=body.get("repeat", "none"),
                )
            )
        )
        return JSONResponse(res)
    except Exception as e:
        return JSONResponse({"ok": False, "error": str(e)}, status_code=400)


async def api_delete_reminder(request: Request) -> JSONResponse:
    try:
        body = await request.json()
        res = await run_in_threadpool(lambda: json.loads(delete_reminder(int(body.get("id", 0)))))
        return JSONResponse(res)
    except Exception as e:
        return JSONResponse({"ok": False, "error": str(e)}, status_code=400)


async def api_test_tool(request: Request) -> JSONResponse:
    try:
        body = await request.json()
        tool = (body.get("tool") or "").strip()
        if tool == "amap_poi_search":
            r = await run_in_threadpool(amap_poi_search, body.get("keywords", ""), body.get("city", ""))
            return JSONResponse({"ok": True, "result": json.loads(r)})
        if tool == "amap_weather":
            r = await run_in_threadpool(amap_weather, body.get("city", "上海"))
            return JSONResponse({"ok": True, "result": json.loads(r)})
        if tool == "amap_regeo":
            r = await run_in_threadpool(amap_regeo, body.get("location", ""))
            return JSONResponse({"ok": True, "result": json.loads(r)})
        if tool == "send_bark":
            r = await run_in_threadpool(send_bark, body.get("title", "测试通知"), body.get("body", "来自 MCP 控制台的测试推送"))
            return JSONResponse({"ok": True, "result": json.loads(r)})
        return JSONResponse({"ok": False, "error": f"不支持的测试工具: {tool}"}, status_code=400)
    except Exception as e:
        return JSONResponse({"ok": False, "error": str(e)}, status_code=400)


def _query_tools() -> list:
    with DB_LOCK:
        conn = _open_db()
        try:
            disabled = {r[0] for r in conn.execute("SELECT name FROM disabled_tools").fetchall()}
        finally:
            conn.close()
    tools = []
    for name, tool_obj in ALL_TOOLS.items():
        desc = getattr(tool_obj, "description", "") or ""
        tools.append({"name": name, "description": desc.strip(), "enabled": name not in disabled})
    return tools


async def api_list_tools(request: Request) -> JSONResponse:
    tools = await run_in_threadpool(_query_tools)
    return JSONResponse({"tools": tools})


def _set_tool_enabled(name: str, enabled: bool) -> None:
    with DB_LOCK:
        conn = _open_db()
        try:
            if enabled:
                conn.execute("DELETE FROM disabled_tools WHERE name = ?", (name,))
            else:
                conn.execute("INSERT OR IGNORE INTO disabled_tools (name) VALUES (?)", (name,))
            conn.commit()
        finally:
            conn.close()
    apply_tool_toggles()


async def api_toggle_tool(request: Request) -> JSONResponse:
    try:
        body = await request.json()
        name = (body.get("name") or "").strip()
        enabled = bool(body.get("enabled", True))
        if name not in ALL_TOOLS:
            return JSONResponse({"ok": False, "error": f"未知工具: {name}"}, status_code=400)
        await run_in_threadpool(_set_tool_enabled, name, enabled)
        return JSONResponse({"ok": True, "name": name, "enabled": enabled})
    except Exception as e:
        return JSONResponse({"ok": False, "error": str(e)}, status_code=400)


def apply_tool_toggles() -> None:
    if not ALL_TOOLS:
        return
    with DB_LOCK:
        conn = _open_db()
        try:
            disabled = {r[0] for r in conn.execute("SELECT name FROM disabled_tools").fetchall()}
        finally:
            conn.close()
    active_names = set(mcp._tool_manager._tools.keys())
    for name, tool_obj in ALL_TOOLS.items():
        if name in disabled and name in active_names:
            try:
                mcp.remove_tool(name)
            except Exception:
                pass
        elif name not in disabled and name not in active_names:
            try:
                mcp.add_tool(tool_obj)
            except Exception:
                pass


def backfill_missing_place_coords() -> None:
    with DB_LOCK:
        conn = _open_db()
        try:
            rows = conn.execute(
                "SELECT id, address, lat, lon, wgs_lat, wgs_lon FROM places WHERE lat IS NULL OR lon IS NULL OR wgs_lat IS NULL OR wgs_lon IS NULL"
            ).fetchall()
        finally:
            conn.close()
    for pid, addr, lat_v, lon_v, w_lat, w_lon in rows:
        try:
            if (lat_v is None or lon_v is None) and AMAP_API_KEY:
                resolved = amap_resolve_location(addr)
                parts = resolved.split(",")
                if len(parts) == 2:
                    lon_v, lat_v = float(parts[0]), float(parts[1])
            if lat_v is not None and lon_v is not None:
                w_lon, w_lat = gcj02_to_wgs84(float(lon_v), float(lat_v))
                with DB_LOCK:
                    conn = _open_db()
                    try:
                        conn.execute(
                            "UPDATE places SET lat = ?, lon = ?, wgs_lat = ?, wgs_lon = ? WHERE id = ?",
                            (lat_v, lon_v, w_lat, w_lon, pid),
                        )
                        conn.commit()
                    finally:
                        conn.close()
        except Exception:
            pass


def _query_logs(q: str) -> list:
    with DB_LOCK:
        conn = _open_db()
        try:
            if q:
                like = f"%{q}%"
                rows = conn.execute(
                    "SELECT id, tool_name, args_json, status, result_preview, duration_ms, created_at FROM tool_logs WHERE tool_name LIKE ? OR args_json LIKE ? OR result_preview LIKE ? ORDER BY id DESC LIMIT 100",
                    (like, like, like),
                ).fetchall()
            else:
                rows = conn.execute(
                    "SELECT id, tool_name, args_json, status, result_preview, duration_ms, created_at FROM tool_logs ORDER BY id DESC LIMIT 100"
                ).fetchall()
        finally:
            conn.close()
    return [
        {
            "id": r[0],
            "tool_name": r[1],
            "args_json": r[2],
            "status": r[3],
            "result_preview": r[4],
            "duration_ms": r[5],
            "created_cn": format_cn_time(r[6]),
        }
        for r in rows
    ]


async def api_list_logs(request: Request) -> JSONResponse:
    q = request.query_params.get("q", "").strip()
    logs = await run_in_threadpool(_query_logs, q)
    return JSONResponse({"logs": logs})


def _clear_logs_db() -> None:
    with DB_LOCK:
        conn = _open_db()
        try:
            conn.execute("DELETE FROM tool_logs")
            conn.commit()
        finally:
            conn.close()


async def api_clear_logs(request: Request) -> JSONResponse:
    await run_in_threadpool(_clear_logs_db)
    return JSONResponse({"ok": True})


def record_tool_log(tool_name: str, arguments: dict | None, status: str, preview: str, duration_ms: int) -> None:
    try:
        args_str = json.dumps(arguments or {}, ensure_ascii=False)
    except Exception:
        args_str = str(arguments or {})
    now_ts = int(time.time())
    with DB_LOCK:
        conn = _open_db()
        try:
            conn.execute(
                "INSERT INTO tool_logs (tool_name, args_json, status, result_preview, duration_ms, created_at) VALUES (?, ?, ?, ?, ?, ?)",
                (tool_name, args_str[:2000], status, preview[:1000], int(duration_ms), now_ts),
            )
            conn.execute("DELETE FROM tool_logs WHERE id NOT IN (SELECT id FROM tool_logs ORDER BY id DESC LIMIT 500)")
            conn.commit()
        finally:
            conn.close()


def _extract_tool_preview(res) -> str:
    if isinstance(res, str):
        return res
    sc = getattr(res, "structured_content", None)
    if isinstance(sc, dict) and "result" in sc:
        return str(sc["result"])
    content = getattr(res, "content", None)
    if isinstance(content, list) and content:
        texts = [getattr(c, "text", None) for c in content if getattr(c, "text", None)]
        if texts:
            return "\n".join(texts)
    return json.dumps(res, ensure_ascii=False, default=str)


def install_tool_call_logger() -> None:
    tm = mcp._tool_manager
    if getattr(tm, "_btql_logged", False):
        return
    orig_call = tm.call_tool

    async def logged_call_tool(name: str, arguments: dict, *args, **kwargs):
        t0 = time.monotonic()
        try:
            res = await orig_call(name, arguments, *args, **kwargs)
            ms = int((time.monotonic() - t0) * 1000)
            await run_in_threadpool(record_tool_log, name, arguments, "ok", _extract_tool_preview(res), ms)
            return res
        except Exception as e:
            ms = int((time.monotonic() - t0) * 1000)
            await run_in_threadpool(record_tool_log, name, arguments, "error", str(e), ms)
            raise

    tm.call_tool = logged_call_tool
    tm._btql_logged = True


ALL_TOOLS: dict = {}


ADMIN_HTML = """<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>BT-QuickLaunch MCP 云端控制台</title>
<link rel="stylesheet" href="https://unpkg.com/leaflet@1.9.4/dist/leaflet.css" />
<script src="https://unpkg.com/leaflet@1.9.4/dist/leaflet.js"></script>
<script src="https://unpkg.com/qrcodejs@1.0.0/qrcode.min.js"></script>
<style>
  :root{--bg:#f5f5f7;--card:#ffffff;--bd:#e5e5ea;--txt:#1c1c1e;--sub:#6e6e73;--acc:#007aff;--ok:#1d7a46;--err:#d70015}
  *{box-sizing:border-box} body{margin:0;background:var(--bg);color:var(--txt);font-family:system-ui,-apple-system,sans-serif;line-height:1.5}
  .wrap{max-width:1020px;margin:0 auto;padding:20px 16px 48px}
  h1{font-size:20px;margin:0 0 6px} .sub{color:var(--sub);font-size:13px;margin-bottom:18px}
  .tabs{display:flex;gap:8px;margin-bottom:16px;flex-wrap:wrap}
  .tab{padding:8px 14px;border-radius:10px;background:var(--card);border:1px solid var(--bd);color:var(--sub);cursor:pointer;font-size:14px}
  .tab.active{background:var(--acc);border-color:var(--acc);color:#fff;font-weight:600}
  .card{background:var(--card);border:1px solid var(--bd);border-radius:14px;padding:16px;margin-bottom:14px;box-shadow:0 1px 3px rgba(0,0,0,.04)}
  .row{display:flex;gap:8px;flex-wrap:wrap;margin-bottom:10px}
  input,select,textarea{background:#f9f9fb;border:1px solid #d1d1d6;color:var(--txt);border-radius:8px;padding:8px 10px;font-size:14px;outline:none}
  input:focus,textarea:focus{border-color:var(--acc);background:#fff}
  button{background:var(--acc);color:#fff;border:0;border-radius:8px;padding:8px 14px;font-size:14px;cursor:pointer;font-weight:500;white-space:nowrap}
  button.sec{background:#e5e5ea;color:var(--txt)} button.del{background:#ffe5e5;color:var(--err)}
  table{width:100%;border-collapse:collapse;font-size:13px}
  th,td{text-align:left;padding:9px 8px;border-bottom:1px solid var(--bd);vertical-align:middle}
  th{color:var(--sub);font-weight:600;white-space:nowrap}
  pre{background:#f9f9fb;border:1px solid var(--bd);color:var(--txt);border-radius:8px;padding:10px;font-size:12px;overflow:auto;max-height:260px;margin:8px 0 0}
  .hide{display:none} .badge{display:inline-block;padding:2px 8px;border-radius:6px;background:#f2f2f7;color:var(--sub);font-size:12px;white-space:nowrap}
  @media (max-width:680px){
    .wrap{padding:12px 12px 40px}
    h1{font-size:18px}
    .tabs{flex-wrap:nowrap;overflow-x:auto;-webkit-overflow-scrolling:touch;padding-bottom:4px}
    .tab{white-space:nowrap;flex:0 0 auto;padding:9px 14px}
    .card{padding:13px}
    input,select,textarea{font-size:16px;min-height:44px;width:100%}
    button{min-height:42px;padding:9px 14px;font-size:14px}
    #poiMap{height:240px!important}
    #qrBox{max-width:100%!important;margin-left:0!important}
    table,thead,tbody,tr,td{display:block;width:100%}
    thead{display:none}
    tbody tr{border:1px solid var(--bd);border-radius:10px;padding:10px 12px;margin-bottom:10px;background:#fafafc}
    tbody td{border:0;padding:4px 0;display:flex;justify-content:space-between;align-items:flex-start;gap:10px;word-break:break-word}
    tbody td::before{content:attr(data-label);color:var(--sub);font-size:12px;flex:0 0 auto;padding-top:2px}
    tbody td:last-child{justify-content:flex-end;padding-top:8px;margin-top:4px;border-top:1px solid var(--bd)}
    tbody td:last-child::before{content:none}
  }
</style>
</head>
<body>
<div class="wrap">
  <div class="row" style="justify-content:space-between;align-items:flex-start;margin-bottom:14px">
    <div>
      <h1>BT-QuickLaunch MCP 云端控制台</h1>
      <div class="sub" style="margin-bottom:0">MCP 端点: <code>/mcp</code> · 健康检查: <code>/health</code> · <span id="healthInfo">检测中...</span></div>
    </div>
    <button type="button" class="sec" onclick="toggleQr()" style="display:flex;align-items:center;gap:6px">📱 扫码访问</button>
  </div>
  <div id="qrBox" class="card hide" style="text-align:center;max-width:300px;margin-left:auto">
    <div style="font-weight:600;margin-bottom:8px">手机扫码访问控制台</div>
    <div id="qrCanvas" style="display:inline-block;padding:8px;background:#fff;border:1px solid var(--bd);border-radius:10px"></div>
    <div style="font-size:12px;color:var(--sub);margin:8px 0;word-break:break-all"><code id="qrUrl"></code></div>
    <div class="row" style="justify-content:center;margin:0">
      <button type="button" class="sec" onclick="copyQrUrl()">复制地址</button>
      <button type="button" class="sec" onclick="toggleQr()">收起</button>
    </div>
  </div>
  <div class="row" id="authRow" style="display:none">
    <input id="tok" type="password" placeholder="输入 MCP_AUTH_TOKEN (若服务端已配置)" style="flex:1;min-width:220px">
    <button onclick="saveTok()">保存 Token</button>
  </div>
  <div class="tabs">
    <div class="tab active" onclick="sw(0,this)">地址库与记忆</div>
    <div class="tab" onclick="sw(1,this)">MCP 工具管理</div>
    <div class="tab" onclick="sw(2,this)">定时提醒</div>
    <div class="tab" onclick="sw(3,this)">调用日志</div>
    <div class="tab" onclick="sw(4,this)">高德 / Bark 测试</div>
  </div>

  <div id="p0">
    <div class="card">
      <div style="font-weight:600;margin-bottom:8px">一键搜索高德 POI 并起昵称存入收藏地点</div>
      <div class="row">
        <input id="poiKw" placeholder="搜索地点，如：虹桥机场 / 新港苑" style="flex:2;min-width:180px">
        <input id="poiCity" placeholder="城市（可选，如：上海）" style="flex:1;min-width:110px">
        <button onclick="searchPoi()">高德搜索</button>
      </div>
      <div class="row" id="mapLayerBar" style="display:none;align-items:center;justify-content:space-between;margin:8px 0 4px">
        <div style="font-size:12px;color:var(--sub)">点击地图或拖动红点可精确选点</div>
        <div class="row" style="margin:0;gap:6px">
          <button type="button" class="sec" id="btnStdMap" onclick="setMapMode('std')" style="padding:4px 10px;font-size:12px">标准地图</button>
          <button type="button" class="sec" id="btnSatMap" onclick="setMapMode('sat')" style="padding:4px 10px;font-size:12px">卫星地图</button>
        </div>
      </div>
      <div id="poiMap" class="hide" style="height:300px;border-radius:10px;margin:4px 0 10px;border:1px solid var(--bd)"></div>
      <div id="pickBar" class="row hide" style="align-items:center;background:#f2f2f7;padding:8px 10px;border-radius:8px;margin-bottom:8px">
        <div style="flex:1;font-size:13px">已选精确坐标：<code id="pickCoordText">-</code> <span style="color:var(--sub)">（可点击地图或拖动红点微调）</span></div>
        <button onclick="savePickedPoint()">用此选点存入收藏</button>
      </div>
      <div id="poiRes"></div>
    </div>
    <div class="card">
      <div style="font-weight:600;margin-bottom:8px">新增 / 编辑收藏地点（保存时自动通过高德解析经纬度，无需手填）</div>
      <div class="row">
        <input id="plNick" placeholder="昵称 (如：家、公司、停车点)" style="flex:1;min-width:130px">
        <input id="plAliases" placeholder="多个别名用 # 隔开，如：家里#回家" style="flex:1;min-width:160px">
      </div>
      <div class="row">
        <input id="plAddr" placeholder="详细地址 (或直接用上方高德搜索选取)" style="flex:1" oninput="document.getElementById('plLat').value='';document.getElementById('plLon').value='';">
        <input id="plLat" type="hidden">
        <input id="plLon" type="hidden">
        <button class="sec" type="button" onclick="openEmptyMap()">地图选点</button>
        <button onclick="savePlace()">保存地点</button>
      </div>
    </div>
    <div class="card">
      <div class="row" style="justify-content:space-between;align-items:center">
        <div style="font-weight:600">收藏地点库</div>
        <div class="row" style="margin:0">
          <input id="plSearch" placeholder="搜昵称/地址..." oninput="loadPlaces()">
          <button class="sec" onclick="loadPlaces()">刷新</button>
        </div>
      </div>
      <table><thead><tr><th>编号</th><th>昵称</th><th>详细地址</th><th>经纬度 (lat, lon)</th><th>更新时间</th><th>操作</th></tr></thead><tbody id="plList"></tbody></table>
    </div>
    <div class="card">
      <div class="row" style="justify-content:space-between;align-items:center">
        <div style="font-weight:600">通用备忘记忆</div>
        <div class="row" style="margin:0">
          <input id="mSearch" placeholder="搜索..." oninput="loadMem()">
          <button class="sec" onclick="loadMem()">刷新</button>
        </div>
      </div>
      <div class="row">
        <input id="mKey" placeholder="Key (如：车牌号)" style="width:150px">
        <input id="mCat" placeholder="分类" value="general" style="width:100px">
        <input id="mVal" placeholder="内容" style="flex:1">
        <button onclick="saveMem()">保存记忆</button>
      </div>
      <table><thead><tr><th>名称 (Key)</th><th>分类</th><th>内容</th><th>更新时间</th><th>操作</th></tr></thead><tbody id="mList"></tbody></table>
    </div>
  </div>

  <div id="p1" class="hide">
    <div class="card">
      <div class="row" style="justify-content:space-between;align-items:center">
        <div>
          <div style="font-weight:600">云端 MCP Tools 列表与开关</div>
          <div style="font-size:12px;color:var(--sub)">停用的工具不会在 <code>tools/list</code> 中暴露给大模型，立即生效</div>
        </div>
        <button class="sec" onclick="loadTools()">刷新</button>
      </div>
      <table><thead><tr><th>工具名 (Tool)</th><th>说明</th><th>状态</th><th>操作</th></tr></thead><tbody id="toolList"></tbody></table>
    </div>
  </div>

  <div id="p2" class="hide">
    <div class="card">
      <div style="font-weight:600;margin-bottom:8px">新建云端 Bark 定时提醒</div>
      <div class="row">
        <input id="rTitle" placeholder="提醒标题" style="flex:2;min-width:160px">
        <input id="rTime" placeholder="北京时间 YYYY-MM-DD HH:MM" style="flex:1;min-width:170px">
        <input id="rDelay" type="number" placeholder="或几分钟后" style="width:110px">
        <select id="rRep"><option value="none">不重复</option><option value="daily">每天</option><option value="weekly">每周</option></select>
        <button onclick="addRem()">创建</button>
      </div>
    </div>
    <div class="card">
      <div class="row" style="justify-content:space-between;align-items:center">
        <div style="font-weight:600">提醒列表</div>
        <button class="sec" onclick="loadRem()">刷新</button>
      </div>
      <table><thead><tr><th>ID</th><th>标题</th><th>触发时间</th><th>重复</th><th>状态</th><th>操作</th></tr></thead><tbody id="rList"></tbody></table>
    </div>
  </div>

  <div id="p3" class="hide">
    <div class="card">
      <div class="row" style="justify-content:space-between;align-items:center">
        <div>
          <div style="font-weight:600">MCP 工具调用日志</div>
          <div style="font-size:12px;color:var(--sub)">记录每次大模型调用 MCP 工具的时间、参数、耗时与返回摘要（保留最近 500 条）</div>
        </div>
        <div class="row" style="margin:0">
          <input id="logSearch" placeholder="搜工具名/参数..." oninput="loadLogs()">
          <button class="sec" onclick="loadLogs()">刷新</button>
          <button class="del" onclick="clearLogs()">清空</button>
        </div>
      </div>
      <table><thead><tr><th>时间</th><th>工具名</th><th>请求参数</th><th>状态 / 耗时</th><th>返回摘要</th></tr></thead><tbody id="logList"></tbody></table>
    </div>
  </div>

  <div id="p4" class="hide">
    <div class="card">
      <div style="font-weight:600;margin-bottom:8px">在线连通性与工具测试</div>
      <div class="row">
        <input id="tCity" value="上海" placeholder="天气城市" style="width:130px">
        <button onclick="runTest('amap_weather',{city:v('tCity')})">测高德天气</button>
        <input id="tLoc" value="121.473701,31.230416" placeholder="经度,纬度" style="width:190px">
        <button onclick="runTest('amap_regeo',{location:v('tLoc')})">测逆地理编码</button>
        <button class="sec" onclick="runTest('send_bark',{title:'MCP 控制台测试',body:'Bark 推送通道正常'})">测 Bark 推送</button>
      </div>
      <pre id="tOut">点击上方按钮查看实时返回结果...</pre>
    </div>
  </div>
</div>
<script>
const v=id=>document.getElementById(id).value.trim();
const hdr=()=>{const t=localStorage.getItem('mcp_tok')||'';return t?{'Authorization':'Bearer '+t,'Content-Type':'application/json'}:{'Content-Type':'application/json'}};
function saveTok(){localStorage.setItem('mcp_tok',v('tok'));document.getElementById('authRow').style.display='none';loadPlaces();loadMem();loadRem();}
async function req(u,opt={}){opt.headers=hdr();const r=await fetch(u,opt);if(r.status===401){document.getElementById('authRow').style.display='flex';throw new Error('需要鉴权 Token');}return r.json();}
function sw(i,el){[0,1,2,3,4].forEach(k=>document.getElementById('p'+k).classList.toggle('hide',k!==i));document.querySelectorAll('.tab').forEach(t=>t.classList.remove('active'));el.classList.add('active');if(i===1)loadTools();if(i===2)loadRem();if(i===3)loadLogs();}
async function loadLogs(){try{const d=await req('/api/logs?q='+encodeURIComponent(v('logSearch')));document.getElementById('logList').innerHTML=(d.logs||[]).map(l=>`<tr><td data-label="时间" style="white-space:nowrap">${esc(l.created_cn)}</td><td data-label="工具名"><code>${esc(l.tool_name)}</code></td><td data-label="请求参数"><code style="font-size:12px;word-break:break-all">${esc(l.args_json)}</code></td><td data-label="状态/耗时"><span class="badge" style="color:${l.status==='ok'?'var(--ok)':'var(--err)'}">${l.status==='ok'?'成功':'失败'} · ${l.duration_ms}ms</span></td><td data-label="返回摘要" style="font-size:12px;color:var(--sub);word-break:break-all">${esc(l.result_preview)}</td></tr>`).join('')||'<tr><td colspan="5" style="color:var(--sub)">暂无调用日志</td></tr>';}catch(e){}}
async function clearLogs(){if(!confirm('确定清空全部调用日志？'))return;await req('/api/logs',{method:'DELETE'});loadLogs();}
async function loadTools(){try{const d=await req('/api/tools');document.getElementById('toolList').innerHTML=(d.tools||[]).map(t=>`<tr><td data-label="工具名"><code>${esc(t.name)}</code></td><td data-label="说明" style="font-size:12px;color:var(--sub)">${esc(t.description)}</td><td data-label="状态"><span class="badge" style="color:${t.enabled?'var(--ok)':'var(--err)'}">${t.enabled?'已启用':'已停用'}</span></td><td><button class="${t.enabled?'del':''}" onclick="toggleTool('${esc(t.name)}',${!t.enabled})">${t.enabled?'停用':'启用'}</button></td></tr>`).join('');}catch(e){}}
async function toggleTool(name,enabled){const d=await req('/api/tools/toggle',{method:'POST',body:JSON.stringify({name,enabled})});if(!d.ok)return alert(d.error||'操作失败');loadTools();}
async function loadHealth(){try{const h=await (await fetch('/health')).json();document.getElementById('healthInfo').textContent=`运行正常 · 高德:${h.amap_configured?'已配置':'未配置'} · Bark:${h.bark_configured?'已配置':'未配置'}`;}catch(e){document.getElementById('healthInfo').textContent='连接失败';}}
let placesCache=[],memCache=[],poiCache=[];
async function loadPlaces(){try{const d=await req('/api/places?q='+encodeURIComponent(v('plSearch')));placesCache=d.places||[];document.getElementById('plList').innerHTML=placesCache.map((p,idx)=>`<tr><td data-label="编号"><span class="badge">#${p.id}</span></td><td data-label="昵称"><div><b>${esc(p.nickname)}</b>${p.aliases?`<div style="font-size:11px;color:var(--sub)">${esc(p.aliases)}</div>`:''}</div></td><td data-label="详细地址">${esc(p.address)}</td><td data-label="经纬度"><div><code>GCJ: ${(p.lat!=null&&p.lon!=null)?`${p.lat}, ${p.lon}`:'未补全'}</code></div><div style="font-size:11px;color:var(--sub)"><code>GPS: ${(p.wgs_lat!=null&&p.wgs_lon!=null)?`${p.wgs_lat}, ${p.wgs_lon}`:'-'}</code></div></td><td data-label="更新时间">${esc(p.updated_cn)}</td><td><button class="sec" onclick="fillPlaceByIdx(${idx})">编辑</button> <button class="del" onclick="delPlace(${Number(p.id)})">删除</button></td></tr>`).join('')||'<tr><td colspan="6" style="color:var(--sub)">暂无收藏地点</td></tr>';}catch(e){}}
function fillPlaceByIdx(i){const p=placesCache[i];if(p)fillPlace(p);}
function fillPlace(p){document.getElementById('plNick').value=p.nickname||'';document.getElementById('plAliases').value=p.aliases||'';document.getElementById('plAddr').value=p.address||'';document.getElementById('plLat').value=p.lat??'';document.getElementById('plLon').value=p.lon??'';}
async function savePlace(){const d=await req('/api/places',{method:'POST',body:JSON.stringify({nickname:v('plNick'),aliases:v('plAliases'),address:v('plAddr'),lat:v('plLat'),lon:v('plLon')})});if(!d.ok)return alert(d.error||'保存失败');['plNick','plAliases','plAddr','plLat','plLon'].forEach(id=>document.getElementById(id).value='');pickedPoint=null;document.getElementById('pickBar').classList.add('hide');loadPlaces();}
async function delPlace(id){if(!confirm('确定删除编号 #'+id+' ?'))return;await req('/api/places',{method:'DELETE',body:JSON.stringify({id})});loadPlaces();}
async function loadMem(){try{const d=await req('/api/memories?q='+encodeURIComponent(v('mSearch')));memCache=d.memories||[];document.getElementById('mList').innerHTML=memCache.map((m,idx)=>`<tr><td data-label="名称"><b>${esc(m.key)}</b></td><td data-label="分类"><span class="badge">${esc(m.category)}</span></td><td data-label="内容">${esc(m.content)}</td><td data-label="更新时间">${esc(m.updated_cn)}</td><td><button class="sec" onclick="fillMemByIdx(${idx})">编辑</button> <button class="del" onclick="delMemByIdx(${idx})">删除</button></td></tr>`).join('')||'<tr><td colspan="5" style="color:var(--sub)">暂无记录</td></tr>';}catch(e){document.getElementById('mList').innerHTML=`<tr><td colspan="5" style="color:var(--err)">${esc(e.message)}</td></tr>`;}}
function fillMemByIdx(i){const m=memCache[i];if(m)fillMem(m);}
function delMemByIdx(i){const m=memCache[i];if(m)delMem(m.key);}
function fillMem(m){document.getElementById('mKey').value=m.key;document.getElementById('mCat').value=m.category;document.getElementById('mVal').value=m.content;}
async function saveMem(){const d=await req('/api/memories',{method:'POST',body:JSON.stringify({key:v('mKey'),category:v('mCat')||'general',content:v('mVal')})});if(!d.ok)return alert(d.error||'保存失败');document.getElementById('mKey').value='';document.getElementById('mVal').value='';loadMem();}
async function delMem(k){if(!confirm('确定删除 '+k+' ?'))return;await req('/api/memories',{method:'DELETE',body:JSON.stringify({key:k})});loadMem();}
let poiMapObj=null,poiMarkers=[],pickMarker=null,pickedPoint=null,stdLayer=null,satLayer=null,satLabelLayer=null,mapMode='std';
function setMapMode(mode){
  mapMode=mode;
  if(poiMapObj&&stdLayer&&satLayer&&satLabelLayer){
    if(mode==='sat'){
      if(poiMapObj.hasLayer(stdLayer))poiMapObj.removeLayer(stdLayer);
      if(!poiMapObj.hasLayer(satLayer))satLayer.addTo(poiMapObj);
      if(!poiMapObj.hasLayer(satLabelLayer))satLabelLayer.addTo(poiMapObj);
    }else{
      if(poiMapObj.hasLayer(satLayer))poiMapObj.removeLayer(satLayer);
      if(poiMapObj.hasLayer(satLabelLayer))poiMapObj.removeLayer(satLabelLayer);
      if(!poiMapObj.hasLayer(stdLayer))stdLayer.addTo(poiMapObj);
    }
  }
  const b1=document.getElementById('btnStdMap'),b2=document.getElementById('btnSatMap');
  if(b1&&b2){b1.className=mode==='std'?'':'sec';b2.className=mode==='sat'?'':'sec';}
}
function ensureMap(centerLat,centerLon,zoom){
  const box=document.getElementById('poiMap');
  box.classList.remove('hide');
  document.getElementById('mapLayerBar').style.display='flex';
  if(!window.L){box.innerHTML='<div style="padding:16px;color:var(--sub)">地图脚本加载中或不可用</div>';return false;}
  if(!poiMapObj){
    poiMapObj=L.map('poiMap').setView([centerLat||31.230416,centerLon||121.473701],zoom||13);
    stdLayer=L.tileLayer('https://webrd02.is.autonavi.com/appmaptile?lang=zh_cn&size=1&scale=1&style=8&x={x}&y={y}&z={z}',{maxZoom:18,attribution:'高德标准地图'});
    satLayer=L.tileLayer('https://webst02.is.autonavi.com/appmaptile?style=6&x={x}&y={y}&z={z}',{maxZoom:18,attribution:'高德卫星地图'});
    satLabelLayer=L.tileLayer('https://webst02.is.autonavi.com/appmaptile?style=8&x={x}&y={y}&z={z}',{maxZoom:18});
    stdLayer.addTo(poiMapObj);
    setMapMode(mapMode);
    poiMapObj.on('click',e=>setPickedPoint(e.latlng.lat,e.latlng.lng,true));
  }
  return true;
}
function openEmptyMap(){
  const lat=parseFloat(v('plLat'))||31.230416, lon=parseFloat(v('plLon'))||121.473701;
  if(!ensureMap(lat,lon,14))return;
  setTimeout(()=>{poiMapObj.invalidateSize();poiMapObj.setView([lat,lon],14);setPickedPoint(lat,lon,false);},60);
}
async function setPickedPoint(lat,lon,regeo){
  const rLat=Number(lat.toFixed(6)), rLon=Number(lon.toFixed(6));
  pickedPoint={lat:rLat,lon:rLon};
  document.getElementById('plLat').value=rLat;
  document.getElementById('plLon').value=rLon;
  document.getElementById('pickCoordText').textContent=`${rLat}, ${rLon}`;
  document.getElementById('pickBar').classList.remove('hide');
  if(poiMapObj&&window.L){
    if(!pickMarker){
      const redIcon=L.divIcon({className:'',html:'<div style="width:18px;height:18px;border-radius:50%;background:#ff3b30;border:3px solid #fff;box-shadow:0 2px 6px rgba(0,0,0,.35)"></div>',iconSize:[18,18],iconAnchor:[9,9]});
      pickMarker=L.marker([rLat,rLon],{draggable:true,icon:redIcon,zIndexOffset:1000}).addTo(poiMapObj);
      pickMarker.on('dragend',()=>{const p=pickMarker.getLatLng();setPickedPoint(p.lat,p.lng,true);});
    }else{
      pickMarker.setLatLng([rLat,rLon]);
    }
    pickMarker.bindPopup(`<b>精确选点</b><br><code>${rLat}, ${rLon}</code><br><button style="margin-top:6px;padding:4px 10px;font-size:12px" onclick="savePickedPoint()">用此选点存入收藏</button>`).openPopup();
  }
  if(regeo){
    try{
      const d=await req('/api/test',{method:'POST',body:JSON.stringify({tool:'amap_regeo',location:`${rLon},${rLat}`})});
      if(d.ok&&d.result&&d.result.formatted_address){
        document.getElementById('plAddr').value=d.result.formatted_address;
      }
    }catch(e){}
  }
}
function savePickedPoint(){
  if(!pickedPoint)return alert('请先在地图上点击选点');
  const defName=v('plNick')||'新地点';
  const name=prompt('请给这个精确选点起个昵称（如：家、公司、东门、停车点）',defName);
  if(!name)return;
  document.getElementById('plNick').value=name.trim();
  if(!v('plAddr'))document.getElementById('plAddr').value=`自选坐标 (${pickedPoint.lat}, ${pickedPoint.lon})`;
  savePlace();
}
function renderPoiMap(ps){
  const pts=ps.map((p,idx)=>{const a=(p.location||'').split(',').map(Number);return (a.length===2&&!isNaN(a[0])&&!isNaN(a[1]))?{p,idx,lon:a[0],lat:a[1]}:null;}).filter(Boolean);
  if(!pts.length){document.getElementById('poiMap').classList.add('hide');return;}
  if(!ensureMap(pts[0].lat,pts[0].lon,15))return;
  poiMarkers.forEach(m=>poiMapObj.removeLayer(m));
  poiMarkers=[];
  const bounds=[];
  pts.forEach(({p,idx,lat,lon})=>{
    const m=L.marker([lat,lon]).addTo(poiMapObj);
    m.on('click',()=>{
      document.getElementById('plAddr').value=p.address||p.name||'';
      setPickedPoint(lat,lon,false);
    });
    m.bindPopup(`<b>${idx+1}. ${esc(p.name)}</b><br><span style="font-size:12px">${esc(p.address)}</span><br><button style="margin-top:6px;padding:4px 10px;font-size:12px" onclick="pickPoiByIdx(${idx})">直接存入</button>`);
    poiMarkers.push(m);
    bounds.push([lat,lon]);
  });
  setTimeout(()=>{poiMapObj.invalidateSize();if(bounds.length===1){poiMapObj.setView(bounds[0],15);}else{poiMapObj.fitBounds(bounds,{padding:[30,30]});}setPickedPoint(pts[0].lat,pts[0].lon,false);document.getElementById('plAddr').value=pts[0].p.address||pts[0].p.name||'';},60);
}
function focusPoi(i){if(poiMapObj&&poiMarkers[i]){const ll=poiMarkers[i].getLatLng();poiMapObj.setView(ll,16);setPickedPoint(ll.lat,ll.lng,false);}}
async function searchPoi(){const el=document.getElementById('poiRes');el.innerHTML='搜索中...';try{const d=await req('/api/test',{method:'POST',body:JSON.stringify({tool:'amap_poi_search',keywords:v('poiKw'),city:v('poiCity')})});if(!d.ok)return el.innerHTML=esc(d.error);const ps=d.result.pois||[];poiCache=ps;renderPoiMap(ps);el.innerHTML=ps.map((p,idx)=>`<div class="row" style="align-items:center;border-top:1px solid var(--bd);padding-top:8px"><div style="flex:1;cursor:pointer" onclick="focusPoi(${idx})"><b>${idx+1}. ${esc(p.name)}</b><div style="font-size:12px;color:var(--sub)">${esc(p.address)} · <code>${esc(p.location)}</code></div></div><button class="sec" onclick="focusPoi(${idx})">定位微调</button><button onclick="pickPoiByIdx(${idx})">起昵称存入收藏</button></div>`).join('')||'未找到结果';}catch(e){el.innerHTML=esc(e.message);}}
function pickPoiByIdx(i){const p=poiCache[i];if(p)pickPoi(p);}
function pickPoi(p){const name=prompt('请给这个收藏地点起个昵称（如：家、公司、爸爸家、停车点）',v('plNick')||p.name||'新地点');if(!name)return;const parts=(p.location||'').split(',');document.getElementById('plNick').value=name.trim();document.getElementById('plAddr').value=p.address||p.name||'';document.getElementById('plLon').value=parts[0]||'';document.getElementById('plLat').value=parts[1]||'';savePlace();}
async function loadRem(){try{const d=await req('/api/reminders');document.getElementById('rList').innerHTML=(d.reminders||[]).map(r=>`<tr><td data-label="ID">${r.id}</td><td data-label="标题">${esc(r.title)}</td><td data-label="触发时间">${esc(r.trigger_at_cn)}</td><td data-label="重复">${esc(r.repeat)}</td><td data-label="状态">${r.sent?'已发送':'待触发'}</td><td><button class="del" onclick="delRem(${r.id})">删除</button></td></tr>`).join('')||'<tr><td colspan="6" style="color:var(--sub)">暂无提醒</td></tr>';}catch(e){}}
async function addRem(){const d=await req('/api/reminders',{method:'POST',body:JSON.stringify({title:v('rTitle'),trigger_time:v('rTime'),delay_minutes:v('rDelay'),repeat:v('rRep')})});if(!d.ok)return alert(d.error||'创建失败');document.getElementById('rTitle').value='';loadRem();}
async function delRem(id){await req('/api/reminders',{method:'DELETE',body:JSON.stringify({id})});loadRem();}
async function runTest(tool,args){document.getElementById('tOut').textContent='请求中...';try{const d=await req('/api/test',{method:'POST',body:JSON.stringify(Object.assign({tool},args))});document.getElementById('tOut').textContent=JSON.stringify(d,null,2);}catch(e){document.getElementById('tOut').textContent=e.message;}}
function esc(s){return String(s??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));}
let qrBuilt=false;
function toggleQr(){
  const box=document.getElementById('qrBox');
  const show=box.classList.contains('hide');
  box.classList.toggle('hide',!show);
  if(show&&!qrBuilt){
    const url=window.location.origin+'/';
    document.getElementById('qrUrl').textContent=url;
    if(window.QRCode){new QRCode(document.getElementById('qrCanvas'),{text:url,width:168,height:168,colorDark:'#1c1c1e',colorLight:'#ffffff'});}
    else{document.getElementById('qrCanvas').textContent='二维码库加载失败，请直接复制下方地址';}
    qrBuilt=true;
  }
}
function copyQrUrl(){const u=window.location.origin+'/';if(navigator.clipboard)navigator.clipboard.writeText(u);alert('已复制: '+u);}
loadHealth();loadPlaces();loadMem();
</script>
</body>
</html>"""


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
    app.add_route("/", admin_page, methods=["GET"])
    app.add_route("/health", health_endpoint, methods=["GET"])
    app.add_route("/api/tools", api_list_tools, methods=["GET"])
    app.add_route("/api/tools/toggle", api_toggle_tool, methods=["POST"])
    app.add_route("/api/logs", api_list_logs, methods=["GET"])
    app.add_route("/api/logs", api_clear_logs, methods=["DELETE"])
    app.add_route("/api/places", api_list_places, methods=["GET"])
    app.add_route("/api/places", api_save_place, methods=["POST"])
    app.add_route("/api/places", api_delete_place, methods=["DELETE"])
    app.add_route("/api/memories", api_list_memories, methods=["GET"])
    app.add_route("/api/memories/sync", api_sync_memories, methods=["GET"])
    app.add_route("/api/memories", api_save_memory, methods=["POST"])
    app.add_route("/api/memories", api_delete_memory, methods=["DELETE"])
    app.add_route("/api/reminders", api_list_reminders, methods=["GET"])
    app.add_route("/api/reminders", api_create_reminder, methods=["POST"])
    app.add_route("/api/reminders", api_delete_reminder, methods=["DELETE"])
    app.add_route("/api/test", api_test_tool, methods=["POST"])
    if AUTH_TOKEN:
        app.add_middleware(BearerAuthMiddleware)
    return app


if __name__ == "__main__":
    ALL_TOOLS.update(mcp._tool_manager._tools)
    init_db()
    install_tool_call_logger()
    apply_tool_toggles()
    threading.Thread(target=backfill_missing_place_coords, daemon=True).start()
    threading.Thread(target=reminder_scheduler_loop, daemon=True).start()
    print(
        f"BT-QuickLaunch Official MCP Server (MCPServer + Uvicorn) listening on http://{HOST}:{PORT}/mcp "
        f"(amap={bool(AMAP_API_KEY)}, bark={bool(BARK_ENDPOINT)})",
        flush=True,
    )
    uvicorn.run(build_app(), host=HOST, port=PORT, log_level="info")
