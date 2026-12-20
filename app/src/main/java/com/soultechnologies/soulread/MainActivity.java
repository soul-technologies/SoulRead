package com.soultechnologies.soulread;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import com.soultechnologies.soulread.core.BlockDevice;
import com.soultechnologies.soulread.core.Fs;
import com.soultechnologies.soulread.core.FsDetector;
import com.soultechnologies.soulread.core.FsEntry;
import com.soultechnologies.soulread.core.FsType;
import com.soultechnologies.soulread.core.PartitionTable;
import com.soultechnologies.soulread.core.Volume;
import com.soultechnologies.soulread.core.WritableFs;

import java.io.IOException;
import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** The whole app: find the drive, show its files, copy what he picks to the phone. */
public final class MainActivity extends Activity {
    private static final String ACTION_USB_PERMISSION = "com.soultechnologies.soulread.USB_PERMISSION";
    private static final int BG = 0xFF0B1220;
    private static final int CARD = 0xFF15202F;
    private static final int TEXT = 0xFFE9EEF5;
    private static final int MUTED = 0xFF8FA0B5;
    private static final int GOLD = 0xFFF2B441;
    private static final int TEAL = 0xFF48D1BE;

    private UsbManager usb;
    private ExecutorService io;
    private final Handler main = new Handler(Looper.getMainLooper());

    private FrameLayout root;
    private LinearLayout idlePanel;
    private LinearLayout listPanel;
    private LinearLayout busyPanel;
    private TextView hintView;
    private TextView busyText;
    private TextView pathView;
    private TextView statusView;
    private ListView list;
    private final List<Row> rows = new ArrayList<>();
    private RowAdapter adapter;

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
    private LinearLayout writeBar;
    private static final int PICK_FILES = 41;
    private final ArrayDeque<FsEntry> dirStack = new ArrayDeque<>();
    private final ArrayDeque<String> pathStack = new ArrayDeque<>();
    private boolean showingVolumes;

    private static final class VolumeInfo {
        Volume volume;
        FsType type;
        String label = "";
        long total;
        long free;
        int letterIndex;

        /** The letter Windows would most likely give this partition: C, D, E... */
        String letter() {
            return String.valueOf((char) ('C' + letterIndex));
        }

        String title() {
            if (label == null || label.trim().isEmpty()) {
                return letter() + ":";
            }
            return letter() + ": " + label.trim();
        }
    }

    private static final class Row {
        String name;
        String meta;
        boolean dir;
        FsEntry entry;
        VolumeInfo volume;
    }

    private final BroadcastReceiver usbReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (ACTION_USB_PERMISSION.equals(action)) {
                cancelPermissionWatchdog();
                UsbDevice d = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                usbNote("permission answer granted=" + granted + " " + usbSummary(d == null ? pendingDevice : d));
                if (granted) {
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
                            + "اضغط «دوّر على الهارد» وجرب تاني، ولو مفيش نافذة بتظهر خالص "
                            + "افصل الكابل ووصّله تاني.\n\n" + diagnostic);
                }
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                UsbDevice d = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
                if (d == null || !UsbMassStorage.isMassStorage(d)) {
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
                disconnect("الهارد اتفصل");
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        usb = (UsbManager) getSystemService(Context.USB_SERVICE);
        io = Executors.newSingleThreadExecutor();
        buildUi();
        registerReceivers();
        if (getIntent() != null && UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(getIntent().getAction())) {
            UsbDevice d = getIntent().getParcelableExtra(UsbManager.EXTRA_DEVICE);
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

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent != null && UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(intent.getAction())) {
            UsbDevice d = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (d != null && UsbMassStorage.isMassStorage(d)) {
                if (usb.hasPermission(d)) {
                    connect(d);
                } else {
                    requestPermission(d);
                }
            }
        }
    }

    private void registerReceivers() {
        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_USB_PERMISSION);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(usbReceiver, filter);
        }
    }

    @Override
    protected void onDestroy() {
        try {
            unregisterReceiver(usbReceiver);
        } catch (RuntimeException ignored) {
            // never registered
        }
        io.shutdownNow();
        closeDrive();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- ui

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(BG);

        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        root.addView(column, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(18), dp(14), dp(18), dp(10));
        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.logo);
        header.addView(mark, new LinearLayout.LayoutParams(dp(34), dp(34)));
        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setPadding(dp(12), 0, 0, 0);
        TextView title = new TextView(this);
        title.setText("Soul Read");
        title.setTextColor(TEXT);
        title.setTextSize(19);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        TextView subtitle = new TextView(this);
        subtitle.setText("قارئ الهارد الخارجي");
        subtitle.setTextColor(MUTED);
        subtitle.setTextSize(12);
        titles.addView(title);
        titles.addView(subtitle);
        header.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView about = new TextView(this);
        about.setText("عن التطبيق");
        about.setTextColor(MUTED);
        about.setTextSize(12);
        about.setPadding(dp(10), dp(8), 0, dp(8));
        about.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showAbout();
            }
        });
        header.addView(about);
        column.addView(header);

        idlePanel = new LinearLayout(this);
        idlePanel.setOrientation(LinearLayout.VERTICAL);
        idlePanel.setGravity(Gravity.CENTER);
        idlePanel.setPadding(dp(28), dp(10), dp(28), dp(24));
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.logo);
        idlePanel.addView(logo, new LinearLayout.LayoutParams(dp(132), dp(132)));
        TextView name = new TextView(this);
        name.setText("Soul Read");
        name.setTextColor(TEXT);
        name.setTextSize(26);
        name.setGravity(Gravity.CENTER);
        name.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        idlePanel.addView(name, spaced(0, dp(6)));
        TextView credit = new TextView(this);
        credit.setText("AHMED ADEL / Soul Technologies");
        credit.setTextColor(GOLD);
        credit.setTextSize(11);
        credit.setGravity(Gravity.CENTER);
        credit.setLetterSpacing(0.12f);
        idlePanel.addView(credit, spaced(0, dp(18)));
        hintView = new TextView(this);
        hintView.setTextColor(MUTED);
        hintView.setTextSize(14);
        hintView.setGravity(Gravity.CENTER);
        hintView.setLineSpacing(dp(4), 1f);
        hintView.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                android.content.ClipboardManager clip =
                        (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (clip != null) {
                    clip.setPrimaryClip(ClipData.newPlainText("Soul Read", hintView.getText()));
                    toast("اتنسخ. ابعتهولنا في الرسالة.");
                }
                return true;
            }
        });
        idlePanel.addView(hintView, spaced(0, dp(10)));
        Button scan = new Button(this);
        scan.setText("دوّر على الهارد / اطلب الإذن");
        scan.setAllCaps(false);
        scan.setTextColor(BG);
        scan.setBackgroundResource(R.drawable.button_gold);
        scan.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                scan();
            }
        });
        LinearLayout.LayoutParams scanParams = new LinearLayout.LayoutParams(dp(190), dp(46));
        scanParams.topMargin = dp(22);
        idlePanel.addView(scan, scanParams);
        column.addView(idlePanel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        listPanel = new LinearLayout(this);
        listPanel.setOrientation(LinearLayout.VERTICAL);
        listPanel.setVisibility(View.GONE);
        pathView = new TextView(this);
        pathView.setTextColor(GOLD);
        pathView.setTextSize(12);
        pathView.setPadding(dp(18), dp(4), dp(18), dp(6));
        pathView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!dirStack.isEmpty()) {
                    dirStack.pop();
                    pathStack.pop();
                    loadDir(dirStack.peek());
                }
            }
        });
        listPanel.addView(pathView);

        writeBar = new LinearLayout(this);
        writeBar.setOrientation(LinearLayout.HORIZONTAL);
        writeBar.setPadding(dp(16), 0, dp(16), dp(8));
        writeBar.setVisibility(View.GONE);
        Button upload = smallButton("رفع من الموبايل", true);
        upload.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pickFiles();
            }
        });
        Button folder = smallButton("فولدر جديد", false);
        folder.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                askNewFolder();
            }
        });
        LinearLayout.LayoutParams up = new LinearLayout.LayoutParams(0, dp(38), 1f);
        up.rightMargin = dp(8);
        writeBar.addView(upload, up);
        writeBar.addView(folder, new LinearLayout.LayoutParams(0, dp(38), 1f));
        listPanel.addView(writeBar);
        list = new ListView(this);
        list.setDivider(null);
        list.setDividerHeight(0);
        list.setBackgroundColor(BG);
        adapter = new RowAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(android.widget.AdapterView<?> parent, View view, int position, long id) {
                onRow(rows.get(position));
            }
        });
        list.setOnItemLongClickListener(new android.widget.AdapterView.OnItemLongClickListener() {
            @Override
            public boolean onItemLongClick(android.widget.AdapterView<?> parent, View view, int position, long id) {
                Row r = rows.get(position);
                if (r.entry != null) {
                    askEntryMenu(r.entry);
                    return true;
                }
                return false;
            }
        });
        listPanel.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        statusView = new TextView(this);
        statusView.setTextColor(MUTED);
        statusView.setTextSize(11);
        statusView.setPadding(dp(18), dp(8), dp(18), dp(14));
        listPanel.addView(statusView);
        column.addView(listPanel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        busyPanel = new LinearLayout(this);
        busyPanel.setOrientation(LinearLayout.VERTICAL);
        busyPanel.setGravity(Gravity.CENTER);
        busyPanel.setBackgroundColor(0xE6000000);
        busyPanel.setVisibility(View.GONE);
        ProgressBar bar = new ProgressBar(this);
        busyPanel.addView(bar, new LinearLayout.LayoutParams(dp(46), dp(46)));
        busyText = new TextView(this);
        busyText.setTextColor(TEXT);
        busyText.setTextSize(14);
        busyText.setGravity(Gravity.CENTER);
        busyText.setPadding(0, dp(14), 0, 0);
        busyPanel.addView(busyText);
        root.addView(busyPanel, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(root);
    }

    private Button smallButton(String text, boolean primary) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(12);
        b.setTextColor(primary ? BG : TEXT);
        if (primary) {
            b.setBackgroundResource(R.drawable.button_gold);
        } else {
            b.setBackgroundResource(R.drawable.row_bg);
        }
        return b;
    }

    private LinearLayout.LayoutParams spaced(int w, int topMargin) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                w == 0 ? ViewGroup.LayoutParams.WRAP_CONTENT : w, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = topMargin;
        p.gravity = Gravity.CENTER_HORIZONTAL;
        return p;
    }

    private void showAbout() {
        String text = "Soul Read 2.0.0\n"
                + "AHMED ADEL / Soul Technologies\n\n"
                + "بيقرا الهارد الخارجي على الموبايل من غير روت: NTFS و exFAT و FAT32.\n"
                + "بيشغّل الأغاني والفيديو من الهارد نفسه، وبيعرض الصور، و بيفتح المستندات.\n"
                + "بينسخ من الهارد للموبايل، وبيرفع من الموبايل للهارد على exFAT و FAT32، "
                + "وبيعمل فولدرات وبيمسح.\n\n"
                + "الحدود المعروفة:\n"
                + "• NTFS قراية بس. الكتابة عليه مش متاحة في النسخة دي.\n"
                + "• الكتابة على exFAT و FAT32 بس.\n"
                + "• لو الكابل اتشال في نص الكتابة ممكن يحصل تلف في الملفات.\n"
                + "• لو تطبيق تاني فاتح نفس الهارد في نفس الوقت، ممكن يحصل تعارض.\n\n"
                + "USB Mass Storage و SCSI: مكتوبين من الصفر على Android USB Host API.\n"
                + "قارئ NTFS و exFAT و FAT32: مكتوبين من الصفر في التطبيق، من غير مكتبات خارجية.\n"
                + "مفيش أي كود من مشروع تاني جوه التطبيق.\n\n"
                + "شكر وتقدير للمراجع المفتوحة اللي استندت عليها:\n"
                + "• libaums (Apache-2.0) - تصميم طبقة USB Mass Storage\n"
                + "• OTGMaster (GPL-3.0) - مرجع لطريقة قراية الهارد من غير روت\n"
                + "• Microsoft NTFS / exFAT / FAT specification - توثيق صيغ الملفات\n"
                + "• Android USB Host API - منصة الاتصال بالهارد"
                + (diagnostic.length() == 0 ? "" : "\n\nسجل USB:\n" + diagnostic);
        new AlertDialog.Builder(this)
                .setTitle("عن التطبيق")
                .setMessage(text)
                .setPositiveButton("تمام", null)
                .show();
    }

    private void showIdle(String message) {
        idlePanel.setVisibility(View.VISIBLE);
        listPanel.setVisibility(View.GONE);
        busyPanel.setVisibility(View.GONE);
        hintView.setText(message != null ? message
                : "وصّل الهارد بكابل OTG، وشغّل USB OTG من إعدادات الموبايل لو مش شايفه.\nالكتابة على exFAT و FAT32. NTFS قراية بس.");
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
    }

    private void showVolumes() {
        showingVolumes = true;
        busyPanel.setVisibility(View.GONE);
        idlePanel.setVisibility(View.GONE);
        listPanel.setVisibility(View.VISIBLE);
        rows.clear();
        for (VolumeInfo v : volumes) {
            Row r = new Row();
            r.name = v.title();
            r.meta = FsDetector.name(v.type) + " • " + Fmt.size(v.total)
                    + (v.free > 0 ? " • " + Fmt.size(v.free) + " فاضي" : "");
            r.dir = true;
            r.volume = v;
            rows.add(r);
        }
        adapter.notifyDataSetChanged();
        pathView.setText("اختار التقسيمة");
        statusView.setText(volumes.size() + " تقسيمة");
    }

    private void showBrowser() {
        showingVolumes = false;
        busyPanel.setVisibility(View.GONE);
        idlePanel.setVisibility(View.GONE);
        listPanel.setVisibility(View.VISIBLE);
        updatePath();
    }

    private void updatePath() {
        StringBuilder sb = new StringBuilder();
        for (java.util.Iterator<String> it = pathStack.descendingIterator(); it.hasNext(); ) {
            sb.append('/').append(it.next());
        }
        if (sb.length() == 0) {
            sb.append('/');
        }
        pathView.setText((currentVolume == null ? "" : currentVolume.title() + "  ") + sb);
        if (writeBar != null) {
            writeBar.setVisibility(writer != null && !showingVolumes ? View.VISIBLE : View.GONE);
        }
        if (currentVolume != null) {
            String free = currentVolume.free > 0 ? Fmt.size(currentVolume.free) + " فاضي من " : "";
            statusView.setText(FsDetector.name(currentVolume.type) + " • " + free
                    + Fmt.size(currentVolume.total) + " • " + rows.size() + " عنصر"
                    + (writer != null ? " • بيكتب" : " • قراية بس"));
        }
    }

    // ---------------------------------------------------------------- usb

    private UsbDevice firstMassStorage() {
        Map<String, UsbDevice> devices = usb.getDeviceList();
        for (UsbDevice d : devices.values()) {
            if (UsbMassStorage.isMassStorage(d)) {
                return d;
            }
        }
        return null;
    }

    private void scanQuietly() {
        UsbDevice d = firstMassStorage();
        if (d == null) {
            return;
        }
        usbNote("found on open " + usbSummary(d));
        if (usb.hasPermission(d)) {
            connect(d);
        } else {
            // some ROMs never show the attach dialog; ask here so the app is not left guessing
            requestPermission(d);
        }
    }

    private void scan() {
        UsbDevice d = firstMassStorage();
        if (d == null) {
            showIdle("مفيش هارد موصول. وصّل الكابل وشغّل OTG وجرب تاني.");
            return;
        }
        if (!usb.hasPermission(d)) {
            requestPermission(d);
            return;
        }
        connect(d);
    }

    /** Records one line of USB history; the whole thing is shown when something fails. */
    private void usbNote(String line) {
        diagnostic.append(line).append('\n');
        if (diagnostic.length() > 4000) {
            diagnostic.delete(0, diagnostic.length() - 4000);
        }
    }

    private String usbSummary(UsbDevice d) {
        if (d == null) {
            return "device=none";
        }
        String product = d.getProductName();
        String manufacturer = d.getManufacturerName();
        return "vid=" + Integer.toHexString(d.getVendorId())
                + " pid=" + Integer.toHexString(d.getProductId())
                + " class=" + d.getDeviceClass()
                + " ifaces=" + d.getInterfaceCount()
                + " perm=" + usb.hasPermission(d)
                + " name=" + (product == null ? "?" : product.replace(' ', '_'))
                + " by=" + (manufacturer == null ? "?" : manufacturer.replace(' ', '_'));
    }

    private void armPermissionWatchdog(final UsbDevice d) {
        cancelPermissionWatchdog();
        permissionWatchdog = new Runnable() {
            @Override
            public void run() {
                if (d == null) {
                    return;
                }
                if (usb.hasPermission(d)) {
                    usbNote("watchdog: permission appeared late");
                    connect(d);
                    return;
                }
                usbNote("watchdog: no answer from the system after 9s " + usbSummary(d));
                showIdle(permissionHelp());
            }
        };
        main.postDelayed(permissionWatchdog, 9000);
    }

    private void cancelPermissionWatchdog() {
        if (permissionWatchdog != null) {
            main.removeCallbacks(permissionWatchdog);
            permissionWatchdog = null;
        }
    }

    private String permissionHelp() {
        return "الأندرويد مسك إذن الهارد من غير ما يسألك، أو رفضه من غير ما تقول.\n"
                + "جرب بالترتيب: افصل الكابل ووصّله تاني، وبعدها اضغط «دوّر على الهارد»؛ "
                + "ولو لسه، اقفل التطبيقات اللي بتقرا من الهارد (زي Files) وجرب تاني.\n\n"
                + "ابعتلنا السطور دي لو المشكلة فضلت:\n" + diagnostic;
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
                // some ROMs grant on the spot without showing anything
                usbNote("granted without a dialog");
                connect(d);
                return;
            }
            showIdle("مستني إذن الـ USB من الأندرويد…");
            armPermissionWatchdog(d);
        } catch (RuntimeException e) {
            usbNote("requestPermission threw " + e);
            showError("مش قادر أطلب إذن USB", e.getMessage() + "\n\n" + diagnostic);
        }
    }

    private void disconnect(String why) {
        closeDrive();
        showIdle(why);
    }

    private void closeDrive() {
        stopPlayer();
        if (storage != null) {
            try {
                storage.close();
            } catch (RuntimeException ignored) {
                // already gone
            }
        }
        storage = null;
        blockDevice = null;
        fs = null;
        currentVolume = null;
        volumes.clear();
        dirStack.clear();
        pathStack.clear();
        rows.clear();
        if (adapter != null) {
            adapter.notifyDataSetChanged();
        }
    }

    private void connect(final UsbDevice d) {
        if (d == null) {
            showIdle("مفيش هارد موصول.");
            return;
        }
        if (!usb.hasPermission(d)) {
            usbNote("connect without permission, asking instead " + usbSummary(d));
            requestPermission(d);
            return;
        }
        cancelPermissionWatchdog();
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
                        if (t == FsType.UNKNOWN || t == FsType.EMPTY) {
                            continue;
                        }
                        VolumeInfo info = new VolumeInfo();
                        info.volume = v;
                        info.type = t;
                        info.total = v.blockCount * bd.blockSize();
                        info.free = -1;
                        try {
                            Fs probe = FsDetector.open(v.open(bd));
                            info.label = probe.label();
                            if (probe.totalBytes() > 0) {
                                info.total = probe.totalBytes();
                            }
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
                            storage = s;
                            blockDevice = bd;
                            volumes.clear();
                            volumes.addAll(found);
                            if (found.isEmpty()) {
                                showError("الهارد اتقرا، بس مفيش تقسيمة أعرفها",
                                        "الصيغ المدعومة: NTFS و exFAT و FAT32. لو الهارد عليه صيغة تانية زي ext4 أو مشفّر، التطبيق مش هيفتحه.");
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
                            usbNote("read failed: " + e.getMessage());
                            showError("مش قادر أقرا الهارد", explain(e) + "\n\n" + diagnostic);
                        }
                    });
                }
            }
        });
    }

    private void closeDriveOnWorker() {
        if (storage != null) {
            try {
                storage.close();
            } catch (RuntimeException ignored) {
                // already gone
            }
            storage = null;
        }
    }

    private String explain(IOException e) {
        String m = e.getMessage();
        if (m == null) {
            return "خطأ غير معروف";
        }
        if (m.contains("claim")) {
            return "جهاز تاني ماسك الهارد. اقفل أي تطبيق بيقرا منه وجرب تاني.";
        }
        if (m.contains("never became ready")) {
            return "الهارد مش بيستجيب. اتأكد إن الكهرباء واصلة ليه (لو ليه فيشة) وجرب كابل تاني.";
        }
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
                                writeNote = "الصيغة دي قراية بس في النسخة الحالية.";
                            }
                            currentVolume = info;
                            dirStack.clear();
                            pathStack.clear();
                            showBrowser();
                            loadDir(null);
                        }
                    });
                } catch (final IOException e) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            showError("مش قادر أفتح الملفات", explain(e));
                        }
                    });
                }
            }
        });
    }

    private void loadDir(final FsEntry dir) {
        if (fs == null) {
            return;
        }
        showBusy(dir == null ? "بقرا الملفات…" : "بقرا " + dir.name + "…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final List<FsEntry> entries = fs.list(dir);
                    Collections.sort(entries, new Comparator<FsEntry>() {
                        @Override
                        public int compare(FsEntry a, FsEntry b) {
                            if (a.directory != b.directory) {
                                return a.directory ? -1 : 1;
                            }
                            return a.name.compareToIgnoreCase(b.name);
                        }
                    });
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            rows.clear();
                            for (FsEntry e : entries) {
                                Row r = new Row();
                                r.name = e.name;
                                r.dir = e.directory;
                                r.entry = e;
                                r.meta = e.directory ? "فولدر" : Fmt.size(e.size)
                                        + (e.modifiedMillis > 0 ? " • " + Fmt.date(e.modifiedMillis) : "");
                                rows.add(r);
                            }
                            busyPanel.setVisibility(View.GONE);
                            idlePanel.setVisibility(View.GONE);
                            listPanel.setVisibility(View.VISIBLE);
                            adapter.notifyDataSetChanged();
                            updatePath();
                        }
                    });
                } catch (final IOException e) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            busyPanel.setVisibility(View.GONE);
                            showBrowser();
                            toast("مش قادر أقرا الفولدر: " + explain(e));
                        }
                    });
                }
            }
        });
    }

    private void onRow(Row r) {
        if (r.volume != null) {
            openVolume(r.volume);
            return;
        }
        if (r.entry == null) {
            return;
        }
        if (r.entry.directory) {
            dirStack.push(r.entry);
            pathStack.push(r.entry.name);
            loadDir(r.entry);
        } else {
            askFile(r.entry);
        }
    }

    private void askFile(final FsEntry entry) {
        String[] options = {"نسخ للموبايل", "فتح", "إلغاء"};
        new AlertDialog.Builder(this)
                .setTitle(entry.name)
                .setItems(options, new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        if (which == 0) {
                            askCopy(entry, false);
                        } else if (which == 1) {
                            openEntry(entry);
                        }
                    }
                })
                .show();
    }

    private void openEntry(final FsEntry entry) {
        String kind = Fmt.kindOf(entry.name);
        if (kind.equals("audio") || kind.equals("video")) {
            playFromDrive(entry, kind.equals("video"));
        } else if (kind.equals("image")) {
            showImageFromDrive(entry);
        } else {
            openWithOneCopy(entry);
        }
    }

    private android.media.MediaPlayer player;
    private AlertDialog playerDialog;

    /** Plays a song or a video from the drive without copying it: the player seeks the drive. */
    private void playFromDrive(final FsEntry entry, final boolean video) {
        stopPlayer();
        showBusy(video ? "بجهز الفيديو…" : "بجهز الأغنية…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final com.soultechnologies.soulread.core.RandomAccess source = fs.randomAccess(entry);
                    final android.media.MediaPlayer mp = new android.media.MediaPlayer();
                    mp.setDataSource(new DriveMediaSource(source));
                    mp.prepare();
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            busyPanel.setVisibility(View.GONE);
                            showBrowser();
                            showPlayer(mp, entry, video);
                        }
                    });
                } catch (final Exception e) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            busyPanel.setVisibility(View.GONE);
                            showBrowser();
                            toast("مش قادر أشغّل " + entry.name + ": " + e.getMessage());
                        }
                    });
                }
            }
        });
    }

    private void showPlayer(final android.media.MediaPlayer mp, final FsEntry entry, boolean video) {
        player = mp;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(10), dp(16), dp(6));
        TextView title = new TextView(this);
        title.setText(entry.name);
        title.setTextColor(TEXT);
        title.setTextSize(14);
        box.addView(title);
        if (video) {
            android.view.SurfaceView surface = new android.view.SurfaceView(this);
            box.addView(surface, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(220)));
            mp.setSurface(surface.getHolder().getSurface());
        }
        final android.widget.SeekBar bar = new android.widget.SeekBar(this);
        bar.setMax(mp.getDuration());
        bar.setProgress(0);
        box.addView(bar, spaced(0, dp(10)));
        final TextView position = new TextView(this);
        position.setTextColor(MUTED);
        position.setTextSize(12);
        box.addView(position);
        final Handler ticker = main;
        final Runnable[] updater = new Runnable[1];
        updater[0] = new Runnable() {
            @Override
            public void run() {
                if (player == null) {
                    return;
                }
                try {
                    bar.setProgress(player.getCurrentPosition());
                    position.setText(Fmt.size(player.getCurrentPosition()) + " / " + Fmt.size(player.getDuration()));
                } catch (RuntimeException ignored) {
                    return;
                }
                ticker.postDelayed(updater[0], 500);
            }
        };
        bar.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(android.widget.SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) {
                    player.seekTo(progress);
                }
            }

            @Override
            public void onStartTrackingTouch(android.widget.SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(android.widget.SeekBar seekBar) {
            }
        });
        playerDialog = new AlertDialog.Builder(this)
                .setView(box)
                .setPositiveButton("وقف", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        stopPlayer();
                    }
                })
                .setOnCancelListener(new android.content.DialogInterface.OnCancelListener() {
                    @Override
                    public void onCancel(android.content.DialogInterface dialog) {
                        stopPlayer();
                    }
                })
                .create();
        playerDialog.show();
        mp.start();
        updater[0].run();
    }

    private void stopPlayer() {
        if (player != null) {
            try {
                player.stop();
            } catch (RuntimeException ignored) {
                // already stopped
            }
            try {
                player.release();
            } catch (RuntimeException ignored) {
                // already released
            }
            player = null;
        }
        if (playerDialog != null) {
            try {
                playerDialog.dismiss();
            } catch (RuntimeException ignored) {
                // already gone
            }
            playerDialog = null;
        }
    }

    /** Shows a photo from the drive: decoded in the app, never copied. */
    private void showImageFromDrive(final FsEntry entry) {
        showBusy("بجهز الصورة…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                android.graphics.Bitmap bitmap = null;
                try {
                    android.graphics.BitmapFactory.Options bounds = new android.graphics.BitmapFactory.Options();
                    bounds.inJustDecodeBounds = true;
                    android.graphics.BitmapFactory.decodeStream(fs.open(entry), null, bounds);
                    int sample = 1;
                    while (bounds.outWidth / (sample * 2) > 2048 && bounds.outHeight / (sample * 2) > 2048) {
                        sample *= 2;
                    }
                    android.graphics.BitmapFactory.Options options = new android.graphics.BitmapFactory.Options();
                    options.inSampleSize = sample;
                    bitmap = android.graphics.BitmapFactory.decodeStream(fs.open(entry), null, options);
                } catch (Exception ignored) {
                    bitmap = null;
                } finally {
                    // the stream reads through the drive, so it is closed by the reader itself
                }
                final android.graphics.Bitmap shown = bitmap;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        busyPanel.setVisibility(View.GONE);
                        showBrowser();
                        if (shown == null) {
                            toast("مش قادر أفتح الصورة");
                            return;
                        }
                        ImageView view = new ImageView(MainActivity.this);
                        view.setImageBitmap(shown);
                        view.setAdjustViewBounds(true);
                        view.setPadding(dp(8), dp(8), dp(8), dp(8));
                        new AlertDialog.Builder(MainActivity.this)
                                .setTitle(entry.name)
                                .setView(view)
                                .setPositiveButton("تمام", null)
                                .show();
                    }
                });
            }
        });
    }

    /** For a document: one copy in the app's cache, opened by whichever app handles it. */
    private void openWithOneCopy(final FsEntry entry) {
        showBusy("بجهز الملف…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    File cache = getCacheDir();
                    File[] old = cache.listFiles();
                    if (old != null) {
                        for (File f : old) {
                            //noinspection ResultOfMethodCallIgnored
                            f.delete();
                        }
                    }
                    File target = new File(cache, entry.name.replace('/', '_'));
                    java.io.InputStream in = fs.open(entry);
                    java.io.OutputStream out = new java.io.FileOutputStream(target);
                    try {
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                        }
                    } finally {
                        try {
                            in.close();
                        } catch (Exception ignored) {
                            // done reading
                        }
                        out.close();
                    }
                    final Uri uri = CacheFiles.uriFor(MainActivity.this, target);
                    main.post(new Runnable() {
                        @Override
                        public void run() {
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
                            busyPanel.setVisibility(View.GONE);
                            showBrowser();
                            toast("مش قادر أجهز الملف: " + explain(e));
                        }
                    });
                }
            }
        });
    }

    private void askCopy(final FsEntry entry, final boolean openAfter) {
        String where = "Download/SoulRead/" + volumeName() + currentPath();
        new AlertDialog.Builder(this)
                .setTitle(openAfter ? "فتح الملف" : "نسخ للموبايل")
                .setMessage("هينسخ " + entry.name + " إلى " + where)
                .setPositiveButton("ابدأ", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        if (openAfter) {
                            openEntry(entry);
                        } else {
                            startCopy(entry);
                        }
                    }
                })
                .setNegativeButton("إلغاء", null)
                .show();
    }

    private String volumeName() {
        if (currentVolume == null) {
            return "USB";
        }
        String label = currentVolume.label;
        if (label == null || label.trim().isEmpty()) {
            return "USB";
        }
        return label.trim().replace('/', '-');
    }

    private String currentPath() {
        StringBuilder sb = new StringBuilder();
        for (java.util.Iterator<String> it = pathStack.descendingIterator(); it.hasNext(); ) {
            sb.append(it.next()).append('/');
        }
        return sb.toString();
    }

    private void startCopy(final FsEntry entry) {
        final ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        final TextView label = new TextView(this);
        label.setTextColor(TEXT);
        label.setTextSize(13);
        label.setPadding(dp(20), dp(8), dp(20), dp(4));
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(8), dp(8), dp(8), 0);
        box.addView(label);
        box.addView(bar);
        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("بنقل الملفات…")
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
                label.setText("بوقف…");
            }
        });
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    CopyTask.Result result = CopyTask.copy(getContentResolver(), fs, entry, volumeName(),
                            currentPath(), new CopyTask.Listener() {
                                @Override
                                public void onProgress(final int done, final int total, final String current,
                                                        final long bytesDone, final long bytesTotal) {
                                    main.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            label.setText(done + "/" + total + " • " + current);
                                            if (bytesTotal > 0) {
                                                bar.setProgress((int) (1000L * bytesDone / bytesTotal));
                                            }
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
                            dialog.dismiss();
                            toast("تم نسخ " + result.files + " ملف إلى " + result.where);
                        }
                    });
                } catch (final IOException e) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            dialog.dismiss();
                            toast(cancelled[0] ? "اتلغى النسخ" : "النسخ وقف: " + explain(e));
                        }
                    });
                }
            }
        });
    }

    private void openFile(final FsEntry entry) {
        showBusy("بجهز الملف…");
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final Uri uri = CopyTask.copyOne(getContentResolver(), fs, entry, volumeName(), currentPath());
                    main.post(new Runnable() {
                        @Override
                        public void run() {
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
                            busyPanel.setVisibility(View.GONE);
                            showBrowser();
                            toast("مش قادر أجهز الملف: " + explain(e));
                        }
                    });
                }
            }
        });
    }

    // ---------------------------------------------------------------- writing to the drive

    private void askEntryMenu(final FsEntry entry) {
        final ArrayList<String> options = new ArrayList<>();
        options.add("نسخ للموبايل");
        if (!entry.directory) {
            options.add("فتح");
        }
        if (writer != null) {
            options.add("حذف من الهارد");
        }
        options.add("إلغاء");
        final String[] items = options.toArray(new String[0]);
        new AlertDialog.Builder(this)
                .setTitle(entry.name)
                .setItems(items, new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        String picked = items[which];
                        if (picked.equals("نسخ للموبايل")) {
                            askCopy(entry, false);
                        } else if (picked.equals("فتح")) {
                            askCopy(entry, true);
                        } else if (picked.equals("حذف من الهارد")) {
                            askDelete(entry);
                        }
                    }
                })
                .show();
    }

    private void askDelete(final FsEntry entry) {
        if (writer == null) {
            return;
        }
        String warning = entry.directory
                ? "هيتشال الفولدر وكل اللي جواه من الهارد نهائي. مفيش رجوع."
                : "هيتشال " + entry.name + " من الهارد نهائي. مفيش رجوع.";
        String mount = mountWarning();
        new AlertDialog.Builder(this)
                .setTitle("حذف من الهارد")
                .setMessage(warning + (mount == null ? "" : "\n\n" + mount))
                .setPositiveButton("احذف", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        runWrite("بحذف…", new WriteJob() {
                            @Override
                            public String run() throws IOException {
                                deleteTree(dirStack.peek(), entry);
                                return "اتحذف " + entry.name;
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
        if (writer == null) {
            return;
        }
        final EditText input = new EditText(this);
        input.setHint("اسم الفولدر");
        input.setTextColor(TEXT);
        input.setHintTextColor(MUTED);
        input.setSingleLine(true);
        int pad = dp(18);
        input.setPadding(pad, dp(6), pad, dp(6));
        new AlertDialog.Builder(this)
                .setTitle("فولدر جديد على الهارد")
                .setView(input)
                .setPositiveButton("اعمل", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface dialog, int which) {
                        final String name = input.getText().toString().trim();
                        if (!validName(name)) {
                            toast("الاسم مش صالح. بلاش الرموز / \\ : * ? \" < > | وخليه أقصر من ٢٠٠ حرف.");
                            return;
                        }
                        runWrite("بعمل الفولدر…", new WriteJob() {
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

    private boolean validName(String name) {
        if (name.isEmpty() || name.length() > 200 || name.equals(".") || name.equals("..")) {
            return false;
        }
        return name.indexOf('/') < 0 && name.indexOf('\\') < 0 && name.indexOf(':') < 0
                && name.indexOf('*') < 0 && name.indexOf('?') < 0 && name.indexOf('"') < 0
                && name.indexOf('<') < 0 && name.indexOf('>') < 0 && name.indexOf('|') < 0;
    }

    private void pickFiles() {
        if (writer == null) {
            return;
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(intent, PICK_FILES);
        } catch (RuntimeException e) {
            toast("مفيش تطبيق على الموبايل يختار منه ملفات");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != PICK_FILES || resultCode != RESULT_OK || data == null) {
            return;
        }
        final ArrayList<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri uri = clip.getItemAt(i).getUri();
                if (uri != null) {
                    uris.add(uri);
                }
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (uris.isEmpty()) {
            return;
        }
        startUpload(uris);
    }

    private interface WriteJob {
        String run() throws IOException;
    }

    /** Runs a write on the io thread, pushes the drive cache out, then shows the folder again. */
    private void runWrite(final String busy, final WriteJob job) {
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
                            showBrowser();
                            loadDir(dirStack.peek());
                            toast(message);
                        }
                    });
                } catch (final IOException e) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            showBrowser();
                            showError("الكتابة وقفت", explain(e));
                        }
                    });
                }
            }
        });
    }

    private void startUpload(final ArrayList<Uri> uris) {
        final ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        final TextView label = new TextView(this);
        label.setTextColor(TEXT);
        label.setTextSize(13);
        label.setPadding(dp(20), dp(8), dp(20), dp(4));
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(8), dp(8), dp(8), 0);
        box.addView(label);
        box.addView(bar);
        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("برفع على الهارد…")
                .setView(box)
                .setCancelable(false)
                .create();
        dialog.show();
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    final UploadTask.Result result = UploadTask.upload(getContentResolver(), writer,
                            dirStack.peek(), uris, getCacheDir(), new UploadTask.Listener() {
                                @Override
                                public void onProgress(int done, int total, String name,
                                                        long bytesDone, long bytesTotal) {
                                    final String text = (done + 1) + "/" + total + " • " + name
                                            + (bytesTotal > 0 ? " • " + Fmt.size(bytesDone) : "");
                                    final int progress = bytesTotal > 0
                                            ? (int) (1000L * bytesDone / bytesTotal) : 0;
                                    main.post(new Runnable() {
                                        @Override
                                        public void run() {
                                            label.setText(text);
                                            bar.setProgress(progress);
                                        }
                                    });
                                }

                                @Override
                                public boolean isCancelled() {
                                    return false;
                                }
                            });
                    flushDrive();
                    refreshFree();
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            dialog.dismiss();
                            showBrowser();
                            loadDir(dirStack.peek());
                            toast("اترفع " + result.files + " ملف (" + Fmt.size(result.bytes) + ")");
                        }
                    });
                } catch (final IOException e) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            dialog.dismiss();
                            showBrowser();
                            loadDir(dirStack.peek());
                            toast("الرفع وقف: " + explain(e));
                        }
                    });
                }
            }
        });
    }

    private void flushDrive() {
        try {
            if (blockDevice != null) {
                blockDevice.flush();
            }
        } catch (IOException ignored) {
            // the next write will report the trouble
        } catch (RuntimeException ignored) {
            // the drive was pulled
        }
    }

    private void refreshFree() {
        if (currentVolume == null || writer == null) {
            return;
        }
        try {
            currentVolume.free = writer.freeBytes();
        } catch (RuntimeException ignored) {
            // the status line keeps the last number
        }
    }

    /** Android sometimes mounts an OTG drive itself; two writers on one filesystem corrupt it. */
    private String mountWarning() {
        try {
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.FileReader("/proc/mounts"));
            try {
                String line;
                while ((line = r.readLine()) != null) {
                    String[] parts = line.split(" ");
                    if (parts.length < 3) {
                        continue;
                    }
                    String where = parts[1];
                    String type = parts[2];
                    boolean ours = type.equals("vfat") || type.equals("exfat") || type.equals("texfat")
                            || type.equals("ntfs") || type.equals("fuseblk") || type.equals("fuse");
                    boolean usb = where.startsWith("/mnt/media_rw") || where.startsWith("/storage/")
                            || where.startsWith("/mnt/usb");
                    if (ours && usb && !where.contains(getPackageName())) {
                        return "خد بالك: الموبايل شكله فاتح الهارد من ناحية تانية (" + where
                                + "). اقفل أي تطبيق بيقرا منه الأول، وإلا ممكن يحصل تعارض.";
                    }
                }
            } finally {
                r.close();
            }
        } catch (Exception ignored) {
            // no /proc/mounts to read: nothing to warn about
        }
        return null;
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    @Override
    public void onBackPressed() {
        if (!dirStack.isEmpty()) {
            dirStack.pop();
            pathStack.pop();
            loadDir(dirStack.peek());
            return;
        }
        if (volumes.size() > 1 && !showingVolumes) {
            showVolumes();
            return;
        }
        if (storage != null) {
            disconnect("قفلت الهارد");
            return;
        }
        super.onBackPressed();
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
            LinearLayout row;
            if (convertView instanceof LinearLayout) {
                row = (LinearLayout) convertView;
            } else {
                row = new LinearLayout(MainActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(18), dp(10), dp(18), dp(10));
                row.setBackgroundResource(R.drawable.row_bg);
            }
            Row item = rows.get(position);
            row.removeAllViews();
            ImageView icon = new ImageView(MainActivity.this);
            int res = item.volume != null ? R.drawable.ic_drive
                    : item.dir ? R.drawable.ic_folder : R.drawable.ic_file;
            icon.setImageResource(res);
            row.addView(icon, new LinearLayout.LayoutParams(dp(26), dp(26)));
            LinearLayout column = new LinearLayout(MainActivity.this);
            column.setOrientation(LinearLayout.VERTICAL);
            column.setPadding(dp(14), 0, 0, 0);
            TextView name = new TextView(MainActivity.this);
            name.setText(item.name);
            name.setTextColor(TEXT);
            name.setTextSize(15);
            name.setSingleLine(true);
            name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            TextView meta = new TextView(MainActivity.this);
            meta.setText(item.meta);
            meta.setTextColor(MUTED);
            meta.setTextSize(11);
            column.addView(name);
            column.addView(meta);
            row.addView(column, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            return row;
        }
    }
}
