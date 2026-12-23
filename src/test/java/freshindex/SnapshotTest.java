package freshindex;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class SnapshotTest {
    @Test void searchesNeverSeeAMixtureOfVersions() throws Exception {
        var counts = ConsistencyExperiment.run(true, 20_000, 4);
        assertEquals(0, counts.wrong());
        assertTrue(counts.updates() > 1000 && counts.merges() > 0, counts.toString());
    }

    /** If this fails, the test above proves nothing. */
    @Test void theTestNoticesSearchesWithoutASnapshot() throws Exception {
        assertTrue(ConsistencyExperiment.run(false, 20_000, 4).wrong() > 0);
    }
}
