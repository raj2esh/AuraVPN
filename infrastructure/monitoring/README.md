# Monitoring
- `GET /api/v1/health` (public): `serversAvailable` should be >= 1. Alert when it is 0 for 5 minutes.
- Control-plane logs a WARN per failed node health check or peer removal (class names only, never keys/tokens).
- Per node: `systemctl status aura-node-agent wg-quick@wg0`, `wg show wg0 dump` (peer count and handshakes), disk and CPU.
- Admin console `/admin` lists each node's health, active sessions and capacity.
No third-party monitoring is bundled; nothing here sends user data anywhere.
