package com.assignment.social_guardrails_api.scheduler;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.assignment.social_guardrails_api.repository.BotRepository;
import com.assignment.social_guardrails_api.repository.PostRepository;
import com.assignment.social_guardrails_api.repository.CommentRepository;
import com.assignment.social_guardrails_api.service.CommentService;
import com.assignment.social_guardrails_api.service.NotificationDeliveryStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

class BotCommentSchedulerTests {
    @Test void requiresBothCooldownsToHaveExpired() {
        StringRedisTemplate redis=mock(StringRedisTemplate.class);
        BotCommentScheduler scheduler=new BotCommentScheduler(mock(BotRepository.class),
            mock(PostRepository.class),mock(CommentRepository.class),mock(CommentService.class),
            mock(NotificationDeliveryStore.class),redis,new SimpleMeterRegistry(),10,5,100,"test");
        assertTrue(scheduler.eligible(42L));
        when(redis.hasKey("user:42:notif_cooldown")).thenReturn(true);
        assertFalse(scheduler.eligible(42L));
        when(redis.hasKey("user:42:notif_cooldown")).thenReturn(false);
        when(redis.hasKey("user:42:comment_cooldown")).thenReturn(true);
        assertFalse(scheduler.eligible(42L));
    }
}
