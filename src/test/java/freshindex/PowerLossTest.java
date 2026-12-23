package freshindex;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class PowerLossTest {
    private static final int TRIALS = 1000;
    private static final int PRODUCTS = 20;
    /** Before the next stop. Enough for several flushes and merges, which start every 3,000 bytes. */
    private static final int MAX_OPERATIONS = 150;

    private record Outcome(int lost, int damagedTails, int acknowledged, long flushes, long merges) {}

    @Test void acknowledgedWritesSurvivePowerLoss() throws Exception {
        Outcome outcome = run(true);
        assertEquals(0, outcome.lost);
        assertTrue(outcome.acknowledged > TRIALS, "acknowledged " + outcome.acknowledged);
        assertTrue(outcome.merges > TRIALS / 2, "merges " + outcome.merges);
        System.out.println(outcome);
        assertTrue(outcome.damagedTails > TRIALS / 10, "damaged tails " + outcome.damagedTails);
    }

    /** If this fails, the test above proves nothing. */
    @Test void theTestNoticesADiskThatDoesNotSync() throws Exception {
        assertTrue(run(false).lost > 0);
    }

    private static Outcome run(boolean syncWorks) throws Exception {
        int lost = 0, damaged = 0, acknowledged = 0;
        long flushes = 0, merges = 0;
        for (int seed = 0; seed < TRIALS; seed++) {
            var random = new Random(seed);
            // The highest version of each product that anyone was promised or could read.
            long[] seen = new long[PRODUCTS];
            long version = 0;
            var disk = new SimulatedStorage(random.nextInt(MAX_OPERATIONS), syncWorks, random);
            for (int restart = 0; restart < 6; restart++) {
                ProductStore store = null;
                try {
                    store = new ProductStore(disk, ProductStore.Durability.SYNC, 3000);
                } catch (IOException e) {
                    if (!e.toString().contains("power")) {
                        // Refusing to start is right only if the disk broke its promise: a loss we noticed.
                        if (syncWorks) throw e;
                        lost++;
                        break;
                    }
                }
                if (store != null) {
                    if (store.recovery().discardedBytes() > 0) damaged++;
                    var live = new HashSet<Change>();
                    for (int p = 0; p < PRODUCTS; p++) {
                        Change found = store.get(String.valueOf(p));
                        long foundVersion = found == null ? 0 : found.version();
                        if (foundVersion < seen[p]) lost++;
                        if (found != null) assertEquals(change(p, foundVersion), found);
                        seen[p] = foundVersion;
                        if (found != null && !found.deleted()) live.add(found);
                    }
                    var searched = new HashSet<Change>();
                    for (var hit : store.search(new Searcher.Query("title", 100, null, false)))
                        assertTrue(searched.add(hit.product()), "found twice");
                    assertEquals(live, searched);
                    var sent = new ArrayList<Change>();
                    var replies = new ArrayList<CompletableFuture<ProductStore.Result>>();
                    // Sometimes stop at once, before a new write could sync what recovery left behind.
                    int limit = random.nextInt(3) == 0 ? 0 : 2000;
                    while (store.failure() == null && sent.size() < limit) {
                        Change change = change(random.nextInt(PRODUCTS), ++version);
                        sent.add(change);
                        replies.add(store.submit(change));
                        if (random.nextInt(8) == 0) replies.getLast().exceptionally(e -> null).join();
                    }
                    store.close();
                    flushes += store.flushes();
                    merges += store.merges();
                    for (int i = 0; i < sent.size(); i++) {
                        if (replies.get(i).isCompletedExceptionally()) continue;
                        acknowledged++;
                        int product = Integer.parseInt(sent.get(i).id());
                        seen[product] = Math.max(seen[product], replies.get(i).join().version());
                    }
                }
                int operations = restart == 4 ? Integer.MAX_VALUE : random.nextInt(MAX_OPERATIONS);
                if (random.nextBoolean()) disk.restartProcess(operations);
                else disk = disk.afterPowerLoss(operations);
            }
        }
        return new Outcome(lost, damaged, acknowledged, flushes, merges);
    }

    private static Change change(int product, long version) {
        String id = String.valueOf(product);
        return version % 10 == 0 ? Change.delete(id, version)
                : Change.put(id, version, "title " + version + "x".repeat((int) (version % 700)), version * 3, (int) (version % 50));
    }
}
