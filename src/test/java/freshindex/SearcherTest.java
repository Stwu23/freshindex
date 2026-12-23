package freshindex;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SearcherTest {
    /** Lucene stores title lengths up to 39 exactly, so with short titles every score must agree. */
    @Test void scoresAgreeWithLucene(@TempDir Path directory) throws Exception {
        var random = new Random(7);
        var products = new ArrayList<Change>();
        for (int i = 0; i < 20_000; i++)
            products.add(Change.put("p" + i, 1, words(random, 1 + random.nextInt(39)), 1, 1));
        try (var lucene = new LuceneIndex(directory.resolve("lucene"), LuceneIndex.sameWords(), products);
                var store = new ProductStore(Storage.open(directory.resolve("own")), ProductStore.Durability.SYNC, 300_000)) {
            CompletableFuture.allOf(products.stream().map(store::submit).toArray(CompletableFuture[]::new)).get();
            assertTrue(store.stats().files() + store.stats().memorySegments() > 1, "should cover several segments");
            for (int q = 0; q < 500; q++) {
                String query = words(random, 1 + random.nextInt(5));
                // Lucene may order equal scores differently, so compare each product's score.
                var expected = new HashMap<String, Float>();
                for (var hit : lucene.search(query, 20_000)) expected.put(hit.id(), hit.score());
                var actual = store.search(new Searcher.Query(query, 20_000, null, false));
                assertEquals(expected.size(), actual.size(), query);
                for (var hit : actual) assertEquals(expected.get(hit.product().id()), hit.score(), 1e-4, query);
                for (int i = 1; i < actual.size(); i++) assertTrue(actual.get(i - 1).score() >= actual.get(i).score());
                assertEquals(actual.subList(0, Math.min(10, actual.size())), store.search(new Searcher.Query(query, 10, null, false)));
            }
        }
    }

    /** Word number n is about n times rarer than the first, as in real text. */
    private static String words(Random random, int count) {
        var text = new StringBuilder();
        for (int i = 0; i < count; i++) text.append("w").append((int) Math.pow(2000, random.nextDouble())).append("x ");
        return text.toString();
    }

    @Test void splitsTextIntoWords() {
        assertEquals(List.of("men", "3", "5mm", "café", "battery", "dress", "glass", "bus", "shoe", "dress", "box"),
                tokens("Men's 3.5mm CAFE\u0301, batteries; dress's glass BUS shoes, dresses/boxes"));
        assertEquals(List.of(), tokens(" -- "));
    }

    private static List<String> tokens(String text) {
        var words = new ArrayList<String>();
        Analyzer.tokens(text, words::add);
        return words;
    }
}
