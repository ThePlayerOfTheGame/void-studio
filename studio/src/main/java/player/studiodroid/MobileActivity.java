package player.studiodroid;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.WindowManager;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;

/**
 * Mobile mode: the touch editor (WebStudio, served by the app on 127.0.0.1:8790) driving the Studio that
 * runs in the background. The button in the corner switches to the full Studio window (desktop mode).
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
        });
        frame.addView(web);

        Button desktop = new Button(this);
        desktop.setText("Desktop");
        desktop.setAllCaps(false);
        desktop.setAlpha(0.8f);
        desktop.setOnClickListener(v -> startActivity(new Intent(this, com.termux.x11.MainActivity.class)));
        frame.addView(desktop, new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.END));
        setContentView(frame);
        web.loadUrl(URL);
    }

    @Override
    public void onBackPressed() {
        if (web.canGoBack())
            web.goBack();
        else
            super.onBackPressed();
    }
}
