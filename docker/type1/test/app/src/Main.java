package dev.type1.probe;

import android.app.Activity;
import android.content.*;
import android.database.*;
import android.net.Uri;
import android.net.http.SslError;
import android.os.*;
import android.util.Log;
import android.webkit.*;
import java.io.*;
import java.util.*;

/** Runs its steps one after another; each writes "PROBE name=value" to the log, which test.py compares. */
public class Main extends Activity {
  WebView web;
  Handler main = new Handler(Looper.getMainLooper());
  boolean proceed, intercept, blockAlert;
  final List<String> seen = new ArrayList<>();
  Runnable then;
  String until;

  static void say(String k, Object v) { Log.i("PROBE", k + "=" + v); }

  static class Bridge {
    @JavascriptInterface public String join(String a, int b, boolean c) { return a + ":" + b + ":" + c + ":" + Thread.currentThread().getName().startsWith("JavaBridge"); }
    @JavascriptInterface public int sum(int[] n) { int t = 0; for (int i : n) t += i; return t; }
    public String hidden() { return "never"; }
  }

  void event(String e) {
    seen.add(e);
    if (until != null && e.startsWith(until)) { until = null; Runnable r = then; then = null; main.postDelayed(r, 150); }
  }

  void load(String url, String wait, Runnable next) { seen.clear(); until = wait; then = next; web.loadUrl(url); guard(wait); }

  void guard(final String wait) {
    final Runnable mine = then;
    main.postDelayed(() -> { if (then == mine && then != null) { say("TIMEOUT", wait + " saw " + seen); until = null; Runnable r = then; then = null; r.run(); } }, 9000);
  }

  String errors() { String o = ""; for (String e : seen) if (e.startsWith("error")) o += e; return o; }

  void js(String s, java.util.function.Consumer<String> r) { web.evaluateJavascript(s, r::accept); }

  interface Ask { Object of() throws Exception; }

  /** The package manager's calls that take a flags object (API 33): which of them do not answer. */
  void packages() {
    android.content.pm.PackageManager p = getPackageManager();
    var c = android.content.pm.PackageManager.ComponentInfoFlags.of(0); var r = android.content.pm.PackageManager.ResolveInfoFlags.of(0);
    var i = android.content.pm.PackageManager.PackageInfoFlags.of(0); var a = android.content.pm.PackageManager.ApplicationInfoFlags.of(0);
    String own = getPackageName(); Intent main = new Intent(Intent.ACTION_MAIN).setPackage(own);
    Map<String, Ask> all = new LinkedHashMap<>();
    all.put("activity", () -> p.getActivityInfo(new ComponentName(this, Main.class), c).exported);
    all.put("service", () -> p.getServiceInfo(new ComponentName(this, Closed.class), c).exported);
    all.put("receiver", () -> p.getReceiverInfo(new ComponentName(this, Heard.class), c).exported);
    all.put("provider", () -> p.getProviderInfo(new ComponentName(this, Data2.class), c).exported);
    all.put("package", () -> p.getPackageInfo(own, i).packageName.equals(own));
    all.put("application", () -> p.getApplicationInfo(own, a).packageName.equals(own));
    all.put("installed", () -> p.getInstalledPackages(i).size() > 0 && p.getInstalledApplications(a).size() > 0);
    all.put("resolve", () -> p.resolveActivity(main, r) != null);
    all.put("query", () -> p.queryIntentActivities(main, r).size() + p.queryIntentServices(main, r).size() + p.queryBroadcastReceivers(main, r).size() + p.queryIntentContentProviders(main, r).size());
    all.put("service-resolve", () -> p.resolveService(new Intent(this, Open.class), r) != null);
    all.put("authority", () -> p.resolveContentProvider(own + ".open", c) != null);
    String o = "";
    for (var e : all.entrySet()) { try { o += e.getKey() + ":" + e.getValue().of() + " "; } catch (Throwable t) { o += e.getKey() + ":" + t.getClass().getSimpleName() + " "; } }
    say("packages", o.trim());
  }

  @Override protected void onCreate(Bundle b) {
    super.onCreate(b);
    File kept = new File(getFilesDir(), "kept");
    say("kept", kept.length());
    if (getIntent().hasExtra("crash")) try (FileWriter w = new FileWriter(kept, true)) { w.write("x"); } catch (IOException e) { say("kept", e); }
    if (getIntent().hasExtra("die")) try { new File(getFilesDir(), "die").createNewFile(); throw new IllegalStateException("probe dies"); } catch (IOException e) { say("die", e); }
    if (getIntent().hasExtra("crash")) throw new IllegalStateException("probe crash " + getIntent().getStringExtra("crash"));
    if (getIntent().hasExtra("packages")) packages();
    web = new WebView(this);
    setContentView(web);
    web.setWebViewClient(new WebViewClient() {
      @Override public void onPageStarted(WebView v, String u, android.graphics.Bitmap i) { event("started " + u); }
      @Override public void onPageFinished(WebView v, String u) { event("finished " + u); }
      @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) { event("override " + r.getUrl()); return !r.getUrl().getScheme().startsWith("http"); }
      @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
        if (!intercept || !r.getUrl().getPath().endsWith("/made")) return null;
        return new WebResourceResponse("text/html", "utf-8", new ByteArrayInputStream("<title>made here</title>made".getBytes()));
      }
      @Override public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) { if (r.isForMainFrame()) event("error " + e.getErrorCode() + " " + e.getDescription()); }
      @Override public void onReceivedHttpError(WebView v, WebResourceRequest r, WebResourceResponse e) { if (r.isForMainFrame()) event("http " + e.getStatusCode()); }
      @Override public void onReceivedSslError(WebView v, SslErrorHandler h, SslError e) { event("ssl " + e.getPrimaryError()); if (proceed) h.proceed(); else h.cancel(); }
    });
    web.setWebChromeClient(new WebChromeClient() {
      @Override public void onReceivedTitle(WebView v, String t) { event("title " + t); }
      @Override public boolean onConsoleMessage(ConsoleMessage m) { event("console " + m.messageLevel() + " " + m.message()); return true; }
      @Override public boolean onJsAlert(WebView v, String u, String m, JsResult r) { event("alert " + m); if (blockAlert) return false; r.confirm(); return true; }
      @Override public boolean onJsConfirm(WebView v, String u, String m, JsResult r) { r.cancel(); return true; }
    });
    Heard.context = this;
    if (getIntent().hasExtra("server")) main.post(this::one);
    else { web.getSettings().setJavaScriptEnabled(true); web.loadUrl("file:///android_asset/page.html"); }
  }

  void one() {
    WebSettings s = web.getSettings();
    say("defaults", s.getJavaScriptEnabled() + "," + s.getAllowFileAccess() + "," + s.getAllowUniversalAccessFromFileURLs());
    load("file:///android_asset/page.html", "finished", () -> {
      say("js_off", !seen.toString().contains("page script ran"));
      s.setJavaScriptEnabled(true);
      web.addJavascriptInterface(new Bridge(), "B");
      load("file:///android_asset/page.html", "finished", this::two);
    });
  }

  void two() {
    say("js_on", seen.contains("console LOG page script ran"));
    say("title", web.getTitle());
    js("B.join('가',7,true)+'|'+B.sum([1,2,3])+'|'+typeof B.hidden+'|'+typeof B.getClass", r -> { say("bridge", r);
    js("({a:[1,'x'],b:null})", r2 -> { say("eval_object", r2);
    js("undefined", r3 -> { say("eval_undefined", r3);
    js("confirm('?')", r4 -> { say("confirm", r4);
    js("alert(document.domain+'!');1", r5 -> { say("alert", seen.contains("alert !")); three(); }); }); }); }); });
  }

  String server;

  void three() {
    server = getIntent().getStringExtra("server");
    CookieManager.getInstance().setCookie("http://" + server + "/", "sid=from-app");
    Map<String, String> h = new HashMap<>();
    h.put("X-Probe", "yes");
    seen.clear(); until = "finished"; then = () -> js("document.body.innerText", r -> { say("headers_cookies", r); say("url", web.getUrl()); four(); });
    web.loadUrl("http://" + server + "/echo", h); guard("echo");
  }

  void four() {
    load("http://" + server + "/redirect", "finished", () -> {
      say("redirect", seen);
      say("can_go_back", web.canGoBack());
      seen.clear(); until = "finished"; then = () -> { say("back", web.getUrl());
        load("http://" + server + "/missing", "finished", () -> { say("http_error", seen.contains("http 404"));
        intercept = true;
        load("http://" + server + "/made", "finished", () -> { say("intercept", web.getTitle());
        web.postUrl("http://" + server + "/echo", "a=1&b=2".getBytes()); seen.clear(); until = "finished"; then = () -> js("document.body.innerText", r -> { say("post", r); five(); }); guard("post"); }); }); };
      web.goBack(); guard("back");
    });
  }

  void five() {
    load("http://10.0.2.2:1999/", "error", () -> { say("refused", errors());
    String tls = getIntent().getStringExtra("tls");
    load("https://" + tls + "/echo", "ssl", () -> { say("ssl_cancel", web.getTitle() + " " + seen);
    proceed = true;
    load("https://" + tls + "/secret", "finished", () -> { say("ssl_proceed", web.getTitle());
    web.loadDataWithBaseURL("https://trusted.example/a/", "<title>based</title><script>document.title=location.origin+' '+typeof B</script>", "text/html", "utf-8", null);
    seen.clear(); until = "finished"; then = () -> { say("base_url", web.getTitle() + " " + web.getUrl());
    web.loadData("<title>data</title><p>한글</p>", "text/html; charset=utf-8", null);
    seen.clear(); until = "finished"; then = this::six; guard("data"); }; guard("base"); }); }); });
  }

  void six() {
    say("data", web.getTitle());
    try {
      File f = new File(getFilesDir(), "own.html");
      try (FileWriter w = new FileWriter(f)) { w.write("<title>file ok</title><script>var x=new XMLHttpRequest();try{x.open('GET','secret.txt',false);x.send();document.title='read '+x.responseText}catch(e){document.title='blocked'}</script>"); }
      try (FileWriter w = new FileWriter(new File(getFilesDir(), "secret.txt"))) { w.write("SECRET"); }
      String u = "file://" + f.getPath();
      load(u, "error", () -> { say("file_denied", errors());
      web.getSettings().setAllowFileAccess(true);
      load(u, "finished", () -> { say("file_allowed", web.getTitle());
      js("var f=document.createElement('iframe');f.onload=function(){try{document.title='frame '+f.contentDocument.body.innerText}catch(e){document.title='frame blocked'}};f.src='secret.txt';document.body.appendChild(f);1", q -> main.postDelayed(() -> js("document.title", q2 -> { say("file_frame", q2); seven(u); }), 500)); }); });
    } catch (IOException e) { say("six", e); }
  }

  void seven(String u) {
      WebView w2 = new WebView(this);
      w2.getSettings().setJavaScriptEnabled(true); w2.getSettings().setAllowFileAccess(true); w2.getSettings().setAllowFileAccessFromFileURLs(true); w2.getSettings().setAllowUniversalAccessFromFileURLs(true);
      w2.setWebViewClient(new WebViewClient() { @Override public void onPageFinished(WebView v, String x) { main.postDelayed(() -> { say("file_universal", w2.getTitle()); w2.destroy(); web.clearHistory(); load("file:///android_asset/page.html", "finished", () -> say("DONE", "1")); }, 200); } });
      w2.loadUrl(u);
  }

  // ---- for hook tests
  static int add(int a, long b) { return (int) (a + b); }
  static boolean rooted() { return true; }
  private String secret = "field-secret";
  static byte[] seal(byte[] in, double d) { return in; }
  static void fail(String why) { throw new IllegalStateException(why); }
  static String all() { String t; try { fail("x"); t = "none"; } catch (IllegalStateException e) { t = e.getMessage(); } return add(2, 3L) + "," + rooted() + "," + new String(seal("ab".getBytes(), 1.5)) + "," + t; }
}
