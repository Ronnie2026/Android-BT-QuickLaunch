"""Loopback integration. Run with upstream Python -I -B and pass HH Python, Java and classpath."""
import ast
from contextlib import ExitStack
import json
import os
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import threading
import time
from unittest.mock import AsyncMock, MagicMock

import uvicorn

HERE = Path(__file__).resolve().parent
HOST = "127.0.0.1"


def listener():
    sock = socket.socket()
    sock.bind((HOST, 0))
    return sock


def hh():
    # Exclude the credential loader before executing the actual server module.
    path = HERE / "server.py"
    tree = ast.parse(path.read_bytes())
    loader, = [n for n in tree.body if isinstance(n, ast.FunctionDef) and n.name == "_load_tesla_token"]
    loader.body = [ast.Return(ast.Constant(""))]
    module = {"__name__": "hh_loopback", "__file__": str(path)}
    exec(compile(ast.fix_missing_locations(tree), str(path), "exec"), module)
    assert module["TESLA_MCP_URL"] == os.environ["TESLA_MCP_URL"]
    module["ALL_TOOLS"].update(module["mcp"]._tool_manager._tools)
    for step in ("init_db", "install_tool_call_logger", "apply_tool_toggles"):
        module[step]()
    with listener() as sock:
        server = uvicorn.Server(uvicorn.Config(module["build_app"](), log_level="error"))
        print(sock.getsockname()[1], flush=True)
        server.run(sockets=[sock])


def run(stack, root, python, java, cp):
    sys.path.insert(0, str(HERE.parents[1] / "python-tesla-fleet-api-cn"))
    if os.name == "nt":
        # Upstream Store needs POSIX permissions and flock. Only mock persistence.
        import types

        class MemoryStore:
            def __init__(self, root):
                self.data = {}
                self.mutex = threading.Lock()

            def lock(self, name):
                return self.mutex

            def read(self, name):
                return json.loads(self.data.get(name, "{}"))

            def write(self, name, value):
                self.data[name] = json.dumps(value)

        storage = types.ModuleType("mcp_server.storage")
        storage.Store = MemoryStore
        sys.modules[storage.__name__] = storage
    from mcp_server.commands import CommandJournal
    from mcp_server.config import Config, READ_TOOLS, WRITE_TOOLS
    from mcp_server.server import create_server
    from mcp_server.service import TeslaService
    from mcp_server.storage import Store

    vin = "5YJ00000000000001"
    sock = stack.enter_context(listener())
    port = sock.getsockname()[1]
    cfg = Config(client_id="simulation", vins=frozenset({vin}), state_dir=root,
                 tools=READ_TOOLS | WRITE_TOOLS, enable_commands=True,
                 private_key=root / "mock-only", port=port, auto_approve=True)
    api = MagicMock()
    car = MagicMock()
    api.vehicles.createFleet.return_value = api.vehicles.createSigned.return_value = car
    car.list = AsyncMock(return_value={"response": [{"vin": vin, "state": "online"}]})
    car.vehicle_data = AsyncMock(return_value={"response": {
        "charge_state": {"battery_level": 72}, "vehicle_state": {"locked": True},
        "drive_state": {"latitude": 31.2, "longitude": 121.4}}})
    car.wake_up = AsyncMock(return_value={"response": {"state": "online"}})
    send = car.navigation_gps_destination_request = AsyncMock(return_value={"result": True})
    journal = CommandJournal(Store(root), auto_approve=True)
    service = TeslaService(api, cfg, journal)
    app = create_server(cfg, service).streamable_http_app()
    server = uvicorn.Server(uvicorn.Config(app, log_level="error"))
    worker = threading.Thread(target=server.run, kwargs={"sockets": [sock]}, daemon=True)
    worker.start()
    stack.callback(worker.join, 4)
    stack.callback(setattr, server, "should_exit", True)
    env = {k: os.environ[k] for k in ("SystemRoot", "TEMP", "TMP", "PATH") if k in os.environ}
    env.update(MCP_DATA_DIR=str(root / "hh"), TESLA_MCP_URL=f"http://{HOST}:{port}/mcp")

    def start(command):
        proc = stack.enter_context(subprocess.Popen(command, env=env, stdin=subprocess.PIPE,
            stdout=subprocess.PIPE, text=True, encoding="utf8"))
        stack.callback(proc.kill)
        return proc

    bridge = start([python, "-I", "-B", __file__, "hh"])
    hp = int(bridge.stdout.readline())
    for _ in range(150):
        with socket.socket() as probe:
            if not probe.connect_ex((HOST, hp)) and server.started:
                break
        time.sleep(.1)
    else:
        raise RuntimeError("Loopback startup failed")
    client = start([java, "-Dfile.encoding=UTF-8", "-cp", cp,
                    "com.benbenyu.btquicklaunch.TeslaLoopback", str(hp)])
    nav = "tesla_navigate_stops"

    def call(tool, voice=False, **args):
        client.stdin.write(json.dumps(dict(tool=tool, args=args, voice=voice)) + "\n")
        client.stdin.flush()
        return json.loads(client.stdout.readline())

    tools = call("list")
    assert len(tools) == 21 and nav in tools, len(tools)
    print("PASS discovery", len(tools))
    assert call("tesla_list_vehicles")["response"][0]["state"] == "online"
    assert call("tesla_vehicle_status")["response"]["charge_state"]["battery_level"] == 72
    assert call("tesla_get_location")["response"]["latitude"] == 31.2
    assert not car.wake_up.called
    assert call("tesla_wake_vehicle")["status"] == "accepted"
    print("PASS reads and explicit wake")
    a = dict(location="121.4,31.2", name="A")
    b = dict(lat=30.7, lon=120.5, name="B", coord_type="wgs84")
    c = dict(b, name="C", lat=30.8)
    one = call(nav, True, stops=[a])
    assert one["dispatched"], one
    assert send.await_args.args[0] != 31.2 and send.await_args.args[-1] == 1
    for order in [2, 3]:
        assert call(nav, True, stops=[b], order=order, auto_wake=False)["dispatched"]
        assert send.await_args.args == (30.7, 120.5, "B", order)
    assert call(nav, True, stops=[a,b,c])["dispatched"]
    assert [r.args[-1] for r in send.await_args_list[-3:]] == [1,3,3]
    print("PASS coordinate conversion, order and multi-stop")
    send.side_effect = [{"result": True}, {"result": False}]
    count = send.await_count
    partial = call(nav, True, stops=[b,a,c])
    assert not partial["dispatched"] and "第3站未发送" in partial["text"], partial
    assert send.await_count == count + 2
    send.side_effect = TimeoutError()
    count = send.await_count
    failed = call(nav, stops=[c])
    assert failed["status"] == "unknown", failed
    duplicate = call(nav, stops=[c])
    assert duplicate["duplicate_of"] == failed["request_id"] and send.await_count == count + 1
    print("PASS partial failure, timeout and duplicate suppression")
    send.side_effect = None
    from tesla_fleet_api.exceptions import TeslaFleetMessageFaultUnknownKeyId, VehicleOffline
    for offset, error, text in [(1, TeslaFleetMessageFaultUnknownKeyId(), "虚拟钥匙"),
                                (2, VehicleOffline(), "离线")]:
        send.side_effect = error
        result = call(nav, True, stops=[dict(c, lat=32 + offset)])
        assert text in result["text"] and not result["dispatched"], result
    send.side_effect = None
    print("PASS key pairing and vehicle offline exceptions")
    count = send.await_count
    ten = [dict(b, lat=40 + i / 100, name=str(i)) for i in range(10)]
    assert call(nav, True, stops=ten)["dispatched"]
    assert send.await_count == count + 10
    assert [r.args[-1] for r in send.await_args_list[-10:]] == [1] + [3] * 9
    assert "未下发" in call(nav, True, stops=ten + [a])["text"]
    assert "未下发" in call(nav, True, stops=[dict(a, lat=30)])["text"]
    assert not call(nav, True, stops=[a], vin="invalid")["dispatched"]
    assert send.await_count == count + 10
    print("PASS ten-stop limit, invalid coordinates and wrong vehicle")
    asleep = {"response": [{"vin": vin, "state": "asleep"}]}
    online = car.list.return_value
    car.list.side_effect = [asleep, online]
    wakes = car.wake_up.await_count
    assert call(nav, True, stops=[dict(c, lat=36)])["dispatched"]
    assert car.wake_up.await_count == wakes + 1
    car.list.side_effect = None
    car.list.return_value = asleep
    assert call(nav, True, stops=[dict(c, lat=37)], auto_wake=False)["dispatched"]
    assert car.wake_up.await_count == wakes + 1
    count = send.await_count
    offline = call(nav, True, stops=[dict(c, lat=38)])
    assert not offline["dispatched"] and "尚未下发" in offline["text"], offline
    assert send.await_count == count and car.wake_up.await_count == wakes + 2
    car.list.return_value = online
    print("PASS auto-wake, no-wake and 20-second wake timeout")
    journal.auto_approve = False
    count = send.await_count
    pending = call(nav, True, stops=[b,c])
    assert "等待人工核准" in pending["text"] and send.await_count == count, pending
    records = journal.store.read("commands.json")
    rid, = [key for key, value in records.items() if value["status"] == "pending"]
    journal.approve(rid)
    resumed = call(nav, True, resume=True)
    assert resumed["dispatched"] and send.await_count == count + 2, resumed
    assert not call(nav, True, resume=True)["dispatched"] and send.await_count == count + 2
    print("PASS Android approval, resume and no double send")
    count = send.await_count
    assert "等待人工核准" in call(nav, True, stops=[dict(c, lat=39)])["text"]
    records = journal.store.read("commands.json")
    rid, = [key for key, value in records.items() if value["status"] == "pending"]
    records[rid]["expires"] = 0
    journal.store.write("commands.json", records)
    expired = call(nav, True, resume=True)
    assert "过期" in expired["text"] and not expired["dispatched"], expired
    assert send.await_count == count
    print("PASS approval expiry")
    journal.auto_approve = True
    from dataclasses import replace
    second = "5YJ00000000000002"
    service.config = replace(cfg, vins=frozenset({vin, second}))
    count = send.await_count
    assert not call(nav, True, stops=[dict(c, lat=42)])["dispatched"]
    assert send.await_count == count
    assert call(nav, True, stops=[dict(c, lat=42)], vin=second, auto_wake=False)["dispatched"]
    assert api.vehicles.createSigned.call_args.args == (second,)
    print("PASS multiple vehicles and explicit selection")


if __name__ == "__main__":
    if sys.argv[1] == "hh":
        hh()
    else:
        with tempfile.TemporaryDirectory() as temp, ExitStack() as cleanup:
            run(cleanup, Path(temp), *sys.argv[1:])
