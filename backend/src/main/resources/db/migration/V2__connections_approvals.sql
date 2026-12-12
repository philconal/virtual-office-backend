CREATE TABLE connections (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    workspace_id uuid NOT NULL REFERENCES workspaces ON DELETE CASCADE,
    kind text NOT NULL CHECK (kind IN ('github')),
    name text NOT NULL,
    credentials bytea NOT NULL,
    meta jsonb NOT NULL DEFAULT '{}',
    tool_catalog jsonb NOT NULL DEFAULT '[]',
    created_by uuid REFERENCES users ON DELETE SET NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE agent_approvals (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    execution_id uuid NOT NULL REFERENCES agent_executions ON DELETE CASCADE,
    tool text NOT NULL,
    args jsonb NOT NULL DEFAULT '{}',
    status text NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'approved', 'rejected')),
    reason text,
    decided_by uuid REFERENCES users ON DELETE SET NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    decided_at timestamptz
);

ALTER TABLE agent_executions DROP CONSTRAINT agent_executions_status_check;
ALTER TABLE agent_executions ADD CONSTRAINT agent_executions_status_check
    CHECK (status IN ('queued', 'running', 'waiting_approval', 'completed', 'failed'));

DROP INDEX one_running_per_agent;
CREATE UNIQUE INDEX one_running_per_agent ON agent_executions (agent_id) WHERE status IN ('running', 'waiting_approval');

ALTER TABLE agent_approvals ADD COLUMN resumed_at timestamptz;
