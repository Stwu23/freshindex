package freshindex;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.Tokenizer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.store.FSDirectory;

/** The same products in Lucene, for comparison. BM25 parameters are the defaults, as in FreshIndex. */
final class LuceneIndex implements AutoCloseable {
    record Hit(String id, float score) {}

    private final Analyzer analyzer;
    private final FSDirectory directory;
    private final DirectoryReader reader;
    private final IndexSearcher searcher;

    LuceneIndex(Path path, Analyzer analyzer, Iterable<Change> products) throws IOException {
        this.analyzer = analyzer;
        directory = FSDirectory.open(path);
        try (var writer = new IndexWriter(directory, new IndexWriterConfig(analyzer).setRAMBufferSizeMB(256))) {
            for (Change c : products) {
                var document = new Document();
                document.add(new StoredField("id", c.id()));
                document.add(new TextField("title", c.title(), Field.Store.NO));
                writer.addDocument(document);
            }
            writer.commit();
        }
        reader = DirectoryReader.open(directory);
        searcher = new IndexSearcher(reader);
    }

    /** Any word may match, and a repeated word counts twice, as in FreshIndex. */
    List<Hit> search(String text, int limit) throws IOException {
        var query = new BooleanQuery.Builder();
        int words = 0;
        try (TokenStream tokens = analyzer.tokenStream("title", text)) {
            var term = tokens.addAttribute(CharTermAttribute.class);
            tokens.reset();
            for (; tokens.incrementToken(); words++)
                query.add(new TermQuery(new Term("title", term.toString())), BooleanClause.Occur.SHOULD);
            tokens.end();
        }
        var hits = new ArrayList<Hit>();
        if (words == 0) return hits;
        var stored = searcher.storedFields();
        for (var d : searcher.search(query.build(), limit).scoreDocs) hits.add(new Hit(stored.document(d.doc).get("id"), d.score));
        return hits;
    }

    @Override public void close() throws IOException {
        reader.close();
        directory.close();
    }

    /** Lets Lucene index exactly the words that FreshIndex does. */
    static Analyzer sameWords() {
        return new Analyzer() {
            @Override protected TokenStreamComponents createComponents(String field) {
                return new TokenStreamComponents(new Tokenizer() {
                    private final CharTermAttribute term = addAttribute(CharTermAttribute.class);
                    private List<String> words;
                    private int next;

                    @Override public void reset() throws IOException {
                        super.reset();
                        var text = new StringBuilder();
                        char[] buffer = new char[1024];
                        for (int n; (n = input.read(buffer)) > 0; ) text.append(buffer, 0, n);
                        words = new ArrayList<>();
                        freshindex.Analyzer.tokens(text.toString(), words::add);
                        next = 0;
                    }

                    @Override public boolean incrementToken() {
                        clearAttributes();
                        if (next == words.size()) return false;
                        term.append(words.get(next++));
                        return true;
                    }
                });
            }
        };
    }
}
