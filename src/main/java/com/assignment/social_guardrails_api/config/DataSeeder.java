package com.assignment.social_guardrails_api.config;

import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import com.assignment.social_guardrails_api.entity.Bot;
import com.assignment.social_guardrails_api.entity.User;
import com.assignment.social_guardrails_api.entity.Post;
import com.assignment.social_guardrails_api.repository.BotRepository;
import com.assignment.social_guardrails_api.repository.UserRepository;
import com.assignment.social_guardrails_api.repository.PostRepository;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class DataSeeder implements CommandLineRunner {

    private final BotRepository botRepo;
    private final JdbcTemplate jdbc;
    private final UserRepository users;
    private final PostRepository posts;
    @Value("${demo.seed-bots:false}") private boolean seedBots;
    @Value("${demo.seed-data:false}") private boolean seedData;

    @Override
    @Transactional
    public void run(String... args) {
        if(!seedBots && !seedData) return;
        jdbc.execute("SELECT pg_advisory_xact_lock(7384021)");

        for (int i = 1; i <= 50; i++) {
            if (botRepo.existsByName("Bot_" + i)) continue;
            Bot bot = new Bot();
            bot.setName("Bot_" + i);
            bot.setPersonaDescription("Automated test bot " + i);

            botRepo.save(bot);
        }
        if(!seedData) return;
        for(int i=1;i<=20;i++) {
            String username="demo_user_"+i;
            User user=users.findByUsername(username).orElseGet(() -> {
                User created=new User(); created.setUsername(username); created.setPremium(false);
                return users.save(created);
            });
            for(int postNumber=1;postNumber<=3;postNumber++) {
                String content="Demo post "+postNumber+" from "+username;
                if(posts.existsByAuthorIdAndContent(user.getId(),content)) continue;
                Post post=new Post(); post.setAuthorId(user.getId()); post.setContent(content);
                posts.save(post);
            }
        }
    }
}
