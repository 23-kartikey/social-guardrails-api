package com.assignment.social_guardrails_api.scheduler;

import com.assignment.social_guardrails_api.service.NotificationService;
import com.assignment.social_guardrails_api.service.OutboxStore;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class OutboxPublisher {
    private static final Logger log=LoggerFactory.getLogger(OutboxPublisher.class);
    private final OutboxStore store;
    private final NotificationService notifications;
    private final MeterRegistry metrics;
    private final int batchSize;
    private final int retentionDays;

    public OutboxPublisher(OutboxStore store,NotificationService notifications,MeterRegistry metrics,
            @Value("${notifications.outbox-batch-size:100}") int batchSize,
            @Value("${notifications.outbox-retention-days:7}") int retentionDays) {
        this.store=store; this.notifications=notifications; this.metrics=metrics;
        this.batchSize=batchSize; this.retentionDays=retentionDays;
        Gauge.builder("outbox.backlog",store,s -> s.count("PENDING")+s.count("PROCESSING"))
            .register(metrics);
        Gauge.builder("outbox.dead",store,s -> s.count("DEAD")).register(metrics);
    }

    @Scheduled(fixedDelayString="${notifications.outbox-poll-ms:5000}")
    public void publish() {
        for(var event:store.claim(batchSize)) {
            try {
                notifications.enqueue(event.id(),event.userId(),event.message());
                if(store.published(event)) metrics.counter("outbox.published").increment();
            } catch(RuntimeException failure) {
                store.failed(event,failure);
                metrics.counter("outbox.publish.failures").increment();
                log.warn("Outbox publish failed: event={} attempt={}",event.id(),event.attempts(),failure);
            }
        }
    }

    @Scheduled(fixedDelayString="${notifications.outbox-cleanup-ms:3600000}")
    public void cleanup() { store.cleanupPublished(retentionDays,batchSize); }
}
