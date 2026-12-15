package gc.garcol.math;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/**
 * Once their arrays are large enough, these operations reuse them and allocate nothing. Division, square root, GCD
 * and modular inverse allocate by design and are not listed here.
 */
class MutableBigIntegerAllocationTest
{
    private static final ThreadMXBean THREADS = (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private final MutableBigInteger x = new MutableBigInteger(new BigInteger("123456789012345678901234567890123456789"));
    private final MutableBigInteger y = new MutableBigInteger(new BigInteger("98765432109876543210987654321"));
    private final MutableBigInteger sum = withCapacity(64);
    private final MutableBigInteger product = withCapacity(64);
    private final MutableBigInteger shifted = withCapacity(64);
    private int sink;

    @Test
    void reusesItsArraysOnceTheyAreLargeEnough()
    {
        // Warms up past JIT compilation: while it switches to compiled code the JVM allocates a few hundred bytes
        // once on this thread. Under -Xint, where nothing is compiled, even the first iterations allocate nothing.
        for (int i = 0; i < 20_000; i++)
        {
            runOperations();
        }

        long before = THREADS.getCurrentThreadAllocatedBytes();
        for (int i = 0; i < 10_000; i++)
        {
            runOperations();
        }
        long allocated = THREADS.getCurrentThreadAllocatedBytes() - before;

        assertEquals(0, allocated, "bytes allocated");
    }

    private void runOperations()
    {
        sum.copyValue(x);
        sum.add(y);
        sink += sum.subtract(y);
        x.multiply(y, product);
        x.mul(1_000_003, product);
        shifted.copyValue(x);
        shifted.safeLeftShift(100);
        shifted.safeRightShift(37);
        sink += x.compare(y) + (int) x.bitLength() + (x.isOdd() ? 1 : 0) + (x.isZero() ? 1 : 0);
        sum.reset();
    }

    private static MutableBigInteger withCapacity(int words)
    {
        MutableBigInteger value = new MutableBigInteger(BigInteger.ONE.shiftLeft(32 * words - 1));
        value.reset();
        return value;
    }
}
