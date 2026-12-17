package app.skim.reader;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.net.Uri;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Fetches Reddit JSON from inside a hidden WebView that has reddit.com open, so requests are
 * same-origin browser requests with the user's session and whatever cookies Reddit's bot
 * protection sets. Plain native HTTP requests get Reddit's "blocked by network security" page.
 */
class RedditFetcher {
    private static final String ORIGIN = "https://www.reddit.com";

    private final Activity activity;
    final WebView view;
    private final CountDownLatch ready = new CountDownLatch(1);
    private final AtomicInteger ids = new AtomicInteger();
    private final Map<Integer, Pending> pending = new ConcurrentHashMap<>();

    private static class Pending {
        final CountDownLatch done = new CountDownLatch(1);
        int status;
        String body;
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    RedditFetcher(Activity activity) {
        this.activity = activity;
        Context ctx = activity;
        view = new WebView(ctx);
        WebSettings s = view.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(true);
        s.setBlockNetworkImage(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, true);
        view.addJavascriptInterface(this, "SkimFetch");
        view.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
                String host = req.getUrl().getHost();
                // Stay on reddit.com; never follow app-store or other redirects.
                return host == null || !(host.equals("reddit.com") || host.endsWith(".reddit.com"));
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                ready.countDown();
            }

            @Override
            public void onReceivedError(WebView v, WebResourceRequest req, WebResourceError err) {
                if (req.isForMainFrame()) ready.countDown();
            }
        });
        view.loadUrl(ORIGIN + "/");
    }

    /** Reloads reddit.com, e.g. after signing in or out. */
    void reload() {
        view.loadUrl(ORIGIN + "/");
    }

    @JavascriptInterface
    public void done(int id, int status, String body) {
        Pending p = pending.remove(id);
        if (p == null) return;
        p.status = status;
        p.body = body;
        p.done.countDown();
    }

    /**
     * Must be called off the UI thread. Returns null if the hidden page is not usable, so the
     * caller can fall back to another way of fetching.
     */
    WebResourceResponse fetch(Uri url) throws InterruptedException {
        if (!ready.await(20, TimeUnit.SECONDS)) return null;
        String path = url.getEncodedPath() + (url.getEncodedQuery() != null ? "?" + url.getEncodedQuery() : "");
        int id = ids.incrementAndGet();
        Pending p = new Pending();
        pending.put(id, p);
        String js = "(function(){fetch(" + jsString(path) + ",{credentials:'include',headers:{'Accept':'application/json'}})"
                + ".then(function(r){return r.text().then(function(t){SkimFetch.done(" + id + ",r.status,t)})})"
                + ".catch(function(e){SkimFetch.done(" + id + ",0,String(e))})})()";
        activity.runOnUiThread(() -> view.evaluateJavascript(js, null));
        if (!p.done.await(30, TimeUnit.SECONDS) || p.status == 0) {
            pending.remove(id);
            return null;
        }
        Map<String, String> headers = new HashMap<>();
        headers.put("Access-Control-Allow-Origin", "*");
        headers.put("Access-Control-Expose-Headers", "X-Skim-Via");
        headers.put("X-Skim-Via", "reddit-page");
        headers.put("Cache-Control", "no-store");
        String reason = p.status < 400 ? "OK" : "Error";
        byte[] body = p.body == null ? new byte[0] : p.body.getBytes(StandardCharsets.UTF_8);
        return new WebResourceResponse("application/json", "utf-8", p.status, reason, headers, new ByteArrayInputStream(body));
    }

    void destroy() {
        view.destroy();
    }

    private static String jsString(String s) {
        StringBuilder b = new StringBuilder("'");
        for (char c : s.toCharArray()) {
            if (c == '\'' || c == '\\') b.append('\\').append(c);
            else if (c < 0x20 || c == 0x2028 || c == 0x2029) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.append('\'').toString();
    }
}
