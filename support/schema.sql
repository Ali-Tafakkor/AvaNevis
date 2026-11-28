CREATE TABLE IF NOT EXISTS reports (
    id TEXT PRIMARY KEY,
    received_at TEXT NOT NULL,
    body TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS reports_received ON reports (received_at);
