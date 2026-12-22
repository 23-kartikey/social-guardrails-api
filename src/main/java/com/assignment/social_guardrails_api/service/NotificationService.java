package com.assignment.social_guardrails_api.service;

import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

@Service
public class NotificationService {
    private static final Logger log=LoggerFactory.getLogger(NotificationService.class);
    private static final DefaultRedisScript<Long> ENQUEUE=new DefaultRedisScript<>("""
        if not redis.call('SET',KEYS[3],'1','NX','PX',ARGV[4]) then return 0 end
        redis.call('HSET',KEYS[2],ARGV[1],ARGV[2]..'|'..ARGV[3])
        redis.call('LPUSH',KEYS[1],ARGV[1])
        return 1
        """,Long.class);
    private final StringRedisTemplate redis;
    private final String prefix;
    private final long dedupeMs;

    @Autowired
    public NotificationService(StringRedisTemplate redis) { this(redis,"notifications",2592000000L); }
    public NotificationService(StringRedisTemplate redis,String prefix,long dedupeMs) {
        this.redis=redis; this.prefix=prefix; this.dedupeMs=dedupeMs;
    }

    public boolean enqueue(UUID eventId,long userId,String message) {
        return Long.valueOf(1).equals(redis.execute(ENQUEUE,List.of(prefix+":pending",prefix+":payload",
            prefix+":dedupe:"+eventId),eventId.toString(),String.valueOf(userId),message,
            String.valueOf(dedupeMs)));
    }

    // Retained for callers that create notifications outside the comment outbox.
    public void handleNotification(Long userId,String message) { enqueue(UUID.randomUUID(),userId,message); }

    /** Simulated sink: replace with a real provider whose request accepts event IDs for deduplication. */
    public void sendNotification(String message) { log.info("Simulated notification: {}",message); }
}
