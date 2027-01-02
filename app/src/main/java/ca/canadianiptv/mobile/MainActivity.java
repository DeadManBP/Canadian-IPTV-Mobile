package ca.canadianiptv.mobile;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.media3.common.util.UnstableApi;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.json.JSONObject;

@UnstableApi
public class MainActivity extends Activity implements MobilePlayerController.Host {

    private static final int REQ_EXPORT_BACKUP = 4101;
    private static final int REQ_IMPORT_BACKUP = 4102;

    private MobileCatalogEngine engine;
    private MobilePlayerController player;

    private LinearLayout rootShell;
    private LinearLayout topBar;
    private View topDiv;
    private FrameLayout playerSlot;
    private FrameLayout contentArea;
    private View navDiv;
    private LinearLayout bottomNav;

    private int insetTop = 0;
    private int insetBottom = 0;
    private int insetLeft = 0;
    private int insetRight = 0;
    private int insetImeBottom = 0;

    private final Map<String, View> navTabs = new LinkedHashMap<>();
    private final Map<String, View> navIndicators = new LinkedHashMap<>();
    private final Map<String, TextView> navLabels = new LinkedHashMap<>();

    private String currentSection = "HOME";
    private boolean parentalUnlocked = false;
    private volatile boolean healthScanActive = false;

    // Guide / Free / VOD / Series state
    private String selectedGuideCategory = "";
    private String guideSearchQuery = "";
    private String selectedFreeCountry = "CA";
    private String selectedFreeLanguage = "";
    private String selectedFreeProvider = "";
    private boolean freeHideOffline = false;
    private String freeSearchQuery = "";

    private boolean vodSeriesMode = false;
    private String vodMoviesCat = "";
    private String vodSeriesCat = "";
    private String vodSearchQuery = "";
    private String lastOpenedSeriesName = "";
    private String lastOpenedSeriesId = "";
    private String lastOpenedSeriesCover = "";
    private String lastOpenedSeriesBack = "VOD";

    private String searchScope = "ALL";
    private String searchQuery = "";

    private String freeVodCol = "all";
    private String freeVodSort = "popular";
    private String freeVodQuery = "";
    private final ArrayList<ArchiveVodEngine.ArchiveItem> freeVodItems = new ArrayList<>();
    private int freeVodTotalFound = 0;

    private final ArrayList<MobileCatalogEngine.SeriesEpisode> activeSeriesQueue = new ArrayList<>();
    private int activeSeriesEpIndex = -1;
    private String activeSeriesName = "";

    private Dialog ytWebDialog;
    private android.webkit.WebView ytWebView;
    private FrameLayout ytFullscreenSlot;
    private View ytErrorBanner;
    private TextView ytErrorMsgView;
    private View ytCustomView;
    private android.webkit.WebChromeClient.CustomViewCallback ytCustomViewCallback;
    private TextView ytFavBtn;
    private String ytCurrentVideoId = "";
    private String ytCurrentTitle = "";
    private String ytCurrentYear = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        configureWindowEdgeToEdge();

        engine = new MobileCatalogEngine();
        engine.loadRecentChannels(this);

        buildPersistentShell();
        player = new MobilePlayerController(this, playerSlot, engine, this);

        SharedPreferences p = MobileCatalogEngine.prefs(this);
        if (p.getBoolean("parental_enabled", false) && p.getBoolean("parental_lock_startup", false)
                && !p.getString("parental_pin", "").isEmpty() && !parentalUnlocked) {
            ThemeDialogs.showPinDialog(this, "Unlock App", "Enter your 4-digit Parental PIN to launch.", false,
                pin -> {
                    if (pin.equals(p.getString("parental_pin", ""))) {
                        parentalUnlocked = true;
                        bootInitialSection();
                    } else {
                        Toast.makeText(this, "Incorrect PIN", Toast.LENGTH_SHORT).show();
                        finish();
                    }
                }, this::finish);
        } else {
            bootInitialSection();
        }
    }

    private void bootInitialSection() {
        SharedPreferences p = MobileCatalogEngine.prefs(this);
        if (p.getBoolean(AppUpdater.PREF_AUTO_CHECK_UPDATES, true)) {
            AppUpdater.checkForUpdates(this, true, () -> player != null && player.isOpen());
        }
        String startup = p.getString("startup_mode", "HOME");
        if ("RESUME_CHANNEL".equals(startup)) {
            String lastTitle = p.getString("last_played_title", "");
            String lastUrl = p.getString("last_played_url", "");
            if (!lastTitle.isEmpty() && !lastUrl.isEmpty()) {
                showSection("GUIDE");
                playLiveStream(lastTitle, lastUrl);
                return;
            }
        } else if ("LAST_SECTION".equals(startup)) {
            String sec = p.getString("last_visited_section", "HOME");
            if (!sec.isEmpty() && !"SOURCES".equals(sec) && !"SETTINGS".equals(sec)) {
                showSection(sec);
                return;
            }
        }
        showSection("HOME");
    }

    @Override
    protected void onResume() {
        super.onResume();
        AppUpdater.onHostResume(this);
        resumeYouTubeWebViewIfOpen();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (player != null) player.onPauseLifecycle();
        pauseYouTubeWebViewIfOpen();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (player != null && player.isOpen()) {
            player.onConfigurationChanged(newConfig);
        }
        updatePlayerLayout(player != null && player.isOpen(), player != null && player.isFullscreen());
        if ("VOD".equals(currentSection)) {
            renderVodScreen(vodSeriesMode);
        } else if ("FREE_VOD".equals(currentSection)) {
            showFreeVodScreen();
        }
    }

    @Override
    public void onBackPressed() {
        if (ytWebDialog != null && ytWebDialog.isShowing()) {
            closeYouTubeWebViewIfOpen();
            return;
        }
        if (player != null && player.isOpen() && player.isFullscreen()) {
            player.setFullscreen(false);
            return;
        }
        if ("SERIES_DETAIL".equals(currentSection)) {
            if ("SEARCH".equals(lastOpenedSeriesBack)) showSearchScreen();
            else if ("FAV".equals(lastOpenedSeriesBack)) showFavouritesScreen();
            else showVodScreen(true);
            return;
        }
        if ("SEARCH".equals(currentSection) || "SOURCES".equals(currentSection) || "SETTINGS".equals(currentSection)) {
            showSection("HOME");
            return;
        }
        if (!"HOME".equals(currentSection)) {
            showSection("HOME");
            return;
        }
        if (player != null && player.isOpen()) {
            player.close();
            return;
        }
        ThemeDialogs.showMessagePrimaryFocus(this, "⏻", "Exit Canadian IPTV Mobile?",
            "Are you sure you want to close the app?",
            "EXIT APP", this::finish,
            "CANCEL", null);
    }

    @Override
    protected void onDestroy() {
        closeYouTubeWebViewIfOpen();
        super.onDestroy();
        if (player != null) player.destroy();
        if (engine != null) engine.shutdown();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (requestCode == REQ_EXPORT_BACKUP) {
            try {
                String json = PlaylistStore.exportBackupJson(MobileCatalogEngine.prefs(this), MobileCatalogEngine::decrypt);
                try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                    if (os != null) os.write(json.getBytes(StandardCharsets.UTF_8));
                }
                ThemeDialogs.showMessage(this, "✓", "Backup Exported",
                    "All playlists, favourites, recent channels, VOD progress, and settings have been saved.\n\nThis JSON file can also be restored into Canadian IPTV (Android TV) or Samsung Tizen.",
                    "OK", null);
            } catch (Exception e) {
                ThemeDialogs.showMessage(this, "!", "Export Failed", MobileCatalogEngine.safeError(e), "CLOSE", null);
            }
        } else if (requestCode == REQ_IMPORT_BACKUP) {
            try {
                StringBuilder sb = new StringBuilder();
                try (InputStream is = getContentResolver().openInputStream(uri)) {
                    if (is != null) {
                        byte[] buf = new byte[8192];
                        int r;
                        while ((r = is.read(buf)) != -1) {
                            sb.append(new String(buf, 0, r, StandardCharsets.UTF_8));
                        }
                    }
                }
                applyImportedBackup(sb.toString());
            } catch (Exception e) {
                ThemeDialogs.showMessage(this, "!", "Import Failed", MobileCatalogEngine.safeError(e), "CLOSE", null);
            }
        }
    }

    private void applyImportedBackup(String json) {
        boolean ok = PlaylistStore.importBackupJson(MobileCatalogEngine.prefs(this), json, MobileCatalogEngine::encrypt);
        if (ok) {
            engine.invalidateAllProviderCaches(this);
            engine.loadRecentChannels(this);
            ThemeDialogs.showMessage(this, "✓", "Backup Restored",
                "Playlists, favourites, watch progress, and preferences have been imported.",
                "OK", () -> {
                    if ("SOURCES".equals(currentSection)) showSourcesScreen();
                });
        } else {
            ThemeDialogs.showMessage(this, "!", "Invalid Backup",
                "The selected data is not a valid Canadian IPTV backup JSON file.", "CLOSE", null);
        }
    }

    // ---- Shell Chrome ----
    private void configureWindowEdgeToEdge() {
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            getWindow().setNavigationBarContrastEnforced(false);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }
        WindowInsetsControllerCompat controller = WindowCompat.getInsetsController(
            getWindow(), getWindow().getDecorView());
        if (controller != null) {
            controller.setAppearanceLightStatusBars(false);
            controller.setAppearanceLightNavigationBars(false);
        }
    }

    private void buildPersistentShell() {
        rootShell = new LinearLayout(this);
        rootShell.setOrientation(LinearLayout.VERTICAL);
        rootShell.setBackgroundColor(ThemeDialogs.BG);

        // Top Bar
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(ThemeDialogs.RAIL_BG);
        topBar.setMinimumHeight(dp(52));
        topBar.setPadding(dp(14), dp(8), dp(10), dp(8));
        rootShell.addView(topBar, new LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Brand left
        LinearLayout brandCol = new LinearLayout(this);
        brandCol.setOrientation(LinearLayout.VERTICAL);
        topBar.addView(brandCol, new LinearLayout.LayoutParams(0, -2, 1f));

        SpannableString titleSpan = new SpannableString("CANADIAN IPTV");
        titleSpan.setSpan(new ForegroundColorSpan(ThemeDialogs.WHITE), 0, 9, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        titleSpan.setSpan(new ForegroundColorSpan(ThemeDialogs.RED), 9, 13, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        TextView brandTitle = ThemeDialogs.text(this, "", 16, ThemeDialogs.WHITE, true);
        brandTitle.setText(titleSpan);
        brandTitle.setLetterSpacing(0.04f);
        brandCol.addView(brandTitle);

        TextView brandSub = ThemeDialogs.text(this, "MOBILE STREAMING", 9, ThemeDialogs.MUTED, true);
        brandSub.setLetterSpacing(0.08f);
        brandCol.addView(brandSub);

        addTopIconBtn("🔍", () -> showSection("SEARCH"));
        addTopIconBtn("⇄", () -> showSection("SOURCES"));
        addTopIconBtn("⚙", () -> showSection("SETTINGS"));

        topDiv = new View(this);
        topDiv.setBackgroundColor(ThemeDialogs.DIVIDER);
        rootShell.addView(topDiv, new LinearLayout.LayoutParams(-1, 1));

        // Player Slot (Docked portrait 16:9 or landscape fullscreen)
        playerSlot = new FrameLayout(this);
        playerSlot.setBackgroundColor(Color.BLACK);
        playerSlot.setVisibility(View.GONE);
        rootShell.addView(playerSlot, new LinearLayout.LayoutParams(-1, 0));

        // Active screen container
        contentArea = new FrameLayout(this);
        contentArea.setBackgroundColor(ThemeDialogs.BG);
        rootShell.addView(contentArea, new LinearLayout.LayoutParams(-1, 0, 1f));

        // Bottom Nav Bar
        navDiv = new View(this);
        navDiv.setBackgroundColor(ThemeDialogs.DIVIDER);
        rootShell.addView(navDiv, new LinearLayout.LayoutParams(-1, 1));

        bottomNav = new LinearLayout(this);
        bottomNav.setOrientation(LinearLayout.HORIZONTAL);
        bottomNav.setBackgroundColor(ThemeDialogs.RAIL_BG);
        bottomNav.setMinimumHeight(dp(58));
        rootShell.addView(bottomNav, new LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT));

        addBottomNavTab("HOME", "⌂\nHome");
        addBottomNavTab("GUIDE", "▦\nGuide");
        addBottomNavTab("FREE", "◈\nFree TV");
        addBottomNavTab("FREE_VOD", "🎞\nFree VOD");
        addBottomNavTab("VOD", "▶\nVOD");
        addBottomNavTab("FAV", "★\nMy List");

        ViewCompat.setOnApplyWindowInsetsListener(rootShell, (v, windowInsets) -> {
            Insets bars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            Insets ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime());
            insetTop = bars.top;
            insetBottom = bars.bottom;
            insetLeft = bars.left;
            insetRight = bars.right;
            insetImeBottom = ime.bottom;
            applyShellInsets();
            return windowInsets;
        });

        setContentView(rootShell);
        ViewCompat.requestApplyInsets(rootShell);
    }

    private void addTopIconBtn(String icon, Runnable onClick) {
        TextView btn = ThemeDialogs.text(this, icon, 16, ThemeDialogs.WHITE, true);
        btn.setGravity(Gravity.CENTER);
        btn.setBackground(ThemeDialogs.round(this, ThemeDialogs.PANEL, 8));
        btn.setOnClickListener(v -> onClick.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(38), dp(36));
        lp.leftMargin = dp(6);
        topBar.addView(btn, lp);
    }

    private void addBottomNavTab(String id, String text) {
        LinearLayout tab = new LinearLayout(this);
        tab.setOrientation(LinearLayout.VERTICAL);
        tab.setGravity(Gravity.CENTER_HORIZONTAL);
        tab.setClickable(true);

        View indicator = new View(this);
        indicator.setBackgroundColor(ThemeDialogs.RED);
        indicator.setVisibility(View.INVISIBLE);
        tab.addView(indicator, new LinearLayout.LayoutParams(dp(24), dp(3)));

        TextView lbl = ThemeDialogs.text(this, text, 10, ThemeDialogs.MUTED, false);
        lbl.setGravity(Gravity.CENTER);
        lbl.setPadding(dp(1), dp(6), dp(1), dp(8));
        tab.addView(lbl, new LinearLayout.LayoutParams(-1, -2));

        tab.setOnClickListener(v -> showSection(id));
        bottomNav.addView(tab, new LinearLayout.LayoutParams(0, -2, 1f));
        navTabs.put(id, tab);
        navIndicators.put(id, indicator);
        navLabels.put(id, lbl);
    }

    private void updateBottomNavSelection(String activeId) {
        for (Map.Entry<String, TextView> e : navLabels.entrySet()) {
            boolean active = e.getKey().equals(activeId);
            e.getValue().setTextColor(active ? ThemeDialogs.WHITE : ThemeDialogs.MUTED);
            e.getValue().setTypeface(Typeface.DEFAULT, active ? Typeface.BOLD : Typeface.NORMAL);
            View ind = navIndicators.get(e.getKey());
            if (ind != null) ind.setVisibility(active ? View.VISIBLE : View.INVISIBLE);
        }
    }

    private void showSection(String section) {
        if ("SETTINGS".equals(section)) {
            SharedPreferences p = MobileCatalogEngine.prefs(this);
            if (p.getBoolean("parental_enabled", false) && p.getBoolean("parental_lock_settings", false)
                    && !p.getString("parental_pin", "").isEmpty() && !parentalUnlocked) {
                ThemeDialogs.showPinDialog(this, "Unlock Settings", "Enter your 4-digit PIN to open Settings.", false,
                    pin -> {
                        if (pin.equals(p.getString("parental_pin", ""))) {
                            parentalUnlocked = true;
                            showSection("SETTINGS");
                        } else {
                            Toast.makeText(this, "Incorrect PIN", Toast.LENGTH_SHORT).show();
                        }
                    }, null);
                return;
            }
        }
        currentSection = section;
        if ("HOME".equals(section) || "GUIDE".equals(section) || "FREE".equals(section)
                || "FREE_VOD".equals(section) || "VOD".equals(section) || "FAV".equals(section)) {
            MobileCatalogEngine.prefs(this).edit().putString("last_visited_section", section).apply();
        }
        updateBottomNavSelection(section);
        switch (section) {
            case "HOME": showHomeScreen(); break;
            case "GUIDE": showGuideScreen(); break;
            case "FREE": showFreeTvGateThenScreen(); break;
            case "FREE_VOD": showFreeVodScreen(); break;
            case "VOD": showVodScreen(vodSeriesMode); break;
            case "FAV": showFavouritesScreen(); break;
            case "SEARCH": showSearchScreen(); break;
            case "SOURCES": showSourcesScreen(); break;
            case "SETTINGS": showSettingsScreen(); break;
            default: showHomeScreen(); break;
        }
    }

    private void setContentChild(View child) {
        contentArea.removeAllViews();
        contentArea.addView(child, new FrameLayout.LayoutParams(-1, -1));
    }

    private void applyShellInsets() {
        if (topBar == null || bottomNav == null || contentArea == null || playerSlot == null) return;
        boolean open = player != null && player.isOpen();
        boolean fullscreen = open && player.isFullscreen();

        if (fullscreen) {
            if (playerSlot.getPaddingLeft() != 0 || playerSlot.getPaddingTop() != 0
                    || playerSlot.getPaddingRight() != 0 || playerSlot.getPaddingBottom() != 0) {
                playerSlot.setPadding(0, 0, 0, 0);
            }
            return;
        }

        int topPadL = dp(14) + insetLeft;
        int topPadT = dp(8) + insetTop;
        int topPadR = dp(10) + insetRight;
        int topPadB = dp(8);
        int topMinH = dp(52) + insetTop;
        if (topBar.getPaddingLeft() != topPadL || topBar.getPaddingTop() != topPadT
                || topBar.getPaddingRight() != topPadR || topBar.getPaddingBottom() != topPadB) {
            topBar.setPadding(topPadL, topPadT, topPadR, topPadB);
        }
        if (topBar.getMinimumHeight() != topMinH) {
            topBar.setMinimumHeight(topMinH);
        }

        int botMinH = dp(58) + insetBottom;
        if (bottomNav.getPaddingLeft() != insetLeft || bottomNav.getPaddingTop() != 0
                || bottomNav.getPaddingRight() != insetRight || bottomNav.getPaddingBottom() != insetBottom) {
            bottomNav.setPadding(insetLeft, 0, insetRight, insetBottom);
        }
        if (bottomNav.getMinimumHeight() != botMinH) {
            bottomNav.setMinimumHeight(botMinH);
        }

        if (open) {
            if (playerSlot.getPaddingLeft() != insetLeft || playerSlot.getPaddingTop() != 0
                    || playerSlot.getPaddingRight() != insetRight || playerSlot.getPaddingBottom() != 0) {
                playerSlot.setPadding(insetLeft, 0, insetRight, 0);
            }
        } else {
            if (playerSlot.getPaddingLeft() != 0 || playerSlot.getPaddingTop() != 0
                    || playerSlot.getPaddingRight() != 0 || playerSlot.getPaddingBottom() != 0) {
                playerSlot.setPadding(0, 0, 0, 0);
            }
        }

        int navVisibleH = bottomNav.getHeight() > 0 ? bottomNav.getHeight() : botMinH;
        int imeExtraBottom = Math.max(0, insetImeBottom - navVisibleH);
        if (contentArea.getPaddingLeft() != insetLeft || contentArea.getPaddingTop() != 0
                || contentArea.getPaddingRight() != insetRight || contentArea.getPaddingBottom() != imeExtraBottom) {
            contentArea.setPadding(insetLeft, 0, insetRight, imeExtraBottom);
        }
    }

    private void updatePlayerLayout(boolean open, boolean fullscreen) {
        if (open && fullscreen) {
            topBar.setVisibility(View.GONE);
            if (topDiv != null) topDiv.setVisibility(View.GONE);
            if (navDiv != null) navDiv.setVisibility(View.GONE);
            bottomNav.setVisibility(View.GONE);
            contentArea.setVisibility(View.GONE);
            playerSlot.setVisibility(View.VISIBLE);
            playerSlot.setLayoutParams(new LinearLayout.LayoutParams(-1, -1));
        } else if (open) {
            topBar.setVisibility(View.VISIBLE);
            if (topDiv != null) topDiv.setVisibility(View.VISIBLE);
            if (navDiv != null) navDiv.setVisibility(View.VISIBLE);
            bottomNav.setVisibility(View.VISIBLE);
            contentArea.setVisibility(View.VISIBLE);
            playerSlot.setVisibility(View.VISIBLE);
            int w = Math.max(dp(200), getResources().getDisplayMetrics().widthPixels - insetLeft - insetRight);
            int h = getResources().getDisplayMetrics().heightPixels;
            int targetH = Math.min((w * 9) / 16, Math.max(dp(190), (h * 42) / 100));
            playerSlot.setLayoutParams(new LinearLayout.LayoutParams(-1, targetH));
        } else {
            topBar.setVisibility(View.VISIBLE);
            if (topDiv != null) topDiv.setVisibility(View.VISIBLE);
            if (navDiv != null) navDiv.setVisibility(View.VISIBLE);
            bottomNav.setVisibility(View.VISIBLE);
            contentArea.setVisibility(View.VISIBLE);
            playerSlot.setVisibility(View.GONE);
            playerSlot.setLayoutParams(new LinearLayout.LayoutParams(-1, 0));
        }
        applyShellInsets();
        if (rootShell != null) ViewCompat.requestApplyInsets(rootShell);
    }

    // ---- MobilePlayerController.Host ----
    @Override public void onLayoutStateChanged(boolean open, boolean fullscreen) {
        updatePlayerLayout(open, fullscreen);
    }

    @Override public void onPlayStreamRequested(String title, String url, boolean isVod, long expectedDurMs, long startPosMs) {
        if (!isVod) {
            MobileCatalogEngine.prefs(this).edit()
                .putString("last_played_title", title)
                .putString("last_played_url", url)
                .apply();
        }
        player.startPlayback(title, url, isVod, expectedDurMs, startPosMs);
    }

    @Override public void onVodProgressCompleted(String url, long posMs, long durMs, boolean userNext) {
        if (hasNextSeriesEpisode()) {
            playNextSeriesEpisode();
        }
    }

    @Override public boolean hasNextSeriesEpisode() {
        return activeSeriesEpIndex >= 0 && activeSeriesEpIndex + 1 < activeSeriesQueue.size();
    }

    @Override public void playNextSeriesEpisode() {
        if (!hasNextSeriesEpisode()) return;
        activeSeriesEpIndex++;
        MobileCatalogEngine.SeriesEpisode ep = activeSeriesQueue.get(activeSeriesEpIndex);
        Toast.makeText(this, "Next: " + ep.label, Toast.LENGTH_SHORT).show();
        playVodStream(activeSeriesName + " • " + ep.label, ep.url, ep.durationMs, 0L);
    }

    @Override public ArrayList<String[]> findOtherChannelVersions(String title, String url) {
        return engine.findOtherChannelVersions(title, url);
    }

    @Override public void onNavigateToGuide() {
        showSection("GUIDE");
    }

    @Override public void onPlaybackErrorExit() {
        updatePlayerLayout(false, false);
    }

    private void playLiveStream(String title, String url) {
        activeSeriesQueue.clear();
        activeSeriesEpIndex = -1;
        MobileCatalogEngine.prefs(this).edit()
            .putString("last_played_title", title)
            .putString("last_played_url", url)
            .apply();
        player.startPlayback(title, url, false, 0L, 0L);
    }

    private void playVodStream(String title, String url, long expectedDurMs, long resumeOverrideMs) {
        if (resumeOverrideMs >= 0L) {
            player.startPlayback(title, url, true, expectedDurMs, resumeOverrideMs);
            return;
        }
        PlaylistStore.VodProgress prog = PlaylistStore.getVodProgress(MobileCatalogEngine.prefs(this), url);
        if (prog != null && prog.hasResumePoint()) {
            ThemeDialogs.showResumePrompt(this, title,
                "Resume playback from " + PlaylistStore.formatDurationMs(prog.positionMs) + "?",
                "▶ RESUME", () -> player.startPlayback(title, url, true, expectedDurMs, prog.positionMs),
                "↺ START OVER", () -> player.startPlayback(title, url, true, expectedDurMs, 0L));
        } else {
            player.startPlayback(title, url, true, expectedDurMs, 0L);
        }
    }

    // ---- HOME SCREEN ----
    private void showHomeScreen() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(14), dp(14), dp(14), dp(22));
        scroll.addView(body, new ViewGroup.LayoutParams(-1, -2));

        // Hero Banner Card
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setPadding(dp(16), dp(16), dp(16), dp(16));
        GradientDrawable heroBg = ThemeDialogs.round(this, ThemeDialogs.PANEL, 14);
        heroBg.setStroke(dp(1), ThemeDialogs.DIVIDER);
        hero.setBackground(heroBg);
        body.addView(hero, lp(-1, -2, 0, 14));

        boolean hasPlaylist = engine.hasAnyEnabledPlaylist(this);
        String[] xt = engine.getPrimaryXtream(this);
        TextView badge = ThemeDialogs.text(this,
            hasPlaylist ? "● PLAYLIST CONNECTED" : "FREE STREAMS READY", 10,
            hasPlaylist ? ThemeDialogs.GREEN : ThemeDialogs.RED, true);
        badge.setLetterSpacing(0.08f);
        hero.addView(badge);

        TextView heroTitle = ThemeDialogs.text(this,
            hasPlaylist ? "Welcome Back to Live TV & VOD" : "Stream Live TV, Free Channels & Shows",
            20, ThemeDialogs.WHITE, true);
        LinearLayout.LayoutParams htLp = lp(-1, -2, 6, 4);
        hero.addView(heroTitle, htLp);

        TextView heroSub = ThemeDialogs.text(this,
            xt != null ? ("Active provider: " + xt[3] + " • Watch while browsing in portrait or rotate fullscreen.")
                : "Add an Xtream/M3U playlist in Sources or browse verified Free & FAST TV immediately.",
            13, ThemeDialogs.MUTED, false);
        hero.addView(heroSub, lp(-1, -2, 0, 14));

        LinearLayout heroBtns = new LinearLayout(this);
        heroBtns.setOrientation(LinearLayout.HORIZONTAL);
        hero.addView(heroBtns, lp(-1, -2, 0, 0));

        TextView primaryBtn = pillBtn(hasPlaylist ? "▶ Open TV Guide" : "+ Add Playlist", ThemeDialogs.RED_DARK, ThemeDialogs.RED);
        primaryBtn.setOnClickListener(v -> showSection(hasPlaylist ? "GUIDE" : "SOURCES"));
        heroBtns.addView(primaryBtn, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView freeBtn = pillBtn("◈ Free TV & FAST", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        freeBtn.setOnClickListener(v -> showSection("FREE"));
        LinearLayout.LayoutParams fbLp = new LinearLayout.LayoutParams(0, -2, 1f);
        fbLp.leftMargin = dp(8);
        heroBtns.addView(freeBtn, fbLp);

        // Recent Channels strip
        if (!engine.recentChannels.isEmpty()) {
            LinearLayout recHdr = new LinearLayout(this);
            recHdr.setOrientation(LinearLayout.HORIZONTAL);
            recHdr.setGravity(Gravity.CENTER_VERTICAL);
            body.addView(recHdr, lp(-1, -2, 6, 8));

            recHdr.addView(ThemeDialogs.text(this, "RECENT CHANNELS", 12, ThemeDialogs.MUTED, true),
                new LinearLayout.LayoutParams(0, -2, 1f));
            TextView clr = ThemeDialogs.text(this, "Clear", 12, ThemeDialogs.RED, true);
            clr.setPadding(dp(8), dp(4), dp(4), dp(4));
            clr.setOnClickListener(v -> {
                engine.clearRecentChannels(this);
                showHomeScreen();
            });
            recHdr.addView(clr);

            HorizontalScrollView hScroll = new HorizontalScrollView(this);
            hScroll.setHorizontalScrollBarEnabled(false);
            body.addView(hScroll, lp(-1, -2, 0, 14));

            LinearLayout chips = new LinearLayout(this);
            chips.setOrientation(LinearLayout.HORIZONTAL);
            hScroll.addView(chips, new ViewGroup.LayoutParams(-2, -2));
            for (String[] rc : engine.recentChannels) {
                TextView c = chipPill("▶ " + rc[0], false);
                c.setMaxWidth(dp(180));
                c.setOnClickListener(v -> playLiveStream(rc[0], rc[1]));
                LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(-2, -2);
                cp.rightMargin = dp(8);
                chips.addView(c, cp);
            }
        }

        // Quick Actions Grid Cards
        body.addView(ThemeDialogs.text(this, "SECTIONS", 12, ThemeDialogs.MUTED, true), lp(-1, -2, 4, 8));

        addHomeCard(body, "▦  TV Guide", "Live channels with Now/Next guide, catch-up & favourites", () -> showSection("GUIDE"));
        addHomeCard(body, "◈  Free TV (US & Canada)", "Canada & US live FTA + Pluto TV, Plex, Samsung TV Plus & Language menus", () -> showSection("FREE"));
        addHomeCard(body, "🎞  Free VOD (Archive)", "Public-domain movies, vintage TV & sci-fi classics from Archive.org", () -> showSection("FREE_VOD"));
        addHomeCard(body, "▶  Movies & TV Shows", "Poster grid, 7 sorting options, season picker & watch progress", () -> showSection("VOD"));
        addHomeCard(body, "★  My List", "Saved channels, movies, and TV shows with live Now Playing info", () -> showSection("FAV"));
        addHomeCard(body, "⇄  Playlists & Device Sync", "Manage Xtream/M3U playlists, Backup JSON, Clipboard, URL & QR Setup", () -> showSection("SOURCES"));
        addHomeCard(body, "⚙  Settings & Updates", "Check GitHub APK updates, decoder defaults, adult filter & Parental PIN", () -> showSection("SETTINGS"));

        setContentChild(scroll);
    }

    private void addHomeCard(LinearLayout parent, String title, String desc, Runnable onClick) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable bg = ThemeDialogs.round(this, ThemeDialogs.PANEL, 10);
        bg.setStroke(dp(1), ThemeDialogs.DIVIDER);
        card.setBackground(bg);
        card.setOnClickListener(v -> onClick.run());

        LinearLayout txt = new LinearLayout(this);
        txt.setOrientation(LinearLayout.VERTICAL);
        card.addView(txt, new LinearLayout.LayoutParams(0, -2, 1f));
        txt.addView(ThemeDialogs.text(this, title, 15, ThemeDialogs.WHITE, true));
        TextView sub = ThemeDialogs.text(this, desc, 12, ThemeDialogs.MUTED, false);
        txt.addView(sub, lp(-1, -2, 2, 0));

        card.addView(ThemeDialogs.text(this, "›", 20, ThemeDialogs.MUTED, true));
        parent.addView(card, lp(-1, -2, 0, 8));
    }

    // ---- TV GUIDE (LIVE CHANNELS) ----
    private void showGuideScreen() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(12), dp(10), dp(12), 0);

        // Top controls bar
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        layout.addView(hdr, lp(-1, -2, 0, 8));

        TextView countBadge = ThemeDialogs.text(this, "TV Guide", 18, ThemeDialogs.WHITE, true);
        hdr.addView(countBadge, new LinearLayout.LayoutParams(0, -2, 1f));

        SharedPreferences prefs = MobileCatalogEngine.prefs(this);
        boolean sortDesc = prefs.getBoolean("sort_descending", false);

        TextView catBtn = miniActionChip("Cats ▾", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(-2, -2);
        cbLp.rightMargin = dp(6);
        hdr.addView(catBtn, cbLp);

        TextView sortBtn = miniActionChip(sortDesc ? "Z-A" : "A-Z", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        hdr.addView(sortBtn, cbLp);

        TextView refreshBtn = miniActionChip("↻", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        hdr.addView(refreshBtn, new LinearLayout.LayoutParams(-2, -2));

        // Search filter input
        EditText filterEt = styledInput("Filter channels...", false);
        filterEt.setText(guideSearchQuery);
        layout.addView(filterEt, lp(-1, dp(40), 0, 8));

        // Category strip
        HorizontalScrollView catScroll = new HorizontalScrollView(this);
        catScroll.setHorizontalScrollBarEnabled(false);
        layout.addView(catScroll, lp(-1, -2, 0, 8));
        LinearLayout catStrip = new LinearLayout(this);
        catStrip.setOrientation(LinearLayout.HORIZONTAL);
        catScroll.addView(catStrip, new ViewGroup.LayoutParams(-2, -2));

        TextView statusView = ThemeDialogs.text(this, "Loading channels…", 13, ThemeDialogs.MUTED, false);
        statusView.setPadding(dp(4), dp(12), dp(4), dp(12));
        layout.addView(statusView);

        ListView listView = new ListView(this);
        listView.setDivider(new ColorDrawable(ThemeDialogs.DIVIDER));
        listView.setDividerHeight(1);
        layout.addView(listView, new LinearLayout.LayoutParams(-1, 0, 1f));

        setContentChild(layout);

        Runnable loadTask = () -> {
            statusView.setVisibility(View.VISIBLE);
            statusView.setText("Loading playlists & channels…");
            engine.catalogExecutor.execute(() -> {
                MobileCatalogEngine.ProviderChannelData data = engine.loadProviderChannelData(this, false);
                runOnUiThread(() -> {
                    if (isFinishing() || !"GUIDE".equals(currentSection)) return;
                    if (data.error != null) {
                        statusView.setText(data.error);
                        return;
                    }
                    bindGuideList(data, countBadge, catBtn, sortBtn, refreshBtn, filterEt, catStrip, statusView, listView);
                });
            });
        };

        refreshBtn.setOnClickListener(v -> {
            engine.providerChannelCache = null;
            statusView.setVisibility(View.VISIBLE);
            statusView.setText("Refreshing playlists…");
            engine.catalogExecutor.execute(() -> {
                MobileCatalogEngine.ProviderChannelData data = engine.loadProviderChannelData(this, true);
                runOnUiThread(() -> {
                    if (isFinishing() || !"GUIDE".equals(currentSection)) return;
                    if (data.error != null) statusView.setText(data.error);
                    else bindGuideList(data, countBadge, catBtn, sortBtn, refreshBtn, filterEt, catStrip, statusView, listView);
                });
            });
        });

        loadTask.run();
    }

    private void bindGuideList(MobileCatalogEngine.ProviderChannelData data, TextView countBadge,
            TextView catBtn, TextView sortBtn, TextView refreshBtn, EditText filterEt,
            LinearLayout catStrip, TextView statusView, ListView listView) {
        SharedPreferences prefs = MobileCatalogEngine.prefs(this);
        boolean hideAdult = prefs.getBoolean("hide_adult_groups", false);
        boolean stripPrefixes = prefs.getBoolean("strip_group_prefixes", false);
        Set<String> hiddenGroups = PlaylistStore.loadHiddenGroups(prefs);
        Set<String> favs = MobileCatalogEngine.loadFavourites(this);

        ArrayList<String[]> catEntries = new ArrayList<>(); // [id, cleanLabel, rawGroup]
        LinkedHashMap<String, Integer> counts = new LinkedHashMap<>();
        int totalVisible = 0;
        int favVisible = 0;
        for (String[] ch : data.channels) {
            String rawGrp = ch[6];
            if (hideAdult && PlaylistStore.isAdultGroup(rawGrp)) continue;
            if (hiddenGroups.contains(rawGrp)) continue;
            totalVisible++;
            if (favs.contains(ch[0])) favVisible++;
            counts.put(ch[5], counts.getOrDefault(ch[5], 0) + 1);
        }
        catEntries.add(new String[]{"", "All (" + totalVisible + ")", ""});
        catEntries.add(new String[]{MobileCatalogEngine.FAV_CAT, "★ My List (" + favVisible + ")", ""});
        for (Map.Entry<String, String> e : data.categories.entrySet()) {
            String raw = e.getValue();
            if (hideAdult && PlaylistStore.isAdultGroup(raw)) continue;
            if (hiddenGroups.contains(raw)) continue;
            int cnt = counts.getOrDefault(e.getKey(), 0);
            if (cnt == 0) continue;
            String clean = stripPrefixes ? PlaylistStore.stripGroupPrefix(raw) : raw;
            catEntries.add(new String[]{e.getKey(), clean + " (" + cnt + ")", raw});
        }

        final ArrayList<String[]> filtered = new ArrayList<>();
        final BaseAdapter adapter = new BaseAdapter() {
            @Override public int getCount() { return filtered.size(); }
            @Override public Object getItem(int p) { return filtered.get(p); }
            @Override public long getItemId(int p) { return p; }
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                ChannelHolder h;
                if (convertView == null) {
                    convertView = buildChannelRow(parent, h = new ChannelHolder());
                    convertView.setTag(h);
                } else {
                    h = (ChannelHolder) convertView.getTag();
                }
                String[] ch = filtered.get(position);
                h.title.setText(ch[0]);
                boolean isFav = MobileCatalogEngine.isFavourite(MainActivity.this, ch[0]);
                h.star.setText(isFav ? "★" : "☆");
                h.star.setTextColor(isFav ? ThemeDialogs.RED : ThemeDialogs.MUTED);
                engine.loadLogoInto(MainActivity.this, h.logo, ch[0], ch[3], 42);
                engine.bindCompactEpg(MainActivity.this, MainActivity.this, h.now, h.next,
                    ch[2], ch[4], ch[1] + " • " + ch[7]);

                h.star.setOnClickListener(v -> {
                    boolean nextFav = !MobileCatalogEngine.isFavourite(MainActivity.this, ch[0]);
                    MobileCatalogEngine.setChannelFavourite(MainActivity.this, ch[0], ch[2], ch[3], ch[4], ch[7], nextFav);
                    notifyDataSetChanged();
                    Toast.makeText(MainActivity.this, nextFav ? "Added to My List" : "Removed from My List", Toast.LENGTH_SHORT).show();
                });
                h.info.setOnClickListener(v -> openChannelOptions(ch, () -> notifyDataSetChanged(), () -> bindGuideList(data, countBadge, catBtn, sortBtn, refreshBtn, filterEt, catStrip, statusView, listView)));
                return convertView;
            }
        };
        listView.setAdapter(adapter);

        Runnable rebuildFilter = () -> {
            Set<String> curFavs = MobileCatalogEngine.loadFavourites(this);
            filtered.clear();
            String q = guideSearchQuery.toLowerCase(Locale.ROOT).trim();
            for (String[] ch : data.channels) {
                if (hideAdult && PlaylistStore.isAdultGroup(ch[6])) continue;
                if (hiddenGroups.contains(ch[6])) continue;
                if (MobileCatalogEngine.FAV_CAT.equals(selectedGuideCategory)) {
                    if (!curFavs.contains(ch[0])) continue;
                } else if (!selectedGuideCategory.isEmpty() && !selectedGuideCategory.equals(ch[5])) {
                    continue;
                }
                if (!q.isEmpty() && !ch[0].toLowerCase(Locale.ROOT).contains(q) && !ch[6].toLowerCase(Locale.ROOT).contains(q)) {
                    continue;
                }
                filtered.add(ch);
            }
            boolean desc = prefs.getBoolean("sort_descending", false);
            filtered.sort((a, b) -> desc
                ? MobileCatalogEngine.naturalChannelCompare(b[0], a[0])
                : MobileCatalogEngine.naturalChannelCompare(a[0], b[0]));
            adapter.notifyDataSetChanged();
            countBadge.setText("TV Guide (" + filtered.size() + ")");
            statusView.setVisibility(filtered.isEmpty() ? View.VISIBLE : View.GONE);
            if (filtered.isEmpty()) statusView.setText("No channels match your current filter.");

            catStrip.removeAllViews();
            for (String[] ce : catEntries) {
                boolean active = ce[0].equals(selectedGuideCategory);
                TextView chip = chipPill(ce[1], active);
                chip.setOnClickListener(v -> {
                    selectedGuideCategory = ce[0];
                    catBtn.setText(ce[1]);
                    filterEt.post(() -> {});
                    // Trigger rebuild via tag recursion avoided by calling directly inside handler
                    prefs.edit().putString("provider_selected_category", ce[0]).apply();
                    bindGuideList(data, countBadge, catBtn, sortBtn, refreshBtn, filterEt, catStrip, statusView, listView);
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
                lp.rightMargin = dp(6);
                catStrip.addView(chip, lp);
            }
        };

        catBtn.setOnClickListener(v -> {
            String[] labels = new String[catEntries.size()];
            int cur = 0;
            for (int i = 0; i < catEntries.size(); i++) {
                labels[i] = catEntries.get(i)[1];
                if (catEntries.get(i)[0].equals(selectedGuideCategory)) cur = i;
            }
            ThemeDialogs.showMenu(this, "☰", "Select Category", labels, cur, idx -> {
                selectedGuideCategory = catEntries.get(idx)[0];
                catBtn.setText(catEntries.get(idx)[1]);
                rebuildFilter.run();
            }, "CANCEL");
        });

        sortBtn.setOnClickListener(v -> {
            boolean next = !prefs.getBoolean("sort_descending", false);
            prefs.edit().putBoolean("sort_descending", next).apply();
            sortBtn.setText(next ? "Z-A" : "A-Z");
            rebuildFilter.run();
        });

        filterEt.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) {
                guideSearchQuery = s.toString();
                rebuildFilter.run();
            }
        });

        listView.setOnItemClickListener((parent, view, pos, id) -> {
            String[] ch = filtered.get(pos);
            playLiveStream(ch[0], ch[2]);
        });
        listView.setOnItemLongClickListener((parent, view, pos, id) -> {
            String[] ch = filtered.get(pos);
            openChannelOptions(ch, () -> adapter.notifyDataSetChanged(),
                () -> bindGuideList(data, countBadge, catBtn, sortBtn, refreshBtn, filterEt, catStrip, statusView, listView));
            return true;
        });

        rebuildFilter.run();
    }

    private void openChannelOptions(String[] ch, Runnable onRefreshRow, Runnable onReloadGroups) {
        boolean isFav = MobileCatalogEngine.isFavourite(this, ch[0]);
        ArrayList<String> labels = new ArrayList<>();
        ArrayList<Runnable> acts = new ArrayList<>();
        labels.add("▶  Play Channel");
        acts.add(() -> playLiveStream(ch[0], ch[2]));
        labels.add("ⓘ  Full EPG & Catch-up");
        acts.add(() -> openProgrammeDetailsDialog(ch[0], ch[2], ch[4]));
        ArrayList<String[]> vers = engine.findOtherChannelVersions(ch[0], ch[2]);
        if (vers.size() > 1) {
            labels.add("⇄  Other Versions (" + vers.size() + ")");
            acts.add(() -> {
                String[] vLabels = new String[vers.size()];
                for (int i = 0; i < vers.size(); i++) vLabels[i] = vers.get(i)[0] + " (" + vers.get(i)[7] + ")";
                ThemeDialogs.showMenu(this, "⇄", "Choose Version", vLabels, -1, idx -> {
                    String[] picked = vers.get(idx);
                    playLiveStream(picked[0], picked[2]);
                }, "CANCEL");
            });
        }
        labels.add(isFav ? "★  Remove from My List" : "☆  Add to My List");
        acts.add(() -> {
            MobileCatalogEngine.setChannelFavourite(this, ch[0], ch[2], ch[3], ch[4], ch[7], !isFav);
            if (onRefreshRow != null) onRefreshRow.run();
        });
        if (ch.length > 6 && !ch[6].isEmpty()) {
            labels.add("✕  Hide Group \"" + ch[6] + "\"");
            acts.add(() -> {
                Set<String> hidden = PlaylistStore.loadHiddenGroups(MobileCatalogEngine.prefs(this));
                hidden.add(ch[6]);
                PlaylistStore.saveHiddenGroups(MobileCatalogEngine.prefs(this), hidden);
                if (selectedGuideCategory.equals(ch[5])) selectedGuideCategory = "";
                if (onReloadGroups != null) onReloadGroups.run();
            });
        }
        ThemeDialogs.showMenu(this, "☰", ch[0], labels.toArray(new String[0]), -1,
            idx -> acts.get(idx).run(), "CLOSE");
    }

    private void openProgrammeDetailsDialog(String title, String url, String streamId) {
        Dialog loading = ThemeDialogs.showLoading(this, "Programme Guide", "Loading EPG & catch-up for " + title + "…");
        engine.catalogExecutor.execute(() -> {
            MobileCatalogEngine.EpgDetailsResult res = engine.fetchFullEpgDetails(this, url, streamId);
            runOnUiThread(() -> {
                if (isFinishing()) return;
                loading.dismiss();
                if (res.problem != null && res.detailsText.isEmpty()) {
                    ThemeDialogs.showMessage(this, "ⓘ", title, res.problem, "CLOSE", null);
                } else if (!res.catchupEntries.isEmpty()) {
                    ThemeDialogs.showMessage(this, "ⓘ", title, res.detailsText,
                        "↺ CATCH-UP (" + res.catchupEntries.size() + ")", () -> {
                            String[] cu = new String[res.catchupEntries.size()];
                            for (int i = 0; i < cu.length; i++) cu[i] = res.catchupEntries.get(i)[0];
                            ThemeDialogs.showMenu(this, "↺", title + " Catch-up", cu, -1, idx -> {
                                String[] picked = res.catchupEntries.get(idx);
                                playLiveStream(title + " (" + picked[2] + ")", picked[1]);
                            }, "CLOSE");
                        }, null, null, "CLOSE", null);
                } else {
                    ThemeDialogs.showMessage(this, "ⓘ", title, res.detailsText, "CLOSE", null);
                }
            });
        });
    }

    // ---- FREE TV + COUNTRY -> LANGUAGE SUB-MENUS + HEALTH MONITOR ----
    private void showFreeTvGateThenScreen() {
        SharedPreferences p = MobileCatalogEngine.prefs(this);
        if (!p.getBoolean("free_streams_notice_accepted", false)) {
            showFreeStreamsNoticeDialog(true);
            return;
        }
        showFreeTvScreen();
    }

    private void showFreeStreamsNoticeDialog(boolean openAfter) {
        SharedPreferences p = MobileCatalogEngine.prefs(this);
        ThemeDialogs.showMessage(this, "◈", "Free Streams & Open Sources",
            "Canadian IPTV Mobile only indexes known open, free-to-air (FTA), and publicly accessible US & Canada ad-supported FAST sources (Free-TV Canada, iptv-org CA/US, Pluto TV, Plex, Samsung TV Plus, Roku & Xumo).\n\n"
                + "• Availability varies by region and broadcaster geo-restrictions.\n"
                + "• Use Health Check anytime to flag or hide offline streams.\n"
                + "• Public-domain movies & classic shows live separately in Free VOD (Archive).\n\n"
                + "Choose your Free TV source mode:",
            "ALL OPEN + FAST", () -> {
                p.edit().putBoolean("free_streams_notice_accepted", true)
                    .putBoolean("include_fast_free_sources", true).apply();
                if (openAfter) showFreeTvScreen();
            },
            "PUBLIC / FTA ONLY", () -> {
                p.edit().putBoolean("free_streams_notice_accepted", true)
                    .putBoolean("include_fast_free_sources", false).apply();
                if (openAfter) showFreeTvScreen();
            },
            "CANCEL", null);
    }

    private void showFreeTvScreen() {
        SharedPreferences p = MobileCatalogEngine.prefs(this);
        boolean includeFast = p.getBoolean("include_fast_free_sources", true);

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(12), dp(10), dp(12), 0);

        // Header + actions
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        layout.addView(hdr, lp(-1, -2, 0, 8));

        TextView titleTxt = ThemeDialogs.text(this, "Free TV", 18, ThemeDialogs.WHITE, true);
        hdr.addView(titleTxt, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView modeBtn = miniActionChip(includeFast ? "FAST: On" : "FTA Only", ThemeDialogs.RED_DARK, ThemeDialogs.RED);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(-2, -2);
        hp.rightMargin = dp(6);
        hdr.addView(modeBtn, hp);
        modeBtn.setOnClickListener(v -> showFreeStreamsNoticeDialog(true));

        TextView healthBtn = miniActionChip("🩺 Health", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        hdr.addView(healthBtn, hp);

        TextView hideBadBtn = miniActionChip(freeHideOffline ? "Live Only" : "Show All", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        hdr.addView(hideBadBtn, hp);

        TextView refreshBtn = miniActionChip("↻", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        hdr.addView(refreshBtn, new LinearLayout.LayoutParams(-2, -2));

        EditText filterEt = styledInput("Filter free streams...", false);
        filterEt.setText(freeSearchQuery);
        layout.addView(filterEt, lp(-1, dp(40), 0, 8));

        // Country -> Language -> Provider sub-menu chip strips
        TextView countryLbl = ThemeDialogs.text(this, "1. COUNTRY", 10, ThemeDialogs.MUTED, true);
        layout.addView(countryLbl, lp(-1, -2, 0, 3));
        HorizontalScrollView countryScroll = new HorizontalScrollView(this);
        countryScroll.setHorizontalScrollBarEnabled(false);
        layout.addView(countryScroll, lp(-1, -2, 0, 6));
        LinearLayout countryStrip = new LinearLayout(this);
        countryStrip.setOrientation(LinearLayout.HORIZONTAL);
        countryScroll.addView(countryStrip, new ViewGroup.LayoutParams(-2, -2));

        TextView langLbl = ThemeDialogs.text(this, "2. LANGUAGE SUB-MENU", 10, ThemeDialogs.MUTED, true);
        layout.addView(langLbl, lp(-1, -2, 0, 3));
        HorizontalScrollView langScroll = new HorizontalScrollView(this);
        langScroll.setHorizontalScrollBarEnabled(false);
        layout.addView(langScroll, lp(-1, -2, 0, 6));
        LinearLayout langStrip = new LinearLayout(this);
        langStrip.setOrientation(LinearLayout.HORIZONTAL);
        langScroll.addView(langStrip, new ViewGroup.LayoutParams(-2, -2));

        HorizontalScrollView provScroll = new HorizontalScrollView(this);
        provScroll.setHorizontalScrollBarEnabled(false);
        layout.addView(provScroll, lp(-1, -2, 0, 6));
        LinearLayout provStrip = new LinearLayout(this);
        provStrip.setOrientation(LinearLayout.HORIZONTAL);
        provScroll.addView(provStrip, new ViewGroup.LayoutParams(-2, -2));

        TextView statusTxt = ThemeDialogs.text(this, "Loading Free TV sources…", 13, ThemeDialogs.MUTED, false);
        statusTxt.setPadding(dp(4), dp(8), dp(4), dp(8));
        layout.addView(statusTxt);

        ListView listView = new ListView(this);
        listView.setDivider(new ColorDrawable(ThemeDialogs.DIVIDER));
        listView.setDividerHeight(1);
        layout.addView(listView, new LinearLayout.LayoutParams(-1, 0, 1f));

        setContentChild(layout);

        Runnable load = () -> {
            statusTxt.setVisibility(View.VISIBLE);
            engine.catalogExecutor.execute(() -> {
                MobileCatalogEngine.FreeTvCatalogData data = engine.loadFreeTvCatalog(this, false);
                runOnUiThread(() -> {
                    if (isFinishing() || !"FREE".equals(currentSection)) return;
                    bindFreeTvList(data, titleTxt, healthBtn, hideBadBtn, filterEt,
                        countryStrip, langStrip, provScroll, provStrip, statusTxt, listView);
                });
            });
        };

        refreshBtn.setOnClickListener(v -> {
            statusTxt.setVisibility(View.VISIBLE);
            statusTxt.setText("Refreshing open & FAST sources…");
            engine.catalogExecutor.execute(() -> {
                MobileCatalogEngine.FreeTvCatalogData data = engine.loadFreeTvCatalog(this, true);
                runOnUiThread(() -> {
                    if (isFinishing() || !"FREE".equals(currentSection)) return;
                    bindFreeTvList(data, titleTxt, healthBtn, hideBadBtn, filterEt,
                        countryStrip, langStrip, provScroll, provStrip, statusTxt, listView);
                });
            });
        });

        load.run();
    }

    private void bindFreeTvList(MobileCatalogEngine.FreeTvCatalogData data, TextView titleTxt,
            TextView healthBtn, TextView hideBadBtn, EditText filterEt,
            LinearLayout countryStrip, LinearLayout langStrip, HorizontalScrollView provScroll,
            LinearLayout provStrip, TextView statusTxt, ListView listView) {
        SharedPreferences prefs = MobileCatalogEngine.prefs(this);
        boolean includeFast = prefs.getBoolean("include_fast_free_sources", true);

        // Mode-filtered base pool
        ArrayList<MobileCatalogEngine.FreeChannel> basePool = new ArrayList<>();
        for (MobileCatalogEngine.FreeChannel fc : data.channels) {
            if (!includeFast && !fc.fastProvider.isEmpty()) continue;
            basePool.add(fc);
        }

        // Country counts (Canada & United States only)
        LinkedHashMap<String, String> countryNames = new LinkedHashMap<>();
        LinkedHashMap<String, Integer> countryCounts = new LinkedHashMap<>();
        countryNames.put("CA", "Canada");
        countryNames.put("US", "United States");
        for (MobileCatalogEngine.FreeChannel fc : basePool) {
            if (!countryNames.containsKey(fc.countryCode)) continue;
            countryCounts.put(fc.countryCode, countryCounts.getOrDefault(fc.countryCode, 0) + 1);
        }
        ArrayList<String> countryOrder = new ArrayList<>();
        countryOrder.add(""); // All Countries
        for (String code : countryNames.keySet()) {
            if (countryCounts.getOrDefault(code, 0) > 0) countryOrder.add(code);
        }
        if (!selectedFreeCountry.isEmpty() && countryCounts.getOrDefault(selectedFreeCountry, 0) == 0) {
            selectedFreeCountry = "";
        }

        final ArrayList<MobileCatalogEngine.FreeChannel> visible = new ArrayList<>();
        final BaseAdapter adapter = new BaseAdapter() {
            @Override public int getCount() { return visible.size(); }
            @Override public Object getItem(int pos) { return visible.get(pos); }
            @Override public long getItemId(int pos) { return pos; }
            @Override public View getView(int pos, View convertView, ViewGroup parent) {
                ChannelHolder h;
                if (convertView == null) {
                    convertView = buildChannelRow(parent, h = new ChannelHolder());
                    convertView.setTag(h);
                } else {
                    h = (ChannelHolder) convertView.getTag();
                }
                MobileCatalogEngine.FreeChannel fc = visible.get(pos);
                h.title.setText(fc.name);
                engine.loadLogoInto(MainActivity.this, h.logo, fc.name, fc.logo, 42);

                String srcTag = fc.fastProvider.isEmpty() ? "Public / FTA" : fc.fastProvider;
                Boolean ok = engine.freeHealthMap.get(fc.url);
                String healthTxt = ok == null ? "○ Untested" : (ok ? "● Live" : "● Offline");
                h.now.setText(fc.countryLabel + " • " + fc.language + " • " + srcTag);
                h.next.setText(healthTxt);
                h.next.setTextColor(ok == null ? ThemeDialogs.MUTED : (ok ? ThemeDialogs.GREEN : ThemeDialogs.RED));

                boolean isFav = MobileCatalogEngine.isFavourite(MainActivity.this, fc.name);
                h.star.setText(isFav ? "★" : "☆");
                h.star.setTextColor(isFav ? ThemeDialogs.RED : ThemeDialogs.MUTED);
                h.star.setOnClickListener(v -> {
                    boolean next = !MobileCatalogEngine.isFavourite(MainActivity.this, fc.name);
                    MobileCatalogEngine.setChannelFavourite(MainActivity.this, fc.name, fc.url, fc.logo, "", srcTag, next);
                    notifyDataSetChanged();
                });
                h.info.setText("🩺");
                h.info.setOnClickListener(v -> probeSingleFreeChannel(fc, h.next, () -> notifyDataSetChanged()));
                return convertView;
            }
        };
        listView.setAdapter(adapter);

        Runnable rebuildSubMenusAndList = new Runnable() {
            @Override public void run() {
                // Country strip
                countryStrip.removeAllViews();
                for (String code : countryOrder) {
                    String label = code.isEmpty()
                        ? ("All (" + basePool.size() + ")")
                        : (countryNames.getOrDefault(code, code) + " (" + countryCounts.getOrDefault(code, 0) + ")");
                    TextView chip = chipPill(label, code.equals(selectedFreeCountry));
                    chip.setOnClickListener(v -> {
                        selectedFreeCountry = code;
                        selectedFreeLanguage = "";
                        selectedFreeProvider = "";
                        run();
                    });
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
                    lp.rightMargin = dp(6);
                    countryStrip.addView(chip, lp);
                }

                // Pool matching selected country
                ArrayList<MobileCatalogEngine.FreeChannel> countryPool = new ArrayList<>();
                LinkedHashMap<String, Integer> langCounts = new LinkedHashMap<>();
                for (MobileCatalogEngine.FreeChannel fc : basePool) {
                    if (!selectedFreeCountry.isEmpty() && !selectedFreeCountry.equals(fc.countryCode)) continue;
                    countryPool.add(fc);
                    langCounts.put(fc.language, langCounts.getOrDefault(fc.language, 0) + 1);
                }
                if (!selectedFreeLanguage.isEmpty() && !langCounts.containsKey(selectedFreeLanguage)) {
                    selectedFreeLanguage = "";
                }

                langStrip.removeAllViews();
                TextView allLang = chipPill("All Languages (" + countryPool.size() + ")", selectedFreeLanguage.isEmpty());
                allLang.setOnClickListener(v -> { selectedFreeLanguage = ""; run(); });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
                lp.rightMargin = dp(6);
                langStrip.addView(allLang, lp);

                ArrayList<String> langs = new ArrayList<>(langCounts.keySet());
                Collections.sort(langs, MobileCatalogEngine::naturalChannelCompare);
                for (String lg : langs) {
                    TextView chip = chipPill(lg + " (" + langCounts.get(lg) + ")", lg.equals(selectedFreeLanguage));
                    chip.setOnClickListener(v -> { selectedFreeLanguage = lg; run(); });
                    langStrip.addView(chip, lp);
                }

                // Pool matching Country + Language -> FAST provider & Classic TV chips
                LinkedHashMap<String, Integer> provCounts = new LinkedHashMap<>();
                int classicCount = 0;
                for (MobileCatalogEngine.FreeChannel fc : countryPool) {
                    if (!selectedFreeLanguage.isEmpty() && !selectedFreeLanguage.equals(fc.language)) continue;
                    String pTag = fc.fastProvider.isEmpty() ? "Public / FTA" : fc.fastProvider;
                    provCounts.put(pTag, provCounts.getOrDefault(pTag, 0) + 1);
                    if (MobileCatalogEngine.isClassicTvOrGameShowFreeChannel(fc)) classicCount++;
                }
                if ("__CLASSIC_TV_GAMES__".equals(selectedFreeProvider)) {
                    if (classicCount == 0) selectedFreeProvider = "";
                } else if (!selectedFreeProvider.isEmpty() && !provCounts.containsKey(selectedFreeProvider)) {
                    selectedFreeProvider = "";
                }
                if ((includeFast && provCounts.size() > 1) || classicCount > 0) {
                    provScroll.setVisibility(View.VISIBLE);
                    provStrip.removeAllViews();
                    TextView allP = chipPill("All Sources", selectedFreeProvider.isEmpty());
                    allP.setOnClickListener(v -> { selectedFreeProvider = ""; run(); });
                    provStrip.addView(allP, lp);
                    if (classicCount > 0) {
                        TextView classicChip = chipPill("📺 Classic TV & Game Shows (" + classicCount + ")",
                            "__CLASSIC_TV_GAMES__".equals(selectedFreeProvider));
                        classicChip.setOnClickListener(v -> { selectedFreeProvider = "__CLASSIC_TV_GAMES__"; run(); });
                        provStrip.addView(classicChip, lp);
                    }
                    for (Map.Entry<String, Integer> pe : provCounts.entrySet()) {
                        TextView pChip = chipPill(pe.getKey() + " (" + pe.getValue() + ")",
                            pe.getKey().equals(selectedFreeProvider));
                        pChip.setOnClickListener(v -> { selectedFreeProvider = pe.getKey(); run(); });
                        provStrip.addView(pChip, lp);
                    }
                } else {
                    provScroll.setVisibility(View.GONE);
                }

                visible.clear();
                String q = freeSearchQuery.toLowerCase(Locale.ROOT).trim();
                boolean filterClassic = "__CLASSIC_TV_GAMES__".equals(selectedFreeProvider);
                for (MobileCatalogEngine.FreeChannel fc : countryPool) {
                    if (!selectedFreeLanguage.isEmpty() && !selectedFreeLanguage.equals(fc.language)) continue;
                    String pTag = fc.fastProvider.isEmpty() ? "Public / FTA" : fc.fastProvider;
                    if (filterClassic) {
                        if (!MobileCatalogEngine.isClassicTvOrGameShowFreeChannel(fc)) continue;
                    } else if (!selectedFreeProvider.isEmpty() && !selectedFreeProvider.equals(pTag)) {
                        continue;
                    }
                    if (freeHideOffline && Boolean.FALSE.equals(engine.freeHealthMap.get(fc.url))) continue;
                    if (!q.isEmpty() && !fc.name.toLowerCase(Locale.ROOT).contains(q) && !pTag.toLowerCase(Locale.ROOT).contains(q)) continue;
                    visible.add(fc);
                }
                visible.sort((a, b) -> MobileCatalogEngine.naturalChannelCompare(a.name, b.name));
                adapter.notifyDataSetChanged();
                titleTxt.setText("Free TV (" + visible.size() + ")");
                statusTxt.setVisibility(visible.isEmpty() ? View.VISIBLE : View.GONE);
                if (visible.isEmpty()) statusTxt.setText("No free streams match your selection.");
            }
        };

        hideBadBtn.setOnClickListener(v -> {
            freeHideOffline = !freeHideOffline;
            hideBadBtn.setText(freeHideOffline ? "Live Only" : "Show All");
            rebuildSubMenusAndList.run();
        });

        healthBtn.setOnClickListener(v -> {
            if (healthScanActive) {
                healthScanActive = false;
                healthBtn.setText("🩺 Health");
                return;
            }
            if (visible.isEmpty()) return;
            healthScanActive = true;
            final ArrayList<MobileCatalogEngine.FreeChannel> batch = new ArrayList<>(
                visible.subList(0, Math.min(40, visible.size())));
            AtomicInteger done = new AtomicInteger(0);
            AtomicInteger live = new AtomicInteger(0);
            healthBtn.setText("Checking 0/" + batch.size());
            for (MobileCatalogEngine.FreeChannel fc : batch) {
                engine.healthExecutor.execute(() -> {
                    if (!healthScanActive) return;
                    boolean ok = MobileCatalogEngine.probeStreamHealth(fc.url);
                    engine.freeHealthMap.put(fc.url, ok);
                    if (ok) live.incrementAndGet();
                    int finished = done.incrementAndGet();
                    runOnUiThread(() -> {
                        if (isFinishing() || !"FREE".equals(currentSection)) return;
                        if (finished >= batch.size()) {
                            healthScanActive = false;
                            healthBtn.setText("🩺 " + live.get() + "/" + batch.size() + " Live");
                            rebuildSubMenusAndList.run();
                        } else if (finished % 3 == 0) {
                            healthBtn.setText("Checking " + finished + "/" + batch.size());
                            adapter.notifyDataSetChanged();
                        }
                    });
                });
            }
        });

        filterEt.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) {
                freeSearchQuery = s.toString();
                rebuildSubMenusAndList.run();
            }
        });

        listView.setOnItemClickListener((parent, view, pos, id) -> {
            MobileCatalogEngine.FreeChannel fc = visible.get(pos);
            playLiveStream(fc.name, fc.url);
        });
        listView.setOnItemLongClickListener((parent, view, pos, id) -> {
            MobileCatalogEngine.FreeChannel fc = visible.get(pos);
            boolean isFav = MobileCatalogEngine.isFavourite(this, fc.name);
            String srcTag = fc.fastProvider.isEmpty() ? "Public / FTA" : fc.fastProvider;
            String[] opts = {
                "▶  Play Channel",
                "🩺  Check Stream Health",
                isFav ? "★  Remove from My List" : "☆  Add to My List"
            };
            ThemeDialogs.showMenu(this, "◈", fc.name, opts, -1, idx -> {
                if (idx == 0) playLiveStream(fc.name, fc.url);
                else if (idx == 1) probeSingleFreeChannel(fc, null, () -> adapter.notifyDataSetChanged());
                else {
                    MobileCatalogEngine.setChannelFavourite(this, fc.name, fc.url, fc.logo, "", srcTag, !isFav);
                    adapter.notifyDataSetChanged();
                }
            }, "CANCEL");
            return true;
        });

        rebuildSubMenusAndList.run();
    }

    private void probeSingleFreeChannel(MobileCatalogEngine.FreeChannel fc, TextView badgeOpt, Runnable onComplete) {
        if (badgeOpt != null) badgeOpt.setText("Checking…");
        engine.healthExecutor.execute(() -> {
            boolean ok = MobileCatalogEngine.probeStreamHealth(fc.url);
            engine.freeHealthMap.put(fc.url, ok);
            runOnUiThread(() -> {
                if (isFinishing()) return;
                if (onComplete != null) onComplete.run();
                Toast.makeText(this, fc.name + (ok ? ": Online" : ": Offline"), Toast.LENGTH_SHORT).show();
            });
        });
    }

    // ---- FREE VOD (ARCHIVE & OFFICIAL YOUTUBE) ----
    private void showArchiveNoticeDialog() {
        ThemeDialogs.showMessage(this, "🎞", "Free VOD • Archive & YouTube",
            "Canadian IPTV Mobile streams Free VOD titles from curated Public Domain & Open-Access collections at Archive.org alongside official free YouTube channels "
                + "(Gabriel Iglesias @fluffyguy, WWE Vault @WWEVault, WCW Official @WCW).\n\n"
                + "• Archive.org: H.264 / MPEG4 (.mp4) streams play natively with OpenSubtitles v3 captions.\n"
                + "• YouTube Official: Plays directly inside an in-app YouTube IFrame WebView player with full native controls.",
            "OK", null);
    }

    private void ytEvalJs(String jsCall) {
        if (ytWebView == null) return;
        try {
            ytWebView.evaluateJavascript("try{" + jsCall + ";}catch(e){}", null);
        } catch (Throwable ignored) { }
    }

    private void pauseYouTubeWebViewIfOpen() {
        if (ytWebDialog != null && ytWebDialog.isShowing() && ytWebView != null) {
            ytEvalJs("window.ytPause&&window.ytPause()");
            try { ytWebView.onPause(); } catch (Throwable ignored) { }
        }
    }

    private void resumeYouTubeWebViewIfOpen() {
        if (ytWebDialog != null && ytWebDialog.isShowing() && ytWebView != null) {
            try { ytWebView.onResume(); } catch (Throwable ignored) { }
        }
    }

    private void closeYouTubeWebViewIfOpen() {
        Dialog dlg = ytWebDialog;
        ytWebDialog = null;
        if (dlg != null) {
            try {
                if (dlg.isShowing()) dlg.dismiss();
            } catch (Throwable ignored) { }
        }
        destroyYouTubeWebViewResources();
    }

    private void destroyYouTubeWebViewResources() {
        if (ytCustomViewCallback != null) {
            try { ytCustomViewCallback.onCustomViewHidden(); } catch (Throwable ignored) { }
            ytCustomViewCallback = null;
        }
        ytCustomView = null;
        android.webkit.WebView wv = ytWebView;
        ytWebView = null;
        ytFullscreenSlot = null;
        ytErrorBanner = null;
        ytErrorMsgView = null;
        ytFavBtn = null;
        if (wv != null) {
            try { wv.stopLoading(); } catch (Throwable ignored) { }
            try { wv.evaluateJavascript("try{if(window.ytPause)window.ytPause();}catch(e){}", null); } catch (Throwable ignored) { }
            try { wv.onPause(); } catch (Throwable ignored) { }
            try { wv.loadUrl("about:blank"); } catch (Throwable ignored) { }
            try {
                ViewGroup p = (ViewGroup) wv.getParent();
                if (p != null) p.removeView(wv);
            } catch (Throwable ignored) { }
            try { wv.removeAllViews(); } catch (Throwable ignored) { }
            try { wv.destroy(); } catch (Throwable ignored) { }
        }
    }

    private void openYouTubeWebViewPlayer(String title, String rawVideoId, String yearHint) {
        String vid = YouTubeVodEngine.extractVideoId(rawVideoId).replaceAll("[^A-Za-z0-9_-]", "");
        if (vid.isEmpty()) {
            Toast.makeText(this, "Invalid YouTube video ID", Toast.LENGTH_SHORT).show();
            return;
        }

        if (player != null && player.isOpen()) {
            player.close();
        }
        closeYouTubeWebViewIfOpen();

        ytCurrentVideoId = vid;
        ytCurrentTitle = (title == null || title.trim().isEmpty()) ? "YouTube Video" : title.trim();
        ytCurrentYear = yearHint == null ? "" : yearHint.trim();
        String itemId = YouTubeVodEngine.toItemId(vid);

        Dialog dlg = new Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen) {
            @Override public void onBackPressed() {
                if (ytCustomView != null && ytCustomViewCallback != null) {
                    try { ytCustomViewCallback.onCustomViewHidden(); } catch (Throwable ignored) { }
                } else {
                    closeYouTubeWebViewIfOpen();
                }
            }
        };
        ytWebDialog = dlg;
        if (dlg.getWindow() != null) {
            WindowCompat.setDecorFitsSystemWindows(dlg.getWindow(), false);
            dlg.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);
            dlg.getWindow().setBackgroundDrawable(new ColorDrawable(Color.BLACK));
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        LinearLayout playerCol = new LinearLayout(this);
        playerCol.setOrientation(LinearLayout.VERTICAL);
        playerCol.setBackgroundColor(Color.BLACK);
        root.addView(playerCol, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setBackgroundColor(ThemeDialogs.RAIL_BG);
        topBar.setPadding(dp(10), dp(8), dp(10), dp(8));
        playerCol.addView(topBar, new LinearLayout.LayoutParams(-1, -2));

        TextView closeBtn = miniActionChip("‹ Close", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        closeBtn.setOnClickListener(v -> closeYouTubeWebViewIfOpen());
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(-2, -2);
        cLp.rightMargin = dp(8);
        topBar.addView(closeBtn, cLp);

        TextView titleTv = ThemeDialogs.text(this,
            ytCurrentTitle + (ytCurrentYear.isEmpty() ? "" : " (" + ytCurrentYear + ")"),
            13, ThemeDialogs.WHITE, true);
        titleTv.setSingleLine(true);
        titleTv.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(0, -2, 1f);
        tLp.rightMargin = dp(8);
        topBar.addView(titleTv, tLp);

        boolean initFav = MobileCatalogEngine.isFavourite(this, ytCurrentTitle);
        TextView favBtn = miniActionChip(initFav ? "★" : "☆", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        ytFavBtn = favBtn;
        favBtn.setOnClickListener(v -> {
            boolean nowFav = !MobileCatalogEngine.isFavourite(this, ytCurrentTitle);
            MobileCatalogEngine.setChannelFavourite(this, ytCurrentTitle, itemId,
                YouTubeVodEngine.posterUrlForVideoId(vid), ytCurrentYear, "Free VOD • YouTube", nowFav);
            favBtn.setText(nowFav ? "★" : "☆");
            Toast.makeText(this, nowFav ? "Added to My List ★" : "Removed from My List", Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(-2, -2);
        fLp.rightMargin = dp(6);
        topBar.addView(favBtn, fLp);

        TextView reloadBtn = miniActionChip("↺", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(-2, -2);
        rLp.rightMargin = dp(6);
        topBar.addView(reloadBtn, rLp);

        TextView extBtn = miniActionChip("↗ App", ThemeDialogs.RED_DARK, ThemeDialogs.RED);
        extBtn.setOnClickListener(v -> {
            try {
                Intent ext = new Intent(Intent.ACTION_VIEW, Uri.parse(YouTubeVodEngine.watchUrlForVideoId(vid)));
                closeYouTubeWebViewIfOpen();
                startActivity(ext);
            } catch (Exception e) {
                Toast.makeText(this, "Could not open YouTube app", Toast.LENGTH_SHORT).show();
            }
        });
        topBar.addView(extBtn);

        View topDiv = new View(this);
        topDiv.setBackgroundColor(ThemeDialogs.DIVIDER);
        playerCol.addView(topDiv, new LinearLayout.LayoutParams(-1, 1));

        FrameLayout webWrap = new FrameLayout(this);
        webWrap.setBackgroundColor(Color.BLACK);
        playerCol.addView(webWrap, new LinearLayout.LayoutParams(-1, 0, 1f));

        ViewCompat.setOnApplyWindowInsetsListener(playerCol, (v, insets) -> {
            Insets bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            topBar.setPadding(dp(10) + bars.left, dp(8) + bars.top, dp(10) + bars.right, dp(8));
            webWrap.setPadding(bars.left, 0, bars.right, bars.bottom);
            return insets;
        });

        android.webkit.WebView wv = new android.webkit.WebView(this);
        ytWebView = wv;
        wv.setBackgroundColor(Color.BLACK);
        android.webkit.WebSettings ws = wv.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setLoadWithOverviewMode(true);
        ws.setUseWideViewPort(true);
        ws.setSupportZoom(false);
        ws.setBuiltInZoomControls(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            ws.setMixedContentMode(android.webkit.WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        }
        try {
            android.webkit.CookieManager cm = android.webkit.CookieManager.getInstance();
            cm.setAcceptCookie(true);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                cm.setAcceptThirdPartyCookies(wv, true);
            }
        } catch (Throwable ignored) { }

        LinearLayout errBanner = new LinearLayout(this);
        errBanner.setOrientation(LinearLayout.VERTICAL);
        errBanner.setGravity(Gravity.CENTER);
        errBanner.setPadding(dp(20), dp(16), dp(20), dp(16));
        GradientDrawable errBg = ThemeDialogs.round(this, ThemeDialogs.PANEL, 12);
        errBg.setStroke(dp(1), ThemeDialogs.RED);
        errBanner.setBackground(errBg);
        errBanner.setVisibility(View.GONE);
        ytErrorBanner = errBanner;

        errBanner.addView(ThemeDialogs.text(this, "YouTube Embed Unavailable", 15, ThemeDialogs.WHITE, true), lp(-2, -2, 0, 6));
        TextView errMsg = ThemeDialogs.text(this, "", 12, ThemeDialogs.MUTED, false);
        errMsg.setGravity(Gravity.CENTER);
        ytErrorMsgView = errMsg;
        errBanner.addView(errMsg, lp(-2, -2, 0, 12));

        LinearLayout errRow = new LinearLayout(this);
        errRow.setOrientation(LinearLayout.HORIZONTAL);
        TextView eApp = miniActionChip("↗ Open YouTube App", ThemeDialogs.RED_DARK, ThemeDialogs.RED);
        eApp.setOnClickListener(v -> extBtn.performClick());
        LinearLayout.LayoutParams eaLp = new LinearLayout.LayoutParams(-2, -2);
        eaLp.rightMargin = dp(8);
        errRow.addView(eApp, eaLp);
        TextView eRetry = miniActionChip("↺ Reload", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        eRetry.setOnClickListener(v -> {
            errBanner.setVisibility(View.GONE);
            wv.loadDataWithBaseURL(YouTubeVodEngine.EMBED_BASE_ORIGIN,
                YouTubeVodEngine.buildEmbedPlayerHtml(vid), "text/html", "utf-8", null);
        });
        LinearLayout.LayoutParams erLp = new LinearLayout.LayoutParams(-2, -2);
        erLp.rightMargin = dp(8);
        errRow.addView(eRetry, erLp);
        TextView eClose = miniActionChip("✕ Close", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        eClose.setOnClickListener(v -> closeYouTubeWebViewIfOpen());
        errRow.addView(eClose);
        errBanner.addView(errRow);

        reloadBtn.setOnClickListener(v -> eRetry.performClick());

        class YtBridge {
            @android.webkit.JavascriptInterface public void onYtReady() {
                runOnUiThread(() -> {
                    if (ytErrorBanner != null) ytErrorBanner.setVisibility(View.GONE);
                });
            }
            @android.webkit.JavascriptInterface public void onYtState(int state) { }
            @android.webkit.JavascriptInterface public void onYtError(int errCode) {
                runOnUiThread(() -> {
                    if (ytErrorBanner == null || ytErrorMsgView == null) return;
                    ytErrorMsgView.setText("YouTube player reported Error " + errCode
                        + ". Tap Reload or open this official video in the YouTube app.");
                    ytErrorBanner.setVisibility(View.VISIBLE);
                });
            }
        }
        wv.addJavascriptInterface(new YtBridge(), "AndroidYt");
        wv.setWebViewClient(new android.webkit.WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(android.webkit.WebView view, android.webkit.WebResourceRequest request) {
                Uri uri = request != null ? request.getUrl() : null;
                if (uri == null) return false;
                String s = uri.toString().toLowerCase(Locale.ROOT);
                if (s.contains("/embed/") || s.contains("canadianiptv.app") || s.contains("accounts.google.")) {
                    return false;
                }
                if (s.startsWith("http://") || s.startsWith("https://")) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, uri));
                        return true;
                    } catch (Throwable ignored) { }
                }
                return false;
            }
        });

        FrameLayout fullSlot = new FrameLayout(this);
        fullSlot.setBackgroundColor(Color.BLACK);
        fullSlot.setVisibility(View.GONE);
        ytFullscreenSlot = fullSlot;

        wv.setWebChromeClient(new android.webkit.WebChromeClient() {
            @Override public void onShowCustomView(View view, CustomViewCallback callback) {
                if (ytCustomView != null) {
                    onHideCustomView();
                    return;
                }
                ytCustomView = view;
                ytCustomViewCallback = callback;
                fullSlot.removeAllViews();
                fullSlot.addView(view, new FrameLayout.LayoutParams(-1, -1));
                fullSlot.setVisibility(View.VISIBLE);
                playerCol.setVisibility(View.GONE);
            }
            @Override public void onHideCustomView() {
                if (ytCustomView == null) return;
                fullSlot.removeAllViews();
                fullSlot.setVisibility(View.GONE);
                playerCol.setVisibility(View.VISIBLE);
                if (ytCustomViewCallback != null) {
                    try { ytCustomViewCallback.onCustomViewHidden(); } catch (Throwable ignored) { }
                    ytCustomViewCallback = null;
                }
                ytCustomView = null;
            }
        });

        webWrap.addView(wv, new FrameLayout.LayoutParams(-1, -1));
        FrameLayout.LayoutParams errLp = new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER);
        errLp.leftMargin = dp(18);
        errLp.rightMargin = dp(18);
        webWrap.addView(errBanner, errLp);
        root.addView(fullSlot, new FrameLayout.LayoutParams(-1, -1));

        dlg.setContentView(root);
        dlg.setOnDismissListener(d -> destroyYouTubeWebViewResources());
        dlg.show();
        ViewCompat.requestApplyInsets(playerCol);
        wv.loadDataWithBaseURL(YouTubeVodEngine.EMBED_BASE_ORIGIN,
            YouTubeVodEngine.buildEmbedPlayerHtml(vid), "text/html", "utf-8", null);
    }

    private void openArchiveItemAndPlay(String title, String rawId, String yearHint) {
        if (YouTubeVodEngine.isYouTubeItem(rawId)) {
            openYouTubeWebViewPlayer(title, YouTubeVodEngine.extractVideoId(rawId), yearHint);
            return;
        }
        String cleanId = (rawId == null ? "" : rawId).replaceFirst("(?i)^archive_item:", "").trim();
        if (cleanId.isEmpty()) {
            Toast.makeText(this, "Missing Archive.org item ID", Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(this, "Resolving playable MP4 from Archive.org…", Toast.LENGTH_SHORT).show();
        engine.catalogExecutor.execute(() -> {
            try {
                ArchiveVodEngine.ItemMetadata meta = ArchiveVodEngine.fetchItemMetadata(cleanId);
                String resolvedTitle = (meta.title != null && !meta.title.isEmpty()) ? meta.title : title;
                String resolvedYear = (meta.year != null && !meta.year.isEmpty()) ? meta.year : (yearHint == null ? "" : yearHint);
                for (ArchiveVodEngine.PlayableFile pf : meta.files) {
                    if (!resolvedYear.isEmpty()) {
                        engine.vodYearHintByUrl.put(pf.url, resolvedYear);
                    }
                }
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    if (meta.files.isEmpty()) {
                        ThemeDialogs.showMessage(this, "🎞", resolvedTitle,
                            "No compatible H.264 / MPEG4 (.mp4) video files were found in this Archive.org item.",
                            "OK", null);
                        return;
                    }
                    if (meta.files.size() == 1) {
                        ArchiveVodEngine.PlayableFile only = meta.files.get(0);
                        activeSeriesQueue.clear();
                        activeSeriesEpIndex = -1;
                        activeSeriesName = "";
                        playVodStream(resolvedTitle, only.url, only.durationSec > 0 ? only.durationSec * 1000L : 0L, -1L);
                        return;
                    }
                    SharedPreferences prefs = MobileCatalogEngine.prefs(this);
                    String[] labels = new String[meta.files.size()];
                    for (int i = 0; i < meta.files.size(); i++) {
                        ArchiveVodEngine.PlayableFile pf = meta.files.get(i);
                        String extra = ArchiveVodEngine.formatFileMeta(pf);
                        PlaylistStore.VodProgress vp = PlaylistStore.getVodProgress(prefs, pf.url);
                        String tag = "";
                        if (vp != null && vp.watched) tag = " [✓ Watched]";
                        else if (vp != null && vp.hasResumePoint()) tag = " [▶ " + PlaylistStore.formatDurationMs(vp.positionMs) + "]";
                        labels[i] = (i + 1) + ". " + pf.label + tag + (extra.isEmpty() ? "" : "\n    " + extra);
                    }
                    ThemeDialogs.showMenu(this, "🎞", resolvedTitle + " (" + meta.files.size() + " files)", labels, -1, idx -> {
                        ArchiveVodEngine.PlayableFile chosen = meta.files.get(idx);
                        activeSeriesQueue.clear();
                        for (int q = 0; q < meta.files.size(); q++) {
                            ArchiveVodEngine.PlayableFile f = meta.files.get(q);
                            activeSeriesQueue.add(new MobileCatalogEngine.SeriesEpisode(
                                f.label, f.url, "Archive", q + 1, f.durationSec > 0 ? f.durationSec * 1000L : 0L));
                        }
                        activeSeriesName = resolvedTitle;
                        activeSeriesEpIndex = idx;
                        playVodStream(resolvedTitle + " • " + chosen.label, chosen.url,
                            chosen.durationSec > 0 ? chosen.durationSec * 1000L : 0L, -1L);
                    }, "CANCEL");
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    ThemeDialogs.showMessage(this, "🎞", title,
                        e.getMessage() != null ? e.getMessage() : "Could not load Archive.org item metadata.",
                        "OK", null);
                });
            }
        });
    }

    private void showArchiveItemOptions(ArchiveVodEngine.ArchiveItem item, Runnable onFavChanged) {
        boolean isFav = MobileCatalogEngine.isFavourite(this, item.title);
        boolean isYt = YouTubeVodEngine.isYouTubeItem(item.identifier);
        String[] opts = {
            isYt ? "▶  Watch in YouTube WebView" : "▶  Play / Select Video Files",
            isFav ? "☆  Remove from My List" : "★  Add to My List",
            isYt ? "ⓘ  Channel & Video Details" : "ⓘ  Synopsis & Archive Details"
        };
        ThemeDialogs.showMenu(this, isYt ? "▶" : "🎞", item.title + (item.year.isEmpty() ? "" : " (" + item.year + ")"), opts, -1, idx -> {
            if (idx == 0) {
                openArchiveItemAndPlay(item.title, item.identifier, item.year);
            } else if (idx == 1) {
                String favUrl = isYt ? YouTubeVodEngine.toItemId(item.identifier) : ("archive_item:" + item.identifier);
                String favSrc = isYt ? "Free VOD • YouTube" : "Free VOD";
                MobileCatalogEngine.setChannelFavourite(this, item.title,
                    favUrl, item.posterUrl, item.year, favSrc, !isFav);
                Toast.makeText(this, isFav ? "Removed from My List" : "Added to My List ★", Toast.LENGTH_SHORT).show();
                if (onFavChanged != null) onFavChanged.run();
            } else if (idx == 2) {
                StringBuilder sb = new StringBuilder();
                if (!item.year.isEmpty()) sb.append("Year: ").append(item.year).append("\n");
                if (!item.collectionLabel.isEmpty()) sb.append("Collection: ").append(item.collectionLabel).append("\n");
                if (!item.creator.isEmpty()) sb.append("Creator: ").append(item.creator).append("\n");
                if (item.downloads > 0L) sb.append("Downloads: ").append(item.downloads).append("\n");
                if (item.avgRating > 0.05) sb.append("Rating: ★ ").append(String.format(Locale.US, "%.1f", item.avgRating)).append("\n");
                if (isYt) {
                    sb.append("YouTube ID: ").append(YouTubeVodEngine.extractVideoId(item.identifier)).append("\n");
                    sb.append("Playback: Official YouTube IFrame WebView\n\n");
                    sb.append(item.description.isEmpty() ? "Official free upload hosted on YouTube." : item.description);
                } else {
                    sb.append("Item ID: ").append(item.identifier).append("\n\n");
                    sb.append(item.description.isEmpty() ? "Public domain / open-access media hosted by Archive.org." : item.description);
                }
                ThemeDialogs.showMessage(this, "ⓘ", item.title, sb.toString(), "OK", null);
            }
        }, "CLOSE");
    }

    private void showFreeVodScreen() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(12), dp(10), dp(12), 0);

        // Header
        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        layout.addView(hdr, lp(-1, -2, 0, 8));

        TextView titleTxt = ThemeDialogs.text(this, "Free VOD • Archive", 18, ThemeDialogs.WHITE, true);
        hdr.addView(titleTxt, new LinearLayout.LayoutParams(0, -2, 1f));

        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(-2, -2);
        hp.rightMargin = dp(6);
        TextView infoBtn = miniActionChip("ⓘ Info", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        infoBtn.setOnClickListener(v -> showArchiveNoticeDialog());
        hdr.addView(infoBtn, hp);

        TextView sortBtn = miniActionChip("↕ " + ArchiveVodEngine.sortLabel(freeVodSort, true), ThemeDialogs.RED_DARK, ThemeDialogs.RED);
        hdr.addView(sortBtn, hp);

        TextView refreshBtn = miniActionChip("↻", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        hdr.addView(refreshBtn);

        // Search row
        LinearLayout searchRow = new LinearLayout(this);
        searchRow.setOrientation(LinearLayout.HORIZONTAL);
        searchRow.setGravity(Gravity.CENTER_VERTICAL);
        layout.addView(searchRow, lp(-1, -2, 0, 8));

        EditText searchEt = styledInput("Search Archive.org (Chaplin, Lucy, Wrestling…)", false);
        searchEt.setText(freeVodQuery);
        searchEt.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        searchRow.addView(searchEt, new LinearLayout.LayoutParams(0, dp(40), 1f));

        TextView goBtn = miniActionChip("Go", ThemeDialogs.RED_DARK, ThemeDialogs.RED);
        LinearLayout.LayoutParams gp = new LinearLayout.LayoutParams(-2, dp(40));
        gp.leftMargin = dp(6);
        searchRow.addView(goBtn, gp);

        // Collections strip
        HorizontalScrollView cScroll = new HorizontalScrollView(this);
        cScroll.setHorizontalScrollBarEnabled(false);
        layout.addView(cScroll, lp(-1, -2, 0, 6));
        LinearLayout colStrip = new LinearLayout(this);
        colStrip.setOrientation(LinearLayout.HORIZONTAL);
        cScroll.addView(colStrip, new ViewGroup.LayoutParams(-2, -2));

        // Status + Load more header strip
        LinearLayout subRow = new LinearLayout(this);
        subRow.setOrientation(LinearLayout.HORIZONTAL);
        subRow.setGravity(Gravity.CENTER_VERTICAL);
        layout.addView(subRow, lp(-1, -2, 0, 6));

        TextView statusTxt = ThemeDialogs.text(this, "Loading Archive.org classics…", 12, ThemeDialogs.MUTED, false);
        subRow.addView(statusTxt, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView loadMoreBtn = miniActionChip("+ More", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        loadMoreBtn.setVisibility(View.GONE);
        subRow.addView(loadMoreBtn);

        GridView grid = new GridView(this);
        int widthDp = Math.round(getResources().getDisplayMetrics().widthPixels / getResources().getDisplayMetrics().density);
        int cols = widthDp >= 820 ? 5 : (widthDp >= 560 ? 4 : 3);
        grid.setNumColumns(cols);
        grid.setHorizontalSpacing(dp(8));
        grid.setVerticalSpacing(dp(10));
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setPadding(0, 0, 0, dp(14));
        grid.setClipToPadding(false);
        layout.addView(grid, new LinearLayout.LayoutParams(-1, 0, 1f));

        setContentChild(layout);

        int screenW = getResources().getDisplayMetrics().widthPixels;
        final int cardW = Math.max(dp(96), (screenW - dp(24) - dp(8) * (cols - 1)) / cols);
        final int posterH = (int) (cardW * 1.45f);
        final int[] reqSeq = {0};

        final BaseAdapter adapter = new BaseAdapter() {
            @Override public int getCount() { return freeVodItems.size(); }
            @Override public Object getItem(int pos) { return freeVodItems.get(pos); }
            @Override public long getItemId(int pos) { return pos; }
            @Override public View getView(int pos, View convertView, ViewGroup parent) {
                PosterHolder h;
                if (convertView == null) {
                    convertView = buildPosterCard(cardW, posterH, h = new PosterHolder());
                    convertView.setTag(h);
                } else {
                    h = (PosterHolder) convertView.getTag();
                }
                ArchiveVodEngine.ArchiveItem it = freeVodItems.get(pos);
                boolean isFav = MobileCatalogEngine.isFavourite(MainActivity.this, it.title);
                h.title.setText(it.title + (isFav ? " ★" : ""));
                String plays = ArchiveVodEngine.formatPlays(it.downloads);
                h.sub.setText((it.year.isEmpty() ? "" : it.year + " • ")
                    + it.collectionLabel + (plays.isEmpty() ? "" : " • " + plays));

                if (it.avgRating > 0.1) {
                    h.badge.setVisibility(View.VISIBLE);
                    h.badge.setText("★ " + String.format(Locale.US, "%.1f", it.avgRating));
                } else {
                    h.badge.setVisibility(View.GONE);
                }
                h.progressTxt.setVisibility(View.GONE);
                engine.loadPosterInto(MainActivity.this, h.img, h.fallback, it.title, it.posterUrl, cardW, posterH);
                return convertView;
            }
        };
        grid.setAdapter(adapter);

        final Runnable[] renderCollectionsRef = {null};
        final java.util.function.BiConsumer<Boolean, Boolean> loadArchive = (append, forceNet) -> {
            int seq = ++reqSeq[0];
            if (renderCollectionsRef[0] != null) renderCollectionsRef[0].run();
            if ("__FAV__".equals(freeVodCol)) {
                SharedPreferences prefs = MobileCatalogEngine.prefs(this);
                Set<String> favs = MobileCatalogEngine.loadFavourites(this);
                String qLow = freeVodQuery.trim().toLowerCase(Locale.ROOT);
                freeVodItems.clear();
                for (String name : favs) {
                    String u = prefs.getString("url_" + name, "");
                    String src = prefs.getString("fav_src_" + name, "");
                    if (!ArchiveVodEngine.isArchiveFavourite(u, src)) continue;
                    boolean isYt = YouTubeVodEngine.isYouTubeItem(u);
                    String id = isYt
                        ? YouTubeVodEngine.toItemId(u)
                        : u.replaceFirst("(?i)^archive_item:", "").trim();
                    if (!qLow.isEmpty() && !name.toLowerCase(Locale.ROOT).contains(qLow)
                            && !id.toLowerCase(Locale.ROOT).contains(qLow)) continue;
                    String yr = prefs.getString("fav_id_" + name, "");
                    freeVodItems.add(new ArchiveVodEngine.ArchiveItem(id, name, yr,
                        isYt ? "Saved official YouTube channel video in My List" : "Saved in My List from Internet Archive",
                        "", 0L, 0.0, isYt ? "YouTube Official • Saved" : "Saved Free VOD"));
                }
                freeVodTotalFound = freeVodItems.size();
                adapter.notifyDataSetChanged();
                loadMoreBtn.setVisibility(View.GONE);
                statusTxt.setText(freeVodItems.isEmpty()
                    ? "No Free VOD titles saved yet. Long-press any title to save it."
                    : freeVodItems.size() + " saved Free VOD titles");
                return;
            }

            boolean isYtCol = YouTubeVodEngine.isYouTubeCollection(freeVodCol);
            if (!append) {
                statusTxt.setText(isYtCol ? "Loading YouTube channels & playlists…" : "Loading Archive.org titles…");
                loadMoreBtn.setVisibility(View.GONE);
            } else {
                statusTxt.setText(isYtCol ? "Loading more YouTube videos…" : "Loading more Archive.org titles…");
            }
            int offset = append ? freeVodItems.size() : 0;
            engine.catalogExecutor.execute(() -> {
                try {
                    ArchiveVodEngine.SearchResult res = ArchiveVodEngine.search(
                        this, freeVodCol, freeVodSort, freeVodQuery, offset, 60, forceNet);
                    runOnUiThread(() -> {
                        if (isFinishing() || !"FREE_VOD".equals(currentSection) || seq != reqSeq[0]) return;
                        if (!append) freeVodItems.clear();
                        LinkedHashMap<String, Boolean> seen = new LinkedHashMap<>();
                        for (ArchiveVodEngine.ArchiveItem cur : freeVodItems) seen.put(cur.identifier, Boolean.TRUE);
                        for (ArchiveVodEngine.ArchiveItem nItem : res.items) {
                            if (!seen.containsKey(nItem.identifier)) {
                                seen.put(nItem.identifier, Boolean.TRUE);
                                freeVodItems.add(nItem);
                            }
                        }
                        freeVodTotalFound = res.numFound;
                        adapter.notifyDataSetChanged();
                        if (freeVodItems.isEmpty()) {
                            statusTxt.setText(isYtCol ? "No matching YouTube videos found." : "No matching public-domain titles found.");
                        } else {
                            statusTxt.setText("Showing " + freeVodItems.size()
                                + (freeVodTotalFound > freeVodItems.size() ? " of " + freeVodTotalFound : "")
                                + " • " + (isYtCol ? "YouTube Official" : "Internet Archive"));
                        }
                        loadMoreBtn.setVisibility(freeVodItems.size() < freeVodTotalFound ? View.VISIBLE : View.GONE);
                    });
                } catch (Exception e) {
                    runOnUiThread(() -> {
                        if (isFinishing() || !"FREE_VOD".equals(currentSection) || seq != reqSeq[0]) return;
                        statusTxt.setText((isYtCol ? "YouTube feed error: " : "Archive.org error: ")
                            + (e.getMessage() != null ? e.getMessage() : "network failure"));
                    });
                }
            });
        };

        renderCollectionsRef[0] = () -> {
            colStrip.removeAllViews();
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(-2, -2);
            cp.rightMargin = dp(6);
            TextView favChip = chipPill("★ My List", "__FAV__".equals(freeVodCol));
            favChip.setOnClickListener(v -> { freeVodCol = "__FAV__"; loadArchive.accept(false, false); });
            colStrip.addView(favChip, cp);
            for (String[] spec : ArchiveVodEngine.COLLECTIONS) {
                TextView c = chipPill(spec[1], spec[0].equals(freeVodCol));
                c.setOnClickListener(v -> { freeVodCol = spec[0]; loadArchive.accept(false, false); });
                colStrip.addView(c, cp);
            }
        };

        sortBtn.setOnClickListener(v -> {
            String[] labels = new String[ArchiveVodEngine.SORT_OPTIONS.length];
            int curIdx = 0;
            for (int i = 0; i < ArchiveVodEngine.SORT_OPTIONS.length; i++) {
                labels[i] = ArchiveVodEngine.SORT_OPTIONS[i][1];
                if (ArchiveVodEngine.SORT_OPTIONS[i][0].equals(freeVodSort)) curIdx = i;
            }
            ThemeDialogs.showMenu(this, "↕", "Sort Free VOD", labels, curIdx, idx -> {
                freeVodSort = ArchiveVodEngine.SORT_OPTIONS[idx][0];
                sortBtn.setText("↕ " + ArchiveVodEngine.sortLabel(freeVodSort, true));
                loadArchive.accept(false, false);
            }, "CANCEL");
        });

        Runnable submitSearch = () -> {
            freeVodQuery = searchEt.getText().toString().trim();
            loadArchive.accept(false, false);
        };
        goBtn.setOnClickListener(v -> submitSearch.run());
        searchEt.setOnEditorActionListener((v, actId, ev) -> {
            if (actId == EditorInfo.IME_ACTION_SEARCH) {
                submitSearch.run();
                return true;
            }
            return false;
        });
        refreshBtn.setOnClickListener(v -> {
            ArchiveVodEngine.clearMemoryCaches();
            loadArchive.accept(false, true);
        });
        loadMoreBtn.setOnClickListener(v -> loadArchive.accept(true, false));

        grid.setOnItemClickListener((p, v, pos, id) -> {
            ArchiveVodEngine.ArchiveItem it = freeVodItems.get(pos);
            openArchiveItemAndPlay(it.title, it.identifier, it.year);
        });
        grid.setOnItemLongClickListener((p, v, pos, id) -> {
            ArchiveVodEngine.ArchiveItem it = freeVodItems.get(pos);
            showArchiveItemOptions(it, () -> {
                if ("__FAV__".equals(freeVodCol)) loadArchive.accept(false, false);
                else adapter.notifyDataSetChanged();
            });
            return true;
        });

        loadArchive.accept(false, false);
    }

    // ---- VOD MOVIES & TV SHOWS POSTER GRID ----
    private void showVodScreen(boolean series) {
        vodSeriesMode = series;
        renderVodScreen(series);
    }

    private void renderVodScreen(boolean series) {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(12), dp(10), dp(12), 0);

        // Segmented toggle + Refresh
        LinearLayout topSeg = new LinearLayout(this);
        topSeg.setOrientation(LinearLayout.HORIZONTAL);
        topSeg.setGravity(Gravity.CENTER_VERTICAL);
        layout.addView(topSeg, lp(-1, -2, 0, 8));

        TextView moviesTab = pillBtn("🎬 Movies",
            !series ? ThemeDialogs.RED_DARK : ThemeDialogs.PANEL, !series ? ThemeDialogs.RED : ThemeDialogs.DIVIDER);
        TextView showsTab = pillBtn("📺 TV Shows",
            series ? ThemeDialogs.RED_DARK : ThemeDialogs.PANEL, series ? ThemeDialogs.RED : ThemeDialogs.DIVIDER);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, dp(38), 1f);
        topSeg.addView(moviesTab, tp);
        LinearLayout.LayoutParams tp2 = new LinearLayout.LayoutParams(0, dp(38), 1f);
        tp2.leftMargin = dp(8);
        topSeg.addView(showsTab, tp2);

        TextView refreshBtn = miniActionChip("↻", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(-2, dp(38));
        rp.leftMargin = dp(8);
        topSeg.addView(refreshBtn, rp);

        moviesTab.setOnClickListener(v -> { if (vodSeriesMode) showVodScreen(false); });
        showsTab.setOnClickListener(v -> { if (!vodSeriesMode) showVodScreen(true); });

        // Category + Sort + Count strip
        LinearLayout toolsRow = new LinearLayout(this);
        toolsRow.setOrientation(LinearLayout.HORIZONTAL);
        toolsRow.setGravity(Gravity.CENTER_VERTICAL);
        layout.addView(toolsRow, lp(-1, -2, 0, 8));

        TextView catBtn = miniActionChip("All Categories ▾", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        catBtn.setMaxWidth(dp(180));
        LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(0, -2, 1f);
        cbLp.rightMargin = dp(6);
        toolsRow.addView(catBtn, cbLp);

        String sortMode = MobileCatalogEngine.loadVodSortMode(this, series);
        TextView sortBtn = miniActionChip("↕ " + vodSortShortLabel(sortMode), ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        toolsRow.addView(sortBtn, new LinearLayout.LayoutParams(0, -2, 1f));

        EditText filterEt = styledInput(series ? "Filter TV shows…" : "Filter movies…", false);
        filterEt.setText(vodSearchQuery);
        layout.addView(filterEt, lp(-1, dp(40), 0, 8));

        TextView statusTxt = ThemeDialogs.text(this, "Loading catalogue…", 13, ThemeDialogs.MUTED, false);
        statusTxt.setPadding(dp(4), dp(12), dp(4), dp(12));
        layout.addView(statusTxt);

        GridView grid = new GridView(this);
        int widthDp = Math.round(getResources().getDisplayMetrics().widthPixels / getResources().getDisplayMetrics().density);
        int cols = widthDp >= 820 ? 5 : (widthDp >= 560 ? 4 : 3);
        grid.setNumColumns(cols);
        grid.setHorizontalSpacing(dp(8));
        grid.setVerticalSpacing(dp(10));
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setPadding(0, 0, 0, dp(14));
        grid.setClipToPadding(false);
        layout.addView(grid, new LinearLayout.LayoutParams(-1, 0, 1f));

        setContentChild(layout);

        Runnable loadTask = () -> {
            statusTxt.setVisibility(View.VISIBLE);
            engine.catalogExecutor.execute(() -> {
                MobileCatalogEngine.VodCatalogResult res = engine.fetchVodCatalog(this, series, false);
                runOnUiThread(() -> {
                    if (isFinishing() || !"VOD".equals(currentSection) || vodSeriesMode != series) return;
                    if (res.problem != null) {
                        statusTxt.setText(res.problem);
                        return;
                    }
                    bindVodGrid(res, series, cols, catBtn, sortBtn, filterEt, statusTxt, grid);
                });
            });
        };

        refreshBtn.setOnClickListener(v -> {
            statusTxt.setVisibility(View.VISIBLE);
            statusTxt.setText("Refreshing catalogue…");
            engine.catalogExecutor.execute(() -> {
                MobileCatalogEngine.VodCatalogResult res = engine.fetchVodCatalog(this, series, true);
                runOnUiThread(() -> {
                    if (isFinishing() || !"VOD".equals(currentSection) || vodSeriesMode != series) return;
                    if (res.problem != null) statusTxt.setText(res.problem);
                    else bindVodGrid(res, series, cols, catBtn, sortBtn, filterEt, statusTxt, grid);
                });
            });
        });

        loadTask.run();
    }

    private void bindVodGrid(MobileCatalogEngine.VodCatalogResult res, boolean series, int cols,
            TextView catBtn, TextView sortBtn, EditText filterEt, TextView statusTxt, GridView grid) {
        SharedPreferences prefs = MobileCatalogEngine.prefs(this);
        boolean hideAdult = prefs.getBoolean("hide_adult_groups", false);
        boolean stripPrefixes = prefs.getBoolean("strip_group_prefixes", false);
        Set<String> hiddenGroups = PlaylistStore.loadHiddenGroups(prefs);
        Set<String> favs = MobileCatalogEngine.loadFavourites(this);

        LinkedHashMap<String, Integer> catCounts = new LinkedHashMap<>();
        int total = 0, favTotal = 0;
        for (MobileCatalogEngine.VodItem it : res.items) {
            String rawGrp = res.rawCatNames.getOrDefault(it.catId, "");
            if (hideAdult && PlaylistStore.isAdultGroup(rawGrp)) continue;
            if (hiddenGroups.contains(rawGrp)) continue;
            total++;
            if (favs.contains(it.title)) favTotal++;
            catCounts.put(it.catId, catCounts.getOrDefault(it.catId, 0) + 1);
        }

        ArrayList<String> catIds = new ArrayList<>();
        ArrayList<String> catLabels = new ArrayList<>();
        catIds.add("");
        catLabels.add("All (" + total + ")");
        catIds.add(MobileCatalogEngine.FAV_CAT);
        catLabels.add("★ My List (" + favTotal + ")");
        for (Map.Entry<String, String> ce : res.rawCatNames.entrySet()) {
            String raw = ce.getValue();
            if (hideAdult && PlaylistStore.isAdultGroup(raw)) continue;
            if (hiddenGroups.contains(raw)) continue;
            int cnt = catCounts.getOrDefault(ce.getKey(), 0);
            if (cnt == 0) continue;
            catIds.add(ce.getKey());
            catLabels.add((stripPrefixes ? PlaylistStore.stripGroupPrefix(raw) : raw) + " (" + cnt + ")");
        }

        String activeCat = series ? vodSeriesCat : vodMoviesCat;
        if (!catIds.contains(activeCat)) {
            if (series) vodSeriesCat = "";
            else vodMoviesCat = "";
        }

        int screenW = getResources().getDisplayMetrics().widthPixels;
        final int cardW = Math.max(dp(96), (screenW - dp(24) - dp(8) * (cols - 1)) / cols);
        final int posterH = (int) (cardW * 1.45f);

        final ArrayList<MobileCatalogEngine.VodItem> filtered = new ArrayList<>();
        final BaseAdapter adapter = new BaseAdapter() {
            @Override public int getCount() { return filtered.size(); }
            @Override public Object getItem(int pos) { return filtered.get(pos); }
            @Override public long getItemId(int pos) { return pos; }
            @Override public View getView(int pos, View convertView, ViewGroup parent) {
                PosterHolder h;
                if (convertView == null) {
                    convertView = buildPosterCard(cardW, posterH, h = new PosterHolder());
                    convertView.setTag(h);
                } else {
                    h = (PosterHolder) convertView.getTag();
                }
                MobileCatalogEngine.VodItem it = filtered.get(pos);
                h.title.setText(it.title);
                String catTxt = res.rawCatNames.getOrDefault(it.catId, it.sourceName);
                if (stripPrefixes) catTxt = PlaylistStore.stripGroupPrefix(catTxt);
                h.sub.setText((it.year > 0 ? (it.year + " • ") : "") + catTxt);

                if (it.ratingNum > 0.1) {
                    h.badge.setVisibility(View.VISIBLE);
                    h.badge.setText("★ " + String.format(Locale.US, "%.1f", it.ratingNum));
                } else {
                    h.badge.setVisibility(View.GONE);
                }

                PlaylistStore.VodProgress prog = series ? null : PlaylistStore.getVodProgress(prefs, it.urlOrSeriesId);
                if (prog != null && prog.watched) {
                    h.progressTxt.setVisibility(View.VISIBLE);
                    h.progressTxt.setText("✓ Watched");
                    h.progressTxt.setBackgroundColor(Color.argb(200, 35, 110, 65));
                } else if (prog != null && prog.hasResumePoint()) {
                    h.progressTxt.setVisibility(View.VISIBLE);
                    h.progressTxt.setText("▶ " + PlaylistStore.formatDurationMs(prog.positionMs));
                    h.progressTxt.setBackgroundColor(Color.argb(215, 220, 48, 58));
                } else {
                    h.progressTxt.setVisibility(View.GONE);
                }

                engine.loadPosterInto(MainActivity.this, h.img, h.fallback, it.title, it.posterUrl, cardW, posterH);
                return convertView;
            }
        };
        grid.setAdapter(adapter);

        Runnable rebuild = () -> {
            String curCat = series ? vodSeriesCat : vodMoviesCat;
            int catIdx = Math.max(0, catIds.indexOf(curCat));
            catBtn.setText(catLabels.get(catIdx));

            Set<String> curFavs = MobileCatalogEngine.loadFavourites(this);
            String q = vodSearchQuery.toLowerCase(Locale.ROOT).trim();
            filtered.clear();
            for (MobileCatalogEngine.VodItem it : res.items) {
                String rawGrp = res.rawCatNames.getOrDefault(it.catId, "");
                if (hideAdult && PlaylistStore.isAdultGroup(rawGrp)) continue;
                if (hiddenGroups.contains(rawGrp)) continue;
                if (MobileCatalogEngine.FAV_CAT.equals(curCat)) {
                    if (!curFavs.contains(it.title)) continue;
                } else if (!curCat.isEmpty() && !curCat.equals(it.catId)) {
                    continue;
                }
                if (!q.isEmpty() && !it.title.toLowerCase(Locale.ROOT).contains(q)) continue;
                filtered.add(it);
            }
            String mode = MobileCatalogEngine.loadVodSortMode(this, series);
            MobileCatalogEngine.sortVodItems(filtered, mode);
            adapter.notifyDataSetChanged();
            statusTxt.setVisibility(filtered.isEmpty() ? View.VISIBLE : View.GONE);
            if (filtered.isEmpty()) statusTxt.setText("No titles found matching this filter.");
        };

        catBtn.setOnClickListener(v -> {
            String curCat = series ? vodSeriesCat : vodMoviesCat;
            int checked = Math.max(0, catIds.indexOf(curCat));
            ThemeDialogs.showMenu(this, "☰", "Category", catLabels.toArray(new String[0]), checked, idx -> {
                if (series) vodSeriesCat = catIds.get(idx);
                else vodMoviesCat = catIds.get(idx);
                rebuild.run();
            }, "CANCEL");
        });

        sortBtn.setOnClickListener(v -> {
            String cur = MobileCatalogEngine.loadVodSortMode(this, series);
            int curIdx = 0;
            for (int i = 0; i < MobileCatalogEngine.VOD_SORT_KEYS.length; i++) {
                if (MobileCatalogEngine.VOD_SORT_KEYS[i].equals(cur)) { curIdx = i; break; }
            }
            ThemeDialogs.showMenu(this, "↕", "Sort Catalogue", MobileCatalogEngine.VOD_SORT_LABELS, curIdx, idx -> {
                String nextMode = MobileCatalogEngine.VOD_SORT_KEYS[idx];
                MobileCatalogEngine.saveVodSortMode(this, series, nextMode);
                sortBtn.setText("↕ " + vodSortShortLabel(nextMode));
                rebuild.run();
            }, "CANCEL");
        });

        filterEt.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) {
                vodSearchQuery = s.toString();
                rebuild.run();
            }
        });

        grid.setOnItemClickListener((parent, view, pos, id) -> {
            MobileCatalogEngine.VodItem it = filtered.get(pos);
            if (series) {
                openSeriesDetail(it.title, it.urlOrSeriesId, it.posterUrl, "VOD");
            } else {
                activeSeriesQueue.clear();
                activeSeriesEpIndex = -1;
                playVodStream(it.title, it.urlOrSeriesId, it.expectedDurationMs, -1L);
            }
        });

        grid.setOnItemLongClickListener((parent, view, pos, id) -> {
            MobileCatalogEngine.VodItem it = filtered.get(pos);
            boolean isFav = MobileCatalogEngine.isFavourite(this, it.title);
            ArrayList<String> opts = new ArrayList<>();
            opts.add(series ? "▶  Open Seasons & Episodes" : "▶  Play Movie");
            opts.add(isFav ? "★  Remove from My List" : "☆  Add to My List");
            if (!series) {
                PlaylistStore.VodProgress prog = PlaylistStore.getVodProgress(prefs, it.urlOrSeriesId);
                boolean watched = prog != null && prog.watched;
                opts.add(watched ? "↺  Mark Unwatched" : "✓  Mark Watched");
            }
            ThemeDialogs.showMenu(this, series ? "📺" : "🎬", it.title, opts.toArray(new String[0]), -1, idx -> {
                if (idx == 0) {
                    if (series) openSeriesDetail(it.title, it.urlOrSeriesId, it.posterUrl, "VOD");
                    else {
                        activeSeriesQueue.clear();
                        activeSeriesEpIndex = -1;
                        playVodStream(it.title, it.urlOrSeriesId, it.expectedDurationMs, -1L);
                    }
                } else if (idx == 1) {
                    MobileCatalogEngine.setChannelFavourite(this, it.title, it.urlOrSeriesId, it.posterUrl,
                        series ? it.urlOrSeriesId : "", series ? "TV Show" : "Movie", !isFav);
                    adapter.notifyDataSetChanged();
                } else if (idx == 2 && !series) {
                    PlaylistStore.VodProgress prog = PlaylistStore.getVodProgress(prefs, it.urlOrSeriesId);
                    boolean nextW = !(prog != null && prog.watched);
                    PlaylistStore.markVodWatched(prefs, it.urlOrSeriesId, nextW, it.expectedDurationMs);
                    adapter.notifyDataSetChanged();
                }
            }, "CANCEL");
            return true;
        });

        rebuild.run();
    }

    private String vodSortShortLabel(String mode) {
        switch (mode) {
            case "latest": return "Latest";
            case "added": return "Added";
            case "popular": return "Popular";
            case "rating": return "Rating";
            case "az": return "A–Z";
            case "za": return "Z–A";
            default: return "Order";
        }
    }

    private void openSeriesDetail(String title, String seriesId, String coverUrl, String backSection) {
        currentSection = "SERIES_DETAIL";
        lastOpenedSeriesName = title;
        lastOpenedSeriesId = seriesId;
        lastOpenedSeriesCover = coverUrl;
        lastOpenedSeriesBack = backSection;

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(12), dp(10), dp(12), 0);

        LinearLayout topHdr = new LinearLayout(this);
        topHdr.setOrientation(LinearLayout.HORIZONTAL);
        topHdr.setGravity(Gravity.CENTER_VERTICAL);
        layout.addView(topHdr, lp(-1, -2, 0, 10));

        TextView backBtn = miniActionChip("‹ Back", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        backBtn.setOnClickListener(v -> onBackPressed());
        topHdr.addView(backBtn);

        TextView titleView = ThemeDialogs.text(this, title, 16, ThemeDialogs.WHITE, true);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tvLp = new LinearLayout.LayoutParams(0, -2, 1f);
        tvLp.leftMargin = dp(10);
        topHdr.addView(titleView, tvLp);

        boolean fav = MobileCatalogEngine.isFavourite(this, title);
        TextView favBtn = miniActionChip(fav ? "★ Saved" : "☆ Save", fav ? ThemeDialogs.RED_DARK : ThemeDialogs.PANEL_LIGHT,
            fav ? ThemeDialogs.RED : ThemeDialogs.DIVIDER);
        favBtn.setOnClickListener(v -> {
            boolean next = !MobileCatalogEngine.isFavourite(this, title);
            MobileCatalogEngine.setChannelFavourite(this, title, seriesId, coverUrl, seriesId, "TV Show", next);
            favBtn.setText(next ? "★ Saved" : "☆ Save");
        });
        topHdr.addView(favBtn);

        TextView statusTxt = ThemeDialogs.text(this, "Loading seasons & episodes…", 13, ThemeDialogs.MUTED, false);
        layout.addView(statusTxt, lp(-1, -2, 6, 8));

        ScrollView detailContainer = new ScrollView(this);
        layout.addView(detailContainer, new LinearLayout.LayoutParams(-1, 0, 1f));
        setContentChild(layout);

        engine.catalogExecutor.execute(() -> {
            MobileCatalogEngine.SeriesDetail detail = engine.loadSeriesDetail(this, title, seriesId, coverUrl);
            runOnUiThread(() -> {
                if (isFinishing() || !"SERIES_DETAIL".equals(currentSection)) return;
                if (detail.error != null && detail.bySeason.isEmpty()) {
                    statusTxt.setText(detail.error);
                    return;
                }
                statusTxt.setVisibility(View.GONE);
                renderSeriesBody(detailContainer, detail);
            });
        });
    }

    private void renderSeriesBody(ScrollView container, MobileCatalogEngine.SeriesDetail detail) {
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(0, 0, 0, dp(20));

        // Info hero card
        LinearLayout hero = new LinearLayout(this);
        hero.setOrientation(LinearLayout.HORIZONTAL);
        hero.setPadding(dp(12), dp(12), dp(12), dp(12));
        hero.setBackground(ThemeDialogs.round(this, ThemeDialogs.PANEL, 12));
        body.addView(hero, lp(-1, -2, 0, 10));

        FrameLayout pFrame = new FrameLayout(this);
        pFrame.setBackground(ThemeDialogs.round(this, ThemeDialogs.PANEL_LIGHT, 8));
        ImageView pImg = new ImageView(this);
        pImg.setScaleType(ImageView.ScaleType.CENTER_CROP);
        TextView pFall = ThemeDialogs.text(this, "", 16, ThemeDialogs.WHITE, true);
        pFall.setGravity(Gravity.CENTER);
        pFrame.addView(pImg, new FrameLayout.LayoutParams(-1, -1));
        pFrame.addView(pFall, new FrameLayout.LayoutParams(-1, -1));
        hero.addView(pFrame, new LinearLayout.LayoutParams(dp(86), dp(124)));
        engine.loadPosterInto(this, pImg, pFall, detail.title, detail.coverUrl, dp(86), dp(124));

        LinearLayout metaCol = new LinearLayout(this);
        metaCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams mcLp = new LinearLayout.LayoutParams(0, -2, 1f);
        mcLp.leftMargin = dp(12);
        hero.addView(metaCol, mcLp);
        metaCol.addView(ThemeDialogs.text(this, detail.title, 17, ThemeDialogs.WHITE, true));
        if (!detail.meta.isEmpty()) {
            metaCol.addView(ThemeDialogs.text(this, detail.meta, 12, ThemeDialogs.RED, true), lp(-1, -2, 4, 4));
        }
        if (!detail.plot.isEmpty()) {
            TextView plot = ThemeDialogs.text(this, detail.plot, 12, ThemeDialogs.MUTED, false);
            plot.setMaxLines(5);
            plot.setEllipsize(TextUtils.TruncateAt.END);
            metaCol.addView(plot, lp(-1, -2, 4, 0));
        }

        if (detail.bySeason.isEmpty()) {
            body.addView(ThemeDialogs.text(this, "No episodes returned for this series.", 13, ThemeDialogs.MUTED, false));
            container.addView(body, new ViewGroup.LayoutParams(-1, -2));
            return;
        }

        // Flatten all episodes for Next Ep auto-queue
        final ArrayList<MobileCatalogEngine.SeriesEpisode> allFlat = new ArrayList<>();
        final ArrayList<String> seasonNames = new ArrayList<>(detail.bySeason.keySet());
        for (String sn : seasonNames) allFlat.addAll(detail.bySeason.get(sn));

        HorizontalScrollView sScroll = new HorizontalScrollView(this);
        sScroll.setHorizontalScrollBarEnabled(false);
        body.addView(sScroll, lp(-1, -2, 4, 10));
        LinearLayout sStrip = new LinearLayout(this);
        sStrip.setOrientation(LinearLayout.HORIZONTAL);
        sScroll.addView(sStrip, new ViewGroup.LayoutParams(-2, -2));

        LinearLayout epListBox = new LinearLayout(this);
        epListBox.setOrientation(LinearLayout.VERTICAL);
        body.addView(epListBox, lp(-1, -2, 0, 0));

        final String[] selectedSeason = {seasonNames.get(0)};
        SharedPreferences prefs = MobileCatalogEngine.prefs(this);

        Runnable renderSeasonEpisodes = new Runnable() {
            @Override public void run() {
                sStrip.removeAllViews();
                for (String sn : seasonNames) {
                    TextView chip = chipPill(sn, sn.equals(selectedSeason[0]));
                    chip.setOnClickListener(v -> { selectedSeason[0] = sn; run(); });
                    LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(-2, -2);
                    cp.rightMargin = dp(8);
                    sStrip.addView(chip, cp);
                }
                epListBox.removeAllViews();
                ArrayList<MobileCatalogEngine.SeriesEpisode> eps = detail.bySeason.get(selectedSeason[0]);
                if (eps == null) return;
                for (MobileCatalogEngine.SeriesEpisode ep : eps) {
                    LinearLayout row = new LinearLayout(MainActivity.this);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setPadding(dp(12), dp(11), dp(12), dp(11));
                    GradientDrawable bg = ThemeDialogs.round(MainActivity.this, ThemeDialogs.PANEL, 9);
                    bg.setStroke(dp(1), ThemeDialogs.DIVIDER);
                    row.setBackground(bg);

                    LinearLayout txtCol = new LinearLayout(MainActivity.this);
                    txtCol.setOrientation(LinearLayout.VERTICAL);
                    row.addView(txtCol, new LinearLayout.LayoutParams(0, -2, 1f));
                    txtCol.addView(ThemeDialogs.text(MainActivity.this, ep.label, 14, ThemeDialogs.WHITE, true));

                    PlaylistStore.VodProgress prog = PlaylistStore.getVodProgress(prefs, ep.url);
                    String status = "";
                    int statusColor = ThemeDialogs.MUTED;
                    if (prog != null && prog.watched) {
                        status = "✓ Watched";
                        statusColor = ThemeDialogs.GREEN;
                    } else if (prog != null && prog.hasResumePoint()) {
                        status = "▶ Resume " + PlaylistStore.formatDurationMs(prog.positionMs);
                        statusColor = ThemeDialogs.RED;
                    } else if (ep.durationMs > 0L) {
                        status = PlaylistStore.formatDurationMs(ep.durationMs);
                    }
                    if (!status.isEmpty()) {
                        txtCol.addView(ThemeDialogs.text(MainActivity.this, status, 11, statusColor, false), lp(-1, -2, 2, 0));
                    }

                    row.addView(ThemeDialogs.text(MainActivity.this, "▶", 14, ThemeDialogs.RED, true));
                    row.setOnClickListener(v -> {
                        activeSeriesQueue.clear();
                        activeSeriesQueue.addAll(allFlat);
                        activeSeriesName = detail.title;
                        activeSeriesEpIndex = allFlat.indexOf(ep);
                        playVodStream(detail.title + " • " + ep.label, ep.url, ep.durationMs, -1L);
                    });
                    epListBox.addView(row, lp(-1, -2, 0, 8));
                }
            }
        };

        renderSeasonEpisodes.run();
        container.addView(body, new ViewGroup.LayoutParams(-1, -2));
    }

    // ---- MY LIST (FAVOURITES) ----
    private static String loadMobileFavSortMode(SharedPreferences prefs) {
        String saved = prefs.getString("fav_sort_mode", "");
        if ("category".equals(saved) || "az".equals(saved) || "za".equals(saved)) return saved;
        return prefs.getBoolean("sort_descending", false) ? "za" : "az";
    }

    private void showFavouritesScreen() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(12), dp(10), dp(12), 0);

        SharedPreferences prefs = MobileCatalogEngine.prefs(this);
        Set<String> favNames = MobileCatalogEngine.loadFavourites(this);
        String sortMode = loadMobileFavSortMode(prefs);

        ArrayList<String[]> entries = new ArrayList<>(); // [name, url, logo, sid, src, kind(0=SERIES,1=MOVIE,2=LIVE)]
        int seriesCnt = 0, movieCnt = 0, liveCnt = 0;
        for (String name : favNames) {
            String url = prefs.getString("url_" + name, "");
            String logo = prefs.getString("fav_logo_" + name, "");
            String sid = prefs.getString("fav_id_" + name, "");
            String src = prefs.getString("fav_src_" + name, "");
            boolean isArchive = ArchiveVodEngine.isArchiveFavourite(url, src);
            boolean isSeries = !isArchive && ("TV Show".equalsIgnoreCase(src) || "Series".equalsIgnoreCase(src)
                || url.startsWith("m3u_series:") || (!url.isEmpty() && !url.contains("://")));
            boolean isMovie = isArchive || (!isSeries && ("Movie".equalsIgnoreCase(src) || url.contains("/movie/")));
            String kind = isSeries ? "0" : (isMovie ? "1" : "2");
            if (isSeries) seriesCnt++;
            else if (isMovie) movieCnt++;
            else liveCnt++;
            entries.add(new String[]{name, url, logo, sid, src, kind});
        }

        if ("category".equals(sortMode)) {
            entries.sort((a, b) -> {
                int r = a[5].compareTo(b[5]);
                return r != 0 ? r : MobileCatalogEngine.naturalChannelCompare(a[0], b[0]);
            });
        } else if ("za".equals(sortMode)) {
            entries.sort((a, b) -> MobileCatalogEngine.naturalChannelCompare(b[0], a[0]));
        } else {
            entries.sort((a, b) -> MobileCatalogEngine.naturalChannelCompare(a[0], b[0]));
        }

        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        layout.addView(hdr, lp(-1, -2, 0, 8));

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        hdr.addView(titleCol, new LinearLayout.LayoutParams(0, -2, 1f));
        titleCol.addView(ThemeDialogs.text(this, "My List (" + entries.size() + ")", 18, ThemeDialogs.WHITE, true));
        if (!entries.isEmpty()) {
            StringBuilder subSb = new StringBuilder();
            if (seriesCnt > 0) subSb.append(seriesCnt).append(seriesCnt == 1 ? " TV Show" : " TV Shows");
            if (movieCnt > 0) {
                if (subSb.length() > 0) subSb.append(" • ");
                subSb.append(movieCnt).append(movieCnt == 1 ? " Movie" : " Movies");
            }
            if (liveCnt > 0) {
                if (subSb.length() > 0) subSb.append(" • ");
                subSb.append(liveCnt).append(" Live TV");
            }
            titleCol.addView(ThemeDialogs.text(this, subSb.toString(), 11, ThemeDialogs.MUTED, false), lp(-1, -2, 2, 0));
        }

        String chipLabel = "category".equals(sortMode) ? "↕ Category" : ("za".equals(sortMode) ? "↕ Z-A" : "↕ A-Z");
        TextView sortBtn = miniActionChip(chipLabel, ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        sortBtn.setOnClickListener(v -> {
            String[] labels = {
                "📂  By Category (TV Shows → Movies → Live TV)",
                "Title (A–Z)",
                "Title (Z–A)"
            };
            String[] keys = {"category", "az", "za"};
            int curIdx = "category".equals(sortMode) ? 0 : ("za".equals(sortMode) ? 2 : 1);
            ThemeDialogs.showMenu(this, "↕", "Sort My List", labels, curIdx, idx -> {
                prefs.edit().putString("fav_sort_mode", keys[idx]).apply();
                showFavouritesScreen();
            }, "CANCEL");
        });
        hdr.addView(sortBtn);

        if (entries.isEmpty()) {
            layout.addView(ThemeDialogs.text(this,
                "Nothing saved yet. Tap ☆ on any channel, Free TV stream, movie, or TV show to save it here.",
                14, ThemeDialogs.MUTED, false), lp(-1, -2, 16, 12));
            setContentChild(layout);
            return;
        }

        ListView lv = new ListView(this);
        lv.setDivider(new ColorDrawable(ThemeDialogs.DIVIDER));
        lv.setDividerHeight(1);
        layout.addView(lv, new LinearLayout.LayoutParams(-1, 0, 1f));

        BaseAdapter adapter = new BaseAdapter() {
            @Override public int getCount() { return entries.size(); }
            @Override public Object getItem(int pos) { return entries.get(pos); }
            @Override public long getItemId(int pos) { return pos; }
            @Override public View getView(int pos, View convertView, ViewGroup parent) {
                ChannelHolder h;
                if (convertView == null) {
                    convertView = buildChannelRow(parent, h = new ChannelHolder());
                    convertView.setTag(h);
                } else {
                    h = (ChannelHolder) convertView.getTag();
                }
                String[] it = entries.get(pos);
                String name = it[0];
                String url = it[1];
                String logo = it[2];
                String sid = it[3];
                String src = it[4];
                boolean isSeries = "0".equals(it[5]);
                boolean isMovie = "1".equals(it[5]);

                h.title.setText(name);
                engine.loadLogoInto(MainActivity.this, h.logo, name, logo, 42);
                h.star.setText("★");
                h.star.setTextColor(ThemeDialogs.RED);
                h.star.setOnClickListener(v -> {
                    MobileCatalogEngine.setChannelFavourite(MainActivity.this, name, "", "", "", "", false);
                    showFavouritesScreen();
                });

                h.catBadge.setVisibility(View.VISIBLE);
                if (isSeries) {
                    h.catBadge.setText("TV SHOW");
                    GradientDrawable cbg = ThemeDialogs.round(MainActivity.this, ThemeDialogs.RED_DARK, 5);
                    cbg.setStroke(dp(1), ThemeDialogs.RED);
                    h.catBadge.setBackground(cbg);
                    h.catBadge.setTextColor(ThemeDialogs.WHITE);
                    h.now.setText("TV Show • Tap to view seasons & episodes");
                    h.next.setText(src);
                    h.info.setVisibility(View.GONE);
                } else if (isMovie) {
                    boolean isArch = ArchiveVodEngine.isArchiveFavourite(url, src);
                    h.catBadge.setText(isArch ? "FREE VOD" : "MOVIE");
                    GradientDrawable cbg = ThemeDialogs.round(MainActivity.this, ThemeDialogs.PANEL_LIGHT, 5);
                    cbg.setStroke(dp(1), ThemeDialogs.DIVIDER);
                    h.catBadge.setBackground(cbg);
                    h.catBadge.setTextColor(ThemeDialogs.WHITE);
                    if (isArch) {
                        String prov = YouTubeVodEngine.isYouTubeItem(url) ? "YouTube Official" : "Internet Archive";
                        h.now.setText("Free VOD" + (sid.isEmpty() ? "" : " • " + sid) + " • " + prov);
                    } else {
                        PlaylistStore.VodProgress vp = PlaylistStore.getVodProgress(prefs, url);
                        h.now.setText(vp != null && vp.watched ? "Movie • ✓ Watched"
                            : (vp != null && vp.hasResumePoint() ? "Movie • ▶ Resume " + PlaylistStore.formatDurationMs(vp.positionMs) : "Movie • On Demand"));
                    }
                    h.next.setText(src);
                    h.info.setVisibility(View.GONE);
                } else {
                    h.catBadge.setText("LIVE TV");
                    GradientDrawable cbg = ThemeDialogs.round(MainActivity.this, ThemeDialogs.BG, 5);
                    cbg.setStroke(dp(1), ThemeDialogs.DIVIDER);
                    h.catBadge.setBackground(cbg);
                    h.catBadge.setTextColor(ThemeDialogs.MUTED);
                    h.info.setVisibility(View.VISIBLE);
                    engine.bindCompactEpg(MainActivity.this, MainActivity.this, h.now, h.next,
                        url, sid, src.isEmpty() ? "Saved live channel" : ("Live • " + src));
                    h.info.setOnClickListener(v -> openProgrammeDetailsDialog(name, url, sid));
                }
                return convertView;
            }
        };
        lv.setAdapter(adapter);

        lv.setOnItemClickListener((p, v, pos, id) -> {
            String[] it = entries.get(pos);
            String name = it[0];
            String url = it[1];
            String logo = it[2];
            String sid = it[3];
            String src = it[4];
            boolean isSeries = "0".equals(it[5]);
            boolean isMovie = "1".equals(it[5]);
            if (isSeries) {
                openSeriesDetail(name, sid.isEmpty() ? url : sid, logo, "FAV");
            } else if (ArchiveVodEngine.isArchiveFavourite(url, src)) {
                openArchiveItemAndPlay(name, url, sid);
            } else if (isMovie) {
                activeSeriesQueue.clear();
                activeSeriesEpIndex = -1;
                playVodStream(name, url, 0L, -1L);
            } else {
                playLiveStream(name, url);
            }
        });

        setContentChild(layout);
    }

    // ---- SEARCH SCREEN ----
    private void showSearchScreen() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(12), dp(10), dp(12), 0);

        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        layout.addView(hdr, lp(-1, -2, 0, 8));

        TextView backBtn = miniActionChip("‹ Back", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        backBtn.setOnClickListener(v -> showSection("HOME"));
        hdr.addView(backBtn);

        TextView titleTxt = ThemeDialogs.text(this, "Search Everything", 17, ThemeDialogs.WHITE, true);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, -2, 1f);
        tp.leftMargin = dp(10);
        hdr.addView(titleTxt, tp);

        // Search input + Go btn
        LinearLayout sRow = new LinearLayout(this);
        sRow.setOrientation(LinearLayout.HORIZONTAL);
        sRow.setGravity(Gravity.CENTER_VERTICAL);
        layout.addView(sRow, lp(-1, -2, 0, 8));

        EditText qEt = styledInput("Search channels, free TV, movies, shows…", false);
        qEt.setText(searchQuery);
        qEt.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        sRow.addView(qEt, new LinearLayout.LayoutParams(0, dp(42), 1f));

        TextView goBtn = pillBtn("Search", ThemeDialogs.RED_DARK, ThemeDialogs.RED);
        LinearLayout.LayoutParams gp = new LinearLayout.LayoutParams(-2, dp(42));
        gp.leftMargin = dp(8);
        sRow.addView(goBtn, gp);

        // Scope chips
        HorizontalScrollView scopeScroll = new HorizontalScrollView(this);
        scopeScroll.setHorizontalScrollBarEnabled(false);
        layout.addView(scopeScroll, lp(-1, -2, 0, 8));
        LinearLayout scopeStrip = new LinearLayout(this);
        scopeStrip.setOrientation(LinearLayout.HORIZONTAL);
        scopeScroll.addView(scopeStrip, new ViewGroup.LayoutParams(-2, -2));

        TextView statusTxt = ThemeDialogs.text(this, "Enter at least 2 characters to search.", 13, ThemeDialogs.MUTED, false);
        layout.addView(statusTxt, lp(-1, -2, 4, 8));

        ListView lv = new ListView(this);
        lv.setDivider(new ColorDrawable(ThemeDialogs.DIVIDER));
        lv.setDividerHeight(1);
        layout.addView(lv, new LinearLayout.LayoutParams(-1, 0, 1f));

        setContentChild(layout);

        final ArrayList<SearchEntry> results = new ArrayList<>();
        final BaseAdapter adapter = new BaseAdapter() {
            @Override public int getCount() { return results.size(); }
            @Override public Object getItem(int p) { return results.get(p); }
            @Override public long getItemId(int p) { return p; }
            @Override public View getView(int pos, View convertView, ViewGroup parent) {
                ChannelHolder h;
                if (convertView == null) {
                    convertView = buildChannelRow(parent, h = new ChannelHolder());
                    convertView.setTag(h);
                } else {
                    h = (ChannelHolder) convertView.getTag();
                }
                SearchEntry se = results.get(pos);
                h.title.setText(se.title);
                h.now.setText(se.typeBadge + " • " + se.sub);
                h.next.setText("");
                h.info.setVisibility(View.GONE);
                engine.loadLogoInto(MainActivity.this, h.logo, se.title, se.logoUrl, 42);
                boolean fav = MobileCatalogEngine.isFavourite(MainActivity.this, se.title);
                h.star.setText(fav ? "★" : "☆");
                h.star.setTextColor(fav ? ThemeDialogs.RED : ThemeDialogs.MUTED);
                h.star.setOnClickListener(v -> {
                    MobileCatalogEngine.setChannelFavourite(MainActivity.this, se.title, se.urlOrSeriesId, se.logoUrl,
                        se.isSeries ? se.urlOrSeriesId : "", se.isSeries ? "TV Show" : (se.isMovie ? "Movie" : se.typeBadge), !fav);
                    notifyDataSetChanged();
                });
                return convertView;
            }
        };
        lv.setAdapter(adapter);

        Runnable runSearch = () -> {
            searchQuery = qEt.getText().toString().trim();
            if (searchQuery.length() < 2) {
                statusTxt.setVisibility(View.VISIBLE);
                statusTxt.setText("Type at least 2 characters to search.");
                return;
            }
            statusTxt.setVisibility(View.VISIBLE);
            statusTxt.setText("Searching across catalogues…");
            final String q = searchQuery.toLowerCase(Locale.ROOT);
            final String scope = searchScope;
            boolean hideAdult = MobileCatalogEngine.prefs(this).getBoolean("hide_adult_groups", false);
            engine.catalogExecutor.execute(() -> {
                ArrayList<SearchEntry> hits = new ArrayList<>();
                if ("ALL".equals(scope) || "LIVE".equals(scope)) {
                    MobileCatalogEngine.ProviderChannelData chData = engine.loadProviderChannelData(this, false);
                    for (String[] ch : chData.channels) {
                        if (hideAdult && PlaylistStore.isAdultGroup(ch[6])) continue;
                        if (ch[0].toLowerCase(Locale.ROOT).contains(q)) {
                            hits.add(new SearchEntry(ch[0], ch[1], ch[2], ch[3], "LIVE", false, false));
                            if (hits.size() >= 150) break;
                        }
                    }
                }
                if ("ALL".equals(scope) || "FREE".equals(scope)) {
                    MobileCatalogEngine.FreeTvCatalogData fd = engine.loadFreeTvCatalog(this, false);
                    for (MobileCatalogEngine.FreeChannel fc : fd.channels) {
                        if (fc.name.toLowerCase(Locale.ROOT).contains(q)) {
                            hits.add(new SearchEntry(fc.name, fc.countryLabel + " • " + fc.language, fc.url, fc.logo, "FREE TV", false, false));
                            if (hits.size() >= 250) break;
                        }
                    }
                }
                if ("ALL".equals(scope) || "FREE_VOD".equals(scope)) {
                    try {
                        ArchiveVodEngine.SearchResult ar = ArchiveVodEngine.search(
                            this, "all", "popular", searchQuery, 0,
                            "FREE_VOD".equals(scope) ? 40 : 12, false);
                        YouTubeVodEngine.FetchResult yr = YouTubeVodEngine.search(
                            this, YouTubeVodEngine.COL_YT_ALL, "popular", searchQuery, 0,
                            "FREE_VOD".equals(scope) ? 30 : 10, false);
                        ArrayList<ArchiveVodEngine.ArchiveItem> merged = new ArrayList<>();
                        int max = Math.max(ar.items.size(), yr.items.size());
                        for (int i = 0; i < max; i++) {
                            if (i < yr.items.size()) merged.add(yr.items.get(i));
                            if (i < ar.items.size()) merged.add(ar.items.get(i));
                        }
                        for (ArchiveVodEngine.ArchiveItem ai : merged) {
                            boolean isYt = YouTubeVodEngine.isYouTubeItem(ai.identifier);
                            String sub = (isYt ? "YouTube Official" : "Internet Archive")
                                + (ai.year.isEmpty() ? "" : " • " + ai.year)
                                + (ai.collectionLabel.isEmpty() ? "" : " • " + ai.collectionLabel);
                            String urlVal = isYt ? YouTubeVodEngine.toItemId(ai.identifier) : ("archive_item:" + ai.identifier);
                            hits.add(new SearchEntry(ai.title, sub, urlVal,
                                ai.posterUrl, "FREE VOD", true, false));
                        }
                    } catch (Exception ignored) { }
                }
                if ("ALL".equals(scope) || "MOVIES".equals(scope)) {
                    MobileCatalogEngine.VodCatalogResult mv = engine.fetchVodCatalog(this, false, false);
                    for (MobileCatalogEngine.VodItem it : mv.items) {
                        if (it.title.toLowerCase(Locale.ROOT).contains(q)) {
                            hits.add(new SearchEntry(it.title, it.year > 0 ? String.valueOf(it.year) : it.sourceName,
                                it.urlOrSeriesId, it.posterUrl, "MOVIE", true, false));
                            if (hits.size() >= 350) break;
                        }
                    }
                }
                if ("ALL".equals(scope) || "SERIES".equals(scope)) {
                    MobileCatalogEngine.VodCatalogResult sv = engine.fetchVodCatalog(this, true, false);
                    for (MobileCatalogEngine.VodItem it : sv.items) {
                        if (it.title.toLowerCase(Locale.ROOT).contains(q)) {
                            hits.add(new SearchEntry(it.title, it.year > 0 ? String.valueOf(it.year) : it.sourceName,
                                it.urlOrSeriesId, it.posterUrl, "TV SHOW", false, true));
                            if (hits.size() >= 450) break;
                        }
                    }
                }
                runOnUiThread(() -> {
                    if (isFinishing() || !"SEARCH".equals(currentSection)) return;
                    results.clear();
                    results.addAll(hits);
                    adapter.notifyDataSetChanged();
                    statusTxt.setVisibility(results.isEmpty() ? View.VISIBLE : View.GONE);
                    if (results.isEmpty()) statusTxt.setText("No matches found for \"" + searchQuery + "\".");
                    else titleTxt.setText("Search (" + results.size() + ")");
                });
            });
        };

        String[][] scopes = {{"ALL", "All"}, {"LIVE", "Live TV"}, {"FREE", "Free TV"}, {"FREE_VOD", "Free VOD"}, {"MOVIES", "Movies"}, {"SERIES", "TV Shows"}};
        Runnable renderScopeChips = new Runnable() {
            @Override public void run() {
                scopeStrip.removeAllViews();
                for (String[] sc : scopes) {
                    TextView c = chipPill(sc[1], sc[0].equals(searchScope));
                    c.setOnClickListener(v -> {
                        searchScope = sc[0];
                        run();
                        if (qEt.getText().toString().trim().length() >= 2) runSearch.run();
                    });
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
                    lp.rightMargin = dp(6);
                    scopeStrip.addView(c, lp);
                }
            }
        };
        renderScopeChips.run();

        goBtn.setOnClickListener(v -> runSearch.run());
        qEt.setOnEditorActionListener((v, actId, ev) -> {
            if (actId == EditorInfo.IME_ACTION_SEARCH) {
                runSearch.run();
                return true;
            }
            return false;
        });

        lv.setOnItemClickListener((p, v, pos, id) -> {
            SearchEntry se = results.get(pos);
            if ("FREE VOD".equals(se.typeBadge) || (se.urlOrSeriesId != null
                    && (se.urlOrSeriesId.startsWith("archive_item:") || se.urlOrSeriesId.startsWith("yt_video:")))) {
                openArchiveItemAndPlay(se.title, se.urlOrSeriesId, "");
            } else if (se.isSeries) {
                openSeriesDetail(se.title, se.urlOrSeriesId, se.logoUrl, "SEARCH");
            } else if (se.isMovie) {
                activeSeriesQueue.clear();
                activeSeriesEpIndex = -1;
                playVodStream(se.title, se.urlOrSeriesId, 0L, -1L);
            } else {
                playLiveStream(se.title, se.urlOrSeriesId);
            }
        });
    }

    // ---- SOURCES & DEVICE BACKUP SYNC ----
    private void showSourcesScreen() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(14), dp(12), dp(14), dp(22));
        scroll.addView(body, new ViewGroup.LayoutParams(-1, -2));

        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        body.addView(hdr, lp(-1, -2, 0, 12));

        TextView backBtn = miniActionChip("‹ Back", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        backBtn.setOnClickListener(v -> showSection("HOME"));
        hdr.addView(backBtn);

        TextView t = ThemeDialogs.text(this, "Playlists & Backup Sync", 17, ThemeDialogs.WHITE, true);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, -2, 1f);
        tp.leftMargin = dp(10);
        hdr.addView(t, tp);

        // Add buttons
        LinearLayout addRow = new LinearLayout(this);
        addRow.setOrientation(LinearLayout.HORIZONTAL);
        body.addView(addRow, lp(-1, -2, 0, 14));

        TextView addXtBtn = pillBtn("+ Xtream Codes", ThemeDialogs.RED_DARK, ThemeDialogs.RED);
        addXtBtn.setOnClickListener(v -> showXtreamEditorDialog(null));
        addRow.addView(addXtBtn, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView addM3uBtn = pillBtn("+ M3U URL", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        addM3uBtn.setOnClickListener(v -> showM3uEditorDialog(null));
        LinearLayout.LayoutParams m3Lp = new LinearLayout.LayoutParams(0, -2, 1f);
        m3Lp.leftMargin = dp(8);
        addRow.addView(addM3uBtn, m3Lp);

        body.addView(ThemeDialogs.text(this, "CONFIGURED PLAYLISTS", 11, ThemeDialogs.MUTED, true), lp(-1, -2, 0, 8));

        SharedPreferences prefs = MobileCatalogEngine.prefs(this);
        ArrayList<PlaylistStore.PlaylistSource> sources = PlaylistStore.loadPlaylists(prefs, MobileCatalogEngine::decrypt);
        if (sources.isEmpty()) {
            body.addView(ThemeDialogs.text(this, "No playlists added yet. Add an Xtream Codes account, M3U URL, or restore a backup below.",
                13, ThemeDialogs.MUTED, false), lp(-1, -2, 0, 14));
        } else {
            for (PlaylistStore.PlaylistSource s : sources) {
                addPlaylistSourceCard(body, s, sources);
            }
        }

        body.addView(ThemeDialogs.text(this, "SYNC & BACKUP (TV / TIZEN / MOBILE)", 11, ThemeDialogs.MUTED, true), lp(-1, -2, 10, 8));

        addHomeCard(body, "📤  Export Backup (.json File)", "Save playlists, favourites & settings to Downloads or Google Drive", () -> {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("application/json");
            intent.putExtra(Intent.EXTRA_TITLE, "canadian-iptv-backup.json");
            startActivityForResult(intent, REQ_EXPORT_BACKUP);
        });
        addHomeCard(body, "📥  Import Backup (.json File)", "Load a backup JSON saved from Android TV, Tizen, or this device", () -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            startActivityForResult(intent, REQ_IMPORT_BACKUP);
        });
        addHomeCard(body, "🔗  Import Backup from URL", "Fetch backup JSON over HTTP/HTTPS (e.g. from your TV's QR server)", this::showImportUrlDialog);
        addHomeCard(body, "📋  Copy / Paste Clipboard Backup", "Copy config JSON or paste one directly from clipboard", this::showClipboardSyncDialog);
        addHomeCard(body, "📱  LAN QR / Browser Setup", "Open a local Wi-Fi page or QR code to send playlists & backups", this::showQrServerDialog);

        setContentChild(scroll);
    }

    private void addPlaylistSourceCard(LinearLayout body, PlaylistStore.PlaylistSource src,
            ArrayList<PlaylistStore.PlaylistSource> allSources) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(12), dp(12), dp(12));
        GradientDrawable bg = ThemeDialogs.round(this, ThemeDialogs.PANEL, 10);
        bg.setStroke(dp(1), src.enabled ? ThemeDialogs.RED : ThemeDialogs.DIVIDER);
        card.setBackground(bg);

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(row1);

        TextView nameTxt = ThemeDialogs.text(this, src.name, 15, ThemeDialogs.WHITE, true);
        row1.addView(nameTxt, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView stateBadge = ThemeDialogs.text(this,
            (src.isXtream() ? "XTREAM" : "M3U") + " • " + (src.enabled ? "ON" : "OFF"),
            10, src.enabled ? ThemeDialogs.GREEN : ThemeDialogs.MUTED, true);
        row1.addView(stateBadge);

        String subInfo = src.isXtream()
            ? (src.server + " (" + src.user + ")" + (src.expiryDisplay.isEmpty() ? "" : " • Exp: " + src.expiryDisplay))
            : src.m3uUrl;
        TextView subTxt = ThemeDialogs.text(this, subInfo, 12, ThemeDialogs.MUTED, false);
        subTxt.setSingleLine(true);
        subTxt.setEllipsize(TextUtils.TruncateAt.END);
        card.addView(subTxt, lp(-1, -2, 4, 8));

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        card.addView(btns);

        TextView togBtn = miniActionChip(src.enabled ? "Disable" : "Enable", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        TextView editBtn = miniActionChip("Edit", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        TextView testBtn = miniActionChip("Test", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        TextView delBtn = miniActionChip("Delete", ThemeDialogs.RED_DARK, ThemeDialogs.RED);

        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(-2, -2);
        bp.rightMargin = dp(6);
        btns.addView(togBtn, bp);
        btns.addView(editBtn, bp);
        btns.addView(testBtn, bp);
        btns.addView(delBtn, new LinearLayout.LayoutParams(-2, -2));

        SharedPreferences prefs = MobileCatalogEngine.prefs(this);
        togBtn.setOnClickListener(v -> {
            src.enabled = !src.enabled;
            PlaylistStore.savePlaylists(prefs, allSources, MobileCatalogEngine::encrypt);
            engine.invalidateAllProviderCaches(this);
            showSourcesScreen();
        });
        editBtn.setOnClickListener(v -> {
            if (src.isXtream()) showXtreamEditorDialog(src);
            else showM3uEditorDialog(src);
        });
        testBtn.setOnClickListener(v -> testPlaylistConnection(src));
        delBtn.setOnClickListener(v -> ThemeDialogs.showMessage(this, "!", "Delete Playlist?",
            "Remove \"" + src.name + "\" from this device?",
            "DELETE", () -> {
                allSources.remove(src);
                PlaylistStore.savePlaylists(prefs, allSources, MobileCatalogEngine::encrypt);
                engine.invalidateAllProviderCaches(this);
                showSourcesScreen();
            }, "CANCEL", null));

        body.addView(card, lp(-1, -2, 0, 10));
    }

    private void showXtreamEditorDialog(PlaylistStore.PlaylistSource existing) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);

        EditText nameEt = styledInput("Playlist Name (e.g. Main IPTV)", false);
        EditText srvEt = styledInput("Server URL (http://host:port)", false);
        EditText usrEt = styledInput("Username", false);
        EditText passEt = styledInput("Password", true);
        if (existing != null) {
            nameEt.setText(existing.name);
            srvEt.setText(existing.server);
            usrEt.setText(existing.user);
            passEt.setText(existing.pass);
        }
        form.addView(nameEt, lp(-1, dp(42), 0, 8));
        form.addView(srvEt, lp(-1, dp(42), 0, 8));
        form.addView(usrEt, lp(-1, dp(42), 0, 8));
        form.addView(passEt, lp(-1, dp(42), 0, 10));

        TextView saveBtn = pillBtn(existing == null ? "Save Xtream Playlist" : "Save Changes",
            ThemeDialogs.RED_DARK, ThemeDialogs.RED);
        form.addView(saveBtn, lp(-1, -2, 4, 0));

        Dialog d = ThemeDialogs.showCustom(this, "⇄", existing == null ? "Add Xtream Codes" : "Edit Xtream Codes",
            "XTREAM PLAYLIST", form, "CANCEL", null, srvEt);

        saveBtn.setOnClickListener(v -> {
            String srv = PlaylistStore.normalizeServerUrl(srvEt.getText().toString());
            String usr = usrEt.getText().toString().trim();
            String pwd = passEt.getText().toString().trim();
            String nm = nameEt.getText().toString().trim();
            if (srv.isEmpty() || usr.isEmpty() || pwd.isEmpty()) {
                Toast.makeText(this, "Server URL, username, and password are required", Toast.LENGTH_SHORT).show();
                return;
            }
            if (nm.isEmpty()) nm = "Xtream Provider";
            SharedPreferences prefs = MobileCatalogEngine.prefs(this);
            ArrayList<PlaylistStore.PlaylistSource> list = PlaylistStore.loadPlaylists(prefs, MobileCatalogEngine::decrypt);
            PlaylistStore.PlaylistSource target = existing;
            if (target == null) {
                target = new PlaylistStore.PlaylistSource();
                target.id = UUID.randomUUID().toString();
                target.type = "xtream";
                target.enabled = true;
                target.outputFormat = prefs.getString("live_output_format", "ts");
                list.add(target);
            } else {
                for (PlaylistStore.PlaylistSource item : list) {
                    if (item.id.equals(existing.id)) { target = item; break; }
                }
            }
            target.name = nm;
            target.server = srv;
            target.user = usr;
            target.pass = pwd;
            PlaylistStore.savePlaylists(prefs, list, MobileCatalogEngine::encrypt);
            engine.invalidateAllProviderCaches(this);
            d.dismiss();
            showSourcesScreen();
        });
    }

    private void showM3uEditorDialog(PlaylistStore.PlaylistSource existing) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);

        EditText nameEt = styledInput("Playlist Name (e.g. My M3U)", false);
        EditText urlEt = styledInput("M3U / M3U8 URL", false);
        EditText epgEt = styledInput("Optional XMLTV EPG URL", false);
        if (existing != null) {
            nameEt.setText(existing.name);
            urlEt.setText(existing.m3uUrl);
            epgEt.setText(existing.epgUrl);
        }
        form.addView(nameEt, lp(-1, dp(42), 0, 8));
        form.addView(urlEt, lp(-1, dp(42), 0, 8));
        form.addView(epgEt, lp(-1, dp(42), 0, 10));

        TextView saveBtn = pillBtn(existing == null ? "Save M3U Playlist" : "Save Changes",
            ThemeDialogs.RED_DARK, ThemeDialogs.RED);
        form.addView(saveBtn, lp(-1, -2, 4, 0));

        Dialog d = ThemeDialogs.showCustom(this, "☰", existing == null ? "Add M3U Playlist" : "Edit M3U Playlist",
            "M3U PLAYLIST", form, "CANCEL", null, urlEt);

        saveBtn.setOnClickListener(v -> {
            String url = urlEt.getText().toString().trim();
            String nm = nameEt.getText().toString().trim();
            String epg = epgEt.getText().toString().trim();
            if (url.isEmpty() || (!url.startsWith("http://") && !url.startsWith("https://"))) {
                Toast.makeText(this, "Enter a valid http:// or https:// M3U URL", Toast.LENGTH_SHORT).show();
                return;
            }
            if (nm.isEmpty()) nm = "M3U Playlist";
            SharedPreferences prefs = MobileCatalogEngine.prefs(this);
            ArrayList<PlaylistStore.PlaylistSource> list = PlaylistStore.loadPlaylists(prefs, MobileCatalogEngine::decrypt);
            PlaylistStore.PlaylistSource target = existing;
            if (target == null) {
                target = new PlaylistStore.PlaylistSource();
                target.id = UUID.randomUUID().toString();
                target.type = "m3u";
                target.enabled = true;
                list.add(target);
            } else {
                for (PlaylistStore.PlaylistSource item : list) {
                    if (item.id.equals(existing.id)) { target = item; break; }
                }
            }
            target.name = nm;
            target.m3uUrl = url;
            target.epgUrl = epg;
            PlaylistStore.savePlaylists(prefs, list, MobileCatalogEngine::encrypt);
            engine.invalidateAllProviderCaches(this);
            d.dismiss();
            showSourcesScreen();
        });
    }

    private void testPlaylistConnection(PlaylistStore.PlaylistSource src) {
        Dialog loading = ThemeDialogs.showLoading(this, "Testing Playlist", "Connecting to " + src.name + "…");
        engine.catalogExecutor.execute(() -> {
            String msg;
            boolean ok = false;
            try {
                if (src.isXtream()) {
                    String creds = "?username=" + MobileCatalogEngine.enc(src.user)
                        + "&password=" + MobileCatalogEngine.enc(src.pass);
                    JSONObject obj = new JSONObject(MobileCatalogEngine.httpGet(src.server + "/player_api.php" + creds));
                    PlaylistStore.populateUserInfo(src, obj);
                    SharedPreferences p = MobileCatalogEngine.prefs(this);
                    ArrayList<PlaylistStore.PlaylistSource> list = PlaylistStore.loadPlaylists(p, MobileCatalogEngine::decrypt);
                    for (PlaylistStore.PlaylistSource item : list) {
                        if (item.id.equals(src.id)) {
                            item.expiryDisplay = src.expiryDisplay;
                            item.accountStatus = src.accountStatus;
                            item.activeCons = src.activeCons;
                            item.maxCons = src.maxCons;
                        }
                    }
                    PlaylistStore.savePlaylists(p, list, MobileCatalogEngine::encrypt);
                    msg = "Connected successfully!\nStatus: " + src.accountStatus
                        + (src.expiryDisplay.isEmpty() ? "" : ("\nExpires: " + src.expiryDisplay))
                        + (src.maxCons.isEmpty() ? "" : ("\nConnections: " + src.activeCons + "/" + src.maxCons));
                    ok = true;
                } else {
                    ArrayList<String[]> rows = PlaylistStore.loadM3uSource(this, src, 0L, true);
                    msg = "M3U reachable! Loaded " + rows.size() + " entries.";
                    ok = true;
                }
            } catch (Exception e) {
                msg = "Connection failed: " + MobileCatalogEngine.safeError(e);
            }
            final boolean success = ok;
            final String finalMsg = msg;
            runOnUiThread(() -> {
                if (isFinishing()) return;
                loading.dismiss();
                ThemeDialogs.showMessage(this, success ? "✓" : "!", src.name, finalMsg, "OK", () -> {
                    if ("SOURCES".equals(currentSection)) showSourcesScreen();
                });
            });
        });
    }

    private void showImportUrlDialog() {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        EditText urlEt = styledInput("http://192.168.1.x:.../backup.json or https://...", false);
        form.addView(urlEt, lp(-1, dp(44), 0, 10));
        TextView btn = pillBtn("Download & Restore", ThemeDialogs.RED_DARK, ThemeDialogs.RED);
        form.addView(btn);
        Dialog d = ThemeDialogs.showCustom(this, "🔗", "Import Backup from URL", "REMOTE SYNC", form, "CANCEL", null, urlEt);
        btn.setOnClickListener(v -> {
            String url = urlEt.getText().toString().trim();
            if (url.isEmpty()) return;
            d.dismiss();
            Dialog loading = ThemeDialogs.showLoading(this, "Downloading Backup", "Fetching backup JSON…");
            engine.catalogExecutor.execute(() -> {
                String raw = null;
                String err = null;
                try { raw = MobileCatalogEngine.httpGet(url); } catch (Exception e) { err = MobileCatalogEngine.safeError(e); }
                final String fRaw = raw, fErr = err;
                runOnUiThread(() -> {
                    loading.dismiss();
                    if (fErr != null) ThemeDialogs.showMessage(this, "!", "Download Failed", fErr, "CLOSE", null);
                    else applyImportedBackup(fRaw);
                });
            });
        });
    }

    private void showClipboardSyncDialog() {
        ThemeDialogs.showMessage(this, "📋", "Clipboard Sync",
            "Copy your device backup JSON to share with another device, or paste backup JSON from your clipboard to restore.",
            "COPY BACKUP", () -> {
                String json = PlaylistStore.exportBackupJson(MobileCatalogEngine.prefs(this), MobileCatalogEngine::decrypt);
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("Canadian IPTV Backup", json));
                    Toast.makeText(this, "Backup JSON copied to clipboard", Toast.LENGTH_SHORT).show();
                }
            },
            "PASTE & RESTORE", () -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                CharSequence txt = (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip().getItemCount() > 0)
                    ? cm.getPrimaryClip().getItemAt(0).coerceToText(this) : "";
                applyImportedBackup(txt == null ? "" : txt.toString());
            },
            "CANCEL", null);
    }

    private void showQrServerDialog() {
        final LocalQrSetupServer[] srvHolder = {null};
        srvHolder[0] = new LocalQrSetupServer(new LocalQrSetupServer.Listener() {
            @Override public void onPlaylistSubmitted(PlaylistStore.PlaylistSource source) {
                runOnUiThread(() -> {
                    SharedPreferences p = MobileCatalogEngine.prefs(MainActivity.this);
                    ArrayList<PlaylistStore.PlaylistSource> list = PlaylistStore.loadPlaylists(p, MobileCatalogEngine::decrypt);
                    list.add(source);
                    PlaylistStore.savePlaylists(p, list, MobileCatalogEngine::encrypt);
                    engine.invalidateAllProviderCaches(MainActivity.this);
                    Toast.makeText(MainActivity.this, "Added: " + source.name, Toast.LENGTH_SHORT).show();
                    if ("SOURCES".equals(currentSection)) showSourcesScreen();
                });
            }
            @Override public String onExportBackupJson() {
                return PlaylistStore.exportBackupJson(MobileCatalogEngine.prefs(MainActivity.this), MobileCatalogEngine::decrypt);
            }
            @Override public boolean onRestoreBackupJson(String json) {
                boolean ok = PlaylistStore.importBackupJson(MobileCatalogEngine.prefs(MainActivity.this), json, MobileCatalogEngine::encrypt);
                if (ok) runOnUiThread(() -> {
                    engine.invalidateAllProviderCaches(MainActivity.this);
                    engine.loadRecentChannels(MainActivity.this);
                    if ("SOURCES".equals(currentSection)) showSourcesScreen();
                });
                return ok;
            }
        });

        try {
            String url = srvHolder[0].start();
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setGravity(Gravity.CENTER_HORIZONTAL);
            Bitmap qr = LocalQrSetupServer.generateQrBitmap(url, dp(190));
            if (qr != null) {
                ImageView iv = new ImageView(this);
                iv.setImageBitmap(qr);
                iv.setPadding(dp(8), dp(8), dp(8), dp(8));
                iv.setBackgroundColor(Color.WHITE);
                box.addView(iv, lp(dp(206), dp(206), 0, 12));
            }
            TextView uTxt = ThemeDialogs.text(this, url, 13, ThemeDialogs.WHITE, true);
            uTxt.setGravity(Gravity.CENTER);
            box.addView(uTxt, lp(-1, -2, 0, 6));
            box.addView(ThemeDialogs.text(this, "Open this URL from your computer or TV browser while on the same Wi-Fi network.",
                12, ThemeDialogs.MUTED, false), lp(-1, -2, 0, 4));
            ThemeDialogs.showCustom(this, "📱", "Wi-Fi Setup & Sync Server", "LAN QR SYNC", box,
                "CLOSE SERVER", dlg -> srvHolder[0].stop(), null);
        } catch (Exception e) {
            srvHolder[0].stop();
            ThemeDialogs.showMessage(this, "!", "Server Error", MobileCatalogEngine.safeError(e), "CLOSE", null);
        }
    }

    // ---- SETTINGS ----
    private void showSettingsScreen() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(14), dp(12), dp(14), dp(24));
        scroll.addView(body, new ViewGroup.LayoutParams(-1, -2));

        LinearLayout hdr = new LinearLayout(this);
        hdr.setOrientation(LinearLayout.HORIZONTAL);
        hdr.setGravity(Gravity.CENTER_VERTICAL);
        body.addView(hdr, lp(-1, -2, 0, 12));

        TextView backBtn = miniActionChip("‹ Back", ThemeDialogs.PANEL_LIGHT, ThemeDialogs.DIVIDER);
        backBtn.setOnClickListener(v -> showSection("HOME"));
        hdr.addView(backBtn);

        TextView titleTxt = ThemeDialogs.text(this, "Settings • v" + AppUpdater.getVersionName(this), 17, ThemeDialogs.WHITE, true);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, -2, 1f);
        tp.leftMargin = dp(10);
        hdr.addView(titleTxt, tp);

        SharedPreferences p = MobileCatalogEngine.prefs(this);

        body.addView(ThemeDialogs.text(this, "APP UPDATES", 11, ThemeDialogs.MUTED, true), lp(-1, -2, 0, 6));
        addSettingRow(body, "⬇  Check for App Updates",
            "Installed v" + AppUpdater.getVersionName(this) + " (build " + AppUpdater.getVersionCode(this) + ")",
            "CHECK NOW", () -> AppUpdater.checkForUpdates(this, false, () -> player != null && player.isOpen()));
        boolean autoUpd = p.getBoolean(AppUpdater.PREF_AUTO_CHECK_UPDATES, true);
        addSettingRow(body, "Auto-Check Updates on Launch",
            "Check GitHub Releases when app opens", autoUpd ? "ON" : "OFF", () -> {
                p.edit().putBoolean(AppUpdater.PREF_AUTO_CHECK_UPDATES, !autoUpd).apply();
                showSettingsScreen();
            });

        body.addView(ThemeDialogs.text(this, "STARTUP & PLAYBACK", 11, ThemeDialogs.MUTED, true), lp(-1, -2, 12, 6));
        String startup = p.getString("startup_mode", "HOME");
        String stLbl = "RESUME_CHANNEL".equals(startup) ? "Resume Channel"
            : ("LAST_SECTION".equals(startup) ? "Last Section" : "Home");
        addSettingRow(body, "On App Start", "Choose launch behaviour", stLbl, () -> {
            String[] opts = {"Home Screen", "Last Visited Section", "Resume Last Channel"};
            String[] vals = {"HOME", "LAST_SECTION", "RESUME_CHANNEL"};
            int cur = "RESUME_CHANNEL".equals(startup) ? 2 : ("LAST_SECTION".equals(startup) ? 1 : 0);
            ThemeDialogs.showMenu(this, "⌂", "On App Start", opts, cur, idx -> {
                p.edit().putString("startup_mode", vals[idx]).apply();
                showSettingsScreen();
            }, "CANCEL");
        });

        String fmt = p.getString("live_output_format", "ts");
        addSettingRow(body, "Xtream Live Output Format", "Switch .ts / .m3u8 if streams stall",
            fmt.toUpperCase(Locale.ROOT), () -> {
                String next = "ts".equalsIgnoreCase(fmt) ? "m3u8" : "ts";
                p.edit().putString("live_output_format", next).apply();
                engine.invalidateAllProviderCaches(this);
                showSettingsScreen();
            });

        boolean compat = p.getBoolean("default_compat_decoder", false);
        addSettingRow(body, "Default Compatibility Surface", "Use TextureView instead of SurfaceView by default",
            compat ? "ON" : "OFF", () -> {
                p.edit().putBoolean("default_compat_decoder", !compat).apply();
                showSettingsScreen();
            });

        boolean hud = p.getBoolean("show_stats_hud", false);
        addSettingRow(body, "Show Technical Stats HUD", "Overlay resolution, codec, fps & buffer bar on video",
            hud ? "ON" : "OFF", () -> {
                p.edit().putBoolean("show_stats_hud", !hud).apply();
                showSettingsScreen();
            });

        body.addView(ThemeDialogs.text(this, "SUBTITLES (OPENSUBTITLES V3)", 11, ThemeDialogs.MUTED, true), lp(-1, -2, 12, 6));
        String subLangCode = p.getString(OpenSubtitlesV3Helper.PREF_SUB_LANG, "eng");
        addSettingRow(body, "Preferred Subtitle Language",
            "Filter OpenSubtitles v3 results & auto-select track",
            OpenSubtitlesV3Helper.getLanguageLabel(subLangCode),
            () -> showSubtitleLanguageDialog(this::showSettingsScreen));

        int subSp = p.getInt(OpenSubtitlesV3Helper.PREF_SUB_TEXT_SP, 24);
        addSettingRow(body, "Subtitle Text Size",
            "Size used for captions during Movies, Shows & Live TV",
            subSp + " sp",
            () -> showSubtitleSizeDialog(this::showSettingsScreen));

        int subStyleIdx = Math.max(0, Math.min(OpenSubtitlesV3Helper.STYLE_LABELS.length - 1,
            p.getInt(OpenSubtitlesV3Helper.PREF_SUB_STYLE, 0)));
        addSettingRow(body, "Subtitle Appearance Style",
            "Outline, dark box, or yellow cinema caption styling",
            OpenSubtitlesV3Helper.STYLE_LABELS[subStyleIdx],
            () -> showSubtitleStyleDialog(this::showSettingsScreen));

        body.addView(ThemeDialogs.text(this, "CATALOGUE & CLEANUP", 11, ThemeDialogs.MUTED, true), lp(-1, -2, 12, 6));
        int refIdx = Math.max(0, Math.min(5, p.getInt("catalog_refresh_choice", 2)));
        addSettingRow(body, "Catalog Refresh Interval", "How often playlists refresh from provider",
            MobileCatalogEngine.REFRESH_LABELS[refIdx], () -> {
                ThemeDialogs.showMenu(this, "↻", "Refresh Interval", MobileCatalogEngine.REFRESH_LABELS, refIdx, idx -> {
                    p.edit().putInt("catalog_refresh_choice", idx).apply();
                    showSettingsScreen();
                }, "CANCEL");
            });

        boolean strip = p.getBoolean("strip_group_prefixes", false);
        addSettingRow(body, "Strip Group Prefixes", "Clean CA | / US: prefixes from category names",
            strip ? "ON" : "OFF", () -> {
                p.edit().putBoolean("strip_group_prefixes", !strip).apply();
                showSettingsScreen();
            });

        boolean hideAdult = p.getBoolean("hide_adult_groups", false);
        addSettingRow(body, "Hide Adult Groups", "Filter 18+/XXX categories from Guide & VOD",
            hideAdult ? "ON" : "OFF", () -> {
                Runnable toggleAdult = () -> {
                    p.edit().putBoolean("hide_adult_groups", !hideAdult).apply();
                    showSettingsScreen();
                };
                if (hideAdult && p.getBoolean("parental_enabled", false) && !p.getString("parental_pin", "").isEmpty() && !parentalUnlocked) {
                    ThemeDialogs.showPinDialog(this, "PIN Required", "Enter 4-digit PIN to unhide adult groups.", false, pin -> {
                        if (pin.equals(p.getString("parental_pin", ""))) {
                            parentalUnlocked = true;
                            toggleAdult.run();
                        } else Toast.makeText(this, "Incorrect PIN", Toast.LENGTH_SHORT).show();
                    }, null);
                } else toggleAdult.run();
            });

        Set<String> hidden = PlaylistStore.loadHiddenGroups(p);
        addSettingRow(body, "Hidden Category Groups", "Long-press categories to hide or unhide here",
            hidden.size() + " hidden", () -> {
                if (hidden.isEmpty()) {
                    Toast.makeText(this, "No hidden groups right now", Toast.LENGTH_SHORT).show();
                    return;
                }
                ArrayList<String> list = new ArrayList<>(hidden);
                String[] items = new String[list.size() + 1];
                for (int i = 0; i < list.size(); i++) items[i] = "↺  Unhide \"" + list.get(i) + "\"";
                items[list.size()] = "✓  Unhide ALL (" + list.size() + ")";
                ThemeDialogs.showMenu(this, "☰", "Manage Hidden Groups", items, -1, idx -> {
                    if (idx == list.size()) PlaylistStore.saveHiddenGroups(p, new LinkedHashSet<>());
                    else {
                        hidden.remove(list.get(idx));
                        PlaylistStore.saveHiddenGroups(p, hidden);
                    }
                    showSettingsScreen();
                }, "CLOSE");
            });

        addSettingRow(body, "Clear Cached Data", "Clears downloaded channels, logos & VOD disk caches", "CLEAR", () -> {
            engine.invalidateAllProviderCaches(this);
            engine.imageCache.evictAll();
            Toast.makeText(this, "All caches cleared", Toast.LENGTH_SHORT).show();
        });

        body.addView(ThemeDialogs.text(this, "PARENTAL PIN CONTROLS", 11, ThemeDialogs.MUTED, true), lp(-1, -2, 12, 6));
        boolean pinOn = p.getBoolean("parental_enabled", false) && !p.getString("parental_pin", "").isEmpty();
        addSettingRow(body, "Parental PIN Lock", "Protect Settings, app launch & adult groups",
            pinOn ? "ENABLED" : "OFF", () -> {
                if (!pinOn) {
                    ThemeDialogs.showPinDialog(this, "Create 4-Digit PIN", "Enter a 4-digit PIN", true, pin -> {
                        p.edit().putString("parental_pin", pin).putBoolean("parental_enabled", true).apply();
                        parentalUnlocked = true;
                        showSettingsScreen();
                    }, null);
                } else {
                    ThemeDialogs.showPinDialog(this, "Disable PIN", "Enter your current PIN to disable", false, pin -> {
                        if (pin.equals(p.getString("parental_pin", ""))) {
                            p.edit().putBoolean("parental_enabled", false).remove("parental_pin").apply();
                            showSettingsScreen();
                        } else Toast.makeText(this, "Incorrect PIN", Toast.LENGTH_SHORT).show();
                    }, null);
                }
            });

        if (pinOn) {
            boolean lStartup = p.getBoolean("parental_lock_startup", false);
            addSettingRow(body, "Require PIN on App Launch", "Prompt on cold launch", lStartup ? "ON" : "OFF", () -> {
                p.edit().putBoolean("parental_lock_startup", !lStartup).apply();
                showSettingsScreen();
            });
            boolean lSet = p.getBoolean("parental_lock_settings", false);
            addSettingRow(body, "Require PIN for Settings", "Lock this Settings tab", lSet ? "ON" : "OFF", () -> {
                p.edit().putBoolean("parental_lock_settings", !lSet).apply();
                showSettingsScreen();
            });
        }

        setContentChild(scroll);
    }

    private void showSubtitleLanguageDialog(Runnable onUpdated) {
        SharedPreferences prefs = MobileCatalogEngine.prefs(this);
        String cur = prefs.getString(OpenSubtitlesV3Helper.PREF_SUB_LANG, "eng");
        int curIdx = 0;
        for (int i = 0; i < OpenSubtitlesV3Helper.LANG_CODES.length; i++) {
            if (OpenSubtitlesV3Helper.LANG_CODES[i].equalsIgnoreCase(cur)) { curIdx = i; break; }
        }
        ThemeDialogs.showMenu(this, "🌐", "Preferred Subtitle Language",
            OpenSubtitlesV3Helper.LANG_LABELS, curIdx, idx -> {
                prefs.edit().putString(OpenSubtitlesV3Helper.PREF_SUB_LANG, OpenSubtitlesV3Helper.LANG_CODES[idx]).apply();
                if (player != null) player.clearOpenSubSearchCache();
                if (onUpdated != null) onUpdated.run();
            }, "CANCEL");
    }

    private void showSubtitleSizeDialog(Runnable onUpdated) {
        SharedPreferences prefs = MobileCatalogEngine.prefs(this);
        int curSp = prefs.getInt(OpenSubtitlesV3Helper.PREF_SUB_TEXT_SP, 24);
        int curIdx = 1;
        for (int i = 0; i < OpenSubtitlesV3Helper.TEXT_SP_VALUES.length; i++) {
            if (OpenSubtitlesV3Helper.TEXT_SP_VALUES[i] == curSp) { curIdx = i; break; }
        }
        ThemeDialogs.showMenu(this, "Aa", "Subtitle Text Size",
            OpenSubtitlesV3Helper.TEXT_SP_LABELS, curIdx, idx -> {
                prefs.edit().putInt(OpenSubtitlesV3Helper.PREF_SUB_TEXT_SP, OpenSubtitlesV3Helper.TEXT_SP_VALUES[idx]).apply();
                if (player != null) player.refreshSubtitleAppearance();
                if (onUpdated != null) onUpdated.run();
            }, "CANCEL");
    }

    private void showSubtitleStyleDialog(Runnable onUpdated) {
        SharedPreferences prefs = MobileCatalogEngine.prefs(this);
        int curStyle = Math.max(0, Math.min(OpenSubtitlesV3Helper.STYLE_LABELS.length - 1,
            prefs.getInt(OpenSubtitlesV3Helper.PREF_SUB_STYLE, 0)));
        ThemeDialogs.showMenu(this, "🎨", "Subtitle Appearance Style",
            OpenSubtitlesV3Helper.STYLE_LABELS, curStyle, idx -> {
                prefs.edit().putInt(OpenSubtitlesV3Helper.PREF_SUB_STYLE, idx).apply();
                if (player != null) player.refreshSubtitleAppearance();
                if (onUpdated != null) onUpdated.run();
            }, "CANCEL");
    }

    private void addSettingRow(LinearLayout body, String title, String sub, String valBadge, Runnable onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(11), dp(12), dp(11));
        GradientDrawable bg = ThemeDialogs.round(this, ThemeDialogs.PANEL, 10);
        bg.setStroke(dp(1), ThemeDialogs.DIVIDER);
        row.setBackground(bg);
        row.setOnClickListener(v -> onClick.run());

        LinearLayout txt = new LinearLayout(this);
        txt.setOrientation(LinearLayout.VERTICAL);
        row.addView(txt, new LinearLayout.LayoutParams(0, -2, 1f));
        txt.addView(ThemeDialogs.text(this, title, 14, ThemeDialogs.WHITE, true));
        txt.addView(ThemeDialogs.text(this, sub, 11, ThemeDialogs.MUTED, false), lp(-1, -2, 2, 0));

        TextView vTxt = ThemeDialogs.text(this, valBadge, 11, ThemeDialogs.RED, true);
        vTxt.setPadding(dp(10), dp(5), dp(10), dp(5));
        GradientDrawable vb = ThemeDialogs.round(this, ThemeDialogs.RED_DARK, 6);
        vb.setStroke(dp(1), ThemeDialogs.RED);
        vTxt.setBackground(vb);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(-2, -2);
        vlp.leftMargin = dp(8);
        row.addView(vTxt, vlp);

        body.addView(row, lp(-1, -2, 0, 7));
    }

    // ---- VIEW BUILDERS / ADAPTER HOLDERS ----
    private static class ChannelHolder {
        TextView logo;
        TextView title;
        TextView now;
        TextView next;
        TextView catBadge;
        TextView info;
        TextView star;
    }

    private View buildChannelRow(ViewGroup parent, ChannelHolder h) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(6), dp(9), dp(6), dp(9));
        row.setLayoutParams(new android.widget.AbsListView.LayoutParams(-1, -2));

        TextView logo = ThemeDialogs.text(this, "TV", 13, ThemeDialogs.WHITE, true);
        logo.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams lLp = new LinearLayout.LayoutParams(dp(42), dp(42));
        lLp.rightMargin = dp(10);
        row.addView(logo, lLp);
        h.logo = logo;

        LinearLayout mid = new LinearLayout(this);
        mid.setOrientation(LinearLayout.VERTICAL);
        row.addView(mid, new LinearLayout.LayoutParams(0, -2, 1f));

        TextView title = ThemeDialogs.text(this, "", 14, ThemeDialogs.WHITE, true);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        mid.addView(title);
        h.title = title;

        TextView now = ThemeDialogs.text(this, "", 12, ThemeDialogs.MUTED, false);
        now.setSingleLine(true);
        now.setEllipsize(TextUtils.TruncateAt.END);
        mid.addView(now);
        h.now = now;

        TextView next = ThemeDialogs.text(this, "", 11, Color.rgb(120, 130, 146), false);
        next.setSingleLine(true);
        next.setEllipsize(TextUtils.TruncateAt.END);
        mid.addView(next);
        h.next = next;

        TextView catBadge = ThemeDialogs.text(this, "", 9, ThemeDialogs.WHITE, true);
        catBadge.setPadding(dp(6), dp(2), dp(6), dp(2));
        catBadge.setSingleLine(true);
        catBadge.setVisibility(View.GONE);
        LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(-2, -2);
        cbLp.leftMargin = dp(6);
        row.addView(catBadge, cbLp);
        h.catBadge = catBadge;

        TextView info = ThemeDialogs.text(this, "ⓘ", 15, ThemeDialogs.MUTED, true);
        info.setGravity(Gravity.CENTER);
        info.setPadding(dp(8), dp(8), dp(8), dp(8));
        info.setFocusable(false);
        row.addView(info, new LinearLayout.LayoutParams(dp(36), dp(36)));
        h.info = info;

        TextView star = ThemeDialogs.text(this, "☆", 18, ThemeDialogs.MUTED, true);
        star.setGravity(Gravity.CENTER);
        star.setPadding(dp(6), dp(6), dp(4), dp(6));
        star.setFocusable(false);
        row.addView(star, new LinearLayout.LayoutParams(dp(36), dp(36)));
        h.star = star;

        return row;
    }

    private static class PosterHolder {
        ImageView img;
        TextView fallback;
        TextView badge;
        TextView progressTxt;
        TextView title;
        TextView sub;
    }

    private View buildPosterCard(int w, int posterH, PosterHolder h) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cardBg = ThemeDialogs.round(this, ThemeDialogs.PANEL, 9);
        cardBg.setStroke(dp(1), ThemeDialogs.DIVIDER);
        card.setBackground(cardBg);
        card.setLayoutParams(new android.widget.AbsListView.LayoutParams(-1, -2));

        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(ThemeDialogs.PANEL_LIGHT);
        card.addView(frame, new LinearLayout.LayoutParams(-1, posterH));

        ImageView img = new ImageView(this);
        img.setScaleType(ImageView.ScaleType.CENTER_CROP);
        frame.addView(img, new FrameLayout.LayoutParams(-1, -1));
        h.img = img;

        TextView fall = ThemeDialogs.text(this, "", 16, ThemeDialogs.MUTED, true);
        fall.setGravity(Gravity.CENTER);
        frame.addView(fall, new FrameLayout.LayoutParams(-1, -1));
        h.fallback = fall;

        TextView badge = ThemeDialogs.text(this, "", 10, ThemeDialogs.WHITE, true);
        badge.setPadding(dp(5), dp(2), dp(5), dp(2));
        badge.setBackgroundColor(Color.argb(190, 10, 12, 16));
        FrameLayout.LayoutParams bLp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.END);
        bLp.setMargins(0, dp(4), dp(4), 0);
        frame.addView(badge, bLp);
        h.badge = badge;

        TextView prog = ThemeDialogs.text(this, "", 10, ThemeDialogs.WHITE, true);
        prog.setGravity(Gravity.CENTER);
        prog.setPadding(dp(4), dp(3), dp(4), dp(3));
        FrameLayout.LayoutParams pLp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        frame.addView(prog, pLp);
        h.progressTxt = prog;

        LinearLayout cap = new LinearLayout(this);
        cap.setOrientation(LinearLayout.VERTICAL);
        cap.setPadding(dp(7), dp(6), dp(7), dp(7));
        card.addView(cap, new LinearLayout.LayoutParams(-1, -2));

        TextView title = ThemeDialogs.text(this, "", 12, ThemeDialogs.WHITE, true);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        cap.addView(title);
        h.title = title;

        TextView sub = ThemeDialogs.text(this, "", 10, ThemeDialogs.MUTED, false);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        cap.addView(sub, lp(-1, -2, 2, 0));
        h.sub = sub;

        return card;
    }

    private static final class SearchEntry {
        final String title, sub, urlOrSeriesId, logoUrl, typeBadge;
        final boolean isMovie, isSeries;
        SearchEntry(String title, String sub, String urlOrSeriesId, String logoUrl, String typeBadge,
                boolean isMovie, boolean isSeries) {
            this.title = title;
            this.sub = sub;
            this.urlOrSeriesId = urlOrSeriesId;
            this.logoUrl = logoUrl;
            this.typeBadge = typeBadge;
            this.isMovie = isMovie;
            this.isSeries = isSeries;
        }
    }

    private TextView chipPill(String label, boolean selected) {
        TextView tv = ThemeDialogs.text(this, label, 12, ThemeDialogs.WHITE, selected);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setPadding(dp(12), dp(6), dp(12), dp(6));
        GradientDrawable bg = ThemeDialogs.round(this, selected ? ThemeDialogs.RED_DARK : ThemeDialogs.PANEL, 16);
        bg.setStroke(dp(1), selected ? ThemeDialogs.RED : ThemeDialogs.DIVIDER);
        tv.setBackground(bg);
        return tv;
    }

    private TextView miniActionChip(String label, int bgCol, int strokeCol) {
        TextView tv = ThemeDialogs.text(this, label, 11, ThemeDialogs.WHITE, true);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(10), dp(7), dp(10), dp(7));
        GradientDrawable bg = ThemeDialogs.round(this, bgCol, 8);
        bg.setStroke(dp(1), strokeCol);
        tv.setBackground(bg);
        return tv;
    }

    private TextView pillBtn(String label, int bgCol, int strokeCol) {
        TextView tv = ThemeDialogs.text(this, label, 13, ThemeDialogs.WHITE, true);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(14), dp(9), dp(14), dp(9));
        GradientDrawable bg = ThemeDialogs.round(this, bgCol, 9);
        bg.setStroke(dp(1), strokeCol);
        tv.setBackground(bg);
        return tv;
    }

    private EditText styledInput(String hint, boolean password) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(ThemeDialogs.MUTED);
        et.setTextColor(ThemeDialogs.WHITE);
        et.setTextSize(13);
        et.setSingleLine(true);
        et.setInputType(password
            ? (InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD)
            : InputType.TYPE_CLASS_TEXT);
        et.setPadding(dp(12), dp(6), dp(12), dp(6));
        GradientDrawable bg = ThemeDialogs.round(this, ThemeDialogs.PANEL, 8);
        bg.setStroke(dp(1), ThemeDialogs.DIVIDER);
        et.setBackground(bg);
        return et;
    }

    private LinearLayout.LayoutParams lp(int w, int h, int topDp, int bottomDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.topMargin = dp(topDp);
        p.bottomMargin = dp(bottomDp);
        return p;
    }

    private int dp(int v) { return ThemeDialogs.dp(this, v); }
}
