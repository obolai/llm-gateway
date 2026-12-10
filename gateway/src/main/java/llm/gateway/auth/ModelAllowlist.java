package llm.gateway.auth;

import llm.contract.KeyPolicy;
import llm.contract.ModelEntry;
import llm.contract.ModelRegistry;

/**
 * Which model ids a key may use. One home for the rule, because the routing
 * check and the listing must never disagree: a list that names an id the next
 * request refuses is worse than no list.
 */
public final class ModelAllowlist {

    private ModelAllowlist() {
    }

    /**
     * The id whose permission an entry inherits. An alias names another entry
     * through its provider model id, so it is authorized by that entry's id and
     * can never widen what the alias target allows.
     */
    public static String authorizedModel(ModelRegistry registry, ModelEntry entry) {
        return registry.resolve(entry.modelId()).map(ModelEntry::id).orElse(entry.id());
    }

    /** True when the policy may request this entry: everything, or its authorized id. */
    public static boolean permits(KeyPolicy policy, ModelRegistry registry, ModelEntry entry) {
        return policy.modelAllowlist().contains("*")
                || policy.modelAllowlist().contains(authorizedModel(registry, entry));
    }
}
