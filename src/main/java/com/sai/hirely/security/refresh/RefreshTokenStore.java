package com.sai.hirely.security.refresh;

import com.sai.hirely.security.details.AccountType;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Redis-backed refresh-token storage.
 *
 * <pre>
 * rt:tok:{sha256(token)}   HASH  type,id,email,family,iat,famExp[,usedAt]   TTL = until family's absolute expiry
 * rt:fam:{familyId}        STR   "revoked"                                   TTL = refresh ttl
 * rt:min:{type}:{id}       STR   epoch-millis; tokens issued at/before are dead  TTL = refresh ttl ("log out everywhere")
 * </pre>
 *
 * Only the SHA-256 of a token is stored, so a Redis dump does not yield usable tokens.
 */
@Component
public class RefreshTokenStore {

    /** What a raw token resolves to. */
    public record Record(AccountType type, long accountId, String email, String familyId, long issuedAtMs, long familyExpiresAtMs) {}

    /** Outcome of atomically consuming a token. */
    public record Consumed(Status status, long usedAtMs, Record record) {
        public enum Status { OK, USED, MISSING }
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    private final StringRedisTemplate redis;
    private final RefreshProperties props;
    private final DefaultRedisScript<List> consumeScript;

    public RefreshTokenStore(StringRedisTemplate redis, RefreshProperties props) {
        this.redis = redis;
        this.props = props;
        this.consumeScript = new DefaultRedisScript<>();
        this.consumeScript.setLocation(new ClassPathResource("redis/consume-refresh-token.lua"));
        this.consumeScript.setResultType(List.class);
    }

    /** Starts a new family (a fresh login). Returns the raw token to put in the cookie. */
    public String issueNewFamily(AccountType type, long accountId, String email) {
        long now = System.currentTimeMillis();
        return issue(type, accountId, email, UUID.randomUUID().toString(), now, now + props.ttl().toMillis());
    }

    /** Continues a family after rotation; the absolute expiry does not move. */
    public String rotate(Record old) {
        return issue(old.type(), old.accountId(), old.email(), old.familyId(), System.currentTimeMillis(), old.familyExpiresAtMs());
    }

    private String issue(AccountType type, long accountId, String email, String family, long now, long famExp) {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String raw = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String key = tokenKey(raw);
        redis.opsForHash().putAll(key, Map.of(
                "type", type.name(),
                "id", Long.toString(accountId),
                "email", email,
                "family", family,
                "iat", Long.toString(now),
                "famExp", Long.toString(famExp)));
        redis.expire(key, Duration.ofMillis(Math.max(1, famExp - now)));
        return raw;
    }

    /** Atomically marks the token used (Lua), so two concurrent refreshes cannot both win. */
    @SuppressWarnings("unchecked")
    public Consumed consume(String raw) {
        long now = System.currentTimeMillis();
        List<Object> r = redis.execute(consumeScript, List.of(tokenKey(raw)), Long.toString(now));
        if (r == null || r.isEmpty() || "MISSING".equals(r.get(0))) {
            return new Consumed(Consumed.Status.MISSING, 0, null);
        }
        Record rec = new Record(
                AccountType.valueOf((String) r.get(2)),
                Long.parseLong((String) r.get(3)),
                (String) r.get(4),
                (String) r.get(5),
                Long.parseLong((String) r.get(6)),
                Long.parseLong((String) r.get(7)));
        return new Consumed("OK".equals(r.get(0)) ? Consumed.Status.OK : Consumed.Status.USED,
                Long.parseLong((String) r.get(1)), rec);
    }

    /** Looks a token up without using it (logout). */
    public Optional<Record> peek(String raw) {
        Map<Object, Object> h = redis.opsForHash().entries(tokenKey(raw));
        if (h.isEmpty()) return Optional.empty();
        return Optional.of(new Record(
                AccountType.valueOf((String) h.get("type")),
                Long.parseLong((String) h.get("id")),
                (String) h.get("email"),
                (String) h.get("family"),
                Long.parseLong((String) h.get("iat")),
                Long.parseLong((String) h.get("famExp"))));
    }

    public void revokeFamily(String familyId) {
        redis.opsForValue().set(familyKey(familyId), "revoked", props.ttl());
    }

    public boolean isFamilyRevoked(String familyId) {
        return Boolean.TRUE.equals(redis.hasKey(familyKey(familyId)));
    }

    /** "Log out everywhere": every refresh token issued up to now stops working. */
    public void revokeAllFor(AccountType type, long accountId) {
        redis.opsForValue().set(minKey(type, accountId), Long.toString(System.currentTimeMillis()), props.ttl());
    }

    public boolean isIssuedBeforeCutoff(Record rec) {
        String v = redis.opsForValue().get(minKey(rec.type(), rec.accountId()));
        return v != null && rec.issuedAtMs() <= Long.parseLong(v);
    }

    private static String tokenKey(String raw) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            return "rt:tok:" + HexFormat.of().formatHex(d);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
    private static String familyKey(String f) { return "rt:fam:" + f; }
    private static String minKey(AccountType t, long id) { return "rt:min:" + t.name() + ":" + id; }
}
