package com.soultechnologies.soulread;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.pdf.PdfRenderer;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.text.Editable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.BackgroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import com.soultechnologies.soulread.core.FsEntry;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Locale;

/** Built-in viewers: upgraded media player, PDF renderer, searchable text/code reader, ZIP inspector, and image viewer. */
final class FileViewers {
    interface Actions {
        void openExternal(FsEntry entry);

        void copyToPhone(FsEntry entry);

        void extractZip(FsEntry entry);

        void onPlayerStop();
    }

    private FileViewers() {
    }

    private static int dp(Context ctx, float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                ctx.getResources().getDisplayMetrics());
    }

    private static Button chipBtn(Context ctx, AppColors colors, String text, boolean primary) {
        Button b = new Button(ctx);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(12);
        b.setMinHeight(dp(ctx, 48));
        b.setMinimumHeight(dp(ctx, 48));
        b.setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4));
        b.setTextColor(primary ? colors.goldText : colors.text);
        b.setBackground(primary ? colors.goldButtonBg(dp(ctx, 10)) : colors.chipBg(false, dp(ctx, 10)));
        return b;
    }

    static AlertDialog showTextViewer(final Activity act, AppColors colors, final FsEntry entry,
                                      final String content, final boolean truncated,
                                      final Actions actions) {
        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        root.setBackgroundColor(colors.bg);
        root.setPadding(dp(act, 14), dp(act, 10), dp(act, 14), dp(act, 8));

        LinearLayout searchRow = new LinearLayout(act);
        searchRow.setOrientation(LinearLayout.HORIZONTAL);
        searchRow.setGravity(Gravity.CENTER_VERTICAL);
        final EditText search = new EditText(act);
        search.setHint("بحث داخل الملف…");
        search.setSingleLine(true);
        search.setTextColor(colors.text);
        search.setHintTextColor(colors.muted);
        search.setTextSize(13);
        search.setBackground(colors.inputBg(dp(act, 10)));
        search.setPadding(dp(act, 12), dp(act, 8), dp(act, 12), dp(act, 8));
        searchRow.addView(search, new LinearLayout.LayoutParams(0, dp(act, 48), 1f));

        final TextView matchCount = new TextView(act);
        matchCount.setTextColor(colors.gold);
        matchCount.setTextSize(11);
        matchCount.setPaddingRelative(dp(act, 8), 0, dp(act, 4), 0);
        searchRow.addView(matchCount);
        root.addView(searchRow);

        if (truncated) {
            TextView note = new TextView(act);
            note.setText("تم عرض أول 512 KB فقط لسرعة القراءة. انسخه أو افتحه خارجيًا لقراءته كامل.");
            note.setTextColor(colors.gold);
            note.setTextSize(11);
            note.setPadding(0, dp(act, 6), 0, dp(act, 4));
            root.addView(note);
        }

        ScrollView scroll = new ScrollView(act);
        final TextView body = new TextView(act);
        body.setText(content);
        body.setTextColor(colors.text);
        body.setTextSize(12);
        body.setTypeface(Typeface.MONOSPACE);
        body.setTextIsSelectable(true);
        body.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
        body.setPadding(dp(act, 8), dp(act, 8), dp(act, 8), dp(act, 12));
        scroll.addView(body);

        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(act, 340));
        sp.topMargin = dp(act, 8);
        root.addView(scroll, sp);

        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                String q = s.toString().trim();
                if (q.isEmpty()) {
                    body.setText(content);
                    matchCount.setText("");
                    return;
                }
                String lowerText = content.toLowerCase(Locale.ROOT);
                String lowerQ = q.toLowerCase(Locale.ROOT);
                SpannableString span = new SpannableString(content);
                int idx = 0;
                int hits = 0;
                int hlColor = colors.light ? 0x66F2B441 : 0x99F2B441;
                while (idx < lowerText.length() && hits < 250) {
                    int found = lowerText.indexOf(lowerQ, idx);
                    if (found < 0) break;
                    span.setSpan(new BackgroundColorSpan(hlColor), found, found + lowerQ.length(),
                            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                    hits++;
                    idx = found + Math.max(1, lowerQ.length());
                }
                body.setText(span);
                matchCount.setText(hits + " نتيجة");
            }
        });

        LinearLayout bar = new LinearLayout(act);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setPadding(0, dp(act, 8), 0, 0);
        Button copyTxt = chipBtn(act, colors, "نسخ النص", false);
        copyTxt.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ClipboardManager cm = (ClipboardManager) act.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText(entry.name, content));
                    Toast.makeText(act, "تم نسخ النص", Toast.LENGTH_SHORT).show();
                }
            }
        });
        Button openExt = chipBtn(act, colors, "فتح خارجي", true);
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, dp(act, 48), 1f);
        lp1.setMarginEnd(dp(act, 8));
        bar.addView(copyTxt, lp1);
        bar.addView(openExt, new LinearLayout.LayoutParams(0, dp(act, 48), 1f));
        root.addView(bar);

        final AlertDialog dialog = MainToolsUi.dialogBuilder(act, colors)
                .setTitle(entry.name)
                .setView(root)
                .setNegativeButton("إغلاق", null)
                .create();
        openExt.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                actions.openExternal(entry);
            }
        });
        dialog.show();
        return dialog;
    }

    static AlertDialog showPdfViewer(final Activity act, AppColors colors, final FsEntry entry,
                                     final File pdfFile, final Actions actions) throws IOException {
        final ParcelFileDescriptor pfd = ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY);
        final PdfRenderer renderer = new PdfRenderer(pfd);
        final int totalPages = renderer.getPageCount();
        final int[] curPage = {0};
        final Bitmap[] currentBitmap = {null};

        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        root.setBackgroundColor(colors.bg);
        root.setPadding(dp(act, 10), dp(act, 8), dp(act, 10), dp(act, 8));

        final TextView pageInfo = new TextView(act);
        pageInfo.setTextColor(colors.gold);
        pageInfo.setTextSize(13);
        pageInfo.setGravity(Gravity.CENTER);
        pageInfo.setPadding(0, dp(act, 4), 0, dp(act, 6));
        root.addView(pageInfo);

        ScrollView scroll = new ScrollView(act);
        final ImageView pageView = new ImageView(act);
        pageView.setAdjustViewBounds(true);
        pageView.setBackgroundColor(Color.WHITE);
        scroll.addView(pageView, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(act, 380)));

        final Runnable renderCurrent = new Runnable() {
            @Override
            public void run() {
                if (totalPages <= 0) {
                    pageInfo.setText("الملف فاضي");
                    return;
                }
                PdfRenderer.Page page = null;
                try {
                    page = renderer.openPage(curPage[0]);
                    int targetW = Math.min(1400, Math.max(720, act.getResources().getDisplayMetrics().widthPixels));
                    int targetH = (int) ((long) targetW * page.getHeight() / Math.max(1, page.getWidth()));
                    Bitmap bmp = Bitmap.createBitmap(targetW, Math.min(2200, Math.max(100, targetH)),
                            Bitmap.Config.ARGB_8888);
                    bmp.eraseColor(Color.WHITE);
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
                    if (currentBitmap[0] != null && !currentBitmap[0].isRecycled()) {
                        currentBitmap[0].recycle();
                    }
                    currentBitmap[0] = bmp;
                    pageView.setImageBitmap(bmp);
                    pageInfo.setText("صفحة " + (curPage[0] + 1) + " من " + totalPages);
                } catch (Exception | OutOfMemoryError e) {
                    pageInfo.setText("تعذر عرض الصفحة");
                } finally {
                    if (page != null) {
                        page.close();
                    }
                }
            }
        };

        LinearLayout nav = new LinearLayout(act);
        nav.setOrientation(LinearLayout.HORIZONTAL);
        nav.setPadding(0, dp(act, 8), 0, 0);
        Button prev = chipBtn(act, colors, "السابقة", false);
        Button next = chipBtn(act, colors, "التالية", false);
        Button openExt = chipBtn(act, colors, "تطبيق خارجي", true);
        prev.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (curPage[0] > 0) {
                    curPage[0]--;
                    renderCurrent.run();
                }
            }
        });
        next.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (curPage[0] + 1 < totalPages) {
                    curPage[0]++;
                    renderCurrent.run();
                }
            }
        });
        LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(0, dp(act, 48), 1f);
        np.setMarginEnd(dp(act, 6));
        nav.addView(prev, np);
        LinearLayout.LayoutParams np2 = new LinearLayout.LayoutParams(0, dp(act, 48), 1f);
        np2.setMarginEnd(dp(act, 6));
        nav.addView(next, np2);
        nav.addView(openExt, new LinearLayout.LayoutParams(0, dp(act, 48), 1f));
        root.addView(nav);

        renderCurrent.run();

        final AlertDialog dialog = MainToolsUi.dialogBuilder(act, colors)
                .setTitle(entry.name)
                .setView(root)
                .setNegativeButton("إغلاق", null)
                .setOnDismissListener(new DialogInterface.OnDismissListener() {
                    @Override
                    public void onDismiss(DialogInterface d) {
                        if (currentBitmap[0] != null && !currentBitmap[0].isRecycled()) {
                            currentBitmap[0].recycle();
                            currentBitmap[0] = null;
                        }
                        try {
                            renderer.close();
                        } catch (RuntimeException ignored) {
                        }
                        try {
                            pfd.close();
                        } catch (IOException ignored) {
                        }
                    }
                })
                .create();
        openExt.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                actions.openExternal(entry);
            }
        });
        dialog.show();
        return dialog;
    }

    static AlertDialog showZipViewer(final Activity act, AppColors colors, final FsEntry entry,
                                     final List<String> lines, final int fileCount,
                                     final long totalUncompressed, final boolean truncated,
                                     final Actions actions) {
        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        root.setBackgroundColor(colors.bg);
        root.setPadding(dp(act, 14), dp(act, 10), dp(act, 14), dp(act, 8));

        TextView summary = new TextView(act);
        summary.setText("عدد الملفات: " + fileCount + " • الحجم بعد الفك: " + Fmt.size(totalUncompressed)
                + (truncated ? "\n(تم عرض أول 300 عنصر فقط)" : ""));
        summary.setTextColor(colors.gold);
        summary.setTextSize(12);
        root.addView(summary);

        ScrollView scroll = new ScrollView(act);
        TextView body = new TextView(act);
        StringBuilder sb = new StringBuilder();
        for (String l : lines) {
            sb.append(l).append('\n');
        }
        body.setText(sb.toString());
        body.setTextColor(colors.text);
        body.setTextSize(12);
        body.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
        body.setPadding(dp(act, 4), dp(act, 8), dp(act, 4), dp(act, 8));
        scroll.addView(body);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(act, 280));
        sp.topMargin = dp(act, 8);
        root.addView(scroll, sp);

        LinearLayout bar = new LinearLayout(act);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setPadding(0, dp(act, 8), 0, 0);
        Button extract = chipBtn(act, colors, "فك الضغط للموبايل", true);
        Button openExt = chipBtn(act, colors, "فتح خارجي", false);
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, dp(act, 48), 1f);
        lp1.setMarginEnd(dp(act, 8));
        bar.addView(extract, lp1);
        bar.addView(openExt, new LinearLayout.LayoutParams(0, dp(act, 48), 1f));
        root.addView(bar);

        final AlertDialog dialog = MainToolsUi.dialogBuilder(act, colors)
                .setTitle("أرشيف ZIP: " + entry.name)
                .setView(root)
                .setNegativeButton("إغلاق", null)
                .create();
        extract.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                actions.extractZip(entry);
            }
        });
        openExt.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                actions.openExternal(entry);
            }
        });
        dialog.show();
        return dialog;
    }

    static AlertDialog showImageViewer(final Activity act, AppColors colors, final FsEntry entry,
                                       final Bitmap bitmap, final int origW, final int origH,
                                       final Actions actions) {
        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        root.setBackgroundColor(colors.bg);
        root.setPadding(dp(act, 10), dp(act, 8), dp(act, 10), dp(act, 8));

        TextView info = new TextView(act);
        info.setText(Fmt.size(entry.size) + (origW > 0 && origH > 0 ? " • " + origW + "×" + origH : ""));
        info.setTextColor(colors.muted);
        info.setTextSize(12);
        info.setGravity(Gravity.CENTER);
        info.setPadding(0, 0, 0, dp(act, 6));
        root.addView(info);

        ImageView view = new ImageView(act);
        view.setImageBitmap(bitmap);
        view.setAdjustViewBounds(true);
        view.setScaleType(ImageView.ScaleType.FIT_CENTER);
        root.addView(view, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(act, 360)));

        LinearLayout bar = new LinearLayout(act);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setPadding(0, dp(act, 10), 0, 0);
        Button copy = chipBtn(act, colors, "نسخ للموبايل", true);
        Button ext = chipBtn(act, colors, "فتح خارجي", false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(act, 48), 1f);
        lp.setMarginEnd(dp(act, 8));
        bar.addView(copy, lp);
        bar.addView(ext, new LinearLayout.LayoutParams(0, dp(act, 48), 1f));
        root.addView(bar);

        final AlertDialog dialog = MainToolsUi.dialogBuilder(act, colors)
                .setTitle(entry.name)
                .setView(root)
                .setNegativeButton("إغلاق", null)
                .setOnDismissListener(new DialogInterface.OnDismissListener() {
                    @Override
                    public void onDismiss(DialogInterface d) {
                        if (!bitmap.isRecycled()) {
                            bitmap.recycle();
                        }
                    }
                })
                .create();
        copy.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                actions.copyToPhone(entry);
            }
        });
        ext.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                actions.openExternal(entry);
            }
        });
        dialog.show();
        return dialog;
    }

    static AlertDialog showMediaPlayer(final Activity act, AppColors colors, final MediaPlayer mp,
                                       final FsEntry entry, final boolean video,
                                       final android.os.Handler main, final Runnable[] updaterRef,
                                       final Actions actions) {
        final float[] speeds = {0.75f, 1.0f, 1.25f, 1.5f, 2.0f};
        final int[] speedIdx = {1};
        final boolean[] muted = {false};
        final boolean[] started = {false};

        LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        box.setBackgroundColor(colors.bg);
        box.setPadding(dp(act, 14), dp(act, 10), dp(act, 14), dp(act, 8));

        TextView title = new TextView(act);
        title.setText(entry.name);
        title.setTextColor(colors.text);
        title.setTextSize(14);
        title.setSingleLine(true);
        box.addView(title);

        if (video) {
            final FrameLayout frame = new FrameLayout(act);
            frame.setBackgroundColor(Color.BLACK);
            final SurfaceView surface = new SurfaceView(act);
            FrameLayout.LayoutParams sfp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER);
            frame.addView(surface, sfp);
            mp.setOnVideoSizeChangedListener(new MediaPlayer.OnVideoSizeChangedListener() {
                @Override
                public void onVideoSizeChanged(MediaPlayer mediaPlayer, int width, int height) {
                    if (width <= 0 || height <= 0 || frame.getWidth() <= 0 || frame.getHeight() <= 0) {
                        return;
                    }
                    float scale = Math.min((float) frame.getWidth() / width, (float) frame.getHeight() / height);
                    ViewGroup.LayoutParams p = surface.getLayoutParams();
                    p.width = Math.max(1, (int) (width * scale));
                    p.height = Math.max(1, (int) (height * scale));
                    surface.setLayoutParams(p);
                }
            });
            surface.getHolder().addCallback(new SurfaceHolder.Callback() {
                @Override
                public void surfaceCreated(SurfaceHolder holder) {
                    try {
                        mp.setDisplay(holder);
                        if (!started[0]) {
                            started[0] = true;
                            mp.start();
                        }
                    } catch (RuntimeException ignored) {
                        actions.onPlayerStop();
                    }
                }

                @Override
                public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                }

                @Override
                public void surfaceDestroyed(SurfaceHolder holder) {
                    try {
                        mp.setDisplay(null);
                    } catch (RuntimeException ignored) {
                    }
                }
            });
            LinearLayout.LayoutParams fp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(act, 240));
            fp.topMargin = dp(act, 8);
            box.addView(frame, fp);
        }

        final int duration = Math.max(0, mp.getDuration());
        final SeekBar bar = new SeekBar(act);
        bar.setMax(duration);
        bar.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bp.topMargin = dp(act, 10);
        box.addView(bar, bp);

        final TextView position = new TextView(act);
        position.setTextColor(colors.muted);
        position.setTextSize(12);
        position.setGravity(Gravity.CENTER);
        position.setText(Fmt.duration(0) + " / " + Fmt.duration(duration));
        box.addView(position);

        LinearLayout controls = new LinearLayout(act);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER);
        controls.setPadding(0, dp(act, 8), 0, 0);

        final Button rewBtn = chipBtn(act, colors, "-10ث", false);
        final Button playBtn = chipBtn(act, colors, "إيقاف مؤقت", true);
        final Button fwdBtn = chipBtn(act, colors, "+10ث", false);
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(0, dp(act, 48), 1f);
        cp.setMarginEnd(dp(act, 6));
        controls.addView(rewBtn, cp);
        LinearLayout.LayoutParams cp2 = new LinearLayout.LayoutParams(0, dp(act, 48), 1.3f);
        cp2.setMarginEnd(dp(act, 6));
        controls.addView(playBtn, cp2);
        controls.addView(fwdBtn, new LinearLayout.LayoutParams(0, dp(act, 48), 1f));
        box.addView(controls);

        LinearLayout extras = new LinearLayout(act);
        extras.setOrientation(LinearLayout.HORIZONTAL);
        extras.setPadding(0, dp(act, 6), 0, 0);
        final Button speedBtn = chipBtn(act, colors, "1.0x", false);
        final Button muteBtn = chipBtn(act, colors, "كتم", false);
        final Button extBtn = chipBtn(act, colors, "مشغل خارجي", false);
        LinearLayout.LayoutParams ep1 = new LinearLayout.LayoutParams(0, dp(act, 48), 1f);
        ep1.setMarginEnd(dp(act, 6));
        extras.addView(speedBtn, ep1);
        LinearLayout.LayoutParams ep2 = new LinearLayout.LayoutParams(0, dp(act, 48), 1f);
        ep2.setMarginEnd(dp(act, 6));
        extras.addView(muteBtn, ep2);
        extras.addView(extBtn, new LinearLayout.LayoutParams(0, dp(act, 48), 1.3f));
        box.addView(extras);

        rewBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    mp.seekTo(Math.max(0, mp.getCurrentPosition() - 10000));
                } catch (RuntimeException ignored) {
                }
            }
        });
        fwdBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    mp.seekTo(Math.min(Math.max(0, mp.getDuration()), mp.getCurrentPosition() + 10000));
                } catch (RuntimeException ignored) {
                }
            }
        });
        playBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    if (mp.isPlaying()) {
                        mp.pause();
                        playBtn.setText("تشغيل");
                    } else {
                        mp.start();
                        playBtn.setText("إيقاف مؤقت");
                    }
                } catch (RuntimeException ignored) {
                }
            }
        });
        speedBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                speedIdx[0] = (speedIdx[0] + 1) % speeds.length;
                float spd = speeds[speedIdx[0]];
                speedBtn.setText(spd + "x");
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    try {
                        PlaybackParams params = mp.getPlaybackParams();
                        params.setSpeed(spd);
                        mp.setPlaybackParams(params);
                    } catch (RuntimeException ignored) {
                        Toast.makeText(act, "الجهاز لا يدعم تغيير السرعة هنا", Toast.LENGTH_SHORT).show();
                    }
                }
            }
        });
        muteBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                muted[0] = !muted[0];
                try {
                    float vol = muted[0] ? 0f : 1f;
                    mp.setVolume(vol, vol);
                    muteBtn.setText(muted[0] ? "إلغاء الكتم" : "كتم");
                } catch (RuntimeException ignored) {
                }
            }
        });

        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) {
                    try {
                        mp.seekTo(progress);
                    } catch (RuntimeException ignored) {
                    }
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });

        mp.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override
            public void onCompletion(MediaPlayer mediaPlayer) {
                actions.onPlayerStop();
            }
        });

        Runnable updater = new Runnable() {
            @Override
            public void run() {
                if (updaterRef[0] != this) {
                    return;
                }
                try {
                    int pos = Math.max(0, mp.getCurrentPosition());
                    int dur = Math.max(0, mp.getDuration());
                    if (bar.getMax() != dur) bar.setMax(dur);
                    bar.setProgress(Math.min(pos, dur));
                    position.setText(Fmt.duration(pos) + " / " + Fmt.duration(dur));
                } catch (RuntimeException ignored) {
                    return;
                }
                main.postDelayed(this, 500);
            }
        };
        updaterRef[0] = updater;

        final AlertDialog dialog = MainToolsUi.dialogBuilder(act, colors)
                .setView(box)
                .setPositiveButton("إغلاق", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        actions.onPlayerStop();
                    }
                })
                .setOnCancelListener(new DialogInterface.OnCancelListener() {
                    @Override
                    public void onCancel(DialogInterface d) {
                        actions.onPlayerStop();
                    }
                })
                .create();
        extBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                actions.onPlayerStop();
                actions.openExternal(entry);
            }
        });
        dialog.show();
        if (!video) {
            started[0] = true;
            try {
                mp.start();
            } catch (RuntimeException e) {
                actions.onPlayerStop();
                Toast.makeText(act, "مش قادر أشغّل الملف: " + e.getMessage(), Toast.LENGTH_LONG).show();
                return null;
            }
        }
        main.post(updater);
        return dialog;
    }
}
