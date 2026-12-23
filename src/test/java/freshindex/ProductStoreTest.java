package freshindex;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProductStoreTest {
    @TempDir Path directory;

    private long flushBytes = ProductStore.DEFAULT_FLUSH_BYTES;

    private ProductStore open() throws Exception {
        return new ProductStore(Storage.open(directory), ProductStore.Durability.SYNC, flushBytes);
    }

    @Test void ignoresOldAndRepeatedVersions() throws Exception {
        try (var store = open()) {
            assertEquals(new ProductStore.Result(true, 5), store.submit(Change.put("a", 5, "new", 100, 1)).get());
            assertEquals(new ProductStore.Result(false, 5), store.submit(Change.put("a", 4, "old", 90, 1)).get());
            assertEquals(new ProductStore.Result(false, 5), store.submit(Change.put("a", 5, "again", 90, 1)).get());
            assertEquals("new", store.get("a").title());
        }
    }

    @Test void aLateUpdateCannotBringBackADeletedProductEvenAfterARestart() throws Exception {
        try (var store = open()) {
            store.submit(Change.put("a", 1, "x", 1, 1)).get();
            store.submit(Change.delete("a", 3)).get();
        }
        try (var store = open()) {
            assertEquals(new ProductStore.Result(false, 3), store.submit(Change.put("a", 2, "late", 1, 1)).get());
            assertTrue(store.get("a").deleted());
        }
    }

    @Test void aChangeIsNeitherVisibleNorConfirmedUntilItIsSynced() throws Exception {
        var syncStarted = new CountDownLatch(1);
        var allowSync = new CountDownLatch(1);
        var disk = new SimulatedStorage(Integer.MAX_VALUE, true, new Random(0)) {
            volatile boolean slow;

            @Override void beforeSync() throws IOException {
                if (slow) {
                    syncStarted.countDown();
                    try {
                        allowSync.await();
                    } catch (InterruptedException e) {
                        throw new IOException(e);
                    }
                }
            }
        };
        try (var store = new ProductStore(disk, ProductStore.Durability.SYNC, flushBytes)) {
            store.submit(Change.put("a", 1, "old", 1, 1)).get();
            disk.slow = true;
            var reply = store.submit(Change.put("a", 2, "new", 2, 2));
            assertTrue(syncStarted.await(5, TimeUnit.SECONDS));
            try {
                assertEquals("old", store.get("a").title());
                assertFalse(reply.isDone());
            } finally {
                allowSync.countDown();
            }
            reply.get(5, TimeUnit.SECONDS);
            assertEquals("new", store.get("a").title());
        }
    }

    @Test void anyArrivalOrderGivesTheSameResult() throws Exception {
        var changes = new ArrayList<Change>();
        for (int v = 1; v <= 200; v++) changes.add(Change.put("p" + v % 7, v, "t" + v, v, v));
        changes.addAll(List.copyOf(changes)); // every change is delivered twice
        Collections.shuffle(changes, new Random(1));
        try (var store = open()) {
            CompletableFuture.allOf(changes.stream().map(store::submit).toArray(CompletableFuture[]::new)).get();
        }
        try (var store = open()) {
            for (int p = 0; p < 7; p++) {
                int newest = 200 - (200 - p) % 7;
                assertEquals(Change.put("p" + p, newest, "t" + newest, newest, newest), store.get("p" + p));
            }
        }
    }

    /** Updates, deletes, flushes, merges and restarts must leave exactly the newest version of each product. */
    @Test void filesAndMergesKeepExactlyTheNewestVersions() throws Exception {
        flushBytes = 4000;
        var random = new Random(3);
        var expected = new TreeMap<String, Change>();
        long version = 0, merges = 0;
        for (int restart = 0; restart < 5; restart++) {
            try (var store = open()) {
                var replies = new ArrayList<CompletableFuture<?>>();
                for (int i = 0; i < 4000; i++) {
                    String id = "p" + random.nextInt(500);
                    Change c = ++version % 9 == 0 ? Change.delete(id, version)
                            : Change.put(id, version, "common word" + version % 13, version, (int) (version % 3));
                    expected.put(id, c);
                    replies.add(store.submit(c));
                    if (i % 50 == 0) replies.getLast().get();
                }
                CompletableFuture.allOf(replies.toArray(CompletableFuture[]::new)).get();
                check(store, expected);
                merges += store.stats().merges();
            }
        }
        assertTrue(merges > 5, "merges " + merges);
        try (var store = open()) {
            check(store, expected);
            assertTrue(store.recovery().files() > 0);
            // Only listed files may be left, and only the logs that are not in segments yet.
            try (var files = java.nio.file.Files.list(directory)) {
                long count = files.count();
                assertTrue(count <= store.recovery().files() + 5, "files left: " + count);
            }
        }
    }

    private static void check(ProductStore store, TreeMap<String, Change> expected) {
        for (var e : expected.entrySet()) assertEquals(e.getValue(), store.get(e.getKey()));
        var found = new TreeMap<String, Change>();
        for (var hit : store.search(new Searcher.Query("common", 1000, null, false)))
            assertEquals(null, found.put(hit.product().id(), hit.product()));
        var live = new TreeMap<>(expected);
        live.values().removeIf(Change::deleted);
        assertEquals(live, found);
        live.values().removeIf(c -> c.stock() == 0 || c.priceCents() > 15_000);
        assertEquals(live.keySet(), new java.util.TreeSet<>(store.search(new Searcher.Query("common", 1000, 15_000L, true))
                .stream().map(h -> h.product().id()).toList()));
    }

    @Test void refusesADirectoryWhoseManifestIsGone() throws Exception {
        try (var store = open()) {
            store.submit(Change.put("a", 1, "x", 1, 1)).get();
        }
        java.nio.file.Files.delete(directory.resolve("manifest"));
        assertThrows(IOException.class, this::open);
    }

    @Test void refusesADamagedSegmentFile() throws Exception {
        flushBytes = 1;
        try (var store = open()) {
            store.submit(Change.put("a", 1, "x", 1, 1)).get();
            while (store.stats().flushes() == 0) Thread.sleep(1);
        }
        Path file;
        try (var files = java.nio.file.Files.list(directory)) {
            file = files.filter(f -> f.getFileName().toString().startsWith("seg")).findFirst().orElseThrow();
        }
        byte[] content = java.nio.file.Files.readAllBytes(file);
        content[3] ^= 1;
        java.nio.file.Files.write(file, content);
        assertTrue(assertThrows(IOException.class, this::open).getMessage().contains("corrupt"));
        content[3] ^= 1;
        java.nio.file.Files.write(file, content);
        try (var store = open()) { // the failed start must have released the directory
            assertEquals("x", store.get("a").title());
        }
    }

    @Test void keepsAllTextExactly() throws Exception {
        var change = Change.put("商品/1", 1, "café ☕ 😀 \u0000 " + "长".repeat(70_000), Long.MAX_VALUE, Integer.MAX_VALUE);
        try (var store = open()) {
            store.submit(change).get();
        }
        try (var store = open()) {
            assertEquals(change, store.get("商品/1"));
        }
        assertThrows(IllegalArgumentException.class, () -> Change.put("a", 1, "\ud800", 1, 1));
    }

    @Test void everyWaitingCallerGetsAnAnswerWhenTheDiskFails() throws Exception {
        for (int seed = 0; seed < 50; seed++) {
            var store = new ProductStore(new SimulatedStorage(12 + seed, true, new Random(seed)), ProductStore.Durability.SYNC, 2000);
            var replies = Collections.synchronizedList(new ArrayList<CompletableFuture<ProductStore.Result>>());
            var threads = new ArrayList<Thread>();
            for (int t = 0; t < 8; t++) {
                String id = "p" + t;
                threads.add(Thread.startVirtualThread(() -> {
                    for (int v = 1; v <= 200; v++) replies.add(store.submit(Change.put(id, v, "t", 1, 1)));
                }));
            }
            for (Thread t : threads) t.join();
            store.close();
            int failed = 0;
            for (var reply : replies) {
                try {
                    reply.get(5, TimeUnit.SECONDS);
                } catch (ExecutionException e) {
                    failed++;
                }
            }
            assertEquals(1600, replies.size());
            assertTrue(failed > 0 || store.failure() == null);
        }
    }
}
