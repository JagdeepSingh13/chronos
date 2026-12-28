CREATE TABLE chronos.workflow_run (
    id uuid PRIMARY KEY,
    name text NOT NULL,
    definition_version integer NOT NULL CHECK (definition_version > 0),
    business_key text NOT NULL,
    input jsonb NOT NULL,
    status text NOT NULL CHECK (status IN ('ACTIVE','WAITING','COMPLETED','FAILED','REVIEW','CANCELLING','CANCELLED','COMPENSATING')),
    next_index integer NOT NULL DEFAULT 0 CHECK (next_index >= 0),
    revision bigint NOT NULL DEFAULT 0 CHECK (revision >= next_index),
    failure text,
    terminal_target text,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (name, business_key)
);

CREATE TABLE chronos.workflow_task (
    id uuid PRIMARY KEY,
    run_id uuid NOT NULL REFERENCES chronos.workflow_run,
    step_index integer NOT NULL CHECK (step_index >= 0),
    step_id text NOT NULL,
    direction text NOT NULL DEFAULT 'FORWARD' CHECK (direction IN ('FORWARD','COMPENSATE')),
    state text NOT NULL CHECK (state IN ('READY','LEASED','SUCCEEDED','FAILED','BLOCKED','CANCELLED')),
    available_at timestamptz NOT NULL DEFAULT now(),
    attempt integer NOT NULL DEFAULT 0 CHECK (attempt >= 0),
    owner text,
    generation bigint NOT NULL DEFAULT 0 CHECK (generation >= 0),
    lease_until timestamptz,
    output jsonb,
    last_error text,
    UNIQUE (run_id, direction, step_index),
    CHECK (state <> 'LEASED' OR (owner IS NOT NULL AND lease_until IS NOT NULL))
);
CREATE UNIQUE INDEX current_task ON chronos.workflow_task(run_id) WHERE state IN ('READY','LEASED','BLOCKED');
CREATE INDEX due_tasks ON chronos.workflow_task(available_at,id) WHERE state = 'READY';
CREATE INDEX expired_leases ON chronos.workflow_task(lease_until,id) WHERE state = 'LEASED';

CREATE TABLE chronos.run_event (
    run_id uuid NOT NULL REFERENCES chronos.workflow_run,
    sequence bigint NOT NULL CHECK (sequence >= 0),
    kind text NOT NULL,
    step_id text,
    task_id uuid REFERENCES chronos.workflow_task,
    attempt integer,
    request_id text,
    detail jsonb,
    occurred_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (run_id, sequence),
    UNIQUE (run_id, kind, request_id)
);

CREATE TABLE chronos.run_signal (
    run_id uuid NOT NULL REFERENCES chronos.workflow_run,
    delivery_id text NOT NULL,
    signal_key text NOT NULL,
    payload jsonb NOT NULL,
    received_at timestamptz NOT NULL DEFAULT now(),
    disposition text NOT NULL,
    PRIMARY KEY (run_id, delivery_id)
);

CREATE TABLE chronos.workflow_wait (
    run_id uuid NOT NULL REFERENCES chronos.workflow_run,
    step_index integer NOT NULL CHECK (step_index >= 0),
    signal_key text,
    due_at timestamptz NOT NULL,
    state text NOT NULL CHECK (state IN ('OPEN','SIGNALED','TIMED_OUT','CANCELLED')),
    consumed_delivery_id text,
    PRIMARY KEY (run_id, step_index),
    UNIQUE (run_id, consumed_delivery_id),
    FOREIGN KEY (run_id, consumed_delivery_id) REFERENCES chronos.run_signal
);
CREATE UNIQUE INDEX current_wait ON chronos.workflow_wait(run_id) WHERE state = 'OPEN';
CREATE INDEX due_waits ON chronos.workflow_wait(due_at,run_id) WHERE state = 'OPEN';
