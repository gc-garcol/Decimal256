package gc.garcol.bench;

import gc.garcol.Decimal256;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/** Time and, with {@code -prof gc}, bytes allocated per operation. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 4, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Thread)
public class Decimal256Benchmark
{
    private static final int COUNT = 1024;

    /**
     * SMALL: up to 13 digits, scale 8; BigDecimal keeps these in one long, its best case.
     * LARGE: up to 30 digits, scale 18 (token amounts); BigDecimal falls back to BigInteger.
     */
    public enum Size
    {
        SMALL(43, 8), LARGE(99, 18);

        final int bits;
        final int scale;

        Size(int bits, int scale)
        {
            this.bits = bits;
            this.scale = scale;
        }
    }

    @Param
    public Size size;

    private final BigDecimal[] big = new BigDecimal[COUNT + 1];
    private final Decimal256[] dec = new Decimal256[COUNT + 1];
    private final String[] text = new String[COUNT];
    private final Decimal256 result = new Decimal256();
    private final StringBuilder out = new StringBuilder(128);
    private int scale;
    private int next;

    @Setup
    public void setup()
    {
        Random random = new Random(42);
        scale = size.scale;
        for (int i = 0; i <= COUNT; i++)
        {
            BigInteger unscaled = new BigInteger(size.bits, random).setBit(size.bits - 4);
            big[i] = new BigDecimal(random.nextBoolean() ? unscaled : unscaled.negate(), scale);
            dec[i] = Decimal256.of(big[i]);
            if (i < COUNT)
            {
                text[i] = big[i].toPlainString();
            }
        }
    }

    private int next()
    {
        return next = next + 1 & COUNT - 1;
    }

    @Benchmark
    public BigDecimal add_BigDecimal()
    {
        int i = next();
        return big[i].add(big[i + 1]);
    }

    @Benchmark
    public Decimal256 add_Decimal256()
    {
        int i = next();
        return result.add(dec[i], dec[i + 1]);
    }

    @Benchmark
    public BigDecimal multiply_BigDecimal()
    {
        int i = next();
        return big[i].multiply(big[i + 1]).setScale(scale, RoundingMode.HALF_EVEN);
    }

    @Benchmark
    public Decimal256 multiply_Decimal256()
    {
        int i = next();
        return result.multiply(dec[i], dec[i + 1], scale, RoundingMode.HALF_EVEN);
    }

    @Benchmark
    public BigDecimal divide_BigDecimal()
    {
        int i = next();
        return big[i].divide(big[i + 1], scale, RoundingMode.HALF_EVEN);
    }

    @Benchmark
    public Decimal256 divide_Decimal256()
    {
        int i = next();
        return result.divide(dec[i], dec[i + 1], scale, RoundingMode.HALF_EVEN);
    }

    @Benchmark
    public BigDecimal parse_BigDecimal()
    {
        return new BigDecimal(text[next()]);
    }

    @Benchmark
    public Decimal256 parse_Decimal256()
    {
        return result.parse(text[next()]);
    }

    @Benchmark
    public StringBuilder format_BigDecimal()
    {
        out.setLength(0);
        return out.append(big[next()].toPlainString());
    }

    @Benchmark
    public StringBuilder format_Decimal256()
    {
        out.setLength(0);
        return dec[next()].appendTo(out);
    }
}
