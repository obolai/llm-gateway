package llm.contract;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KeyPolicyTest {

    private final KeyPolicy policy = new KeyPolicy(7, 3, "platform",
            List.of("glm-4.6", "*"), 50_00L, 600, 120_00L, false);

    @Test
    void carriesAuthorizationAndAttributionFields() {
        assertEquals(7, policy.keyId());
        assertEquals(3, policy.teamId());
        assertEquals("platform", policy.teamName());
        assertEquals(List.of("glm-4.6", "*"), policy.modelAllowlist());
        assertEquals(50_00L, policy.dailyBudgetCents());
        assertEquals(600, policy.rpmLimit());
        assertEquals(120_00L, policy.monthlyBudgetCents());
        assertEquals(false, policy.revoked());
    }

    @Test
    void valueSemanticsForCacheAndComparison() {
        KeyPolicy same = new KeyPolicy(7, 3, "platform",
                List.of("glm-4.6", "*"), 50_00L, 600, 120_00L, false);
        KeyPolicy revoked = new KeyPolicy(7, 3, "platform",
                List.of("glm-4.6", "*"), 50_00L, 600, 120_00L, true);

        assertEquals(policy, same);
        assertEquals(policy.hashCode(), same.hashCode());
        assertNotEquals(policy, revoked);
        assertTrue(policy.toString().contains("KeyPolicy"), policy.toString());
    }
}
