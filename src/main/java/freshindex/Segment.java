package freshindex;

import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.zip.CRC32C;

/**
 * An immutable set of products, sorted by id, with an inverted index over their titles. Recent
 * changes are kept in small segments in memory and older ones in files; both use this format:
 *
 * <pre>products (fixed width) | ids and titles | terms (fixed width, sorted) | term text | postings | footer</pre>
 *
 * <p>The only thing that changes is {@code superseded}: the sequence number of the commit that
 * replaced a product. A reader at sequence S ignores products replaced at S or before. So readers
 * at different moments share one segment and each sees exactly one version of every product.
 */
final class Segment {
    private static final int MAGIC = 0x31474553; // "SEG1"
    private static final int DOC = 36, TERM = 24, FOOTER = 36;
    private static final ValueLayout.OfInt INT = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfLong LONG = ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

    /** The file name, or null for a segment in memory. */
    final String name;
    final int docs;
    /** Products that are not deletes, and the total number of words in their titles. */
    final int titles;
    final long words;
    private final MemorySegment data;
    private final Runnable onUnused;
    private final int terms;
    private final long textAt, termsAt, termTextAt, postingsAt;
    private final int[] lengths;
    private final AtomicLongArray superseded;
    private final AtomicInteger dead = new AtomicInteger();
    private final AtomicInteger references = new AtomicInteger();

    Segment(String name, MemorySegment data, Runnable onUnused) throws IOException {
        this.name = name;
        this.data = data;
        this.onUnused = onUnused;
        long footer = data.byteSize() - FOOTER;
        if (footer < 0 || data.get(INT, footer) != MAGIC) throw new IOException(name + " is not a segment");
        if (name != null) { // in memory there was no disk that could damage it
            CRC32C crc = new CRC32C();
            crc.update(data.asSlice(0, data.byteSize() - 4).asByteBuffer());
            if ((int) crc.getValue() != data.get(INT, data.byteSize() - 4)) throw new IOException(name + " is corrupt");
        }
        docs = data.get(INT, footer + 4);
        titles = data.get(INT, footer + 8);
        terms = data.get(INT, footer + 12);
        words = data.get(LONG, footer + 16);
        textAt = (long) docs * DOC;
        termsAt = textAt + data.get(INT, footer + 24);
        termTextAt = termsAt + (long) terms * TERM;
        postingsAt = termTextAt + data.get(INT, footer + 28);
        superseded = new AtomicLongArray(docs);
        lengths = new int[docs];
        for (int d = 0; d < docs; d++) lengths[d] = data.get(INT, (long) d * DOC + 20);
    }

    // ---- building

    private static final class Postings {
        final Bytes bytes = new Bytes(8);
        int count, previous = -1, current = -1, frequency;

        void add(int doc) {
            if (doc == current) {
                frequency++;
                return;
            }
            finish();
            current = doc;
            frequency = 1;
        }

        /** The gap to the previous product, doubled. An odd number means the word occurs once. */
        void finish() {
            if (current < 0) return;
            int gap = current - previous;
            if (frequency == 1) bytes.putVarint(gap << 1 | 1);
            else {
                bytes.putVarint(gap << 1);
                bytes.putVarint(frequency);
            }
            previous = current;
            current = -1;
            count++;
        }
    }

    /** Builds the file content from changes sorted by {@link #compareIds}, one per product. */
    static byte[] build(Iterator<Change> changes) {
        var table = new Bytes(DOC * 64);
        var text = new Bytes(4096);
        var index = new HashMap<String, Postings>();
        int docs = 0, titles = 0;
        long words = 0;
        var length = new int[1];
        while (changes.hasNext()) {
            Change c = changes.next();
            int doc = docs++;
            byte[] id = c.id().getBytes(StandardCharsets.UTF_8);
            byte[] title = c.title().getBytes(StandardCharsets.UTF_8);
            length[0] = 0;
            if (!c.deleted()) {
                titles++;
                Analyzer.tokens(c.title(), t -> {
                    index.computeIfAbsent(t, k -> new Postings()).add(doc);
                    length[0]++;
                });
            }
            words += length[0];
            table.putLong(c.version());
            table.putLong(c.priceCents());
            table.putInt(c.deleted() ? -1 : c.stock());
            table.putInt(length[0]);
            table.putInt(text.size);
            table.putInt(id.length);
            table.putInt(title.length);
            text.put(id, id.length);
            text.put(title, title.length);
        }
        record Term(byte[] text, Postings postings) {}
        var sorted = new ArrayList<Term>(index.size());
        for (Map.Entry<String, Postings> e : index.entrySet()) {
            e.getValue().finish();
            sorted.add(new Term(e.getKey().getBytes(StandardCharsets.UTF_8), e.getValue()));
        }
        sorted.sort((a, b) -> Arrays.compareUnsigned(a.text, b.text));
        var termTable = new Bytes(sorted.size() * TERM);
        var termText = new Bytes(sorted.size() * 8);
        var postings = new Bytes(sorted.size() * 8);
        for (Term t : sorted) {
            termTable.putInt(termText.size);
            termTable.putInt(t.text.length);
            termTable.putInt(t.postings.count);
            termTable.putInt(t.postings.bytes.size);
            termTable.putLong(postings.size);
            termText.put(t.text, t.text.length);
            postings.put(t.postings.bytes.array, t.postings.bytes.size);
        }
        long total = (long) table.size + text.size + termTable.size + termText.size + postings.size + FOOTER;
        var out = new Bytes(Math.toIntExact(total));
        for (Bytes part : List.of(table, text, termTable, termText, postings)) out.put(part.array, part.size);
        out.putInt(MAGIC);
        out.putInt(docs);
        out.putInt(titles);
        out.putInt(sorted.size());
        out.putLong(words);
        out.putInt(text.size);
        out.putInt(termText.size);
        CRC32C crc = new CRC32C();
        crc.update(out.array, 0, out.size);
        out.putInt((int) crc.getValue());
        return out.array;
    }

    static Segment inMemory(Iterator<Change> changes) {
        try {
            return new Segment(null, MemorySegment.ofArray(build(changes)), () -> {});
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    // ---- products

    /** One product in one segment. */
    record Position(Segment segment, int doc) {}

    long version(int doc) {
        return data.get(LONG, (long) doc * DOC);
    }

    long priceCents(int doc) {
        return data.get(LONG, (long) doc * DOC + 8);
    }

    /** -1 for a delete. */
    int stock(int doc) {
        return data.get(INT, (long) doc * DOC + 16);
    }

    int length(int doc) {
        return lengths[doc];
    }

    private long idAt(int doc) {
        return textAt + data.get(INT, (long) doc * DOC + 24);
    }

    private int idLength(int doc) {
        return data.get(INT, (long) doc * DOC + 28);
    }

    Change change(int doc) {
        String id = text(idAt(doc), idLength(doc));
        if (stock(doc) < 0) return Change.delete(id, version(doc));
        String title = text(idAt(doc) + idLength(doc), data.get(INT, (long) doc * DOC + 32));
        return Change.put(id, version(doc), title, priceCents(doc), stock(doc));
    }

    private String text(long at, int length) {
        byte[] bytes = new byte[length];
        MemorySegment.copy(data, ValueLayout.JAVA_BYTE, at, bytes, 0, length);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /** The product's place in this segment, or -1. */
    int find(byte[] id) {
        return search(docs, id, true);
    }

    private int search(int count, byte[] key, boolean ids) {
        MemorySegment wanted = MemorySegment.ofArray(key);
        int low = 0, high = count - 1;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            long at = ids ? idAt(middle) : termTextAt + data.get(INT, termsAt + (long) middle * TERM);
            int length = ids ? idLength(middle) : data.get(INT, termsAt + (long) middle * TERM + 4);
            int order = compare(data, at, length, wanted, 0, key.length);
            if (order == 0) return middle;
            if (order < 0) low = middle + 1;
            else high = middle - 1;
        }
        return -1;
    }

    private static int compare(MemorySegment a, long aAt, int aLength, MemorySegment b, long bAt, int bLength) {
        long i = MemorySegment.mismatch(a, aAt, aAt + aLength, b, bAt, bAt + bLength);
        if (i < 0) return 0;
        if (i == aLength || i == bLength) return Integer.compare(aLength, bLength);
        return Integer.compare(a.get(ValueLayout.JAVA_BYTE, aAt + i) & 0xFF, b.get(ValueLayout.JAVA_BYTE, bAt + i) & 0xFF);
    }

    static int compareIds(Position a, Position b) {
        return compare(a.segment.data, a.segment.idAt(a.doc), a.segment.idLength(a.doc),
                b.segment.data, b.segment.idAt(b.doc), b.segment.idLength(b.doc));
    }

    /** Byte order of UTF-8, which differs from {@link String#compareTo} for some characters. */
    static int compareIds(String a, String b) {
        return Arrays.compareUnsigned(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    // ---- which version is current

    boolean isLive(int doc, long sequence) {
        long s = superseded.get(doc);
        return s == 0 || s > sequence;
    }

    /** 0 while the product is current. */
    long supersededAt(int doc) {
        return superseded.get(doc);
    }

    void supersede(int doc, long sequence) {
        if (superseded.compareAndSet(doc, 0, sequence)) dead.incrementAndGet();
    }

    long bytes() {
        return data.byteSize();
    }

    int dead() {
        return dead.get();
    }

    /** All products of several segments in id order, including replaced ones. */
    private static Iterator<Position> inOrder(List<Segment> segments) {
        var heads = new PriorityQueue<Position>(Math.max(1, segments.size()), Segment::compareIds);
        for (Segment s : segments) if (s.docs > 0) heads.add(new Position(s, 0));
        return new Iterator<>() {
            @Override public boolean hasNext() {
                return !heads.isEmpty();
            }

            @Override public Position next() {
                Position p = heads.remove();
                if (p.doc + 1 < p.segment.docs) heads.add(new Position(p.segment, p.doc + 1));
                return p;
            }
        };
    }

    /** What a reader at this sequence sees, in id order. This is the input for merging segments. */
    static Iterator<Change> liveChanges(List<Segment> segments, long sequence) {
        Iterator<Position> all = inOrder(segments);
        return new Iterator<>() {
            private Position next = advance();

            private Position advance() {
                while (all.hasNext()) {
                    Position p = all.next();
                    if (p.segment.isLive(p.doc, sequence)) return p;
                }
                return null;
            }

            @Override public boolean hasNext() {
                return next != null;
            }

            @Override public Change next() {
                Change c = next.segment.change(next.doc);
                next = advance();
                return c;
            }
        };
    }

    /** After a restart: only the highest version of each product is current. */
    static void supersedeOldVersions(List<Segment> segments, long sequence) {
        Position best = null;
        for (Iterator<Position> all = inOrder(segments); all.hasNext(); ) {
            Position p = all.next();
            if (best == null || compareIds(best, p) != 0) {
                best = p;
            } else if (p.segment.version(p.doc) > best.segment.version(best.doc)) {
                best.segment.supersede(best.doc, sequence);
                best = p;
            } else {
                p.segment.supersede(p.doc, sequence);
            }
        }
    }

    // ---- postings

    /** Walks through the products that contain a word, in order. */
    static final class PostingsReader {
        private final byte[] bytes;
        final int count;
        private int at;
        int doc = -1;
        int frequency;

        private PostingsReader(byte[] bytes, int count) {
            this.bytes = bytes;
            this.count = count;
        }

        /** Moves to the next product. At the end, {@code doc} is Integer.MAX_VALUE. */
        void next() {
            if (at == bytes.length) {
                doc = Integer.MAX_VALUE;
                return;
            }
            int v = varint();
            doc += v >>> 1;
            frequency = (v & 1) != 0 ? 1 : varint();
        }

        private int varint() {
            int b = bytes[at++];
            int v = b & 0x7F;
            for (int shift = 7; b < 0; shift += 7) {
                b = bytes[at++];
                v |= (b & 0x7F) << shift;
            }
            return v;
        }
    }

    /** Null if no product contains the word. */
    PostingsReader postings(byte[] term) {
        int t = search(terms, term, false);
        if (t < 0) return null;
        long entry = termsAt + (long) t * TERM;
        byte[] bytes = new byte[data.get(INT, entry + 12)];
        MemorySegment.copy(data, ValueLayout.JAVA_BYTE, postingsAt + data.get(LONG, entry + 16), bytes, 0, bytes.length);
        return new PostingsReader(bytes, data.get(INT, entry + 8));
    }

    // ---- lifetime: a file may be unmapped and deleted only when no reader uses it

    void retain() {
        references.incrementAndGet();
    }

    void release() {
        if (references.decrementAndGet() == 0) onUnused.run();
    }
}
