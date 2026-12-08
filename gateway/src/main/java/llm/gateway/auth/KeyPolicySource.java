package llm.gateway.auth;

import llm.contract.KeyPolicy;

import java.util.Optional;

/**
 * One lookup per request: token in, policy out; empty = reject with 401.
 * A store that cannot be asked throws {@code PolicyLookupException} — never an
 * empty result, which would read as a bad key.
 */
public interface KeyPolicySource {
    Optional<KeyPolicy> lookup(String bearerToken);
}
