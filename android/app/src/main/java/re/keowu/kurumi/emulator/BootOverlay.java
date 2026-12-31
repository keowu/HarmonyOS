package re.keowu.kurumi.emulator;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.view.View;

import java.io.IOException;
import java.io.InputStream;

/** Desktop boot artwork and the latest guest serial output, until the first usable frame. */
final class BootOverlay extends View {
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shade = new Paint();
    private final Paint image = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final float density = getResources().getDisplayMetrics().density;
    private Bitmap splash;
    private String[] lines = new String[0];
    private String previous;

    BootOverlay(Context context) {
        super(context);
        setBackgroundColor(Color.BLACK);
        setClickable(true);
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextSize(10 * density);
        text.setShadowLayer(2, 0, 1, Color.BLACK);
        new Thread(() -> {
            try (InputStream input = context.getAssets().open("boot/splash.bmp")) {
                Bitmap bitmap = BitmapFactory.decodeStream(input);
                post(() -> {
                    splash = bitmap;
                    invalidate();
                });
            } catch (IOException ignored) {
                // Keep the console usable even if the artwork is missing.
            }
        }, "kurumi-splash").start();
    }

    void update() {
        String output = EngineHost.bootLog();
        if (output == null) output = EngineHost.status();
        if (output == null) output = "Starting QEMU...";
        if (output.equals(previous)) return;
        previous = output;
        lines = output.replaceAll("\\x1b\\[[0-9;?]*[ -/]*[@-~]", "")
            .replaceAll("[\\p{Cntrl}&&[^\\n]]", "").split("\n");
        invalidate();
    }

    @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        shade.setShader(new LinearGradient(0, h * .56f, 0, h * .82f,
            Color.TRANSPARENT, 0xe6000000, Shader.TileMode.CLAMP));
    }

    @Override protected void onDraw(Canvas canvas) {
        float w = getWidth(), h = getHeight();
        if (splash != null) {
            float scale = Math.max(w / splash.getWidth(), h / splash.getHeight());
            canvas.save();
            canvas.translate(w / 2, h / 2);
            canvas.scale(scale, scale);
            canvas.drawBitmap(splash, -splash.getWidth() / 2f, -splash.getHeight() / 2f, image);
            canvas.restore();
        }
        canvas.drawRect(0, 0, w, h, shade);
        float margin = 12 * density;
        float y = h - 2 * margin;
        float step = text.getFontSpacing() + density;
        for (int i = lines.length - 1; i >= 0 && y >= h * .62f; i--) {
            String line = lines[i].trim();
            if (line.isEmpty()) continue;
            text.setColor(i == lines.length - 1 ? 0xff83d6ff : Color.WHITE);
            int length = text.breakText(line, true, w - 2 * margin, null);
            canvas.drawText(line, 0, length, margin, y, text);
            y -= step;
        }
    }
}
