package gc.garcol;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.math.RoundingMode;
import org.junit.jupiter.api.Test;

/** The reason this class exists: no operation on a hot path may allocate, even before JIT compilation. */
class Decimal256AllocationTest
{
    private static final ThreadMXBean THREADS = (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private static final String SMALL = "12345.67890123";
    private static final String LARGE = "-98765432109876543210.123456789012345678";

    private final Decimal256 small = Decimal256.of(SMALL);
    private final Decimal256 large = Decimal256.of(LARGE);
    private final Decimal256 result = new Decimal256();
    private final StringBuilder text = new StringBuilder(128);
    private int sink;

    @Test
    void hotPathOperationsAllocateNothing()
    {
        runAllOperations(); // loads classes

        long before = THREADS.getCurrentThreadAllocatedBytes();
        for (int i = 0; i < 10_000; i++)
        {
            runAllOperations();
        }
        long allocated = THREADS.getCurrentThreadAllocatedBytes() - before;

        assertEquals(0, allocated, "bytes allocated");
    }

    private void runAllOperations()
    {
        result.set(small);
        result.set(123_456, 3);
        result.parse(SMALL);
        result.parse(LARGE);
        result.add(small, large);
        result.subtract(small, large);
        result.multiply(small, large);
        result.multiply(small, large, 18, RoundingMode.HALF_EVEN);
        result.multiply(large, large, 2, RoundingMode.HALF_EVEN);
        result.divide(large, small, 18, RoundingMode.HALF_EVEN);
        result.divide(small, large, 40, RoundingMode.HALF_EVEN);
        result.rescale(large, 4, RoundingMode.HALF_UP);
        result.negate(result);
        result.abs(result);
        sink += small.compareTo(large) + small.signum() + large.hashCode() + (small.equals(large) ? 1 : 0);
        text.setLength(0);
        large.appendTo(text);
        small.appendTo(text);
        sink += text.length();
    }
}
