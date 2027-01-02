package re.keowu.kurumi.emulator;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

final class ArmRamdisk {
    static void prepare(Context context, Path source, Path destination) throws IOException {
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
                writeEntry(overlay, 0, "TRAILER!!!", 0, new byte[0]);
            }
        }
    }

    /*
     * Appends one more initramfs member to an existing initrd: the current
     * kurumi-init (replacing the copy inside the template, the kernel lets a
     * later member overwrite a file) and the tuning files it reads.
     */
    static void appendTuning(Context context, Path initrd, String hilogLevel, String trims)
        throws IOException {
        ByteArrayOutputStream init = new ByteArrayOutputStream();
        try (InputStream input = context.getAssets().open("arm64-init")) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) init.write(buffer, 0, count);
        }
        try (OutputStream output = Files.newOutputStream(initrd, java.nio.file.StandardOpenOption.APPEND);
             GZIPOutputStream overlay = new GZIPOutputStream(output)) {
            writeEntry(overlay, 1, "kurumi-init", 0100755, init.toByteArray());
            if (hilogLevel != null && hilogLevel.matches("[DIWEF]")) {
                writeEntry(overlay, 2, "kurumi-hilog-level", 0100644,
                    hilogLevel.getBytes(StandardCharsets.US_ASCII));
            }
            writeEntry(overlay, 4, "kurumi-home.jpeg", 0100644,
                asset(context, "wallpapers/wallpaperdefault.jpeg"));
            writeEntry(overlay, 5, "kurumi-lock.jpeg", 0100644,
                asset(context, "wallpapers/wallpaperlockdefault.jpeg"));
            writeEntry(overlay, 6, "KurumiBrowser.hap", 0100644, asset(context, "browser/KurumiBrowser.hap"));
            writeEntry(overlay, 7, "kurumi-browser.sh", 0100644, asset(context, "browser/kurumi-browser.sh"));
            Map<String, byte[]> files = overlays(context, trims);
            if (!files.isEmpty()) {
                // kurumi-init puts /kurumi-ov<i> over line i of the list.
                StringBuilder list = new StringBuilder();
                int index = 0;
                for (Map.Entry<String, byte[]> file : files.entrySet()) {
                    list.append(file.getKey()).append('\n');
                    writeEntry(overlay, 10 + index, "kurumi-ov" + index, 0100644, file.getValue());
                    index++;
                }
                writeEntry(overlay, 3, "kurumi-overlay.list", 0100644,
                    list.toString().getBytes(StandardCharsets.US_ASCII));
            }
            writeEntry(overlay, 0, "TRAILER!!!", 0, new byte[0]);
        }
    }

    /**
     * Optional guest service replacements
     * (KURUMI_GUEST_TRIM). Unknown names are ignored. Files under
     * assets/guest-overlays are edited copies from the reference image
     * (harmonyos-5.0.5-17-arm64), the only image restartReference boots.
     */
    static Map<String, byte[]> overlays(Context context, String trims) throws IOException {
        Map<String, byte[]> files = new LinkedHashMap<>();
        if (trims == null) return files;
        for (String name : trims.split(",")) {
            switch (name.trim()) {
                case "nohiview":
                    // hiview (fault, freeze, jank and CPU collectors) took 30-55% of a vCPU
                    // while scrolling, and dumps stacks of every app it sees as frozen.
                    // Only the service gets "disabled": 1; nothing in the image starts it.
                    files.put("/system/etc/init/hiview.cfg", asset(context, "guest-overlays/hiview.cfg"));
                    break;
                case "nologsave":
                    // xlogcat runs at boot and on log-setting changes: it starts the
                    // zlib-compressed copy of every log line and kernel message in
                    // /data/log/hilog, and puts the log level back to I (undoing
                    // KURUMI_GUEST_LOG_LEVEL) with per-process flow control on. Its two
                    // "exec" commands are left out, and hilog.para gets level W with the
                    // flow control xlogcat would have enabled: without it every process
                    // logs each failed hisysevent write (no hiview) and boot slows down.
                    files.put("/system/etc/init/xlogcat.cfg", asset(context, "guest-overlays/xlogcat.cfg"));
                    files.put("/system/etc/param/hilog.para", asset(context, "guest-overlays/hilog.para"));
                    break;
                case "nosocperf":
                    // Resource scheduler plugins that only steer CPU frequency, thermal
                    // limits and standby, none of which the emulated board has; the
                    // frame-aware, GC, I/O and component plugins stay.
                    files.put("/sys_prod/etc/ressched/res_sched_plugin_switch.xml",
                        asset(context, "guest-overlays/res_sched_plugin_switch.xml"));
                    break;
                default:
                    break;
            }
        }
        return files;
    }

    private static byte[] asset(Context context, String name) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (InputStream input = context.getAssets().open(name)) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) bytes.write(buffer, 0, count);
        }
        return bytes.toByteArray();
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
