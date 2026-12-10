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

    /**
     * The largest cap a counter can express: 2^53 micros, the last integer a
     * double holds exactly, which is what the scripts add and compare in. It
     * also keeps every product the alert arithmetic takes inside a long.
     */
    private static final long MAX_CENTS = 900_719_925_474L;

    private Money() {
    }

    /**
     * 100 cents to the dollar, 1,000,000 micros to the dollar: cents × 10,000.
     * A cap beyond what the counters hold clamps to the largest one instead
     * of overflowing into a negative, which every caller reads as unlimited.
     */
    public static long centsToMicros(long cents) {
        return Math.min(cents, MAX_CENTS) * 10_000L;
    }

    /**
     * Tokens × price-per-million, rounded to the nearest micro (half up).
     * One million tokens at $1.40 per million is 1,400,000 micros. A count is
     * never negative — a provider that reports one must not turn a charge
     * into a credit — so it is read as zero.
     */
    public static long costMicros(long tokens, double pricePerMillion) {
        return Math.round(Math.max(tokens, 0) * pricePerMillion);
    }

    /**
     * As {@link #costMicros}, for a charge that must not be guessed: throws
     * when tokens × price does not fit a long, where the rounded product
     * saturates and a sum of such terms would wrap into a credit.
     */
    public static long costMicrosExact(long tokens, double pricePerMillion) {
        long micros = costMicros(tokens, pricePerMillion);
        if (micros == Long.MAX_VALUE) {
            throw new ArithmeticException("token cost does not fit a long");
        }
        return micros;
    }
}
