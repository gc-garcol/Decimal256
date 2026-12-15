package gc.garcol.math;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** BigInteger is the oracle. Sizes reach past 80 ints so that Burnikel-Ziegler division and Karatsuba square root run. */
class MutableBigIntegerTest
{
    private static final int ROUNDS = 20_000;

    private final Random random = new Random(20121996);

    @Test
    void convertsToAndFromBigInteger()
    {
        for (int i = 0; i < ROUNDS; i++)
        {
            BigInteger x = randomMagnitude();

            assertEquals(x, new MutableBigInteger(x).toBigInteger());
            assertEquals(x.negate(), new MutableBigInteger(x).toBigInteger(-1));
            assertEquals(x.toString(), new MutableBigInteger(x).toString());
        }
    }

    @Test
    void takesTheMagnitudeOfANegativeBigInteger()
    {
        assertEquals(BigInteger.valueOf(42), new MutableBigInteger(BigInteger.valueOf(-42)).toBigInteger());
    }

    @Test
    void treatsIntAndLongConstructorArgumentsAsUnsigned()
    {
        assertEquals(new BigInteger("4294967295"), new MutableBigInteger(-1).toBigInteger());
        assertEquals(new BigInteger("18446744073709551615"), new MutableBigInteger(-1L).toBigInteger());
        assertEquals(BigInteger.ZERO, new MutableBigInteger(0L).toBigInteger());
        assertEquals(BigInteger.ZERO, new MutableBigInteger().toBigInteger());
    }

    @Test
    void convertsToBigDecimalAndCompactValue()
    {
        for (int i = 0; i < ROUNDS; i++)
        {
            BigInteger x = randomMagnitude();
            int sign = random.nextBoolean() ? 1 : -1;
            int scale = random.nextInt(40);
            BigInteger signed = sign < 0 ? x.negate() : x;

            assertEquals(new BigDecimal(signed, scale), new MutableBigInteger(x).toBigDecimal(sign, scale));
            long expected = signed.bitLength() < 64 ? signed.longValue() : Long.MIN_VALUE;
            assertEquals(expected, new MutableBigInteger(x).toCompactValue(sign));
        }
    }

    @Test
    void copiesWithoutSharingState()
    {
        MutableBigInteger original = new MutableBigInteger(BigInteger.valueOf(7));
        MutableBigInteger copy = new MutableBigInteger(original);
        MutableBigInteger target = new MutableBigInteger();
        target.copyValue(original);

        original.add(new MutableBigInteger(1));

        assertEquals(BigInteger.valueOf(7), copy.toBigInteger());
        assertEquals(BigInteger.valueOf(7), target.toBigInteger());
    }

    @Test
    void addsLikeBigInteger()
    {
        for (int i = 0; i < ROUNDS; i++)
        {
            BigInteger x = randomMagnitude();
            BigInteger y = randomMagnitude();
            MutableBigInteger a = new MutableBigInteger(x);

            a.add(new MutableBigInteger(y));

            assertEquals(x.add(y), a.toBigInteger());
        }
    }

    /** The documentation promises this; a product of mul() often starts at offset 1, the risky layout for aliasing. */
    @Test
    void addsAValueToItself()
    {
        MutableBigInteger product = new MutableBigInteger();
        for (int i = 0; i < ROUNDS; i++)
        {
            BigInteger x = randomMagnitude();
            new MutableBigInteger(x).mul(3, product);

            product.add(product);

            assertEquals(x.multiply(BigInteger.valueOf(6)), product.toBigInteger());
        }
    }

    @Test
    void subtractsTheSmallerFromTheLargerAndReturnsTheSign()
    {
        for (int i = 0; i < ROUNDS; i++)
        {
            BigInteger x = randomMagnitude();
            BigInteger y = random.nextInt(10) == 0 ? x : randomMagnitude();
            MutableBigInteger a = new MutableBigInteger(x);

            int sign = a.subtract(new MutableBigInteger(y));

            assertEquals(x.compareTo(y), sign);
            assertEquals(x.subtract(y).abs(), a.toBigInteger());
        }
    }

    @Test
    void comparesMagnitudes()
    {
        for (int i = 0; i < ROUNDS; i++)
        {
            BigInteger x = randomMagnitude();
            BigInteger y = random.nextInt(10) == 0 ? x : randomMagnitude();

            assertEquals(x.compareTo(y), new MutableBigInteger(x).compare(new MutableBigInteger(y)));
        }
    }

    @Test
    void multipliesLikeBigInteger()
    {
        MutableBigInteger product = new MutableBigInteger();
        for (int i = 0; i < ROUNDS; i++)
        {
            BigInteger x = randomMagnitude();
            BigInteger y = randomMagnitude();

            new MutableBigInteger(x).multiply(new MutableBigInteger(y), product);

            assertEquals(x.multiply(y), product.toBigInteger());
        }
    }

    @Test
    void multipliesByAnUnsignedWord()
    {
        MutableBigInteger product = new MutableBigInteger();
        for (int i = 0; i < ROUNDS; i++)
        {
            BigInteger x = randomMagnitude();
            int word = random.nextInt(4) == 0 ? random.nextInt(3) : random.nextInt();

            new MutableBigInteger(x).mul(word, product);

            assertEquals(x.multiply(BigInteger.valueOf(Integer.toUnsignedLong(word))), product.toBigInteger());
        }
    }

    @Test
    void rejectsAProductTargetThatIsAlsoAnOperand()
    {
        MutableBigInteger a = new MutableBigInteger(BigInteger.valueOf(6));
        MutableBigInteger b = new MutableBigInteger(BigInteger.valueOf(7));

        assertThrows(IllegalArgumentException.class, () -> a.multiply(b, a));
        assertThrows(IllegalArgumentException.class, () -> a.multiply(b, b));
        assertThrows(IllegalArgumentException.class, () -> a.mul(3, a));
    }

    @Test
    void dividesLikeBigInteger()
    {
        MutableBigInteger quotient = new MutableBigInteger();
        for (int i = 0; i < ROUNDS; i++)
        {
            BigInteger x = randomMagnitude();
            BigInteger y = randomMagnitude().add(BigInteger.ONE);
            MutableBigInteger b = new MutableBigInteger(y);

            MutableBigInteger remainder = new MutableBigInteger(x).divide(b, quotient);

            BigInteger[] expected = x.divideAndRemainder(y);
            assertEquals(expected[0], quotient.toBigInteger(), () -> x + " / " + y);
            assertEquals(expected[1], remainder.toBigInteger(), () -> x + " % " + y);
            assertEquals(y, b.toBigInteger(), "divisor unchanged");
        }
    }

    @Test
    void dividesLargeNumbersWithBurnikelZiegler()
    {
        MutableBigInteger quotient = new MutableBigInteger();
        for (int i = 0; i < 500; i++)
        {
            BigInteger y = new BigInteger(32 * (80 + random.nextInt(60)), random).setBit(32 * 80);
            BigInteger x = new BigInteger(y.bitLength() + 32 * (40 + random.nextInt(100)), random);

            MutableBigInteger remainder = new MutableBigInteger(x).divide(new MutableBigInteger(y), quotient);

            BigInteger[] expected = x.divideAndRemainder(y);
            assertEquals(expected[0], quotient.toBigInteger());
            assertEquals(expected[1], remainder.toBigInteger());
        }
    }

    @Test
    void dividesByALong()
    {
        MutableBigInteger quotient = new MutableBigInteger();
        for (int i = 0; i < ROUNDS; i++)
        {
            BigInteger x = randomMagnitude();
            long v = random.nextBoolean() ? random.nextInt(Integer.MAX_VALUE) + 1L : random.nextLong() & Long.MAX_VALUE | 1;

            long remainder = new MutableBigInteger(x).divide(v, quotient);

            BigInteger[] expected = x.divideAndRemainder(BigInteger.valueOf(v));
            assertEquals(expected[0], quotient.toBigInteger());
            assertEquals(expected[1].longValueExact(), remainder);
        }
    }

    @Test
    void rejectsDivisionByZeroAndAliasedQuotients()
    {
        MutableBigInteger a = new MutableBigInteger(BigInteger.TEN);
        MutableBigInteger b = new MutableBigInteger(BigInteger.TWO);

        assertThrows(ArithmeticException.class, () -> a.divide(new MutableBigInteger(), new MutableBigInteger()));
        assertThrows(ArithmeticException.class, () -> a.divide(0L, new MutableBigInteger()));
        assertThrows(IllegalArgumentException.class, () -> a.divide(b, a));
        assertThrows(IllegalArgumentException.class, () -> a.divide(b, b));
        assertThrows(IllegalArgumentException.class, () -> a.divide(3L, a));
    }

    @Test
    void shiftsLikeBigInteger()
    {
        for (int i = 0; i < ROUNDS; i++)
        {
            BigInteger x = randomMagnitude();
            int n = random.nextInt(600);

            MutableBigInteger left = new MutableBigInteger(x);
            left.safeLeftShift(n);
            MutableBigInteger right = new MutableBigInteger(x);
            right.safeRightShift(n);

            assertEquals(x.shiftLeft(n), left.toBigInteger());
            assertEquals(x.shiftRight(n), right.toBigInteger());
        }
    }

    @Test
    void rejectsNegativeShifts()
    {
        MutableBigInteger a = new MutableBigInteger(BigInteger.TEN);

        assertThrows(IllegalArgumentException.class, () -> a.safeLeftShift(-1));
        assertThrows(IllegalArgumentException.class, () -> a.safeRightShift(-1));
    }

    @Test
    void reportsBitLengthAndParity()
    {
        for (int i = 0; i < ROUNDS; i++)
        {
            BigInteger x = randomMagnitude();
            MutableBigInteger a = new MutableBigInteger(x);

            assertEquals(x.bitLength(), a.bitLength());
            assertEquals(!x.testBit(0), a.isEven());
            assertEquals(x.testBit(0), a.isOdd());
            assertEquals(x.signum() == 0, a.isZero());
            assertEquals(x.equals(BigInteger.ONE), a.isOne());
        }
    }

    @Test
    void resetsAndClearsToZero()
    {
        MutableBigInteger a = new MutableBigInteger(BigInteger.TEN.pow(50));
        MutableBigInteger b = new MutableBigInteger(BigInteger.TEN.pow(50));

        a.reset();
        b.clear();

        assertTrue(a.isZero());
        assertTrue(b.isZero());
        assertFalse(b.isOdd());
    }

    @Test
    void takesSquareRootsLikeBigInteger()
    {
        for (int i = 0; i < ROUNDS; i++)
        {
            BigInteger x = random.nextInt(10) == 0 ? new BigInteger(32 * (100 + random.nextInt(100)), random) : randomMagnitude();

            MutableBigInteger[] rootAndRemainder = new MutableBigInteger(x).sqrtRem(true);

            BigInteger[] expected = x.sqrtAndRemainder();
            assertEquals(expected[0], rootAndRemainder[0].toBigInteger());
            assertEquals(expected[1], rootAndRemainder[1].toBigInteger());
        }
    }

    @Test
    void findsTheGreatestCommonDivisor()
    {
        for (int i = 0; i < ROUNDS; i++)
        {
            BigInteger common = randomMagnitude().add(BigInteger.ONE);
            BigInteger x = random.nextInt(20) == 0 ? BigInteger.ZERO : randomMagnitude().multiply(common);
            BigInteger y = random.nextInt(20) == 0 ? BigInteger.ZERO : randomMagnitude().multiply(common);

            MutableBigInteger gcd = new MutableBigInteger(x).hybridGCD(new MutableBigInteger(y));

            assertEquals(x.gcd(y), gcd.toBigInteger(), () -> "gcd(" + x + ", " + y + ")");
        }
    }

    @Test
    void findsModularInverses()
    {
        int found = 0;
        for (int i = 0; i < ROUNDS; i++)
        {
            BigInteger m = randomMagnitude().add(BigInteger.TWO);
            BigInteger x = randomMagnitude().mod(m);
            if (!x.gcd(m).equals(BigInteger.ONE))
            {
                MutableBigInteger notInvertible = new MutableBigInteger(x);
                assertThrows(ArithmeticException.class, () -> notInvertible.mutableModInverse(new MutableBigInteger(m)));
                continue;
            }

            MutableBigInteger inverse = new MutableBigInteger(x).mutableModInverse(new MutableBigInteger(m));

            assertEquals(x.modInverse(m), inverse.toBigInteger(), () -> x + "^-1 mod " + m);
            found++;
        }
        assertTrue(found > ROUNDS / 4, "too few invertible cases: " + found);
    }

    @Test
    void invertsAValueLargerThanTheModulus()
    {
        BigInteger m = BigInteger.valueOf(1_000_003);
        BigInteger x = new BigInteger("123456789012345678901234567890");

        MutableBigInteger inverse = new MutableBigInteger(x).mutableModInverse(new MutableBigInteger(m));

        assertEquals(x.modInverse(m), inverse.toBigInteger());
    }

    @Test
    void rejectsAZeroModulus()
    {
        MutableBigInteger three = new MutableBigInteger(3);

        assertThrows(ArithmeticException.class, () -> three.mutableModInverse(new MutableBigInteger()));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 7})
    void returnsZeroModuloOneLikeBigInteger(int value)
    {
        MutableBigInteger inverse = new MutableBigInteger(value).mutableModInverse(new MutableBigInteger(1));

        assertEquals(BigInteger.valueOf(value).modInverse(BigInteger.ONE), inverse.toBigInteger());
    }

    /** Sizes from 0 to about 4000 bits, biased small, with runs of all-zero and all-one words. */
    private BigInteger randomMagnitude()
    {
        int words = switch (random.nextInt(4))
        {
            case 0 -> random.nextInt(3);
            case 1 -> random.nextInt(8);
            case 2 -> random.nextInt(40);
            default -> random.nextInt(130);
        };
        BigInteger value = BigInteger.ZERO;
        for (int i = 0; i < words; i++)
        {
            long word = switch (random.nextInt(5))
            {
                case 0 -> 0L;
                case 1 -> 0xFFFFFFFFL;
                case 2 -> 0x80000000L;
                default -> random.nextInt() & 0xFFFFFFFFL;
            };
            value = value.shiftLeft(32).or(BigInteger.valueOf(word));
        }
        return value;
    }
}
