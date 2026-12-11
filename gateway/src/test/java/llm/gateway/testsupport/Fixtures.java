package llm.gateway.testsupport;

import llm.contract.ModelEntry;
import llm.contract.ModelRegistry;
import llm.contract.PriceEntry;
import llm.gateway.proxy.ProviderConfig;
import llm.gateway.proxy.Providers;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Gateway-level test wiring: a small registry with one failover pair, an
 * alias, and the price rows the post-response budget correction reads, plus
 * provider sets assembled per test (tests decide which providers are
 * "configured" the same way the main wiring does — by including them).
 */
public final class Fixtures {

    private Fixtures() {
    }

    public static ModelRegistry registry() {
        Map<String, ModelEntry> models = new LinkedHashMap<>();
        models.put("glm-4.6", new ModelEntry("glm-4.6", "glm", "glm-4.6", "deepseek-v4-pro"));
        models.put("glm-5.3", new ModelEntry("glm-5.3", "glm", "glm-5.3", "deepseek-v4-pro"));
        models.put("deepseek-v4-pro",
                new ModelEntry("deepseek-v4-pro", "deepseek", "deepseek-v4-pro", "glm-4.6"));
        models.put("claude-sonnet-4-6",
                new ModelEntry("claude-sonnet-4-6", "glm", "glm-4.6", "deepseek-v4-pro"));
        return new ModelRegistry("test", Map.copyOf(models),
                Map.of("glm", List.of("streaming", "tools"),
                        "deepseek", List.of("streaming", "tools")),
                prices(), Map.of());
    }

    /**
     * Price rows chosen for the arithmetic, not the fleet's real book:
     * glm-5.3's row differs from its failover's, while glm-4.6, its failover
     * pair deepseek-v4-pro, and the alias that resolves to it all share one
     * row — so a correction's numbers say which row priced it exactly when
     * a test needs them to, and never by accident otherwise.
     */
    private static Map<String, PriceEntry> prices() {
        Map<String, PriceEntry> prices = new LinkedHashMap<>();
        prices.put("glm-5.3", priced("2.00", "4.00", "2.00", "1.00"));
        prices.put("glm-4.6", priced("1.00", "2.00", "1.00", "0.50"));
        prices.put("deepseek-v4-pro", priced("1.00", "2.00", "1.00", "0.50"));
        prices.put("claude-sonnet-4-6", priced("1.00", "2.00", "1.00", "0.50"));
        return Map.copyOf(prices);
    }

    private static PriceEntry priced(String input, String output, String cacheWrite, String cacheRead) {
        return new PriceEntry("USD", new BigDecimal(input), new BigDecimal(output),
                new BigDecimal(cacheWrite), new BigDecimal(cacheRead));
    }

    public static Providers providers(ProviderConfig... configs) {
        Map<String, ProviderConfig> byName = new LinkedHashMap<>();
        for (ProviderConfig config : configs) {
            byName.put(config.name(), config);
        }
        return new Providers(byName);
    }
}
