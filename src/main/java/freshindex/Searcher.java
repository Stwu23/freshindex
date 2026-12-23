package freshindex;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.PriorityQueue;

/** Ranks products by BM25 over the title: rare words count more, long titles count less. */
final class Searcher {
    private static final float K1 = 1.2f, B = 0.75f;
    private static final int WINDOW = 4096;

    /** Null {@code maxPriceCents} means no limit. */
    record Query(String text, int limit, Long maxPriceCents, boolean inStockOnly) {}

    record Hit(Change product, float score) {}

    private record Candidate(Segment segment, int doc, float score) {}

    private Searcher() {}

    static List<Hit> search(Snapshot snapshot, Query query) {
        var terms = new ArrayList<byte[]>();
        Analyzer.tokens(query.text, t -> terms.add(t.getBytes(StandardCharsets.UTF_8)));
        if (terms.isEmpty() || query.limit <= 0) return List.of();

        // Like Lucene, the statistics include replaced versions until a merge removes them.
        long titles = 0, words = 0;
        for (Segment s : snapshot.all) {
            titles += s.titles;
            words += s.words;
        }
        var postings = new Segment.PostingsReader[snapshot.all.size()][terms.size()];
        long[] found = new long[terms.size()];
        for (int s = 0; s < postings.length; s++)
            for (int t = 0; t < found.length; t++) {
                postings[s][t] = snapshot.all.get(s).postings(terms.get(t));
                if (postings[s][t] != null) found[t] += postings[s][t].count;
            }
        float[] weights = new float[terms.size()];
        for (int t = 0; t < found.length; t++) weights[t] = (float) Math.log(1 + (titles - found[t] + 0.5) / (found[t] + 0.5));

        // The worst candidate is at the head. Equal scores are ordered by id, so that the result does
        // not depend on how products are spread over segments.
        var best = new PriorityQueue<Candidate>((a, b) -> a.score != b.score ? Float.compare(a.score, b.score)
                : Segment.compareIds(new Segment.Position(b.segment, b.doc), new Segment.Position(a.segment, a.doc)));
        float averageLength = (float) words / Math.max(1, titles);
        for (int s = 0; s < postings.length; s++)
            scan(snapshot.all.get(s), snapshot.sequence, postings[s], weights, averageLength, query, best);

        var hits = new Hit[best.size()];
        for (int i = hits.length - 1; i >= 0; i--) {
            Candidate c = best.remove();
            hits[i] = new Hit(c.segment.change(c.doc), c.score);
        }
        return List.of(hits);
    }

    /** Adds up scores for a few thousand products at a time, which fits in the processor's cache. */
    private static void scan(Segment segment, long sequence, Segment.PostingsReader[] postings, float[] weights,
            float averageLength, Query query, PriorityQueue<Candidate> best) {
        int next = Integer.MAX_VALUE;
        for (var p : postings) if (p != null) {
            p.next();
            next = Math.min(next, p.doc);
        }
        float[] scores = new float[Math.min(WINDOW, segment.docs)];
        while (next != Integer.MAX_VALUE) {
            int start = next;
            int end = Math.min(segment.docs, start + scores.length);
            next = Integer.MAX_VALUE;
            for (int t = 0; t < postings.length; t++) {
                var p = postings[t];
                if (p == null) continue;
                for (; p.doc < end; p.next()) {
                    float norm = K1 * (1 - B + B * segment.length(p.doc) / averageLength);
                    scores[p.doc - start] += weights[t] * p.frequency / (p.frequency + norm);
                }
                next = Math.min(next, p.doc);
            }
            for (int doc = start; doc < end; doc++) {
                float score = scores[doc - start];
                if (score == 0 || best.size() == query.limit && score < best.peek().score) continue;
                if (!segment.isLive(doc, sequence)) continue;
                if (query.inStockOnly && segment.stock(doc) <= 0) continue;
                if (query.maxPriceCents != null && segment.priceCents(doc) > query.maxPriceCents) continue;
                best.add(new Candidate(segment, doc, score));
                if (best.size() > query.limit) best.remove();
            }
            Arrays.fill(scores, 0);
        }
    }
}
