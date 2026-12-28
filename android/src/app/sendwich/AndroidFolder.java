package app.sendwich;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.OpenableColumns;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Only follow child IDs returned by the provider for the user's selected tree. */
final class AndroidFolder implements Store {
    private static final String TEMP_PREFIX = Wire.PART;
    private static final Object COMMIT_LOCK = new Object();
    private static final String[] COLUMNS = {
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED
    };
    private final ContentResolver resolver;
    private final Uri tree;
    private final Uri root;

    AndroidFolder(ContentResolver resolver, Uri tree) {
        this.resolver = resolver;
        this.tree = tree;
        root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
    }

    String name() throws IOException {
        return metadata(resolver, root).name;
    }

    static Entry metadata(ContentResolver resolver, Uri uri) throws IOException {
        String[] projection = { OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE };
        try (Cursor c = resolver.query(uri, projection, null, null, null)) {
            if (c == null || !c.moveToFirst() || c.isNull(0)) throw new IOException("파일 정보를 읽을 수 없어요.");
            return new Entry(c.getString(0), false, c.isNull(1) ? -1 : c.getLong(1), 0);
        }
    }

    private static void checkName(String name) throws IOException {
        if (name == null || name.isEmpty() || name.equals(".") || name.equals("..")
                || name.contains("/") || name.contains("\\") || name.indexOf('\0') >= 0
                || name.startsWith(TEMP_PREFIX)) throw new IOException("사용할 수 없는 파일 이름이에요.");
    }

    private Cursor children(Uri folder) throws IOException {
        Uri uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(folder));
        Cursor c = resolver.query(uri, COLUMNS, null, null, null);
        if (c == null) throw new IOException("폴더를 읽을 수 없어요.");
        return c;
    }

    private Uri child(Uri parent, String name, boolean directory) throws IOException {
        checkName(name);
        String found = null;
        try (Cursor c = children(parent)) {
            while (c.moveToNext()) {
                if (!name.equals(c.getString(1))) continue;
                if (found != null) throw new IOException("이름이 같은 항목이 여러 개예요.");
                if (directory != Document.MIME_TYPE_DIR.equals(c.getString(2))) break;
                found = c.getString(0);
            }
        }
        if (found == null) throw new IOException("파일이나 폴더를 찾을 수 없어요.");
        return DocumentsContract.buildDocumentUriUsingTree(tree, found);
    }

    private Uri folder(String path) throws IOException {
        Uri dir = root;
        if (!path.isEmpty()) {
            for (String part : path.split("/", -1)) dir = child(dir, part, true);
        }
        return dir;
    }

    private Uri parent(String path) throws IOException {
        int last = path.lastIndexOf('/');
        return last < 0 ? root : folder(path.substring(0, last));
    }

    private String leaf(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    @Override public List<Entry> list(String path) throws IOException {
        ArrayList<Entry> result = new ArrayList<>();
        try (Cursor c = children(folder(path))) {
            while (c.moveToNext()) {
                String name = c.getString(1);
                if (name == null || name.startsWith(TEMP_PREFIX)) continue;
                result.add(new Entry(name, Document.MIME_TYPE_DIR.equals(c.getString(2)),
                        c.isNull(3) ? -1 : c.getLong(3), c.isNull(4) ? 0 : c.getLong(4)));
            }
        }
        return result;
    }

    @Override public long size(String path) throws IOException {
        return metadata(resolver, child(parent(path), leaf(path), false)).size;
    }

    @Override public InputStream open(String path) throws IOException {
        InputStream in = resolver.openInputStream(child(parent(path), leaf(path), false));
        if (in == null) throw new IOException("파일을 열 수 없어요.");
        return in;
    }

    private void checkAvailable(Uri parent, String name) throws IOException {
        checkName(name);
        try (Cursor c = children(parent)) {
            while (c.moveToNext()) {
                if (name.equalsIgnoreCase(c.getString(1))) throw new IOException("이미 있는 이름이에요. " + name);
            }
        }
    }

    @Override public void checkUpload(String path) throws IOException {
        checkAvailable(parent(path), leaf(path));
    }

    @Override public void mkdir(String path) throws IOException {
        Uri parent = parent(path);
        String name = leaf(path);
        synchronized (COMMIT_LOCK) {
            checkAvailable(parent, name);
            if (DocumentsContract.createDocument(resolver, parent, Document.MIME_TYPE_DIR, name) == null) {
                throw new IOException("폴더를 만들 수 없어요.");
            }
        }
    }

    interface Writer {
        void write(OutputStream out) throws IOException;
    }

    /** Keep partial transfers out of listings. Only remove our own temporary document on failure. */
    void writeFile(String path, Writer writer) throws IOException {
        Uri parent = parent(path);
        String name = leaf(path);
        checkAvailable(parent, name);
        Uri temp = DocumentsContract.createDocument(resolver, parent, "application/octet-stream",
                TEMP_PREFIX + UUID.randomUUID() + ".part");
        if (temp == null) throw new IOException("임시 파일을 만들 수 없어요.");
        boolean committed = false;
        try {
            try (OutputStream out = resolver.openOutputStream(temp, "w")) {
                if (out == null) throw new IOException("파일에 쓸 수 없어요.");
                writer.write(out);
            }
            synchronized (COMMIT_LOCK) {
                checkAvailable(parent, name);
                if (DocumentsContract.renameDocument(resolver, temp, name) == null) {
                    throw new IOException("저장할 수 없어요. 기기 내부 저장소의 폴더를 선택하세요.");
                }
                committed = true;
            }
        } finally {
            if (!committed) {
                try { DocumentsContract.deleteDocument(resolver, temp); }
                catch (Exception ignored) { /* A provider can revoke access mid-transfer. */ }
            }
        }
    }

    @Override public void save(String path, InputStream data, long size) throws IOException {
        writeFile(path, out -> {
            byte[] buffer = new byte[64 * 1024];
            long done = 0;
            for (int n; (n = data.read(buffer)) != -1; ) {
                done += n;
                if (size >= 0 && done > size) throw new IOException("예상보다 큰 파일이에요.");
                out.write(buffer, 0, n);
            }
            if (size >= 0 && done != size) throw new IOException("전송 도중 파일이 잘렸어요.");
        });
    }
}
