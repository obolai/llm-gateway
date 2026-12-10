package llm.gateway.auth;

import llm.contract.KeyPolicy;

import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Read-only Postgres lookup behind a 60s in-process cache (spec D4). Revocation
 * visibility is bounded by the TTL — accepted by the spec; the control plane
 * is the sole writer. Cache key is the token's sha-256 (never the plaintext).
 * Expired entries are swept on each cache miss (bounding memory to active
 * tokens), and failed lookups are never cached, so an outage neither leaks
 * memory nor outlives recovery.
 */
public final class PostgresKeyPolicySource implements KeyPolicySource {

    private static final Duration TTL = Duration.ofSeconds(60);

    private final String url;
    private final String user;
    private final String password;
    private final Clock clock;
    private final ConcurrentHashMap<String, Cached> cache = new ConcurrentHashMap<>();

    private record Cached(Optional<KeyPolicy> policy, Instant expiresAt) {
    }

    public PostgresKeyPolicySource(String url, String user, String password) {
        this(url, user, password, Clock.systemUTC());
    }

    public PostgresKeyPolicySource(String url, String user, String password, Clock clock) {
        this.url = url;
        this.user = user;
        this.password = password;
        this.clock = clock;
    }

    @Override
    public Optional<KeyPolicy> lookup(String bearerToken) {
        if (bearerToken == null || bearerToken.isBlank()) {
            return Optional.empty();
        }
        String hash = sha256(bearerToken);
        Instant now = clock.instant();
        Cached cached = cache.get(hash);
        if (cached != null && now.isBefore(cached.expiresAt())) {
            return cached.policy();
        }
        Optional<KeyPolicy> policy;
        try {
            policy = query(hash);
        } catch (SQLException e) {
            // Reported to the caller, never answered as "no such key" — and
            // never cached: the next lookup must see recovery, not this failure.
            throw new PolicyLookupException(e);
        }
        sweepExpired(now);
        cache.put(hash, new Cached(policy, now.plus(TTL)));
        return policy;
    }

    private void sweepExpired(Instant now) {
        cache.values().removeIf(cached -> !now.isBefore(cached.expiresAt()));
    }

    int cacheSize() {
        return cache.size();
    }

    private Optional<KeyPolicy> query(String keyHash) throws SQLException {
        String sql = "SELECT k.id, k.team_id, t.name, k.model_allowlist, k.daily_budget_cents, "
                + "k.rpm_limit, t.monthly_budget_cents, k.revoked_at FROM keys k "
                + "JOIN teams t ON t.id = k.team_id WHERE k.key_hash = ?";
        try (Connection conn = DriverManager.getConnection(url, user, password);
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, keyHash);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                if (rs.getTimestamp("revoked_at") != null) {
                    return Optional.empty();
                }
                List<String> allowlist = Arrays.stream(rs.getString("model_allowlist").split(","))
                        .map(String::trim).filter(s -> !s.isEmpty()).toList();
                return Optional.of(new KeyPolicy(
                        rs.getLong("id"), rs.getLong("team_id"), rs.getString("name"),
                        allowlist, rs.getLong("daily_budget_cents"), rs.getInt("rpm_limit"),
                        rs.getLong("monthly_budget_cents"), false));
            }
        }
    }

    private static String sha256(String value) {
        try {
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
