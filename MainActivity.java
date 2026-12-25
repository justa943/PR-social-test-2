package com.prsocial.worker;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.method.ScrollingMovementMethod;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.ToggleButton;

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

public class MainActivity extends Activity {

    private static final String BASE = "https://api.pr.social/api/v1";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Random rnd = new Random();

    private EditText etToken, etAccounts, etWait;
    private TextView tvTask, tvLog;
    private ToggleButton btnAuto;
    private Button btnStart, btnDone, btnSkip;
    private ScrollView scrLog;

    private volatile boolean running = false;
    private volatile boolean stopAll = true;
    private volatile boolean autoMode = false;
    private volatile int waitSec = 30;
    private volatile List<Service> services = new ArrayList<>();
    private final List<Thread> workers = new ArrayList<>();
    private String token = "";

    private static class Service {
        int id;
        String name;
        String action;
        int delay = 15;
    }

    // ----------------------------------------------------------------- UI

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int p = dp(10);
        root.setPadding(p, p, p, p);
        LinearLayout.LayoutParams match = new LinearLayout.LayoutParams(-1, -2);

        TextView title = new TextView(this);
        title.setText("PR.SOCIAL Worker");
        title.setTextSize(22);
        title.setPadding(0, 0, 0, p);
        root.addView(title, match);

        SharedPreferences prefs = getSharedPreferences("cfg", MODE_PRIVATE);

        etToken = new EditText(this);
        etToken.setHint("api_token (prsa_...)");
        etToken.setSingleLine();
        etToken.setText(prefs.getString("token", ""));
        root.addView(etToken, match);

        etAccounts = new EditText(this);
        etAccounts.setHint("Instagram usernames, one per line");
        etAccounts.setMinLines(3);
        etAccounts.setGravity(Gravity.TOP);
        etAccounts.setText(prefs.getString("accounts", ""));
        root.addView(etAccounts, match);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        btnAuto = new ToggleButton(this);
        btnAuto.setTextOn("AUTO");
        btnAuto.setTextOff("MANUAL");
        btnAuto.setText("MANUAL");
        btnAuto.setOnCheckedChangeListener((btn, on) -> autoMode = on);
        row.addView(btnAuto, new LinearLayout.LayoutParams(0, -2, 1f));
        etWait = new EditText(this);
        etWait.setHint("wait sec");
        etWait.setInputType(InputType.TYPE_CLASS_NUMBER);
        etWait.setText("30");
        row.addView(etWait, new LinearLayout.LayoutParams(0, -2, 1f));
        btnStart = new Button(this);
        btnStart.setText("START");
        row.addView(btnStart, new LinearLayout.LayoutParams(0, -2, 1f));
        root.addView(row, match);

        tvTask = new TextView(this);
        tvTask.setPadding(p, p, p, p);
        tvTask.setText("No task yet.");
        root.addView(tvTask, new LinearLayout.LayoutParams(-1, dp(120)));

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        btnDone = new Button(this);
        btnDone.setText("DONE");
        btnDone.setEnabled(false);
        btnDone.setOnClickListener(v -> { if (running) taskBox.answer("done"); });
        row2.addView(btnDone, new LinearLayout.LayoutParams(0, -2, 1f));
        btnSkip = new Button(this);
        btnSkip.setText("SKIP");
        btnSkip.setEnabled(false);
        btnSkip.setOnClickListener(v -> { if (running) taskBox.answer("skip"); });
        row2.addView(btnSkip, new LinearLayout.LayoutParams(0, -2, 1f));
        root.addView(row2, match);

        btnStart.setOnClickListener(v -> onToggle());

        scrLog = new ScrollView(this);
        tvLog = new TextView(this);
        tvLog.setMovementMethod(new ScrollingMovementMethod());
        scrLog.addView(tvLog, new ScrollView.LayoutParams(-1, -2));
        root.addView(scrLog, new LinearLayout.LayoutParams(-1, 0, 1f));

        setContentView(root);
    }

    // ------------------------------------------------------------- control

    private void onToggle() {
        if (running) {
            stopWorkers();
            return;
        }
        token = etToken.getText().toString().trim();
        if (!token.startsWith("prsa_")) {
            log("token must start with prsa_");
            return;
        }
        try {
            waitSec = Math.max(5, Integer.parseInt(etWait.getText().toString().trim()));
        } catch (Exception e) {
            waitSec = 30;
        }
        final String accountsText = etAccounts.getText().toString();
        getSharedPreferences("cfg", MODE_PRIVATE).edit()
                .putString("token", token)
                .putString("accounts", accountsText)
                .apply();
        new Thread(() -> startup(accountsText)).start();
    }

    private void stopWorkers() {
        stopAll = true;
        running = false;
        taskBox.answer("skip");
        btnStart.setText("START");
        hideTask();
        log("stopping — workers exit after their current step");
    }

    private void startup(String accountsText) {
        log("checking token via /services ...");
        try {
            JSONObject r = apiGet("services", null);
            if (r.has("error")) {
                log("/services error: " + r.optString("error"));
                return;
            }
            JSONArray arr = r.optJSONArray("services");
            if (arr == null) arr = r.optJSONArray("response");
            if (arr == null) {
                log("/services: no services found");
                return;
            }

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
                svc.id = sid;
                svc.name = name;
                svc.action = action;
                svc.delay = Math.max(15, s.optInt("delay", 15));
                picked.add(svc);
            }
            if (picked.isEmpty()) {
                log("no Instagram follow/like services with available > 0");
                return;
            }
            services = picked;
            for (Service s : picked) log("service " + s.id + ": " + s.name + " (delay " + s.delay + "s)");

            List<String> accounts = new ArrayList<>();
            for (String l : accountsText.split("\n")) {
                String a = l.trim().toLowerCase(Locale.US);
                if (a.startsWith("@")) a = a.substring(1);
                if (!a.isEmpty()) accounts.add(a);
            }
            if (accounts.isEmpty()) {
                log("no accounts entered");
                return;
            }
            if (accounts.size() > 500) {
                accounts = accounts.subList(0, 500);
                log("more than 500 accounts — using first 500 (per-key limit)");
            }

            JSONArray arrj = new JSONArray();
            for (String a : accounts) arrj.put(a);
            JSONObject add = apiPost("accounts/add", new JSONObject().put("usernames", arrj));
            String addStr = add.toString();
            log("accounts/add: " + (addStr.length() > 400 ? addStr.substring(0, 400) + "..." : addStr));

            stopAll = false;
            running = true;
            ui.post(() -> btnStart.setText("STOP"));
            synchronized (workers) { workers.clear(); }
            int n = 0;
            for (final String u : accounts) {
                if (stopAll) break;
                Thread t = new Thread(() -> work(u));
                synchronized (workers) { workers.add(t); }
                t.start();
                n++;
                Thread.sleep(1500 + rnd.nextInt(3000));
            }
            log("started " + n + " worker(s)");
        } catch (Exception e) {
            log("startup error: " + e);
        }
    }

    // -------------------------------------------------------------- worker

    private void work(String user) {
        log("[" + user + "] started");

        // Instagram "confirm by a like" exam (best effort)
        try {
            JSONObject cf = apiGet("accounts/confirm", map("post", "1"));
            if (!cf.has("error")) {
                String st = cf.optString("state", "");
                String purl = cf.optString("post_url", "");
                if ("waiting".equals(st) && purl.startsWith("http")) {
                    log("[" + user + "] exam: like " + purl);
                    doTask(user, "like", purl);
                    log("[" + user + "] exam sent — account stays 'checking' for a while");
                    sleepMs(60000);
                }
            }
        } catch (Exception ignored) { }

        while (!stopAll) {
            Service svc;
            try {
                List<Service> svcs = services;
                svc = svcs.get(rnd.nextInt(svcs.size()));
            } catch (Exception e) {
                return;
            }

            JSONObject r;
            try {
                r = apiGet("getOrder", map("service_id", String.valueOf(svc.id),
                                            "account_identity", user));
            } catch (Exception e) {
                sleepMs(30000);
                continue;
            }

            if (r.has("error")) {
                String err = r.optString("error");
                int wait = retryAfter(r, "empty".equals(err) ? 60 : 120);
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

            String res = doTask(user, action, url);
            if ("skip".equals(res)) {
                try {
                    apiGet("ignore", map("order_id", oid, "account_identity", user));
                    log("[" + user + "] order " + oid + " skipped (released, no penalty)");
                } catch (Exception ignored) { }
                continue;
            }

            try {
                JSONObject c = apiGet("check", map("order_id", oid, "account_identity", user));
                String st = c.optString("status", "");
                if (c.has("error")) {
                    log("[" + user + "] check: " + c.optString("error"));
                } else if ("on_check".equals(st)) {
                    log("[" + user + "] order " + oid + " on_check — paid once the checker sees it");
                } else {
                    log("[" + user + "] order " + oid + " reported OK");
                }
            } catch (Exception e) {
                log("[" + user + "] check failed: " + e.getMessage());
            }

            sleepMs(svc.delay * 1000L);
        }
        log("[" + user + "] stopped");
    }

    // --------------------------------------------------------------- tasks

    private String doTask(String user, String action, String url) {
        if (url == null || url.trim().isEmpty()) {
            log("[" + user + "] task with no url — releasing");
            return "skip";
        }
        if (autoMode) {
            final String u = url;
            ui.post(() -> showTask(user + " (auto)", action, u));
            ui.post(() -> openUrl(u));
            sleepMs(waitSec * 1000L);
            ui.post(this::hideTask);
            log("[" + user + "] auto-reported " + action + " " + u);
            return "done";
        }
        return taskBox.ask(user, action, url);
    }

    private final TaskBox taskBox = new TaskBox();

    private class TaskBox {
        private String result;

        synchronized String ask(final String user, final String action, final String url) {
            result = null;
            ui.post(() -> {
                showTask(user, action, url);
                openUrl(url);
            });
            while (result == null && !stopAll) {
                try {
                    wait(2000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            ui.post(MainActivity.this::hideTask);
            return result == null ? "skip" : result;
        }

        synchronized void answer(String r) {
            result = r;
            notifyAll();
        }
    }

    private void showTask(String user, String action, String url) {
        tvTask.setText("TASK for " + user + ": " + action.toUpperCase(Locale.US)
                + "\n" + url
                + "\n\nDo it in Instagram, then tap DONE.\nSKIP releases the order (no penalty).");
        btnDone.setEnabled(true);
        btnSkip.setEnabled(true);
    }

    private void hideTask() {
        tvTask.setText("No task yet.");
        btnDone.setEnabled(false);
        btnSkip.setEnabled(false);
    }

    private void openUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception ignored) { }
    }

    // ----------------------------------------------------------------- log

    private void log(final String line) {
        ui.post(() -> {
            String stamp = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
            String cur = tvLog.getText().toString() + "\n" + stamp + " " + line;
            if (cur.length() > 15000) cur = cur.substring(cur.length() - 15000);
            tvLog.setText(cur);
            scrLog.post(() -> scrLog.fullScroll(View.FOCUS_DOWN));
        });
    }

    // ------------------------------------------------------------- network

    private static Map<String, String> map(String... kv) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    private JSONObject apiGet(String path, Map<String, String> params) throws Exception {
        return http("GET", BASE + "/" + path + "?" + query(params), null);
    }

    private JSONObject apiPost(String path, JSONObject body) throws Exception {
        return http("POST", BASE + "/" + path + "?" + query(null), body.toString());
    }

    private String query(Map<String, String> params) throws Exception {
        StringBuilder sb = new StringBuilder("api_token=");
        sb.append(URLEncoder.encode(token, "UTF-8"));
        if (params != null) {
            for (Map.Entry<String, String> e : params.entrySet()) {
                sb.append("&").append(URLEncoder.encode(e.getKey(), "UTF-8"))
                  .append("=").append(URLEncoder.encode(e.getValue(), "UTF-8"));
            }
        }
        return sb.toString();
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
            BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();
            String s = sb.toString();
            return s.isEmpty() ? new JSONObject() : new JSONObject(s);
        } catch (Exception e) {
            try {
                return new JSONObject("{\"error\":\"network: " + escape(e.toString()) + "\"}");
            } catch (Exception ignored) {
                return new JSONObject();
            }
        }
    }

    private static String escape(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static int retryAfter(JSONObject r, int def) {
        return r.optInt("retry_after", def);
    }

    private void sleepMs(long ms) {
        long end = System.currentTimeMillis() + ms;
        while (!stopAll) {
            long left = end - System.currentTimeMillis();
            if (left <= 0) return;
            try {
                Thread.sleep(Math.min(5000, left));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
