package com.stevi2k.atvhome;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/**
 * Keeps the phone control page running while other apps are on screen. A foreground service, so
 * Android doesn't kill the launcher process to free memory while you watch something.
 */
public class PhoneService extends Service {

    private PhoneServer server;

    // Performance overlay: a small, non-touchable HUD in the top-right corner,
    // shown over Home and over other apps while the toggle is on. It lives in
    // this already-foreground service so no second service or notification is
    // needed, and it restarts with Home after a reboot or an update.
    private android.view.WindowManager wm;
    private android.widget.LinearLayout overlayView;
    private android.widget.LinearLayout liveRow;
    private android.view.View liveBlock;
    private android.widget.TextView liveText;
    private android.widget.TextView statsText;
    private final android.os.Handler overlayHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private long prevCpuTotal, prevCpuIdle;
    private boolean prevCpuSet;

    // LIVE indicator: while someone watches this TV through the Home Assistant
    // eye feed, the same overlay pill gains a "LIVE mm:ss" row: timer text
    // ticking once a second, plus a tiny color-cycling block redrawn ~12x/s.
    // That block is the point: screenrecord only emits frames when pixels
    // change, so a static paused screen starves go2rtc (slow start, replay
    // loop). A 12 dp block changing color keeps real frames flowing at ~12 fps
    // for near-zero cost, no full-screen redraw.
    // HA heartbeats /api/live?state=on every 10 s; 15 s without one (or an
    // explicit state=off) ends it. Static so PhoneServer can signal without
    // binding; all view work is posted to the main thread.
    private static volatile PhoneService instance;
    private static volatile long liveStartAt;   // elapsedRealtime of first heartbeat
    private static volatile long liveUntil;     // elapsedRealtime deadline, 0 = off
    private static final long LIVE_TIMEOUT_MS = 15_000;

    static void liveHeartbeat(boolean on) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (on) {
            if (now >= liveUntil) liveStartAt = now;  // fresh session: timer from zero
            liveUntil = now + LIVE_TIMEOUT_MS;
        } else {
            liveUntil = 0;
        }
        PhoneService svc = instance;
        if (svc != null) svc.overlayHandler.post(svc::refreshOverlay);
    }

    private boolean liveActive() {
        return android.os.SystemClock.elapsedRealtime() < liveUntil;
    }

    private boolean statsOn() {
        return getSharedPreferences("home", MODE_PRIVATE).getBoolean("performance_overlay", false);
    }

    /** Show the pill if stats or LIVE want it, hide it if neither does. Main thread only. */
    private void refreshOverlay() {
        if (statsOn() || liveActive()) {
            showOverlay();
            updateOverlay();
            if (liveActive()) startFastBlock(); else stopFastBlock();
        } else {
            hideOverlay();
        }
    }

    /** Sync row visibility + texts with current stats/LIVE state. Main thread only. */
    private void updateOverlay() {
        if (overlayView == null) return;
        boolean live = liveActive(), stats = statsOn();
        liveRow.setVisibility(live ? android.view.View.VISIBLE : android.view.View.GONE);
        if (live) {
            long secs = (android.os.SystemClock.elapsedRealtime() - liveStartAt) / 1000;
            liveText.setText(String.format(java.util.Locale.US,
                    "LIVE %02d:%02d", secs / 60, secs % 60));
        }
        statsText.setVisibility(stats ? android.view.View.VISIBLE : android.view.View.GONE);
        if (stats) statsText.setText(statsLine());
    }

    // Fast block: cycle a tiny view's background ~12x/s, LIVE only. setBackgroundColor
    // invalidates just that 12 dp view, so the compositor damage region stays tiny.
    private static final int[] BLOCK_COLORS = {
            0xFFFF3B30, 0xFFFF9500, 0xFFFFCC00, 0xFF34C759,
            0xFF00C7BE, 0xFF007AFF, 0xFFAF52DE, 0xFFFF2D55 };
    private int blockStep;
    private boolean fastRunning;

    private final Runnable fastBlock = new Runnable() {
        @Override
        public void run() {
            if (!liveActive() || liveBlock == null) { fastRunning = false; refreshOverlay(); return; }
            liveBlock.setBackgroundColor(BLOCK_COLORS[blockStep++ % BLOCK_COLORS.length]);
            overlayHandler.postDelayed(this, 83);   // ~12 fps
        }
    };

    private void startFastBlock() {
        if (fastRunning || liveBlock == null) return;
        fastRunning = true;
        overlayHandler.post(fastBlock);
    }

    private void stopFastBlock() {
        fastRunning = false;
        overlayHandler.removeCallbacks(fastBlock);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("phone", "Phone control", NotificationManager.IMPORTANCE_MIN));
        Notification n = new Notification.Builder(this, "phone")
                .setSmallIcon(android.R.drawable.stat_sys_phone_call)
                .setContentTitle("Phone control is on")
                .build();
        startForeground(1, n);
        instance = this;
        server = new PhoneServer(this);
        server.start();
        refreshOverlay();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ("overlay_on".equals(intent.getAction())
                || "overlay_off".equals(intent.getAction()))) refreshOverlay();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        hideOverlay();
        if (server != null) server.stop();
        super.onDestroy();
    }

    private void showOverlay() {
        if (!android.provider.Settings.canDrawOverlays(this)) return;
        if (overlayView != null) return;
        wm = (android.view.WindowManager) getSystemService(WINDOW_SERVICE);
        overlayView = new android.widget.LinearLayout(this);
        overlayView.setOrientation(android.widget.LinearLayout.VERTICAL);
        overlayView.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
        overlayView.setBackground(Ui.rounded(0xCC000000, Ui.dp(this, 12), Ui.dp(this, 1), 0x66FFFFFF));
        overlayView.setPadding(Ui.dp(this, 10), Ui.dp(this, 6), Ui.dp(this, 10), Ui.dp(this, 6));

        liveRow = new android.widget.LinearLayout(this);
        liveRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        liveRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        liveBlock = new android.view.View(this);
        int blockPx = Ui.dp(this, 12);
        android.widget.LinearLayout.LayoutParams blockLp =
                new android.widget.LinearLayout.LayoutParams(blockPx, blockPx);
        blockLp.rightMargin = Ui.dp(this, 8);
        liveBlock.setLayoutParams(blockLp);
        liveBlock.setBackgroundColor(BLOCK_COLORS[0]);
        liveText = Ui.text(this, 500, 14, 0xFFFFFFFF);
        liveRow.addView(liveBlock);
        liveRow.addView(liveText);
        overlayView.addView(liveRow);

        statsText = Ui.text(this, 500, 14, 0xFFFFFFFF);
        statsText.setGravity(android.view.Gravity.CENTER);
        overlayView.addView(statsText);
        updateOverlay();
        android.view.WindowManager.LayoutParams lp = new android.view.WindowManager.LayoutParams(
                android.view.WindowManager.LayoutParams.WRAP_CONTENT,
                android.view.WindowManager.LayoutParams.WRAP_CONTENT,
                android.os.Build.VERSION.SDK_INT >= 26
                        ? android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                        : android.view.WindowManager.LayoutParams.TYPE_SYSTEM_ALERT,
                android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                android.graphics.PixelFormat.TRANSLUCENT);
        lp.gravity = android.view.Gravity.TOP | android.view.Gravity.END;
        lp.x = Ui.dp(this, 16);
        lp.y = Ui.dp(this, 16);
        try { wm.addView(overlayView, lp); } catch (Exception e) { overlayView = null; return; }
        overlayHandler.post(overlayTick);
        if (liveActive()) startFastBlock();
    }

    private void hideOverlay() {
        stopFastBlock();
        overlayHandler.removeCallbacks(overlayTick);
        if (overlayView != null && wm != null) {
            try { wm.removeView(overlayView); } catch (Exception ignored) {}
        }
        overlayView = null;
        liveRow = null;
        liveBlock = null;
        liveText = null;
        statsText = null;
    }

    private final Runnable overlayTick = new Runnable() {
        @Override
        public void run() {
            // Heartbeat lapsed and stats off: pill goes away on its own.
            if (!statsOn() && !liveActive()) { hideOverlay(); return; }
            updateOverlay();
            if (liveActive()) startFastBlock(); else stopFastBlock();
            overlayHandler.postDelayed(this, 1000);
        }
    };

    /** "CPU 23%  RAM 1.2/2.0 GB": CPU from /proc/stat deltas, RAM from ActivityManager. */
    private String statsLine() {
        int cpu = cpuPercent();
        android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
        android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        double totalGb = mi.totalMem / 1073741824.0;
        double usedGb = (mi.totalMem - mi.availMem) / 1073741824.0;
        return "CPU " + cpu + "%  RAM "
                + String.format(java.util.Locale.US, "%.1f/%.1f GB", usedGb, totalGb);
    }

    private int cpuPercent() {
        try {
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader("/proc/stat"));
            String line = r.readLine();
            r.close();
            if (line == null || !line.startsWith("cpu ")) return 0;
            String[] p = line.trim().split("\\s+");
            long idle = Long.parseLong(p[4]) + Long.parseLong(p[5]);
            long total = 0;
            for (int i = 1; i < p.length; i++) total += Long.parseLong(p[i]);
            if (!prevCpuSet) { prevCpuTotal = total; prevCpuIdle = idle; prevCpuSet = true; return 0; }
            long dTotal = total - prevCpuTotal, dIdle = idle - prevCpuIdle;
            prevCpuTotal = total; prevCpuIdle = idle;
            if (dTotal <= 0) return 0;
            return (int) ((dTotal - dIdle) * 100 / dTotal);
        } catch (Exception e) { return 0; }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
