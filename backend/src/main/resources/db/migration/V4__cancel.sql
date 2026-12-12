ALTER TABLE tasks DROP CONSTRAINT tasks_status_check;
ALTER TABLE tasks ADD CONSTRAINT tasks_status_check
    CHECK (status IN ('queued', 'running', 'completed', 'failed', 'cancelled'));

ALTER TABLE agent_executions DROP CONSTRAINT agent_executions_status_check;
ALTER TABLE agent_executions ADD CONSTRAINT agent_executions_status_check
    CHECK (status IN ('queued', 'running', 'waiting_approval', 'completed', 'failed', 'cancelled'));

ALTER TABLE agent_executions ADD COLUMN cancel_requested_at timestamptz;

CREATE INDEX execution_events_by_execution ON execution_events (execution_id, id);
