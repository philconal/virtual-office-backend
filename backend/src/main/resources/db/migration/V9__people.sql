ALTER TABLE connections DROP CONSTRAINT connections_kind_check;
ALTER TABLE connections ADD CONSTRAINT connections_kind_check CHECK (kind IN ('github', 'anthropic', 'microsoft'));

-- Một agent tối đa một người; một người (object id Entra) tối đa một agent mỗi workspace (FR-11.2).
CREATE TABLE person_links (
    agent_id uuid PRIMARY KEY REFERENCES agents ON DELETE CASCADE,
    workspace_id uuid NOT NULL REFERENCES workspaces ON DELETE CASCADE,
    connection_id uuid NOT NULL REFERENCES connections ON DELETE CASCADE,
    aad_object_id text NOT NULL,
    email text NOT NULL,
    display_name text NOT NULL,
    consent text NOT NULL DEFAULT 'pending' CHECK (consent IN ('pending', 'accepted', 'paused', 'revoked')),
    consent_token_hash text NOT NULL UNIQUE,
    -- Hạn của link chỉ áp khi còn pending; sau khi đồng ý, người đó dùng lại link để tạm dừng/rút lại.
    consent_expires_at timestamptz NOT NULL,
    consented_at timestamptz,
    created_by uuid REFERENCES users ON DELETE SET NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (workspace_id, aad_object_id)
);

-- Chỉ trạng thái hiện tại, không lịch sử (NFR-5); mất liên kết là mất trạng thái.
CREATE TABLE person_status (
    agent_id uuid PRIMARY KEY REFERENCES person_links ON DELETE CASCADE,
    availability text NOT NULL CHECK (availability IN
        ('available', 'busy', 'in_meeting', 'dnd', 'away', 'offline', 'out_of_office', 'unknown')),
    activity text,
    busy_until timestamptz,
    next_busy_at timestamptz,
    updated_at timestamptz NOT NULL DEFAULT now()
);
