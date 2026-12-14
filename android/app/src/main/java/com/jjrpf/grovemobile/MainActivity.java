package com.jjrpf.grovemobile;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The legacy web shell: the bridge's web app, full screen. Not an app of its own any more:
 * the native app's Add a bridge dialog opens it ("Open as web app (legacy)") with the address
 * in EXTRA_URL, for a bridge that serves the web app (GM_WEB_ROOT). It goes when nobody needs it.
 *
 * On first launch it asks for the bridge's address (the https://...ts.net URL
 * that `tailscale serve` prints). Links to other sites open in the browser, so
 * the WebView only ever shows the bridge. The Tailscale app must be connected.
 */
public class MainActivity extends Activity {
    private static final String PREFS = "grove";
    private static final String KEY_URL = "bridge_url";
    static final String ACTION_CHANGE_ADDRESS = "com.jjrpf.grovemobile.CHANGE_ADDRESS";
    /** The bridge address the native app opens this shell on (Add a bridge: Open as web app). */
    public static final String EXTRA_URL = "com.jjrpf.grovemobile.URL";
    private static final int BG = 0xFF14161A;

    private static final int FILE_CHOOSER = 7341;
    /** Waiting for the person to pick files for a web <input type="file">. */
    private ValueCallback<Uri[]> filePicker;

    private FrameLayout root;
    private WebView web;
    private String host;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        root = new FrameLayout(this);
        root.setBackgroundColor(BG);
        // Keep content clear of the status bar, nav bar and keyboard (Android 15 draws edge to edge).
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime() | WindowInsets.Type.displayCutout());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            } else {
                v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        setContentView(root);
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

        String given = normalize(getIntent().getStringExtra(EXTRA_URL));
        if (given != null) getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_URL, given).apply();
        String url = savedUrl();
        if (url == null || ACTION_CHANGE_ADDRESS.equals(getIntent().getAction())) showSetup(url, null);
        else showApp(url, given != null ? null : state);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (ACTION_CHANGE_ADDRESS.equals(intent.getAction())) showSetup(savedUrl(), null);
        String given = normalize(intent.getStringExtra(EXTRA_URL));
        if (given != null) {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_URL, given).apply();
            showApp(given, null);
        }
    }

    private String savedUrl() {
        return getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_URL, null);
    }

    /** Accepts "host.tailnet.ts.net" or a full https URL; returns the origin or null. */
    static String normalize(String input) {
        if (input == null) return null;
        String s = input.trim();
        if (s.isEmpty()) return null;
        if (!s.contains("://")) s = "https://" + s;
        Uri u = Uri.parse(s);
        if (!"https".equals(u.getScheme()) || u.getHost() == null || u.getHost().isEmpty()) return null;
        return "https://" + u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "") + "/";
    }

    private void showSetup(String current, String error) {
        if (web != null) {
            web.destroy();
            web = null;
        }
        root.removeAllViews();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        int pad = dp(24);
        box.setPadding(pad, pad, pad, pad);

        TextView title = text("Grove Mobile", 26, Color.WHITE);
        TextView hint = text("Enter your bridge's address, the https://…ts.net URL that tailscale serve printed. Tailscale needs to be connected on this phone.", 15, 0xFF8B919C);
        hint.setPadding(0, dp(8), 0, dp(16));

        EditText field = new EditText(this);
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        field.setImeOptions(EditorInfo.IME_ACTION_GO);
        field.setHint("https://machine.tailnet.ts.net");
        field.setTextColor(Color.WHITE);
        field.setHintTextColor(0xFF6B7280);
        if (current != null) field.setText(current);

        TextView err = text(error == null ? "" : error, 14, 0xFFF7768E);
        err.setPadding(0, dp(8), 0, 0);

        Button go = new Button(this);
        go.setText("Connect");
        Runnable connect = () -> {
            String url = normalize(field.getText().toString());
            if (url == null) {
                err.setText("That doesn't look like an https address.");
                return;
            }
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_URL, url).apply();
            showApp(url, null);
        };
        go.setOnClickListener(v -> connect.run());
        field.setOnEditorActionListener((v, id, ev) -> {
            connect.run();
            return true;
        });

        box.addView(title);
        box.addView(hint);
        box.addView(field, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(err);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(16);
        box.addView(go, lp);
        root.addView(box, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        field.requestFocus();
    }

    private void showApp(String url, Bundle state) {
        root.removeAllViews();
        host = Uri.parse(url).getHost();
        web = new WebView(this);
        web.setBackgroundColor(BG);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setMediaPlaybackRequiresUserGesture(true);
        s.setUserAgentString(s.getUserAgentString() + " GroveMobileAndroid/1");
        web.setWebChromeClient(new WebChromeClient() {
            // The attach button in the app is an <input type="file">; a WebView
            // shows no picker unless the app opens one.
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (filePicker != null) filePicker.onReceiveValue(null);
                filePicker = callback;
                try {
                    startActivityForResult(params.createIntent(), FILE_CHOOSER);
                } catch (Exception e) {
                    filePicker = null;
                    return false;
                }
                return true;
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if ("https".equals(u.getScheme()) && host.equals(u.getHost())) return false;
                // Anything else (links in a chat, other sites) opens outside the app.
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));
                } catch (Exception ignored) {
                }
                return true;
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest req, WebResourceError error) {
                if (!req.isForMainFrame()) return;
                showSetup(savedUrl(), "Couldn't reach the bridge (" + error.getDescription()
                        + "). Check that Tailscale is connected and the bridge is running.");
            }
        });
        root.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        if (state == null || web.restoreState(state) == null) web.loadUrl(url);
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int request, int result, Intent data) {
        if (request == FILE_CHOOSER) {
            if (filePicker != null) {
                filePicker.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(result, data));
                filePicker = null;
            }
            return;
        }
        super.onActivityResult(request, result, data);
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (web != null) web.saveState(out);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        // The web app uses history for its screens, so Back returns to the inbox.
        if (web != null && web.canGoBack()) web.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (web != null) web.destroy();
        super.onDestroy();
    }

    private TextView text(String t, int sp, int color) {
        TextView v = new TextView(this);
        v.setText(t);
        v.setTextSize(sp);
        v.setTextColor(color);
        return v;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
