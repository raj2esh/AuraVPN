# VPN locations
The app's **Locations** screen shows exactly what `GET /api/v1/servers` returns, marked *Available* only when the control plane says the node is ACTIVE, healthy within 60 s, and has a free slot. Nothing is hard-coded or invented client-side.

## Currently available locations
**None in production: no real VPN node has been deployed.** The only server that has ever existed is the LAN test peer used for testing, and it is shut down:

| ID | Country | City | Status when running | Capacity | IPv6 | Internet exit |
|---|---|---|---|---|---|---|
| `lan-test-1` | Test network (`ZZ`) | Local lab (test peer) | ACTIVE, 0–20% load | 5 | no | **no** (lab peer only) |

A release build without `-PapiBaseUrl` shows "This build has no AuraVPN server configured." A debug build with no URL shows one clearly labelled DEV MODE endpoint that can never connect.

## See the live list
`tools/list-locations.py https://api.your-domain` prints the same table the app sees (`--all` includes full or maintenance nodes). Admin view with sessions and health: `/admin`.

## Adding a real location
1. Deploy a node (docs/VPN_SETUP.md), then add an entry to `servers.json` (see `infrastructure/deployment/servers.example.json`): `id`, `countryCode` (ISO-2), `country`, `city`, `endpointHost`, node `publicKey`, `subnetV4`, `dnsServers`, `capacity`, `agentUrl`, optional `probeUrl` (https, enables latency), `verifyUrl`. Start it as `MAINTENANCE`.
2. Confirm it reports healthy in `/admin`, then set it `ACTIVE`. It appears in the app within one refresh.
3. Only list places where you actually operate a node and have capacity limits you can honour.
