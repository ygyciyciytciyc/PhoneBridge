package dev.localworkbench.phonebridge.share;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;

/** A real SAF provider served by the separate test APK. All bytes live in its private cache. */
public class FolderFixtureProvider extends DocumentsProvider {
    private File root() {
        try { return new File(getContext().getCacheDir(), "filesystem-fixtures").getCanonicalFile(); }
        catch (IOException e) { throw new IllegalStateException(e); }
    }
    private File file(String id) throws FileNotFoundException {
        try {
            File base = root().getCanonicalFile();
            if (!id.startsWith("root/") && !id.equals("root")) throw new FileNotFoundException();
            File f = id.equals("root") ? base : new File(base, id.substring(5)).getCanonicalFile();
            if (!f.toPath().startsWith(base.toPath()) || !f.exists()) throw new FileNotFoundException();
            return f;
        } catch (IOException e) { throw new FileNotFoundException(id); }
    }
    private String id(File f) {
        String suffix = root().toPath().relativize(f.toPath()).toString();
        return suffix.isEmpty() ? "root" : "root/" + suffix;
    }
    private File child(File folder, String name) throws FileNotFoundException {
        if (name.isEmpty() || name.contains("/") || name.equals(".") || name.equals("..")) throw new FileNotFoundException();
        return new File(folder, name);
    }
    @Override public boolean onCreate() { return root().isDirectory() || root().mkdir(); }
    @Override public Cursor queryRoots(String[] projection) {
        MatrixCursor c = new MatrixCursor(projection != null ? projection : new String[]{Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE, Root.COLUMN_FLAGS});
        MatrixCursor.RowBuilder row = c.newRow();
        for (String column : c.getColumnNames()) row.add(switch (column) {
            case Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID -> "root";
            case Root.COLUMN_TITLE -> "PhoneBridge test folders";
            case Root.COLUMN_FLAGS -> Root.FLAG_LOCAL_ONLY | Root.FLAG_SUPPORTS_CREATE;
            default -> null;
        });
        return c;
    }
    private MatrixCursor cursor(String[] projection) {
        return new MatrixCursor(projection != null ? projection : new String[]{Document.COLUMN_DOCUMENT_ID,Document.COLUMN_DISPLAY_NAME,Document.COLUMN_FLAGS,Document.COLUMN_MIME_TYPE,Document.COLUMN_SIZE,Document.COLUMN_LAST_MODIFIED});
    }
    private void append(MatrixCursor c, File f) {
        MatrixCursor.RowBuilder row = c.newRow();
        for (String column : c.getColumnNames()) row.add(switch (column) {
            case Document.COLUMN_DOCUMENT_ID -> id(f);
            case Document.COLUMN_DISPLAY_NAME -> f.getName();
            case Document.COLUMN_SIZE -> f.length();
            case Document.COLUMN_LAST_MODIFIED -> f.lastModified();
            case Document.COLUMN_MIME_TYPE -> f.isDirectory() ? Document.MIME_TYPE_DIR : "application/octet-stream";
            case Document.COLUMN_FLAGS -> Document.FLAG_SUPPORTS_RENAME | Document.FLAG_SUPPORTS_MOVE | Document.FLAG_SUPPORTS_DELETE |
                (f.isDirectory() ? Document.FLAG_DIR_SUPPORTS_CREATE : Document.FLAG_SUPPORTS_WRITE);
            default -> null;
        });
    }
    @Override public Cursor queryDocument(String id, String[] projection) throws FileNotFoundException {
        MatrixCursor c = cursor(projection); append(c, file(id)); return c;
    }
    @Override public Cursor queryChildDocuments(String id, String[] projection, String order) throws FileNotFoundException {
        MatrixCursor c = cursor(projection); File[] children = file(id).listFiles();
        if (children == null) throw new FileNotFoundException();
        for (File child : children) append(c, child);
        return c;
    }
    @Override public boolean isChildDocument(String parent, String doc) {
        try { return file(doc).toPath().startsWith(file(parent).toPath()) && !parent.equals(doc); }
        catch (FileNotFoundException e) { return false; }
    }
    @Override public ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal cancellation) throws FileNotFoundException {
        return ParcelFileDescriptor.open(file(id), ParcelFileDescriptor.parseMode(mode));
    }
    @Override public String createDocument(String parent, String mime, String name) throws FileNotFoundException {
        File f = child(file(parent), name);
        try {
            if (!(Document.MIME_TYPE_DIR.equals(mime) ? f.mkdir() : f.createNewFile())) throw new FileNotFoundException();
            return id(f);
        } catch (IOException e) { throw new FileNotFoundException(); }
    }
    @Override public String renameDocument(String id, String name) throws FileNotFoundException {
        File f = file(id), to = child(f.getParentFile(), name);
        if (to.exists() || !f.renameTo(to)) throw new FileNotFoundException();
        return id(to);
    }
    @Override public String moveDocument(String doc, String source, String target) throws FileNotFoundException {
        File f = file(doc), to = child(file(target), f.getName());
        if (!f.getParentFile().equals(file(source)) || to.exists() || !f.renameTo(to)) throw new FileNotFoundException();
        return id(to);
    }
    @Override public void deleteDocument(String id) throws FileNotFoundException {
        if (id.equals("root") || !file(id).delete()) throw new FileNotFoundException();
    }
}
