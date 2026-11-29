ALTER TABLE session_checkpoints ADD COLUMN executionTargetKey TEXT;
ALTER TABLE agent_turn_runs ADD COLUMN executionTargetKey TEXT;
ALTER TABLE subagent_runs ADD COLUMN executionTargetKey TEXT;
ALTER TABLE subagent_runs ADD COLUMN executionLease TEXT;
ALTER TABLE subagent_runs ADD COLUMN pendingExecutionTargetKey TEXT;
ALTER TABLE subagent_runs ADD COLUMN pendingExecutionLease TEXT;
