package com.sai.hirely.security.ratelimit;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Bound from {@code app.rate-limit.*}. Each rule is a token bucket: it holds up to {@code capacity} tokens and
 * refills them evenly over {@code window}, so "5 per 1m" allows a burst of 5 and then one more every 12 seconds.
 * Rules set in yaml override the built-in defaults below; rules you do not set keep their default.
 */
@Component
@ConfigurationProperties(prefix = "app.rate-limit")
public class RateLimitProperties {
    private boolean enabled = true;
    private Map<String, Rule> rules = defaults();

    private static Map<String, Rule> defaults() {
        Map<String, Rule> m = new LinkedHashMap<>();
        m.put("login-ip", new Rule(20, Duration.ofMinutes(1)));      // one machine trying many accounts
        m.put("login-email", new Rule(5, Duration.ofMinutes(1)));    // many machines trying one account
        m.put("signup-ip", new Rule(5, Duration.ofHours(1)));        // each signup sends an email
        m.put("signup-email", new Rule(2, Duration.ofHours(1)));
        return m;
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public Map<String, Rule> getRules() { return rules; }
    public void setRules(Map<String, Rule> rules) { this.rules = rules; }

    public static class Rule {
        private int capacity;
        private Duration window;

        public Rule() { }
        public Rule(int capacity, Duration window) { this.capacity = capacity; this.window = window; }

        public int getCapacity() { return capacity; }
        public void setCapacity(int capacity) { this.capacity = capacity; }
        public Duration getWindow() { return window; }
        public void setWindow(Duration window) { this.window = window; }
    }
}
