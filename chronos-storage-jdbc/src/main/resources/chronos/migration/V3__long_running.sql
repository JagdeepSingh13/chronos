-- Older runs have no recorded plan. Keep the original name/version lookup for them.
ALTER TABLE chronos.workflow_run ADD COLUMN plan jsonb;
ALTER TABLE chronos.workflow_wait ADD COLUMN step_id text;
CREATE INDEX buffered_signals ON chronos.run_signal(run_id, signal_key, received_at, delivery_id)
    WHERE disposition = 'BUFFERED';
