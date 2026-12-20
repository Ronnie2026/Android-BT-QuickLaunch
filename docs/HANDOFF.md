# Voice assistant and Tesla MCP handoff

[简体中文](HANDOFF.zh-CN.md) · [Status](STATUS.md) · [Architecture](ARCHITECTURE.md) · [Bridge](../mcpserver/README.md)

## 2026-12-20 · Working state

Based on v1.9.0 (`ec5f88e`). The normal microphone build is installed on the OnePlus 7T with the same version code 190. Its APK hash matched the signed build. This work has no new release or tag. The published v1.9.0 APK predates it. Use a fresh build from this checkout for testing.

- **Android** uses the existing Volcengine streaming-input endpoint. It uploads 200 ms packets during speech and waits for a final transcript. A stream failure falls back to complete audio. The ASR interval measures remaining wait after capture.
- **Doubao** still chooses from all available tools. Keep intent selection in the model. Only after a single vehicle-list call may the client format a simple, unambiguous single-car online, offline or asleep reply. Other results continue through the model. No local keyword routing was added.
- **MCP** caches tool definitions for 15 minutes. Following stateless discovery, only the vehicle list can skip repeated initialization for 10 minutes. Android sends no fabricated session ID. The ECS bridge still initializes, discovers and calls the upstream service for every operation.

## Deployment and write safety

The deployed `bt-quicklaunch-mcp.service` runs `/opt/bt-quicklaunch-mcp/server.py`. The ECS hosts entry routes `tls-agent.benbenyu.top` to `172.27.46.183` with HTTPS, SNI and certificate checks. The bridge reads `TESLA_MCP_BEARER_TOKEN` from the root-only systemd environment file `/etc/bt-quicklaunch-tesla.env`. After rotation update it securely and restart the bridge. Never print credentials. The pre-change server backup is `server.py.before-vpc`. Restoring it also restores the older approval behavior, so review before rollback.

Eight upstream tools were discovered. Only the vehicle list was tested live in this iteration. No wake or navigation was sent. Use structuredContent and business status. Approval alone must never trigger a replay. For unknown delivery, timeouts or partial success, check the car first. Never automatically retry writes. Review access to the unified listener on port 8765 before expanding network access. Its application token was unset during checks. Host firewall default ingress was deny. External reachability was not established.

## Recheck on Windows

1. Run `python mcpserver/test_tesla_bridge.py` offline. For full simulated integration see the bridge README and `test-tesla-loopback.ps1`. The full two-service simulation was not rerun in this iteration.
2. Check `adb devices -l`. Start `./voice-latency.ps1` or use `-Snapshot` for buffered events. Tap the mic and say “查一下特斯拉车辆列表，我的车在线吗？” Check one Tesla call, local_status and playback. Compare fresh and warm turns separately.
3. Measure from the last detected voice block to the AudioTrack first-frame callback. The fixed-audio trials bypassed the mic and excluded acoustic output delay. The local fixture and benchmark APK are outside Git. The normal app sends no metering probes. Use a separate test profile if repeating fixed-input trials. Restrict remote calls to tesla_list_vehicles.

## Results and next step

All 29 tools remained available. Subtracting a local-tools-only control from the full first prompt measured 21 remote tools at 2595 → 1973 tokens. First request bodies fell from 18440 to 16458 bytes. The Coding endpoint accepted the affinity hint. Only positive cached_tokens count as hits.

| Variant | Trials | Cache hits | Mean Doubao ms | Mean to playback ms |
|---|---:|---:|---:|---:|
| Baseline | 4 | 3 | 1170 | 3910.5 |
| Compact schemas | 4 | 0 | 1549 | 4044.25 |
| Compact + affinity | 6 | 5 | 1063 | 3509.5 |

Final runs in ms were 3637, 3613, 3078, 3633, 3361 and 3735. The observed 10.3% improvement includes network variance. Next compare live microphone and Bluetooth playback in the car before changing endpoint detection or audio buffering. Test compound questions and multi-car responses offline. Keep full model intent selection.
