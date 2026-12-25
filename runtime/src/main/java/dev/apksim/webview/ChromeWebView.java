package dev.apksim.webview;

import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.RectF;
import android.net.Uri;
import android.net.http.SslCertificate;
import android.net.http.SslError;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.security.NetworkSecurityPolicy;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.DownloadListener;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.SslErrorHandler;
import android.webkit.ValueCallback;
import android.webkit.WebBackForwardList;
import android.webkit.WebChromeClient;
import android.webkit.WebHistoryItem;
import android.webkit.WebMessage;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebViewProvider;
import java.io.ByteArrayInputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.fakes.RoboWebSettings;
import org.robolectric.util.ReflectionHelpers;

/**
 * android.webkit.WebView on Linux: a page of a real, headless Chromium ({@link Cdp}), which a device's WebView is too. The
 * page's pixels come as a screencast and are the view's own picture; touches, keys and the app's calls go the other way.
 * What a security check looks at is a device's: JavaScript off until the app turns it on, @JavascriptInterface objects,
 * shouldOverrideUrlLoading and shouldInterceptRequest, file and cleartext rules, certificate errors, console and dialogs.
 * Main thread unless said. docs/type1.md lists what is missing.
 */
final class ChromeWebView {
  private static final ExecutorService WORK = pool("apksim-webview", 0), BRIDGE = pool("JavaBridge", 1);
  private static final Map<Method, Method> MINE = new ConcurrentHashMap<>();
  private static final Method NONE = Object.class.getMethods()[0];
  private static final WebViewProvider EMPTY = ReflectionHelpers.createDeepProxy(WebViewProvider.class);
  private static final Set<String> SAID = ConcurrentHashMap.newKeySet();
  private static final Set<String> NOT_YET = Set.of("findAllAsync", "saveWebArchive", "createPrintDocumentAdapter", "capturePicture", "documentHasImages",
      "createWebMessageChannel", "zoomIn", "zoomOut", "zoomBy", "saveState", "restoreState");

  private final WebView webView;
  private final WebView.PrivateAccess view;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final float density;
  private final WebSettings settings = new RoboWebSettings();
  private final JsBridge bridge = new JsBridge();
  private final Nodes nodes = new Nodes();
  private volatile WebViewClient client;
  private volatile WebChromeClient chrome;
  private DownloadListener downloads;

  private volatile Cdp cdp;
  private volatile String session;
  private String target;
  private volatile String frame;
  private boolean destroyed;
  private String script;  // the bridge's, as Chromium names it

  private volatile String url;
  private String original;
  private String title = "";
  private int progress = 100;
  private int contentHeight;
  /** The address the app's own load is on its way to: shouldOverrideUrlLoading is not asked about it. */
  private volatile String asked;
  private volatile Map<String, String> headers = Map.of();
  private final Map<String, byte[]> texts = new ConcurrentHashMap<>();  // loadDataWithBaseURL's, by base
  private volatile String trusted;  // the host whose certificate the app has accepted
  private String failed;  // the address of the load whose failure the app has heard
  private boolean sentFinish = true;
  private List<String[]> history = List.of();  // id, url, title
  private int at = -1;
  private Bitmap picture;
  private int background = Color.WHITE;
  private boolean editing;

  private ChromeWebView(WebView webView, WebView.PrivateAccess view) {
    this.webView = webView;
    this.view = view;
    density = webView.getResources().getDisplayMetrics().density;
    int sdk = webView.getContext().getApplicationInfo().targetSdkVersion;
    settings.setAllowFileAccess(sdk < 30);
    settings.setAllowFileAccessFromFileURLs(sdk < 16);
    settings.setAllowUniversalAccessFromFileURLs(sdk < 16);
    RoboWebSettings.setDefaultUserAgentOverride(WebViewShadows.userAgent(webView.getContext()));
  }

  private static ExecutorService pool(String name, int threads) {
    java.util.concurrent.ThreadFactory f = r -> {
      Thread t = new Thread(r, name);
      t.setDaemon(true);
      return t;
    };
    return threads == 0 ? Executors.newCachedThreadPool(f) : Executors.newFixedThreadPool(threads, f);
  }

  // ---------------------------------------------------------------- the provider (as SimWebView's)

  static WebViewProvider provider(WebView webView, WebView.PrivateAccess view) {
    ChromeWebView v = new ChromeWebView(webView, view);
    return (WebViewProvider) Proxy.newProxyInstance(ChromeWebView.class.getClassLoader(),
        new Class<?>[] {WebViewProvider.class, WebViewProvider.ViewDelegate.class, WebViewProvider.ScrollDelegate.class},
        (self, method, args) -> v.call(self, method, args == null ? new Object[0] : args));
  }

  private Object call(Object self, Method m, Object[] args) throws Throwable {
    String name = m.getName();
    if (name.equals("getViewDelegate") || name.equals("getScrollDelegate")) return self;
    Method mine = MINE.computeIfAbsent(m, k -> {
      Method found = find(ChromeWebView.class, name, k);
      if (found == null) found = find(WebView.PrivateAccess.class, "super_" + name, k);
      return found == null ? NONE : found;
    });
    try {
      if (mine != NONE) return mine.invoke(mine.getDeclaringClass() == ChromeWebView.class ? this : view, args);
      if (NOT_YET.contains(name)) once("WebView." + name + " does nothing yet");
      if (m.getDeclaringClass() == WebViewProvider.class && !m.isDefault()) return m.invoke(EMPTY, args);
    } catch (InvocationTargetException e) {
      throw e.getCause();
    }
    return ReflectionHelpers.defaultValueForType(m.getReturnType().getName());
  }

  private static Method find(Class<?> in, String name, Method like) {
    for (Method m : in.getDeclaredMethods()) {
      if (!m.getName().equals(name) || !Arrays.equals(m.getParameterTypes(), like.getParameterTypes())) continue;
      if (in == ChromeWebView.class && !java.lang.reflect.Modifier.isPublic(m.getModifiers())) continue;
      m.setAccessible(true);
      return m;
    }
    return null;
  }

  private static void once(String line) {
    if (SAID.add(line)) System.err.println("[apksim] webview: " + line);
  }

  public void init(Map<String, Object> javaScriptInterfaces, boolean privateBrowsing) {
    if (javaScriptInterfaces != null) javaScriptInterfaces.forEach((n, o) -> bridge.add(n, o));
    webView.setWillNotDraw(false);
    webView.setFocusable(true);
    webView.setFocusableInTouchMode(true);
  }

  public Handler getHandler(Handler own) {
    return own;
  }

  public View findFocus(View own) {
    return own;
  }

  public boolean shouldDelayChildPressedState() {
    return true;
  }

  public WebSettings getSettings() {
    return settings;
  }

  public void setWebViewClient(WebViewClient c) {
    client = c;
  }

  public WebViewClient getWebViewClient() {
    return client == null ? new WebViewClient() : client;
  }

  public void setWebChromeClient(WebChromeClient c) {
    chrome = c;
  }

  public WebChromeClient getWebChromeClient() {
    return chrome;
  }

  public void setDownloadListener(DownloadListener l) {
    downloads = l;
  }

  public void addJavascriptInterface(Object o, String name) {
    bridge.add(name, o);
  }

  public void removeJavascriptInterface(String name) {
    bridge.remove(name);
  }

  // ---------------------------------------------------------------- the browser

  private java.util.concurrent.CompletableFuture<JSONObject> send(String method, Object... params) {
    Cdp c = cdp;
    return c == null ? java.util.concurrent.CompletableFuture.failedFuture(new IOException("no page")) : c.send(session, method, params);
  }

  /** The page, made at the first load. */
  private boolean page(String call) {
    if (destroyed) return false;
    if (cdp != null) return true;
    try {
      if (!Cdp.available()) throw new IOException("there is no Chromium in this image");
      Path data = webView.getContext().getDataDir().toPath().resolve("app_webview");
      Cdp c = Cdp.get(data, settings.getAllowFileAccessFromFileURLs(), settings.getAllowUniversalAccessFromFileURLs());
      target = Cdp.await(c.send(null, "Target.createTarget", "url", "about:blank"), 20_000).getString("targetId");
      session = Cdp.await(c.send(null, "Target.attachToTarget", "targetId", target, "flatten", true), 10_000).getString("sessionId");
      c.listen(session, this::event);
      cdp = c;
      for (String domain : List.of("Page", "Runtime", "Network", "Log")) send(domain + ".enable");
      send("Fetch.enable", "patterns", new JSONArray().put(new JSONObject().put("urlPattern", "*")));
      send("Emulation.setTouchEmulationEnabled", "enabled", true);
      send("Emulation.setFocusEmulationEnabled", "enabled", true);
      frame = Cdp.await(send("Page.getFrameTree"), 10_000).getJSONObject("frameTree").getJSONObject("frame").getString("id");
      size();
      return true;
    } catch (IOException | JSONException e) {
      System.err.println("[apksim] webview: WebView." + call + ": no page: " + e.getMessage());
      return false;
    }
  }

  /** The view's size and the settings a page is laid out with. */
  private void size() {
    if (cdp == null) return;
    var dm = webView.getResources().getDisplayMetrics();
    int w = webView.getWidth() > 0 ? webView.getWidth() : dm.widthPixels, h = webView.getHeight() > 0 ? webView.getHeight() : dm.heightPixels;
    // Without useWideViewPort a page is laid out as wide as the view, whatever its viewport tag says.
    send("Emulation.setDeviceMetricsOverride", "width", Math.max(1, Math.round(w / density)), "height", Math.max(1, Math.round(h / density)),
        "deviceScaleFactor", density, "mobile", settings.getUseWideViewPort());
    send("Page.stopScreencast");
    send("Page.startScreencast", "format", "png", "maxWidth", w, "maxHeight", h, "everyNthFrame", 1);
  }

  /** What the settings say now, for the page about to come. */
  private void prepare() {
    size();
    send("Emulation.setScriptExecutionDisabled", "value", !settings.getJavaScriptEnabled());
    send("Emulation.setUserAgentOverride", "userAgent", settings.getUserAgentString());
    if (script != null) send("Page.removeScriptToEvaluateOnNewDocument", "identifier", script);
    script = null;
    String s = bridge.script();
    if (s != null) {
      send("Page.addScriptToEvaluateOnNewDocument", "source", s).thenAccept(r -> main.post(() -> script = r.optString("identifier")));
    }
  }

  public void destroy() {
    destroyed = true;
    Cdp c = cdp;
    cdp = null;
    if (c != null) {
      c.forget(session);
      c.send(null, "Target.closeTarget", "targetId", target);
    }
    bridge.clear();
    client = null;
    chrome = null;
    picture = null;
  }

  // ---------------------------------------------------------------- loading

  public void loadUrl(String to) {
    loadUrl(to, null);
  }

  public void loadUrl(String to, Map<String, String> with) {
    if (to == null || destroyed) return;
    if (to.regionMatches(true, 0, "javascript:", 0, 11)) {
      if (cdp != null && settings.getJavaScriptEnabled()) evaluate(Uri.decode(to.substring(11)));
      return;
    }
    String full = to.contains(":") ? to : "http://" + to;
    open(full, full, with == null ? Map.of() : Map.copyOf(with));
  }

  private void open(String to, String shown, Map<String, String> with) {
    if (!page("loadUrl")) return;
    prepare();
    cookies(to);
    headers = with;
    asked = to;
    failed = null;
    original = shown;
    url = shown;
    if (!host(to).equals(trusted)) {
      trusted = null;
      send("Security.setIgnoreCertificateErrors", "ignore", false);
    }
    progress(10);
    send("Page.navigate", "url", to).whenComplete((r, e) -> {
      String error = e != null ? "net::ERR_FAILED" : r.optString("errorText");
      if (!error.isEmpty() && !error.equals("net::ERR_ABORTED")) main.post(() -> failed(to, error));
    });
  }

  public void postUrl(String to, byte[] body) {
    if (!page("postUrl")) return;
    texts.put("post:" + to, body == null ? new byte[0] : body);
    open(to, to, Map.of("Content-Type", "application/x-www-form-urlencoded"));
  }

  public void loadData(String data, String mime, String encoding) {
    boolean base64 = "base64".equalsIgnoreCase(encoding);
    String to = "data:" + (mime == null || mime.isEmpty() ? "text/html" : mime) + (base64 ? ";base64," : ",") + (data == null ? "" : data);
    open(to, to, Map.of());
  }

  public void loadDataWithBaseURL(String base, String data, String mime, String encoding, String historyUrl) {
    byte[] bytes = (data == null ? "" : data).getBytes(StandardCharsets.UTF_8);
    String type = mime == null || mime.isEmpty() ? "text/html" : mime;
    if (base == null || base.isEmpty() || base.startsWith("about:") || base.startsWith("data:")) {
      open("data:" + type + ";charset=utf-8;base64," + Base64.getEncoder().encodeToString(bytes), historyUrl == null ? "about:blank" : historyUrl, Map.of());
      return;
    }
    if (!base.matches("(?i)(https?|file):.*")) {
      once("loadDataWithBaseURL with a base of another scheme (" + scheme(base) + "): the page has no origin here");
      loadDataWithBaseURL(null, data, mime, encoding, historyUrl);
      return;
    }
    texts.put(base, (type + "\n" + new String(bytes, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8));
    open(base, historyUrl == null ? "about:blank" : historyUrl, Map.of());
  }

  /** The app's cookies (CookieManager is Robolectric's), given to the browser before it asks. */
  private void cookies(String to) {
    if (!to.startsWith("http")) return;
    String all = CookieManager.getInstance().getCookie(to);
    if (all == null) return;
    for (String c : all.split(";\\s*")) {
      int eq = c.indexOf('=');
      if (eq > 0) send("Network.setCookie", "name", c.substring(0, eq).strip(), "value", c.substring(eq + 1), "url", to);
    }
  }

  public void reload() {
    if (cdp == null || url == null) return;
    prepare();
    asked = url;
    send("Page.reload");
  }

  public void stopLoading() {
    if (cdp != null) send("Page.stopLoading");
  }

  private void progress(int p) {
    progress = p;
    WebChromeClient c = chrome;
    if (c != null) c.onProgressChanged(webView, p);
  }

  // ---------------------------------------------------------------- what the browser says (reading thread)

  private void event(String method, JSONObject p) {
    switch (method) {
      case "Fetch.requestPaused" -> WORK.execute(() -> request(p));
      case "Page.javascriptDialogOpening" -> {
        String text = p.optString("message");
        if (text.startsWith(Mac.BRIDGE)) {
          BRIDGE.execute(() -> send("Page.handleJavaScriptDialog", "accept", true, "promptText", bridge.call(text.substring(Mac.BRIDGE.length()))));
        } else {
          main.post(() -> dialog(p));
        }
      }
      case "Page.screencastFrame" -> {
        send("Page.screencastFrameAck", "sessionId", p.optInt("sessionId"));
        byte[] png = Base64.getDecoder().decode(p.optString("data"));
        main.post(() -> {
          Bitmap b = BitmapFactory.decodeByteArray(png, 0, png.length);
          if (b != null && !destroyed) {
            picture = b;
            webView.invalidate();
          }
        });
      }
      case "Page.frameNavigated" -> {
        JSONObject f = p.optJSONObject("frame");
        if (f != null && !f.has("parentId")) main.post(() -> arrived(f.optString("url"), f.optString("unreachableUrl")));
      }
      case "Page.navigatedWithinDocument" -> {
        if (p.optString("frameId").equals(frame)) {
          main.post(() -> {
            url = p.optString("url");
            places();
            if (client != null) client.doUpdateVisitedHistory(webView, url, false);
          });
        }
      }
      case "Page.loadEventFired" -> main.post(this::finished);
      case "Page.frameRequestedNavigation" -> {
        String to = p.optString("url");
        // Schemes of apps' own never become a request; the others are asked about in request().
        if (p.optString("frameId").equals(frame) && !to.matches("(?i)(https?|file|data|about|blob|javascript|ftp|chrome.*):.*")) {
          main.post(() -> {
            if (!overridden(to, false, true, Map.of(), "GET")) failed(to, "net::ERR_UNKNOWN_URL_SCHEME");
          });
        }
      }
      case "Runtime.consoleAPICalled" -> {
        StringBuilder text = new StringBuilder();
        JSONArray args = p.optJSONArray("args");
        for (int i = 0; args != null && i < args.length(); i++) {
          JSONObject a = args.optJSONObject(i);
          text.append(i > 0 ? " " : "").append(a.has("value") ? a.opt("value") : a.optString("description", a.optString("type")));
        }
        JSONObject trace = p.optJSONObject("stackTrace");
        JSONArray frames = trace == null ? null : trace.optJSONArray("callFrames");
        JSONObject top = frames == null || frames.length() == 0 ? new JSONObject() : frames.optJSONObject(0);
        console(text.toString(), top.optString("url"), top.optInt("lineNumber") + 1, p.optString("type"));
      }
      case "Runtime.exceptionThrown" -> {
        JSONObject d = p.optJSONObject("exceptionDetails"), x = d == null ? null : d.optJSONObject("exception");
        if (d != null) console(d.optString("text") + (x == null ? "" : " " + x.optString("description").split("\n")[0]), d.optString("url"), d.optInt("lineNumber") + 1, "error");
      }
      case "Log.entryAdded" -> {
        JSONObject e = p.optJSONObject("entry");
        if (e != null) console(e.optString("text"), e.optString("url"), e.optInt("lineNumber"), e.optString("level"));
      }
      case "Network.responseReceived" -> {
        JSONObject r = p.optJSONObject("response");
        if (r == null || r.optInt("status") < 400) return;
        boolean mainFrame = p.optString("type").equals("Document") && p.optString("frameId").equals(frame);
        WebResourceResponse out = new WebResourceResponse(r.optString("mimeType"), null, r.optInt("status"), r.optString("statusText").isEmpty() ? "Error" : r.optString("statusText"),
            strings(r.optJSONObject("headers")), new ByteArrayInputStream(new byte[0]));
        main.post(() -> {
          if (client != null) client.onReceivedHttpError(webView, new Request(r.optString("url"), mainFrame, false, false, "GET", Map.of()), out);
        });
      }
      case "Page.downloadWillBegin" -> main.post(() -> {
        if (downloads != null) downloads.onDownloadStart(p.optString("url"), settings.getUserAgentString(), "attachment; filename=\"" + p.optString("suggestedFilename") + "\"", "application/octet-stream", -1);
      });
      case "apksim.gone" -> main.post(() -> {
        cdp = null;
        System.err.println("[apksim] webview: Chromium has ended; the next load starts it again");
      });
      default -> {}
    }
  }

  private void arrived(String to, String unreachable) {
    if (destroyed || cdp == null || to.equals("about:blank") && original == null) return;
    boolean error = !unreachable.isEmpty() || to.startsWith("chrome-error:");
    if (!error && !(to.startsWith("data:") || original != null && texts.containsKey(to))) url = to;
    asked = null;
    bridge.committed();
    title = "";
    editing = false;
    sentFinish = false;
    places();
    if (client != null) {
      client.doUpdateVisitedHistory(webView, url, false);
      client.onPageStarted(webView, url, null);
      client.onPageCommitVisible(webView, url);
    }
    progress(70);
  }

  private void finished() {
    if (destroyed || cdp == null || sentFinish) return;
    sentFinish = true;
    evaluateRaw("[document.title,document.documentElement?document.documentElement.scrollHeight:0]").whenComplete((r, e) -> main.post(() -> {
      if (destroyed) return;
      JSONArray a = e == null && value(r) instanceof JSONArray v ? v : new JSONArray();
      title = a.optString(0);
      contentHeight = a.optInt(1);
      if (!title.isEmpty() && chrome != null) chrome.onReceivedTitle(webView, title);
      progress(100);
      places();
      if (client != null) client.onPageFinished(webView, url);
      webView.invalidate();
    }));
  }

  /** A load that failed: the certificate is the app's to judge, the rest it is told. */
  private void failed(String to, String error) {
    if (destroyed || to.equals(failed)) return;  // a request refused here comes back as the load's own failure too
    failed = to;
    WebViewClient c = client == null ? new WebViewClient() : client;
    if (error.startsWith("net::ERR_CERT_")) {
      int kind = error.contains("DATE") ? SslError.SSL_DATE_INVALID : error.contains("COMMON_NAME") ? SslError.SSL_IDMISMATCH : SslError.SSL_UNTRUSTED;
      boolean[] answered = {false};
      c.onReceivedSslError(webView, new SslErrorHandler() {
        @Override public void proceed() {
          if (answered[0]) return;
          answered[0] = true;
          main.post(() -> {
            trusted = host(to);
            send("Security.setIgnoreCertificateErrors", "ignore", true);
            open(to, to, headers);
          });
        }

        @Override public void cancel() {
          answered[0] = true;
        }
      }, new SslError(kind, new SslCertificate("", "", "", ""), to));
      return;
    }
    int code = switch (error) {
      case "net::ERR_NAME_NOT_RESOLVED", "net::ERR_INTERNET_DISCONNECTED" -> WebViewClient.ERROR_HOST_LOOKUP;
      case "net::ERR_CONNECTION_REFUSED", "net::ERR_CONNECTION_RESET", "net::ERR_ADDRESS_UNREACHABLE" -> WebViewClient.ERROR_CONNECT;
      case "net::ERR_CONNECTION_TIMED_OUT", "net::ERR_TIMED_OUT" -> WebViewClient.ERROR_TIMEOUT;
      case "net::ERR_UNKNOWN_URL_SCHEME" -> WebViewClient.ERROR_UNSUPPORTED_SCHEME;
      case "net::ERR_FILE_NOT_FOUND" -> WebViewClient.ERROR_FILE_NOT_FOUND;
      default -> WebViewClient.ERROR_UNKNOWN;
    };
    c.onReceivedError(webView, new Request(to, true, false, false, "GET", Map.of()), new WebResourceError() {
      public Object $$robo$getData() {
        return RoboData.of(this);
      }

      @Override public int getErrorCode() {
        return code;
      }

      @Override public CharSequence getDescription() {
        return error;
      }
    });
  }

  // ---------------------------------------------------------------- requests (worker threads)

  private record Request(String to, boolean mainFrame, boolean redirect, boolean gesture, String method, Map<String, String> headers) implements WebResourceRequest {
    @Override public Uri getUrl() {
      return Uri.parse(to);
    }

    @Override public boolean isForMainFrame() {
      return mainFrame;
    }

    @Override public boolean isRedirect() {
      return redirect;
    }

    @Override public boolean hasGesture() {
      return gesture;
    }

    @Override public String getMethod() {
      return method;
    }

    @Override public Map<String, String> getRequestHeaders() {
      return headers;
    }
  }

  /** Whether the app deals with the address itself. With no client of the app's, other apps are asked, as on a device. */
  private boolean overridden(String to, boolean redirect, boolean gesture, Map<String, String> with, String method) {
    WebViewClient c = client;
    if (c != null) return c.shouldOverrideUrlLoading(webView, new Request(to, true, redirect, gesture, method, with));
    try {
      webView.getContext().startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(to)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    } catch (RuntimeException e) {
      once("no app for " + scheme(to) + ": links (a WebView without a WebViewClient hands them to one)");
    }
    return true;
  }

  private void request(JSONObject p) {
    String id = p.optString("requestId");
    try {
      JSONObject q = p.getJSONObject("request");
      String to = q.getString("url") + q.optString("urlFragment"), bare = q.getString("url"), method = q.optString("method", "GET");
      boolean mainFrame = p.optString("resourceType").equals("Document") && p.optString("frameId").equals(frame);
      boolean redirect = p.has("redirectedRequestId");
      Map<String, String> with = strings(q.optJSONObject("headers"));
      boolean own = mainFrame && !redirect && asked != null;
      byte[] post = own ? texts.remove("post:" + bare) : null;
      if (own) with.putAll(headers);
      if (mainFrame && !own && method.equals("GET") && !bare.startsWith("data:")
          && onMain(() -> overridden(to, redirect, true, with, method), false)) {
        send("Fetch.failRequest", "requestId", id, "errorReason", "Aborted");
        return;
      }
      byte[] text = mainFrame && method.equals("GET") ? texts.get(bare) : null;
      if (text != null && own) {
        String s = new String(text, StandardCharsets.UTF_8);
        int nl = s.indexOf('\n');
        answer(id, 200, "OK", s.substring(0, nl), "utf-8", Map.of(), s.substring(nl + 1).getBytes(StandardCharsets.UTF_8));
        return;
      }
      WebViewClient c = client;
      WebResourceResponse r = c == null ? null : c.shouldInterceptRequest(webView, new Request(to, mainFrame, redirect, false, method, with));
      if (r != null) {
        try (InputStream in = r.getData()) {
          int status = 200;
          String reason = "OK";
          if (r.getStatusCode() > 0) {
            status = r.getStatusCode();
            reason = r.getReasonPhrase();
          }
          answer(id, status, reason, r.getMimeType(), r.getEncoding(), r.getResponseHeaders(), in == null ? new byte[0] : in.readAllBytes());
        }
        return;
      }
      if (scheme(bare).equals("file")) {
        // A script of a file's page reads no other file unless the app said so; requests answered here pass Chromium's own check.
        if (p.optString("resourceType").matches("XHR|Fetch|EventSource") && !settings.getAllowFileAccessFromFileURLs() && !settings.getAllowUniversalAccessFromFileURLs()) {
          send("Fetch.failRequest", "requestId", id, "errorReason", "AccessDenied");
          return;
        }
        file(id, bare, mainFrame);
        return;
      }
      if (scheme(bare).equals("http") && !NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(host(bare))) {
        send("Fetch.failRequest", "requestId", id, "errorReason", "BlockedByClient");
        main.post(() -> {
          if (mainFrame) failed(to, "net::ERR_CLEARTEXT_NOT_PERMITTED");
          else console("net::ERR_CLEARTEXT_NOT_PERMITTED " + bare, bare, 0, "error");
        });
        return;
      }
      if (!own || headers.isEmpty() && post == null) {
        send("Fetch.continueRequest", "requestId", id);
        return;
      }
      JSONArray all = new JSONArray();
      for (var h : with.entrySet()) all.put(new JSONObject().put("name", h.getKey()).put("value", h.getValue()));
      if (post == null) send("Fetch.continueRequest", "requestId", id, "headers", all);
      else send("Fetch.continueRequest", "requestId", id, "headers", all, "method", "POST", "postData", Base64.getEncoder().encodeToString(post));
    } catch (Exception e) {
      System.err.println("[apksim] webview: a request: " + e);
      send("Fetch.failRequest", "requestId", id, "errorReason", "Failed");
    }
  }

  /** android_asset and android_res are always there; other files where the app allows them (setAllowFileAccess). */
  private void file(String id, String to, boolean mainFrame) throws JSONException {
    String path = Uri.parse(to).getPath();
    try (InputStream in = open(path == null ? "" : path)) {
      answer(id, 200, "OK", mime(path), null, Map.of(), in.readAllBytes());
    } catch (IOException | RuntimeException e) {
      boolean denied = e instanceof AccessDenied;
      send("Fetch.failRequest", "requestId", id, "errorReason", denied ? "AccessDenied" : "Failed");
      if (mainFrame) main.post(() -> failed(to, denied ? "net::ERR_ACCESS_DENIED" : "net::ERR_FILE_NOT_FOUND"));
    }
  }

  private static final class AccessDenied extends IOException {}

  private InputStream open(String path) throws IOException {
    var context = webView.getContext();
    if (path.startsWith("/android_asset/")) return context.getAssets().open(path.substring(15));
    if (path.startsWith("/android_res/")) {
      String[] s = path.substring(13).split("/", 2);
      String name = s.length < 2 ? "" : s[1].replaceFirst("\\..*$", "");
      int res = context.getResources().getIdentifier(name, s[0].replaceFirst("-.*$", ""), context.getPackageName());
      return context.getResources().openRawResource(res);
    }
    if (!settings.getAllowFileAccess()) throw new AccessDenied();
    return new FileInputStream(path);
  }

  private static String mime(String path) {
    String ext = path.substring(path.lastIndexOf('.') + 1).toLowerCase(java.util.Locale.ROOT);
    return switch (ext) {
      case "html", "htm" -> "text/html";
      case "js", "mjs" -> "text/javascript";
      case "css" -> "text/css";
      case "json" -> "application/json";
      case "svg" -> "image/svg+xml";
      case "png" -> "image/png";
      case "jpg", "jpeg" -> "image/jpeg";
      case "gif" -> "image/gif";
      case "webp" -> "image/webp";
      case "woff" -> "font/woff";
      case "woff2" -> "font/woff2";
      case "ttf" -> "font/ttf";
      case "wasm" -> "application/wasm";
      case "xml" -> "text/xml";
      default -> "text/plain";
    };
  }

  private void answer(String id, int status, String reason, String mime, String encoding, Map<String, String> with, byte[] body) throws JSONException {
    JSONArray h = new JSONArray();
    if (mime != null) h.put(new JSONObject().put("name", "Content-Type").put("value", mime + (encoding == null || encoding.isEmpty() ? "" : "; charset=" + encoding)));
    if (with != null) {
      for (var e : with.entrySet()) {
        if (!e.getKey().equalsIgnoreCase("content-type") || mime == null) h.put(new JSONObject().put("name", e.getKey()).put("value", e.getValue()));
      }
    }
    send("Fetch.fulfillRequest", "requestId", id, "responseCode", status, "responsePhrase", reason == null || reason.isEmpty() ? "OK" : reason, "responseHeaders", h, "body",
        Base64.getEncoder().encodeToString(body));
  }

  private <T> T onMain(Callable<T> c, T otherwise) {
    FutureTask<T> f = new FutureTask<>(c);
    main.post(f);
    try {
      return f.get(20, TimeUnit.SECONDS);
    } catch (Exception e) {
      return otherwise;
    }
  }

  private static Map<String, String> strings(JSONObject o) {
    Map<String, String> out = new HashMap<>();
    if (o != null) for (var i = o.keys(); i.hasNext(); ) {
      String k = i.next();
      out.put(k, o.optString(k));
    }
    return out;
  }

  private static String scheme(String u) {
    int colon = u.indexOf(':');
    return colon < 0 ? "" : u.substring(0, colon).toLowerCase(java.util.Locale.ROOT);
  }

  private static String host(String u) {
    String h = Uri.parse(u).getHost();
    return h == null ? "" : h;
  }

  // ---------------------------------------------------------------- the page's words

  private void console(String text, String source, int line, String type) {
    ConsoleMessage.MessageLevel level = switch (type) {
      case "error", "assert" -> ConsoleMessage.MessageLevel.ERROR;
      case "warning" -> ConsoleMessage.MessageLevel.WARNING;
      case "debug" -> ConsoleMessage.MessageLevel.DEBUG;
      case "info" -> ConsoleMessage.MessageLevel.TIP;
      default -> ConsoleMessage.MessageLevel.LOG;
    };
    main.post(() -> {
      if (destroyed || chrome != null && chrome.onConsoleMessage(new ConsoleMessage(text, source, line, level))) return;
      android.util.Log.println(level == ConsoleMessage.MessageLevel.ERROR ? android.util.Log.ERROR : android.util.Log.INFO, "chromium",
          "[INFO:CONSOLE(" + line + ")] \"" + text + "\", source: " + source + " (" + line + ")");
    });
  }

  /** Robolectric's shadow of JsResult keeps what it is told to itself, so these say it. */
  private final class Answer extends JsPromptResult {
    private boolean given;

    Answer() {
      super(result -> {});
    }

    public Object $$robo$getData() {
      return RoboData.of(this);
    }

    private void give(boolean accept, String text) {
      if (given) return;
      given = true;
      send("Page.handleJavaScriptDialog", "accept", accept, "promptText", text == null ? "" : text);
    }

    @Override public void confirm() {
      give(true, null);
    }

    @Override public void confirm(String text) {
      give(true, text);
    }

    @Override public void cancel() {
      give(false, null);
    }
  }

  private void dialog(JSONObject p) {
    String type = p.optString("type"), text = p.optString("message"), from = p.optString("url"), given = p.optString("defaultPrompt");
    WebChromeClient c = chrome;
    if (c == null || destroyed) {  // a device's WebView shows none without a WebChromeClient
      send("Page.handleJavaScriptDialog", "accept", type.equals("beforeunload"));
      return;
    }
    JsPromptResult r = new Answer();
    boolean taken = switch (type) {
      case "alert" -> c.onJsAlert(webView, from, text, r);
      case "confirm" -> c.onJsConfirm(webView, from, text, r);
      case "prompt" -> c.onJsPrompt(webView, from, text, given, r);
      default -> c.onJsBeforeUnload(webView, from, text, r);
    };
    if (taken) return;
    try {
      android.widget.EditText field = type.equals("prompt") ? new android.widget.EditText(webView.getContext()) : null;
      if (field != null) field.setText(given);
      AlertDialog.Builder b = new AlertDialog.Builder(webView.getContext()).setTitle("The page at " + from + " says:").setMessage(text)
          .setPositiveButton(android.R.string.ok, (d, w) -> {
            if (field == null) r.confirm();
            else r.confirm(field.getText().toString());
          }).setOnCancelListener(d -> r.cancel());
      if (field != null) b.setView(field);
      if (!type.equals("alert")) b.setNegativeButton(android.R.string.cancel, (d, w) -> r.cancel());
      b.show();
    } catch (RuntimeException e) {
      r.cancel();  // the context has no window to show it in
    }
  }

  private java.util.concurrent.CompletableFuture<JSONObject> evaluateRaw(String expression) {
    return send("Runtime.evaluate", "expression", expression, "returnByValue", true, "userGesture", true, "allowUnsafeEvalBlockedByCSP", true);
  }

  private void evaluate(String expression) {
    evaluateRaw(expression);
  }

  private static Object value(JSONObject r) {
    JSONObject v = r == null ? null : r.optJSONObject("result");
    return v == null ? null : v.opt("value");
  }

  /** org.json writes \\/ for a slash, which a WebView's answer has as it is. */
  private static String slashes(String json) {
    StringBuilder b = new StringBuilder(json.length());
    for (int i = 0; i < json.length(); i++) {
      char c = json.charAt(i);
      if (c == '\\' && i + 1 < json.length()) {
        char next = json.charAt(++i);
        if (next != '/') b.append(c);
        b.append(next);
      } else {
        b.append(c);
      }
    }
    return b.toString();
  }

  public void evaluateJavaScript(String s, ValueCallback<String> then) {
    if (cdp == null || !settings.getJavaScriptEnabled()) {
      if (then != null) main.post(() -> then.onReceiveValue("null"));
      return;
    }
    evaluateRaw(s).whenComplete((r, e) -> {
      if (then == null) return;
      Object v = e != null || r.has("exceptionDetails") ? null : value(r);
      String out = v == null ? "null" : slashes(v instanceof String t ? JSONObject.quote(t) : v.toString());
      main.post(() -> then.onReceiveValue(out));
    });
  }

  public void postMessageToMainFrame(WebMessage m, Uri origin) {
    String to = origin == null || origin.toString().isEmpty() ? "*" : origin.toString();
    evaluate("if(" + JSONObject.quote(to) + "==='*'||" + JSONObject.quote(to) + "===location.origin)window.dispatchEvent(new MessageEvent('message',{data:"
        + JSONObject.quote(m.getData() == null ? "" : m.getData()) + ",origin:''}))");
  }

  public void clearCache(boolean files) {
    if (cdp != null) send("Network.clearBrowserCache");
  }

  // ---------------------------------------------------------------- about the page

  public String getUrl() {
    return url;
  }

  public String getOriginalUrl() {
    return original;
  }

  public String getTitle() {
    return title.isEmpty() && url != null ? url.replaceFirst("^https?://", "") : title;
  }

  public int getProgress() {
    return progress;
  }

  public int getContentHeight() {
    return contentHeight;
  }

  public float getScale() {
    return density;
  }

  /** Chromium's list, without the empty page it began with. */
  private void places() {
    send("Page.getNavigationHistory").thenAccept(r -> main.post(() -> {
      List<String[]> all = new ArrayList<>();
      int now = r.optInt("currentIndex");
      JSONArray e = r.optJSONArray("entries");
      for (int i = 0; e != null && i < e.length(); i++) {
        JSONObject o = e.optJSONObject(i);
        if (i == 0 && o.optString("url").equals("about:blank")) now--;
        else all.add(new String[] {o.optString("id"), o.optString("url"), o.optString("title")});
      }
      history = all;
      at = now;
    }));
  }

  public boolean canGoBack() {
    return canGoBackOrForward(-1);
  }

  public boolean canGoForward() {
    return canGoBackOrForward(1);
  }

  public boolean canGoBackOrForward(int steps) {
    return at + steps >= 0 && at + steps < history.size();
  }

  public void goBack() {
    goBackOrForward(-1);
  }

  public void goForward() {
    goBackOrForward(1);
  }

  public void goBackOrForward(int steps) {
    if (!canGoBackOrForward(steps) || cdp == null) return;
    String[] to = history.get(at += steps);
    prepare();
    asked = to[1];
    send("Page.navigateToHistoryEntry", "entryId", Integer.parseInt(to[0]));
  }

  public void clearHistory() {
    if (cdp == null) return;
    send("Page.resetNavigationHistory");
    places();
  }

  public WebBackForwardList copyBackForwardList() {
    List<String[]> all = history;
    int now = at;
    return new WebBackForwardList() {
      public Object $$robo$getData() {
        return RoboData.of(this);
      }

      @Override public WebHistoryItem getCurrentItem() {
        return getItemAtIndex(now);
      }

      @Override public int getCurrentIndex() {
        return now;
      }

      @Override public int getSize() {
        return all.size();
      }

      @Override public WebHistoryItem getItemAtIndex(int i) {
        return i < 0 || i >= all.size() ? null : PageHistory.item(all.get(i)[1], all.get(i)[1], all.get(i)[2]);
      }

      @Override protected WebBackForwardList clone() {
        return this;
      }
    };
  }

  // ---------------------------------------------------------------- the view

  public void onMeasure(int w, int h) {
    int height = View.MeasureSpec.getSize(h);
    if (View.MeasureSpec.getMode(h) == View.MeasureSpec.UNSPECIFIED) height = Math.round(contentHeight * density);
    view.setMeasuredDimension(View.MeasureSpec.getSize(w), height);
  }

  public void onSizeChanged(int w, int h, int ow, int oh) {
    size();
  }

  public boolean setFrame(int l, int t, int r, int b) {
    return view.super_setFrame(l, t, r, b);
  }

  public void setBackgroundColor(int color) {
    background = color;
    webView.invalidate();
  }

  public void onDraw(Canvas canvas) {
    int x = webView.getScrollX(), y = webView.getScrollY();
    canvas.save();
    canvas.clipRect(x, y, x + webView.getWidth(), y + webView.getHeight());
    canvas.drawColor(background);
    Bitmap b = picture;
    if (b != null) {
      float scale = (float) webView.getWidth() / b.getWidth();
      canvas.drawBitmap(b, null, new RectF(x, y, x + webView.getWidth(), y + b.getHeight() * scale), null);
    }
    canvas.restore();
  }

  public boolean onTouchEvent(MotionEvent e) {
    if (cdp == null) return true;
    int action = e.getActionMasked();  // the framework's constants are not javac's here, so no switch
    String type = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN ? "touchStart" : action == MotionEvent.ACTION_MOVE ? "touchMove"
        : action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP ? "touchEnd" : action == MotionEvent.ACTION_CANCEL ? "touchCancel" : null;
    if (type == null) return true;
    if (type.equals("touchStart") && !webView.hasFocus()) webView.requestFocus();
    try {
      JSONArray points = new JSONArray();
      if (!type.equals("touchEnd") && !type.equals("touchCancel")) {
        for (int i = 0; i < e.getPointerCount(); i++) {
          points.put(new JSONObject().put("x", e.getX(i) / density).put("y", e.getY(i) / density).put("id", e.getPointerId(i)));
        }
      }
      send("Input.dispatchTouchEvent", "type", type, "touchPoints", points).thenRun(() -> {
        if (type.equals("touchEnd")) main.postDelayed(this::field, 60);
      });
    } catch (JSONException x) {
      throw new IllegalStateException(x);
    }
    return true;
  }

  /** Whether what has the focus in the page takes text. */
  private void field() {
    evaluateRaw("(function(){var e=document.activeElement;return !!e&&(e.isContentEditable||e.tagName==='TEXTAREA'||e.tagName==='INPUT'"
        + "&&!/^(button|submit|checkbox|radio|file|image|reset|range|color)$/.test(e.type))})()").thenAccept(r -> main.post(() -> {
          boolean now = Boolean.TRUE.equals(value(r));
          if (now == editing || destroyed) return;
          editing = now;
          var imm = webView.getContext().getSystemService(android.view.inputmethod.InputMethodManager.class);
          imm.restartInput(webView);
          if (now) imm.showSoftInput(webView, 0);
          else imm.hideSoftInputFromWindow(webView.getWindowToken(), 0);
        }));
  }

  public boolean onCheckIsTextEditor() {
    return editing;
  }

  public InputConnection onCreateInputConnection(EditorInfo out) {
    if (!editing) return null;
    out.inputType = android.text.InputType.TYPE_CLASS_TEXT;
    out.imeOptions = EditorInfo.IME_ACTION_GO;
    return new BaseInputConnection(webView, false) {
      @Override public boolean commitText(CharSequence text, int cursor) {
        String s = text.toString();
        if (s.equals("\n")) key("Enter", 13, "\r");
        else send("Input.insertText", "text", s);
        return true;
      }

      @Override public boolean deleteSurroundingText(int before, int after) {
        for (int i = 0; i < before; i++) key("Backspace", 8, null);
        return true;
      }

      @Override public boolean performEditorAction(int action) {
        key("Enter", 13, "\r");
        return true;
      }

      @Override public boolean sendKeyEvent(KeyEvent e) {
        return ChromeWebView.this.dispatchKeyEvent(e);
      }
    };
  }

  private void key(String name, int code, String text) {
    if (text == null) send("Input.dispatchKeyEvent", "type", "rawKeyDown", "key", name, "code", name, "windowsVirtualKeyCode", code);
    else send("Input.dispatchKeyEvent", "type", "keyDown", "key", name, "code", name, "windowsVirtualKeyCode", code, "text", text);
    send("Input.dispatchKeyEvent", "type", "keyUp", "key", name, "code", name, "windowsVirtualKeyCode", code);
  }

  private static final Map<Integer, String> KEYS = Map.ofEntries(
      Map.entry(KeyEvent.KEYCODE_ENTER, "Enter"), Map.entry(KeyEvent.KEYCODE_DEL, "Backspace"), Map.entry(KeyEvent.KEYCODE_FORWARD_DEL, "Delete"),
      Map.entry(KeyEvent.KEYCODE_TAB, "Tab"), Map.entry(KeyEvent.KEYCODE_DPAD_LEFT, "ArrowLeft"), Map.entry(KeyEvent.KEYCODE_DPAD_RIGHT, "ArrowRight"),
      Map.entry(KeyEvent.KEYCODE_DPAD_UP, "ArrowUp"), Map.entry(KeyEvent.KEYCODE_DPAD_DOWN, "ArrowDown"), Map.entry(KeyEvent.KEYCODE_PAGE_DOWN, "PageDown"),
      Map.entry(KeyEvent.KEYCODE_PAGE_UP, "PageUp"), Map.entry(KeyEvent.KEYCODE_MOVE_HOME, "Home"), Map.entry(KeyEvent.KEYCODE_MOVE_END, "End"));

  /** The page's key codes (Windows') of those names. */
  private static final Map<String, Integer> CODES = Map.ofEntries(Map.entry("Enter", 13), Map.entry("Backspace", 8), Map.entry("Delete", 46), Map.entry("Tab", 9),
      Map.entry("ArrowLeft", 37), Map.entry("ArrowUp", 38), Map.entry("ArrowRight", 39), Map.entry("ArrowDown", 40), Map.entry("PageUp", 33),
      Map.entry("PageDown", 34), Map.entry("End", 35), Map.entry("Home", 36));

  public boolean dispatchKeyEvent(KeyEvent e) {
    WebViewClient c = client;
    if (c != null && c.shouldOverrideKeyEvent(webView, e)) return view.super_dispatchKeyEvent(e);
    if (cdp == null) return view.super_dispatchKeyEvent(e);
    String name = KEYS.get(e.getKeyCode());
    int ch = e.getUnicodeChar();
    if (name == null && ch == 0) return view.super_dispatchKeyEvent(e);
    if (e.getAction() != KeyEvent.ACTION_DOWN) return true;
    if (name == null) send("Input.insertText", "text", new String(Character.toChars(ch)));
    else key(name, CODES.get(name), name.equals("Enter") ? "\r" : null);
    return true;
  }

  // ---------------------------------------------------------------- what uiautomator and TalkBack read

  public AccessibilityNodeProvider getAccessibilityNodeProvider() {
    return nodes;
  }

  /** The page's texts, links, buttons and fields as nodes below the view, read from the page when it is asked for. */
  private static final String READ = "(function(){var out=[],w=innerWidth,h=innerHeight;function shown(r){return r.width>0&&r.height>0&&r.bottom>0&&r.right>0&&r.top<h&&r.left<w}"
      + "function add(e,r,c,t,d,k){var i=e.tagName==='INPUT'||e.tagName==='TEXTAREA';out.push([c,t,d||'',e.id||'',Math.max(0,r.left),Math.max(0,r.top),Math.min(w,r.right),Math.min(h,r.bottom),!!k,"
      + "i&&e.type==='password',document.activeElement===e,!!e.checked,e.type==='checkbox'||e.type==='radio',!e.disabled])}"
      + "function walk(n){for(var c=n.firstChild;c&&out.length<600;c=c.nextSibling){if(c.nodeType===3){var s=c.data.replace(/\\s+/g,' ').trim();if(!s)continue;var g=document.createRange();g.selectNodeContents(c);"
      + "var r=g.getBoundingClientRect(),p=c.parentElement;if(shown(r)&&getComputedStyle(p).visibility!=='hidden')add(p,r,'android.widget.TextView',s,'',!!p.closest('a,button,[onclick],[role=button]'));continue}"
      + "if(c.nodeType!==1||/^(SCRIPT|STYLE|NOSCRIPT|TEMPLATE|HEAD)$/.test(c.tagName))continue;var b=c.getBoundingClientRect(),t=c.tagName;"
      + "if(t==='INPUT'&&/^(button|submit|reset)$/.test(c.type)){if(shown(b))add(c,b,'android.widget.Button',c.value,'',true)}"
      + "else if(t==='INPUT'&&/^(checkbox|radio)$/.test(c.type)){if(shown(b))add(c,b,c.type==='radio'?'android.widget.RadioButton':'android.widget.CheckBox','',c.getAttribute('aria-label'),true)}"
      + "else if(t==='INPUT'&&c.type!=='hidden'||t==='TEXTAREA'){if(shown(b))add(c,b,'android.widget.EditText',c.type==='password'?'\\u2022'.repeat(c.value.length):c.value,c.placeholder||c.getAttribute('aria-label'),true)}"
      + "else if(t==='SELECT'){if(shown(b))add(c,b,'android.widget.Spinner',c.selectedIndex<0?'':c.options[c.selectedIndex].text,'',true)}"
      + "else if(t==='IMG'){if(shown(b)&&c.alt)add(c,b,'android.widget.Image','',c.alt,!!c.closest('a,button,[onclick]'))}"
      + "else{if(c.shadowRoot)walk(c.shadowRoot);if(t==='IFRAME'){try{c.contentDocument&&walk(c.contentDocument.body)}catch(e){}}walk(c)}}}"
      + "if(document.body)walk(document.body);return JSON.stringify(out)})()";

  private final class Nodes extends AccessibilityNodeProvider {
    private JSONArray read = new JSONArray();

    public Object $$robo$getData() {
      return RoboData.of(this);
    }

    @Override
    public AccessibilityNodeInfo createAccessibilityNodeInfo(int id) {
      if (id == HOST_VIEW_ID) {
        AccessibilityNodeInfo n = AccessibilityNodeInfo.obtain(webView);
        webView.onInitializeAccessibilityNodeInfo(n);
        n.setClassName("android.webkit.WebView");
        n.setText(title);
        read = new JSONArray();
        if (cdp != null) {
          try {
            // Waited for: a tree is asked for whole. A page held by one of its dialogs has none to give.
            if (value(Cdp.await(evaluateRaw(READ), 1500)) instanceof String s) read = new JSONArray(s);
          } catch (IOException | JSONException e) {
            // As empty as it looks.
          }
        }
        for (int i = 0; i < read.length(); i++) n.addChild(webView, i + 1);
        return n;
      }
      JSONArray a = read.optJSONArray(id - 1);
      if (a == null) return null;
      AccessibilityNodeInfo n = AccessibilityNodeInfo.obtain(webView, id);
      n.setParent(webView);
      n.setPackageName(webView.getContext().getPackageName());
      n.setClassName(a.optString(0));
      n.setText(a.optString(1));
      if (!a.optString(2).isEmpty()) n.setContentDescription(a.optString(2));
      if (!a.optString(3).isEmpty()) n.setViewIdResourceName(a.optString(3));
      int[] at = new int[2];
      webView.getLocationOnScreen(at);
      Rect r = new Rect(at[0] + px(a, 4), at[1] + px(a, 5), at[0] + px(a, 6), at[1] + px(a, 7));
      n.setBoundsInScreen(r);
      n.setClickable(a.optBoolean(8));
      n.setPassword(a.optBoolean(9));
      n.setFocused(a.optBoolean(10));
      n.setChecked(a.optBoolean(11));
      n.setCheckable(a.optBoolean(12));
      n.setEnabled(a.optBoolean(13));
      n.setFocusable(a.optBoolean(8));
      n.setEditable(a.optString(0).endsWith("EditText"));
      n.setVisibleToUser(webView.isShown());
      if (a.optBoolean(8)) n.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK);
      return n;
    }

    private int px(JSONArray a, int i) {
      return (int) Math.round(a.optDouble(i) * density);
    }

    @Override
    public boolean performAction(int id, int action, Bundle args) {
      JSONArray a = read.optJSONArray(id - 1);
      if (a == null || action != AccessibilityNodeInfo.ACTION_CLICK) return false;
      float x = (px(a, 4) + px(a, 6)) / 2f, y = (px(a, 5) + px(a, 7)) / 2f;
      long now = android.os.SystemClock.uptimeMillis();
      for (int what : new int[] {MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) onTouchEvent(MotionEvent.obtain(now, now, what, x, y, 0));
      return true;
    }
  }
}
