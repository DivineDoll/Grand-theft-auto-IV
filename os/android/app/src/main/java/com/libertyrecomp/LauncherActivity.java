package com.libertyrecomp;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.app.AlertDialog;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.HorizontalScrollView;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * The first screen of the app: game status and installation, the Vulkan
 * driver choice and Play.
 *
 * <p>The driver has to be chosen before the game loads any native code
 * (DriverBridge sets it up once per process), so this is a plain Android
 * screen, and the game runs in its own process ({@code :game}). Play ends a
 * game process left from an earlier session first, so the selected driver
 * always takes effect.</p>
 *
 * <p>The choice is stored in {@code driver.txt}, which LibertyActivity reads:
 * {@code turnip} (bundled), {@code system}, or {@code custom:NAME} for a
 * driver package imported from a .zip into {@code files/drivers/NAME/}.</p>
 */
public class LauncherActivity extends Activity {

    private static final String TAG = "LibertyLauncher";
    private static final int REQUEST_DRIVER_ZIP = 1;
    private static final int REQUEST_DEBUG_EXPORT = 30;
    private static final int REQUEST_SAVE_EXPORT=31,REQUEST_SAVE_IMPORT=32;
    private String mLogSession;
    private int mDebugMode;
    private static final String GAME_PROCESS_SUFFIX = ":game";
    /** Largest driver package accepted, unpacked. */
    private static final long MAX_DRIVER_BYTES = 256L * 1024 * 1024;

    /** Requests for the four installation sources: REQUEST_SOURCE + row index. */
    private static final int REQUEST_SOURCE = 10;
    private static final int SOURCE_GAME = 0;
    private static final int SOURCE_UPDATE = 1;
    private static final int SOURCE_TLAD = 2;
    private static final int SOURCE_TBOGT = 3;
    private static final String[] SOURCE_LABELS = {
            "Base game (disc image .iso)", "Title Update 8", "The Lost and Damned (optional)",
            "The Ballad of Gay Tony (optional)"};

    private File mDataRoot;
    private RadioGroup mDrivers;
    private TextView mDriverNote;
    private Button mPlay;
    private final java.util.Map<String,View> mDriverTrash=new java.util.LinkedHashMap<>();
    private final List<String> mDriverModes = new ArrayList<>();
    private final Handler mMain = new Handler(Looper.getMainLooper());
    private boolean mBusy;

    private final ControllerNavigation menuNavigation=new ControllerNavigation();
    @Override public boolean dispatchGenericMotionEvent(android.view.MotionEvent e){return menuNavigation.motion(getWindow(),e)||super.dispatchGenericMotionEvent(e);}
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if(savedInstanceState!=null){mLogSession=savedInstanceState.getString("log_session");mSelectedSlot=savedInstanceState.getString("selected_slot");}
        // The app icon over a running game: some home screens start a second
        // launcher on top of the task instead of bringing it forward. Step
        // aside so the game underneath comes back.
        Intent launch = getIntent();
        if (!isTaskRoot() && launch != null && Intent.ACTION_MAIN.equals(launch.getAction())
                && launch.hasCategory(Intent.CATEGORY_LAUNCHER)) {
            finish();
            return;
        }
        File external = getExternalFilesDir(null);
        mDataRoot = external != null ? external : getFilesDir();
        LauncherCrashCapture.install(mDataRoot);
        PreviousExitCapture.capture(this,mDataRoot);
        if(!gameRunning()){
            migrateTouchPreferences();migratePerformanceGraphics();try{MobileConfig.ensureDefaults(MobileConfig.file(mDataRoot));}catch(IOException e){Log.w(TAG,"Default settings deferred",e);}
            android.content.SharedPreferences ui=getSharedPreferences("interface",Context.MODE_PRIVATE);
            if(!ui.getBoolean("radar_offset_v7",false))try{MobileConfig.migrateRadarMargin(MobileConfig.file(mDataRoot));ui.edit().putBoolean("radar_offset_v7",true).apply();}catch(IOException e){Log.w(TAG,"Minimap preference migration deferred",e);}
        }
        setContentView(buildLayout());
        hideSystemBars();
        mPlay.requestFocus();
        new Thread(() -> {
            boolean loaded = Installer.load(this);
            mMain.post(() -> {
                mInstallerReady = loaded;
                refreshInstall();
            });
        }, "InstallerLoad").start();
        // `am start ... --ez play true` (the development scripts) goes
        // straight into the game with the current driver choice.
        if (savedInstanceState == null && getIntent().getBooleanExtra("play", false)) play(false);
    }

    @Override
    protected void onResume() {
        super.onResume();
        new Thread(this::snapshotCrash, "CrashSnapshot").start();
        refreshDrivers();
        refreshStatus();
        if (mInstallerReady) refreshInstall();
        refreshCrash();refreshAchievementSummary();
        mMain.removeCallbacks(mStopDebugLog);
        mMain.postDelayed(mStopDebugLog, 10000);
    }

    // Only once the game process is gone: a running game keeps recording.
    private final Runnable mStopDebugLog = () -> new Thread(() -> {
        if (!gameProcessRunning()) DebugLog.stopLeftovers(mDataRoot);
    }, "DebugLogStop").start();

    @Override
    protected void onPause() {
        super.onPause();
        mMain.removeCallbacks(mStopDebugLog);
    }

    private boolean gameProcessRunning() {
        ActivityManager manager = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        List<ActivityManager.RunningAppProcessInfo> processes =
                manager != null ? manager.getRunningAppProcesses() : null;
        if (processes == null) return false;
        String game = getPackageName() + GAME_PROCESS_SUFFIX;
        for (ActivityManager.RunningAppProcessInfo info : processes) {
            if (game.equals(info.processName)) return true;
        }
        return false;
    }

    /** A small GitHub mark and the author's name, opening the project page. */
    private View buildGithubFooter() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        row.setPadding(dp(8), dp(4), dp(8), dp(4));
        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.ic_github);
        row.addView(mark, new LinearLayout.LayoutParams(dp(16), dp(16)));
        TextView name = text("vaduur", 13, R.color.picker_muted);
        LinearLayout.LayoutParams nameParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nameParams.leftMargin = dp(6);
        row.addView(name, nameParams);
        row.setFocusable(true);
        row.setBackground(focusBackground(Color.TRANSPARENT));
        row.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://github.com/vaduur/LibertyRecompAndroid")));
            } catch (Exception e) {
                toast("github.com/vaduur/LibertyRecompAndroid");
            }
        });
        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setGravity(Gravity.CENTER);
        wrapper.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return wrapper;
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        mMain.removeCallbacksAndMessages(null);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemBars();
    }

    // ----------------------------------------------------------------- layout

    private TextView mStatus;
    private TextView mLastLaunch;

    private View mDriverPanel,mFilesPanel;
    private TextView mLaunchSummary,mAchievementSummary;
    private String launchSummary(){
        try{java.util.Map<String,String> c=MobileConfig.read(MobileConfig.file(mDataRoot));c.putAll(PendingSettings.read(mDataRoot));String mode=DriverState.readChoice(mDataRoot);String driver=mode.equals("auto")?"Automatic":mode.equals("system")?"System":BundledDrivers.ALL.containsKey(mode)?BundledDrivers.ALL.get(mode).label:mode.replace("custom:","");String summary=c.getOrDefault("resolution","720p")+" · Cap "+c.getOrDefault("gta4_frame_limit","30")+" FPS · "+c.getOrDefault("gta4_native_anti_aliasing","fxaa").toUpperCase(Locale.ROOT)+" / "+c.getOrDefault("gta4_native_upscaler","native")+"\n"+driver+" · Android "+Build.VERSION.RELEASE+" · "+GpuInfo.renderer();
            if(PendingSettings.pending(mDataRoot))summary+=" · Restart pending";
            return summary;
        }catch(Exception e){return "Configured graphics and driver apply when you play.";}
    }
    private String observedCompletion(){
        File completion=new File(mDataRoot,"LibertyRecomp/saves/last-session-completion.json");
        try{if(completion.isFile()&&completion.length()<4096){JSONObject progress=new JSONObject(new String(java.nio.file.Files.readAllBytes(completion.toPath()),StandardCharsets.UTF_8));double value=progress.optDouble("percent",-1);if(Double.isFinite(value)&&value>=0&&value<=100)return String.format(Locale.ROOT," · Progress %.2f%%",value);}}catch(Exception ignored){}
        return "";
    }
    // ------------------------------------------------ Menú estilo GTA IV
    private static final int GTA_ORANGE = 0xfff0a81c;
    private LinearLayout mMenuItems;

    private View buildLayout() {
        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        root.addView(content, new android.widget.FrameLayout.LayoutParams(-1, -1));

        // Imagen arriba, entera (sin recortes), pegada a la derecha sobre fondo blanco.
        android.widget.FrameLayout art = new android.widget.FrameLayout(this);
        art.setBackgroundColor(Color.WHITE);
        ImageView image = new ImageView(this);
        image.setScaleType(ImageView.ScaleType.FIT_END);
        image.setImageResource(R.drawable.launcher_bg);
        art.addView(image, new android.widget.FrameLayout.LayoutParams(-1, -1));
        content.addView(art, new LinearLayout.LayoutParams(-1, 0, 1));

        // Franja negra de abajo, como el título de GTA IV en PC.
        LinearLayout strip = new LinearLayout(this);
        strip.setOrientation(LinearLayout.VERTICAL);
        strip.setBackgroundColor(Color.BLACK);
        strip.setPadding(dp(26), dp(6), dp(26), dp(6));
        strip.addView(buildCrashCard(), matchWrap(dp(2)));
        mLastLaunch = ModernUi.text(this, "", 12, 0xffffb7a3);
        strip.addView(mLastLaunch, matchWrap(0));
        mStatus = ModernUi.text(this, "Checking game files…", 12, ModernUi.MUTED);
        strip.addView(mStatus, matchWrap(dp(2)));
        mLaunchSummary = ModernUi.text(this, launchSummary(), 12, Color.WHITE);   // se muestra en Settings
        mAchievementSummary = ModernUi.text(this, "", 12, Color.WHITE);

        mMenuItems = new LinearLayout(this);
        mMenuItems.setGravity(Gravity.CENTER_VERTICAL);
        mPlay = menuItem("Play", () -> play(false));
        mMenuItems.addView(mPlay);
        mMenuItems.addView(menuItem("Settings", this::showGtaSettings));
        mMenuItems.addView(menuItem("Game files", this::showFilesPanel));
        mMenuItems.addView(menuItem("Touch", this::showTouchSettings));
        mMenuItems.addView(menuItem("Drivers", this::showDriverPanel));
        mMenuItems.addView(menuItem("Achievements", this::showAchievements));
        mMenuItems.addView(menuItem("Logs", this::showLogs));
        mMenuItems.addView(menuItem("Crash log", this::showCrashLog));
        mMenuItems.addView(menuItem("Exit", this::finishAndRemoveTask));
        HorizontalScrollView menu = new HorizontalScrollView(this);
        menu.setHorizontalScrollBarEnabled(false);
        menu.addView(mMenuItems);
        strip.addView(menu, matchWrap(dp(2)));

        View line = new View(this);
        line.setBackgroundColor(0xff3a3a3a);
        strip.addView(line, new LinearLayout.LayoutParams(-1, dp(1)));

        LinearLayout footer = new LinearLayout(this);
        footer.setGravity(Gravity.CENTER_VERTICAL);
        footer.setPadding(0, dp(4), 0, 0);
        TextView version = ModernUi.text(this, versionLine(), 11, ModernUi.MUTED);
        footer.addView(version, new LinearLayout.LayoutParams(0, -2, 1));
        footer.addView(ModernUi.text(this, "Ⓐ Select    Ⓑ Back", 11, Color.WHITE),
                new LinearLayout.LayoutParams(-2, -2));
        strip.addView(footer, matchWrap(0));
        content.addView(strip, new LinearLayout.LayoutParams(-1, -2));

        buildSecondaryPanels();
        return root;
    }

    /** Ítem de la barra: blanco; naranja al tocarlo, al tenerlo seleccionado o con el foco del mando. */
    private Button menuItem(String label, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(18);
        b.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
        b.setTextColor(new android.content.res.ColorStateList(
                new int[][]{{-android.R.attr.state_enabled}, {android.R.attr.state_pressed},
                        {android.R.attr.state_selected}, {android.R.attr.state_focused}, {}},
                new int[]{0xff6b6b6b, GTA_ORANGE, GTA_ORANGE, GTA_ORANGE, Color.WHITE}));
        b.setBackgroundColor(Color.TRANSPARENT);
        b.setStateListAnimator(null);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(12), dp(8), dp(12), dp(8));
        b.setFocusable(true);
        b.setOnClickListener(v -> {
            if (mMenuItems != null)
                for (int i = 0; i < mMenuItems.getChildCount(); i++) mMenuItems.getChildAt(i).setSelected(false);
            v.setSelected(true);
            action.run();
        });
        return b;
    }

    private TextView settingsHeader(String title) {
        TextView t = ModernUi.text(this, title, 12, GTA_ORANGE);
        t.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
        t.setPadding(0, dp(12), 0, dp(4));
        return t;
    }

    /** Settings: especificaciones del teléfono, preset gráfico y configuración actual. */
    private static final String[] PRESET_NAMES = {"Very Low", "Low", "Medium", "High", "Ultra"};
    private static final String[] PRESET_KEYS = {"resolution", "gta4_native_upscaler", "gta4_native_anti_aliasing",
            "gta4_native_smaa_quality", "gta4_frame_limit", "gta4_shadow_map_base_size", "gta4_reflection_resolution"};
    private static final String[][] PRESET_VALUES = {
            {"854x480", "native", "off",  "low",    "30", "256",  "quarter"},
            {"540p",    "native", "off",  "low",    "30", "256",  "half"},
            {"720p",    "native", "fxaa", "low",    "30", "512",  "half"},
            {"900p",    "native", "smaa", "medium", "30", "768",  "original"},
            {"1080p",   "native", "smaa", "high",   "60", "1024", "full"}};

    private java.util.Map<String, String> currentGraphics() {
        java.util.Map<String, String> c = new java.util.HashMap<>();
        try { c.putAll(MobileConfig.read(MobileConfig.file(mDataRoot))); } catch (Exception ignored) {}
        try { c.putAll(PendingSettings.read(mDataRoot)); } catch (Exception ignored) {}
        return c;
    }

    /** El preset que coincide con la configuración actual, o "Custom" si se cambió algo a mano. */
    private String currentPreset() {
        java.util.Map<String, String> c = currentGraphics();
        for (int p = 0; p < PRESET_NAMES.length; p++) {
            boolean same = true;
            for (int k = 0; k < PRESET_KEYS.length && same; k++) {
                String key = PRESET_KEYS[k];
                if (key.equals("gta4_native_smaa_quality") && !"smaa".equals(PRESET_VALUES[p][2])) continue;
                String v = c.containsKey(key) ? c.get(key) : MobileConfig.DEFAULTS.get(key);
                same = PRESET_VALUES[p][k].equals(v);
            }
            if (same) return PRESET_NAMES[p];
        }
        return "Custom";
    }

    private boolean applyPreset(int p) {
        if (gameRunning()) { toast("Quit the game before changing the preset."); return false; }
        java.util.Map<String, String> changes = new java.util.LinkedHashMap<>();
        for (int k = 0; k < PRESET_KEYS.length; k++) changes.put(PRESET_KEYS[k], PRESET_VALUES[p][k]);
        try {
            MobileConfig.update(MobileConfig.file(mDataRoot), changes);
            return true;
        } catch (IOException e) {
            Log.w(TAG, "Preset not saved", e);
            toast("Could not save the preset.");
            return false;
        }
    }

    private void showGtaSettings() {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(22), dp(4), dp(22), dp(8));

        ActivityManager.MemoryInfo mem = new ActivityManager.MemoryInfo();
        ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        if (am != null) am.getMemoryInfo(mem);
        String soc = Build.VERSION.SDK_INT >= 31 ? (Build.SOC_MANUFACTURER + " " + Build.SOC_MODEL) : Build.HARDWARE;
        String specs = Build.MANUFACTURER + " " + Build.MODEL
                + "\nAndroid " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")"
                + "\nSoC: " + soc
                + "\nGPU: " + GpuInfo.renderer()
                + "\nCPU: " + Runtime.getRuntime().availableProcessors() + " cores"
                + String.format(Locale.ROOT, "\nRAM: %.1f GB", mem.totalMem / 1073741824.0);
        body.addView(settingsHeader("YOUR PHONE"));
        body.addView(ModernUi.text(this, specs, 13, Color.WHITE));

        body.addView(settingsHeader("GRAPHICS"));
        TextView presetLabel = ModernUi.text(this, "", 13, Color.WHITE);
        body.addView(presetLabel);
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        HorizontalScrollView rowScroll = new HorizontalScrollView(this);
        rowScroll.setHorizontalScrollBarEnabled(false);
        rowScroll.addView(row);
        body.addView(rowScroll);
        body.addView(ModernUi.text(this,
                "Changing any option in “Graphics & more” switches this to Custom.", 11, ModernUi.MUTED));

        body.addView(settingsHeader("CURRENT CONFIGURATION"));
        TextView summary = ModernUi.text(this, "", 13, Color.WHITE);
        body.addView(summary);

        Runnable refresh = () -> {
            String current = currentPreset();
            presetLabel.setText("Preset: " + current);
            for (int i = 0; i < row.getChildCount(); i++)
                row.getChildAt(i).setSelected(current.equals(PRESET_NAMES[i]));
            summary.setText(launchSummary());
            if (mLaunchSummary != null) mLaunchSummary.setText(launchSummary());
        };
        for (int p = 0; p < PRESET_NAMES.length; p++) {
            final int index = p;
            Button b = menuItem(PRESET_NAMES[p], () -> {});
            b.setTextSize(15);
            b.setOnClickListener(v -> { if (applyPreset(index)) refresh.run(); });
            row.addView(b);
        }
        refresh.run();

        ScrollView scroll = new ScrollView(this);
        scroll.addView(body);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Settings")
                .setView(scroll)
                .setPositiveButton("Graphics & more", (d, w) -> showSettings())
                .setNegativeButton("Close", null)
                .show();
    }

    // ------------------------------------------------ Crash log propio
    private void showCrashLog() {
        toast("Collecting crash log…");
        new Thread(() -> {
            String report = buildCrashReport();
            File saved = new File(mDataRoot, "gta4_crash_log.txt");
            try (OutputStream o = new FileOutputStream(saved)) {
                o.write(report.getBytes(StandardCharsets.UTF_8));
            } catch (Exception ignored) {}
            mMain.post(() -> presentCrashLog(report, saved));
        }, "CrashLog").start();
    }

    private String buildCrashReport() {
        StringBuilder sb = new StringBuilder();
        sb.append("=== GTA IV crash log ===\n").append(new java.util.Date()).append('\n');
        sb.append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append(" · Android ")
                .append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        try { sb.append("GPU: ").append(GpuInfo.renderer()).append('\n'); } catch (Throwable ignored) {}
        ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        if (am != null) {
            ActivityManager.MemoryInfo mem = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mem);
            sb.append(String.format(Locale.ROOT, "RAM: %.1f GB total, %.1f GB free now, low=%b\n",
                    mem.totalMem / 1073741824.0, mem.availMem / 1073741824.0, mem.lowMemory));
        }
        sb.append("Preset: ").append(currentPreset()).append('\n');
        try { sb.append(launchSummary()).append("\n\n"); } catch (Throwable ignored) {}

        File snapFile = new File(mDataRoot, "crash_snapshot.txt");
        sb.append("=== Crash snapshot (saved when the game closed) ===\n")
                .append(snapFile.isFile() ? tailOf(snapFile, 300) : "none yet\n").append('\n');
        sb.append("=== Last exits (Android) ===\n");
        if (Build.VERSION.SDK_INT >= 30 && am != null) {
            try {
                for (android.app.ApplicationExitInfo e : am.getHistoricalProcessExitReasons(getPackageName(), 0, 8)) {
                    sb.append(new java.util.Date(e.getTimestamp())).append(" · ").append(e.getProcessName())
                            .append(" · ").append(exitReason(e.getReason()))
                            .append(" · status ").append(e.getStatus())
                            .append(String.format(Locale.ROOT, " · RAM used %.0f MB", e.getPss() / 1024.0));
                    if (e.getDescription() != null) sb.append(" · ").append(e.getDescription());
                    sb.append('\n');
                }
            } catch (Throwable t) { sb.append("unavailable: ").append(t).append('\n'); }
        } else {
            sb.append("Needs Android 11+\n");
        }
        sb.append(recentLogs());
        sb.append("\n=== Logcat ===\n").append(readLogcat());
        return sb.toString();
    }

    /** Logs propios del juego modificados en los últimos 30 minutos (la cola de cada uno). */
    private String recentLogs() {
        StringBuilder sb = new StringBuilder("\n=== Game log files (last 30 min) ===\n");
        java.util.List<File> found = new java.util.ArrayList<>();
        collectLogs(mDataRoot, 0, System.currentTimeMillis() - 30 * 60 * 1000L, found);
        found.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        if (found.isEmpty()) sb.append("none found\n");
        for (int i = 0; i < Math.min(5, found.size()); i++) {
            File f = found.get(i);
            sb.append("\n--- ").append(f.getPath().replace(mDataRoot.getPath(), ""))
                    .append(" (").append(f.length() / 1024).append(" KB) ---\n");
            sb.append(tailOf(f, 250));
        }
        return sb.toString();
    }

    private void collectLogs(File dir, int depth, long since, java.util.List<File> out) {
        File[] files = dir.listFiles();
        if (files == null || depth > 5) return;
        for (File f : files) {
            String n = f.getName().toLowerCase(Locale.ROOT);
            if (f.isDirectory()) {
                if (n.equals("install") || n.equals("game") || n.contains("cache")) continue;
                collectLogs(f, depth + 1, since, out);
            } else if ((n.endsWith(".log") || n.endsWith(".txt") || n.contains("log") || n.contains("crash"))
                    && f.lastModified() >= since && !n.equals("gta4_crash_log.txt") && !n.endsWith(".json") && !n.equals("crash_snapshot.txt")) {
                out.add(f);
            }
        }
    }

    private static String tailOf(File f, int lines) {
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            long len = raf.length(), start = Math.max(0, len - 64 * 1024);
            raf.seek(start);
            byte[] b = new byte[(int) (len - start)];
            raf.readFully(b);
            String[] all = new String(b, StandardCharsets.UTF_8).split("\n");
            StringBuilder sb = new StringBuilder();
            for (int i = Math.max(0, all.length - lines); i < all.length; i++) sb.append(all[i]).append('\n');
            return sb.toString();
        } catch (Exception e) {
            return "unreadable: " + e + "\n";
        }
    }

    /** Al volver del juego: si el proceso :game murió por una señal, guarda al instante sus líneas de logcat. */
    private void snapshotCrash() {
        if (Build.VERSION.SDK_INT < 30) return;
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return;
            android.content.SharedPreferences prefs = getSharedPreferences("gta4_crash", Context.MODE_PRIVATE);
            long last = prefs.getLong("last_exit", 0);
            for (android.app.ApplicationExitInfo e : am.getHistoricalProcessExitReasons(getPackageName(), 0, 5)) {
                if (e.getProcessName() == null || !e.getProcessName().endsWith(":game")) continue;
                if (e.getTimestamp() <= last) return;
                int r = e.getReason();
                if (r != 2 && r != 4 && r != 5) return;
                String pid = " " + e.getPid() + " ";
                java.util.ArrayList<String> keep = new java.util.ArrayList<>();
                for (String line : readLogcat().split("\n")) {
                    if (!line.contains(pid)) continue;
                    if (line.contains(" E ") || line.contains(" F ") || line.contains("libsigchain") || line.contains("DEBUG"))
                        keep.add(line);
                }
                StringBuilder sb = new StringBuilder();
                sb.append("Exit: ").append(new java.util.Date(e.getTimestamp())).append(" · ").append(exitReason(r))
                        .append(" · status ").append(e.getStatus()).append(" · pid ").append(e.getPid()).append('\n');
                for (int i = Math.max(0, keep.size() - 300); i < keep.size(); i++) sb.append(keep.get(i)).append('\n');
                if (keep.isEmpty()) sb.append("(no error lines left in logcat)\n");
                try (OutputStream o = new FileOutputStream(new File(mDataRoot, "crash_snapshot.txt"))) {
                    o.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                }
                prefs.edit().putLong("last_exit", e.getTimestamp()).apply();
                return;
            }
        } catch (Throwable ignored) {}
    }

    private String readLogcat() {
        String[][] cmds = {
                {"logcat", "-d", "-v", "threadtime", "-b", "main", "-b", "system", "-b", "crash", "-t", "4000"},
                {"logcat", "-d", "-v", "threadtime", "-t", "4000"}};
        for (String[] cmd : cmds) {
            try {
                Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
                StringBuilder out = new StringBuilder();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) out.append(line).append('\n');
                }
                p.waitFor();
                if (out.length() > 200) return out.toString();
            } catch (Exception ignored) {}
        }
        return "logcat unavailable\n";
    }

    private static String exitReason(int r) {
        switch (r) {
            case 1: return "EXIT_SELF";
            case 2: return "SIGNALED (killed by the system)";
            case 3: return "LOW_MEMORY (ran out of RAM)";
            case 4: return "CRASH (Java)";
            case 5: return "CRASH_NATIVE (game code)";
            case 6: return "ANR (froze)";
            case 7: return "INITIALIZATION_FAILURE";
            case 9: return "EXCESSIVE_RESOURCE_USAGE";
            case 10: return "USER_REQUESTED";
            case 11: return "USER_STOPPED";
            case 12: return "DEPENDENCY_DIED";
            case 13: return "OTHER";
            case 14: return "FREEZER";
            default: return "reason " + r;
        }
    }

    private void presentCrashLog(String report, File saved) {
        String shown = report.length() > 60000
                ? report.substring(0, 6000) + "\n…\n" + report.substring(report.length() - 54000) : report;
        final String share = report.length() > 150000
                ? report.substring(0, 8000) + "\n…\n" + report.substring(report.length() - 142000) : report;
        TextView t = ModernUi.text(this, shown, 10, Color.WHITE);
        t.setTypeface(Typeface.MONOSPACE);
        t.setTextIsSelectable(true);
        t.setPadding(dp(16), dp(8), dp(16), dp(8));
        ScrollView sv = new ScrollView(this);
        sv.addView(t);
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Crash log")
                .setView(sv)
                .setPositiveButton("Share", (d, w) -> {
                    Intent i = new Intent(Intent.ACTION_SEND);
                    i.setType("text/plain");
                    i.putExtra(Intent.EXTRA_SUBJECT, "GTA IV crash log");
                    i.putExtra(Intent.EXTRA_TEXT, share);
                    try { startActivity(Intent.createChooser(i, "Share crash log")); }
                    catch (Exception e) { toast("Saved in " + saved.getPath()); }
                })
                .setNeutralButton("Copy", (d, w) -> {
                    android.content.ClipboardManager cm =
                            (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("GTA IV crash log", share));
                    toast("Copied");
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private void addFooterLink(LinearLayout links,String label,String url){
        TextView link=ModernUi.text(this,label,12,ModernUi.ACCENT);link.setPadding(dp(10),dp(4),dp(3),0);link.setMinHeight(dp(24));link.setGravity(Gravity.CENTER);link.setSingleLine(true);
        link.setContentDescription(label+", "+url);
        link.setFocusable(true);link.setOnClickListener(v->{try{startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(url)));}catch(Exception ignored){toast(url);}});links.addView(link);
    }
    private void launcherAction(LinearLayout grid,String label,String icon,Runnable action){
        LinearLayout row=grid.getChildCount()>0?(LinearLayout)grid.getChildAt(grid.getChildCount()-1):null;
        if(row==null||row.getChildCount()==2){row=new LinearLayout(this);row.setBaselineAligned(false);grid.addView(row,new LinearLayout.LayoutParams(-1,-2));}
        Button button=ModernUi.icon(this,label,icon,false);button.setGravity(Gravity.CENTER_VERTICAL|Gravity.LEFT);button.setOnClickListener(v->action.run());
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,dp(40),1);lp.topMargin=dp(6);if(row.getChildCount()>0)lp.leftMargin=dp(8);row.addView(button,lp);
    }
    private void buildSecondaryPanels() {
        LinearLayout drivers=new LinearLayout(this);drivers.setOrientation(LinearLayout.VERTICAL);
        drivers.addView(ModernUi.text(this,"Applies next time you play.",13,ModernUi.MUTED));
        ModernUi.action(this,drivers,"Import driver ZIP",this::pickDriverZip);
        ModernUi.action(this,drivers,"Advanced Turnip options",()->TurnipSettingsUi.show(this,mDataRoot,gameRunning()));
        mDrivers=new RadioGroup(this);mDrivers.setOnCheckedChangeListener((group,id)->onDriverChecked(id));drivers.addView(mDrivers);
        mDriverNote=ModernUi.text(this,"",13,ModernUi.MUTED);drivers.addView(mDriverNote);

        mDriverPanel=drivers;
        LinearLayout files=new LinearLayout(this);files.setOrientation(LinearLayout.VERTICAL);files.addView(buildInstallCard());ModernUi.action(this,files,"Check game files",()->GameDataCheck.show(this,mDataRoot));
        ModernUi.action(this,files,"Save data",this::showSaveData);ModernUi.action(this,files,"Game file location",this::showGameLocation);ModernUi.action(this,files,"Data-file mods",()->ModOverlayUi.show(this,mDataRoot,gameRunning()));
        mRightScroll=new ScrollView(this);mRightScroll.setFillViewport(true);mRightScroll.addView(files);mFilesPanel=mRightScroll;
    }
    private void refreshAchievementSummary(){if(mAchievementSummary==null)return;try{
        File catalog=new File(mDataRoot,"LibertyRecomp/saves/achievements/catalog.json");if(!catalog.isFile()||catalog.length()>2*1024*1024)return;
        org.json.JSONArray entries=new JSONObject(new String(java.nio.file.Files.readAllBytes(catalog.toPath()),StandardCharsets.UTF_8)).getJSONArray("achievements");int unlocked=0;for(int i=0;i<entries.length();i++)if(entries.getJSONObject(i).optBoolean("unlocked"))unlocked++;
        mAchievementSummary.setText(unlocked+" / "+entries.length()+" unlocked");
    }catch(Exception ignored){mAchievementSummary.setText("Progress unavailable");}}
    private void showAchievements(){
        File catalog=new File(mDataRoot,"LibertyRecomp/saves/achievements/catalog.json");
        if(!catalog.isFile()&&!gameRunning()&&!mBusy&&!Installer.running()&&Installer.installState(mDataRoot)==null){prepareAchievementCatalog();return;}
        AchievementsUi.show(this,mDataRoot,null,gameRunning()?null:this::prepareAchievementCatalog);
    }
    private void prepareAchievementCatalog(){
        if(mBusy||gameRunning()||Installer.running()){toast("Quit the game and finish file operations first.");return;}
        LinearLayout body=new LinearLayout(this);body.setOrientation(LinearLayout.VERTICAL);body.addView(new ProgressBar(this));body.addView(ModernUi.text(this,"Reading the installed game's achievement metadata…",15,ModernUi.TEXT));android.app.AlertDialog progress=ModernUi.dialog(this,"Preparing achievements",body);progress.setCancelable(false);progress.show();
        setBusy(true,"Preparing achievement metadata...");
        new Thread(()->{String error=Installer.prepareAchievements(this,mDataRoot);mMain.post(()->{progress.dismiss();if(isFinishing()||isDestroyed())return;setBusy(false,null);refreshAchievementSummary();if(error==null||error.isEmpty())showAchievements();else toast(error);});},"PrepareAchievements").start();
    }
    private void showDriverPanel(){showPanel("Graphics driver",mDriverPanel);}
    private void showFilesPanel(){showPanel("Game files & saves",mFilesPanel);}
    private void showPanel(String title,View panel){
        if(panel.getParent() instanceof ViewGroup)((ViewGroup)panel.getParent()).removeView(panel);
        ModernUi.dialog(this,title,panel).show();
    }
    private void showSettings(){MobileSettingsUi.graphics(this,mDataRoot,null,()->showLogs());}
    private void showLogs(){
        LinearLayout panel=new LinearLayout(this);panel.setOrientation(LinearLayout.VERTICAL);
        panel.addView(ModernUi.text(this,"Create one report to share when something goes wrong. Normal Play keeps full logging off. The next game replaces the previous log.",14,ModernUi.MUTED));
        LinearLayout launch=new LinearLayout(this);launch.setOrientation(LinearLayout.VERTICAL);panel.addView(launch);
        ModernUi.gridAction(this,launch,"Play with logs",()->{mDebugMode=0;play(true);});
        ModernUi.gridAction(this,launch,"Play with detailed diagnostics",()->{mDebugMode=3;play(true);});
        panel.addView(ModernUi.text(this,"Detailed diagnostics includes short graphics and control captures in the in-game menu. Capturing can temporarily slow the game.",12,ModernUi.MUTED));
        TextView latest=ModernUi.text(this,"",12,ModernUi.MUTED);latest.setPadding(0,dp(12),0,dp(4));panel.addView(latest);
        LinearLayout actions=new LinearLayout(this);actions.setOrientation(LinearLayout.VERTICAL);panel.addView(actions);
        Button share=ModernUi.gridAction(this,actions,"Share report",this::exportLatestLog);
        ModernUi.gridAction(this,actions,"Copy details",()->{android.content.ClipboardManager clipboard=(android.content.ClipboardManager)getSystemService(CLIPBOARD_SERVICE);if(clipboard!=null)clipboard.setPrimaryClip(android.content.ClipData.newPlainText("Grand Theft Auto IV",versionLine()+"\n"+Build.MODEL+" · Android "+Build.VERSION.RELEASE+"\n"+launchSummary()+"\n"+latest.getText()));toast("Details copied.");});
        Runnable refresh=()->{String[] reports=DebugLogArchive.sessions(mDataRoot,getFilesDir());boolean crash=LauncherCrashReport.available(mDataRoot);latest.setText(reports.length==0?(crash?"A launcher crash report is available.":"No saved report yet."):"Latest report: "+reports[0]+(gameRunning()?" · recording":""));share.setEnabled(reports.length>0||crash);};
        ModernUi.gridAction(this,actions,"Delete report",()->{
            if(gameRunning()){toast("Quit the game before deleting its report.");return;}
            AlertDialog[] confirm={null};confirm[0]=ModernUi.dialog(this,"Delete report?",ModernUi.text(this,"Remove the saved log and captures?",14,ModernUi.TEXT),"Cancel","Delete",()->{confirm[0].dismiss();new Thread(()->{String result;try{DebugLogArchive.clear(mDataRoot,getFilesDir());result="Report deleted.";}catch(IOException e){result="Could not delete report: "+e.getMessage();}String message=result;mMain.post(()->{if(!isFinishing()&&!isDestroyed()){refresh.run();toast(message);}});},"DeleteReport").start();});confirm[0].show();
        });refresh.run();ModernUi.dialog(this,"Logs",panel).show();
    }
    private void exportLatestLog(){
        String[] sessions=DebugLogArchive.sessions(mDataRoot,getFilesDir());
        if(sessions.length==0&&!LauncherCrashReport.available(mDataRoot)){toast("Use Play with logs first.");return;}
        mLogSession=sessions.length==0?"launcher":sessions[0];Intent save=new Intent(Intent.ACTION_CREATE_DOCUMENT);save.addCategory(Intent.CATEGORY_OPENABLE);
        save.setType("application/zip");save.putExtra(Intent.EXTRA_TITLE,"Grand Theft Auto IV-"+mLogSession+".zip");
        try{startActivityForResult(save,REQUEST_DEBUG_EXPORT);}catch(Exception e){toast("No file picker is available.");}
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putString("selected_slot",mSelectedSlot);state.putString("log_session",mLogSession);super.onSaveInstanceState(state);
    }
    private boolean gameRunning() {
        ActivityManager manager=(ActivityManager)getSystemService(Context.ACTIVITY_SERVICE);
        if(manager==null)return false;
        java.util.List<ActivityManager.RunningAppProcessInfo> processes=manager.getRunningAppProcesses();
        if(processes!=null)for(ActivityManager.RunningAppProcessInfo info:processes)
            if((getPackageName()+GAME_PROCESS_SUFFIX).equals(info.processName))return true;
        return false;
    }
    private void migrateTouchPreferences() {
        android.content.SharedPreferences old=getSharedPreferences("touch",Context.MODE_PRIVATE);
        if(old.getBoolean("toml_settings_v4",false))return;
        try {
            java.util.Map<String,String> saved=MobileConfig.read(MobileConfig.file(mDataRoot)),changes=new java.util.LinkedHashMap<>();
            if(old.contains("camera")&&!saved.containsKey("gta4_touch_camera"))changes.put("gta4_touch_camera",old.getString("camera","swipe"));
            String[][] names={{"scale","gta4_touch_gamepad_scale"},{"opacity","gta4_touch_gamepad_opacity"},{"sensitivity","gta4_touch_swipe_sensitivity"}};
            for(String[] pair:names)if(old.contains(pair[0])&&!saved.containsKey(pair[1])) {
                float value=old.getFloat(pair[0],1f);if(Float.isFinite(value)&&value>0)changes.put(pair[1],Float.toString(value));
            }
            if(!changes.isEmpty())MobileConfig.update(MobileConfig.file(mDataRoot),changes);
            old.edit().putBoolean("toml_settings_v4",true).apply();
        }catch(IOException|RuntimeException error){Log.w(TAG,"Touch preference migration failed",error);}
    }
    private void showTouchSettings() {
        if(gameRunning()){toast("Open Touch controls from the in-game menu while playing.");return;}
        MobileSettingsUi.touch(this,mDataRoot,null);
    }
    private String mSelectedSlot;
    private static final int REQUEST_SLOT_EXPORT=33,REQUEST_SLOT_IMPORT=34;
    private static final int REQUEST_GAME_TREE=35;
    private void showGameLocation(){
        if(mBusy||gameRunning()){toast("Quit the game and finish the current task first.");return;}
        LinearLayout panel=new LinearLayout(this);panel.setOrientation(LinearLayout.VERTICAL);panel.addView(ModernUi.text(this,"Current location and extraction destination:\n"+Installer.installRoot(mDataRoot)+"\n\nNew installs extract here. Choose a location before installing, or copy the current installation here. Save slots and achievements stay in their existing folder.\n\nPicked folders are copied locally for native streaming; they are not used as a live SAF mount. Folder permission is needed only while copying. Keep this screen open until the copy finishes.",13,ModernUi.MUTED));
        ModernUi.action(this,panel,"Use accessible Android/media folder",()->{try{File target=GameStorage.accessible(this);ModernUi.builder(this).setTitle("Use accessible game folder?").setMessage(target+"\n\nExisting game files are copied and verified first. This needs enough free storage for a second copy. The original remains available.").setPositiveButton("Copy and select",(d,w)->storageOperation(()->GameStorage.switchTo(mDataRoot,target))).setNegativeButton("Cancel",null).show();}catch(IOException e){toast(e.getMessage());}});
        ModernUi.action(this,panel,"Use app data folder",()->storageOperation(()->GameStorage.switchTo(mDataRoot,new File(mDataRoot,"LibertyRecomp"))));
        ModernUi.action(this,panel,"Copy an existing game folder here",()->{Intent pick=new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);pick.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);ModernUi.builder(this).setTitle("Import a local game copy?").setMessage("Choose the folder containing default.xex, or its parent containing game and optionally dlc. A validated copy replaces those folders here. Any replaced files are kept in folder-import-recovery; other app data stays in place.").setNegativeButton("Cancel",null).setPositiveButton("Choose folder",(d,w)->{try{startActivityForResult(pick,REQUEST_GAME_TREE);}catch(Exception e){toast("No folder picker available.");}}).show();});
        ModernUi.dialog(this,"Game file location",panel).show();
    }
    private void storageOperation(SlotTask task){if(mBusy||gameRunning())return;setBusy(true,"Preparing game folder…");new Thread(()->{String result;try{task.run();String catalog=Installer.prepareAchievements(this,mDataRoot);result="Game folder ready. Original files were kept."+(catalog==null||catalog.isEmpty()?"":" Achievement catalog: "+catalog);}catch(IOException|RuntimeException e){result="Game folder operation did not finish: "+e.getMessage();}String value=result;mMain.post(()->{setBusy(false,null);toast(value);refreshInstall();refreshStatus();});},"GameStorage").start();}
    private void showSaveData() {
        if(mBusy)return;if(gameRunning()){toast("Quit the game before managing saves.");return;}
        ModernUi.builder(this).setTitle("Save data").setItems(new String[]{"Manage individual slots","Export all saves & achievements","Import full backup"},(dialog,which)->{if(which==0)showSaveSlots();else if(which==1)pickSaveDocument(true);else ModernUi.builder(this).setTitle("Restore full backup?").setMessage("Validate and replace included save data, keeping a recovery copy. Older save-only backups preserve achievements.").setPositiveButton("Choose ZIP",(d,w)->pickSaveDocument(false)).setNegativeButton("Cancel",null).show();}).show();
    }
    private void showSaveSlots(){
        if(mBusy||gameRunning())return;setBusy(true,"Reading save slots…");new Thread(()->{try{java.util.List<SaveData.Slot> slots=SaveData.slots(SaveData.root(mDataRoot));mMain.post(()->{setBusy(false,null);if(slots.isEmpty()){toast("No save slots found. Make an in-game save first.");return;}String[] labels=new String[slots.size()];for(int i=0;i<labels.length;i++){SaveData.Slot slot=slots.get(i);labels[i]=slot.label()+"\n"+slot.details();}
        ModernUi.builder(this).setTitle("Individual save slots").setItems(labels,(d,index)->{mSelectedSlot=slots.get(index).relative;ModernUi.builder(this).setTitle(slots.get(index).label()).setItems(new String[]{"Back up this slot","Restore this slot from ZIP","Delete this slot"},(choice,action)->{if(action<2)pickSlotDocument(action==0);else ModernUi.builder(this).setTitle("Delete selected slot?").setMessage("Only this save package and its header are removed. Other slots and achievements are preserved.").setPositiveButton("Delete",(x,w)->slotOperation(()->SaveData.deleteSlot(SaveData.root(mDataRoot),mSelectedSlot),"Selected save removed.")).setNegativeButton("Cancel",null).show();}).show();}).show();});}catch(IOException e){mMain.post(()->{setBusy(false,null);toast(e.getMessage());});}},"ReadSaveSlots").start();
    }
    private interface SlotTask{void run()throws IOException;}
    private void slotOperation(SlotTask work,String message){if(mBusy||gameRunning()){toast("Quit the game and finish the current task first.");return;}setBusy(true,"Updating selected slot…");new Thread(()->{String result;try{work.run();result=message;}catch(IOException e){result="Save operation failed: "+e.getMessage();}String value=result;mMain.post(()->{setBusy(false,null);toast(value);refreshAchievementSummary();});},"ManageSaveSlot").start();}
    private void pickSlotDocument(boolean export){Intent i=new Intent(export?Intent.ACTION_CREATE_DOCUMENT:Intent.ACTION_OPEN_DOCUMENT);i.addCategory(Intent.CATEGORY_OPENABLE);i.setType("application/zip");if(export)i.putExtra(Intent.EXTRA_TITLE,"Grand Theft Auto IV-slot-"+new File(mSelectedSlot).getName()+".zip");try{startActivityForResult(i,export?REQUEST_SLOT_EXPORT:REQUEST_SLOT_IMPORT);}catch(Exception e){toast("No file picker available.");}}
    private void pickSaveDocument(boolean export) {
        Intent intent=new Intent(export?Intent.ACTION_CREATE_DOCUMENT:Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);intent.setType("application/zip");
        if(export)intent.putExtra(Intent.EXTRA_TITLE,"Grand Theft Auto IV-saves.zip");
        try{startActivityForResult(intent,export?REQUEST_SAVE_EXPORT:REQUEST_SAVE_IMPORT);}
        catch(Exception error){toast("No file picker is available.");}
    }
    private android.widget.SeekBar touchSlider(LinearLayout panel,String name,int min,int max,float value) {
        TextView label=new TextView(this);panel.addView(label);
        android.widget.SeekBar slider=new android.widget.SeekBar(this);slider.setMax(max-min);
        slider.setProgress(Math.max(0,Math.min(max-min,Math.round(value*100)-min)));
        label.setText(name+": "+(slider.getProgress()+min)+"%");
        slider.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(android.widget.SeekBar bar,int progress,boolean user) { label.setText(name+": "+(progress+min)+"%"); }
            public void onStartTrackingTouch(android.widget.SeekBar bar) {}
            public void onStopTrackingTouch(android.widget.SeekBar bar) {}
        });panel.addView(slider);return slider;
    }

    private String versionLine() {
        String version = "?";
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            version = info.versionName;
        } catch (Exception ignored) {
        }
        // The chip model is only known from Android 12 on.
        String soc = Build.VERSION.SDK_INT >= 31 ? Build.SOC_MODEL : null;
        String gpu = readFirstLine(new File("/sys/class/kgsl/kgsl-3d0/gpu_model"));
        return "v" + version + "  ·  " + Build.MODEL
                + (soc != null && !soc.isEmpty() && !"unknown".equals(soc) ? "  ·  " + soc : "")
                + (gpu != null ? "  ·  " + gpu : "");
    }

    // ------------------------------------------------------------- game state

    private void refreshStatus() {
        if(mLaunchSummary!=null)mLaunchSummary.setText(launchSummary());
        File game = new File(Installer.installRoot(mDataRoot), "game");
        String[] installed = game.list();
        // The installer's own check once it is loaded; before that, a quick look.
        boolean installedNow = mInstallerReady ? mInstalled
                : installed != null && installed.length > 0;
        if (installedNow) {
            mStatus.setText("Game installed"+observedCompletion());
        } else {
            File[] sources = new File(mDataRoot, "install").listFiles();
            boolean disc = false;
            boolean update = false;
            for (File file : sources != null ? sources : new File[0]) {
                if (!file.isFile() || file.getName().startsWith(".")) continue;
                if (file.getName().toLowerCase(Locale.ROOT).endsWith(".iso")) disc = true;
                else update = true;
            }
            if (disc && update) {
                mStatus.setText("Game files found in install/. Open Game files and press Install.");
            } else {
                mStatus.setText("Game not installed. Choose the disc image and Title Update 8 "
                        + "in Game files and press Install.");
            }
        }
        String result = null;
        File report = new File(mDataRoot, "last_launch.txt");
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(report), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("result: cannot start: ")) {
                    result = line.substring("result: cannot start: ".length());
                }
            }
        } catch (IOException ignored) {
        }
        mLastLaunch.setText(result != null ? "Last launch failed: " + result : "");
        mLastLaunch.setVisibility(result != null ? View.VISIBLE : View.GONE);
    }

    // ---------------------------------------------------------------- crashes

    private LinearLayout mCrashCard;
    private TextView mCrashText;
    private CrashReports.Report mCrash;

    /** A red card that says where the last crash report was saved, with Share. */
    private View buildCrashCard() {
        mCrashCard = new LinearLayout(this);
        mCrashCard.setOrientation(LinearLayout.VERTICAL);
        mCrashCard.setPadding(dp(14), dp(10), dp(14), dp(10));
        android.graphics.drawable.GradientDrawable background = rounded(0x33FF5A5A, dp(10));
        background.setStroke(dp(2), 0xFFFF5A5A);
        mCrashCard.setBackground(background);
        TextView title = text("The game crashed - a crash report was saved", 15,
                R.color.picker_text);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        mCrashCard.addView(title);
        mCrashText = text("", 12, R.color.picker_muted);
        mCrashCard.addView(mCrashText, matchWrap(dp(4)));
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        Button share = button("Share report", false);
        share.setOnClickListener(v -> shareCrash());
        actions.addView(share, new LinearLayout.LayoutParams(0, dp(44), 1f));
        Button dismiss = button("Dismiss", false);
        dismiss.setOnClickListener(v -> {
            if (mCrash != null) CrashReports.dismiss(this, mCrash);
            mCrash = null;
            mCrashCard.setVisibility(View.GONE);
        });
        LinearLayout.LayoutParams dismissParams = new LinearLayout.LayoutParams(dp(110), dp(44));
        dismissParams.leftMargin = dp(10);
        actions.addView(dismiss, dismissParams);
        mCrashCard.addView(actions, matchWrap(dp(8)));
        mCrashCard.setVisibility(View.GONE);
        return mCrashCard;
    }

    private void refreshCrash() {
        new Thread(() -> {
            CrashReports.Report report = CrashReports.collect(this, mDataRoot);
            mMain.post(() -> {
                mCrash = report;
                if (report == null) {
                    mCrashCard.setVisibility(View.GONE);
                    return;
                }
                mCrashText.setText(report.headline + "\n\nSaved to Android/data/" + getPackageName()
                        + "/files/crash_reports/" + report.file.getName()
                        + "\nPlease attach it to an issue on GitHub (vaduur/LibertyRecompAndroid), "
                        + "or press Share report to send it from here.");
                mCrashCard.setVisibility(View.VISIBLE);
            });
        }, "CrashReports").start();
    }

    private void shareCrash() {
        if (mCrash == null) return;
        String text = mCrash.text;
        if (text.length() > 100000) text = text.substring(0, 100000) + "\n... (truncated)";
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_SUBJECT, "Liberty Recompiled crash report: " + mCrash.headline);
        send.putExtra(Intent.EXTRA_TEXT, text);
        try {
            startActivity(Intent.createChooser(send, "Share crash report"));
        } catch (Exception e) {
            toast("No app to share with. The report is in " + mCrash.file.getAbsolutePath());
        }
    }

    // ----------------------------------------------------------- installation

    private boolean mInstallerReady;
    private boolean mInstalled;
    private boolean mExpanded;
    private final String[] mSources = new String[SOURCE_LABELS.length];
    private final TextView[] mSourceValues = new TextView[SOURCE_LABELS.length];
    private Installer.Inspection mInspection;
    private boolean mInspecting;
    private TextView mInstallTitle;
    private TextView mInstallNote;
    private TextView mInspectionText;
    private LinearLayout mInstallBody;
    private LinearLayout mSourceRows;
    private ScrollView mRightScroll;
    private Button mExpand;
    private Button mInstall;
    private Button mCancelInstall;
    private ProgressBar mProgress;
    private TextView mProgressText;

    private View buildInstallCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(12), dp(16), dp(12));
        card.setBackground(rounded(color(R.color.picker_card), dp(10)));

        mInstallTitle = text("Game", 18, R.color.picker_text);
        mInstallTitle.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(mInstallTitle);
        mInstallNote = text("Checking the installation...", 12, R.color.picker_muted);
        card.addView(mInstallNote, matchWrap(dp(2)));

        mExpand = button("Reinstall or add episodes", false);
        mExpand.setOnClickListener(v -> {
            mExpanded = true;
            refreshInstall();
        });
        card.addView(mExpand, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));
        ((LinearLayout.LayoutParams) mExpand.getLayoutParams()).topMargin = dp(10);

        mInstallBody = new LinearLayout(this);
        mInstallBody.setOrientation(LinearLayout.VERTICAL);
        mSourceRows = new LinearLayout(this);
        mSourceRows.setOrientation(LinearLayout.VERTICAL);
        mInstallBody.addView(mSourceRows, matchWrap(0));
        for (int i = 0; i < SOURCE_LABELS.length; ++i) {
            final int index = i;
            TextView label = text(SOURCE_LABELS[i], 14, R.color.picker_text);
            mSourceRows.addView(label, matchWrap(dp(12)));
            mSourceValues[i] = text("Not selected", 12, R.color.picker_muted);
            mSourceRows.addView(mSourceValues[i], matchWrap(dp(2)));
            if (i == SOURCE_GAME) {
                mInspectionText = text("", 12, R.color.picker_muted);
                mSourceRows.addView(mInspectionText, matchWrap(dp(2)));
            }
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            Button choose = button("Choose file...", false);
            choose.setOnClickListener(v -> chooseSource(index));
            row.addView(choose, new LinearLayout.LayoutParams(0, dp(44), 1f));
            Button clear = button("Clear", false);
            clear.setOnClickListener(v -> setSource(index, null));
            LinearLayout.LayoutParams clearParams = new LinearLayout.LayoutParams(dp(100), dp(44));
            clearParams.leftMargin = dp(10);
            row.addView(clear, clearParams);
            mSourceRows.addView(row, matchWrap(dp(6)));
        }

        mProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        mProgress.setMax(1000);
        mInstallBody.addView(mProgress, matchWrap(dp(14)));
        mProgressText = text("", 12, R.color.picker_muted);
        mInstallBody.addView(mProgressText, matchWrap(dp(2)));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        mInstall = button("Install", true);
        mInstall.setOnClickListener(v -> startInstall());
        actions.addView(mInstall, new LinearLayout.LayoutParams(0, dp(52), 1f));
        mCancelInstall = button("Cancel", false);
        mCancelInstall.setOnClickListener(v -> {
            Installer.cancel();
            mProgressText.setText("Cancelling...");
        });
        LinearLayout.LayoutParams cancelParams = new LinearLayout.LayoutParams(dp(120), dp(52));
        cancelParams.leftMargin = dp(10);
        actions.addView(mCancelInstall, cancelParams);
        mInstallBody.addView(actions, matchWrap(dp(12)));

        mInstallBody.addView(text("Files can be picked anywhere on the device storage or an "
                + "SD card (the app asks for file access once). Alternatively copy them into "
                + "Android/data/" + getPackageName() + "/files/install/ - they are picked up "
                + "automatically.", 12, R.color.picker_muted), matchWrap(dp(10)));
        card.addView(mInstallBody, matchWrap(0));
        return card;
    }

    /** Re-reads the installation state and the install/ folder, then redraws. */
    private void refreshInstall() {
        if (!mInstallerReady) {
            mInstallTitle.setText("Game");
            mInstallNote.setText(Installer.loadError() == null ? "Checking the installation..."
                    : "The installer is unavailable (" + Installer.loadError() + "). The game "
                    + "installs itself on Play from the install/ folder.");
            mExpand.setVisibility(View.GONE);
            mInstallBody.setVisibility(View.GONE);
            return;
        }
        if (Installer.running()) {
            showInstallProgress();
            return;
        }
        new Thread(() -> {
            String reason = Installer.installState(mDataRoot);
            mMain.post(() -> {
                mInstalled = reason == null;
                preselectFromInstallFolder();
                updateInstallViews(reason);
                refreshStatus();
            });
        }, "InstallState").start();
    }

    private void updateInstallViews(String reason) {
        boolean running = Installer.running();
        mInstallTitle.setText(mInstalled ? "Game installed" : "Install the game");
        mInstallNote.setText(mInstalled
                ? "GTA IV with Title Update 8 is installed and ready."
                : "You need your own USA disc image and Title Update 8 (0.0.8.5)."
                        + (reason != null && !reason.equals("not installed")
                        && new File(Installer.installRoot(mDataRoot), "game").exists()
                        ? "\nCurrent installation: " + reason : ""));
        boolean showBody = !mInstalled || mExpanded || running;
        mExpand.setVisibility(showBody ? View.GONE : View.VISIBLE);
        mInstallBody.setVisibility(showBody ? View.VISIBLE : View.GONE);
        for (int i = 0; i < SOURCE_LABELS.length; ++i) {
            mSourceValues[i].setText(mSources[i] != null ? mSources[i] : "Not selected");
        }
        if (mInspecting) {
            mInspectionText.setText("Checking the disc image...");
            mInspectionText.setTextColor(0xFFFFC840);
        } else if (mInspection != null && mSources[SOURCE_GAME] != null) {
            mInspectionText.setText(mInspection.summary);
            mInspectionText.setTextColor(mInspection.supported ? 0xFF5AE673 : 0xFFFF5A5A);
        } else {
            mInspectionText.setText("");
        }
        boolean gameReady = mSources[SOURCE_GAME] != null && mInspection != null
                && mInspection.supported && mSources[SOURCE_UPDATE] != null;
        boolean episodesOnly = mInstalled && mSources[SOURCE_GAME] == null
                && mSources[SOURCE_UPDATE] == null
                && (mSources[SOURCE_TLAD] != null || mSources[SOURCE_TBOGT] != null);
        boolean canInstall = !running && !mInspecting && (gameReady || episodesOnly);
        mInstall.setEnabled(canInstall);
        mInstall.setAlpha(canInstall ? 1f : 0.4f);
        mInstall.setText(episodesOnly ? "Install episodes" : "Install");
        mCancelInstall.setVisibility(running ? View.VISIBLE : View.GONE);
        mSourceRows.setVisibility(running ? View.GONE : View.VISIBLE);
        mInstall.setVisibility(running ? View.GONE : View.VISIBLE);
        mProgress.setVisibility(running ? View.VISIBLE : View.GONE);
        if (!running) mProgressText.setText("");
        mPlay.setAlpha(mInstalled && !running ? 1f : 0.5f);
    }

    /** Sources found in files/install/ fill empty rows: the first .iso and the largest other file. */
    private void preselectFromInstallFolder() {
        if (mSources[SOURCE_GAME] != null || mSources[SOURCE_UPDATE] != null) return;
        File[] files = new File(mDataRoot, "install").listFiles();
        if (files == null) return;
        File disc = null;
        File update = null;
        for (File file : files) {
            if (!file.isFile() || file.getName().startsWith(".")) continue;
            if (file.getName().toLowerCase(Locale.ROOT).endsWith(".iso")) {
                if (disc == null) disc = file;
            } else if (update == null || file.length() > update.length()) {
                update = file;
            }
        }
        if (disc == null && update == null) return;
        if (update != null) mSources[SOURCE_UPDATE] = update.getAbsolutePath();
        if (disc != null) setSource(SOURCE_GAME, disc.getAbsolutePath());
    }

    private void setSource(int index, String path) {
        mSources[index] = path;
        if (index == SOURCE_GAME) {
            mInspection = null;
            if (path != null) {
                mInspecting = true;
                new Thread(() -> {
                    Installer.Inspection inspection = Installer.inspect(path);
                    mMain.post(() -> {
                        if (path.equals(mSources[SOURCE_GAME])) {
                            mInspection = inspection;
                            mInspecting = false;
                            updateInstallViews(null);
                        }
                    });
                }, "InspectSource").start();
            } else {
                mInspecting = false;
            }
        }
        updateInstallViews(null);
    }

    @SuppressWarnings("deprecation")
    private void chooseSource(int index) {
        if (!Installer.hasFileAccess(this)) {
            ModernUi.builder(this)
                    .setTitle("Allow file access")
                    .setMessage("To read the game files from anywhere on this device, Liberty "
                            + "Recompiled needs access to all files. Android opens the setting "
                            + "next; enable it and come back.\n\nWithout it, copy the files into "
                            + "Android/data/" + getPackageName() + "/files/install/ instead.")
                    .setPositiveButton("Open setting", (d, w) -> Installer.requestFileAccess(this, 2))
                    .setNegativeButton("Cancel", null)
                    .show();
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        try {
            startActivityForResult(intent, REQUEST_SOURCE + index);
        } catch (Exception e) {
            toast("No file picker is available on this device.");
        }
    }

    private void onSourcePicked(int index, Uri uri) {
        String path = Installer.pathFromUri(this, uri);
        if (path == null) {
            toast("This file has no path on the device (cloud storage?). Pick it from the "
                    + "device storage or an SD card.");
            return;
        }
        if (!new File(path).canRead()) {
            toast("Cannot read " + path + ". Check that file access is allowed.");
            return;
        }
        setSource(index, path);
    }

    private void startInstall() {
        boolean episodesOnly = mSources[SOURCE_GAME] == null;
        if (!Installer.start(mSources[SOURCE_GAME], mSources[SOURCE_UPDATE], mSources[SOURCE_TLAD],
                mSources[SOURCE_TBOGT], mDataRoot)) {
            toast("An installation is already running.");
            return;
        }
        Log.i(TAG, "installation started" + (episodesOnly ? " (episodes only)" : ""));
        showInstallProgress();
        mRightScroll.post(() -> mRightScroll.smoothScrollTo(0, 0));
        mCancelInstall.requestFocus();
    }

    private void showInstallProgress() {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        updateInstallViews(null);
        mInstallTitle.setText("Installing...");
        mInstallNote.setText("Keep the app open. This takes several minutes.");
        long[] progress = Installer.progress();
        long copied = progress[0];
        long total = progress[1];
        mProgress.setProgress(total > 0 ? (int) Math.min(1000, copied * 1000 / total) : 0);
        mProgressText.setText(total > 0
                ? String.format(Locale.ROOT, "%.1f of %.1f GB (%d%%)", copied / 1e9, total / 1e9,
                copied * 100 / total)
                : "Checking the sources...");
        mStatus.setText(total > 0
                ? String.format(Locale.ROOT, "Installing the game... %d%%", copied * 100 / total)
                : "Installing the game...");
        if (Installer.running()) {
            mMain.postDelayed(this::showInstallProgress, 300);
            return;
        }
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        String result = Installer.takeResult();
        if (result != null && result.isEmpty()) {
            toast("Installation complete. Press Play.");
            Arrays.fill(mSources, null);
            mInspection = null;
            mExpanded = false;
            refreshInstall();
            refreshAchievementSummary();
            mPlay.requestFocus();
        } else {
            if (result != null) {
                ModernUi.builder(this)
                        .setTitle("Installation failed")
                        .setMessage(result)
                        .setPositiveButton("OK", null)
                        .show();
            }
            refreshInstall();
        }
    }

    // ---------------------------------------------------------------- drivers

    private File customRoot() {
        return new File(mDataRoot, "drivers");
    }

    private void refreshDrivers() {
        if(!mBusy&&!gameRunning())try{DriverPackages.recoverAll(customRoot());}
        catch(IOException error){Log.w(TAG,"Driver recovery could not finish",error);}
        String current = currentDriverMode();
        mDrivers.setOnCheckedChangeListener(null);
        mDrivers.clearCheck();
        mDrivers.removeAllViews();
        mDriverModes.clear();mDriverTrash.clear();
        String renderer=GpuInfo.renderer();
        addDriver(DriverBridge.AUTO,"Automatic","Bundled Turnip for admitted Adreno GPUs; System otherwise");
        addDriver(DriverBridge.SYSTEM,"System driver","The device's Vulkan driver; actual required features are checked before use");
        java.util.List<BundledDrivers.Bundle> bundles=new java.util.ArrayList<>(BundledDrivers.ALL.values());
        bundles.sort(java.util.Comparator.comparing(bundle->bundle.label));
        for(BundledDrivers.Bundle bundle:bundles)if(DriverPolicy.supports(bundle.mode,renderer,Build.VERSION.SDK_INT))
            addDriver(bundle.mode,bundle.label,DriverPolicy.reason(bundle.mode,renderer,Build.VERSION.SDK_INT));
        java.util.List<File> unavailable=new java.util.ArrayList<>();
        File[] packages=customRoot().listFiles();
        if(packages!=null){
            Arrays.sort(packages);
            for(File dir:packages){
                if(!dir.isDirectory()||dir.getName().startsWith(".")||!hasLibrary(dir))continue;
                JSONObject meta=readMeta(dir);
                int minimum=meta==null?29:meta.optInt("minApi",29);
                if(Build.VERSION.SDK_INT<minimum){unavailable.add(dir);continue;}
                String name=meta==null?dir.getName():meta.optString("name",dir.getName());
                String details=meta==null?"Imported; device support is unverified":join(meta.optString("description"),meta.optString("driverVersion"),meta.optString("author").isEmpty()?"":"by "+meta.optString("author"));
                addDriver(DriverBridge.CUSTOM_PREFIX+dir.getName(),name,details.isEmpty()?"Imported; feature checks run before use":details);
            }
        }
        for(BundledDrivers.Bundle bundle:bundles)if(!DriverPolicy.supports(bundle.mode,renderer,Build.VERSION.SDK_INT)){
            RadioButton choice=addDriver(bundle.mode,bundle.label,DriverPolicy.reason(bundle.mode,renderer,Build.VERSION.SDK_INT));choice.setEnabled(false);
        }
        for(File dir:unavailable){
            JSONObject meta=readMeta(dir);
            RadioButton choice=addDriver(DriverBridge.CUSTOM_PREFIX+dir.getName(),meta==null?dir.getName():meta.optString("name",dir.getName()),"Requires Android API "+(meta==null?29:meta.optInt("minApi",29)));
            choice.setEnabled(false);
        }
        int index = mDriverModes.indexOf(current);
        if (index < 0) index = 0;
        mDrivers.check(index + 1);
        mDrivers.setOnCheckedChangeListener((group, id) -> onDriverChecked(id));
        updateDriverNote(index);
    }

    private RadioButton addDriver(String mode, String name, String details) {
        mDriverModes.add(mode);
        RadioButton button = new RadioButton(this);
        button.setId(mDriverModes.size());
        if (details.length() > 80) details = details.substring(0, 77).trim() + "...";
        android.text.SpannableStringBuilder label = new android.text.SpannableStringBuilder(name);
        label.append('\n');
        int start = label.length();
        label.append(details);
        label.setSpan(new android.text.style.RelativeSizeSpan(0.8f), start, label.length(), 0);
        label.setSpan(new android.text.style.ForegroundColorSpan(color(R.color.picker_muted)),
                start, label.length(), 0);
        button.setText(label);
        button.setTextColor(color(R.color.picker_text));
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        button.setPadding(dp(6), dp(8), dp(6), dp(8));
        button.setBackground(focusBackground(Color.TRANSPARENT));
        if(mode.startsWith(DriverBridge.CUSTOM_PREFIX)){
            LinearLayout row=new LinearLayout(this);row.setGravity(Gravity.CENTER_VERTICAL);row.setBaselineAligned(false);
            row.addView(button,new LinearLayout.LayoutParams(0,-2,1));button.setOnClickListener(v->mDrivers.check(button.getId()));
            Button trash=ModernUi.iconButton(this,"trash","Delete "+name);trash.setVisibility(View.INVISIBLE);trash.setOnClickListener(v->confirmRemoveDriver(mode,name));row.addView(trash,new LinearLayout.LayoutParams(dp(40),dp(40)));mDriverTrash.put(mode,trash);
            mDrivers.addView(row,new RadioGroup.LayoutParams(-1,-2));
        }else mDrivers.addView(button,new RadioGroup.LayoutParams(-1,-2));
        return button;
    }

    private void onDriverChecked(int id) {
        int index = id - 1;
        if (index < 0 || index >= mDriverModes.size()) return;
        if(gameRunning()){toast("Quit the game before changing drivers.");refreshDrivers();return;}
        if(!writeDriverMode(mDriverModes.get(index))){refreshDrivers();return;}
        updateDriverNote(index);
    }

    private void updateDriverNote(int index) {
        String mode = index >= 0 && index < mDriverModes.size() ? mDriverModes.get(index) : "";
        for(java.util.Map.Entry<String,View> entry:mDriverTrash.entrySet())entry.getValue().setVisibility(entry.getKey().equals(mode)?View.VISIBLE:View.INVISIBLE);
        for(int i=0;i<mDrivers.getChildCount();i++){View child=mDrivers.getChildAt(i);if(child instanceof LinearLayout){RadioButton radio=(RadioButton)((LinearLayout)child).getChildAt(0);radio.setChecked(radio.getId()==index+1);}}
        mDriverNote.setText((GpuInfo.renderer().isEmpty() ? "GPU could not be identified" : GpuInfo.renderer())+(BundledDrivers.ALL.containsKey(mode)?"\n"+DriverPolicy.reason(mode,GpuInfo.renderer(),Build.VERSION.SDK_INT):""));
        try{
            java.util.Properties observed=DriverState.observation(mDataRoot,mode);
            if(observed.containsKey("observed")){
                JSONObject status=new JSONObject(observed.getProperty("native","{}"));
                String reason=status.optString("selection_error",status.optString("fallback_from",status.optString("error","")));
                mDriverNote.append("\nLast observed: "+observed.getProperty("loaded","unknown")+" · "+new java.util.Date(Long.parseLong(observed.getProperty("observed","0")))+(reason.isEmpty()?"":"\n"+reason));
                JSONObject gpu=status.optJSONObject("render_device");
                if(gpu!=null)mDriverNote.append("\nRendered on "+gpu.optString("name")+" · "+gpu.optString("driver_info",gpu.optString("driver_name","")));
                else{org.json.JSONArray devices=status.optJSONArray("devices");if(devices!=null)for(int i=0;i<devices.length();i++){JSONObject probe=devices.optJSONObject(i);if(probe!=null)mDriverNote.append("\nProbe: "+probe.optString("name")+(probe.optString("missing_features").isEmpty()?"":" · Missing "+probe.optString("missing_features"))+(probe.optString("compatibility_warnings").isEmpty()?"":"\n"+probe.optString("compatibility_warnings")));}}
                if(Build.FINGERPRINT.equals(status.optString("device_fingerprint"))&&mode.equals(DriverState.lastWorking(mDataRoot,Build.FINGERPRINT,Build.VERSION.SDK_INT)))mDriverNote.append("\nPreviously published frames on this device. Visual correctness and matched performance remain separate checks.");
            }
        }catch(Exception ignored){}

    }

    private String currentDriverMode() {
        String line = DriverState.readChoice(mDataRoot);
        String lower = line.toLowerCase(Locale.ROOT);
        if (lower.equals(DriverBridge.AUTO) || BundledDrivers.ALL.containsKey(lower)) return lower;
        if (lower.equals(DriverBridge.SYSTEM)) return DriverBridge.SYSTEM;
        if (lower.startsWith(DriverBridge.CUSTOM_PREFIX)) {
            return DriverBridge.CUSTOM_PREFIX + line.substring(DriverBridge.CUSTOM_PREFIX.length()).trim();
        }
        return DriverBridge.AUTO;
    }

    private boolean writeDriverMode(String mode) {
        try {DriverState.choose(mDataRoot,mode);return true;}
        catch(IOException e){Log.e(TAG,"writing driver choice failed",e);toast("Could not save the driver choice: "+e.getMessage());return false;}
    }

    private void confirmRemoveDriver(String mode,String name){
        if(mBusy){toast("Finish the current task first.");return;}
        if(!mode.startsWith(DriverBridge.CUSTOM_PREFIX))return;
        ModernUi.builder(this).setTitle("Delete driver?").setMessage("Remove "+name+"? Automatic selection will be used next time you play.")
            .setNegativeButton("Cancel",null).setPositiveButton("Delete",(d,w)->{
                if(mBusy){toast("Finish the current task first.");return;}
                if(gameRunning()){toast("Quit the game before deleting a driver.");return;}
                File root=customRoot(),dir=new File(root,mode.substring(DriverBridge.CUSTOM_PREFIX.length()));
                try{if(!dir.getCanonicalFile().getParentFile().equals(root.getCanonicalFile()))throw new IOException("Invalid driver path");DriverState.forget(mDataRoot,mode);DriverPackages.delete(dir);if(mode.equals(currentDriverMode()))writeDriverMode(DriverBridge.AUTO);refreshDrivers();refreshStatus();toast("Driver deleted.");}
                catch(IOException error){toast("Could not delete driver: "+error.getMessage());}
            }).show();
    }

    @SuppressWarnings("deprecation")
    private void pickDriverZip() {
        if(mBusy||gameRunning()){toast("Quit the game and finish the current task before importing a driver.");return;}
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[] {
                "application/zip", "application/x-zip-compressed", "application/octet-stream"});
        try {
            startActivityForResult(intent, REQUEST_DRIVER_ZIP);
        } catch (Exception e) {
            toast("No file picker is available on this device.");
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if(requestCode==REQUEST_GAME_TREE){if(resultCode==RESULT_OK&&data!=null&&data.getData()!=null){final Uri uri=data.getData();storageOperation(()->GameStorage.importTree(this,mDataRoot,uri));}return;}
        if(requestCode==REQUEST_SLOT_EXPORT||requestCode==REQUEST_SLOT_IMPORT){if(resultCode!=RESULT_OK||data==null||data.getData()==null)return;if(mSelectedSlot==null){toast("Select the save slot again.");return;}final String selected=mSelectedSlot;final Uri uri=data.getData();slotOperation(()->{File root=SaveData.root(mDataRoot);if(requestCode==REQUEST_SLOT_EXPORT){try(OutputStream out=getContentResolver().openOutputStream(uri)){if(out==null)throw new IOException("Cannot open destination.");SaveData.exportSlot(root,selected,out);}}else{try(InputStream in=getContentResolver().openInputStream(uri)){if(in==null)throw new IOException("Cannot open backup.");SaveData.importSlot(root,selected,in);}}},requestCode==REQUEST_SLOT_EXPORT?"Selected slot backed up.":"Selected slot restored.");return;}
        if(requestCode==REQUEST_SAVE_EXPORT||requestCode==REQUEST_SAVE_IMPORT) {
            if(resultCode!=RESULT_OK||data==null||data.getData()==null)return;
            if(gameRunning()){toast("Quit the game before managing saves.");return;}
            final Uri uri=data.getData();setBusy(true,requestCode==REQUEST_SAVE_EXPORT?"Exporting saves and achievements...":"Importing backup...");
            new Thread(()->{
                String result;
                try {
                    File root=SaveData.root(mDataRoot);
                    if(requestCode==REQUEST_SAVE_EXPORT)try(java.io.OutputStream out=getContentResolver().openOutputStream(uri)) {
                        if(out==null)throw new IOException("Cannot open export file");SaveData.exportZip(root,out);
                    }else try(java.io.InputStream in=getContentResolver().openInputStream(uri)) {
                        if(in==null)throw new IOException("Cannot open save ZIP");SaveData.importZip(root,in);
                    }
                    result=requestCode==REQUEST_SAVE_EXPORT?"Saves and achievements exported.":"Backup imported. Replaced data was kept locally.";
                }catch(IOException|RuntimeException error){result="Save operation failed: "+error.getMessage();}
                final String message=result;mMain.post(()->{setBusy(false,null);toast(message);refreshAchievementSummary();});
            },"ManageSaves").start();return;
        }
        if(requestCode==REQUEST_DEBUG_EXPORT) {
            if(resultCode==RESULT_OK && data!=null && data.getData()!=null) {
                final Uri uri=data.getData();setBusy(true,"Exporting logs...");
                new Thread(()->{
                    String result;
                    try(java.io.OutputStream output=getContentResolver().openOutputStream(uri)) {
                        if(output==null)throw new IOException("Cannot open the selected file");
                        DebugLogArchive.write(output,mDataRoot,getFilesDir(),mLogSession);result="Debug logs exported.";
                    }catch(IOException|RuntimeException error){result="Log export failed: "+error.getMessage();}
                    final String message=result;mMain.post(()->{setBusy(false,null);toast(message);});
                },"ExportDebugLogs").start();
            }
            return;
        }
        if (requestCode >= REQUEST_SOURCE && requestCode < REQUEST_SOURCE + SOURCE_LABELS.length) {
            if (resultCode == RESULT_OK && data != null) {
                onSourcePicked(requestCode - REQUEST_SOURCE, data.getData());
            }
            return;
        }
        if (requestCode != REQUEST_DRIVER_ZIP || resultCode != RESULT_OK || data == null
                || data.getData() == null) {
            return;
        }
        Uri uri = data.getData();
        if(mBusy||gameRunning()){toast("Quit the game and finish the current task before importing a driver.");return;}
        setBusy(true, "Importing driver...");
        new Thread(() -> {
            String message;
            String mode = null;
            try {
                mode = importDriver(uri);
                message = "Driver imported and selected.";
            } catch (IOException | RuntimeException e) {
                Log.e(TAG, "driver import failed", e);
                message = "Import failed: " + e.getMessage();
            }
            final String finalMessage = message;
            final String finalMode = mode;
            mMain.post(() -> {
                setBusy(false, null);
                boolean selected=finalMode==null||writeDriverMode(finalMode);
                refreshDrivers();
                toast(selected?finalMessage:"Driver imported; the selection could not be saved.");
            });
        }, "DriverImport").start();
    }

    /** Unpacks a driver zip into files/drivers/NAME/ and returns "custom:NAME". */
    private String importDriver(Uri uri) throws IOException {
        if(gameRunning())throw new IOException("Quit the game before importing a driver.");
        File root=customRoot(),staging=null;
        DriverPackages.recoverAll(root);
        try {
        try (InputStream raw = getContentResolver().openInputStream(uri)) {
            if (raw == null) throw new IOException("the file could not be opened");
            staging=DriverPackages.stage(root,raw,MAX_DRIVER_BYTES);
        }
        File[] libraries=staging.listFiles((dir,name)->name.endsWith(".so"));
        if (libraries==null||libraries.length==0) {
            throw new IOException("no driver library (.so) in the zip");
        }
        JSONObject meta = readMeta(staging);
        if(new File(staging,"meta.json").exists()&&meta==null)throw new IOException("Invalid driver metadata.");
        String library = meta != null ? meta.optString("libraryName", "") : "";
        if (!library.isEmpty() && (!DriverPackages.filename(library)||!library.endsWith(".so")||!new File(staging, library).isFile())) {
            throw new IOException("Invalid or missing driver library in meta.json.");
        }
        if (library.isEmpty() && libraries.length != 1) {
            throw new IOException("several .so files and no meta.json saying which is the driver");
        }
        String base = meta != null && !meta.optString("name").isEmpty()
                ? meta.optString("name") : displayName(uri);
        String name = sanitize(base);
        String mode=DriverBridge.CUSTOM_PREFIX+name;
        DriverState.forget(mDataRoot,mode);
        DriverPackages.activate(root,name,staging);
        Log.i(TAG, "imported driver " + name);
        return DriverBridge.CUSTOM_PREFIX + name;
        } finally { if(staging!=null)DriverPackages.delete(staging); }
    }

    private String displayName(Uri uri) {
        String name = null;
        try (Cursor cursor = getContentResolver().query(uri,
                new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) name = cursor.getString(0);
        } catch (RuntimeException ignored) {
        }
        if (name == null) name = "driver";
        if (name.toLowerCase(Locale.ROOT).endsWith(".zip")) name = name.substring(0, name.length() - 4);
        return name;
    }

    private static String sanitize(String name) {
        String clean = name.trim().replaceAll("[^A-Za-z0-9._-]+", "_").replaceAll("^[._]+", "");
        if (clean.length() > 48) clean = clean.substring(0, 48);
        return clean.isEmpty() ? "driver" : clean;
    }

    private static boolean hasLibrary(File dir) {
        String[] names = dir.list();
        if (names == null) return false;
        for (String name : names) if (name.endsWith(".so")) return true;
        return false;
    }

    private static JSONObject readMeta(File dir) {
        File meta = new File(dir, "meta.json");
        if (!meta.isFile()||meta.length()>65536||java.nio.file.Files.isSymbolicLink(meta.toPath())) return null;
        try (InputStream in = new FileInputStream(meta)) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) > 0) {if(bytes.size()+read>65536)return null;bytes.write(buffer, 0, read);}
            return new JSONObject(bytes.toString("UTF-8").replace("\uFEFF", ""));
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------------- play

    // Experimental speed settings, kept by the launcher and passed to the game
    // as arguments when it starts (LibertyActivity.applyPerformanceTestArguments).
    private static final String PERF_PREFERENCES = "performance_test";
    private static final String PERF_SHADOWS_OFF = "sun_shadows_off";
    private static final String PERF_HALF_DRAW_DISTANCE = "half_draw_distance";
    private static final String PERF_GPU_TURBO = "gpu_turbo";
    private static final String PERF_SUSTAINED = "sustained_performance";
    private static final String PERF_THERMAL_GUARD = "thermal_guard";
    private static final String PERF_SAFE_MODE = "safe_mode";
    private static final String PERF_WATER_REFLECTIONS = "water_reflection_interval";
    private static final String PERF_OTHER_REFLECTIONS = "other_reflection_interval";

    private android.content.SharedPreferences perfTestPreferences() {
        return getSharedPreferences(PERF_PREFERENCES, Context.MODE_PRIVATE);
    }

    private void migratePerformanceGraphics(){
        android.content.SharedPreferences prefs=perfTestPreferences();if(prefs.getBoolean("graphics_unified",false))return;
        try{java.util.Map<String,String> saved=MobileConfig.read(MobileConfig.file(mDataRoot));java.util.Map<String,String> changes=new java.util.LinkedHashMap<>();
            if(prefs.getBoolean(PERF_HALF_DRAW_DISTANCE,false)){changes.put("gta4_draw_distance_scale","0.5");changes.put("gta4_dynamic_draw_distance","false");}
            if(prefs.getBoolean(PERF_SHADOWS_OFF,false))changes.put("gta4_native_shadow_interval","0");
            if(prefs.contains(PERF_WATER_REFLECTIONS)&&!saved.containsKey("gta4_native_water_reflection_interval"))changes.put("gta4_native_water_reflection_interval",Integer.toString(prefs.getInt(PERF_WATER_REFLECTIONS,1)));
            if(prefs.contains(PERF_OTHER_REFLECTIONS)&&!saved.containsKey("gta4_native_environment_reflection_interval"))changes.put("gta4_native_environment_reflection_interval",Integer.toString(prefs.getInt(PERF_OTHER_REFLECTIONS,1)));
            if(!changes.isEmpty())MobileConfig.update(MobileConfig.file(mDataRoot),changes);
            prefs.edit().putBoolean("graphics_unified",true).remove(PERF_HALF_DRAW_DISTANCE).remove(PERF_SHADOWS_OFF).remove(PERF_WATER_REFLECTIONS).remove(PERF_OTHER_REFLECTIONS).apply();
        }catch(IOException e){Log.w(TAG,"Graphics preference migration deferred",e);}
    }
    private void showPerformanceTestSettings() {
        if(gameRunning()){toast("Use Settings from the in-game menu while playing.");return;}
        MobileSettingsUi.graphics(this,mDataRoot,null);
    }

    /** A check box in the launcher's style: label, muted note, gamepad focus outline. */
    private android.widget.CheckBox styledCheck(String label, String note, boolean checked) {
        android.widget.CheckBox box = new android.widget.CheckBox(this);
        android.text.SpannableStringBuilder text = new android.text.SpannableStringBuilder(label);
        text.append('\n');
        int start = text.length();
        text.append(note);
        text.setSpan(new android.text.style.RelativeSizeSpan(0.8f), start, text.length(), 0);
        text.setSpan(new android.text.style.ForegroundColorSpan(color(R.color.picker_muted)),
                start, text.length(), 0);
        box.setText(text);
        box.setTextColor(color(R.color.picker_text));
        box.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        box.setPadding(dp(6), dp(8), dp(6), dp(8));
        box.setBackground(focusBackground(Color.TRANSPARENT));
        box.setFocusable(true);
        box.setChecked(checked);
        return box;
    }

    // Every frame / every 2nd / every 3rd frame / off; radio ids are base + 10 + interval.
    private RadioGroup intervalChoice(LinearLayout panel, String title, int current, int idBase) {
        TextView heading = text(title, 15, R.color.picker_text);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        panel.addView(heading, matchWrap(dp(14)));
        RadioGroup group = new RadioGroup(this);
        String[] labels = {"Every frame", "Every 2nd frame", "Every 3rd frame", "Off"};
        int[] intervals = {1, 2, 3, 0};
        for (int i = 0; i < labels.length; ++i) {
            RadioButton choice = new RadioButton(this);
            choice.setId(idBase + 10 + intervals[i]);
            choice.setText(labels[i]);
            choice.setTextColor(color(R.color.picker_text));
            choice.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            choice.setPadding(dp(6), dp(6), dp(6), dp(6));
            choice.setBackground(focusBackground(Color.TRANSPARENT));
            choice.setFocusable(true);
            group.addView(choice);
        }
        boolean known = false;
        for (int interval : intervals) known |= interval == current;
        group.check(idBase + 10 + (known ? current : 1));
        panel.addView(group, matchWrap(dp(4)));
        return group;
    }

    private static int checkedInterval(RadioGroup group, int idBase) {
        int interval = group.getCheckedRadioButtonId() - idBase - 10;
        return interval >= 0 && interval <= 3 ? interval : 1;
    }

    private void play(boolean debugLog) {
        if (mBusy) return;
        if (Installer.running()) {
            toast("The game is being installed.");
            return;
        }
        if (mInstallerReady && !mInstalled) {
            toast("Open Game files and install the game first.");
            return;
        }
        setBusy(true, "Starting...");
        new Thread(() -> {
            // A game process from an earlier session keeps the driver it
            // started with; end it so this launch uses the current choice.
            stopGameProcess();
            try{SessionHistory.recoverBenchmark(mDataRoot,getFilesDir());}catch(IOException e){Log.w(TAG,"Previous benchmark could not be recovered",e);}
            DebugLog.stopLeftovers(mDataRoot);
            try{DebugLogArchive.clear(mDataRoot,getFilesDir());}catch(IOException e){Log.w(TAG,"Old logs could not be fully removed",e);}
            mMain.post(() -> {
                setBusy(false, null);
                Intent intent=new Intent(this,LibertyActivity.class);
                intent.putExtra(LibertyActivity.EXTRA_GPU_RENDERER,GpuInfo.renderer());
                android.content.SharedPreferences touch=getSharedPreferences("touch",Context.MODE_PRIVATE);
                intent.putExtra(LibertyActivity.EXTRA_TURNIP_SYSMEM,touch.getBoolean("turnip_sysmem",
                    DriverPolicy.supports("turnip",GpuInfo.renderer(),Build.VERSION.SDK_INT)));
                if (debugLog) {
                    intent.putExtra(LibertyActivity.EXTRA_DEBUG_LOG,true);
                    intent.putExtra(LibertyActivity.EXTRA_INPUT_TRACE,mDebugMode==1);
                    intent.putExtra(LibertyActivity.EXTRA_BENCHMARK,mDebugMode==2);
                    intent.putExtra(LibertyActivity.EXTRA_RENDERER_CAPTURE,mDebugMode==3);
                }
                android.content.SharedPreferences perf = perfTestPreferences();
                java.util.Map<String,String> settings;try{settings=PerformanceLaunchOptions.nextSettings(mDataRoot);}catch(IOException e){settings=java.util.Collections.emptyMap();}
                intent.putExtra(LibertyActivity.EXTRA_GPU_TURBO, Boolean.parseBoolean(settings.getOrDefault("android_gpu_turbo",Boolean.toString(perf.getBoolean(PERF_GPU_TURBO,false)))));
                intent.putExtra(LibertyActivity.EXTRA_SUSTAINED, UiPreferences.get(this,"sustained"));
                intent.putExtra(LibertyActivity.EXTRA_THERMAL_GUARD,
                        Boolean.parseBoolean(settings.getOrDefault("android_thermal_guard",Boolean.toString(perf.getBoolean(PERF_THERMAL_GUARD,false)))));
                intent.putExtra(LibertyActivity.EXTRA_SAFE_MODE,Boolean.parseBoolean(settings.getOrDefault("gta4_safe_mode",Boolean.toString(perf.getBoolean(PERF_SAFE_MODE,false)))));
                startActivity(intent);
            });
        }, "LaunchGame").start();
    }

    private void stopGameProcess() {
        ActivityManager manager = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
        if (manager == null) return;
        String gameProcess = getPackageName() + GAME_PROCESS_SUFFIX;
        for (int attempt = 0; attempt < 40; ++attempt) {
            boolean running = false;
            List<ActivityManager.RunningAppProcessInfo> processes = manager.getRunningAppProcesses();
            if (processes != null) {
                for (ActivityManager.RunningAppProcessInfo info : processes) {
                    if (gameProcess.equals(info.processName)) {
                        running = true;
                        android.os.Process.killProcess(info.pid);
                    }
                }
            }
            if (!running) return;
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                return;
            }
        }
        Log.w(TAG, "the previous game process did not exit in time");
    }

    // --------------------------------------------------------------- controls

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if(event.getKeyCode()==KeyEvent.KEYCODE_BUTTON_START){
            if(event.getAction()==KeyEvent.ACTION_UP&&!event.isCanceled())play(false);
            return true;
        }
        return menuNavigation.key(getWindow(),event,()->{
            if(Installer.running())toast("The game is being installed.");else finish();
        })||super.dispatchKeyEvent(event);
    }

    // ---------------------------------------------------------------- helpers

    private void setBusy(boolean busy, String text) {
        mBusy = busy;
        mPlay.setEnabled(!busy);
        mPlay.setAlpha(busy || (mInstallerReady && !mInstalled) ? 0.5f : 1f);
    }

    private void toast(String message) {
        android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show();
    }

    @SuppressWarnings("deprecation")
    private void hideSystemBars() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    private TextView text(String value, int sp, int colorRes) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        view.setTextColor(color(colorRes));
        return view;
    }

    private Button button(String label, boolean primary) {
        return ModernUi.button(this,label,primary);
    }
    private StateListDrawable focusBackground(int fill) {
        StateListDrawable states=new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_pressed},rounded(0x554d4533,dp(3)));
        states.addState(new int[]{android.R.attr.state_focused},rounded(0x554d4533,dp(3)));
        states.addState(new int[]{},rounded(fill,dp(3)));return states;
    }

    private static GradientDrawable rounded(int fill, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(radius);
        return drawable;
    }

    private LinearLayout.LayoutParams matchWrap(int topMargin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = topMargin;
        return params;
    }

    private int color(int res) {
        return getResources().getColor(res, getTheme());
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                getResources().getDisplayMetrics()));
    }

    private static String join(String... parts) {
        StringBuilder out = new StringBuilder();
        for (String part : parts) {
            if (part == null || part.isEmpty()) continue;
            if (out.length() > 0) out.append(" | ");
            out.append(part);
        }
        return out.toString();
    }

    private static String readFirstLine(File file) {
        if (!file.isFile()) return null;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line = reader.readLine();
            return line == null ? null : line.replace("\uFEFF", "").trim();
        } catch (IOException e) {
            return null;
        }
    }

    private static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteRecursively(child);
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }
}
