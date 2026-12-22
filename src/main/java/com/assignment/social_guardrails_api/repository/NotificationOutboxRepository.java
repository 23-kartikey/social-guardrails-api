package com.assignment.social_guardrails_api.repository;

import java.util.UUID;
import com.assignment.social_guardrails_api.entity.NotificationOutboxEvent;
import org.springframework.data.jpa.repository.JpaRepository;

public interface NotificationOutboxRepository extends JpaRepository<NotificationOutboxEvent,UUID> { }
