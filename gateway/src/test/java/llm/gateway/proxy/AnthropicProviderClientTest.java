package llm.gateway.proxy;

import llm.gateway.testsupport.FakeProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The provider client never lets an invalid header reach a caller as the
 * JDK's own exception: that exception's message quotes the whole header
 * value, and a header value here is the provider key.
 */
class AnthropicProviderClientTest {

    /** Stands in for the key: any line or message carrying it fails the test. */
    private static final String MARKER = "SENTINEL_PROVIDER_KEY_5c1d";

    private FakeProvider provider;

    @AfterEach
    void stop() {
        if (provider != null) {
            provider.close();
        }
    }

    @Test
    void anUnsendableHeaderBecomesProviderUnavailableWithoutTheValue() {
        // A header value the JDK refuses would otherwise escape as its own
        // exception, whose message quotes the key in plain text. It becomes
        // a fixed failure with no cause instead, and nothing is ever sent.
        provider = FakeProvider.startJson(200, "{}");

        ProviderUnavailableException e = assertThrows(ProviderUnavailableException.class,
                () -> new AnthropicProviderClient().send(provider.baseUri().resolve("/v1/messages"),
                        new byte[0], Map.of("authorization", "Bearer sk-" + MARKER + "\n")));

        assertEquals("provider request rejected before it was sent", e.getMessage());
        assertNull(e.getCause(), "a cause would carry the rejected value in its message");
        assertEquals(0, e.getSuppressed().length);
        assertTrue(provider.capturedRequests().isEmpty(), "the request must never leave the gateway");
    }
}
