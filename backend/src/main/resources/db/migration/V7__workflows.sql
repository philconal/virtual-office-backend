-- Quy trình có phiên bản: sửa = thêm dòng workflow_versions mới, không bao giờ UPDATE dòng cũ, vì yêu cầu đang chạy
-- ghim workflow_version_id và phải chạy hết theo đúng phiên bản đó (FR-2.2, FR-2.3).
CREATE TABLE workflows (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    workspace_id uuid NOT NULL REFERENCES workspaces ON DELETE CASCADE,
    name text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    archived_at timestamptz
);

CREATE INDEX workflows_by_workspace ON workflows (workspace_id);

CREATE TABLE workflow_versions (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    workflow_id uuid NOT NULL REFERENCES workflows ON DELETE CASCADE,
    version int NOT NULL CHECK (version >= 1),
    steps jsonb NOT NULL CHECK (jsonb_typeof(steps) = 'array'),
    created_by uuid REFERENCES users ON DELETE SET NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (workflow_id, version)
);
