package com.sai.hirely.security.refresh;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

/** Bound from {@code app.refresh.*}. */
@Component
@ConfigurationProperties(prefix = "app.refresh")
public class RefreshProperties {
    private int ttlDays = 7;
    private int reuseGraceSeconds = 10;
    private Cookie cookie = new Cookie();

    public Duration ttl() { return Duration.ofDays(ttlDays); }
    public Duration reuseGrace() { return Duration.ofSeconds(reuseGraceSeconds); }

    public int getTtlDays() { return ttlDays; }
    public void setTtlDays(int ttlDays) { this.ttlDays = ttlDays; }
    public int getReuseGraceSeconds() { return reuseGraceSeconds; }
    public void setReuseGraceSeconds(int s) { this.reuseGraceSeconds = s; }
    public Cookie getCookie() { return cookie; }
    public void setCookie(Cookie cookie) { this.cookie = cookie; }

    public static class Cookie {
        private String name = "hirely_rt";
        private String path = "/auth";
        private boolean secure = false;
        private String sameSite = "Lax";
        private String domain = "";

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public String getPath() { return path; }
        public void setPath(String path) { this.path = path; }
        public boolean isSecure() { return secure; }
        public void setSecure(boolean secure) { this.secure = secure; }
        public String getSameSite() { return sameSite; }
        public void setSameSite(String sameSite) { this.sameSite = sameSite; }
        public String getDomain() { return domain; }
        public void setDomain(String domain) { this.domain = domain; }
    }
}
