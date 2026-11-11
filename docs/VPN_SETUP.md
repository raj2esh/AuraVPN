# Connecting the app to a real VPN server (exact steps)
Nothing below has been run against production infrastructure; each step is a prerequisite, not a claim.
1. **Node** (Linux, public IPv4, UDP 51820): install `wireguard-tools`, `nftables`, `unbound`; generate the server key on the node (`umask 077; wg genkey | tee server.key | wg pubkey`); install `infrastructure/wireguard/*` (edit interface/subnet), `systemctl enable --now wg-quick@wg0 nftables unbound`.
2. **Node agent**: build `./gradlew :node-agent:installDist` (backend/), install under `/opt/aura-agent`, create `/etc/aura-agent.env` (`AGENT_SHARED_SECRET`, `WG_INTERFACE=wg0`, `BIND=<private mgmt address>`, `PORT=8443`), enable `aura-node-agent.service`. Expose it only on a private network or behind TLS.
3. **Control plane**: copy `infrastructure/deployment/.env.example` → `.env`, set secrets; copy `servers.example.json` → `servers.json`, fill in the node's public key/endpoint/agentUrl, keep `status: MAINTENANCE`; `docker compose up -d` (or run the jar with the same env vars); put HTTPS in front.
4. In `/admin` (or the admin API) check the node shows **healthy**, then set it to **ACTIVE**.
5. **App**: build with `-PapiBaseUrl=https://api.your-domain/` (and optionally `-PapiPins=sha256/…`). Install, accept onboarding, tap Connect.
6. **Verify** (TEST_PLAN.md §Real-server checks): public IP changes, DNS/IPv6 leak tests, drop/reconnect, Wi-Fi↔mobile switch.
