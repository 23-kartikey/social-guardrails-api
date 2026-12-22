ALTER TABLE comments ADD COLUMN IF NOT EXISTS reservation_id uuid;
CREATE UNIQUE INDEX IF NOT EXISTS ux_comments_reservation_id ON comments(reservation_id) WHERE reservation_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS ix_comments_post_author ON comments(post_id, author_id);
CREATE INDEX IF NOT EXISTS ix_posts_author_id ON posts(author_id, id);

CREATE TABLE IF NOT EXISTS post_bot_quota (
    post_id bigint PRIMARY KEY REFERENCES posts(id),
    committed_count integer NOT NULL DEFAULT 0 CHECK (committed_count >= 0 AND committed_count <= 100)
);
INSERT INTO post_bot_quota(post_id, committed_count)
SELECT c.post_id, count(*)::integer FROM comments c JOIN bots b ON b.id=c.author_id
GROUP BY c.post_id ON CONFLICT (post_id) DO NOTHING;

CREATE TABLE IF NOT EXISTS notification_outbox (
    id uuid PRIMARY KEY,
    comment_id bigint NOT NULL UNIQUE REFERENCES comments(id),
    user_id bigint NOT NULL REFERENCES users(id),
    message text NOT NULL,
    status varchar(20) NOT NULL,
    attempts integer NOT NULL DEFAULT 0,
    next_attempt_at timestamptz NOT NULL DEFAULT now(),
    lock_token uuid,
    locked_until timestamptz,
    last_error varchar(500),
    created_at timestamptz NOT NULL DEFAULT now(),
    processed_at timestamptz
);
CREATE INDEX IF NOT EXISTS ix_outbox_ready ON notification_outbox(status, next_attempt_at, id);
CREATE INDEX IF NOT EXISTS ix_outbox_lease ON notification_outbox(status, locked_until);
CREATE INDEX IF NOT EXISTS ix_outbox_processed ON notification_outbox(processed_at) WHERE status='PUBLISHED';
