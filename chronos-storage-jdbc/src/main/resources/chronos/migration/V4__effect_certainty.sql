-- A successful replay or operator confirmation can settle an earlier lost response.
ALTER TABLE chronos.workflow_task ADD COLUMN effect_unknown boolean NOT NULL DEFAULT false;
-- Older attempted tasks cannot prove that every prior attempt was refused.
UPDATE chronos.workflow_task SET effect_unknown=true
WHERE attempt>0 AND state IN ('READY','LEASED','BLOCKED');

-- Keep the original reason when a later corrective action itself needs review.
ALTER TABLE chronos.workflow_run ADD COLUMN original_failure text;
UPDATE chronos.workflow_run SET original_failure=failure
WHERE status='COMPENSATING' AND terminal_target='FAILED';
