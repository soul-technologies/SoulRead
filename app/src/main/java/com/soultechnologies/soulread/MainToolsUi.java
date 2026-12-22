package com.soultechnologies.soulread;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.soultechnologies.soulread.core.Fs;
import com.soultechnologies.soulread.core.FsEntry;

import java.util.List;
import java.util.Locale;

/** Secondary dialogs for Soul Read: Drive Info, Logs, Settings, Share Diagnostics, Format confirmation. */
final class MainToolsUi {
    interface FormatCallback {
        void onConfirm(boolean exFat, String label);
    }

    interface SettingsChanged {
        void onChanged();
    }

    interface ItemPicked {
        void onPick(int index);
    }

    private MainToolsUi() {
    }

    private static int dp(Context ctx, float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                ctx.getResources().getDisplayMetrics());
    }

    static AlertDialog.Builder dialogBuilder(Activity act, AppColors colors) {
        int theme = colors != null && colors.light
                ? android.R.style.Theme_Material_Light_Dialog_Alert
                : android.R.style.Theme_Material_Dialog_Alert;
        return new AlertDialog.Builder(act, theme);
    }

    static void shareText(Activity act, String subject, String text) {
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_SUBJECT, subject);
        send.putExtra(Intent.EXTRA_TEXT, text);
        try {
            act.startActivity(Intent.createChooser(send, "مشاركة السجل"));
        } catch (RuntimeException e) {
            ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText(subject, text));
                Toast.makeText(act, "اتنسخ السجل للحافظة", Toast.LENGTH_LONG).show();
            }
        }
    }

    static void showDriveInfo(Activity act, AppColors colors, String usbLine,
                              String scheme, String fsType, String label,
                              Fs fs, long total, long free, boolean canWrite,
                              String writeNote, boolean safetyLock) {
        showDriveInfo(act, colors, usbLine, scheme, fsType, label, fs, total, free,
                canWrite, writeNote, safetyLock, null);
    }

    /** @param onRestore when not null, the dialog offers to take the last change back out */
    static void showDriveInfo(Activity act, AppColors colors, String usbLine,
                              String scheme, String fsType, String label,
                              Fs fs, long total, long free, boolean canWrite,
                              String writeNote, boolean safetyLock,
                              final Runnable onRestore) {
        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        box.setPadding(dp(act, 18), dp(act, 12), dp(act, 18), dp(act, 8));

        long used = (free >= 0 && total > 0 && free <= total) ? (total - free) : -1;
        if (used >= 0 && total > 0) {
            ProgressBar pb = new ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal);
            pb.setMax(1000);
            pb.setProgress((int) ((used * 1000L) / total));
            box.addView(pb, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(act, 12)));
            TextView pct = new TextView(act);
            int p = (int) ((used * 100L) / total);
            pct.setText("المستخدم: " + Fmt.size(used) + " (" + p + "%) • الفاضي: " + Fmt.size(free));
            pct.setTextColor(colors.gold);
            pct.setTextSize(12);
            pct.setPadding(0, dp(act, 6), 0, dp(act, 10));
            box.addView(pct);
        }

        StringBuilder sb = new StringBuilder();
        sb.append("• نظام الملفات: ").append(fsType).append('\n');
        sb.append("• الاسم (Label): ").append(label == null || label.isEmpty() ? "بدون اسم" : label).append('\n');
        sb.append("• نظام التقسيم: ").append(scheme == null ? "?" : scheme).append('\n');
        sb.append("• السعة الكلية: ").append(Fmt.size(total)).append('\n');
        sb.append("• المساحة الفاضية: ").append(free >= 0 ? Fmt.size(free) : "غير متاحة بدون فحص").append('\n');
        if (fs != null) {
            sb.append("• حجم القطاع (Sector): ").append(fs.sectorSize()).append(" B\n");
            if (fs.clusterSize() > 0) {
                sb.append("• حجم الكلاستر: ").append(Fmt.size(fs.clusterSize())).append('\n');
            }
        }
        sb.append("• وضع الوصول: ");
        if (safetyLock) {
            sb.append("قراءة فقط (قفل الحماية مفعّل)");
        } else if (canWrite) {
            sb.append("قراءة وكتابة");
        } else {
            sb.append("قراءة فقط").append(writeNote != null ? " — " + writeNote : "");
        }
        if ("NTFS".equalsIgnoreCase(fsType)) {
            sb.append("\n\nملاحظة أمان: NTFS متاح للقراءة فقط عمدًا لحماية بيانات الهارد من أي تلف.");
        }
        if (usbLine != null && !usbLine.isEmpty()) {
            sb.append("\n\nبيانات USB:\n").append(usbLine);
        }
        int bat = DriveTools.batteryPercent(act);
        long phoneFree = DriveTools.phoneFreeBytes(act);
        sb.append("\n\nالموبايل:\n");
        if (phoneFree >= 0) sb.append("• المساحة الفاضية بالموبايل: ").append(Fmt.size(phoneFree)).append('\n');
        if (bat >= 0) sb.append("• البطارية: ").append(bat).append('%');

        TextView tv = new TextView(act);
        tv.setText(sb.toString());
        tv.setTextColor(colors.text);
        tv.setTextSize(13);
        tv.setLineSpacing(dp(act, 3), 1f);
        ScrollView sv = new ScrollView(act);
        sv.addView(tv);
        box.addView(sv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        AlertDialog.Builder builder = dialogBuilder(act, colors)
                .setTitle("معلومات الهارد")
                .setView(box)
                .setPositiveButton("تمام", null);
        if (onRestore != null) {
            builder.setNeutralButton("استعادة آخر تغيير", new DialogInterface.OnClickListener() {
                @Override
                public void onClick(DialogInterface d, int which) {
                    onRestore.run();
                }
            });
        }
        builder.show();
    }

    static void showSettings(final Activity act, final AppPrefs prefs, final SettingsChanged cb) {
        final String[] items = {
                "وضع التعارض عند النسخ/الرفع: " + AppPrefs.conflictLabel(prefs.getConflictPolicy()),
                "التحقق SHA-256 بعد النسخ والرفع: " + (prefs.isVerifyChecksum() ? "مفعّل" : "موقف"),
                "قفل الحماية (قراءة فقط): " + (prefs.isReadOnlyLock() ? "مفعّل 🔒" : "موقف"),
                "المظهر: " + (prefs.isLightTheme() ? "فاتح" : "غامق"),
                "طريقة العرض: " + (prefs.isGridView() ? "شبكة (صور)" : "قائمة")
        };
        AppColors dlgColors = AppColors.of(prefs.isLightTheme());
        dialogBuilder(act, dlgColors)
                .setTitle("الإعدادات والأمان")
                .setItems(items, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        if (which == 0) {
                            String[] policies = {
                                    AppPrefs.conflictLabel(AppPrefs.CONFLICT_RENAME),
                                    AppPrefs.conflictLabel(AppPrefs.CONFLICT_SKIP),
                                    AppPrefs.conflictLabel(AppPrefs.CONFLICT_OVERWRITE)
                            };
                            dialogBuilder(act, dlgColors)
                                    .setTitle("لو الملف موجود بالفعل")
                                    .setSingleChoiceItems(policies, prefs.getConflictPolicy(),
                                            new DialogInterface.OnClickListener() {
                                                @Override
                                                public void onClick(DialogInterface d, int p) {
                                                    prefs.setConflictPolicy(p);
                                                    d.dismiss();
                                                    cb.onChanged();
                                                }
                                            })
                                    .show();
                        } else if (which == 1) {
                            prefs.setVerifyChecksum(!prefs.isVerifyChecksum());
                            cb.onChanged();
                        } else if (which == 2) {
                            prefs.setReadOnlyLock(!prefs.isReadOnlyLock());
                            cb.onChanged();
                        } else if (which == 3) {
                            prefs.setLightTheme(!prefs.isLightTheme());
                            cb.onChanged();
                        } else if (which == 4) {
                            prefs.setGridView(!prefs.isGridView());
                            cb.onChanged();
                        }
                    }
                })
                .setNegativeButton("إغلاق", null)
                .show();
    }

    static void showLogs(final Activity act, final AppPrefs prefs, final AppColors colors) {
        List<AppPrefs.LogEntry> logs = prefs.getLogs();
        StringBuilder sb = new StringBuilder();
        if (logs.isEmpty()) {
            sb.append("مفيش عمليات مسجّلة لسه.");
        } else {
            for (AppPrefs.LogEntry e : logs) {
                sb.append(e.ok ? "✓ " : "✕ ")
                        .append('[').append(e.time).append("] ")
                        .append(e.action).append(" — ").append(e.detail).append('\n');
            }
        }
        final String full = sb.toString();
        ScrollView sv = new ScrollView(act);
        TextView tv = new TextView(act);
        tv.setText(full);
        tv.setTextColor(colors.text);
        tv.setTextSize(12);
        tv.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        tv.setPadding(dp(act, 16), dp(act, 12), dp(act, 16), dp(act, 12));
        sv.addView(tv);
        dialogBuilder(act, colors)
                .setTitle("سجل العمليات")
                .setView(sv)
                .setPositiveButton("مشاركة", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        shareText(act, "Soul Read - سجل العمليات", full);
                    }
                })
                .setNeutralButton("مسح السجل", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        prefs.clearLogs();
                        Toast.makeText(act, "اتمسح السجل", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("إغلاق", null)
                .show();
    }

    static void askFormatDrive(final Activity act, AppColors colors, String volTitle,
                               final FormatCallback callback) {
        final String[] types = {"exFAT (الأفضل للفلاشات الكبيرة والملفات > 4GB)",
                "FAT32 (الأعلى توافقًا مع كل الأجهزة)"};
        dialogBuilder(act, colors)
                .setTitle("تهيئة (Format): " + volTitle)
                .setItems(types, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        final boolean isExFat = (which == 0);
                        LinearLayout box = new LinearLayout(act);
                        box.setOrientation(LinearLayout.VERTICAL);
                        box.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
                        box.setPadding(dp(act, 18), dp(act, 10), dp(act, 18), dp(act, 4));

                        TextView warn = new TextView(act);
                        warn.setText("تحذير خطير: سيتم مسح كل الملفات الموجودة على " + volTitle
                                + " نهائيًا بدون رجوع!\n\nاكتب اسم القسم الجديد (اختياري)، "
                                + "واكتب كلمة FORMAT للتأكيد النهائي.");
                        warn.setTextColor(colors.danger);
                        warn.setTextSize(13);
                        box.addView(warn);

                        final EditText labelInput = new EditText(act);
                        labelInput.setHint("اسم القسم (مثال: MYUSB)");
                        labelInput.setSingleLine(true);
                        labelInput.setTextColor(colors.text);
                        labelInput.setHintTextColor(colors.muted);
                        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        lp1.topMargin = dp(act, 10);
                        box.addView(labelInput, lp1);

                        final EditText confirmInput = new EditText(act);
                        confirmInput.setHint("اكتب FORMAT هنا");
                        confirmInput.setSingleLine(true);
                        confirmInput.setTextColor(colors.text);
                        confirmInput.setHintTextColor(colors.muted);
                        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        lp2.topMargin = dp(act, 8);
                        box.addView(confirmInput, lp2);

                        dialogBuilder(act, colors)
                                .setTitle("تأكيد نهائي — " + (isExFat ? "exFAT" : "FAT32"))
                                .setView(box)
                                .setPositiveButton("ابدأ التهيئة", new DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(DialogInterface d, int w) {
                                        String typed = confirmInput.getText().toString().trim().toUpperCase(Locale.US);
                                        if (!"FORMAT".equals(typed)) {
                                            Toast.makeText(act, "تم الإلغاء: لازم تكتب FORMAT بالضبط.", Toast.LENGTH_LONG).show();
                                            return;
                                        }
                                        callback.onConfirm(isExFat, labelInput.getText().toString().trim());
                                    }
                                })
                                .setNegativeButton("إلغاء", null)
                                .show();
                    }
                })
                .setNegativeButton("إلغاء", null)
                .show();
    }

    static void showAboutAndDiagnostics(final Activity act, final String diagnostic) {
        String text = "Soul Read 3.0.1-ntfs (test)\n"
                + "AHMED ADEL / Soul Technologies\n\n"
                + "بيقرا الهارد الخارجي على الموبايل من غير روت: NTFS و exFAT و FAT32 / FAT16 / FAT12.\n"
                + "بيشغّل الصوت والفيديو من الهارد نفسه، وبيعرض الصور و PDF والملفات النصية ويفحص/يفك أرشيفات ZIP.\n"
                + "بينسخ للموبايل (مع وضع المزامنة والتحقق SHA-256)، وبيرفع وينشئ فولدرات وملاحظات نصية، "
                + "وبيعمل إعادة تسمية ونقل وحذف وتهيئة آمنة على exFAT و FAT32.\n"
                + "بيقول نوع اللي موصول: فلاشة، هارد، قارئ كروت، كاميرا أو موبايل، كيبورد، ماوس.\n"
                + "الكيبورد والماوس بيشتغلوا جوه التطبيق، والموبايل أو الكاميرا بتتفتح على وضع نقل الملفات.\n"
                + "البحث بيبحث في الفولدر اللي انت واقف فيه، أو القسم، أو الهارد كله، ويتفلتر بالنوع.\n\n"
                + "الحدود المعروفة:\n"
                + "• NTFS قراءة فقط عمدًا لحماية بيانات الهارد من أي تلف.\n"
                + "• الكتابة على exFAT و FAT32 و FAT16.\n"
                + "• لو الكابل اتشال في نص الكتابة ممكن يحصل تلف في الملفات.\n"
                + "• صور HEIC مدعومة من أندرويد 9+ فقط؛ وتشغيل MKV/AVI بيعتمد على كودك الجهاز."
                + (diagnostic == null || diagnostic.isEmpty() ? "" : "\n\nسجل USB:\n" + diagnostic);
        new AlertDialog.Builder(act)
                .setTitle("عن التطبيق والتشخيص")
                .setMessage(text)
                .setPositiveButton("تمام", null)
                .setNeutralButton("مشاركة السجل", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        shareText(act, "Soul Read Diagnostic", text);
                    }
                })
                .show();
    }
}
