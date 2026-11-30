package org.wegc.web;

import android.app.Activity;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.webkit.ConsoleMessage;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;

/**
 * Test app: a WebView filling the window loads the URL of the intent extra "url" (default: the local test page in the
 * assets, test.html).
 * Log lines "WEB ..." (stderr) for the test drive: times since onCreate and since process start (first paint =
 * onPageCommitVisible, painted = the visual state callback after it), and window positions (px) of the first article
 * link and of the search field (TARGET lines), read by appdrive.py (tap-log).
 */
public class Main extends Activity {
    long t0;
    WebView wv;

    static void log(String s) { System.err.println("WEB " + s); Log.i("WegcWeb", s); }
    String times() {
        return "ms=" + (SystemClock.uptimeMillis() - t0) + " process_ms=" + (SystemClock.uptimeMillis() - android.os.Process.getStartUptimeMillis());
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        t0 = SystemClock.uptimeMillis();
        String url = getIntent().getStringExtra("url");
        if (url == null) url = "file:///android_asset/test.html";   // local page (smoke test); am: WEGC_AM_URL
        long tw = SystemClock.uptimeMillis();
        wv = new WebView(this);
        log("new WebView ms=" + (SystemClock.uptimeMillis() - tw) + " provider " + WebView.getCurrentWebViewPackage().packageName
                + " " + WebView.getCurrentWebViewPackage().versionName);
        wv.getSettings().setJavaScriptEnabled(true);
        wv.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onConsoleMessage(ConsoleMessage m) { log("CONSOLE " + m.message()); return true; }
            @Override public void onReceivedTitle(WebView v, String t) { log("title " + t); }
        });
        wv.setWebViewClient(new WebViewClient() {
            boolean painted;
            @Override public void onPageStarted(WebView v, String u, Bitmap f) { log("page_started " + u + " " + times()); }
            @Override public void onPageCommitVisible(WebView v, String u) {
                log("first_paint " + u + " " + times());
                if (painted) return;
                painted = true;
                v.postVisualStateCallback(1, new WebView.VisualStateCallback() {
                    @Override public void onComplete(long id) { log("painted " + times()); }
                });
            }
            @Override public void onPageFinished(WebView v, String u) {
                log("page_finished " + u + " title=" + v.getTitle() + " " + times());
                // test drive targets: centre of the first article link and of the search field, in window dp
                int[] l = new int[2]; v.getLocationInWindow(l);
                float d = getResources().getDisplayMetrics().density;
                String js = "(function(){function vis(e){if(!e)return false;var r=e.getBoundingClientRect();return r.width>8&&r.height>8&&r.top>=0&&r.left>=0&&r.right<=innerWidth&&r.bottom<=innerHeight}"
                        + "function c(e){if(!e)return null;var r=e.getBoundingClientRect();return [Math.round(r.left+r.width/2),Math.round(r.top+r.height/2)]}"
                        + "function first(sel){var l=document.querySelectorAll(sel);for(var i=0;i<l.length;i++)if(vis(l[i]))return l[i];return null}"
                        + "var a=first('[data-wegc=link]'),as=a?[]:document.querySelectorAll('a[href]');for(var i=0;i<as.length&&!a;i++){var q=as[i].pathname||'';"
                        + "if(q.indexOf('/wiki/')==0&&q.indexOf(':')<0&&q!='/wiki/Main_Page'&&vis(as[i]))a=as[i]}"
                        + "var s=first('[data-wegc=search], input[name=search], #searchIcon, a[href*=\\\"Special:Search\\\"]');"
                        + "return JSON.stringify({link:c(a),href:a?a.getAttribute('href'):null,search:c(s),searchTag:s?s.tagName+'#'+s.id:null,"
                        + "dpr:devicePixelRatio,w:innerWidth,h:innerHeight,y:scrollY})})()";
                // typed text and focus changes of the page, for the test drive (console -> log)
                v.evaluateJavascript("document.addEventListener('input',function(e){console.log('INPUT '+e.target.value)},true);"
                        + "document.addEventListener('focusin',function(e){console.log('FOCUS '+e.target.tagName+'#'+e.target.id)},true)", null);
                v.evaluateJavascript(js, r -> {
                    log("TARGETS " + r + " webview_at_dp " + Math.round(l[0] / d) + " " + Math.round(l[1] / d));
                    try {
                        org.json.JSONObject o = new org.json.JSONObject(new org.json.JSONTokener(r).nextValue().toString());
                        for (String k : new String[] {"link", "search"}) {
                            org.json.JSONArray p = o.optJSONArray(k);
                            // window pixels: CSS px * devicePixelRatio + the WebView's position (the window layer's logical
                            // pixels at output scale 1, as the appdrive taps them)
                            double r2 = o.optDouble("dpr", d);
                            if (p != null) log("TARGET " + k + " " + (Math.round(p.getInt(0) * r2) + l[0]) + " " + (Math.round(p.getInt(1) * r2) + l[1])
                                    + (k.equals("link") ? " " + o.optString("href") : ""));
                        }
                    } catch (org.json.JSONException e) { log("targets: " + e); }
                });
            }
            @Override public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
                log("error " + e.getErrorCode() + " " + e.getDescription() + " " + r.getUrl() + (r.isForMainFrame() ? " main" : ""));
            }
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) { log("navigate " + r.getUrl()); return false; }
        });
        wv.setOnScrollChangeListener((v, x, y, ox, oy) -> { if (Math.abs(y - oy) > 0) log("scroll y=" + y); });
        setContentView(wv);
        wv.loadUrl(url);
        log("loadUrl " + url + " " + times());
    }
}
