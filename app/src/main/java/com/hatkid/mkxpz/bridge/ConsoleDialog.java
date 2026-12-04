package com.hatkid.mkxpz.bridge;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.view.ViewGroup;
import android.webkit.ConsoleMessage;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import java.io.File;

/**
 * The dashboard as a dialog over the running game.
 *
 * <p>It has to be a dialog and not an activity: launching another activity
 * pauses {@code MainActivity}, the SDL thread stops, and the Ruby bridge stops
 * answering ({@code the game did not answer (is it paused?)}). A dialog keeps
 * the game running, so the console can drive it while you look at it.
 */
public final class ConsoleDialog
{
    private ConsoleDialog()
    {
    }

    public static Dialog show(Activity activity, File session, File gameRoot, File rtpRoot,
                              String game, String runtime)
    {
        Bridge bridge = new Bridge(session);
        LocalServer server = new LocalServer(activity, bridge, session, gameRoot, rtpRoot, game, runtime);

        Dialog dialog = new Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        FrameLayout root = new FrameLayout(activity);
        root.setBackgroundColor(Color.BLACK);

        WebView web = new WebView(activity);
        web.setBackgroundColor(Color.BLACK);
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        WebView.setWebContentsDebuggingEnabled(true);

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage message)
            {
                server.trace("js " + message.message() + " @" + message.sourceId() + ":" + message.lineNumber());
                return true;
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request)
            {
                String host = request.getUrl().getHost();
                return host == null || !(host.equals("127.0.0.1") || host.equals("localhost"));
            }

            @Override
            public void onPageFinished(WebView view, String url)
            {
                server.trace("loaded " + url);
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error)
            {
                server.trace("error " + request.getUrl() + " " + error.getErrorCode() + " " + error.getDescription());
            }

            @Override
            public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse response)
            {
                server.trace("http " + response.getStatusCode() + " " + request.getUrl());
            }
        });

        root.addView(web, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        dialog.setContentView(root);

        dialog.setOnDismissListener(d -> {
            server.stop();
            web.loadUrl("about:blank");
            web.destroy();
        });

        try {
            String url = server.start();
            server.trace("console dialog at " + url);
            web.loadUrl(url);
            dialog.show();
        } catch (Exception e) {
            server.trace("cannot start the console server: " + e.getMessage());
        }
        return dialog;
    }
}
