package com.assignment.social_guardrails_api.scheduler;

import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class LegacyNotificationMigration {
    private static final DefaultRedisScript<Long> MOVE=new DefaultRedisScript<>("""
        local message=redis.call('RPOP',KEYS[1]); if not message then return 0 end
        redis.call('SET',KEYS[4],'1','PX',2592000000)
        redis.call('HSET',KEYS[2],ARGV[1],ARGV[2]..'|'..message)
        redis.call('LPUSH',KEYS[3],ARGV[1]); return 1
        """,Long.class);
    private final StringRedisTemplate redis;
    private final boolean enabled;
    public LegacyNotificationMigration(StringRedisTemplate redis,
            @Value("${notifications.migrate-legacy:true}") boolean enabled) {
        this.redis=redis; this.enabled=enabled;
    }
    @Scheduled(fixedDelayString="${notifications.legacy-migration-ms:60000}")
    public void migrate() {
        if(!enabled) return;
        try(var cursor=redis.scan(ScanOptions.scanOptions().match("user:*:pending_notifs").count(100).build())) {
            int keys=0;
            while(cursor.hasNext() && keys++<100) {
                String old=cursor.next();
                String[] parts=old.split(":");
                if(parts.length!=3) continue;
                try { Long.parseLong(parts[1]); } catch(NumberFormatException ex) { continue; }
                for(int i=0;i<100;i++) {
                    UUID id=UUID.randomUUID();
                    Long moved=redis.execute(MOVE,List.of(old,"notifications:payload","notifications:pending",
                        "notifications:dedupe:"+id),id.toString(),parts[1]);
                    if(!Long.valueOf(1).equals(moved)) break;
                }
            }
        }
    }
}
