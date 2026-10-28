package llm.gateway.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Phase-1 stand-in for virtual keys (spec build-order step 2): one static key
 * from the environment, constant-time compared, fail-closed when unconfigured
 * (null or blank — a set-but-empty env var must not authenticate anything).
 */
public final class StaticKeyAuthenticator {

    private final byte[] expected;

    public StaticKeyAuthenticator(String configuredKey) {
        this.expected = (configuredKey == null || configuredKey.isBlank())
                ? null
                : configuredKey.getBytes(StandardCharsets.UTF_8);
    }

    public boolean authenticate(String authorizationHeader) {
        if (expected == null || authorizationHeader == null) {
            return false;
        }
        String bearer = authorizationHeader.startsWith("Bearer ") ? authorizationHeader.substring(7) : "";
        return MessageDigest.isEqual(expected, bearer.getBytes(StandardCharsets.UTF_8));
    }
}
