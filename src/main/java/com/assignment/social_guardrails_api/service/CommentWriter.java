package com.assignment.social_guardrails_api.service;

import java.util.concurrent.atomic.AtomicReference;
import com.assignment.social_guardrails_api.entity.Comment;
import com.assignment.social_guardrails_api.entity.NotificationOutboxEvent;
import com.assignment.social_guardrails_api.repository.CommentRepository;
import com.assignment.social_guardrails_api.repository.NotificationOutboxRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CommentWriter {
    private final CommentRepository comments;
    private final NotificationOutboxRepository outbox;
    private final PostBotQuotaService quota;
    private final BotGuardrailService guardrails;

    public CommentWriter(CommentRepository comments,NotificationOutboxRepository outbox,
            PostBotQuotaService quota,BotGuardrailService guardrails) {
        this.comments=comments; this.outbox=outbox; this.quota=quota; this.guardrails=guardrails;
    }

    @Transactional(timeout=30)
    public Comment write(Comment comment,String message,boolean bot,
            AtomicReference<BotGuardrailService.Reservation> reservationHolder) {
        if(bot) {
            long postId=comment.getPost().getId();
            int committed=quota.lockAndCount(postId);
            var reservation=guardrails.reserve(postId,comment.getAuthorId(),
                comment.getPost().getAuthorId(),committed);
            reservationHolder.set(reservation);
            comment.setReservationId(reservation.id());
        }
        Comment saved=comments.saveAndFlush(comment);
        if(bot) quota.recordCommitted(saved.getPost().getId());
        outbox.saveAndFlush(new NotificationOutboxEvent(saved.getId(),saved.getPost().getAuthorId(),message));
        return saved;
    }
}
