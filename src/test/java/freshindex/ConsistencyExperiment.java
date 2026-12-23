package freshindex;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Searches while products are updated, saved to files and merged. Every search must list every product
 * exactly once, with title, price and stock of one version, and that version must not be older than
 * what was confirmed before the search began. The control ignores the snapshot's sequence number.
 */
final class ConsistencyExperiment {
    private static final int PRODUCTS = 100;

    record Counts(long searches, long updates, long flushes, long merges, long missing, long duplicate, long mixed, long stale,
            long wrong) {}

    private ConsistencyExperiment() {}

    static Counts run(boolean useSnapshot, long searches, int readers) throws Exception {
        Path directory = Files.createTempDirectory("freshindex-consistency-");
        var missing = new AtomicLong();
        var duplicate = new AtomicLong();
        var mixed = new AtomicLong();
        var stale = new AtomicLong();
        var wrong = new AtomicLong();
        var updates = new AtomicLong();
        var confirmed = new AtomicLongArray(PRODUCTS);
        var running = new AtomicBoolean(true);
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        Counts counts;
        try (var store = new ProductStore(Storage.open(directory), ProductStore.Durability.SYNC, 20_000)) {
            for (int p = 0; p < PRODUCTS; p++) store.submit(product(p, 1)).get();
            for (int p = 0; p < PRODUCTS; p++) confirmed.set(p, 1);
            var writers = new ArrayList<Thread>();
            for (int w = 0; w < 4; w++) {
                int first = w;
                writers.add(Thread.startVirtualThread(() -> {
                    try {
                        for (long version = 2; running.get(); version++)
                            for (int p = first; p < PRODUCTS && running.get(); p += 4) {
                                store.submit(product(p, version)).get();
                                confirmed.set(p, version);
                                updates.incrementAndGet();
                            }
                    } catch (Throwable e) {
                        failure.set(e);
                    }
                }));
            }
            var left = new AtomicLong(searches);
            var done = new AtomicLong();
            var threads = new ArrayList<Thread>();
            for (int r = 0; r < readers; r++) threads.add(Thread.ofPlatform().start(() -> {
                try {
                    var query = new Searcher.Query("product", 1000, null, false);
                    long[] before = new long[PRODUCTS];
                    while (left.getAndDecrement() > 0 || store.merges() == 0) { // a slow machine needs longer
                        done.incrementAndGet();
                        for (int p = 0; p < PRODUCTS; p++) before[p] = confirmed.get(p);
                        java.util.List<Searcher.Hit> hits;
                        try (Snapshot s = store.snapshot()) {
                            if (useSnapshot) hits = Searcher.search(s, query);
                            else try (var latest = new Snapshot(Long.MAX_VALUE, s.recent, s.frozen, s.files)) {
                                hits = Searcher.search(latest, query);
                            }
                        }
                        int[] seen = new int[PRODUCTS];
                        boolean bad = false;
                        for (var hit : hits) {
                            Change c = hit.product();
                            int p = Integer.parseInt(c.id());
                            seen[p]++;
                            if (!c.equals(product(p, c.version()))) {
                                mixed.incrementAndGet();
                                bad = true;
                            }
                            if (c.version() < before[p]) {
                                stale.incrementAndGet();
                                bad = true;
                            }
                        }
                        for (int n : seen) if (n != 1) {
                            (n == 0 ? missing : duplicate).incrementAndGet();
                            bad = true;
                        }
                        if (bad) wrong.incrementAndGet();
                    }
                } catch (Throwable e) {
                    failure.set(e);
                }
            }));
            for (Thread t : threads) t.join();
            running.set(false);
            for (Thread t : writers) t.join();
            if (failure.get() != null) throw new AssertionError(failure.get());
            counts = new Counts(done.get(), updates.get(), store.flushes(), store.merges(), missing.get(), duplicate.get(),
                    mixed.get(), stale.get(), wrong.get());
        }
        try (var files = Files.list(directory)) {
            for (Path f : files.toList()) Files.delete(f);
        }
        Files.delete(directory);
        return counts;
    }

    private static Change product(int p, long version) {
        return Change.put(String.valueOf(p), version, "product " + p + " version " + version, version * 7, (int) (version % 1000));
    }

    /** Arguments: snapshot|none, number of searches, reader threads, output file. */
    public static void main(String[] args) throws Exception {
        long start = System.nanoTime();
        Counts c = run(args[0].equals("snapshot"), Long.parseLong(args[1]), Integer.parseInt(args[2]));
        var report = new LinkedHashMap<String, Object>();
        report.put("isolation", args[0]);
        report.put("searches", c.searches);
        report.put("searches_with_any_error", c.wrong);
        report.put("products_missing", c.missing);
        report.put("products_listed_twice", c.duplicate);
        report.put("products_with_mixed_fields", c.mixed);
        report.put("products_older_than_confirmed", c.stale);
        report.put("updates_meanwhile", c.updates);
        report.put("flushes", c.flushes);
        report.put("merges", c.merges);
        report.put("products", PRODUCTS);
        report.put("reader_threads", Integer.parseInt(args[2]));
        report.put("seconds", (System.nanoTime() - start) / 1_000_000_000);
        report.put("commit", KillTest.git());
        report.put("java", System.getProperty("java.vendor") + " " + Runtime.version());
        String json = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT).writeValueAsString(report) + "\n";
        Files.createDirectories(Path.of(args[3]).toAbsolutePath().getParent());
        Files.writeString(Path.of(args[3]), json);
        System.out.print(json);
    }
}
