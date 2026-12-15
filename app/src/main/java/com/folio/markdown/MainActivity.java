package com.folio.markdown;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.BadParcelableException;
import android.os.Build;
import android.os.Bundle;
import android.os.Parcelable;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MainActivity extends Activity {
    private static final String HOST = "folio.invalid";
    // The reader origin is intercepted locally. An HTTP origin also allows images from HTTP servers.
    private static final String READER_SCHEME = "http";
    private static final int PICK_FILE = 1;
    private static final int PICK_FOLDER = 2;
    private static final int PAPER = Color.rgb(248, 246, 240);
    private static final int INK = Color.rgb(34, 41, 35);
    private static final int MUTED = Color.rgb(89, 102, 94);
    private static final int GREEN = Color.rgb(40, 87, 71);
    private static final int BORDER = Color.rgb(217, 222, 213);

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ArrayDeque<Uri> history = new ArrayDeque<>();
    private volatile DocumentSet documents;
    private LinearLayout root;
    private TextView status;
    private TextView title;
    private WebView web;
    private Uri currentPage;
    private AlertDialog sharedFilePicker;
    private int requestVersion;
    private boolean busy;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (Build.VERSION.SDK_INT >= 35) {
            getWindow().setDecorFitsSystemWindows(false);
        }
        root = column();
        root.setBackgroundColor(PAPER);
        if (Build.VERSION.SDK_INT >= 35) {
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                var safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
                return insets;
            });
        }
        setContentView(root);
        root.post(() -> {
            var bars = getWindow().getInsetsController();
            if (bars != null) {
                int light = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                bars.setSystemBarsAppearance(light, light);
            }
        });
        showHome();
        if (state != null && state.getString("origin") != null) {
            open(Uri.parse(state.getString("origin")), state.getString("type"),
                    state.getBoolean("folder"), state.getString("path"), null);
        } else {
            accept(getIntent());
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (sharedFilePicker != null) sharedFilePicker.dismiss();
        setIntent(intent);
        accept(intent);
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        DocumentSet active = documents;
        if (active == null) return;
        state.putString("origin", active.origin.toString());
        state.putBoolean("folder", active.kind == DocumentSet.Kind.FOLDER);
        state.putString("type", active.kind == DocumentSet.Kind.ZIP ? "application/zip"
                : active.kind == DocumentSet.Kind.FILE ? "text/markdown" : null);
        state.putString("path", currentPage == null ? null : entryPath(currentPage, active));
    }

    private void accept(Intent intent) {
        String action = intent.getAction();
        if (Intent.ACTION_VIEW.equals(action) && intent.getData() != null) {
            openIncomingFile(intent.getData(), intent);
        } else if (Intent.ACTION_SEND.equals(action) || Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            List<Uri> files = sharedFiles(intent, Intent.ACTION_SEND_MULTIPLE.equals(action));
            if (files.isEmpty()) {
                toast("请在分享来源中选择 Markdown 或 ZIP 文件。");
            } else if (files.size() == 1) {
                openIncomingFile(files.get(0), intent);
            } else {
                chooseSharedFile(files, intent);
            }
        }
    }

    private void openIncomingFile(Uri uri, Intent intent) {
        rememberGrant(uri, intent.getFlags());
        open(uri, intent.getType(), false, null, null);
    }

    private static List<Uri> sharedFiles(Intent intent, boolean multiple) {
        Set<Uri> files = new LinkedHashSet<>();
        try {
            if (multiple) {
                List<?> streams = Build.VERSION.SDK_INT >= 33
                        ? intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri.class)
                        : intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                if (streams != null) streams.forEach(item -> addSharedUri(files, item));
            } else {
                Parcelable stream = Build.VERSION.SDK_INT >= 33
                        ? intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class)
                        : intent.getParcelableExtra(Intent.EXTRA_STREAM);
                addSharedUri(files, stream);
            }
        } catch (BadParcelableException ignored) {
            // The sender may still have supplied a readable URI in ClipData.
        }

        ClipData clip = intent.getClipData();
        if (files.isEmpty() && clip != null) {
            for (int index = 0; index < clip.getItemCount(); index++) {
                addSharedUri(files, clip.getItemAt(index).getUri());
            }
        }
        if (files.isEmpty()) addSharedUri(files, intent.getData());
        return List.copyOf(files);
    }

    private static void addSharedUri(Set<Uri> files, Object value) {
        if (value instanceof Uri uri && ("content".equals(uri.getScheme()) || "file".equals(uri.getScheme()))) {
            files.add(uri);
        }
    }

    private void chooseSharedFile(List<Uri> files, Intent intent) {
        int version = ++requestVersion;
        busy = true;
        worker.execute(() -> {
            String[] names = new String[files.size()];
            for (int index = 0; index < files.size(); index++) {
                String name;
                try {
                    name = DocumentSet.fileName(getContentResolver(), files.get(index));
                } catch (RuntimeException unavailable) {
                    name = "";
                }
                names[index] = name.isEmpty() ? "文件 " + (index + 1) : name;
            }
            runOnUiThread(() -> {
                if (isDestroyed() || version != requestVersion) return;
                busy = false;
                sharedFilePicker = new AlertDialog.Builder(this).setTitle("打开分享的文件")
                        .setItems(names, (dialog, index) -> openIncomingFile(files.get(index), intent))
                        .setNegativeButton("取消", null).create();
                sharedFilePicker.setOnDismissListener(dialog -> {
                    if (sharedFilePicker == dialog) sharedFilePicker = null;
                });
                sharedFilePicker.show();
            });
        });
    }

    private void pickFile() {
        if (busy) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
                .addCategory(Intent.CATEGORY_OPENABLE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        launchPicker(intent, PICK_FILE);
    }

    private void pickFolder() {
        if (busy) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        launchPicker(intent, PICK_FOLDER);
    }

    private void launchPicker(Intent intent, int code) {
        try {
            startActivityForResult(intent, code);
        } catch (ActivityNotFoundException error) {
            toast("设备没有可用的系统文件选择器。");
        }
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        if (code != PICK_FILE && code != PICK_FOLDER) return;
        Uri uri = data.getData();
        rememberGrant(uri, data.getFlags());
        DocumentSet previous = documents;
        boolean attach = code == PICK_FOLDER && previous != null && previous.kind == DocumentSet.Kind.FILE;
        open(uri, data.getType(), code == PICK_FOLDER, attach ? previous.name : null,
                attach ? previous.origin : null);
    }

    private void rememberGrant(Uri uri, int flags) {
        if ((flags & Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) == 0) return;
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException ignored) {
            // A temporary read grant still allows this viewing session.
        }
    }

    private void open(Uri uri, String type, boolean folder, String preferred, Uri original) {
        final int version = ++requestVersion;
        busy = true;
        if (status != null) status.setText("正在读取…");
        worker.execute(() -> {
            try {
                DocumentSet loaded = DocumentSet.open(getContentResolver(), getCacheDir(), uri, type, folder);
                String selected;
                if (original != null) {
                    selected = loaded.matchingDocument(original, preferred);
                } else {
                    selected = preferred != null && loaded.documents.contains(preferred) ? preferred : null;
                }
                runOnUiThread(() -> {
                    if (isDestroyed() || version != requestVersion) {
                        loaded.close();
                        return;
                    }
                    busy = false;
                    DocumentSet previous = documents;
                    disposeWeb();
                    documents = loaded;
                    if (previous != null) previous.close();
                    showReader(loaded, selected == null ? loaded.documents.get(0) : selected);
                    if (selected == null && loaded.documents.size() > 1) showDocuments();
                });
            } catch (IOException | RuntimeException error) {
                runOnUiThread(() -> {
                    if (isDestroyed() || version != requestVersion) return;
                    busy = false;
                    String message;
                    if (error instanceof java.util.zip.ZipException) {
                        message = "无法读取 ZIP。请确认压缩包完整且没有加密。";
                    } else if (error instanceof SecurityException) {
                        message = "文件访问权限已失效，请通过系统文件选择器重新打开。";
                    } else {
                        message = error.getLocalizedMessage();
                        if (message == null || !message.matches(".*[\u4e00-\u9fff].*")) {
                            message = "无法读取所选文件或文件夹。";
                        }
                    }
                    if (status != null) status.setText(message);
                    else new AlertDialog.Builder(this).setMessage(message)
                            .setPositiveButton("确定", null).show();
                });
            }
        });
    }

    private void showHome() {
        root.removeAllViews();
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout body = column();
        body.setPadding(dp(27), dp(24), dp(27), dp(36));
        body.setGravity(Gravity.CENTER_VERTICAL);
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, -1));

        ImageView icon = new ImageView(this);
        icon.setImageResource(com.folio.markdown.R.drawable.ic_folio);
        body.addView(icon, new LinearLayout.LayoutParams(dp(58), dp(58)));
        TextView headline = label("折页 Markdown", 34, INK, true);
        addWithMargin(body, headline, 21);
        TextView intro = label("打开 Markdown 文档，阅读公式、表格和插图。", 16, MUTED, false);
        intro.setLineSpacing(dp(3), 1);
        addWithMargin(body, intro, 8);

        TextView file = button("打开文件", true);
        file.setOnClickListener(view -> pickFile());
        addWithMargin(body, file, 29);
        TextView folder = button("打开文件夹", false);
        folder.setOnClickListener(view -> pickFolder());
        addWithMargin(body, folder, 10);

        status = label("支持 .md、.markdown 和 ZIP。文档引用了本地图片时，可打开包含文档和图片的文件夹。", 13, MUTED, false);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setLineSpacing(dp(4), 1);
        addWithMargin(body, status, 18);
    }

    private void showReader(DocumentSet set, String path) {
        root.removeAllViews();
        status = null;
        history.clear();

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(7), 0, dp(7), 0);
        root.addView(bar, new LinearLayout.LayoutParams(-1, dp(62)));

        TextView back = action("‹", 30);
        back.setContentDescription("返回");
        back.setOnClickListener(view -> onBackPressed());
        bar.addView(back, new LinearLayout.LayoutParams(dp(40), dp(48)));

        LinearLayout captions = column();
        captions.setGravity(Gravity.CENTER_VERTICAL);
        bar.addView(captions, new LinearLayout.LayoutParams(0, -1, 1));
        title = label("", 15, INK, true);
        title.setSingleLine();
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        captions.addView(title, new LinearLayout.LayoutParams(-1, -2));
        TextView subtitle = label(set.kind == DocumentSet.Kind.FILE ? "Markdown" : set.name, 12, MUTED, false);
        subtitle.setSingleLine();
        subtitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        captions.addView(subtitle, new LinearLayout.LayoutParams(-1, -2));

        if (set.kind == DocumentSet.Kind.FILE) {
            TextView assets = action("图片目录", 13);
            assets.setOnClickListener(view -> pickFolder());
            bar.addView(assets);
        } else if (set.documents.size() > 1) {
            TextView list = action("文档", 13);
            list.setOnClickListener(view -> showDocuments());
            bar.addView(list);
        }
        TextView more = action("⋮", 25);
        more.setContentDescription("打开其他文档");
        more.setOnClickListener(view -> {
            android.widget.PopupMenu menu = new android.widget.PopupMenu(this, view);
            menu.getMenu().add("打开文件").setOnMenuItemClickListener(item -> {
                pickFile();
                return true;
            });
            menu.getMenu().add("打开文件夹").setOnMenuItemClickListener(item -> {
                pickFolder();
                return true;
            });
            menu.show();
        });
        bar.addView(more, new LinearLayout.LayoutParams(dp(42), dp(48)));
        View line = new View(this);
        line.setBackgroundColor(BORDER);
        root.addView(line, new LinearLayout.LayoutParams(-1, dp(1)));

        web = new WebView(this);
        web.setBackgroundColor(PAPER);
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setTextZoom(getResources().getConfiguration().fontScale > 1
                ? Math.round(100 * getResources().getConfiguration().fontScale) : 100);
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true);
        }
        web.setWebViewClient(new ReaderClient());
        root.addView(web, new LinearLayout.LayoutParams(-1, 0, 1));
        navigate(documentUri(set, path), false);
    }

    private void showDocuments() {
        DocumentSet loaded = documents;
        if (loaded == null) return;
        String path = currentPage == null ? null : entryPath(currentPage, loaded);
        String[] labels = loaded.documents.toArray(new String[0]);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("选择文档")
                .setSingleChoiceItems(labels, loaded.documents.indexOf(path), (choice, index) -> {
                    choice.dismiss();
                    navigate(documentUri(loaded, labels[index]), true);
                })
                .setNegativeButton("关闭", null).create();
        dialog.show();
    }

    private void navigate(Uri uri, boolean addToHistory) {
        DocumentSet active = documents;
        if (active == null || web == null) return;
        String path = entryPath(uri, active);
        if (!active.documents.contains(path)) {
            toast("找不到这个 Markdown 文档。");
            return;
        }
        if (addToHistory && currentPage != null && !currentPage.equals(uri)) history.push(currentPage);
        currentPage = uri;
        title.setText(DocumentSet.leaf(path));
        web.loadUrl(uri.toString());
    }

    @Override public void onBackPressed() {
        if (!history.isEmpty()) {
            navigate(history.pop(), false);
        } else if (documents != null || busy) {
            requestVersion++;
            busy = false;
            disposeWeb();
            DocumentSet previous = documents;
            documents = null;
            if (previous != null) previous.close();
            showHome();
        } else {
            super.onBackPressed();
        }
    }

    private void disposeWeb() {
        currentPage = null;
        if (web == null) return;
        root.removeView(web);
        web.stopLoading();
        web.destroy();
        web = null;
    }

    @Override protected void onDestroy() {
        disposeWeb();
        DocumentSet previous = documents;
        documents = null;
        if (previous != null) previous.close();
        worker.shutdown();
        super.onDestroy();
    }

    private static Uri documentUri(DocumentSet set, String path) {
        Uri.Builder url = new Uri.Builder().scheme(READER_SCHEME).authority(HOST).appendPath("read").appendPath(set.id);
        for (String segment : path.split("/")) url.appendPath(segment);
        return url.build();
    }

    private static boolean local(Uri uri) {
        return READER_SCHEME.equals(uri.getScheme()) && HOST.equals(uri.getAuthority());
    }

    private static boolean webUrl(Uri uri) {
        return "https".equals(uri.getScheme()) || "http".equals(uri.getScheme());
    }

    private static String entryPath(Uri uri, DocumentSet active) {
        List<String> parts = uri.getPathSegments();
        if (parts.size() < 3 || !active.id.equals(parts.get(1))) return "";
        List<String> names = parts.subList(2, parts.size());
        for (String name : names) {
            if (!DocumentSet.validSegment(name)) return "";
        }
        return String.join("/", names);
    }

    private final class ReaderClient extends WebViewClient {
        @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            if (!request.isForMainFrame()) return true;
            Uri uri = request.getUrl();
            DocumentSet active = documents;
            if (local(uri) && active != null) {
                if (!"read".equals(uri.getPathSegments().isEmpty() ? "" : uri.getPathSegments().get(0))) return true;
                if (currentPage != null && uri.getEncodedPath().equals(currentPage.getEncodedPath())) {
                    if (uri.getFragment() != null) return false;
                }
                navigate(uri, true);
            } else if (request.hasGesture()
                    && (webUrl(uri) || "mailto".equals(uri.getScheme()))) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                } catch (ActivityNotFoundException ignored) {
                    toast("没有可打开此链接的应用。");
                }
            }
            return true;
        }

        @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            Uri uri = request.getUrl();
            if (!"GET".equals(request.getMethod())) return missing();
            if (!local(uri)) {
                // The reader's CSP allows remote requests only for images.
                if (!request.isForMainFrame() && webUrl(uri) && !HOST.equalsIgnoreCase(uri.getHost())) return null;
                return missing();
            }
            List<String> parts = uri.getPathSegments();
            if (parts.isEmpty()) return missing();
            DocumentSet active = documents;
            try {
                switch (parts.get(0)) {
                    case "assets":
                        return serveAsset(parts);
                    case "read":
                        if (active == null) return missing();
                        String entry = entryPath(uri, active);
                        if (request.isForMainFrame() && active.documents.contains(entry)) {
                            return serve("text/html", "utf-8", getAssets().open("reader.html"));
                        }
                        String type = DocumentSet.imageType(entry);
                        if (type != null) return serve(type, null, active.read(entry, DocumentSet.IMAGE_LIMIT));
                        break;
                    case "source":
                        if (active == null) return missing();
                        String path = entryPath(uri, active);
                        if (active.documents.contains(path)) {
                            try (InputStream stream = active.read(path, DocumentSet.MARKDOWN_LIMIT);
                                 ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                                byte[] buffer = new byte[8192];
                                int count;
                                while ((count = stream.read(buffer)) != -1) bytes.write(buffer, 0, count);
                                return serve("application/octet-stream", null,
                                        new ByteArrayInputStream(bytes.toByteArray()));
                            }
                        }
                        break;
                    default:
                        break;
                }
            } catch (IOException | IllegalStateException | SecurityException ignored) {
            }
            return missing();
        }
    }

    private WebResourceResponse serveAsset(List<String> parts) throws IOException {
        String file = parts.get(parts.size() - 1);
        if (parts.size() == 3 && "fonts".equals(parts.get(1)) && file.matches("KaTeX_[A-Za-z0-9_-]+\\.woff2")) {
            return serve("font/woff2", null, getAssets().open("fonts/" + file));
        }
        if (parts.size() != 2) return missing();
        return switch (file) {
            case "reader.js" -> serve("text/javascript", "utf-8", getAssets().open(file));
            case "reader.css", "katex.min.css" -> serve("text/css", "utf-8", getAssets().open(file));
            default -> missing();
        };
    }

    private static WebResourceResponse serve(String type, String encoding, InputStream input) {
        return new WebResourceResponse(type, encoding, 200, "OK",
                Map.of("Cache-Control", "no-store", "X-Content-Type-Options", "nosniff"), input);
    }

    private static WebResourceResponse missing() {
        return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found",
                Map.of("Cache-Control", "no-store"), new ByteArrayInputStream(new byte[0]));
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private TextView label(String value, float size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private TextView button(String value, boolean filled) {
        TextView view = label(value, 16, filled ? Color.WHITE : GREEN, true);
        view.setMinHeight(dp(52));
        view.setGravity(Gravity.CENTER);
        GradientDrawable background = new GradientDrawable();
        background.setColor(filled ? GREEN : PAPER);
        background.setCornerRadius(dp(12));
        if (!filled) background.setStroke(dp(1), BORDER);
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(0x24285747), background, null));
        return view;
    }

    private TextView action(String value, int size) {
        TextView view = label(value, size, GREEN, true);
        view.setGravity(Gravity.CENTER);
        view.setMinHeight(dp(48));
        view.setPadding(dp(7), 0, dp(7), 0);
        android.util.TypedValue drawable = new android.util.TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, drawable, true);
        view.setBackgroundResource(drawable.resourceId);
        return view;
    }

    private void addWithMargin(LinearLayout parent, View child, int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(margin);
        parent.addView(child, params);
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
