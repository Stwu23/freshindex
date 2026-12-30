package freshindex;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.BindException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ServerTest {
    @TempDir Path directory;
    private Server server;
    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeEach void start() throws Exception {
        server = Server.start("--data", directory.toString(), "--port", "0");
    }

    @AfterEach void stop() throws Exception {
        client.close();
        server.stop();
    }

    private String send(String method, String path, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        return response.statusCode() + " " + response.body();
    }

    @Test void putGetDelete() throws Exception {
        String body = "{\"version\":2,\"title\":\"tea\",\"priceCents\":499,\"stock\":3}";
        assertEquals("200 {\"applied\":true,\"version\":2}", send("PUT", "/docs/a+b%2Fc", body));
        assertEquals("200 {\"id\":\"a+b/c\",\"version\":2,\"title\":\"tea\",\"priceCents\":499,\"stock\":3}", send("GET", "/docs/a+b%2Fc", ""));
        assertEquals("200 {\"applied\":false,\"version\":2}", send("DELETE", "/docs/a+b%2Fc?version=1", ""));
        assertEquals("200 {\"applied\":true,\"version\":3}", send("DELETE", "/docs/a+b%2Fc?version=3", ""));
        assertEquals("404 {\"id\":\"a+b/c\",\"version\":3,\"deleted\":true}", send("GET", "/docs/a+b%2Fc", ""));
    }

    @Test void searchesAndFilters() throws Exception {
        send("PUT", "/docs/1", "{\"version\":1,\"title\":\"Green Tea, 20 bags\",\"priceCents\":499,\"stock\":0}");
        send("PUT", "/docs/2", "{\"version\":1,\"title\":\"Black tea\",\"priceCents\":900,\"stock\":5}");
        assertEquals(List.of("2", "1"), search("q=tea"));
        assertEquals(List.of("1", "2"), search("q=green+TEAS"));
        assertEquals(List.of("2"), search("q=tea&inStock=true"));
        assertEquals(List.of("1"), search("q=tea&maxPriceCents=500"));
        assertEquals(List.of("2"), search("q=tea&limit=1"));
        assertEquals(List.of(), search("q=coffee"));
        assertEquals(List.of(), search("q=%21"));
        send("PUT", "/docs/2", "{\"version\":2,\"title\":\"Coffee\",\"priceCents\":900,\"stock\":5}");
        assertEquals(List.of("1"), search("q=tea"));
        assertEquals(List.of("2"), search("q=coffee"));
        for (String bad : List.of("", "q=a&limit=0", "q=a&limit=x", "q=a&inStock=yes", "q=a&price=1", "q=a&q=b", "q=" + "a".repeat(2000)))
            assertEquals("400", send("GET", "/search?" + bad, "").substring(0, 3), bad);
    }

    private List<String> search(String query) throws Exception {
        String reply = send("GET", "/search?" + query, "");
        assertEquals("200", reply.substring(0, 3), reply);
        var ids = new ArrayList<String>();
        for (var hit : new ObjectMapper().readTree(reply.substring(4)).required("hits")) ids.add(hit.required("id").asText());
        return ids;
    }

    @Test void refusesSearchesBeyondTheLimitButStillReadsAndWrites() throws Exception {
        server.stop();
        server = limited(new SimulatedStorage(Integer.MAX_VALUE, true, new Random(0)), new Server.Limits(0, 1, 1, 1), null);
        assertEquals("200", send("PUT", "/docs/1", TEA).substring(0, 3));
        assertEquals("200", send("GET", "/docs/1", "").substring(0, 3));
        assertEquals("429", send("GET", "/search?q=tea", "").substring(0, 3));
        assertEquals("400", send("GET", "/search?q=tea&limit=x", "").substring(0, 3));
    }

    @Test void refusesWritesBeyondTheLimitWithoutAnyEffect() throws Exception {
        var syncStarted = new CountDownLatch(1);
        var allowSync = new CountDownLatch(1);
        var disk = new SimulatedStorage(Integer.MAX_VALUE, true, new Random(0)) {
            volatile boolean slow;

            @Override void beforeSync() throws IOException {
                if (!slow) return;
                syncStarted.countDown();
                try {
                    allowSync.await();
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
            }
        };
        server.stop();
        server = limited(disk, new Server.Limits(1, 1, 1000, 1), null);
        disk.slow = true;
        try (var other = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = other.submit(() -> send("PUT", "/docs/1", TEA));
            try {
                assertTrue(syncStarted.await(5, TimeUnit.SECONDS));
                assertEquals("429", send("PUT", "/docs/2", TEA).substring(0, 3));
                assertEquals("429", send("DELETE", "/docs/2?version=9", "").substring(0, 3));
                assertEquals(List.of(), search("q=tea")); // searches do not wait for writes
            } finally {
                allowSync.countDown();
            }
            assertEquals("200", first.get().substring(0, 3));
        }
        assertEquals("404 {\"error\":\"not found\"}", send("GET", "/docs/2", ""));
        // Each request must give its place back, or the limit of one would refuse the next.
        for (int i = 0; i < 20; i++) {
            assertEquals("200", send("PUT", "/docs/2", TEA).substring(0, 3));
            assertEquals(List.of("1", "2"), search("q=tea"));
        }
    }

    @Test void reranksWhenThereIsRoom() throws Exception {
        assertEquals("400", send("GET", "/search?q=tea&rerank=true", "").substring(0, 3)); // no model
        Reranker longestFirst = (query, titles) -> {
            var scores = new float[titles.size()];
            for (int i = 0; i < scores.length; i++) scores[i] = titles.get(i).length();
            return scores;
        };
        for (int reranks : new int[] {1, 0}) {
            server.stop();
            server = limited(new SimulatedStorage(Integer.MAX_VALUE, true, new Random(0)), new Server.Limits(1, reranks, 1000, 9), longestFirst);
            // BM25 prefers short titles, so product 25 is outside the 20 that are reranked.
            for (int i = 1; i <= 25; i++) send("PUT", "/docs/" + i, TEA.replace("\"tea\"", "\"tea" + " cup".repeat(i) + "\""));
            String best = reranks == 1 ? "20" : "1";
            for (int i = 0; i < 3; i++) // each request must give its place back
                assertEquals(List.of(best), search("q=tea&limit=1&rerank=true"));
            assertTrue(send("GET", "/search?q=tea&rerank=true", "").contains("\"reranked\":" + (reranks == 1)));
            assertEquals(List.of("1"), search("q=tea&limit=1"));
            var all = search("q=tea&limit=100&rerank=true");
            assertEquals(25, all.size());
            assertEquals(List.of("21", "22", "23", "24", "25"), all.subList(20, 25));
        }
    }

    @Test void aFailingModelDoesNotBreakSearch() throws Exception {
        server.stop();
        server = limited(new SimulatedStorage(Integer.MAX_VALUE, true, new Random(0)), new Server.Limits(1, 1, 1000, 9), (query, titles) -> {
            throw new IllegalStateException("simulated");
        });
        send("PUT", "/docs/1", TEA);
        send("PUT", "/docs/2", TEA);
        for (int i = 0; i < 3; i++) assertEquals(List.of("1", "2"), search("q=tea&rerank=true"));
        assertTrue(send("GET", "/search?q=tea&rerank=true", "").contains("\"reranked\":false"));
    }

    private static final String TEA = "{\"version\":1,\"title\":\"tea\",\"priceCents\":1,\"stock\":1}";

    private static Server limited(Storage storage, Server.Limits limits, Reranker reranker) throws Exception {
        return new Server(new ProductStore(storage, ProductStore.Durability.SYNC, ProductStore.DEFAULT_FLUSH_BYTES), 0, limits, reranker);
    }

    /** It once kept running without serving, and held the lock on its data. */
    @Test void releasesItsDataWhenThePortIsTaken(@TempDir Path other) throws Exception {
        assertThrows(BindException.class, () -> Server.start("--data", other.toString(), "--port", String.valueOf(server.port())));
        Server.start("--data", other.toString(), "--port", "0").stop();
    }

    @Test void rejectsBadRequests() throws Exception {
        String[] bad = {"", "null", "{", "{}", "{\"version\":1,\"title\":\"x\",\"priceCents\":1}",
                "{\"version\":1,\"title\":\"x\",\"priceCents\":1.5,\"stock\":1}",
                "{\"version\":1,\"title\":\"x\",\"priceCents\":-1,\"stock\":1}",
                "{\"version\":0,\"title\":\"x\",\"priceCents\":1,\"stock\":1}",
                "{\"version\":1,\"title\":\"\\ud800\",\"priceCents\":1,\"stock\":1}"};
        for (String body : bad) assertEquals("400", send("PUT", "/docs/a", body).substring(0, 3), body);
        assertEquals("413", send("PUT", "/docs/a", "x".repeat(300_000)).substring(0, 3));
        assertEquals("400", send("DELETE", "/docs/a", "").substring(0, 3));
        assertEquals("405", send("POST", "/docs/a", "").substring(0, 3));
        assertEquals("404", send("GET", "/docs/a", "").substring(0, 3));
    }
}
