package com.assignment.social_guardrails_api.service;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import com.assignment.social_guardrails_api.dto.CommentRequest;
import com.assignment.social_guardrails_api.dto.CommentResponse;
import com.assignment.social_guardrails_api.entity.Comment;
import com.assignment.social_guardrails_api.entity.Post;
import com.assignment.social_guardrails_api.entity.User;
import com.assignment.social_guardrails_api.exception.AuthorNotFoundException;
import com.assignment.social_guardrails_api.exception.CommentDepthLimitReachedException;
import com.assignment.social_guardrails_api.exception.PostNotFoundException;
import com.assignment.social_guardrails_api.repository.BotRepository;
import com.assignment.social_guardrails_api.repository.CommentRepository;
import com.assignment.social_guardrails_api.repository.PostRepository;
import com.assignment.social_guardrails_api.repository.UserRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
public class CommentService {
    private static final Logger log=LoggerFactory.getLogger(CommentService.class);
    private final CommentRepository comments;
    private final PostRepository posts;
    private final UserRepository users;
    private final BotRepository bots;
    private final CommentWriter writer;
    private final BotGuardrailService guardrails;
    private final ViralityService virality;
    private final StringRedisTemplate redis;
    private final MeterRegistry metrics;

    public CommentService(CommentRepository comments,PostRepository posts,UserRepository users,
            BotRepository bots,CommentWriter writer,BotGuardrailService guardrails,
            ViralityService virality,StringRedisTemplate redis,MeterRegistry metrics) {
        this.comments=comments; this.posts=posts; this.users=users; this.bots=bots;
        this.writer=writer; this.guardrails=guardrails; this.virality=virality;
        this.redis=redis; this.metrics=metrics;
    }

    public CommentResponse createComment(CommentRequest request,Long postId) {
        if(request.getAuthorId()==null) throw new IllegalArgumentException("Author ID is required");
        if(request.getContent()==null || request.getContent().isBlank())
            throw new IllegalArgumentException("Comment content is required");
        Post post=posts.findById(postId).orElseThrow(() -> new PostNotFoundException(postId));
        User user=users.findById(request.getAuthorId()).orElse(null);
        String name;
        boolean bot=user==null;
        if(bot) name=bots.findById(request.getAuthorId())
            .orElseThrow(() -> new AuthorNotFoundException(request.getAuthorId())).getName();
        else name=user.getUsername();

        Comment parent=null;
        int depth=1;
        if(request.getParentCommentId()!=null) {
            parent=comments.findById(request.getParentCommentId())
                .orElseThrow(() -> new IllegalArgumentException("Parent comment not found"));
            if(!parent.getPost().getId().equals(postId))
                throw new IllegalArgumentException("Parent comment belongs to another post");
            depth=parent.getDepthLevel()+1;
            if(depth>20) throw new CommentDepthLimitReachedException();
        }
        Comment comment=Comment.builder().authorId(request.getAuthorId()).content(request.getContent())
            .post(post).parentComment(parent).depthLevel(depth).build();
        AtomicReference<BotGuardrailService.Reservation> reserved=new AtomicReference<>();
        Comment saved;
        try {
            saved=writer.write(comment,name+" replied to your post",bot,reserved);
        } catch(RuntimeException failure) {
            if(reserved.get()!=null) {
                try { guardrails.compensate(reserved.get()); }
                catch(RuntimeException compensationFailure) {
                    failure.addSuppressed(compensationFailure);
                    log.error("Bot reservation compensation failed: reservation={}",reserved.get().id(),compensationFailure);
                }
            }
            throw failure;
        }
        if(bot) {
            try { guardrails.finalizeReservation(reserved.get()); }
            catch(RuntimeException failure) {
                log.warn("Reservation finalization deferred: reservation={}",reserved.get().id(),failure);
            }
            metrics.counter("guardrail.bot.accepted").increment();
        }
        try {
            redis.opsForValue().set("user:"+post.getAuthorId()+":comment_cooldown","1",Duration.ofMinutes(30));
            virality.increaseScore(postId,bot ? 1 : 50);
        } catch(RuntimeException failure) {
            log.warn("Post-commit Redis projection failed: comment={}",saved.getId(),failure);
        }
        return new CommentResponse(saved.getId(),saved.getAuthorId(),saved.getContent());
    }
}
