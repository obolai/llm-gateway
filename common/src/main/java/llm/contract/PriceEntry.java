package llm.contract;

import java.math.BigDecimal;

/**
 * List price per million tokens for one model, in the currency the provider
 * publishes (GLM bills CNY, DeepSeek USD). Internal accounting only —
 * subscription plans charge flat; the ledger consumer applies these values.
 *
 * @param currency ISO-4217 code the two providers' list prices are quoted in
 */
public record PriceEntry(String currency, BigDecimal input, BigDecimal output,
                         BigDecimal cacheWrite, BigDecimal cacheRead) {
}
