package freshindex;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import java.io.IOException;
import java.nio.LongBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/** Scores how well product titles fit a query. Higher is better, and only within one query. */
interface Reranker {
    /**
     * How many of the best products by BM25 are put in a new order. Chosen on 2,000 queries that the
     * model had not seen: fewer gained less, and more gained nothing.
     */
    int DEPTH = 20;

    float[] score(String query, List<String> titles);

    /** Puts the first {@link #DEPTH} hits in the model's order. The rest keep their place. */
    default List<Searcher.Hit> rerank(String query, List<Searcher.Hit> hits) {
        record Scored(Searcher.Hit hit, float score) {}
        int n = Math.min(DEPTH, hits.size());
        if (n < 2) return hits;
        float[] scores = score(query, hits.subList(0, n).stream().map(h -> h.product().title()).toList());
        var top = new ArrayList<Scored>();
        for (int i = 0; i < n; i++) top.add(new Scored(hits.get(i), scores[i]));
        top.sort((a, b) -> Float.compare(b.score, a.score)); // stable: equal scores keep the BM25 order
        var result = new ArrayList<Searcher.Hit>(top.stream().map(Scored::hit).toList());
        result.addAll(hits.subList(n, hits.size()));
        return result;
    }

    /** Loads {@code model.int8.onnx} and {@code tokenizer.json}. Each call to score uses one processor. */
    static Reranker load(Path directory) throws IOException {
        WordPieces words = WordPieces.read(directory.resolve("tokenizer.json"));
        try {
            OrtEnvironment environment = OrtEnvironment.getEnvironment();
            try (var options = new OrtSession.SessionOptions()) {
                options.setIntraOpNumThreads(1);
                options.setInterOpNumThreads(1);
                return new Model(environment, environment.createSession(directory.resolve("model.int8.onnx").toString(), options), words);
            }
        } catch (OrtException e) {
            throw new IOException("could not load the model in " + directory, e);
        }
    }

    final class Model implements Reranker {
        private static final int MAX_LENGTH = 128, MAX_QUERY = 100;
        /** One long title makes every title in its batch as long, so batches are small and sorted by length. */
        private static final int BATCH = 10;

        private final OrtEnvironment environment;
        private final OrtSession session;
        private final WordPieces words;

        private Model(OrtEnvironment environment, OrtSession session, WordPieces words) {
            this.environment = environment;
            this.session = session;
            this.words = words;
        }

        @Override public float[] score(String query, List<String> titles) {
            int[] q = words.encode(query, MAX_QUERY);
            record Title(int position, int[] pieces) {}
            var sorted = new ArrayList<Title>();
            for (String t : titles) sorted.add(new Title(sorted.size(), words.encode(t, MAX_LENGTH - 3 - q.length)));
            sorted.sort(Comparator.comparingInt(t -> t.pieces.length));
            var result = new float[titles.size()];
            for (int from = 0; from < sorted.size(); from += BATCH) {
                var batch = sorted.subList(from, Math.min(from + BATCH, sorted.size()));
                int width = q.length + batch.getLast().pieces.length + 3;
                long[] ids = new long[batch.size() * width], mask = new long[ids.length], types = new long[ids.length];
                for (int row = 0; row < batch.size(); row++) {
                    int at = row * width;
                    ids[at++] = words.start;
                    for (int id : q) ids[at++] = id;
                    ids[at++] = words.separator;
                    int second = at;
                    for (int id : batch.get(row).pieces) ids[at++] = id;
                    ids[at++] = words.separator;
                    Arrays.fill(mask, row * width, at, 1);
                    Arrays.fill(types, second, at, 1);
                }
                long[] shape = {batch.size(), width};
                // By name: the model and the tokenizer list their inputs in different orders.
                try (var a = OnnxTensor.createTensor(environment, LongBuffer.wrap(ids), shape);
                        var b = OnnxTensor.createTensor(environment, LongBuffer.wrap(mask), shape);
                        var c = OnnxTensor.createTensor(environment, LongBuffer.wrap(types), shape);
                        var output = session.run(Map.of("input_ids", a, "attention_mask", b, "token_type_ids", c))) {
                    float[][] logits = (float[][]) output.get(0).getValue();
                    for (int row = 0; row < logits.length; row++) result[batch.get(row).position] = logits[row][0];
                } catch (OrtException e) {
                    throw new IllegalStateException("the model failed", e);
                }
            }
            return result;
        }
    }
}
