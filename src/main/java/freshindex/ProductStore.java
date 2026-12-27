package freshindex;

import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * The latest version of every product, searchable, on disk, and safe against crashes.
 *
 * <p>One writer thread makes all changes. It takes whatever requests are waiting, writes them to the
 * log as one frame, syncs once, publishes a new {@link Snapshot}, and only then answers. So many
 * clients share one disk sync, and nobody can read a value that a crash could still take away.
 *
 * <p>When the log is large enough, a new one is started and a background thread writes the changes of
 * the old one to a segment file. Another merges segment files to drop replaced versions. The writer
 * thread installs their results, so nothing else ever changes the list of segments.
 */
public final class ProductStore implements Closeable {

    public enum Durability {
        /** Answer after the log is synced. */
        SYNC,
        /** Unsafe, for comparison only: answer at once and write the log every 200 ms. */
        PERIODIC,
        /** Unsafe, for comparison only: no log and no files. */
        NONE
    }

    /** {@code version} is the product's version after the request, whether or not it was applied. */
    public record Result(boolean applied, long version) {}

    /** What was found on disk at startup. */
    record Recovery(int files, long frames, long logBytes, long discardedBytes) {}

    record Stats(int files, int memorySegments, long products, long logBytes, long flushes, long merges) {}

    private record Request(Change change, CompletableFuture<Result> reply) {}

    /** Background work: turn some segments into one file. */
    private record Task(Snapshot source, List<Segment> inputs, Future<Segment> output) {}

    static final long DEFAULT_FLUSH_BYTES = 16 << 20;
    private static final int MAX_BATCH = 1024;
    private static final int MAX_BATCH_CHARS = 1 << 20;
    private static final long PERIOD_NANOS = TimeUnit.MILLISECONDS.toNanos(200);
    /** Larger segments in memory are left alone, so that no single write has to wait long. */
    private static final int MAX_MEMORY_MERGE = 4096;
    private static final int MERGE_WIDTH = 4;
    /** A merge builds its output in memory. Too many files only slow searches down; running out of memory stops writes. */
    private static final long MAX_MERGE_BYTES = Math.min(1 << 30, Runtime.getRuntime().maxMemory() / 6);
    private static final Request STOP = new Request(null, null), WAKE = new Request(null, null);

    private final Storage storage;
    private final Durability durability;
    private final long flushBytes;
    private final BlockingQueue<Request> queue = new ArrayBlockingQueue<>(8192);
    private final ExecutorService background = Executors.newFixedThreadPool(2,
            Thread.ofPlatform().name("background-", 0).daemon().factory());
    private final Thread writer;
    private final Recovery recovery;

    /** Files that are no longer in the manifest. Each is deleted when its last reader is done. */
    private final Set<String> obsolete = ConcurrentHashMap.newKeySet();
    private volatile Snapshot current;
    private volatile boolean stopped;
    private volatile Throwable failure;
    private volatile long logBytes, flushes, merges;

    // Used by the writer thread only, after the constructor.
    private final Manifest manifest;
    private WriteAheadLog log;
    private long logNumber;
    private long lastFileNumber;
    private long bytesInOlderLogs;
    private final List<Change> unsaved = new ArrayList<>();
    private long nextPeriodicWrite;
    private boolean stopping;
    private Task flush, merge;

    /** Takes ownership of the storage, also if this fails. */
    ProductStore(Storage storage, Durability durability, long flushBytes) throws IOException {
        this.storage = storage;
        this.durability = durability;
        this.flushBytes = flushBytes;
        Manifest opened = null;
        try {
            opened = new Manifest(checkedManifest());
            this.manifest = opened;
            this.recovery = recover();
        } catch (Throwable e) {
            if (current != null) current.close();
            if (log != null) log.close();
            if (opened != null) opened.close();
            storage.close();
            background.shutdown();
            throw e;
        }
        writer = Thread.ofPlatform().name("writer").start(this::writeLoop);
    }

    // ---- startup

    private LogFile checkedManifest() throws IOException {
        List<String> names = storage.list();
        for (String name : names)
            if (!name.equals(Manifest.NAME) && !name.matches("(wal|seg)-\\d{12}"))
                throw new IOException("unexpected file " + name + ": this is not a data directory of this version");
        return storage.openLog(Manifest.NAME);
    }

    private static String file(String kind, long number) {
        return String.format("%s-%012d", kind, number);
    }

    private static long number(String name) {
        return Long.parseLong(name.substring(4));
    }

    private Recovery recover() throws IOException {
        List<String> names = storage.list().stream().filter(n -> !n.equals(Manifest.NAME)).toList();
        Manifest.State state = manifest.state();
        if (state == null) {
            // A new directory: first an empty log, then the manifest that names it. Anything else is
            // an index whose manifest was lost.
            state = new Manifest.State(1, List.of());
            String first = file("wal", 1);
            boolean isNew = names.isEmpty() || names.equals(List.of(first));
            if (isNew) try (LogFile file = storage.openLog(first)) {
                isNew = file.size() == 0;
            }
            if (!isNew) throw new IOException("the manifest is missing or empty, but there is data");
            names = List.of(first);
            manifest.replace(state);
        }
        // The first log in the manifest always exists. If not, a file was lost, or the end of the manifest
        // was damaged and this is an older list.
        if (!names.contains(file("wal", state.firstLog())))
            throw new IOException("log " + state.firstLog() + ", which the manifest names, is missing");
        for (String name : names) lastFileNumber = Math.max(lastFileNumber, number(name));
        var logs = new TreeMap<Long, String>();
        var leftovers = new ArrayList<String>();
        for (String name : names) {
            boolean isLog = name.startsWith("wal");
            if (isLog && number(name) >= state.firstLog()) logs.put(number(name), name);
            else if (isLog || !state.segments().contains(name)) leftovers.add(name);
        }

        var files = new ArrayList<Segment>();
        try {
            for (String name : state.segments()) files.add(openSegment(name));
        } catch (Throwable e) {
            files.forEach(ProductStore::discard);
            throw e;
        }
        Segment.supersedeOldVersions(files, 1);
        current = new Snapshot(1, List.of(), List.of(), files);

        long frames = 0, bytes = 0, discarded = 0;
        for (var entry : logs.entrySet()) {
            if (log != null) {
                bytesInOlderLogs += log.size();
                log.close();
            }
            boolean last = entry.getKey().equals(logs.lastKey());
            log = new WriteAheadLog(storage.openLog(entry.getValue()), last, payload -> apply(Change.decode(payload)));
            logNumber = entry.getKey();
            frames += log.recovery().frames();
            bytes += log.recovery().validBytes();
            discarded += log.recovery().discardedBytes();
        }
        lastFileNumber = Math.max(lastFileNumber, logNumber);
        logBytes = bytesInOlderLogs + log.size();
        // Only now that everything on the list was read. If the list is outdated because the end of the
        // manifest was damaged, a file it names is gone, and what looks left over is the only copy.
        for (String name : leftovers) storage.delete(name);
        return new Recovery(files.size(), frames, bytes, discarded);
    }

    private Segment openSegment(String name) throws IOException {
        Storage.Mapped mapped = storage.map(name);
        try {
            return new Segment(name, mapped.data(), () -> {
                mapped.unmap().run();
                if (obsolete.contains(name)) deleteQuietly(name);
            });
        } catch (Throwable e) {
            mapped.unmap().run();
            throw e;
        }
    }

    /** Closes a segment that never became part of a snapshot. */
    private static void discard(Segment s) {
        s.retain();
        s.release();
    }

    // ---- reading

    Recovery recovery() {
        return recovery;
    }

    /** The current state. The caller must close it. */
    Snapshot snapshot() {
        while (true) {
            Snapshot s = current;
            if (s == null) throw new IllegalStateException("store is closed");
            if (s.tryRetain()) return s;
        }
    }

    /** The latest version, which may be a delete, or null if the product was never seen. */
    public Change get(String id) {
        try (Snapshot s = snapshot()) {
            Segment.Position p = s.find(id.getBytes(StandardCharsets.UTF_8));
            return p == null ? null : p.segment().change(p.doc());
        }
    }

    List<Searcher.Hit> search(Searcher.Query query) {
        try (Snapshot s = snapshot()) {
            return Searcher.search(s, query);
        }
    }

    Stats stats() {
        try (Snapshot s = snapshot()) {
            long products = 0;
            for (Segment segment : s.all) products += segment.docs - segment.dead();
            return new Stats(s.files.size(), s.recent.size() + s.frozen.size(), products, logBytes, flushes, merges);
        }
    }

    long flushes() {
        return flushes;
    }

    long merges() {
        return merges;
    }

    /** Null while the store is healthy. */
    public Throwable failure() {
        return failure;
    }

    // ---- writing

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
            nextPeriodicWrite = System.nanoTime() + PERIOD_NANOS;
            while (!stopping) {
                takeBatch(batch);
                if (!batch.isEmpty()) commit(batch);
                if (durability == Durability.PERIODIC && (stopping || System.nanoTime() >= nextPeriodicWrite)) {
                    writeUnsaved();
                    nextPeriodicWrite = System.nanoTime() + PERIOD_NANOS;
                }
                if (!stopping && durability != Durability.NONE) manageFiles();
            }
        } catch (Throwable e) {
            failure = e;
            for (Request r : batch) r.reply.completeExceptionally(e);
        } finally {
            stopped = true;
            rejectWaiting(null);
        }
    }

    /** Waits for something to do, then takes every request that is ready. The batch may stay empty. */
    private void takeBatch(List<Request> batch) throws InterruptedException {
        batch.clear();
        long chars = 0;
        Request r = durability == Durability.PERIODIC
                ? queue.poll(Math.max(0, nextPeriodicWrite - System.nanoTime()), TimeUnit.NANOSECONDS) : queue.take();
        for (; r != null; r = queue.poll()) {
            if (r == STOP) stopping = true; // finish this batch first
            if (r.change == null) return;
            batch.add(r);
            chars += r.change.id().length() + r.change.title().length();
            if (batch.size() == MAX_BATCH || chars >= MAX_BATCH_CHARS) return;
        }
    }

    private void commit(List<Request> batch) throws IOException {
        var accepted = new ArrayList<Change>();
        var versions = new HashMap<String, Long>();
        var results = new ArrayList<Result>();
        for (Request r : batch) {
            Change c = r.change;
            long version = versions.computeIfAbsent(c.id(), id -> {
                Segment.Position p = current.find(id.getBytes(StandardCharsets.UTF_8));
                return p == null ? 0 : p.segment().version(p.doc());
            });
            boolean applied = c.version() > version;
            if (applied) {
                accepted.add(c);
                versions.put(c.id(), c.version());
            }
            results.add(new Result(applied, applied ? c.version() : version));
        }
        if (!accepted.isEmpty()) {
            if (durability == Durability.SYNC) {
                log.append(Change.encode(accepted));
                logBytes = bytesInOlderLogs + log.size();
            } else if (durability == Durability.PERIODIC) {
                unsaved.addAll(accepted);
            }
            apply(accepted);
        }
        for (int i = 0; i < batch.size(); i++) batch.get(i).reply.complete(results.get(i));
    }

    private void writeUnsaved() throws IOException {
        if (unsaved.isEmpty()) return;
        log.append(Change.encode(unsaved));
        logBytes = bytesInOlderLogs + log.size();
        unsaved.clear();
    }

    /** Makes changes visible, all at once. Also used to replay the log. Older versions are ignored. */
    private void apply(List<Change> changes) {
        Snapshot before = current;
        long sequence = before.sequence + 1;
        var newest = new HashMap<String, Change>();
        for (Change c : changes) newest.merge(c.id(), c, (a, b) -> b.version() > a.version() ? b : a);
        var added = new ArrayList<Change>();
        for (Change c : newest.values()) {
            Segment.Position old = before.find(c.id().getBytes(StandardCharsets.UTF_8));
            if (old != null && old.segment().version(old.doc()) >= c.version()) continue;
            // Readers of the current snapshot still see the old version: its sequence is lower.
            if (old != null) old.segment().supersede(old.doc(), sequence);
            added.add(c);
        }
        if (added.isEmpty()) return;
        added.sort((a, b) -> Segment.compareIds(a.id(), b.id()));

        // Join the new segment with its smaller neighbours, so that a search visits only a few.
        var recent = new ArrayList<>(before.recent);
        var join = new ArrayList<Segment>();
        long size = added.size();
        while (!recent.isEmpty() && recent.getLast().docs <= Math.min(2 * size, MAX_MEMORY_MERGE)) {
            join.add(recent.removeLast());
            size += join.getLast().docs;
        }
        Segment segment = Segment.inMemory(added.iterator());
        if (!join.isEmpty()) {
            join.add(segment);
            segment = Segment.inMemory(Segment.liveChanges(join, sequence));
        }
        recent.add(segment);
        publish(new Snapshot(sequence, recent, before.frozen, before.files));
    }

    private void publish(Snapshot next) {
        Snapshot before = current;
        current = next;
        before.close();
    }

    // ---- files

    private void manageFiles() throws IOException, InterruptedException {
        if (flush != null && (flush.output.isDone() || logBytes >= 4 * flushBytes)) {
            // In the second case writes arrive faster than they can be saved, so make them wait here.
            install(flush, logNumber);
            flush = null; // only now: if this fails, close() releases what the task holds
            flushes++;
        }
        if (merge != null && merge.output.isDone()) {
            install(merge, manifest.state().firstLog());
            merge = null;
            merges++;
        }
        if (flush == null && logBytes >= flushBytes) startFlush();
        if (merge == null) {
            List<Segment> inputs = chooseMerge(current.files);
            if (!inputs.isEmpty()) merge = start(inputs);
        }
    }

    /** Starts a new log. The segments in memory then hold exactly what the older logs hold. */
    private void startFlush() throws IOException {
        writeUnsaved();
        long next = ++lastFileNumber;
        WriteAheadLog newLog = new WriteAheadLog(storage.openLog(file("wal", next)), true, payload -> {
            throw new IOException("a new log is not empty");
        });
        log.close();
        log = newLog;
        logNumber = next;
        bytesInOlderLogs = 0;
        logBytes = log.size();
        Snapshot s = current;
        publish(new Snapshot(s.sequence, List.of(), s.recent, s.files));
        flush = start(current.frozen);
    }

    private Task start(List<Segment> inputs) {
        Snapshot source = snapshot();
        String name = file("seg", ++lastFileNumber);
        var output = new FutureTask<>(() -> {
            storage.write(name, Segment.build(Segment.liveChanges(inputs, source.sequence)));
            return openSegment(name);
        }) {
            /** Runs once isDone() is true. Any earlier, the writer could look, see nothing, and sleep. */
            @Override protected void done() {
                queue.offer(WAKE); // if the queue is full, the writer is awake anyway
            }
        };
        background.execute(output);
        return new Task(source, inputs, output);
    }

    private void install(Task task, long firstLog) throws IOException, InterruptedException {
        Segment output;
        try {
            output = task.output.get();
        } catch (ExecutionException e) {
            throw new IOException("could not write a segment", e.getCause());
        }
        // Products that were replaced while the file was being written.
        for (Segment input : task.inputs)
            for (int doc = 0; doc < input.docs; doc++) {
                long at = input.supersededAt(doc);
                if (at > task.source.sequence)
                    output.supersede(output.find(input.change(doc).id().getBytes(StandardCharsets.UTF_8)), at);
            }
        Snapshot before = current;
        boolean wasFlush = task.inputs == before.frozen;
        var files = new ArrayList<>(before.files);
        files.removeAll(task.inputs);
        files.add(output);
        var oldLogs = new ArrayList<Long>();
        for (long n = manifest.state().firstLog(); n < firstLog; n++) oldLogs.add(n);
        manifest.replace(new Manifest.State(firstLog, files.stream().map(s -> s.name).toList()));

        for (Segment input : task.inputs) if (input.name != null) obsolete.add(input.name);
        publish(new Snapshot(before.sequence, before.recent, wasFlush ? List.of() : before.frozen, files));
        task.source.close();
        for (long n : oldLogs) deleteQuietly(file("wal", n));
    }

    /** A leftover file is harmless: it is not in the manifest, so the next start removes it. */
    private void deleteQuietly(String name) {
        try {
            storage.delete(name);
        } catch (IOException e) {
            // see above
        }
    }

    /** Merges segments of similar size, so that each product is rewritten only a few times. */
    private static List<Segment> chooseMerge(List<Segment> files) {
        var bySize = new ArrayList<>(files);
        bySize.sort(Comparator.comparingInt(s -> s.docs));
        for (int i = 0; i + MERGE_WIDTH <= bySize.size(); i++)
            if (bySize.get(i + MERGE_WIDTH - 1).docs <= 8L * Math.max(1000, bySize.get(i).docs)
                    && bySize.subList(i, i + MERGE_WIDTH).stream().mapToLong(Segment::bytes).sum() <= MAX_MERGE_BYTES)
                return List.copyOf(bySize.subList(i, i + MERGE_WIDTH));
        for (Segment s : files) if (s.dead() > s.docs / 2 && s.bytes() <= MAX_MERGE_BYTES) return List.of(s);
        return List.of();
    }

    // ---- stopping

    /** Runs after {@code stopped} is set, by the writer and by late callers, so no request is left waiting. */
    private void rejectWaiting(Request own) {
        var error = new IOException("store is stopped", failure);
        if (own != null) own.reply.completeExceptionally(error);
        for (Request r; (r = queue.poll()) != null; )
            if (r.change != null) r.reply.completeExceptionally(error);
    }

    /** Finishes the requests already accepted, then stops. Unfinished files are written again next time. */
    @Override public synchronized void close() throws IOException {
        try {
            while (!stopped && !queue.offer(STOP, 100, TimeUnit.MILLISECONDS)) { /* full: wait */ }
            writer.join();
            background.shutdown();
            background.awaitTermination(1, TimeUnit.HOURS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return; // threads may still use the files
        }
        Snapshot last = current;
        if (last == null) return; // closed before
        current = null;
        for (Task task : new Task[] {flush, merge}) {
            if (task == null) continue;
            if (task.output.state() == Future.State.SUCCESS) discard(task.output.resultNow());
            task.source.close();
        }
        last.close();
        log.close();
        manifest.close();
        storage.close();
    }
}
