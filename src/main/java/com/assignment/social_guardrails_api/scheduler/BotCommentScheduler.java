package com.assignment.social_guardrails_api.scheduler;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import com.assignment.social_guardrails_api.dto.CommentRequest;
import com.assignment.social_guardrails_api.entity.Bot;
import com.assignment.social_guardrails_api.entity.Post;
import com.assignment.social_guardrails_api.repository.BotRepository;
import com.assignment.social_guardrails_api.repository.CommentRepository;
import com.assignment.social_guardrails_api.repository.PostRepository;
import com.assignment.social_guardrails_api.service.CommentService;
import com.assignment.social_guardrails_api.service.NotificationDeliveryStore;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name="demo.enabled",havingValue="true")
public class BotCommentScheduler {
    private static final Logger log=LoggerFactory.getLogger(BotCommentScheduler.class);
    private static final String LOCK="scheduler:bot-comments";
    private static final String CURSOR="scheduler:bot-comments:cursor";
    private static final DefaultRedisScript<Long> RENEW=new DefaultRedisScript<>(
        "if redis.call('GET',KEYS[1])==ARGV[1] then return redis.call('PEXPIRE',KEYS[1],ARGV[2]) end return 0",Long.class);
    private static final DefaultRedisScript<Long> UNLOCK=new DefaultRedisScript<>(
        "if redis.call('GET',KEYS[1])==ARGV[1] then return redis.call('DEL',KEYS[1]) end return 0",Long.class);
    private final BotRepository bots;
    private final PostRepository posts;
    private final CommentRepository comments;
    private final CommentService commentService;
    private final NotificationDeliveryStore deliveries;
    private final StringRedisTemplate redis;
    private final MeterRegistry metrics;
    private final int batchSize;
    private final int scanPages;
    private final int pageSize;
    private final List<String> templates;
    private final ScheduledExecutorService heartbeat=Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread=new Thread(r,"bot-scheduler-lease"); thread.setDaemon(true); return thread;
    });

    @Autowired
    public BotCommentScheduler(BotRepository bots,PostRepository posts,CommentRepository comments,
            CommentService commentService,NotificationDeliveryStore deliveries,StringRedisTemplate redis,
            MeterRegistry metrics,@Value("${demo.batch-size:10}") int batchSize,
            @Value("${demo.scan-pages:5}") int scanPages,
            @Value("${demo.scan-page-size:100}") int pageSize,
            @Value("${demo.comment-templates:Interesting perspective!,Thanks for sharing.,Great discussion starter.}") String templates) {
        this.bots=bots; this.posts=posts; this.comments=comments; this.commentService=commentService;
        this.deliveries=deliveries; this.redis=redis; this.metrics=metrics;
        this.batchSize=batchSize; this.scanPages=scanPages; this.pageSize=pageSize;
        this.templates=Arrays.stream(templates.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    @PreDestroy public void close() { heartbeat.shutdownNow(); }

    @Scheduled(fixedDelayString="${demo.bot-comment-delay-ms:180000}")
    public void generateComments() {
        Timer.Sample timer=Timer.start(metrics);
        String owner=UUID.randomUUID().toString();
        if(!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(LOCK,owner,Duration.ofMinutes(2)))) {
            timer.stop(metrics.timer("scheduler.bot.comment.duration")); return;
        }
        AtomicBoolean lost=new AtomicBoolean(false);
        var renewal=heartbeat.scheduleAtFixedRate(() -> {
            try {
                if(!Long.valueOf(1).equals(redis.execute(RENEW,List.of(LOCK),owner,"120000"))) lost.set(true);
            } catch(RuntimeException failure) { lost.set(true); log.warn("Bot scheduler lease renewal failed",failure); }
        },30,30,TimeUnit.SECONDS);
        try {
            List<Bot> botBatch=bots.findAll(PageRequest.of(0,50)).getContent();
            if(botBatch.isEmpty() || templates.isEmpty()) return;
            int sent=0;
            String previous=redis.opsForValue().get(CURSOR);
            long cursor=Long.parseLong(previous==null ? "0" : previous);
            for(int page=0;page<scanPages && sent<batchSize && !lost.get();page++) {
                List<Post> batch=posts.findByIdGreaterThanOrderByIdAsc(cursor,PageRequest.of(0,pageSize));
                if(batch.isEmpty()) {
                    cursor=0;
                    batch=posts.findByIdGreaterThanOrderByIdAsc(cursor,PageRequest.of(0,pageSize));
                    if(batch.isEmpty()) break;
                }
                for(Post post:batch) {
                    if(sent>=batchSize || lost.get()) break;
                    cursor=post.getId();
                    try {
                        if(!eligible(post.getAuthorId())) continue;
                        CommentRequest request=new CommentRequest();
                        request.setAuthorId(botBatch.get(ThreadLocalRandom.current().nextInt(botBatch.size())).getId());
                        request.setContent(templates.get(ThreadLocalRandom.current().nextInt(templates.size())));
                        commentService.createComment(request,post.getId());
                        sent++;
                    } catch(RuntimeException failure) {
                        metrics.counter("scheduler.bot.comment.failures").increment();
                        log.debug("Automated comment skipped: post={}",post.getId(),failure);
                    }
                }
            }
            if(!lost.get()) redis.opsForValue().set(CURSOR,String.valueOf(cursor));
        } finally {
            renewal.cancel(true);
            redis.execute(UNLOCK,List.of(LOCK),owner);
            timer.stop(metrics.timer("scheduler.bot.comment.duration"));
        }
    }

    boolean eligible(Long userId) {
        return !Boolean.TRUE.equals(redis.hasKey("user:"+userId+":notif_cooldown"))
            && !deliveries.recentlyDelivered(userId)
            && !Boolean.TRUE.equals(redis.hasKey("user:"+userId+":comment_cooldown"))
            && !comments.hasRecentCommentForUser(userId);
    }
}
