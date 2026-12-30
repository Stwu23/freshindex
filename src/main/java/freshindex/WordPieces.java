package freshindex;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Turns text into the numbers a BERT model reads: lower case, no accents, split at spaces and
 * punctuation, then each word into the longest known pieces ("unbraided" = "un" "##braided").
 *
 * <p>Unlike the reference implementation, "[SEP]" and similar in a text are plain characters, so a
 * product title cannot pretend to be the end of the input.
 */
final class WordPieces {
    private static final int MAX_WORD = 100;
    private final Map<String, Integer> vocabulary;
    private final int unknown;
    final int start, separator;

    WordPieces(Map<String, Integer> vocabulary) {
        this.vocabulary = Map.copyOf(vocabulary);
        unknown = special("[UNK]");
        start = special("[CLS]");
        separator = special("[SEP]");
    }

    /** Reads a tokenizer.json in the format of Hugging Face's tokenizers. */
    static WordPieces read(Path file) throws IOException {
        JsonNode model = new ObjectMapper().readTree(file.toFile()).path("model");
        if (!model.path("type").asText().equals("WordPiece")) throw new IOException(file + " is not a WordPiece tokenizer");
        var vocabulary = new HashMap<String, Integer>();
        model.path("vocab").properties().forEach(e -> vocabulary.put(e.getKey(), e.getValue().asInt()));
        return new WordPieces(vocabulary);
    }

    private int special(String token) {
        Integer id = vocabulary.get(token);
        if (id == null) throw new IllegalArgumentException("the vocabulary has no " + token);
        return id;
    }

    /** At most {@code limit} pieces, without start and end markers. */
    int[] encode(String text, int limit) {
        var result = new int[limit];
        int size = 0;
        String s = normalize(text);
        for (int i = 0; i < s.length() && size < limit; ) {
            int c = s.codePointAt(i);
            int end = i + Character.charCount(c);
            if (c == ' ') {
                i = end;
                continue;
            }
            if (!isPunctuation(c))
                for (int next; end < s.length() && (next = s.codePointAt(end)) != ' ' && !isPunctuation(next); )
                    end += Character.charCount(next);
            size = addWord(s.substring(i, end), result, size);
            i = end;
        }
        return Arrays.copyOf(result, size);
    }

    private int addWord(String word, int[] result, int size) {
        int first = size;
        if (word.codePointCount(0, word.length()) <= MAX_WORD)
            for (int from = 0; ; ) {
                int to = word.length();
                Integer id = null;
                for (; to > from; to = word.offsetByCodePoints(to, -1))
                    if ((id = vocabulary.get(from == 0 ? word.substring(0, to) : "##" + word.substring(from, to))) != null) break;
                if (id == null) break; // one unknown part makes the whole word unknown
                // Keep matching past the limit: a later part can still make the word unknown.
                if (size < result.length) result[size] = id;
                size++;
                from = to;
                if (from == word.length()) return Math.min(size, result.length);
            }
        result[first] = unknown;
        return first + 1;
    }

    /** Every kind of space becomes ' ', and Chinese characters become words of their own. */
    private static String normalize(String text) {
        var clean = new StringBuilder();
        text.codePoints().forEach(c -> {
            if (c == '\t' || c == '\n' || c == '\r' || Character.isSpaceChar(c)) clean.append(' ');
            else if (c == 0xFFFD || isControl(c)) { /* dropped */ }
            else if (isChinese(c)) clean.append(' ').appendCodePoint(c).append(' ');
            else clean.appendCodePoint(c);
        });
        var result = new StringBuilder();
        Normalizer.normalize(clean, Normalizer.Form.NFD).codePoints().forEach(c -> {
            if (Character.getType(c) == Character.NON_SPACING_MARK) return;
            if (c < 128) result.append((char) (c >= 'A' && c <= 'Z' ? c + 32 : c));
            else result.append(Character.toString(c).toLowerCase(java.util.Locale.ROOT));
        });
        return result.toString();
    }

    private static boolean isControl(int c) {
        return switch (Character.getType(c)) {
            case Character.CONTROL, Character.FORMAT, Character.PRIVATE_USE, Character.SURROGATE -> true;
            default -> false;
        };
    }

    private static boolean isPunctuation(int c) {
        if (c < 128) return c > ' ' && !Character.isLetterOrDigit(c) && c != 127;
        return switch (Character.getType(c)) {
            case Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION, Character.END_PUNCTUATION,
                    Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION, Character.OTHER_PUNCTUATION -> true;
            default -> false;
        };
    }

    private static boolean isChinese(int c) {
        return c >= 0x4E00 && c <= 0x9FFF || c >= 0x3400 && c <= 0x4DBF || c >= 0x20000 && c <= 0x2A6DF
                || c >= 0x2A700 && c <= 0x2B73F || c >= 0x2B740 && c <= 0x2B81F || c >= 0x2B920 && c <= 0x2CEAF
                || c >= 0xF900 && c <= 0xFAFF || c >= 0x2F800 && c <= 0x2FA1F;
    }
}
