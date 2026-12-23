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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProductStoreTest {
    @TempDir Path directory;

    private ProductStore open() throws Exception {
        return new ProductStore(LogFile.open(directory.resolve("wal.log")), ProductStore.Durability.SYNC);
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
        var disk = new SimulatedDisk(new byte[0], Integer.MAX_VALUE, true, new Random(0)) {
            volatile boolean slow;

            @Override public void force() throws IOException {
                if (slow) {
                    syncStarted.countDown();
                    try {
                        allowSync.await();
                    } catch (InterruptedException e) {
                        throw new IOException(e);
                    }
                }
                super.force();
            }
        };
        try (var store = new ProductStore(disk, ProductStore.Durability.SYNC)) {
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
            var store = new ProductStore(new SimulatedDisk(new byte[0], 5, true, new Random(seed)), ProductStore.Durability.SYNC);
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
