package gc.garcol.bench;

import com.sun.management.ThreadMXBean;
import gc.garcol.Decimal256;
import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Does the heap grow? Replays a stream of trades and watches heap and GC, then measures what a million
 * values cost when they are kept.
 *
 * <p>Heap samples go to {@value #SAMPLES_FILE}, one line per run: size, contender, then used bytes.
 *
 * <p>Each contender gets a JVM of its own with a fixed 256 MB G1 heap, so that none inherits another's
 * garbage or JIT profile. All of them must arrive at the same balance.
 */
public final class HeapScenario
{
    private static final int WARMUP_TRADES = 2_000_000;
    private static final int TRADES = 20_000_000;
    private static final int CHECKPOINTS = 10;
    private static final int SAMPLES = 4_000;
    private static final int KEPT = 1_000_000;
    private static final String SAMPLES_FILE = "target/heap-samples.csv";
    private static final int INPUTS = 1024;
    private static final RoundingMode MODE = RoundingMode.HALF_EVEN;

    /** Inputs are derived from these by adding a step per index. */
    enum Size
    {
        SMALL("12345.67", "0.01", "1.5", "0.001", "0.001", 8),
        LARGE("98765432109.123456789012345678", "0.010000000000000007",
            "1234.500000000000000001", "0.001000000000000003", "0.001000000000000001", 18);

        final String price;
        final String priceStep;
        final String quantity;
        final String quantityStep;
        final String feeRate;
        final int scale;

        Size(String price, String priceStep, String quantity, String quantityStep, String feeRate, int scale)
        {
            this.price = price;
            this.priceStep = priceStep;
            this.quantity = quantity;
            this.quantityStep = quantityStep;
            this.feeRate = feeRate;
            this.scale = scale;
        }
    }

    enum Contender
    {
        BIG_DECIMAL("BigDecimal"),
        DECIMAL256("Decimal256 (reused)"),
        DECIMAL256_NEW("Decimal256 (new per op)");

        final String label;

        Contender(String label)
        {
            this.label = label;
        }
    }

    /**
     * Per trade: notional = price * quantity, fee = notional * rate, balance += notional - fee,
     * volume += quantity, average = balance / volume. Six results.
     */
    interface Ledger
    {
        void trade(int input);

        String state();
    }

    static final class BigDecimalLedger implements Ledger
    {
        private final BigDecimal[] prices = new BigDecimal[INPUTS];
        private final BigDecimal[] quantities = new BigDecimal[INPUTS];
        private final BigDecimal feeRate;
        private final int scale;
        private BigDecimal balance;
        private BigDecimal volume;
        private BigDecimal average;

        BigDecimalLedger(Size size)
        {
            scale = size.scale;
            feeRate = new BigDecimal(size.feeRate);
            balance = BigDecimal.ZERO.setScale(scale);
            volume = balance;
            average = balance;
            for (int i = 0; i < INPUTS; i++)
            {
                BigDecimal index = BigDecimal.valueOf(i);
                prices[i] = new BigDecimal(size.price).add(new BigDecimal(size.priceStep).multiply(index));
                quantities[i] = new BigDecimal(size.quantity).add(new BigDecimal(size.quantityStep).multiply(index));
            }
        }

        @Override
        public void trade(int input)
        {
            BigDecimal notional = prices[input].multiply(quantities[input]).setScale(scale, MODE);
            BigDecimal fee = notional.multiply(feeRate).setScale(scale, MODE);
            balance = balance.add(notional).subtract(fee);
            volume = volume.add(quantities[input]);
            average = balance.divide(volume, scale, MODE);
        }

        @Override
        public String state()
        {
            return balance.toPlainString() + " / " + volume.toPlainString() + " / " + average.toPlainString();
        }
    }

    static final class Decimal256Ledger implements Ledger
    {
        private final Decimal256[] prices = new Decimal256[INPUTS];
        private final Decimal256[] quantities = new Decimal256[INPUTS];
        private final Decimal256 feeRate;
        private final int scale;
        private final boolean reuse;
        private final Decimal256 notionalScratch = new Decimal256();
        private final Decimal256 feeScratch = new Decimal256();
        private Decimal256 balance = new Decimal256();
        private Decimal256 volume = new Decimal256();
        private Decimal256 average = new Decimal256();

        Decimal256Ledger(Size size, boolean reuse)
        {
            this.reuse = reuse;
            BigDecimalLedger source = new BigDecimalLedger(size);
            scale = size.scale;
            feeRate = Decimal256.of(size.feeRate);
            balance.set(0, scale);
            volume.set(0, scale);
            for (int i = 0; i < INPUTS; i++)
            {
                prices[i] = Decimal256.of(source.prices[i]);
                quantities[i] = Decimal256.of(source.quantities[i]);
            }
        }

        @Override
        public void trade(int input)
        {
            if (reuse)
            {
                notionalScratch.multiply(prices[input], quantities[input], scale, MODE);
                feeScratch.multiply(notionalScratch, feeRate, scale, MODE);
                balance.add(balance, notionalScratch);
                balance.subtract(balance, feeScratch);
                volume.add(volume, quantities[input]);
                average.divide(balance, volume, scale, MODE);
            }
            else
            {
                Decimal256 notional = new Decimal256().multiply(prices[input], quantities[input], scale, MODE);
                Decimal256 fee = new Decimal256().multiply(notional, feeRate, scale, MODE);
                Decimal256 gross = new Decimal256().add(balance, notional);
                balance = new Decimal256().subtract(gross, fee);
                volume = new Decimal256().add(volume, quantities[input]);
                average = new Decimal256().divide(balance, volume, scale, MODE);
            }
        }

        @Override
        public String state()
        {
            return balance + " / " + volume + " / " + average;
        }
    }

    public static void main(String[] args) throws Exception
    {
        if (args.length == 2)
        {
            runInThisJvm(Contender.valueOf(args[0]), Size.valueOf(args[1]));
            return;
        }
        System.out.printf("%s %s, -Xms256m -Xmx256m, G1, %,d trades (6 results each)%n",
            System.getProperty("java.vm.name"), System.getProperty("java.version"), TRADES);
        List<String> samples = new ArrayList<>();
        for (Size size : Size.values())
        {
            System.out.printf("%n===== %s: price like %s, scale %d =====%n", size, size.price, size.scale);
            String expected = null;
            for (Contender contender : Contender.values())
            {
                String state = runInNewJvm(contender, size, samples);
                if (expected != null && !expected.equals(state))
                {
                    throw new IllegalStateException("Results differ: " + expected + " vs " + state);
                }
                expected = state;
            }
            System.out.println("\nAll contenders agree on balance / volume / average: " + expected);
        }
        Files.write(Path.of(SAMPLES_FILE), samples);
    }

    /** Relays the child's report, collects its heap samples and returns its final state. */
    private static String runInNewJvm(Contender contender, Size size, List<String> samples) throws IOException, InterruptedException
    {
        List<String> command = new ArrayList<>(List.of(
            ProcessHandle.current().info().command().orElse("java"),
            "-Xms256m", "-Xmx256m", "-XX:+UseG1GC",
            "-cp", System.getProperty("java.class.path"),
            HeapScenario.class.getName(), contender.name(), size.name()));
        Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        String state = null;
        try (var reader = process.inputReader())
        {
            for (String line; (line = reader.readLine()) != null; )
            {
                if (line.startsWith("STATE "))
                {
                    state = line.substring(6);
                }
                else if (line.startsWith("SAMPLES "))
                {
                    samples.add(size + "," + contender + "," + line.substring(8));
                }
                else
                {
                    System.out.println(line);
                }
            }
        }
        if (process.waitFor() != 0 || state == null)
        {
            throw new IllegalStateException(contender + " failed");
        }
        return state;
    }

    private static void runInThisJvm(Contender contender, Size size)
    {
        replay(newLedger(contender, size), WARMUP_TRADES, new long[SAMPLES]);

        Ledger ledger = newLedger(contender, size);
        long[] heap = new long[SAMPLES];
        ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        System.gc();
        long heapBefore = usedHeap();
        long gcCount = gcCount();
        long gcMillis = gcMillis();
        long allocated = threads.getCurrentThreadAllocatedBytes();
        long start = System.nanoTime();

        replay(ledger, TRADES, heap);

        long nanos = System.nanoTime() - start;
        allocated = threads.getCurrentThreadAllocatedBytes() - allocated;
        gcCount = gcCount() - gcCount;
        gcMillis = gcMillis() - gcMillis;

        long peak = 0;
        for (long used : heap)
        {
            peak = Math.max(peak, used);
        }
        System.out.printf("%n%s%n", contender.label);
        System.out.printf("  time        %,10.1f ns/trade%n", (double) nanos / TRADES);
        System.out.printf("  allocated   %,10.1f B/trade   %,.1f MB in total%n",
            (double) allocated / TRADES, allocated / 1e6);
        System.out.printf("  GC          %,10d collections, %d ms%n", gcCount, gcMillis);
        System.out.printf("  heap used   %,10.1f MB before, %.1f MB peak%n", heapBefore / 1e6, peak / 1e6);
        System.out.print("  over time  ");
        for (int i = 1; i <= CHECKPOINTS; i++)
        {
            System.out.printf(" %6.1f", heap[i * SAMPLES / CHECKPOINTS - 1] / 1e6);
        }
        System.out.println(" MB");
        System.out.printf("  kept        %,10.1f B/value for %,d live values%n",
            retainedBytesPerValue(contender, size), KEPT);
        System.out.println("SAMPLES " + Arrays.stream(heap).mapToObj(Long::toString).collect(Collectors.joining(",")));
        System.out.println("STATE " + ledger.state());
    }

    private static Ledger newLedger(Contender contender, Size size)
    {
        return contender == Contender.BIG_DECIMAL ? new BigDecimalLedger(size)
            : new Decimal256Ledger(size, contender == Contender.DECIMAL256);
    }

    private static void replay(Ledger ledger, int trades, long[] heap)
    {
        int tradesPerSample = trades / SAMPLES;
        for (int sample = 0; sample < SAMPLES; sample++)
        {
            for (int i = 0; i < tradesPerSample; i++)
            {
                ledger.trade(i & INPUTS - 1);
            }
            heap[sample] = usedHeap();
        }
    }

    /** Includes the 4-byte reference in the array that keeps the value. */
    private static double retainedBytesPerValue(Contender contender, Size size)
    {
        System.gc();
        long before = usedHeap();
        Object[] kept = new Object[KEPT];
        BigDecimal price = new BigDecimal(size.price).setScale(size.scale);
        BigDecimal step = BigDecimal.ONE.movePointLeft(size.scale);
        Decimal256 price256 = Decimal256.of(price);
        Decimal256 step256 = Decimal256.of(step);
        for (int i = 0; i < KEPT; i++)
        {
            if (contender == Contender.BIG_DECIMAL)
            {
                price = price.add(step);
                kept[i] = price;
            }
            else
            {
                price256.add(price256, step256);
                kept[i] = new Decimal256().set(price256);
            }
        }
        System.gc();
        long after = usedHeap();
        java.lang.ref.Reference.reachabilityFence(kept);
        return (double) (after - before) / KEPT;
    }

    private static long usedHeap()
    {
        Runtime runtime = Runtime.getRuntime();
        return runtime.totalMemory() - runtime.freeMemory();
    }

    private static long gcCount()
    {
        return ManagementFactory.getGarbageCollectorMXBeans().stream()
            .mapToLong(GarbageCollectorMXBean::getCollectionCount).sum();
    }

    private static long gcMillis()
    {
        return ManagementFactory.getGarbageCollectorMXBeans().stream()
            .mapToLong(GarbageCollectorMXBean::getCollectionTime).sum();
    }
}
