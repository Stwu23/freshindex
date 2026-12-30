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
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** HTTP interface. Listens on localhost only: there is no authentication yet. */
public final class Server {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
    private static final int MAX_BODY = 256 << 10;
    private static final int MAX_QUERY = 1000, MAX_LIMIT = 1000;
    private static final String PREFIX = "/docs/";

    static {
        // By default the JDK's server closes connections beyond 200 idle ones, even while a client is
        // sending its next request on one. The client then never learns whether its update was saved.
        String idle = "sun.net.httpserver.maxIdleConnections";
        if (System.getProperty(idle) == null) System.setProperty(idle, "10000");
    }

    /**
     * How much work is accepted. A search that cannot start within {@code searchWaitMillis}, or a write
     * beyond {@code writes} unanswered ones, is refused at once, so that the others stay fast.
     */
    record Limits(int searches, int reranks, long searchWaitMillis, int writes) {
        /** One processor is left for writes and for reading requests, because a search does not pause. */
        private static final int SEARCHES = Math.max(1, Runtime.getRuntime().availableProcessors() - 1);
        /** Reranking takes several times as long as searching, so one place stays free for quick searches. */
        static final Limits DEFAULT = new Limits(SEARCHES, Math.max(1, SEARCHES - 1), 50, 1000);
    }

    /** Boxed types, so a missing field is rejected instead of silently becoming 0. */
    private record PutBody(Long version, String title, Long priceCents, Integer stock) {}

    private record Response(int status, Object body) {}

    private static final class TooLarge extends Exception {}

    /** The request was refused before it had any effect. */
    private static final class Overloaded extends Exception {}

    private final ProductStore store;
    private final HttpServer http;
    private final long searchWaitMillis;
    private final Semaphore searches, reranks, writes;
    private final Reranker reranker;

    /** Without a model, {@code reranker} is null. */
    Server(ProductStore store, int port, Limits limits, Reranker reranker) throws IOException {
        this.store = store;
        this.reranker = reranker;
        reranks = new Semaphore(limits.reranks);
        searchWaitMillis = limits.searchWaitMillis;
        searches = new Semaphore(limits.searches, true); // fair: the longest waiting goes first
        writes = new Semaphore(limits.writes);
        http = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 1024);
        http.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        http.createContext("/", this::handle);
        http.start();
    }

    int port() {
        return http.getAddress().getPort();
    }

    void stop() throws IOException {
        http.stop(1);
        store.close();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            Response response;
            try {
                response = route(exchange);
            } catch (TooLarge e) {
                response = error(413, "body is larger than " + MAX_BODY + " bytes");
            } catch (Overloaded e) {
                exchange.getResponseHeaders().set("Retry-After", "1");
                response = error(429, "overloaded, nothing was done, try again later");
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
            throws IOException, TooLarge, Overloaded, ExecutionException, InterruptedException {
        String path = exchange.getRequestURI().getRawPath();
        String method = exchange.getRequestMethod();
        if (path.equals("/health")) {
            boolean ok = store.failure() == null;
            return new Response(ok ? 200 : 503, Map.of("ok", ok, "index", store.stats()));
        }
        if (path.equals("/search")) {
            return method.equals("GET") ? search(parameters(exchange.getRequestURI().getRawQuery())) : error(405, "use GET");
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
            case "DELETE" -> write(Change.delete(id, versionParameter(parameters(exchange.getRequestURI().getRawQuery()))));
            default -> error(405, "use GET, PUT or DELETE");
        };
    }

    private Response read(String id) {
        Change c = store.get(id);
        if (c == null) return error(404, "not found");
        return new Response(c.deleted() ? 404 : 200, json(c));
    }

    private static Map<String, Object> json(Change c) {
        var body = new LinkedHashMap<String, Object>();
        body.put("id", c.id());
        body.put("version", c.version());
        if (c.deleted()) {
            body.put("deleted", true);
            return body;
        }
        body.put("title", c.title());
        body.put("priceCents", c.priceCents());
        body.put("stock", c.stock());
        return body;
    }

    private Response search(Map<String, String> parameters) throws Overloaded, InterruptedException {
        for (String name : parameters.keySet())
            if (!Set.of("q", "limit", "maxPriceCents", "inStock", "rerank").contains(name))
                throw new IllegalArgumentException("unknown parameter " + name);
        String text = parameters.get("q");
        if (text == null) throw new IllegalArgumentException("the q parameter is required");
        if (text.length() > MAX_QUERY) throw new IllegalArgumentException("q is longer than " + MAX_QUERY);
        int limit = Integer.parseInt(parameters.getOrDefault("limit", "10"));
        if (limit < 1 || limit > MAX_LIMIT) throw new IllegalArgumentException("limit must be 1 to " + MAX_LIMIT);
        String price = parameters.get("maxPriceCents");
        boolean rerank = flag(parameters, "rerank");
        if (rerank && reranker == null) throw new IllegalArgumentException("rerank needs a server with a model");
        var query = new Searcher.Query(text, rerank ? Math.max(limit, Reranker.DEPTH) : limit,
                price == null ? null : Long.valueOf(price), flag(parameters, "inStock"));
        boolean reranked = false;
        List<Searcher.Hit> hits;
        if (!searches.tryAcquire(searchWaitMillis, TimeUnit.MILLISECONDS)) throw new Overloaded();
        try {
            hits = store.search(query);
            // When the server is busy, an answer in the simpler order is better than none.
            if (rerank && !searches.hasQueuedThreads() && reranks.tryAcquire()) {
                try {
                    hits = reranker.rerank(text, hits);
                    reranked = true;
                } catch (IllegalStateException e) {
                    e.printStackTrace(); // the BM25 order is still a good answer
                } finally {
                    reranks.release();
                }
            }
        } finally {
            searches.release();
        }
        var body = new ArrayList<Map<String, Object>>();
        for (var hit : hits.subList(0, Math.min(limit, hits.size()))) {
            var product = json(hit.product());
            product.put("score", hit.score());
            body.add(product);
        }
        return new Response(200, rerank ? Map.of("hits", body, "reranked", reranked) : Map.of("hits", body));
    }

    private static boolean flag(Map<String, String> parameters, String name) {
        String value = parameters.getOrDefault(name, "false");
        if (!value.equals("true") && !value.equals("false")) throw new IllegalArgumentException(name + " must be true or false");
        return value.equals("true");
    }

    private Response write(Change change) throws Overloaded, ExecutionException, InterruptedException {
        if (!writes.tryAcquire()) throw new Overloaded();
        try {
            return new Response(200, store.submit(change).get());
        } finally {
            writes.release();
        }
    }

    private static long versionParameter(Map<String, String> parameters) {
        if (!parameters.keySet().equals(Set.of("version")))
            throw new IllegalArgumentException("exactly the version parameter is required");
        return Long.parseLong(parameters.get("version"));
    }

    private static Map<String, String> parameters(String query) {
        var result = new LinkedHashMap<String, String>();
        if (query == null || query.isEmpty()) return result;
        for (String part : query.split("&")) {
            int equals = part.indexOf('=');
            if (equals < 0) throw new IllegalArgumentException("bad parameter " + part);
            String name = URLDecoder.decode(part.substring(0, equals), StandardCharsets.UTF_8);
            if (result.put(name, URLDecoder.decode(part.substring(equals + 1), StandardCharsets.UTF_8)) != null)
                throw new IllegalArgumentException("parameter " + name + " is given twice");
        }
        return result;
    }

    private static Response error(int status, String message) {
        return new Response(status, Map.of("error", message));
    }

    public static void main(String[] args) throws Exception {
        Server server = start(args);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                server.stop();
            } catch (IOException e) {
                System.err.println("close failed: " + e);
            }
        }));
        var r = server.store.recovery();
        System.out.println("READY port=" + server.port() + " products=" + server.store.stats().products() + " files=" + r.files()
                + " frames=" + r.frames() + " logBytes=" + r.logBytes() + " discardedBytes=" + r.discardedBytes());
    }

    static Server start(String... args) throws IOException {
        var options = new LinkedHashMap<>(Map.of("--data", "data", "--port", "8080", "--durability", "sync",
                "--flush-bytes", String.valueOf(ProductStore.DEFAULT_FLUSH_BYTES), "--model", ""));
        for (int i = 0; i < args.length; i += 2) {
            if (!options.containsKey(args[i]) || i + 1 == args.length) throw new IllegalArgumentException(
                    "usage: [--data DIR] [--port N] [--durability sync|periodic|none] [--flush-bytes N] [--model DIR]");
            options.put(args[i], args[i + 1]);
        }
        int port = Integer.parseInt(options.get("--port"));
        long flushBytes = Long.parseLong(options.get("--flush-bytes"));
        var durability = ProductStore.Durability.valueOf(options.get("--durability").toUpperCase());
        String model = options.get("--model");
        Reranker reranker = model.isEmpty() ? null : Reranker.load(Path.of(model));
        var store = new ProductStore(Storage.open(Path.of(options.get("--data"))), durability, flushBytes);
        try {
            return new Server(store, port, Limits.DEFAULT, reranker);
        } catch (Throwable e) {
            store.close(); // its writer thread would keep the process alive, holding the lock
            throw e;
        }
    }
}
