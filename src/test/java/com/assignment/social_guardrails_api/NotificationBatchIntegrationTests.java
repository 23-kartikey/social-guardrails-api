package com.assignment.social_guardrails_api;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import com.assignment.social_guardrails_api.scheduler.NotificationScheduler;
import com.assignment.social_guardrails_api.service.NotificationService;
import com.assignment.social_guardrails_api.service.NotificationDeliveryStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;

@SpringBootTest(properties={"spring.datasource.url=jdbc:postgresql://localhost:5433/social_guardrails_test",
    "spring.data.redis.database=14"})
class NotificationBatchIntegrationTests {
    @Autowired StringRedisTemplate redis;

    @Test void failedDeliveryRetriesAndNewArrivalSurvivesClaim() throws Exception {
        String prefix="test:notifications:"+UUID.randomUUID();
        NotificationService queue=new NotificationService(redis,prefix,300000);
        NotificationService sender=mock(NotificationService.class);
        NotificationScheduler worker=new NotificationScheduler(redis,sender,new SimpleMeterRegistry(),
            mock(NotificationDeliveryStore.class),
            prefix,100,3,1000,1,1000);
        long user=-System.nanoTime();
        queue.enqueue(UUID.randomUUID(),user,"first");
        queue.enqueue(UUID.randomUUID(),user,"second");
        AtomicInteger calls=new AtomicInteger();
        doAnswer(invocation -> {
            if(calls.getAndIncrement()==0) {
                queue.enqueue(UUID.randomUUID(),user,"arrived during delivery");
                throw new IllegalStateException("delivery failed");
            }
            return null;
        }).when(sender).sendNotification(anyString());
        worker.notificationSweep();
        Thread.sleep(20);
        worker.notificationSweep();
        verify(sender,times(2)).sendNotification(anyString());
        assertEquals(0L,redis.opsForZSet().size(prefix+":processing"));
        assertEquals(0L,redis.opsForList().size(prefix+":pending"));
    }

    @Test void duplicateEventIdIsEnqueuedOnce() {
        String prefix="test:notifications:"+UUID.randomUUID();
        NotificationService queue=new NotificationService(redis,prefix,300000);
        UUID id=UUID.randomUUID();
        assertTrue(queue.enqueue(id,1L,"hello"));
        assertFalse(queue.enqueue(id,1L,"hello"));
        assertEquals(1L,redis.opsForList().size(prefix+":pending"));
    }

    @Test void deliveryFailureMovesToDeadLetterAfterRetryLimit() {
        String prefix="test:notifications:"+UUID.randomUUID();
        NotificationService queue=new NotificationService(redis,prefix,300000);
        NotificationService sender=mock(NotificationService.class);
        doThrow(new IllegalStateException("provider unavailable")).when(sender).sendNotification(anyString());
        NotificationScheduler worker=new NotificationScheduler(redis,sender,new SimpleMeterRegistry(),
            mock(NotificationDeliveryStore.class),prefix,10,1,1000,1,1000);
        queue.enqueue(UUID.randomUUID(),-System.nanoTime(),"hello");
        worker.notificationSweep();
        assertEquals(1L,redis.opsForList().size(prefix+":dead"));
        assertEquals(0L,redis.opsForZSet().size(prefix+":processing"));
    }

    @Test void expiredProcessingLeaseIsRecovered() throws Exception {
        String prefix="test:notifications:"+UUID.randomUUID();
        NotificationService queue=new NotificationService(redis,prefix,300000);
        NotificationService sender=mock(NotificationService.class);
        NotificationScheduler worker=new NotificationScheduler(redis,sender,new SimpleMeterRegistry(),
            mock(NotificationDeliveryStore.class),prefix,10,3,1000,1,1000);
        UUID id=UUID.randomUUID();
        queue.enqueue(id,-System.nanoTime(),"hello");
        redis.opsForList().rightPop(prefix+":pending");
        redis.opsForZSet().add(prefix+":processing",id.toString(),0);
        worker.notificationSweep();
        Thread.sleep(20);
        worker.notificationSweep();
        verify(sender,times(1)).sendNotification("hello");
        assertEquals(0L,redis.opsForZSet().size(prefix+":processing"));
    }
}
