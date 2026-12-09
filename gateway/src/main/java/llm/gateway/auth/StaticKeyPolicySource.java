package llm.gateway.auth;

import llm.contract.KeyPolicy;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Optional;

/**
 * Legacy bootstrap mode (spec build-order step 2): one static key from the
 * environment, constant-time compared, fail-closed when unconfigured (null or
 * blank — a set-but-empty env var must not authenticate anything). On match it
 * returns a fixed allow-all policy; no virtual keys, no budgets, no limits.
 */
public final class StaticKeyPolicySource implements KeyPolicySource {

    private static final KeyPolicy ALLOW_ALL =
            new KeyPolicy(0, 0, "static", List.of("*"), 0, 0, 0, false);

    private final byte[] expected;

    public StaticKeyPolicySource(String staticKey) {
        this.expected = (staticKey == null || staticKey.isBlank())
                ? null
                : staticKey.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public Optional<KeyPolicy> lookup(String bearerToken) {
        if (expected == null || bearerToken == null || bearerToken.isBlank()) {
            return Optional.empty();
        }
        if (!MessageDigest.isEqual(expected, bearerToken.getBytes(StandardCharsets.UTF_8))) {
            return Optional.empty();
        }
        return Optional.of(ALLOW_ALL);
    }
}
