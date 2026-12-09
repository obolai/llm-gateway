package llm.gateway.testsupport;

import llm.contract.KeyPolicy;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FakeKeyPolicySourceTest {

    @Test
    void putLookupRemoveRoundTrip() {
        FakeKeyPolicySource source = new FakeKeyPolicySource();
        KeyPolicy policy = new KeyPolicy(1, 1, "t", List.of("*"), 0, 0, 0, false);
        assertFalse(source.lookup("sk-llm-fake").isPresent());
        source.put("sk-llm-fake", policy);
        assertEquals(Optional.of(policy), source.lookup("sk-llm-fake"));
        source.remove("sk-llm-fake");
        assertFalse(source.lookup("sk-llm-fake").isPresent());
    }

    @Test
    void nullTokenFailsClosed() {
        assertFalse(new FakeKeyPolicySource().lookup(null).isPresent());
    }

    @Test
    void presentLookupReturnsPolicyForTask7Scenarios() {
        FakeKeyPolicySource source = new FakeKeyPolicySource();
        source.put("sk-llm-fake", new KeyPolicy(7, 3, "team", List.of("glm-4.6"), 500, 60, 0, false));
        assertTrue(source.lookup("sk-llm-fake").isPresent());
        assertEquals("team", source.lookup("sk-llm-fake").orElseThrow().teamName());
    }
}
