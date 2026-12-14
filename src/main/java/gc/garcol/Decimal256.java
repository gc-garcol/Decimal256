package gc.garcol;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;

/**
 * A mutable 256-bit fixed-precision decimal whose arithmetic never allocates.
 *
 * <p>The value is {@code unscaled * 10^-scale}, with {@code |unscaled| <= 2^255 - 1} (76 full decimal
 * digits) and {@code 0 <= scale <= 76}. Results agree with {@link BigDecimal} digit for digit; a result
 * that does not fit throws {@link ArithmeticException} and is never truncated silently.
 *
 * <p>Every operation stores its result in the object it is called on and returns that object:
 *
 * <pre>{@code
 * notional.multiply(price, quantity, 18, RoundingMode.HALF_EVEN); // notional = price * quantity
 * total.add(total, notional);                                     // total += notional
 * }</pre>
 *
 * <p>The target may also be an operand. When an operation throws, its target keeps its previous value.
 * Allocate the instances once and reuse them. Only {@link #of}, {@link #toString}, the
 * {@link BigDecimal} conversions and thrown exceptions allocate.
 *
 * <p>Not thread-safe. Being mutable, an instance must not change while it is a key in a collection.
 */
public final class Decimal256 implements Comparable<Decimal256>
{
    public static final int MAX_SCALE = 76;

    /** 10^77 is the largest power of ten below 2^256. */
    private static final int MAX_POW10 = 77;
    /** 10^19 is the largest power of ten below 2^64. */
    private static final int MAX_POW10_LONG = 19;
    /** Little-endian limbs of 10^i, at index 4 * i. */
    private static final long[] POW10 = powersOfTen();

    /** toString() peels off this many digits at a time. */
    private static final int CHUNK_DIGITS = 18;
    private static final int CHUNK_SHIFT = Long.numberOfLeadingZeros(POW10[4 * CHUNK_DIGITS]);
    private static final long CHUNK_DIVISOR = POW10[4 * CHUNK_DIGITS] << CHUNK_SHIFT;
    private static final long CHUNK_RECIPROCAL = reciprocal(CHUNK_DIVISOR);

    /** Unscaled value in two's complement; v3 is the most significant limb. -2^255 is never stored. */
    private long v3;
    private long v2;
    private long v1;
    private long v0;
    private int scale;

    /** Creates a zero with scale 0. */
    public Decimal256()
    {
    }

    public static Decimal256 of(CharSequence text)
    {
        return new Decimal256().parse(text);
    }

    public static Decimal256 of(BigDecimal value)
    {
        return new Decimal256().set(value);
    }

    // ------------------------------------------------------------------------------------ assignment

    public Decimal256 set(Decimal256 other)
    {
        return store(other.v3, other.v2, other.v1, other.v0, other.scale);
    }

    /** Sets this to {@code unscaled * 10^-scale}. */
    public Decimal256 set(long unscaled, int scale)
    {
        checkScale(scale);
        long sign = unscaled >> 63;
        return store(sign, sign, sign, unscaled, scale);
    }

    /** Allocates; meant for the edges of the application. A negative scale becomes 0. */
    public Decimal256 set(BigDecimal value)
    {
        // Checked first: expanding something like 1E+1000000000 would exhaust memory.
        if (value.signum() != 0 && (long) value.precision() - value.scale() > MAX_POW10)
        {
            throw overflow();
        }
        BigDecimal plain = value.scale() >= 0 ? value
            : value.signum() == 0 ? BigDecimal.ZERO : value.setScale(0);
        checkScale(plain.scale());
        BigInteger unscaled = plain.unscaledValue();
        if (unscaled.abs().bitLength() > 255)
        {
            throw overflow();
        }
        return store(unscaled.shiftRight(192).longValue(), unscaled.shiftRight(128).longValue(),
            unscaled.shiftRight(64).longValue(), unscaled.longValue(), plain.scale());
    }

    /**
     * Parses {@code [+-]digits[.digits]}; the scale becomes the number of fraction digits. Exponents are
     * not supported.
     *
     * @throws NumberFormatException if the text is malformed or out of range
     */
    public Decimal256 parse(CharSequence text)
    {
        int length = text.length();
        int i = 0;
        boolean negative = false;
        if (length > 0 && (text.charAt(0) == '-' || text.charAt(0) == '+'))
        {
            negative = text.charAt(0) == '-';
            i = 1;
        }

        long m3 = 0, m2 = 0, m1 = 0, m0 = 0;
        long chunk = 0;
        int chunkDigits = 0;
        int point = -1;
        int digits = 0;
        for (; i <= length; i++)
        {
            if (i < length)
            {
                char c = text.charAt(i);
                if (c == '.' && point < 0)
                {
                    point = digits;
                    continue;
                }
                if (c < '0' || c > '9')
                {
                    throw new NumberFormatException("Not a plain decimal: " + text);
                }
                chunk = chunk * 10 + (c - '0');
                chunkDigits++;
                digits++;
            }
            if (chunkDigits == CHUNK_DIGITS || i == length)
            {
                // magnitude = magnitude * 10^chunkDigits + chunk
                long factor = POW10[4 * chunkDigits];
                long carry = chunk;
                long low = m0 * factor;
                long high = Math.unsignedMultiplyHigh(m0, factor);
                m0 = low + carry;
                carry = high + carryOf(m0, carry);
                low = m1 * factor;
                high = Math.unsignedMultiplyHigh(m1, factor);
                m1 = low + carry;
                carry = high + carryOf(m1, carry);
                low = m2 * factor;
                high = Math.unsignedMultiplyHigh(m2, factor);
                m2 = low + carry;
                carry = high + carryOf(m2, carry);
                low = m3 * factor;
                high = Math.unsignedMultiplyHigh(m3, factor);
                m3 = low + carry;
                carry = high + carryOf(m3, carry);
                if (carry != 0 || m3 < 0)
                {
                    throw new NumberFormatException("Exceeds 256 bits: " + text);
                }
                chunk = 0;
                chunkDigits = 0;
            }
        }

        int newScale = point < 0 ? 0 : digits - point;
        if (digits == 0 || newScale > MAX_SCALE)
        {
            throw new NumberFormatException(
                digits == 0 ? "No digits: " + text : "More than " + MAX_SCALE + " fraction digits: " + text);
        }
        return storeMagnitude(m3, m2, m1, m0, negative, newScale);
    }

    // ------------------------------------------------------------------------------------ arithmetic

    /**
     * this = a + b, exactly, at the larger of the two scales.
     *
     * @throws ArithmeticException if the result, or an operand brought to the larger scale, does not fit
     */
    public Decimal256 add(Decimal256 a, Decimal256 b)
    {
        return sum(a, b.v3, b.v2, b.v1, b.v0, b.scale);
    }

    /** this = a - b. See {@link #add}. */
    public Decimal256 subtract(Decimal256 a, Decimal256 b)
    {
        return sum(a,
            applySign(b.v3, b.v2 | b.v1 | b.v0, -1),
            applySign(b.v2, b.v1 | b.v0, -1),
            applySign(b.v1, b.v0, -1),
            -b.v0, b.scale);
    }

    /**
     * this = a * b, exactly, at scale {@code a.scale() + b.scale()}.
     *
     * @throws ArithmeticException if the result does not fit, or its scale exceeds {@link #MAX_SCALE}
     */
    public Decimal256 multiply(Decimal256 a, Decimal256 b)
    {
        int newScale = a.scale + b.scale;
        if (newScale > MAX_SCALE)
        {
            throw new ArithmeticException("Scale of exact product exceeds " + MAX_SCALE + ": " + newScale);
        }
        return multiply(a, b, newScale, RoundingMode.UNNECESSARY);
    }

    /** this = a * b, rounded once from the full 512-bit product. */
    public Decimal256 multiply(Decimal256 a, Decimal256 b, int scale, RoundingMode mode)
    {
        checkScale(scale);
        long sa = a.v3 >> 63;
        long sb = b.v3 >> 63;
        int drop = a.scale + b.scale - scale;
        int up = Math.max(-drop, 0);
        int divisorPow = Math.clamp(drop, 0, MAX_POW10);
        int down = Math.max(drop - MAX_POW10, 0);
        int d = 4 * divisorPow;
        return multiplyDivide(
            applySign(a.v3, a.v2 | a.v1 | a.v0, sa), applySign(a.v2, a.v1 | a.v0, sa),
            applySign(a.v1, a.v0, sa), applySign(a.v0, 0, sa),
            applySign(b.v3, b.v2 | b.v1 | b.v0, sb), applySign(b.v2, b.v1 | b.v0, sb),
            applySign(b.v1, b.v0, sb), applySign(b.v0, 0, sb),
            up, down,
            POW10[d + 3], POW10[d + 2], POW10[d + 1], POW10[d],
            sa != sb, scale, mode);
    }

    /** this = a / b, rounded once. */
    public Decimal256 divide(Decimal256 a, Decimal256 b, int scale, RoundingMode mode)
    {
        checkScale(scale);
        long sa = a.v3 >> 63;
        long sb = b.v3 >> 63;
        long d3 = applySign(b.v3, b.v2 | b.v1 | b.v0, sb);
        long d2 = applySign(b.v2, b.v1 | b.v0, sb);
        long d1 = applySign(b.v1, b.v0, sb);
        long d0 = applySign(b.v0, 0, sb);
        if ((d3 | d2 | d1 | d0) == 0)
        {
            throw new ArithmeticException("Division by zero");
        }
        if (a.signum() == 0)
        {
            return store(0, 0, 0, 0, scale);
        }

        int exponent = scale - a.scale + b.scale;
        for (int rest = -exponent; rest > 0; rest -= MAX_POW10_LONG)
        {
            // divisor *= 10^step
            long factor = POW10[4 * Math.min(rest, MAX_POW10_LONG)];
            long carry = Math.unsignedMultiplyHigh(d0, factor);
            d0 *= factor;
            long low = d1 * factor;
            long high = Math.unsignedMultiplyHigh(d1, factor);
            d1 = low + carry;
            carry = high + carryOf(d1, carry);
            low = d2 * factor;
            high = Math.unsignedMultiplyHigh(d2, factor);
            d2 = low + carry;
            carry = high + carryOf(d2, carry);
            low = d3 * factor;
            high = Math.unsignedMultiplyHigh(d3, factor);
            d3 = low + carry;
            carry = high + carryOf(d3, carry);
            if (carry != 0)
            {
                // |a| < 2^255 is less than half of a divisor >= 2^256: the quotient is a bare fraction.
                return storeRounded(0, 0, 0, 0, true, -1, sa != sb, scale, mode);
            }
        }

        int multiplierPow = Math.clamp(exponent, 0, MAX_POW10);
        int up = Math.max(exponent - MAX_POW10, 0);
        int m = 4 * multiplierPow;
        return multiplyDivide(
            applySign(a.v3, a.v2 | a.v1 | a.v0, sa), applySign(a.v2, a.v1 | a.v0, sa),
            applySign(a.v1, a.v0, sa), applySign(a.v0, 0, sa),
            POW10[m + 3], POW10[m + 2], POW10[m + 1], POW10[m],
            up, 0,
            d3, d2, d1, d0,
            sa != sb, scale, mode);
    }

    /** this = value, rounded or zero-extended to the given scale. */
    public Decimal256 rescale(Decimal256 value, int scale, RoundingMode mode)
    {
        checkScale(scale);
        if (value.scale == scale)
        {
            return set(value);
        }
        long sign = value.v3 >> 63;
        int m = 4 * Math.max(scale - value.scale, 0);
        int d = 4 * Math.max(value.scale - scale, 0);
        return multiplyDivide(
            applySign(value.v3, value.v2 | value.v1 | value.v0, sign), applySign(value.v2, value.v1 | value.v0, sign),
            applySign(value.v1, value.v0, sign), applySign(value.v0, 0, sign),
            POW10[m + 3], POW10[m + 2], POW10[m + 1], POW10[m],
            0, 0,
            POW10[d + 3], POW10[d + 2], POW10[d + 1], POW10[d],
            sign != 0, scale, mode);
    }

    /** this = -value */
    public Decimal256 negate(Decimal256 value)
    {
        return store(
            applySign(value.v3, value.v2 | value.v1 | value.v0, -1),
            applySign(value.v2, value.v1 | value.v0, -1),
            applySign(value.v1, value.v0, -1),
            -value.v0, value.scale);
    }

    /** this = |value| */
    public Decimal256 abs(Decimal256 value)
    {
        return value.v3 < 0 ? negate(value) : set(value);
    }

    // --------------------------------------------------------------------------------------- queries

    public int scale()
    {
        return scale;
    }

    public int signum()
    {
        return v3 < 0 ? -1 : (v3 | v2 | v1 | v0) == 0 ? 0 : 1;
    }

    /** Compares numerically: 1.5 and 1.50 are equal here, unlike in {@link #equals}. */
    @Override
    public int compareTo(Decimal256 other)
    {
        if (scale == other.scale)
        {
            return v3 != other.v3 ? Long.compare(v3, other.v3)
                : compareUnsigned(0, v2, v1, v0, 0, other.v2, other.v1, other.v0);
        }
        int signum = signum();
        int otherSignum = other.signum();
        if (signum != otherSignum)
        {
            return signum < otherSignum ? -1 : 1;
        }
        return scale < other.scale ? signum * compareScaledMagnitude(this, other)
            : -signum * compareScaledMagnitude(other, this);
    }

    /** Like {@link BigDecimal#equals}, includes the scale: 1.5 is not equal to 1.50. */
    @Override
    public boolean equals(Object object)
    {
        return object instanceof Decimal256 other
            && v0 == other.v0 && v1 == other.v1 && v2 == other.v2 && v3 == other.v3 && scale == other.scale;
    }

    @Override
    public int hashCode()
    {
        return Long.hashCode(((v3 * 31 + v2) * 31 + v1) * 31 + v0) * 31 + scale;
    }

    /** Allocates; meant for the edges of the application. */
    public BigDecimal toBigDecimal()
    {
        byte[] bytes = new byte[32];
        for (int i = 0; i < 8; i++)
        {
            int shift = 56 - 8 * i;
            bytes[i] = (byte) (v3 >>> shift);
            bytes[8 + i] = (byte) (v2 >>> shift);
            bytes[16 + i] = (byte) (v1 >>> shift);
            bytes[24 + i] = (byte) (v0 >>> shift);
        }
        return new BigDecimal(new BigInteger(bytes), scale);
    }

    /**
     * Appends the same text as {@link BigDecimal#toPlainString()}. Allocates nothing as long as the
     * builder has room for it: at most 79 characters.
     */
    public StringBuilder appendTo(StringBuilder out)
    {
        long sign = v3 >> 63;
        long m3 = applySign(v3, v2 | v1 | v0, sign);
        long m2 = applySign(v2, v1 | v0, sign);
        long m1 = applySign(v1, v0, sign);
        long m0 = applySign(v0, 0, sign);

        int start = out.length();
        int digits = Math.max(precision(m3, m2, m1, m0), scale + 1);
        int position = start + digits + (scale > 0 ? 1 : 0) + (sign != 0 ? 1 : 0);
        out.setLength(position);

        // Written from the last digit backwards.
        long chunk = 0;
        for (int i = 0; i < digits; i++)
        {
            if (i % CHUNK_DIGITS == 0)
            {
                if ((m3 | m2 | m1) == 0)
                {
                    long quotient = Long.divideUnsigned(m0, POW10[4 * CHUNK_DIGITS]);
                    chunk = m0 - quotient * POW10[4 * CHUNK_DIGITS];
                    m0 = quotient;
                }
                else
                {
                    long n3 = m3 << CHUNK_SHIFT | m2 >>> 64 - CHUNK_SHIFT;
                    long n2 = m2 << CHUNK_SHIFT | m1 >>> 64 - CHUNK_SHIFT;
                    long n1 = m1 << CHUNK_SHIFT | m0 >>> 64 - CHUNK_SHIFT;
                    long n0 = m0 << CHUNK_SHIFT;
                    long r = m3 >>> 64 - CHUNK_SHIFT;
                    m3 = divide128(r, n3, CHUNK_DIVISOR, CHUNK_RECIPROCAL);
                    r = n3 - m3 * CHUNK_DIVISOR;
                    m2 = divide128(r, n2, CHUNK_DIVISOR, CHUNK_RECIPROCAL);
                    r = n2 - m2 * CHUNK_DIVISOR;
                    m1 = divide128(r, n1, CHUNK_DIVISOR, CHUNK_RECIPROCAL);
                    r = n1 - m1 * CHUNK_DIVISOR;
                    m0 = divide128(r, n0, CHUNK_DIVISOR, CHUNK_RECIPROCAL);
                    chunk = n0 - m0 * CHUNK_DIVISOR >>> CHUNK_SHIFT;
                }
            }
            if (i == scale && i > 0)
            {
                out.setCharAt(--position, '.');
            }
            long next = chunk / 10;
            out.setCharAt(--position, (char) ('0' + (chunk - next * 10)));
            chunk = next;
        }
        if (sign != 0)
        {
            out.setCharAt(start, '-');
        }
        return out;
    }

    /** Plain notation, never an exponent. Allocates; use {@link #appendTo} on hot paths. */
    @Override
    public String toString()
    {
        return appendTo(new StringBuilder(MAX_POW10 + 3)).toString();
    }

    // --------------------------------------------------------------------------------------- storing

    private Decimal256 store(long r3, long r2, long r1, long r0, int scale)
    {
        this.v3 = r3;
        this.v2 = r2;
        this.v1 = r1;
        this.v0 = r0;
        this.scale = scale;
        return this;
    }

    private Decimal256 storeMagnitude(long m3, long m2, long m1, long m0, boolean negative, int scale)
    {
        if (m3 < 0)
        {
            throw overflow();
        }
        long sign = negative ? -1 : 0;
        return store(applySign(m3, m2 | m1 | m0, sign), applySign(m2, m1 | m0, sign),
            applySign(m1, m0, sign), applySign(m0, 0, sign), scale);
    }

    /** @param half how the discarded fraction compares to one half: negative, zero or positive */
    private Decimal256 storeRounded(long m3, long m2, long m1, long m0, boolean inexact, int half,
        boolean negative, int scale, RoundingMode mode)
    {
        if (m3 < 0)
        {
            throw overflow();
        }
        if (inexact && roundsAwayFromZero(mode, negative, (m0 & 1) != 0, half)
            && ++m0 == 0 && ++m1 == 0 && ++m2 == 0)
        {
            m3++;
        }
        return storeMagnitude(m3, m2, m1, m0, negative, scale);
    }

    private static boolean roundsAwayFromZero(RoundingMode mode, boolean negative, boolean odd, int half)
    {
        return switch (mode)
        {
            case UP -> true;
            case DOWN -> false;
            case CEILING -> !negative;
            case FLOOR -> negative;
            case HALF_UP -> half >= 0;
            case HALF_DOWN -> half > 0;
            case HALF_EVEN -> half > 0 || half == 0 && odd;
            case UNNECESSARY -> throw new ArithmeticException("Rounding necessary");
        };
    }

    // -------------------------------------------------------------------------------------- addition

    private Decimal256 sum(Decimal256 a, long b3, long b2, long b1, long b0, int bScale)
    {
        if (a.scale == bScale)
        {
            return sumAligned(a.v3, a.v2, a.v1, a.v0, b3, b2, b1, b0, bScale);
        }
        return a.scale < bScale
            ? sumScalingFirst(a.v3, a.v2, a.v1, a.v0, b3, b2, b1, b0, bScale - a.scale, bScale)
            : sumScalingFirst(b3, b2, b1, b0, a.v3, a.v2, a.v1, a.v0, a.scale - bScale, a.scale);
    }

    /** this = a * 10^power + b */
    private Decimal256 sumScalingFirst(long a3, long a2, long a1, long a0,
        long b3, long b2, long b1, long b0, int power, int scale)
    {
        long sign = a3 >> 63;
        long m3 = applySign(a3, a2 | a1 | a0, sign);
        long m2 = applySign(a2, a1 | a0, sign);
        long m1 = applySign(a1, a0, sign);
        long m0 = applySign(a0, 0, sign);
        for (int rest = power; rest > 0; rest -= MAX_POW10_LONG)
        {
            long factor = POW10[4 * Math.min(rest, MAX_POW10_LONG)];
            long carry = Math.unsignedMultiplyHigh(m0, factor);
            m0 *= factor;
            long low = m1 * factor;
            long high = Math.unsignedMultiplyHigh(m1, factor);
            m1 = low + carry;
            carry = high + carryOf(m1, carry);
            low = m2 * factor;
            high = Math.unsignedMultiplyHigh(m2, factor);
            m2 = low + carry;
            carry = high + carryOf(m2, carry);
            low = m3 * factor;
            high = Math.unsignedMultiplyHigh(m3, factor);
            m3 = low + carry;
            carry = high + carryOf(m3, carry);
            if (carry != 0 || m3 < 0)
            {
                throw overflow();
            }
        }
        return sumAligned(applySign(m3, m2 | m1 | m0, sign), applySign(m2, m1 | m0, sign),
            applySign(m1, m0, sign), applySign(m0, 0, sign), b3, b2, b1, b0, scale);
    }

    private Decimal256 sumAligned(long a3, long a2, long a1, long a0, long b3, long b2, long b1, long b0, int scale)
    {
        long r0 = a0 + b0;
        long carry = (a0 & b0 | (a0 | b0) & ~r0) >>> 63;
        long r1 = a1 + b1 + carry;
        carry = (a1 & b1 | (a1 | b1) & ~r1) >>> 63;
        long r2 = a2 + b2 + carry;
        carry = (a2 & b2 | (a2 | b2) & ~r2) >>> 63;
        long r3 = a3 + b3 + carry;
        // The second condition keeps -2^255 out, so that every stored value can be negated.
        if (((a3 ^ r3) & (b3 ^ r3)) < 0 || r3 == Long.MIN_VALUE && (r2 | r1 | r0) == 0)
        {
            throw overflow();
        }
        return store(r3, r2, r1, r0, scale);
    }

    // ----------------------------------------------------------------------- multiplication, division

    /**
     * this = a * b * 10^up / (10^down * d), rounded once. All operands are unsigned magnitudes, and the
     * numerator is kept in 512 bits: if it needs more, then so does the quotient need more than 256,
     * because callers only pass {@code up > 0} with {@code d < 2^255}.
     *
     * <p>Working on locals only is what keeps this free of allocation, at the price of long signatures.
     */
    private Decimal256 multiplyDivide(
        long a3, long a2, long a1, long a0,
        long b3, long b2, long b1, long b0,
        int up, int down,
        long d3, long d2, long d1, long d0,
        boolean negative, int scale, RoundingMode mode)
    {
        long n7 = 0, n6 = 0, n5 = 0, n4 = 0, n3 = 0, n2 = 0, n1 = 0, n0 = 0;

        if ((a3 | a2 | a1 | b3 | b2 | b1) == 0)
        {
            n0 = a0 * b0;
            n1 = Math.unsignedMultiplyHigh(a0, b0);
        }
        else
        {
            // One row per limb of b. (n7..n4) is the running high part; each row shifts one finished
            // limb down into (n3..n0).
            for (int row = 0; row < 4; row++)
            {
                long factor = row == 0 ? b0 : row == 1 ? b1 : row == 2 ? b2 : b3;
                long done = n4;
                if (factor == 0)
                {
                    n4 = n5;
                    n5 = n6;
                    n6 = n7;
                    n7 = 0;
                }
                else
                {
                    long low = a0 * factor;
                    long high = Math.unsignedMultiplyHigh(a0, factor);
                    done = low + n4;
                    long carry = high + carryOf(done, low);

                    low = a1 * factor;
                    high = Math.unsignedMultiplyHigh(a1, factor);
                    long partial = low + n5;
                    high += carryOf(partial, low);
                    n4 = partial + carry;
                    carry = high + carryOf(n4, carry);

                    low = a2 * factor;
                    high = Math.unsignedMultiplyHigh(a2, factor);
                    partial = low + n6;
                    high += carryOf(partial, low);
                    n5 = partial + carry;
                    carry = high + carryOf(n5, carry);

                    low = a3 * factor;
                    high = Math.unsignedMultiplyHigh(a3, factor);
                    partial = low + n7;
                    high += carryOf(partial, low);
                    n6 = partial + carry;
                    n7 = high + carryOf(n6, carry);
                }
                n0 = n1;
                n1 = n2;
                n2 = n3;
                n3 = done;
            }
        }

        for (int rest = up; rest > 0; rest -= MAX_POW10_LONG)
        {
            long factor = POW10[4 * Math.min(rest, MAX_POW10_LONG)];
            long carry = 0;
            for (int i = 0; i < 8; i++)
            {
                // Rotates the limbs through n0, so that eight turns restore their order.
                long product = n0 * factor + carry;
                carry = Math.unsignedMultiplyHigh(n0, factor) + carryOf(product, carry);
                n0 = n1;
                n1 = n2;
                n2 = n3;
                n3 = n4;
                n4 = n5;
                n5 = n6;
                n6 = n7;
                n7 = product;
            }
            if (carry != 0)
            {
                throw overflow();
            }
        }

        boolean sticky = false;
        for (int rest = down; rest > 0; rest -= MAX_POW10_LONG)
        {
            long divisor = POW10[4 * Math.min(rest, MAX_POW10_LONG)];
            int shift = Long.numberOfLeadingZeros(divisor);
            divisor <<= shift;
            long inverse = reciprocal(divisor);
            // The remainder stays normalized; each limb is fed in below it.
            long r = 0;
            for (int i = 0; i < 8; i++)
            {
                long high = r | shiftedOut(n7, shift);
                long low = n7 << shift;
                long quotient = divide128(high, low, divisor, inverse);
                r = low - quotient * divisor;
                n7 = n6;
                n6 = n5;
                n5 = n4;
                n4 = n3;
                n3 = n2;
                n2 = n1;
                n1 = n0;
                n0 = quotient;
            }
            sticky |= r != 0;
        }

        if ((d3 | d2 | d1) == 0)
        {
            if ((n7 | n6 | n5) != 0 || Long.compareUnsigned(n4, d0) >= 0)
            {
                throw overflow();
            }
            // Never sticky here: digits are only dropped beforehand when d = 10^77.
            return divideByLong(n4, n3, n2, n1, n0, d0, negative, scale, mode);
        }
        if (compareUnsigned(n7, n6, n5, n4, d3, d2, d1, d0) >= 0)
        {
            throw overflow();
        }
        return divideByWide(n7, n6, n5, n4, n3, n2, n1, n0, d3, d2, d1, d0, sticky, negative, scale, mode);
    }

    /** this = n / d, for n4 < d */
    private Decimal256 divideByLong(long n4, long n3, long n2, long n1, long n0, long d,
        boolean negative, int scale, RoundingMode mode)
    {
        long q3 = 0, q2 = 0, q1 = 0, q0;
        long r;
        if ((n4 | n3 | n2 | n1) == 0)
        {
            q0 = Long.divideUnsigned(n0, d);
            r = n0 - q0 * d;
        }
        else if (d == 1)
        {
            return storeRounded(n3, n2, n1, n0, false, -1, negative, scale, mode);
        }
        else
        {
            int shift = Long.numberOfLeadingZeros(d);
            d <<= shift;
            long inverse = reciprocal(d);
            r = n4 << shift | shiftedOut(n3, shift);
            if ((r | n3) != 0)
            {
                long low = n3 << shift | shiftedOut(n2, shift);
                q3 = divide128(r, low, d, inverse);
                r = low - q3 * d;
            }
            else
            {
                r = shiftedOut(n2, shift);
            }
            long low = n2 << shift | shiftedOut(n1, shift);
            q2 = divide128(r, low, d, inverse);
            r = low - q2 * d;
            low = n1 << shift | shiftedOut(n0, shift);
            q1 = divide128(r, low, d, inverse);
            r = low - q1 * d;
            low = n0 << shift;
            q0 = divide128(r, low, d, inverse);
            r = low - q0 * d;
        }
        return storeRounded(q3, q2, q1, q0, r != 0, Long.compareUnsigned(r, d - r), negative, scale, mode);
    }

    /** this = n / d, for (n7..n4) < d. Knuth's algorithm D with 64-bit digits and a four-digit divisor. */
    private Decimal256 divideByWide(
        long n7, long n6, long n5, long n4, long n3, long n2, long n1, long n0,
        long d3, long d2, long d1, long d0,
        boolean sticky, boolean negative, int scale, RoundingMode mode)
    {
        // Shift both sides until the divisor's top bit is set. Whole limbs first.
        while (d3 == 0)
        {
            d3 = d2;
            d2 = d1;
            d1 = d0;
            d0 = 0;
            n7 = n6;
            n6 = n5;
            n5 = n4;
            n4 = n3;
            n3 = n2;
            n2 = n1;
            n1 = n0;
            n0 = 0;
        }
        int shift = Long.numberOfLeadingZeros(d3);
        d3 = d3 << shift | shiftedOut(d2, shift);
        d2 = d2 << shift | shiftedOut(d1, shift);
        d1 = d1 << shift | shiftedOut(d0, shift);
        d0 <<= shift;
        long r3 = n7 << shift | shiftedOut(n6, shift);
        long r2 = n6 << shift | shiftedOut(n5, shift);
        long r1 = n5 << shift | shiftedOut(n4, shift);
        long r0 = n4 << shift | shiftedOut(n3, shift);
        n3 = n3 << shift | shiftedOut(n2, shift);
        n2 = n2 << shift | shiftedOut(n1, shift);
        n1 = n1 << shift | shiftedOut(n0, shift);
        n0 <<= shift;

        long inverse = reciprocal(d3);
        long q3 = 0, q2 = 0, q1 = 0, q0 = 0;
        for (int i = 0; i < 4; i++)
        {
            // Invariant: r < d. One step divides (r3 r2 r1 r0 n3) by d.
            long q;
            if (r3 == 0 && compareUnsigned(r2, r1, r0, n3, d3, d2, d1, d0) < 0)
            {
                q = 0;
                r3 = r2;
                r2 = r1;
                r1 = r0;
                r0 = n3;
            }
            else
            {
                // Estimate from the top two limbs; at most two too large after this.
                long rest;
                boolean restFits;
                if (r3 == d3)
                {
                    q = -1;
                    rest = r2 + d3;
                    restFits = Long.compareUnsigned(rest, d3) >= 0;
                }
                else
                {
                    q = divide128(r3, r2, d3, inverse);
                    rest = r2 - q * d3;
                    restFits = true;
                }
                // Refine with the third limb; at most one too large after this.
                while (restFits)
                {
                    long high = Math.unsignedMultiplyHigh(q, d2);
                    int order = Long.compareUnsigned(high, rest);
                    if (order < 0 || order == 0 && Long.compareUnsigned(q * d2, r1) <= 0)
                    {
                        break;
                    }
                    q--;
                    rest += d3;
                    restFits = Long.compareUnsigned(rest, d3) >= 0;
                }

                // (r3 r2 r1 r0 n3) -= q * d
                long low = q * d0;
                long borrow = Math.unsignedMultiplyHigh(q, d0) + carryOf(n3, low);
                final long t0 = n3 - low;
                low = q * d1 + borrow;
                borrow = Math.unsignedMultiplyHigh(q, d1) + carryOf(low, borrow) + carryOf(r0, low);
                final long t1 = r0 - low;
                low = q * d2 + borrow;
                borrow = Math.unsignedMultiplyHigh(q, d2) + carryOf(low, borrow) + carryOf(r1, low);
                final long t2 = r1 - low;
                low = q * d3 + borrow;
                borrow = Math.unsignedMultiplyHigh(q, d3) + carryOf(low, borrow) + carryOf(r2, low);
                final long t3 = r2 - low;

                if (Long.compareUnsigned(r3, borrow) < 0)
                {
                    // One too large: add the divisor back.
                    q--;
                    r0 = t0 + d0;
                    long carry = carryOf(r0, d0);
                    r1 = t1 + d1 + carry;
                    carry = (t1 & d1 | (t1 | d1) & ~r1) >>> 63;
                    r2 = t2 + d2 + carry;
                    carry = (t2 & d2 | (t2 | d2) & ~r2) >>> 63;
                    r3 = t3 + d3 + carry;
                }
                else
                {
                    r0 = t0;
                    r1 = t1;
                    r2 = t2;
                    r3 = t3;
                }
            }
            q3 = q2;
            q2 = q1;
            q1 = q0;
            q0 = q;
            n3 = n2;
            n2 = n1;
            n1 = n0;
        }

        boolean inexact = sticky || (r3 | r2 | r1 | r0) != 0;
        int half = -1;
        if (inexact)
        {
            // Compares r with d - r, which cannot overflow the way 2 * r would.
            long h0 = d0 - r0;
            long borrow = carryOf(d0, r0);
            long h1 = d1 - r1 - borrow;
            borrow = (~d1 & r1 | (~d1 | r1) & h1) >>> 63;
            long h2 = d2 - r2 - borrow;
            borrow = (~d2 & r2 | (~d2 | r2) & h2) >>> 63;
            long h3 = d3 - r3 - borrow;
            half = compareUnsigned(r3, r2, r1, r0, h3, h2, h1, h0);
            if (half == 0 && sticky)
            {
                half = 1;
            }
        }
        return storeRounded(q3, q2, q1, q0, inexact, half, negative, scale, mode);
    }

    // --------------------------------------------------------------------------------- limb primitives

    /**
     * One limb of {@code sign == 0 ? x : -x} for a multi-limb x; {@code sign} must be 0 or -1. The +1 of
     * the two's complement negation reaches a limb only if all limbs below it are zero.
     *
     * @param lower the limbs below this one, or-ed together
     */
    private static long applySign(long limb, long lower, long sign)
    {
        return lower == 0 ? (limb ^ sign) - sign : limb ^ sign;
    }

    /** 1 if {@code sum < addend} unsigned: the carry of an addition, or the borrow of {@code sum - addend}. */
    private static long carryOf(long sum, long addend)
    {
        return Long.compareUnsigned(sum, addend) < 0 ? 1 : 0;
    }

    /** The bits that {@code limb << shift} pushes out; right for shift 0 too, unlike {@code >>> 64 - shift}. */
    private static long shiftedOut(long limb, int shift)
    {
        return limb >>> 1 >>> 63 - shift;
    }

    private static int compareUnsigned(long a3, long a2, long a1, long a0, long b3, long b2, long b1, long b0)
    {
        return a3 != b3 ? Long.compareUnsigned(a3, b3)
            : a2 != b2 ? Long.compareUnsigned(a2, b2)
            : a1 != b1 ? Long.compareUnsigned(a1, b1)
            : Long.compareUnsigned(a0, b0);
    }

    /** Compares |a| with |b|, for a.scale < b.scale. */
    private static int compareScaledMagnitude(Decimal256 a, Decimal256 b)
    {
        long sign = a.v3 >> 63;
        long m3 = applySign(a.v3, a.v2 | a.v1 | a.v0, sign);
        long m2 = applySign(a.v2, a.v1 | a.v0, sign);
        long m1 = applySign(a.v1, a.v0, sign);
        long m0 = applySign(a.v0, 0, sign);
        for (int rest = b.scale - a.scale; rest > 0; rest -= MAX_POW10_LONG)
        {
            long factor = POW10[4 * Math.min(rest, MAX_POW10_LONG)];
            long carry = Math.unsignedMultiplyHigh(m0, factor);
            m0 *= factor;
            long low = m1 * factor;
            long high = Math.unsignedMultiplyHigh(m1, factor);
            m1 = low + carry;
            carry = high + carryOf(m1, carry);
            low = m2 * factor;
            high = Math.unsignedMultiplyHigh(m2, factor);
            m2 = low + carry;
            carry = high + carryOf(m2, carry);
            low = m3 * factor;
            high = Math.unsignedMultiplyHigh(m3, factor);
            m3 = low + carry;
            carry = high + carryOf(m3, carry);
            if (carry != 0)
            {
                return 1;
            }
        }
        sign = b.v3 >> 63;
        return compareUnsigned(m3, m2, m1, m0,
            applySign(b.v3, b.v2 | b.v1 | b.v0, sign), applySign(b.v2, b.v1 | b.v0, sign),
            applySign(b.v1, b.v0, sign), applySign(b.v0, 0, sign));
    }

    /** Number of decimal digits; 0 for zero. */
    private static int precision(long m3, long m2, long m1, long m0)
    {
        int bits = m3 != 0 ? 256 - Long.numberOfLeadingZeros(m3)
            : m2 != 0 ? 192 - Long.numberOfLeadingZeros(m2)
            : m1 != 0 ? 128 - Long.numberOfLeadingZeros(m1)
            : 64 - Long.numberOfLeadingZeros(m0);
        int estimate = bits * 1233 >>> 12; // bits * log10(2)
        int p = 4 * estimate;
        return compareUnsigned(m3, m2, m1, m0, POW10[p + 3], POW10[p + 2], POW10[p + 1], POW10[p]) >= 0
            ? estimate + 1 : estimate;
    }

    /**
     * (high low) / d, given {@code high < d}, d's top bit set and its {@link #reciprocal}. Takes two
     * multiplications instead of a 128-bit division, which Java lacks. Moeller and Granlund, "Improved
     * division by invariant integers", algorithm 4.
     */
    private static long divide128(long high, long low, long d, long reciprocal)
    {
        long estimate = reciprocal * high;
        long fraction = estimate + low;
        long q = Math.unsignedMultiplyHigh(reciprocal, high) + high + carryOf(fraction, low) + 1;
        long r = low - q * d;
        if (Long.compareUnsigned(r, fraction) > 0)
        {
            q--;
            r += d;
        }
        return Long.compareUnsigned(r, d) >= 0 ? q + 1 : q;
    }

    /** floor((2^128 - 1) / d) - 2^64, for d with its top bit set. Schoolbook division in base 2^32. */
    private static long reciprocal(long d)
    {
        long d1 = d >>> 32;
        long d0 = d & 0xFFFFFFFFL;
        long high = ~d;

        long q1 = Long.divideUnsigned(high, d1);
        long r = high - q1 * d1;
        while (q1 >>> 32 != 0 || Long.compareUnsigned(q1 * d0, r << 32 | 0xFFFFFFFFL) > 0)
        {
            q1--;
            r += d1;
            if (r >>> 32 != 0)
            {
                break;
            }
        }
        long middle = (high << 32 | 0xFFFFFFFFL) - q1 * d;

        long q0 = Long.divideUnsigned(middle, d1);
        r = middle - q0 * d1;
        while (q0 >>> 32 != 0 || Long.compareUnsigned(q0 * d0, r << 32 | 0xFFFFFFFFL) > 0)
        {
            q0--;
            r += d1;
            if (r >>> 32 != 0)
            {
                break;
            }
        }
        return (q1 << 32) + q0;
    }

    private static long[] powersOfTen()
    {
        long[] limbs = new long[4 * (MAX_POW10 + 1)];
        BigInteger power = BigInteger.ONE;
        for (int i = 0; i <= MAX_POW10; i++)
        {
            for (int limb = 0; limb < 4; limb++)
            {
                limbs[4 * i + limb] = power.shiftRight(64 * limb).longValue();
            }
            power = power.multiply(BigInteger.TEN);
        }
        return limbs;
    }

    private static void checkScale(int scale)
    {
        if (scale < 0 || scale > MAX_SCALE)
        {
            throw new IllegalArgumentException("Scale must be between 0 and " + MAX_SCALE + ": " + scale);
        }
    }

    private static ArithmeticException overflow()
    {
        return new ArithmeticException("Decimal256 overflow");
    }
}
