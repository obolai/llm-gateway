package llm.gateway.auth;

import llm.contract.KeyPolicy;

import java.util.Optional;

/** One lookup per request: token in, policy out; empty = reject with 401. */
public interface KeyPolicySource {
    Optional<KeyPolicy> lookup(String bearerToken);
}
