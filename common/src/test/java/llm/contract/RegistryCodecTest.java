package llm.contract;

import com.fasterxml.jackson.core.JsonProcessingException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The registry codec must reject a fleet file that would route wrongly at
 * runtime — unknown failover targets, duplicate ids, missing prices — and it
 * must report every violation at once, not one per deploy cycle.
 */
class RegistryCodecTest {

    private static final String VALID = """
            version: "test-1"
            models:
              - {id: glm-4.6, provider: glm, model_id: glm-4.6, failover: deepseek-chat}
              - {id: deepseek-chat, provider: deepseek, model_id: deepseek-chat, failover: glm-4.6}
              - {id: sonnet-class, provider: glm, model_id: glm-4.6, failover: deepseek-chat}
            capabilities:
              glm: [streaming, tools]
              deepseek: [streaming, tools]
            prices:
              glm-4.6: {currency: USD, input: 4, output: 16, cache_write: 4, cache_read: 0.4}
              deepseek-chat: {currency: USD, input: 0.27, output: 1.1, cache_write: 0.27, cache_read: 0.027}
              sonnet-class: {currency: USD, input: 4, output: 16, cache_write: 4, cache_read: 0.4}
            """;

    @Test
    void rejectsNonUsdPriceRow() {
        // The ledger sums cost as one unit; a non-USD magnitude booked as USD
        // is quiet corruption, so the row is refused at load, by name.
        String cny = VALID.replace("glm-4.6: {currency: USD", "glm-4.6: {currency: CNY");
        IllegalArgumentException cnyRejected = assertThrows(IllegalArgumentException.class,
                () -> RegistryCodec.parse(cny));
        assertTrue(cnyRejected.getMessage().contains("must be USD"), cnyRejected.getMessage());
        assertTrue(cnyRejected.getMessage().contains("CNY"), cnyRejected.getMessage());
        assertTrue(cnyRejected.getMessage().contains("glm-4.6"), cnyRejected.getMessage());

        // Exactly "USD": a case variant is a different unit string, not a match.
        String lowercase = VALID.replace("deepseek-chat: {currency: USD", "deepseek-chat: {currency: usd");
        IllegalArgumentException lowerRejected = assertThrows(IllegalArgumentException.class,
                () -> RegistryCodec.parse(lowercase));
        assertTrue(lowerRejected.getMessage().contains("must be USD"), lowerRejected.getMessage());
        assertTrue(lowerRejected.getMessage().contains("deepseek-chat"), lowerRejected.getMessage());
    }

    @Test
    void parsesValidRegistryWithAliasesAndCurrencies() {
        ModelRegistry registry = RegistryCodec.parse(VALID);

        assertEquals("test-1", registry.version());
        assertEquals(3, registry.models().size());
        assertEquals(new BigDecimal("0.4"), registry.prices().get("glm-4.6").cacheRead());
        assertEquals("USD", registry.prices().get("deepseek-chat").currency());
        // An alias is a normal entry that happens to point at another model id.
        assertEquals("glm-4.6", registry.models().get("sonnet-class").modelId());
        assertEquals(List.of("streaming", "tools"), registry.capabilities().get("glm"));
    }

    @Test
    void unparseableYamlIsRejectedAsIllegalArgument() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> RegistryCodec.parse("version: [unclosed"));
        assertTrue(e.getMessage().contains("not valid YAML"));
        // The Jackson cause carries the line/column location — that contract
        // is why the wrap keeps the cause instead of just the message.
        assertTrue(e.getCause() instanceof JsonProcessingException);
    }

    @Test
    void rejectsDuplicatePriceKey() {
        // Hand-edited file: the same price key twice must not silently win.
        String duplicate = VALID.replace(
                "  sonnet-class: {currency: USD, input: 4, output: 16, cache_write: 4, cache_read: 0.4}",
                "  sonnet-class: {currency: USD, input: 4, output: 16, cache_write: 4, cache_read: 0.4}\n"
                        + "  sonnet-class: {currency: USD, input: 1, output: 1, cache_write: 1, cache_read: 1}");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> RegistryCodec.parse(duplicate));
        assertTrue(e.getMessage().contains("not valid YAML"));
    }

    @Test
    void reportsEveryViolationInOneMessage() {
        String twoProblems = VALID
                .replace("failover: deepseek-chat}", "failover: no-such-model}")
                .replace("version: \"test-1\"", "version: \"\"");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> RegistryCodec.parse(twoProblems));
        assertTrue(e.getMessage().contains("no-such-model"));
        assertTrue(e.getMessage().contains("version"));
    }

    @Test
    void rejectsCaseInsensitiveDuplicateIds() {
        String duplicate = VALID.replace(
                "  - {id: sonnet-class, provider: glm, model_id: glm-4.6, failover: deepseek-chat}",
                "  - {id: sonnet-class, provider: glm, model_id: glm-4.6, failover: deepseek-chat}\n"
                        + "  - {id: GLM-4.6, provider: glm, model_id: glm-4.6}");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> RegistryCodec.parse(duplicate));
        assertTrue(e.getMessage().contains("GLM-4.6"));
    }

    @Test
    void rejectsNonCanonicalId() {
        String bad = VALID.replace("id: sonnet-class", "id: Sonnet_Class");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> RegistryCodec.parse(bad));
        assertTrue(e.getMessage().contains("Sonnet_Class"));
    }

    @Test
    void rejectsSelfFailover() {
        String self = VALID.replace("failover: glm-4.6}", "failover: deepseek-chat}");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> RegistryCodec.parse(self));
        assertTrue(e.getMessage().contains("fails over to itself"));
    }

    @Test
    void rejectsProviderWithoutCapabilityList() {
        String noCaps = VALID.replace("glm: [streaming, tools]", "other: [streaming]");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> RegistryCodec.parse(noCaps));
        assertTrue(e.getMessage().contains("no capability list: glm"));
    }

    @Test
    void rejectsMissingPriceEntryAndMissingRate() {
        String noPrice = VALID.replaceFirst("(?m)^  sonnet-class:.*\\n", "");
        IllegalArgumentException missingEntry = assertThrows(IllegalArgumentException.class,
                () -> RegistryCodec.parse(noPrice));
        assertTrue(missingEntry.getMessage().contains("no price entry: sonnet-class"));

        String missingRate = VALID.replace("input: 4, output: 16, cache_write: 4, cache_read: 0.4}",
                "input: 4, cache_write: 4, cache_read: 0.4}");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> RegistryCodec.parse(missingRate));
        assertTrue(e.getMessage().contains("missing currency or a rate: glm-4.6"));
    }

    @Test
    void rejectsUnsafeProviderModelId() {
        // The gateway splices model_id verbatim into forwarded bodies; a quote
        // or control character must fail at startup, not mid-request.
        String quoted = VALID.replace("model_id: glm-4.6, failover: deepseek-chat}",
                "model_id: \"bad\\\"id\", failover: deepseek-chat}");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> RegistryCodec.parse(quoted));
        assertTrue(e.getMessage().contains("not printable ASCII"));
    }

    @Test
    void rejectsOrphanedAndNonCanonicalPriceEntries() {
        String orphan = VALID.replace(
                "  deepseek-chat: {currency: USD, input: 0.27, output: 1.1, cache_write: 0.27, cache_read: 0.027}",
                "  deepseek-chat: {currency: USD, input: 0.27, output: 1.1, cache_write: 0.27, cache_read: 0.027}\n"
                        + "  retired-model: {currency: USD, input: 1, output: 1, cache_write: 1, cache_read: 1}");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> RegistryCodec.parse(orphan));
        assertTrue(e.getMessage().contains("price entry matches no model: retired-model"));

        String nonCanonical = VALID.replace("  sonnet-class: {currency: USD",
                "  Sonnet-Class: {currency: USD");
        IllegalArgumentException e2 = assertThrows(IllegalArgumentException.class,
                () -> RegistryCodec.parse(nonCanonical));
        assertTrue(e2.getMessage().contains("price key is not canonical lowercase: Sonnet-Class"));
    }
}
