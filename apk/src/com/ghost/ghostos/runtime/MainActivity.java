package com.ghost.ghostos.runtime;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.text.Selection;
import android.text.Spannable;
import android.text.Editable;
import android.text.Layout;
import android.text.TextWatcher;
import android.util.Log;
import android.util.TypedValue;
import android.view.ActionMode;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * GhostOS Mobile Launcher & Runtime UI:
 * - Home: Clean wallpaper-backed launcher with centered date/clock, bottom Search pill + Terminal/Settings dock,
 *         and pull-down Runtime Quick Shade holding Debian lifecycle controls & status.
 * - Terminal: Full-screen command runner (Phase 1H.4.1 bounded/batched buffer; PTY planned in Phase 1I).
 * - Settings: Runtime overview with collapsible Developer & Runtime Internals.
 */
public class MainActivity extends Activity implements RuntimeService.StateListener, RuntimeService.ShellListener {
    private static final String TAG = "GhostOS-MainActivity";
    private static final int REQ_POST_NOTIFICATIONS = 101;

    private static final int DEST_HOME = 0;
    private static final int DEST_TERMINAL = 1;
    private static final int DEST_SETTINGS = 2;
    private static final int DEST_FILES = 3;
    private static final int DEST_VNC = 4;

    private int activeDest = DEST_HOME;
    private long lastBackPressTime = 0L;

    // Root & Quick Shade overlay
    private FrameLayout rootOverlay;
    private View homeView;
    private View terminalView;
    private View settingsView;
    private FileManagerView filesView;
    private VncView vncView;
    private View vncScreen;
    private View quickShadeScrim;
    private LinearLayout quickShadePanel;
    private boolean quickShadeOpen = false;
    private float downY = 0f;
    private float terminalDownRawX = 0f;
    private float terminalDownRawY = 0f;
    private boolean terminalTouchCandidate = false;

    // Home clock & status
    private TextView dateView;
    private TextView clockView;
    private TextView homeRuntimeChip;
    private TextView homeErrorBanner;
    private final SimpleDateFormat dateFmt = new SimpleDateFormat("EEE, MMM d", Locale.US);
    private final SimpleDateFormat clockFmt = new SimpleDateFormat("h:mm", Locale.US);
    private final Handler clockHandler = new Handler(Looper.getMainLooper());
    private final Runnable clockTicker = new Runnable() {
        @Override
        public void run() {
            updateClock();
            clockHandler.postDelayed(this, 1000L);
        }
    };

    // Quick Shade controls & telemetry
    private TextView shadeStateBadge;
    private TextView shadeRootfsValue;
    private TextView shadeMetaText;
    private TextView shadeDetailText;
    private Button startButton;
    private Button stopButton;
    private Button resetButton;

    // Terminal widgets & ANSI/VT100 line buffer
    private static final long UI_FLUSH_INTERVAL_MS = 50L;

    private ScrollView termScroll;
    private TextView termOutputView;
    private TextView termPromptPrefix;
    private View terminalPromptRow;
    private final TerminalBuffer terminalBuffer = new TerminalBuffer();
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Object outputQueueLock = new Object();
    private boolean flushScheduled = false;
    private boolean scrollScheduled = false;
    private final Runnable flushRunnable = this::flushTerminalQueue;
    private boolean terminalCursorBlink = true;
    private final Runnable terminalCursorTicker = new Runnable() {
        @Override public void run() {
            if (isFinishing() || isDestroyed()) return;
            terminalCursorBlink = !terminalCursorBlink;
            if (termOutputView != null) termOutputView.invalidate();
            uiHandler.postDelayed(this, 530L);
        }
    };
    private EditText commandInput;
    private TextView ctrlKeyView;
    private TextView altKeyView;
    private boolean ctrlLatched = false;
    private boolean altLatched = false;
    private boolean handlingCtrlText = false;
    private boolean forwardingInteractiveInput = false;
    private boolean interactiveInputPending = false;
    private volatile boolean shellAtPrompt = false;
    private final Object promptScanLock = new Object();
    private String promptScanTail = "";

    private final class TerminalOutputView extends TextView {
        private final Paint cursorBackground = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint cursorForeground = new Paint(Paint.ANTI_ALIAS_FLAG);

        TerminalOutputView(Context context) {
            super(context);
            cursorBackground.setColor(Color.rgb(110, 175, 135));
            cursorForeground.setColor(Color.BLACK);
            cursorForeground.setTypeface(Typeface.MONOSPACE);
            setWillNotDraw(false);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (!terminalCursorBlink || activeDest != DEST_TERMINAL || commandInput == null
                    || !commandInput.hasFocus() || hasSelection() || !bound
                    || runtimeService == null || !runtimeService.isShellActive()) return;
            Layout textLayout = getLayout();
            if (textLayout == null || getText().length() == 0) return;
            int offset = Math.max(0, Math.min(terminalBuffer.getCursorTextOffset(), getText().length()));
            int line = textLayout.getLineForOffset(offset);
            float x = getTotalPaddingLeft() + textLayout.getPrimaryHorizontal(offset) - getScrollX();
            float top = getExtendedPaddingTop() + textLayout.getLineTop(line) - getScrollY();
            float bottom = getExtendedPaddingTop() + textLayout.getLineBottom(line) - getScrollY();
            float cellWidth = Math.max(2f, getPaint().measureText("M"));
            cursorForeground.setTextSize(getPaint().getTextSize());
            canvas.drawRect(x, top, x + cellWidth, bottom, cursorBackground);
            if (offset < getText().length() && getText().charAt(offset) != '\n') {
                float baseline = getExtendedPaddingTop() + textLayout.getLineBaseline(line) - getScrollY();
                canvas.drawText(getText(), offset, offset + 1, x, baseline, cursorForeground);
            }
        }
    }

    // Settings widgets + collapsible internals
    private TextView settingsSummaryView;
    private Button internalsToggleBtn;
    private TextView internalsDetailView;
    private boolean internalsExpanded = false;

    // Runtime & command state
    private RuntimeService runtimeService;
    private boolean bound = false;
    private volatile String activeCommandSessionId = null;
    private volatile String activeShellSessionId = null;
    private volatile String pendingShellCommand = null;
    private RuntimeState.State lastKnownState = RuntimeState.State.STOPPED;
    private long lastKnownGen = 0L;
    private int lastKnownProcs = 0;
    private String lastKnownDetail = "";

    private final List<String> commandHistory = new ArrayList<>();
    private int historyCursor = 0;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            RuntimeService.LocalBinder binder = (RuntimeService.LocalBinder) service;
            runtimeService = binder.getService();
            bound = true;
            runtimeService.addStateListener(MainActivity.this);
            runtimeService.addShellListener(MainActivity.this);
            refreshRootfsAndSettings();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            bound = false;
            runtimeService = null;
            runOnUiThread(() -> onRuntimeStateChanged(
                RuntimeState.State.STOPPED, lastKnownGen, 0, "Service disconnected"));
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Log.i(TAG, "onCreate");

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WALLPAPER);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);

        rootOverlay = new FrameLayout(this);
        rootOverlay.setBackgroundColor(Color.TRANSPARENT);

        homeView = buildWallpaperHomeView();
        homeView.setBackground(GhostTheme.ghostWallpaperDrawable(this));
        terminalView = buildTerminalView();
        settingsView = buildSettingsView();
        filesView = new FileManagerView(this);
        vncScreen = buildVncView();

        rootOverlay.addView(homeView, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        rootOverlay.addView(terminalView, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        rootOverlay.addView(settingsView, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        rootOverlay.addView(filesView, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        rootOverlay.addView(vncScreen, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        buildQuickShadeOverlay();
        setContentView(rootOverlay);

        navigateTo(DEST_HOME);
        GhostTheme.styleButtonEnabled(this, startButton, false, GhostTheme.ACCENT_GREEN);
        GhostTheme.styleButtonEnabled(this, stopButton, false, GhostTheme.ACCENT_RED);

        appendTerminalSpan("Welcome to GhostOS Debian 13 (Trixie) ARM64!\n\n", Color.WHITE);
        appendTerminalSpan("Runtime:   PRoot Userspace (Phase 1H.4.2)\n", Color.rgb(210, 210, 210));
        appendTerminalSpan("Mode:      Interactive PTY Shell (bash)\n\n", Color.rgb(210, 210, 210));
        appendTerminalSpan("Working with packages:\n", Color.WHITE);
        appendTerminalSpan(" - Update:  apt update\n", Color.rgb(210, 210, 210));
        appendTerminalSpan(" - Search:  apt search <query>\n", Color.rgb(210, 210, 210));
        appendTerminalSpan(" - Install: apt install <package>\n\n", Color.rgb(210, 210, 210));
        appendTerminalSpan("Tip: Use CTRL+C to abort a running command, ↑/↓ for history.\n", Color.rgb(165, 165, 165));

        requestNotificationPermissionIfNeeded();
        refreshRootfsAndSettings();
    }

    @Override
    protected void onStart() {
        super.onStart();
        Intent bindIntent = new Intent(this, RuntimeService.class);
        bindService(bindIntent, connection, Context.BIND_AUTO_CREATE);
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateClock();
        clockHandler.removeCallbacks(clockTicker);
        clockHandler.post(clockTicker);
        uiHandler.removeCallbacks(terminalCursorTicker);
        terminalCursorBlink = true;
        uiHandler.postDelayed(terminalCursorTicker, 530L);
    }

    @Override
    protected void onPause() {
        super.onPause();
        clockHandler.removeCallbacks(clockTicker);
        uiHandler.removeCallbacks(terminalCursorTicker);
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (bound) {
            if (runtimeService != null) {
                runtimeService.removeStateListener(this);
                runtimeService.removeShellListener(this);
            }
            unbindService(connection);
            bound = false;
        }
    }

    @Override
    protected void onDestroy() {
        uiHandler.removeCallbacksAndMessages(null);
        clockHandler.removeCallbacksAndMessages(null);
        if (filesView != null) filesView.dispose();
        if (vncView != null) vncView.dispose();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        hideKeyboard();
        if (quickShadeOpen) {
            setQuickShadeOpen(false);
            return;
        }
        if (activeDest == DEST_FILES && filesView != null && filesView.onBackPressedInView()) {
            return;
        }
        if (activeDest != DEST_HOME) {
            navigateTo(DEST_HOME);
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastBackPressTime < 2000L) {
            finish();
        } else {
            lastBackPressTime = now;
            Toast.makeText(this, "Press back again to exit GhostOS", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
            terminalTouchCandidate = false;
            if (activeDest == DEST_TERMINAL && termScroll != null) {
                android.graphics.Rect visible = new android.graphics.Rect();
                if (termScroll.getGlobalVisibleRect(visible)
                        && visible.contains((int) event.getRawX(), (int) event.getRawY())) {
                    terminalTouchCandidate = true;
                    terminalDownRawX = event.getRawX();
                    terminalDownRawY = event.getRawY();
                }
            }
        } else if (event.getActionMasked() == MotionEvent.ACTION_UP && terminalTouchCandidate) {
            boolean tap = Math.abs(event.getRawX() - terminalDownRawX) < GhostTheme.dp(this, 18)
                    && Math.abs(event.getRawY() - terminalDownRawY) < GhostTheme.dp(this, 18);
            terminalTouchCandidate = false;
            boolean handled = super.dispatchTouchEvent(event);
            if (tap && (termOutputView == null || !termOutputView.hasSelection())) focusTerminalInput();
            return handled;
        } else if (event.getActionMasked() == MotionEvent.ACTION_CANCEL) {
            terminalTouchCandidate = false;
        }
        return super.dispatchTouchEvent(event);
    }

    private void updateClock() {
        Date now = new Date();
        if (dateView != null) dateView.setText(dateFmt.format(now));
        if (clockView != null) clockView.setText(clockFmt.format(now));
    }

    private void navigateTo(int dest) {
        hideKeyboard();
        setQuickShadeOpen(false);
        activeDest = dest;
        homeView.setVisibility(dest == DEST_HOME ? View.VISIBLE : View.GONE);
        terminalView.setVisibility(dest == DEST_TERMINAL ? View.VISIBLE : View.GONE);
        settingsView.setVisibility(dest == DEST_SETTINGS ? View.VISIBLE : View.GONE);
        filesView.setVisibility(dest == DEST_FILES ? View.VISIBLE : View.GONE);
        vncScreen.setVisibility(dest == DEST_VNC ? View.VISIBLE : View.GONE);
        if (dest == DEST_TERMINAL && commandInput != null) {
            getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    | android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
            if (bound && runtimeService != null && lastKnownState == RuntimeState.State.RUNNING) {
                ensurePtyShell();
            }
            commandInput.post(() -> {
                commandInput.requestFocus();
                InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) {
                    imm.showSoftInput(commandInput, InputMethodManager.SHOW_FORCED);
                }
            });
        } else {
            getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    | android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
            if (dest == DEST_SETTINGS) refreshRootfsAndSettings();
        }
    }

    private View buildWallpaperHomeView() {
        LinearLayout screen = new LinearLayout(this);
        screen.setOrientation(LinearLayout.VERTICAL);
        screen.setBackgroundColor(Color.TRANSPARENT);
        int padX = GhostTheme.dp(this, 24);
        screen.setPadding(padX, GhostTheme.dp(this, 64), padX, GhostTheme.dp(this, 44));

        // Swipe down anywhere on the wallpaper canvas to open the Runtime Quick Shade
        screen.setOnTouchListener((v, ev) -> {
            if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
                downY = ev.getRawY();
                return true;
            } else if (ev.getActionMasked() == MotionEvent.ACTION_MOVE) {
                if (!quickShadeOpen && (ev.getRawY() - downY) > GhostTheme.dp(this, 60)) {
                    setQuickShadeOpen(true);
                    return true;
                }
            }
            return false;
        });

        // Upper zone: minimal centered date + large clock + subtle runtime status pill
        LinearLayout clockBlock = new LinearLayout(this);
        clockBlock.setOrientation(LinearLayout.VERTICAL);
        clockBlock.setGravity(Gravity.CENTER_HORIZONTAL);

        dateView = new TextView(this);
        dateView.setText(dateFmt.format(new Date()));
        dateView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        dateView.setTextColor(Color.argb(235, 255, 255, 255));
        dateView.setGravity(Gravity.CENTER);
        clockBlock.addView(dateView);

        clockView = new TextView(this);
        clockView.setText(clockFmt.format(new Date()));
        clockView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 58);
        clockView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        clockView.setTextColor(Color.WHITE);
        clockView.setGravity(Gravity.CENTER);
        clockBlock.addView(clockView);

        homeRuntimeChip = GhostTheme.monoLabel(this, "DEBIAN • STOPPED ▼", 11, GhostTheme.TEXT_MUTED);
        homeRuntimeChip.setBackground(GhostTheme.pillDrawable(this, GhostTheme.BORDER, Color.argb(185, 19, 26, 34)));
        homeRuntimeChip.setPadding(GhostTheme.dp(this, 12), GhostTheme.dp(this, 4), GhostTheme.dp(this, 12), GhostTheme.dp(this, 4));
        homeRuntimeChip.setOnClickListener(v -> toggleQuickShade());
        LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        chipLp.topMargin = GhostTheme.dp(this, 8);
        homeRuntimeChip.setLayoutParams(chipLp);
        clockBlock.addView(homeRuntimeChip);

        screen.addView(clockBlock);

        // Open middle wallpaper space
        View midSpacer = new View(this);
        midSpacer.setLayoutParams(new LinearLayout.LayoutParams(1, 0, 1.0f));
        screen.addView(midSpacer);

        homeErrorBanner = GhostTheme.monoLabel(this, "", 11, GhostTheme.ACCENT_RED);
        homeErrorBanner.setBackground(GhostTheme.boxDrawable(this, Color.argb(215, 19, 26, 34), GhostTheme.ACCENT_RED, 8));
        homeErrorBanner.setPadding(GhostTheme.dp(this, 12), GhostTheme.dp(this, 8), GhostTheme.dp(this, 12), GhostTheme.dp(this, 8));
        homeErrorBanner.setVisibility(View.GONE);
        LinearLayout.LayoutParams errLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        errLp.bottomMargin = GhostTheme.dp(this, 12);
        homeErrorBanner.setLayoutParams(errLp);
        screen.addView(homeErrorBanner);

        LinearLayout dockRow = new LinearLayout(this);
        dockRow.setOrientation(LinearLayout.HORIZONTAL);
        dockRow.setGravity(Gravity.CENTER);

        dockRow.addView(buildDockIcon(GhostTheme.terminalIconDrawable(this), () -> navigateTo(DEST_TERMINAL)));

        View fileGap = new View(this);
        fileGap.setLayoutParams(new LinearLayout.LayoutParams(GhostTheme.dp(this, 28), 1));
        dockRow.addView(fileGap);
        dockRow.addView(buildDockIcon(GhostTheme.filesIconDrawable(this), () -> navigateTo(DEST_FILES)));

        View gap = new View(this);
        gap.setLayoutParams(new LinearLayout.LayoutParams(GhostTheme.dp(this, 44), 1));
        dockRow.addView(gap);

        dockRow.addView(buildDockIcon(GhostTheme.settingsIconDrawable(this), () -> navigateTo(DEST_SETTINGS)));

        Button vnc = GhostTheme.actionButton(this, "VNC", GhostTheme.BORDER);
        vnc.setOnClickListener(v -> navigateTo(DEST_VNC));
        dockRow.addView(vnc);

        screen.addView(dockRow);
        return screen;
    }


    void navigateHomeFromFileManager() { navigateTo(DEST_HOME); }

    private View buildVncView() {
        LinearLayout screen = new LinearLayout(this);
        screen.setOrientation(LinearLayout.VERTICAL);
        screen.setBackgroundColor(Color.rgb(18, 20, 25));
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = GhostTheme.monoLabel(this, "  Debian VNC :1  127.0.0.1:5901", 13, GhostTheme.TEXT_PRIMARY);
        bar.addView(title, new LinearLayout.LayoutParams(0, GhostTheme.dp(this, 52), 1));
        Button reconnect = GhostTheme.actionButton(this, "Reconnect", GhostTheme.ACCENT_BLUE);
        reconnect.setOnClickListener(v -> vncView.connect());
        bar.addView(reconnect);
        Button home = GhostTheme.actionButton(this, "← Home", GhostTheme.BORDER);
        home.setOnClickListener(v -> { vncView.disconnect(); navigateTo(DEST_HOME); });
        bar.addView(home);
        screen.addView(bar);
        screen.addView(vncView = new VncView(this), new LinearLayout.LayoutParams(-1, 0, 1));
        return screen;
    }


    private ImageView buildDockIcon(android.graphics.drawable.Drawable drawable, Runnable onClick) {
        ImageView iv = new ImageView(this);
        iv.setImageDrawable(drawable);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int sz = GhostTheme.dp(this, 56);
        iv.setLayoutParams(new LinearLayout.LayoutParams(sz, sz));
        iv.setOnClickListener(v -> onClick.run());
        return iv;
    }

    private void buildQuickShadeOverlay() {
        quickShadeScrim = new View(this);
        quickShadeScrim.setBackgroundColor(0xAA000000);
        quickShadeScrim.setVisibility(View.GONE);
        quickShadeScrim.setOnClickListener(v -> setQuickShadeOpen(false));
        rootOverlay.addView(quickShadeScrim, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        quickShadePanel = new LinearLayout(this);
        quickShadePanel.setOrientation(LinearLayout.VERTICAL);
        quickShadePanel.setBackground(GhostTheme.boxDrawable(this, GhostTheme.BG_ELEVATED, GhostTheme.BORDER, 12));
        int pad = GhostTheme.dp(this, 16);
        quickShadePanel.setPadding(pad, pad, pad, pad);
        quickShadePanel.setVisibility(View.GONE);

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView heading = GhostTheme.monoLabel(this, "RUNTIME QUICK SHADE", 13, GhostTheme.ACCENT_CYAN);
        heading.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        heading.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
        topRow.addView(heading);

        shadeStateBadge = new TextView(this);
        shadeStateBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        GhostTheme.applyStatusBadge(this, shadeStateBadge, RuntimeState.State.STOPPED);
        topRow.addView(shadeStateBadge);
        quickShadePanel.addView(topRow);

        shadeRootfsValue = GhostTheme.monoLabel(this, "Rootfs: Checking…", 12, GhostTheme.TEXT_PRIMARY);
        shadeRootfsValue.setPadding(0, GhostTheme.dp(this, 8), 0, GhostTheme.dp(this, 2));
        quickShadePanel.addView(shadeRootfsValue);

        shadeMetaText = GhostTheme.monoLabel(this, "gen=0 • procs=0 • lock=Released", 11, GhostTheme.TEXT_MUTED);
        shadeMetaText.setPadding(0, 0, 0, GhostTheme.dp(this, 4));
        quickShadePanel.addView(shadeMetaText);

        shadeDetailText = GhostTheme.monoLabel(this, "Runtime idle", 12, GhostTheme.TEXT_PRIMARY);
        shadeDetailText.setPadding(0, 0, 0, GhostTheme.dp(this, 12));
        quickShadePanel.addView(shadeDetailText);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);

        startButton = GhostTheme.actionButton(this, "Start Debian", GhostTheme.ACCENT_GREEN);
        LinearLayout.LayoutParams sLp1 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f);
        sLp1.rightMargin = GhostTheme.dp(this, 8);
        startButton.setLayoutParams(sLp1);
        startButton.setOnClickListener(v -> onStartClicked());
        actions.addView(startButton);

        stopButton = GhostTheme.actionButton(this, "Stop Debian", GhostTheme.ACCENT_RED);
        LinearLayout.LayoutParams sLp2 = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f);
        stopButton.setLayoutParams(sLp2);
        stopButton.setOnClickListener(v -> onStopClicked());
        actions.addView(stopButton);
        quickShadePanel.addView(actions);

        resetButton = GhostTheme.actionButton(this, "Reset Failed State", GhostTheme.ACCENT_AMBER);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rLp.topMargin = GhostTheme.dp(this, 8);
        resetButton.setLayoutParams(rLp);
        resetButton.setVisibility(View.GONE);
        resetButton.setOnClickListener(v -> {
            if (bound && runtimeService != null) {
                runtimeService.resetFromFailedAsync();
            }
        });
        quickShadePanel.addView(resetButton);

        Button closeBtn = GhostTheme.actionButton(this, "Close", GhostTheme.BORDER);
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cLp.topMargin = GhostTheme.dp(this, 8);
        closeBtn.setLayoutParams(cLp);
        closeBtn.setOnClickListener(v -> setQuickShadeOpen(false));
        quickShadePanel.addView(closeBtn);

        FrameLayout.LayoutParams panelLp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP);
        panelLp.setMargins(GhostTheme.dp(this, 12), GhostTheme.dp(this, 32), GhostTheme.dp(this, 12), 0);
        rootOverlay.addView(quickShadePanel, panelLp);
    }

    private void toggleQuickShade() {
        setQuickShadeOpen(!quickShadeOpen);
    }

    private void setQuickShadeOpen(boolean open) {
        quickShadeOpen = open;
        int vis = open ? View.VISIBLE : View.GONE;
        quickShadeScrim.setVisibility(vis);
        quickShadePanel.setVisibility(vis);
        if (open) {
            quickShadePanel.bringToFront();
        }
    }

    private View buildTerminalView() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackgroundColor(Color.BLACK);
        layout.setPadding(0, GhostTheme.dp(this, 28), 0, 0);

        // Edge-to-edge pure black scrollable terminal buffer with inline prompt
        termScroll = new ScrollView(this);
        termScroll.setBackgroundColor(Color.BLACK);
        termScroll.setFillViewport(true);
        installTerminalKeyboardTap(termScroll);
        int padH = GhostTheme.dp(this, 8);
        int padV = GhostTheme.dp(this, 6);
        termScroll.setPadding(padH, padV, padH, padV);
        termScroll.addOnLayoutChangeListener((v, left, top, right, bottom,
                oldLeft, oldTop, oldRight, oldBottom) -> {
            if ((right - left) != (oldRight - oldLeft)
                    || (bottom - top) != (oldBottom - oldTop)) {
                resizePtyShell();
            }
        });
        LinearLayout.LayoutParams vpLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1.0f);
        termScroll.setLayoutParams(vpLp);

        LinearLayout termCanvas = new LinearLayout(this);
        termCanvas.setOrientation(LinearLayout.VERTICAL);
        termCanvas.setBackgroundColor(Color.BLACK);
        termOutputView = new TerminalOutputView(this);
        termOutputView.setTypeface(Typeface.MONOSPACE);
        termOutputView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        termOutputView.setTextColor(Color.WHITE);
        termOutputView.setBackgroundColor(Color.BLACK);
        termOutputView.setText("", TextView.BufferType.SPANNABLE);
        termOutputView.setTextIsSelectable(true);
        termOutputView.setCustomSelectionActionModeCallback(new ActionMode.Callback() {
            @Override public boolean onCreateActionMode(ActionMode mode, android.view.Menu menu) {
                menu.add(0, 7301, 20, "Paste");
                return true;
            }
            @Override public boolean onPrepareActionMode(ActionMode mode, android.view.Menu menu) { return false; }
            @Override public boolean onActionItemClicked(ActionMode mode, android.view.MenuItem item) {
                if (item.getItemId() == 7301) { pasteClipboardToShell(); mode.finish(); return true; }
                return false;
            }
            @Override public void onDestroyActionMode(ActionMode mode) { scheduleTerminalFlush(); }
        });
        termOutputView.setIncludeFontPadding(false);
        termOutputView.setLineSpacing(0, 1.0f);
        final float[] terminalTouchStart = new float[2];
        termOutputView.setOnTouchListener((view, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                terminalTouchStart[0] = event.getX();
                terminalTouchStart[1] = event.getY();
            } else if (event.getActionMasked() == MotionEvent.ACTION_UP
                    && !termOutputView.hasSelection()
                    && Math.abs(event.getX() - terminalTouchStart[0]) < GhostTheme.dp(this, 12)
                    && Math.abs(event.getY() - terminalTouchStart[1]) < GhostTheme.dp(this, 12)) {
                focusTerminalInput();
            }
            return false;
        });
        termCanvas.addView(termOutputView, new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // Inline Termux-style prompt row: "root@localhost:~# " + borderless monospace input
        LinearLayout promptRow = new LinearLayout(this);
        terminalPromptRow = promptRow;
        promptRow.setOrientation(LinearLayout.HORIZONTAL);
        promptRow.setGravity(Gravity.CENTER_VERTICAL);
        promptRow.setBackgroundColor(Color.BLACK);
        promptRow.setPadding(0, 0, 0, 0);
        // Keep a full-width editor target attached to the window so Android's
        // IME can create a real input connection. PTY echo remains the visible line.
        promptRow.setAlpha(0.01f);
        promptRow.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, GhostTheme.dp(this, 28)));

        termPromptPrefix = new TextView(this);
        termPromptPrefix.setTypeface(Typeface.MONOSPACE);
        termPromptPrefix.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        termPromptPrefix.setText("root@localhost:~# ");
        termPromptPrefix.setTextColor(Color.rgb(110, 175, 135));
        promptRow.addView(termPromptPrefix);

        commandInput = new EditText(this);
        commandInput.setBackgroundColor(Color.TRANSPARENT);
        commandInput.setTextColor(Color.WHITE);
        commandInput.setHintTextColor(Color.rgb(90, 90, 90));
        commandInput.setHint("");
        commandInput.setTypeface(Typeface.MONOSPACE);
        commandInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        commandInput.setSingleLine(false);
        commandInput.setFocusable(true);
        commandInput.setFocusableInTouchMode(true);
        commandInput.setShowSoftInputOnFocus(true);
        commandInput.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        commandInput.setPadding(0, 0, 0, 0);
        commandInput.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        commandInput.setLayoutParams(new LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
        commandInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND
                    || actionId == EditorInfo.IME_ACTION_DONE
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                        && event.getAction() == KeyEvent.ACTION_DOWN)) {
                if (bound && runtimeService != null && runtimeService.isShellActive()) {
                    sendShellBytesWithAlt(new byte[]{0x0d});
                    interactiveInputPending = false;
                } else onExecClicked();
                return true;
            }
            return false;
        });
        commandInput.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN || !bound || runtimeService == null
                    || !runtimeService.isShellActive()) return false;
            if (ctrlLatched) {
                int control = controlByteForKey(keyCode);
                if (control >= 0) {
                    ctrlLatched = false;
                    updateModifierKeys();
                    sendShellBytesWithAlt(new byte[]{(byte) control});
                    return true;
                }
            }
            byte[] bytes = interactiveKeyBytes(keyCode);
            if (bytes != null) {
                sendShellBytesWithAlt(bytes);
                return true;
            }
            return false;
        });
        commandInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (handlingCtrlText || forwardingInteractiveInput || !bound || runtimeService == null
                        || !runtimeService.isShellActive()) return;
                if (count > 0) {
                    if (s instanceof android.text.Spannable && android.view.inputmethod.BaseInputConnection.getComposingSpanStart((android.text.Spannable) s) >= 0) return;
                    String value = s.subSequence(start, start + count).toString();
                    if (ctrlLatched && count == 1) {
                        char ch = Character.toLowerCase(value.charAt(0));
                        if (ch >= 'a' && ch <= 'z') {
                            ctrlLatched = false;
                            updateModifierKeys();
                            sendShellBytesWithAlt(new byte[]{(byte)(ch - 'a' + 1)});
                        } else {
                            sendShellInputWithAlt(value);
                            interactiveInputPending = true;
                        }
                    } else {
                        sendShellInputWithAlt(value);
                        interactiveInputPending = true;
                    }
                    forwardingInteractiveInput = true;
                    try { ((Editable)s).delete(start, start + count); }
                    finally { forwardingInteractiveInput = false; }
                } else if (before > 0) {
                    for (int i = 0; i < before; i++) sendShellBytesWithAlt(new byte[]{0x7f});
                    interactiveInputPending = true;
                }
            }
            @Override public void afterTextChanged(Editable s) { }
        });
        promptRow.addView(commandInput);
        termCanvas.addView(promptRow);

        termScroll.addView(termCanvas);
        layout.addView(termScroll);

        // Two-row Termux Extra Keys bar docked above soft keyboard
        LinearLayout extraKeys = new LinearLayout(this);
        extraKeys.setOrientation(LinearLayout.VERTICAL);
        extraKeys.setBackgroundColor(Color.BLACK);
        extraKeys.setPadding(GhostTheme.dp(this, 2), GhostTheme.dp(this, 4),
                             GhostTheme.dp(this, 2), GhostTheme.dp(this, 6));

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.addView(buildExtraKey("ESC", () -> sendShellSpecial("\u001b")));
        row1.addView(buildExtraKey("/", () -> insertTextAtCursor("/")));
        row1.addView(buildExtraKey("-", () -> insertTextAtCursor("-")));
        row1.addView(buildExtraKey("HOME", () -> sendShellSpecial("\u001b[H")));
        row1.addView(buildExtraKey("↑", () -> sendShellSpecial("\u001b[A")));
        row1.addView(buildExtraKey("END", () -> sendShellSpecial("\u001b[F")));
        row1.addView(buildExtraKey("PGUP", () -> { if (!shellAtPrompt) sendShellSpecial("\u001b[5~"); else termScroll.pageScroll(View.FOCUS_UP); }));
        extraKeys.addView(row1);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.addView(buildExtraKey("⇥", () -> sendShellSpecial("\t")));
        ctrlKeyView = buildExtraKey("CTRL", () -> {
            ctrlLatched = !ctrlLatched;
            updateModifierKeys();
        });
        row2.addView(ctrlKeyView);
        altKeyView = buildExtraKey("ALT", () -> {
            altLatched = !altLatched;
            updateModifierKeys();
        });
        row2.addView(altKeyView);
        row2.addView(buildExtraKey("←", () -> sendShellSpecial("\u001b[D")));
        row2.addView(buildExtraKey("↓", () -> sendShellSpecial("\u001b[B")));
        row2.addView(buildExtraKey("→", () -> sendShellSpecial("\u001b[C")));
        row2.addView(buildExtraKey("PGDN", () -> { if (!shellAtPrompt) sendShellSpecial("\u001b[6~"); else termScroll.pageScroll(View.FOCUS_DOWN); }));
        extraKeys.addView(row2);

        layout.addView(extraKeys);
        return layout;
    }

    private TextView buildExtraKey(String label, Runnable action) {
        TextView key = new TextView(this);
        key.setText(label);
        key.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        key.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        key.setTextColor(Color.rgb(230, 230, 230));
        key.setGravity(Gravity.CENTER);
        key.setMinHeight(GhostTheme.dp(this, 36));
        key.setBackgroundColor(Color.BLACK);
        key.setLayoutParams(new LinearLayout.LayoutParams(
            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f));
        key.setOnClickListener(v -> {
            focusTerminalInput();
            action.run();
        });
        return key;
    }

    private void updateModifierKeys() {
        if (ctrlKeyView != null) {
            ctrlKeyView.setTextColor(ctrlLatched ? GhostTheme.ACCENT_GREEN : Color.rgb(230, 230, 230));
        }
        if (altKeyView != null) {
            altKeyView.setTextColor(altLatched ? GhostTheme.ACCENT_GREEN : Color.rgb(230, 230, 230));
        }
    }

    private void installTerminalKeyboardTap(View target) {
        final float[] start = new float[2];
        target.setOnTouchListener((view, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                start[0] = event.getX();
                start[1] = event.getY();
            } else if (event.getActionMasked() == MotionEvent.ACTION_UP
                    && (termOutputView == null || !termOutputView.hasSelection())
                    && Math.abs(event.getX() - start[0]) < GhostTheme.dp(this, 12)
                    && Math.abs(event.getY() - start[1]) < GhostTheme.dp(this, 12)) {
                focusTerminalInput();
            }
            return false;
        });
    }

    private void focusTerminalInput() {
        if (commandInput == null) return;
        commandInput.post(() -> {
            commandInput.requestFocus();
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(commandInput, InputMethodManager.SHOW_FORCED);
        });
    }

    private void insertTextAtCursor(String s) {
        if (commandInput == null) return;
        int start = Math.max(commandInput.getSelectionStart(), 0);
        int end = Math.max(commandInput.getSelectionEnd(), 0);
        commandInput.getText().replace(Math.min(start, end), Math.max(start, end), s);
    }

    private void moveCursor(int delta) {
        if (commandInput == null) return;
        int pos = Math.max(0, Math.min(commandInput.getText().length(), commandInput.getSelectionStart() + delta));
        commandInput.setSelection(pos);
    }

    private void handleCtrlC() {
        if (bound && runtimeService != null && runtimeService.isShellActive()) {
            commandInput.setText("");
            runtimeService.sendShellBytes(new byte[]{0x03});
        } else if (activeCommandSessionId != null) {
            appendTerminalSpan("^C\n", GhostTheme.ACCENT_RED);
            onCancelClicked();
        } else {
            String cur = commandInput.getText().toString();
            appendTerminalSpan("root@localhost:~# " + cur + "^C\n", Color.rgb(160, 160, 160));
            commandInput.setText("");
        }
    }

    private View buildSettingsView() {
        ScrollView sv = new ScrollView(this);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setBackgroundColor(GhostTheme.BG_PRIMARY);
        int pad = GhostTheme.dp(this, 16);
        layout.setPadding(pad, pad, pad, GhostTheme.dp(this, 24));

        LinearLayout topRow = new LinearLayout(this);
        topRow.setOrientation(LinearLayout.HORIZONTAL);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        Button backBtn = GhostTheme.actionButton(this, "← Home", GhostTheme.BORDER);
        backBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        backBtn.setMinHeight(GhostTheme.dp(this, 44));
        backBtn.setOnClickListener(v -> navigateTo(DEST_HOME));
        topRow.addView(backBtn);

        TextView heading = new TextView(this);
        heading.setText("  Runtime & App Settings");
        heading.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        heading.setTextColor(GhostTheme.TEXT_PRIMARY);
        topRow.addView(heading);
        layout.addView(topRow);

        layout.addView(GhostTheme.sectionHeader(this, "ENVIRONMENT OVERVIEW"));

        settingsSummaryView = GhostTheme.monoLabel(this, "Loading environment…", 12, GhostTheme.TEXT_PRIMARY);
        settingsSummaryView.setBackground(GhostTheme.boxDrawable(this, GhostTheme.BG_SURFACE, GhostTheme.BORDER, 10));
        int sPad = GhostTheme.dp(this, 14);
        settingsSummaryView.setPadding(sPad, sPad, sPad, sPad);
        settingsSummaryView.setLineSpacing(0, 1.35f);
        layout.addView(settingsSummaryView);

        layout.addView(GhostTheme.sectionHeader(this, "DEVELOPER & RUNTIME INTERNALS"));

        internalsToggleBtn = GhostTheme.actionButton(this, "▸ Expand Runtime Paths & Service Internals", GhostTheme.BORDER);
        internalsToggleBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        internalsToggleBtn.setOnClickListener(v -> {
            internalsExpanded = !internalsExpanded;
            internalsDetailView.setVisibility(internalsExpanded ? View.VISIBLE : View.GONE);
            internalsToggleBtn.setText(internalsExpanded
                ? "▾ Collapse Runtime Paths & Service Internals"
                : "▸ Expand Runtime Paths & Service Internals");
        });
        layout.addView(internalsToggleBtn);

        internalsDetailView = GhostTheme.monoLabel(this, "Loading internals…", 12, GhostTheme.TEXT_MUTED);
        internalsDetailView.setBackground(GhostTheme.boxDrawable(this, GhostTheme.BG_SURFACE, GhostTheme.BORDER, 10));
        internalsDetailView.setPadding(sPad, sPad, sPad, sPad);
        internalsDetailView.setLineSpacing(0, 1.35f);
        internalsDetailView.setVisibility(View.GONE);
        LinearLayout.LayoutParams detLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        detLp.topMargin = GhostTheme.dp(this, 8);
        internalsDetailView.setLayoutParams(detLp);
        layout.addView(internalsDetailView);

        sv.addView(layout);
        return sv;
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, REQ_POST_NOTIFICATIONS);
            }
        }
    }

    private void refreshRootfsAndSettings() {
        new Thread(() -> {
            RuntimePaths p = new RuntimePaths(this);
            RootfsProvisioner.ValidationReport vr = RootfsProvisioner.validateExisting(p);
            String abi = (Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0)
                ? Build.SUPPORTED_ABIS[0] : "arm64-v8a";

            String summaryText = ""
                + "Package       : " + getPackageName() + "\n"
                + "Device ABI    : " + abi + "\n"
                + "Android SDK   : API " + Build.VERSION.SDK_INT + "\n"
                + "Rootfs Status : " + vr.status + "\n"
                + "Terminal Mode : Interactive PTY Shell (bash)\n"
                + "Provisioning  : Validates existing rootfs; in-APK archive deferred to 1H.5";

            String internalsText = ""
                + "Android UID   : " + android.os.Process.myUid() + "\n"
                + "Rootfs Path   : " + vr.canonicalPath + "\n"
                + "State File    : " + p.stateFile.getAbsolutePath() + "\n"
                + "PRoot Binary  : " + p.proot.getAbsolutePath() + "\n"
                + "Service Mode  : specialUse FGS (START_NOT_STICKY, non-exported)";

            String rootfsLine = "Rootfs: " + vr.status
                + (vr.debianVersion.isEmpty() ? "" : " (Debian " + vr.debianVersion + ")");

            runOnUiThread(() -> {
                if (shadeRootfsValue != null) {
                    shadeRootfsValue.setText(rootfsLine);
                    shadeRootfsValue.setTextColor(vr.isReady() ? GhostTheme.ACCENT_GREEN : GhostTheme.ACCENT_RED);
                }
                if (!vr.isReady() && homeErrorBanner != null) {
                    homeErrorBanner.setText(vr.message);
                    homeErrorBanner.setVisibility(View.VISIBLE);
                }
                if (settingsSummaryView != null) settingsSummaryView.setText(summaryText);
                if (internalsDetailView != null) internalsDetailView.setText(internalsText);
            });
        }, "ghostos-rootfs-check").start();
    }

    private void onStartClicked() {
        if (homeErrorBanner != null) homeErrorBanner.setVisibility(View.GONE);
        Intent startIntent = new Intent(this, RuntimeService.class).setAction(RuntimeService.ACTION_START);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(startIntent);
        } else {
            startService(startIntent);
        }
    }

    private void onStopClicked() {
        if (homeErrorBanner != null) homeErrorBanner.setVisibility(View.GONE);
        if (bound && runtimeService != null) {
            runtimeService.stopRuntimeAsync();
        } else {
            Intent stopIntent = new Intent(this, RuntimeService.class).setAction(RuntimeService.ACTION_STOP);
            startService(stopIntent);
        }
    }

    private void onExecClicked() {
        if (!bound || runtimeService == null) {
            appendTerminalSpan("[error] RuntimeService not bound\n\n", GhostTheme.ACCENT_RED);
            return;
        }
        String raw = commandInput.getText().toString();
        String trimmed = raw.trim();
        commandInput.setText("");

        if (lastKnownState != RuntimeState.State.RUNNING) {
            if (!trimmed.isEmpty()) {
                appendTerminalSpan("root@localhost:~# ", Color.rgb(110, 175, 135));
                appendTerminalSpan(trimmed + "\n", Color.WHITE);
            }
            appendTerminalSpan("[error] Debian runtime is " + lastKnownState + " — start it from Home Quick Shade first.\n",
                GhostTheme.ACCENT_RED);
            return;
        }

        if (!trimmed.isEmpty()) {
            recordHistory(trimmed);
        }

        shellAtPrompt = false;
        interactiveInputPending = false;
        if (!runtimeService.isShellActive()) {
            pendingShellCommand = raw + "\n";
            ensurePtyShell();
            return;
        }

        runtimeService.sendShellInput(raw + "\n");
    }

    private void ensurePtyShell() {
        if (!bound || runtimeService == null || lastKnownState != RuntimeState.State.RUNNING) {
            return;
        }
        int[] size = currentTerminalSize();
        terminalBuffer.resizeScreenRows(size[0]);
        runtimeService.ensureShellSession(size[0], size[1]);
    }

    private void resizePtyShell() {
        if (!bound || runtimeService == null || !runtimeService.isShellActive()) {
            return;
        }
        int[] size = currentTerminalSize();
        terminalBuffer.resizeScreenRows(size[0]);
        runtimeService.resizeShell(size[0], size[1]);
    }

    private int[] currentTerminalSize() {
        int cols = 72;
        int rows = 28;
        if (termScroll != null && termScroll.getWidth() > 0 && termScroll.getHeight() > 0) {
            float charW = termOutputView.getPaint().measureText("M");
            if (charW > 0f) {
                cols = Math.max(40, Math.min(160, (int) ((termScroll.getWidth() - termScroll.getPaddingLeft() - termScroll.getPaddingRight()) / charW)));
            }
            int lineH = termOutputView.getLineHeight();
            if (lineH > 0) {
                rows = Math.max(12, Math.min(80, (termScroll.getHeight() - termScroll.getPaddingTop() - termScroll.getPaddingBottom()) / lineH));
            }
        }
        return new int[]{rows, cols};
    }

    @Override
    public void onShellStarted(String sessionId) {
        activeShellSessionId = sessionId;
        shellAtPrompt = false;
        interactiveInputPending = false;
        runOnUiThread(() -> {
            if (termPromptPrefix != null) {
                termPromptPrefix.setText("› ");
                termPromptPrefix.setTextColor(Color.rgb(110, 175, 135));
            }
            String pending = pendingShellCommand;
            pendingShellCommand = null;
            if (pending != null && bound && runtimeService != null) {
                runtimeService.sendShellInput(pending);
            }
        });
    }

    @Override
    public void onShellOutput(String chunk) {
        if (chunk != null && !chunk.isEmpty()) {
            updateShellPromptState(chunk);
            appendShellChunk(chunk);
        }
    }

    @Override
    public void onShellExited(int exitCode, String reason) {
        activeShellSessionId = null;
        shellAtPrompt = false;
        interactiveInputPending = false;
        pendingShellCommand = null;
        runOnUiThread(() -> {
            if (termPromptPrefix != null) {
                termPromptPrefix.setText("root@localhost:~# ");
                termPromptPrefix.setTextColor(lastKnownState == RuntimeState.State.RUNNING
                    ? Color.rgb(110, 175, 135) : GhostTheme.ACCENT_AMBER);
            }
            if (reason != null && !reason.isEmpty()) {
                appendTerminalSpan("\n[" + reason + "]\n", GhostTheme.ACCENT_AMBER);
            }
        });
    }

    private int controlByteForKey(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_C: return 0x03;
            case KeyEvent.KEYCODE_D: return 0x04;
            case KeyEvent.KEYCODE_L: return 0x0c;
            case KeyEvent.KEYCODE_U: return 0x15;
            case KeyEvent.KEYCODE_Z: return 0x1a;
            default: return -1;
        }
    }

    private void pasteClipboardToShell() {
        ClipboardManager clipboard = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null || !clipboard.hasPrimaryClip()) return;
        ClipData clip = clipboard.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) return;
        CharSequence text = clip.getItemAt(0).coerceToText(this);
        if (text != null && bound && runtimeService != null && runtimeService.isShellActive()) {
            runtimeService.sendShellInput(text.toString());
        }
    }

    private byte[] interactiveKeyBytes(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_ENTER: return new byte[]{0x0d};
            case KeyEvent.KEYCODE_DEL:
            case KeyEvent.KEYCODE_FORWARD_DEL: return new byte[]{0x7f};
            case KeyEvent.KEYCODE_DPAD_UP: return new byte[]{0x1b,'[','A'};
            case KeyEvent.KEYCODE_DPAD_DOWN: return new byte[]{0x1b,'[','B'};
            case KeyEvent.KEYCODE_DPAD_RIGHT: return new byte[]{0x1b,'[','C'};
            case KeyEvent.KEYCODE_DPAD_LEFT: return new byte[]{0x1b,'[','D'};
            case KeyEvent.KEYCODE_MOVE_HOME: return new byte[]{0x1b,'[','H'};
            case KeyEvent.KEYCODE_MOVE_END: return new byte[]{0x1b,'[','F'};
            case KeyEvent.KEYCODE_PAGE_UP: return new byte[]{0x1b,'[','5','~'};
            case KeyEvent.KEYCODE_PAGE_DOWN: return new byte[]{0x1b,'[','6','~'};
            case KeyEvent.KEYCODE_TAB: return new byte[]{0x09};
            case KeyEvent.KEYCODE_ESCAPE: return new byte[]{0x1b};
            default: return null;
        }
    }

    private void sendShellSpecial(String text) {
        if (bound && runtimeService != null && runtimeService.isShellActive()) {
            sendShellInputWithAlt(text);
            interactiveInputPending = true;
        }
    }

    private void sendShellInputWithAlt(String text) {
        if (text == null || runtimeService == null) return;
        sendShellBytesWithAlt(text.getBytes(StandardCharsets.UTF_8));
    }

    private void sendShellBytesWithAlt(byte[] bytes) {
        if (bytes == null || runtimeService == null) return;
        byte[] payload = bytes;
        if (altLatched) {
            altLatched = false;
            updateModifierKeys();
            payload = new byte[bytes.length + 1];
            payload[0] = 0x1b;
            System.arraycopy(bytes, 0, payload, 1, bytes.length);
        }
        runtimeService.sendShellBytes(payload);
    }

    private void updateShellPromptState(String chunk) {
        synchronized (promptScanLock) {
            String text = promptScanTail + chunk;
            String printable = text.replaceAll("\\u001B\\[[0-?]*[ -/]*[@-~]", "");
            int lineStart = printable.lastIndexOf('\n') + 1;
            String lastLine = printable.substring(lineStart).replace("\\r", "").trim();
            shellAtPrompt = lastLine.matches("root@localhost:.*#");
            int keep = Math.min(128, text.length());
            promptScanTail = text.substring(text.length() - keep);
        }
    }

    private void onCancelClicked() {
        String sid = activeCommandSessionId;
        if (sid != null && bound && runtimeService != null) {
            runtimeService.cancelCommand(sid);
        }
    }

    private void recordHistory(String cmd) {
        if (commandHistory.isEmpty() || !commandHistory.get(commandHistory.size() - 1).equals(cmd)) {
            if (commandHistory.size() >= 20) {
                commandHistory.remove(0);
            }
            commandHistory.add(cmd);
        }
        historyCursor = commandHistory.size();
    }

    private void stepHistory(int delta) {
        if (commandHistory.isEmpty()) return;
        historyCursor = Math.max(0, Math.min(commandHistory.size(), historyCursor + delta));
        if (historyCursor < commandHistory.size()) {
            commandInput.setText(commandHistory.get(historyCursor));
            commandInput.setSelection(commandInput.getText().length());
        } else {
            commandInput.setText("");
        }
    }

    private void clearTerminalOutput() {
        terminalBuffer.clear();
        termOutputView.setText("", TextView.BufferType.SPANNABLE);
    }

    private void appendTerminalSpan(String text, int color) {
        if (text == null || text.isEmpty()) return;
        terminalBuffer.append(text, color);
        scheduleTerminalFlush();
    }

    private void appendShellChunk(String chunk) {
        if (chunk == null || chunk.isEmpty()) return;
        terminalBuffer.append(chunk);
        scheduleTerminalFlush();
    }

    private void scheduleTerminalFlush() {
        synchronized (outputQueueLock) {
            if (!flushScheduled) {
                flushScheduled = true;
                uiHandler.postDelayed(flushRunnable, UI_FLUSH_INTERVAL_MS);
            }
        }
    }

    private void flushTerminalQueue() {
        if (isFinishing() || isDestroyed()) return;

        synchronized (outputQueueLock) {
            flushScheduled = false;
        }

        // Replacing the buffer while Android owns a text selection cancels its
        // handles/action menu. Keep the selected snapshot until selection ends.
        if (termOutputView.hasSelection()) return;

        boolean followOutput = isTerminalPinnedToBottom();
        int previousScrollY = termScroll.getScrollY();
        CharSequence previousText = termOutputView.getText();
        int selectionStart = Selection.getSelectionStart(previousText);
        int selectionEnd = Selection.getSelectionEnd(previousText);
        termOutputView.setText(terminalBuffer.toSpannable(), TextView.BufferType.SPANNABLE);
        if (terminalPromptRow != null) terminalPromptRow.setVisibility(View.VISIBLE);
        if (selectionStart >= 0 && selectionEnd >= 0 && selectionStart != selectionEnd) {
            Spannable updatedText = (Spannable) termOutputView.getText();
            int start = Math.min(selectionStart, updatedText.length());
            int end = Math.min(selectionEnd, updatedText.length());
            if (start != end) Selection.setSelection(updatedText, start, end);
        }

        if (followOutput && !scrollScheduled) {
            scrollScheduled = true;
            termScroll.post(() -> {
                scrollScheduled = false;
                if (!isFinishing() && !isDestroyed()
                        && termScroll.getScrollY() == previousScrollY
                        && !termOutputView.hasSelection()) {
                    View content = termScroll.getChildAt(0);
                    if (content != null) termScroll.scrollTo(0, content.getHeight());
                }
            });
        }
    }

    private boolean isTerminalPinnedToBottom() {
        if (termScroll == null || termScroll.getChildCount() == 0) return true;
        View content = termScroll.getChildAt(0);
        int viewportBottom = termScroll.getScrollY() + termScroll.getHeight() - termScroll.getPaddingBottom();
        int remaining = content.getBottom() - viewportBottom;
        return remaining <= GhostTheme.dp(this, 32);
    }

    private void hideKeyboard() {
        View view = getCurrentFocus();
        if (view != null) {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.hideSoftInputFromWindow(view.getWindowToken(), 0);
            }
        }
    }

    @Override
    public void onRuntimeStateChanged(RuntimeState.State state, long generation, int activeProcs, String detail) {
        runOnUiThread(() -> {
            lastKnownState = state;
            lastKnownGen = generation;
            lastKnownProcs = activeProcs;
            lastKnownDetail = detail != null ? detail : "";

            int stColor = GhostTheme.colorForState(state);
            if (homeRuntimeChip != null) {
                homeRuntimeChip.setText("DEBIAN • " + state.name() + " ▼");
                homeRuntimeChip.setTextColor(stColor);
            }
            if (shadeStateBadge != null) GhostTheme.applyStatusBadge(this, shadeStateBadge, state);
            if (termPromptPrefix != null && activeCommandSessionId == null && activeShellSessionId == null) {
                termPromptPrefix.setText("root@localhost:~# ");
                termPromptPrefix.setTextColor(state == RuntimeState.State.RUNNING
                    ? Color.rgb(110, 175, 135) : GhostTheme.ACCENT_AMBER);
            }
            if (state == RuntimeState.State.RUNNING && activeDest == DEST_TERMINAL) {
                ensurePtyShell();
            }

            boolean lockHeld = bound && runtimeService != null && runtimeService.getController().isLockHeld();
            if (shadeMetaText != null) {
                shadeMetaText.setText("gen=" + generation + " • procs=" + activeProcs + " • lock=" + (lockHeld ? "Held" : "Released"));
            }
            if (shadeDetailText != null) {
                shadeDetailText.setText(lastKnownDetail.isEmpty() ? ("State: " + state.name()) : lastKnownDetail);
            }

            if (homeErrorBanner != null) {
                if (state == RuntimeState.State.FAILED && detail != null && !detail.isEmpty()) {
                    homeErrorBanner.setText(detail);
                    homeErrorBanner.setVisibility(View.VISIBLE);
                } else if (state == RuntimeState.State.RUNNING) {
                    homeErrorBanner.setVisibility(View.GONE);
                }
            }

            boolean canStart = (state == RuntimeState.State.STOPPED);
            GhostTheme.styleButtonEnabled(this, startButton, canStart, GhostTheme.ACCENT_GREEN);

            boolean canStop = (state == RuntimeState.State.RUNNING
                || state == RuntimeState.State.STARTING
                || state == RuntimeState.State.RECOVERING);
            GhostTheme.styleButtonEnabled(this, stopButton, canStop, GhostTheme.ACCENT_RED);

            boolean canReset = (state == RuntimeState.State.FAILED) && !lockHeld;
            int resetVis = (state == RuntimeState.State.FAILED) ? View.VISIBLE : View.GONE;
            if (resetButton != null) {
                resetButton.setVisibility(resetVis);
                GhostTheme.styleButtonEnabled(this, resetButton, canReset, GhostTheme.ACCENT_AMBER);
            }


        });
    }
}
