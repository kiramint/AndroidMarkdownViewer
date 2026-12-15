package com.folio.markdown;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

final class DocumentSet implements AutoCloseable {
    static final long MARKDOWN_LIMIT = 8L * 1024 * 1024;
    static final long IMAGE_LIMIT = 64L * 1024 * 1024;
    private static final long ZIP_LIMIT = 256L * 1024 * 1024;
    private static final int ENTRY_LIMIT = 20_000;

    enum Kind { FILE, FOLDER, ZIP }
    record Entry(Uri uri, ZipEntry zipEntry, long size) {}
    record Directory(String id, String prefix) {}

    final String id = UUID.randomUUID().toString();
    final String name;
    final Kind kind;
    final Uri origin;
    final List<String> documents;
    private final ContentResolver resolver;
    private final Map<String, Entry> entries;
    private final File zipCopy;
    private final ZipFile zip;

    private DocumentSet(ContentResolver resolver, Uri origin, Kind kind, String name,
                        Map<String, Entry> entries, File zipCopy, ZipFile zip) throws IOException {
        this.resolver = resolver;
        this.origin = origin;
        this.kind = kind;
        this.name = name;
        this.entries = entries;
        this.zipCopy = zipCopy;
        this.zip = zip;
        documents = new ArrayList<>();
        for (String path : entries.keySet()) {
            if (isMarkdown(path)) documents.add(path);
        }
        if (documents.isEmpty()) throw new IOException("没有找到 .md 或 .markdown 文件。");
        documents.sort(Comparator.comparingInt(DocumentSet::depth)
                .thenComparing(path -> !isReadme(path))
                .thenComparing(String.CASE_INSENSITIVE_ORDER)
                .thenComparing(Comparator.naturalOrder()));
    }

    static DocumentSet open(ContentResolver resolver, File cache, Uri uri, String declaredType,
                            boolean folder) throws IOException {
        if (!"content".equals(uri.getScheme()) && !"file".equals(uri.getScheme())) {
            throw new IOException("请选择 Android 文件管理器提供的文件。");
        }
        if (folder) return openTree(resolver, uri);
        String name = fileName(resolver, uri);
        if (lower(name).endsWith(".zip")) return openZip(resolver, cache, uri, name);
        if (!isMarkdown(name)) {
            String type = declaredType;
            if (!isZipType(type) && !isMarkdownType(type) && "content".equals(uri.getScheme())) {
                type = resolver.getType(uri);
            }
            if (isZipType(type)) return openZip(resolver, cache, uri, name);
            if (isMarkdownType(type)) {
                name = (name.isEmpty() ? "文档" : name) + ".md";
            } else {
                throw new IOException("请选择 .md、.markdown 或包含 Markdown 的 ZIP 文件。");
            }
        }
        return new DocumentSet(resolver, uri, Kind.FILE, name,
                Map.of(name, new Entry(uri, null, -1)), null, null);
    }

    private static DocumentSet openZip(ContentResolver resolver, File cache, Uri uri,
                                       String name) throws IOException {
        File copy = File.createTempFile("folio-", ".zip", cache);
        ZipFile archive = null;
        boolean opened = false;
        try {
            try (InputStream input = limit(openUri(resolver, uri), ZIP_LIMIT);
                 FileOutputStream output = new FileOutputStream(copy)) {
                byte[] buffer = new byte[32 * 1024];
                int count;
                while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            }
            try {
                archive = new ZipFile(copy, StandardCharsets.UTF_8);
            } catch (ZipException invalidUtf8OrArchive) {
                // Unicode-flagged entries still use UTF-8. Older archives can declare CP437 names.
                archive = new ZipFile(copy, Charset.forName("CP437"));
            }
            if (archive.size() > ENTRY_LIMIT) throw new IOException("ZIP 内的条目数量过多。");
            Map<String, Entry> entries = new HashMap<>();
            Enumeration<? extends ZipEntry> iterator = archive.entries();
            while (iterator.hasMoreElements()) {
                ZipEntry entry = iterator.nextElement();
                if (entry.isDirectory()) continue;
                String path = archivePath(entry.getName());
                if (path == null || path.startsWith("__MACOSX/") || path.startsWith("._")
                        || path.contains("/._")) continue;
                if (isMarkdown(path) || imageType(path) != null) {
                    entries.putIfAbsent(path, new Entry(null, entry, entry.getSize()));
                }
            }
            DocumentSet result = new DocumentSet(resolver, uri, Kind.ZIP, name, entries, copy, archive);
            opened = true;
            return result;
        } finally {
            if (!opened) {
                try {
                    if (archive != null) archive.close();
                } finally {
                    copy.delete();
                }
            }
        }
    }

    private static DocumentSet openTree(ContentResolver resolver, Uri tree) throws IOException {
        String root = DocumentsContract.getTreeDocumentId(tree);
        Uri rootUri = DocumentsContract.buildDocumentUriUsingTree(tree, root);
        ArrayDeque<Directory> queue = new ArrayDeque<>();
        queue.add(new Directory(root, ""));
        String[] columns = { DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE };
        Map<String, Entry> entries = new HashMap<>();
        int visited = 0;
        while (!queue.isEmpty()) {
            Directory directory = queue.removeFirst();
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, directory.id());
            try (Cursor cursor = resolver.query(children, columns, null, null, null)) {
                if (cursor == null) throw new IOException("无法读取所选文件夹。");
                while (cursor.moveToNext()) {
                    if (++visited > ENTRY_LIMIT) throw new IOException("文件夹内的条目数量过多。");
                    String id = cursor.getString(0);
                    String label = cursor.getString(1);
                    if (id == null || !validSegment(label)) continue;
                    String path = directory.prefix() + label;
                    if (DocumentsContract.Document.MIME_TYPE_DIR.equals(cursor.getString(2))) {
                        if (depth(path) < 24) queue.add(new Directory(id, path + "/"));
                    } else if (isMarkdown(path) || imageType(path) != null) {
                        Uri item = DocumentsContract.buildDocumentUriUsingTree(tree, id);
                        long size = cursor.isNull(3) ? -1 : cursor.getLong(3);
                        entries.putIfAbsent(path, new Entry(item, null, size));
                    }
                }
            }
        }
        return new DocumentSet(resolver, tree, Kind.FOLDER, fileName(resolver, rootUri),
                entries, null, null);
    }

    String matchingDocument(Uri original, String filename) {
        if (original != null && origin.getAuthority().equals(original.getAuthority())) {
            try {
                String originalId = DocumentsContract.getDocumentId(original);
                for (String path : documents) {
                    if (originalId.equals(DocumentsContract.getDocumentId(entries.get(path).uri()))) return path;
                }
            } catch (IllegalArgumentException ignored) {
                // A provider can expose a stream URI instead of a DocumentsContract URI.
            }
        }
        String match = null;
        for (String path : documents) {
            if (!leaf(path).equals(filename)) continue;
            if (match != null) return null;
            match = path;
        }
        return match;
    }

    InputStream read(String path, long maximum) throws IOException {
        Entry entry = entries.get(path);
        if (entry == null || entry.size() > maximum) throw new IOException("文件无法读取。");
        InputStream input = zip == null ? openUri(resolver, entry.uri()) : zip.getInputStream(entry.zipEntry());
        if (input == null) throw new IOException("文件无法读取。");
        return limit(input, maximum);
    }

    private static InputStream openUri(ContentResolver resolver, Uri uri) throws IOException {
        if ("file".equals(uri.getScheme())) return new FileInputStream(new File(uri.getPath()));
        InputStream input = resolver.openInputStream(uri);
        if (input == null) throw new IOException("文件无法读取。");
        return input;
    }

    private static InputStream limit(InputStream input, long maximum) {
        return new FilterInputStream(input) {
            private long remaining = maximum;

            @Override public int read() throws IOException {
                int value = in.read();
                if (value != -1 && remaining-- <= 0) throw new IOException("文件超过读取上限。");
                return value;
            }

            @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                int count = in.read(bytes, offset, (int) Math.min(length, Math.max(1, remaining)));
                if (count > remaining) throw new IOException("文件超过读取上限。");
                if (count > 0) remaining -= count;
                return count;
            }
        };
    }

    static boolean isMarkdown(String name) {
        return lower(name).endsWith(".md") || lower(name).endsWith(".markdown")
                || lower(name).endsWith(".mdown") || lower(name).endsWith(".mkd");
    }

    private static boolean isReadme(String path) {
        return lower(leaf(path)).startsWith("readme.");
    }

    private static int depth(String path) {
        return (int) path.chars().filter(c -> c == '/').count();
    }

    static String imageType(String path) {
        String name = lower(path);
        int dot = name.lastIndexOf('.');
        if (dot == -1) return null;
        return switch (name.substring(dot + 1)) {
            case "png", "apng" -> "image/png";
            case "jpg", "jpeg", "jfif" -> "image/jpeg";
            case "gif" -> "image/gif";
            case "webp" -> "image/webp";
            case "svg" -> "image/svg+xml";
            case "bmp" -> "image/bmp";
            case "avif" -> "image/avif";
            case "ico" -> "image/x-icon";
            default -> null;
        };
    }

    static boolean isMarkdownType(String type) {
        return "text/markdown".equals(type) || "text/x-markdown".equals(type)
                || "application/markdown".equals(type);
    }

    static boolean isZipType(String type) {
        return "application/zip".equals(type) || "application/x-zip".equals(type)
                || "application/x-zip-compressed".equals(type);
    }

    static String leaf(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    private static String lower(String value) {
        return value.toLowerCase(Locale.ROOT);
    }

    private static String fileName(ContentResolver resolver, Uri uri) {
        if ("content".equals(uri.getScheme())) {
            try (Cursor cursor = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    String name = cursor.getString(0);
                    if (validSegment(name)) return name;
                }
            } catch (IllegalArgumentException ignored) {
                // Some content providers only expose a stream and a last path segment.
            }
        }
        String segment = uri.getLastPathSegment();
        if (segment == null) return "";
        String name = leaf(segment);
        return validSegment(name) ? name : "";
    }

    static boolean validSegment(String part) {
        return part != null && !part.isEmpty() && !part.equals(".") && !part.equals("..")
                && part.indexOf('/') < 0 && part.indexOf('\\') < 0 && part.indexOf('\0') < 0;
    }

    private static String archivePath(String name) {
        if (name.startsWith("/") || name.startsWith("\\") || name.matches("^[A-Za-z]:.*")) return null;
        List<String> parts = new ArrayList<>();
        for (String part : name.replace('\\', '/').split("/")) {
            if (part.equals(".")) continue;
            if (!validSegment(part)) return null;
            parts.add(part);
        }
        return parts.isEmpty() ? null : String.join("/", parts);
    }

    @Override public void close() {
        try {
            if (zip != null) zip.close();
        } catch (IOException ignored) {
        } finally {
            if (zipCopy != null) zipCopy.delete();
        }
    }
}
