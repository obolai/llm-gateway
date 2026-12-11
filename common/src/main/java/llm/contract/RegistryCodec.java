package llm.contract;

import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Parses and validates the fleet registry YAML. Validation is total: every
 * violation is collected and reported in one exception, because a partial
 * list sends the operator fixing errors one at a time.
 */
public final class RegistryCodec {

    private static final Pattern CANONICAL_ID = Pattern.compile("[a-z0-9][a-z0-9.-]*");
    // The ledger sums cost as a single unit; the unit is fixed where prices
    // enter, so anything but this exact string is refused at load.
    private static final String LEDGER_CURRENCY = "USD";
    // Duplicate keys in a hand-edited registry must fail loudly; last-wins
    // would silently override a price entry.
    private static final ObjectMapper YAML = new ObjectMapper(
            YAMLFactory.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .build());

    private RegistryCodec() {
    }

    public static ModelRegistry parse(String yaml) {
        JsonNode root = readTree(yaml);
        List<String> problems = new ArrayList<>();

        String version = text(root.get("version"));
        if (version == null) {
            problems.add("version is missing or blank");
        }

        Map<String, ModelEntry> models = parseModels(root, problems);
        Map<String, List<String>> capabilities = parseCapabilities(root);
        validateReferences(models, capabilities, problems);
        Map<String, List<String>> quotaMarkers = parseQuotaMarkers(root, capabilities, problems);
        Map<String, PriceEntry> prices = parsePrices(root, problems);
        for (String id : models.keySet()) {
            if (!prices.containsKey(id)) {
                problems.add("model has no price entry: " + id);
            }
        }
        for (String id : prices.keySet()) {
            if (!models.containsKey(id)) {
                // An orphaned entry survives a model rename silently otherwise.
                problems.add("price entry matches no model: " + id);
            }
        }

        if (!problems.isEmpty()) {
            throw new IllegalArgumentException("registry invalid: " + String.join("; ", problems));
        }
        return new ModelRegistry(version, Map.copyOf(models), Map.copyOf(capabilities),
                Map.copyOf(prices), Map.copyOf(quotaMarkers));
    }

    private static JsonNode readTree(String yaml) {
        try {
            return YAML.readTree(yaml);
        } catch (IOException e) {
            throw new IllegalArgumentException("registry is not valid YAML: " + e.getMessage(), e);
        }
    }

    private static Map<String, ModelEntry> parseModels(JsonNode root, List<String> problems) {
        Map<String, ModelEntry> models = new LinkedHashMap<>();
        for (JsonNode node : root.path("models")) {
            if (!node.isObject()) {
                problems.add("models contains a non-object entry");
                continue;
            }
            String id = text(node.get("id"));
            String provider = text(node.get("provider"));
            String modelId = text(node.get("model_id"));
            String failover = text(node.get("failover"));
            if (id == null) {
                problems.add("model entry without id");
                continue;
            }
            if (!CANONICAL_ID.matcher(id).matches()) {
                problems.add("model id is not canonical lowercase: " + id);
            }
            if (provider == null || modelId == null) {
                problems.add("model entry missing provider or model_id: " + id);
            } else if (!isProviderSafeModelId(modelId)) {
                // The gateway splices model_id into forwarded bodies verbatim;
                // anything but printable ASCII without quotes or backslashes
                // must fail here, at startup — not on the request path.
                problems.add("model_id is not printable ASCII without quote/backslash: " + id);
            }
            String key = id.toLowerCase(Locale.ROOT);
            if (models.putIfAbsent(key, new ModelEntry(id, provider, modelId, failover)) != null) {
                problems.add("duplicate model id (case-insensitive): " + id);
            }
        }
        if (models.isEmpty()) {
            problems.add("no models");
        }
        return models;
    }

    private static Map<String, List<String>> parseCapabilities(JsonNode root) {
        Map<String, List<String>> capabilities = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : root.path("capabilities").properties()) {
            List<String> list = new ArrayList<>();
            entry.getValue().forEach(cap -> list.add(cap.asText()));
            capabilities.put(entry.getKey(), List.copyOf(list));
        }
        return capabilities;
    }

    /**
     * Parses the optional quota-marker section. Absent as a whole means no
     * quota classification — but a row that is present must be worth its
     * place: blank entries carry no match, and an empty string marker would
     * match every body, so a row of only blanks is refused rather than
     * silently deadly.
     */
    private static Map<String, List<String>> parseQuotaMarkers(JsonNode root,
                                                              Map<String, List<String>> capabilities,
                                                              List<String> problems) {
        Map<String, List<String>> markers = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : root.path("quota_429_markers").properties()) {
            String provider = entry.getKey();
            boolean keyUsable = true;
            if (!capabilities.containsKey(provider)) {
                problems.add("quota markers for unknown provider: " + provider);
                keyUsable = false;
            }
            if (!provider.equals(provider.toLowerCase(Locale.ROOT))) {
                problems.add("quota marker key is not canonical lowercase: " + provider);
                keyUsable = false;
            }
            List<String> row = new ArrayList<>();
            for (JsonNode marker : entry.getValue()) {
                String text = marker.asText();
                if (text.isBlank()) {
                    continue;
                }
                if (!isPrintableAscii(text)) {
                    problems.add("quota marker for " + provider + " is not printable ASCII: " + text);
                    continue;
                }
                row.add(text);
            }
            if (row.isEmpty()) {
                problems.add("quota marker list is empty: " + provider);
            } else if (keyUsable) {
                markers.put(provider, List.copyOf(row));
            }
        }
        return markers;
    }

    private static void validateReferences(Map<String, ModelEntry> models,
                                           Map<String, List<String>> capabilities,
                                           List<String> problems) {
        for (ModelEntry entry : models.values()) {
            if (entry.provider() != null && !capabilities.containsKey(entry.provider())) {
                problems.add("provider has no capability list: " + entry.provider());
            }
            if (entry.failover() == null) {
                continue;
            }
            String target = entry.failover().toLowerCase(Locale.ROOT);
            if (target.equals(entry.id().toLowerCase(Locale.ROOT))) {
                problems.add("model fails over to itself: " + entry.id());
            } else if (!models.containsKey(target)) {
                problems.add("failover target is not a registered model: " + entry.failover());
            }
        }
    }

    private static Map<String, PriceEntry> parsePrices(JsonNode root, List<String> problems) {
        Map<String, PriceEntry> prices = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : root.path("prices").properties()) {
            String id = entry.getKey();
            if (!id.equals(id.toLowerCase(Locale.ROOT))) {
                problems.add("price key is not canonical lowercase: " + id);
            }
            JsonNode node = entry.getValue();
            String currency = text(node.get("currency"));
            BigDecimal input = decimal(node.get("input"));
            BigDecimal output = decimal(node.get("output"));
            BigDecimal cacheWrite = decimal(node.get("cache_write"));
            BigDecimal cacheRead = decimal(node.get("cache_read"));
            if (currency == null || input == null || output == null || cacheWrite == null || cacheRead == null) {
                problems.add("price entry missing currency or a rate: " + id);
                continue;
            }
            if (!LEDGER_CURRENCY.equals(currency)) {
                problems.add("price row currency must be " + LEDGER_CURRENCY
                        + ", got: " + currency + " for id " + id);
                continue;
            }
            prices.put(id.toLowerCase(Locale.ROOT),
                    new PriceEntry(currency, input, output, cacheWrite, cacheRead));
        }
        return prices;
    }

    private static boolean isProviderSafeModelId(String modelId) {
        return modelId.chars().allMatch(c -> c >= 0x20 && c <= 0x7E && c != '"' && c != '\\');
    }

    private static boolean isPrintableAscii(String text) {
        return text.chars().allMatch(c -> c >= 0x20 && c <= 0x7E);
    }

    private static String text(JsonNode node) {
        return node != null && node.isTextual() && !node.asText().isBlank() ? node.asText() : null;
    }

    private static BigDecimal decimal(JsonNode node) {
        return node != null && node.isNumber() ? node.decimalValue() : null;
    }
}
