package com.max2idea.android.limbo.vnc;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.view.MotionEvent;
import android.view.View;

/**
 * Renders the RFB framebuffer into a letterboxed view and forwards touch
 * gestures as absolute pointer events (QEMU usb-tablet).
 */
public class VncView extends View {

    public interface InputListener {
        void onPointer(int mask, int x, int y);

        void onGestureEnd();
    }

    private Bitmap bitmap;
    private int fbWidth;
    private int fbHeight;
    private final Rect dst = new Rect();
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
    private InputListener inputListener;
    private int pressMask = 1;

    public VncView(Context context) {
        super(context);
        setBackgroundColor(Color.BLACK);
        setFocusable(false);
    }

    public void setInputListener(InputListener listener) {
        this.inputListener = listener;
    }

    public void setPressMask(int mask) {
        this.pressMask = mask;
    }

    public void setFramebuffer(int width, int height) {
        if (width <= 0 || height <= 0) {
            return;
        }
        if (bitmap != null && (bitmap.getWidth() != width || bitmap.getHeight() != height)) {
            bitmap.recycle();
            bitmap = null;
        }
        if (bitmap == null) {
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        }
        fbWidth = width;
        fbHeight = height;
        computeDst(getWidth(), getHeight());
        invalidate();
    }

    public void update(int[] pixels, int width, int height) {
        if (bitmap == null || fbWidth != width || fbHeight != height) {
            setFramebuffer(width, height);
        }
        if (bitmap != null) {
            bitmap.setPixels(pixels, 0, width, 0, 0, width, height);
            invalidate();
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        computeDst(w, h);
    }

    private void computeDst(int viewWidth, int viewHeight) {
        if (fbWidth <= 0 || fbHeight <= 0 || viewWidth <= 0 || viewHeight <= 0) {
            dst.setEmpty();
            return;
        }
        float scale = Math.min(viewWidth / (float) fbWidth, viewHeight / (float) fbHeight);
        int width = Math.round(fbWidth * scale);
        int height = Math.round(fbHeight * scale);
        int left = (viewWidth - width) / 2;
        int top = (viewHeight - height) / 2;
        dst.set(left, top, left + width, top + height);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (bitmap == null || dst.isEmpty()) {
            return;
        }
        canvas.drawBitmap(bitmap, null, dst, paint);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (inputListener == null || bitmap == null) {
            return false;
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                inputListener.onPointer(pressMask, toFbX(event.getX()), toFbY(event.getY()));
                return true;
            case MotionEvent.ACTION_MOVE:
                inputListener.onPointer(pressMask, toFbX(event.getX()), toFbY(event.getY()));
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                inputListener.onPointer(0, toFbX(event.getX()), toFbY(event.getY()));
                inputListener.onGestureEnd();
                return true;
            default:
                return true;
        }
    }

    private int toFbX(float x) {
        if (dst.width() <= 0) {
            return 0;
        }
        int value = (int) ((x - dst.left) * fbWidth / (float) dst.width());
        return Math.max(0, Math.min(fbWidth - 1, value));
    }

    private int toFbY(float y) {
        if (dst.height() <= 0) {
            return 0;
        }
        int value = (int) ((y - dst.top) * fbHeight / (float) dst.height());
        return Math.max(0, Math.min(fbHeight - 1, value));
    }
}
