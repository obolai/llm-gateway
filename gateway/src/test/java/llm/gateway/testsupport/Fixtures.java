package llm.gateway.testsupport;

import llm.contract.ModelEntry;
import llm.contract.ModelRegistry;
import llm.gateway.proxy.ProviderConfig;
import llm.gateway.proxy.Providers;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Gateway-level test wiring: a small registry with one failover pair and an
 * alias, plus provider sets assembled per test (tests decide which providers
 * are "configured" the same way the main wiring does — by including them).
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
                Map.of());
    }

    public static Providers providers(ProviderConfig... configs) {
        Map<String, ProviderConfig> byName = new LinkedHashMap<>();
        for (ProviderConfig config : configs) {
            byName.put(config.name(), config);
        }
        return new Providers(byName);
    }
}
