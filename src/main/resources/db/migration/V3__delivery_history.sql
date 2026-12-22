CREATE TABLE IF NOT EXISTS notification_delivery (
    user_id bigint PRIMARY KEY REFERENCES users(id),
    last_delivered_at timestamptz NOT NULL
);
CREATE INDEX IF NOT EXISTS ix_comments_post_created ON comments(post_id, created_at DESC);
