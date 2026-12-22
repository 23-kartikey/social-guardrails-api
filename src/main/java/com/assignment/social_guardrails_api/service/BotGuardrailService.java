package com.assignment.social_guardrails_api.service;

import java.util.List;
import java.util.UUID;
import com.assignment.social_guardrails_api.exception.BotCommentLimitException;
import com.assignment.social_guardrails_api.exception.BotCommentLimitException.Reason;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

@Service
public class BotGuardrailService {
    private static final String PENDING="bot:reservations:pending";
    private static final DefaultRedisScript<Long> RESERVE=new DefaultRedisScript<>("""
        local t=redis.call('TIME'); local now=t[1]*1000+math.floor(t[2]/1000)
        redis.call('SETNX',KEYS[1],ARGV[6])
        if tonumber(redis.call('GET',KEYS[1]))>=tonumber(ARGV[1]) then return 1 end
        if redis.call('EXISTS',KEYS[2])==1 then return 2 end
        redis.call('ZREMRANGEBYSCORE',KEYS[3],'-inf',now-tonumber(ARGV[2]))
        if redis.call('ZCARD',KEYS[3])>=tonumber(ARGV[3]) then return 3 end
        redis.call('INCR',KEYS[1])
        redis.call('SET',KEYS[2],ARGV[4],'PX',ARGV[5])
        redis.call('ZADD',KEYS[3],now,ARGV[4]); redis.call('PEXPIRE',KEYS[3],ARGV[2])
        redis.call('ZADD',KEYS[4],now+tonumber(ARGV[7]),ARGV[8])
        return 0
        """,Long.class);
    private static final DefaultRedisScript<Long> COMPENSATE=new DefaultRedisScript<>("""
        if redis.call('ZREM',KEYS[4],ARGV[1])==0 then return 0 end
        if redis.call('GET',KEYS[2])==ARGV[2] then redis.call('DEL',KEYS[2]) end
        redis.call('ZREM',KEYS[3],ARGV[2])
        if tonumber(redis.call('GET',KEYS[1]) or '0')>0 then redis.call('DECR',KEYS[1]) end
        return 1
        """,Long.class);
    private static final DefaultRedisScript<Long> FINALIZE=new DefaultRedisScript<>(
        "return redis.call('ZREM',KEYS[1],ARGV[1])",Long.class);
    private final StringRedisTemplate redis;
    private final MeterRegistry metrics;
    private final int postLimit;
    private final int activityLimit;
    private final long windowMs;
    private final long cooldownMs;
    private final long recoveryGraceMs;

    public BotGuardrailService(StringRedisTemplate redis,MeterRegistry metrics,
            @Value("${guardrails.bot.post-limit:100}") int postLimit,
            @Value("${guardrails.bot.activity-limit:30}") int activityLimit,
            @Value("${guardrails.bot.activity-window-ms:3600000}") long windowMs,
            @Value("${guardrails.bot.cooldown-ms:600000}") long cooldownMs,
            @Value("${guardrails.bot.recovery-grace-ms:300000}") long recoveryGraceMs) {
        if(postLimit<1 || postLimit>100 || activityLimit<1 || windowMs<1 || cooldownMs<1 || recoveryGraceMs<30000)
            throw new IllegalArgumentException("Invalid bot guardrail configuration");
        this.redis=redis; this.metrics=metrics; this.postLimit=postLimit;
        this.activityLimit=activityLimit; this.windowMs=windowMs;
        this.cooldownMs=cooldownMs; this.recoveryGraceMs=recoveryGraceMs;
    }

    private List<String> keys(long postId,long botId,long userId) {
        return List.of("post:"+postId+":bot_count:v3", "cooldown:bot_"+botId+":user_"+userId,
            "bot:"+botId+":activity",PENDING);
    }

    public record Reservation(UUID id,long postId,long botId,long userId) {
        public String member() { return id+":"+postId+":"+botId+":"+userId; }
        public static Reservation parse(String member) {
            String[] values=member.split(":",4);
            return new Reservation(UUID.fromString(values[0]),Long.parseLong(values[1]),
                Long.parseLong(values[2]),Long.parseLong(values[3]));
        }
    }

    public Reservation reserve(long postId,long botId,long userId,int committedCount) {
        Reservation reservation=new Reservation(UUID.randomUUID(),postId,botId,userId);
        Long result=redis.execute(RESERVE,keys(postId,botId,userId),
            String.valueOf(postLimit),String.valueOf(windowMs),String.valueOf(activityLimit),
            reservation.id().toString(),String.valueOf(cooldownMs),String.valueOf(committedCount),
            String.valueOf(recoveryGraceMs),reservation.member());
        if(result==null) throw new IllegalStateException("Redis reservation returned no result");
        if(result!=0) {
            Reason reason=result==1 ? Reason.POST_QUOTA : result==2 ? Reason.COOLDOWN : Reason.ACTIVITY;
            metrics.counter("guardrail.bot.rejected","reason",reason.name().toLowerCase()).increment();
            long retry=result==1 ? 0 : Math.max(1,(result==2 ? cooldownMs : windowMs)/1000);
            throw new BotCommentLimitException(reason,retry);
        }
        metrics.counter("guardrail.bot.reserved").increment();
        return reservation;
    }

    public boolean compensate(Reservation reservation) {
        Long result=redis.execute(COMPENSATE,keys(reservation.postId(),reservation.botId(),reservation.userId()),
            reservation.member(),reservation.id().toString());
        if(Long.valueOf(1).equals(result)) metrics.counter("guardrail.bot.compensated").increment();
        return Long.valueOf(1).equals(result);
    }

    public boolean finalizeReservation(Reservation reservation) {
        return Long.valueOf(1).equals(redis.execute(FINALIZE,List.of(PENDING),reservation.member()));
    }

    public List<Reservation> expired(int batchSize) {
        // Scores are generated by Redis TIME; using local time is safe only after the grace period.
        var due=redis.opsForZSet().rangeByScore(PENDING,0,System.currentTimeMillis(),0,batchSize);
        return due==null ? List.of() : due.stream().map(Reservation::parse).toList();
    }
}
