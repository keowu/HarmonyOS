package re.keowu.kurumi.emulator;

import android.graphics.Bitmap;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;

/** Little-endian frame number followed by top-down opaque RGBA pixels. */
final class GuestFrameBuffer implements AutoCloseable {
    private final Path path;
    private RandomAccessFile file;
    private ByteBuffer data;
    private int width, height;
    private long last;

    GuestFrameBuffer(Path path) {
        this.path = path;
    }

    synchronized void enable(Bitmap first) {
        width = first.getWidth();
        height = first.getHeight();
        int size = 8 + width * height * 4;
        try {
            file = new RandomAccessFile(path.toFile(), "rw");
            file.setLength(size);
            data = file.getChannel().map(FileChannel.MapMode.READ_ONLY, 0, size)
                .order(ByteOrder.LITTLE_ENDIAN);
        } catch (IOException | UnsupportedOperationException failure) {
            close();
        }
    }

    synchronized boolean enabled() {
        return data != null;
    }

    synchronized int width() {
        return width;
    }

    synchronized int height() {
        return height;
    }

    /** Allocates a Bitmap per new frame; prefer {@link #pollInto(Bitmap)}. */
    Bitmap poll() {
        Bitmap bitmap;
        synchronized (this) {
            if (data == null) return null;
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        }
        bitmap.setHasAlpha(false);
        return pollInto(bitmap) ? bitmap : null;
    }

    /**
     * Copies a frame newer than the last one into {@code target} (same size,
     * ARGB_8888, mutable). Returns false when there is nothing new.
     */
    synchronized boolean pollInto(Bitmap target) {
        return pollInto(target, false);
    }

    /** With {@code force}, copies the current frame even if it was read before (new surface). */
    synchronized boolean pollInto(Bitmap target, boolean force) {
        if (data == null || target.getWidth() != width || target.getHeight() != height) return false;
        try (FileLock lock = file.getChannel().tryLock(0, Long.MAX_VALUE, true)) {
            if (lock == null) return false;
            long sequence = data.getLong(0);
            if (sequence == last && !force) return false;
            data.position(8);
            target.copyPixelsFromBuffer(data);
            last = sequence;
            return true;
        } catch (IOException | UnsupportedOperationException | IllegalStateException failure) {
            close();
            return false;
        }
    }

    @Override public synchronized void close() {
        data = null;
        // Removing the mapping signals the producer to resume BMP delivery.
        try { Files.deleteIfExists(path); } catch (IOException ignored) {}
        try { if (file != null) file.close(); } catch (IOException ignored) {}
        file = null;
    }
}
