package com.soultechnologies.soulread;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import com.soultechnologies.soulread.core.BlockDevice;
import com.soultechnologies.soulread.core.DiskFormatter;
import com.soultechnologies.soulread.core.Fs;
import com.soultechnologies.soulread.core.FsDetector;
import com.soultechnologies.soulread.core.FsEntry;
import com.soultechnologies.soulread.core.FsType;
import com.soultechnologies.soulread.core.HidInput;
import com.soultechnologies.soulread.core.PartitionTable;
import com.soultechnologies.soulread.core.RandomAccess;
import com.soultechnologies.soulread.core.UsbKind;
import com.soultechnologies.soulread.core.Volume;
import com.soultechnologies.soulread.core.VolumeIndex;
import com.soultechnologies.soulread.core.WritableFs;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Main Activity for Soul Read: rootless USB NTFS/exFAT/FAT browser, writer, viewers, and tools. */
public final class MainActivity extends Activity {
    private static final String ACTION_USB_PERMISSION = "com.soultechnologies.soulread.USB_PERMISSION";
    private static final int PICK_FILES = 41;
    private static final int REQ_STORAGE = 42;
    private static final int REQ_NOTIF = 43;

    private UsbManager usb;
    private ExecutorService io;
    private ExecutorService thumbIo;
    private final Handler main = new Handler(Looper.getMainLooper());
    private AppPrefs prefs;
    private AppColors colors;
    private LruCache<String, Bitmap> thumbCache;
    private final Set<String> thumbInFlight = Collections.synchronizedSet(new HashSet<String>());

    // Views
    private FrameLayout root;
    private LinearLayout header;
    private TextView headerTitle;
    private TextView headerSubtitle;
    private TextView themeBtn;
    private TextView menuBtn;
    private LinearLayout idlePanel;
    private TextView idleName;
    private TextView idleCredit;
    private TextView hintView;
    private Button scanBtn;
    private Button diagShareBtn;
    private LinearLayout listPanel;
    private LinearLayout pathRow;
    private TextView pathView;
    private TextView bookmarkBtn;
    private EditText searchInput;
    private LinearLayout chipBar;
    private Button sortChip;
    private Button viewChip;
    private Button selectChip;
    private Button allChip;
    private Button ejectChip;
    private TextView lockBadge;
    private LinearLayout writeBar;
    private Button uploadBtn;
    private Button newFolderBtn;
    private Button newNoteBtn;
    private LinearLayout selectBar;
    private Button selAllBtn;
    private Button selCopyBtn;
    private Button selDeleteBtn;
    private Button selCancelBtn;
    private ListView listView;
    private GridView gridView;
    private TextView statusView;
    private LinearLayout busyPanel;
    private TextView busyText;

    // Data & state
    private final List<FsEntry> currentEntries = new ArrayList<>();
    private final List<Row> rows = new ArrayList<>();
    private RowAdapter adapter;
    private String searchQuery = "";
    private boolean selectMode;
    private final Set<String> selectedNames = new HashSet<>();

    private UsbDevice device;
    private UsbDevice pendingDevice;
    private final StringBuilder diagnostic = new StringBuilder();
    private Runnable permissionWatchdog;
    private UsbMassStorage storage;
    private BlockDevice blockDevice;
    private final List<VolumeInfo> volumes = new ArrayList<>();
    private VolumeInfo currentVolume;
    private Fs fs;
    private WritableFs writer;
    private String writeNote;
    private List<FsEntry> pendingCopyEntries;
    private Runnable pendingAfterNotif;
    private boolean notifAsked;
    private boolean backCallbackRegistered;
    private Object backCallback;
    private MediaPlayer player;
    /** The descriptor the player reads through, kept open for as long as it plays. */
    private ParcelFileDescriptor playerFd;
    private AlertDialog playerDialog;
    private final Runnable[] playerUpdaterRef = {null};
    private final ArrayDeque<FsEntry> dirStack = new ArrayDeque<>();
    private final ArrayDeque<String> pathStack = new ArrayDeque<>();
    private boolean showingVolumes;
    private PowerManager.WakeLock cpuLock;
    /** How many things are running that need the screen and the CPU awake. */
    private int screenHolds;
    /** Whether the player is currently one of them, so it gives back exactly what it took. */
    private boolean playerScreenHeld;
    private boolean transferRunning;
    private VolumeIndex.Result volumeIndex;
    private boolean indexMode;
    private String indexKind = "search";
    /** "folder" (where he stands), "partition" (the open volume) or "drive" (every partition). */
    private String searchScope = "folder";
    /** "all", "video", "image" or "audio". */
    private String searchType = "all";
    private final java.util.Map<String, VolumeIndex.Result> volumeIndexes = new java.util.HashMap<>();
    private LinearLayout scopeBar;
    private String pendingJumpPath;
    /** The row the keyboard and mouse are pointing at, -1 when nothing is. */
    private int cursorRow = -1;
    private final Set<Integer> hidAsked = new HashSet<>();
    private MtpBrowser mtp;
    private boolean mtpMode;
    private String mtpName = "";
    private final ArrayDeque<Integer> mtpStack = new ArrayDeque<>();
    private final ArrayDeque<String> mtpNames = new ArrayDeque<>();
    private UsbHid hidKeyboard;
    private UsbHid hidMouse;
    private VolumeInfo pendingJumpVolume;

    private static final class VolumeInfo {
        Volume volume;
        FsType type;
        String label = "";
        long total;
        long free;
        int letterIndex;

        String letter() {
            return String.valueOf((char) ('C' + letterIndex));
        }

        String title() {
            if (label == null || label.trim().isEmpty()) {
                return letter() + ":";
            }
            return letter() + ": " + label.trim();
        }

        String prefKey() {
            return volume.scheme + "_" + volume.index + "_" + volume.startLba + "_" + label;
        }
    }

    private static final class Row {
        String name;
        String meta;
        boolean dir;
        FsEntry entry;
        VolumeInfo volume;
        String indexPath;
        VolumeInfo indexVolume;
        /** >= 0 when this row came from a phone or camera in file-transfer mode. */
        int mtpHandle = -1;
        boolean mtpStorage;
    }

    private WritableFs activeWriter() {
        if (prefs != null && prefs.isReadOnlyLock()) {
            return null;
        }
        return writer;
    }

    @SuppressWarnings("deprecation")
    private static UsbDevice usbDeviceFrom(Intent intent) {
        if (intent == null) {
            return null;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice.class);
        }
        return intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
    }

    private boolean isAlive() {
        return !isFinishing() && !isDestroyed();
    }

    private void dismissSafely(AlertDialog dialog) {
        if (dialog == null) {
            return;
        }
        try {
            if (dialog.isShowing()) {
                dialog.dismiss();
            }
        } catch (RuntimeException ignored) {
        }
    }

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (ACTION_USB_PERMISSION.equals(intent.getAction())) {
                cancelPermissionWatchdog();
                UsbDevice d = usbDeviceFrom(intent);
                if (d == null) {
                    d = pendingDevice;
                }
                pendingDevice = null;
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                if (!granted && d != null && usb != null && usb.hasPermission(d)) {
                    granted = true;
                }
                usbNote("permission answer granted=" + granted + " " + usbSummary(d));
                if (granted) {
                    attachHid();
                    if (d != null && MtpBrowser.isMtp(d)) {
                        openMtp(d);
                        return;
                    }
                    if (d != null && !UsbMassStorage.isMassStorage(d)) {
                        // a keyboard or a mouse: it is open now, nothing to mount
                        return;
                    }
                    if (d == null) {
                        d = firstMassStorage();
                    }
                    if (d != null) {
                        connect(d);
                    } else {
                        showIdle("الإذن اتوافق، بس الهارد مش موجود. افصل الكابل ووصّله تاني.");
                    }
                } else {
                    showIdle("من غير إذن USB مش هقدر أفتح الهارد.\n"
                            + "اضغط «دوّر على الهارد» وجرب تاني، ولو مفيش نافذة بتظهر افصل الكابل ووصّله تاني.\n\n"
                            + diagnostic);
                }
            }
        }
    };

    private final BroadcastReceiver usbSystemReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                UsbDevice d = usbDeviceFrom(intent);
                if (d == null || !UsbMassStorage.isMassStorage(d) || usb == null) {
                    return;
                }
                diagnostic.setLength(0);
                usbNote("attached " + usbSummary(d));
                if (usb.hasPermission(d)) {
                    connect(d);
                } else {
                    requestPermission(d);
                }
            } else if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                UsbDevice d = usbDeviceFrom(intent);
                closeHid();
                main.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (isAlive()) {
                            attachHid();
                        }
                    }
                }, 400);
                if (pendingDevice != null && (d == null || d.getDeviceId() == pendingDevice.getDeviceId())) {
                    pendingDevice = null;
                    cancelPermissionWatchdog();
                }
                if (d == null || device == null || d.getDeviceId() == device.getDeviceId()) {
                    disconnect("الهارد اتفصل");
                }
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // The screen stays on for as long as the app is in front: every screen, every mode,
        // not only while a transfer runs. The flag lives on this window, so it also covers the
        // dialogs drawn above it, and it is dropped by the system when the app is not visible.

        prefs = new AppPrefs(this);
        colors = AppColors.of(prefs.isLightTheme());
        usb = (UsbManager) getSystemService(Context.USB_SERVICE);
        io = Executors.newSingleThreadExecutor();
        thumbIo = Executors.newSingleThreadExecutor();
        int maxKb = (int) (Runtime.getRuntime().maxMemory() / 1024);
        int cacheKb = Math.max(2048, Math.min(12288, maxKb / 10));
        thumbCache = new LruCache<String, Bitmap>(cacheKb) {
            @Override
            protected int sizeOf(String key, Bitmap value) {
                return value.getByteCount() / 1024;
            }
        };
        buildUi();
        applyTheme();
        setupSystemBars();
        registerReceivers();
        if (!hasUsbHost()) {
            showIdle("الموبايل ده مش بيدعم USB Host (OTG). التطبيق محتاج موبايل بيدعم توصيل هارد أو فلاشة خارجية.");
            return;
        }
        if (getIntent() != null && UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(getIntent().getAction())) {
            UsbDevice d = usbDeviceFrom(getIntent());
            if (d != null && UsbMassStorage.isMassStorage(d)) {
                if (usb.hasPermission(d)) {
                    connect(d);
                } else {
                    requestPermission(d);
                }
                return;
            }
        }
        showIdle(null);
        scanQuietly();
    }

    private boolean hasUsbHost() {
        return usb != null && getPackageManager().hasSystemFeature(PackageManager.FEATURE_USB_HOST);
    }

    private void setupSystemBars() {
        updateSystemBarColors();
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                int left, top, right, bottom;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    android.graphics.Insets bars = insets.getInsets(
                            WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    left = bars.left;
                    top = bars.top;
                    right = bars.right;
                    bottom = bars.bottom;
                } else {
                    left = insets.getSystemWindowInsetLeft();
                    top = insets.getSystemWindowInsetTop();
                    right = insets.getSystemWindowInsetRight();
                    bottom = insets.getSystemWindowInsetBottom();
                }
                v.setPadding(left, top, right, bottom);
                return insets;
            }
        });
        root.requestApplyInsets();
    }

    @SuppressWarnings("deprecation")
    private void updateSystemBarColors() {
        try {
            getWindow().setStatusBarColor(colors.bg);
            getWindow().setNavigationBarColor(colors.bg);
        } catch (RuntimeException ignored) {
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController ctrl = getWindow().getInsetsController();
            if (ctrl != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                ctrl.setSystemBarsAppearance(colors.light ? mask : 0, mask);
            }
        } else {
            View decor = getWindow().getDecorView();
            int flags = decor.getSystemUiVisibility();
            if (colors.light) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                }
            } else {
                flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                }
            }
            decor.setSystemUiVisibility(flags);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (hasUsbHost() && intent != null && UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) {
            UsbDevice d = usbDeviceFrom(intent);
            if (d != null && UsbMassStorage.isMassStorage(d)) {
                if (usb.hasPermission(d)) {
                    connect(d);
                } else {
                    requestPermission(d);
                }
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (pendingDevice != null && device == null && usb != null && usb.hasPermission(pendingDevice)) {
            UsbDevice d = pendingDevice;
            pendingDevice = null;
            cancelPermissionWatchdog();
            usbNote("onResume: permission granted");
            connect(d);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
    }

    /**
     * The screen and the CPU are held only while something is actually running - a transfer,
     * a player, or a file another app is reading through us. Sitting on a screen with nothing
     * happening is not a reason to keep the phone awake.
     */
    private void screenHold(boolean on) {
        screenHolds = Math.max(0, screenHolds + (on ? 1 : -1));
        applyScreenPolicy();
    }

    private void applyScreenPolicy() {
        try {
            if (screenHolds > 0) {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                acquireCpuLock();
            } else {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                releaseCpuLock();
            }
        } catch (RuntimeException ignored) {
            // never let a window flag stop the app
        }
    }

    /**
     * A partial wake lock, held only while the app is resumed. With the screen flag above this
     * means the phone does not sleep in the middle of anything he started, and it costs nothing
     * once he leaves the app.
     */
    private void acquireCpuLock() {
        try {
            if (cpuLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm == null) {
                    return;
                }
                cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "soulread:foreground");
                cpuLock.setReferenceCounted(false);
            }
            if (!cpuLock.isHeld()) {
                cpuLock.acquire();
            }
        } catch (RuntimeException ignored) {
            // a missing wake lock must never stop the app from opening
        }
    }

    private void releaseCpuLock() {
        try {
            if (cpuLock != null && cpuLock.isHeld()) {
                cpuLock.release();
            }
        } catch (RuntimeException ignored) {
            // already released
        }
    }

    private void registerReceivers() {
        IntentFilter permFilter = new IntentFilter(ACTION_USB_PERMISSION);
        IntentFilter sysFilter = new IntentFilter();
        sysFilter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        sysFilter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, permFilter, Context.RECEIVER_NOT_EXPORTED);
            registerReceiver(usbSystemReceiver, sysFilter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(usbReceiver, permFilter);
            registerReceiver(usbSystemReceiver, sysFilter);
        }
    }

    private void updateBackCallback() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return;
        }
        boolean shouldIntercept = selectMode || !dirStack.isEmpty()
                || (volumes.size() > 1 && !showingVolumes) || storage != null;
        if (backCallback == null) {
            backCallback = new OnBackInvokedCallback() {
                @Override
                public void onBackInvoked() {
                    handleBack();
                }
            };
        }
        if (shouldIntercept && !backCallbackRegistered) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, (OnBackInvokedCallback) backCallback);
            backCallbackRegistered = true;
        } else if (!shouldIntercept && backCallbackRegistered) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((OnBackInvokedCallback) backCallback);
            backCallbackRegistered = false;
        }
    }

    @Override
    protected void onDestroy() {
        releaseCpuLock();
        cancelPermissionWatchdog();
        boolean transferInFlight = transferRunning;
        if (transferInFlight) {
            // Leave the drive and the worker alone: the copy keeps going behind the
            // notification, and it releases the drive itself when it finishes.
            TransferHost.detach();
        }
        stopPlayer();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && backCallbackRegistered && backCallback != null) {
            try {
                getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback((OnBackInvokedCallback) backCallback);
            } catch (RuntimeException ignored) {
            }
            backCallbackRegistered = false;
        }
        try {
            unregisterReceiver(usbReceiver);
        } catch (RuntimeException ignored) {
        }
        try {
            unregisterReceiver(usbSystemReceiver);
        } catch (RuntimeException ignored) {
        }
        if (thumbIo != null) thumbIo.shutdownNow();
        if (!transferInFlight) {
            if (io != null) io.shutdownNow();
            if (thumbCache != null) thumbCache.evictAll();
            closeDrive();
        }
        super.onDestroy();
    }

    // ---------------------------------------------------------------- UI

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    private void buildUi() {
        root = new FrameLayout(this);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        root.addView(column, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Header
        header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPaddingRelative(dp(16), dp(12), dp(12), dp(10));

        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.logo);
        mark.setContentDescription("شعار Soul Read");
        header.addView(mark, new LinearLayout.LayoutParams(dp(34), dp(34)));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setPaddingRelative(dp(12), 0, dp(8), 0);
        headerTitle = new TextView(this);
        headerTitle.setText("Soul Read");
        headerTitle.setTextSize(18);
        headerTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        headerSubtitle = new TextView(this);
        headerSubtitle.setText("قارئ ومدير الهارد الخارجي");
        headerSubtitle.setTextSize(11);
        titles.addView(headerTitle);
        titles.addView(headerSubtitle);
        header.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        themeBtn = headerActionText("☀", "تبديل الوضع الفاتح والغامق", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                prefs.setLightTheme(!prefs.isLightTheme());
                applyTheme();
            }
        });
        header.addView(themeBtn, new LinearLayout.LayoutParams(dp(48), dp(48)));

        menuBtn = headerActionText("⋮", "القائمة والأدوات", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showMainMenu();
            }
        });
        menuBtn.setTextSize(22);
        header.addView(menuBtn, new LinearLayout.LayoutParams(dp(48), dp(48)));
        column.addView(header);

        // Idle Panel
        idlePanel = new LinearLayout(this);
        idlePanel.setOrientation(LinearLayout.VERTICAL);
        idlePanel.setGravity(Gravity.CENTER);
        idlePanel.setPadding(dp(26), dp(8), dp(26), dp(22));
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.logo);
        logo.setContentDescription("Soul Read");
        idlePanel.addView(logo, new LinearLayout.LayoutParams(dp(118), dp(118)));

        idleName = new TextView(this);
        idleName.setText("Soul Read");
        idleName.setTextSize(26);
        idleName.setGravity(Gravity.CENTER);
        idleName.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        idlePanel.addView(idleName, spaced(0, dp(6)));

        idleCredit = new TextView(this);
        idleCredit.setText("AHMED ADEL / Soul Technologies");
        idleCredit.setTextSize(11);
        idleCredit.setGravity(Gravity.CENTER);
        idleCredit.setLetterSpacing(0.10f);
        idlePanel.addView(idleCredit, spaced(0, dp(14)));

        ScrollView hintScroll = new ScrollView(this);
        hintView = new TextView(this);
        hintView.setTextSize(14);
        hintView.setGravity(Gravity.CENTER);
        hintView.setLineSpacing(dp(4), 1f);
        hintView.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                ClipboardManager clip = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (clip != null) {
                    clip.setPrimaryClip(ClipData.newPlainText("Soul Read", hintView.getText()));
                    toast("اتنسخ السجل للحافظة.");
                }
                return true;
            }
        });
        hintScroll.addView(hintView);
        LinearLayout.LayoutParams hsp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        hsp.topMargin = dp(10);
        idlePanel.addView(hintScroll, hsp);

        scanBtn = new Button(this);
        scanBtn.setText("دوّر على الهارد / اطلب الإذن");
        scanBtn.setAllCaps(false);
        scanBtn.setPadding(dp(24), dp(10), dp(24), dp(10));
        scanBtn.setMinHeight(dp(48));
        scanBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                scan();
            }
        });
        LinearLayout.LayoutParams scanParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        scanParams.topMargin = dp(14);
        idlePanel.addView(scanBtn, scanParams);

        diagShareBtn = new Button(this);
        diagShareBtn.setText("مشاركة سجل التشخيص");
        diagShareBtn.setAllCaps(false);
        diagShareBtn.setTextSize(12);
        diagShareBtn.setMinHeight(dp(48));
        diagShareBtn.setPadding(dp(18), dp(6), dp(18), dp(6));
        diagShareBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                MainToolsUi.shareText(MainActivity.this, "Soul Read USB Log",
                        hintView.getText() + "\n\n" + diagnostic);
            }
        });
        LinearLayout.LayoutParams dpShare = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dpShare.topMargin = dp(8);
        idlePanel.addView(diagShareBtn, dpShare);

        column.addView(idlePanel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Browser Panel
        listPanel = new LinearLayout(this);
        listPanel.setOrientation(LinearLayout.VERTICAL);
        listPanel.setVisibility(View.GONE);

        // Path + Bookmark row
        pathRow = new LinearLayout(this);
        pathRow.setOrientation(LinearLayout.HORIZONTAL);
        pathRow.setGravity(Gravity.CENTER_VERTICAL);
        pathRow.setPaddingRelative(dp(14), dp(2), dp(8), dp(2));

        pathView = new TextView(this);
        pathView.setTextSize(13);
        pathView.setSingleLine(true);
        pathView.setEllipsize(TextUtils.TruncateAt.START);
        pathView.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        pathView.setMinHeight(dp(48));
        pathView.setTextDirection(View.TEXT_DIRECTION_LTR);
        pathView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!dirStack.isEmpty()) {
                    dirStack.pop();
                    pathStack.pop();
                    exitSelectMode();
                    loadDir(dirStack.peek());
                } else if (volumes.size() > 1 && !showingVolumes) {
                    showVolumes();
                }
            }
        });
        pathRow.addView(pathView, new LinearLayout.LayoutParams(0, dp(48), 1f));

        bookmarkBtn = new TextView(this);
        bookmarkBtn.setText("☆");
        bookmarkBtn.setTextSize(20);
        bookmarkBtn.setGravity(Gravity.CENTER);
        bookmarkBtn.setContentDescription("إضافة للمفضلة");
        bookmarkBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleCurrentBookmark();
            }
        });
        pathRow.addView(bookmarkBtn, new LinearLayout.LayoutParams(dp(48), dp(48)));
        listPanel.addView(pathRow);

        // Search box
        LinearLayout searchWrap = new LinearLayout(this);
        searchWrap.setPadding(dp(14), 0, dp(14), dp(6));
        searchInput = new EditText(this);
        searchInput.setHint("بحث بالاسم داخل الفولدر…");
        searchInput.setSingleLine(true);
        searchInput.setTextSize(13);
        searchInput.setMinHeight(dp(48));
        searchInput.setPaddingRelative(dp(14), dp(6), dp(14), dp(6));
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                searchQuery = s.toString().trim();
                if (!searchQuery.isEmpty()) {
                    adoptScopeForWhereHeIs();
                }
                rebuildRows();
            }
        });
        searchWrap.addView(searchInput, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));
        listPanel.addView(searchWrap);

        // Where to search and what kind: shown once there is something to search for.
        scopeBar = new LinearLayout(this);
        scopeBar.setOrientation(LinearLayout.VERTICAL);
        scopeBar.setPaddingRelative(dp(14), 0, dp(14), dp(6));
        scopeBar.setVisibility(View.GONE);
        LinearLayout scopeRow = new LinearLayout(this);
        scopeRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] scopeKeys = {"folder", "partition", "drive"};
        String[] scopeLabels = {"الفولدر", "القسم", "الهارد كله"};
        for (int i = 0; i < scopeKeys.length; i++) {
            final String key = scopeKeys[i];
            Button b = smallButton(scopeLabels[i], i == 0);
            b.setTag("scope:" + key);
            b.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    searchScope = key;
                    markSearchChips();
                    rebuildRows();
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(40), 1f);
            lp.setMarginEnd(dp(4));
            scopeRow.addView(b, lp);
        }
        scopeBar.addView(scopeRow);
        LinearLayout typeRow = new LinearLayout(this);
        typeRow.setOrientation(LinearLayout.HORIZONTAL);
        typeRow.setPadding(0, dp(4), 0, 0);
        String[] typeKeys = {"all", "video", "image", "audio"};
        String[] typeLabels = {"الكل", "فيديو", "صور", "صوت"};
        for (int i = 0; i < typeKeys.length; i++) {
            final String key = typeKeys[i];
            Button b = smallButton(typeLabels[i], i == 0);
            b.setTag("type:" + key);
            b.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    searchType = key;
                    markSearchChips();
                    rebuildRows();
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(40), 1f);
            lp.setMarginEnd(dp(4));
            typeRow.addView(b, lp);
        }
        scopeBar.addView(typeRow);
        listPanel.addView(scopeBar);

        // Horizontal quick action chips
        HorizontalScrollView chipScroll = new HorizontalScrollView(this);
        chipScroll.setHorizontalScrollBarEnabled(false);
        chipBar = new LinearLayout(this);
        chipBar.setOrientation(LinearLayout.HORIZONTAL);
        chipBar.setGravity(Gravity.CENTER_VERTICAL);
        chipBar.setPaddingRelative(dp(14), 0, dp(14), dp(6));

        sortChip = makeChip("فرز", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showSortPicker();
            }
        });
        viewChip = makeChip("شبكة", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                prefs.setGridView(!prefs.isGridView());
                updateViewMode();
            }
        });
        selectChip = makeChip("تحديد", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (selectMode) {
                    exitSelectMode();
                } else {
                    enterSelectMode();
                }
            }
        });
        ejectChip = makeChip("إخراج آمن", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                safeEject();
            }
        });
        lockBadge = new TextView(this);
        lockBadge.setText("🔒 قراءة فقط");
        lockBadge.setTextSize(11);
        lockBadge.setGravity(Gravity.CENTER);
        lockBadge.setMinHeight(dp(48));
        lockBadge.setPadding(dp(10), 0, dp(10), 0);
        lockBadge.setVisibility(View.GONE);
        lockBadge.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                prefs.setReadOnlyLock(false);
                applyTheme();
                updatePath();
                toast("تم إيقاف قفل الحماية");
            }
        });

        addChip(chipBar, sortChip);
        addChip(chipBar, viewChip);
        addChip(chipBar, selectChip);
        addChip(chipBar, ejectChip);
        allChip = makeChip("كل الهارد", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openIndex("search");
            }
        });
        addChip(chipBar, allChip);



        chipBar.addView(lockBadge);
        chipScroll.addView(chipBar);
        listPanel.addView(chipScroll);

        // Write Bar
        writeBar = new LinearLayout(this);
        writeBar.setOrientation(LinearLayout.HORIZONTAL);
        writeBar.setPadding(dp(14), 0, dp(14), dp(6));
        writeBar.setVisibility(View.GONE);
        uploadBtn = smallButton("رفع ملف", true);
        uploadBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickFiles();
            }
        });
        newFolderBtn = smallButton("فولدر جديد", false);
        newFolderBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                askNewFolder();
            }
        });
        newNoteBtn = smallButton("ملاحظة نصية", false);
        newNoteBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                askNewTextFile();
            }
        });
        LinearLayout.LayoutParams wb1 = new LinearLayout.LayoutParams(0, dp(48), 1f);
        wb1.setMarginEnd(dp(6));
        LinearLayout.LayoutParams wb2 = new LinearLayout.LayoutParams(0, dp(48), 1f);
        wb2.setMarginEnd(dp(6));
        writeBar.addView(uploadBtn, wb1);
        writeBar.addView(newFolderBtn, wb2);
        writeBar.addView(newNoteBtn, new LinearLayout.LayoutParams(0, dp(48), 1f));
        listPanel.addView(writeBar);

        // Multi-select Bar
        selectBar = new LinearLayout(this);
        selectBar.setOrientation(LinearLayout.HORIZONTAL);
        selectBar.setPadding(dp(14), 0, dp(14), dp(6));
        selectBar.setVisibility(View.GONE);
        selAllBtn = smallButton("الكل", false);
        selAllBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (selectedNames.size() == rows.size()) {
                    selectedNames.clear();
                } else {
                    for (Row r : rows) {
                        if (r.entry != null) selectedNames.add(r.entry.name);
                    }
                }
                updateSelectBar();
                adapter.notifyDataSetChanged();
            }
        });
        selCopyBtn = smallButton("نسخ", true);
        selCopyBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                List<FsEntry> picked = getSelectedEntries();
                if (picked.isEmpty()) {
                    toast("اختار ملف أو فولدر الأول");
                    return;
                }
                exitSelectMode();
                startCopy(picked);
            }
        });
        selDeleteBtn = smallButton("حذف", false);
        selDeleteBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                List<FsEntry> picked = getSelectedEntries();
                if (picked.isEmpty()) {
                    toast("اختار ملف أو فولدر الأول");
                    return;
                }
                askDeleteBatch(picked);
            }
        });
        selCancelBtn = smallButton("إلغاء", false);
        selCancelBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                exitSelectMode();
            }
        });
        LinearLayout.LayoutParams sbP = new LinearLayout.LayoutParams(0, dp(48), 1f);
        sbP.setMarginEnd(dp(4));
        LinearLayout.LayoutParams sbP2 = new LinearLayout.LayoutParams(0, dp(48), 1.1f);
        sbP2.setMarginEnd(dp(4));
        LinearLayout.LayoutParams sbP3 = new LinearLayout.LayoutParams(0, dp(48), 1f);
        sbP3.setMarginEnd(dp(4));
        selectBar.addView(selAllBtn, sbP);
        selectBar.addView(selCopyBtn, sbP2);
        selectBar.addView(selDeleteBtn, sbP3);
        selectBar.addView(selCancelBtn, new LinearLayout.LayoutParams(0, dp(48), 1f));
        listPanel.addView(selectBar);

        // Container for ListView & GridView
        FrameLayout listHost = new FrameLayout(this);
        adapter = new RowAdapter();
        listView = new ListView(this);
        listView.setDivider(new android.graphics.drawable.ColorDrawable(0));
        listView.setDividerHeight(dp(6));
        listView.setPadding(dp(12), dp(2), dp(12), dp(8));
        listView.setClipToPadding(false);
        listView.setAdapter(adapter);
        AdapterView.OnItemClickListener clickListener = new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                onRow(rows.get(position));
            }
        };
        AdapterView.OnItemLongClickListener longListener = new AdapterView.OnItemLongClickListener() {
            @Override
            public boolean onItemLongClick(AdapterView<?> parent, View view, int position, long id) {
                Row r = rows.get(position);
                if (r.entry != null) {
                    askEntryMenu(r.entry, dirStack.peek());
                    return true;
                }
                return false;
            }
        };
        listView.setOnItemClickListener(clickListener);
        listView.setOnItemLongClickListener(longListener);
        listHost.addView(listView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        gridView = new GridView(this);
        gridView.setNumColumns(GridView.AUTO_FIT);
        gridView.setColumnWidth(dp(126));
        gridView.setHorizontalSpacing(dp(8));
        gridView.setVerticalSpacing(dp(8));
        gridView.setPadding(dp(12), dp(4), dp(12), dp(8));
        gridView.setClipToPadding(false);
        gridView.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        gridView.setAdapter(adapter);
        gridView.setOnItemClickListener(clickListener);
        gridView.setOnItemLongClickListener(longListener);
        listHost.addView(gridView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        listPanel.addView(listHost, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        statusView = new TextView(this);
        statusView.setTextSize(11);
        statusView.setPadding(dp(16), dp(6), dp(16), dp(10));
        listPanel.addView(statusView);

        column.addView(listPanel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Busy overlay
        busyPanel = new LinearLayout(this);
        busyPanel.setOrientation(LinearLayout.VERTICAL);
        busyPanel.setGravity(Gravity.CENTER);
        busyPanel.setVisibility(View.GONE);
        busyPanel.setClickable(true);
        ProgressBar bar = new ProgressBar(this);
        busyPanel.addView(bar, new LinearLayout.LayoutParams(dp(46), dp(46)));
        busyText = new TextView(this);
        busyText.setTextSize(14);
        busyText.setGravity(Gravity.CENTER);
        busyText.setPadding(dp(24), dp(14), dp(24), 0);
        busyPanel.addView(busyText);
        root.addView(busyPanel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);
        updateViewMode();
    }

    private TextView headerActionText(String label, String contentDesc, View.OnClickListener listener) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(18);
        tv.setGravity(Gravity.CENTER);
        tv.setContentDescription(contentDesc);
        tv.setMinHeight(dp(48));
        tv.setMinWidth(dp(48));
        tv.setOnClickListener(listener);
        return tv;
    }

    private Button makeChip(String text, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(12);
        b.setMinHeight(dp(48));
        b.setMinimumHeight(dp(48));
        b.setPadding(dp(12), dp(2), dp(12), dp(2));
        b.setOnClickListener(listener);
        return b;
    }

    private void addChip(LinearLayout bar, Button chip) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(48));
        p.setMarginEnd(dp(6));
        bar.addView(chip, p);
    }

    private Button smallButton(String text, boolean primary) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(12);
        b.setMinHeight(dp(48));
        b.setMinimumHeight(dp(48));
        b.setPadding(dp(6), dp(2), dp(6), dp(2));
        b.setTag(primary ? "primary" : "secondary");
        return b;
    }

    private LinearLayout.LayoutParams spaced(int w, int topMargin) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                w == 0 ? ViewGroup.LayoutParams.WRAP_CONTENT : w, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = topMargin;
        p.gravity = Gravity.CENTER_HORIZONTAL;
        return p;
    }

    private void applyTheme() {
        colors = AppColors.of(prefs.isLightTheme());
        root.setBackgroundColor(colors.bg);
        header.setBackgroundColor(colors.surface);
        headerTitle.setTextColor(colors.text);
        headerSubtitle.setTextColor(colors.muted);
        themeBtn.setText(colors.light ? "☾" : "☀");
        themeBtn.setTextColor(colors.gold);
        menuBtn.setTextColor(colors.text);

        idleName.setTextColor(colors.text);
        idleCredit.setTextColor(colors.gold);
        hintView.setTextColor(colors.muted);
        scanBtn.setTextColor(colors.goldText);
        scanBtn.setBackground(colors.goldButtonBg(dp(14)));
        diagShareBtn.setTextColor(colors.text);
        diagShareBtn.setBackground(colors.chipBg(false, dp(12)));

        pathView.setTextColor(colors.gold);
        bookmarkBtn.setTextColor(colors.gold);
        searchInput.setTextColor(colors.text);
        searchInput.setHintTextColor(colors.muted);
        searchInput.setBackground(colors.inputBg(dp(12)));

        sortChip.setTextColor(colors.text);
        sortChip.setBackground(colors.chipBg(false, dp(12)));
        viewChip.setTextColor(colors.text);
        viewChip.setBackground(colors.chipBg(prefs.isGridView(), dp(12)));
        selectChip.setTextColor(selectMode ? colors.goldText : colors.text);
        selectChip.setBackground(colors.chipBg(selectMode, dp(12)));
        ejectChip.setTextColor(colors.danger);
        ejectChip.setBackground(colors.chipBg(false, dp(12)));
        lockBadge.setTextColor(colors.gold);
        lockBadge.setVisibility(prefs.isReadOnlyLock() ? View.VISIBLE : View.GONE);

        styleSmall(uploadBtn, true);
        styleSmall(newFolderBtn, false);
        styleSmall(newNoteBtn, false);
        styleSmall(selAllBtn, false);
        styleSmall(selCopyBtn, true);
        styleSmall(selDeleteBtn, false);
        selDeleteBtn.setTextColor(colors.danger);
        styleSmall(selCancelBtn, false);

        listView.setBackgroundColor(colors.bg);
        gridView.setBackgroundColor(colors.bg);
        statusView.setTextColor(colors.muted);
        statusView.setBackgroundColor(colors.surface);
        busyPanel.setBackgroundColor(colors.busyOverlay);
        busyText.setTextColor(colors.text);

        updateSystemBarColors();
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
    }

    private void styleSmall(Button b, boolean primary) {
        if (b == null) return;
        b.setTextColor(primary ? colors.goldText : colors.text);
        b.setBackground(primary ? colors.goldButtonBg(dp(10)) : colors.chipBg(false, dp(10)));
    }

    private void updateViewMode() {
        boolean grid = prefs.isGridView();
        listView.setVisibility(grid ? View.GONE : View.VISIBLE);
        gridView.setVisibility(grid ? View.VISIBLE : View.GONE);
        viewChip.setText(grid ? "قائمة" : "شبكة");
        viewChip.setBackground(colors.chipBg(grid, dp(12)));
        viewChip.setTextColor(grid ? colors.goldText : colors.text);
        adapter.notifyDataSetChanged();
    }

    // ---------------------------------------------------------------- menus & tools

    private void showMainMenu() {
        final List<String> opts = new ArrayList<>();
        if (currentVolume != null && fs != null) {
            opts.add("معلومات الهارد");
            opts.add("اختبار سرعة الهارد");
            opts.add("أكبر الملفات");
            opts.add("اكتشاف الملفات المكررة");
            opts.add("المفضلة (Bookmarks)");
            opts.add("آخر الملفات المفتوحة");
        }
        opts.add("سجل العمليات");
        opts.add("الإعدادات والأمان");
        if (currentVolume != null && blockDevice != null && blockDevice.writable() && !prefs.isReadOnlyLock()) {
            opts.add("تهيئة القسم (Format)");
        }
        if (storage != null) {
            opts.add("إخراج آمن للهارد");
        }
        opts.add("عن التطبيق والتشخيص");

        final String[] items = opts.toArray(new String[0]);
        new AlertDialog.Builder(this)
                .setTitle("أدوات Soul Read")
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        String p = items[which];
                        if (p.equals("معلومات الهارد")) {
                            showDriveInfoDialog();
                        } else if (p.equals("اختبار سرعة الهارد")) {
                            askSpeedTest();
                        } else if (p.equals("أكبر الملفات")) {
                            runLargestFilesScan();
                        } else if (p.equals("اكتشاف الملفات المكررة")) {
                            runDuplicatesScan();
                        } else if (p.equals("المفضلة (Bookmarks)")) {
                            showBookmarksDialog();
                        } else if (p.equals("آخر الملفات المفتوحة")) {
                            showRecentsDialog();
                        } else if (p.equals("سجل العمليات")) {
                            MainToolsUi.showLogs(MainActivity.this, prefs, colors);
                        } else if (p.equals("الإعدادات والأمان")) {
                            MainToolsUi.showSettings(MainActivity.this, prefs, new MainToolsUi.SettingsChanged() {
                                @Override
                                public void onChanged() {
                                    applyTheme();
                                    updateViewMode();
                                    updatePath();
                                }
                            });
                        } else if (p.equals("تهيئة القسم (Format)")) {
                            askFormatCurrentVolume();
                        } else if (p.equals("إخراج آمن للهارد")) {
                            safeEject();
                        } else if (p.equals("عن التطبيق والتشخيص")) {
                            MainToolsUi.showAboutAndDiagnostics(MainActivity.this, diagnostic.toString());
                        }
                    }
                })
                .show();
    }

    private void showDriveInfoDialog() {
        if (currentVolume == null) return;
        MainToolsUi.showDriveInfo(this, colors, device == null ? "" : usbSummary(device),
                currentVolume.volume.scheme, FsDetector.name(currentVolume.type),
                currentVolume.label, fs, currentVolume.total, currentVolume.free,
                writer != null, writeNote, prefs.isReadOnlyLock());
    }

    private void askSpeedTest() {
        if (blockDevice == null) return;
        final WritableFs w = activeWriter();
        if (w == null) {
            runSpeedTest(false);
            return;
        }
        String[] choices = {"اختبار القراءة فقط (آمن وسريع)", "اختبار القراءة والكتابة (ينشئ ويحذف ملف 2MB مؤقت)"};
        new AlertDialog.Builder(this)
                .setTitle("اختبار سرعة الهارد")
                .setItems(choices, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        runSpeedTest(which == 1);
                    }
                })
                .show();
    }

    private void runSpeedTest(final boolean testWrite) {
        final BlockDevice bd = blockDevice;
        final WritableFs w = testWrite ? activeWriter() : null;
        if (bd == null) return;
        final boolean[] cancelled = {false};
        final AlertDialog dlg = progressDialog("اختبار سرعة الهارد…", cancelled);
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final DriveTools.SpeedResult res = DriveTools.runSpeedTest(bd, w, testWrite,
                            new DriveTools.ScanListener() {
                                @Override
                                public void onProgress(final String status) {
                                    main.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            dlg.setMessage(status);
                                        }
                                    });
                                }

                                @Override
                                public boolean isCancelled() {
                                    return cancelled[0];
                                }
                            });
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            dismissSafely(dlg);
                            if (!isAlive()) return;
                            String msg = String.format(Locale.US,
                                    "سرعة القراءة: %.1f MB/s (%s)", res.readMbps, Fmt.size(res.readBytes));
                            if (res.writeMbps >= 0) {
                                msg += String.format(Locale.US,
                                        "\nسرعة الكتابة: %.1f MB/s (%s)", res.writeMbps, Fmt.size(res.writeBytes));
                            }
                            prefs.addLog("اختبار سرعة", msg.replace('\n', ' '), true);
                            new AlertDialog.Builder(MainActivity.this)
                                    .setTitle("نتيجة اختبار السرعة")
                                    .setMessage(msg)
                                    .setPositiveButton("تمام", null)
                                    .show();
                        }
                    });
                } catch (final IOException e) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            dismissSafely(dlg);
                            if (isAlive()) {
                                toast(cancelled[0] ? "اتلغى الاختبار" : "فشل الاختبار: " + explain(e));
                            }
                        }
                    });
                }
            }
        });
    }

    private void runLargestFilesScan() {
        if (fs == null) return;
        final Fs activeFs = fs;
        final boolean[] cancelled = {false};
        final AlertDialog dlg = progressDialog("بدور على أكبر الملفات…", cancelled);
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final List<DriveTools.FileItem> items = DriveTools.findLargestFiles(activeFs, 50,
                            new DriveTools.ScanListener() {
                                @Override
                                public void onProgress(final String status) {
                                    main.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            dlg.setMessage(status);
                                        }
                                    });
                                }

                                @Override
                                public boolean isCancelled() {
                                    return cancelled[0];
                                }
                            });
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            dismissSafely(dlg);
                            if (!isAlive()) return;
                            if (items.isEmpty()) {
                                toast("مفيش ملفات في القسم ده");
                                return;
                            }
                            String[] labels = new String[items.size()];
                            for (int i = 0; i < items.size(); i++) {
                                DriveTools.FileItem it = items.get(i);
                                labels[i] = Fmt.size(it.entry.size) + " • " + it.fullPath;
                            }
                            new AlertDialog.Builder(MainActivity.this)
                                    .setTitle("أكبر " + items.size() + " ملف")
                                    .setItems(labels, new DialogInterface.OnClickListener() {
                                        @Override
                                        public void onClick(DialogInterface d, int w) {
                                            askEntryMenu(items.get(w).entry, items.get(w).parent);
                                        }
                                    })
                                    .setNegativeButton("إغلاق", null)
                                    .show();
                        }
                    });
                } catch (final IOException e) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            dismissSafely(dlg);
                            if (isAlive()) toast(cancelled[0] ? "اتلغى الفحص" : "فشل الفحص: " + explain(e));
                        }
                    });
                }
            }
        });
    }

    private void runDuplicatesScan() {
        if (fs == null) return;
        final Fs activeFs = fs;
        final boolean[] cancelled = {false};
        final AlertDialog dlg = progressDialog("بكتشف الملفات المكررة (SHA-256)…", cancelled);
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final List<DriveTools.DuplicateGroup> groups = DriveTools.findDuplicates(activeFs,
                            new DriveTools.ScanListener() {
                                @Override
                                public void onProgress(final String status) {
                                    main.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            dlg.setMessage(status);
                                        }
                                    });
                                }

                                @Override
                                public boolean isCancelled() {
                                    return cancelled[0];
                                }
                            });
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            dismissSafely(dlg);
                            if (!isAlive()) return;
                            if (groups.isEmpty()) {
                                toast("ممتاز! مفيش ملفات مكررة.");
                                return;
                            }
                            long wasted = 0;
                            final List<String> lines = new ArrayList<>();
                            final List<DriveTools.FileItem> refItems = new ArrayList<>();
                            for (int g = 0; g < groups.size(); g++) {
                                DriveTools.DuplicateGroup grp = groups.get(g);
                                wasted += grp.wastedBytes();
                                for (DriveTools.FileItem it : grp.items) {
                                    lines.add("[#" + (g + 1) + "] " + Fmt.size(grp.sizeEach) + " • " + it.fullPath);
                                    refItems.add(it);
                                }
                            }
                            new AlertDialog.Builder(MainActivity.this)
                                    .setTitle("مكررات: " + groups.size() + " مجموعة • مهدر: " + Fmt.size(wasted))
                                    .setItems(lines.toArray(new String[0]), new DialogInterface.OnClickListener() {
                                        @Override
                                        public void onClick(DialogInterface d, int w) {
                                            askEntryMenu(refItems.get(w).entry, refItems.get(w).parent);
                                        }
                                    })
                                    .setNegativeButton("إغلاق", null)
                                    .show();
                        }
                    });
                } catch (final IOException e) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            dismissSafely(dlg);
                            if (isAlive()) toast(cancelled[0] ? "اتلغى الفحص" : "فشل الفحص: " + explain(e));
                        }
                    });
                }
            }
        });
    }

    private AlertDialog progressDialog(String title, final boolean[] cancelled) {
        ProgressBar pb = new ProgressBar(this);
        pb.setPadding(0, dp(8), 0, dp(8));
        AlertDialog d = new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage("جاري التحضير…")
                .setView(pb)
                .setCancelable(false)
                .setNegativeButton("إلغاء", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        cancelled[0] = true;
                    }
                })
                .create();
        d.show();
        return d;
    }

    private void showSortPicker() {
        String[] labels = {
                AppPrefs.sortLabel(AppPrefs.SORT_NAME_ASC),
                AppPrefs.sortLabel(AppPrefs.SORT_NAME_DESC),
                AppPrefs.sortLabel(AppPrefs.SORT_SIZE_DESC),
                AppPrefs.sortLabel(AppPrefs.SORT_SIZE_ASC),
                AppPrefs.sortLabel(AppPrefs.SORT_DATE_DESC),
                AppPrefs.sortLabel(AppPrefs.SORT_DATE_ASC)
        };
        new AlertDialog.Builder(this)
                .setTitle("ترتيب العناصر")
                .setSingleChoiceItems(labels, prefs.getSortMode(), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        prefs.setSortMode(which);
                        d.dismiss();
                        rebuildRows();
                    }
                })
                .show();
    }

    private void toggleCurrentBookmark() {
        if (currentVolume == null || showingVolumes) return;
        String p = currentPathSlash();
        prefs.toggleBookmark(currentVolume.prefKey(), p);
        updateBookmarkIcon();
        toast(prefs.isBookmarked(currentVolume.prefKey(), p)
                ? "تمت إضافة الفولدر للمفضلة" : "تمت إزالته من المفضلة");
    }

    private void updateBookmarkIcon() {
        if (currentVolume == null || showingVolumes) {
            bookmarkBtn.setVisibility(View.GONE);
            return;
        }
        bookmarkBtn.setVisibility(View.VISIBLE);
        boolean marked = prefs.isBookmarked(currentVolume.prefKey(), currentPathSlash());
        bookmarkBtn.setText(marked ? "★" : "☆");
    }

    private void showBookmarksDialog() {
        if (currentVolume == null) return;
        final List<String> list = prefs.getBookmarks(currentVolume.prefKey());
        if (list.isEmpty()) {
            toast("لسه مفيش فولدرات في المفضلة. اضغط ★ جنب المسار.");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("المفضلة")
                .setItems(list.toArray(new String[0]), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        navigateToPath(list.get(w));
                    }
                })
                .setNegativeButton("إغلاق", null)
                .show();
    }

    private void showRecentsDialog() {
        if (currentVolume == null) return;
        final List<String> list = prefs.getRecent(currentVolume.prefKey());
        if (list.isEmpty()) {
            toast("لسه مفيش ملفات مفتوحة مؤخرًا.");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("آخر الملفات المفتوحة")
                .setItems(list.toArray(new String[0]), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        String p = list.get(w);
                        int slash = p.lastIndexOf('/');
                        String folder = slash > 0 ? p.substring(0, slash) : "/";
                        navigateToPath(folder);
                    }
                })
                .setNegativeButton("إغلاق", null)
                .show();
    }

    private void navigateToPath(final String path) {
        if (fs == null) return;
        showBusy("بفتح " + path + "…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    String[] parts = path.split("/");
                    ArrayDeque<FsEntry> nextDirs = new ArrayDeque<>();
                    ArrayDeque<String> nextPaths = new ArrayDeque<>();
                    FsEntry cur = null;
                    for (String p : parts) {
                        if (p.isEmpty()) continue;
                        FsEntry found = null;
                        for (FsEntry e : fs.list(cur)) {
                            if (e.directory && e.name.equals(p)) {
                                found = e;
                                break;
                            }
                        }
                        if (found == null) {
                            throw new IOException("الفولدر مش موجود: " + p);
                        }
                        nextDirs.push(found);
                        nextPaths.push(found.name);
                        cur = found;
                    }
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isAlive()) return;
                            dirStack.clear();
                            dirStack.addAll(nextDirs);
                            pathStack.clear();
                            pathStack.addAll(nextPaths);
                            loadDir(dirStack.peek());
                        }
                    });
                } catch (final IOException e) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isAlive()) return;
                            showBrowser();
                            toast(explain(e));
                        }
                    });
                }
            }
        });
    }

    private void safeEject() {
        if (transferRunning) {
            new AlertDialog.Builder(this)
                    .setTitle("في عملية نقل شغالة")
                    .setMessage("لو فصلت الهارد دلوقتي ممكن الملفات تتلف. تلغي النقل وتفصل؟")
                    .setPositiveButton("إلغاء النقل وفصل", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface d, int w) {
                            TransferService.cancelRequested.set(true);
                            doSafeEject();
                        }
                    })
                    .setNegativeButton("استمرار النقل", null)
                    .show();
            return;
        }
        doSafeEject();
    }

    private void doSafeEject() {
        showBusy("بعمل إخراج آمن للهارد…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                flushDrive();
                closeDriveOnWorker();
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!isAlive()) return;
                        prefs.addLog("إخراج آمن", "تم حفظ الكاش وإغلاق الهارد", true);
                        closeDrive();
                        showIdle("تم الإخراج الآمن للهارد. تقدر تشيل الكابل دلوقتي بأمان.");
                    }
                });
            }
        });
    }

    private void askFormatCurrentVolume() {
        if (currentVolume == null || blockDevice == null || prefs.isReadOnlyLock()) return;
        final VolumeInfo target = currentVolume;
        MainToolsUi.askFormatDrive(this, colors, target.title(), new MainToolsUi.FormatCallback() {
            @Override
            public void onConfirm(final boolean exFat, final String label) {
                final ProgressBar bar = new ProgressBar(MainActivity.this, null,
                        android.R.attr.progressBarStyleHorizontal);
                bar.setMax(100);
                final TextView msg = new TextView(MainActivity.this);
                msg.setPadding(dp(18), dp(10), dp(18), dp(6));
                msg.setText("بدء التهيئة…");
                LinearLayout box = new LinearLayout(MainActivity.this);
                box.setOrientation(LinearLayout.VERTICAL);
                box.addView(msg);
                box.addView(bar);
                final AlertDialog dlg = new AlertDialog.Builder(MainActivity.this)
                        .setTitle("تهيئة " + (exFat ? "exFAT" : "FAT32"))
                        .setView(box)
                        .setCancelable(false)
                        .create();
                dlg.show();
                io.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            BlockDevice slice = target.volume.open(blockDevice);
                            DiskFormatter.Progress p = new DiskFormatter.Progress() {
                                @Override
                                public void onStep(final String m, final int pct) {
                                    main.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            msg.setText(m);
                                            bar.setProgress(pct);
                                        }
                                    });
                                }
                            };
                            if (exFat) {
                                DiskFormatter.formatExFat(slice, label, p);
                            } else {
                                DiskFormatter.formatFat32(slice, label, p);
                            }
                            main.post(new Runnable() {
                                @Override
                                public void run() {
                                    dismissSafely(dlg);
                                    if (!isAlive()) return;
                                    prefs.addLog("تهيئة (Format)", target.title() + " -> " + (exFat ? "exFAT" : "FAT32"), true);
                                    target.type = exFat ? FsType.EXFAT : FsType.FAT32;
                                    target.label = label;
                                    toast("تمت التهيئة بنجاح");
                                    openVolume(target);
                                }
                            });
                        } catch (final IOException e) {
                            main.post(new Runnable() {
                                @Override
                                public void run() {
                                    dismissSafely(dlg);
                                    if (!isAlive()) return;
                                    prefs.addLog("تهيئة (Format)", e.getMessage(), false);
                                    showError("فشلت التهيئة", explain(e));
                                }
                            });
                        }
                    }
                });
            }
        });
    }

    // ---------------------------------------------------------------- multi-select

    private void enterSelectMode() {
        if (showingVolumes) return;
        selectMode = true;
        selectedNames.clear();
        selectBar.setVisibility(View.VISIBLE);
        updateSelectBar();
        selectChip.setBackground(colors.chipBg(true, dp(12)));
        selectChip.setTextColor(colors.goldText);
        adapter.notifyDataSetChanged();
        updateBackCallback();
    }

    private void exitSelectMode() {
        selectMode = false;
        selectedNames.clear();
        selectBar.setVisibility(View.GONE);
        selectChip.setBackground(colors.chipBg(false, dp(12)));
        selectChip.setTextColor(colors.text);
        if (adapter != null) adapter.notifyDataSetChanged();
        updateBackCallback();
    }

    private void updateSelectBar() {
        selCopyBtn.setText("نسخ (" + selectedNames.size() + ")");
        boolean canDel = activeWriter() != null;
        selDeleteBtn.setVisibility(canDel ? View.VISIBLE : View.GONE);
        selDeleteBtn.setText("حذف (" + selectedNames.size() + ")");
    }

    private List<FsEntry> getSelectedEntries() {
        List<FsEntry> out = new ArrayList<>();
        for (Row r : rows) {
            if (r.entry != null && selectedNames.contains(r.entry.name)) {
                out.add(r.entry);
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- panels

    private void showIdle(String message) {
        idlePanel.setVisibility(View.VISIBLE);
        listPanel.setVisibility(View.GONE);
        busyPanel.setVisibility(View.GONE);
        hintView.setText(message != null ? message
                : "وصّل الهارد بكابل OTG، وشغّل USB OTG من إعدادات الموبايل لو مش شايفه.\n"
                + "الكتابة والتهيئة وإعادة التسمية والنقل على exFAT و FAT32. NTFS قراءة فقط.");
        diagShareBtn.setVisibility(diagnostic.length() > 0 ? View.VISIBLE : View.GONE);
        updateBackCallback();
    }

    private void showBusy(String message) {
        busyText.setText(message);
        busyPanel.setVisibility(View.VISIBLE);
        idlePanel.setVisibility(View.GONE);
        listPanel.setVisibility(View.GONE);
    }

    private void showError(String title, String detail) {
        busyPanel.setVisibility(View.GONE);
        idlePanel.setVisibility(View.VISIBLE);
        listPanel.setVisibility(View.GONE);
        hintView.setText(title + (detail == null || detail.isEmpty() ? "" : "\n" + detail));
        diagShareBtn.setVisibility(View.VISIBLE);
        updateBackCallback();
    }

    private void showVolumes() {
        showingVolumes = true;
        exitSelectMode();
        busyPanel.setVisibility(View.GONE);
        idlePanel.setVisibility(View.GONE);
        listPanel.setVisibility(View.VISIBLE);
        currentEntries.clear();
        rows.clear();
        for (VolumeInfo v : volumes) {
            Row r = new Row();
            r.name = v.title();
            r.dir = true;
            r.volume = v;
            String free = v.free > 0 ? Fmt.size(v.free) + " فاضي من " : "";
            r.meta = FsDetector.name(v.type) + " • " + free + Fmt.size(v.total);
            rows.add(r);
        }
        searchInput.setVisibility(View.GONE);
        chipBar.setVisibility(View.GONE);
        writeBar.setVisibility(View.GONE);
        updatePath();
        adapter.notifyDataSetChanged();
        updateBackCallback();
    }

    private void showBrowser() {
        showingVolumes = false;
        busyPanel.setVisibility(View.GONE);
        idlePanel.setVisibility(View.GONE);
        listPanel.setVisibility(View.VISIBLE);
        searchInput.setVisibility(View.VISIBLE);
        chipBar.setVisibility(View.VISIBLE);
        updatePath();
        updateBackCallback();
    }

    private String currentPathSlash() {
        StringBuilder sb = new StringBuilder();
        for (Iterator<String> it = pathStack.descendingIterator(); it.hasNext(); ) {
            sb.append('/').append(it.next());
        }
        return sb.length() == 0 ? "/" : sb.toString();
    }

    private void updatePath() {
        if (mtpMode) {
            String where = mtpNames.isEmpty() ? "" : TextUtils.join(" / ", mtpNames);
            pathView.setText(mtpName + (where.isEmpty() ? "" : "  " + where));
            statusView.setText(rows.size() + " عنصر • MTP");
            updateBackCallback();
            return;
        }
        if (showingVolumes) {
            pathView.setText("الأقسام الموجودة على " + UsbKind.arabic(driveKind()));
            String model = storage == null ? "" : storage.model().trim();
            statusView.setText("عدد الأقسام: " + volumes.size()
                    + (model.isEmpty() ? "" : " • " + model));
            updateBookmarkIcon();
            return;
        }
        String p = currentPathSlash();
        pathView.setText((currentVolume == null ? "" : currentVolume.title() + "  ") + p);
        writeBar.setVisibility(activeWriter() != null && !showingVolumes && !selectMode
                ? View.VISIBLE : View.GONE);
        lockBadge.setVisibility(prefs.isReadOnlyLock() ? View.VISIBLE : View.GONE);
        updateBookmarkIcon();
        if (currentVolume != null) {
            String free = currentVolume.free > 0 ? Fmt.size(currentVolume.free) + " فاضي من " : "";
            String mode = prefs.isReadOnlyLock() ? " • 🔒 قراءة فقط"
                    : (writer != null ? " • قراءة وكتابة" : " • قراءة فقط");
            statusView.setText(UsbKind.arabic(driveKind()) + " • "
                    + FsDetector.name(currentVolume.type) + " • " + free
                    + Fmt.size(currentVolume.total) + " • " + rows.size() + " عنصر" + mode);
        }
    }

    // ---------------------------------------------------------------- USB

    private UsbDevice firstMassStorage() {
        if (usb == null) return null;
        Map<String, UsbDevice> devices = usb.getDeviceList();
        for (UsbDevice d : devices.values()) {
            if (UsbMassStorage.isMassStorage(d)) return d;
        }
        return null;
    }

    private void scanQuietly() {
        if (!hasUsbHost()) return;
        attachHid();
        UsbDevice d = firstMassStorage();
        if (d == null) return;
        usbNote("found on open " + usbSummary(d));
        if (usb.hasPermission(d)) {
            connect(d);
        } else {
            requestPermission(d);
        }
    }

    private void scan() {
        if (!hasUsbHost()) {
            showIdle("الموبايل ده مش بيدعم USB Host (OTG).");
            return;
        }
        UsbDevice d = firstMassStorage();
        if (d == null) {
            UsbDevice phone = firstMtpDevice();
            if (phone != null) {
                if (usb.hasPermission(phone)) {
                    openMtp(phone);
                } else {
                    askForInputPermission(phone);
                    showIdle("موصول " + deviceName(phone)
                            + ". وافق على إذن USB وهيفتح، واختار «نقل الملفات» على شاشته.");
                }
                return;
            }
            UsbDevice other = firstOtherDevice();
            if (other != null) {
                showIdle("موصول " + UsbKind.arabic(usbKindLabel(other))
                        + "، وده مش قرص. شيله ووصّل الهارد.");
            } else {
                showIdle("مفيش هارد موصول. وصّل الكابل وشغّل OTG وجرب تاني.");
            }
            return;
        }
        if (!usb.hasPermission(d)) {
            requestPermission(d);
            return;
        }
        connect(d);
    }

    private void usbNote(String line) {
        diagnostic.append(line).append('\n');
        if (diagnostic.length() > 4000) {
            diagnostic.delete(0, diagnostic.length() - 4000);
        }
    }

    private String usbSummary(UsbDevice d) {
        if (d == null) return "device=none";
        String product = null;
        String manufacturer = null;
        try {
            product = d.getProductName();
            manufacturer = d.getManufacturerName();
        } catch (SecurityException ignored) {
        }
        return "vid=" + Integer.toHexString(d.getVendorId())
                + " pid=" + Integer.toHexString(d.getProductId())
                + " class=" + d.getDeviceClass()
                + " ifaces=" + d.getInterfaceCount()
                + " perm=" + (usb != null && usb.hasPermission(d))
                + " name=" + (product == null ? "?" : product.replace(' ', '_'))
                + " by=" + (manufacturer == null ? "?" : manufacturer.replace(' ', '_'));
    }

    private final UsbHid.Listener keyboardListener = new UsbHid.Listener() {
        @Override
        public void onKey(final int androidKey, final char typed, final boolean shift) {
            main.post(new Runnable() {
                @Override
                public void run() {
                    if (!isAlive()) return;
                    handleHardwareKey(androidKey, typed);
                }
            });
        }

        @Override
        public void onMouse(int dx, int dy, int wheel, boolean left) {
            // a keyboard does not move a pointer
        }
    };

    private final UsbHid.Listener mouseListener = new UsbHid.Listener() {
        @Override
        public void onKey(int androidKey, char typed, boolean shift) {
            // a mouse has no keys
        }

        @Override
        public void onMouse(final int dx, final int dy, final int wheel, final boolean left) {
            main.post(new Runnable() {
                @Override
                public void run() {
                    if (!isAlive()) return;
                    int step = -wheel * 3;
                    if (Math.abs(dy) >= 4) {
                        step += dy > 0 ? 1 : -1;
                    }
                    if (step != 0) {
                        cursorMove(step);
                    }
                    if (left) {
                        cursorOpen();
                    }
                }
            });
        }
    };

    /** A key from the keyboard on the cable: move, open, go back, or type into the search box. */
    private void handleHardwareKey(int key, char typed) {
        switch (key) {
            case HidInput.KEY_DOWN:
                cursorMove(1);
                return;
            case HidInput.KEY_UP:
                cursorMove(-1);
                return;
            case HidInput.KEY_PAGE_DOWN:
                cursorMove(6);
                return;
            case HidInput.KEY_PAGE_UP:
                cursorMove(-6);
                return;
            case HidInput.KEY_MOVE_HOME:
                cursorTo(0);
                return;
            case HidInput.KEY_MOVE_END:
                cursorTo(rows.size() - 1);
                return;
            case HidInput.KEY_ENTER:
            case HidInput.KEY_RIGHT:
                cursorOpen();
                return;
            case HidInput.KEY_ESCAPE:
            case HidInput.KEY_LEFT:
                onBackPressed();
                return;
            case HidInput.KEY_BACKSPACE:
                if (!searchQuery.isEmpty() && !indexMode) {
                    String next = searchQuery.substring(0, searchQuery.length() - 1);
                    searchInput.setText(next);
                    searchInput.setSelection(next.length());
                } else {
                    onBackPressed();
                }
                return;
            default:
                break;
        }
        if (typed != 0 && !showingVolumes) {
            String next = searchQuery + typed;
            searchInput.setText(next);
            searchInput.setSelection(next.length());
            cursorRow = -1;
        }
    }

    private void cursorTo(int index) {
        if (rows.isEmpty()) {
            cursorRow = -1;
            adapter.notifyDataSetChanged();
            return;
        }
        cursorRow = Math.max(0, Math.min(rows.size() - 1, index));
        adapter.notifyDataSetChanged();
        try {
            if (prefs.isGridView()) {
                gridView.smoothScrollToPosition(cursorRow);
            } else {
                listView.smoothScrollToPosition(cursorRow);
            }
        } catch (RuntimeException ignored) {
        }
    }

    private void cursorMove(int delta) {
        if (cursorRow < 0) {
            cursorTo(0);
            return;
        }
        cursorTo(cursorRow + delta);
    }

    private void cursorOpen() {
        if (cursorRow < 0 || cursorRow >= rows.size()) {
            return;
        }
        Row r = rows.get(cursorRow);
        cursorRow = -1;
        onRow(r);
    }

    /** Open any keyboard or mouse already allowed to talk to the app. */
    private void attachHid() {
        if (usb == null) {
            return;
        }
        for (UsbDevice d : usb.getDeviceList().values()) {
            boolean kb = UsbHid.isKeyboard(d);
            boolean ms = !kb && UsbHid.isMouse(d);
            if (!kb && !ms) {
                continue;
            }
            if (!usb.hasPermission(d)) {
                askForInputPermission(d);
                continue;
            }
            try {
                if (kb && hidKeyboard == null) {
                    hidKeyboard = UsbHid.open(usb, d, keyboardListener);
                    usbNote("keyboard attached");
                } else if (ms && hidMouse == null) {
                    hidMouse = UsbHid.open(usb, d, mouseListener);
                    usbNote("mouse attached");
                }
            } catch (IOException e) {
                usbNote("input device refused: " + e.getMessage());
            }
        }
    }

    /** A keyboard or mouse needs its own USB permission; ask once per device. */
    private void askForInputPermission(UsbDevice d) {
        if (d == null || hidAsked.contains(d.getDeviceId())) {
            return;
        }
        hidAsked.add(d.getDeviceId());
        try {
            PendingIntent pi = PendingIntent.getBroadcast(this, 0,
                    new Intent(ACTION_USB_PERMISSION).setPackage(getPackageName()),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            usbNote("asking for input permission " + usbSummary(d));
            usb.requestPermission(d, pi);
        } catch (RuntimeException e) {
            usbNote("input permission request threw " + e);
        }
    }

    private void closeHid() {
        if (hidKeyboard != null) {
            hidKeyboard.close();
            hidKeyboard = null;
        }
        if (hidMouse != null) {
            hidMouse.close();
            hidMouse = null;
        }
        cursorRow = -1;
    }

    /** The first phone or camera in file-transfer mode on the cable. */
    private UsbDevice firstMtpDevice() {
        if (usb == null) {
            return null;
        }
        for (UsbDevice d : usb.getDeviceList().values()) {
            if (MtpBrowser.isMtp(d)) {
                return d;
            }
        }
        return null;
    }

    private void openMtp(final UsbDevice d) {
        if (mtp != null || d == null || usb == null) {
            return;
        }
        showBusy("بفتح الموبايل…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                final MtpBrowser browser;
                try {
                    browser = MtpBrowser.open(usb, d);
                } catch (final IOException e) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isAlive()) return;
                            showIdle("مش قادر أفتح الموبايل أو الكاميرا.\n" + e.getMessage()
                                    + "\n\nاتأكد إن الشاشة على الموبايل مختارة «نقل الملفات» مش «شحن».");
                        }
                    });
                    return;
                }
                final String name = deviceName(d);
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!isAlive()) {
                            browser.close();
                            return;
                        }
                        mtp = browser;
                        mtpMode = true;
                        mtpName = name;
                        mtpStack.clear();
                        mtpNames.clear();
                        showMtpList();
                    }
                });
            }
        });
    }

    private String deviceName(UsbDevice d) {
        try {
            String p = d.getProductName();
            if (p != null && !p.trim().isEmpty()) {
                return p.trim();
            }
        } catch (SecurityException ignored) {
        }
        return "موبايل أو كاميرا";
    }

    /** Show one level: the storage units at the top, then the objects under a folder. */
    private void showMtpList() {
        showingVolumes = false;
        mtpMode = true;
        busyPanel.setVisibility(View.GONE);
        idlePanel.setVisibility(View.GONE);
        listPanel.setVisibility(View.VISIBLE);
        searchInput.setVisibility(View.GONE);
        scopeBar.setVisibility(View.GONE);
        chipBar.setVisibility(View.GONE);
        writeBar.setVisibility(View.GONE);
        rows.clear();
        currentEntries.clear();
        final int parent = mtpStack.isEmpty() ? 0 : mtpStack.peek();
        showBusy("بقرا الملفات…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                final List<MtpBrowser.Entry> found = new ArrayList<>();
                String problem = null;
                try {
                    if (mtp == null) {
                        problem = "the phone went away";
                    }
                    if (mtp != null) {
                        found.addAll(parent == 0 ? mtp.storages() : mtp.list(parent));
                    }
                } catch (RuntimeException e) {
                    problem = String.valueOf(e.getMessage());
                }
                final String issue = problem;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!isAlive()) return;
                        if (issue != null) {
                            showIdle("الموبايل قطع الاتصال.\n" + issue);
                            closeMtp();
                            return;
                        }
                        showMtpRows(found);
                    }
                });
            }
        });
    }

    private void showMtpRows(List<MtpBrowser.Entry> found) {
        rows.clear();
        List<MtpBrowser.Entry> dirs = new ArrayList<>();
        List<MtpBrowser.Entry> files = new ArrayList<>();
        for (MtpBrowser.Entry e : found) {
            if (e.directory) {
                dirs.add(e);
            } else {
                files.add(e);
            }
        }
        Comparator<MtpBrowser.Entry> byName = new Comparator<MtpBrowser.Entry>() {
            @Override
            public int compare(MtpBrowser.Entry a, MtpBrowser.Entry b) {
                return a.name.compareToIgnoreCase(b.name);
            }
        };
        Collections.sort(dirs, byName);
        Collections.sort(files, byName);
        for (MtpBrowser.Entry e : dirs) {
            Row r = new Row();
            r.name = e.name;
            r.dir = true;
            r.mtpHandle = e.handle;
            r.mtpStorage = true;
            r.meta = "فولدر";
            rows.add(r);
        }
        for (MtpBrowser.Entry e : files) {
            Row r = new Row();
            r.name = e.name;
            r.dir = false;
            r.mtpHandle = e.handle;
            r.meta = Fmt.size(e.size) + " • " + Fmt.kindLabel(e.name);
            rows.add(r);
        }
        busyPanel.setVisibility(View.GONE);
        listPanel.setVisibility(View.VISIBLE);
        cursorRow = -1;
        adapter.notifyDataSetChanged();
        String where = mtpNames.isEmpty() ? "" : TextUtils.join(" / ", mtpNames);
        pathView.setText(mtpName + (where.isEmpty() ? "" : "  " + where));
        statusView.setText(rows.size() + " عنصر • MTP");
        updateBackCallback();
    }

    private void mtpOpenFolder(Row r) {
        if (mtpStack.size() >= 12) {
            return;
        }
        mtpStack.push(r.mtpHandle);
        mtpNames.push(r.name);
        showMtpList();
    }

    private void mtpUp() {
        if (mtpStack.isEmpty()) {
            closeMtp();
            showIdle("الموبايل أو الكاميرا اتقفلت. شيل الكابل، أو دوس «دوّر على الهارد» لو عايز تفتحها تاني.");
            return;
        }
        mtpStack.pop();
        mtpNames.pop();
        showMtpList();
    }

    private void closeMtp() {
        mtpMode = false;
        mtpStack.clear();
        mtpNames.clear();
        if (mtp != null) {
            mtp.close();
            mtp = null;
        }
    }

    /** Copy one file off the phone into the app's own folder on the phone. */
    private void mtpCopy(final Row r) {
        if (mtp == null || r.mtpHandle < 0) {
            return;
        }
        final File dir = new File(getExternalFilesDir(null), "من الموبايل");
        if (!dir.exists() && !dir.mkdirs()) {
            toast("مش قادر أعمل فولدر للحفظ");
            return;
        }
        final File dest = new File(dir, r.name);
        showBusy("بننسخ " + r.name + "…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                String problem = null;
                try {
                    mtp.copyToFile(r.mtpHandle, dest);
                } catch (IOException e) {
                    problem = e.getMessage();
                }
                final String issue = problem;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!isAlive()) return;
                        showMtpList();
                        if (issue == null) {
                            toast("اتحفظ: " + dest.getAbsolutePath());
                        } else {
                            toast("النسخ وقف: " + issue);
                        }
                    }
                });
            }
        });
    }

    /** What kind of USB device this is, from its descriptors alone. */
    private String usbKindLabel(UsbDevice d) {
        if (d == null) {
            return "unknown";
        }
        List<int[]> ifaces = new ArrayList<>();
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface it = d.getInterface(i);
            ifaces.add(new int[]{it.getInterfaceClass(), it.getInterfaceSubclass(),
                    it.getInterfaceProtocol()});
        }
        return UsbKind.deviceKind(d.getDeviceClass(), ifaces);
    }

    /** The medium actually behind the cable: a bridge chip can hide a flash drive or a card. */
    private String driveKind() {
        if (storage != null) {
            return storage.diskKind();
        }
        return "storage";
    }

    /** A USB device that is not a disk, so the app can say what is plugged in. */
    private UsbDevice firstOtherDevice() {
        if (usb == null) return null;
        for (UsbDevice d : usb.getDeviceList().values()) {
            if (!UsbMassStorage.isMassStorage(d)) return d;
        }
        return null;
    }

    private void armPermissionWatchdog(final UsbDevice d) {
        cancelPermissionWatchdog();
        final int maxTicks = 18;
        final int[] ticks = {0};
        permissionWatchdog = new Runnable() {
            @Override
            public void run() {
                if (!isAlive() || d == null || pendingDevice == null
                        || pendingDevice.getDeviceId() != d.getDeviceId() || device != null) {
                    return;
                }
                if (usb != null && usb.hasPermission(d)) {
                    pendingDevice = null;
                    permissionWatchdog = null;
                    usbNote("watchdog: permission appeared after " + (ticks[0] * 500) + "ms");
                    connect(d);
                    return;
                }
                ticks[0]++;
                if (ticks[0] >= maxTicks) {
                    pendingDevice = null;
                    permissionWatchdog = null;
                    usbNote("watchdog: no answer after 9s " + usbSummary(d));
                    showIdle(permissionHelp());
                    return;
                }
                main.postDelayed(this, 500);
            }
        };
        main.postDelayed(permissionWatchdog, 500);
    }

    private void cancelPermissionWatchdog() {
        if (permissionWatchdog != null) {
            main.removeCallbacks(permissionWatchdog);
            permissionWatchdog = null;
        }
    }

    private String permissionHelp() {
        return "الأندرويد مسك إذن الهارد من غير ما يسألك.\n"
                + "جرب: افصل الكابل ووصّله تاني، وبعدها اضغط «دوّر على الهارد»؛ "
                + "ولو لسه، اقفل تطبيق Files وأي تطبيق بيقرا الهارد.\n\n" + diagnostic;
    }

    private void requestPermission(UsbDevice d) {
        try {
            PendingIntent pi = PendingIntent.getBroadcast(this, 0,
                    new Intent(ACTION_USB_PERMISSION).setPackage(getPackageName()),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            pendingDevice = d;
            usbNote("asking for permission " + usbSummary(d));
            usb.requestPermission(d, pi);
            if (usb.hasPermission(d)) {
                pendingDevice = null;
                usbNote("granted without dialog");
                connect(d);
                return;
            }
            showIdle("مستني إذن الـ USB من الأندرويد…");
            armPermissionWatchdog(d);
        } catch (RuntimeException e) {
            pendingDevice = null;
            usbNote("requestPermission threw " + e);
            showError("مش قادر أطلب إذن USB", e.getMessage() + "\n\n" + diagnostic);
        }
    }

    private void disconnect(String why) {
        DriveFd.clear();
        closeDrive();
        showIdle(why);
    }

    private void closeDrive() {
        stopPlayer();
        if (storage != null) {
            try {
                storage.close();
            } catch (RuntimeException ignored) {
            }
        }
        device = null;
        pendingDevice = null;
        cancelPermissionWatchdog();
        storage = null;
        blockDevice = null;
        fs = null;
        writer = null;
        writeNote = null;
        currentVolume = null;
        volumes.clear();
        dirStack.clear();
        pathStack.clear();
        currentEntries.clear();
        rows.clear();
        exitSelectMode();
        if (thumbCache != null) thumbCache.evictAll();
        if (writeBar != null) writeBar.setVisibility(View.GONE);
        if (adapter != null) adapter.notifyDataSetChanged();
        updateBackCallback();
    }

    private void connect(final UsbDevice d) {
        if (d == null) {
            showIdle("مفيش هارد موصول.");
            return;
        }
        if (!usb.hasPermission(d)) {
            requestPermission(d);
            return;
        }
        cancelPermissionWatchdog();
        pendingDevice = null;
        device = d;
        usbNote("opening " + usbSummary(d));
        showBusy("بفتح الهارد…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    closeDriveOnWorker();
                    final UsbMassStorage s = UsbMassStorage.open(usb, d, new UsbMassStorage.Status() {
                        @Override
                        public void onStatus(final String message) {
                            main.post(new Runnable() {
                                @Override
                                public void run() {
                                    busyText.setText(message);
                                    usbNote(message);
                                }
                            });
                        }
                    });
                    final BlockDevice bd = new UsbBlockDevice(s);
                    List<Volume> parts = PartitionTable.parse(bd);
                    final List<VolumeInfo> found = new ArrayList<>();
                    for (Volume v : parts) {
                        FsType t;
                        try {
                            t = FsDetector.detect(v.open(bd));
                        } catch (IOException e) {
                            t = FsType.UNKNOWN;
                        }
                        if (t == FsType.UNKNOWN || t == FsType.EMPTY) continue;
                        VolumeInfo info = new VolumeInfo();
                        info.volume = v;
                        info.type = t;
                        info.total = v.blockCount * bd.blockSize();
                        info.free = -1;
                        try {
                            Fs probe = FsDetector.open(v.open(bd));
                            info.label = probe.label();
                            if (probe.totalBytes() > 0) info.total = probe.totalBytes();
                            info.free = probe.freeBytes();
                        } catch (IOException e) {
                            info.label = v.name;
                        }
                        found.add(info);
                    }
                    for (int i = 0; i < found.size(); i++) {
                        found.get(i).letterIndex = i;
                    }
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isAlive()) {
                                s.close();
                                return;
                            }
                            storage = s;
                            blockDevice = bd;
                            volumes.clear();
                            volumes.addAll(found);
                            if (found.isEmpty()) {
                                showError("الهارد اتقرا، بس مفيش تقسيمة مدعومة",
                                        "الصيغ المدعومة: NTFS و exFAT و FAT32 / FAT16 / FAT12.");
                            } else if (found.size() == 1) {
                                openVolume(found.get(0));
                            } else {
                                showVolumes();
                            }
                        }
                    });
                } catch (final IOException e) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isAlive()) return;
                            usbNote("read failed: " + e.getMessage());
                            showError("مش قادر أقرا الهارد", explain(e) + "\n\n" + diagnostic);
                        }
                    });
                }
            }
        });
    }

    private void releaseIfDetached() {
        if (TransferHost.end()) {
            // the screen was gone while this ran: nobody else will let the drive go
            closeDriveOnWorker();
        }
    }

    private void closeDriveOnWorker() {
        if (storage != null) {
            try {
                storage.close();
            } catch (RuntimeException ignored) {
            }
            storage = null;
        }
    }

    private String explain(IOException e) {
        String m = e.getMessage();
        if (m == null) return "خطأ غير معروف";
        if (m.contains("claim")) return "جهاز أو تطبيق تاني ماسك الهارد. اقفله وجرب تاني.";
        if (m.contains("never became ready")) return "الهارد مش بيستجيب. اتأكد من الكابل والكهرباء.";
        return m;
    }

    private void openVolume(final VolumeInfo info) {
        showBusy("بقرا " + FsDetector.name(info.type) + "…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final Fs f = FsDetector.open(info.volume.open(blockDevice));
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isAlive()) return;
                            fs = f;
                            writer = null;
                            writeNote = null;
                            if (f instanceof WritableFs) {
                                WritableFs w = (WritableFs) f;
                                if (w.writable()) {
                                    writer = w;
                                } else {
                                    writeNote = w.writeRefusal();
                                }
                            } else {
                                writeNote = "الصيغة دي قراءة فقط في النسخة الحالية.";
                            }
                            currentVolume = info;
                            dirStack.clear();
                            pathStack.clear();
                            searchQuery = "";
                            searchInput.setText("");
                            exitSelectMode();
                            thumbCache.evictAll();
                            showBrowser();
                            if (pendingJumpPath != null) {
                                String jump = pendingJumpPath;
                                pendingJumpPath = null;
                                pendingJumpVolume = null;
                                openIndexResult(jump);
                            } else {
                                loadDir(null);
                            }
                        }
                    });
                } catch (final IOException e) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isAlive()) return;
                            showError("مش قادر أفتح الملفات", explain(e));
                        }
                    });
                }
            }
        });
    }

    private void loadDir(final FsEntry dir) {
        if (fs == null) return;
        showBusy(dir == null ? "بقرا الملفات…" : "بقرا " + dir.name + "…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final List<FsEntry> entries = fs.list(dir);
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isAlive()) return;
                            currentEntries.clear();
                            currentEntries.addAll(entries);
                            busyPanel.setVisibility(View.GONE);
                            idlePanel.setVisibility(View.GONE);
                            listPanel.setVisibility(View.VISIBLE);
                            rebuildRows();
                            updateBackCallback();
                        }
                    });
                } catch (final IOException e) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isAlive()) return;
                            busyPanel.setVisibility(View.GONE);
                            showBrowser();
                            toast("مش قادر أقرا الفولدر: " + explain(e));
                        }
                    });
                }
            }
        });
    }

    private void rebuildRows() {
        cursorRow = -1;
        if (showingVolumes) return;
        if (indexMode) {
            rebuildIndexRows();
            return;
        }
        if (!searchQuery.isEmpty() && !searchScope.equals("folder")) {
            runScopedSearch();
            return;
        }
        if (scopeBar != null) {
            markSearchChips();
        }
        List<FsEntry> filtered = new ArrayList<>();
        String q = searchQuery.toLowerCase(Locale.ROOT);
        for (FsEntry e : currentEntries) {
            if (q.isEmpty() || e.name.toLowerCase(Locale.ROOT).contains(q)) {
                filtered.add(e);
            }
        }
        final int mode = prefs.getSortMode();
        Collections.sort(filtered, new Comparator<FsEntry>() {
            @Override
            public int compare(FsEntry a, FsEntry b) {
                if (a.directory != b.directory) return a.directory ? -1 : 1;
                switch (mode) {
                    case AppPrefs.SORT_NAME_DESC:
                        return b.name.compareToIgnoreCase(a.name);
                    case AppPrefs.SORT_SIZE_DESC:
                        return Long.compare(b.size, a.size);
                    case AppPrefs.SORT_SIZE_ASC:
                        return Long.compare(a.size, b.size);
                    case AppPrefs.SORT_DATE_DESC:
                        return Long.compare(b.modifiedMillis, a.modifiedMillis);
                    case AppPrefs.SORT_DATE_ASC:
                        return Long.compare(a.modifiedMillis, b.modifiedMillis);
                    default:
                        return a.name.compareToIgnoreCase(b.name);
                }
            }
        });
        rows.clear();
        for (FsEntry e : filtered) {
            Row r = new Row();
            r.name = e.name;
            r.dir = e.directory;
            r.entry = e;
            r.meta = e.directory ? "فولدر" : Fmt.size(e.size)
                    + (e.modifiedMillis > 0 ? " • " + Fmt.date(e.modifiedMillis) : "");
            rows.add(r);
        }
        sortChip.setText(AppPrefs.sortLabel(mode));
        adapter.notifyDataSetChanged();
        updatePath();
    }

    private void onRow(Row r) {
        if (r.mtpHandle >= 0) {
            if (r.dir) {
                mtpOpenFolder(r);
            } else {
                mtpCopy(r);
            }
            return;
        }
        if (r.indexPath != null) {
            if (r.indexVolume != null && currentVolume != null
                    && !r.indexVolume.prefKey().equals(currentVolume.prefKey())) {
                pendingJumpVolume = r.indexVolume;
                pendingJumpPath = r.indexPath;
                openVolume(r.indexVolume);
            } else {
                openIndexResult(r.indexPath);
            }
            return;
        }
        if (r.volume != null) {
            openVolume(r.volume);
            return;
        }
        if (r.entry == null) return;
        if (selectMode) {
            if (selectedNames.contains(r.entry.name)) {
                selectedNames.remove(r.entry.name);
            } else {
                selectedNames.add(r.entry.name);
            }
            updateSelectBar();
            adapter.notifyDataSetChanged();
            return;
        }
        if (r.entry.directory) {
            dirStack.push(r.entry);
            pathStack.push(r.entry.name);
            searchQuery = "";
            searchInput.setText("");
            loadDir(r.entry);
        } else {
            askFile(r.entry);
        }
    }

    private void askFile(final FsEntry entry) {
        askEntryMenu(entry, dirStack.peek());
    }

    private void askEntryMenu(final FsEntry entry, final FsEntry parentDir) {
        final ArrayList<String> options = new ArrayList<>();
        if (!entry.directory) {
            options.add("فتح ومعاينة");
        }
        options.add("نسخ للموبايل");
        if (!entry.directory && Fmt.isZip(entry.name)) {
            options.add("فك ضغط ZIP للموبايل");
        }
        if (volumes.size() > 1 && !prefs.isReadOnlyLock()) {
            options.add("نسخ لقسم تاني");
        }
        if (activeWriter() != null) {
            options.add("إعادة تسمية");
            options.add("نقل لمجلد تاني");
            options.add("حذف من الهارد");
        }
        if (!entry.directory) {
            options.add("حساب SHA-256 / التفاصيل");
        }
        options.add("إلغاء");
        final String[] items = options.toArray(new String[0]);
        new AlertDialog.Builder(this)
                .setTitle(entry.name)
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        String picked = items[which];
                        if (picked.equals("فتح ومعاينة")) {
                            openEntry(entry);
                        } else if (picked.equals("نسخ للموبايل")) {
                            startCopy(Collections.singletonList(entry));
                        } else if (picked.equals("فك ضغط ZIP للموبايل")) {
                            runExtractZip(entry);
                        } else if (picked.equals("نسخ لقسم تاني")) {
                            askCopyToPartition(entry);
                        } else if (picked.equals("إعادة تسمية")) {
                            askRename(parentDir, entry);
                        } else if (picked.equals("نقل لمجلد تاني")) {
                            askMove(parentDir, entry);
                        } else if (picked.equals("حذف من الهارد")) {
                            askDelete(parentDir, entry);
                        } else if (picked.equals("حساب SHA-256 / التفاصيل")) {
                            showFileDetailsAndHash(entry);
                        }
                    }
                })
                .show();
    }

    private void showFileDetailsAndHash(final FsEntry entry) {
        final boolean[] cancelled = {false};
        final AlertDialog dlg = progressDialog("بحسب بصمة الملف SHA-256…", cancelled);
        io.execute(new Runnable() {
            @Override
            public void run() {
                String hash = "";
                try (InputStream in = fs.open(entry)) {
                    hash = DriveTools.sha256Hex(in);
                } catch (IOException e) {
                    hash = "تعذر الحساب: " + explain(e);
                }
                final String finalHash = hash;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        dismissSafely(dlg);
                        if (!isAlive()) return;
                        final String info = "الاسم: " + entry.name
                                + "\nالحجم: " + Fmt.size(entry.size) + " (" + entry.size + " B)"
                                + "\nالنوع: " + Fmt.mimeOf(entry.name)
                                + (entry.modifiedMillis > 0 ? "\nالتاريخ: " + Fmt.date(entry.modifiedMillis) : "")
                                + "\n\nSHA-256:\n" + finalHash;
                        new AlertDialog.Builder(MainActivity.this)
                                .setTitle("تفاصيل الملف")
                                .setMessage(info)
                                .setPositiveButton("نسخ البصمة", new DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(DialogInterface d, int w) {
                                        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                                        if (cm != null) {
                                            cm.setPrimaryClip(ClipData.newPlainText("SHA-256", finalHash));
                                            toast("اتنسخت بصمة SHA-256");
                                        }
                                    }
                                })
                                .setNegativeButton("إغلاق", null)
                                .show();
                    }
                });
            }
        });
    }

    // ---------------------------------------------------------------- viewers

    private FileViewers.Actions viewerActions() {
        return new FileViewers.Actions() {
            @Override
            public void openExternal(FsEntry entry) {
                openWithOneCopy(entry);
            }

            @Override
            public void copyToPhone(FsEntry entry) {
                startCopy(Collections.singletonList(entry));
            }

            @Override
            public void extractZip(FsEntry entry) {
                runExtractZip(entry);
            }

            @Override
            public void onPlayerStop() {
                stopPlayer();
            }
        };
    }

    private void openEntry(final FsEntry entry) {
        if (currentVolume != null) {
            String full = currentPathSlash();
            if (!full.endsWith("/")) full += "/";
            prefs.addRecent(currentVolume.prefKey(), full + entry.name);
        }
        String kind = Fmt.kindOf(entry.name);
        if (kind.equals("audio") || kind.equals("video")) {
            playFromDrive(entry, kind.equals("video"));
        } else if (kind.equals("image")) {
            showImageFromDrive(entry);
        } else if (Fmt.isPdf(entry.name)) {
            openPdfViewer(entry);
        } else if (Fmt.isZip(entry.name)) {
            openZipViewer(entry);
        } else if (Fmt.isTextFile(entry.name)) {
            openTextViewer(entry);
        } else {
            openWithOneCopy(entry);
        }
    }

    private void openTextViewer(final FsEntry entry) {
        showBusy("بقرأ الملف النصي…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                try (InputStream in = fs.open(entry)) {
                    int max = 512 * 1024;
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[16 * 1024];
                    int n;
                    boolean truncated = false;
                    while ((n = in.read(buf)) > 0) {
                        int left = max - out.size();
                        if (left <= 0) {
                            truncated = true;
                            break;
                        }
                        if (n > left) {
                            out.write(buf, 0, left);
                            truncated = true;
                            break;
                        }
                        out.write(buf, 0, n);
                    }
                    final String text = new String(out.toByteArray(), StandardCharsets.UTF_8);
                    final boolean wasTruncated = truncated;
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isAlive()) return;
                            busyPanel.setVisibility(View.GONE);
                            showBrowser();
                            FileViewers.showTextViewer(MainActivity.this, colors, entry,
                                    text, wasTruncated, viewerActions());
                        }
                    });
                } catch (final IOException e) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isAlive()) return;
                            busyPanel.setVisibility(View.GONE);
                            showBrowser();
                            toast("مش قادر أقرا الملف: " + explain(e));
                        }
                    });
                }
            }
        });
    }

    private void openPdfViewer(final FsEntry entry) {
        showBusy("بجهز ملف PDF…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    File target = copyToPreviewCache(entry);
                    final File pdfFile = target;
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isAlive()) return;
                            busyPanel.setVisibility(View.GONE);
                            showBrowser();
                            try {
                                FileViewers.showPdfViewer(MainActivity.this, colors, entry,
                                        pdfFile, viewerActions());
                            } catch (IOException e) {
                                toast("تعذر فتح PDF داخليًا، هحاول بتطبيق خارجي");
                                openWithOneCopy(entry);
                            }
                        }
                    });
                } catch (final IOException e) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isAlive()) return;
                            busyPanel.setVisibility(View.GONE);
                            showBrowser();
                            toast("مش قادر أجهز الملف: " + explain(e));
                        }
                    });
                }
            }
        });
    }

    private void openZipViewer(final FsEntry entry) {
        showBusy("بفحص أرشيف ZIP…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                final List<String> lines = new ArrayList<>();
                int count = 0;
                long totalSize = 0;
                boolean truncated = false;
                try (InputStream raw = fs.open(entry);
                     ZipInputStream zis = new ZipInputStream(raw)) {
                    ZipEntry ze;
                    while ((ze = zis.getNextEntry()) != null) {
                        if (!ze.isDirectory()) {
                            count++;
                            if (ze.getSize() > 0) totalSize += ze.getSize();
                        }
                        if (lines.size() < 300) {
                            lines.add((ze.isDirectory() ? "📁 " : "📄 ") + ze.getName()
                                    + (ze.isDirectory() || ze.getSize() < 0 ? "" : " (" + Fmt.size(ze.getSize()) + ")"));
                        } else {
                            truncated = true;
                        }
                        zis.closeEntry();
                    }
                    final int fc = count;
                    final long ts = totalSize;
                    final boolean tr = truncated;
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isAlive()) return;
                            busyPanel.setVisibility(View.GONE);
                            showBrowser();
                            FileViewers.showZipViewer(MainActivity.this, colors, entry,
                                    lines, fc, ts, tr, viewerActions());
                        }
                    });
                } catch (final IOException e) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isAlive()) return;
                            busyPanel.setVisibility(View.GONE);
                            showBrowser();
                            toast("مش قادر أفحص الأرشيف: " + explain(e));
                        }
                    });
                }
            }
        });
    }

    private void playFromDrive(final FsEntry entry, final boolean video) {
        stopPlayer();
        showBusy(video ? "بجهز الفيديو…" : "بجهز الصوت…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                ParcelFileDescriptor opened = null;
                try {
                    final MediaPlayer mp = new MediaPlayer();
                    final ParcelFileDescriptor fd;
                    try {
                        fd = DriveFd.open(MainActivity.this, fs, entry);
                    } catch (IOException e) {
                        throw new IOException("مش قادر أفتح الملف للقراءة: " + e.getMessage());
                    }
                    opened = fd;
                    if (fd != null) {
                        // a real, seekable descriptor: the framework can jump around inside
                        // the file, which is what an MP4 with its index at the end needs
                        mp.setDataSource(fd.getFileDescriptor());
                    } else {
                        final RandomAccess source = fs.randomAccess(entry);
                        mp.setDataSource(new DriveMediaSource(source));
                    }
                    mp.prepare();
                    if (fd != null) {
                        synchronized (MainActivity.this) {
                            playerFd = fd;
                        }
                        opened = null;
                    }
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isAlive()) {
                                try {
                                    mp.release();
                                } catch (RuntimeException ignored) {
                                }
                                return;
                            }
                            busyPanel.setVisibility(View.GONE);
                            showBrowser();
                            player = mp;
                            playerScreenHeld = true;
                            screenHold(true);
                            playerDialog = FileViewers.showMediaPlayer(MainActivity.this, colors,
                                    mp, entry, video, main, playerUpdaterRef, viewerActions());
                        }
                    });
                } catch (final Exception e) {
                    if (opened != null) {
                        try {
                            opened.close();
                        } catch (IOException ignored) {
                        }
                    }
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isAlive()) return;
                            busyPanel.setVisibility(View.GONE);
                            showBrowser();
                            playWithVlc(entry, String.valueOf(e.getMessage()));
                        }
                    });
                }
            }
        });
    }

    /**
     * The built-in player refused the file. libVLC brings its own decoders, so it gets the
     * same drive through the same descriptor; only if it also fails does he get offered the
     * hand-off to another app.
     */
    private void playWithVlc(final FsEntry entry, final String why) {
        Uri streamed = null;
        try {
            if (fs != null) {
                streamed = DriveFd.uriFor(this, fs, entry);
            }
        } catch (RuntimeException ignored) {
            streamed = null;
        }
        if (streamed != null) {
            AlertDialog dialog = null;
            try {
                dialog = VlcPlayer.play(this, colors, streamed, entry.name, new Runnable() {
                    @Override
                    public void run() {
                        playerDialog = null;
                        if (playerScreenHeld) {
                            playerScreenHeld = false;
                            screenHold(false);
                        }
                    }
                });
            } catch (Throwable ignored) {
                dialog = null;
            }
            if (dialog != null) {
                playerDialog = dialog;
                playerScreenHeld = true;
                screenHold(true);
                dialog.show();
                return;
            }
        }
        new AlertDialog.Builder(this)
                .setTitle("تعذر التشغيل")
                .setMessage("المشغل المدمج ومحرّك libVLC الاتنين مش قدروا يفتحوا الملف ده (" + why + ").\n"
                        + "ممكن تفتحه بمشغل خارجي زي VLC؟")
                .setPositiveButton("فتح خارجي", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        openWithOneCopy(entry);
                    }
                })
                .setNegativeButton("إلغاء", null)
                .show();
    }

    private void stopPlayer() {
        if (playerUpdaterRef[0] != null) {
            main.removeCallbacks(playerUpdaterRef[0]);
            playerUpdaterRef[0] = null;
        }
        if (player != null) {
            MediaPlayer old = player;
            player = null;
            try {
                if (old.isPlaying()) old.stop();
            } catch (RuntimeException ignored) {
            }
            try {
                old.release();
            } catch (RuntimeException ignored) {
            }
        }
        synchronized (this) {
            if (playerFd != null) {
                try {
                    playerFd.close();
                } catch (IOException ignored) {
                }
                playerFd = null;
            }
        }
        if (playerDialog != null) {
            dismissSafely(playerDialog);
            playerDialog = null;
        }
        if (playerScreenHeld) {
            playerScreenHeld = false;
            screenHold(false);
        }
    }

    private void showImageFromDrive(final FsEntry entry) {
        showBusy("بجهز الصورة…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                Bitmap bitmap = null;
                int origW = 0, origH = 0;
                try {
                    BitmapFactory.Options bounds = new BitmapFactory.Options();
                    bounds.inJustDecodeBounds = true;
                    try (InputStream in = fs.open(entry)) {
                        BitmapFactory.decodeStream(in, null, bounds);
                    }
                    origW = bounds.outWidth;
                    origH = bounds.outHeight;
                    int sample = 1;
                    while (origW / (sample * 2) > 2048 || origH / (sample * 2) > 2048) {
                        sample *= 2;
                    }
                    BitmapFactory.Options options = new BitmapFactory.Options();
                    options.inSampleSize = sample;
                    try (InputStream in = fs.open(entry)) {
                        bitmap = BitmapFactory.decodeStream(in, null, options);
                    }
                } catch (Exception | OutOfMemoryError ignored) {
                    bitmap = null;
                }
                final Bitmap shown = bitmap;
                final int fw = origW, fh = origH;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!isAlive()) {
                            if (shown != null) shown.recycle();
                            return;
                        }
                        busyPanel.setVisibility(View.GONE);
                        showBrowser();
                        if (shown == null) {
                            toast("مش قادر أفتح الصورة (لو HEIC على أندرويد 8 فهي مدعومة من أندرويد 9+).");
                            return;
                        }
                        FileViewers.showImageViewer(MainActivity.this, colors, entry,
                                shown, fw, fh, viewerActions());
                    }
                });
            }
        });
    }

    private File copyToPreviewCache(FsEntry entry) throws IOException {
        File cache = CacheFiles.previewDir(this);
        // This copy exists only for the rare app that cannot take a content URI. It is not
        // worth minutes of copying or a full phone, so say so instead of trying.
        long limit = 200L * 1024L * 1024L;
        if (entry.size > limit) {
            throw new IOException("الملف أكبر من ٢٠٠ ميجا، والنسخة المؤقتة دي للطوارئ بس. "
                    + "افتحه بمشغل بياخد الملف من التطبيق مباشرة، أو انسخه للموبايل بنفسك.");
        }
        long free = cache.getUsableSpace();
        if (entry.size > 0 && free < entry.size + (32L * 1024L * 1024L)) {
            throw new IOException("مفيش مساحة كفاية في ذاكرة الموبايل لنسخة مؤقتة من الملف ده ("
                    + Fmt.size(entry.size) + " والمتاح " + Fmt.size(free) + ").");
        }
        File[] old = cache.listFiles();
        if (old != null) {
            for (File f : old) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            }
        }
        String safeName = CopyTask.safeSegment(entry.name);
        File target = new File(cache, safeName);
        try (InputStream in = fs.open(entry);
             OutputStream out = new FileOutputStream(target)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        }
        return target;
    }

    private void openWithOneCopy(final FsEntry entry) {
        showBusy("بجهز الملف للفتح الخارجي…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                // First choice: hand out the drive itself through a descriptor. Nothing is
                // copied, so a big video opens as fast as a small one.
                final Fs activeFs = fs;
                if (activeFs != null) {
                    try {
                        final Uri streamed = DriveFd.uriFor(MainActivity.this, activeFs, entry);
                        ParcelFileDescriptor probe = getContentResolver()
                                .openFileDescriptor(streamed, "r");
                        if (probe != null) {
                            probe.close();
                            main.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (!isAlive()) return;
                                    busyPanel.setVisibility(View.GONE);
                                    showBrowser();
                                    Intent view = new Intent(Intent.ACTION_VIEW);
                                    view.setDataAndType(streamed, Fmt.mimeOf(entry.name));
                                    view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                                    try {
                                        startActivity(view);
                                    } catch (RuntimeException e) {
                                        toast("مفيش تطبيق على الموبايل يفتح النوع ده");
                                    }
                                }
                            });
                            return;
                        }
                    } catch (Exception ignored) {
                        // fall through to the copy
                    }
                }
                try {
                    File target = copyToPreviewCache(entry);
                    final Uri uri = CacheFiles.uriFor(MainActivity.this, target);
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isAlive()) return;
                            busyPanel.setVisibility(View.GONE);
                            showBrowser();
                            Intent view = new Intent(Intent.ACTION_VIEW);
                            view.setDataAndType(uri, Fmt.mimeOf(entry.name));
                            view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            try {
                                startActivity(view);
                            } catch (RuntimeException e) {
                                toast("مفيش تطبيق على الموبايل يفتح النوع ده");
                            }
                        }
                    });
                } catch (final IOException e) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isAlive()) return;
                            busyPanel.setVisibility(View.GONE);
                            showBrowser();
                            toast("مش قادر أجهز الملف: " + explain(e));
                        }
                    });
                }
            }
        });
    }

    // ---------------------------------------------------------------- copy & extract

    private String volumeName() {
        if (currentVolume == null) return "USB";
        String label = currentVolume.label;
        return (label == null || label.trim().isEmpty()) ? "USB" : label.trim().replace('/', '-');
    }

    private String currentPathRel() {
        StringBuilder sb = new StringBuilder();
        for (Iterator<String> it = pathStack.descendingIterator(); it.hasNext(); ) {
            sb.append(it.next()).append('/');
        }
        return sb.toString();
    }

    private void ensureNotificationPermissionThen(Runnable next) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && !notifAsked
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            notifAsked = true;
            pendingAfterNotif = next;
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
            return;
        }
        next.run();
    }

    private void checkBatteryAndRun(long estimatedBytes, final Runnable go) {
        if (estimatedBytes > 50L * 1024 * 1024 && DriveTools.isBatteryLow(this)) {
            new AlertDialog.Builder(this)
                    .setTitle("البطارية منخفضة")
                    .setMessage("البطارية أقل من 15% وغير موصولة بالشاحن. نقل ملفات كبيرة ممكن يقف لو الموبايل قفل.\nتكمل على مسؤوليتك؟")
                    .setPositiveButton("كمّل", new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface d, int w) {
                            go.run();
                        }
                    })
                    .setNegativeButton("إلغاء", null)
                    .show();
            return;
        }
        go.run();
    }

    private void startCopy(final List<FsEntry> entries) {
        long estBytes = 0;
        for (FsEntry e : entries) {
            if (!e.directory && e.size > 0) estBytes += e.size;
        }
        final List<FsEntry> copyEntries = entries;
        confirmLongTransfer(estBytes, "للموبايل", new Runnable() {
            @Override
            public void run() {
                startCopyChecked(copyEntries);
            }
        });
    }

    /**
     * A copy of several gigabytes takes minutes on a spinning drive behind a USB 2.0 bridge, and
     * he should know that before it starts rather than after. Under a gigabyte it stays quiet.
     */
    private void confirmLongTransfer(long estBytes, String where, final Runnable go) {
        long minutes = estBytes / (25L * 1024 * 1024) / 60L;
        if (estBytes < 1024L * 1024 * 1024) {
            go.run();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("النقل ده كبير")
                .setMessage("الحجم " + Fmt.size(estBytes) + " " + where
                        + "، والمتوقع حوالي " + (minutes < 1 ? "دقيقة" : minutes + " دقيقة")
                        + " على USB.\n\nالشاشة هتفضل مفتوحة لحد ما يخلص. لو فصلت الكابل أو قفلت التطبيق، النقل بيقف.")
                .setPositiveButton("كمّل", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        go.run();
                    }
                })
                .setNegativeButton("إلغاء", null)
                .show();
    }

    private void startCopyChecked(final List<FsEntry> entries) {
        long estBytes = 0;
        for (FsEntry e : entries) {
            if (!e.directory && e.size > 0) estBytes += e.size;
        }
        long phoneFree = DriveTools.phoneFreeBytes(this);
        if (phoneFree > 0 && estBytes > 0 && estBytes > phoneFree) {
            toast("المساحة الفاضية في الموبايل مش كفاية (" + Fmt.size(phoneFree) + " فاضي)");
            return;
        }
        final Runnable afterPerm = new Runnable() {
            @Override
            public void run() {
                ensureNotificationPermissionThen(new Runnable() {
                    @Override
                    public void run() {
                        runCopy(entries);
                    }
                });
            }
        };
        checkBatteryAndRun(estBytes, new Runnable() {
            @Override
            public void run() {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                        && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        != PackageManager.PERMISSION_GRANTED) {
                    pendingCopyEntries = entries;
                    requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE);
                    return;
                }
                afterPerm.run();
            }
        });
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_STORAGE) {
            List<FsEntry> entries = pendingCopyEntries;
            pendingCopyEntries = null;
            if (entries != null) {
                if (grantResults.length == 0 || grantResults[0] != PackageManager.PERMISSION_GRANTED) {
                    toast("من غير إذن التخزين على أندرويد 8/9 الملفات هتتحفظ جوه مجلد التطبيق.");
                }
                runCopy(entries);
            }
        } else if (requestCode == REQ_NOTIF) {
            Runnable next = pendingAfterNotif;
            pendingAfterNotif = null;
            if (next != null) {
                next.run();
            }
        }
    }

    private void runCopy(final List<FsEntry> entries) {
        final ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        final TextView label = new TextView(this);
        label.setTextColor(colors.text);
        label.setTextSize(13);
        label.setPadding(dp(20), dp(8), dp(20), dp(4));
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(8), dp(8), dp(8), 0);
        box.addView(label);
        box.addView(bar);
        final AlertDialog dialog = MainToolsUi.dialogBuilder(this, colors)
                .setTitle("بنقل للموبايل…")
                .setView(box)
                .setNegativeButton("إلغاء", null)
                .setCancelable(false)
                .create();
        dialog.show();
        final boolean[] cancelled = {false};
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cancelled[0] = true;
                TransferService.cancelRequested.set(true);
                label.setText("بوقف…");
            }
        });

        final Context appContext = getApplicationContext();
        final Fs activeFs = fs;
        final String volName = volumeName();
        final String curPath = currentPathRel();
        final int conflict = prefs.getConflictPolicy();
        final boolean verify = prefs.isVerifyChecksum();

        transferRunning = true;
        screenHold(true);
        TransferHost.begin();
        TransferService.start(appContext, "نسخ للموبايل", "جاري تحضير الملفات…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final long[] lastNotif = {0};
                    final CopyTask.Result result = CopyTask.copy(appContext, activeFs, entries, volName,
                            curPath, conflict, verify, new CopyTask.Listener() {
                                @Override
                                public void onProgress(final int done, final int total, final String current,
                                                       final long bytesDone, final long bytesTotal) {
                                    final int pct = bytesTotal > 0 ? (int) (1000L * bytesDone / bytesTotal) : 0;
                                    long now = System.currentTimeMillis();
                                    if (now - lastNotif[0] > 400) {
                                        lastNotif[0] = now;
                                        TransferService.update(appContext, "نسخ للموبايل",
                                                done + "/" + total + " • " + current, pct, 1000);
                                    }
                                    main.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            if (!isAlive()) return;
                                            label.setText(done + "/" + total + " • " + current);
                                            bar.setProgress(pct);
                                        }
                                    });
                                }

                                @Override
                                public boolean isCancelled() {
                                    return cancelled[0] || TransferService.cancelRequested.get();
                                }
                            });
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            transferRunning = false; screenHold(false); releaseIfDetached();
                            TransferService.stop(appContext);
                            dismissSafely(dialog);
                            String msg = "تم نسخ " + result.files + " ملف (" + Fmt.size(result.bytes) + ")"
                                    + (result.skipped > 0 ? " • تم تخطي " + result.skipped : "")
                                    + (result.verified > 0 ? " • تم التحقق SHA-256 ✓" : "")
                                    + " إلى " + result.where;
                            prefs.addLog("نسخ للموبايل", msg, true);
                            if (isAlive()) toast(msg);
                        }
                    });
                } catch (final IOException e) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            transferRunning = false; screenHold(false); releaseIfDetached();
                            TransferService.stop(appContext);
                            dismissSafely(dialog);
                            boolean wasCancel = cancelled[0] || TransferService.cancelRequested.get();
                            prefs.addLog("نسخ للموبايل", wasCancel ? "ملغي" : explain(e), false);
                            if (isAlive()) toast(wasCancel ? "اتلغى النسخ" : "النسخ وقف: " + explain(e));
                        }
                    });
                }
            }
        });
    }

    private void runExtractZip(final FsEntry zipEntry) {
        ensureNotificationPermissionThen(new Runnable() {
            @Override
            public void run() {
                final boolean[] cancelled = {false};
                final AlertDialog dlg = progressDialog("بفك ضغط " + zipEntry.name + "…", cancelled);
                final Context appContext = getApplicationContext();
                final Fs activeFs = fs;
                final String volName = volumeName();
                transferRunning = true;
        TransferHost.begin();
                TransferService.start(appContext, "فك ضغط ZIP", zipEntry.name);
                io.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            final CopyTask.Result r = CopyTask.extractZip(appContext, activeFs, zipEntry, volName,
                                    new CopyTask.Listener() {
                                        @Override
                                        public void onProgress(final int done, int total, final String current,
                                                               long bytesDone, long bytesTotal) {
                                            main.post(new Runnable() {
                                                @Override
                                                public void run() {
                                                    dlg.setMessage("ملف " + (done + 1) + ": " + current);
                                                }
                                            });
                                        }

                                        @Override
                                        public boolean isCancelled() {
                                            return cancelled[0] || TransferService.cancelRequested.get();
                                        }
                                    });
                            main.post(new Runnable() {
                                @Override
                                public void run() {
                                    transferRunning = false; screenHold(false); releaseIfDetached();
                                    TransferService.stop(appContext);
                                    dismissSafely(dlg);
                                    String msg = "تم فك " + r.files + " ملف (" + Fmt.size(r.bytes) + ") إلى " + r.where;
                                    prefs.addLog("فك ZIP", msg, true);
                                    if (isAlive()) toast(msg);
                                }
                            });
                        } catch (final IOException e) {
                            main.post(new Runnable() {
                                @Override
                                public void run() {
                                    transferRunning = false; screenHold(false); releaseIfDetached();
                                    TransferService.stop(appContext);
                                    dismissSafely(dlg);
                                    boolean wasCancel = cancelled[0] || TransferService.cancelRequested.get();
                                    if (isAlive()) toast(wasCancel ? "اتلغى فك الضغط" : "فشل فك الضغط: " + explain(e));
                                }
                            });
                        }
                    }
                });
            }
        });
    }

    private void askCopyToPartition(final FsEntry entry) {
        final List<VolumeInfo> targets = new ArrayList<>();
        final List<String> names = new ArrayList<>();
        for (VolumeInfo v : volumes) {
            if (currentVolume != null && v.volume.startLba == currentVolume.volume.startLba) continue;
            if (v.type == FsType.NTFS || v.type == FsType.FAT12) continue;
            targets.add(v);
            names.add(v.title() + " (" + FsDetector.name(v.type) + ")");
        }
        if (targets.isEmpty()) {
            toast("مفيش قسم تاني قابل للكتابة على الهارد (exFAT / FAT32 / FAT16).");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("نسخ لقسم تاني")
                .setItems(names.toArray(new String[0]), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        final VolumeInfo dstInfo = targets.get(w);
                        final boolean[] cancelled = {false};
                        final AlertDialog dlg = progressDialog("بنسخ إلى " + dstInfo.title() + "…", cancelled);
                        final Fs srcFs = fs;
                        final int conflict = prefs.getConflictPolicy();
                        transferRunning = true;
        TransferHost.begin();
                        io.execute(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    Fs opened = FsDetector.open(dstInfo.volume.open(blockDevice));
                                    if (!(opened instanceof WritableFs) || !((WritableFs) opened).writable()) {
                                        throw new IOException("القسم الهدف غير قابل للكتابة");
                                    }
                                    WritableFs dstFs = (WritableFs) opened;
                                    CopyTask.Result res = CopyTask.copyToVolume(srcFs,
                                            Collections.singletonList(entry), dstFs, null, conflict,
                                            new CopyTask.Listener() {
                                                @Override
                                                public void onProgress(final int done, final int total,
                                                                       final String current, long bd, long bt) {
                                                    main.post(new Runnable() {
                                                        @Override
                                                        public void run() {
                                                            dlg.setMessage((done + 1) + "/" + total + " • " + current);
                                                        }
                                                    });
                                                }

                                                @Override
                                                public boolean isCancelled() {
                                                    return cancelled[0];
                                                }
                                            });
                                    flushDrive();
                                    dstInfo.free = dstFs.freeBytes();
                                    final String msg = "اتنسخ " + res.files + " ملف إلى " + dstInfo.title();
                                    main.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            transferRunning = false; screenHold(false); releaseIfDetached();
                                            dismissSafely(dlg);
                                            prefs.addLog("نسخ بين أقسام", msg, true);
                                            if (isAlive()) toast(msg);
                                        }
                                    });
                                } catch (final IOException e) {
                                    main.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            transferRunning = false; screenHold(false); releaseIfDetached();
                                            dismissSafely(dlg);
                                            if (isAlive()) toast("فشل النسخ: " + explain(e));
                                        }
                                    });
                                }
                            }
                        });
                    }
                })
                .setNegativeButton("إلغاء", null)
                .show();
    }

    // ---------------------------------------------------------------- writing

    private void askRename(final FsEntry parentDir, final FsEntry entry) {
        if (activeWriter() == null) return;
        final EditText input = new EditText(this);
        input.setText(entry.name);
        input.setSingleLine(true);
        input.setTextColor(colors.text);
        int pad = dp(18);
        input.setPadding(pad, dp(8), pad, dp(8));
        MainToolsUi.dialogBuilder(this, colors)
                .setTitle("إعادة تسمية")
                .setView(input)
                .setPositiveButton("حفظ", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        final String newName = input.getText().toString().trim();
                        if (!validName(newName)) {
                            toast("الاسم مش صالح.");
                            return;
                        }
                        runWrite("بغيّر الاسم…", "إعادة تسمية", new WriteJob() {
                            @Override
                            public String run() throws IOException {
                                writer.rename(parentDir, entry, newName);
                                return entry.name + " ← " + newName;
                            }
                        });
                    }
                })
                .setNegativeButton("إلغاء", null)
                .show();
    }

    private void askMove(final FsEntry fromDir, final FsEntry entry) {
        if (activeWriter() == null) return;
        showBusy("بجيب قائمة الفولدرات…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                final List<FsEntry> folderEntries = new ArrayList<>();
                final List<String> folderLabels = new ArrayList<>();
                folderEntries.add(null);
                folderLabels.add("/ (المجلد الرئيسي)");
                collectFolders(writer, null, "", folderEntries, folderLabels, entry.directory ? entry.id : -1);
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!isAlive()) return;
                        busyPanel.setVisibility(View.GONE);
                        showBrowser();
                        new AlertDialog.Builder(MainActivity.this)
                                .setTitle("نقل «" + entry.name + "» إلى:")
                                .setItems(folderLabels.toArray(new String[0]), new DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(DialogInterface d, int w) {
                                        final FsEntry dest = folderEntries.get(w);
                                        final String destName = folderLabels.get(w);
                                        runWrite("بنقل العنصر…", "نقل", new WriteJob() {
                                            @Override
                                            public String run() throws IOException {
                                                writer.move(fromDir, entry, dest);
                                                return "اتنقل " + entry.name + " إلى " + destName;
                                            }
                                        });
                                    }
                                })
                                .setNegativeButton("إلغاء", null)
                                .show();
                    }
                });
            }
        });
    }

    private void collectFolders(Fs f, FsEntry dir, String path, List<FsEntry> entries,
                                List<String> labels, long skipDirId) {
        if (entries.size() > 150) return;
        List<FsEntry> children;
        try {
            children = f.list(dir);
        } catch (IOException e) {
            return;
        }
        for (FsEntry c : children) {
            if (!c.directory) continue;
            if (skipDirId > 0 && c.id == skipDirId) continue;
            String full = path.isEmpty() ? "/" + c.name : path + "/" + c.name;
            entries.add(c);
            labels.add(full);
            collectFolders(f, c, full, entries, labels, skipDirId);
        }
    }

    private void askDelete(final FsEntry parentDir, final FsEntry entry) {
        if (activeWriter() == null) return;
        String warning = entry.directory
                ? "هيتشال الفولدر وكل اللي جواه نهائي. مفيش رجوع."
                : "هيتشال " + entry.name + " من الهارد نهائي.";
        String mount = mountWarning();
        new AlertDialog.Builder(this)
                .setTitle("حذف من الهارد")
                .setMessage(warning + (mount == null ? "" : "\n\n" + mount))
                .setPositiveButton("احذف", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        runWrite("بحذف…", "حذف", new WriteJob() {
                            @Override
                            public String run() throws IOException {
                                deleteTree(parentDir, entry);
                                return "اتحذف " + entry.name;
                            }
                        });
                    }
                })
                .setNegativeButton("إلغاء", null)
                .show();
    }

    private void askDeleteBatch(final List<FsEntry> items) {
        if (activeWriter() == null) return;
        new AlertDialog.Builder(this)
                .setTitle("حذف " + items.size() + " عنصر")
                .setMessage("هيتشالوا نهائيًا من الهارد بدون رجوع. متأكد؟")
                .setPositiveButton("احذف الكل", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        final FsEntry parentDir = dirStack.peek();
                        exitSelectMode();
                        runWrite("بحذف…", "حذف متعدد", new WriteJob() {
                            @Override
                            public String run() throws IOException {
                                for (FsEntry e : items) {
                                    deleteTree(parentDir, e);
                                }
                                return "اتحذف " + items.size() + " عنصر";
                            }
                        });
                    }
                })
                .setNegativeButton("إلغاء", null)
                .show();
    }

    private void deleteTree(FsEntry dir, FsEntry entry) throws IOException {
        if (entry.directory) {
            for (FsEntry child : writer.list(entry)) {
                deleteTree(entry, child);
            }
        }
        writer.delete(dir, entry);
    }

    private void askNewFolder() {
        if (activeWriter() == null) return;
        final EditText input = new EditText(this);
        input.setHint("اسم الفولدر");
        input.setTextColor(colors.text);
        input.setHintTextColor(colors.muted);
        input.setSingleLine(true);
        int pad = dp(18);
        input.setPadding(pad, dp(6), pad, dp(6));
        MainToolsUi.dialogBuilder(this, colors)
                .setTitle("فولدر جديد على الهارد")
                .setView(input)
                .setPositiveButton("اعمل", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        final String name = input.getText().toString().trim();
                        if (!validName(name)) {
                            toast("الاسم مش صالح.");
                            return;
                        }
                        runWrite("بعمل الفولدر…", "فولدر جديد", new WriteJob() {
                            @Override
                            public String run() throws IOException {
                                writer.createDirectory(dirStack.peek(), name);
                                return "اتعمل فولدر " + name;
                            }
                        });
                    }
                })
                .setNegativeButton("إلغاء", null)
                .show();
    }

    private void askNewTextFile() {
        if (activeWriter() == null) return;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        box.setPadding(dp(16), dp(8), dp(16), dp(4));

        final EditText nameInput = new EditText(this);
        nameInput.setHint("اسم الملف (مثال: note.txt)");
        nameInput.setSingleLine(true);
        nameInput.setTextColor(colors.text);
        nameInput.setHintTextColor(colors.muted);
        box.addView(nameInput);

        final EditText contentInput = new EditText(this);
        contentInput.setHint("اكتب المحتوى هنا…");
        contentInput.setMinLines(4);
        contentInput.setGravity(Gravity.TOP | Gravity.START);
        contentInput.setTextColor(colors.text);
        contentInput.setHintTextColor(colors.muted);
        box.addView(contentInput);

        MainToolsUi.dialogBuilder(this, colors)
                .setTitle("ملاحظة نصية جديدة على الهارد")
                .setView(box)
                .setPositiveButton("حفظ", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        String raw = nameInput.getText().toString().trim();
                        if (raw.isEmpty()) raw = "note.txt";
                        if (!raw.contains(".")) raw += ".txt";
                        final String name = raw;
                        if (!validName(name)) {
                            toast("الاسم مش صالح.");
                            return;
                        }
                        final byte[] bytes = contentInput.getText().toString().getBytes(StandardCharsets.UTF_8);
                        runWrite("بحفظ الملف…", "إنشاء ملف نصي", new WriteJob() {
                            @Override
                            public String run() throws IOException {
                                FsEntry f = writer.createFile(dirStack.peek(), name, bytes.length);
                                try (OutputStream out = writer.openWrite(f)) {
                                    if (bytes.length > 0) out.write(bytes);
                                }
                                return "اتحفظ " + name;
                            }
                        });
                    }
                })
                .setNegativeButton("إلغاء", null)
                .show();
    }

    private boolean validName(String name) {
        if (name.isEmpty() || name.length() > 200 || name.equals(".") || name.equals("..")) {
            return false;
        }
        return name.indexOf('/') < 0 && name.indexOf('\\') < 0 && name.indexOf(':') < 0
                && name.indexOf('*') < 0 && name.indexOf('?') < 0 && name.indexOf('"') < 0
                && name.indexOf('<') < 0 && name.indexOf('>') < 0 && name.indexOf('|') < 0;
    }

    private void pickFiles() {
        if (activeWriter() == null) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(intent, PICK_FILES);
        } catch (RuntimeException e) {
            toast("مفيش تطبيق يختار منه ملفات");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != PICK_FILES || resultCode != RESULT_OK || data == null) return;
        final ArrayList<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri uri = clip.getItemAt(i).getUri();
                if (uri != null) uris.add(uri);
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (uris.isEmpty()) return;
        ensureNotificationPermissionThen(new Runnable() {
            @Override
            public void run() {
                startUpload(uris);
            }
        });
    }

    private interface WriteJob {
        String run() throws IOException;
    }

    private void runWrite(final String busy, final String logAction, final WriteJob job) {
        showBusy(busy);
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final String message = job.run();
                    flushDrive();
                    refreshFree();
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isAlive()) return;
                            prefs.addLog(logAction, message, true);
                            showBrowser();
                            loadDir(dirStack.peek());
                            toast(message);
                        }
                    });
                } catch (final IOException e) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isAlive()) return;
                            prefs.addLog(logAction, explain(e), false);
                            showBrowser();
                            showError("الكتابة وقفت", explain(e));
                        }
                    });
                }
            }
        });
    }

    private void startUpload(final ArrayList<Uri> uris) {
        final long estBytes = UploadTask.totalBytes(getContentResolver(), uris);
        confirmLongTransfer(estBytes, "للهارد", new Runnable() {
            @Override
            public void run() {
                runUpload(uris);
            }
        });
    }

    private void runUpload(final ArrayList<Uri> uris) {
        final ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        final TextView label = new TextView(this);
        label.setTextColor(colors.text);
        label.setTextSize(13);
        label.setPadding(dp(20), dp(8), dp(20), dp(4));
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(8), dp(8), dp(8), 0);
        box.addView(label);
        box.addView(bar);
        final AlertDialog dialog = MainToolsUi.dialogBuilder(this, colors)
                .setTitle("برفع على الهارد…")
                .setView(box)
                .setNegativeButton("إلغاء", null)
                .setCancelable(false)
                .create();
        dialog.show();
        final boolean[] cancelled = {false};
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cancelled[0] = true;
                TransferService.cancelRequested.set(true);
                label.setText("بوقف…");
            }
        });
        final Context appContext = getApplicationContext();
        final WritableFs w = activeWriter();
        final int conflict = prefs.getConflictPolicy();
        transferRunning = true;
        TransferHost.begin();
        TransferService.start(appContext, "رفع للهارد", "جاري الرفع…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final long[] lastNotif = {0};
                    final UploadTask.Result result = UploadTask.upload(getContentResolver(), w,
                            dirStack.peek(), uris, getCacheDir(), conflict, prefs.isVerifyChecksum(),
                            new UploadTask.Listener() {
                                @Override
                                public void onProgress(int done, int total, String name,
                                                       long bytesDone, long bytesTotal) {
                                    final String text = (done + 1) + "/" + total + " • " + name
                                            + (bytesTotal > 0 ? " • " + Fmt.size(bytesDone) : "");
                                    final int progress = bytesTotal > 0
                                            ? (int) (1000L * bytesDone / bytesTotal) : 0;
                                    long now = System.currentTimeMillis();
                                    if (now - lastNotif[0] > 400) {
                                        lastNotif[0] = now;
                                        TransferService.update(appContext, "رفع للهارد", text, progress, 1000);
                                    }
                                    main.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            if (!isAlive()) return;
                                            label.setText(text);
                                            bar.setProgress(progress);
                                        }
                                    });
                                }

                                @Override
                                public boolean isCancelled() {
                                    return cancelled[0] || TransferService.cancelRequested.get();
                                }
                            });
                    flushDrive();
                    refreshFree();
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            transferRunning = false; screenHold(false); releaseIfDetached();
                            TransferService.stop(appContext);
                            dismissSafely(dialog);
                            String msg = "اترفع " + result.files + " ملف (" + Fmt.size(result.bytes) + ")"
                                    + (result.skipped > 0 ? " • تم تخطي " + result.skipped : "")
                                    + (result.verified > 0 ? " • تم التحقق SHA-256 ✓" : "");
                            prefs.addLog("رفع للهارد", msg, true);
                            if (isAlive()) {
                                showBrowser();
                                loadDir(dirStack.peek());
                                toast(msg);
                            }
                        }
                    });
                } catch (final IOException e) {
                    flushDrive();
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            transferRunning = false; screenHold(false); releaseIfDetached();
                            TransferService.stop(appContext);
                            dismissSafely(dialog);
                            boolean wasCancel = cancelled[0] || TransferService.cancelRequested.get();
                            prefs.addLog("رفع للهارد", wasCancel ? "ملغي" : explain(e), false);
                            if (isAlive()) {
                                showBrowser();
                                loadDir(dirStack.peek());
                                toast(wasCancel ? "اتلغى الرفع" : "الرفع وقف: " + explain(e));
                            }
                        }
                    });
                }
            }
        });
    }

    private void flushDrive() {
        try {
            if (blockDevice != null) blockDevice.flush();
        } catch (IOException | RuntimeException ignored) {
        }
        // anything written means the saved index no longer describes the drive
        volumeIndex = null;
    }

    private void refreshFree() {
        if (currentVolume == null || writer == null) return;
        try {
            currentVolume.free = writer.freeBytes();
        } catch (RuntimeException ignored) {
        }
    }

    private String mountWarning() {
        try (java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.FileReader("/proc/mounts"))) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] parts = line.split(" ");
                if (parts.length < 3) continue;
                String where = parts[1];
                String type = parts[2];
                boolean ours = type.equals("vfat") || type.equals("exfat") || type.equals("texfat")
                        || type.equals("ntfs") || type.equals("fuseblk") || type.equals("fuse");
                boolean usb = where.startsWith("/mnt/media_rw") || where.startsWith("/storage/")
                        || where.startsWith("/mnt/usb");
                if (ours && usb && !where.contains(getPackageName())) {
                    return "خد بالك: الموبايل فاتح الهارد من ناحية تانية (" + where + ").";
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    private boolean handleBack() {
        if (selectMode) {
            exitSelectMode();
            return true;
        }
        if (indexMode) {
            leaveIndexMode();
            searchInput.setText("");
            loadDir(dirStack.peek());
            return true;
        }
        if (!dirStack.isEmpty()) {
            dirStack.pop();
            pathStack.pop();
            searchQuery = "";
            searchInput.setText("");
            loadDir(dirStack.peek());
            return true;
        }
        if (volumes.size() > 1 && !showingVolumes) {
            showVolumes();
            return true;
        }
        if (storage != null) {
            disconnect("قفلت الهارد");
            return true;
        }
        return false;
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (mtpMode) {
            mtpUp();
            return;
        }
        if (!handleBack()) {
            super.onBackPressed();
        }
    }

    // ---------------------------------------------------------------- whole-drive index

    private File indexFile() {
        String key = currentVolume == null ? "volume" : currentVolume.prefKey();
        StringBuilder safe = new StringBuilder();
        for (int i = 0; i < key.length() && safe.length() < 60; i++) {
            char c = key.charAt(i);
            safe.append(Character.isLetterOrDigit(c) ? c : '_');
        }
        return new File(new File(getFilesDir(), "index"), safe + ".idx");
    }

    private String indexKey() {
        if (currentVolume == null) {
            return "volume";
        }
        return currentVolume.prefKey() + "|" + currentVolume.title() + "|" + (fs == null ? 0 : fs.totalBytes());
    }

    /** Builds the index once, then keeps it; the UI reads it instantly afterwards. */
    private void openIndex(final String kind) {
        if (fs == null) {
            toast("افتح الهارد الأول");
            return;
        }
        indexKind = "search";
        final String key = indexKey();
        if (volumeIndex != null) {
            indexMode = true;
            searchQuery = "";
            searchInput.setText("");
            rebuildRows();
            return;
        }
        showBusy("بقرا فهرس الهارد…");
        final Fs activeFs = fs;
        io.execute(new Runnable() {
            @Override
            public void run() {
                final VolumeIndex.Result loaded = VolumeIndex.load(indexFile(), key);
                if (loaded != null) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isAlive()) return;
                            volumeIndex = loaded;
                            showBrowser();
                            indexMode = true;
                            searchQuery = "";
                            searchInput.setText("");
                            rebuildRows();
                            toast("الفهرس محفوظ من " + Fmt.date(loaded.builtAt)
                                    + " • " + loaded.files() + " ملف");
                        }
                    });
                    return;
                }
                VolumeIndex.Result built;
                try {
                    built = VolumeIndex.build(activeFs, 200000, new VolumeIndex.Sink() {
                        @Override
                        public void onProgress(final int found, final String folder) {
                            main.post(new Runnable() {
                                @Override
                                public void run() {
                                    if (isAlive()) {
                                        busyText.setText("بقرا الفهرس: " + found + " عنصر"
                                                + (folder.isEmpty() ? "" : "\n" + folder));
                                    }
                                }
                            });
                        }

                        @Override
                        public boolean isCancelled() {
                            return !isAlive();
                        }
                    });
                } catch (final IOException e) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isAlive()) return;
                            showBrowser();
                            showError("مش قادر أبني الفهرس", explain(e));
                        }
                    });
                    return;
                }
                try {
                    VolumeIndex.save(built, indexFile(), key);
                } catch (IOException ignored) {
                    // the index still works for this session
                }
                final VolumeIndex.Result ready = built;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!isAlive()) return;
                        volumeIndex = ready;
                        showBrowser();
                        indexMode = true;
                        searchQuery = "";
                        searchInput.setText("");
                        rebuildRows();
                        toast("الفهرس جاهز: " + ready.files() + " ملف و" + ready.folders() + " فولدر"
                                + (ready.truncated ? " (اتوقف عند الحد الأقصى)" : ""));
                    }
                });
            }
        });
    }

    /** Inside a folder search that folder; at a partition root, the partition; at the drive, all of it. */
    private void adoptScopeForWhereHeIs() {
        if (showingVolumes) {
            searchScope = "drive";
        } else if (dirStack.isEmpty()) {
            searchScope = "partition";
        } else {
            searchScope = "folder";
        }
    }

    /** The folder a "this folder" search stays inside; null means the whole partition. */
    private String scopePrefixForSearch() {
        if (!searchScope.equals("folder")) {
            return null;
        }
        return currentPath();
    }

    private String currentPath() {
        if (pathStack.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String p : pathStack) {
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(p);
        }
        return sb.toString();
    }

    private void markSearchChips() {
        if (scopeBar == null) {
            return;
        }
        boolean searching = !searchQuery.isEmpty() || indexMode;
        scopeBar.setVisibility(searching ? View.VISIBLE : View.GONE);
        for (int row = 0; row < scopeBar.getChildCount(); row++) {
            View child = scopeBar.getChildAt(row);
            if (!(child instanceof LinearLayout)) {
                continue;
            }
            LinearLayout line = (LinearLayout) child;
            for (int i = 0; i < line.getChildCount(); i++) {
                View v = line.getChildAt(i);
                if (!(v instanceof Button)) {
                    continue;
                }
                Button b = (Button) v;
                String tag = String.valueOf(b.getTag());
                boolean on = tag.equals("scope:" + searchScope) || tag.equals("type:" + searchType);
                b.setBackground(colors.chipBg(on, dp(10)));
                b.setTextColor(on ? colors.goldText : colors.text);
            }
        }
    }

    private String volumeIndexKey(VolumeInfo info) {
        return info.prefKey() + "|" + info.title() + "|" + (fs == null ? 0 : fs.totalBytes());
    }

    /** Search the open partition, or every partition, through the saved index. */
    private void runScopedSearch() {
        if (fs == null) {
            return;
        }
        if (searchScope.equals("drive")) {
            if (indexesReady()) {
                indexMode = true;
                rebuildIndexRows();
                return;
            }
            buildEveryPartitionIndex();
            return;
        }
        if (volumeIndex != null) {
            indexMode = true;
            rebuildIndexRows();
            return;
        }
        // the open partition is not indexed yet: build it, then search
        showBusy("بقرا فهرس القسم…");
        final Fs activeFs = fs;
        final String key = indexKey();
        io.execute(new Runnable() {
            @Override
            public void run() {
                VolumeIndex.Result loaded = VolumeIndex.load(indexFile(), key);
                if (loaded == null) {
                    try {
                        loaded = VolumeIndex.build(activeFs, 200000, null);
                        VolumeIndex.save(loaded, indexFile(), key);
                    } catch (IOException e) {
                        loaded = null;
                    }
                }
                final VolumeIndex.Result ready = loaded;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!isAlive()) return;
                        showBrowser();
                        if (ready == null) {
                            toast("مش قادر أبني الفهرس");
                            return;
                        }
                        volumeIndex = ready;
                        if (currentVolume != null) {
                            volumeIndexes.put(currentVolume.prefKey(), ready);
                        }
                        indexMode = true;
                        rebuildIndexRows();
                    }
                });
            }
        });
    }

    private boolean indexesReady() {
        if (volumes.isEmpty()) {
            return volumeIndex != null;
        }
        for (VolumeInfo v : volumes) {
            if (!volumeIndexes.containsKey(v.prefKey())) {
                return false;
            }
        }
        return true;
    }

    /** One walk per partition, cached; the drive-wide search then reads them all. */
    private void buildEveryPartitionIndex() {
        showBusy("بقرا فهرس الهارد كله…");
        final List<VolumeInfo> targets = new ArrayList<>(volumes);
        final BlockDevice dev = blockDevice;
        io.execute(new Runnable() {
            @Override
            public void run() {
                for (VolumeInfo v : targets) {
                    if (volumeIndexes.containsKey(v.prefKey())) {
                        continue;
                    }
                    try {
                        Fs vfs = FsDetector.open(v.volume.open(dev));
                        VolumeIndex.Result r = VolumeIndex.build(vfs, 200000, null);
                        volumeIndexes.put(v.prefKey(), r);
                        String key = v.prefKey() + "|" + v.title() + "|" + vfs.totalBytes();
                        String safe = key.replaceAll("[^A-Za-z0-9]", "_");
                        try {
                            VolumeIndex.save(r, new File(new File(getFilesDir(), "index"), safe + ".idx"), key);
                        } catch (IOException ignored) {
                            // the in-memory copy is enough for this session
                        }
                    } catch (IOException ignored) {
                        // a partition that cannot be opened is skipped, not fatal
                    }
                }
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!isAlive()) return;
                        showBrowser();
                        indexMode = true;
                        rebuildIndexRows();
                    }
                });
            }
        });
    }

    private void rebuildIndexRows() {
        rows.clear();
        if (volumeIndex == null) {
            adapter.notifyDataSetChanged();
            return;
        }
        String q = searchQuery.toLowerCase(Locale.ROOT);
        List<VolumeIndex.Item> hits = new ArrayList<>();
        List<VolumeInfo> hitVolumes = new ArrayList<>();
        List<VolumeIndex.Result> sources = new ArrayList<>();
        List<VolumeInfo> sourceVolumes = new ArrayList<>();
        if (searchScope.equals("drive")) {
            for (VolumeInfo v : volumes) {
                VolumeIndex.Result r = volumeIndexes.get(v.prefKey());
                if (r != null) {
                    sources.add(r);
                    sourceVolumes.add(v);
                }
            }
        } else {
            sources.add(volumeIndex);
            sourceVolumes.add(currentVolume);
        }
        for (int si = 0; si < sources.size(); si++) {
            VolumeIndex.Result index = sources.get(si);
            if (index == null) {
                continue;
            }
            for (VolumeIndex.Item it : index.items) {
                if (!VolumeIndex.matches(it, q, searchType, scopePrefixForSearch())) {
                    continue;
                }
                hits.add(it);
                hitVolumes.add(sourceVolumes.get(si));
                if (hits.size() >= 3000) {
                    break;
                }
            }
            if (hits.size() >= 3000) {
                break;
            }
        }
        final List<VolumeIndex.Item> order = new ArrayList<>(hits);
        final List<VolumeInfo> orderVolumes = new ArrayList<>(hitVolumes);
        Integer[] idx = new Integer[order.size()];
        for (int i = 0; i < idx.length; i++) {
            idx[i] = i;
        }
        final List<VolumeIndex.Item> sortItems = order;
        Arrays.sort(idx, new Comparator<Integer>() {
            @Override
            public int compare(Integer a, Integer b) {
                return sortItems.get(a).name.compareToIgnoreCase(sortItems.get(b).name);
            }
        });
        for (int k = 0; k < idx.length; k++) {
            VolumeIndex.Item it = order.get(idx[k]);
            Row r = new Row();
            r.name = it.name;
            r.dir = it.directory;
            r.entry = it.entry();
            r.indexPath = it.path;
            r.indexVolume = orderVolumes.get(idx[k]);
            String where = it.folder().isEmpty() ? "الرئيسي" : it.folder();
            if (searchScope.equals("drive") && r.indexVolume != null) {
                where = r.indexVolume.title() + " • " + where;
            }
            r.meta = where;
            rows.add(r);
        }
        adapter.notifyDataSetChanged();
        pathView.setText("بحث في كل الهارد");
        statusView.setText(rows.size() + " نتيجة"
                + (volumeIndex.truncated ? " • الفهرس مش كامل" : ""));
        updateBackCallback();
    }

    private void leaveIndexMode() {
        indexMode = false;
        searchQuery = "";
    }

    /** Jumps the browser to the folder a search result lives in. */
    private void openIndexResult(String path) {
        if (path == null) {
            return;
        }
        leaveIndexMode();
        searchInput.setText("");
        int slash = path.lastIndexOf('/');
        navigateToPath(slash > 0 ? path.substring(0, slash) : "");
    }

    // ---------------------------------------------------------------- thumbnails

    /** Longest side of a cached thumbnail, in pixels. Covers the grid card on a 3x screen. */
    private static final int THUMB_PX = 200;

    private void loadThumb(final FsEntry entry, final ImageView target, final String key) {
        if (entry == null || entry.directory) {
            return;
        }
        final boolean video = Fmt.isVideo(entry.name);
        if (!video && (!Fmt.isImage(entry.name) || entry.size > 16L * 1024 * 1024)) {
            return;
        }
        Bitmap cached = thumbCache.get(key);
        if (cached != null && !cached.isRecycled()) {
            target.setImageBitmap(cached);
            return;
        }
        if (transferRunning || !thumbInFlight.add(key)) {
            return;
        }
        final Fs activeFs = fs;
        thumbIo.execute(new Runnable() {
            @Override
            public void run() {
                Bitmap bmp = null;
                try {
                    if (activeFs == null || transferRunning) return;
                    if (video) {
                        // a frame straight off the drive, through the same reader the player uses
                        bmp = VideoThumbs.frame(MainActivity.this, activeFs, entry, THUMB_PX);
                    } else {
                        BitmapFactory.Options bounds = new BitmapFactory.Options();
                        bounds.inJustDecodeBounds = true;
                        try (InputStream in = activeFs.open(entry)) {
                            BitmapFactory.decodeStream(in, null, bounds);
                        }
                        int sample = 1;
                        while (bounds.outWidth / (sample * 2) > 160 || bounds.outHeight / (sample * 2) > 160) {
                            sample *= 2;
                        }
                        BitmapFactory.Options opts = new BitmapFactory.Options();
                        opts.inSampleSize = sample;
                        try (InputStream in = activeFs.open(entry)) {
                            bmp = BitmapFactory.decodeStream(in, null, opts);
                        }
                    }
                    if (bmp != null) {
                        thumbCache.put(key, bmp);
                    }
                } catch (Exception | OutOfMemoryError ignored) {
                    bmp = null;
                } finally {
                    thumbInFlight.remove(key);
                }
                final Bitmap ready = bmp;
                if (ready != null) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            if (isAlive() && key.equals(target.getTag())) {
                                target.setImageBitmap(ready);
                            }
                        }
                    });
                }
            }
        });
    }

    // ---------------------------------------------------------------- adapter

    private static final class RowHolder {
        ImageView icon;
        ImageView play;
        TextView name;
        TextView meta;
        CheckBox check;
    }

    private static final class GridHolder {
        ImageView icon;
        ImageView play;
        TextView name;
        TextView meta;
        CheckBox check;
    }

    private final class RowAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return rows.size();
        }

        @Override
        public Object getItem(int position) {
            return rows.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Row item = rows.get(position);
            boolean selected = (item.entry != null && selectedNames.contains(item.entry.name))
                    || position == cursorRow;
            String thumbKey = item.entry != null
                    ? (currentVolume == null ? "" : currentVolume.prefKey()) + "/" + item.entry.id + "/" + item.entry.name
                    : "";

            if (prefs.isGridView()) {
                LinearLayout card;
                GridHolder h;
                if (convertView instanceof LinearLayout && convertView.getTag() instanceof GridHolder) {
                    card = (LinearLayout) convertView;
                    h = (GridHolder) card.getTag();
                } else {
                    card = new LinearLayout(MainActivity.this);
                    card.setOrientation(LinearLayout.VERTICAL);
                    card.setGravity(Gravity.CENTER_HORIZONTAL);
                    card.setPadding(dp(8), dp(10), dp(8), dp(10));

                    FrameLayout top = new FrameLayout(MainActivity.this);
                    ImageView icon = new ImageView(MainActivity.this);
                    icon.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    top.addView(icon, new FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER));
                    CheckBox cb = new CheckBox(MainActivity.this);
                    cb.setFocusable(false);
                    cb.setClickable(false);
                    top.addView(cb, new FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                            Gravity.TOP | Gravity.START));
                    ImageView play = new ImageView(MainActivity.this);
                    play.setImageResource(R.drawable.ic_play);
                    play.setVisibility(View.GONE);
                    top.addView(play, new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.BOTTOM | Gravity.END));
                    card.addView(top, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, dp(76)));

                    TextView name = new TextView(MainActivity.this);
                    name.setTextSize(12);
                    name.setGravity(Gravity.CENTER);
                    name.setMaxLines(2);
                    name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                    TextView meta = new TextView(MainActivity.this);
                    meta.setTextSize(10);
                    meta.setGravity(Gravity.CENTER);
                    meta.setSingleLine(true);
                    card.addView(name, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                    card.addView(meta, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                    h = new GridHolder();
                    h.icon = icon;
                    h.play = play;
                    h.name = name;
                    h.meta = meta;
                    h.check = cb;
                    card.setTag(h);
                }
                card.setBackground(colors.cardBg(selected, dp(12)));
                h.name.setTextColor(colors.text);
                h.meta.setTextColor(colors.muted);
                h.icon.setTag(thumbKey);
                int res = item.volume != null ? R.drawable.ic_drive
                        : item.dir ? R.drawable.ic_folder : R.drawable.ic_file;
                h.icon.setImageResource(res);
                h.name.setText(item.name);
                h.meta.setText(item.meta);
                h.check.setVisibility(selectMode && item.entry != null ? View.VISIBLE : View.GONE);
                h.check.setChecked(selected);
                boolean video = item.entry != null && Fmt.isVideo(item.entry.name);
                h.play.setVisibility(video ? View.VISIBLE : View.GONE);
                if (item.entry != null && (Fmt.isImage(item.entry.name) || video)) {
                    loadThumb(item.entry, h.icon, thumbKey);
                }
                return card;
            }

            LinearLayout row;
            RowHolder holder;
            if (convertView instanceof LinearLayout && convertView.getTag() instanceof RowHolder) {
                row = (LinearLayout) convertView;
                holder = (RowHolder) row.getTag();
            } else {
                row = new LinearLayout(MainActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setMinimumHeight(dp(60));
                row.setPadding(dp(12), dp(8), dp(12), dp(8));

                CheckBox cb = new CheckBox(MainActivity.this);
                cb.setFocusable(false);
                cb.setClickable(false);
                row.addView(cb, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                FrameLayout iconBox = new FrameLayout(MainActivity.this);
                ImageView icon = new ImageView(MainActivity.this);
                icon.setScaleType(ImageView.ScaleType.CENTER_CROP);
                iconBox.addView(icon, new FrameLayout.LayoutParams(dp(40), dp(40)));
                ImageView play = new ImageView(MainActivity.this);
                play.setImageResource(R.drawable.ic_play);
                play.setVisibility(View.GONE);
                iconBox.addView(play, new FrameLayout.LayoutParams(dp(14), dp(14), Gravity.BOTTOM | Gravity.END));
                row.addView(iconBox, new LinearLayout.LayoutParams(dp(40), dp(40)));

                LinearLayout col = new LinearLayout(MainActivity.this);
                col.setOrientation(LinearLayout.VERTICAL);
                col.setPaddingRelative(dp(12), 0, dp(4), 0);
                TextView name = new TextView(MainActivity.this);
                name.setTextSize(15);
                name.setSingleLine(true);
                name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                name.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
                TextView meta = new TextView(MainActivity.this);
                meta.setTextSize(11);
                col.addView(name);
                col.addView(meta);
                row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                holder = new RowHolder();
                holder.icon = icon;
                holder.play = play;
                holder.name = name;
                holder.meta = meta;
                holder.check = cb;
                row.setTag(holder);
            }
            row.setBackground(colors.cardBg(selected, dp(10)));
            holder.name.setTextColor(colors.text);
            holder.meta.setTextColor(colors.muted);
            holder.icon.setTag(thumbKey);
            int res = item.volume != null ? R.drawable.ic_drive
                    : item.dir ? R.drawable.ic_folder : R.drawable.ic_file;
            holder.icon.setImageResource(res);
            holder.name.setText(item.name);
            holder.meta.setText(item.meta);
            holder.check.setVisibility(selectMode && item.entry != null ? View.VISIBLE : View.GONE);
            holder.check.setChecked(selected);
            boolean video = item.entry != null && Fmt.isVideo(item.entry.name);
            holder.play.setVisibility(video ? View.VISIBLE : View.GONE);
            if (item.entry != null && (Fmt.isImage(item.entry.name) || video)) {
                loadThumb(item.entry, holder.icon, thumbKey);
            }
            return row;
        }
    }
}
