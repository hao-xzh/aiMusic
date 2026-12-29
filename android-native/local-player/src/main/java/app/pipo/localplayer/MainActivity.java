package app.pipo.localplayer;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.view.DisplayCutout;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

@SuppressWarnings("deprecation")
public final class MainActivity extends Activity {
    private static final String ASSET_HOST = "appassets.androidplatform.net";
    private static final String INDEX_PATH = "/index.html";
    private static final String PLAYER_URL = "https://" + ASSET_HOST + INDEX_PATH;
    private static final int PICK_LOCAL_FILES = 1;

    private FrameLayout content;
    private WebView webView;
    private OnBackInvokedCallback backCallback;
    private boolean backPending;
    private ValueCallback<Uri[]> fileCallback;
    private boolean multipleFiles;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        configureWindow();

        int paper = getColor(R.color.player_paper);
        content = new FrameLayout(this);
        content.setBackgroundColor(paper);
        content.setOnApplyWindowInsetsListener(this::applyInsets);

        webView = new WebView(this);
        webView.setBackgroundColor(paper);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setAllowFileAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setAllowContentAccess(false);
        settings.setBlockNetworkLoads(true);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        webView.setWebViewClient(new LocalPageClient());
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(
                    WebView view, ValueCallback<Uri[]> callback, FileChooserParams parameters) {
                return showFiles(callback, parameters);
            }
        });

        content.addView(webView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(content);
        content.requestApplyInsets();
        if (Build.VERSION.SDK_INT >= 33) {
            backCallback = this::returnToPlayer;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
        }
        webView.loadUrl(PLAYER_URL);
    }

    private void configureWindow() {
        Window window = getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
        } else {
            window.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }
        if (Build.VERSION.SDK_INT >= 29) {
            window.setNavigationBarContrastEnforced(false);
        }
    }

    private WindowInsets applyInsets(View view, WindowInsets windowInsets) {
        if (Build.VERSION.SDK_INT >= 30) {
            Insets insets = windowInsets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom);
            return WindowInsets.CONSUMED;
        }

        int left = windowInsets.getSystemWindowInsetLeft();
        int top = windowInsets.getSystemWindowInsetTop();
        int right = windowInsets.getSystemWindowInsetRight();
        int bottom = windowInsets.getSystemWindowInsetBottom();
        if (Build.VERSION.SDK_INT >= 28) {
            DisplayCutout cutout = windowInsets.getDisplayCutout();
            if (cutout != null) {
                left = Math.max(left, cutout.getSafeInsetLeft());
                top = Math.max(top, cutout.getSafeInsetTop());
                right = Math.max(right, cutout.getSafeInsetRight());
                bottom = Math.max(bottom, cutout.getSafeInsetBottom());
            }
        }
        view.setPadding(left, top, right, bottom);
        return windowInsets.consumeSystemWindowInsets();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        content.requestApplyInsets();
    }

    @Override
    public void onBackPressed() {
        returnToPlayer();
    }

    private void returnToPlayer() {
        if (backPending || webView == null) return;
        backPending = true;
        webView.evaluateJavascript(
                "!window.dispatchEvent(new Event('pipo:back', { cancelable: true }))", handled -> {
                    backPending = false;
                    if (webView != null && !isFinishing() && !"true".equals(handled)) {
                        moveTaskToBack(true);
                    }
                });
    }

    private boolean showFiles(ValueCallback<Uri[]> callback,
                              WebChromeClient.FileChooserParams parameters) {
        int mode = parameters.getMode();
        if (fileCallback != null || (mode != WebChromeClient.FileChooserParams.MODE_OPEN
                && mode != WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE)) {
            callback.onReceiveValue(null);
            return true;
        }

        fileCallback = callback;
        multipleFiles = mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE;
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .setType("*/*")
                .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multipleFiles);
        if (multipleFiles) {
            picker.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{ "audio/*", "application/ogg" });
        } else {
            // A document provider may report an LRC file as plain text or an unknown binary type.
            picker.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{ "text/plain", "text/x-lrc",
                    "application/lrc", "application/x-lrc", "application/octet-stream" });
        }
        try {
            startActivityForResult(picker, PICK_LOCAL_FILES);
        } catch (ActivityNotFoundException e) {
            completeFileSelection(null);
        }
        return true;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != PICK_LOCAL_FILES || fileCallback == null) return;
        if (resultCode != RESULT_OK || data == null) {
            completeFileSelection(null);
            return;
        }

        List<Uri> selected = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip == null) {
            addGrantedDocument(selected, data.getData());
        } else {
            int count = multipleFiles ? clip.getItemCount() : Math.min(1, clip.getItemCount());
            for (int i = 0; i < count; i++) {
                addGrantedDocument(selected, clip.getItemAt(i).getUri());
            }
        }
        completeFileSelection(selected.isEmpty() ? null : selected.toArray(new Uri[0]));
    }

    private void addGrantedDocument(List<Uri> selected, Uri uri) {
        if (uri != null && ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())
                && checkUriPermission(uri, Process.myPid(), Process.myUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED) {
            selected.add(uri);
        }
    }

    private void completeFileSelection(Uri[] result) {
        ValueCallback<Uri[]> callback = fileCallback;
        fileCallback = null;
        if (callback != null) callback.onReceiveValue(result);
    }

    @Override
    protected void onResume() {
        super.onResume();
        webView.onResume();
    }

    @Override
    protected void onPause() {
        webView.onPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
        }
        completeFileSelection(null);
        content.removeView(webView);
        webView.destroy();
        webView = null;
        super.onDestroy();
    }

    private static boolean hasAssetOrigin(Uri uri) {
        return "https".equals(uri.getScheme()) && ASSET_HOST.equals(uri.getEncodedAuthority());
    }

    private static String path(Uri uri) {
        String path = uri.getEncodedPath();
        return path == null || path.isEmpty() || "/".equals(path) ? INDEX_PATH : path;
    }

    private static String assetMimeType(String path) {
        switch (path) {
            case INDEX_PATH:
                return "text/html";
            case "/player.js":
                return "text/javascript";
            case "/player.css":
                return "text/css";
            case "/pwa/artwork/originals/afterglow.png":
            case "/pwa/artwork/originals/blue-hour.png":
            case "/pwa/artwork/originals/first-light.png":
                return "image/png";
            default:
                return null;
        }
    }

    private static WebResourceResponse errorResponse(int status, String reason) {
        return new WebResourceResponse("text/plain", "UTF-8", status, reason,
                Collections.emptyMap(), null);
    }

    private final class LocalPageClient extends WebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Uri uri = request.getUrl();
            return !request.isForMainFrame() || !hasAssetOrigin(uri) || !INDEX_PATH.equals(path(uri));
        }

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            Uri uri = request.getUrl();
            if (!hasAssetOrigin(uri) || !"GET".equals(request.getMethod())) {
                return errorResponse(403, "Forbidden");
            }

            String path = path(uri);
            String mimeType = assetMimeType(path);
            if (mimeType == null) return errorResponse(404, "Not Found");
            try {
                String encoding = mimeType.startsWith("text/") ? "UTF-8" : null;
                return new WebResourceResponse(mimeType, encoding, getAssets().open(path.substring(1)));
            } catch (IOException e) {
                return errorResponse(404, "Not Found");
            }
        }
    }
}
