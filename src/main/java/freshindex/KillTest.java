package freshindex;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.BufferedReader;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Kills a real server at random moments under load, restarts it on the same data and compares every
 * product with what the clients were told. It tests process crashes, not power loss: the operating
 * system survives. PowerLossTest covers unsynced data.
 *
 * <p>Usage: KillTest DURABILITY KILLS SHARDS OUTPUT.json
 */
public final class KillTest {
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final int PRODUCTS = 300;
    private static final int CLIENTS = 16;
    /** Small, so that kills also land while segment files are written, merged and deleted. */
    private static final int FLUSH_BYTES = 8 << 10;

    private record Acknowledged(int product, long version) {}

    private static final class Counts {
        long kills, killsBeforeReady, writesAcknowledged, readsObserved, acknowledgedWritesLost, readsLost,
                wrongContent, wrongSearchResults, roundsWithLoss, startsWithFiles, roundsWithDiscardedTail, unknownOutcomes;

        void add(Counts o) {
            kills += o.kills;
            killsBeforeReady += o.killsBeforeReady;
            writesAcknowledged += o.writesAcknowledged;
            readsObserved += o.readsObserved;
            acknowledgedWritesLost += o.acknowledgedWritesLost;
            readsLost += o.readsLost;
            wrongContent += o.wrongContent;
            wrongSearchResults += o.wrongSearchResults;
            startsWithFiles += o.startsWithFiles;
            roundsWithLoss += o.roundsWithLoss;
            roundsWithDiscardedTail += o.roundsWithDiscardedTail;
            unknownOutcomes += o.unknownOutcomes;
        }

        Map<String, Object> toMap() {
            var m = new LinkedHashMap<String, Object>();
            m.put("kills", kills);
            m.put("kills_before_ready", killsBeforeReady);
            m.put("writes_acknowledged", writesAcknowledged);
            m.put("acknowledged_writes_lost", acknowledgedWritesLost);
            m.put("versions_read_by_clients", readsObserved);
            m.put("versions_read_then_lost", readsLost);
            m.put("products_with_wrong_content", wrongContent);
            m.put("wrong_search_results", wrongSearchResults);
            m.put("restarts_with_segment_files", startsWithFiles);
            m.put("kills_with_loss", roundsWithLoss);
            m.put("kills_with_discarded_tail", roundsWithDiscardedTail);
            m.put("requests_with_unknown_outcome", unknownOutcomes);
            return m;
        }
    }

    public static void main(String[] args) throws Exception {
        String durability = args[0];
        int kills = Integer.parseInt(args[1]);
        int shards = Integer.parseInt(args[2]);
        Path output = Path.of(args[3]);
        long start = System.nanoTime();
        var total = new Counts();
        try (var pool = Executors.newFixedThreadPool(shards)) {
            var results = new ArrayList<Future<Counts>>();
            for (int s = 0; s < shards; s++) {
                int seed = s;
                int share = kills / shards + (s < kills % shards ? 1 : 0);
                results.add(pool.submit((Callable<Counts>) () -> new KillTest(durability, seed).run(share)));
            }
            for (var r : results) total.add(r.get());
        }
        var report = new LinkedHashMap<String, Object>();
        report.put("durability", durability);
        report.putAll(total.toMap());
        report.put("setup", Map.of("shards", shards, "clients_per_shard", CLIENTS, "products_per_shard", PRODUCTS,
                "seconds", (System.nanoTime() - start) / 1_000_000_000));
        report.put("command", "java -cp target/freshindex.jar freshindex.KillTest " + String.join(" ", args));
        report.put("commit", git());
        report.put("java", System.getProperty("java.vendor") + " " + Runtime.version());
        report.put("os", System.getProperty("os.name") + " " + System.getProperty("os.arch"));
        Files.createDirectories(output.toAbsolutePath().getParent());
        Files.writeString(output, JSON.writeValueAsString(report) + "\n");
        System.out.println(JSON.writeValueAsString(report));
    }

    private final String durability;
    private final Random random;
    private final Counts counts = new Counts();
    private final AtomicLong versions = new AtomicLong();
    /** What the last check found. Every later check must find at least this. */
    private final long[] confirmed = new long[PRODUCTS];

    private KillTest(String durability, int seed) {
        this.durability = durability;
        this.random = new Random(seed);
    }

    private Counts run(int kills) throws Exception {
        Path data = Files.createTempDirectory("freshindex-kill-");
        List<Acknowledged> writes = List.of(), reads = List.of();
        for (int k = 0; k < kills; k++) {
            if (random.nextInt(5) == 0 && k > 0) {
                Process process = launch(data);
                Thread.sleep(random.nextInt(600));
                // Through the handle: on Linux, Process.destroyForcibly also closes the output read below.
                process.toHandle().destroyForcibly();
                process.waitFor();
                counts.kills++;
                String line = process.inputReader().readLine();
                if (line == null) counts.killsBeforeReady++;
                else if (!line.endsWith("discardedBytes=0")) counts.roundsWithDiscardedTail++;
                continue; // the next start still has to pass the check
            }
            Process process = launch(data);
            try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
                int port = waitUntilReady(process);
                check(client, port, writes, reads);
                var newWrites = new ArrayList<Acknowledged>();
                var newReads = new ArrayList<Acknowledged>();
                var threads = new ArrayList<Thread>();
                for (int c = 0; c < CLIENTS; c++)
                    threads.add(Thread.startVirtualThread(() -> load(client, port, newWrites, newReads)));
                Thread.sleep(50 + random.nextInt(700));
                process.destroyForcibly().waitFor();
                counts.kills++;
                for (Thread t : threads) t.join();
                writes = newWrites;
                reads = newReads;
                counts.writesAcknowledged += writes.size();
                counts.readsObserved += reads.size();
            } finally {
                process.destroyForcibly().waitFor();
            }
        }
        Process process = launch(data);
        try (var client = HttpClient.newHttpClient()) {
            check(client, waitUntilReady(process), writes, reads);
        } finally {
            process.destroyForcibly().waitFor();
        }
        try (var files = Files.list(data)) {
            for (Path file : files.toList()) Files.delete(file);
        }
        Files.delete(data);
        return counts;
    }

    /** One client: mostly writes, some reads, until the server dies. */
    private void load(HttpClient client, int port, List<Acknowledged> writes, List<Acknowledged> reads) {
        var random = ThreadLocalRandom.current();
        while (true) {
            int product = random.nextInt(PRODUCTS);
            try {
                if (random.nextInt(10) == 0) {
                    long version = send(client, port, "GET", "/docs/" + product, "").path("version").asLong(0);
                    if (version > 0) synchronized (reads) {
                        reads.add(new Acknowledged(product, version));
                    }
                } else {
                    Change c = expected(product, versions.incrementAndGet());
                    JsonNode reply = c.deleted()
                            ? send(client, port, "DELETE", "/docs/" + product + "?version=" + c.version(), "")
                            : send(client, port, "PUT", "/docs/" + product, JSON.writeValueAsString(Map.of(
                                    "version", c.version(), "title", c.title(), "priceCents", c.priceCents(), "stock", c.stock())));
                    // "Not applied" still promises that the newer version it names is saved.
                    synchronized (writes) {
                        writes.add(new Acknowledged(product, reply.required("version").asLong()));
                    }
                }
            } catch (IOException e) {
                synchronized (counts) {
                    counts.unknownOutcomes++;
                }
                return;
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void check(HttpClient client, int port, List<Acknowledged> writes, List<Acknowledged> reads) throws Exception {
        // Every live title contains the word "product", so this must list exactly the live products.
        var searched = new HashMap<String, Long>();
        for (JsonNode hit : send(client, port, "GET", "/search?limit=1000&q=product", "").required("hits"))
            if (searched.put(hit.required("id").asText(), hit.required("version").asLong()) != null) counts.wrongSearchResults++;
        long[] found = new long[PRODUCTS];
        boolean loss = false;
        int live = 0;
        for (int p = 0; p < PRODUCTS; p++) {
            JsonNode body = send(client, port, "GET", "/docs/" + p, "");
            found[p] = body.path("version").asLong(0);
            if (found[p] > 0) {
                Change e = expected(p, found[p]);
                boolean same = e.deleted() ? body.path("deleted").asBoolean()
                        : e.title().equals(body.path("title").asText()) && e.priceCents() == body.path("priceCents").asLong(-1)
                                && e.stock() == body.path("stock").asInt(-1);
                if (!same) counts.wrongContent++;
                if (!e.deleted()) {
                    live++;
                    if (!Long.valueOf(found[p]).equals(searched.get(String.valueOf(p)))) counts.wrongSearchResults++;
                }
            }
            if (found[p] < confirmed[p]) {
                counts.acknowledgedWritesLost++; // survived an earlier restart, then disappeared
                loss = true;
            }
        }
        if (searched.size() > live) counts.wrongSearchResults += searched.size() - live;
        for (var w : writes) if (found[w.product] < w.version) {
            counts.acknowledgedWritesLost++;
            loss = true;
        }
        for (var r : reads) if (found[r.product] < r.version) counts.readsLost++;
        if (loss) counts.roundsWithLoss++;
        System.arraycopy(found, 0, confirmed, 0, PRODUCTS);
    }

    /** The content depends only on product and version, so a mix of two versions is always visible. */
    private static Change expected(int product, long version) {
        String id = String.valueOf(product);
        return version % 10 == 0 ? Change.delete(id, version)
                : Change.put(id, version, "product " + id + " version " + version, version * 7, (int) (version % 1000));
    }

    private static JsonNode send(HttpClient client, int port, String method, String path, String body)
            throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(10))
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200 && !(method.equals("GET") && response.statusCode() == 404))
            throw new IOException("status " + response.statusCode() + ": " + response.body());
        return JSON.readTree(response.body());
    }

    private Process launch(Path data) throws IOException {
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx256m", "-cp", System.getProperty("java.class.path"), "freshindex.Server",
                "--data", data.toString(), "--port", "0", "--durability", durability,
                "--flush-bytes", String.valueOf(FLUSH_BYTES))
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
    }

    private int waitUntilReady(Process process) throws IOException {
        BufferedReader reader = process.inputReader();
        String line = reader.readLine();
        if (line == null || !line.startsWith("READY")) throw new IOException("server did not start: " + line);
        if (!line.endsWith("discardedBytes=0")) counts.roundsWithDiscardedTail++;
        if (!line.contains(" files=0 ")) counts.startsWithFiles++;
        return Integer.parseInt(line.replaceAll(".*port=(\\d+).*", "$1"));
    }

    /** The current commit, marked if the code differs from it. Changed result files do not count. */
    static String git() throws IOException, InterruptedException {
        String commit = firstLine("git", "rev-parse", "--short=7", "HEAD");
        if (commit == null) return "unknown";
        return firstLine("git", "status", "--porcelain", "--", "src", "pom.xml") == null ? commit : commit + "-dirty";
    }

    private static String firstLine(String... command) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(command).start();
        String line = p.inputReader().readLine();
        return p.waitFor() == 0 ? line : null;
    }
}
