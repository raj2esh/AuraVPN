# Control-plane API (v1)
All bodies JSON. Errors: `{"error":"CODE","message":"…"}` with 400 INVALID_REQUEST, 401 UNAUTHORIZED, 404 NOT_FOUND, 409 SERVER_UNAVAILABLE / CONFLICT, 410 SESSION_GONE, 429 RATE_LIMITED (+`Retry-After`), 503 NO_CAPACITY / PROVISIONING_FAILED, 500 INTERNAL (no details). Production must be served over HTTPS (TLS terminates in a reverse proxy).
| Method & path | Auth | Purpose |
|---|---|---|
| GET `/api/v1/health` | – | `{status, serversAvailable, version}` |
| GET `/api/v1/servers` | – | Non-disabled servers: `id,name,countryCode,country,city,status,loadPercent,available,supportsIpv6,endpointHost,probeUrl`. `available` = ACTIVE, healthy within 60 s, and a free slot. |
| GET `/api/v1/servers/{id}` | – | One server (404 if disabled/unknown) |
| GET `/api/v1/whoami` | – | `{ip}` the caller appears as (never stored/logged); lets the app verify its public IP without a third party |
| POST `/api/v1/session/allocate` | – (rate limited per IP and per key) | Body `{publicKey, serverId?}` → `{sessionId, sessionToken, expiresAt, renewAfter, server, tunnel{serverPublicKey,endpointHost,endpointPort,addressV4,addressV6?,dns[],mtu,allowedIps,persistentKeepalive,verifyUrl?}}`. An explicit `serverId` is honoured or refused (409), never swapped. Same key again = same session/address, fresh token. |
| POST `/api/v1/session/{id}/renew` | Bearer sessionToken | Extends the session (ttl 15 min, max 24 h). 410 after expiry/revocation |
| GET `/api/v1/session/{id}/status` | Bearer | `ACTIVE` / `EXPIRED` / `REVOKED` |
| DELETE `/api/v1/session/{id}` | Bearer | Release (idempotent, 204) |
| GET/POST `/admin/api/v1/servers`, PATCH `/admin/api/v1/servers/{id}`, POST `/admin/api/v1/sessions/{id}/revoke` | Bearer ADMIN_TOKEN (rate limited) | Server management. `/admin` serves a small console (CSP `default-src 'none'`). |
Node agent (not public): POST `/v1/peers`, DELETE `/v1/peers?key=`, GET `/v1/status`, authenticated with `X-Aura-Timestamp` + `X-Aura-Signature` = HMAC-SHA256(secret, METHOD\nPATH?QUERY\nTIMESTAMP\nSHA256(body)), 60 s window.
