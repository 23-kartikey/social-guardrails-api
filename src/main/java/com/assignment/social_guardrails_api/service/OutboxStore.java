package com.assignment.social_guardrails_api.service;

import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class OutboxStore {
    public record Claimed(UUID id,long userId,String message,int attempts,UUID lockToken) { }
    private final JdbcTemplate jdbc;
    private final int maxAttempts;
    private final long leaseMs;
    private final long initialBackoffMs;
    private final long maxBackoffMs;

    public OutboxStore(JdbcTemplate jdbc,
            @Value("${notifications.outbox-max-attempts:8}") int maxAttempts,
            @Value("${notifications.outbox-lease-ms:30000}") long leaseMs,
            @Value("${notifications.outbox-initial-backoff-ms:1000}") long initialBackoffMs,
            @Value("${notifications.outbox-max-backoff-ms:300000}") long maxBackoffMs) {
        this.jdbc=jdbc; this.maxAttempts=maxAttempts; this.leaseMs=leaseMs;
        this.initialBackoffMs=initialBackoffMs; this.maxBackoffMs=maxBackoffMs;
    }

    @Transactional
    public List<Claimed> claim(int limit) {
        jdbc.update("""
            UPDATE notification_outbox SET status='DEAD',last_error='processing lease expired after retry limit',
              lock_token=NULL,locked_until=NULL
            WHERE status='PROCESSING' AND locked_until<=now() AND attempts>=?
            """,maxAttempts);
        UUID token=UUID.randomUUID();
        return jdbc.query("""
            WITH ready AS (
              SELECT id FROM notification_outbox
              WHERE (status='PENDING' AND next_attempt_at<=now())
                 OR (status='PROCESSING' AND locked_until<=now() AND attempts<?)
              ORDER BY next_attempt_at,id LIMIT ? FOR UPDATE SKIP LOCKED
            )
            UPDATE notification_outbox o SET status='PROCESSING',attempts=attempts+1,
              lock_token=?,locked_until=now()+(? * interval '1 millisecond')
            FROM ready WHERE o.id=ready.id
            RETURNING o.id,o.user_id,o.message,o.attempts,o.lock_token
            """,(rs,row) -> new Claimed(rs.getObject("id",UUID.class),rs.getLong("user_id"),
                rs.getString("message"),rs.getInt("attempts"),rs.getObject("lock_token",UUID.class)),
            maxAttempts,limit,token,leaseMs);
    }

    public boolean published(Claimed event) {
        return jdbc.update("""
            UPDATE notification_outbox SET status='PUBLISHED',processed_at=now(),lock_token=NULL,
              locked_until=NULL,last_error=NULL WHERE id=? AND status='PROCESSING' AND lock_token=?
            """,event.id(),event.lockToken())==1;
    }

    public boolean failed(Claimed event,Throwable failure) {
        boolean dead=event.attempts()>=maxAttempts;
        long shift=Math.min(20,Math.max(0,event.attempts()-1));
        long delay=Math.min(maxBackoffMs,initialBackoffMs*(1L<<shift));
        String reason=(failure.getClass().getSimpleName()+": "+failure.getMessage());
        if(reason.length()>500) reason=reason.substring(0,500);
        return jdbc.update("""
            UPDATE notification_outbox SET status=?,last_error=?,lock_token=NULL,locked_until=NULL,
              next_attempt_at=now()+(? * interval '1 millisecond')
            WHERE id=? AND status='PROCESSING' AND lock_token=?
            """,dead ? "DEAD" : "PENDING",reason,delay,event.id(),event.lockToken())==1;
    }

    public long count(String status) {
        Long value=jdbc.queryForObject("SELECT count(*) FROM notification_outbox WHERE status=?",Long.class,status);
        return value==null ? 0 : value;
    }

    public int cleanupPublished(int retentionDays,int batchSize) {
        return jdbc.update("""
            DELETE FROM notification_outbox WHERE id IN (
              SELECT id FROM notification_outbox WHERE status='PUBLISHED'
                AND processed_at < now()-(? * interval '1 day') LIMIT ?)
            """,retentionDays,batchSize);
    }
}
