package com.ajun.einkflash;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

/**
 * 构图取景框：固定 552:768 比例，单指拖动、双指缩放（×1–×4，基准为「铺满」），
 * 九宫格辅助线；框内即墨水屏最终看到的范围。缩放/中心由 CropActivity 回传给 MainActivity 做面积平均采样。
 */
public final class CropView extends View {
    public interface Listener {
        void onChanged(float zoom);
    }

    private Bitmap bitmap;
    private float cx = 0.5f, cy = 0.5f, zoom = 1f;
    private float lastX, lastY;
    private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix matrix = new Matrix();
    private ScaleGestureDetector scaleDetector;
    private Listener listener;

    public CropView(Context context, AttributeSet attrs) {
        super(context, attrs);
        float d = context.getResources().getDisplayMetrics().density;
        gridPaint.setColor(0x99FFFFFF);
        gridPaint.setStrokeWidth(1f * d);
        borderPaint.setColor(0xFF2E6B4F);
        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(2f * d);
        scaleDetector = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                zoom = clamp(zoom * detector.getScaleFactor(), 1f, 4f);
                clampCenter();
                notifyChanged();
                invalidate();
                return true;
            }
        });
    }

    public void setBitmap(Bitmap b) {
        bitmap = b;
        requestLayout();
        invalidate();
    }

    public void setState(float centerX, float centerY, float zoomValue) {
        cx = clamp(centerX, 0f, 1f);
        cy = clamp(centerY, 0f, 1f);
        zoom = clamp(zoomValue, 1f, 4f);
        clampCenter();
        notifyChanged();
        invalidate();
    }

    public void setListener(Listener l) {
        listener = l;
        if (listener != null) listener.onChanged(zoom);
    }

    public float getCx() { return cx; }
    public float getCy() { return cy; }
    public float getZoom() { return zoom; }

    public void reset() {
        cx = 0.5f;
        cy = 0.5f;
        zoom = 1f;
        notifyChanged();
        invalidate();
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec), h = MeasureSpec.getSize(heightSpec);
        if (w == 0) w = (int) (300 * getResources().getDisplayMetrics().density);
        if (h == 0) h = (int) (w * 768f / 552f);
        int targetW = w, targetH = (int) Math.floor(targetW * 768f / 552f + 0.5f);
        if (targetH > h) {
            targetH = h;
            targetW = (int) Math.floor(targetH * 552f / 768f + 0.5f);
        }
        setMeasuredDimension(Math.max(1, targetW), Math.max(1, targetH));
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        clampCenter();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int vw = getWidth(), vh = getHeight();
        canvas.drawColor(0xFFFFFFFF);
        if (bitmap == null || vw == 0 || vh == 0) return;
        float s = currentScale();
        float tx = vw / 2f - cx * bitmap.getWidth() * s;
        float ty = vh / 2f - cy * bitmap.getHeight() * s;
        matrix.setScale(s, s);
        matrix.postTranslate(tx, ty);
        canvas.drawBitmap(bitmap, matrix, bitmapPaint);
        for (int i = 1; i <= 2; i++) {
            float gx = vw * i / 3f, gy = vh * i / 3f;
            canvas.drawLine(gx, 0, gx, vh, gridPaint);
            canvas.drawLine(0, gy, vw, gy, gridPaint);
        }
        canvas.drawRect(0, 0, vw - 1, vh - 1, borderPaint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (bitmap == null) return false;
        scaleDetector.onTouchEvent(event);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                lastX = event.getX();
                lastY = event.getY();
                break;
            case MotionEvent.ACTION_MOVE:
                if (!scaleDetector.isInProgress() && event.getPointerCount() == 1) {
                    float x = event.getX(), y = event.getY();
                    float dx = x - lastX, dy = y - lastY;
                    lastX = x;
                    lastY = y;
                    float s = currentScale();
                    cx -= dx / (bitmap.getWidth() * s);
                    cy -= dy / (bitmap.getHeight() * s);
                    clampCenter();
                    notifyChanged();
                    invalidate();
                } else {
                    lastX = event.getX();
                    lastY = event.getY();
                }
                break;
            case MotionEvent.ACTION_POINTER_UP:
                lastX = event.getX(0);
                lastY = event.getY(0);
                break;
            default:
                break;
        }
        return true;
    }

    private float currentScale() {
        int vw = Math.max(1, getWidth()), vh = Math.max(1, getHeight());
        float base = Math.max(vw / (float) bitmap.getWidth(), vh / (float) bitmap.getHeight());
        return base * zoom;
    }

    /** 画面始终盖满取景框：可见半宽/半高（图片比例）越小，中心可移动范围越大。 */
    private void clampCenter() {
        int vw = getWidth(), vh = getHeight();
        if (bitmap == null || vw == 0 || vh == 0) return;
        float s = currentScale();
        float halfW = (vw / 2f) / (bitmap.getWidth() * s);
        float halfH = (vh / 2f) / (bitmap.getHeight() * s);
        cx = halfW >= 0.5f ? 0.5f : clamp(cx, halfW, 1f - halfW);
        cy = halfH >= 0.5f ? 0.5f : clamp(cy, halfH, 1f - halfH);
    }

    private void notifyChanged() {
        if (listener != null) listener.onChanged(zoom);
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
