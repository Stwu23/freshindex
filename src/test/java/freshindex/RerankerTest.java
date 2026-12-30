package freshindex;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.Test;

class RerankerTest {
    private static final List<String> VOCABULARY = List.of("[UNK]", "[CLS]", "[SEP]", "un", "##braided", "cable", "##s", "usb", "-", "c",
            "cafe", "茶", "[", "sep", "]", "a");

    private static String pieces(String text, int limit) {
        var ids = new HashMap<String, Integer>();
        for (String word : VOCABULARY) ids.put(word, ids.size());
        var found = new StringBuilder();
        for (int id : new WordPieces(ids).encode(text, limit)) found.append(VOCABULARY.get(id)).append(' ');
        return found.toString().strip();
    }

    @Test void splitsLikeBert() {
        assertEquals("un ##braided cable ##s", pieces("Unbraided  CABLES", 9));
        assertEquals("usb - c", pieces("USB-C", 9));
        assertEquals("cafe cafe", pieces("Café\u00a0cafe\u0301", 9));
        assertEquals("茶 茶 a", pieces("茶茶a", 9));
        assertEquals("[UNK] cable", pieces("unbraidedx cable", 9)); // one unknown part, so the whole word
        assertEquals("[UNK] a", pieces("a".repeat(101) + " a", 9));
        assertEquals("cable cable", pieces("ca\u0000ble\tca\u200bble", 9));
        assertEquals("", pieces(" \n", 9));
        assertEquals("un ##braided", pieces("unbraided cable", 2));
        assertEquals("un", pieces("unbraided", 1));
        assertEquals("[UNK]", pieces("unbraidedx", 1));
    }

    @Test void aTitleCannotContainAMarker() {
        assertEquals("a [ sep ] a", pieces("a [SEP] a", 9));
    }

    /** Needs the released model in data/model. The expected scores are the ones published with it. */
    @Test void scoresLikeThePublishedModel() throws Exception {
        Path model = Path.of("data/model");
        assumeTrue(Files.exists(model.resolve("model.int8.onnx")), "no model in data/model");
        Reranker reranker = Reranker.load(model);
        // In both orders, because titles are sorted by length inside.
        assertArrayEquals(new float[] {-1.2659f, -2.9933f}, reranker.score("green tea", List.of("Organic Green Tea, 20 bags", "USB-C charging cable")), 0.02f);
        assertArrayEquals(new float[] {-2.9933f, -1.2659f}, reranker.score("green tea", List.of("USB-C charging cable", "Organic Green Tea, 20 bags")), 0.02f);
        assertEquals(25, reranker.score("tea ".repeat(300), java.util.Collections.nCopies(25, "tea ".repeat(300))).length);
    }
}
