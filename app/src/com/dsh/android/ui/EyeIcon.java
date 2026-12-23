package com.dsh.android.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

/**
 * 显示/隐藏密钥的眼睛图标，自绘的线条风格。
 * open = true 画睁眼，false 画带斜线的闭眼。
 */
public final class EyeIcon extends View {

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private boolean open = false;

    public EyeIcon(Context ctx) {
        super(ctx);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setColor(Theme.caption());
        setClickable(true);
        setPadding(0, 0, 0, 0);
    }

    public void setOpen(boolean open) {
        if (this.open == open) return;
        this.open = open;
        invalidate();
    }

    public boolean isOpen() { return open; }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        setMeasuredDimension(dp(26), dp(26));
    }

    private int dp(float v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        float cx = w / 2f, cy = h / 2f;
        float rx = w * 0.42f, ry = h * 0.30f;
        paint.setStrokeWidth(Math.max(2f, dp(1.6f)));
        paint.setColor(open ? Theme.link() : Theme.caption());

        // 眼眶
        path.reset();
        path.moveTo(cx - rx, cy);
        path.quadTo(cx, cy - ry * 2f, cx + rx, cy);
        path.quadTo(cx, cy + ry * 2f, cx - rx, cy);
        path.close();
        c.drawPath(path, paint);

        if (open) {
            // 瞳孔
            paint.setStyle(Paint.Style.FILL);
            c.drawCircle(cx, cy, Math.min(w, h) * 0.13f, paint);
            paint.setStyle(Paint.Style.STROKE);
        } else {
            // 斜线：表示已隐藏
            float d = Math.min(w, h) * 0.36f;
            c.drawLine(cx - d, cy + d, cx + d, cy - d, paint);
        }
    }
}
