package com.hiweny.geminiagent;

import android.animation.ObjectAnimator;
import android.animation.PropertyValuesHolder;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.os.Build;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;


public class FloatingBallView extends View {

    public interface Listener { void onTap(); }

    private static final int WIN_DP = 60;
    private static final int EDGE_DP = 0;

    private final float density;
    private final int winSize;
    private final int touchSlop;
    private final SharedPreferences prefs;
    private final WindowManager wm;
    private final WindowManager.LayoutParams lp;
    private final Listener listener;

    private Bitmap sprite;
    private ObjectAnimator breath;
    private boolean busy = false;

    private float downRawX, downRawY;
    private int downLpX, downLpY;
    private boolean dragging = false;
    private boolean moved = false;

    public FloatingBallView(Context ctx, Listener listener) {
        super(ctx);
        this.listener = listener;
        this.density = ctx.getResources().getDisplayMetrics().density;
        this.winSize = (int) (WIN_DP * density);
        this.touchSlop = ViewConfiguration.get(ctx).getScaledTouchSlop();
        this.prefs = ctx.getSharedPreferences("geminiagent", Context.MODE_PRIVATE);
        this.wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);

        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        lp = new WindowManager.LayoutParams(winSize, winSize, type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        int defX = ctx.getResources().getDisplayMetrics().widthPixels - winSize - (int) (EDGE_DP * density);
        lp.x = prefs.getInt("ball_x", defX);
        lp.y = prefs.getInt("ball_y", (int) (200 * density));
        setPivotX(winSize / 2f);
        setPivotY(winSize / 2f);
    }

    public WindowManager.LayoutParams params() { return lp; }

    
    public void setBusy(boolean b) {
        if (busy == b) return;
        busy = b;
        applyBreath();
    }

    private void applyBreath() {
        if (breath != null) { breath.cancel(); breath = null; }
        if (!busy) {

            setAlpha(1f); setScaleX(1f); setScaleY(1f);
            return;
        }
        breath = ObjectAnimator.ofPropertyValuesHolder(this,
                PropertyValuesHolder.ofFloat("alpha", 0.84f, 1f),
                PropertyValuesHolder.ofFloat("scaleX", 0.965f, 1.035f),
                PropertyValuesHolder.ofFloat("scaleY", 0.965f, 1.035f));
        breath.setDuration(1400L);
        breath.setRepeatMode(ObjectAnimator.REVERSE);
        breath.setRepeatCount(ObjectAnimator.INFINITE);
        breath.start();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        buildSprite(w, h);
    }

    @Override
    protected void onDetachedFromWindow() {
        if (breath != null) { breath.cancel(); breath = null; }
        super.onDetachedFromWindow();
    }

    

    private void buildSprite(int w, int h) {
        if (w <= 0 || h <= 0) return;
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        float cx = w / 2f, cy = h / 2f;
        float min = Math.min(w, h);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);


        RadialGradient glow = new RadialGradient(cx, cy, min * 0.5f,
                new int[]{ 0x66FFD86B, 0x26FFC24B, 0x00FFC24B },
                new float[]{ 0f, 0.5f, 1f }, Shader.TileMode.CLAMP);
        p.setShader(glow);
        p.setStyle(Paint.Style.FILL);
        c.drawCircle(cx, cy, min * 0.5f, p);


        float R = min * 0.30f;
        Path star = sparkle(cx, cy, R, 0.16f);
        LinearGradient lg = new LinearGradient(cx - R, cy - R, cx + R, cy + R,
                new int[]{ 0xFFFFFFFF, 0xFFFFE9A8, 0xFFFFC24B },
                new float[]{ 0f, 0.45f, 1f }, Shader.TileMode.CLAMP);
        p.setShader(lg);
        c.drawPath(star, p);


        p.setShader(null);
        p.setColor(0xE6FFFFFF);
        c.drawPath(sparkle(cx, cy, R * 0.52f, 0.24f), p);


        p.setColor(0xCCFFFFFF);
        c.drawPath(sparkle(cx + R * 1.20f, cy - R * 1.05f, R * 0.20f, 0.20f), p);
        p.setColor(0x99FFFFFF);
        c.drawPath(sparkle(cx - R * 1.14f, cy + R * 0.98f, R * 0.14f, 0.20f), p);

        sprite = bmp;
        invalidate();
    }

    
    private static Path sparkle(float cx, float cy, float r, float k) {
        float q = r * k;
        Path p = new Path();
        p.moveTo(cx, cy - r);
        p.quadTo(cx + q, cy - q, cx + r, cy);
        p.quadTo(cx + q, cy + q, cx, cy + r);
        p.quadTo(cx - q, cy + q, cx - r, cy);
        p.quadTo(cx - q, cy - q, cx, cy - r);
        p.close();
        return p;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (sprite == null) return;
        canvas.drawBitmap(sprite, 0f, 0f, null);
    }

    

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downRawX = e.getRawX(); downRawY = e.getRawY();
                downLpX = lp.x; downLpY = lp.y;
                dragging = true; moved = false;
                return true;
            case MotionEvent.ACTION_MOVE:
                if (!dragging) return true;
                float dx = e.getRawX() - downRawX, dy = e.getRawY() - downRawY;
                if (!moved && (Math.abs(dx) > touchSlop || Math.abs(dy) > touchSlop)) moved = true;
                if (moved) {
                    lp.x = (int) (downLpX + dx);
                    lp.y = (int) (downLpY + dy);
                    clampSelf();
                    try { wm.updateViewLayout(this, lp); } catch (Exception ignored) {}
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                if (moved) {
                    snapToEdge();
                    prefs.edit().putInt("ball_x", lp.x).putInt("ball_y", lp.y).apply();
                } else if (listener != null) {
                    listener.onTap();
                }
                return true;
            default:
                return super.onTouchEvent(e);
        }
    }

    private int screenW() { return getResources().getDisplayMetrics().widthPixels; }
    private int screenH() { return getResources().getDisplayMetrics().heightPixels; }

    private void clampSelf() {
        int sw = screenW(), sh = screenH();
        if (lp.x < 0) lp.x = 0;
        if (lp.y < 0) lp.y = 0;
        if (lp.x > sw - winSize) lp.x = sw - winSize;
        if (lp.y > sh - winSize) lp.y = sh - winSize;
    }

    
    private void snapToEdge() {
        int edge = (int) (EDGE_DP * density);
        int centerX = lp.x + winSize / 2;
        lp.x = centerX < screenW() / 2 ? edge : screenW() - winSize - edge;
        clampSelf();
        try { wm.updateViewLayout(this, lp); } catch (Exception ignored) {}
        invalidate();
    }
}
