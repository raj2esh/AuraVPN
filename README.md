# AuraVPN
Free, privacy-focused Android VPN on WireGuard, with its own control plane and node agent. **Status: working end to end against a LAN test peer (real WireGuard handshake, tunnel, DNS and disconnect checks on a real phone). NOT yet tested against a production VPN node with an internet exit, on mobile data, or with Always-on lockdown** (see docs/TEST_REPORT.md).
```
android/   Compose app (Hilt, official WireGuard tunnel library)      backend/  Ktor control plane + node agent + shared contracts
infrastructure/  WireGuard/nftables/unbound/systemd files, docker-compose, servers.example.json     docs/  architecture, security, privacy, API, setup, tests, release
```
Build on himtenduh: `source env.sh; (cd android && gradle :app:assembleDebug :app:testDebugUnitTest); (cd backend && gradle test)`. Local helpers: `./sync.sh`, `./gw.sh <android|backend> <gradle args>`, `./ui.sh` (adb UI driver).
To connect to a real server follow docs/VPN_SETUP.md.
