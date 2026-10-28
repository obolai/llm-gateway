package llm.gateway.auth;

import llm.contract.KeyPolicy;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StaticKeyPolicySourceTest {

    @Test
    void matchingTokenGetsAllowAllPolicy() {
        Optional<KeyPolicy> policy = new StaticKeyPolicySource("sk-llm-static").lookup("sk-llm-static");
        assertTrue(policy.isPresent());
        assertEquals(List.of("*"), policy.get().modelAllowlist());
    }

    @Test
    void failsClosedOnWrongNullAndBlankToken() {
        StaticKeyPolicySource source = new StaticKeyPolicySource("sk-llm-static");
        assertFalse(source.lookup("wrong").isPresent());
        assertFalse(source.lookup(null).isPresent());
        assertFalse(source.lookup("").isPresent());
        assertFalse(new StaticKeyPolicySource("").lookup("x").isPresent(), "blank config = nothing authenticates");
    }
}
