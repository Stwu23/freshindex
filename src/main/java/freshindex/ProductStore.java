package freshindex;

import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * The latest version of every product, in memory, backed by the log.
 *
 * <p>One thread does all writes. It takes whatever requests are waiting, writes them as one frame,
 * syncs once, makes them visible, and only then answers. So many clients share one disk sync, and
 * nobody can read a value that a crash could still take away.
 */
public final class ProductStore implements Closeable {

    public enum Durability {
        /** Answer after the log is synced. */
        SYNC,
        /** Unsafe, for comparison only: answer at once and write the log every 200 ms. */
        PERIODIC,
        /** Unsafe, for comparison only: no log at all. */
        NONE
    }

    /** {@code version} is the product's version after the request, whether or not it was applied. */
    public record Result(boolean applied, long version) {}

    private record Request(Change change, CompletableFuture<Result> reply) {}

    private static final int MAX_BATCH = 1024;
    private static final int MAX_BATCH_CHARS = 1 << 20;
    private static final long PERIOD_NANOS = TimeUnit.MILLISECONDS.toNanos(200);
    private static final Request STOP = new Request(null, null);

    private final Map<String, Change> latest = new ConcurrentHashMap<>();
    private final BlockingQueue<Request> queue = new ArrayBlockingQueue<>(8192);
    private final Durability durability;
    private final WriteAheadLog log;
    private final Thread writer;
    private boolean stopping; // used by the writer thread only
    private volatile boolean stopped;
    private volatile Throwable failure;

    ProductStore(LogFile file, Durability durability) throws IOException {
        this.durability = durability;
        this.log = new WriteAheadLog(file, payload -> {
            for (Change c : Change.decode(payload)) latest.put(c.id(), c);
        });
        writer = Thread.ofPlatform().name("writer").start(this::writeLoop);
    }

    WriteAheadLog.Recovery recovery() {
        return log.recovery();
    }

    /** The latest version, which may be a delete, or null if the product was never seen. */
    public Change get(String id) {
        return latest.get(id);
    }

    public int size() {
        return latest.size();
    }

    /** Null while the store is healthy. */
    public Throwable failure() {
        return failure;
    }

    /**
     * Applies the change if its version is higher than the current one. If the reply is an error the
     * outcome is unknown: the change may or may not survive a restart. Sending it again is safe.
     */
    public CompletableFuture<Result> submit(Change change) {
        if (change.id().length() + change.title().length() > MAX_BATCH_CHARS)
            throw new IllegalArgumentException("product is too large");
        var request = new Request(change, new CompletableFuture<>());
        try {
            while (!stopped && !queue.offer(request, 100, TimeUnit.MILLISECONDS)) { /* full: wait */ }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            request.reply.completeExceptionally(e);
        }
        if (stopped) rejectWaiting(request);
        return request.reply;
    }

    private void writeLoop() {
        var batch = new ArrayList<Request>();
        try {
            if (durability == Durability.PERIODIC) periodicLoop();
            else while (takeBatch(batch)) commit(batch);
        } catch (Throwable e) {
            failure = e;
            for (Request r : batch) r.reply.completeExceptionally(e);
        } finally {
            stopped = true;
            rejectWaiting(null);
        }
    }

    /** Waits for at least one request, then takes what else is ready. False means stop. */
    private boolean takeBatch(List<Request> batch) throws InterruptedException {
        batch.clear();
        if (stopping) return false;
        long chars = 0;
        for (Request r = queue.take(); r != null; r = queue.poll()) {
            if (r == STOP) {
                stopping = true; // finish this batch first
                return !batch.isEmpty();
            }
            batch.add(r);
            chars += r.change.id().length() + r.change.title().length();
            if (batch.size() == MAX_BATCH || chars >= MAX_BATCH_CHARS) break;
        }
        return true;
    }

    private void commit(List<Request> batch) throws IOException {
        var accepted = new ArrayList<Change>();
        var staged = new HashMap<String, Change>();
        var results = new ArrayList<Result>();
        for (Request r : batch) {
            Change current = staged.getOrDefault(r.change.id(), latest.get(r.change.id()));
            boolean applied = current == null || r.change.version() > current.version();
            if (applied) {
                accepted.add(r.change);
                staged.put(r.change.id(), r.change);
            }
            results.add(new Result(applied, applied ? r.change.version() : current.version()));
        }
        if (!accepted.isEmpty() && durability == Durability.SYNC) log.append(Change.encode(accepted));
        latest.putAll(staged);
        for (int i = 0; i < batch.size(); i++) batch.get(i).reply.complete(results.get(i));
    }

    private void periodicLoop() throws IOException, InterruptedException {
        var unsaved = new ArrayList<Change>();
        long nextWrite = System.nanoTime() + PERIOD_NANOS;
        for (boolean running = true; running; ) {
            Request r = queue.poll(Math.max(0, nextWrite - System.nanoTime()), TimeUnit.NANOSECONDS);
            if (r == STOP) running = false;
            else if (r != null) {
                Change current = latest.get(r.change.id());
                boolean applied = current == null || r.change.version() > current.version();
                if (applied) {
                    latest.put(r.change.id(), r.change);
                    unsaved.add(r.change);
                }
                r.reply.complete(new Result(applied, applied ? r.change.version() : current.version()));
            }
            if (!running || System.nanoTime() >= nextWrite) {
                if (!unsaved.isEmpty()) log.append(Change.encode(unsaved));
                unsaved.clear();
                nextWrite = System.nanoTime() + PERIOD_NANOS;
            }
        }
    }

    /** Runs after {@code stopped} is set, by the writer and by late callers, so no request is left waiting. */
    private void rejectWaiting(Request own) {
        var error = new IOException("store is stopped", failure);
        if (own != null) own.reply.completeExceptionally(error);
        for (Request r; (r = queue.poll()) != null; )
            if (r != STOP) r.reply.completeExceptionally(error);
    }

    /** Finishes the requests already accepted, then stops. */
    @Override public void close() throws IOException {
        try {
            while (!stopped && !queue.offer(STOP, 100, TimeUnit.MILLISECONDS)) { /* full: wait */ }
            writer.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        log.close();
    }
}
