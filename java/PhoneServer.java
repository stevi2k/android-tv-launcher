package com.stevi2k.atvhome;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The phone control page: a tiny HTTP server on the home network (port 8080).
 *
 * A phone pairs once: it asks, the TV shows "Allow this phone to control the TV?" and someone
 * answers with the remote; the phone then gets a token it keeps. Every other call needs that token
 * (header X-Token or ?t=), so guests on the Wi-Fi can't use it. GET works for every action so Siri
 * Shortcuts can use plain URLs.
 */
final class PhoneServer {

    static final int PORT = 8080;
    private static final int MAX_BODY = 12 * 1024 * 1024;

    private final Context c;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    // Bounded pool: the old unbounded queue let slow LAN connections pile
    // up indefinitely. Excess work runs on the accept thread instead, which
    // back-pressures new connections rather than queuing them forever.
    private final ExecutorService pool = newPool();

    /** Same bounds as before; the core threads now also exit after 60 s idle,
     *  where before the three of them stayed alive for as long as the service. */
    private static ExecutorService newPool() {
        java.util.concurrent.ThreadPoolExecutor p = new java.util.concurrent.ThreadPoolExecutor(
                3, 3, 60L, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(16),
                new java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy());
        p.allowCoreThreadTimeOut(true);
        return p;
    }
    private final SecureRandom rnd = new SecureRandom();
    private volatile ServerSocket server;
    private final KeyInjector keys;
    private final SetupManager setup;
    private final LocalShell shell;
    private volatile boolean connecting;

    // pairing: a phone asks, the TV shows "Allow this phone…?" over whatever is on screen, and
    // someone in the room answers with the remote. Nothing to guess from the network. One request
    // at a time, at most one prompt every 10 s, and a phone that was refused waits a minute.
    private static final class Request {
        String id, ip, name;
        long until;
        int state;   // 0 waiting, 1 allowed, 2 refused
        String token;
    }
    private Request request;
    private long lastPromptAt;
    private final Map<String, Long> refusedUntil = new HashMap<>();
    private PairingPrompt prompt;

    // apps (labels only) are cached briefly; banners are rendered one at a
    // time for /api/banner and kept in a small LRU cache, not a copy of
    // every banner for the life of the server.
    private AppRepo.Result apps;
    private long appsAt;
    private final android.util.LruCache<String, byte[]> bannerPng = new android.util.LruCache<>(8);

    PhoneServer(Context c) {
        this.c = c.getApplicationContext();
        prefs = this.c.getSharedPreferences("phone", Context.MODE_PRIVATE);
        keys = new KeyInjector(this.c);
        setup = new SetupManager(this.c);
        shell = new LocalShell(this.c);
    }

    void start() {
        Thread t = new Thread(this::acceptLoop, "phone-server");
        t.setDaemon(true);
        t.start();
    }

    void stop() {
        try {
            if (server != null) server.close();
        } catch (Exception ignored) {
        }
        pool.shutdownNow();
        keys.close();
    }

    private void acceptLoop() {
        while (true) {
            try (ServerSocket ss = new ServerSocket()) {
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress((InetAddress) null, PORT));
                server = ss;
                while (!ss.isClosed()) {
                    Socket s = ss.accept();
                    pool.execute(() -> handle(s));
                }
            } catch (Exception e) {
                if (pool.isShutdown()) return;
                try {
                    Thread.sleep(5000);   // port busy or network changed: try again
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    // ---------------------------------------------------------------- HTTP

    private static final class Req {
        String method, path;
        final Map<String, String> query = new HashMap<>();
        final Map<String, String> headers = new HashMap<>();
        byte[] body = new byte[0];
        int length;
        String ip = "";
    }

    /** Routes anyone on the network may call (pairing, the page itself); their bodies are tiny. */
    private static final Set<String> OPEN = new HashSet<>(java.util.Arrays.asList(
            "/", "/index.html", "/wizard", "/wizard.html", "/icon.png", "/favicon.ico", "/api/pair", "/api/pair/status", "/api/live"));
    private static final int MAX_OPEN_BODY = 4096;

    private final Map<String, Integer> ipInFlight = new HashMap<>();

    private void handle(Socket s) {
        String ip = s.getInetAddress() != null ? s.getInetAddress().getHostAddress() : "";
        synchronized (ipInFlight) {
            int n = ipInFlight.getOrDefault(ip, 0);
            if (n >= 4) return;  // per-IP limit: one slow device cannot hold all threads
            ipInFlight.put(ip, n + 1);
        }
        long started = System.currentTimeMillis();
        try (Socket sock = s) {
            sock.setSoTimeout(30_000);
            InputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();
            Req r = read(in);
            if (r == null) return;
            r.ip = sock.getInetAddress().getHostAddress();
            // decide whether this caller may send a body before allocating it: only paired phones
            // get the large limit (photo uploads), so nobody else can make the TV run out of memory
            int max = OPEN.contains(r.path) ? MAX_OPEN_BODY : authorised(r) ? MAX_BODY : 0;
            if (r.length > max) {
                json(out, OPEN.contains(r.path) || authorised(r) ? 413 : 401,
                        err(authorised(r) || OPEN.contains(r.path) ? "too large" : "not paired"));
                return;
            }
            if (!readBody(in, r, started)) return;
            route(r, out);
        } catch (Exception ignored) {
        } finally {
            synchronized (ipInFlight) {
                int n = ipInFlight.getOrDefault(ip, 0);
                if (n <= 1) ipInFlight.remove(ip); else ipInFlight.put(ip, n - 1);
            }
        }
    }

    private static Req read(InputStream in) throws Exception {
        String line = readLine(in);
        if (line == null || line.isEmpty()) return null;
        String[] parts = line.split(" ");
        if (parts.length < 2) return null;
        Req r = new Req();
        r.method = parts[0];
        String target = parts[1];
        int q = target.indexOf('?');
        r.path = q < 0 ? target : target.substring(0, q);
        if (q >= 0) {
            for (String kv : target.substring(q + 1).split("&")) {
                int e = kv.indexOf('=');
                if (e > 0) r.query.put(dec(kv.substring(0, e)), dec(kv.substring(e + 1)));
                else if (!kv.isEmpty()) r.query.put(dec(kv), "");
            }
        }
        String h;
        while ((h = readLine(in)) != null && !h.isEmpty()) {
            int colon = h.indexOf(':');
            if (colon > 0) r.headers.put(h.substring(0, colon).trim().toLowerCase(Locale.US), h.substring(colon + 1).trim());
        }
        try {
            r.length = Integer.parseInt(r.headers.getOrDefault("content-length", "0"));
        } catch (NumberFormatException e) {
            return null;
        }
        return r.length < 0 ? null : r;
    }

    private static boolean readBody(InputStream in, Req r, long started) throws Exception {
        r.body = new byte[r.length];
        int off = 0;
        while (off < r.length) {
            // Overall deadline, not just per-read: a slow drip could
            // otherwise hold a thread far past the 30 s socket timeout.
            if (System.currentTimeMillis() - started > 45_000) return false;
            int n = in.read(r.body, off, r.length - off);
            if (n < 0) return false;
            off += n;
        }
        return true;
    }

    private static String readLine(InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        int b;
        while ((b = in.read()) >= 0) {
            if (b == '\n') break;
            if (b != '\r') sb.append((char) b);
            if (sb.length() > 8192) return null;
        }
        return b < 0 && sb.length() == 0 ? null : sb.toString();
    }

    private static String dec(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (Exception e) {
            return s;
        }
    }

    private static void send(OutputStream out, int code, String type, byte[] body, String extra) throws Exception {
        String status = code == 200 ? "OK" : code == 401 ? "Unauthorized" : code == 404 ? "Not Found"
                : code == 413 ? "Payload Too Large" : "Error";
        String head = "HTTP/1.1 " + code + " " + status + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: " + (extra != null ? extra : "no-store") + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static void json(OutputStream out, int code, JSONObject o) throws Exception {
        send(out, code, "application/json; charset=utf-8", o.toString().getBytes(StandardCharsets.UTF_8), null);
    }

    private static JSONObject ok() throws Exception {
        return new JSONObject().put("ok", true);
    }

    private static JSONObject err(String msg) throws Exception {
        return new JSONObject().put("ok", false).put("error", msg);
    }

    // ---------------------------------------------------------------- routes

    private void route(Req r, OutputStream out) throws Exception {
        // only answer requests addressed to an IP, never to a hostname: stops a web page on some
        // other site from reaching this server through the phone's browser (DNS rebinding)
        String host = r.headers.getOrDefault("host", "");
        if (!host.matches("\\d{1,3}(\\.\\d{1,3}){3}(:\\d+)?")) {
            send(out, 403, "text/plain", "use the TV's IP address".getBytes(StandardCharsets.UTF_8), null);
            return;
        }
        switch (r.path) {
            case "/":
            case "/index.html":
                send(out, 200, "text/html; charset=utf-8", asset("phone.html"), null);
                return;
            case "/wizard":
            case "/wizard.html":
                send(out, 200, "text/html; charset=utf-8", asset("wizard.html"), null);
                return;
            case "/icon.png":
            case "/favicon.ico":
                send(out, 200, "image/png", icon(), "max-age=86400");
                return;
            case "/api/pair":
                json(out, 200, startPairing(r));
                return;
            case "/api/pair/status":
                json(out, 200, pairStatus(param(r, "id"), r.ip));
                return;
            case "/api/live":
                // Deliberately unauthenticated, like pairing: Home Assistant's eye
                // card heartbeats this while someone watches the live feed, and it
                // cannot hold a pairing token. It only toggles the on-TV LIVE
                // overlay text, returns no data, controls nothing, and expires on
                // its own 15 s after the last heartbeat, so the worst a LAN guest
                // can do is flash a red dot. The IP-literal Host check above still
                // applies, so web pages cannot reach it by hostname.
                boolean on = "on".equals(param(r, "state"));
                PhoneService.liveHeartbeat(on);
                json(out, 200, ok().put("live", on));
                return;
        }
        // State-changing endpoints require the token in the X-Token header, not
        // in a URL query, so a token never lands in browser history or a log.
        // Read-only endpoints (state, remote, banner, photo GET, config list/download)
        // still accept ?t=, which is what the phone page uses for simple GETs.
        boolean readOnly = r.path.equals("/api/state") || r.path.equals("/api/remote")
                || r.path.equals("/api/banner") || r.path.equals("/api/config/list")
                || r.path.equals("/api/config/download")
                || (r.path.equals("/api/photo") && !"POST".equals(r.method));
        // Exception, not a loophole by accident: /api/key and /api/text are the
        // Siri-shortcut GET endpoints, which can only carry the token in the
        // query. The phone page itself sends X-Token on every call, so this
        // exception changes nothing for it, and wizard/config/photo writes
        // below still require the header.
        boolean allowQuery = readOnly || r.path.equals("/api/key") || r.path.equals("/api/text");
        if (!authorised(r, allowQuery)) {
            json(out, 401, err("not paired"));
            return;
        }
        switch (r.path) {
            case "/api/unpair":
                unpair(r);
                json(out, 200, ok());
                return;
            case "/api/phone/name":
                renamePhone(r);
                json(out, 200, ok());
                return;
            case "/api/state":
                json(out, 200, state());
                return;
            case "/api/open":
                json(out, 200, open(param(r, "app")));
                return;
            case "/api/home":
                runOnMain(() -> c.startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                        .setPackage(c.getPackageName()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));
                json(out, 200, ok());
                return;
            case "/api/input":
                json(out, 200, input(param(r, "name")));
                return;
            case "/api/remote":
                json(out, 200, remoteStatus());
                return;
            case "/api/key":
                try {
                    int n = 1;
                    try {
                        n = Integer.parseInt(param(r, "n"));
                    } catch (NumberFormatException ignored) {
                    }
                    keys.press(param(r, "k"), n);
                    json(out, 200, ok());
                } catch (Exception e) {
                    json(out, 200, err(e.getMessage()).put("remote", remoteStatus()));
                }
                return;
            case "/api/text":
                try {
                    String text = r.query.containsKey("text") ? r.query.get("text") : param(r, "text");
                    keys.type(text);
                    json(out, 200, ok());
                } catch (Exception e) {
                    json(out, 200, err(e.getMessage()).put("remote", remoteStatus()));
                }
                return;
            case "/api/youtube":
                json(out, 200, youtube(param(r, "url")));
                return;
            case "/api/banner":
                byte[] png = banner(param(r, "pkg"));
                if (png == null) send(out, 404, "text/plain", new byte[0], null);
                else send(out, 200, "image/png", png, "max-age=86400");
                return;
            case "/api/photo":
                if ("POST".equals(r.method)) {
                    File f = Wallpapers.add(c, r.body);
                    json(out, 200, f == null ? err("not an image, or the album is full")
                            : ok().put("id", f.getName().replace(".jpg", "")));
                } else {
                    photo(r, out);
                }
                return;
            case "/api/photo/replace":
                File rf = Wallpapers.replace(c, param(r, "id"), r.body);
                json(out, 200, rf == null ? err("photo not found, or not an image") : ok());
                return;
            case "/api/photo/original":
                json(out, 200, Wallpapers.setOriginal(c, param(r, "id"), r.body) ? ok() : err("photo not found"));
                return;
            case "/api/photo/show":
                Wallpapers.show(c, param(r, "id"));
                json(out, 200, ok());
                return;
            case "/api/photo/delete":
                json(out, 200, Wallpapers.delete(c, param(r, "id")) ? ok() : err("not found"));
                return;
            case "/api/config/list":
                json(out, 200, configList());
                return;
            case "/api/config/download":
                configDownload(r, out);
                return;
            case "/api/config/create":
                File cf = SetupManager.exportConfig(c);
                json(out, 200, cf == null ? err("export failed") : ok().put("name", cf.getName()));
                return;
            case "/api/config/rename":
                String rerr = SetupManager.renameConfigFile(c, param(r, "old"), param(r, "new"));
                json(out, 200, rerr == null ? ok() : err(rerr));
                return;
            case "/api/config/delete":
                json(out, 200, SetupManager.deleteConfigFile(c, param(r, "name")) ? ok() : err("not found"));
                return;
            case "/api/config/upload":
                json(out, 200, configUpload(r));
                return;
            case "/api/wizard/status":
                json(out, 200, wizardStatus());
                return;
            case "/api/wizard/backup":
                json(out, 200, ok().put("path", setup.backup()));
                return;
            case "/api/wizard/debloat":
                json(out, 200, ok().put("result", setup.debloat(shell, jsonStrings(r, "pkgs"), "true".equals(param(r, "stopFirst")))));
                return;
            case "/api/wizard/restore":
                json(out, 200, ok().put("result", setup.restore(shell)));
                return;
            case "/api/wizard/restore-one":
                json(out, 200, ok().put("result", setup.restoreOne(shell, param(r, "pkg"))));
                return;
            case "/api/wizard/sethome":
                json(out, 200, ok().put("result", setup.setHome(shell, param(r, "pkg"))));
                return;
            case "/api/wizard/rename":
                setup.renameProfile(jsonInt(r, "idx"), param(r, "name"));
                json(out, 200, ok());
                return;
            case "/api/wizard/add-profile":
                json(out, 200, ok().put("idx", setup.addProfile(param(r, "name"), jsonBool(r, "kid"))));
                return;
            case "/api/wizard/delete-profile":
                json(out, 200, ok().put("deleted", setup.deleteProfile(jsonInt(r, "idx"))));
                return;
            case "/api/wizard/weather":
                json(out, 200, ok().put("place", String.valueOf(setup.setWeatherFromText(param(r, "location")))));
                return;
            case "/api/wizard/weather-detect":
                json(out, 200, ok().put("place", String.valueOf(setup.detectWeatherFromIp())));
                return;
            case "/api/wizard/dock":
                setup.saveDock(jsonInt(r, "idx"), jsonStrings(r, "pkgs"));
                json(out, 200, ok());
                return;
            case "/api/wizard/hidden":
                setup.saveHidden(jsonInt(r, "idx"), new HashSet<>(jsonStrings(r, "pkgs")));
                json(out, 200, ok());
                return;
            default:
                send(out, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8), null);
        }
    }

    private static String param(Req r, String name) {
        String v = r.query.get(name);
        if (v == null && r.body.length > 0 && r.body.length < 4096) {
            try {
                JSONObject o = new JSONObject(new String(r.body, StandardCharsets.UTF_8));
                v = o.optString(name, null);
            } catch (Exception ignored) {
            }
        }
        return v == null ? "" : v.trim();
    }

    // ---------------------------------------------------------------- configurations (26.1.3)
    // No caching, no polling, no background work: every call lists the
    // TV's configs folder fresh, and the phone page only calls these on
    // open and after an action. Download streams the file in chunks,
    // never as one held byte array.

    private JSONObject configList() throws Exception {
        JSONObject o = ok();
        JSONArray files = new JSONArray();
        for (File f : SetupManager.configFiles(c)) {
            files.put(new JSONObject().put("name", f.getName()).put("size", f.length()).put("modified", f.lastModified()));
        }
        o.put("files", files);
        return o;
    }

    private void configDownload(Req r, OutputStream out) throws Exception {
        String clean = SetupManager.sanitizeConfigName(param(r, "name"));
        if (clean == null) {
            json(out, 200, err("bad name"));
            return;
        }
        File f = new File(SetupManager.configsDir(c), clean);
        if (!f.isFile()) {
            send(out, 404, "text/plain", new byte[0], null);
            return;
        }
        String head = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Disposition: attachment; filename=\"" + clean + "\"\r\n"
                + "Content-Length: " + f.length() + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        out.flush();
    }

    /** Uploads a config file into the TV's configs folder. The phone page
     *  sends the file as a raw JSON body (the same raw-body pattern as
     *  the photo endpoints); a multipart form body is also accepted, in
     *  case a browser form posts it that way. The file is validated
     *  before it is kept, never applied on upload, and never written
     *  outside the configs folder. Oversized, non-JSON, and invalid
     *  config files are refused and nothing is written. */
    private JSONObject configUpload(Req r) throws Exception {
        if (r.body.length > SetupManager.MAX_CONFIG_BYTES) return err("file too large");
        String text = configUploadText(r);
        if (text == null) return err("could not read upload");
        if (text.length() > SetupManager.MAX_CONFIG_BYTES) return err("file too large");
        String verr = SetupManager.validateConfigText(text);
        if (verr != null) return err("invalid config: " + verr);
        String wanted = SetupManager.sanitizeConfigName(param(r, "name"));
        File dir = SetupManager.configsDir(c);
        File f;
        if (wanted != null) {
            f = new File(dir, wanted);
            if (f.exists()) {
                String base = wanted.substring(0, wanted.length() - 5);
                f = new File(dir, base + "-" + System.currentTimeMillis() + ".json");
            }
        } else {
            String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(new java.util.Date());
            f = new File(dir, "config-upload-" + stamp + ".json");
            if (f.exists()) f = new File(dir, "config-upload-" + stamp + "-" + System.currentTimeMillis() + ".json");
        }
        try (java.io.FileWriter w = new java.io.FileWriter(f)) {
            w.write(text);
        } catch (Exception e) {
            return err("could not save upload");
        }
        return ok().put("name", f.getName());
    }

    /** Extracts the uploaded file text: a raw body as-is, or the file
     *  part of a multipart body. Returns null if neither parses. */
    private String configUploadText(Req r) {
        String ct = r.headers.getOrDefault("content-type", "");
        if (ct.toLowerCase(Locale.US).contains("multipart/form-data")) {
            try {
                int bi = ct.indexOf("boundary=");
                if (bi < 0) return null;
                String boundary = ct.substring(bi + 9).trim();
                if (boundary.startsWith("\"") && boundary.endsWith("\"") && boundary.length() > 1) {
                    boundary = boundary.substring(1, boundary.length() - 1);
                }
                String body = new String(r.body, StandardCharsets.ISO_8859_1);
                int hdrEnd = body.indexOf("\r\n\r\n");
                if (hdrEnd < 0) return null;
                int start = hdrEnd + 4;
                int end = body.indexOf("\r\n--" + boundary, start);
                if (end < 0) end = body.length();
                String part = body.substring(start, end);
                byte[] bytes = part.getBytes(StandardCharsets.ISO_8859_1);
                return new String(bytes, StandardCharsets.UTF_8);
            } catch (Exception ignored) {
                return null;
            }
        }
        try {
            return new String(r.body, StandardCharsets.UTF_8);
        } catch (Exception ignored) {
            return null;
        }
    }

    // ---------------------------------------------------------------- wizard

    private JSONObject wizardStatus() throws Exception {
        JSONObject o = ok();
        o.put("tvModel", android.os.Build.MODEL);
        o.put("weatherPlace", setup.weatherPlace());
        boolean ready = shell.ready();
        o.put("localAdbReady", ready);
        o.put("localAdbError", ready ? "" : String.valueOf(shell.lastError()));
        JSONArray profiles = new JSONArray();
        List<SetupManager.ProfileInfo> ps = setup.profiles();
        for (int i = 0; i < ps.size(); i++) {
            SetupManager.ProfileInfo p = ps.get(i);
            JSONArray dock = new JSONArray();
            for (String pkg : setup.dockFor(i)) dock.put(pkg);
            JSONArray hidden = new JSONArray();
            for (String pkg : setup.hiddenFor(i)) hidden.put(pkg);
            profiles.put(new JSONObject().put("idx", i).put("name", p.name).put("kid", p.kid).put("dock", dock).put("hidden", hidden));
        }
        o.put("profiles", profiles);
        JSONArray cands = new JSONArray();
        for (SetupManager.Candidate cand : setup.installedCandidates()) {
            cands.put(new JSONObject().put("label", cand.label).put("pkg", cand.pkg).put("onByDefault", cand.onByDefault));
        }
        o.put("candidates", cands);
        JSONArray homes = new JSONArray();
        for (Map<String, String> h : setup.homePackages()) {
            homes.put(new JSONObject().put("pkg", h.get("pkg")).put("label", h.get("label")));
        }
        o.put("homes", homes);
        JSONArray apps = new JSONArray();
        for (AppRepo.App a : setup.allAppsLabelsOnly()) {
            apps.put(new JSONObject().put("pkg", a.pkg).put("label", a.label));
        }
        o.put("apps", apps);
        JSONArray disabled = new JSONArray();
        for (SetupManager.Candidate cand : setup.disabledApps()) {
            disabled.put(new JSONObject().put("pkg", cand.pkg).put("label", cand.label));
        }
        o.put("disabled", disabled);
        JSONArray allPkgs = new JSONArray();
        for (SetupManager.Candidate cand : setup.enabledAllPackages()) {
            allPkgs.put(new JSONObject().put("pkg", cand.pkg).put("label", cand.label));
        }
        o.put("allPackages", allPkgs);
        return o;
    }

    private static List<String> jsonStrings(Req r, String name) {
        List<String> out = new ArrayList<>();
        if (r.body.length > 0) {
            try {
                JSONObject o = new JSONObject(new String(r.body, StandardCharsets.UTF_8));
                JSONArray a = o.optJSONArray(name);
                if (a != null) for (int i = 0; i < a.length(); i++) out.add(a.optString(i));
            } catch (Exception ignored) {
            }
        }
        if (out.isEmpty()) {
            String v = r.query.get(name);
            if (v != null && !v.isEmpty()) for (String s : v.split(",")) out.add(s.trim());
        }
        return out;
    }

    private static int jsonInt(Req r, String name) {
        try {
            if (r.body.length > 0) {
                JSONObject o = new JSONObject(new String(r.body, StandardCharsets.UTF_8));
                if (o.has(name)) return o.optInt(name, 0);
            }
        } catch (Exception ignored) {
        }
        try {
            return Integer.parseInt(r.query.getOrDefault(name, "0"));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static boolean jsonBool(Req r, String name) {
        try {
            if (r.body.length > 0) {
                JSONObject o = new JSONObject(new String(r.body, StandardCharsets.UTF_8));
                if (o.has(name)) return o.optBoolean(name, false);
            }
        } catch (Exception ignored) {
        }
        return "true".equalsIgnoreCase(r.query.getOrDefault(name, "false"));
    }

    // ---------------------------------------------------------------- pairing

    /** Tokens now expire after 180 days. Legacy tokens (no recorded
     *  time) are stamped on first use, so existing phones are not cut
     *  off immediately; expired tokens are dropped from the set. */
    private boolean authorised(Req r) {
        return authorised(r, true);
    }

    /** allowQuery=true for read-only endpoints; state-changing endpoints need the header. */
    private boolean authorised(Req r, boolean allowQuery) {
        String t = r.headers.get("x-token");
        if (t == null && allowQuery) t = r.query.get("t");
        if (t == null || t.isEmpty()) return false;
        Set<String> tokens = new HashSet<>(prefs.getStringSet("tokens", new HashSet<>()));
        if (!tokens.contains(t)) return false;
        long now = System.currentTimeMillis();
        Map<String, Long> times = tokenTimes();
        Long at = times.get(t);
        if (at == null) {
            times.put(t, now);
            prefs.edit().putString("token_times", tokenTimesString(times)).apply();
            return true;
        }
        if (now - at > 180L * 24 * 60 * 60 * 1000) {
            tokens.remove(t);
            times.remove(t);
            java.util.Map<String, String> names = tokenNames();
            names.remove(t);
            prefs.edit().putStringSet("tokens", tokens).putString("token_times", tokenTimesString(times)).putString("token_names", tokenNamesString(names)).apply();
            return false;
        }
        return true;
    }

    private Map<String, Long> tokenTimes() {
        Map<String, Long> out = new HashMap<>();
        for (String kv : prefs.getString("token_times", "").split(",")) {
            int e = kv.indexOf(':');
            if (e <= 0) continue;
            try { out.put(kv.substring(0, e), Long.parseLong(kv.substring(e + 1))); } catch (Exception ignored) {}
        }
        return out;
    }

    private Map<String, String> tokenNames() {
        Map<String, String> out = new HashMap<>();
        try {
            JSONObject o = new JSONObject(prefs.getString("token_names", "{}"));
            java.util.Iterator<String> keys = o.keys();
            while (keys.hasNext()) { String k = keys.next(); out.put(k, o.optString(k, "")); }
        } catch (Exception ignored) {}
        return out;
    }

    private static String tokenNamesString(Map<String, String> names) {
        try { return new JSONObject(names).toString(); } catch (Exception e) { return "{}"; }
    }

    private static String tokenTimesString(Map<String, Long> times) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Long> e : times.entrySet()) {
            if (sb.length() > 0) sb.append(',');
            sb.append(e.getKey()).append(':').append(e.getValue());
        }
        return sb.toString();
    }

    /** Revokes the calling phone's token, so "Unpair this phone" really cuts it off. */
    private synchronized void unpair(Req r) {
        String t = r.headers.get("x-token");
        if (t == null) t = r.query.get("t");
        Set<String> tokens = new HashSet<>(prefs.getStringSet("tokens", new HashSet<>()));
        if (tokens.remove(t)) {
            Map<String, String> names = tokenNames();
            names.remove(t);
            prefs.edit().putStringSet("tokens", tokens).putString("token_names", tokenNamesString(names)).apply();
        }
    }

    /** Rename the calling phone, so Unpair phones can show a name instead of Unknown. */
    private synchronized void renamePhone(Req r) {
        String t = r.headers.get("x-token");
        if (t == null) t = r.query.get("t");
        if (t == null || t.isEmpty()) return;
        String name = param(r, "name");
        if (name.length() > 40) name = name.substring(0, 40);
        Map<String, String> names = tokenNames();
        if (name.isEmpty()) names.remove(t); else names.put(t, name);
        prefs.edit().putString("token_names", tokenNamesString(names)).apply();
    }

    private synchronized JSONObject startPairing(Req r) throws Exception {
        long now = System.currentTimeMillis();
        Long refused = refusedUntil.get(r.ip);
        if (refused != null && now < refused) return err("Refused on the TV. Try again in a minute.");
        if (request != null && request.state == 0 && now < request.until) {
            if (request.ip.equals(r.ip)) return ok().put("id", request.id);   // same phone, same prompt
            return err("Another phone is asking right now. Try again in a minute.");
        }
        if (now - lastPromptAt < 10_000) return err("Wait a few seconds and try again.");
        if (!PairingPrompt.canShow(c)) {
            return err("The TV can't show the pairing prompt yet: allow \"Display over other apps\" for the launcher (see the README).");
        }
        Request q = new Request();
        q.id = randomHex(16);
        q.ip = r.ip;
        String rawName = param(r, "name");
        q.name = rawName.isEmpty() ? null : rawName.substring(0, Math.min(40, rawName.length()));
        q.until = now + 60_000;
        request = q;
        lastPromptAt = now;
        String device = (q.name != null ? q.name : deviceName(r.headers.getOrDefault("user-agent", ""))) + "  ·  " + r.ip;
        runOnMain(() -> {
            if (prompt == null) prompt = new PairingPrompt(c);
            prompt.show(device, allowed -> answer(q, allowed));
            // nobody answered in time: same as "Don't allow"
            main.postDelayed(() -> {
                if (q.state == 0 && prompt.isShowing()) prompt.dismiss(false);
            }, 60_000);
        });
        return ok().put("id", q.id);
    }

    private synchronized void answer(Request q, boolean allowed) {
        if (q.state != 0) return;
        if (!allowed) {
            q.state = 2;
            if (refusedUntil.size() > 256) refusedUntil.values().removeIf(t -> t < System.currentTimeMillis());
            refusedUntil.put(q.ip, System.currentTimeMillis() + 60_000);
            return;
        }
        q.token = randomHex(16);
        Set<String> tokens = new HashSet<>(prefs.getStringSet("tokens", new HashSet<>()));
        tokens.add(q.token);
        Map<String, Long> times = tokenTimes();
        times.put(q.token, System.currentTimeMillis());
        Map<String, String> names = tokenNames();
        if (q.name != null) names.put(q.token, q.name); else names.remove(q.token);
        prefs.edit().putStringSet("tokens", tokens).putString("token_times", tokenTimesString(times)).putString("token_names", tokenNamesString(names)).apply();
        q.state = 1;
        Toast.makeText(c, "Phone paired", Toast.LENGTH_SHORT).show();
    }

    /** The phone polls this with the id it got; only that phone (same IP) can collect the token. */
    private synchronized JSONObject pairStatus(String id, String ip) throws Exception {
        Request q = request;
        if (q == null || !q.id.equals(id) || !q.ip.equals(ip)) return err("No pairing request. Start again.");
        if (q.state == 1) {
            request = null;   // the token is handed out once
            return ok().put("token", q.token);
        }
        if (q.state == 2) return err("Refused on the TV.");
        if (System.currentTimeMillis() > q.until + 5_000) return err("Nobody answered on the TV. Start again.");
        return ok().put("waiting", true);
    }

    private static String deviceName(String ua) {
        if (ua.contains("iPhone")) return "iPhone";
        if (ua.contains("iPad")) return "iPad";
        if (ua.contains("Android")) return "Android phone";
        if (ua.contains("Macintosh")) return "Mac";
        if (ua.contains("Windows")) return "Windows PC";
        return "A device";
    }

    private String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        rnd.nextBytes(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format(Locale.US, "%02x", x));
        return sb.toString();
    }

    // ---------------------------------------------------------------- remote (trackpad, keyboard)

    /** Ready, or starts connecting in the background (the first time the TV asks to allow it). */
    private JSONObject remoteStatus() throws Exception {
        if (keys.isConnected()) return ok().put("ready", true).put("layout", keys.describe());
        if (!connecting) {
            connecting = true;
            Thread t = new Thread(() -> {
                keys.ready();
                connecting = false;
            }, "adb-connect");
            t.setDaemon(true);
            t.start();
        }
        String e = keys.lastError();
        return ok().put("ready", false)
                .put("message", e != null ? e : "Connecting… if the TV asks \"Allow USB debugging?\", tick Always allow and press OK");
    }

    // ---------------------------------------------------------------- actions

    private synchronized AppRepo.Result apps() {
        if (apps == null || System.currentTimeMillis() - appsAt > 60_000) {
            int idx = c.getSharedPreferences("home", Context.MODE_PRIVATE).getInt("profile", 0);
            apps = AppRepo.loadLabelsOnly(c, AppRepo.effectiveDock(c, idx), AppRepo.hiddenPkgs(c, idx), null);
            appsAt = System.currentTimeMillis();
            bannerPng.evictAll();
        }
        return apps;
    }

    private JSONObject state() throws Exception {
        JSONObject o = ok();
        // Which TV this page is talking to: the phone page used to say
        // "Living Room TV" on every TV. Model + the URL host identify it.
        o.put("tvModel", android.os.Build.MODEL);
        AppRepo.Result r = apps();
        JSONArray a = new JSONArray();
        for (AppRepo.App app : r.dock) a.put(new JSONObject().put("pkg", app.pkg).put("label", app.label).put("dock", true));
        for (AppRepo.App app : r.grid) a.put(new JSONObject().put("pkg", app.pkg).put("label", app.label));
        o.put("apps", a);
        JSONArray in = new JSONArray();
        for (InputsMenu.Item it : InputsMenu.list(c)) in.put(new JSONObject().put("label", it.label).put("connected", it.connected));
        o.put("inputs", in);
        JSONArray ph = new JSONArray();
        for (File f : Wallpapers.userPhotos(c)) ph.put(new JSONObject().put("id", f.getName().replace(".jpg", "")));
        o.put("photos", ph);
        o.put("maxPhotos", Wallpapers.MAX_PHOTOS);
        return o;
    }

    /** Matches a package name, or any part of an app's name ("netflix", "prime", "live tv"). */
    private AppRepo.App findApp(String q) {
        String needle = q.toLowerCase(Locale.US).replace(" ", "");
        if (needle.isEmpty()) return null;
        AppRepo.Result r = apps();
        AppRepo.App best = null;
        for (List<AppRepo.App> list : java.util.Arrays.asList(r.dock, r.grid)) {
            for (AppRepo.App a : list) {
                if (a.pkg.equalsIgnoreCase(q)) return a;
                String label = a.label.toLowerCase(Locale.US).replace(" ", "");
                if (label.equals(needle)) return a;
                if (best == null && (label.contains(needle) || a.pkg.toLowerCase(Locale.US).contains(needle))) best = a;
            }
        }
        return best;
    }

    private JSONObject open(String q) throws Exception {
        AppRepo.App a = findApp(q);
        if (a == null) return err("no app called " + q);
        Intent i = AppRepo.launchIntent(c.getPackageManager(), a);
        runOnMain(() -> c.startActivity(i));
        return ok().put("opened", a.label);
    }

    private JSONObject input(String q) throws Exception {
        String needle = q.toLowerCase(Locale.US).replace(" ", "");
        for (InputsMenu.Item it : InputsMenu.list(c)) {
            if (it.label.toLowerCase(Locale.US).replace(" ", "").equals(needle) && it.intent != null) {
                runOnMain(() -> c.startActivity(it.intent));
                return ok().put("opened", it.label);
            }
        }
        return err("no input called " + q);
    }

    /** Plays a YouTube link (watch, youtu.be, shorts) in the TV's YouTube app. */
    private JSONObject youtube(String url) throws Exception {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?:v=|youtu\\.be/|shorts/|embed/|live/)([A-Za-z0-9_-]{11})").matcher(url);
        if (!m.find()) return err("not a YouTube link");
        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=" + m.group(1)))
                .setPackage("com.google.android.youtube.tv").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        runOnMain(() -> c.startActivity(i));
        return ok();
    }

    private void photo(Req r, OutputStream out) throws Exception {
        String id = param(r, "id");
        File f = "1".equals(param(r, "orig")) ? Wallpapers.original(c, id) : Wallpapers.photo(c, id);
        if (f == null) {
            send(out, 404, "text/plain", new byte[0], null);
            return;
        }
        // Stream the file instead of loading it whole into memory, like configDownload.
        String head = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: image/jpeg\r\n"
                + "Content-Length: " + f.length() + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.US_ASCII));
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        out.flush();
    }

    private synchronized byte[] banner(String pkg) {
        byte[] cached = bannerPng.get(pkg);
        if (cached != null) return cached;
        android.graphics.Bitmap bmp = AppRepo.bannerFor(c, pkg);
        if (bmp == null) return null;
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.PNG, 100, bo);
        bmp.recycle();
        byte[] png = bo.toByteArray();
        bannerPng.put(pkg, png);
        return png;
    }

    // ---------------------------------------------------------------- helpers

    private void runOnMain(Runnable r) {
        main.post(() -> {
            try {
                r.run();
            } catch (Exception ignored) {
            }
        });
    }

    private byte[] asset(String name) throws Exception {
        try (InputStream in = c.getAssets().open(name)) {
            return readAll(in);
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return bo.toByteArray();
    }

    /** Home-screen icon for "Add to Home Screen" on the iPhone: a white TV on black. */
    private static byte[] icon() {
        int s = 180;
        Bitmap b = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(b);
        cv.drawColor(Color.BLACK);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.WHITE);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeWidth(10);
        cv.drawRoundRect(new RectF(34, 46, 146, 116), 14, 14, p);
        p.setStrokeCap(Paint.Cap.ROUND);
        cv.drawLine(70, 140, 110, 140, p);
        p.setStyle(Paint.Style.FILL);
        p.setColor(0xFFFF3B30);
        cv.drawCircle(90, 81, 12, p);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.PNG, 100, bo);
        return bo.toByteArray();
    }
}
