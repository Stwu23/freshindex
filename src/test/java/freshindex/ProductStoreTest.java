package freshindex;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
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
            try (var files = Files.list(directory)) {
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
        Files.delete(directory.resolve("manifest"));
        assertThrows(IOException.class, this::open);
    }

    private static void awaitFlush(ProductStore store) throws InterruptedException {
        for (int i = 0; store.flushes() == 0; i++) {
            assertTrue(i < 5000, "no flush within 5 seconds");
            Thread.sleep(1);
        }
    }

    /** The end looks like an unfinished write. Going back to the older list would delete newer files. */
    @Test void refusesAnOlderManifestWithoutDeletingAnything() throws Exception {
        flushBytes = 1;
        try (var store = open()) {
            store.submit(Change.put("a", 1, "x", 1, 1)).get();
            awaitFlush(store);
        }
        Path manifest = directory.resolve("manifest");
        byte[] content = Files.readAllBytes(manifest);
        byte[] damaged = content.clone();
        damaged[damaged.length - 1] ^= 1;
        Files.write(manifest, damaged);
        assertThrows(IOException.class, this::open);
        Files.write(manifest, content);
        try (var store = open()) {
            assertEquals("x", store.get("a").title());
        }
    }

    /** The same after a merge. The oldest log still exists then, but the files on the older list are gone. */
    @Test void refusesTheManifestFromBeforeAMergeWithoutDeletingAnything() throws Exception {
        flushBytes = 1;
        int products = 0;
        try (var store = open()) {
            while (store.merges() == 0) { // a merge is installed last, so its entry ends the manifest
                long flushes = store.flushes();
                store.submit(Change.put("p" + products++, 1, "x", 1, 1)).get();
                for (int i = 0; store.flushes() == flushes || products == 4 && store.merges() == 0; i++) {
                    assertTrue(i < 5000, "no flush or merge within 5 seconds");
                    Thread.sleep(1);
                }
            }
        }
        Path manifest = directory.resolve("manifest");
        byte[] content = Files.readAllBytes(manifest);
        byte[] damaged = content.clone();
        damaged[damaged.length - 1] ^= 1;
        Files.write(manifest, damaged);
        assertThrows(IOException.class, this::open);
        Files.write(manifest, content);
        try (var store = open()) {
            for (int p = 0; p < products; p++) assertEquals("x", store.get("p" + p).title());
        }
    }

    @Test void refusesToStartWithoutItsLog() throws Exception {
        try (var store = open()) {
            store.submit(Change.put("a", 1, "x", 1, 1)).get();
        }
        Files.delete(directory.resolve("wal-000000000001"));
        assertThrows(IOException.class, this::open);
    }

    @Test void refusesADamagedEndInALogThatWasFinished() throws Exception {
        try (var store = open()) {
            store.submit(Change.put("a", 1, "x", 1, 1)).get();
        }
        Path log = directory.resolve("wal-000000000001");
        byte[] content = Files.readAllBytes(log);
        Files.write(log, java.util.Arrays.copyOf(content, content.length - 1));
        Files.createFile(directory.resolve("wal-000000000002"));
        assertTrue(assertThrows(IOException.class, this::open).getMessage().contains("finished"));
    }

    /** Nothing else happens after the write, so the finished file must wake the writer by itself. */
    @Test void installsAFlushOnAnIdleStore() throws Exception {
        for (int i = 0; i < 300; i++)
            try (var store = new ProductStore(new SimulatedStorage(Integer.MAX_VALUE, true, new Random(i)),
                    ProductStore.Durability.SYNC, 1)) {
                store.submit(Change.put("a", 1, "x", 1, 1)).get();
                awaitFlush(store);
            }
    }

    @Test void deletesReplacedFilesOnceNoSearchUsesThem() throws Exception {
        flushBytes = 2000;
        try (var store = open()) {
            Snapshot old = null;
            for (int v = 1; v <= 3000; v++) {
                store.submit(Change.put("p" + v % 50, v, "common", v, 1)).get();
                if (old == null && store.merges() > 2) old = store.snapshot();
            }
            assertTrue(old != null && store.merges() > 5);
            assertEquals(50, Searcher.search(old, new Searcher.Query("common", 100, null, false)).size());
            for (Segment s : old.files) assertTrue(Files.exists(directory.resolve(s.name)), "still in use");
            old.close();
            assertFalse(old.tryRetain());
            for (int i = 0; ; i++) { // background work may still be finishing
                try (Snapshot now = store.snapshot(); var files = Files.list(directory)) {
                    var onDisk = files.map(f -> f.getFileName().toString()).filter(f -> f.startsWith("seg")).sorted().toList();
                    if (onDisk.equals(now.files.stream().map(s -> s.name).sorted().toList())) break;
                    assertTrue(i < 5000, "leftover files: " + onDisk);
                }
                Thread.sleep(1);
            }
        }
    }

    @Test void refusesADamagedSegmentFile() throws Exception {
        flushBytes = 1;
        try (var store = open()) {
            store.submit(Change.put("a", 1, "x", 1, 1)).get();
            awaitFlush(store);
        }
        Path file;
        try (var files = Files.list(directory)) {
            file = files.filter(f -> f.getFileName().toString().startsWith("seg")).findFirst().orElseThrow();
        }
        byte[] content = Files.readAllBytes(file);
        content[3] ^= 1;
        Files.write(file, content);
        assertTrue(assertThrows(IOException.class, this::open).getMessage().contains("corrupt"));
        content[3] ^= 1;
        Files.write(file, content);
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
        int failed = 0;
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
            for (var reply : replies) {
                try {
                    reply.get(5, TimeUnit.SECONDS);
                } catch (ExecutionException e) {
                    failed++;
                }
            }
            assertEquals(1600, replies.size());
        }
        // Not in every round: the disk can also fail in the background, after the last write was confirmed.
        assertTrue(failed > 0);
    }
}
