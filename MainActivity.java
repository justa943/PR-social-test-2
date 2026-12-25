package com.prsocial.worker;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.text.method.ScrollingMovementMethod;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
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
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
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
    private static final String UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";

    private static final String JS_LIKE = "(function(){var e=document.querySelector('svg[aria-label=\"Like\"]')||document.querySelector('div[aria-label=\"Like\"]');if(e){var b=e.closest('button')||e;b.click();return 'clicked';}return 'notfound';})()";
    private static final String JS_LIKE_DONE = "((document.querySelector('svg[aria-label=\"Unlike\"]')||document.querySelector('div[aria-label=\"Unlike\"]'))?'yes':'no')";
    private static final String JS_FOLLOW = "(function(){var bs=document.querySelectorAll('button,div[role=\"button\"]');for(var i=0;i<bs.length;i++){var t=(bs[i].textContent||'').trim();if(t==='Follow'){bs[i].click();return 'clicked';}}return 'notfound';})()";
    private static final String JS_FOLLOW_DONE = "(function(){var bs=document.querySelectorAll('button,div[role=\"button\"]');for(var i=0;i<bs.length;i++){var t=(bs[i].textContent||'').trim();if(t==='Following'||t==='Requested')return 'yes';}return 'no';})()";
    private static final String JS_LOGIN_WALL = "(document.querySelector('input[name=\"username\"]')?'yes':'no')";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Random rnd = new Random();

    private EditText etToken, etAccount;
    private Button btnLogin, btnStart, btnBack;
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

    private final Object pageLock = new Object();
    private volatile boolean pageDone = false;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // ---- crash catcher: write any crash to a file, show it next launch ----
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                StringWriter sw = new StringWriter();
                e.printStackTrace(new PrintWriter(sw));
                FileOutputStream f = openFileOutput("crash.txt", MODE_PRIVATE);
                f.write(sw.toString().getBytes(StandardCharsets.UTF_8));
                f.close();
            } catch (Exception ignored) { }
            System.exit(2);
        });

        CookieManager.getInstance().setAcceptCookie(true);

        int p = dp(10);
        LinearLayout.LayoutParams match = new LinearLayout.LayoutParams(-1, -2);

        LinearLayout main = new LinearLayout(this);
        main.setOrientation(LinearLayout.VERTICAL);
        main.setPadding(p, p, p, p);

        TextView title = new TextView(this);
        title.setText("PR.SOCIAL Bot");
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
        etAccount.setHint("Instagram username you log in with");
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
        tvStatus.setText("LOGIN first, then START.");
        tvStatus.setPadding(0, p, 0, p);
        main.addView(tvStatus, match);

        scrLog = new ScrollView(this);
        tvLog = new TextView(this);
        tvLog.setMovementMethod(new ScrollingMovementMethod());
        scrLog.addView(tvLog, new ScrollView.LayoutParams(-1, -2));
        main.addView(scrLog, new LinearLayout.LayoutParams(-1, 0, 1f));

        webHolder = new FrameLayout(this);
        web = new WebView(this);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setUserAgentString(UA);
        ws.setUseWideViewPort(false);
        ws.setLoadWithOverviewMode(true);
        ws.setTextZoom(100);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView v, String url) {
                pageDone = true;
                synchronized (pageLock) { pageLock.notifyAll(); }
            }
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                return false;
            }
        });
        webHolder.addView(web, new FrameLayout.LayoutParams(-1, -1));

        btnBack = new Button(this);
        btnBack.setText("I'm logged in - go back");
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(-1, -2);
        blp.gravity = Gravity.BOTTOM;
        btnBack.setLayoutParams(blp);
        btnBack.setOnClickListener(v -> shrinkBrowser());
        webHolder.addView(btnBack);

        FrameLayout root = new FrameLayout(this);
        root.addView(main, new FrameLayout.LayoutParams(-1, -1));
        root.addView(webHolder, new FrameLayout.LayoutParams(-1, dp(1)));
        setContentView(root);

        // ---- if previous run crashed, show the error right in the log ----
        File crash = new File(getFilesDir(), "crash.txt");
        if (crash.exists() && crash.length() > 0) {
            try {
                BufferedReader br = new BufferedReader(new InputStreamReader(openFileInput("crash.txt")));
                StringBuilder sb = new StringBuilder();
                String l;
                while ((l = br.readLine()) != null)
                    if (l.contains("Exception") || l.startsWith("Caused by")
                            || l.contains("at com.prsocial")) sb.append(l).append('\n');
                br.close();
                if (sb.length() > 0)
                    log("PREVIOUS CRASH:\n" + sb + "\n(send this to developer)");
            } catch (Exception ignored) { }
            try { crash.delete(); } catch (Exception ignored) { }
        }
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    @Override
    public void onBackPressed() {
        if (webHolder.getHeight() > dp(10) && web.canGoBack()) {
            web.goBack();
        } else if (webHolder.getHeight() > dp(10)) {
            shrinkBrowser();
        } else {
            super.onBackPressed();
        }
    }

    private void openLogin() {
        ui.post(() -> {
            webHolder.setLayoutParams(new FrameLayout.LayoutParams(-1, -1));
            web.loadUrl("https://www.instagram.com/accounts/login/");
        });
        log("LOGIN: sign in in the browser, then tap the bottom button.");
    }

    private void shrinkBrowser() {
        ui.post(() -> webHolder.setLayoutParams(new FrameLayout.LayoutParams(-1, dp(1))));
        log("Login saved. Now press START.");
    }

    private void onToggle() {
        if (running) {
            stopAll = true;
            running = false;
            if (wl != null) wl.release();
            btnStart.setText("START");
            tvStatus.setText("Stopped.");
            log("stopping - current step finishes first");
            return;
        }
        token = etToken.getText().toString().trim();
        final String account = etAccount.getText().toString().trim()
                .toLowerCase(Locale.US).replace("@", "");
        if (!token.startsWith("prsa_")) { log("token must start with prsa_"); return; }
        if (account.isEmpty()) { log("enter the Instagram username"); return; }

        getSharedPreferences("cfg", MODE_PRIVATE).edit()
                .putString("token", token).putString("account", account).apply();

        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "prsocial::worker");
        wl.acquire(12 * 60 * 60 * 1000L);

        new Thread(() -> startup(account)).start();
    }

    private void startup(String account) {
        try {
            log("checking token via /services ...");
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
                String action = low.contains("follow") ? "follow"
                        : (low.contains("like") ? "like" : null);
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
            log("accounts/add: " + apiPost("accounts/add",
                    new JSONObject().put("usernames", one)));

            stopAll = false;
            running = true;
            ui.post(() -> {
                btnStart.setText("STOP");
                tvStatus.setText("Running in background - earning. Keep charger on.");
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
            work(account);
        } catch (Exception e) {
            log("startup error: " + e);
        }
    }

    private void work(String user) {
        log("[" + user + "] worker started");
        while (!stopAll) {
            List<Service> svcs = services;
            if (svcs.isEmpty()) return;
            Service svc = svcs.get(rnd.nextInt(svcs.size()));

            JSONObject r = apiGet("getOrder", map(
                    "service_id", String.valueOf(svc.id),
                    "account_identity", user));

            if (r.has("error")) {
                String err = r.optString("error");
                int wait = r.optInt("retry_after", "empty".equals(err) ? 60 : 120);
                if (!"empty".equals(err)) log("[" + user + "] " + err + " - wait " + wait + "s");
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
                else if ("on_check".equals(st)) log("[" + user + "] order " + oid + " on_check - paid when seen");
                else log("[" + user + "] order " + oid + " reported OK");
            } else {
                apiGet("ignore", map("order_id", oid, "account_identity", user));
                log("[" + user + "] order " + oid + " released");
            }
            sleepMs(svc.delay * 1000L);
        }
        log("[" + user + "] worker stopped");
    }

    private boolean perform(final String url, String action) {
        if (url == null || url.trim().isEmpty()) return false;
        pageDone = false;
        ui.post(() -> web.loadUrl(url));
        long end = System.currentTimeMillis() + 45000;
        while (!pageDone && System.currentTimeMillis() < end && !stopAll) {
            synchronized (pageLock) {
                try { pageLock.wait(500); } catch (InterruptedException ignored) { }
            }
        }
        sleepMs(4000);

        String clickJs = "follow".equals(action) ? JS_FOLLOW : JS_LIKE;
        String doneJs = "follow".equals(action) ? JS_FOLLOW_DONE : JS_LIKE_DONE;

        for (int attempt = 0; attempt < 10 && !stopAll; attempt++) {
            if ("yes".equals(js(JS_LOGIN_WALL))) {
                log("NOT LOGGED IN - tap LOGIN (session expired)");
                return false;
            }
            String res = js(clickJs);
            if ("clicked".equals(res)) {
                sleepMs(2500);
                js(doneJs);
                log("DONE " + action + " in background: " + url);
                return true;
            }
            sleepMs(3000);
        }
        log("could not " + action + " (button not found): " + url);
        return false;
    }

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

    private void log(final String line) {
        ui.post(() -> {
            String stamp = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
            String cur = tvLog.getText().toString() + "\n" + stamp + " " + line;
            if (cur.length() > 20000) cur = cur.substring(cur.length() - 20000);
            tvLog.setText(cur);
            scrLog.post(() -> scrLog.fullScroll(View.FOCUS_DOWN));
        });
    }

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
        } catch (Exception e) {
            return "";
        }
    }

    private JSONObject http(String method, String urlStr, String body) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(urlStr).openConnection();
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
            java.io.InputStream in = (code >= 400 && c.getErrorStream() != null)
                    ? c.getErrorStream() : c.getInputStream();
            BufferedReader br = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();
            String s = sb.toString();
            return s.isEmpty() ? new JSONObject() : new JSONObject(s);
        } catch (Exception e) {
            try {
                return new JSONObject("{\"error\":\"network: "
                        + e.toString().replace("\\", "\\\\").replace("\"", "\\\"") + "\"}");
            } catch (Exception ignored) {
                return new JSONObject();
            }
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private void sleepMs(long ms) {
        long end = System.currentTimeMillis() + ms;
        while (!stopAll) {
            long left = end - System.currentTi
