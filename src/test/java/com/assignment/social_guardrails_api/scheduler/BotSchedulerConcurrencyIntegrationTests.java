package com.assignment.social_guardrails_api.scheduler;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import com.assignment.social_guardrails_api.entity.Bot;
import com.assignment.social_guardrails_api.entity.Post;
import com.assignment.social_guardrails_api.repository.BotRepository;
import com.assignment.social_guardrails_api.repository.CommentRepository;
import com.assignment.social_guardrails_api.repository.PostRepository;
import com.assignment.social_guardrails_api.service.CommentService;
import com.assignment.social_guardrails_api.service.NotificationDeliveryStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.redis.core.StringRedisTemplate;

@SpringBootTest(properties={"spring.datasource.url=jdbc:postgresql://localhost:5433/social_guardrails_test",
    "spring.data.redis.database=12","demo.enabled=false"})
class BotSchedulerConcurrencyIntegrationTests {
    @Autowired StringRedisTemplate redis;

    @Test void onlyLeaseHolderRunsTheBatch() throws Exception {
        BotRepository bots=mock(BotRepository.class);
        PostRepository posts=mock(PostRepository.class);
        CommentRepository comments=mock(CommentRepository.class);
        CommentService service=mock(CommentService.class);
        Bot bot=new Bot(); bot.setId(9001L);
        Post post=new Post(); post.setId(9002L); post.setAuthorId(9003L);
        when(bots.findAll(any(Pageable.class))).thenReturn(new PageImpl<>(List.of(bot)));
        when(posts.findByIdGreaterThanOrderByIdAsc(anyLong(),any(Pageable.class)))
            .thenReturn(List.of(post));
        CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);
        when(service.createComment(any(),eq(9002L))).thenAnswer(invocation -> {
            entered.countDown();
            assertTrue(release.await(5,TimeUnit.SECONDS));
            return null;
        });
        BotCommentScheduler scheduler=new BotCommentScheduler(bots,posts,comments,service,
            mock(NotificationDeliveryStore.class),redis,new SimpleMeterRegistry(),1,1,10,"hello");
        var pool=Executors.newSingleThreadExecutor();
        try {
            var first=pool.submit(scheduler::generateComments);
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            scheduler.generateComments();
            release.countDown(); first.get();
            verify(service,times(1)).createComment(any(),eq(9002L));
        } finally { release.countDown(); pool.shutdownNow(); scheduler.close(); }
    }
}
