package freshindex;

import java.text.Normalizer;
import java.util.function.Consumer;

/** Splits text into lower-case runs of letters and digits. Products and queries must use the same rules. */
final class Analyzer {
    private Analyzer() {}

    static void tokens(String text, Consumer<String> out) {
        String s = Normalizer.normalize(text, Normalizer.Form.NFKC);
        var token = new StringBuilder();
        for (int i = 0; i < s.length(); ) {
            int c = s.codePointAt(i);
            i += Character.charCount(c);
            if (Character.isLetterOrDigit(c)) {
                token.appendCodePoint(Character.toLowerCase(c));
            } else if (c == '\'' || c == '\u2019') {
                // "men's" becomes "men", and "o'neill" becomes "oneill".
                boolean possessive = i < s.length() && (s.charAt(i) | 0x20) == 's'
                        && (i + 1 == s.length() || !Character.isLetterOrDigit(s.codePointAt(i + 1)));
                if (possessive) i++;
            } else if (!token.isEmpty()) {
                out.accept(stem(token.toString()));
                token.setLength(0);
            }
        }
        if (!token.isEmpty()) out.accept(stem(token.toString()));
    }

    /**
     * Removes common English plurals. Compared with no rule and with Harman's "S" stemmer on 2,000
     * training queries (results/quality/dev-*.json); this one, which also handles "shoes",
     * "dresses" and "boxes", ranked best.
     */
    static String stem(String t) {
        int n = t.length();
        if (n < 4 || t.charAt(n - 1) != 's' || t.endsWith("us") || t.endsWith("ss")) return t;
        if (t.endsWith("ies") && !t.endsWith("eies") && !t.endsWith("aies"))
            return t.substring(0, n - 3) + "y";
        if (t.endsWith("sses") || t.endsWith("shes") || t.endsWith("ches") || t.endsWith("xes") || t.endsWith("zzes"))
            return t.substring(0, n - 2);
        return t.substring(0, n - 1);
    }
}
