package re.keowu.kurumi.emulator;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

import java.util.Arrays;

/**
 * Full-screen guest display with live touch.
 *
 * A render thread copies each new guest frame from the shared RGBA mapping
 * into one reused Bitmap and draws it scaled on a hardware canvas, so frames
 * reach the panel as soon as QEMU publishes them (the old ImageView path
 * allocated a Bitmap per frame on a 40 ms poll and redrew through layout).
 */
final class GuestScreen extends SurfaceView implements SurfaceHolder.Callback {
    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final GuestTouch touch = new GuestTouch();
    private final RectF target = new RectF();
    private volatile Surface surface;
    private volatile int surfaceWidth, surfaceHeight;
    private volatile int guestWidth = 1344, guestHeight = 2772;
    private volatile boolean redraw;
    private Thread renderer;
    private boolean tracking;

    GuestScreen(Context context) {
        super(context);
        getHolder().addCallback(this);
        setFocusable(true);
        setKeepScreenOn(true);
    }

    @Override public void surfaceCreated(SurfaceHolder holder) {
        surface = holder.getSurface();
        redraw = true;
        renderer = new Thread(this::render, "kurumi-guest-screen");
        renderer.setPriority(Thread.MAX_PRIORITY);
        renderer.start();
    }

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        surfaceWidth = width;
        surfaceHeight = height;
        redraw = true;
        // Let the guest's own edge-swipe gestures (back, home) reach it.
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            int edge = (int) (48 * getResources().getDisplayMetrics().density);
            setSystemGestureExclusionRects(Arrays.asList(
                new Rect(0, height / 4, edge, height * 3 / 4),
                new Rect(width - edge, height / 4, width, height * 3 / 4)));
        }
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {
        surface = null;
        Thread thread = renderer;
        renderer = null;
        if (thread != null) {
            thread.interrupt();
            try { thread.join(500); } catch (InterruptedException ignored) {}
        }
    }

    void release() {
        touch.close();
    }

    /** Where the guest picture is drawn, in view coordinates. */
    android.graphics.RectF guestArea() {
        synchronized (target) {
            return new RectF(target);
        }
    }

    /** Wakes the renderer after the engine published a new still frame or source. */
    void refresh() {
        redraw = true;
    }

    private void render() {
        Bitmap frame = null;
        Bitmap shownStill = null;
        while (!Thread.currentThread().isInterrupted() && surface != null) {
            boolean draw = redraw;
            redraw = false;
            Bitmap source = null;
            GuestFrameBuffer buffer = EngineHost.frames();
            if (buffer != null && buffer.enabled()) {
                int w = buffer.width(), h = buffer.height();
                boolean fresh = false;
                if (frame == null || frame.getWidth() != w || frame.getHeight() != h) {
                    frame = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    frame.setHasAlpha(false);
                    fresh = true;
                }
                // A new surface or bitmap starts from the frame on screen, not black.
                if (buffer.pollInto(frame, fresh)) {
                    draw = true;
                    source = frame;
                } else if (fresh) {
                    frame = null;       // retry the copy on the next pass
                    draw = false;
                    redraw = true;
                } else {
                    source = frame;
                }
            } else {
                Bitmap still = EngineHost.still();
                if (still != shownStill) {
                    shownStill = still;
                    draw = true;
                }
                source = still;
            }
            if (draw) drawFrame(source);
            try {
                Thread.sleep(4);
            } catch (InterruptedException stop) {
                break;
            }
        }
    }

    private void drawFrame(Bitmap source) {
        Surface out = surface;
        int width = surfaceWidth, height = surfaceHeight;
        if (out == null || width == 0 || height == 0) return;
        Canvas canvas;
        try {
            canvas = out.lockHardwareCanvas();
        } catch (IllegalArgumentException | IllegalStateException failure) {
            return;
        }
        try {
            canvas.drawColor(Color.BLACK);
            if (source != null) {
                float scale = Math.min((float) width / source.getWidth(), (float) height / source.getHeight());
                float w = source.getWidth() * scale, h = source.getHeight() * scale;
                RectF dst = new RectF((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2);
                synchronized (target) {
                    target.set(dst);
                }
                canvas.drawBitmap(source, null, dst, paint);
            }
        } finally {
            out.unlockCanvasAndPost(canvas);
        }
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        touch.setSocket(EngineHost.touchSocket());
        float left, top, w, h;
        synchronized (target) {
            left = target.left;
            top = target.top;
            w = target.width();
            h = target.height();
        }
        if (w <= 0 || h <= 0) {
            android.util.Log.w("KurumiTouch", "touch before the first guest frame was drawn");
            return true;
        }
        // Only the first finger drives the single-touch guest panel.
        float x = (event.getX(0) - left) / w;
        float y = (event.getY(0) - top) / h;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                tracking = true;
                getParent().requestDisallowInterceptTouchEvent(true);
                touch.down(x, y);
                break;
            case MotionEvent.ACTION_MOVE:
                if (tracking) touch.move(x, y);
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (tracking) touch.up(x, y);
                tracking = false;
                break;
            default:
                break;
        }
        return true;
    }
}
