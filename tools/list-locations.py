#!/usr/bin/env python3
"""Print the VPN locations a control plane currently offers (what the app's Locations screen shows).
Usage: tools/list-locations.py https://api.example.org [--all]   (default: available only; --all includes full/maintenance)
Reads GET /api/v1/servers only: public, read-only, no credentials."""
import json, sys, urllib.request

def main():
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    show_all = "--all" in sys.argv
    if not args:
        sys.exit(__doc__)
    url = args[0].rstrip("/") + "/api/v1/servers"
    with urllib.request.urlopen(url, timeout=10) as r:
        data = json.load(r)
    servers = [s for s in data["servers"] if show_all or s["available"]]
    if not servers:
        print("No locations available." if not show_all else "The control plane lists no servers.")
        return
    servers.sort(key=lambda s: (not s["available"], s["country"], s["city"]))
    print(f"{'ID':<14} {'COUNTRY':<22} {'CITY':<26} {'STATUS':<12} {'LOAD':>5}  IPV6  AVAILABLE")
    for s in servers:
        print(f"{s['id']:<14} {s['country'][:22]:<22} {s['city'][:26]:<26} {s['status']:<12} {s['loadPercent']:>4}%  {'yes' if s['supportsIpv6'] else 'no ':<4}  {'yes' if s['available'] else 'NO'}")
    print(f"\n{sum(1 for s in servers if s['available'])} available of {len(servers)} listed (generatedAt={data['generatedAt']})")

if __name__ == "__main__":
    main()
