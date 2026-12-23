package freshindex;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Everything one query sees: a fixed list of segments and the commit it reads at. Later writes
 * neither change it nor wait for it. Release it after use, so that old files can be deleted.
 */
final class Snapshot implements AutoCloseable {
    final long sequence;
    /** Not yet in files, oldest first. {@code frozen} is being written to a file right now. */
    final List<Segment> recent, frozen;
    final List<Segment> files;
    final List<Segment> all;
    private final AtomicInteger references = new AtomicInteger(1);

    Snapshot(long sequence, List<Segment> recent, List<Segment> frozen, List<Segment> files) {
        this.sequence = sequence;
        this.recent = List.copyOf(recent);
        this.frozen = List.copyOf(frozen);
        this.files = List.copyOf(files);
        var segments = new ArrayList<Segment>(recent);
        segments.addAll(frozen);
        segments.addAll(files);
        all = List.copyOf(segments);
        all.forEach(Segment::retain);
    }

    /** The current version of a product, which may be a delete, or null. */
    Segment.Position find(byte[] id) {
        for (Segment s : all) {
            int doc = s.find(id);
            if (doc >= 0 && s.isLive(doc, sequence)) return new Segment.Position(s, doc);
        }
        return null;
    }

    /** False if it was already released for the last time. */
    boolean tryRetain() {
        for (int n; (n = references.get()) > 0; )
            if (references.compareAndSet(n, n + 1)) return true;
        return false;
    }

    @Override public void close() {
        if (references.decrementAndGet() == 0) all.forEach(Segment::release);
    }
}
