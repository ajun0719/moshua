package com.ajun.einkflash;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DiscretePathEffect;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/**
 * 画板视图：以当前取景图（552×768）为背景，在上面用四色粒子墨水画画、写文案。
 * 结构：背景位图 + 透明叠加层（笔画）+ 文字条目列表；撤销/重做保存叠加层与文字的快照。
 * 所有坐标以面板像素（552×768）计，视图只负责等比缩放显示，合成就按面板尺寸 1:1 落盘。
 */
public final class EditorView extends View {
    public static final int TOOL_PEN = 0;
    public static final int TOOL_MARKER = 1;
    public static final int TOOL_CRAYON = 2;
    public static final int TOOL_ERASER = 3;
    public static final int TOOL_LINE = 4;
    public static final int TOOL_RECT = 5;
    public static final int TOOL_TEXT = 6;

    private static final int PANEL_W = PanelProtocol.WIDTH;
    private static final int PANEL_H = PanelProtocol.HEIGHT;
    private static final int MAX_HISTORY = 8;
    private static final float LINE_HEIGHT = 1.28f;

    public interface Listener {
        /** 工具/选中/撤销栈变化，界面据此刷新按钮。 */
        void onStateChanged();

        /** 文字工具：点到已有文字（existing != null）或空白处（existing == null，x/y 为落点）。 */
        void onTextTap(float x, float y, TextItem existing);
    }

    /** 一条文字：面板坐标里的左上角 (x, y)、字号（面板像素）、颜色（四色之一）、是否粗体，支持 \n 多行。 */
    public static final class TextItem {
        public String text;
        public float x, y;
        public int color;
        public float size;
        public boolean bold;

        public TextItem(String text, float x, float y, int color, float size, boolean bold) {
            this.text = text;
            this.x = x;
            this.y = y;
            this.color = color;
            this.size = size;
            this.bold = bold;
        }

        TextItem copy() {
            return new TextItem(text, x, y, color, size, bold);
        }
    }

    private static final class Snapshot {
        final Bitmap layer;
        final List<TextItem> texts;

        Snapshot(Bitmap layer, List<TextItem> texts) {
            this.layer = layer;
            this.texts = texts;
        }
    }

    private Bitmap background;
    private Bitmap layer;
    private Canvas layerCanvas;
    private final List<TextItem> texts = new ArrayList<>();
    private final List<Snapshot> undoStack = new ArrayList<>();
    private final List<Snapshot> redoStack = new ArrayList<>();
    private Listener listener;

    private int tool = TOOL_PEN;
    private int inkColor = 0xff000000;
    private float strokeSize = 10f;
    private TextItem selected;

    private final RectF dst = new RectF();
    private float scale = 1f;

    // 手势状态
    private int gesture;          // 0 无，1 笔画，2 形状，3 拖动文字
    private boolean dragActive;
    private float downX, downY, lastX, lastY;
    private float shapeX1, shapeY1;
    private float origX, origY;
    private boolean moved;
    private TextItem dragItem;

    public EditorView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setFocusable(true);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setBackground(Bitmap bmp) {
        this.background = bmp;
        ensureLayer();
        invalidate();
    }

    private void ensureLayer() {
        if (layer == null) {
            layer = Bitmap.createBitmap(PANEL_W, PANEL_H, Bitmap.Config.ARGB_8888);
            layerCanvas = new Canvas(layer);
        }
    }

    // ─────────────────────────── 外部控制 ───────────────────────────

    public void setTool(int tool) {
        this.tool = tool;
        if (tool != TOOL_TEXT) {
            selected = null;
        }
        notifyState();
        invalidate();
    }

    public void setInkColor(int color) {
        this.inkColor = color;
    }

    public void setStrokeSize(float size) {
        this.strokeSize = size;
    }

    public boolean canUndo() { return !undoStack.isEmpty(); }

    public boolean canRedo() { return !redoStack.isEmpty(); }

    public TextItem getSelected() { return selected; }

    public boolean hasSelection() { return selected != null; }

    public void undo() {
        if (undoStack.isEmpty()) return;
        redoStack.add(new Snapshot(layer.copy(Bitmap.Config.ARGB_8888, true), copyTexts()));
        restore(undoStack.remove(undoStack.size() - 1));
    }

    public void redo() {
        if (redoStack.isEmpty()) return;
        undoStack.add(new Snapshot(layer.copy(Bitmap.Config.ARGB_8888, true), copyTexts()));
        restore(redoStack.remove(redoStack.size() - 1));
    }

    public void clearAll() {
        pushUndo();
        layer.eraseColor(Color.TRANSPARENT);
        texts.clear();
        selected = null;
        notifyState();
        invalidate();
    }

    /** 点「完成」时调用：背景 + 叠加层 + 文字，合成 552×768 的新图片。 */
    public Bitmap composite() {
        Bitmap out = background.copy(Bitmap.Config.ARGB_8888, true);
        Canvas c = new Canvas(out);
        c.drawBitmap(layer, 0, 0, null);
        for (TextItem item : texts) drawTextToPanel(c, item);
        return out;
    }

    /** 新建文字（activity 弹框确认后调用）。 */
    public void addText(TextItem item) {
        pushUndo();
        float[] size = measurePanel(item);
        item.x = clamp(item.x - size[0] / 2f, 0, PANEL_W - size[0]);
        item.y = clamp(item.y - size[1] / 2f, 0, PANEL_H - size[1]);
        texts.add(item);
        selected = item;
        notifyState();
        invalidate();
    }

    /** 修改或删除选中的文字（activity 弹框确认后调用；del=true 表示删除）。 */
    public void applyTextEdit(TextItem item, String text, float size, boolean bold, int color, boolean del) {
        if (item == null) return;
        pushUndo();
        if (del) {
            texts.remove(item);
            if (selected == item) selected = null;
        } else {
            item.text = text;
            item.size = size;
            item.bold = bold;
            item.color = color;
        }
        notifyState();
        invalidate();
    }

    // ─────────────────────────── 历史 ───────────────────────────

    private void pushUndo() {
        ensureLayer();
        undoStack.add(new Snapshot(layer.copy(Bitmap.Config.ARGB_8888, true), copyTexts()));
        if (undoStack.size() > MAX_HISTORY) undoStack.remove(0);
        redoStack.clear();
    }

    private List<TextItem> copyTexts() {
        List<TextItem> copy = new ArrayList<>(texts.size());
        for (TextItem item : texts) copy.add(item.copy());
        return copy;
    }

    private void restore(Snapshot snap) {
        layer = snap.layer.copy(Bitmap.Config.ARGB_8888, true);
        layerCanvas = new Canvas(layer);
        texts.clear();
        for (TextItem item : snap.texts) texts.add(item.copy());
        selected = null;
        notifyState();
        invalidate();
    }

    private void notifyState() {
        if (listener != null) listener.onStateChanged();
    }

    // ─────────────────────────── 绘制 ───────────────────────────

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        float sc = Math.min(w / (float) PANEL_W, h / (float) PANEL_H);
        float dw = PANEL_W * sc, dh = PANEL_H * sc;
        dst.set((w - dw) / 2f, (h - dh) / 2f, (w + dw) / 2f, (h + dh) / 2f);
        scale = sc;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawColor(0xff141a17);
        if (background == null || layer == null) return;
        Paint filter = new Paint(Paint.FILTER_BITMAP_FLAG);
        canvas.drawBitmap(background, null, dst, filter);
        canvas.drawBitmap(layer, null, dst, filter);

        // 文字（视图坐标）
        float saved = scale;
        canvas.save();
        canvas.translate(dst.left, dst.top);
        for (TextItem item : texts) drawText(item, canvas, saved, 0f, 0f);
        if (selected != null) {
            Paint box = new Paint(Paint.ANTI_ALIAS_FLAG);
            box.setStyle(Paint.Style.STROKE);
            box.setColor(0xff2e6b4f);
            box.setStrokeWidth(2.5f);
            box.setPathEffect(new android.graphics.DashPathEffect(new float[]{6, 5}, 0));
            float[] r = measurePanel(selected);
            canvas.drawRect(selected.x * saved - 6f, selected.y * saved - 6f,
                    (selected.x + r[0]) * saved + 6f, (selected.y + r[1]) * saved + 6f, box);
        }
        // 形状预览
        if (gesture == 2) {
            Paint p = shapePaint(tool);
            float x0 = Math.min(downX, lastX) * saved, y0 = Math.min(downY, lastY) * saved;
            float x1 = Math.max(downX, lastX) * saved, y1 = Math.max(downY, lastY) * saved;
            if (tool == TOOL_LINE) canvas.drawLine(downX * saved, downY * saved, lastX * saved, lastY * saved, p);
            else canvas.drawRect(x0, y0, x1, y1, p);
        }
        canvas.restore();
    }

    private void drawText(TextItem item, Canvas canvas, float sc, float ox, float oy) {
        Paint paint = textPaint(item, sc);
        Paint.FontMetrics fm = paint.getFontMetrics();
        String[] lines = item.text.split("\n", -1);
        float lh = item.size * LINE_HEIGHT;
        for (int i = 0; i < lines.length; i++) {
            canvas.drawText(lines[i], ox + item.x * sc, oy + (item.y + i * lh) * sc - fm.ascent, paint);
        }
    }

    private void drawTextToPanel(Canvas canvas, TextItem item) {
        drawText(item, canvas, 1f, 0f, 0f);
    }

    private static Paint textPaint(TextItem item, float sc) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(item.color);
        p.setTextSize(item.size * sc);
        p.setTypeface(item.bold ? Typeface.create(Typeface.DEFAULT, Typeface.BOLD) : Typeface.DEFAULT);
        return p;
    }

    /** 返回 {宽, 高}（面板像素）。 */
    private static float[] measurePanel(TextItem item) {
        Paint p = textPaint(item, 1f);
        String[] lines = item.text.split("\n", -1);
        float w = 0;
        for (String line : lines) w = Math.max(w, p.measureText(line));
        float h = lines.length * item.size * LINE_HEIGHT;
        return new float[]{w, h};
    }

    // ─────────────────────────── 工具画笔 ───────────────────────────

    private Paint strokePaint(int which) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(which == TOOL_MARKER ? Paint.Cap.SQUARE : Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
        p.setColor(inkColor);
        float w = strokeSize;
        if (which == TOOL_MARKER) w *= 1.6f;
        if (which == TOOL_ERASER) {
            w *= 1.5f;
            p.setColor(Color.TRANSPARENT);
            p.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));
        }
        if (which == TOOL_CRAYON) p.setPathEffect(new DiscretePathEffect(4.5f, 1.6f));
        p.setStrokeWidth(w);
        return p;
    }

    private Paint shapePaint(int which) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStyle(Paint.Style.STROKE);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
        p.setColor(inkColor);
        float w = strokeSize;
        if (which == TOOL_MARKER) w *= 1.6f;
        p.setStrokeWidth(w);
        return p;
    }

    // ─────────────────────────── 触摸 ───────────────────────────

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (background == null || layer == null) return false;
        float px = clamp((event.getX() - dst.left) / scale, 0, PANEL_W);
        float py = clamp((event.getY() - dst.top) / scale, 0, PANEL_H);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = lastX = px;
                downY = lastY = py;
                moved = false;
                dragActive = false;
                if (tool == TOOL_TEXT) {
                    dragItem = hitText(px, py);
                    selected = dragItem;
                    if (dragItem != null) {
                        origX = dragItem.x;
                        origY = dragItem.y;
                    }
                    gesture = 0;
                    notifyState();
                    invalidate();
                } else {
                    selected = null;
                    ensureLayer();
                    pushUndo();
                    if (tool == TOOL_LINE || tool == TOOL_RECT) {
                        gesture = 2;
                        shapeX1 = px;
                        shapeY1 = py;
                    } else {
                        gesture = 1;
                        Paint p = strokePaint(tool);
                        layerCanvas.drawLine(px, py, px + 0.01f, py, p);
                        invalidate();
                    }
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                if (tool == TOOL_TEXT) {
                    if (dragItem != null) {
                        float dx = px - downX, dy = py - downY;
                        if (!moved && (Math.abs(dx) > 2.5f || Math.abs(dy) > 2.5f)) {
                            pushUndo();
                            moved = true;
                        }
                        if (moved) {
                            dragItem.x = clamp(origX + dx, -40, PANEL_W - 20);
                            dragItem.y = clamp(origY + dy, -20, PANEL_H - 10);
                            invalidate();
                        }
                    }
                    lastX = px;
                    lastY = py;
                } else if (gesture == 1) {
                    layerCanvas.drawLine(lastX, lastY, px, py, strokePaint(tool));
                    lastX = px;
                    lastY = py;
                    invalidate();
                } else if (gesture == 2) {
                    lastX = px;
                    lastY = py;
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (tool == TOOL_TEXT) {
                    if (dragItem == null) {
                        if (listener != null) listener.onTextTap(px, py, null);
                    } else if (moved) {
                        notifyState();
                    } else {
                        if (listener != null) listener.onTextTap(px, py, dragItem);
                    }
                    dragItem = null;
                    gesture = 0;
                } else if (gesture == 2) {
                    Paint p = shapePaint(tool);
                    if (tool == TOOL_LINE) {
                        layerCanvas.drawLine(downX, downY, px, py, p);
                    } else {
                        layerCanvas.drawRect(Math.min(downX, px), Math.min(downY, py),
                                Math.max(downX, px), Math.max(downY, py), p);
                    }
                    gesture = 0;
                    invalidate();
                } else {
                    gesture = 0;
                }
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }

    private TextItem hitText(float px, float py) {
        for (int i = texts.size() - 1; i >= 0; i--) {
            TextItem item = texts.get(i);
            float[] r = measurePanel(item);
            float pad = 6;
            if (px >= item.x - pad && px <= item.x + r[0] + pad && py >= item.y - pad && py <= item.y + r[1] + pad) {
                return item;
            }
        }
        return null;
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
