CREATE TABLE receipt (
    event_id uuid PRIMARY KEY,
    created_at timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX receipt_created ON receipt(created_at);

CREATE TABLE seen (
    scope text NOT NULL,
    subject text NOT NULL,
    day date NOT NULL,
    expires_at timestamptz NOT NULL,
    PRIMARY KEY (scope, subject, day)
);
CREATE INDEX seen_expiry ON seen(expires_at);

CREATE TABLE daily (
    day date NOT NULL,
    metric text NOT NULL,
    dimension text NOT NULL DEFAULT '',
    value bigint NOT NULL,
    PRIMARY KEY (day, metric, dimension)
);
