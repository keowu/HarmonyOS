package re.keowu.kurumi.emulator;

import android.content.Context;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

final class EngineSmoke {
    static File executable(Context context) {
        return new File(context.getApplicationInfo().nativeLibraryDir, "libkurumi-qemu.so");
    }

    static String run(Context context) throws Exception {
        Path firmware = null;
        Path log = null;
        Process process = null;
        try {
            Path cache = context.getCacheDir().toPath();
            firmware = Files.createTempFile(cache, "tcg-firmware-", ".bin");
            log = Files.createTempFile(cache, "tcg-console-", ".log");
            try (InputStream input = context.getAssets().open("smoke-guest.bin")) {
                Files.copy(input, firmware, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            ProcessBuilder builder = new ProcessBuilder(executable(context).getAbsolutePath(),
                "-nodefaults", "-machine", "virt,accel=tcg", "-cpu", "cortex-a57", "-m", "64",
                "-display", "none", "-serial", "stdio", "-monitor", "none",
                "-device", "teleport",
                "-semihosting-config", "enable=on,target=native",
                "-device", "loader,file=" + firmware + ",addr=0x40200000,cpu-num=0,force-raw=on");
            builder.directory(context.getFilesDir());
            builder.environment().put("TMPDIR", cache.toString());
            builder.environment().put("LD_LIBRARY_PATH", context.getApplicationInfo().nativeLibraryDir);
            builder.redirectErrorStream(true).redirectOutput(log.toFile());
            process = builder.start();
            process.getOutputStream().close();
            if (!process.waitFor(20, TimeUnit.SECONDS)) throw new IOException("QEMU timed out");
            byte[] buffer = new byte[4096];
            String output;
            try (InputStream input = Files.newInputStream(log)) {
                int size = input.read(buffer);
                output = size < 0 ? "" : new String(buffer, 0, size, StandardCharsets.UTF_8).trim();
            }
            if (process.exitValue() != 0 || !output.contains("KURUMI_TCG_OK")) {
                throw new IOException("QEMU exit " + process.exitValue() + ": " + output);
            }
            return "TCG executed ARM64 test firmware";
        } finally {
            if (process != null && process.isAlive()) process.destroyForcibly();
            if (firmware != null) Files.deleteIfExists(firmware);
            if (log != null) Files.deleteIfExists(log);
        }
    }
}
