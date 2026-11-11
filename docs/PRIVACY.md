# Privacy
Reviewable source of the in-app policy (`ui/screens/Legal.kt`). Must stay true for any operator who ships this app.
**On the phone**: preferences, favourites, optional local session list (time, place, duration, byte counters); during a session only, a one-time WireGuard private key + session token (Keystore-sealed, wiped on disconnect). No analytics, no ads, no identifiers, no location/contacts/storage permissions.
**Control plane stores**: server records; per active session the client's temporary *public* key, assigned tunnel IP, created/expiry times. Ended sessions are purged after 24 h (`revokedRetentionSeconds`). A test asserts the session table has exactly those columns. Client IP addresses are never written to storage or logs (rate limiting is in memory).
**Nodes**: designed to keep no traffic or DNS logs (resolver logging off, no `conntrack` export, no packet capture). Operators must verify this on their own hosts.
**Unavoidable**: while connected, the node sees your real IP and encrypted traffic volume/timing.
