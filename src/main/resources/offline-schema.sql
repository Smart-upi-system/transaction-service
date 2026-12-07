CREATE TABLE IF NOT EXISTS offline_submission (
    id uuid PRIMARY KEY,
    submitted_by varchar(36) NOT NULL,
    voucher_id uuid NOT NULL,
    packet varchar(1200) NOT NULL,
    packet_hash char(64) NOT NULL,
    status varchar(16) NOT NULL CHECK (status IN ('PENDING', 'SETTLED', 'REJECTED')),
    created_at timestamptz NOT NULL DEFAULT now(),
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    lease_id uuid,
    settled_at varchar(40),
    failure_code varchar(40),
    UNIQUE (submitted_by, packet_hash)
);
CREATE INDEX IF NOT EXISTS offline_submission_due
    ON offline_submission(next_attempt_at) WHERE status = 'PENDING';
