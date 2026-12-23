package freshindex;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;

/** HTTP interface. Listens on localhost only: there is no authentication yet. */
public final class Server {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
    private static final int MAX_BODY = 256 << 10;
    private static final String PREFIX = "/docs/";

    /** Boxed types, so a missing field is rejected instead of silently becoming 0. */
    private record PutBody(Long version, String title, Long priceCents, Integer stock) {}

    private record Response(int status, Object body) {}

    private static final class TooLarge extends Exception {}

    private final ProductStore store;
    private final HttpServer http;

    Server(ProductStore store, int port) throws IOException {
        this.store = store;
        http = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 1024);
        http.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        http.createContext("/", this::handle);
        http.start();
    }

    int port() {
        return http.getAddress().getPort();
    }

    void stop() {
        http.stop(1);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            Response response;
            try {
                response = route(exchange);
            } catch (TooLarge e) {
                response = error(413, "body is larger than " + MAX_BODY + " bytes");
            } catch (JsonProcessingException e) {
                response = error(400, "invalid JSON: " + e.getOriginalMessage());
            } catch (IllegalArgumentException e) {
                response = error(400, e.getMessage());
            } catch (ExecutionException e) {
                response = error(503, "outcome unknown, retry with the same version");
            } catch (InterruptedException e) {
                response = error(503, "interrupted");
            }
            byte[] body = JSON.writeValueAsBytes(response.body);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(response.status, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    private Response route(HttpExchange exchange)
            throws IOException, TooLarge, ExecutionException, InterruptedException {
        String path = exchange.getRequestURI().getRawPath();
        String method = exchange.getRequestMethod();
        if (path.equals("/health")) {
            boolean ok = store.failure() == null;
            return new Response(ok ? 200 : 503, Map.of("ok", ok, "products", store.size()));
        }
        if (!path.startsWith(PREFIX) || path.indexOf('/', PREFIX.length()) >= 0) return error(404, "no such path");
        // URLDecoder is for forms and would turn "+" into a space.
        String id = URLDecoder.decode(path.substring(PREFIX.length()).replace("+", "%2B"), StandardCharsets.UTF_8);
        return switch (method) {
            case "GET" -> read(id);
            case "PUT" -> {
                byte[] body = exchange.getRequestBody().readNBytes(MAX_BODY + 1);
                if (body.length > MAX_BODY) throw new TooLarge();
                PutBody put = JSON.readValue(body, PutBody.class);
                if (put == null || put.version == null || put.priceCents == null || put.stock == null)
                    throw new IllegalArgumentException("version, title, priceCents and stock are required");
                yield write(Change.put(id, put.version, put.title, put.priceCents, put.stock));
            }
            case "DELETE" -> write(Change.delete(id, versionParameter(exchange.getRequestURI().getRawQuery())));
            default -> error(405, "use GET, PUT or DELETE");
        };
    }

    private Response read(String id) {
        Change c = store.get(id);
        if (c == null) return error(404, "not found");
        var body = new LinkedHashMap<String, Object>();
        body.put("id", c.id());
        body.put("version", c.version());
        if (c.deleted()) {
            body.put("deleted", true);
            return new Response(404, body);
        }
        body.put("title", c.title());
        body.put("priceCents", c.priceCents());
        body.put("stock", c.stock());
        return new Response(200, body);
    }

    private Response write(Change change) throws ExecutionException, InterruptedException {
        return new Response(200, store.submit(change).get());
    }

    private static long versionParameter(String query) {
        if (query == null || !query.startsWith("version="))
            throw new IllegalArgumentException("the version parameter is required");
        return Long.parseLong(query.substring("version=".length()));
    }

    private static Response error(int status, String message) {
        return new Response(status, Map.of("error", message));
    }

    public static void main(String[] args) throws Exception {
        var options = new LinkedHashMap<>(Map.of("--data", "data", "--port", "8080", "--durability", "sync"));
        for (int i = 0; i < args.length; i += 2) {
            if (!options.containsKey(args[i]) || i + 1 == args.length)
                throw new IllegalArgumentException("usage: [--data DIR] [--port N] [--durability sync|periodic|none]");
            options.put(args[i], args[i + 1]);
        }
        int port = Integer.parseInt(options.get("--port"));
        var durability = ProductStore.Durability.valueOf(options.get("--durability").toUpperCase());
        Path data = Files.createDirectories(Path.of(options.get("--data")));
        // Two processes appending to one log would destroy it. The system frees the lock when a process dies.
        FileChannel lock = FileChannel.open(data.resolve("lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        if (lock.tryLock() == null) throw new IOException(data + " is in use by another process");

        var store = new ProductStore(LogFile.open(data.resolve("wal.log")), durability);
        Server server;
        try {
            server = new Server(store, port);
        } catch (Exception e) {
            store.close(); // its writer thread would keep the process alive, holding the lock
            throw e;
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop();
            try {
                store.close();
            } catch (IOException e) {
                System.err.println("close failed: " + e);
            }
        }));
        var recovery = store.recovery();
        System.out.println("READY port=" + server.port() + " products=" + store.size() + " frames=" + recovery.frames()
                + " logBytes=" + recovery.validBytes() + " discardedBytes=" + recovery.discardedBytes());
    }
}
