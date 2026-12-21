package com.manualcam.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;

/** Camada sobre o preview: quadrado de foco, grade, histograma e indicador de trava AF/AE. */
public class FocusOverlayView extends View {

    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float dp;

    private boolean grid = false;
    private float[] hist = null;
    private float prevW = 0f, prevH = 0f;

    private boolean focusVisible = false;
    private boolean focusLocked = false;
    private float fx, fy;
    private long focusStart;

    public FocusOverlayView(Context c) { this(c, null); }
    public FocusOverlayView(Context c, AttributeSet a) { this(c, a, 0); }
    public FocusOverlayView(Context c, AttributeSet a, int s) {
        super(c, a, s);
        dp = c.getResources().getDisplayMetrics().density;
        line.setStyle(Paint.Style.STROKE);
        text.setColor(0xFFFFD60A);
        text.setTextSize(11f * dp);
        text.setTextAlign(Paint.Align.CENTER);
        text.setFakeBoldText(true);
    }

    /** Área ocupada pelo preview (a grade e o histograma se baseiam nela). */
    public void setPreviewSize(int w, int h) {
        prevW = w;
        prevH = h;
        invalidate();
    }

    public void setGrid(boolean on) { grid = on; invalidate(); }

    public void setHist(float[] bins) {
        hist = bins;
        postInvalidate();
    }

    public void showFocus(float x, float y, boolean locked) {
        fx = x;
        fy = y;
        focusLocked = locked;
        focusVisible = true;
        focusStart = SystemClock.uptimeMillis();
        postInvalidateOnAnimation();
    }

    public void setLocked(boolean locked) {
        focusLocked = locked;
        if (locked) focusVisible = true;
        focusStart = SystemClock.uptimeMillis();
        postInvalidateOnAnimation();
    }

    public void hideFocus() {
        focusVisible = false;
        focusLocked = false;
        postInvalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = prevW > 0 ? prevW : getWidth();
        float h = prevH > 0 ? prevH : getHeight();

        if (grid) {
            line.setColor(0x66FFFFFF);
            line.setStrokeWidth(1f * dp);
            for (int i = 1; i <= 2; i++) {
                canvas.drawLine(w * i / 3f, 0f, w * i / 3f, h, line);
                canvas.drawLine(0f, h * i / 3f, w, h * i / 3f, line);
            }
        }

        if (hist != null) {
            float hw = 120f * dp, hh = 56f * dp;
            float left = 10f * dp, top = 56f * dp;
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(0x88000000);
            canvas.drawRect(left, top, left + hw, top + hh, fill);
            fill.setColor(0xCCFFFFFF);
            float bw = hw / hist.length;
            for (int i = 0; i < hist.length; i++) {
                float bh = hist[i] * (hh - 4f * dp);
                canvas.drawRect(left + i * bw, top + hh - bh - 2f * dp, left + (i + 1) * bw, top + hh - 2f * dp, fill);
            }
        }

        if (focusVisible) {
            long age = SystemClock.uptimeMillis() - focusStart;
            boolean animating = true;
            float alpha = 1f;
            if (!focusLocked) {
                if (age > 1600) { focusVisible = false; return; }
                if (age > 1200) alpha = 1f - (age - 1200) / 400f;
            }
            float scale = age < 220 ? 1.35f - 0.35f * (age / 220f) : 1f;
            float half = 38f * dp * scale;
            int color = focusLocked ? 0xFFFFD60A : 0xFFFFFFFF;
            line.setColor(color);
            line.setAlpha((int) (255 * alpha));
            line.setStrokeWidth(2f * dp);
            canvas.drawRect(fx - half, fy - half, fx + half, fy + half, line);
            if (focusLocked) {
                text.setAlpha(255);
                canvas.drawText("AE/AF BLOQUEADO", fx, fy - half - 6f * dp, text);
            }
            if (animating) postInvalidateOnAnimation();
        }
    }
}
