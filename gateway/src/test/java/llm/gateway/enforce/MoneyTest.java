package llm.gateway.enforce;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Pins for the micro-USD arithmetic every counter depends on: cents
 * convert by a fixed 10,000, and token cost is tokens times the
 * per-million price, rounded to the nearest micro.
 */
class MoneyTest {

    @Test
    void centsConvertAtTenThousandMicrosPerCent() {
        // 100 cents to the dollar, 1,000,000 micros to it: the factor is
        // exact, and 0 stays 0 (an unlimited cap).
        assertEquals(0, Money.centsToMicros(0));
        assertEquals(10_000, Money.centsToMicros(1));
    }

    @Test
    void negativeCentsStayNegativeMicros() {
        // Real caps are never negative, but the arithmetic is a plain
        // multiplication with no clamping — corrections own the sign.
        assertEquals(-30_000, Money.centsToMicros(-3));
    }

    @Test
    void millionTokensAtListPriceIsTheExactMicros() {
        // The registry's worked example: $1.40 per million over a million
        // tokens is exactly 1,400,000 micros, and the double wobble of 1.40
        // must still round onto that exact value.
        assertEquals(1_400_000, Money.costMicros(1_000_000, 1.40));
    }

    @Test
    void fractionalCostsRoundToNearestHalfUp() {
        // A price of $X per million is X micros per token, so small token
        // counts land on fractions of a micro: half rounds up (0.5 → 1),
        // below half rounds down (0.3 → 0).
        assertEquals(1, Money.costMicros(1, 0.50));
        assertEquals(0, Money.costMicros(3, 0.10));
    }
}
