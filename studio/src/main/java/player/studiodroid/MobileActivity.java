package player.studiodroid;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowManager;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.JavascriptInterface;
import android.widget.FrameLayout;

/**
 * Mobile mode: the touch editor (WebStudio, served by the app on 127.0.0.1:8790) driving the Studio that
 * runs in the background. The page's More menu switches to the full Studio window (desktop mode) through
 * the StudioDroid bridge.
 */
public class MobileActivity extends Activity {
    private static final String URL = "http://127.0.0.1:8790/";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private WebView web;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        FrameLayout frame = new FrameLayout(this);
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                // The server takes a few seconds to start with the app: keep trying.
                if (request.isForMainFrame())
                    handler.postDelayed(() -> view.loadUrl(URL), 1500);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                // Anything but the app's own server opens in the browser, never in this bridged view.
                if ("127.0.0.1".equals(request.getUrl().getHost()))
                    return false;
                startActivity(new Intent(Intent.ACTION_VIEW, request.getUrl()));
                return true;
            }
        });
        // Only the app's own page is ever loaded here (127.0.0.1), so the bridge is not exposed elsewhere.
        web.addJavascriptInterface(new Bridge(), "StudioDroid");
        frame.addView(web);
        setContentView(frame);
        web.loadUrl(URL);
    }

    final class Bridge {
        @JavascriptInterface
        public void openDesktop() {
            startActivity(new Intent(MobileActivity.this, com.termux.x11.MainActivity.class));
        }
    }

    @Override
    public void onBackPressed() {
        if (web.canGoBack())
            web.goBack();
        else
            super.onBackPressed();
    }
}
