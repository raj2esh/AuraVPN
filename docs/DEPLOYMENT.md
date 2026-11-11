# Deployment guide
See VPN_SETUP.md for the ordered steps and `infrastructure/` for files. Notes:
- **Sizing**: start with 1–3 nodes; set `capacity` below what the node's CPU/bandwidth can carry (WireGuard kernel mode handles hundreds of peers on small VPSs; bandwidth is the limit). The free tier is only honest if capacity is capped.
- **Maintenance**: set a node to MAINTENANCE: it stops receiving new sessions immediately; existing sessions expire within 15 min unless you revoke them.
- **Backups**: only the PostgreSQL volume matters and it holds no user data. Nodes are rebuildable from config; peers are re-added by clients on reconnect.
- **Secrets**: `ADMIN_TOKEN`, `AGENT_SHARED_SECRET`, node `server.key`, DB password: environment/secret manager only. None may be committed.
- **UNVERIFIED here**: Docker image build, docker-compose, systemd unit, nftables/unbound files, and any real `wg` interaction (the build host has no Docker, no root, no WireGuard tools).
