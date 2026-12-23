package freshindex;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class PowerLossTest {
    private static final int TRIALS = 1000;
    private static final int PRODUCTS = 20;

    private record Outcome(int lost, int damagedTails, int acknowledged) {}

    @Test void acknowledgedWritesSurvivePowerLoss() throws Exception {
        Outcome outcome = run(true);
        assertEquals(0, outcome.lost);
        assertTrue(outcome.acknowledged > TRIALS, "acknowledged " + outcome.acknowledged);
        assertTrue(outcome.damagedTails > TRIALS / 10, "damaged tails " + outcome.damagedTails);
    }

    /** If this fails, the test above proves nothing. */
    @Test void theTestNoticesADiskThatDoesNotSync() throws Exception {
        assertTrue(run(false).lost > 0);
    }

    private static Outcome run(boolean syncWorks) throws Exception {
        int lost = 0, damaged = 0, acknowledged = 0;
        for (int seed = 0; seed < TRIALS; seed++) {
            var random = new Random(seed);
            byte[] disk = {};
            long[] highestAcknowledged = new long[PRODUCTS];
            long version = 0;
            // Several power losses on the same data, some of them during recovery.
            for (int restart = 0; restart < 4; restart++) {
                var file = new SimulatedDisk(disk, random.nextInt(30), syncWorks, random);
                try {
                    var store = new ProductStore(file, ProductStore.Durability.SYNC);
                    var sent = new ArrayList<Change>();
                    var replies = new ArrayList<CompletableFuture<ProductStore.Result>>();
                    while (store.failure() == null && sent.size() < 2000) {
                        Change change = change(random.nextInt(PRODUCTS), ++version);
                        sent.add(change);
                        replies.add(store.submit(change));
                        if (random.nextInt(8) == 0) replies.getLast().exceptionally(e -> null).join();
                    }
                    store.close();
                    for (int i = 0; i < sent.size(); i++) {
                        if (replies.get(i).isCompletedExceptionally()) continue;
                        acknowledged++;
                        int product = Integer.parseInt(sent.get(i).id());
                        highestAcknowledged[product] = Math.max(highestAcknowledged[product], replies.get(i).join().version());
                    }
                } catch (IOException powerLostDuringRecovery) {
                    // Nothing new was acknowledged.
                }
                disk = file.contentAfterPowerLoss();
                ProductStore check;
                try {
                    check = new ProductStore(new SimulatedDisk(disk, Integer.MAX_VALUE, true, random), ProductStore.Durability.SYNC);
                } catch (IOException e) {
                    // Refusing to start is right only if the disk broke its promise. Then it is a loss we noticed.
                    if (syncWorks) throw e;
                    lost++;
                    break;
                }
                if (check.recovery().discardedBytes() > 0) damaged++;
                for (int p = 0; p < PRODUCTS; p++) {
                    Change found = check.get(String.valueOf(p));
                    long foundVersion = found == null ? 0 : found.version();
                    if (foundVersion < highestAcknowledged[p]) lost++;
                    if (found != null) assertEquals(change(p, foundVersion), found);
                    highestAcknowledged[p] = foundVersion;
                }
                check.close();
            }
        }
        return new Outcome(lost, damaged, acknowledged);
    }

    private static Change change(int product, long version) {
        String id = String.valueOf(product);
        return version % 10 == 0 ? Change.delete(id, version)
                : Change.put(id, version, "title " + version + "x".repeat((int) (version % 700)), version * 3, (int) (version % 50));
    }
}
