package io.github.jimbambuli.ahl.web;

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
    String dl;
    volatile boolean finished;
    android.webkit.ValueCallback<android.net.Uri[]> chooser;

    static void log(String s) { System.err.println("WEB " + s); Log.i("AhlWeb", s); }
    String times() {
        return "ms=" + (SystemClock.uptimeMillis() - t0) + " process_ms=" + (SystemClock.uptimeMillis() - android.os.Process.getStartUptimeMillis());
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        t0 = SystemClock.uptimeMillis();
        String url = getIntent().getStringExtra("url");
        if (url == null) url = "file:///android_asset/test.html";   // local page (smoke test); am: AHL_AM_URL
        // ?dl=URL: the local page with its download link to URL (smoke test "files": a local HTTP server)
        dl = android.net.Uri.parse(url).getQueryParameter("dl");
        if (dl != null) url = "file:///android_asset/test.html";
        long tw = SystemClock.uptimeMillis();
        wv = new WebView(this);
        log("new WebView ms=" + (SystemClock.uptimeMillis() - tw) + " provider " + WebView.getCurrentWebViewPackage().packageName
                + " " + WebView.getCurrentWebViewPackage().versionName);
        wv.getSettings().setJavaScriptEnabled(true);
        wv.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onConsoleMessage(ConsoleMessage m) { log("CONSOLE " + m.message()); return true; }
            @Override public void onReceivedTitle(WebView v, String t) { log("title " + t); }
            @Override public boolean onShowFileChooser(WebView v, android.webkit.ValueCallback<android.net.Uri[]> cb, FileChooserParams p) { return chooser(cb, p); }
        });
        wv.setWebViewClient(new WebViewClient() {
            boolean painted;
            @Override public void onPageStarted(WebView v, String u, Bitmap f) { log("page_started " + u + " " + times()); }
            @Override public void onPageCommitVisible(WebView v, String u) {
                log("first_paint " + u + " " + times());
                if (painted) return;
                painted = true;
                v.postVisualStateCallback(1, new WebView.VisualStateCallback() {
                    @Override public void onComplete(long id) { log("painted " + times()); pixels(v); }
                });
            }
            @Override public void onPageFinished(WebView v, String u) {
                finished = true;
                log("page_finished " + u + " title=" + v.getTitle() + " " + times());
                // test drive targets: centre of the first article link and of the search field, in window dp
                int[] l = new int[2]; v.getLocationInWindow(l);
                float d = getResources().getDisplayMetrics().density;
                String js = "(function(){function vis(e){if(!e)return false;var r=e.getBoundingClientRect();return r.width>8&&r.height>8&&r.top>=0&&r.left>=0&&r.right<=innerWidth&&r.bottom<=innerHeight}"
                        + "function c(e){if(!e)return null;var r=e.getBoundingClientRect();return [Math.round(r.left+r.width/2),Math.round(r.top+r.height/2)]}"
                        + "function first(sel){var l=document.querySelectorAll(sel);for(var i=0;i<l.length;i++)if(vis(l[i]))return l[i];return null}"
                        + "var a=first('[data-ahl=link]'),as=a?[]:document.querySelectorAll('a[href]');for(var i=0;i<as.length&&!a;i++){var q=as[i].pathname||'';"
                        + "if(q.indexOf('/wiki/')==0&&q.indexOf(':')<0&&q!='/wiki/Main_Page'&&vis(as[i]))a=as[i]}"
                        + "var s=first('[data-ahl=search], input[name=search], #searchIcon, a[href*=\\\"Special:Search\\\"]');"
                        + "return JSON.stringify({link:c(a),href:a?a.getAttribute('href'):null,search:c(s),file:c(first('[data-ahl=file]')),dl:c(first('[data-ahl=dl]')),searchTag:s?s.tagName+'#'+s.id:null,"
                        + "dpr:devicePixelRatio,w:innerWidth,h:innerHeight,y:scrollY})})()";
                if (dl != null) v.evaluateJavascript("document.querySelector('[data-ahl=dl]').href=" + org.json.JSONObject.quote(dl), null);
                // typed text and focus changes of the page, for the test drive (console -> log)
                v.evaluateJavascript("document.addEventListener('input',function(e){console.log('INPUT '+e.target.value)},true);"
                        + "document.addEventListener('focusin',function(e){console.log('FOCUS '+e.target.tagName+'#'+e.target.id)},true)", null);
                v.evaluateJavascript(js, r -> {
                    log("TARGETS " + r + " webview_at_dp " + Math.round(l[0] / d) + " " + Math.round(l[1] / d));
                    try {
                        org.json.JSONObject o = new org.json.JSONObject(new org.json.JSONTokener(r).nextValue().toString());
                        for (String k : new String[] {"link", "search", "file", "dl"}) {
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
        wv.setDownloadListener(this::download);
        registerReceiver(new android.content.BroadcastReceiver() {
            @Override public void onReceive(android.content.Context c, android.content.Intent i) { downloaded(i.getLongExtra(android.app.DownloadManager.EXTRA_DOWNLOAD_ID, -1)); }
        }, new android.content.IntentFilter(android.app.DownloadManager.ACTION_DOWNLOAD_COMPLETE), RECEIVER_EXPORTED);
        setContentView(wv);
        wv.loadUrl(url);
        log("loadUrl " + url + " " + times());
        // for the test's diagnosis: the page not finished after 20 s, where this process' threads are
        Thread watch = new Thread(() -> {
            SystemClock.sleep(20000);
            if (finished) return;
            StringBuilder sb = new StringBuilder("not finished after 20 s, threads:");
            Thread.getAllStackTraces().forEach((t, st) -> {
                sb.append("\n\"").append(t.getName()).append("\" ").append(t.getState());
                for (StackTraceElement e : st) sb.append("\n  at ").append(e);
            });
            log(sb.toString());
        }, "web-watch");
        watch.setDaemon(true);
        watch.start();
    }

    /** What the WebView draws, as View.draw into a bitmap (the software path of the provider): the colour at the page's
     *  background (the local page: #e0f2f1) and a checksum of all pixels, for the test (log line "pixels"). */
    void pixels(WebView v) {
        if (v.getWidth() == 0 || v.getHeight() == 0) { log("pixels none (no size)"); return; }
        Bitmap b = Bitmap.createBitmap(v.getWidth(), v.getHeight(), Bitmap.Config.ARGB_8888);
        v.draw(new android.graphics.Canvas(b));
        int[] px = new int[b.getWidth() * b.getHeight()];
        b.getPixels(px, 0, b.getWidth(), 0, 0, b.getWidth(), b.getHeight());
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        java.util.Set<Integer> colours = new java.util.HashSet<>();
        for (int p : px) { crc.update(p); if (colours.size() < 1000) colours.add(p); }
        log(String.format("pixels %dx%d background #%06x colours %d%s crc %08x", b.getWidth(), b.getHeight(),
                b.getPixel(b.getWidth() - 4, b.getHeight() / 2) & 0xffffff, colours.size(), colours.size() >= 1000 ? "+" : "", crc.getValue()));
    }

    /** <input type=file>: the chooser's intent (GET_CONTENT) as a browser app starts it; the picked documents go to the page. */
    boolean chooser(android.webkit.ValueCallback<android.net.Uri[]> cb, WebChromeClient.FileChooserParams p) {
        android.content.Intent i = p.createIntent();
        log("chooser " + i.getAction() + " " + i.getType() + " accept " + java.util.Arrays.toString(p.getAcceptTypes()));
        try { startActivityForResult(i, 7); }
        catch (android.content.ActivityNotFoundException e) { log("chooser none " + e); return false; }
        chooser = cb;
        return true;
    }
    @Override protected void onActivityResult(int req, int res, android.content.Intent data) {
        if (req != 7 || chooser == null) return;
        android.net.Uri[] r = WebChromeClient.FileChooserParams.parseResult(res, data);
        log("chooser result " + java.util.Arrays.toString(r));
        chooser.onReceiveValue(r);
        chooser = null;
    }
    /** A download of the page (DownloadListener): DownloadManager into the public Download folder, as browsers do. */
    void download(String url, String agent, String disposition, String mime, long length) {
        String name = android.webkit.URLUtil.guessFileName(url, disposition, mime);
        long id = getSystemService(android.app.DownloadManager.class).enqueue(new android.app.DownloadManager.Request(android.net.Uri.parse(url))
                .setMimeType(mime).addRequestHeader("User-Agent", agent)
                .setDestinationInExternalPublicDir(android.os.Environment.DIRECTORY_DOWNLOADS, name)
                .setNotificationVisibility(android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED));
        log("download " + url + " " + mime + " as " + name + " id " + id);
    }
    /** ACTION_DOWNLOAD_COMPLETE: the row and the file as the app gets them. */
    void downloaded(long id) {
        new Thread(() -> {
            android.app.DownloadManager dm = getSystemService(android.app.DownloadManager.class);
            try (android.database.Cursor c = dm.query(new android.app.DownloadManager.Query().setFilterById(id));
                    android.os.ParcelFileDescriptor p = dm.openDownloadedFile(id); java.io.InputStream in = new android.os.ParcelFileDescriptor.AutoCloseInputStream(p)) {
                String local = c.moveToFirst() ? c.getString(c.getColumnIndexOrThrow(android.app.DownloadManager.COLUMN_LOCAL_URI)) : null;
                log("download done " + id + " local " + local + " read " + new String(in.readAllBytes()).trim());
            } catch (Exception e) { log("download done " + id + " error " + e); }
        }).start();
    }
}
