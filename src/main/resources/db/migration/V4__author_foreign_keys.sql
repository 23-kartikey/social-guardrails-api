DO $$
BEGIN
  IF NOT EXISTS (
    SELECT 1 FROM pg_constraint WHERE conrelid='posts'::regclass AND contype='f'
      AND pg_get_constraintdef(oid) LIKE 'FOREIGN KEY (author_id)%'
  ) THEN
    ALTER TABLE posts ADD CONSTRAINT fk_posts_author
      FOREIGN KEY (author_id) REFERENCES users(id) NOT VALID;
  END IF;
  IF NOT EXISTS (
    SELECT 1 FROM pg_constraint WHERE conrelid='comments'::regclass AND contype='f'
      AND pg_get_constraintdef(oid) LIKE 'FOREIGN KEY (author_id)%'
  ) THEN
    ALTER TABLE comments ADD CONSTRAINT fk_comments_author
      FOREIGN KEY (author_id) REFERENCES author(id) NOT VALID;
  END IF;
END
$$;
