package com.tune2ai.studio;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;

import com.tune2ai.sdk.api.KnowledgeApi;
import com.tune2ai.sdk.api.KnowledgeSource;

import com.tune2ai.sdk.services.ingest.DocumentParsers;
import com.tune2ai.sdk.services.ingest.ParseException;
import com.tune2ai.sdk.services.ingest.ParseLimits;
import com.tune2ai.sdk.services.ingest.ParsedDocument;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Connects things on the phone to the SDK's knowledge index: folders and files picked through the
 * system file picker (Storage Access Framework, so Studio needs no storage permission), text and
 * files shared from other apps, and typed notes. Reads text out of each document and hands it to
 * {@link KnowledgeApi}. Call every method from a background thread.
 *
 * <p>PDF text comes from the platform's PdfRenderer on Android 15+ (API 35); older versions skip
 * PDFs. ponytail: add a PDF parser dependency behind {@link #extractText} if older phones need them.
 */
final class KnowledgeConnector {
    interface Progress {
        void update(int done, int total, String current);
    }

    /** What one indexing run did. */
    static final class Summary {
        int added;
        int unchanged;
        int skipped;
        int failed;
        int pdfSkipped;
        /** Files indexed only in part (cut at a limit, or with unreadable pages). */
        int warnings;
        /** Why files were skipped or only partly read, as "name: reason"; the first few. */
        final List<String> notes = new ArrayList<>();
        String lastError;

        void note(String message) {
            if (notes.size() < 8) notes.add(message);
        }

        void add(Summary other) {
            added += other.added;
            unchanged += other.unchanged;
            skipped += other.skipped;
            failed += other.failed;
            pdfSkipped += other.pdfSkipped;
            warnings += other.warnings;
            for (String n : other.notes) note(n);
            if (other.lastError != null) lastError = other.lastError;
        }
    }

    /** Platform PDF text extraction (PdfRenderer.Page.getTextContents) exists from Android 15. */
    static boolean pdfSupported() {
        return android.os.Build.VERSION.SDK_INT >= 35;
    }
    private static final int MAX_PDF_PAGES = 300;

    static final long MAX_FILE_BYTES = 4L * 1024 * 1024;
    /** Office files are zipped XML, so they are allowed to be larger than plain text. */
    static final long OFFICE_MAX_BYTES = 25L * 1024 * 1024;
    private static final long UNPACKED_PART_BYTES = 48L * 1024 * 1024;
    private static final DocumentParsers PARSERS = new DocumentParsers();
    static final int MAX_CHARS = 400_000; // about 500 chunks; keeps one file's indexing under a minute
    private static final int MAX_FILES_PER_FOLDER = 2_000;
    private static final String PREFS = "knowledge";
    private static final String FOLDERS = "folders";

    private static final Set<String> TEXT_EXTENSIONS = new HashSet<>(java.util.Arrays.asList(
            "txt", "md", "markdown", "json", "log", "yaml", "yml", "ini", "conf",
            "cfg", "toml", "rst", "tex", "srt", "vtt", "java", "kt", "kts", "py", "js", "ts", "tsx", "jsx", "c", "h",
            "cpp", "hpp", "cs", "go", "rs", "swift", "rb", "php", "sh", "sql", "gradle", "properties"));

    private final Context context;
    private final KnowledgeApi knowledge;
    private final SharedPreferences prefs;

    KnowledgeConnector(Context context, KnowledgeApi knowledge) {
        this.context = context.getApplicationContext();
        this.knowledge = knowledge;
        this.prefs = this.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ---------- Folders ----------

    /** Connected folder tree URIs, in the order they were added. */
    List<String> folders() {
        List<String> out = new ArrayList<>();
        for (String f : prefs.getString(FOLDERS, "").split("\n")) {
            if (!f.isEmpty() && !out.contains(f)) out.add(f);
        }
        return out;
    }

    /** Keeps read access to the folder across restarts and indexes it. */
    Summary addFolder(Uri tree, Progress progress) {
        context.getContentResolver().takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        List<String> folders = folders();
        if (!folders.contains(tree.toString())) {
            folders.add(tree.toString());
            prefs.edit().putString(FOLDERS, String.join("\n", folders)).apply();
        }
        return syncFolder(tree, progress);
    }

    /** Re-reads every connected folder: changed files are re-indexed, deleted ones removed. */
    Summary refreshFolders(Progress progress) {
        Summary total = new Summary();
        for (String folder : folders()) total.add(syncFolder(Uri.parse(folder), progress));
        return total;
    }

    /** Disconnects a folder and removes everything indexed from it. */
    void removeFolder(String tree) {
        List<String> folders = folders();
        folders.remove(tree);
        prefs.edit().putString(FOLDERS, String.join("\n", folders)).apply();
        for (KnowledgeSource s : knowledge.sourcesBlocking()) {
            if (tree.equals(s.getMetadata().get("folder"))) knowledge.removeBlocking(s.getId());
        }
        try {
            context.getContentResolver().releasePersistableUriPermission(Uri.parse(tree), Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException ignored) {
            // permission already gone
        }
    }

    static String folderName(Uri tree) {
        String id = DocumentsContract.getTreeDocumentId(tree);
        int colon = id.lastIndexOf(':');
        String path = colon >= 0 ? id.substring(colon + 1) : id;
        if (path.isEmpty()) return "Internal storage";
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    private Summary syncFolder(Uri tree, Progress progress) {
        List<Doc> docs = new ArrayList<>();
        try {
            walk(tree, DocumentsContract.getTreeDocumentId(tree), "", docs, progress);
        } catch (RuntimeException e) {
            Summary summary = new Summary();
            summary.failed++;
            summary.lastError = "Could not read " + folderName(tree) + ": " + e.getMessage();
            return summary;
        }
        return syncDocs(tree.toString(), null, docs, progress);
    }

    /**
     * Indexes [docs] as the contents of one scope (a picked folder, or internal storage): new and
     * changed files are (re)indexed, unchanged ones skipped, and files no longer present removed.
     */
    private Summary syncDocs(String scope, String connector, List<Doc> docs, Progress progress) {
        Summary summary = new Summary();
        Map<String, KnowledgeSource> existing = new HashMap<>();
        for (KnowledgeSource s : knowledge.sourcesBlocking()) {
            if (scope.equals(s.getMetadata().get("folder"))) existing.put(s.getId(), s);
        }
        Set<String> seen = new HashSet<>();
        int done = 0;
        for (Doc doc : docs) {
            progress.update(done++, docs.size(), doc.name);
            String id = doc.uri.toString();
            seen.add(id);
            KnowledgeSource old = existing.get(id);
            if (old != null && String.valueOf(doc.modified).equals(old.getMetadata().get("modified"))) { // unchanged
                summary.unchanged++;
                continue;
            }
            Map<String, String> meta = new HashMap<>();
            meta.put("folder", scope);
            meta.put("path", doc.path);
            meta.put("modified", String.valueOf(doc.modified));
            meta.put("kind", "file");
            if (connector != null) meta.put("connector", connector);
            index(doc.uri, doc.name, doc.mime, doc.size, meta, summary, old);
        }
        for (String id : existing.keySet()) {
            if (!seen.contains(id)) knowledge.removeBlocking(id); // deleted since the last sync
        }
        progress.update(docs.size(), docs.size(), "");
        return summary;
    }

    // ---------- Internal storage (All files access) ----------

    static final String STORAGE_SCOPE = "storage";
    private static final int MAX_STORAGE_FILES = 3_000;
    private static final Set<String> SKIP_DIRS = new HashSet<>(java.util.Arrays.asList(
            "Android", "DCIM", "Pictures", "Movies", "Music", "Ringtones", "Alarms", "Notifications", "Podcasts", "Recordings"));

    /** Indexes supported files anywhere in shared storage. Needs All files access (Android 11+). */
    Summary syncStorage(Progress progress) {
        java.io.File root = android.os.Environment.getExternalStorageDirectory();
        List<Doc> docs = new ArrayList<>();
        walkFiles(root, "", docs, progress, 0);
        return syncDocs(STORAGE_SCOPE, "storage", docs, progress);
    }

    /** Removes everything indexed from internal storage. */
    void clearStorage() {
        for (KnowledgeSource s : knowledge.sourcesBlocking()) {
            if (STORAGE_SCOPE.equals(s.getMetadata().get("folder"))) knowledge.removeBlocking(s.getId());
        }
    }

    private void walkFiles(java.io.File dir, String path, List<Doc> out, Progress progress, int depth) {
        java.io.File[] children = dir.listFiles();
        if (children == null || depth > 8) return;
        for (java.io.File f : children) {
            if (out.size() >= MAX_STORAGE_FILES) return;
            String name = f.getName();
            if (name.startsWith(".")) continue;
            if (f.isDirectory()) {
                if (depth == 0 && SKIP_DIRS.contains(name)) continue; // media and app-private areas
                walkFiles(f, path + name + "/", out, progress, depth + 1);
            } else if (supported(name, null)) {
                out.add(new Doc(Uri.fromFile(f), name, path + name, null, f.length(), f.lastModified()));
                if (out.size() % 25 == 0) progress.update(0, 0, "Scanning… " + out.size() + " files found");
            }
        }
    }

    private static final class Doc {
        final Uri uri;
        final String name;
        final String path;
        final String mime;
        final long size;
        final long modified;

        Doc(Uri uri, String name, String path, String mime, long size, long modified) {
            this.uri = uri;
            this.name = name;
            this.path = path;
            this.mime = mime;
            this.size = size;
            this.modified = modified;
        }
    }

    private void walk(Uri tree, String parentId, String path, List<Doc> out, Progress progress) {
        if (out.size() >= MAX_FILES_PER_FOLDER) return;
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId);
        String[] cols = {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        };
        try (Cursor c = context.getContentResolver().query(children, cols, null, null, null)) {
            if (c == null) return;
            while (c.moveToNext() && out.size() < MAX_FILES_PER_FOLDER) {
                String id = c.getString(0);
                String name = c.getString(1);
                String mime = c.getString(2);
                if (name == null || name.startsWith(".")) continue; // hidden files and folders
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    walk(tree, id, path + name + "/", out, progress);
                } else {
                    out.add(new Doc(DocumentsContract.buildDocumentUriUsingTree(tree, id), name, path + name, mime,
                            c.isNull(3) ? -1 : c.getLong(3), c.isNull(4) ? 0 : c.getLong(4)));
                    // Large folders take a while to list; show that something is happening.
                    if (out.size() % 25 == 0) progress.update(0, 0, "Scanning… " + out.size() + " files found");
                }
            }
        }
    }

    // ---------- Files and shares ----------

    /** Indexes picked or shared files. Picked files keep access across restarts when the provider allows it. */
    Summary addFiles(List<Uri> uris, boolean persist, String kind, Progress progress) {
        Summary summary = new Summary();
        ContentResolver resolver = context.getContentResolver();
        int done = 0;
        for (Uri uri : uris) {
            String name = displayName(uri);
            progress.update(done++, uris.size(), name);
            if (persist) {
                try {
                    resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (SecurityException ignored) {
                    // provider does not offer persistable access; the indexed text is still kept
                }
            }
            Map<String, String> meta = new HashMap<>();
            meta.put("kind", kind);
            index(uri, name, resolver.getType(uri), size(uri), meta, summary, existingSource(uri.toString()));
        }
        progress.update(uris.size(), uris.size(), "");
        return summary;
    }

    /** Adds typed or shared text as its own source. */
    KnowledgeSource addNote(String title, String text, String kind) {
        String name = title == null || title.trim().isEmpty() ? firstLine(text) : title.trim();
        Map<String, String> meta = new HashMap<>();
        meta.put("kind", kind);
        return knowledge.addBlocking(kind + ":" + System.currentTimeMillis(), name, text, meta);
    }

    private KnowledgeSource existingSource(String id) {
        for (KnowledgeSource s : knowledge.sourcesBlocking()) if (id.equals(s.getId())) return s;
        return null;
    }

    /**
     * Reads one file into the index and records what happened to it: a checksum of its bytes (a file that was only
     * touched, or copied, is not re-indexed), a version that goes up each time its content changes, its format and
     * number of pages/sheets/slides, and a status. A file read only in part says so, here and in the Sources list.
     */
    private void index(Uri uri, String name, String mime, long size, Map<String, String> meta, Summary summary, KnowledgeSource old) {
        String ext = extension(name);
        if ("pdf".equals(ext) && !pdfSupported()) {
            summary.pdfSkipped++;
            return;
        }
        if (!supported(name, mime)) {
            summary.skipped++;
            return;
        }
        long limit = "pdf".equals(ext) ? 4 * MAX_FILE_BYTES : PARSERS.supports(ext) ? OFFICE_MAX_BYTES : MAX_FILE_BYTES;
        if (size > limit) {
            summary.skipped++;
            summary.note(name + ": larger than " + (limit / (1024 * 1024)) + " MB, not indexed");
            return;
        }
        try {
            String checksum = checksum(uri);
            if (old != null && checksum.equals(old.getMetadata().get("checksum"))) {
                Map<String, String> kept = new HashMap<>(old.getMetadata());
                if (meta.containsKey("modified")) kept.put("modified", meta.get("modified"));
                knowledge.updateMetadataBlocking(old.getId(), kept);
                summary.unchanged++;
                return;
            }
            Extracted ex = extract(uri, ext);
            if (ex.text.trim().isEmpty()) {
                summary.skipped++;
                summary.note(name + ": " + (ex.warnings.isEmpty() ? "no readable text" : ex.warnings.get(0)));
                return;
            }
            meta.put("bytes", String.valueOf(size));
            if (mime != null) meta.put("mime", mime);
            meta.put("checksum", checksum);
            meta.put("format", ex.format);
            if (ex.units > 0) meta.put("units", String.valueOf(ex.units));
            int version = 1;
            if (old != null) {
                try {
                    version = Integer.parseInt(old.getMetadata().getOrDefault("version", "1")) + 1;
                } catch (NumberFormatException ignored) {
                    version = 2;
                }
            }
            meta.put("version", String.valueOf(version));
            meta.put("status", ex.warnings.isEmpty() ? "indexed" : "partial");
            if (!ex.warnings.isEmpty()) meta.put("warnings", String.join("\n", ex.warnings));
            knowledge.addBlocking(uri.toString(), name, ex.text, meta);
            summary.added++;
            if (!ex.warnings.isEmpty()) {
                summary.warnings++;
                summary.note(name + ": " + ex.warnings.get(0));
            }
        } catch (IOException | RuntimeException e) {
            summary.failed++;
            summary.lastError = name + ": " + e.getMessage();
        }
    }

    static boolean supported(String name, String mime) {
        String ext = extension(name);
        return TEXT_EXTENSIONS.contains(ext) || "pdf".equals(ext) || PARSERS.supports(ext) || (mime != null && mime.startsWith("text/"));
    }

    /** What reading a file produced. */
    static final class Extracted {
        String text = "";
        String format = "Text";
        int units;
        final List<String> warnings = new ArrayList<>();
    }

    /** Text of a document with its structure: Office files and tables through the SDK parsers, PDFs per page. */
    Extracted extract(Uri uri, String ext) throws IOException {
        Extracted ex = new Extracted();
        if ("pdf".equals(ext)) {
            pdfText(uri, ex);
        } else if (PARSERS.supports(ext)) {
            try {
                ParsedDocument doc = PARSERS.parse(ext, readBytes(uri, OFFICE_MAX_BYTES), new ParseLimits(MAX_CHARS, UNPACKED_PART_BYTES));
                ex.text = doc.getText();
                ex.format = doc.getFormat();
                ex.units = doc.getUnits();
                ex.warnings.addAll(doc.getWarnings());
            } catch (ParseException e) {
                throw new IOException(e.getMessage(), e);
            }
        } else {
            byte[] bytes = readBytes(uri, MAX_FILE_BYTES);
            String raw = new String(bytes, StandardCharsets.UTF_8);
            if (raw.length() > MAX_CHARS) {
                raw = raw.substring(0, MAX_CHARS);
                ex.warnings.add(ParsedDocument.TRUNCATED + " " + MAX_CHARS + " characters were indexed; the rest of this file was left out.");
            }
            ex.text = raw;
        }
        return ex;
    }

    /** The whole file, or an IOException when it is longer than [max]. */
    private byte[] readBytes(Uri uri, long max) throws IOException {
        try (InputStream in = context.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("could not open");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[1 << 15];
            for (int n; (n = in.read(buf)) > 0; ) {
                out.write(buf, 0, n);
                if (out.size() > max) throw new IOException("larger than " + (max / (1024 * 1024)) + " MB");
            }
            return out.toByteArray();
        }
    }

    /** SHA-256 of the file's bytes, read in a stream so a large file is never held in memory. */
    private String checksum(Uri uri) throws IOException {
        try (InputStream in = context.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("could not open");
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[1 << 16];
            for (int n; (n = in.read(buf)) > 0; ) digest.update(buf, 0, n);
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", b));
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
    }

    /**
     * Text of each page under a "## Page N" heading, so citations name the page. Android 15+.
     * Pages without a text layer (scans) cannot be read yet and are reported as a warning.
     */
    @android.annotation.TargetApi(35)
    private void pdfText(Uri uri, Extracted ex) throws IOException {
        if (!pdfSupported()) throw new IOException("PDF needs Android 15");
        ex.format = "PDF";
        try (android.os.ParcelFileDescriptor fd = context.getContentResolver().openFileDescriptor(uri, "r")) {
            if (fd == null) throw new IOException("could not open");
            StringBuilder out = new StringBuilder();
            int pages;
            int noText = 0;
            boolean cut = false;
            try (android.graphics.pdf.PdfRenderer pdf = new android.graphics.pdf.PdfRenderer(fd)) {
                pages = pdf.getPageCount();
                int limit = Math.min(pages, MAX_PDF_PAGES);
                for (int i = 0; i < limit; i++) {
                    if (out.length() >= MAX_CHARS) {
                        cut = true;
                        break;
                    }
                    try (android.graphics.pdf.PdfRenderer.Page page = pdf.openPage(i)) {
                        StringBuilder text = new StringBuilder();
                        for (android.graphics.pdf.content.PdfPageTextContent t : page.getTextContents()) text.append(t.getText()).append('\n');
                        if (text.toString().trim().isEmpty()) {
                            noText++; // scanned image page: no text layer
                            continue;
                        }
                        out.append("## Page ").append(i + 1).append("\n\n").append(text.toString().trim()).append("\n\n");
                    }
                }
            } catch (SecurityException e) {
                throw new IOException("password-protected PDF");
            }
            ex.units = pages;
            if (pages > MAX_PDF_PAGES) ex.warnings.add(ParsedDocument.TRUNCATED + " " + MAX_PDF_PAGES + " of " + pages + " pages were read.");
            if (cut) ex.warnings.add(ParsedDocument.TRUNCATED + " " + MAX_CHARS + " characters were indexed; the rest of this PDF was left out.");
            if (noText > 0) ex.warnings.add(noText + " of " + pages + " pages are scans with no text and were not indexed (text recognition for scans is not available yet).");
            ex.text = out.length() > MAX_CHARS ? out.substring(0, MAX_CHARS) : out.toString();
        }
    }

    static String extension(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String firstLine(String text) {
        String line = text.trim().split("\n", 2)[0].trim();
        return line.isEmpty() ? "Note" : line.length() > 48 ? line.substring(0, 47) + "…" : line;
    }

    String displayName(Uri uri) {
        try (Cursor c = context.getContentResolver().query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) return c.getString(0);
        } catch (RuntimeException ignored) {
            // fall back to the last path segment
        }
        String last = uri.getLastPathSegment();
        return last == null ? "Document" : last.substring(last.lastIndexOf('/') + 1);
    }

    private long size(Uri uri) {
        try (Cursor c = context.getContentResolver().query(uri, new String[] {OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getLong(0);
        } catch (RuntimeException ignored) {
            // unknown size
        }
        return -1;
    }
}
