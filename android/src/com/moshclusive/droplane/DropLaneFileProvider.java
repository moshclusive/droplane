package com.moshclusive.droplane;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;

public class DropLaneFileProvider extends ContentProvider {
    public static final String AUTHORITY = "com.moshclusive.droplane.files";

    public static Uri uriForFile(File file) {
        try {
            File extRoot = Environment.getExternalStorageDirectory();
            String extCanon = extRoot.getCanonicalPath();
            String fileCanon = file.getCanonicalPath();
            if (fileCanon.startsWith(extCanon + File.separator)) {
                String rel = fileCanon.substring(extCanon.length() + 1).replace('\\', '/');
                return new Uri.Builder()
                    .scheme("content")
                    .authority(AUTHORITY)
                    .appendPath("ext")
                    .appendEncodedPath(Uri.encode(rel, "/"))
                    .build();
            }
        } catch (IOException ignored) {}
        return new Uri.Builder()
            .scheme("content")
            .authority(AUTHORITY)
            .appendPath("dl")
            .appendPath(file.getName())
            .build();
    }

    private File resolveSafe(Uri uri) throws FileNotFoundException {
        String rawPath = uri.getPath();
        if (rawPath == null || rawPath.isEmpty()) throw new FileNotFoundException();
        String rel = rawPath.startsWith("/") ? rawPath.substring(1) : rawPath;
        File base;
        String targetRel;
        if (rel.startsWith("ext/")) {
            base = Environment.getExternalStorageDirectory();
            targetRel = rel.substring(4);
        } else if (rel.startsWith("dl/")) {
            base = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DropLane");
            targetRel = rel.substring(3);
        } else {
            base = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "DropLane");
            targetRel = new File(rel).getName();
        }
        File target = new File(base, targetRel);
        try {
            String baseCanon = base.getCanonicalPath();
            String targetCanon = target.getCanonicalPath();
            if (!targetCanon.equals(baseCanon) && !targetCanon.startsWith(baseCanon + File.separator)) {
                throw new FileNotFoundException();
            }
        } catch (IOException e) {
            throw new FileNotFoundException();
        }
        return target;
    }

    @Override public boolean onCreate() { return true; }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File f = resolveSafe(uri);
        if (!f.exists() || !f.isFile()) throw new FileNotFoundException(f.getAbsolutePath());
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        String seg = uri.getLastPathSegment();
        if (seg != null) {
            int dot = seg.lastIndexOf('.');
            if (dot >= 0 && dot + 1 < seg.length()) {
                String ext = seg.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
                String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                if (mime != null && !mime.isEmpty()) return mime;
            }
        }
        return "application/octet-stream";
    }

    @Override
    public Cursor query(Uri uri, String[] proj, String sel, String[] selArgs, String sort) {
        String[] cols = proj != null ? proj : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor mc = new MatrixCursor(cols, 1);
        try {
            File f = resolveSafe(uri);
            Object[] row = new Object[cols.length];
            for (int i = 0; i < cols.length; i++) {
                if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) row[i] = f.getName();
                else if (OpenableColumns.SIZE.equals(cols[i])) row[i] = f.length();
            }
            mc.addRow(row);
        } catch (Exception ignored) {}
        return mc;
    }

    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
