package re.keowu.kurumi.emulator;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

final class EngineHost {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicBoolean pending = new AtomicBoolean();
    private static Thread worker;
    private static Runnable listener;
    private static boolean stopping;
    static volatile String status;
    private static volatile Bitmap frame;
    private static volatile GuestFrameBuffer frames;
    private static volatile Path monitor;

    static Bitmap still() { return frame; }
    static GuestFrameBuffer frames() { return frames; }
    static Path touchSocket() { return monitor; }

    private EngineHost() {}

    static boolean running() { return worker != null; }
    static boolean stopping() { return stopping; }

    static void start(Context app, Path library, JSONObject image) {
        if (running()) return;
        frame = null;
        frames = null;
        monitor = null;
        status = "Starting HarmonyOS...";
        stopping = false;
        worker = new Thread(() -> {
            String result = "HarmonyOS stopped";
            try {
                result = ArmGuest.run(app, ImageDownload.destination(library, image),
                    message -> {
                        status = message;
                        changed();
                    }, (bitmap, socket) -> {
                        frame = bitmap;
                        monitor = socket;
                        changed();
                    }, buffer -> frames = buffer);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Exception failure) {
                result = "Boot failed: " + failure.getMessage();
            } finally {
                String outcome = result;
                MAIN.post(() -> {
                    worker = null;
                    frames = null;
                    frame = null;
                    monitor = null;
                    status = stopping ? "HarmonyOS stopped" : outcome;
                    stopping = false;
                    EngineService.stop(app);
                    changed();
                });
            }
        }, "kurumi-arm-guest");
        EngineService.start(app);
        worker.start();
        changed();
    }

    static void stop() {
        if (worker == null || stopping) return;
        stopping = true;
        status = "Stopping HarmonyOS...";
        worker.interrupt();
        changed();
    }

    static void attach(Runnable viewer) {
        listener = viewer;
        if (viewer != null) viewer.run();
    }

    static void detach(Runnable viewer) {
        if (listener == viewer) listener = null;
    }

    private static void changed() {
        if (!pending.compareAndSet(false, true)) return;
        MAIN.post(() -> {
            pending.set(false);
            if (listener != null) listener.run();
        });
    }
}
