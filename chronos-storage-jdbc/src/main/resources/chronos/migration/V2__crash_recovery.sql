-- Existing tasks have no evidence of a receiver contract. Never opt them in retroactively.
ALTER TABLE chronos.workflow_task ADD COLUMN idempotent boolean NOT NULL DEFAULT false;

-- Receiver-owned receipts deliberately outlive task history. The receiver commits its
-- local change and receipt together, independently of the worker's result transaction.
CREATE TABLE chronos.operation_receipt (
    operation_id uuid PRIMARY KEY,
    operation text NOT NULL,
    input jsonb NOT NULL,
    output jsonb,
    created_at timestamptz NOT NULL DEFAULT now()
);
