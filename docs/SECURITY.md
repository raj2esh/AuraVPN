# Security and threat model
## Controls (see TEST_REPORT.md for what is verified)
- WireGuard only (official library); no custom cryptography. Per-connection Curve25519 keypair generated on the device; private key and session token stored only in an AES-256-GCM blob sealed by an Android Keystore key, deleted on disconnect.
- Routing decided by the client: all IPv4 **and** IPv6 into the tunnel (a node without IPv6 drops it: no leak). DNS must be explicit in-tunnel IP resolvers; the server cannot narrow routes (allowedIps from the server are ignored).
- "Connected" only after handshake + verified traffic. Honest failure states; retries are capped with backoff; no polling while offline.
- Backend: HTTPS (TLS at the proxy), strict input validation, bounded bodies, per-IP and per-key rate limits, hashed session tokens (SHA-256, constant-time compare), unique-index protected address allocation under row locks, admin token ≥ 32 chars compared in constant time, no request logging, 500s carry no details.
- Node agent: HMAC-signed requests with replay window, argv-only command execution (no shell), strict key/CIDR validation, refuses duplicate addresses, persists peers atomically.
- Debug-only cleartext (network_security_config in `src/debug`); release blocks cleartext. Optional OkHttp certificate pins via `-PapiPins`.
- Cloud backup and device transfer excluded; `allowBackup=false`.
## Threat model
| Threat | What happens | Residual risk |
|---|---|---|
| Malicious/compromised VPN node | It sees your real IP and encrypted traffic metadata; can drop or inject-at-the-edge only inside TLS-protected flows it cannot read | Fundamental to any VPN; you trust the operator. Per-session keys limit linkability; nodes are designed to log nothing. |
| Backend compromise | Attacker can list/revoke sessions, add peers to nodes, read public keys + tunnel IPs; cannot read traffic or client private keys | Rotate ADMIN_TOKEN/AGENT secret, rebuild nodes. Keep control plane and nodes on separate hosts. |
| Credential theft (device) | Session secrets are Keystore-sealed and short-lived | Rooted/compromised device defeats this. |
| Credential theft (server) | Admin token, agent secret, node WireGuard private keys are env/file secrets, never in the APK | Use a secret manager; rotate on suspicion. |
| Malicious network | TLS to the API with optional pinning; failures never fall back to plaintext (`InsecureConnection`) | Pinning is optional (needs an operator-chosen pin set). |
| DNS leakage | DNS goes through the tunnel resolver; the node's resolver has logging off | Endpoint host resolution before the tunnel is up uses the system resolver (use an IP literal for `endpointHost` to avoid it). |
| IPv6 leakage | ::/0 routed into the tunnel on every session | Verified in config unit tests; **not** verified with an external IPv6 leak test (no real server yet). |
| Tunnel drop / "kill switch" (VERIFIED on a phone with Always-on + Block connections without VPN: zero leaks during outages and reconnect gaps; without it the phone leaks between attempts) | The app tears down and retries; between attempts traffic is NOT protected. Only Android **Always-on VPN + "Block connections without VPN"** is a real kill switch. The app guides users there and does not claim to replace it. | User must enable the system setting. |
| Replay/session abuse | Tokens are random 256-bit, hashed at rest, tied to one session; renewal capped at 24 h; unique key/address indexes | Stolen token = can renew/release that one session only. |
| DoS | Rate limits, bounded bodies, capacity caps per node, abandoned sessions expire | Volumetric DDoS needs network-level protection. |
| Compromised dependencies | Pinned versions; official WireGuard library; few dependencies | `dependency-check`/SBOM scanning **not run** (needs NVD access); do before release. |
## What a VPN cannot do
Hide you from services you log in to, protect against malware/phishing, or make you anonymous. The app says so during onboarding.
