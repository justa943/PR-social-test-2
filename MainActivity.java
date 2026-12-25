package com.prsocial.worker;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.CountDownTimer;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.text.method.ScrollingMovementMethod;
import android.view.Gravity;
import android.view.View;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class MainActivity extends Activity {

    private static final String BASE = "https://api.pr.social/api/v1";
    private static final String UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
          + "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36";

    // ---- Instagram web automation scripts ---------------------------------
    private static final String JS_LIKE =
            "(function(){var e=document.querySelector('svg[aria-label=\"Like\"]')"
          + "||document.querySelector('div[aria-label=\"Like\"]');"
          + "if(e){var b=e.closest('button')||e;b.click();return 'clicked';}"
          + "return 'notfound';})()";

    private static final String JS_LIKE_DONE =
            "((document.querySelector('svg[aria-label=\"Unlike\"]')"
          + "||document.querySelector('div[aria-label=\"Unlike\"]')"
          + "||document.querySelector('svg[aria-label=\"Liked\"]'))?'yes':'no')";

    private static final String JS_FOLLOW =
            "(function(){var bs=document.querySelectorAll('button,div[role=\"button\"]');"
          + "for(var i=0;i<bs.length;i++){var t=(bs[i].textContent||'').trim();"
          + "if(t==='Follow'){bs[i].click();return 'clicked';}}"
          + "return 'notfound';})()";

    private static final String JS_FOLLOW_DONE =
            "(function(){var bs=document.querySelectorAll('button,div[role=\"button\"]');"
          + "for(var i=0;i<bs.length;i++){var t=(bs[i].textContent||'').trim();"
          + "if(t==='Following'||t==='Requested')return 'yes';}"
          + "var e=document.querySelector('svg[aria-label=\"Following\"]')"
          + "||document.querySelector('svg[aria-label=\"Requested\"]');"
          + "return e?'yes':'no';})()";

    private static final String JS_LOGIN_WALL =
            "(document.querySelector('input[name=\"username\"]')?'yes':'no')";

    // ---- UI / state ---------------------------------------------------------
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Random rnd = new Random();

    private EditText etToken, etAccount;
    private Button btnLogin, btnStart, btnBackLogin;
    private TextView tvStatus, tvLog;
    private ScrollView scrLog;
    private FrameLayout webHolder;
    private WebView web;

    private volatile boolean running = false;
    private volatile boolean stopAll = true;
    private String token = "";
    private PowerManager.WakeLock wl;

    private static class Service {
        int id; String name; String action; int delay = 15;
    }
    private volatile List<Service> services = new ArrayList<>();

    // page-loaded signaling
    private final Object pageLock = new Object();
    private volatile boolean pageDone = false;

    // ----------------------------------------------------------------- UI

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(null, true);

        int p = dp(10);

        // ---- main panel ----
        LinearLayout main = new LinearLayout(this);
        main.setOrientation(LinearLayout.VERTICAL);
        main.setPadding(p, p, p, p);
        LinearLayout.LayoutParams match = new LinearLayout.LayoutParams(-1, -2);

        TextView title = new TextView(this);
        title.setText("PR.SOCIAL Bot — background worker");
        title.setTextSize(18);
        title.setPadding(0, 0, 0, p);
        main.addView(title, match);

        SharedPreferences prefs = getSharedPreferences("cfg", MODE_PRIVATE);

        etToken = new EditText(this);
        etToken.setHint("api_token (prsa_...)");
        etToken.setSingleLine();
        etToken.setText(prefs.getString("token", ""));
        main.addView(etToken, match);

        etAccount = new EditText(this);
        etAccount.setHint("Instagram username you will LOG IN with");
        etAccount.setSingleLine();
        etAccount.setText(prefs.getString("account", ""));
        main.addView(etAccount, match);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        btnLogin = new Button(this);
        btnLogin.setText("LOGIN (Instagram)");
        btnLogin.setOnClickListener(v -> openLogin());
        row.addView(btnLogin, new LinearLayout.LayoutParams(0, -2, 1f));
        btnStart = new Button(this);
        btnStart.setText("START");
        btnStart.setOnClickListener(v -> onToggle());
        row.addView(btnStart, new LinearLayout.LayoutParams(0, -2, 1f));
        main.addView(row, match);

        tvStatus = new TextView(this);
        tvStatus.setText("Not running. LOGIN first, then START.");
        tvStatus.setPadding(0, p, 0, p);
        main.addView(tvStatus, match);

        scrLog = new ScrollView(this);
        tvLog = new TextView(this);
        tvLog.setMovementMethod(new ScrollingMovementMethod());
        scrLog.addView(tvLog, new ScrollView.LayoutParams(-1, -2));
        main.addView(scrLog, new LinearLayout.LayoutParams(-1, 0, 1f));

        // ---- hidden browser (background actions) / login overlay ----
        webHolder = new FrameLayout(this);
        web = new WebView(this);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setUserAgentString(UA);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView v, String url) {
                pageDone = true;
                synchronized (pageLock) { pageLock.notifyAll(); }
            }
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                return false; // stay inside our browser
            }
        });
        webHolder.addView(web, new FrameLayout.LayoutParams(-1, -1));

        btnBackLogin = new Button(this);
        btnBackLogin.setText("✔ I'm logged in — go back");
        btnBackLogin.setOnClickListener(v -> shrinkBrowser());
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(-1, -2);
        blp.gravity = Gravity.BOTTOM;
        btnBackLogin.setLayoutParams(blp);
        webHolder.addView(btnBackLogin);

        FrameLayout root = new FrameLayout(this);
        root.addView(main, new FrameLayout.LayoutParams(-1, -1));
        root.addView(webHolder, new FrameLayout.LayoutParams(-1, dp(1))); // 1px hidden

        setContentView(root);

        new CountDownTimer(1000, 1000) {  // dummy to keep class import used (noop)
            public void onTick(long l) {}
            public void onFinish() {}
        }; // (timer not started — safe no-op)
    }

    // -------- browser show/shrink -------------------------------------------

    private void openLogin() {
        ui.post(() -> {
            webHolder.setLayoutParams(new FrameLayout.LayoutParams(-1, -1));
            btnBackLogin.setVisibility(View.VISIBLE);
            web.loadUrl("https://www.instagram.com/accounts/login/");
        });
        log("LOGIN: sign in inside the browser, then tap the green button.");
    }

    private void shrinkBrowser() {
        ui.post(() -> {
            webHolder.setLayoutParams(new FrameLayout.LayoutParams(-1, dp(1)));
            btnBackLogin.setVisibility(View.GONE);
        });
        log("Login saved. Now press START.");
    }

    // ------------------------------------------------------------ start/stop

    private void onToggle() {
        if (running) {
            stopWorkers();
            return;
        }
        token = etToken.getText().toString().trim();
        if (!token.startsWith("prsa_")) { log("token must start with prsa_"); return; }
        final String account = etAccount.getText().toString().trim()
                .toLowerCase(Locale.US).replace("@", "");
        if (account.isEmpty()) { log("enter the Instagram username you logged in with"); return; }

        getSharedPreferences("cfg", MODE_PRIVATE).edit()
                .putString("token", token).putString("account", account).apply();

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "prsocial::worker");
        wl.acquire(12 * 60 * 60 * 1000L); // 12h max, re-acquired on each start

        new Thread(() -> startup(account)).start();
    }

    private void stopWorkers() {
        stopAll = true;
        running = false;
        taskResult = "skip"; notifyTask();
        if (wl != null) wl.release();
        btnStart.setText("START");
        setStatus("Stopped.");
        log("stopping — current step finishes first");
    }

    // ---------------------------------------------------------------- startup

    private void startup(String account) {
        log("checking token via /services ...");
        try {
            JSONObject r = apiGet("services", null);
            if (r.has("error")) { log("/services error: " + r.optString("error")); return; }
            JSONArray arr = r.optJSONArray("services");
            if (arr == null) arr = r.optJSONArray("response");
            if (arr == null) { log("no services in answer"); return; }

            List<Service> picked = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject s = arr.optJSONObject(i);
                if (s == null) continue;
                int sid = s.optInt("service_id", -1);
                if (sid <= 0 || s.optInt("available", 0) <= 0) continue;
                String name = s.optString("name", "");
                String low = name.toLowerCase(Locale.US);
                if (!low.contains("instagram")) continue;
                String action = null;
                if (low.contains("follow")) action = "follow";
                else if (low.contains("like")) action = "like";
                if (action == null) continue;
                Service svc = new Service();
                svc.id = sid; svc.name = name; svc.action = action;
                svc.delay = Math.max(15, s.optInt("delay", 15));
                picked.add(svc);
            }
            if (picked.isEmpty()) { log("no Instagram like/follow services with orders"); return; }
            services = picked;
            for (Service s : picked) log("service " + s.id + ": " + s.name);

            JSONArray one = new JSONArray();
            one.put(account);
            JSONObject add = apiPost("accounts/add",
                    new JSONObject().put("usernames", one));
            log("accounts/add: " + add);

            stopAll = false;
            running = true;
            ui.post(() -> btnStart.setText("STOP"));
            setStatus("Running in background — earning. Keep charger on.");
            work(account);
        } catch (Exception e) {
            log("startup error: " + e);
        }
    }

    // ---------------------------------------------------------------- worker

    private void work(String user) {
        log("[" + user + "] worker started");
        // keep screen from sleeping while app is opened
        ui.post(() -> getWindow().addFlags(
                android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON));

        while (!stopAll) {
            Service svc;
            List<Service> svcs = services;
            if (svcs.isEmpty()) return;
            svc = svcs.get(rnd.nextInt(svcs.size()));

            JSONObject r = apiGet("getOrder", map(
                    "service_id", String.valueOf(svc.id),
                    "account_identity", user));

            if (r.has("error")) {
                String err = r.optString("error");
                int wait = r.optInt("retry_after", "empty".equals(err) ? 60 : 120);
                if (!"empty".equals(err)) log("[" + user + "] " + err + " — wait " + wait + "s");
                sleepMs(wait * 1000L);
                continue;
            }

            JSONObject order = r.optJSONObject("response");
            if (order == null) order = r;
            String oid = order.optString("id", order.optString("order_id", ""));
            String url = order.optString("url", "");
            String action = order.optString("action", svc.action);
            action = action.toLowerCase(Locale.US).contains("follow") ? "follow" : "like";
            log("[" + user + "] got order " + oid + " (" + action + ") " + url);

            boolean ok = perform(url, action);
            if (ok) {
                JSONObject c = apiGet("check", map("order_id", oid, "account_identity", user));
                String st = c.optString("status", "");
                if (c.has("error")) log("[" + user + "] check: " + c.optString("error"));
                else if ("on_check".equals(st))
                    log("[" + user + "] order " + oid + " on_check — paid when seen ✔");
                else
                    log("[" + user + "] order " + oid + " reported ✓");
            } else {
                apiGet("ignore", map("order_id", oid, "account_identity", user));
                log("[" + user + "] order " + oid + " released (retry later)");
            }

            sleepMs(svc.delay * 1000L);
        }
        log("[" + user + "] worker stopped");
    }

    // -------------------------------------------------- browser action logic

    private boolean perform(final String url, String action) {
        // load the task URL in the 1px background browser
        pageDone = false;
        ui.post(() -> web.loadUrl(url));

        long end = System.currentTimeMillis() + 45000;
        while (!pageDone && System.currentTimeMillis() < end && !stopAll) {
            synchronized (pageLock) {
                try { pageLock.wait(500); } catch (InterruptedException ignored) { }
            }
        }
        sleepMs(4000); // let page render

        String clickJs = "follow".equals(action) ? JS_FOLLOW : JS_LIKE;
        String doneJs  = "follow".equals(action) ? JS_FOLLOW_DONE : JS_LIKE_DONE;

        for (int attempt = 0; attempt < 10 && !stopAll; attempt++) {
            if ("yes".equals(js(JS_LOGIN_WALL))) {
                log("⚠ not logged in — tap LOGIN (Instagram session expired)");
                return false;
            }
            String res = js(clickJs);
            if ("clicked".equals(res)) {
                sleepMs(2500);
                if ("yes".equals(js(doneJs))) {
                    log("✔ " + action + " done in background: " + url);
                    return true;
                }
                return true; // clicked and page accepted; verify again later by checker
            }
            sleepMs(3000); // button not there yet — retry
        }
        log("✖ could not " + action + " (button not found): " + url);
        return false;
    }

    /** Run JS in the WebView from any thread, wait up to 20s for the result. */
    private String js(final String code) {
        final CountDownLatch latch = new CountDownLatch(1);
        final String[] out = {null};
        ui.post(() -> web.evaluateJavascript(code, v -> {
            out[0] = v;
            latch.countDown();
        }));
        try {
            if (!latch.await(20, TimeUnit.SECONDS)) return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        String s = out[0];
        if (s == null) return null;
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\""))
            s = s.substring(1, s.length() - 1);
        return s;
    }

    // -------- placeholder so old manual-task code path stays valid ----------
    private volatile String taskResult = null;
    private void notifyTask() { taskResult = "skip"; }

    // ------------------------------------------------------------------- log

    private void setStatus(final String s) { ui.post(() -> tvStatus.setText(s)); }

    private void log(final String line) {
        ui.post(() -> {
            String stamp = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
            String cur = tvLog.getText().toString() + "\n" + stamp + " " + line;
            if (cur.length() > 15000) cur = cur.substring(cur.length() - 15000);
            tvLog.setText(cur);
            scrLog.post(() -> scrLog.fullScroll(View.FOCUS_DOWN));
        });
    }

    // --------------------------------------------------------------- network

    private static Map<String, String> map(String... kv) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    private JSONObject apiGet(String path, Map<String, String> params) {
        return http("GET", BASE + "/" + path + "?" + query(params), null);
    }

    private JSONObject apiPost(String path, JSONObject body) {
        return http("POST", BASE + "/" + path + "?" + query(null), body.toString());
    }

    private String query(Map<String, String> params) {
        try {
            StringBuilder sb = new StringBuilder("api_token=")
                    .append(URLEncoder.encode(token, "UTF-8"));
            if (params != null)
                for (Map.Entry<String, String> e : params.entrySet())
                    sb.append("&").append(URLEncoder.encode(e.getKey(), "UTF-8"))
                      .append("=").append(URLEncoder.encode(e.getValue(), "UTF-8"));
            return sb.toString();
        } catch (Exception e) { return ""; }
    }

    private JSONObject http(String method, String urlStr, String body) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(urlStr).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setRequestMethod(method);
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                OutputStream os = c.getOutputStream();
                os.write(body.getBytes(StandardCharsets.UTF_8));
                os.close();
            }
            int code = c.getResponseCode();
            java.io.InputStream in = code >= 400 && c.getErrorStream() != null
                    ? c.getErrorStream() : c.getInputStream();
            BufferedReader br = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String 
