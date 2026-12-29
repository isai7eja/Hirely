package com.sai.hirely;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sai.hirely.security.JwtService;
import com.sai.hirely.security.details.AccountType;
import com.sai.hirely.security.refresh.RefreshProperties;
import com.sai.hirely.security.refresh.RefreshTokenStore;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-end refresh-token behaviour against a real Redis (localhost:6379 by default) and the seeded Postgres.
 * Signed-up accounts are rolled back with the test transaction; Redis keys carry TTLs.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class RefreshTokenFlowTest {

    private static final String COOKIE = "hirely_rt";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired RefreshTokenStore store;
    @Autowired RefreshProperties props;
    @Autowired JwtService jwtService;

    @AfterEach
    void restore() {
        props.setReuseGraceSeconds(10);
        ReflectionTestUtils.setField(jwtService, "expirationMs", 900000L);
    }

    // ---- helpers -------------------------------------------------------------------------------

    record Session(String access, String refresh, String setCookie) {}

    private Session signup() throws Exception {
        String email = "rt-" + UUID.randomUUID() + "@example.test";
        String body = """
                {"firstName":"Rita","lastName":"Token","gender":"FEMALE","age":30,"description":"t",
                 "email":"%s","password":"Passw0rd!123","location":{"country":"IN","state":"KA","city":"BLR"},
                 "skillsList":[]}""".formatted(email);
        MvcResult r = mvc.perform(post("/signup/candidate").contentType("application/json").content(body))
                .andExpect(status().isCreated()).andReturn();
        return session(r);
    }

    private Session session(MvcResult r) throws Exception {
        String setCookie = r.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        JsonNode n = json.readTree(r.getResponse().getContentAsString().isEmpty() ? "{}" : r.getResponse().getContentAsString());
        return new Session(n.path("token").asText(null), cookieValue(setCookie), setCookie);
    }

    private static String cookieValue(String setCookie) {
        if (setCookie == null || !setCookie.startsWith(COOKIE + "=")) return null;
        return setCookie.substring((COOKIE + "=").length(), setCookie.indexOf(';'));
    }

    private MvcResult refresh(String cookieValue) throws Exception {
        var req = post("/auth/refresh");
        if (cookieValue != null) req.cookie(new Cookie(COOKIE, cookieValue));
        return mvc.perform(req).andReturn();
    }

    private static boolean clearsCookie(MvcResult r) {
        String c = r.getResponse().getHeader(HttpHeaders.SET_COOKIE);
        return c != null && c.startsWith(COOKIE + "=;") && c.contains("Max-Age=0");
    }

    // ---- tests ---------------------------------------------------------------------------------

    @Test
    void signupSetsHardenedRefreshCookieAndReturnsAccessToken() throws Exception {
        Session s = signup();
        assertThat(s.access()).isNotBlank();
        assertThat(s.refresh()).hasSizeGreaterThan(40);
        assertThat(s.setCookie()).contains("HttpOnly").contains("Path=/auth").contains("SameSite=Lax");
        // 7 days, in seconds
        assertThat(s.setCookie()).containsPattern("Max-Age=(60[34]\\d{3}|604800)");
    }

    @Test
    void refreshRotatesTheTokenAndIssuesAWorkingAccessToken() throws Exception {
        Session s = signup();
        MvcResult r = refresh(s.refresh());
        assertThat(r.getResponse().getStatus()).isEqualTo(200);
        Session next = session(r);

        assertThat(next.refresh()).isNotEqualTo(s.refresh());
        assertThat(next.access()).isNotBlank();
        mvc.perform(get("/api/candidates/me").header("Authorization", "Bearer " + next.access()))
                .andExpect(status().is2xxSuccessful());
    }

    @Test
    void rotationDoesNotExtendTheAbsoluteLifetime() throws Exception {
        Session s = signup();
        long before = store.peek(s.refresh()).orElseThrow().familyExpiresAtMs();
        Session next = session(refresh(s.refresh()));
        long after = store.peek(next.refresh()).orElseThrow().familyExpiresAtMs();
        assertThat(after).isEqualTo(before);
    }

    @Test
    void replayingAnOldTokenAfterTheGraceWindowRevokesTheWholeFamily() throws Exception {
        props.setReuseGraceSeconds(-1);                // no grace: any replay counts as theft
        Session s = signup();
        Session legit = session(refresh(s.refresh())); // the real user rotates once

        MvcResult replay = refresh(s.refresh());       // the thief presents the stale token
        assertThat(replay.getResponse().getStatus()).isEqualTo(401);
        assertThat(clearsCookie(replay)).isTrue();

        MvcResult legitNext = refresh(legit.refresh()); // the real user's newest token is now dead too
        assertThat(legitNext.getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    void replayInsideTheGraceWindowIsRejectedButDoesNotKillTheSession() throws Exception {
        Session s = signup();
        Session winner = session(refresh(s.refresh()));

        MvcResult loser = refresh(s.refresh());        // second tab racing with the same old cookie
        assertThat(loser.getResponse().getStatus()).isEqualTo(401);
        assertThat(clearsCookie(loser)).as("must not clear the winner's fresh cookie").isFalse();

        assertThat(refresh(winner.refresh()).getResponse().getStatus()).isEqualTo(200);
    }

    @Test
    void missingOrUnknownCookieIsUnauthorized() throws Exception {
        assertThat(refresh(null).getResponse().getStatus()).isEqualTo(401);
        assertThat(refresh("not-a-real-token").getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    void logoutKillsThisSessionAndClearsTheCookie() throws Exception {
        Session s = signup();
        MvcResult out = mvc.perform(post("/auth/logout").cookie(new Cookie(COOKIE, s.refresh())))
                .andExpect(status().isNoContent()).andReturn();
        assertThat(clearsCookie(out)).isTrue();
        assertThat(refresh(s.refresh()).getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    void logoutWithoutACookieIsHarmless() throws Exception {
        mvc.perform(post("/auth/logout")).andExpect(status().isNoContent());
    }

    @Test
    void logoutAllKillsEverySessionOfTheAccount() throws Exception {
        Session first = signup();
        // a second device = a second family for the same account
        var rec = store.peek(first.refresh()).orElseThrow();
        String second = store.issueNewFamily(rec.type(), rec.accountId(), rec.email());

        mvc.perform(post("/auth/logout-all").header("Authorization", "Bearer " + first.access()))
                .andExpect(status().isNoContent());

        assertThat(refresh(first.refresh()).getResponse().getStatus()).isEqualTo(401);
        assertThat(refresh(second).getResponse().getStatus()).isEqualTo(401);
    }

    @Test
    void logoutAllRequiresAnAccessToken() throws Exception {
        mvc.perform(post("/auth/logout-all")).andExpect(status().isUnauthorized());
    }

    @Test
    void refreshForAnAccountThatNoLongerExistsFails() throws Exception {
        String raw = store.issueNewFamily(AccountType.CANDIDATE, 999_999_999L, "ghost-" + UUID.randomUUID() + "@example.test");
        MvcResult r = refresh(raw);
        assertThat(r.getResponse().getStatus()).isEqualTo(401);
        assertThat(clearsCookie(r)).isTrue();
    }

    @Test
    void crossSiteOriginIsRefusedAndConfiguredOriginIsAccepted() throws Exception {
        Session s = signup();
        mvc.perform(post("/auth/refresh").header("Origin", "https://evil.example").cookie(new Cookie(COOKIE, s.refresh())))
                .andExpect(status().isForbidden());
        // the refused request must not have consumed the token
        mvc.perform(post("/auth/refresh").header("Origin", "http://localhost:8080").cookie(new Cookie(COOKIE, s.refresh())))
                .andExpect(status().isOk());
    }

    @Test
    void expiredAccessTokenIsA401NotA500() throws Exception {
        ReflectionTestUtils.setField(jwtService, "expirationMs", -1000L);
        Session s = signup();                          // access token is born expired
        mvc.perform(get("/api/candidates/me").header("Authorization", "Bearer " + s.access()))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void garbageAccessTokenAndMissingTokenAre401() throws Exception {
        mvc.perform(get("/api/candidates/me").header("Authorization", "Bearer not.a.jwt"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/candidates/me")).andExpect(status().isUnauthorized());
    }

    @Test
    void wrongRoleIsStill403() throws Exception {
        Session s = signup();                          // a candidate
        mvc.perform(get("/api/hiring-managers/1").header("Authorization", "Bearer " + s.access()))
                .andExpect(status().isForbidden());
    }
}
