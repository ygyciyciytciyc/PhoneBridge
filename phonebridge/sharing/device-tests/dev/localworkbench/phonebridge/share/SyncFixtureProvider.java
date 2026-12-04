package dev.localworkbench.phonebridge.share;

import android.content.ContentProvider;
import android.content.Intent;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;

/** Runs in the separate test APK, using only the Android runtime. Serves one generated document. */
public class SyncFixtureProvider extends ContentProvider {
    private File file() { return new File(getContext().getCacheDir(), "fixture-document.bin"); }
    private void checkCaller() {
        if (getContext().getPackageManager().checkSignatures(Process.myUid(), Binder.getCallingUid()) != PackageManager.SIGNATURE_MATCH)
            throw new SecurityException("The signed fixture app is required");
    }
    @Override public boolean onCreate() { return true; }
    @Override public Bundle call(String method, String arg, Bundle extras) {
        checkCaller();
        try {
            if (method.equals("grant-folder") || method.equals("revoke-folder")) {
                if (arg == null || !arg.matches("[a-f0-9-]{36}")) throw new IllegalArgumentException();
                String pkg = getContext().getPackageName();
                File folder = new File(new File(getContext().getCacheDir(), "filesystem-fixtures"), arg);
                Uri tree = DocumentsContract.buildTreeDocumentUri(pkg + ".folders", "root/" + arg);
                int rights = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
                if (method.equals("grant-folder")) {
                    Files.createDirectories(folder.toPath());
                    getContext().grantUriPermission(pkg.substring(0, pkg.length() - 5), tree,
                        rights | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                } else {
                    getContext().revokeUriPermission(tree, rights);
                    try (var files = Files.walk(folder.toPath())) {
                        for (var path : files.sorted(java.util.Comparator.reverseOrder()).collect(java.util.stream.Collectors.toList())) Files.delete(path);
                    }
                }
                return Bundle.EMPTY;
            }
            switch (method) {
                case "first", "second" -> Files.write(file().toPath(), document(method));
                case "clear" -> Files.deleteIfExists(file().toPath());
                default -> throw new IllegalArgumentException("Unknown fixture version");
            }
        } catch (IOException e) { throw new IllegalStateException(e); }
        return Bundle.EMPTY;
    }
    @Override public MatrixCursor query(Uri uri, String[] columns, String selection, String[] args, String order) {
        checkCaller();
        MatrixCursor rows = new MatrixCursor(columns);
        if (!"children".equals(uri.getLastPathSegment())) throw new IllegalArgumentException();
        String id = DocumentsContract.getDocumentId(uri);
        boolean folder = "root".equals(id);
        if (!folder && !"nested".equals(id)) throw new IllegalArgumentException();
        if (!folder && !file().exists()) return rows;
        MatrixCursor.RowBuilder row = rows.newRow();
        for (String column : columns) {
            row.add(switch (column) {
                case Document.COLUMN_DOCUMENT_ID -> folder ? "nested" : "document";
                case Document.COLUMN_DISPLAY_NAME -> folder ? "nested" : "sample.bin";
                case Document.COLUMN_MIME_TYPE -> folder ? Document.MIME_TYPE_DIR : "application/octet-stream";
                case Document.COLUMN_SIZE -> folder ? 0L : file().length();
                case Document.COLUMN_LAST_MODIFIED -> file().lastModified();
                default -> null;
            });
        }
        return rows;
    }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        checkCaller();
        if (!"r".equals(mode) || !"document".equals(DocumentsContract.getDocumentId(uri))) throw new FileNotFoundException();
        return ParcelFileDescriptor.open(file(), ParcelFileDescriptor.MODE_READ_ONLY);
    }
    @Override public String getType(Uri uri) { return "application/octet-stream"; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String where, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String where, String[] args) { throw new UnsupportedOperationException(); }
    public static byte[] document(String version) {
        byte[] bytes = new byte["first".equals(version) ? 8203 : 12671];
        for (int i=0; i<bytes.length; i++) bytes[i] = (byte)(i*17);
        return bytes;
    }
}
