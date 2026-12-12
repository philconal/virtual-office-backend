-- Nhóm: một leader, nhiều thành viên, một quy trình (FR-1.1). Leader không bắt buộc nằm trong team_members (FR-1.2),
-- nên leader là cột riêng chứ không phải một dòng thành viên có cờ.
CREATE TABLE teams (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    workspace_id uuid NOT NULL REFERENCES workspaces ON DELETE CASCADE,
    name text NOT NULL,
    -- App chỉ lưu trữ agent và quy trình, không xoá cứng; xoá cứng chỉ xảy ra khi xoá cả workspace. CASCADE để lần xoá
    -- đó không vấp khoá ngoại (thiếu nó, DELETE workspace báo lỗi team_members/teams vì thứ tự cascade).
    leader_agent_id uuid NOT NULL REFERENCES agents ON DELETE CASCADE,
    workflow_id uuid NOT NULL REFERENCES workflows ON DELETE CASCADE,
    created_at timestamptz NOT NULL DEFAULT now(),
    archived_at timestamptz
);

CREATE INDEX teams_by_workspace ON teams (workspace_id);
-- Tra "agent này đang lead nhóm nào" mỗi lần tạo task (snapshot roster).
CREATE INDEX teams_by_leader ON teams (leader_agent_id) WHERE archived_at IS NULL;
-- Lưu trữ quy trình phải biết nó còn nhóm nào dùng không.
CREATE INDEX teams_by_workflow ON teams (workflow_id) WHERE archived_at IS NULL;

-- Một agent ở được nhiều nhóm (FR-1.2): khoá chính là cặp, không UNIQUE trên agent_id.
CREATE TABLE team_members (
    team_id uuid NOT NULL REFERENCES teams ON DELETE CASCADE,
    agent_id uuid NOT NULL REFERENCES agents ON DELETE CASCADE,
    PRIMARY KEY (team_id, agent_id)
);
