package freshindex;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ServerTest {
    @TempDir Path directory;
    private ProductStore store;
    private Server server;
    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeEach void start() throws Exception {
        store = new ProductStore(LogFile.open(directory.resolve("wal.log")), ProductStore.Durability.SYNC);
        server = new Server(store, 0);
    }

    @AfterEach void stop() throws Exception {
        client.close();
        server.stop();
        store.close();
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
