package llm.gateway.auth;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StaticKeyAuthenticatorTest {

    @Test
    void acceptsExactBearerToken() {
        assertTrue(new StaticKeyAuthenticator("sk-llm-test").authenticate("Bearer sk-llm-test"));
    }

    @Test
    void rejectsWrongTokenWrongSchemeAndMissingHeader() {
        StaticKeyAuthenticator auth = new StaticKeyAuthenticator("sk-llm-test");
        assertFalse(auth.authenticate("Bearer sk-llm-wrong"));
        assertFalse(auth.authenticate("Basic sk-llm-test"));
        assertFalse(auth.authenticate(null));
        assertFalse(auth.authenticate(""));
    }

    @Test
    void failsClosedWhenNoKeyConfigured() {
        assertFalse(new StaticKeyAuthenticator(null).authenticate("Bearer anything"));
    }

    @Test
    void failsClosedWhenKeyConfiguredBlank() {
        assertFalse(new StaticKeyAuthenticator("").authenticate("Bearer "));
    }
}
