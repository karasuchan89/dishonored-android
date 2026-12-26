package ch.plum.dishonoredrecomp;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.util.Log;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Locale;

/**
 * Host activity for Dishonored (PC DX9, Unreal Engine 3) on Android arm64-v8a.
 * Renders D3D9 -> DXVK Native -> Vulkan into a fullscreen SurfaceView, routes physical/BT
 * controllers and the optional on-screen TouchPad to XInput slot 0, and manages SAF import,
 * custom Vulkan drivers, accessible saves, and GitHub log export.
 */
public class MainActivity extends Activity implements SurfaceHolder.Callback {
    static final String TAG = "DishonoredRecomp";
    static { System.loadLibrary("dishonoredrecomp"); }

    static native void nativeStart(String exePath, String gameDir, String userDir, String tempDir);
    static native String nativeStatus();
    static native String nativeLogTail();
    static native void nativeSetSurface(Surface surface);
    static native int nativePresentCount();
    static native void nativePad(int index, boolean connected, int buttons, int lt, int rt, int lx, int ly, int rx, int ry);
    static native void nativeKey(int vk, boolean down);
    static native void nativeMouse(float nx, float ny, int buttons, int wheel);
    static native void nativeSetMaxFps(int fps);
    static native void nativeSetEnv(String key, String value);
    static native void nativePause(boolean paused);
    static native boolean nativeIsLazyJit();
    static native long[] nativeJitStats();
    static native int nativeClearJitCache(String dir);
    static native String nativeVulkanDriverSummary();

    private TextView status, log;
    private SurfaceView gameView;
    Surface surfaceHolderSurface() { return gameView != null ? gameView.getHolder().getSurface() : null; }
    private View overlay;
    private TextView fpsView;
    private int fpsLastCount;
    private long fpsLastMs;
    private final Runnable fpsTick = new Runnable() {
        @Override public void run() {
            int count = nativePresentCount();
            long now = android.os.SystemClock.elapsedRealtime();
            if (count > 0 && now > fpsLastMs)
                fpsView.setText(String.format(Locale.US, "%d FPS", Math.round((count - fpsLastCount) * 1000.0 / (now - fpsLastMs)))
                        + (touchPad == null || "off".equals(Launcher.get(prefs, "gyro")) ? ""
                        : gyroRegistered ? String.format(Locale.US, "\ngyro %.2f %.2f > %s", lastGx, lastGy, touchPad.getGyroDebug())
                        : "\ngyro not active"));
            fpsLastCount = count;
            fpsLastMs = now;
            ui.postDelayed(this, 1000);
        }
    };
    private Launcher launcher;
    private SharedPreferences prefs;
    private CustomDriverManager customDrivers;
    private volatile GameImporter importer;
    static final int REQ_TREE = 11, REQ_ZIP = 12, REQ_DRIVER = 15, REQ_EXPORT_LOG = 16, REQ_BACKUP = 17, REQ_RESTORE = 18;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private static boolean started;
    private boolean surfaceReady, startPending, overlayPinned, resumed;
    private int surfaceW = 1280, surfaceH = 720;

    private float touchX, touchY;
    private boolean touchDown, touchUpPending;
    private long touchDownAt;
    private final Runnable touchRelease = () -> { touchDown = false; touchUpPending = false; nativeMouse(touchX, touchY, 0, 0); };
    private final Runnable touchPress = () -> {
        touchDown = true; touchDownAt = SystemClock.uptimeMillis();
        nativeMouse(touchX, touchY, 1, 0);
        if (touchUpPending) ui.postDelayed(touchRelease, 70);
    };

    private final int[] touchState = new int[8];
    private final android.util.SparseArray<int[]> physPads = new android.util.SparseArray<>();
    private final android.util.SparseArray<int[]> physDigTrig = new android.util.SparseArray<>();
    private boolean touchOverlayOverride;
    private boolean touchOverlayUserState;
    private TouchPad touchPad;
    private TextSink textSink;
    private TextView kbdButton, padToggleButton, editButton, profButton;
    private android.hardware.SensorManager sensors;
    private boolean gyroRegistered;
    private float lastGx, lastGy;
    private final android.hardware.SensorEventListener gyroListener = new android.hardware.SensorEventListener() {
        @Override public void onSensorChanged(android.hardware.SensorEvent ev) {
            if (touchPad == null || ev.values.length < 2) return;
            float gx = ev.values[0], gy = ev.values[1];
            lastGx = gx; lastGy = gy;
            @SuppressWarnings("deprecation") int rot = getWindowManager().getDefaultDisplay().getRotation();
            if (rot == Surface.ROTATION_270) touchPad.setGyro(gx, gy);
            else touchPad.setGyro(-gx, -gy);
        }
        @Override public void onAccuracyChanged(android.hardware.Sensor s, int a) { }
    };
    private LinearLayout editPanel;
    private SeekBar sizeBar, alphaBar;
    private TextView sizeLabel, alphaLabel, resetBtn, doneBtn, toggleBtn;
    private boolean toggleOn;
    private boolean editing;
    private static MainActivity current;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("launcher", MODE_PRIVATE);
        S.apply(this, Launcher.get(prefs, "lang"));
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        FrameLayout frame = new FrameLayout(this);
        SurfaceView sv = new SurfaceView(this);
        gameView = sv;
        sv.getHolder().addCallback(this);
        sv.setOnTouchListener((v, e) -> {
            if (!started || v.getWidth() <= 0 || v.getHeight() <= 0) return false;
            float nx = e.getX() / v.getWidth(), ny = e.getY() / v.getHeight();
            boolean mouse = (e.getSource() & InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE;
            int act = e.getActionMasked();
            if (mouse) {
                int bs = e.getButtonState();
                int buttons = ((bs & MotionEvent.BUTTON_PRIMARY) != 0 ? 1 : 0)
                        | ((bs & MotionEvent.BUTTON_SECONDARY) != 0 ? 2 : 0)
                        | ((bs & MotionEvent.BUTTON_TERTIARY) != 0 ? 4 : 0);
                nativeMouse(nx, ny, buttons, 0);
                return true;
            }
            touchX = nx; touchY = ny;
            if (act == MotionEvent.ACTION_DOWN) {
                ui.removeCallbacks(touchPress); ui.removeCallbacks(touchRelease);
                touchDown = false; touchUpPending = false;
                nativeMouse(nx, ny, 0, 0);
                ui.postDelayed(touchPress, 70);
            } else if (act == MotionEvent.ACTION_MOVE) {
                nativeMouse(nx, ny, touchDown ? 1 : 0, 0);
            } else if (act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL) {
                if (touchDown && SystemClock.uptimeMillis() - touchDownAt >= 70) nativeMouse(nx, ny, 0, 0);
                else { touchUpPending = true; if (touchDown) ui.postDelayed(touchRelease, 70); }
            }
            return true;
        });
        sv.setOnGenericMotionListener((v, e) -> {
            if (!started || (e.getSource() & InputDevice.SOURCE_MOUSE) != InputDevice.SOURCE_MOUSE || v.getWidth() <= 0) return false;
            float nx = e.getX() / v.getWidth(), ny = e.getY() / v.getHeight();
            int act = e.getActionMasked();
            if (act == MotionEvent.ACTION_HOVER_MOVE || act == MotionEvent.ACTION_HOVER_ENTER) { nativeMouse(nx, ny, 0, 0); return true; }
            if (act == MotionEvent.ACTION_SCROLL) {
                int w = Math.round(e.getAxisValue(MotionEvent.AXIS_VSCROLL));
                if (w != 0) nativeMouse(nx, ny, 0, w);
                return true;
            }
            return false;
        });
        frame.addView(sv, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        touchPad = new TouchPad(this, new TouchPad.Listener() {
            @Override public void onPad(int buttons, int lt, int rt, int lx, int ly, int rx, int ry) {
                touchState[0] = buttons; touchState[1] = 0; touchState[2] = lt; touchState[3] = rt;
                touchState[4] = lx; touchState[5] = ly; touchState[6] = rx; touchState[7] = ry;
                sendMergedPad();
            }
            @Override public void onTap(float nx, float ny) {
                if (!started) return;
                ui.removeCallbacks(touchPress); ui.removeCallbacks(touchRelease);
                touchX = nx; touchY = ny;
                touchDown = false; touchUpPending = true;
                nativeMouse(nx, ny, 0, 0);
                ui.postDelayed(touchPress, 55);
            }
        });
        touchPad.loadLayout(prefs);
        touchPad.setVisibility(View.GONE);
        frame.addView(touchPad, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        textSink = new TextSink(this, MainActivity::nativeKey);
        frame.addView(textSink, new FrameLayout.LayoutParams(1, 1));
        LinearLayout topTools = new LinearLayout(this);
        topTools.setOrientation(LinearLayout.HORIZONTAL);
        padToggleButton = new TextView(this);
        padToggleButton.setText("\uD83C\uDFAE");
        padToggleButton.setTextSize(20);
        padToggleButton.setTextColor(Color.argb(175, 255, 255, 255));
        padToggleButton.setPadding(22, 12, 16, 12);
        padToggleButton.setOnClickListener(v -> {
            touchOverlayOverride = true;
            touchOverlayUserState = touchPad.getVisibility() != View.VISIBLE;
            updateTouchPad();
        });
        padToggleButton.setVisibility(View.GONE);
        topTools.addView(padToggleButton);
        profButton = new TextView(this);
        profButton.setText("P" + touchPad.getProfile());
        profButton.setTextSize(15);
        profButton.setTextColor(Color.argb(170, 255, 255, 255));
        profButton.setPadding(16, 12, 16, 12);
        profButton.setOnClickListener(v -> {
            int n = touchPad.getProfile() % 3 + 1;
            touchPad.selectProfile(prefs, n);
            profButton.setText("P" + n);
            if (editing) {
                sizeBar.setEnabled(false);
                toggleOn = false; toggleBtn.setEnabled(false); toggleBtn.setAlpha(0.45f); showToggle();
                alphaBar.setProgress(Math.round((touchPad.getOpacityPct() - 20) / 0.8f));
            }
        });
        profButton.setVisibility(View.GONE);
        topTools.addView(profButton);
        editButton = new TextView(this);
        editButton.setText("\u270E");
        editButton.setTextSize(22);
        editButton.setTextColor(Color.argb(170, 255, 255, 255));
        editButton.setPadding(16, 12, 16, 12);
        editButton.setOnClickListener(v -> setEditMode(!editing));
        editButton.setVisibility(View.GONE);
        topTools.addView(editButton);
        kbdButton = new TextView(this);
        kbdButton.setText("\u2328");
        kbdButton.setTextSize(22);
        kbdButton.setTextColor(Color.argb(170, 255, 255, 255));
        kbdButton.setPadding(16, 12, 26, 12);
        kbdButton.setOnClickListener(v -> textSink.toggle());
        kbdButton.setVisibility(View.GONE);
        topTools.addView(kbdButton);
        frame.addView(topTools, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END));

        buildEditPanel(frame);

        fpsView = new TextView(this);
        fpsView.setTextSize(14);
        fpsView.setTextColor(Color.rgb(120, 255, 120));
        fpsView.setShadowLayer(4f, 1f, 1f, Color.BLACK);
        fpsView.setPadding(48, 16, 16, 8);
        fpsView.setVisibility(View.GONE);
        frame.addView(fpsView, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START));

        current = this;
        ((android.hardware.input.InputManager) getSystemService(INPUT_SERVICE)).registerInputDeviceListener(
                new android.hardware.input.InputManager.InputDeviceListener() {
                    @Override public void onInputDeviceAdded(int id) {
                        if (isGamepad(InputDevice.getDevice(id))) {
                            updateTouchPad();
                            if (started) sendMergedPad();
                        }
                    }
                    @Override public void onInputDeviceRemoved(int id) {
                        physPads.remove(id);
                        physDigTrig.remove(id);
                        updateTouchPad();
                        if (started) sendMergedPad();
                    }
                    @Override public void onInputDeviceChanged(int id) { }
                }, ui);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(6, 8, 12));
        root.setPadding(48, 36, 48, 24);
        TextView title = new TextView(this);
        title.setText("DISHONORED · RECOMP");
        title.setTypeface(Typeface.create(Typeface.SERIF, Typeface.BOLD));
        title.setTextColor(Launcher.ACCENT);
        title.setTextSize(22);
        root.addView(title);
        status = new TextView(this);
        status.setTextColor(Color.rgb(200, 206, 216));
        status.setTextSize(15);
        status.setPadding(0, 12, 0, 12);
        root.addView(status);
        ScrollView scroll = new ScrollView(this);
        log = new TextView(this);
        log.setTextColor(Color.rgb(170, 220, 170));
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextSize(11);
        scroll.addView(log);
        root.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        overlay = root;
        overlay.setVisibility(started ? View.VISIBLE : View.GONE);
        frame.addView(root, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
        if (pm != null) {
            pm.addThermalStatusListener(getMainExecutor(), this::onThermal);
            onThermal(pm.getCurrentThermalStatus());
        }
        customDrivers = new CustomDriverManager(this, prefs);
        launcher = new Launcher(this, prefs, new Launcher.Actions() {
            @Override public void play() { startGame(); }
            @Override public void importFolder() { pickFolder(); }
            @Override public void importZip() { pickZip(); }
            @Override public void cancelImport() { GameImporter im = importer; if (im != null) im.cancel(); }
            @Override public void onLanguageChanged(String lang) {
                S.apply(MainActivity.this, lang);
                touchPad.refreshLabels();
                launcher.refreshTexts();
                refreshLauncher();
            }
            @Override public void clearJitCache() {
                File dir = new File(userDir(), "jit-cache");
                int n = nativeClearJitCache(dir.getAbsolutePath());
                launcher.setStatusNotice(S.f(R.string.jit_cleared, n));
            }
            @Override public String jitCacheInfo() {
                File dir = new File(userDir(), "jit-cache");
                long bytes = dir.isDirectory() ? dirSize(dir) : 0;
                return bytes > 0 ? String.format(Locale.US, "%.1f MB", bytes / 1e6) : "";
            }
            @Override public void importCustomDriver() { pickCustomDriver(); }
            @Override public void removeCustomDriver() {
                customDrivers.remove();
                launcher.setStatusNotice(S.t(R.string.drv_removed));
            }
            @Override public String customDriverName() { return customDrivers.getName(); }
            @Override public void copyLog() {
                String tail = buildDiagnosticHeader() + LogExporter.readFilteredTail(new File(userDir(), "dishonoredrecomp.log"), 100);
                android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("DishonoredRecomp log", tail));
                launcher.setStatusNotice(S.t(R.string.log_copied));
            }
            @Override public void exportLog() { pickExportLog(); }
            @Override public void backupSaves() {
                Intent bi = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                bi.addCategory(Intent.CATEGORY_OPENABLE);
                bi.setType("application/zip");
                bi.putExtra(Intent.EXTRA_TITLE, "dishonored-saves.zip");
                try { startActivityForResult(bi, REQ_BACKUP); } catch (Exception e) { launcher.setStatusNotice(S.f(R.string.no_picker, e.getMessage())); }
            }
            @Override public void restoreSaves() {
                Intent ri = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                ri.addCategory(Intent.CATEGORY_OPENABLE);
                ri.setType("*/*");
                try { startActivityForResult(ri, REQ_RESTORE); } catch (Exception e) { launcher.setStatusNotice(S.f(R.string.no_picker, e.getMessage())); }
            }
            @Override public void quit() { finishAndRemoveTask(); android.os.Process.killProcess(android.os.Process.myPid()); }
        });
        frame.addView(launcher.root, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        launcher.root.setVisibility(started ? View.GONE : View.VISIBLE);
        setContentView(frame);
        immersive();
        refreshLauncher();

        if (getIntent().getBooleanExtra("unlock", false)) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
            android.app.KeyguardManager km = (android.app.KeyguardManager) getSystemService(KEYGUARD_SERVICE);
            if (km != null) km.requestDismissKeyguard(this, null);
        }
        String envs = getIntent().getStringExtra("env");
        if (envs != null) for (String kv : envs.split(";")) {
            int eq = kv.indexOf('=');
            if (eq > 0) nativeSetEnv(kv.substring(0, eq).trim(), kv.substring(eq + 1).trim());
        }
        String dxvkConf = getIntent().getStringExtra("dxvk_conf");
        if (dxvkConf != null) {
            try {
                File user = userDir();
                user.mkdirs();
                File conf = new File(user, "dxvk.conf");
                try (FileOutputStream fo = new FileOutputStream(conf)) { fo.write(dxvkConf.replace(';', '\n').getBytes("UTF-8")); }
                nativeSetEnv("DXVK_CONFIG_FILE", conf.getAbsolutePath());
            } catch (Exception e) { Log.e(TAG, "dxvk_conf", e); }
        }
        boolean autostart = getIntent().getBooleanExtra("autostart", false);
        overlayPinned = getIntent().getBooleanExtra("show_log", false) || "1".equals(Launcher.get(prefs, "log"));
        String zipPath = getIntent().getStringExtra("import_zip");
        if (zipPath != null) {
            File zf = new File(zipPath);
            launcher.importStarted();
            GameImporter im = new GameImporter(getContentResolver(), gameDir(),
                    (file, done, total, bps) -> ui.post(() -> launcher.importProgress(file, done, total, bps)));
            importer = im;
            new Thread(() -> {
                GameImporter.Result r = im.importZip(Uri.fromFile(zf), zf.length());
                importer = null;
                ui.post(() -> { launcher.importFinished(r.ok, r.message); if (r.ok) refreshLauncher(); });
            }, "import").start();
        } else if (autostart && gameReady()) startGame();
        poll();
    }

    void immersive() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }
    @Override public void onWindowFocusChanged(boolean f) { super.onWindowFocusChanged(f); if (f) immersive(); }

    @Override public void surfaceCreated(SurfaceHolder h) { }
    int targetFps() {
        String envs = getIntent().getStringExtra("env");
        if (envs != null) for (String kv : envs.split(";")) if (kv.trim().startsWith("TM_MAX_FPS=")) {
            try { return Integer.parseInt(kv.trim().substring(11).trim()); } catch (Exception ignored) { }
        }
        try { return Integer.parseInt(Launcher.get(prefs, "fps")); } catch (Exception e) { return 60; }
    }

    private int thermalCapFps;
    void onThermal(int status) {
        int cap = status >= android.os.PowerManager.THERMAL_STATUS_MODERATE && targetFps() > 60 ? 60 : 0;
        if (cap == thermalCapFps) return;
        thermalCapFps = cap;
        if (started) {
            // Restore the selected limit when the device cools down; 0 means unlimited natively.
            nativeSetMaxFps(cap > 0 ? Math.min(targetFps(), cap) : targetFps());
            requestRefreshRate(surfaceHolderSurface());
        }
    }

    void requestRefreshRate(Surface surface) {
        int fps = targetFps();
        if (fps <= 0) fps = 60;
        if (thermalCapFps > 0) fps = Math.min(fps, thermalCapFps);
        try {
            android.view.Display d = getWindowManager().getDefaultDisplay();
            android.view.Display.Mode cur = d.getMode(), best = null;
            for (android.view.Display.Mode m : d.getSupportedModes()) {
                if (m.getPhysicalWidth() != cur.getPhysicalWidth() || m.getPhysicalHeight() != cur.getPhysicalHeight()) continue;
                float r = m.getRefreshRate();
                if (r + 1f < fps) continue;
                if (best == null || r < best.getRefreshRate()) best = m;
            }
            if (best != null) {
                WindowManager.LayoutParams lp = getWindow().getAttributes();
                if (lp.preferredDisplayModeId != best.getModeId()) {
                    lp.preferredDisplayModeId = best.getModeId();
                    getWindow().setAttributes(lp);
                }
            }
            if (surface != null && android.os.Build.VERSION.SDK_INT >= 30)
                surface.setFrameRate((float) fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE);
        } catch (Exception e) { Log.w(TAG, "refresh rate", e); }
    }

    @Override public void surfaceChanged(SurfaceHolder h, int fmt, int w, int ht) {
        if (w > 0 && ht > 0) { surfaceW = w; surfaceH = ht; }
        if (started) requestRefreshRate(h.getSurface());
        Log.i(TAG, "surfaceChanged " + w + "x" + ht);
        nativeSetSurface(h.getSurface());
        surfaceReady = true;
        if (startPending) { startPending = false; startGame(); }
        if (started && resumed) nativePause(false);
    }
    @Override public void surfaceDestroyed(SurfaceHolder h) {
        surfaceReady = false;
        if (started && getIntent().getBooleanExtra("exit_on_background", false)) {
            android.os.Process.killProcess(android.os.Process.myPid());
        }
        if (started) nativePause(true);
        nativeSetSurface(null);
    }
    @Override protected void onPause() {
        resumed = false;
        applyInputSettings();
        if (started) nativePause(true);
        super.onPause();
    }
    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        applyInputSettings();
        immersive();
        if (started && surfaceReady) nativePause(false);
    }

    // ---- game files & accessible saves -----------------------------------------
    File gameDir() {
        String name = getIntent().getStringExtra("game_dir");
        String folder = (name != null && name.matches("[A-Za-z0-9_-]+")) ? name : "Dishonored";
        File[] dirs = getExternalFilesDirs(null);
        if (dirs != null) {
            for (File root : dirs) {
                if (root == null) continue;
                File cand = new File(root, folder);
                if (GameImporter.installed(cand)) return cand;
            }
            File best = null; long bestFree = -1;
            for (File root : dirs) {
                if (root == null) continue;
                try {
                    long f = GameImporter.freeBytes(root);
                    if (f > bestFree) { bestFree = f; best = new File(root, folder); }
                } catch (Exception ignored) { }
            }
            if (best != null) return best;
        }
        return new File(getExternalFilesDir(null), folder);
    }
    File savesDir() {
        File[] media = getExternalMediaDirs();
        if (media != null && media.length > 0 && media[0] != null) {
            File sd = new File(media[0], "saves");
            sd.mkdirs();
            try { new File(media[0], ".nomedia").createNewFile(); } catch (Exception ignored) { }
            return sd;
        }
        File sd = new File(userDir(), "saves");
        sd.mkdirs();
        return sd;
    }
    File userDir() {
        String name = getIntent().getStringExtra("user");
        return new File(getExternalFilesDir(null), name != null && name.matches("[A-Za-z0-9_-]+") ? name : "user");
    }
    boolean gameReady() { return GameImporter.installed(gameDir()); }

    void refreshLauncher() {
        File g = gameDir();
        if (!gameReady()) {
            launcher.setReady(false, S.t(R.string.need_game));
            return;
        }
        launcher.setReady(true, S.t(R.string.checking));
        new Thread(() -> {
            try {
                String fd = S.f(R.string.ready_detail, dirSize(g) / 1e9);
                ui.post(() -> launcher.setReady(true, fd));
            } catch (Exception e) {
                ui.post(() -> launcher.setReady(true, S.t(R.string.data_present)));
            }
        }).start();
    }

    static long dirSize(File f) {
        if (f.isFile()) return f.length();
        long n = 0; File[] l = f.listFiles();
        if (l != null) for (File c : l) n += dirSize(c);
        return n;
    }

    // ---- SAF pickers -----------------------------------------------------------
    void pickFolder() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { startActivityForResult(i, REQ_TREE); } catch (Exception e) { launcher.importFinished(false, S.f(R.string.no_picker, e.getMessage())); }
    }
    void pickZip() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[] { "application/zip", "application/x-zip-compressed", "application/octet-stream" });
        try { startActivityForResult(i, REQ_ZIP); } catch (Exception e) { launcher.importFinished(false, S.f(R.string.no_picker, e.getMessage())); }
    }
    void pickCustomDriver() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try { startActivityForResult(i, REQ_DRIVER); } catch (Exception e) { launcher.setStatusNotice(S.f(R.string.no_picker, e.getMessage())); }
    }
    void pickExportLog() {
        Intent i = LogExporter.createExportIntent("dishonored");
        try { startActivityForResult(i, REQ_EXPORT_LOG); } catch (Exception e) { launcher.setStatusNotice(S.f(R.string.no_picker, e.getMessage())); }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_BACKUP || req == REQ_RESTORE) {
            if (res != RESULT_OK || data == null || data.getData() == null) return;
            final Uri su = data.getData();
            final File sdir = savesDir();
            final boolean backup = req == REQ_BACKUP;
            new Thread(() -> {
                try {
                    int n = backup ? SaveBackup.zip(getContentResolver(), su, sdir) : SaveBackup.unzip(getContentResolver(), su, sdir);
                    ui.post(() -> launcher.setStatusNotice(S.f(backup ? R.string.saves_backed_up : R.string.saves_restored, n)));
                } catch (Exception e) {
                    ui.post(() -> launcher.setStatusNotice(S.f(backup ? R.string.saves_backup_failed : R.string.saves_restore_failed, String.valueOf(e.getMessage()))));
                }
            }, "saves-io").start();
            return;
        }
        if (req == REQ_EXPORT_LOG) {
            if (res != RESULT_OK || data == null || data.getData() == null) return;
            final Uri dst = data.getData();
            final String hdr = buildDiagnosticHeader();
            final File udir = userDir();
            launcher.setStatusNotice(S.t(R.string.log_exporting));
            new Thread(() -> {
                try {
                    String content = LogExporter.buildFullExport(hdr, udir, "dishonoredrecomp.log");
                    long n = LogExporter.writeToUri(getContentResolver(), dst, content);
                    ui.post(() -> launcher.setStatusNotice(S.f(R.string.log_exported, Math.max(1L, (n + 1023L) / 1024L))));
                } catch (Exception e) {
                    ui.post(() -> launcher.setStatusNotice(S.f(R.string.log_export_failed, String.valueOf(e.getMessage()))));
                }
            }, "log-export").start();
            return;
        }
        if (req == REQ_DRIVER) {
            if (res != RESULT_OK || data == null || data.getData() == null) return;
            final Uri drvUri = data.getData();
            launcher.setStatusNotice(S.t(R.string.drv_importing));
            new Thread(() -> {
                CustomDriverManager.Result r = customDrivers.importUri(drvUri);
                ui.post(() -> {
                    launcher.setStatusNotice(r.message);
                    launcher.refreshPage();
                });
            }, "drv-import").start();
            return;
        }
        if (res != RESULT_OK || data == null || data.getData() == null) { launcher.showImport(); return; }
        Uri uri = data.getData();
        long zipSize = -1;
        if (req == REQ_ZIP) {
            try (Cursor c = getContentResolver().query(uri, new String[] { OpenableColumns.SIZE }, null, null, null)) {
                if (c != null && c.moveToFirst() && !c.isNull(0)) zipSize = c.getLong(0);
            } catch (Exception ignored) { }
        }
        final long zs = zipSize;
        launcher.importStarted();
        GameImporter im = new GameImporter(getContentResolver(), gameDir(),
                (file, done, total, bps) -> ui.post(() -> launcher.importProgress(file, done, total, bps)));
        importer = im;
        new Thread(() -> {
            GameImporter.Result r = req == REQ_TREE ? im.importTree(uri) : im.importZip(uri, zs);
            importer = null;
            ui.post(() -> { launcher.importFinished(r.ok, r.message); if (r.ok) refreshLauncher(); });
        }, "import").start();
    }

    private int[] targetResolution() {
        String r = Launcher.get(prefs, "res");
        int w = Math.max(surfaceW, surfaceH), h = Math.min(surfaceW, surfaceH);
        if (w <= 0 || h <= 0) { w = 1280; h = 720; }
        if ("native".equals(r)) return new int[] { w, h };
        int th = 720;
        try { if (r.endsWith("p")) th = Integer.parseInt(r.substring(0, r.length() - 1)); } catch (NumberFormatException ignored) { }
        int tw = Math.max(640, (int) Math.round((double) th * w / h) & ~1);
        return new int[] { tw, th };
    }

    void startGame() {
        if (started || !gameReady() || importer != null) return;
        if (!surfaceReady) { startPending = true; return; }
        started = true;
        launcher.root.setVisibility(View.GONE);
        kbdButton.setVisibility(View.VISIBLE);
        padToggleButton.setVisibility(View.VISIBLE);
        applyInputSettings();
        if ("1".equals(Launcher.get(prefs, "showfps"))) {
            fpsView.setVisibility(View.VISIBLE);
            fpsView.bringToFront();
            fpsLastMs = android.os.SystemClock.elapsedRealtime();
            ui.postDelayed(fpsTick, 1000);
        }
        overlay.setVisibility(View.VISIBLE);
        overlayPinned = overlayPinned || "1".equals(Launcher.get(prefs, "log"));

        String envs = getIntent().getStringExtra("env");
        envs = envs == null ? "" : ";" + envs + ";";
        if (!envs.contains(";TM_MAX_FPS=")) nativeSetEnv("TM_MAX_FPS", Launcher.get(prefs, "fps"));
        if (!envs.contains(";TM_PARALLEL_JIT=") && "single".equals(Launcher.get(prefs, "cpu"))) nativeSetEnv("TM_PARALLEL_JIT", "0");
        if (!envs.contains(";TM_THREAD_START_DELAY_MS=") && "safe".equals(Launcher.get(prefs, "cpu"))) nativeSetEnv("TM_THREAD_START_DELAY_MS", "120");
        requestRefreshRate(surfaceHolderSurface());
        if (thermalCapFps > 0) nativeSetMaxFps(thermalCapFps);

        String uiLang = Launcher.get(prefs, "lang");
        if (!envs.contains(";DISHONORED_LANG=")) {
            nativeSetEnv("DISHONORED_LANG", "German".equals(uiLang) ? "german" : "english");
        }
        int[] res = targetResolution();
        if (!envs.contains(";TM_CMDLINE=")) {
            nativeSetEnv("TM_CMDLINE", "-ResX=" + res[0] + " -ResY=" + res[1]);
        }

        String drvMode = Launcher.get(prefs, "driver");
        if (!envs.contains(";AC_VK_DRIVER=")) nativeSetEnv("AC_VK_DRIVER", drvMode);
        if ("custom".equals(drvMode) && customDrivers.hasInstalled()) {
            if (!envs.contains(";AC_VK_DRIVER_DIR=")) nativeSetEnv("AC_VK_DRIVER_DIR", customDrivers.getDir());
            if (!envs.contains(";AC_VK_DRIVER_LIB=")) nativeSetEnv("AC_VK_DRIVER_LIB", customDrivers.getLib());
            if (!envs.contains(";AC_VK_DRIVER_NAME=")) nativeSetEnv("AC_VK_DRIVER_NAME", customDrivers.getName());
        }
        File user = userDir();
        File temp = new File(getCacheDir(), "temp");
        File saves = savesDir();
        user.mkdirs(); temp.mkdirs(); saves.mkdirs();
        if (!envs.contains(";DISHONORED_SAVES_DIR=")) nativeSetEnv("DISHONORED_SAVES_DIR", saves.getAbsolutePath());
        status.setText(S.t(R.string.starting_game));
        assignPads();
        File gdir = gameDir();
        nativeStart(GameImporter.exeFile(gdir).getAbsolutePath(), gdir.getAbsolutePath(),
                user.getAbsolutePath(), temp.getAbsolutePath());
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        if (started && !isChangingConfigurations()) {
            android.os.Process.killProcess(android.os.Process.myPid());
        }
    }

    void poll() {
        ui.postDelayed(() -> {
            if (started) {
                String s = nativeStatus();
                if (nativeIsLazyJit() && nativePresentCount() == 0) {
                    long[] st = nativeJitStats();
                    if (st != null && st.length == 2 && (st[0] > 0 || st[1] > 0)) {
                        String jitLine = String.format(Locale.US, "Lazy JIT: %,d compiled · %,d cached", st[0], st[1]);
                        s = (s != null && !s.isEmpty()) ? (s + "\n" + jitLine) : jitLine;
                    }
                }
                if (s != null && !s.isEmpty()) status.setText(s);
                boolean stopped = s != null && (s.startsWith("Stopped") || s.startsWith("signal") || s.startsWith("Guest entry returned"));
                boolean show = overlayPinned || stopped || nativePresentCount() == 0;
                overlay.setVisibility(show ? View.VISIBLE : View.GONE);
                if (show) { String t = nativeLogTail(); if (t != null) log.setText(t); }
            }
            poll();
        }, 300);
    }

    private String buildDiagnosticHeader() {
        String ver = "?";
        long code = 0;
        try {
            android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            ver = pi.versionName;
            code = pi.getLongVersionCode();
        } catch (Exception ignored) { }
        String drvMode = Launcher.get(prefs, "driver");
        String customInfo = customDrivers.hasInstalled()
                ? (customDrivers.getName() + " (" + customDrivers.getPath() + ")")
                : "none";
        String nativeDrv = "";
        try { nativeDrv = nativeVulkanDriverSummary(); } catch (Throwable ignored) { }
        String abi = android.os.Build.SUPPORTED_ABIS.length > 0 ? android.os.Build.SUPPORTED_ABIS[0] : "?";
        return "=== DishonoredRecomp Diagnostics ===\n"
                + "App: " + ver + " (versionCode=" + code + ", mode=" + (nativeIsLazyJit() ? "Lazy JIT" : "AOT + Lazy JIT") + ")\n"
                + "Device: " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                + " (Android " + android.os.Build.VERSION.RELEASE + ", SDK " + android.os.Build.VERSION.SDK_INT + ", ABI " + abi + ")\n"
                + "Settings: res=" + Launcher.get(prefs, "res") + " | fps=" + Launcher.get(prefs, "fps") + " | lang=" + Launcher.get(prefs, "lang") + "\n"
                + "Vulkan Driver Config: " + drvMode + " | Custom: " + customInfo + "\n"
                + "Vulkan Driver Native: " + (nativeDrv != null && !nativeDrv.isEmpty() ? nativeDrv : "(not started)") + "\n"
                + "====================================\n";
    }

    // ---- input: gamepad -> XInput slot 0, keyboard -> Windows keys --------------
    static int xinputBit(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_UP: return 0x0001;
            case KeyEvent.KEYCODE_DPAD_DOWN: return 0x0002;
            case KeyEvent.KEYCODE_DPAD_LEFT: return 0x0004;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return 0x0008;
            case KeyEvent.KEYCODE_BUTTON_START: return 0x0010;
            case KeyEvent.KEYCODE_BUTTON_SELECT: return 0x0020;
            case KeyEvent.KEYCODE_BUTTON_THUMBL: return 0x0040;
            case KeyEvent.KEYCODE_BUTTON_THUMBR: return 0x0080;
            case KeyEvent.KEYCODE_BUTTON_L1: return 0x0100;
            case KeyEvent.KEYCODE_BUTTON_R1: return 0x0200;
            case KeyEvent.KEYCODE_BUTTON_A: return 0x1000;
            case KeyEvent.KEYCODE_BUTTON_B: return 0x2000;
            case KeyEvent.KEYCODE_BUTTON_X: return 0x4000;
            case KeyEvent.KEYCODE_BUTTON_Y: return 0x8000;
        }
        return 0;
    }
    static int windowsKey(int keyCode) {
        if (keyCode >= KeyEvent.KEYCODE_A && keyCode <= KeyEvent.KEYCODE_Z) return 'A' + (keyCode - KeyEvent.KEYCODE_A);
        if (keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9) return '0' + (keyCode - KeyEvent.KEYCODE_0);
        if (keyCode >= KeyEvent.KEYCODE_F1 && keyCode <= KeyEvent.KEYCODE_F12) return 0x70 + (keyCode - KeyEvent.KEYCODE_F1);
        switch (keyCode) {
            case KeyEvent.KEYCODE_ENTER: return 0x0D;
            case KeyEvent.KEYCODE_ESCAPE: return 0x1B;
            case KeyEvent.KEYCODE_SPACE: return 0x20;
            case KeyEvent.KEYCODE_DEL: return 0x08;
            case KeyEvent.KEYCODE_FORWARD_DEL: return 0x2E;
            case KeyEvent.KEYCODE_TAB: return 0x09;
            case KeyEvent.KEYCODE_DPAD_LEFT: return 0x25;
            case KeyEvent.KEYCODE_DPAD_UP: return 0x26;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return 0x27;
            case KeyEvent.KEYCODE_DPAD_DOWN: return 0x28;
        }
        return 0;
    }
    private int[] physPadFor(int devId) {
        int[] st = physPads.get(devId);
        if (st == null) { st = new int[8]; physPads.put(devId, st); }
        return st;
    }
    private int[] physTrigFor(int devId) {
        int[] t = physDigTrig.get(devId);
        if (t == null) { t = new int[2]; physDigTrig.put(devId, t); }
        return t;
    }
    void sendMergedPad() {
        int buttons = touchState[0] | touchState[1];
        int lt = touchState[2], rt = touchState[3];
        int lx = touchState[4], ly = touchState[5], rx = touchState[6], ry = touchState[7];
        long lMag = (long) lx * lx + (long) ly * ly;
        long rMag = (long) rx * rx + (long) ry * ry;
        for (int i = 0; i < physPads.size(); i++) {
            int[] st = physPads.valueAt(i);
            buttons |= st[0] | st[1];
            if (st[2] > lt) lt = st[2];
            if (st[3] > rt) rt = st[3];
            long lm = (long) st[4] * st[4] + (long) st[5] * st[5];
            if (lm > lMag) { lMag = lm; lx = st[4]; ly = st[5]; }
            long rm = (long) st[6] * st[6] + (long) st[7] * st[7];
            if (rm > rMag) { rMag = rm; rx = st[6]; ry = st[7]; }
        }
        nativePad(0, true, buttons, lt, rt, lx, ly, rx, ry);
    }

    static boolean isGamepad(InputDevice d) {
        if (d == null || d.isVirtual()) return false;
        String name = d.getName();
        if (name != null) {
            String low = name.toLowerCase(Locale.ROOT);
            if (low.contains("fingerprint") || low.contains("goodix") || low.contains("uinput")
                    || low.contains("touchscreen") || low.contains("gpio") || low.contains("pwrkey")
                    || low.contains("hall") || low.contains("headset") || low.contains("virtual")
                    || low.contains("sensor")) {
                return false;
            }
        }
        int src = d.getSources();
        boolean isGp = (src & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD;
        boolean isJoy = (src & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
        if (!isGp && !isJoy) return false;
        boolean[] has = d.hasKeys(KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B,
                KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_Y, KeyEvent.KEYCODE_BUTTON_START);
        int keyCount = 0;
        for (boolean b : has) if (b) keyCount++;
        return keyCount >= 2;
    }
    boolean anyGamepad() {
        for (int id : InputDevice.getDeviceIds()) if (isGamepad(InputDevice.getDevice(id))) return true;
        return false;
    }
    void assignPads() {
        touchOverlayOverride = false;
        updateTouchPad();
        sendMergedPad();
    }
    private TextView panelButton(int stringId) {
        TextView b = new TextView(this);
        b.setText(S.t(stringId));
        b.setTextSize(15);
        b.setTextColor(Color.WHITE);
        b.setGravity(Gravity.CENTER);
        b.setPadding(36, 18, 36, 18);
        b.setBackgroundColor(Color.argb(110, 255, 255, 255));
        return b;
    }

    private void buildEditPanel(FrameLayout frame) {
        editPanel = new LinearLayout(this);
        editPanel.setOrientation(LinearLayout.VERTICAL);
        editPanel.setBackgroundColor(Color.argb(215, 12, 14, 20));
        editPanel.setPadding(32, 20, 32, 20);
        sizeLabel = new TextView(this); alphaLabel = new TextView(this);
        for (TextView l : new TextView[] { sizeLabel, alphaLabel }) { l.setTextColor(Color.WHITE); l.setTextSize(13); }
        sizeBar = new SeekBar(this); sizeBar.setMax(100); sizeBar.setEnabled(false);
        alphaBar = new SeekBar(this); alphaBar.setMax(100);
        sizeBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean user) {
                if (user) touchPad.setSelectedRadius(0.035f + p / 100f * 0.095f);
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { touchPad.saveLayout(prefs); }
        });
        alphaBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean user) {
                if (user) touchPad.setOpacityPct(20 + Math.round(p * 0.8f));
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { touchPad.saveLayout(prefs); }
        });
        editPanel.addView(sizeLabel);
        editPanel.addView(sizeBar);
        editPanel.addView(alphaLabel);
        editPanel.addView(alphaBar);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, 16, 0, 0);
        toggleBtn = panelButton(R.string.touch_edit_toggle);
        toggleBtn.setEnabled(false);
        toggleBtn.setAlpha(0.45f);
        toggleBtn.setOnClickListener(v -> { toggleOn = !toggleOn; touchPad.setSelectedToggle(toggleOn); showToggle(); touchPad.saveLayout(prefs); });
        resetBtn = panelButton(R.string.touch_edit_reset);
        doneBtn = panelButton(R.string.touch_edit_done);
        resetBtn.setOnClickListener(v -> {
            touchPad.resetLayout();
            sizeBar.setEnabled(false);
            toggleOn = false; toggleBtn.setEnabled(false); toggleBtn.setAlpha(0.45f); showToggle();
            alphaBar.setProgress(100);
            touchPad.saveLayout(prefs);
        });
        doneBtn.setOnClickListener(v -> setEditMode(false));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.setMargins(0, 0, 12, 0);
        row.addView(toggleBtn, lp);
        LinearLayout.LayoutParams lp3 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp3.setMargins(12, 0, 12, 0);
        row.addView(resetBtn, lp3);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp2.setMargins(12, 0, 0, 0);
        row.addView(doneBtn, lp2);
        editPanel.addView(row);
        editPanel.setVisibility(View.GONE);
        int w = Math.round(getResources().getDisplayMetrics().widthPixels * 0.42f);
        FrameLayout.LayoutParams fp = new FrameLayout.LayoutParams(w, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        fp.bottomMargin = 24;
        frame.addView(editPanel, fp);
        touchPad.setEditListener(new TouchPad.EditListener() {
            @Override public void onSelect(float fr, boolean toggle) {
                sizeBar.setEnabled(true);
                toggleOn = toggle; toggleBtn.setEnabled(true); toggleBtn.setAlpha(1f); showToggle();
                sizeBar.setProgress(Math.max(0, Math.min(100, Math.round((fr - 0.035f) / 0.095f * 100f))));
            }
            @Override public void onChanged() { touchPad.saveLayout(prefs); }
        });
    }

    /** Camera sensitivity, fixed stick and gyro, from the launcher settings. */
    private void applyInputSettings() {
        if (touchPad == null) return;
        float sens = 1f;
        try { sens = Integer.parseInt(Launcher.get(prefs, "camsens")) / 100f; } catch (NumberFormatException ignored) { }
        touchPad.setCamSens(sens);
        touchPad.setFixedStick("fixed".equals(Launcher.get(prefs, "stick")));
        String g = Launcher.get(prefs, "gyro");
        int mode = "always".equals(g) ? 2 : "aim".equals(g) ? 1 : 0;
        touchPad.setGyroMode(mode);
        boolean want = mode != 0 && started && resumed && touchPad.getVisibility() == View.VISIBLE;
        if (want && !gyroRegistered) {
            if (sensors == null) sensors = (android.hardware.SensorManager) getSystemService(SENSOR_SERVICE);
            android.hardware.Sensor gs = sensors == null ? null : sensors.getDefaultSensor(android.hardware.Sensor.TYPE_GYROSCOPE);
            if (gs != null) gyroRegistered = sensors.registerListener(gyroListener, gs, android.hardware.SensorManager.SENSOR_DELAY_GAME);
        } else if (!want && gyroRegistered) {
            sensors.unregisterListener(gyroListener);
            gyroRegistered = false;
            touchPad.setGyroMode(mode);
            touchPad.setGyro(0f, 0f);
        }
    }

    private void showToggle() {
        toggleBtn.setText((toggleOn ? "\u2713 " : "") + S.t(R.string.touch_edit_toggle));
        toggleBtn.setBackgroundColor(Color.argb(toggleOn ? 200 : 110, 255, 255, 255));
        toggleBtn.setTextColor(toggleOn ? Color.BLACK : Color.WHITE);
    }

    private void setEditMode(boolean on) {
        if (on == editing || touchPad == null) return;
        editing = on;
        touchPad.setEditMode(on);
        editPanel.setVisibility(on ? View.VISIBLE : View.GONE);
        if (on) {
            sizeLabel.setText(S.t(R.string.touch_edit_size));
            alphaLabel.setText(S.t(R.string.touch_edit_opacity));
            resetBtn.setText(S.t(R.string.touch_edit_reset));
            doneBtn.setText(S.t(R.string.touch_edit_done));
            touchPad.setEditHint(S.t(R.string.touch_edit_hint));
            sizeBar.setEnabled(false);
            toggleOn = false; toggleBtn.setEnabled(false); toggleBtn.setAlpha(0.45f); showToggle();
            alphaBar.setProgress(Math.round((touchPad.getOpacityPct() - 20) / 0.8f));
            editPanel.bringToFront();
            java.util.Arrays.fill(touchState, 0);
            sendMergedPad();
        } else {
            touchPad.saveLayout(prefs);
        }
        if (editButton != null) editButton.setAlpha(on ? 1.0f : 0.8f);
    }

    void updateTouchPad() {
        String mode = Launcher.get(prefs, "touch");
        boolean show = started && (touchOverlayOverride
                ? touchOverlayUserState
                : (mode.equals("on") || (mode.equals("auto") && !anyGamepad())));
        if (show && touchPad.getVisibility() != View.VISIBLE) {
            touchPad.setVisibility(View.VISIBLE);
        } else if (!show && touchPad.getVisibility() == View.VISIBLE) {
            touchPad.reset();
            touchPad.setVisibility(View.GONE);
            java.util.Arrays.fill(touchState, 0);
            if (started) sendMergedPad();
        }
        if (!show && editing) setEditMode(false);
        if (editButton != null) editButton.setVisibility(show ? View.VISIBLE : View.GONE);
        if (profButton != null) profButton.setVisibility(show ? View.VISIBLE : View.GONE);
        applyInputSettings();
        if (padToggleButton != null) padToggleButton.setAlpha(show ? 1.0f : 0.45f);
    }

    @SuppressWarnings("deprecation")
    static void onRumble(int slot, int low, int high) {
        MainActivity a = current;
        if (a == null || slot != 0) return;
        int amp = Math.min(255, Math.max(low, high) * 255 / 65535);
        android.os.Vibrator v = null;
        for (int id : InputDevice.getDeviceIds()) {
            InputDevice d = InputDevice.getDevice(id);
            if (isGamepad(d) && d.getVibrator().hasVibrator()) { v = d.getVibrator(); break; }
        }
        if (v == null) v = (android.os.Vibrator) a.getSystemService(VIBRATOR_SERVICE);
        if (v == null || !v.hasVibrator()) return;
        if ("off".equals(Launcher.get(a.prefs, "rumble"))) { v.cancel(); return; }
        if (amp <= 0) { v.cancel(); return; }
        try { v.vibrate(android.os.VibrationEffect.createOneShot(1500, Math.max(1, amp))); }
        catch (Exception e) { Log.w(TAG, "vibrate", e); }
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) return super.dispatchKeyEvent(e);
        if (!started) {
            boolean down0 = e.getAction() == KeyEvent.ACTION_DOWN;
            if (code == KeyEvent.KEYCODE_BUTTON_A || code == KeyEvent.KEYCODE_BUTTON_START) {
                if (down0 && e.getRepeatCount() == 0) { View f = getCurrentFocus(); if (f != null) f.performClick(); }
                return true;
            }
            if (code == KeyEvent.KEYCODE_BUTTON_B || code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE) {
                if (down0 && e.getRepeatCount() == 0 && !launcher.back() && code == KeyEvent.KEYCODE_BACK) moveTaskToBack(true);
                return true;
            }
            return super.dispatchKeyEvent(e);
        }
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        if (code == KeyEvent.KEYCODE_BACK) {
            if (e.getRepeatCount() == 0 || !down) nativeKey(0x1B, down);
            return true;
        }
        InputDevice dev = e.getDevice();
        int devSrc = (dev != null ? dev.getSources() : 0) | e.getSource();
        boolean fromPad = KeyEvent.isGamepadButton(code)
                || (devSrc & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (devSrc & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
                || (devSrc & InputDevice.SOURCE_DPAD) == InputDevice.SOURCE_DPAD;
        if (fromPad) {
            int devId = e.getDeviceId();
            int[] st = physPadFor(devId);
            int[] dt = physTrigFor(devId);
            if (code == KeyEvent.KEYCODE_BUTTON_L2) {
                dt[0] = down ? 255 : 0; st[2] = dt[0]; sendMergedPad(); return true;
            }
            if (code == KeyEvent.KEYCODE_BUTTON_R2) {
                dt[1] = down ? 255 : 0; st[3] = dt[1]; sendMergedPad(); return true;
            }
            int bit = xinputBit(code);
            if (code == KeyEvent.KEYCODE_DPAD_CENTER) bit = 0x1000;
            if (bit != 0) {
                if (down) st[0] |= bit; else st[0] &= ~bit;
                sendMergedPad();
                return true;
            }
        }
        int vk = windowsKey(code);
        if (vk != 0) {
            if (e.getRepeatCount() == 0 || !down) nativeKey(vk, down);
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    static int axis(float v) {
        if (Math.abs(v) < 0.12f) return 0;
        return Math.max(-32767, Math.min(32767, Math.round(v * 32767f)));
    }
    static float normTrigger(InputDevice d, MotionEvent e, int axisId) {
        InputDevice.MotionRange r = d != null ? d.getMotionRange(axisId) : null;
        if (r == null) return 0f;
        float v = e.getAxisValue(axisId);
        if (r.getMin() < -0.5f) return Math.max(0f, Math.min(1f, (v + 1f) * 0.5f));
        return Math.max(0f, Math.min(1f, v));
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent e) {
        if (!started) return super.dispatchGenericMotionEvent(e);
        int src = e.getSource();
        boolean isJoy = (src & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
                || (src & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
                || (src & InputDevice.SOURCE_DPAD) == InputDevice.SOURCE_DPAD;
        if (isJoy && e.getAction() == MotionEvent.ACTION_MOVE) {
            InputDevice dev = e.getDevice();
            int devId = e.getDeviceId();
            int[] st = physPadFor(devId);
            int[] dt = physTrigFor(devId);
            st[4] = axis(e.getAxisValue(MotionEvent.AXIS_X));
            st[5] = axis(-e.getAxisValue(MotionEvent.AXIS_Y));

            boolean hasZ = dev != null && dev.getMotionRange(MotionEvent.AXIS_Z) != null;
            boolean hasRZ = dev != null && dev.getMotionRange(MotionEvent.AXIS_RZ) != null;
            boolean hasRX = dev != null && dev.getMotionRange(MotionEvent.AXIS_RX) != null;
            boolean hasRY = dev != null && dev.getMotionRange(MotionEvent.AXIS_RY) != null;
            boolean hasStdTrig = dev != null && (dev.getMotionRange(MotionEvent.AXIS_LTRIGGER) != null
                    || dev.getMotionRange(MotionEvent.AXIS_RTRIGGER) != null
                    || dev.getMotionRange(MotionEvent.AXIS_BRAKE) != null
                    || dev.getMotionRange(MotionEvent.AXIS_GAS) != null);

            float rxVal, ryVal, ltVal, rtVal;
            if ((hasRX || hasRY) && (!(hasZ && hasRZ) || !hasStdTrig)) {
                rxVal = e.getAxisValue(MotionEvent.AXIS_RX);
                ryVal = e.getAxisValue(MotionEvent.AXIS_RY);
                ltVal = hasStdTrig ? Math.max(normTrigger(dev, e, MotionEvent.AXIS_LTRIGGER), normTrigger(dev, e, MotionEvent.AXIS_BRAKE))
                        : normTrigger(dev, e, MotionEvent.AXIS_Z);
                rtVal = hasStdTrig ? Math.max(normTrigger(dev, e, MotionEvent.AXIS_RTRIGGER), normTrigger(dev, e, MotionEvent.AXIS_GAS))
                        : normTrigger(dev, e, MotionEvent.AXIS_RZ);
            } else {
                rxVal = e.getAxisValue(MotionEvent.AXIS_Z);
                ryVal = e.getAxisValue(MotionEvent.AXIS_RZ);
                ltVal = Math.max(normTrigger(dev, e, MotionEvent.AXIS_LTRIGGER), normTrigger(dev, e, MotionEvent.AXIS_BRAKE));
                rtVal = Math.max(normTrigger(dev, e, MotionEvent.AXIS_RTRIGGER), normTrigger(dev, e, MotionEvent.AXIS_GAS));
            }
            st[6] = axis(rxVal);
            st[7] = axis(-ryVal);
            st[2] = Math.max(dt[0], Math.round(ltVal * 255f));
            st[3] = Math.max(dt[1], Math.round(rtVal * 255f));

            float hx = e.getAxisValue(MotionEvent.AXIS_HAT_X), hy = e.getAxisValue(MotionEvent.AXIS_HAT_Y);
            st[1] = (hy < -0.5f ? 0x0001 : 0) | (hy > 0.5f ? 0x0002 : 0) | (hx < -0.5f ? 0x0004 : 0) | (hx > 0.5f ? 0x0008 : 0);
            sendMergedPad();
            return true;
        }
        return super.dispatchGenericMotionEvent(e);
    }
}
