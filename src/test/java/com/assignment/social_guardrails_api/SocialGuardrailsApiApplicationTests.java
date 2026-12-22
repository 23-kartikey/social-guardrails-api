package com.assignment.social_guardrails_api;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties="spring.datasource.url=jdbc:postgresql://localhost:5433/social_guardrails_test")
class SocialGuardrailsApiApplicationTests {

	@Test
	void contextLoads() {
	}

}
