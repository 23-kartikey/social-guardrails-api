package com.assignment.social_guardrails_api.service;

import com.assignment.social_guardrails_api.exception.BotCommentLimitException;
import com.assignment.social_guardrails_api.exception.BotCommentLimitException.Reason;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class PostBotQuotaService {
    private final JdbcTemplate jdbc;
    private final int limit;
    public PostBotQuotaService(JdbcTemplate jdbc,@Value("${guardrails.bot.post-limit:100}") int limit) {
        this.jdbc=jdbc; this.limit=limit;
    }
    // Called inside the comment transaction. The row lock serializes all bot writes to one post.
    public int lockAndCount(long postId) {
        var counts=jdbc.query("SELECT committed_count FROM post_bot_quota WHERE post_id=? FOR UPDATE",
            (rs,row) -> rs.getInt(1),postId);
        Integer count;
        if(counts.isEmpty()) {
            jdbc.update("""
                INSERT INTO post_bot_quota(post_id,committed_count)
                SELECT ?,count(*) FROM comments c JOIN bots b ON b.id=c.author_id WHERE c.post_id=?
                ON CONFLICT (post_id) DO NOTHING
                """,postId,postId);
            count=jdbc.queryForObject("SELECT committed_count FROM post_bot_quota WHERE post_id=? FOR UPDATE",
                Integer.class,postId);
        } else count=counts.get(0);
        if(count==null) throw new IllegalStateException("Missing post quota row");
        if(count>=limit) throw new BotCommentLimitException(Reason.POST_QUOTA,0);
        return count;
    }
    public void recordCommitted(long postId) {
        jdbc.update("UPDATE post_bot_quota SET committed_count=committed_count+1 WHERE post_id=?",postId);
    }
    public void lockForRecovery(long postId) {
        jdbc.queryForObject("SELECT committed_count FROM post_bot_quota WHERE post_id=? FOR UPDATE",
            Integer.class,postId);
    }
}
