package com.assignment.social_guardrails_api;

import static org.junit.jupiter.api.Assertions.*;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import com.assignment.social_guardrails_api.dto.CommentRequest;
import com.assignment.social_guardrails_api.entity.Bot;
import com.assignment.social_guardrails_api.entity.Comment;
import com.assignment.social_guardrails_api.entity.Post;
import com.assignment.social_guardrails_api.entity.User;
import com.assignment.social_guardrails_api.exception.BotCommentLimitException;
import com.assignment.social_guardrails_api.exception.AuthorNotFoundException;
import com.assignment.social_guardrails_api.repository.BotRepository;
import com.assignment.social_guardrails_api.repository.PostRepository;
import com.assignment.social_guardrails_api.repository.UserRepository;
import com.assignment.social_guardrails_api.service.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties={"spring.datasource.url=jdbc:postgresql://localhost:5433/social_guardrails_test",
    "spring.data.redis.database=13","notifications.outbox-poll-ms=3600000",
    "notifications.batch-delay-ms=3600000"})
class PersistenceIntegrationTests {
    @Autowired UserRepository users;
    @Autowired BotRepository bots;
    @Autowired PostRepository posts;
    @Autowired CommentWriter writer;
    @Autowired CommentService comments;
    @Autowired BotGuardrailService guardrails;
    @Autowired ReservationRecovery recovery;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired OutboxStore outboxStore;
    @Autowired PlatformTransactionManager transactionManager;

    private Post post() {
        User user=new User(); user.setUsername("test_"+UUID.randomUUID());
        user=users.saveAndFlush(user);
        Post post=new Post(); post.setAuthorId(user.getId()); post.setContent("test post");
        return posts.saveAndFlush(post);
    }
    private Bot bot() {
        Bot bot=new Bot(); bot.setName("test_bot_"+UUID.randomUUID());
        return bots.saveAndFlush(bot);
    }

    @Test void commentAndOutboxCommitOrRollBackTogether() {
        Post post=post();
        Comment comment=Comment.builder().authorId(post.getAuthorId()).post(post)
            .content("transaction test").depthLevel(1).build();
        assertThrows(RuntimeException.class,() -> writer.write(comment,null,false,new AtomicReference<>()));
        assertEquals(0L,jdbc.queryForObject("SELECT count(*) FROM comments WHERE post_id=?",Long.class,post.getId()));
        CommentRequest request=new CommentRequest(); request.setAuthorId(post.getAuthorId());
        request.setContent("valid comment");
        Long id=comments.createComment(request,post.getId()).getId();
        assertEquals(1L,jdbc.queryForObject("SELECT count(*) FROM notification_outbox WHERE comment_id=?",Long.class,id));
    }

    @Test void abandonedReservationIsRecoveredOnce() {
        Post post=post(); Bot bot=bot();
        jdbc.update("INSERT INTO post_bot_quota(post_id,committed_count) VALUES (?,0)",post.getId());
        var reservation=guardrails.reserve(post.getId(),bot.getId(),post.getAuthorId(),0);
        redis.opsForZSet().add("bot:reservations:pending",reservation.member(),0);
        recovery.recoverOne(reservation);
        assertEquals("0",redis.opsForValue().get("post:"+post.getId()+":bot_count:v3"));
        assertFalse(recoveryWasAbleToCompensateAgain(reservation));
    }

    @Test void invalidAuthorNeverReservesQuota() {
        Post post=post();
        CommentRequest request=new CommentRequest(); request.setAuthorId(Long.MAX_VALUE);
        request.setContent("invalid author");
        assertThrows(AuthorNotFoundException.class,() -> comments.createComment(request,post.getId()));
        assertNull(redis.opsForValue().get("post:"+post.getId()+":bot_count:v3"));
        assertEquals(0L,jdbc.queryForObject("SELECT count(*) FROM comments WHERE post_id=?",Long.class,post.getId()));
    }

    @Test void missingRedisCounterStartsFromCommittedDatabaseCount() {
        Post post=post(); Bot first=bot(); Bot second=bot();
        CommentRequest request=new CommentRequest(); request.setAuthorId(first.getId());
        request.setContent("committed comment");
        comments.createComment(request,post.getId());
        redis.delete("post:"+post.getId()+":bot_count:v3");
        var reservation=guardrails.reserve(post.getId(),second.getId(),post.getAuthorId(),1);
        assertEquals("2",redis.opsForValue().get("post:"+post.getId()+":bot_count:v3"));
        assertTrue(guardrails.compensate(reservation));
        assertEquals("1",redis.opsForValue().get("post:"+post.getId()+":bot_count:v3"));
    }
    private boolean recoveryWasAbleToCompensateAgain(BotGuardrailService.Reservation reservation) {
        return guardrails.compensate(reservation);
    }

    @Test void concurrentRequestsForFinalPostSlotYieldOneCommit() throws Exception {
        Post post=post();
        List<Bot> botBatch=new ArrayList<>();
        for(int i=0;i<10;i++) botBatch.add(bot());
        for(int i=0;i<99;i++) jdbc.update("""
            INSERT INTO comments(author_id,post_id,content,depth_level,created_at)
            VALUES (?,?,?,1,now()-interval '1 day')
            """,botBatch.get(0).getId(),post.getId(),"historical");
        List<Callable<Boolean>> calls=new ArrayList<>();
        for(Bot bot:botBatch) calls.add(() -> {
            CommentRequest request=new CommentRequest(); request.setAuthorId(bot.getId());
            request.setContent("final slot");
            try { comments.createComment(request,post.getId()); return true; }
            catch(BotCommentLimitException rejected) { return false; }
        });
        var pool=Executors.newFixedThreadPool(10);
        try {
            long accepted=pool.invokeAll(calls).stream().filter(result -> {
                try { return result.get(); } catch(Exception e) { throw new RuntimeException(e); }
            }).count();
            assertEquals(1,accepted);
        } finally { pool.shutdownNow(); }
        assertEquals(100L,jdbc.queryForObject("SELECT count(*) FROM comments WHERE post_id=?",Long.class,post.getId()));
        assertEquals(100,jdbc.queryForObject("SELECT committed_count FROM post_bot_quota WHERE post_id=?",
            Integer.class,post.getId()));
    }

    @Test void outboxClaimSkipsRowLockedByAnotherWorker() throws Exception {
        Post post=post();
        CommentRequest request=new CommentRequest(); request.setAuthorId(post.getAuthorId());
        request.setContent("skip locked test");
        long commentId=comments.createComment(request,post.getId()).getId();
        UUID eventId=jdbc.queryForObject("SELECT id FROM notification_outbox WHERE comment_id=?",
            UUID.class,commentId);
        CountDownLatch locked=new CountDownLatch(1),release=new CountDownLatch(1);
        var pool=Executors.newSingleThreadExecutor();
        try {
            var holder=pool.submit(() -> new TransactionTemplate(transactionManager).execute(status -> {
                jdbc.queryForObject("SELECT id FROM notification_outbox WHERE id=? FOR UPDATE",UUID.class,eventId);
                locked.countDown();
                try { release.await(5,TimeUnit.SECONDS); }
                catch(InterruptedException ex) { Thread.currentThread().interrupt(); }
                return true;
            }));
            assertTrue(locked.await(5,TimeUnit.SECONDS));
            assertTrue(outboxStore.claim(1000).stream().noneMatch(event -> event.id().equals(eventId)));
            release.countDown(); holder.get();
            assertTrue(outboxStore.claim(1000).stream().anyMatch(event -> event.id().equals(eventId)));
        } finally { release.countDown(); pool.shutdownNow(); }
    }

    @Test void outboxPersistsRetriesAndDeadLetterReason() {
        Post post=post();
        CommentRequest request=new CommentRequest(); request.setAuthorId(post.getAuthorId());
        request.setContent("outbox retry test");
        long commentId=comments.createComment(request,post.getId()).getId();
        UUID id=jdbc.queryForObject("SELECT id FROM notification_outbox WHERE comment_id=?",UUID.class,commentId);
        UUID token=UUID.randomUUID();
        jdbc.update("""
            UPDATE notification_outbox SET status='PROCESSING',attempts=8,lock_token=?,
              locked_until=now()+interval '1 minute' WHERE id=?
            """,token,id);
        var claimed=new OutboxStore.Claimed(id,post.getAuthorId(),"outbox retry test",8,token);
        assertTrue(outboxStore.failed(claimed,new IllegalStateException("provider unavailable")));
        assertEquals("DEAD",jdbc.queryForObject("SELECT status FROM notification_outbox WHERE id=?",String.class,id));
        assertTrue(jdbc.queryForObject("SELECT last_error FROM notification_outbox WHERE id=?",String.class,id)
            .contains("provider unavailable"));
    }
}
