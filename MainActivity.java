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
    static final String BASE = "https://api.pr.social/api/v1";
    static final String UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";
    static final String JSLIKE = "(function(){var e=document.querySelector('svg[aria-label=\"Like\"]')||document.querySelector('div[aria-label=\"Like\"]');if(e){(e.closest('button')||e).click();return 'clicked';}return 'notfound';})()";
    static final String JSLIKED = "((document.querySelector('svg[aria-label=\"Unlike\"]')||document.querySelector('div[aria-label=\"Unlike\"]'))?'yes':'no')";
    static final String JSFOLLOW = "(function(){var b=document.querySelectorAll('button,div[role=\"button\"]');for(var i=0;i<b.length;i++){if((b[i].textContent||'').trim()==='Follow'){b[i].click();return 'clicked';}}return 'notfound';})()";
    static final String JSFOLLOWED = "(function(){var b=document.querySelectorAll('button,div[role=\"button\"]');for(var i=0;i<b.length;i++){var t=(b[i].textContent||'').trim();if(t==='Following'||t==='Requested')return 'yes';}return 'no';})()";
    static final String JSLOGIN = "(document.querySelector('input[name=\"username\"]')?'yes':'no')";

    final Handler ui = new Handler(Looper.getMainLooper());
    final Random rnd = new Random();
    EditText etToken, etAccount;
    Button btnLogin, btnStart, btnBack;
    TextView tvStatus, tvLog;
    ScrollView scrLog;
    FrameLayout webHolder;
    WebView web;
    volatile boolean running = false, stopAll = true, pageDone = false;
    String token = "";
    PowerManager.WakeLock wl;
    final Object pageLock = new Object();

    static class Svc { int id; String name, action; int delay = 15; }
    volatile List<Svc> services = new ArrayList<>();

    int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                OutputStream os = openFileOutput("crash.txt", MODE_PRIVATE);
                os.write(e.toString().getBytes(StandardCharsets.UTF_8));
                os.close();
            } catch (Exception ignored) {}
            System.exit(2);
        });
        CookieManager.getInstance().setAcceptCookie(true);
        int p = dp(10);
        LinearLayout.LayoutParams m = new LinearLayout.LayoutParams(-1, -2);
        LinearLayout main = new LinearLayout(this);
        main.setOrientation(LinearLayout.VERTICAL);
        main.setPadding(p, p, p, p);
        TextView title = new TextView(this);
        title.setText("PR.SOCIAL Bot");
        title.setTextSize(18);
        title.setPadding(0, 0, 0, p);
        main.addView(title, m);
        SharedPreferences pr = getSharedPreferences("cfg", MODE_PRIVATE);
        etToken = new EditText(this);
        etToken.setHint("api_token (prsa_...)");
        etToken.setSingleLine();
        etToken.setText(pr.getString("token", ""));
        main.addView(etToken, m);
        etAccount = new EditText(this);
        etAccount.setHint("Instagram username you log in with");
        etAccount.setSingleLine();
        etAccount.setText(pr.getString("account", ""));
        main.addView(etAccount, m);
        LinearLayout row = new LinearLayout(this);
        btnLogin = new Button(this);
        btnLogin.setText("LOGIN (Instagram)");
        btnLogin.setOnClickListener(v -> openLogin());
        row.addView(btnLogin, new LinearLayout.LayoutParams(0, -2, 1f));
        btnStart = new Button(this);
        btnStart.setText("START");
        btnStart.setOnClickListener(v -> onToggle());
        row.addView(btnStart, new LinearLayout.LayoutParams(0, -2, 1f));
        main.addView(row, m);
        tvStatus = new TextView(this);
        tvStatus.setText("LOGIN first, then START.");
        tvStatus.setPadding(0, p, 0, p);
        main.addView(tvStatus, m);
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
            @Override public void onPageFinished(WebView v, String u) {
                pageDone = true;
                synchronized (pageLock) { pageLock.notifyAll(); }
            }
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                return false;
            }
        });
        webHolder.addView(web, new FrameLayout.LayoutParams(-1, -1));
        btnBack = new Button(this);
        btnBack.setText("I'm logged in - go back");
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(-1, -2);
        bp.gravity = Gravity.BOTTOM;
        btnBack.setLayoutParams(bp);
        btnBack.setOnClickListener(v -> shrink());
        webHolder.addView(btnBack);
        FrameLayout root = new FrameLayout(this);
        root.addView(main, new FrameLayout.LayoutParams(-1, -1));
        root.addView(webHolder, new FrameLayout.LayoutParams(-1, dp(1)));
        setContentView(root);
        File c = new File(getFilesDir(), "crash.txt");
        if (c.exists() && c.length() > 0) {
            log("PREVIOUS CRASH: " + readAll("crash.txt"));
            try { c.delete(); } catch (Exception ignored) {}
        }
    }

    String readAll(String f) {
        try {
            BufferedReader br = new BufferedReader(new InputStreamReader(openFileInput(f)));
            StringBuilder sb = new StringBuilder();
            String l;
            while ((l = br.readLine()) != null) sb.append(l);
            br.close();
            return sb.toString();
        } catch (Exception e) { return "?"; }
    }

    @Override
    public void onBackPressed() {
        if (webHolder.getHeight() > dp(10)) {
            if (web.canGoBack()) web.goBack(); else shrink();
        } else super.onBackPressed();
    }

    void openLogin() {
        ui.post(() -> {
            webHolder.setLayoutParams(new FrameLayout.LayoutParams(-1, -1));
            web.loadUrl("https://www.instagram.com/accounts/login/");
        });
        log("LOGIN: sign in, then tap the bottom button.");
    }

    void shrink() {
        ui.post(() -> webHolder.setLayoutParams(new FrameLayout.LayoutParams(-1, dp(1))));
        log("Login saved. Now press START.");
    }

    void onToggle() {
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
        final String acc = etAccount.getText().toString().trim().toLowerCase(Locale.US).replace("@", "");
        if (!token.startsWith("prsa_")) { log("token must start with prsa_"); return; }
        if (acc.isEmpty()) { log("enter the Instagram username"); return; }
        getSharedPreferences("cfg", MODE_PRIVATE).edit()
                .putString("token", token).putString("account", acc).apply();
        wl = ((PowerManager) getSystemService(POWER_SERVICE))
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "prsocial::worker");
        wl.acquire(12 * 60 * 60 * 1000L);
        new Thread(() -> start(acc)).start();
    }

    void start(String acc) {
        try {
            log("checking token via /services ...");
            JSONObject r = get("services", null);
            if (r.has("error")) { log("services error: " + r.optString("error")); return; }
            JSONArray a = r.optJSONArray("services");
            if (a == null) a = r.optJSONArray("response");
            if (a == null) { log("no services in answer"); return; }
            List<Svc> picked = new ArrayList<>();
            for (int i = 0; i < a.length(); i++) {
                JSONObject s = a.optJSONObject(i);
                if (s == null) continue;
                int sid = s.optInt("service_id", -1);
                if (sid <= 0 || s.optInt("available", 0) <= 0) continue;
                String n = s.optString("name", ""), lo = n.toLowerCase(Locale.US);
                if (!lo.contains("instagram")) continue;
                String act = lo.contains("follow") ? "follow" : (lo.contains("like") ? "like" : null);
                if (act == null) continue;
                Svc v = new Svc();
                v.id = sid; v.name = n; v.action = act;
                v.delay = Math.max(15, s.optInt("delay", 15));
                picked.add(v);
            }
            if (picked.isEmpty()) { log("no Instagram like/follow services with orders"); return; }
            services = picked;
            for (Svc s : picked) log("service " + s.id + ": " + s.name);
            JSONArray one = new JSONArray();
            one.put(acc);
            log("accounts/add: " + post("accounts/add", new JSONObject().put("usernames", one)));
            stopAll = false;
            running = true;
            ui.post(() -> {
                btnStart.setText("STOP");
                tvStatus.setText("Running in background - earning.");
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
            work(acc);
        } catch (Exception e) {
            log("startup error: " + e);
        }
    }

    void work(String u) {
        log("[" + u + "] worker started");
        while (!stopAll) {
            List<Svc> sv = services;
            if (sv.isEmpty()) return;
            Svc s = sv.get(rnd.nextInt(sv.size()));
            JSONObject r = get("getOrder", map("service_id", String.valueOf(s.id), "account_identity", u));
            if (r.has("error")) {
                String err = r.optString("error");
                int w = r.optInt("retry_after", "empty".equals(err) ? 60 : 120);
                if (!"empty".equals(err)) log("[" + u + "] " + err + " - wait " + w + "s");
                sleep(w * 1000L);
                continue;
            }
            JSONObject o = r.optJSONObject("response");
            if (o == null) o = r;
            String oid = o.optString("id", o.optString("order_id", ""));
            String url = o.optString("url", "");
            String act = o.optString("action", s.action);
            act = act.toLowerCase(Locale.US).contains("follow") ? "follow" : "like";
            log("[" + u + "] order " + oid + " (" + act + ") " + url);
            if (perform(url, act)) {
                JSONObject c = get("check", map("order_id", oid, "account_identity", u));
                String st = c.optString("status", "");
                if (c.has("error")) log("check: " + c.optString("error"));
                else if ("on_check".equals(st)) log("order " + oid + " on_check - paid when seen");
                else log("order " + oid + " reported OK");
            }
            sleep(s.delay * 1000L);
        }
        log("[" + u + "] worker stopped");
    }

    boolean perform(String url, String act) {
        if (url == null || url.trim().isEmpty()) return false;
        pageDone = false;
        ui.post(() -> web.loadUrl(url));
        long end = System.currentTimeMillis() + 45000;
        while (!pageDone && System.currentTimeMillis() < end && !stopAll) {
            synchronized (pageLock) {
                try { pageLock.wait(500); } catch (InterruptedException ignored) {}
            }
        }
        sleep(4000);
        String clickJs = "follow".equals(act) ? JSFOLLOW : JSLIKE;
        String doneJs = "follow".equals(act) ? JSFOLLOWED : JSLIKED;
        for (int i = 0; i < 10 && !stopAll; i++) {
            if ("yes".equals(js(JSLOGIN))) {
                log("NOT LOGGED IN - tap LOGIN (session expired)");
                return false;
            }
            if ("clicked".equals(js(clickJs))) {
                sleep(2500);
                js(doneJs);
                log("DONE " + act + " in background: " + url);
                return true;
            }
            sleep(3000);
        }
        log("could not " + act + " (button not found), releasing");
        return false;
    }

    String js(final String code) {
        final CountDownLatch l = new CountDownLatch(1);
        final String[] out = {null};
        ui.post(() -> web.evaluateJavascript(code, v -> { out[0] = v; l.countDown(); }));
        try { if (!l.await(20, TimeUnit.SECONDS)) return null; }
        catch (InterruptedException e) { return null; }
        String s = out[0];
        if (s == null) return null;
        if (s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) s = s.substring(1, s.length() - 1);
        return s;
    }

    void log(final String line) {
        ui.post(() -> {
            String cur = tvLog.getText().toString() + "\n"
                    + new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + " " + line;
            if (cur.length() > 15000) cur = cur.substring(cur.length() - 15000);
            tvLog.setText(cur);
            scrLog.post(() -> scrLog.fullScroll(View.FOCUS_DOWN));
        });
    }

    static Map<String, String> map(String... kv) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    JSONObject get(String path, Map<String, String> params) {
        return http(BASE + "/" + path + "?" + qs(params), null);
    }

    JSONObject post(String path, JSONObject body) {
        return http(BASE + "/" + path + "?" + qs(null), body.toString());
    }

    String qs(Map<String, String> params) {
        try {
            StringBuilder sb = new StringBuilder("api_token=").append(URLEncoder.encode(token, "UTF-8"));
            if (params != null)
                for (Map.Entry<String, String> e : params.entrySet())
                    sb.append("&").append(URLEncoder.encode(e.getKey(), "UTF-8"))
                      .append("=").append(URLEncoder.encode(e.getValue(), "UTF-8"));
            return sb.toString();
        } catch (Exception e) { return ""; }
    }

    JSONObject http(String url, String body) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setRequestMethod("POST");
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
            BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String l;
            while ((l = br.readLine()) != null) sb.append(l);
            br.close();
            String s = sb.toString();
            return s.isEmpty() ? new JSONObject() : new JSONObject(s);
        } catch (Exception e) {
            try { return new JSONObject("{\"error\":\"network\"}"); }
            catch (Exception ignored) { return new JSONObject(); }
        } finally {
            if (c != null) c.disconnect();
        }
    }

    void sleep(long ms) {
        long end = System.currentTimeMillis() + ms;
        while (!stopAll) {
            long left = end - System.currentTimeMillis();
            if (left <= 0) return;
            try { Thread.sleep(Math.min(5000, left)); }
            catch (InterruptedException e) { return; }
        }
    }
}
