package freshindex;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * Searches a real server over HTTP while products are updated. Requests start at fixed times, whether
 * or not earlier ones have finished, and each is timed from its planned start. So a server that stalls
 * is charged for everything that had to wait. Requests refused with status 429 are counted and timed
 * separately. The client runs on the same machine.
 *
 * <p>Arguments: folder with the exported ESCI files, seconds per step, output file, folder of a ranking
 * model or -, then steps as SEARCHES:UPDATES per second. With ":rerank" added, every search asks for reranking.
 */
final class LoadTest {
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final int WARM_UP_SECONDS = 15;
    private static final AtomicLong RERANKED = new AtomicLong();

    private record Request(URI uri, String body) {}

    private interface Requests {
        Request get(int i) throws Exception;
    }

    private LoadTest() {}

    public static void main(String[] args) throws Exception {
        Path input = Path.of(args[0]);
        int seconds = Integer.parseInt(args[1]);
        var products = new ArrayList<String[]>();
        for (String line : Files.readAllLines(input.resolve("products.tsv"))) products.add(line.split("\t", 2));
        var queries = new ArrayList<String>();
        for (String line : Files.readAllLines(input.resolve("test-queries.tsv"))) queries.add(line.split("\t", 2)[1]);
        Collections.shuffle(queries, new Random(0));

        Path data = Files.createTempDirectory("freshindex-load-");
        try (var store = new ProductStore(Storage.open(data), ProductStore.Durability.SYNC, ProductStore.DEFAULT_FLUSH_BYTES)) {
            var replies = new ArrayList<CompletableFuture<?>>();
            for (String[] p : products) replies.add(store.submit(Change.put(p[0], 1, p[1], 1000, 10)));
            for (var r : replies) r.get();
        }
        var report = new LinkedHashMap<String, Object>();
        report.put("products", products.size());
        report.put("seconds_per_step", seconds);
        var steps = new ArrayList<Map<String, Object>>();
        report.put("steps", steps);
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx3g",
                "-cp", "target/freshindex.jar", "freshindex.Server", "--data", data.toString(), "--port", "0"));
        if (!args[3].equals("-")) command.addAll(List.of("--model", args[3]));
        Process server = new ProcessBuilder(command)
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            String ready = server.inputReader().readLine();
            if (ready == null || !ready.startsWith("READY")) throw new IllegalStateException("server did not start: " + ready);
            String base = "http://127.0.0.1:" + ready.replaceAll(".*port=(\\d+).*", "$1");
            var version = new AtomicLong(1);
            var random = new Random(1);
            Requests search = i -> new Request(URI.create(base + "/search?limit=10&q="
                    + URLEncoder.encode(queries.get(i % queries.size()), StandardCharsets.UTF_8)), null);
            Requests reranked = i -> new Request(URI.create(search.get(i).uri + "&rerank=true"), null);
            Requests update = i -> {
                String[] p = products.get(random.nextInt(products.size()));
                long v = version.incrementAndGet();
                return new Request(URI.create(base + "/docs/" + p[0]), JSON.writeValueAsString(
                        Map.of("version", v, "title", p[1], "priceCents", v % 20_000, "stock", v % 50)));
            };
            step(client, base, search, update, 50, 500, WARM_UP_SECONDS); // not reported
            if (!args[3].equals("-")) step(client, base, reranked, update, 20, 500, WARM_UP_SECONDS);
            for (String step : List.of(args).subList(4, args.length)) {
                String[] rates = step.split(":");
                var result = step(client, base, rates.length > 2 ? reranked : search, update, Integer.parseInt(rates[0]), Integer.parseInt(rates[1]), seconds);
                System.out.println(result);
                steps.add(result);
            }
        } finally {
            server.toHandle().destroy();
            server.waitFor();
        }
        report.put("cores", Runtime.getRuntime().availableProcessors());
        report.put("commit", KillTest.git());
        report.put("java", System.getProperty("java.vendor") + " " + Runtime.version());
        report.put("os", System.getProperty("os.name") + " " + System.getProperty("os.arch"));
        Files.createDirectories(Path.of(args[2]).toAbsolutePath().getParent());
        Files.writeString(Path.of(args[2]), JSON.writeValueAsString(report) + "\n");
        try (var files = Files.list(data)) {
            for (Path f : files.toList()) Files.delete(f);
        }
        Files.delete(data);
    }

    private static Map<String, Object> step(HttpClient client, String base, Requests search, Requests update, int searches,
            int updates, int seconds) throws Exception {
        JsonNode before = index(client, base);
        RERANKED.set(0);
        var searchTimes = new Times(searches * seconds);
        var updateTimes = new Times(updates * seconds);
        long start = System.nanoTime() + 100_000_000;
        var failures = new ConcurrentHashMap<String, Long>();
        var threads = List.of(Thread.ofPlatform().start(() -> send(client, search, searches, start, searchTimes, failures)),
                Thread.ofPlatform().start(() -> send(client, update, updates, start, updateTimes, failures)));
        for (Thread t : threads) t.join();
        JsonNode after = index(client, base);
        var result = new LinkedHashMap<String, Object>();
        result.put("searches_per_second", searches);
        result.put("updates_per_second", updates);
        result.put("search", summary(searchTimes));
        if (RERANKED.get() > 0) result.put("searches_reranked", RERANKED.get());
        result.put("update", summary(updateTimes));
        if (!failures.isEmpty()) result.put("failures", new TreeMap<>(failures));
        result.put("flushes", after.path("flushes").asLong() - before.path("flushes").asLong());
        result.put("merges", after.path("merges").asLong() - before.path("merges").asLong());
        result.put("files_at_end", after.path("files").asInt());
        result.put("seconds", (System.nanoTime() - start) / 100_000_000 / 10.0);
        return result;
    }

    private static JsonNode index(HttpClient client, String base) throws Exception {
        return JSON.readTree(client.send(HttpRequest.newBuilder(URI.create(base + "/health")).build(),
                HttpResponse.BodyHandlers.ofString()).body()).required("index");
    }

    /** Nanoseconds by request, -1 if it did not end that way. */
    private record Times(long[] answered, long[] refused) {
        Times(int n) {
            this(new long[n], new long[n]);
        }
    }

    /** Starts request i at start + i / rate. Returns when all are answered. */
    private static void send(HttpClient client, Requests requests, int rate, long start, Times times,
            Map<String, Long> failures) {
        var replies = new ArrayList<CompletableFuture<?>>();
        for (int i = 0; i < times.answered.length; i++) {
            int n = i;
            long planned = start + i * 1_000_000_000L / rate;
            try {
                Request r = requests.get(i);
                var builder = HttpRequest.newBuilder(r.uri).timeout(Duration.ofSeconds(30));
                if (r.body != null) builder.PUT(HttpRequest.BodyPublishers.ofString(r.body));
                for (long wait; (wait = planned - System.nanoTime()) > 0; ) LockSupport.parkNanos(wait);
                replies.add(client.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofString()).handle((reply, e) -> {
                    int status = e == null ? reply.statusCode() : 0;
                    long time = System.nanoTime() - planned;
                    times.answered[n] = status == 200 ? time : -1;
                    if (status == 200 && reply.body().contains("\"reranked\":true")) RERANKED.incrementAndGet();
                    times.refused[n] = status == 429 ? time : -1;
                    if (status != 200 && status != 429) failures.merge(e == null ? "status " + reply.statusCode()
                            : String.valueOf(e.getCause() == null ? e : e.getCause()), 1L, Long::sum);
                    return null;
                }));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        replies.forEach(CompletableFuture::join);
    }

    private static Map<String, Object> summary(Times times) {
        long[] ok = Arrays.stream(times.answered).filter(t -> t >= 0).sorted().toArray();
        long[] refused = Arrays.stream(times.refused).filter(t -> t >= 0).sorted().toArray();
        var m = new LinkedHashMap<String, Object>();
        m.put("requests", times.answered.length);
        m.put("failed", times.answered.length - ok.length - refused.length);
        m.put("refused", refused.length);
        if (refused.length > 0) m.put("refused_ms_p99", percentile(refused, 99));
        if (ok.length == 0) return m;
        for (int p : new int[] {50, 95, 99}) m.put("ms_p" + p, percentile(ok, p));
        m.put("ms_max", Math.round(ok[ok.length - 1] / 1e4) / 100.0);
        return m;
    }

    private static double percentile(long[] sorted, int p) {
        return Math.round(sorted[(int) ((sorted.length - 1L) * p / 100)] / 1e4) / 100.0;
    }
}
