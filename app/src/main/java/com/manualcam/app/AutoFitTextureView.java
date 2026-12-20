package com.manualcam.app;

import android.content.Context;
import android.util.AttributeSet;
import android.view.TextureView;

/** TextureView que mantém uma proporção fixa (largura total, altura calculada). */
public class AutoFitTextureView extends TextureView {
    private int ratioW = 0, ratioH = 0;

    public AutoFitTextureView(Context c) { this(c, null); }
    public AutoFitTextureView(Context c, AttributeSet a) { this(c, a, 0); }
    public AutoFitTextureView(Context c, AttributeSet a, int s) { super(c, a, s); }

    public void setAspectRatio(int w, int h) {
        ratioW = w;
        ratioH = h;
        requestLayout();
    }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        super.onMeasure(wSpec, hSpec);
        int w = MeasureSpec.getSize(wSpec);
        int h = MeasureSpec.getSize(hSpec);
        if (ratioW == 0 || ratioH == 0) setMeasuredDimension(w, h);
        else setMeasuredDimension(w, w * ratioH / ratioW);
    }
}
