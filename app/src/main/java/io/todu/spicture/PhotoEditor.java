package io.todu.spicture;

import static io.todu.spicture.AppLanguage.tr;
import static android.view.Gravity.*;

import android.graphics.Bitmap;
import android.view.View;
import android.widget.*;

/** 编辑层保留查看器和网络原图的生命周期，退出时不重新打开相册。 */
final class PhotoEditor {
    static final int LOCATION = 73;
    private static final int CROP = 0, ROTATE = 1, CORRECT = 2, BLUR = 3, PEN = 4;
    private boolean vertical = true, global;
    private int penSize = 6, blurSize = 12, strength;
    private int localStrength = 16, localApplied;
    private boolean computing;
    private GaussianBlur blurWorker = new GaussianBlur();
    private volatile int blurRequest;
    private int applied;
    private static final int[] COLORS = {0xffef3434, 0xffffc107, 0xff19ae68, 0xff147eff, 0xff161616, 0xffffffff};
    private static final int[][] RATIOS = {{0,0}, {0,0}, {1,1}, {4,3}, {3,2}, {16,9}, {5,4}, {2,1}};
    private final Gallery g;
    private final Viewer viewer;
    private final Media item;
    private final FrameLayout page;
    private final CropCanvas stage;
    private final LinearLayout options;
    private final SlidingRail toolbar;
    private final ImageView[] tools = new ImageView[5];
    private final ImageView save, reset;
    private final ProgressBar busy;
    private Bitmap preview;
    private PhotoReplacement replacement;
    private enum SaveMode { COPY, REPLACE, STATIC_REPLACE }
    private SaveMode saveMode = SaveMode.COPY;
    private boolean replaceFailed;
    private static final int ORIGINAL_RATIO = 1;
    private int mode, ratio = ORIGINAL_RATIO;
    private boolean portrait, saving;
    private volatile boolean closed;

    PhotoEditor(Viewer viewer) {
        this.viewer = viewer;
        g = viewer.g;
        item = viewer.m;
        page = new FrameLayout(g);
        page.setClickable(true);
        page.setBackgroundColor(Screen.BG);
        var layout = g.box(true);
        page.addView(layout);
        var header = g.bar(tr(R.string.ui_edit), this::back);
        reset = g.button(R.drawable.ic_edit_reset, tr(R.string.ui_reset), this::reset);
        header.addView(reset, g.dp(48), g.dp(48));
        save = g.button(R.drawable.ic_check, tr(R.string.ui_save), this::onSave);
        g.tint(save, Screen.ON_ACCENT);
        save.setBackground(g.shape(Screen.BLUE, 20));
        g.pad(save, 9, 9);
        var lp = new LinearLayout.LayoutParams(g.dp(40), g.dp(40));
        lp.setMargins(g.dp(6), 0, g.dp(10), 0);
        header.addView(save, lp);
        layout.addView(header, -1, g.dp(Screen.PAGE_HEADER));
        stage = new CropCanvas(g);
        stage.changed = this::buttons;
        g.flex(layout, stage);
        var panel = g.box(true);
        panel.setBackground(g.shape(Screen.SURFACE, 22));
        panel.setGravity(CENTER);
        options = g.box(false);
        panel.addView(options, -1, g.dp(60));
        g.divider(panel, 14);
        var row = toolbar = new SlidingRail(g, Screen.ACTIVE, 16, false);
        tools[ROTATE] = tool(row, R.drawable.ic_turn_left, tr(R.string.ui_rotate), () -> select(ROTATE));
        tools[CORRECT] = tool(row, R.drawable.ic_keystone_y, tr(R.string.ui_perspective), () -> select(CORRECT));
        tools[CROP] = tool(row, R.drawable.ic_crop, tr(R.string.ui_crop), () -> select(CROP));
        tools[BLUR] = tool(row, R.drawable.ic_blur, tr(R.string.ui_blur), () -> select(BLUR));
        tools[PEN] = tool(row, R.drawable.ic_edit, tr(R.string.ui_marker), () -> select(PEN));
        panel.addView(row, -1, g.dp(62));
        // 展开屏保持操作区居中，防止两侧按钮相距过远。
        var bottom = new FrameLayout(g) {
            @Override
            protected void onMeasure(int width, int height) {
                int inset = Math.max(g.dp(10), (MeasureSpec.getSize(width) - g.dp(560)) / 2);
                setPadding(inset, 0, inset, g.dp(10));
                super.onMeasure(width, height);
            }
        };
        bottom.addView(panel, new FrameLayout.LayoutParams(-1, -2, CENTER));
        layout.addView(bottom, -1, -2);
        busy = new ProgressBar(g);
        page.addView(busy, new FrameLayout.LayoutParams(g.dp(42), g.dp(42), CENTER));
        buttons();
    }

    void open() {
        viewer.pause();
        viewer.hdr.reset(g);
        viewer.originals.pauseAhead();
        viewer.layer.setVisibility(View.INVISIBLE);
        g.background(Screen.BG);
        g.surfaces(0);
        g.root.addView(page);
        select(CROP);
        PageMotion.page(g, page.getChildAt(0), false);
        g.io.execute(() -> {
            Bitmap result;
            try {
                // 查看器可能仍在识别实况，保存按钮开放前先确认动态片段。
                if (Motion.needsDetection(item)) Motion.detect(g, item);
                if (closed) return;
                result = EditedPhoto.preview(g, item.uri);
            } catch (Exception | OutOfMemoryError unavailable) {
                result = null;
            }
            Bitmap bitmap = result;
            g.runOnUiThread(() -> {
                if (closed) {
                    if (bitmap != null) bitmap.recycle();
                    return;
                }
                if (bitmap == null) {
                    close();
                    g.toast(tr(R.string.ui_cannot_edit_this_image));
                    return;
                }
                preview = bitmap;
                stage.setImage(bitmap);
                portrait = stage.aspect() < 1;
                applyRatio();
                busy.setVisibility(View.GONE);
            });
        });
    }

    private ImageView tool(LinearLayout row, int icon, String desc, Runnable action) {
        var button = g.button(icon, desc, () -> {
            if (preview != null && !saving) action.run();
        });
        var host = new FrameLayout(g);
        int size = g.dp(46);
        host.addView(button, new FrameLayout.LayoutParams(size, size, CENTER));
        g.flex(row, host);
        return button;
    }

    private void buttons() {
        boolean active = preview != null && stage.edit.changed() && !saving && !computing;
        for (var button : new ImageView[]{reset, save}) {
            button.setEnabled(active);
            button.setAlpha(active ? 1 : .35f);
        }
    }

    private void select(int next) {
        stage.hideBrush();
        if (next != mode && toolbar.isLaidOut()) {
            int direction = toolbar.indexOfChild((View) tools[next].getParent())
                    - toolbar.indexOfChild((View) tools[mode].getParent());
            PageMotion.slide(g, options, direction, false, true);
        }
        mode = next;
        toolbar.select(tools[mode]);
        stage.setCropping(mode == CROP);
        stage.drawing = mode == PEN || mode == BLUR && !global;
        stage.blur = mode == BLUR && !global;
        stage.brushSize = mode == PEN ? penSize / 400f : blurSize / 100f;
        stage.setEnabled(!saving && (mode != BLUR || !global && localApplied > 0));
        stage.setContentDescription(mode == PEN ? tr(R.string.ui_marker) : mode == BLUR ? tr(R.string.ui_blur) : tr(R.string.ui_crop_area));
        stage.invalidate();
        options.getLayoutParams().height = g.dp(stage.blur ? 92 : 60);
        for (int i = 0; i < tools.length; i++) {
            boolean active = i == mode;
            tools[i].setSelected(active);
            g.tint(tools[i], active ? Screen.BLUE : Screen.INK);
        }
        options.removeAllViews();
        g.pad(options, 10, 0);
        options.setGravity(CENTER);
        switch (mode) {
            case CROP -> ratios();
            case ROTATE -> {
                options.addView(g.button(R.drawable.ic_turn_left, tr(R.string.ui_rotate_left_90), () -> rotate(-1)),
                        g.dp(48), g.dp(48));
                g.flex(options, new RotationDial(g, stage));
                options.addView(g.button(R.drawable.ic_turn_right, tr(R.string.ui_rotate_right_90), () -> rotate(1)),
                        g.dp(48), g.dp(48));
            }
            case CORRECT -> {
                axis(true, R.drawable.ic_keystone_y, tr(R.string.ui_vertical));
                axis(false, R.drawable.ic_keystone_x, tr(R.string.ui_horizontal));
                slider();
            }
            case BLUR -> {
                scope(false, tr(R.string.ui_area));
                scope(true, tr(R.string.ui_entire_image));
                var sliders = g.box(true);
                g.flex(options, sliders);
                brushSlider(sliders, true);
                if (!global) {
                    brushSlider(sliders, false);
                    undo();
                }
                updateBlur();
            }
            case PEN -> {
                var palette = g.label("●", 27, true);
                palette.setGravity(CENTER);
                palette.setContentDescription(tr(R.string.ui_brush_color));
                palette.setBackground(g.shape(AppTheme.color(0xffd9e2ee, 0xff334252), 22));
                palette.setTextColor(stage.color);
                options.addView(palette, g.dp(44), g.dp(44));
                g.taps.bind(palette, v -> {
                    if (saving) return;
                    g.choose(tr(R.string.ui_brush_color), new String[]{tr(R.string.ui_red), tr(R.string.ui_yellow), tr(R.string.ui_green), tr(R.string.ui_blue), tr(R.string.ui_black), tr(R.string.ui_white)}, index -> {
                        var swatch = g.shape(COLORS[index], 11);
                        swatch.setStroke(g.dp(1), AppTheme.color(0x26000000, 0x66ffffff));
                        return swatch;
                    }, i -> {
                        stage.color = COLORS[i];
                        palette.setTextColor(stage.color);
                    });
                });
                brushSlider(options, false);
                undo();
            }
        }
    }

    private void axis(boolean up, int icon, String title) {
        var button = g.button(icon, title, () -> {
            if (saving) return;
            vertical = up;
            select(CORRECT);
        });
        if (vertical == up) {
            button.setBackground(g.shape(Screen.ACTIVE, 14));
            g.tint(button, Screen.BLUE);
        }
        options.addView(button, g.dp(44), g.dp(44));
    }

    private void scope(boolean full, String text) {
        var button = g.label(text, 14, full == global);
        button.setGravity(CENTER);
        if (full == global) {
            button.setBackground(g.shape(Screen.ACTIVE, 14));
            button.setTextColor(Screen.BLUE);
        }
        g.taps.bind(button, v -> {
            if (saving) return;
            global = full;
            select(BLUR);
        });
        options.addView(button, g.dp(52), g.dp(42));
    }

    private void undo() {
        options.addView(g.button(R.drawable.ic_undo_stroke, tr(R.string.ui_undo_last_stroke), () -> {
            if (saving) return;
            stage.edit.marks.undo();
            stage.invalidate();
            buttons();
        }), g.dp(44), g.dp(44));
    }

    private void brushSlider(LinearLayout parent, boolean intensity) {
        boolean pen = mode == PEN;
        boolean full = intensity && global;
        var row = pen ? parent : g.box(false);
        if (!pen) {
            g.flex(parent, row);
            var title = g.label(intensity ? tr(R.string.ui_strength) : tr(R.string.ui_size), 13, false);
            title.setGravity(CENTER);
            // 两行滑杆共用标签宽度，避免英文强度和日文尺寸被拆开。
            float width = Math.max(title.getPaint().measureText(tr(R.string.ui_strength)),
                    title.getPaint().measureText(tr(R.string.ui_size)));
            title.setSingleLine();
            row.addView(title, Math.max(g.dp(36), (int) Math.ceil(width) + g.dp(2)), -1);
        }
        var bar = new SeekBar(g);
        bar.setContentDescription(intensity ? tr(R.string.ui_blur_strength) : tr(R.string.ui_brush_size));
        bar.setMax(pen ? 40 : 100);
        bar.setMin(full ? 0 : 1);
        bar.setProgress(full ? strength : intensity ? localStrength : pen ? penSize : blurSize);
        var value = g.label(String.valueOf(bar.getProgress()), 14, true);
        value.setGravity(CENTER);
        value.setTextColor(Screen.BLUE);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            private boolean tracking;

            public void onProgressChanged(SeekBar seek, int n, boolean user) {
                if (saving) return;
                value.setText(String.valueOf(n));
                if (intensity) {
                    if (full) strength = n;
                    else localStrength = n;
                    blurRequest++;
                    updateBlur();
                } else if (pen) {
                    penSize = n;
                    stage.brushSize = n / 400f;
                } else {
                    blurSize = n;
                    stage.brushSize = n / 100f;
                }
                if (!intensity && user) stage.showBrush(tracking);
            }

            public void onStartTrackingTouch(SeekBar seek) {
                tracking = true;
                if (!intensity && !saving) stage.showBrush(true);
            }

            public void onStopTrackingTouch(SeekBar seek) {
                tracking = false;
                if (!intensity && !saving) stage.showBrush(false);
            }
        });
        g.flex(row, bar);
        row.addView(value, g.dp(34), -1);
    }

    // 拖动时只保留最后一次请求，避免连续分配模糊图和堆积过时任务。
    private void updateBlur() {
        if (computing || closed || saving) return;
        if (strength == 0) {
            stage.edit.marks.global = null;
            applied = 0;
            stage.invalidate();
        }
        boolean local = localApplied != localStrength && (localApplied > 0 || stage.blur);
        if (!local && strength == applied) {
            buttons();
            return;
        }
        int level = local ? localStrength : strength;
        Bitmap source = preview;
        int request = blurRequest;
        GaussianBlur worker = blurWorker;
        computing = true;
        buttons();
        g.io.execute(() -> {
            Bitmap result;
            try {
                result = worker.create(source, level, false, () -> closed || request != blurRequest);
            } catch (RuntimeException | OutOfMemoryError failure) {
                result = null;
            }
            Bitmap bitmap = result;
            g.runOnUiThread(() -> {
                computing = false;
                if (closed || request != blurRequest) {
                    if (bitmap != null) bitmap.recycle();
                    updateBlur();
                    return;
                }
                if (bitmap == null) {
                    strength = applied;
                    localStrength = localApplied > 0 ? localApplied : 16;
                    g.toast(tr(R.string.ui_cannot_apply_blur));
                    select(CROP);
                    buttons();
                    return;
                }
                if (local) {
                    if (level == localStrength) {
                        localApplied = level;
                        stage.edit.marks.localLevel = level;
                        stage.edit.marks.localBlur(bitmap);
                        if (stage.blur) stage.setEnabled(true);
                    }
                } else if (level == strength) {
                    stage.edit.marks.global = bitmap;
                    applied = level;
                    stage.edit.marks.globalLevel = level;
                }
                stage.invalidate();
                updateBlur();
            });
        });
    }

    private void reset() {
        blurRequest++;
        strength = applied = 0;
        localStrength = 16;
        localApplied = 0;
        stage.edit.marks.localBlur(null);
        stage.edit.reset();
        portrait = stage.aspect() < 1;
        ratio = ORIGINAL_RATIO;
        applyRatio();
    }

    private void rotate(int direction) {
        if (saving || preview == null) return;
        stage.rotate(direction);
        portrait = !portrait;
        select(mode);
    }

    private void slider() {
        var value = g.label("", 15, true);
        value.setTextColor(Screen.BLUE);
        value.setGravity(CENTER);
        var seek = new SeekBar(g);
        seek.setContentDescription(vertical ? tr(R.string.ui_vertical) : tr(R.string.ui_horizontal));
        seek.setMax(200);
        int initial = vertical ? stage.edit.vertical : stage.edit.horizontal;
        seek.setProgress(initial + 100);
        value.setText(String.valueOf(initial));
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean user) {
                if (saving) return;
                int n = progress - 100;
                if (vertical) stage.edit.vertical = n;
                else stage.edit.horizontal = n;
                value.setText(String.valueOf(n));
                stage.refresh();
            }
            @Override public void onStartTrackingTouch(SeekBar bar) {}
            @Override public void onStopTrackingTouch(SeekBar bar) {
                if (Math.abs(bar.getProgress()-100) <= 3) bar.setProgress(100);
            }
        });
        g.taps.bind(value, v -> seek.setProgress(100));
        g.flex(options, seek);
        options.addView(value, g.dp(52), g.dp(48));
    }

    private void ratios() {
        var scroll = new HorizontalScrollView(g);
        scroll.setHorizontalScrollBarEnabled(false);
        var list = new SlidingRail(g, Screen.ACTIVE, 16, false);
        scroll.addView(list, -2, -1);
        g.flex(options, scroll);
        for (int i = 0; i < RATIOS.length; i++) {
            int index = i;
            int[] pair = RATIOS[i];
            String title = i == 0 ? tr(R.string.ui_free) : i == 1 ? tr(R.string.ui_original)
                    : pair[portrait ? 1 : 0] + ":" + pair[portrait ? 0 : 1];
            var chip = g.label(title, 14, i == ratio);
            g.pad(chip, 13, 0);
            chip.setGravity(CENTER);
            chip.setSelected(i == ratio);
            if (i == ratio) {
                chip.setTextColor(Screen.BLUE);
                list.select(chip);
                scroll.post(() -> scroll.scrollTo(chip.getLeft() - (scroll.getWidth()-chip.getWidth())/2, 0));
            }
            g.taps.bind(chip, v -> {
                if (preview == null || saving) return;
                // 比例变化时保留滚动容器，避免重建后从左端跳到选中项。
                var old = (TextView) list.getChildAt(ratio);
                old.setSelected(false);
                old.setTextColor(Screen.INK);
                old.setTypeface(null, android.graphics.Typeface.NORMAL);
                ratio = index;
                chip.setSelected(true);
                chip.setTextColor(Screen.BLUE);
                chip.setTypeface(android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, 600, false));
                list.select(chip);
                scroll.smoothScrollTo(chip.getLeft() - (scroll.getWidth() - chip.getWidth()) / 2, 0);
                constrainRatio();
            });
            list.addView(chip, -2, g.dp(38));
        }
        var swap = g.button(R.drawable.ic_ratio_swap, tr(R.string.ui_switch_orientation), () -> {
            if (preview == null || saving) return;
            portrait = !portrait;
            applyRatio();
        });
        g.tint(swap, Screen.BLUE);
        options.addView(swap, g.dp(46), g.dp(46));
    }

    private void applyRatio() {
        constrainRatio();
        select(CROP);
    }

    private void constrainRatio() {
        int[] pair = RATIOS[ratio];
        float value = ratio == 0 ? 0 : ratio == ORIGINAL_RATIO ? stage.aspect()
                : (float) pair[portrait ? 1 : 0] / pair[portrait ? 0 : 1];
        stage.constrain(value);
    }

    private boolean localMotion() {
        return item.remote == null && item.motion > 0;
    }

    // 笔迹和模糊不能只改封面，否则播放实况时会露出被遮挡的内容。
    private boolean canReplace() {
        var edit = stage.edit;
        if (EditedHdr.gain(preview) && (edit.marks.global != null || !"image/jpeg".equals(item.mime)))
            return false;
        return item.pairedVideo == null && !replaceFailed && item.remote == null && ReplacementFiles.supports(item)
                && (!localMotion() || !edit.marks.changed());
    }

    private void onSave() {
        if (closed || saving || !stage.edit.changed()) return;
        boolean replace = canReplace();
        String dest = EditedPhoto.destination(item);
        String copy = item.live() ? tr(R.string.ui_save_as_still_image) : tr(R.string.ui_save_a_copy);
        var choices = new java.util.ArrayList<String>();
        choices.add(copy);
        if (replace) choices.add(tr(R.string.ui_replace_original));
        else choices.add(tr(R.string.ui_force_replace));
        String note = EditedHdr.gain(preview) && stage.edit.marks.global != null
                ? tr(R.string.ui_full_image_blur_saves_the_image) : "";
        if (replace && localMotion() && (stage.edit.tenths != 0 || stage.edit.vertical != 0
                || stage.edit.horizontal != 0))
            note = tr(R.string.ui_fine_rotation_and_perspective_apply_to);
        if (item.remote != null || !dest.equals(item.path))
            note += (note.isEmpty() ? "" : "\n") + tr(R.string.ui_save_copy_on_device_in) + dest;
        if (g.security.locked(g.album) && !g.security.locked(dest))
            note += (note.isEmpty() ? "" : "\n") + tr(R.string.ui_the_album_lock_will_not_protect);
        if (!replace) note = forceWarning() + (note.isEmpty() ? "" : "\n" + note);
        g.choose(tr(R.string.ui_save_image), choices.toArray(String[]::new),
                g.menuIcons(R.drawable.ic_copy, R.drawable.ic_edit),
                note.isEmpty() ? null : g.label(note, 15, false), 0, 1, index -> {
            if (index == 0) saveChanges(SaveMode.COPY);
            else if (replace && index == 1) saveChanges(SaveMode.REPLACE);
            else saveChanges(SaveMode.STATIC_REPLACE);
        });
    }

    private String forceWarning() {
        String target = item.remote == null ? tr(R.string.ui_original_file) : tr(R.string.ui_server_original);
        return ReplacementFiles.staticFormat(item)
                ? tr(R.string.ui_replacing) + target + tr(R.string.ui_creates_a_still_image_and_may)
                : tr(R.string.ui_replacing) + target + tr(R.string.ui_creates_a_static_png_and_removes);
    }

    private void saveChanges(SaveMode mode) {
        if (closed || saving || !stage.edit.changed()) return;
        if (mode == SaveMode.REPLACE && !canReplace()) return;
        if (mode == SaveMode.STATIC_REPLACE && canReplace()) return;
        saveMode = mode;
        // 仅在用户决定保存时请求读取媒体位置，不申请设备实时定位。
        if (item.remote == null && g.checkSelfPermission(android.Manifest.permission.ACCESS_MEDIA_LOCATION)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            g.requestPermissions(new String[]{android.Manifest.permission.ACCESS_MEDIA_LOCATION}, LOCATION);
            return;
        }
        saving = true;
        stage.setEnabled(false);
        for (int i = 0; i < options.getChildCount(); i++) options.getChildAt(i).setEnabled(false);
        buttons();
        stage.setCropping(false);
        busy.setVisibility(View.VISIBLE);
        if (saveMode != SaveMode.COPY) {
            replacement = new PhotoReplacement(g, item, stage.edit, this, saveMode == SaveMode.STATIC_REPLACE);
            replacement.start();
            return;
        }
        var snapshot = new PhotoTransform(stage.edit);
        g.io.execute(() -> {
            String error = null;
            try {
                EditedPhoto.save(g, item, snapshot, () -> closed);
            } catch (EditedPhoto.ImageTooLarge tooLarge) {
                error = tr(R.string.ui_image_too_large);
            } catch (OutOfMemoryError exhausted) {
                error = tr(R.string.ui_not_enough_memory_to_save);
            } catch (Exception failure) {
                error = tr(R.string.ui_save_failed_check_storage_and_album);
            }
            String message = error;
            g.runOnUiThread(() -> {
                if (closed) return;
                saving = false;
                if (message == null) {
                    close();
                    g.toast(tr(R.string.ui_copy_saved));
                    g.reload();
                } else {
                    failed(message);
                }
            });
        });
    }

    void locationResult(boolean allowed) {
        if (allowed) saveChanges(saveMode);
        else g.toast(tr(R.string.ui_original_location_access_denied_changes_not));
    }

    void permission(int result) {
        if (replacement != null) replacement.permission(result);
    }

    // 普通覆盖失败后直接确认是否改存静态图片。强制覆盖失败不再重复询问。
    void replacementFailed(String reason) {
        if (closed) return;
        if (saveMode != SaveMode.REPLACE) {
            failed(reason);
            return;
        }
        replaceFailed = true;
        resumeEditing();
        g.dangerPrompt(tr(R.string.ui_force_replace_original), g.label(reason + "\n" + forceWarning(), 16, false),
                tr(R.string.ui_force_replace), () -> {
                    saveChanges(SaveMode.STATIC_REPLACE);
                    return true;
                }, null);
    }

    void failed(String reason) {
        if (closed) return;
        resumeEditing();
        g.toast(reason);
    }

    private void resumeEditing() {
        replacement = null;
        saving = false;
        busy.setVisibility(View.GONE);
        select(mode);
        buttons();
    }

    void replaced() {
        replacement = null;
        if (closed) return;
        detach();
        g.recent.clear();
        viewer.close();
        g.toast(saveMode == SaveMode.STATIC_REPLACE ? tr(R.string.ui_replaced_with_still_image)
                : localMotion() ? tr(R.string.ui_motion_photo_saved) : tr(R.string.ui_original_saved));
        if (item.remote == null) g.reload();
        else g.render();
    }

    void back() {
        if (saving) return;
        if (!stage.edit.changed()) close();
        else g.dangerPrompt(tr(R.string.ui_discard_edits), g.label(tr(R.string.ui_changes_have_not_been_saved), 16, false), tr(R.string.ui_discard), () -> {
            close();
            return true;
        }, null);
    }

    void detach() {
        closed = true;
        blurWorker = null;
        stage.edit.marks.clear();
        stage.edit.marks.localBlur(null);
        if (replacement != null) replacement.cancel();
        g.root.removeView(page);
        viewer.editor = null;
        stage.setImage(null);
    }

    private void close() {
        detach();
        viewer.layer.setVisibility(View.VISIBLE);
        viewer.updatePhotoHdr();
        viewer.style();
        viewer.transition.returnFromEditor();
        if (viewer.image != null && viewer.image.getDrawable() != null) viewer.originals.ready();
        preview = null;
    }
}
