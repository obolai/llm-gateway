CREATE TABLE teams(
  id                   BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  name                 TEXT NOT NULL UNIQUE,
  monthly_budget_cents BIGINT NOT NULL DEFAULT 0,
  created_at           TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE keys(
  id                   BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  key_hash             TEXT NOT NULL UNIQUE,
  team_id              BIGINT NOT NULL REFERENCES teams(id),
  -- comma-separated logical model names; '*' = unrestricted (phase-3 registry resolves aliases)
  model_allowlist      TEXT NOT NULL,
  daily_budget_cents   BIGINT NOT NULL DEFAULT 0,
  rpm_limit            INTEGER NOT NULL DEFAULT 0,
  revoked_at           TIMESTAMPTZ,
  created_at           TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX keys_team_idx ON keys(team_id);

-- Filled by the live phase-5 metering consumer; ttft_ms is NULL when no byte
-- ever arrived (the gateway's -1 sentinel maps to NULL on insert).
CREATE TABLE usage_events(
  id                            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  key_id                        BIGINT NOT NULL,
  team_id                       BIGINT NOT NULL,
  session_id                    TEXT,
  logical_model                 TEXT NOT NULL,
  provider_model                TEXT NOT NULL,
  provider                      TEXT NOT NULL,
  input_tokens                  BIGINT NOT NULL,
  output_tokens                 BIGINT NOT NULL,
  cache_creation_input_tokens   BIGINT NOT NULL,
  cache_read_input_tokens       BIGINT NOT NULL,
  cost_micros                   BIGINT NOT NULL,
  price_book_version            TEXT NOT NULL,
  ttft_ms                       BIGINT,
  latency_ms                    BIGINT NOT NULL,
  status                        INTEGER NOT NULL,
  route_reason                  TEXT NOT NULL,
  ts                            TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX usage_events_key_ts_idx ON usage_events(key_id, ts);
CREATE INDEX usage_events_team_ts_idx ON usage_events(team_id, ts);

CREATE TABLE admin_audit(
  id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  actor       TEXT NOT NULL,
  action      TEXT NOT NULL,
  entity      TEXT NOT NULL,
  detail_json TEXT NOT NULL,
  ts          TIMESTAMPTZ NOT NULL DEFAULT now()
);
