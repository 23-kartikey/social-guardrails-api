package com.assignment.social_guardrails_api.service;

import com.assignment.social_guardrails_api.repository.CommentRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ReservationRecovery {
    private static final Logger log=LoggerFactory.getLogger(ReservationRecovery.class);
    private final BotGuardrailService guardrails;
    private final PostBotQuotaService quota;
    private final CommentRepository comments;
    private final MeterRegistry metrics;
    private final int batchSize;
    private final TransactionTemplate transaction;

    public ReservationRecovery(BotGuardrailService guardrails,PostBotQuotaService quota,
            CommentRepository comments,MeterRegistry metrics,PlatformTransactionManager manager,
            @Value("${guardrails.bot.recovery-batch-size:100}") int batchSize) {
        this.guardrails=guardrails; this.quota=quota; this.comments=comments;
        this.metrics=metrics; this.batchSize=batchSize;
        this.transaction=new TransactionTemplate(manager);
        this.transaction.setTimeout(30);
    }

    @Scheduled(fixedDelayString="${guardrails.bot.recovery-delay-ms:30000}")
    public void sweep() {
        for(var reservation:guardrails.expired(batchSize)) {
            try { recoverOne(reservation); }
            catch(RuntimeException failure) {
                log.warn("Reservation recovery deferred: reservation={}",reservation.id(),failure);
            }
        }
    }

    public void recoverOne(BotGuardrailService.Reservation reservation) {
        transaction.executeWithoutResult(status -> {
            quota.lockForRecovery(reservation.postId());
            if(comments.existsByReservationId(reservation.id())) guardrails.finalizeReservation(reservation);
            else if(guardrails.compensate(reservation)) metrics.counter("guardrail.bot.abandoned.recovered").increment();
        });
    }
}
