package app.auravpn.ui.screens

/** Plain-language policy text shown in the app. docs/PRIVACY.md is the reviewable source for the same statements. */
object Legal {
    const val PRIVACY = """What AuraVPN stores on your phone
• Your settings, favourite locations and (optionally) a list of past sessions: when, where, how long and how many bytes. You can turn the list off or clear it in Settings. It never leaves your phone.
• While a session is active, a one-time WireGuard private key and a session token, sealed with the Android Keystore. They are deleted when you disconnect.

What the AuraVPN service stores
• To set up a tunnel it receives the temporary WireGuard PUBLIC key your phone generated and the location you chose. For an active session it keeps that public key, the tunnel address it assigned and the session times. Ended sessions are deleted within 24 hours.
• It does not store your own IP address, the websites you visit, your DNS lookups or the content of your traffic. Request rate limiting happens in memory only.

What a VPN server can see
• While you are connected the VPN server sees your real IP address and the amount and timing of your encrypted traffic, because it has to carry it. AuraVPN is designed not to log traffic or DNS queries, but you are trusting the operator to run it that way.
• Websites and apps see the VPN server's address instead of yours. They can still identify you if you sign in or are tracked by cookies and fingerprints.

Not included
• No advertising or analytics code, and no ads are injected into your traffic.

A VPN is not complete anonymity. It does not protect you from malware, phishing, or what you choose to share."""

    const val TERMS = """AuraVPN is provided free of charge, without subscriptions or payments.

Fair use and capacity
• Free capacity is limited. Locations can be full or in maintenance, and speeds are shared between users. We cannot promise unlimited bandwidth or that a location is always available.
• Sessions end automatically if the app stops renewing them, and may be ended for abuse.

Acceptable use
• Do not use AuraVPN for anything illegal, to attack or scan other systems, to send spam, or to harm other users or the service.

No guarantees
• The service is provided as is, without warranty. A VPN reduces some risks, such as local-network snooping, but cannot guarantee security or anonymity.

Changes
• These terms may change. The app will show the current version."""
}
