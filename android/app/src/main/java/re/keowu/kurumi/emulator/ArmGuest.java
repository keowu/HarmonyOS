package re.keowu.kurumi.emulator;

import android.app.ActivityManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.SystemClock;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

final class ArmGuest {
    private static final String COMMAND_LINE = "console=ttyAMA0,115200 earlycon=pl011,0x09000000 "
        + "loglevel=5 rdinit=/kurumi-init ohospara.hardware=hmos.emulator "
        + "initcall_blacklist=express_gps_probe,express_battery_probe,"
        + "express_sensor_init,express_motion_init,express_camera_init,express_mic_init";

    static String run(Context context, Path image, Consumer<String> status,
                      BiConsumer<Bitmap, Path> preview, Consumer<GuestFrameBuffer> frameSource) throws Exception {
        Path instance = ArmImagePreparation.prepare(context, image);
        try (FileChannel channel = FileChannel.open(instance.resolve("boot.lock"),
                 StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock lock = channel.tryLock()) {
            if (lock == null) throw new IOException("This instance is already running");
            Path session = Files.createTempDirectory(context.getCacheDir().toPath(), "arm-");
            try {
                return boot(context, image, instance, session, status, preview, frameSource);
            } finally {
                try (DirectoryStream<Path> entries = Files.newDirectoryStream(session)) {
                    for (Path entry : entries) Files.deleteIfExists(entry);
                }
                Files.deleteIfExists(session);
            }
        }
    }

    private static String boot(Context context, Path image, Path instance, Path session,
                               Consumer<String> status, BiConsumer<Bitmap, Path> preview, Consumer<GuestFrameBuffer> frameSource) throws Exception {
        ActivityManager manager = context.getSystemService(ActivityManager.class);
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        manager.getMemoryInfo(memory);
        long mib = 1024L * 1024;
        if (memory.lowMemory || memory.availMem < 2368 * mib) {
            throw new IOException("Not enough available Android memory to start HarmonyOS");
        }
        int ram = memory.availMem >= 3072 * mib ? 2304 : 1792;
        Path tree = session.resolve("guest.dtb");
        try (var asset = context.getAssets().open("reference-" + ram + ".dtb")) {
            Files.copy(asset, tree);
        }
        Path monitor = session.resolve("input.sock");
        Path touch = session.resolve("touch.sock");
        Path bmp = session.resolve("live.bmp");
        Path rgba = session.resolve("preview.rgba");
        Path initrd = session.resolve("ramdisk.img");
        ArmRamdisk.prepare(context, image.resolve("source_ramdisk"), initrd,
            EngineTuning.setting(context, "KURUMI_GUEST_LOG_LEVEL"));
        Path log = instance.resolve("serial.log");
        ArrayList<String> command = new ArrayList<>(Arrays.asList(
            EngineSmoke.executable(context).getAbsolutePath(), "-nodefaults",
            "-machine", "virt,gic-version=3", "-accel", "tcg,thread=multi,tb-size=256",
            "-cpu", "cortex-a57,cntfrq=7812500", "-smp", "4", "-m", Integer.toString(ram),
            "-display", "none", "-monitor", "none", "-serial", "stdio", "-no-reboot",
            "-dtb", tree.toString(), "-kernel", image.resolve("kernel").toString(),
            "-initrd", initrd.toString(), "-append", COMMAND_LINE,
            "-qmp", "unix:" + monitor + ",server=on,wait=off",
            "-qmp", "unix:" + touch + ",server=on,wait=off", "-device", "teleport",
            "-audiodev", "none,id=silent", "-device", "intel-hda", "-device", "hda-output,audiodev=silent"));
        String[] disks = {"system", "vendor", "sys_prod", "userdata.qcow2"};
        for (int i = 0; i < disks.length; i++) {
            boolean data = i == 3;
            Path disk = (data ? instance : image).resolve(disks[i]);
            command.addAll(Arrays.asList("-drive", "if=none,id=disk" + i
                + (data ? ",format=qcow2" : ",format=raw,readonly=on")
                + ",file=" + disk, "-device", "virtio-blk-pci,drive=disk" + i));
        }
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().put("LD_LIBRARY_PATH", context.getApplicationInfo().nativeLibraryDir);
        builder.environment().put("TMPDIR", session.toString());
        builder.environment().put("TELEPORT_LIVE_PREVIEW", bmp.toString());
        builder.environment().put("KURUMI_RGBA_PREVIEW", rgba.toString());
        builder.environment().put("KURUMI_FAST_PREVIEW", "1");
        builder.environment().put("KURUMI_TELEPORT_POLL_OUTPUT", "1");
        builder.environment().put("KURUMI_TELEPORT_NATIVE_TOUCH", "1");

        EngineTuning.apply(context, command, builder.environment());
        Files.write(instance.resolve("engine-profile.log"),
            EngineTuning.describe(command, builder.environment())
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Process process = builder.start();
        try (GuestFrameBuffer frames = new GuestFrameBuffer(rgba)) {
            process.getOutputStream().close();
            FileTime displayed = null;
            long start = SystemClock.elapsedRealtime();
            long nextCheck = start;
            while (!process.waitFor(displayed == null ? 250 : 40, TimeUnit.MILLISECONDS)) {
                long now = SystemClock.elapsedRealtime();
                if (now >= nextCheck) {
                    nextCheck = now + 5000;
                    manager.getMemoryInfo(memory);
                    if (memory.lowMemory || memory.availMem < 320 * mib) {
                        return "Stopped to preserve Android memory";
                    }
                    try (RandomAccessFile serial = new RandomAccessFile(log.toFile(), "r")) {
                        long length = serial.length();
                        if (length >= 16 * mib) return "Guest serial log limit reached";
                        byte[] tail = new byte[(int) Math.min(length, 512 * 1024)];
                        serial.seek(length - tail.length);
                        serial.readFully(tail);
                        String messages = new String(tail, java.nio.charset.StandardCharsets.UTF_8);
                        if (messages.contains("Kernel panic - not syncing")) return "Guest kernel panicked; see serial.log";
                        if (displayed == null) {
                            if (now - start >= 2_000_000) return "Boot timed out without a guest frame";
                            String phase = messages.contains("bootfail stop timer lockscreen.ready") ? " | Lock screen ready"
                                : messages.contains("bootfail stop timer wms.ready") ? " | Window Manager ready" : "";
                            status.accept("Waiting for guest frame (" + (now - start) / 1000 + " s)" + phase);
                        }
                    }
                }
                if (Files.isRegularFile(bmp)) {
                    FileTime update = Files.getLastModifiedTime(bmp);
                    if (!update.equals(displayed)) {
                        Bitmap bitmap = BitmapFactory.decodeFile(bmp.toString());
                        if (bitmap != null) {
                            if (displayed == null) {
                                frames.enable(bitmap);
                                frameSource.accept(frames);
                                status.accept("HarmonyOS running");
                            }
                            displayed = update;
                            preview.accept(bitmap, touch);
                        }
                    }
                }
            }
            return "QEMU exited (" + process.exitValue() + "); see serial.log";
        } finally {
            process.destroy();
            boolean interrupted = Thread.interrupted();
            try {
                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    process.waitFor();
                }
            } catch (InterruptedException stop) {
                process.destroyForcibly();
                throw stop;
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }
}
