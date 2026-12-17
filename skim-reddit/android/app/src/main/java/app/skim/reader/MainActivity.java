package app.skim.reader;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Hosts the Skim web app (assets/index.html) in a WebView.
 *
 * The page is served from a private https origin so storage and modern web APIs behave as on
 * the web. Reddit JSON requests are fetched natively and handed back to the page, so the app
 * does not depend on Reddit's CORS headers.
 */
public class MainActivity extends Activity {
    private static final String APP_HOST = "skim.appassets.local";
    private static final String APP_URL = "https://" + APP_HOST + "/index.html";
    private static final int REQ_LOGIN = 1;

    private FrameLayout root;
    private WebView web;
    private View fullscreenView;
    private WebChromeClient.CustomViewCallback fullscreenCallback;
    private String userAgent;
    private RedditFetcher fetcher;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        root = new FrameLayout(this);
        web = new WebView(this);
        // Hidden reddit.com page used for fetching; it sits underneath the app's own view.
        fetcher = new RedditFetcher(this);
        root.addView(fetcher.view, new FrameLayout.LayoutParams(1, 1));
        root.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setSupportMultipleWindows(false);
        userAgent = s.getUserAgentString();
        boolean night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        web.setBackgroundColor(night ? Color.parseColor("#121315") : Color.parseColor("#E7E4DF"));

        web.addJavascriptInterface(new Bridge(), "SkimAndroid");
        web.setWebViewClient(new Client());
        web.setWebChromeClient(new Chrome());

        if (state != null && web.restoreState(state) != null) return;
        String hash = hashFor(getIntent());
        web.loadUrl(APP_URL + (hash != null ? hash : ""));
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        String hash = hashFor(intent);
        if (hash != null) web.evaluateJavascript("location.hash=" + jsString(hash), null);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == REQ_LOGIN) {
            fetcher.reload();
            web.evaluateJavascript("window.skimAfterLogin&&skimAfterLogin()", null);
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override
    protected void onPause() {
        super.onPause();
        web.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        web.onResume();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (fullscreenView != null) {
            exitFullscreen();
        } else if (web.canGoBack()) {
            web.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        fetcher.destroy();
        web.destroy();
        super.onDestroy();
    }

    /** Maps an incoming reddit.com / redd.it link to the web app's route. */
    private static String hashFor(Intent intent) {
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction()) || intent.getData() == null) return null;
        Uri u = intent.getData();
        String host = u.getHost() == null ? "" : u.getHost();
        String path = u.getPath() == null ? "" : u.getPath();
        if (host.equals("redd.it")) {
            Matcher m = Pattern.compile("^/(\\w+)").matcher(path);
            return m.find() ? "#/c/" + m.group(1) : null;
        }
        Matcher m = Pattern.compile("^(?:/r/\\w+)?/comments/(\\w+)").matcher(path);
        if (m.find()) return "#/c/" + m.group(1);
        m = Pattern.compile("^/r/(\\w+)").matcher(path);
        if (m.find()) return "#/r/" + m.group(1);
        m = Pattern.compile("^/u(?:ser)?/([\\w-]+)").matcher(path);
        if (m.find()) return "#/u/" + m.group(1);
        return null;
    }

    private static String jsString(String s) {
        return "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'";
    }

    private void openExternal(Uri uri) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE));
        } catch (ActivityNotFoundException ignored) {
        }
    }

    private void exitFullscreen() {
        if (fullscreenView == null) return;
        root.removeView(fullscreenView);
        fullscreenView = null;
        web.setVisibility(View.VISIBLE);
        WindowInsetsController c = getWindow().getInsetsController();
        if (c != null) c.show(WindowInsets.Type.systemBars());
        if (fullscreenCallback != null) fullscreenCallback.onCustomViewHidden();
        fullscreenCallback = null;
    }

    private class Client extends WebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
            Uri u = req.getUrl();
            if (APP_HOST.equals(u.getHost())) return false;
            openExternal(u);
            return true;
        }

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
            Uri u = req.getUrl();
            String host = u.getHost() == null ? "" : u.getHost();
            if (host.equals(APP_HOST)) return serveAsset(u.getPath());
            if ((host.equals("reddit.com") || host.endsWith(".reddit.com"))
                    && "GET".equalsIgnoreCase(req.getMethod())
                    && u.getPath() != null && u.getPath().endsWith(".json")) {
                // 1. Reddit's official API, with the signed-in website's own access token.
                WebResourceResponse api = fetchOauth(u);
                if (api != null && api.getStatusCode() < 400) return api;
                // 2. Same-origin fetch from the hidden reddit.com page.
                WebResourceResponse r = null;
                try {
                    r = fetcher.fetch(u);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                if (r != null && r.getStatusCode() < 400) return r;
                // 3. Plain request. If everything fails, report the API's answer, which is the most telling.
                WebResourceResponse n = fetchReddit(u.toString());
                if (n != null && n.getStatusCode() < 400) return n;
                return api != null ? api : r != null ? r : n;
            }
            return null;
        }

        private WebResourceResponse serveAsset(String path) {
            if (path == null || path.equals("/") || path.isEmpty()) path = "/index.html";
            String name = path.substring(1);
            try {
                InputStream in = getAssets().open(name);
                String mime = name.endsWith(".html") ? "text/html" : name.endsWith(".js") ? "text/javascript"
                        : name.endsWith(".css") ? "text/css" : name.endsWith(".png") ? "image/png" : "application/octet-stream";
                return new WebResourceResponse(mime, "utf-8", in);
            } catch (IOException e) {
                return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", new HashMap<>(), new ByteArrayInputStream(new byte[0]));
            }
        }

        /** The access token reddit.com keeps in its token_v2 cookie while you are signed in. */
        private String accessToken() {
            String c = CookieManager.getInstance().getCookie("https://www.reddit.com");
            if (c == null) return null;
            for (String part : c.split(";")) {
                String kv = part.trim();
                if (kv.startsWith("token_v2=")) return kv.substring(9);
            }
            return null;
        }

        private long lastRefresh;

        private WebResourceResponse fetchOauth(Uri u) {
            if (!LoginActivity.isLoggedIn()) return null;
            String token = accessToken();
            if (token == null || token.isEmpty()) {
                refreshToken();
                return null;
            }
            String path = u.getEncodedPath();
            if (path.endsWith(".json")) path = path.substring(0, path.length() - 5);
            if (path.isEmpty()) path = "/";
            String url = "https://oauth.reddit.com" + path + (u.getEncodedQuery() != null ? "?" + u.getEncodedQuery() : "");
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(20000);
                c.setRequestProperty("Authorization", "Bearer " + token);
                c.setRequestProperty("User-Agent", userAgent);
                c.setRequestProperty("Accept", "application/json");
                int code = c.getResponseCode();
                InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                byte[] body = in == null ? new byte[0] : readAll(in);
                if (code == 401) refreshToken();
                Map<String, String> headers = new HashMap<>();
                headers.put("Access-Control-Allow-Origin", "*");
                headers.put("Access-Control-Expose-Headers", "X-Skim-Via");
                headers.put("X-Skim-Via", "oauth");
                headers.put("Cache-Control", "no-store");
                return new WebResourceResponse("application/json", "utf-8", code, code < 400 ? "OK" : "Error", headers, new ByteArrayInputStream(body));
            } catch (IOException e) {
                return null;
            }
        }

        /** Loading reddit.com in the hidden page renews the token_v2 cookie. */
        private void refreshToken() {
            long now = System.currentTimeMillis();
            if (now - lastRefresh < 60_000) return;
            lastRefresh = now;
            runOnUiThread(fetcher::reload);
        }

        private byte[] readAll(InputStream in) throws IOException {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            in.close();
            return out.toByteArray();
        }

        private WebResourceResponse fetchReddit(String url) {
            Map<String, String> headers = new HashMap<>();
            headers.put("Access-Control-Allow-Origin", "*");
            headers.put("Cache-Control", "no-store");
            headers.put("Access-Control-Expose-Headers", "X-Skim-Via");
            headers.put("X-Skim-Via", "native");
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(20000);
                c.setInstanceFollowRedirects(true);
                c.setRequestProperty("User-Agent", userAgent);
                c.setRequestProperty("Accept", "application/json, text/plain, */*");
                c.setRequestProperty("Accept-Language", java.util.Locale.getDefault().toLanguageTag() + ",en;q=0.8");
                c.setRequestProperty("Referer", "https://www.reddit.com/");
                // Reddit only serves this data to signed-in users, so send the session from the login screen.
                CookieManager cm = CookieManager.getInstance();
                String cookies = cm.getCookie(url);
                if (cookies != null && !cookies.isEmpty()) c.setRequestProperty("Cookie", cookies);
                int code = c.getResponseCode();
                for (Map.Entry<String, List<String>> h : c.getHeaderFields().entrySet()) {
                    if (h.getKey() != null && h.getKey().equalsIgnoreCase("Set-Cookie")) {
                        for (String v : h.getValue()) cm.setCookie(url, v);
                    }
                }
                InputStream body = code >= 400 ? c.getErrorStream() : c.getInputStream();
                if (body == null) body = new ByteArrayInputStream(new byte[0]);
                String reason = c.getResponseMessage();
                if (reason == null || reason.trim().isEmpty()) reason = code < 400 ? "OK" : "Error";
                return new WebResourceResponse("application/json", "utf-8", code, reason, headers, body);
            } catch (IOException e) {
                // Let the WebView try the request itself.
                return null;
            }
        }
    }

    private class Chrome extends WebChromeClient {
        @Override
        public void onShowCustomView(View view, CustomViewCallback callback) {
            if (fullscreenView != null) {
                callback.onCustomViewHidden();
                return;
            }
            fullscreenView = view;
            fullscreenCallback = callback;
            view.setBackgroundColor(Color.BLACK);
            root.addView(view, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            web.setVisibility(View.GONE);
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        }

        @Override
        public void onHideCustomView() {
            exitFullscreen();
        }
    }

    /** Exposed to the page as window.SkimAndroid. */
    private class Bridge {
        @JavascriptInterface
        public void share(String url, String title) {
            runOnUiThread(() -> {
                Intent send = new Intent(Intent.ACTION_SEND)
                        .setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, url);
                if (title != null && !title.isEmpty()) send.putExtra(Intent.EXTRA_SUBJECT, title);
                startActivity(Intent.createChooser(send, "Share"));
            });
        }

        @JavascriptInterface
        public boolean isLoggedIn() {
            return LoginActivity.isLoggedIn();
        }

        @JavascriptInterface
        public void login() {
            runOnUiThread(() -> startActivityForResult(new Intent(MainActivity.this, LoginActivity.class), REQ_LOGIN));
        }

        @JavascriptInterface
        public void logout() {
            runOnUiThread(() -> CookieManager.getInstance().removeAllCookies(ok -> {
                CookieManager.getInstance().flush();
                fetcher.reload();
                web.evaluateJavascript("window.skimAfterLogin&&skimAfterLogin()", null);
            }));
        }

        @JavascriptInterface
        public void openExternal(String url) {
            runOnUiThread(() -> MainActivity.this.openExternal(Uri.parse(url)));
        }
    }
}
