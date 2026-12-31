package re.keowu.kurumi.emulator;

import android.app.Activity;
import android.content.pm.ApplicationInfo;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ImageView;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;

public final class MainActivity extends Activity implements EngineHost.Listener {
    private Thread worker;
    private Button startGuest;
    private GuestScreen guestScreen;
    private BootOverlay overlay;
    private ScrollView controls;
    private Runnable engineUi = () -> {};
    private android.content.BroadcastReceiver debugInput;
    private Path guestInput;
    private Thread tapWorker;
    private boolean keepLiveScreen;
    private Thread lifecycleProbe;

    @Override
    protected void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0
            && getIntent().getBooleanExtra("labLifecycleProbe", false)) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            TextView status = new TextView(this);
            status.setText("QEMU lifecycle test");
            setContentView(status);
            lifecycleProbe = new Thread(() -> {
                String result = LifecycleProbe.run(this);
                runOnUiThread(() -> {
                    if (!isDestroyed()) status.setText(result);
                });
            }, "kurumi-lifecycle-probe");
            lifecycleProbe.start();
            return;
        }
        ScrollView screen = new ScrollView(this);
        controls = screen;
        screen.setFitsSystemWindows(true);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int padding = (int) (20 * getResources().getDisplayMetrics().density);
        content.setPadding(padding, padding, padding, padding);
        screen.addView(content, new ScrollView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // The guest gets the whole panel once it draws; the lab controls stay underneath.
        android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.addView(screen, new android.widget.FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        guestScreen = new GuestScreen(this);
        guestScreen.setVisibility(android.view.View.GONE);
        root.addView(guestScreen, new android.widget.FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        TextView title = new TextView(this);
        title.setText("System images");
        title.setTextSize(24);
        content.addView(title);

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
            return;
        }
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        catalog.setAdapter(adapter);
        download.setEnabled(!images.isEmpty());
        addEngineControls(content, catalog, images, library);
        cancel.setOnClickListener(view -> {
            if (worker != null) {
                worker.interrupt();
                cancel.setEnabled(false);
                status.setText("Cancelling...");
            }
        });
        download.setOnClickListener(view -> {
            JSONObject image = images.get(catalog.getSelectedItemPosition());
            catalog.setEnabled(false);
            download.setEnabled(false);
            cancel.setEnabled(true);
            status.setText("Connecting to GitHub...");
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            worker = new Thread(() -> {
                String result;
                boolean installed = false;
                try {
                    ImageDownload.install(library, image, message -> runOnUiThread(() -> {
                        if (!isDestroyed() && cancel.isEnabled()) status.setText(message);
                    }));
                    installed = true;
                    result = "Image verified and saved";
                } catch (InterruptedException error) {
                    result = "Download cancelled";
                } catch (Exception error) {
                    result = Thread.currentThread().isInterrupted()
                        ? "Download cancelled" : "Download failed: " + error.getMessage();
                }
                boolean launch = installed;
                String message = result;
                runOnUiThread(() -> {
                    worker = null;
                    if (isDestroyed()) return;
                    if (!keepLiveScreen) getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    status.setText(message);
                    cancel.setEnabled(false);
                    download.setEnabled(true);
                    catalog.setEnabled(true);
                    if (launch && startGuest != null && !EngineHost.running()) startGuest.performClick();
                });
            }, "kurumi-image-download");
            worker.start();
        });
    }

    private void addEngineControls(LinearLayout content, Spinner catalog, ArrayList<JSONObject> images,
                                   Path library) {
        if (android.os.Build.VERSION.SDK_INT < 30 || !EngineSmoke.executable(this).isFile()) return;
        Button run = new Button(this);
        run.setText("Test emulator engine");
        content.addView(run);
        Button boot = new Button(this);
        boot.setText("Test ARM64 boot (preview)");
        content.addView(boot);
        Path reference = referenceImage(library);
        Path template = labTemplate();
        Button liveBoot = new Button(this);
        startGuest = liveBoot;
        liveBoot.setText("Start HarmonyOS");
        content.addView(liveBoot, content.indexOfChild(boot));
        boot.setText("Run boot diagnostics");
        android.widget.CheckBox cleanBoot = new android.widget.CheckBox(this);
        cleanBoot.setText("Use temporary userdata for diagnostics");
        cleanBoot.setChecked(true);
        content.addView(cleanBoot);
        Button stop = new Button(this);
        stop.setText("Stop engine test");
        stop.setEnabled(false);
        content.addView(stop);
        TextView result = new TextView(this);
        result.setAccessibilityLiveRegion(TextView.ACCESSIBILITY_LIVE_REGION_POLITE);
        content.addView(result);
        ImageView frame = new ImageView(this);
        java.io.File capture = new java.io.File(getFilesDir(), "arm64-frame.bmp");
        frame.setAdjustViewBounds(true);
        frame.setMaxHeight(getResources().getDisplayMetrics().heightPixels * 2 / 3);
        frame.setContentDescription("HarmonyOS guest frame");
        frame.setImageBitmap(BitmapFactory.decodeFile(capture.getAbsolutePath()));
        content.addView(frame, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        addGuestGestures(frame, result);
        // Frames reach the full-screen GuestScreen through EngineHost; the lab ImageView
        // keeps the legacy diagnostic paths.
        java.util.function.BiConsumer<android.graphics.Bitmap, Path> displayFrame = (bitmap, monitor) -> {};
        android.content.Context app = getApplicationContext();
        java.util.function.Consumer<String> report = EngineHost::setStatus;
        engineUi = () -> {
            boolean running = EngineHost.running();
            String text = running ? EngineHost.status() : EngineHost.outcome();
            if (text != null) result.setText(text);
            boolean canStart = !running && activeLabSession() == null;
            run.setEnabled(canStart);
            boot.setEnabled(canStart);
            liveBoot.setEnabled(canStart);
            cleanBoot.setEnabled(!running);
            stop.setEnabled(running);
        };
        String staged = (getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0
            ? getIntent().getStringExtra("labReferenceSession") : null;
        Path external = activeLabSession();
        java.util.function.Consumer<java.util.concurrent.Callable<String>> start = operation -> {
            if (EngineHost.running()) return;
            result.setText("Starting QEMU...");
            Thread engine = new Thread(() -> {
                String message;
                try {
                    message = operation.call();
                } catch (InterruptedException error) {
                    message = "Engine stopped";
                } catch (Exception error) {
                    message = "Engine test failed: " + error.getMessage();
                }
                EngineService.stop(app);
                EngineHost.finished(message);
            }, "kurumi-engine");
            EngineService.start(app);
            EngineHost.start(engine, keepLiveScreen && staged == null && external == null);
        };
        stop.setOnClickListener(view -> {
            EngineHost.stop();
            stop.setEnabled(false);
        });
        run.setOnClickListener(view -> start.accept(() -> EngineSmoke.run(app)));
        liveBoot.setOnClickListener(view -> {
            keepLiveScreen = true;
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            frame.setImageDrawable(null);
            if (template != null) {
                start.accept(() -> ArmBootProbe.restartReference(app, template, report, displayFrame));
                return;
            }
            if (reference != null) {
                start.accept(() -> ArmBootProbe.runLiveReference(app, reference, report, displayFrame));
                return;
            }
            int selected = catalog.getSelectedItemPosition();
            if (selected < 0 || selected >= images.size()) return;
            JSONObject image = images.get(selected);
            start.accept(() -> {
                Path directory = ImageDownload.destination(library, image);
                Path prepared = BootTemplate.prepare(app, directory, report);
                return ArmBootProbe.restartReference(app, prepared, report, displayFrame);
            });
        });
        boot.setOnClickListener(view -> {
            int selection = catalog.getSelectedItemPosition();
            if (selection >= 0 && selection < images.size()) {
                JSONObject image = images.get(selection);
                ArmBootProbe.UserdataMode mode = cleanBoot.isChecked()
                    ? ArmBootProbe.UserdataMode.FRESH : ArmBootProbe.UserdataMode.INSTANCE;
                start.accept(() -> ArmBootProbe.run(app, ImageDownload.destination(library, image),
                    mode, report));
            }
        });
        if (staged != null) {
            keepLiveScreen = true;
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            frame.setImageDrawable(null);
            start.accept(() -> ArmBootProbe.runStagedReference(app, staged, report, displayFrame));
        } else if (external != null) {
            keepLiveScreen = true;
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            frame.setImageDrawable(null);
            stop.setText("Detach preview");
            start.accept(() -> watchLab(external, displayFrame, result));
            result.setText("Waiting for a guest frame...");
        } else if (EngineHost.running()) {
            // Reopened while the guest kept running: attach instead of booting again.
            keepLiveScreen = true;
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else if (template != null || Files.isDirectory(library.resolve(BootTemplate.IMAGE))) {
            liveBoot.performClick();
        }
        EngineHost.setListener(this);
        registerDebugInput();
    }

    /*
     * Debuggable builds only: "am broadcast -a re.keowu.kurumi.emulator.DEBUG_TOUCH
     * --ef x0 .5 --ef y0 .8 --ef x1 .5 --ef y1 .3 --ei ms 250" plays a gesture through
     * the same view path as a finger (fractions of the guest picture), and
     * DEBUG_BACK presses Back. Phones that refuse "input" injection can still be
     * tested end to end this way.
     */
    private void registerDebugInput() {
        if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0) return;
        debugInput = new android.content.BroadcastReceiver() {
            @Override public void onReceive(android.content.Context context, android.content.Intent intent) {
                if ("re.keowu.kurumi.emulator.DEBUG_BACK".equals(intent.getAction())) {
                    onBackPressed();
                    return;
                }
                if (guestScreen == null || guestScreen.getVisibility() != android.view.View.VISIBLE) return;
                float x0 = intent.getFloatExtra("x0", .5f), y0 = intent.getFloatExtra("y0", .5f);
                float x1 = intent.getFloatExtra("x1", x0), y1 = intent.getFloatExtra("y1", y0);
                int ms = Math.max(1, intent.getIntExtra("ms", 80));
                playGesture(x0, y0, x1, y1, ms);
            }
        };
        android.content.IntentFilter filter = new android.content.IntentFilter();
        filter.addAction("re.keowu.kurumi.emulator.DEBUG_TOUCH");
        filter.addAction("re.keowu.kurumi.emulator.DEBUG_BACK");
        registerReceiver(debugInput, filter, android.content.Context.RECEIVER_NOT_EXPORTED);
    }

    private void playGesture(float x0, float y0, float x1, float y1, int ms) {
        android.graphics.RectF area = guestScreen.guestArea();
        long down = SystemClock.uptimeMillis();
        int steps = Math.max(1, ms / 16);
        android.os.Handler handler = new android.os.Handler(getMainLooper());
        for (int i = 0; i <= steps + 1; i++) {
            final int step = i;
            handler.postAtTime(() -> {
                float f = Math.min(1f, (float) step / steps);
                float x = area.left + (x0 + (x1 - x0) * f) * area.width();
                float y = area.top + (y0 + (y1 - y0) * f) * area.height();
                int action = step == 0 ? MotionEvent.ACTION_DOWN
                    : step > steps ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE;
                MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0);
                event.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
                guestScreen.dispatchTouchEvent(event);
                event.recycle();
            }, down + (long) i * ms / steps);
        }
    }

    @Override public void onEngineChanged() {
        if (isDestroyed() || guestScreen == null) return;
        engineUi.run();
        boolean show = EngineHost.running() && (EngineHost.frames() != null || EngineHost.still() != null);
        boolean wasVisible = guestScreen.getVisibility() == android.view.View.VISIBLE;
        boolean wasFullscreen = wasVisible || overlay != null;
        ViewGroup root = (ViewGroup) guestScreen.getParent();
        if (!show && EngineHost.booting()) {
            if (overlay == null) {
                overlay = new BootOverlay(this);
                root.addView(overlay, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            }
            overlay.update();
        } else if (overlay != null) {
            root.removeView(overlay);
            overlay = null;
        }
        if (show != wasVisible) {
            guestScreen.setVisibility(show ? android.view.View.VISIBLE : android.view.View.GONE);
            if (show) guestScreen.requestFocus();
        }
        boolean fullscreen = show || overlay != null;
        if (wasFullscreen != fullscreen) {
            android.view.WindowInsetsController insets = getWindow().getInsetsController();
            if (insets != null) {
                if (fullscreen) {
                    insets.hide(android.view.WindowInsets.Type.systemBars());
                    insets.setSystemBarsBehavior(
                        android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                } else {
                    insets.show(android.view.WindowInsets.Type.systemBars());
                }
            }
        }
        if (!EngineHost.running() && keepLiveScreen) {
            keepLiveScreen = false;
            if (worker == null) getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        guestScreen.refresh();
    }

    @Override public void onBackPressed() {
        if (overlay != null) {
            EngineHost.hideBoot();
            onEngineChanged();
            return;
        }
        if (guestScreen != null && guestScreen.getVisibility() == android.view.View.VISIBLE) {
            // Leave HarmonyOS running in the background; reopening the app returns to it.
            moveTaskToBack(true);
            return;
        }
        super.onBackPressed();
    }

    private Path labTemplate() {
        // Keep imported reference layers out of the disposable session cache.
        if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            Path installed = getFilesDir().toPath().resolve("reference-boot/template-v2");
            if (Files.isRegularFile(installed.resolve("apk-active"))
                    && Files.isRegularFile(installed.resolve("data-layer-3.qcow2"))) return installed;
        }
        Path directory = labDirectory("restart-template");
        return directory != null && Files.isRegularFile(directory.resolve("apk-active"))
            && Files.isRegularFile(directory.resolve("data-layer-3.qcow2")) ? directory : null;
    }

    private Path activeLabSession() {
        Path directory = labDirectory("live-session");
        if (directory == null) return null;
        try {
            String pid = new String(Files.readAllBytes(directory.resolve("qemu.pid")),
                StandardCharsets.US_ASCII).trim();
            if (!pid.matches("[1-9][0-9]{0,8}")) return null;
            String args = new String(Files.readAllBytes(new java.io.File("/proc/" + pid + "/cmdline").toPath()),
                StandardCharsets.UTF_8);
            return args.contains("libkurumi-qemu.so\0") && args.contains("/" + directory.getFileName() + "/input.sock,")
                ? directory : null;
        } catch (java.io.IOException ignored) {
            return null;
        }
    }

    private Path labDirectory(String entry) {
        if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0) return null;
        try {
            Path marker = getFilesDir().toPath().resolve("reference-boot/" + entry);
            if (!Files.isRegularFile(marker) || Files.size(marker) > 64) return null;
            String name = new String(Files.readAllBytes(marker), StandardCharsets.US_ASCII).trim();
            if (!name.matches("phone-graphics\\.[a-zA-Z0-9]+")) return null;
            Path directory = getCacheDir().toPath().resolve(name);
            return Files.isDirectory(directory, java.nio.file.LinkOption.NOFOLLOW_LINKS) ? directory : null;
        } catch (java.io.IOException error) {
            return null;
        }
    }

    private String watchLab(Path directory, java.util.function.BiConsumer<android.graphics.Bitmap, Path> display,
                            TextView result) throws Exception {
        Path source = directory.resolve("live.bmp");
        Path monitor = directory.resolve("input.sock");
        Path serial = directory.resolve("serial.log");
        long attached = SystemClock.elapsedRealtime();
        long nextStatus = attached;
        FileTime displayed = null;
        while (directory.equals(activeLabSession())) {
            try {
                long now = SystemClock.elapsedRealtime();
                if (Files.isRegularFile(source)) {
                    FileTime update = Files.getLastModifiedTime(source);
                    if (!update.equals(displayed)) {
                        android.graphics.Bitmap bitmap = BitmapFactory.decodeFile(source.toString());
                        if (bitmap != null) {
                            if (displayed == null) runOnUiThread(() -> {
                                if (!isDestroyed()) result.setText("Guest preview running");
                            });
                            displayed = update;
                            display.accept(bitmap, monitor);
                            EngineHost.publishStill(bitmap, monitor);
                        }
                    }
                }
                if (displayed == null && now >= nextStatus && Files.isRegularFile(serial)) {
                    nextStatus = now + 5000;
                    String phase = ArmBootProbe.bootMilestone(serial);
                    String status = "Waiting for a guest frame (" + (now - attached) / 1000 + " s)"
                        + (phase.isEmpty() ? "" : "\n" + phase);
                    runOnUiThread(() -> {
                        if (!isDestroyed()) result.setText(status);
                    });
                }
            } catch (java.nio.file.NoSuchFileException ignored) {
                // The viewer can outlive the final file rename during shutdown.
            }
            Thread.sleep(250);
        }
        return "Diagnostic guest stopped";
    }

    private Path referenceImage(Path library) {
        if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) == 0) return null;
        try {
            Path entry = getFilesDir().toPath().resolve("reference-boot/image-id");
            if (!Files.isRegularFile(entry) || Files.size(entry) > 100) return null;
            String imageId = new String(Files.readAllBytes(entry), StandardCharsets.US_ASCII).trim();
            if (!imageId.matches("[a-z0-9][a-z0-9.-]*")) return null;
            Path image = library.resolve(imageId);
            return Files.isRegularFile(image.resolve("kernel")) ? image : null;
        } catch (java.io.IOException error) {
            return null;
        }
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

    @Override
    protected void onDestroy() {
        if (lifecycleProbe != null) lifecycleProbe.interrupt();
        if (worker != null) worker.interrupt();
        if (tapWorker != null) tapWorker.interrupt();
        // The engine is not stopped here: it belongs to the process (EngineHost) and the
        // next Activity attaches to it. Stop it from the controls or the notification.
        EngineHost.setListener(null);
        if (debugInput != null) unregisterReceiver(debugInput);
        if (guestScreen != null) guestScreen.release();
        super.onDestroy();
    }
}
