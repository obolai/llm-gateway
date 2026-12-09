package llm.gateway.enforce;

/**
 * Budget arithmetic in micro-USD: the single currency every counter holds.
 * Caps arrive from the contract as USD cents; usage arrives as tokens
 * priced in USD per million. A price of $X per million tokens is exactly
 * X micro-dollars per token, so tokens times price is already micro-USD —
 * no unit conversion ever runs, and no rounding happens outside
 * {@link #costMicros}.
 */
public final class Money {

    private Money() {
    }

    /** 100 cents to the dollar, 1,000,000 micros to the dollar: cents × 10,000. */
    public static long centsToMicros(long cents) {
        return cents * 10_000L;
    }

    /**
     * Tokens × price-per-million, rounded to the nearest micro (half up).
     * One million tokens at $1.40 per million is 1,400,000 micros.
     */
    public static long costMicros(long tokens, double pricePerMillion) {
        return Math.round(tokens * pricePerMillion);
    }
}
