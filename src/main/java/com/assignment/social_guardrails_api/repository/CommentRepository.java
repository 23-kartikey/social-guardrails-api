package com.assignment.social_guardrails_api.repository;

import org.springframework.data.jpa.repository.JpaRepository;

import com.assignment.social_guardrails_api.entity.Comment;

public interface CommentRepository extends JpaRepository<Comment, Long>{
    boolean existsByReservationId(java.util.UUID reservationId);
    @org.springframework.data.jpa.repository.Query(value="""
        SELECT EXISTS(SELECT 1 FROM comments c JOIN posts p ON p.id=c.post_id
        WHERE p.author_id=:userId AND c.created_at>now()-interval '30 minutes')
        """,nativeQuery=true)
    boolean hasRecentCommentForUser(Long userId);
}
