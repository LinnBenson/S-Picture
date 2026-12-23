package io.todu.spicture;

import static android.view.Gravity.*;

import android.graphics.Bitmap;
import android.graphics.Color;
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
        var header = g.bar("编辑", this::back);
        reset = g.button(R.drawable.ic_edit_reset, "重置", this::reset);
        header.addView(reset, g.dp(48), g.dp(48));
        save = g.button(R.drawable.ic_check, "保存", this::onSave);
        save.setBackground(g.shape(Screen.BLUE, 20));
        g.pad(save, 9, 9);
        var lp = new LinearLayout.LayoutParams(g.dp(40), g.dp(40));
        lp.setMargins(g.dp(6), 0, g.dp(10), 0);
        header.addView(save, lp);
        layout.addView(header, -1, g.dp(56));
        stage = new CropCanvas(g);
        stage.changed = this::buttons;
        g.flex(layout, stage);
        var panel = g.box(true);
        panel.setBackground(g.shape(Color.WHITE, 22));
        panel.setGravity(CENTER);
        options = g.box(false);
        panel.addView(options, -1, g.dp(60));
        g.divider(panel, 14);
        var row = g.box(false);
        tools[ROTATE] = tool(row, R.drawable.ic_turn_left, "旋转", () -> select(ROTATE));
        tools[CORRECT] = tool(row, R.drawable.ic_keystone_y, "校正", () -> select(CORRECT));
        tools[CROP] = tool(row, R.drawable.ic_crop, "裁切", () -> select(CROP));
        tools[BLUR] = tool(row, R.drawable.ic_blur, "高斯模糊", () -> select(BLUR));
        tools[PEN] = tool(row, R.drawable.ic_edit, "标记笔", () -> select(PEN));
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
        g.surfaces(0, 0);
        g.root.addView(page);
        select(CROP);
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
                    g.toast("无法编辑这张图片");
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
        mode = next;
        stage.setCropping(mode == CROP);
        stage.drawing = mode == PEN || mode == BLUR && !global;
        stage.blur = mode == BLUR && !global;
        stage.brushSize = mode == PEN ? penSize / 400f : blurSize / 100f;
        stage.setEnabled(!saving && (mode != BLUR || !global && localApplied > 0));
        stage.setContentDescription(mode == PEN ? "标记笔" : mode == BLUR ? "高斯模糊" : "裁切区域");
        stage.invalidate();
        options.getLayoutParams().height = g.dp(stage.blur ? 92 : 60);
        for (int i = 0; i < tools.length; i++) {
            boolean active = i == mode;
            tools[i].setSelected(active);
            tools[i].setBackground(active ? g.shape(Screen.ACTIVE, 16) : null);
            g.tint(tools[i], active ? Screen.BLUE : Screen.INK);
        }
        options.removeAllViews();
        g.pad(options, 10, 0);
        options.setGravity(CENTER);
        switch (mode) {
            case CROP -> ratios();
            case ROTATE -> {
                options.addView(g.button(R.drawable.ic_turn_left, "向左旋转 90 度", () -> rotate(-1)),
                        g.dp(48), g.dp(48));
                g.flex(options, new RotationDial(g, stage));
                options.addView(g.button(R.drawable.ic_turn_right, "向右旋转 90 度", () -> rotate(1)),
                        g.dp(48), g.dp(48));
            }
            case CORRECT -> {
                axis(true, R.drawable.ic_keystone_y, "上下校正");
                axis(false, R.drawable.ic_keystone_x, "左右校正");
                slider();
            }
            case BLUR -> {
                scope(false, "局部");
                scope(true, "全图");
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
                palette.setContentDescription("画笔颜色");
                palette.setBackground(g.shape(0xffd9e2ee, 22));
                palette.setTextColor(stage.color);
                options.addView(palette, g.dp(44), g.dp(44));
                g.taps.bind(palette, v -> {
                    if (saving) return;
                    g.choose("画笔颜色", new String[]{"红色", "黄色", "绿色", "蓝色", "黑色", "白色"}, index -> {
                        var swatch = g.shape(COLORS[index], 11);
                        swatch.setStroke(g.dp(1), 0x26000000);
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
        options.addView(g.button(R.drawable.ic_undo_stroke, "撤销上一笔", () -> {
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
            var title = g.label(intensity ? "强度" : "大小", 13, false);
            title.setGravity(CENTER);
            row.addView(title, g.dp(36), -1);
        }
        var bar = new SeekBar(g);
        bar.setContentDescription(intensity ? "模糊强度" : "笔刷大小");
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
                    g.toast("无法生成模糊效果");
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
        seek.setContentDescription(vertical ? "上下校正" : "左右校正");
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
        var list = g.box(false);
        scroll.addView(list, -2, -1);
        g.flex(options, scroll);
        for (int i = 0; i < RATIOS.length; i++) {
            int index = i;
            int[] pair = RATIOS[i];
            String title = i == 0 ? "自由" : i == 1 ? "原图"
                    : pair[portrait ? 1 : 0] + ":" + pair[portrait ? 0 : 1];
            var chip = g.label(title, 14, i == ratio);
            g.pad(chip, 13, 0);
            chip.setGravity(CENTER);
            chip.setSelected(i == ratio);
            if (i == ratio) {
                chip.setTextColor(Screen.BLUE);
                chip.setBackground(g.shape(Screen.ACTIVE, 16));
                scroll.post(() -> scroll.scrollTo(chip.getLeft() - (scroll.getWidth()-chip.getWidth())/2, 0));
            }
            g.taps.bind(chip, v -> {
                if (preview == null || saving) return;
                ratio = index;
                applyRatio();
            });
            list.addView(chip, -2, g.dp(38));
        }
        var swap = g.button(R.drawable.ic_ratio_swap, "切换横竖比例", () -> {
            if (preview == null || saving) return;
            portrait = !portrait;
            applyRatio();
        });
        g.tint(swap, Screen.BLUE);
        options.addView(swap, g.dp(46), g.dp(46));
    }

    private void applyRatio() {
        int[] pair = RATIOS[ratio];
        float value = ratio == 0 ? 0 : ratio == ORIGINAL_RATIO ? stage.aspect()
                : (float) pair[portrait ? 1 : 0] / pair[portrait ? 0 : 1];
        stage.constrain(value);
        select(CROP);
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
        String copy = item.live() ? "另存为静态图片" : "保存副本";
        var choices = new java.util.ArrayList<String>();
        choices.add(copy);
        if (replace) choices.add("覆盖原片");
        else choices.add("强制覆盖");
        String note = EditedHdr.gain(preview) && stage.edit.marks.global != null
                ? "全局模糊后，图片将以普通亮度保存" : "";
        if (replace && localMotion() && (stage.edit.tenths != 0 || stage.edit.vertical != 0
                || stage.edit.horizontal != 0))
            note = "微调旋转和透视校正仅应用于照片";
        if (item.remote != null || !dest.equals(item.path))
            note += (note.isEmpty() ? "" : "\n") + "副本保存到本机 " + dest;
        if (g.security.locked(g.album) && !g.security.locked(dest))
            note += (note.isEmpty() ? "" : "\n") + "副本不受当前相册锁保护";
        if (!replace) note = forceWarning() + (note.isEmpty() ? "" : "\n" + note);
        g.choose("保存图片", choices.toArray(String[]::new),
                g.menuIcons(R.drawable.ic_copy, R.drawable.ic_edit),
                note.isEmpty() ? null : g.label(note, 15, false), 0, 1, index -> {
            if (index == 0) saveChanges(SaveMode.COPY);
            else if (replace && index == 1) saveChanges(SaveMode.REPLACE);
            else saveChanges(SaveMode.STATIC_REPLACE);
        });
    }

    private String forceWarning() {
        String target = item.remote == null ? "原片" : "服务器原片";
        return ReplacementFiles.staticFormat(item)
                ? "强制覆盖会将" + target + "转为静态图片，可能丢失动态片段、HDR 和部分拍摄信息。"
                : "强制覆盖会将" + target + "转为静态 PNG，丢失动画、图层、RAW 数据和部分拍摄信息。";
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
                error = "原图尺寸过大";
            } catch (OutOfMemoryError exhausted) {
                error = "内存不足，无法保存";
            } catch (Exception failure) {
                error = "保存失败，请检查空间和相册权限";
            }
            String message = error;
            g.runOnUiThread(() -> {
                if (closed) return;
                saving = false;
                if (message == null) {
                    close();
                    g.toast("已保存副本");
                    g.reload();
                } else {
                    failed(message);
                }
            });
        });
    }

    void locationResult(boolean allowed) {
        if (allowed) saveChanges(saveMode);
        else g.toast("未授权读取原始位置，更改未保存");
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
        g.prompt("强制覆盖原片？", g.label(reason + "。\n" + forceWarning(), 16, false),
                "强制覆盖", () -> {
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
        g.toast(saveMode == SaveMode.STATIC_REPLACE ? "已覆盖为静态图片"
                : localMotion() ? "已保存实况照片" : "已保存原片");
        if (item.remote == null) g.reload();
        else g.render();
    }

    void back() {
        if (saving) return;
        if (!stage.edit.changed()) close();
        else g.prompt("放弃编辑？", g.label("更改尚未保存", 16, false), "放弃", () -> {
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
        if (viewer.image != null && viewer.image.getDrawable() != null) viewer.originals.ready();
        preview = null;
    }
}
