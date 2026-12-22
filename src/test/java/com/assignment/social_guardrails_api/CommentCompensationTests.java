package com.assignment.social_guardrails_api;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import com.assignment.social_guardrails_api.dto.CommentRequest;
import com.assignment.social_guardrails_api.entity.Post;
import com.assignment.social_guardrails_api.entity.Bot;
import com.assignment.social_guardrails_api.repository.*;
import com.assignment.social_guardrails_api.service.*;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

class CommentCompensationTests {
    @Test void databaseCommitFailureReleasesReservation() {
        CommentRepository comments=mock(CommentRepository.class);
        PostRepository posts=mock(PostRepository.class);
        UserRepository users=mock(UserRepository.class);
        BotRepository bots=mock(BotRepository.class);
        CommentWriter writer=mock(CommentWriter.class);
        BotGuardrailService guardrails=mock(BotGuardrailService.class);
        Post post=new Post(); post.setId(10L); post.setAuthorId(20L);
        Bot bot=new Bot(); bot.setId(30L); bot.setName("bot");
        when(posts.findById(10L)).thenReturn(Optional.of(post));
        when(bots.findById(30L)).thenReturn(Optional.of(bot));
        var reservation=new BotGuardrailService.Reservation(UUID.randomUUID(),10L,30L,20L);
        when(writer.write(any(),anyString(),eq(true),any())).thenAnswer(invocation -> {
            AtomicReference<BotGuardrailService.Reservation> holder=invocation.getArgument(3);
            holder.set(reservation);
            throw new IllegalStateException("database unavailable");
        });
        CommentService service=new CommentService(comments,posts,users,bots,writer,guardrails,
            mock(ViralityService.class),mock(StringRedisTemplate.class),new SimpleMeterRegistry());
        CommentRequest request=new CommentRequest(); request.setAuthorId(30L); request.setContent("hello");
        assertThrows(IllegalStateException.class,()->service.createComment(request,10L));
        verify(guardrails).compensate(reservation);
    }
}
