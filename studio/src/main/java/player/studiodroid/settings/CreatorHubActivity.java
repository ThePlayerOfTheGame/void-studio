package player.studiodroid.settings;

import player.studiodroid.runtime.Runtime;
import player.studiodroid.ui.StudioTheme;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileWriter;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * A Creator Hub page in Android's own WebView (the system Chromium), signed in as the account Studio uses. It stands
 * in for Studio's WebView2 panels, which can't run here: Manage Audience after Publish is Studio's PublishPlaceAs
 * plugin showing create.roblox.com/studio/dashboard/creations/experiences/ID/publishing in a WebView2, and WebView2
 * under Wine took ~1.1 GB and ~90 s on the POCO and then failed (CreateCoreWebView2Controller 0x800700AA).
 *
 * The page is made for Studio's embedded view and shows only "Open WebView Preview" elsewhere: Studio's host side
 * of it (HOST_JS: window.rbx and its message bus) is provided here, and its messages are logged (creatorhub.log).
 */
public class CreatorHubActivity extends Activity {
    public static final String EXTRA_PAGE = "page";          // "publishing" (Manage Audience) or "configure"
    public static final String EXTRA_UNIVERSE = "universe";

    private static final String HOST = "https://create.roblox.com/";
    /** Studio's own paths (FStringPublishStatusPath / FStringPublishStatusFallbackPath in 0.748). */
    private static final String PUBLISHING = "studio/dashboard/creations/experiences/%d/publishing";
    private static final String CONFIGURE = "dashboard/creations/experiences/%d/configure";

    /** Studio's side of its embedded Creator Hub pages, read from the page's own code (create.roblox.com/studio, Nov
     *  2026): the page counts as inside Studio when the user agent has "RobloxStudio" and window.rbx is there with
     *  studio {locale, theme, osPlatform}, a messageBus and postMessage(type, data). Its messages are
     *  "1|EVENT|META|PAYLOAD" ("messageBusEvent"); a request (META.type "request") waits for
     *  messageBus.dispatchEvent(EVENT, {type: "response", uuid}, ANSWER). Every request is answered (an empty object
     *  unless known) and every message is logged, so what the page needs shows in creatorhub.log. %s: the theme. */
    private static final String HOST_JS = "(function(){if(window.rbx&&window.rbx.__sd)return;"
            + "var answers={};"
            + "function answer(ev,meta,data){var a=answers[ev];return a?a(data):{};}"
            + "window.rbx={__sd:true,studio:{locale:'en_us',theme:'%s',osPlatform:'Windows',isPrewarm:false},"
            + "messageBus:{events:new Map(),dispatchEvent:function(){}},"
            + "postMessage:function(type,data){try{StudioDroidHub.post(String(type),String(data));}catch(e){}"
            + "if(type!=='messageBusEvent')return;var p=String(data).split('|');if(p.length<4)return;"
            + "var ev=p[1],meta={},payload=null;try{meta=JSON.parse(p[2]);}catch(e){}"
            + "try{payload=JSON.parse(p.slice(3).join('|'));}catch(e){}"
            + "if(meta.type==='request'){var r=answer(ev,meta,payload);"
            + "setTimeout(function(){try{window.rbx.messageBus.dispatchEvent(ev,{type:'response',uuid:meta.uuid},r);}"
            + "catch(e){StudioDroidHub.post('error',String(e));}},0);}}};})();";

    /** Studio's user agent marks (the page looks for "RobloxStudio"; RobloxApp/VERSION is read too). */
    private static final String UA_MARK = " RobloxStudio/WinInet RobloxApp/0.748.0.7481526 (GlobalDist; RobloxDirectDownload)";

    private WebView web;
    private String hostJs, cookie, userAgent;
    private ProgressBar progress;
    private TextView title;
    private File log;
    private float dp;

    private int px(float v) {
        return Math.round(v * dp);
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        dp = getResources().getDisplayMetrics().density;
        int nav = StudioTheme.pick(this, 0xff1f2024, 0xfff2f2f4);
        int panel = StudioTheme.pick(this, 0xff1f2024, 0xffffffff);
        int text = StudioTheme.pick(this, 0xffffffff, 0xff202227);
        StudioTheme.systemBars(this, nav);
        log = Runtime.logFile(this, "creatorhub");
        hostJs = String.format(Locale.US, HOST_JS, StudioTheme.dark(this) ? "darkFoundation" : "lightFoundation");

        long universe = getIntent().getLongExtra(EXTRA_UNIVERSE, 0);
        String page = getIntent().getStringExtra(EXTRA_PAGE);
        boolean publishing = !"configure".equals(page);
        String url = HOST + String.format(Locale.US, publishing ? PUBLISHING : CONFIGURE, universe);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(panel);

        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(nav);
        bar.setPadding(px(4), px(6), px(10), px(6));
        TextView close = new TextView(this);
        close.setText("✕");
        close.setTextSize(20);
        close.setTextColor(text);
        close.setGravity(Gravity.CENTER);
        close.setContentDescription("Close");
        close.setOnClickListener(v -> finish());
        bar.addView(close, new LinearLayout.LayoutParams(px(48), px(48)));
        title = new TextView(this);
        title.setText(publishing ? "Manage Audience" : "Creator Hub");
        title.setTextSize(20);
        title.setTextColor(text);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setPadding(px(6), 0, px(8), 0);
        bar.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(bar);

        FrameLayout frame = new FrameLayout(this);
        web = new WebView(this);
        web.setBackgroundColor(panel);
        frame.addView(web, new FrameLayout.LayoutParams(-1, -1));
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        frame.addView(progress, new FrameLayout.LayoutParams(-1, px(4), Gravity.TOP));
        root.addView(frame, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setUserAgentString(s.getUserAgentString() + UA_MARK);
        userAgent = s.getUserAgentString();
        web.addJavascriptInterface(new Bridge(), "StudioDroidHub");
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage m) {
                if (m.messageLevel() == ConsoleMessage.MessageLevel.ERROR)
                    note("console: " + m.message());
                return true;
            }

            @Override
            public void onReceivedTitle(WebView view, String t) {
                note("title: " + t);
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                String host = u.getHost() == null ? "" : u.getHost();
                String path = u.getPath() == null ? "" : u.getPath();
                // Creator Hub pages (and a sign-in hop) stay here, as in Studio's panel. Anything else is the phone's:
                // Playtest is a www.roblox.com/games link, which the Roblox app opens and plays.
                if ("https".equals(u.getScheme()) && (host.equals("create.roblox.com")
                        || (host.endsWith("roblox.com") && path.startsWith("/login"))))
                    return false;
                note("external: " + u);
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));   // (its own task: back here)
                } catch (Exception ignored) {
                }
                return true;
            }

            @Override
            public android.webkit.WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return request.isForMainFrame() && "GET".equals(request.getMethod()) ? interceptDocument(request) : null;
            }

            @Override
            public void onPageStarted(WebView view, String u, android.graphics.Bitmap icon) {
                progress.setVisibility(View.VISIBLE);
                view.evaluateJavascript(hostJs, null);   // (the page's HTML has it already: interceptDocument)
                note("start: " + u);
            }

            @Override
            public void onPageFinished(WebView view, String u) {
                progress.setVisibility(View.GONE);
                note("done: " + u);
            }
        });

        note("open " + url);
        new Thread(() -> {
            cookie = cookie();
            runOnUiThread(() -> {
                if (isFinishing()) return;
                CookieManager cm = CookieManager.getInstance();
                cm.setAcceptCookie(true);
                cm.setAcceptThirdPartyCookies(web, true);
                // A fresh sign-in each time: Studio may have switched accounts since the last page.
                cm.removeAllCookies(done -> {
                    if (cookie != null)
                        cm.setCookie("https://www.roblox.com", ".ROBLOSECURITY=" + cookie
                                + "; Domain=.roblox.com; Path=/; Secure; HttpOnly");
                    cm.flush();
                    note(cookie != null ? "signed in as Studio's account" : "no Studio sign-in to use");
                    web.loadUrl(url);
                });
            });
        }, "creatorhub cookie").start();
    }

    /** A Roblox page's HTML fetched here (signed in as Studio's account) with HOST_JS first in its head, so window.rbx
     *  is there before the page's scripts look for it. Anything else (or a failure) loads as usual. */
    private android.webkit.WebResourceResponse interceptDocument(WebResourceRequest request) {
        Uri u = request.getUrl();
        String host = u.getHost() == null ? "" : u.getHost();
        if (!"https".equals(u.getScheme()) || !host.endsWith("create.roblox.com"))
            return null;
        try {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(u.toString()).openConnection();
            c.setInstanceFollowRedirects(false);
            for (java.util.Map.Entry<String, String> h : request.getRequestHeaders().entrySet())
                c.setRequestProperty(h.getKey(), h.getValue());
            c.setRequestProperty("User-Agent", userAgent);
            String jar = CookieManager.getInstance().getCookie(u.toString());
            if (jar != null)
                c.setRequestProperty("Cookie", jar);
            int code = c.getResponseCode();
            String type = c.getContentType() == null ? "" : c.getContentType();
            if (code != 200 || !type.startsWith("text/html")) {
                c.disconnect();
                return null;   // (a redirect or an error: the WebView asks again itself)
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[16384];
                for (int n; (n = in.read(buf)) > 0; )
                    out.write(buf, 0, n);
            }
            String html = out.toString("UTF-8");
            int head = html.indexOf("<head");
            int at = head < 0 ? -1 : html.indexOf('>', head) + 1;
            String tag = "<script>" + hostJs + "</script>";
            html = at > 0 ? html.substring(0, at) + tag + html.substring(at) : tag + html;
            note("document: " + u.getPath() + " (" + html.length() + " bytes, host script in)");
            java.util.Map<String, String> headers = new java.util.HashMap<>();
            headers.put("Cache-Control", "no-store");
            return new android.webkit.WebResourceResponse("text/html", "UTF-8", 200, "OK", headers,
                    new java.io.ByteArrayInputStream(html.getBytes("UTF-8")));
        } catch (Exception e) {
            note("document " + u.getPath() + ": " + e);
            return null;
        }
    }

    /** Studio's account cookie (places.py webcookie), or null. Never written to the log. */
    private String cookie() {
        try {
            Process p = Runtime.script(this, false, "places.sh", "webcookie").redirectErrorStream(false).start();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = p.getInputStream()) {
                byte[] buf = new byte[8192];
                for (int n; (n = in.read(buf)) > 0; )
                    out.write(buf, 0, n);
            }
            p.waitFor();
            String text = out.toString("UTF-8").trim();
            String last = text.substring(text.lastIndexOf('\n') + 1);
            JSONObject o = new JSONObject(last);
            String c = o.optString("cookie", "");
            return c.isEmpty() ? null : c;
        } catch (Exception e) {
            note("cookie: " + e);
            return null;
        }
    }

    /** window.rbx.postMessage from the page (HOST_JS): logged; a close request ends the page. */
    private class Bridge {
        @JavascriptInterface
        public void post(String type, String data) {
            note(type + ": " + (data.length() > 600 ? data.substring(0, 600) + "…" : data));
            if ("settitle".equals(type) && !data.trim().isEmpty())   // the page's own heading ("Game details")
                runOnUiThread(() -> title.setText(data.trim()));
            String m = (type + " " + data).toLowerCase(Locale.US);
            if (m.contains(":close|") || m.contains("closewebview") || m.contains("closewindow"))
                runOnUiThread(CreatorHubActivity.this::finish);
        }
    }

    private synchronized void note(String line) {
        try (FileWriter w = new FileWriter(log, true)) {
            w.write(new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date()) + " " + line + "\n");
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack())
            web.goBack();
        else
            super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        // Studio's own Manage Audience, kept out of sight meanwhile, closed with this page: as its x would, which is
        // when Studio goes on to its Team Create reload after Publish As (studiomenu.dll "audience close").
        if (isFinishing())
            new Thread(() -> player.studiodroid.overlay.PluginMenus.ask("audience close"), "audience close").start();
        if (web != null) {
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
