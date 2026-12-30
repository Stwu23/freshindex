package freshindex;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.IntStream;
import org.apache.lucene.analysis.en.EnglishAnalyzer;
import org.apache.lucene.analysis.standard.StandardAnalyzer;

/**
 * Compares search quality with Lucene on all English ESCI products. Products without a judgment count
 * as irrelevant, so the numbers are too low in absolute terms and only useful for comparison.
 *
 * <p>Arguments: folder with the exported files, dev|heldout|test, output file, and
 * optionally the folder of a ranking model.
 */
final class QualityExperiment {
    private static final int DEPTH = 100;
    private static final int TIMED_QUERIES = 1000;

    private record Judged(String id, String text, Map<String, Double> gains) {}

    private interface Engine {
        List<String> search(String query, int limit) throws IOException;
    }

    private QualityExperiment() {}

    public static void main(String[] args) throws Exception {
        Path data = Path.of(args[0]);
        var products = new ArrayList<Change>();
        for (String line : Files.readAllLines(data.resolve("products.tsv"))) {
            String[] f = line.split("\t", 2);
            int simulated = f[0].hashCode() >>> 1; // ESCI has no price or stock
            products.add(Change.put(f[0], 1, f[1], 100 + simulated % 20_000, simulated % 50));
        }
        var queries = queries(data, args[1]);
        Path work = Files.createTempDirectory("freshindex-quality-");
        var report = new LinkedHashMap<String, Object>();
        report.put("split", args[1]);
        report.put("queries", queries.size());
        report.put("products", products.size());

        // Each engine answers every query, then a fixed sample again on one thread for timing.
        var scores = new LinkedHashMap<String, double[]>();
        Path own = work.resolve("own");
        long start = System.nanoTime();
        try (var store = new ProductStore(Storage.open(own), ProductStore.Durability.SYNC, ProductStore.DEFAULT_FLUSH_BYTES)) {
            ArrayList<java.util.concurrent.CompletableFuture<?>> replies = new ArrayList<>();
            for (Change c : products) replies.add(store.submit(c));
            for (var r : replies) r.get();
            report.put("load_seconds", seconds(start));
        }
        start = System.nanoTime();
        try (var store = new ProductStore(Storage.open(own), ProductStore.Durability.SYNC, ProductStore.DEFAULT_FLUSH_BYTES)) {
            report.put("restart_seconds", seconds(start));
            report.put("after_restart", store.stats());
            if (store.stats().products() != products.size()) throw new AssertionError("products lost");
            measure("freshindex", (q, n) -> store.search(new Searcher.Query(q, n, null, false)).stream()
                    .map(h -> h.product().id()).toList(), queries, data.resolve(args[1] + "-freshindex.run"), scores, report);
            if (args.length > 3) {
                Reranker reranker = Reranker.load(Path.of(args[3]));
                // The same steps as in Server, so the top 10 needs the best 20.
                measure("freshindex_reranked", (q, n) -> reranker.rerank(q, store.search(new Searcher.Query(q,
                        Math.max(n, Reranker.DEPTH), null, false))).stream().limit(n).map(h -> h.product().id()).toList(),
                        queries, data.resolve(args[1] + "-reranked.run"), scores, report);
                report.put("reranked_minus_freshindex", difference(scores.get("freshindex_reranked"), scores.get("freshindex")));
            }
        }
        var analyzers = new LinkedHashMap<String, org.apache.lucene.analysis.Analyzer>();
        analyzers.put("lucene_same_words", LuceneIndex.sameWords());
        analyzers.put("lucene_standard", new StandardAnalyzer());
        analyzers.put("lucene_english", new EnglishAnalyzer());
        for (var a : analyzers.entrySet())
            try (var lucene = new LuceneIndex(work.resolve(a.getKey()), a.getValue(), products)) {
                measure(a.getKey(), (q, n) -> lucene.search(q, n).stream().map(LuceneIndex.Hit::id).toList(), queries,
                        data.resolve(args[1] + "-" + a.getKey() + ".run"), scores, report);
            }
        var differences = new LinkedHashMap<String, Object>();
        for (String other : analyzers.keySet()) differences.put("minus_" + other, difference(scores.get("freshindex"), scores.get(other)));
        report.put("freshindex_ndcg10_difference", differences);
        report.put("commit", KillTest.git());
        report.put("java", System.getProperty("java.vendor") + " " + Runtime.version());
        report.put("lucene", org.apache.lucene.util.Version.LATEST.toString());
        String json = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT).writeValueAsString(report) + "\n";
        Files.createDirectories(Path.of(args[2]).toAbsolutePath().getParent());
        Files.writeString(Path.of(args[2]), json);
        System.out.print(json);
        try (var files = Files.walk(work)) {
            for (Path f : files.sorted(Collections.reverseOrder()).toList()) Files.delete(f);
        }
    }

    private static List<Judged> queries(Path data, String split) throws IOException {
        var queries = new LinkedHashMap<String, Judged>();
        for (String line : Files.readAllLines(data.resolve(split + "-queries.tsv"))) {
            String[] f = line.split("\t", 2);
            queries.put(f[0], new Judged(f[0], f[1], new HashMap<>()));
        }
        for (String line : Files.readAllLines(data.resolve(split + "-judgments.tsv"))) {
            String[] f = line.split("\t");
            queries.get(f[0]).gains.put(f[1], Double.parseDouble(f[2]));
        }
        return List.copyOf(queries.values());
    }

    private static void measure(String name, Engine engine, List<Judged> queries, Path run, Map<String, double[]> scores,
            Map<String, Object> report) throws IOException {
        List<List<String>> results = IntStream.range(0, queries.size()).parallel().mapToObj(i -> {
            try {
                return engine.search(queries.get(i).text, DEPTH);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }).toList();
        double[] ndcg = new double[queries.size()];
        double recall = 0;
        int withExact = 0;
        try (BufferedWriter out = Files.newBufferedWriter(run)) {
            for (int q = 0; q < ndcg.length; q++) {
                Judged judged = queries.get(q);
                List<String> found = results.get(q);
                ndcg[q] = ndcg(found, judged.gains);
                long exact = judged.gains.values().stream().filter(g -> g == 1).count();
                if (exact > 0) {
                    withExact++;
                    recall += (double) found.stream().filter(p -> judged.gains.getOrDefault(p, 0.0) == 1).count() / exact;
                }
                for (int i = 0; i < found.size(); i++) out.write(judged.id + "\t" + found.get(i) + "\t" + (i + 1) + "\n");
            }
        }
        var sample = new ArrayList<>(queries);
        Collections.shuffle(sample, new Random(0));
        long[] nanos = new long[Math.min(TIMED_QUERIES, sample.size())];
        for (int i = 0; i < nanos.length; i++) {
            long start = System.nanoTime();
            engine.search(sample.get(i).text, 10);
            nanos[i] = System.nanoTime() - start;
        }
        Arrays.sort(nanos);
        var m = new LinkedHashMap<String, Object>();
        m.put("ndcg10", round(Arrays.stream(ndcg).average().orElseThrow()));
        m.put("recall100_exact", round(recall / withExact));
        m.put("one_thread_ms_p50", nanos[nanos.length / 2] / 1e6);
        m.put("one_thread_ms_p99", nanos[nanos.length * 99 / 100] / 1e6);
        report.put(name, m);
        scores.put(name, ndcg);
    }

    private static double ndcg(List<String> found, Map<String, Double> gains) {
        double dcg = 0, ideal = 0;
        for (int i = 0; i < Math.min(10, found.size()); i++) dcg += gains.getOrDefault(found.get(i), 0.0) / log2(i + 2);
        var best = gains.values().stream().sorted(Collections.reverseOrder()).limit(10).toList();
        for (int i = 0; i < best.size(); i++) ideal += best.get(i) / log2(i + 2);
        return ideal == 0 ? 0 : dcg / ideal;
    }

    /** Mean difference per query with a 95% bootstrap interval. */
    private static Map<String, Object> difference(double[] a, double[] b) {
        var random = new Random(0);
        double[] means = new double[2000];
        for (int m = 0; m < means.length; m++) {
            double sum = 0;
            for (int i = 0; i < a.length; i++) {
                int q = random.nextInt(a.length);
                sum += a[q] - b[q];
            }
            means[m] = sum / a.length;
        }
        Arrays.sort(means);
        var result = new LinkedHashMap<String, Object>();
        result.put("mean", round(IntStream.range(0, a.length).mapToDouble(i -> a[i] - b[i]).average().orElseThrow()));
        result.put("ci95", List.of(round(means[50]), round(means[1949])));
        return result;
    }

    private static double log2(double x) {
        return Math.log(x) / Math.log(2);
    }

    private static double round(double x) {
        return Math.round(x * 1e4) / 1e4;
    }

    private static double seconds(long start) {
        return Math.round((System.nanoTime() - start) / 1e8) / 10.0;
    }
}
