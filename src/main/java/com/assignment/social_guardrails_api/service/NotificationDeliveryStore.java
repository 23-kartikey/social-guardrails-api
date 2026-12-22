package com.assignment.social_guardrails_api.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class NotificationDeliveryStore {
    private final JdbcTemplate jdbc;
    public NotificationDeliveryStore(JdbcTemplate jdbc) { this.jdbc=jdbc; }
    public void record(long userId) {
        jdbc.update("""
            INSERT INTO notification_delivery(user_id,last_delivered_at) VALUES (?,now())
            ON CONFLICT (user_id) DO UPDATE SET last_delivered_at=excluded.last_delivered_at
            """,userId);
    }
    public boolean recentlyDelivered(long userId) {
        Boolean result=jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM notification_delivery
              WHERE user_id=? AND last_delivered_at>now()-interval '15 minutes')
            """,Boolean.class,userId);
        return Boolean.TRUE.equals(result);
    }
}
