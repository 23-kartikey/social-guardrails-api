package com.assignment.social_guardrails_api.scheduler;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import com.assignment.social_guardrails_api.service.NotificationService;
import com.assignment.social_guardrails_api.service.NotificationDeliveryStore;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class NotificationScheduler {
    private static final DefaultRedisScript<List> CLAIM=new DefaultRedisScript<>("""
        local id=redis.call('RPOP',KEYS[1]); if not id then return {} end
        local payload=redis.call('HGET',KEYS[3],id); if not payload then return {} end
        local t=redis.call('TIME'); local now=t[1]*1000+math.floor(t[2]/1000)
        redis.call('ZADD',KEYS[2],now+tonumber(ARGV[1]),id)
        return {id,payload}
        """,List.class);
    private static final DefaultRedisScript<Long> ACK=new DefaultRedisScript<>("""
        if redis.call('ZREM',KEYS[1],ARGV[1])==0 then return 0 end
        redis.call('HDEL',KEYS[2],ARGV[1]); redis.call('HDEL',KEYS[3],ARGV[1])
        return 1
        """,Long.class);
    private static final DefaultRedisScript<Long> RETRY=new DefaultRedisScript<>("""
        if redis.call('ZREM',KEYS[1],ARGV[1])==0 then return 0 end
        local attempts=redis.call('HINCRBY',KEYS[3],ARGV[1],1)
        if attempts>=tonumber(ARGV[2]) then
          local payload=redis.call('HGET',KEYS[4],ARGV[1]) or ''
          redis.call('LPUSH',KEYS[6],ARGV[1]..'|'..payload..'|'..ARGV[5])
          redis.call('HDEL',KEYS[3],ARGV[1]); redis.call('HDEL',KEYS[4],ARGV[1])
          return 2
        end
        local t=redis.call('TIME'); local now=t[1]*1000+math.floor(t[2]/1000)
        local backoff=math.min(tonumber(ARGV[4]),tonumber(ARGV[3])*2^(attempts-1))
        redis.call('ZADD',KEYS[5],now+backoff,ARGV[1]); return 1
        """,Long.class);
    private static final DefaultRedisScript<Long> DEFER=new DefaultRedisScript<>("""
        if redis.call('ZREM',KEYS[1],ARGV[1])==0 then return 0 end
        local t=redis.call('TIME'); local now=t[1]*1000+math.floor(t[2]/1000)
        redis.call('ZADD',KEYS[2],now+tonumber(ARGV[2]),ARGV[1]); return 1
        """,Long.class);
    private static final DefaultRedisScript<List> DUE=new DefaultRedisScript<>("""
        local t=redis.call('TIME'); local now=t[1]*1000+math.floor(t[2]/1000)
        return redis.call('ZRANGEBYSCORE',KEYS[1],'-inf',now,'LIMIT',0,ARGV[1])
        """,List.class);
    private static final DefaultRedisScript<Long> REQUEUE=new DefaultRedisScript<>("""
        if redis.call('ZREM',KEYS[1],ARGV[1])==0 then return 0 end
        redis.call('LPUSH',KEYS[2],ARGV[1]); return 1
        """,Long.class);
    private static final DefaultRedisScript<Long> UNLOCK=new DefaultRedisScript<>(
        "if redis.call('GET',KEYS[1])==ARGV[1] then return redis.call('DEL',KEYS[1]) end return 0",Long.class);
    private final StringRedisTemplate redis;
    private final NotificationService sender;
    private final MeterRegistry metrics;
    private final NotificationDeliveryStore deliveries;
    private final String prefix;
    private final int batchSize;
    private final int maxAttempts;
    private final long visibilityMs;
    private final long retryInitialMs;
    private final long retryMaxMs;

    @Autowired
    public NotificationScheduler(StringRedisTemplate redis,NotificationService sender,MeterRegistry metrics,
            NotificationDeliveryStore deliveries,
            @Value("${notifications.batch-size:100}") int batchSize,
            @Value("${notifications.max-attempts:5}") int maxAttempts,
            @Value("${notifications.visibility-ms:60000}") long visibilityMs,
            @Value("${notifications.retry-initial-ms:1000}") long retryInitialMs,
            @Value("${notifications.retry-max-ms:300000}") long retryMaxMs) {
        this(redis,sender,metrics,deliveries,"notifications",batchSize,maxAttempts,visibilityMs,retryInitialMs,retryMaxMs);
    }
    public NotificationScheduler(StringRedisTemplate redis,NotificationService sender,MeterRegistry metrics,
            NotificationDeliveryStore deliveries,
            String prefix,int batchSize,int maxAttempts,long visibilityMs,long retryInitialMs,long retryMaxMs) {
        this.redis=redis; this.sender=sender; this.metrics=metrics; this.deliveries=deliveries; this.prefix=prefix;
        this.batchSize=batchSize; this.maxAttempts=maxAttempts;
        this.visibilityMs=visibilityMs; this.retryInitialMs=retryInitialMs; this.retryMaxMs=retryMaxMs;
        Gauge.builder("notification.dead",this,s -> s.listSize("dead")).register(metrics);
        Gauge.builder("notification.pending",this,s -> s.listSize("pending")).register(metrics);
    }
    private String key(String suffix) { return prefix+":"+suffix; }
    private double listSize(String suffix) {
        Long value=redis.opsForList().size(key(suffix)); return value==null ? 0 : value;
    }
    private List<String> retryKeys() {
        return List.of(key("processing"),key("pending"),key("attempts"),
            key("payload"),key("delayed"),key("dead"));
    }

    @Scheduled(fixedDelayString="${notifications.batch-delay-ms:300000}")
    public void notificationSweep() {
        String owner=UUID.randomUUID().toString();
        if(!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key("worker-lock"),owner,Duration.ofMinutes(4)))) return;
        try {
            recoverExpired();
            List<Message> claimed=new ArrayList<>();
            for(int i=0;i<batchSize;i++) {
                List<?> result=redis.execute(CLAIM,List.of(key("pending"),key("processing"),key("payload")),
                    String.valueOf(visibilityMs));
                if(result==null || result.isEmpty()) break;
                String[] parts=result.get(1).toString().split("\\|",2);
                if(parts.length==2) claimed.add(new Message(result.get(0).toString(),parts[0],parts[1]));
            }
            Map<String,List<Message>> grouped=new LinkedHashMap<>();
            for(Message message:claimed) grouped.computeIfAbsent(message.userId(),ignored -> new ArrayList<>()).add(message);
            for(var group:grouped.entrySet()) deliver(group.getKey(),group.getValue());
        } finally { redis.execute(UNLOCK,List.of(key("worker-lock")),owner); }
    }

    private void deliver(String userId,List<Message> messages) {
        String cooldown="user:"+userId+":notif_cooldown";
        Long remaining=redis.getExpire(cooldown,java.util.concurrent.TimeUnit.MILLISECONDS);
        if((remaining!=null && remaining>0) || deliveries.recentlyDelivered(Long.parseLong(userId))) {
            for(Message message:messages) redis.execute(DEFER,List.of(key("processing"),key("delayed")),
                message.id(),String.valueOf(remaining!=null && remaining>0 ? remaining : 900000));
            return;
        }
        String text=messages.size()==1 ? messages.get(0).text() :
            "Summarized Push Notification: "+messages.get(0).text()+" and "+(messages.size()-1)+" others interacted with your posts";
        try {
            sender.sendNotification(text);
            deliveries.record(Long.parseLong(userId));
            redis.opsForValue().set(cooldown,"1",Duration.ofMinutes(15));
            for(Message message:messages) redis.execute(ACK,
                List.of(key("processing"),key("payload"),key("attempts")),message.id());
            metrics.counter("notification.delivered").increment();
        } catch(RuntimeException failure) {
            for(Message message:messages) retry(message.id(),failure.getClass().getSimpleName());
        }
    }

    private void recoverExpired() {
        List<?> expired=redis.execute(DUE,List.of(key("processing")),String.valueOf(batchSize));
        if(expired!=null) for(Object id:expired) retry(id.toString(),"lease expired");
        List<?> ready=redis.execute(DUE,List.of(key("delayed")),String.valueOf(batchSize));
        if(ready!=null) for(Object id:ready) redis.execute(REQUEUE,
            List.of(key("delayed"),key("pending")),id.toString());
    }

    private void retry(String id,String reason) {
        Long result=redis.execute(RETRY,retryKeys(),id,String.valueOf(maxAttempts),
            String.valueOf(retryInitialMs),String.valueOf(retryMaxMs),reason);
        if(Long.valueOf(1).equals(result)) metrics.counter("notification.retries").increment();
        if(Long.valueOf(2).equals(result)) metrics.counter("notification.dead.letters").increment();
    }
    private record Message(String id,String userId,String text) { }
}
