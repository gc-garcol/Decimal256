package gc.garcol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.SplittableRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/** BigDecimal is the oracle: every operation must agree with it digit for digit, or overflow. */
class Decimal256Test
{
    private static final int ROUNDS = 200_000;
    private static final BigInteger MAX = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.ONE);
    private static final String MAX_TEXT = MAX.toString();

    private final SplittableRandom random = new SplittableRandom(20121996);

    @ParameterizedTest
    @ValueSource(strings = {"0", "0.00", "1", "-1", "0.1", "-0.001", "123.456", "1000000000000000000",
        "999999999999999999", "-1000000000000000000.000000000000000000", "18446744073709551616"})
    void parsesAndPrintsPlainText(String text)
    {
        assertEquals(text, Decimal256.of(text).toString());
    }

    @Test
    void acceptsPlusSignAndMissingIntegerOrFractionDigits()
    {
        assertEquals("5.25", Decimal256.of("+5.25").toString());
        assertEquals("0.5", Decimal256.of(".5").toString());
        assertEquals("5", Decimal256.of("5.").toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "-", "+", ".", "-.", "1.2.3", "1e5", "--1", " 1", "1 ", "abc", "1٣"})
    void rejectsMalformedText(String text)
    {
        assertThrows(NumberFormatException.class, () -> Decimal256.of(text));
    }

    @Test
    void parsesUpToTheMaximumMagnitudeAndRejectsBeyond()
    {
        String tooBig = MAX.add(BigInteger.ONE).toString();

        assertEquals(MAX_TEXT, Decimal256.of(MAX_TEXT).toString());
        assertEquals("-" + MAX_TEXT, Decimal256.of("-" + MAX_TEXT).toString());
        assertThrows(NumberFormatException.class, () -> Decimal256.of(tooBig));
        assertThrows(NumberFormatException.class, () -> Decimal256.of("-" + tooBig));
        assertThrows(NumberFormatException.class, () -> Decimal256.of("9".repeat(200)));
    }

    @Test
    void parsesPastLeadingZerosAndRejectsTooManyFractionDigits()
    {
        assertEquals("7", Decimal256.of("0".repeat(200) + "7").toString());
        assertEquals("0." + "0".repeat(75) + "1", Decimal256.of("0." + "0".repeat(75) + "1").toString());
        assertThrows(NumberFormatException.class, () -> Decimal256.of("0." + "0".repeat(77)));
    }

    @Test
    void appendsAfterExistingBuilderContent()
    {
        StringBuilder out = new StringBuilder("px=");

        Decimal256.of("-12.50").appendTo(out).append(';');

        assertEquals("px=-12.50;", out.toString());
    }

    @Test
    void printsEveryPowerOfTwoAndTen()
    {
        for (int i = 0; i < 255; i++)
        {
            assertRoundTrip(BigInteger.ONE.shiftLeft(i));
            assertRoundTrip(BigInteger.ONE.shiftLeft(i).subtract(BigInteger.ONE));
        }
        for (int i = 0; i <= 76; i++)
        {
            assertRoundTrip(BigInteger.TEN.pow(i));
            assertRoundTrip(BigInteger.TEN.pow(i).subtract(BigInteger.ONE));
        }
    }

    private static void assertRoundTrip(BigInteger value)
    {
        assertEquals(value.toString(), Decimal256.of(new BigDecimal(value)).toString());
        assertEquals(value.toString(), Decimal256.of(value.toString()).toString());
    }

    @Test
    void roundTripsRandomValuesThroughBigDecimalAndText()
    {
        for (int i = 0; i < ROUNDS; i++)
        {
            BigDecimal value = randomDecimal();

            assertEquals(value, Decimal256.of(value).toBigDecimal());
            assertEquals(value.toPlainString(), Decimal256.of(value).toString());
            assertEquals(Decimal256.of(value), Decimal256.of(value.toPlainString()));
        }
    }

    @Test
    void setsFromUnscaledLong()
    {
        assertEquals("-92233720368547758.08", new Decimal256().set(Long.MIN_VALUE, 2).toString());
        assertEquals("0.00123", new Decimal256().set(123, 5).toString());
    }

    @Test
    void convertsBigDecimalWithNegativeScale()
    {
        assertEquals("12000", Decimal256.of(new BigDecimal("1.2E+4")).toString());
    }

    @Test
    void rejectsBigDecimalOutOfRange()
    {
        assertThrows(ArithmeticException.class, () -> Decimal256.of(new BigDecimal(MAX.add(BigInteger.ONE))));
        assertThrows(ArithmeticException.class, () -> Decimal256.of(new BigDecimal(MAX.negate().subtract(BigInteger.ONE))));
        assertThrows(ArithmeticException.class, () -> Decimal256.of(new BigDecimal("1E+1000000000")));
        assertThrows(IllegalArgumentException.class, () -> Decimal256.of(new BigDecimal("1E-77")));
    }

    @Test
    void addsAndSubtractsLikeBigDecimal()
    {
        for (int i = 0; i < ROUNDS; i++)
        {
            BigDecimal x = randomDecimal();
            BigDecimal y = randomDecimal();
            Decimal256 a = Decimal256.of(x);
            Decimal256 b = Decimal256.of(y);
            int scale = Math.max(x.scale(), y.scale());
            // Documented contract: both operands must be representable at the larger scale.
            boolean alignable = fits(x.setScale(scale)) && fits(y.setScale(scale));

            check(alignable ? x.add(y) : null, r -> r.add(a, b));
            check(alignable ? x.subtract(y) : null, r -> r.subtract(a, b));
        }
    }

    @Test
    void multipliesExactlyLikeBigDecimal()
    {
        for (int i = 0; i < ROUNDS; i++)
        {
            BigDecimal x = randomDecimal();
            BigDecimal y = randomDecimal();
            Decimal256 a = Decimal256.of(x);
            Decimal256 b = Decimal256.of(y);
            BigDecimal product = x.multiply(y);

            check(product.scale() <= 76 ? product : null, r -> r.multiply(a, b));
        }
    }

    @ParameterizedTest
    @EnumSource(RoundingMode.class)
    void multipliesWithRoundingLikeBigDecimal(RoundingMode mode)
    {
        for (int i = 0; i < ROUNDS; i++)
        {
            BigDecimal x = randomDecimal();
            BigDecimal y = randomDecimal();
            Decimal256 a = Decimal256.of(x);
            Decimal256 b = Decimal256.of(y);
            int scale = random.nextInt(77);

            check(orNull(() -> x.multiply(y).setScale(scale, mode)), r -> r.multiply(a, b, scale, mode));
        }
    }

    @ParameterizedTest
    @EnumSource(RoundingMode.class)
    void dividesLikeBigDecimal(RoundingMode mode)
    {
        for (int i = 0; i < ROUNDS; i++)
        {
            BigDecimal x = randomDecimal();
            BigDecimal y = randomDecimal();
            if (y.signum() == 0)
            {
                continue;
            }
            Decimal256 a = Decimal256.of(x);
            Decimal256 b = Decimal256.of(y);
            int scale = random.nextInt(77);

            check(orNull(() -> x.divide(y, scale, mode)), r -> r.divide(a, b, scale, mode));
        }
    }

    /** Limbs of all zeros / all ones steer the long division into its rare correction branches. */
    @Test
    void dividesValuesWithExtremeLimbsLikeBigDecimal()
    {
        for (int i = 0; i < 5 * ROUNDS; i++)
        {
            BigDecimal x = new BigDecimal(extremeUnscaled(), random.nextInt(77));
            BigDecimal y = new BigDecimal(extremeUnscaled(), random.nextInt(77));
            if (y.signum() == 0)
            {
                continue;
            }
            Decimal256 a = Decimal256.of(x);
            Decimal256 b = Decimal256.of(y);
            int scale = random.nextInt(77);

            check(orNull(() -> x.divide(y, scale, RoundingMode.HALF_EVEN)),
                r -> r.divide(a, b, scale, RoundingMode.HALF_EVEN));
            check(orNull(() -> x.multiply(y).setScale(scale, RoundingMode.HALF_EVEN)),
                r -> r.multiply(a, b, scale, RoundingMode.HALF_EVEN));
        }
    }

    @ParameterizedTest
    @EnumSource(RoundingMode.class)
    void rescalesLikeBigDecimal(RoundingMode mode)
    {
        for (int i = 0; i < ROUNDS; i++)
        {
            BigDecimal x = randomDecimal();
            Decimal256 a = Decimal256.of(x);
            int scale = random.nextInt(77);

            check(orNull(() -> x.setScale(scale, mode)), r -> r.rescale(a, scale, mode));
        }
    }

    @ParameterizedTest
    @EnumSource(value = RoundingMode.class, names = "UNNECESSARY", mode = EnumSource.Mode.EXCLUDE)
    void roundsExactTiesLikeBigDecimal(RoundingMode mode)
    {
        for (String text : new String[] {"0.5", "1.5", "2.5", "-0.5", "-1.5", "-2.5", "2.4", "2.6", "-2.4", "-2.6"})
        {
            BigDecimal x = new BigDecimal(text);
            BigDecimal tiny = new BigDecimal(text + "0".repeat(60) + "1");

            assertEquals(x.setScale(0, mode), new Decimal256().rescale(Decimal256.of(x), 0, mode).toBigDecimal());
            assertEquals(tiny.setScale(0, mode), new Decimal256().rescale(Decimal256.of(tiny), 0, mode).toBigDecimal());
            assertEquals(x.divide(BigDecimal.ONE, 0, mode),
                new Decimal256().divide(Decimal256.of(x), Decimal256.of("1"), 0, mode).toBigDecimal());
        }
    }

    /** Dropping 78 digits takes two divisions; the first one's remainder must still break the tie. */
    @Test
    void roundsUpWhenOnlyTheLastDroppedDigitExceedsATie()
    {
        BigInteger justOverHalf = BigInteger.TEN.pow(77).multiply(BigInteger.valueOf(5)).add(BigInteger.valueOf(4));
        BigDecimal x = new BigDecimal(BigInteger.valueOf(36), 76);
        BigDecimal y = new BigDecimal(justOverHalf.divide(BigInteger.valueOf(36)), 76);
        assertEquals(justOverHalf, x.unscaledValue().multiply(y.unscaledValue()));

        assertEquals(x.multiply(y).setScale(74, RoundingMode.HALF_EVEN),
            new Decimal256().multiply(Decimal256.of(x), Decimal256.of(y), 74, RoundingMode.HALF_EVEN).toBigDecimal());
    }

    @Test
    void rejectsSumsJustBeyondTheMaximumMagnitude()
    {
        Decimal256 max = Decimal256.of(MAX_TEXT);
        Decimal256 min = Decimal256.of("-" + MAX_TEXT);
        Decimal256 one = Decimal256.of("1");

        check(null, r -> r.add(max, one));
        check(null, r -> r.subtract(min, one));
        check(BigDecimal.ZERO, r -> r.add(max, min));
    }

    @Test
    void rejectsDivisionByZero()
    {
        assertThrows(ArithmeticException.class,
            () -> new Decimal256().divide(Decimal256.of("1"), Decimal256.of("0.00"), 2, RoundingMode.DOWN));
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 77})
    void rejectsScaleOutOfRange(int scale)
    {
        Decimal256 one = Decimal256.of("1");

        assertThrows(IllegalArgumentException.class, () -> new Decimal256().set(1, scale));
        assertThrows(IllegalArgumentException.class, () -> new Decimal256().rescale(one, scale, RoundingMode.DOWN));
        assertThrows(IllegalArgumentException.class, () -> new Decimal256().multiply(one, one, scale, RoundingMode.DOWN));
        assertThrows(IllegalArgumentException.class, () -> new Decimal256().divide(one, one, scale, RoundingMode.DOWN));
    }

    @Test
    void allowsResultToAliasOperands()
    {
        for (int i = 0; i < 10_000; i++)
        {
            BigDecimal x = new BigDecimal(new BigInteger(100, new java.util.Random(i)), 10);
            BigDecimal y = new BigDecimal(new BigInteger(100, new java.util.Random(-i - 1)).add(BigInteger.ONE), 18);
            Decimal256 a = Decimal256.of(x);
            Decimal256 b = Decimal256.of(y);

            assertEquals(x.add(y), inPlace(x, r -> r.add(r, b)));
            assertEquals(x.add(y), inPlace(y, r -> r.add(a, r)));
            assertEquals(x.add(x), inPlace(x, r -> r.add(r, r)));
            assertEquals(x.subtract(y), inPlace(y, r -> r.subtract(a, r)));
            assertEquals(x.multiply(y), inPlace(y, r -> r.multiply(a, r)));
            assertEquals(x.divide(y, 20, RoundingMode.HALF_UP),
                inPlace(y, r -> r.divide(a, r, 20, RoundingMode.HALF_UP)));
        }
    }

    @Test
    void comparesLikeBigDecimal()
    {
        for (int i = 0; i < ROUNDS; i++)
        {
            BigDecimal x = randomDecimal();
            BigDecimal y = randomDecimal();

            assertEquals(x.compareTo(y), Decimal256.of(x).compareTo(Decimal256.of(y)), () -> x + " vs " + y);
            assertEquals(x.signum(), Decimal256.of(x).signum());
        }
    }

    @Test
    void comparesNumericallyEqualValuesOfDifferentScaleAsEqual()
    {
        assertEquals(0, Decimal256.of("-1.5").compareTo(Decimal256.of("-1.500000000000000000000000000000")));
        assertEquals(0, Decimal256.of("0").compareTo(Decimal256.of("0.000")));
    }

    @Test
    void equalityIncludesScaleLikeBigDecimal()
    {
        assertEquals(Decimal256.of("1.50"), Decimal256.of("1.50"));
        assertEquals(Decimal256.of("1.50").hashCode(), Decimal256.of("1.50").hashCode());
        assertNotEquals(Decimal256.of("1.5"), Decimal256.of("1.50"));
    }

    @Test
    void negatesAndTakesAbsoluteValue()
    {
        for (int i = 0; i < 10_000; i++)
        {
            BigDecimal x = randomDecimal();

            assertEquals(x.negate(), new Decimal256().negate(Decimal256.of(x)).toBigDecimal());
            assertEquals(x.abs(), new Decimal256().abs(Decimal256.of(x)).toBigDecimal());
        }
    }

    // ---------------------------------------------------------------------------------------------

    interface Operation
    {
        Decimal256 apply(Decimal256 target);
    }

    interface Oracle
    {
        BigDecimal get();
    }

    /** Null means the operation must fail, and must then leave its target untouched. */
    private static void check(BigDecimal expected, Operation operation)
    {
        Decimal256 target = Decimal256.of("42.42");
        if (expected != null && fits(expected))
        {
            assertSame(target, operation.apply(target));
            assertEquals(expected, target.toBigDecimal());
        }
        else
        {
            assertThrows(ArithmeticException.class, () -> operation.apply(target));
            assertEquals("42.42", target.toString());
        }
    }

    private static BigDecimal inPlace(BigDecimal initial, Operation operation)
    {
        return operation.apply(Decimal256.of(initial)).toBigDecimal();
    }

    private static BigDecimal orNull(Oracle oracle)
    {
        try
        {
            return oracle.get();
        }
        catch (ArithmeticException e)
        {
            return null;
        }
    }

    private static boolean fits(BigDecimal value)
    {
        return value.unscaledValue().abs().compareTo(MAX) <= 0;
    }

    private BigDecimal randomDecimal()
    {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        BigInteger magnitude = new BigInteger(1, bytes).shiftRight(1 + random.nextInt(256));
        return new BigDecimal(random.nextBoolean() ? magnitude.negate() : magnitude, random.nextInt(77));
    }

    private BigInteger extremeUnscaled()
    {
        BigInteger value = BigInteger.ZERO;
        int limbs = 1 + random.nextInt(4);
        for (int i = 0; i < limbs; i++)
        {
            long limb = switch (random.nextInt(6))
            {
                case 0 -> 0L;
                case 1 -> -1L;
                case 2 -> Long.MIN_VALUE;
                case 3 -> 1L;
                case 4 -> Long.MAX_VALUE;
                default -> random.nextLong();
            };
            value = value.shiftLeft(64).or(new BigInteger(Long.toUnsignedString(limb)));
        }
        value = value.and(MAX);
        return random.nextBoolean() ? value.negate() : value;
    }
}
