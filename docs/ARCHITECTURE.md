# AuraVPN architecture

```
 Android app ──HTTPS──▶ control plane (Ktor + PostgreSQL) ──signed HTTP(S)──▶ node agent ──`wg set`──▶ WireGuard (kernel) on each VPN node
      │                                                                                                          ▲
      └────────────────────────── WireGuard UDP tunnel (traffic never touches the control plane) ───────────────┘
```
## Android (`android/app`, single module)
Kotlin, Compose/Material 3, Hilt, Coroutines/Flow, DataStore, Retrofit/OkHttp/kotlinx.serialization, and the official `com.wireguard.android:tunnel` library (embedded wireguard-go behind `VpnService`).
Packages: `domain` (pure logic: state machine, reconnect policy, ranking, config builder, error mapping, traffic meter), `data` (API, secure vault, DataStore), `vpn` (VpnManager orchestration, tunnel/network/verifier adapters, foreground service), `ui`.
Honesty rule: `ConnectionStateMachine` can enter *Connected* only after tunnel-up → WireGuard handshake observed → traffic verified through the tunnel. Unit tests fuzz this.
## Backend (`backend/`, Gradle multi-project)
`shared` (key/subnet validation, HMAC signing, API contracts), `control-plane` (server list, allocation, renewal, revocation, health, admin API + console), `node-agent` (validated wrapper around `wg set`, peer persistence).
## Deviations from the brief (and why)
- **Single Android module** instead of core/feature modules: keeps AGP 9 + KSP + Hilt builds simple; package boundaries are kept so splitting later is mechanical.
- **Plain JDBC + Flyway** instead of an ORM: fewer moving parts; every statement is parameterised.
- **No Redis**: rate limits are in-memory token buckets (nothing identifying is persisted); revisit when running >1 control-plane instance.
- **No WorkManager**: nothing needs deferred work; renewal runs while connected, a cleanup runs on app start.
- **Dark theme only** (VPN dashboard identity); no light theme implemented.
- **Per-session keys**: a fresh WireGuard keypair per connection (sessions cannot be linked by key). No preshared keys in v1.
- **No "connect on untrusted Wi-Fi"**: it needs location permission to read Wi-Fi security; deliberately not requested.
- **No boot auto-connect**: Android's Always-on VPN is the supported mechanism (see SECURITY.md).
## Session lifecycle
allocate (client sends only its fresh public key) → control plane picks a healthy server with capacity, assigns a tunnel address, asks the node agent to add the peer → app builds the config (routes forced to 0.0.0.0/0 + ::/0, explicit in-tunnel DNS) → tunnel up → handshake → verify → renew every ttl/3 → release on disconnect. Missed renewals expire after 15 min; the expiry worker removes the peer and frees the address only after the node confirms removal.
