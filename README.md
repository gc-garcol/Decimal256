# Decimal256

A mutable 256-bit decimal that does not allocate on the hot path. Each operation writes its result into the object
it is called on, so reused objects produce no garbage for the GC.

```java
Decimal256 notional = new Decimal256();   // create once, reuse forever
notional.multiply(price, qty, 18, RoundingMode.HALF_EVEN);
total.add(total, notional);               // total += notional
```

Benchmark results against `BigDecimal` are in [`index.html`](index.html). Open it in a browser.

## Requirements

- JDK 25
- Maven 3.9 or later

## Running the tests

```
mvn test
```

The tests fuzz every operation and compare the results with `BigDecimal`. A separate test checks that the hot path
allocates exactly 0 bytes. The whole suite takes about 25 seconds.

## Benchmarks

There are two kinds of benchmark. Both live in `src/test/java/gc/garcol/bench`.

### 1. Heap and GC scenario

Answers "does the heap grow?": runs 20 million trades of 6 operations each, and measures allocation, GC count and
heap usage over time.

```
mvn test-compile exec:exec@heap
```

- Takes about 1 minute.
- Compares three approaches: `BigDecimal`, `Decimal256` with reused objects, and `Decimal256` with a new object per
  operation. Each runs in its own JVM with a fixed `-Xms256m -Xmx256m` heap and G1.
- Runs on two number sets: small numbers (scale 8) and large numbers (about 30 digits, scale 18).
- After each number set, the program checks that all three approaches reach the same balance. If they differ, it
  stops with an error.
- The heap is sampled every 5,000 trades and written to `target/heap-samples.csv`. Each line holds the number set,
  the approach, then the heap bytes in use.

Output for each approach:

| Line | Meaning |
|---|---|
| `time` | ns per trade |
| `allocated` | bytes allocated per trade, and in total |
| `GC` | GC count and total GC time |
| `heap used` | heap before the run, and at its peak |
| `over time` | heap in use at 10 evenly spaced points |
| `kept` | bytes per value when 1 million values are kept in an array |

### 2. JMH per operation

Measures time (ns/op) and allocation (B/op) for add, multiply, divide, parse and format, on both number sets.

```
mvn test-compile exec:exec@jmh
```

- Takes about 6 minutes: 2 forks, each with 4 warmup and 5 measurement iterations of 1 second.
- Close other heavy applications while it runs.
- In the output, the `gc.alloc.rate.norm` lines give the bytes allocated per operation. `≈ 10⁻⁴` means zero.

#### Running a subset

`exec:exec@jmh` always runs everything. To filter or change parameters, run JMH directly:

```
mvn -q test-compile dependency:build-classpath -Dmdep.outputFile=target/cp.txt -Dmdep.includeScope=test
CP="target/test-classes:target/classes:$(cat target/cp.txt)"

# multiply only, large numbers only
java -cp "$CP" org.openjdk.jmh.Main multiply -p size=LARGE -prof gc

# quick smoke run, less accurate
java -cp "$CP" org.openjdk.jmh.Main -f 1 -wi 1 -w 1 -i 1 -r 1 -prof gc

# write results to JSON
java -cp "$CP" org.openjdk.jmh.Main -prof gc -rf json -rff target/jmh.json
```

The first argument is a regex on benchmark names, such as `multiply`, `_Decimal256` or `parse|format`. List the
benchmarks with `-l`, and every option with `-h`.

### Running with C2 instead of Graal

On GraalVM the default JIT is Graal. Most production environments run HotSpot C2, and results can differ. To measure
with C2, set an environment variable that applies to every JVM started, child JVMs included:

```
JAVA_TOOL_OPTIONS="-XX:+UnlockExperimentalVMOptions -XX:-UseJVMCICompiler" mvn test-compile exec:exec@heap
```

### Updating `index.html`

`index.html` is a static page with results measured on 14 Dec 2026 on an Apple M4 with GraalVM CE 25.0.1. Rerunning
the benchmarks does not update it.
