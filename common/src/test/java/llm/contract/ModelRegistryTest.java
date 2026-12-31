package llm.contract;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Resolution is the client-facing contract: whatever case the client spells a
 * model in, it resolves to the same registry entry, and an unknown model
 * resolves to nothing (the gateway answers 404, never a hopeful forward).
 * The file-based test pins the real fleet registry: it must parse, every
 * failover target must exist, aliases must land on the GLM tier matching
 * their class, and the owner's target pairing (flagship-to-flagship,
 * flash-to-flash across providers) must hold.
 */
class ModelRegistryTest {

    private static ModelRegistry fixture() {
        Map<String, ModelEntry> models = Map.of(
                "glm-4.6", new ModelEntry("glm-4.6", "glm", "glm-4.6", "deepseek-chat"));
        return new ModelRegistry("test", models, Map.of(), Map.of());
    }

    @Test
    void resolvesCaseVariantsToTheSameEntry() {
        ModelRegistry registry = fixture();
        assertEquals(registry.resolve("glm-4.6"), registry.resolve("GLM-4.6"));
        assertEquals(registry.resolve("Glm-4.6"), registry.resolve("glm-4.6"));
        assertEquals("glm", registry.resolve("GLM-4.6").orElseThrow().provider());
    }

    @Test
    void unknownAndNullResolveToNothing() {
        ModelRegistry registry = fixture();
        assertTrue(registry.resolve("gpt-x").isEmpty());
        assertTrue(registry.resolve("").isEmpty());
        assertTrue(registry.resolve(null).isEmpty());
    }

    @Test
    void fleetRegistryFileHoldsItsInvariants() throws Exception {
        String yaml = Files.readString(Path.of("../model-registry/registry.yaml"));
        ModelRegistry registry = RegistryCodec.parse(yaml);

        // The version names the book that priced every row; it is what a
        // ledger row carries, so the shipped file's version is pinned exactly.
        assertEquals("2026-12-11.1", registry.version());
        assertTrue(registry.models().size() >= 9, "expected the full fleet, got " + registry.models().size());
        // Every failover target exists (parse already enforces this; the
        // pairing itself is the pin: GLM and MiniMax fail over to each other
        // within a tier — flagship to flagship, flash to flash).
        assertEquals("minimax-m4", registry.resolve("glm-5.3").orElseThrow().failover());
        assertEquals("minimax-m4", registry.resolve("glm-5.4").orElseThrow().failover());
        assertEquals("minimax-m3.1-flash", registry.resolve("glm-5.3-flash").orElseThrow().failover());
        // The retired GLM rows are gone from the fleet: a request naming one
        // is unknown (the gateway answers 404), never a hopeful forward.
        assertTrue(registry.resolve("glm-5.2").isEmpty());
        assertTrue(registry.resolve("glm-4.7").isEmpty());
        assertTrue(registry.resolve("glm-4.6").isEmpty());
        assertEquals("glm-5.3", registry.resolve("minimax-m4").orElseThrow().failover());
        assertEquals("glm-5.3-flash", registry.resolve("minimax-m3.1-flash").orElseThrow().failover());
        // DeepSeek is manual selection only: nothing fails over to it and it
        // fails over to nothing — the registry comment block carries why.
        assertNull(registry.resolve("deepseek-v4-pro").orElseThrow().failover());
        assertNull(registry.resolve("deepseek-flash").orElseThrow().failover());
        // Aliases route to the GLM tier matching their class — aligned with
        // the owner's dispatch env (opus → glm-5.4, sonnet → glm-5.3) — and
        // fail over to the same target as that tier.
        assertEquals("glm-5.4", registry.resolve("claude-opus-4-7").orElseThrow().modelId());
        assertEquals("glm", registry.resolve("claude-opus-4-7").orElseThrow().provider());
        assertEquals("minimax-m4", registry.resolve("claude-opus-4-7").orElseThrow().failover());
        assertEquals("glm-5.3", registry.resolve("claude-sonnet-4-6").orElseThrow().modelId());
        assertEquals("glm", registry.resolve("claude-sonnet-4-6").orElseThrow().provider());
        assertEquals("minimax-m4", registry.resolve("claude-sonnet-4-6").orElseThrow().failover());
        // Live-traffic spellings resolve case-insensitively.
        assertEquals("glm", registry.resolve("GLM-5.3-Flash").orElseThrow().provider());
        // Prices exist per model and carry a currency — the book is USD-only
        // (international reference prices, registry 2026-12-09.1).
        registry.models().keySet().forEach(id ->
                assertTrue(registry.prices().containsKey(id), "no price for " + id));
        registry.models().keySet().forEach(id ->
                assertEquals("USD", registry.prices().get(id).currency(), "non-USD price for " + id));
        assertEquals("USD", registry.prices().get("deepseek-v4-pro").currency());
    }
}
