package re.keowu.kurumi.emulator;

import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;

import java.nio.file.Path;

/**
 * Process-wide state of the running guest.
 *
 * The engine thread used to belong to MainActivity, so closing or recreating
 * the Activity killed QEMU and the next visit paid the whole boot again. The
 * engine now lives as long as the app process (kept alive by EngineService);
 * any Activity instance attaches to it as a viewer.
 */
final class EngineHost {
    interface Listener {
        /** Called on the main thread when the engine starts, publishes a frame source or stops. */
        void onEngineChanged();
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile Thread worker;
    private static volatile GuestFrameBuffer frames;
    private static volatile Bitmap still;
    private static volatile Path touchSocket;
    private static volatile String outcome;
    private static volatile String status;
    private static volatile boolean booting;
    private static volatile String bootLog;
    private static volatile Listener listener;

    private EngineHost() {}

    static boolean running() {
        Thread thread = worker;
        return thread != null && thread.isAlive();
    }

    static synchronized boolean start(Thread thread, boolean live) {
        if (running()) return false;
        bootLog = null;
        booting = live;
        outcome = null;
        status = null;
        frames = null;
        still = null;
        touchSocket = null;
        worker = thread;
        thread.start();
        notifyListener();
        return true;
    }

    static boolean booting() {
        return booting && running();
    }

    static String bootLog() {
        return bootLog;
    }

    static void setBootLog(String output) {
        bootLog = output;
        notifyListener();
    }

    static void hideBoot() {
        booting = false;
        bootLog = null;
    }

    static void stop() {
        hideBoot();
        notifyListener();
        Thread thread = worker;
        if (thread != null) thread.interrupt();
    }

    /** The engine thread reports its end here. */
    static void finished(String message) {
        hideBoot();
        outcome = message;
        frames = null;
        touchSocket = null;
        worker = null;
        notifyListener();
    }

    static String outcome() {
        return outcome;
    }

    /** Progress text from the engine thread, shown by whichever Activity is attached. */
    static void setStatus(String message) {
        status = message;
        notifyListener();
    }

    static String status() {
        return status;
    }

    /** Shared RGBA frames are ready; the viewer reads them directly from now on. */
    static void publishFrames(GuestFrameBuffer buffer, Path touch) {
        hideBoot();
        frames = buffer;
        touchSocket = touch;
        notifyListener();
    }

    /** A decoded BMP frame shown until the shared buffer starts. */
    static void publishStill(Bitmap bitmap, Path touch) {
        hideBoot();
        still = bitmap;
        if (touchSocket == null) touchSocket = touch;
        notifyListener();
    }

    static void withdrawFrames() {
        frames = null;
    }

    static GuestFrameBuffer frames() {
        return frames;
    }

    static Bitmap still() {
        return still;
    }

    static Path touchSocket() {
        return touchSocket;
    }

    static void setListener(Listener value) {
        listener = value;
        if (value != null) notifyListener();
    }

    private static void notifyListener() {
        MAIN.post(() -> {
            Listener current = listener;
            if (current != null) current.onEngineChanged();
        });
    }
}
