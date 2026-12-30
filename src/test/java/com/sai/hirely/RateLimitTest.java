package com.sai.hirely;

import com.sai.hirely.security.ratelimit.RateLimitProperties;
import com.sai.hirely.security.ratelimit.RateLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Login/signup rate limiting against a real Redis. The suite turns limiting off ({@code src/test/resources}); this
 * class turns it back on with small limits. Every test uses its own random client IP and email, so tests do not
 * share buckets with each other or with earlier runs (Redis keys expire on their own).
 */
@SpringBootTest(properties = {
        "app.rate-limit.enabled=true",
        "app.rate-limit.rules.login-email.capacity=3",
        "app.rate-limit.rules.login-email.window=1m",
        "app.rate-limit.rules.login-ip.capacity=5",
        "app.rate-limit.rules.login-ip.window=1m",
        "app.rate-limit.rules.signup-ip.capacity=2",
        "app.rate-limit.rules.signup-ip.window=1h",
        "app.rate-limit.rules.test-refill.capacity=2",
        "app.rate-limit.rules.test-refill.window=2s"
})
@AutoConfigureMockMvc
@Transactional
class RateLimitTest {

    @Autowired MockMvc mvc;
    @Autowired RateLimiter limiter;

    private static RequestPostProcessor fromIp(String ip) {
        return r -> { r.setRemoteAddr(ip); return r; };
    }

    private static String randomIp() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        return "10." + r.nextInt(256) + "." + r.nextInt(256) + "." + (1 + r.nextInt(254));
    }

    private static String randomEmail() {
        return UUID.randomUUID() + "@ratelimit.test";
    }

    private int login(String ip, String email) throws Exception {
        return mvc.perform(post("/login/candidate").with(fromIp(ip)).contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"" + email + "\",\"password\":\"wrong\"}")).andReturn().getResponse().getStatus();
    }

    @Test
    void sameEmailIsBlockedAfterItsLimitWithRetryAfter() throws Exception {
        String email = randomEmail();
        for (int i = 0; i < 3; i++) {
            assertThat(login(randomIp(), email)).isEqualTo(401);   // different IPs: the email bucket is what counts
        }
        mvc.perform(post("/login/candidate").with(fromIp(randomIp())).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + email + "\",\"password\":\"wrong\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"));
    }

    @Test
    void otherEmailsAreNotAffected() throws Exception {
        String blocked = randomEmail();
        for (int i = 0; i < 3; i++) login(randomIp(), blocked);
        assertThat(login(randomIp(), blocked)).isEqualTo(429);
        assertThat(login(randomIp(), randomEmail())).isEqualTo(401);
    }

    @Test
    void sameIpIsBlockedAcrossDifferentEmails() throws Exception {
        String ip = randomIp();
        for (int i = 0; i < 5; i++) {
            assertThat(login(ip, randomEmail())).isEqualTo(401);
        }
        assertThat(login(ip, randomEmail())).isEqualTo(429);
        assertThat(login(randomIp(), randomEmail())).isEqualTo(401);   // another client is fine
    }

    @Test
    void signupIsLimitedPerIp() throws Exception {
        String ip = randomIp();
        for (int i = 0; i < 2; i++) {
            try {
                mvc.perform(post("/signup/candidate").with(fromIp(ip)).contentType(MediaType.APPLICATION_JSON).content("{}"));
            } catch (jakarta.servlet.ServletException expected) {
                // an empty body blows up in the mapper, which proves the limiter let the request through
            }
        }
        mvc.perform(post("/signup/candidate").with(fromIp(ip)).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isTooManyRequests());
    }

    @Test
    void bucketRefillsOverTheWindow() throws Exception {
        String key = UUID.randomUUID().toString();
        assertThat(limiter.tryAcquire("test-refill", key).allowed()).isTrue();
        assertThat(limiter.tryAcquire("test-refill", key).allowed()).isTrue();
        RateLimiter.Decision d = limiter.tryAcquire("test-refill", key);
        assertThat(d.allowed()).isFalse();
        assertThat(d.retryAfterSeconds()).isBetween(1L, 2L);
        Thread.sleep(1200);   // 2 tokens per 2s = one token per second
        assertThat(limiter.tryAcquire("test-refill", key).allowed()).isTrue();
    }

    @Test
    void unknownRuleDoesNotLimit() {
        assertThat(limiter.tryAcquire("no-such-rule", "k").allowed()).isTrue();
    }

    @Test
    void failsOpenWhenRedisIsDown() {
        StringRedisTemplate down = mock(StringRedisTemplate.class, inv -> { throw new RedisConnectionFailureException("down"); });
        RateLimitProperties props = new RateLimitProperties();
        props.getRules().put("x", new RateLimitProperties.Rule(1, Duration.ofMinutes(1)));
        assertThat(new RateLimiter(down, props).tryAcquire("x", "k").allowed()).isTrue();
    }

    @Test
    void disabledMeansNoLimiting() {
        RateLimitProperties props = new RateLimitProperties();
        props.setEnabled(false);
        StringRedisTemplate never = mock(StringRedisTemplate.class, inv -> { throw new AssertionError("Redis must not be touched"); });
        assertThat(new RateLimiter(never, props).tryAcquire("login-ip", "k").allowed()).isTrue();
    }
}
