package llm.gateway.testsupport;

import llm.contract.KeyPolicy;
import llm.gateway.auth.KeyPolicySource;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Test double: token -> policy map; missing token = empty (401 path). */
public final class FakeKeyPolicySource implements KeyPolicySource {

    private final Map<String, KeyPolicy> policies = new ConcurrentHashMap<>();

    public void put(String token, KeyPolicy policy) {
        policies.put(token, policy);
    }

    public void remove(String token) {
        policies.remove(token);
    }

    @Override
    public Optional<KeyPolicy> lookup(String bearerToken) {
        if (bearerToken == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(policies.get(bearerToken));
    }
}
