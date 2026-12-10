package llm.gateway.enforce;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins for the micro-USD arithmetic every counter depends on: cents
 * convert by a fixed 10,000, token cost is tokens times the per-million
 * price rounded to the nearest micro, and neither a negative token count
 * nor an absurd cap can turn a charge into a credit or a cap into no cap.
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

    @Test
    void negativeTokenCountsCannotBecomeACredit() {
        // A provider that reports a negative count must not hand budget back:
        // the correction subtracts what the response cost, so a negative
        // count would credit spend nobody made.
        assertEquals(0, Money.costMicros(-1_000_000, 2.0));
        assertEquals(0, Money.costMicros(-1, 1.40));
    }

    @Test
    void aHugeCapStillConvertsExactly() {
        // A million dollars a day is far from absurd and must come out exact.
        assertEquals(1_000_000_000_000L, Money.centsToMicros(100_000_000));
    }

    @Test
    void absurdCentsClampToTheLargestExpressibleCap() {
        // Past the largest cap the counters can hold the multiplication
        // overflows to a negative, and a negative limit reads as unlimited —
        // the opposite of what was asked for.
        long micros = Money.centsToMicros(Long.MAX_VALUE);

        assertEquals(9_007_199_254_740_000L, micros);
        assertTrue(micros > 0, () -> "an absurd cap must stay a cap, was " + micros);
    }

    @Test
    void theExactFormPricesWhatTheRoundedFormPrices() {
        // The guard must not change what a billable term costs: it refuses
        // only the terms that cannot be held.
        assertEquals(1_400_000, Money.costMicrosExact(1_000_000, 1.40));
        assertEquals(0, Money.costMicrosExact(-1_000_000, 2.0));
    }

    @Test
    void aCostThatDoesNotFitALongIsRefusedRatherThanSaturated() {
        // A finite rate can still price a term past what a long holds: the
        // rounded product saturates there, and a correction summing four of
        // them wraps into a credit. The exact form refuses instead.
        assertThrows(ArithmeticException.class, () -> Money.costMicrosExact(1_000_000, 1e19));
        assertThrows(ArithmeticException.class, () -> Money.costMicrosExact(Long.MAX_VALUE, 2.0));
    }
}
