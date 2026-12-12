ALTER TABLE agents
    ADD COLUMN avatar_color text NOT NULL DEFAULT '#8fa8c8',
    ADD COLUMN desk_seat text,
    ADD COLUMN max_steps int NOT NULL DEFAULT 12 CHECK (max_steps BETWEEN 1 AND 50),
    ADD COLUMN archived_at timestamptz;

UPDATE agents a SET desk_seat = 'workspace-' || s.n
FROM (SELECT id, row_number() OVER (PARTITION BY workspace_id ORDER BY slug) AS n FROM agents) s
WHERE a.id = s.id AND s.n <= 3;

CREATE UNIQUE INDEX agents_desk_seat_unique ON agents (workspace_id, desk_seat) WHERE archived_at IS NULL;

CREATE TABLE workspace_events (
    id bigserial PRIMARY KEY,
    workspace_id uuid NOT NULL REFERENCES workspaces ON DELETE CASCADE,
    type text NOT NULL,
    agent_slug text,
    payload jsonb NOT NULL DEFAULT '{}',
    created_at timestamptz NOT NULL DEFAULT now()
);
