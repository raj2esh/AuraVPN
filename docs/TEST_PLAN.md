# Test plan
## Automated (run on every change)
Backend: `cd backend && gradle test` (59 tests; control-plane tests use a real PostgreSQL via embedded-postgres, no Docker). Android: `cd android && gradle :app:testDebugUnitTest :app:lintDebug`.
## Device checks run so far (vivo V2312, Android 15, USB adb, debug build with the labelled DEV test endpoint)
VPN consent/permission flow, foreground service type, real VpnService interface creation and teardown, honest handshake-timeout failure with backoff and retry cap, disconnect cleanup, connectivity restored, onboarding gating, release (R8) smoke launch.
## LAN test-peer run (done 2026-11-09; see TEST_REPORT.md). Reproduce with infrastructure/testpeer + backend dev-stack
## Real-server checks (REQUIRED before any production claim; only partially covered by the LAN peer above)
Run on Wi-Fi and again on mobile data, against an authorized node, using independent tools (not the app's own API):
1. Public IP changes: compare https://ifconfig.me (or any IP echo) before/after; also the in-app whoami.
2. Traffic uses the tunnel: `wg show wg0` on the node shows rising rx/tx and a recent handshake for this peer; a packet capture on the phone's uplink shows only UDP to the node.
3. DNS: https://dnsleaktest.com (extended) shows only the node's resolver; node resolver logs stay empty.
4. IPv4/IPv6 leakage: https://ipv6-test.com and https://test-ipv6.com show no native IPv6 address (blocked) or the node's IPv6 if supported.
5. Drop handling: block UDP 51820 on the node for 60 s → app leaves "Protected", shows reconnecting; unblock → reconnects, handshake fresh.
6. Reconnect: toggle airplane mode; switch Wi-Fi↔mobile; force-stop the app; reboot with Always-on VPN enabled.
7. Disconnect: normal connectivity returns, `ip route`/`dumpsys connectivity` show no VPN, node removes the peer within seconds (session released).
8. Always-on + "Block connections without VPN": with the tunnel down nothing connects (system kill switch).
## Security tests (automated unless noted)
Invalid/expired/revoked sessions, malformed API responses, TLS failure refusal, oversized bodies, admin brute-force limiting, secret absence from responses, HMAC tamper/replay, shell-metacharacter rejection, session-table column allow-list. Manual (not done): log scan of a long run for secrets, dependency vulnerability scan, external penetration test.
