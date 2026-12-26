package re.keowu.kurumi.emulator;

import android.app.Activity;
import android.graphics.Matrix;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.widget.ImageView;
import android.os.Bundle;
import android.widget.Button;
import android.widget.ArrayAdapter;
import android.widget.Spinner;
import android.widget.ScrollView;
import android.view.WindowManager;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import org.json.JSONArray;
import org.json.JSONObject;
import android.widget.LinearLayout;
import android.widget.TextView;

public final class MainActivity extends Activity {
    private Thread worker;
    private Thread downloadWorker;
    private Thread guestWorker;
    private Thread tapWorker;
    private Path guestInput;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setFitsSystemWindows(true);
        Button test = new Button(this);
        test.setText("Test ARM64 engine");
        TextView result = new TextView(this);
        content.addView(test);
        content.addView(result);
        ScrollView screen = new ScrollView(this);
        screen.setFitsSystemWindows(true);
        screen.addView(content);
        setContentView(screen);
        addImages(content);
        test.setOnClickListener(view -> {
            test.setEnabled(false);
            result.setText("Starting QEMU...");
            worker = new Thread(() -> {
                String message;
                try {
                    message = EngineSmoke.run(this);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception failure) {
                    message = "Engine test failed: " + failure.getMessage();
                }
                String outcome = message;
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    result.setText(outcome);
                    test.setEnabled(true);
                });
            }, "kurumi-engine-test");
            worker.start();
        });
    }

    private void addImages(LinearLayout content) {
        ArrayList<JSONObject> images = new ArrayList<>();
        ArrayList<String> labels = new ArrayList<>();
        Spinner catalog = new Spinner(this);
        content.addView(catalog);
        Button download = new Button(this);
        download.setText("Download");
        content.addView(download);
        Button cancel = new Button(this);
        cancel.setText("Cancel");
        cancel.setEnabled(false);
        content.addView(cancel);
        TextView status = new TextView(this);
        status.setAccessibilityLiveRegion(TextView.ACCESSIBILITY_LIVE_REGION_POLITE);
        content.addView(status);

        Button boot = new Button(this);
        boot.setText("Start HarmonyOS (preview)");
        content.addView(boot);
        Button stop = new Button(this);
        stop.setText("Stop HarmonyOS");
        stop.setEnabled(false);
        content.addView(stop);
        android.widget.ImageView frame = new android.widget.ImageView(this);
        frame.setAdjustViewBounds(true);
        frame.setMaxHeight(getResources().getDisplayMetrics().heightPixels * 2 / 3);
        frame.setContentDescription("HarmonyOS display");
        content.addView(frame);
        addGuestGestures(frame, status);

        Path library = getFilesDir().toPath().resolve("images");
        try (InputStream input = getAssets().open("downloads.json")) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) bytes.write(buffer, 0, count);
            JSONObject document = new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
            if (document.getInt("schema_version") != 1) throw new IllegalStateException("Unsupported catalog");
            JSONArray entries = document.getJSONArray("images");
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.getJSONObject(i);
                if (!entry.optBoolean("available") || !"arm64".equals(entry.optString("architecture"))) continue;
                images.add(entry);
                labels.add(entry.getString("display_name") + " | " + entry.getString("architecture"));
            }
        } catch (Exception error) {
            status.setText("Catalog unavailable: " + error.getMessage());
            download.setEnabled(false);
            boot.setEnabled(false);
            return;
        }
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        catalog.setAdapter(adapter);
        download.setEnabled(!images.isEmpty());
        boot.setEnabled(!images.isEmpty());
        stop.setOnClickListener(view -> {
            if (guestWorker != null) guestWorker.interrupt();
            stop.setEnabled(false);
        });
        boot.setOnClickListener(view -> {
            int selected = catalog.getSelectedItemPosition();
            if (guestWorker != null || downloadWorker != null || selected < 0 || selected >= images.size()) return;
            JSONObject image = images.get(selected);
            boot.setEnabled(false);
            download.setEnabled(false);
            catalog.setEnabled(false);
            stop.setEnabled(true);
            frame.setImageDrawable(null);
            status.setText("Starting HarmonyOS...");
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            guestWorker = new Thread(() -> {
                String result;
                try {
                    result = ArmGuest.run(this, ImageDownload.destination(library, image),
                        message -> runOnUiThread(() -> {
                            if (!isDestroyed()) status.setText(message);
                        }),
                        (bitmap, monitor) -> runOnUiThread(() -> {
                            if (isDestroyed()) return;
                            boolean first = guestInput == null;
                            guestInput = monitor;
                            frame.setImageBitmap(bitmap);
                            if (first) frame.post(() -> frame.requestRectangleOnScreen(
                                new android.graphics.Rect(0, 0, frame.getWidth(), frame.getHeight()), true));
                        }));
                } catch (InterruptedException stopped) {
                    result = "HarmonyOS stopped";
                } catch (Exception failure) {
                    result = "Boot failed: " + failure.getMessage();
                }
                String message = result;
                runOnUiThread(() -> {
                    guestWorker = null;
                    guestInput = null;
                    if (isDestroyed()) return;
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    status.setText(message);
                    stop.setEnabled(false);
                    catalog.setEnabled(true);
                    boot.setEnabled(true);
                    download.setEnabled(true);
                });
            }, "kurumi-arm-guest");
            guestWorker.start();
        });
        cancel.setOnClickListener(view -> {
            if (downloadWorker != null) {
                downloadWorker.interrupt();
                cancel.setEnabled(false);
                status.setText("Cancelling...");
            }
        });
        download.setOnClickListener(view -> {
            int selected = catalog.getSelectedItemPosition();
            if (downloadWorker != null || selected < 0 || selected >= images.size()) return;
            JSONObject image = images.get(selected);
            catalog.setEnabled(false);
            boot.setEnabled(false);
            download.setEnabled(false);
            cancel.setEnabled(true);
            status.setText("Connecting to GitHub...");
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            downloadWorker = new Thread(() -> {
                String result;
                try {
                    ImageDownload.install(library, image, message -> runOnUiThread(() -> {
                        if (!isDestroyed() && cancel.isEnabled()) status.setText(message);
                    }));
                    runOnUiThread(() -> {
                        if (!isDestroyed() && cancel.isEnabled()) status.setText("Preparing local guest files...");
                    });
                    ArmImagePreparation.prepare(this, ImageDownload.destination(library, image));
                    result = "Image verified; local guest files prepared";
                } catch (InterruptedException error) {
                    result = "Download cancelled";
                } catch (Exception error) {
                    result = Thread.currentThread().isInterrupted()
                        ? "Download cancelled" : "Image setup failed: " + error.getMessage();
                }
                String message = result;
                runOnUiThread(() -> {
                    downloadWorker = null;
                    if (isDestroyed()) return;
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    status.setText(message);
                    cancel.setEnabled(false);
                    boot.setEnabled(true);
                    download.setEnabled(true);
                    catalog.setEnabled(true);
                });
            }, "kurumi-image-download");
            downloadWorker.start();
        });
    }

    private void addGuestGestures(ImageView frame, TextView result) {
        float[] down = new float[2];
        int slop = ViewConfiguration.get(this).getScaledTouchSlop();
        frame.setOnTouchListener((view, event) -> {
            Path monitor = guestInput;
            if (monitor == null || frame.getDrawable() == null) return false;
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                down[0] = event.getX();
                down[1] = event.getY();
                frame.getParent().requestDisallowInterceptTouchEvent(true);
                return true;
            }
            if (event.getActionMasked() == MotionEvent.ACTION_CANCEL
                || event.getActionMasked() == MotionEvent.ACTION_UP) {
                frame.getParent().requestDisallowInterceptTouchEvent(false);
            }
            if (event.getActionMasked() == MotionEvent.ACTION_UP && tapWorker == null) {
                Matrix inverse = new Matrix();
                if (!frame.getImageMatrix().invert(inverse)) return true;
                boolean swipe = Math.hypot(event.getX() - down[0], event.getY() - down[1]) > slop;
                float[] points = {down[0], down[1], event.getX(), event.getY()};
                inverse.mapPoints(points);
                float width = frame.getDrawable().getIntrinsicWidth();
                float height = frame.getDrawable().getIntrinsicHeight();
                float x = points[0] / width;
                float y = points[1] / height;
                if (x >= 0 && x <= 1 && y >= 0 && y <= 1) {
                    if (!swipe) frame.performClick();
                    tapWorker = new Thread(() -> {
                        String failure = null;
                        try {
                            GuestPreviewInput.gesture(monitor, x, y, points[2] / width, points[3] / height, swipe);
                        } catch (Exception error) {
                            failure = "Guest input unavailable: " + error.getMessage();
                        }
                        String message = failure;
                        runOnUiThread(() -> {
                            tapWorker = null;
                            if (!isDestroyed() && monitor.equals(guestInput) && message != null) {
                                result.setText(message);
                            }
                        });
                    }, "kurumi-guest-input");
                    tapWorker.start();
                }
            }
            return true;
        });
    }

    @Override protected void onDestroy() {
        if (worker != null) worker.interrupt();
        if (downloadWorker != null) downloadWorker.interrupt();
        if (guestWorker != null) guestWorker.interrupt();
        if (tapWorker != null) tapWorker.interrupt();
        super.onDestroy();
    }
}
