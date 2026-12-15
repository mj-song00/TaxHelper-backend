BEGIN;

CREATE TABLE IF NOT EXISTS law_history.lookup_check (
    law_id text NOT NULL,
    as_of date NOT NULL,
    checked_at timestamptz,
    attempted_at timestamptz NOT NULL,
    version_ids jsonb,
    PRIMARY KEY (law_id, as_of),
    CHECK ((checked_at IS NULL) = (version_ids IS NULL)),
    CHECK (version_ids IS NULL OR jsonb_typeof(version_ids) = 'array')
);

COMMIT;
