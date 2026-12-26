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

    void enable(Bitmap first) {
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

    Bitmap poll() {
        if (data == null) return null;
        try (FileLock lock = file.getChannel().tryLock(0, Long.MAX_VALUE, true)) {
            if (lock == null) return null;
            long sequence = data.getLong(0);
            if (sequence == last) return null;
            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            bitmap.setHasAlpha(false);
            data.position(8);
            bitmap.copyPixelsFromBuffer(data);
            last = sequence;
            return bitmap;
        } catch (IOException | UnsupportedOperationException failure) {
            close();
            return null;
        }
    }

    @Override public void close() {
        data = null;
        // Removing the mapping signals the producer to resume BMP delivery.
        try { Files.deleteIfExists(path); } catch (IOException ignored) {}
        try { if (file != null) file.close(); } catch (IOException ignored) {}
        file = null;
    }
}
