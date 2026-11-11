-- AuraVPN control plane schema. Deliberately holds NO user identifiers, browsing data or client IP addresses.
CREATE TABLE server_node (
    id              TEXT PRIMARY KEY CHECK (id ~ '^[a-z0-9][a-z0-9-]{1,39}$'),
    name            TEXT        NOT NULL,
    country_code    TEXT        NOT NULL CHECK (country_code ~ '^[A-Z]{2}$'),
    country         TEXT        NOT NULL,
    city            TEXT        NOT NULL,
    endpoint_host   TEXT        NOT NULL,
    endpoint_port   INT         NOT NULL CHECK (endpoint_port BETWEEN 1 AND 65535),
    public_key      TEXT        NOT NULL,
    subnet_v4       TEXT        NOT NULL,
    subnet_v6       TEXT        NULL,
    dns_servers     TEXT        NOT NULL,
    mtu             INT         NOT NULL DEFAULT 1280 CHECK (mtu BETWEEN 1280 AND 1500),
    capacity        INT         NOT NULL CHECK (capacity >= 0),
    status          TEXT        NOT NULL CHECK (status IN ('ACTIVE', 'MAINTENANCE', 'DISABLED')),
    agent_url       TEXT        NOT NULL,
    probe_url       TEXT        NULL,
    verify_url      TEXT        NULL,
    supports_ipv6   BOOLEAN     NOT NULL DEFAULT FALSE,
    healthy         BOOLEAN     NOT NULL DEFAULT FALSE,
    last_health_at  BIGINT      NULL,
    reported_peers  INT         NULL,
    created_at      BIGINT      NOT NULL
);

CREATE TABLE vpn_session (
    id                UUID PRIMARY KEY,
    server_id         TEXT   NOT NULL REFERENCES server_node (id),
    client_public_key TEXT   NOT NULL,
    token_hash        BYTEA  NOT NULL,
    ipv4              TEXT   NOT NULL,
    ipv6              TEXT   NULL,
    created_at        BIGINT NOT NULL,
    expires_at        BIGINT NOT NULL,
    revoked_at        BIGINT NULL,
    revoke_reason     TEXT   NULL
);

-- An address or key can be live on a node only once; revoked rows free both.
CREATE UNIQUE INDEX ux_session_ip  ON vpn_session (server_id, ipv4) WHERE revoked_at IS NULL;
CREATE UNIQUE INDEX ux_session_key ON vpn_session (server_id, client_public_key) WHERE revoked_at IS NULL;
CREATE INDEX ix_session_expiry ON vpn_session (expires_at) WHERE revoked_at IS NULL;
CREATE INDEX ix_session_revoked ON vpn_session (revoked_at) WHERE revoked_at IS NOT NULL;
