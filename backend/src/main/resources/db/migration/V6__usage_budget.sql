ALTER TABLE connections DROP CONSTRAINT connections_kind_check;
ALTER TABLE connections ADD CONSTRAINT connections_kind_check CHECK (kind IN ('github', 'anthropic'));

ALTER TABLE workspaces ADD COLUMN monthly_budget_usd numeric(10,2) NOT NULL DEFAULT 20 CHECK (monthly_budget_usd >= 0);

CREATE TABLE usage_records (
    id bigserial PRIMARY KEY,
    execution_id uuid NOT NULL REFERENCES agent_executions ON DELETE CASCADE,
    workspace_id uuid NOT NULL REFERENCES workspaces ON DELETE CASCADE,
    model text NOT NULL,
    input_tokens bigint NOT NULL CHECK (input_tokens >= 0),
    output_tokens bigint NOT NULL CHECK (output_tokens >= 0),
    cache_read_tokens bigint NOT NULL CHECK (cache_read_tokens >= 0),
    cost_usd numeric(10,4) NOT NULL CHECK (cost_usd >= 0),
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX usage_by_workspace_month ON usage_records (workspace_id, created_at);
