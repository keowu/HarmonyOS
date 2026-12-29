package re.keowu.kurumi.emulator;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.zip.GZIPOutputStream;

final class ArmRamdisk {
    static void prepare(Context context, Path source, Path destination) throws IOException {
        prepare(context, source, destination, null);
    }

    static void prepare(Context context, Path source, Path destination, String logLevel) throws IOException {
        ByteArrayOutputStream init = new ByteArrayOutputStream();
        try (InputStream input = context.getAssets().open("arm64-init")) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) init.write(buffer, 0, count);
        }
        try (OutputStream output = Files.newOutputStream(destination)) {
            Files.copy(source, output);
            // Linux accepts consecutive compressed newc archives in one initramfs.
            try (GZIPOutputStream overlay = new GZIPOutputStream(output)) {
                writeEntry(overlay, 1, "kurumi-init", 0100755, init.toByteArray());
                if (logLevel != null && logLevel.matches("[DIWEF]")) {
                    writeEntry(overlay, 2, "kurumi-hilog-level", 0100644,
                        logLevel.getBytes(StandardCharsets.US_ASCII));
                }
                writeEntry(overlay, 0, "TRAILER!!!", 0, new byte[0]);
            }
        }
    }

    private static void writeEntry(OutputStream output, int inode, String name, int mode, byte[] data)
        throws IOException {
        byte[] path = (name + "\0").getBytes(StandardCharsets.US_ASCII);
        int[] fields = {inode, mode, 0, 0, 1, 0, data.length, 0, 0, 0, 0, path.length, 0};
        StringBuilder header = new StringBuilder("070701");
        for (int field : fields) header.append(String.format(Locale.ROOT, "%08x", field));
        output.write(header.toString().getBytes(StandardCharsets.US_ASCII));
        output.write(path);
        output.write(new byte[(-(110 + path.length)) & 3]);
        output.write(data);
        output.write(new byte[(-data.length) & 3]);
    }
}
