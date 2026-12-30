package re.keowu.kurumi.emulator;

import android.content.Context;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

final class ArmUserdata {
    static Path prepare(Context context, Path base, Path directory, Path scratch) throws Exception {
        return prepare(context, base, directory, scratch, "raw");
    }

    static Path prepare(Context context, Path base, Path directory, Path scratch,
                        String backingFormat) throws Exception {
        long size = "raw".equals(backingFormat) ? Files.size(base)
            : new JSONObject(tool(context, scratch, "info", "-f", backingFormat,
                "--output=json", base.toString())).getLong("virtual-size");
        Path overlay = directory.resolve("userdata.qcow2");
        if (!Files.exists(overlay)) {
            Path staging = Files.createTempFile(directory, ".userdata-", ".qcow2");
            try {
                tool(context, scratch, "create", "-q", "-f", "qcow2", "-F", backingFormat,
                    "-b", base.toString(), staging.toString());
                validate(context, base, staging, scratch, backingFormat, size);
                Files.move(staging, overlay, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(staging);
            }
        } else {
            validate(context, base, overlay, scratch, backingFormat, size);
        }
        return overlay;
    }

    static void validate(Context context, Path base, Path overlay, Path scratch) throws Exception {
        validate(context, base, overlay, scratch, "raw", Files.size(base));
    }

    private static void validate(Context context, Path base, Path overlay, Path scratch,
                                 String backingFormat, long size) throws Exception {
        JSONObject metadata = new JSONObject(tool(context, scratch, "info", "-f", "qcow2",
            "--output=json", overlay.toString()));
        if (!base.toString().equals(metadata.optString("full-backing-filename"))
            || !backingFormat.equals(metadata.optString("backing-filename-format"))
            || metadata.optLong("virtual-size") != size) {
            throw new IOException("Userdata overlay does not match the downloaded image");
        }
    }

    static void bindImage(Context context, Path image, Path disk, Path scratch) throws Exception {
        tool(context, scratch, "rebase", "-u", "-f", "qcow2", "-F", "raw",
            "-b", image.toString(), disk.toString());
        validate(context, image, disk, scratch);
    }

    private static String tool(Context context, Path scratch, String... arguments) throws Exception {
        File executable = new File(context.getApplicationInfo().nativeLibraryDir, "libkurumi-img.so");
        ArrayList<String> command = new ArrayList<>();
        command.add(executable.getAbsolutePath());
        Collections.addAll(command, arguments);
        Path output = scratch.resolve("qemu-img.log");
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());
        builder.environment().put("LD_LIBRARY_PATH", executable.getParent());
        Process process = builder.start();
        try {
            process.getOutputStream().close();
            if (!process.waitFor(20, TimeUnit.SECONDS)) throw new IOException("qemu-img timed out");
            String result = new String(Files.readAllBytes(output), StandardCharsets.UTF_8);
            if (process.exitValue() != 0) throw new IOException("qemu-img: " + result.trim());
            return result;
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
