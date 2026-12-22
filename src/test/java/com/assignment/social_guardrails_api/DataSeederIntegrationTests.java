package com.assignment.social_guardrails_api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import com.assignment.social_guardrails_api.config.DataSeeder;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.concurrent.Executors;

@SpringBootTest(properties={"spring.datasource.url=jdbc:postgresql://localhost:5433/social_guardrails_test",
    "spring.data.redis.database=12","demo.seed-data=true","demo.enabled=false"})
class DataSeederIntegrationTests {
    @Autowired DataSeeder seeder;
    @Autowired JdbcTemplate jdbc;

    @Test void repeatedStartupSeedingDoesNotDuplicateSyntheticRecords() throws Exception {
        var pool=Executors.newFixedThreadPool(2);
        try {
            var first=pool.submit(() -> { seeder.run(); return true; });
            var second=pool.submit(() -> { seeder.run(); return true; });
            assertEquals(true,first.get()); assertEquals(true,second.get());
        } finally { pool.shutdownNow(); }
        assertEquals(50L,jdbc.queryForObject("SELECT count(*) FROM bots WHERE name LIKE 'Bot_%'",Long.class));
        assertEquals(20L,jdbc.queryForObject("SELECT count(*) FROM users WHERE username LIKE 'demo_user_%'",Long.class));
        assertEquals(60L,jdbc.queryForObject("SELECT count(*) FROM posts WHERE content LIKE 'Demo post % from demo_user_%'",Long.class));
    }
}
