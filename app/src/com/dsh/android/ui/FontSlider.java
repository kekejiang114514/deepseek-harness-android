package com.dsh.android.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;

/**
 * 字体大小滑块：一条细线 + 若干刻度 + 白色圆钮，拖到哪里字号就变到哪里。
 * 只在档位之间停靠（相邻档位间距一致），与「字体大小」页面的刻度对应。
 */
public final class FontSlider extends View {

    public interface OnChange {
        void onChanged(int index, String key);
    }

    /** 滑块档位（不含「跟随系统」）。 */
    public static final String[] KEYS = {"tiny", "small", "std", "medium", "large", "xlarge", "huge"};
    public static final String[] LABELS = {"很小", "小", "标准", "偏大", "大", "特大", "超大"};
    private static final float[] SCALES = {0.85f, 0.93f, 1f, 1.10f, 1.22f, 1.36f, 1.55f};

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;
    private int index = 2;
    private OnChange listener;

    public FontSlider(Context c) {
        super(c);
        density = c.getResources().getDisplayMetrics().density;
        setClickable(true);
    }

    public static int indexOf(String key) {
        for (int i = 0; i < KEYS.length; i++) {
            if (KEYS[i].equals(key)) return i;
        }
        return 2;
    }

    public static float scaleAt(int i) {
        return SCALES[Math.max(0, Math.min(SCALES.length - 1, i))];
    }

    public static String keyAt(int i) {
        return KEYS[Math.max(0, Math.min(KEYS.length - 1, i))];
    }

    public static String labelAt(int i) {
        return LABELS[Math.max(0, Math.min(LABELS.length - 1, i))];
    }

    public void setIndex(int i) {
        index = Math.max(0, Math.min(KEYS.length - 1, i));
        invalidate();
    }

    public int index() { return index; }

    public void setOnChangeListener(OnChange l) { listener = l; }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec);
        setMeasuredDimension(w, (int) (46 * density));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float inset = 18 * density;
        float cy = getHeight() * 0.58f;
        float left = inset;
        float right = getWidth() - inset;
        float span = KEYS.length - 1;

        // 轨道
        paint.setColor(Theme.border());
        paint.setStrokeWidth(2 * density);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        canvas.drawLine(left, cy, right, cy, paint);
        paint.setStyle(Paint.Style.FILL);

        // 刻度
        paint.setColor(Theme.caption());
        for (int i = 0; i < KEYS.length; i++) {
            float x = left + (right - left) * (i / span);
            canvas.drawCircle(x, cy, 1.6f * density, paint);
        }

        // 圆钮
        float kx = left + (right - left) * (index / span);
        paint.setColor(0x33000000);
        canvas.drawCircle(kx, cy + 1 * density, 13 * density, paint);
        paint.setColor(0xFFFFFFFF);
        canvas.drawCircle(kx, cy, 12 * density, paint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_MOVE: {
                getParent().requestDisallowInterceptTouchEvent(true);
                float inset = 18 * density;
                float usable = getWidth() - inset * 2;
                if (usable <= 0) return true;
                float frac = (e.getX() - inset) / usable;
                int i = Math.round(frac * (KEYS.length - 1));
                i = Math.max(0, Math.min(KEYS.length - 1, i));
                if (i != index) {
                    index = i;
                    invalidate();
                    if (listener != null) listener.onChanged(i, KEYS[i]);
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                getParent().requestDisallowInterceptTouchEvent(false);
                performClick();
                return true;
        }
        return super.onTouchEvent(e);
    }

    @Override
    public boolean performClick() {
        super.performClick();
        return true;
    }
}
