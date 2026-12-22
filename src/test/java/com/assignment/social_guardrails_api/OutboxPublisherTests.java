package com.assignment.social_guardrails_api;

import static org.mockito.Mockito.*;
import java.util.List;
import java.util.UUID;
import com.assignment.social_guardrails_api.scheduler.OutboxPublisher;
import com.assignment.social_guardrails_api.service.NotificationService;
import com.assignment.social_guardrails_api.service.OutboxStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

class OutboxPublisherTests {
    @Test void repeatedClaimUsesStableIdAndMarksDuplicateEnqueuePublished() {
        OutboxStore store=mock(OutboxStore.class);
        NotificationService notifications=mock(NotificationService.class);
        var claimed=new OutboxStore.Claimed(UUID.randomUUID(),42L,"hello",2,UUID.randomUUID());
        when(store.claim(10)).thenReturn(List.of(claimed));
        when(notifications.enqueue(claimed.id(),42L,"hello")).thenReturn(true,false);
        when(store.published(claimed)).thenReturn(true);
        OutboxPublisher publisher=new OutboxPublisher(store,notifications,new SimpleMeterRegistry(),10,7);
        publisher.publish();
        publisher.publish();
        verify(notifications,times(2)).enqueue(claimed.id(),42L,"hello");
        verify(store,times(2)).published(claimed);
    }
}
