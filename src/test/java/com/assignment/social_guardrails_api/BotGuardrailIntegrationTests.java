package com.assignment.social_guardrails_api;

import static org.junit.jupiter.api.Assertions.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import com.assignment.social_guardrails_api.exception.BotCommentLimitException;
import com.assignment.social_guardrails_api.service.BotGuardrailService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties={"spring.datasource.url=jdbc:postgresql://localhost:5433/social_guardrails_test",
    "spring.data.redis.database=15","guardrails.bot.activity-limit=2"})
class BotGuardrailIntegrationTests {
    @Autowired BotGuardrailService guardrails;

    @Test void concurrentRequestsNeverExceedPostLimit() throws Exception {
        long post=-System.nanoTime();
        List<Callable<Boolean>> calls=new ArrayList<>();
        for(long i=1;i<=120;i++) {
            final long bot=post-i;
            calls.add(() -> {
                try { guardrails.reserve(post,bot,post,0); return true; }
                catch(BotCommentLimitException ex) { return false; }
            });
        }
        var pool=Executors.newFixedThreadPool(16);
        try {
            long accepted=pool.invokeAll(calls).stream().filter(f -> {
                try { return f.get(); } catch(Exception e) { throw new RuntimeException(e); }
            }).count();
            assertEquals(100,accepted);
        } finally { pool.shutdownNow(); }
    }

    @Test void cooldownAndRejectedRequestsDoNotConsumeQuota() {
        long post=-System.nanoTime(), bot=post, user=post;
        var token=guardrails.reserve(post,bot,user,0);
        assertThrows(BotCommentLimitException.class,()->guardrails.reserve(post,bot,user,0));
        guardrails.compensate(token);
        assertDoesNotThrow(()->guardrails.reserve(post,bot,user,0));
    }

    @Test void slidingWindowRejectsThirdUniqueTarget() {
        long post=-System.nanoTime(), bot=post;
        var first=guardrails.reserve(post,bot,post,0);
        guardrails.reserve(post,bot,post-1,0);
        assertThrows(BotCommentLimitException.class,()->guardrails.reserve(post,bot,post-2,0));
        guardrails.compensate(first);
        assertDoesNotThrow(()->guardrails.reserve(post,bot,post-2,0));
    }
}
