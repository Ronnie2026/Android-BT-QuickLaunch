"""Offline contract tests. Load only bridge definitions, skipping startup and credentials."""
import json
from pathlib import Path
import re
import unittest
from unittest.mock import Mock
import uuid


class BridgeTests(unittest.TestCase):
    def setUp(self):
        source = Path(__file__).with_name("server.py").read_text(encoding="utf8")
        bridge = source[source.index("def call_tesla_mcp("):source.index("# ---- Amap")]
        self.rpc = Mock()
        self.env = dict(json=json, re=re, uuid=uuid, TESLA_DEFAULT_VIN="", TESLA_MCP_BEARER_TOKEN="mock-secret", _tesla_rpc=self.rpc)
        exec(bridge.replace("@mcp.tool()", ""), self.env)
        self.adapter = self.env["call_tesla_mcp"]
        self.call = Mock(return_value={"status": "accepted"})
        self.env["call_tesla_mcp"] = self.call
        self.a = {"location": "120.1,30.2", "name": "A"}
        self.b = {"lat": 31, "lon": 121, "coord_type": "wgs84"}

    def nav(self, *points, **kwargs):
        return json.loads(self.env["tesla_navigate_stops"](list(points), **kwargs))

    def test_single(self):
        self.assertTrue(self.nav(self.a, order=3, auto_wake=False)["ok"])
        tool, args = self.call.call_args.args
        self.assertEqual(tool, "tesla_navigate_gps")
        self.assertEqual((args["lon"], args["lat"], args["order"]), (120.1, 30.2, 3))
        self.assertFalse(args["auto_wake"])
        self.assertRegex(args["request_id"], r"^[a-zA-Z0-9_-]{16,128}$")
        self.call.assert_called_once()

    def test_mixed(self):
        self.nav(self.a, self.b, vin="test")
        tool, args = self.call.call_args.args
        self.assertEqual(tool, "tesla_navigate_gps_stops")
        self.assertEqual([s["coord_type"] for s in args["stops"]], ["gcj02", "wgs84"])
        self.assertEqual(args["vin"], "test")
        self.assertTrue(args["auto_wake"])
        self.assertEqual(args["target_coord"], "wgs84")
        self.call.assert_called_once()

    def test_invalid(self):
        for points in ([], [self.a]*11, [dict(self.a, lat=1)], [{"lat": 91, "lon": 1}],
                       [dict(self.b, coord_type="bad")], [dict(self.b, lat=float("nan"))]):
            self.assertEqual(self.nav(*points)["reason"], "invalid_arguments")
        self.assertEqual(self.nav(self.a, self.b, order=2)["status"], "rejected")
        self.call.assert_not_called()

    def test_partial(self):
        for status in ("accepted", "unknown"):
            self.call.return_value = {"status": status, "stops": [
                {"status": s} for s in ("accepted", "rejected", "skipped")]}
            out = self.nav(self.a, self.b, self.a)
            self.assertFalse(out["ok"])
            self.assertIn("第1站已接受，第2站被拒绝，第3站未发送", out["reply"])
        self.assertEqual(self.call.call_count, 2)

    def test_no_retry(self):
        for result in ({}, {"status": "unexpected"}, {"status": "expired"},
                       {"status": "unknown", "reason": "virtual_key_not_paired"},
                       {"status": "rejected", "reason": "vehicle_offline_after_wake"},
                       TimeoutError("internal")):
            self.call.reset_mock()
            self.call.side_effect = [result]
            out = self.nav(self.a)
            self.assertFalse(out["ok"])
            self.assertNotIn("internal", str(out))
            self.call.assert_called_once()

    def test_approval(self):
        rid = "original_request_0001"
        self.call.side_effect = [{"status": "pending", "duplicate_of": rid},
                                 {"status": "approved"}, {"status": "accepted"}]
        pending = self.nav(self.a)
        self.assertEqual(pending["request_id"], rid)
        self.assertEqual(self.nav(self.a, request_id=rid)["status"], "approved")
        self.assertEqual(self.call.call_count, 2)
        self.assertEqual(self.call.call_args.args[1]["request_id"], rid)

    def test_pending_resume(self):
        self.call.side_effect = [{"status": "pending"}, {"status": "accepted"}]
        first = self.nav(self.a, self.b, vin="car", auto_wake=False)
        self.assertFalse(first["ok"])
        self.call.assert_called_once()
        self.nav(self.a, self.b, vin="car", auto_wake=False, request_id=first["request_id"])
        self.assertEqual(self.call.call_args_list[0], self.call.call_args_list[1])

    def test_reasons_and_untrusted_message(self):
        for status, reason, hint in (
            ("unknown", "virtual_key_not_paired", "虚拟钥匙"),
            ("unknown", "vehicle_offline", "离线"),
            ("unknown", "delivery_unknown", "避免重复"),
            ("rejected", "command_rejected", "拒绝"),
            ("rejected", "vehicle_offline_after_wake", "尚未下发"),
        ):
            self.call.return_value = dict(status=status, reason=reason, message="untrusted")
            output = self.nav(self.a)
            self.assertIn(hint, output["reply"])
            self.assertNotIn("untrusted", str(output))
            self.assertFalse(output["ok"])

    def test_default_vin_and_no_fallback(self):
        self.env["TESLA_DEFAULT_VIN"] = "configured"
        self.call.side_effect = [RuntimeError(), {"status": "accepted"}]
        self.assertFalse(self.nav(self.a)["ok"])
        self.call.assert_called_once()
        self.assertEqual(self.call.call_args.args[1]["vin"], "configured")
        self.nav(self.a, vin="selected")
        self.assertEqual(self.call.call_args.args[1]["vin"], "selected")

    def test_read_and_wake(self):
        self.env["tesla_list_vehicles"]()
        self.env["tesla_vehicle_status"]()
        self.env["tesla_get_location"]()
        self.env["tesla_wake_vehicle"]()
        self.assertEqual([c.args[0] for c in self.call.call_args_list],
                         ["tesla_list_vehicles", "tesla_get_vehicle_state",
                          "tesla_get_location", "tesla_wake_vehicle"])
        self.assertNotIn("wait_seconds", self.call.call_args.args[1])

    def test_credentials_and_missing_tool(self):
        self.env["call_tesla_mcp"] = self.adapter
        init = [({"id": 1, "result": {"capabilities": {}}}, "s"), ({}, "s")]
        self.rpc.side_effect = init + [({"id": 2, "result": {"tools": []}}, "s")]
        self.assertFalse(self.nav(self.a)["ok"])
        self.assertEqual(self.rpc.call_count, 3)
        for failure in (TimeoutError("mock-secret"), ({"id": 3, "result": {
                "structuredContent": {"response": [{"state": "mock-secret"}]}}}, "s")):
            tools = [{"name": "tesla_list_vehicles"}]
            self.rpc.side_effect = init + [({"id": 2, "result": {"tools": tools}}, "s"), failure]
            reply = self.env["tesla_list_vehicles"]()
            self.assertNotIn("mock-secret", reply)
            self.assertFalse(json.loads(reply)["ok"])

    def test_rpc(self):
        # Exercise the transport adapter without opening sockets.
        for result in ({"structuredContent": {"status": "accepted"}},
                       {"content": [{"type": "text", "text": json.dumps({"status": "accepted"})}]},
                       {"isError": True, "structuredContent": {"status": "accepted"}}):
            self.rpc.side_effect = [({"id": 1, "result": {"capabilities": {}}}, "s"), ({}, "s"),
                                    ({"id": 2, "result": {"tools": [{"name": "tesla_navigate_gps"}]}}, "s"),
                                    ({"id": 3, "result": result}, "s")]
            self.env["call_tesla_mcp"] = self.adapter
            self.assertEqual(self.nav(self.a)["ok"], "isError" not in result and "structuredContent" in result)


if __name__ == "__main__":
    unittest.main()
