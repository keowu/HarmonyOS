package re.keowu.kurumi.emulator;

import android.app.ActivityManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.SystemClock;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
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

final class ArmBootProbe {
    enum UserdataMode { INSTANCE, FRESH, DIAGNOSTIC, PROVISIONED, REFERENCE }

    private static final int DEFAULT_COUNTER_HZ = 31_250_000;
    private static final int SLOW_COUNTER_HZ = 15_625_000;
    private static final int STARTUP_COMPARISON_HZ = 7_812_500;
    private static final int REFERENCE_LIVE_TIMEOUT_SECONDS = 1680;
    private static final int DEFAULT_GUEST_MIB = 1280;
    private static final int FULL_REFERENCE_GUEST_MIB = 1792;
    private static final int FULL_REFERENCE_REQUIRED_MIB = 2368;
    private static final int EXPANDED_MIB = 2304;
    private record EngineProfile(int counterHz, int cacheMib, boolean compactDisplay, int guestMib) {}

    private static final int BOOT_TIMEOUT_SECONDS = 720;
    private static final long MIB = 1024L * 1024;
    private static final String COMMAND_LINE = "console=ttyAMA0,115200 earlycon=pl011,0x09000000 "
        + "loglevel=5 rdinit=/kurumi-init ohospara.hardware=hmos.emulator "
        + "initcall_blacklist=express_gps_probe,express_battery_probe,"
        + "express_sensor_init,express_motion_init,express_camera_init,express_mic_init";

    static String run(Context context, Path image) throws Exception {
        return run(context, image, UserdataMode.INSTANCE);
    }

    static String run(Context context, Path image, UserdataMode mode) throws Exception {
        return run(context, image, mode, message -> {});
    }

    static String run(Context context, Path image, UserdataMode mode,
                      Consumer<String> progress) throws Exception {
        int deadline = mode == UserdataMode.PROVISIONED ? 1500 : BOOT_TIMEOUT_SECONDS;
        return run(context, image, mode, deadline, progress);
    }

    static String run(Context context, Path image, UserdataMode mode, int deadline,
                      Consumer<String> progress) throws Exception {
        return run(context, image, mode, deadline, false, progress);
    }

    static String run(Context context, Path image, UserdataMode mode, int deadline,
                      boolean slowCounter, Consumer<String> progress) throws Exception {
        return run(context, image, mode, deadline, slowCounter, false, progress);
    }

    static String run(Context context, Path image, UserdataMode mode, int deadline,
                      boolean slowCounter, boolean boundedCache, Consumer<String> progress) throws Exception {
        return run(context, image, mode, deadline, new EngineProfile(
            slowCounter ? SLOW_COUNTER_HZ : DEFAULT_COUNTER_HZ, boundedCache ? 128 : 0, false,
            DEFAULT_GUEST_MIB), progress, null);
    }

    static String runStartupComparison(Context context, Path image, int deadline,
                                       boolean compactDisplay) throws Exception {
        return run(context, image, UserdataMode.REFERENCE, deadline,
            new EngineProfile(STARTUP_COMPARISON_HZ, 128, compactDisplay, DEFAULT_GUEST_MIB),
            message -> {}, null);
    }

    static String runInstalled(Context context, Path image, Consumer<String> progress,
                               BiConsumer<Bitmap, Path> preview) throws Exception {
        return run(context, image, UserdataMode.INSTANCE, 2000,
            new EngineProfile(STARTUP_COMPARISON_HZ, 256, false, referenceGuestMib(context)),
            progress, preview);
    }

    static String runLiveReference(Context context, Path image, Consumer<String> progress,
                                   BiConsumer<Bitmap, Path> preview) throws Exception {
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        context.getSystemService(ActivityManager.class).getMemoryInfo(memory);
        Path fixture = context.getFilesDir().toPath().resolve("reference-boot");
        if (!memory.lowMemory && memory.availMem >= FULL_REFERENCE_REQUIRED_MIB * MIB
            && Files.isRegularFile(fixture.resolve("userdata-stock.qcow2"))
            && Files.isRegularFile(fixture.resolve("system-stock.qcow2"))) {
            return run(context, image, UserdataMode.REFERENCE, 1100,
                new EngineProfile(SLOW_COUNTER_HZ, 256, false, FULL_REFERENCE_GUEST_MIB), progress, preview);
        }
        return run(context, image, UserdataMode.REFERENCE, REFERENCE_LIVE_TIMEOUT_SECONDS,
            new EngineProfile(STARTUP_COMPARISON_HZ, 128, true, DEFAULT_GUEST_MIB), progress, preview);
    }

    // Reuse only the immutable layers. Logs, socket, frames and writable disk belong to this boot.
    static String restartReference(Context context, Path template, Consumer<String> progress,
                                   BiConsumer<Bitmap, Path> preview) throws Exception {
        Path session = Files.createTempDirectory(context.getCacheDir().toPath(), "phone-graphics.");
        try {
            for (String file : new String[]{"system.qcow2", "vendor.qcow2", "initrd.img",
                    "sample-vcpus.sh", "arm-vcpus.sh"}) {
                Files.copy(template.resolve(file), session.resolve(file));
            }
            ArmUserdata.prepare(context, template.resolve("data-layer-3.qcow2"), session, session, "qcow2");
            prepareReferenceMemory(context, template, session);
            ArmRamdisk.appendTuning(context, session.resolve("initrd.img"),
                EngineTuning.setting(context, "KURUMI_GUEST_LOG_LEVEL"),
                EngineTuning.setting(context, "KURUMI_GUEST_TRIM"));
            return runStagedReference(context, session.getFileName().toString(), progress, preview, false);
        } finally {
            keepLastSession(context, session);
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(session)) {
                for (Path entry : entries) Files.deleteIfExists(entry);
            }
            Files.deleteIfExists(session);
        }
    }

    /**
     * Debuggable builds keep the logs of the last three sessions in
     * files/kept-sessions/<session name> (the session directory itself is
     * deleted), so a guest that stopped on its own can still be diagnosed.
     */
    private static void keepLastSession(Context context, Path session) {
        if ((context.getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) == 0) return;
        try {
            Path kept = context.getFilesDir().toPath().resolve("kept-sessions");
            Path keep = kept.resolve(session.getFileName().toString());
            Files.createDirectories(keep);
            java.util.List<Path> old = new java.util.ArrayList<>();
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(kept)) {
                for (Path entry : entries) if (!entry.equals(keep)) old.add(entry);
            }
            old.sort(java.util.Comparator.comparingLong((Path entry) -> entry.toFile().lastModified()).reversed());
            for (Path entry : old.subList(Math.min(2, old.size()), old.size())) {
                try (DirectoryStream<Path> files = Files.newDirectoryStream(entry)) {
                    for (Path file : files) Files.deleteIfExists(file);
                }
                Files.deleteIfExists(entry);
            }
            for (String name : new String[]{"serial.log", "serial-prev.log", "app-health.log",
                    "engine-tuning.txt", "arm64-boot-result.txt", "browser-install.log"}) {
                Path source = session.resolve(name);
                Path target = keep.resolve(name);
                Files.deleteIfExists(target);
                if (!Files.isRegularFile(source, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
                if (Files.size(source) <= 4 * 1024 * 1024) {
                    Files.copy(source, target);
                } else {
                    Files.write(target, tail(source, 4 * 1024 * 1024).getBytes(StandardCharsets.UTF_8));
                }
            }
        } catch (IOException error) {
            android.util.Log.w("Kurumi", "Could not keep the last session logs", error);
        }
    }

    /*
     * Guest RAM for the warm reference, from the phone's total RAM.
     *
     * HarmonyOS' memory manager keeps a 600 MiB free buffer and, with no swap
     * in this guest, kills the foreground app to get it: with 1792 MiB every
     * app opened from the launcher died within seconds. The old rule only gave
     * 2304 MiB when Android reported 3 GiB free at that instant, so whether
     * apps worked changed from boot to boot. Android frees cached apps for a
     * foreground app with a foreground service, so total RAM is the measure.
     */
    static int referenceGuestMib(Context context) {
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        context.getSystemService(ActivityManager.class).getMemoryInfo(memory);
        long totalMib = memory.totalMem / MIB;
        if (memory.lowMemory || memory.availMem < 1536 * MIB) return FULL_REFERENCE_GUEST_MIB;
        if (totalMib >= 11 * 1024) return 3072;
        if (totalMib >= 7 * 1024) return EXPANDED_MIB;
        return FULL_REFERENCE_GUEST_MIB;
    }

    private static void prepareReferenceMemory(Context context, Path template, Path session) throws IOException {
        Path dtb = template.resolve("guest.dtb");
        Path marker = template.resolve("apk-active");
        int guestMib = referenceGuestMib(context);
        // Only resize the exact warm reference: its device tree differs from the
        // 1792 MiB asset in the /memory size alone.
        if (guestMib != FULL_REFERENCE_GUEST_MIB && Files.size(marker) == 19
                && new String(Files.readAllBytes(marker), StandardCharsets.US_ASCII).equals("kurumi-reference-v2")) {
            try (var original = context.getAssets().open("reference-1792.dtb")) {
                byte[] expected = new byte[original.available()];
                new java.io.DataInputStream(original).readFully(expected);
                byte[] current = Files.readAllBytes(dtb);
                if (Arrays.equals(expected, current)) {
                    Files.write(session.resolve("guest.dtb"), resizeMemory(current, guestMib));
                    Files.write(session.resolve("guest-mib"),
                        Integer.toString(guestMib).getBytes(StandardCharsets.US_ASCII));
                    Files.write(session.resolve("apk-staged"), "kurumi-reference-v3".getBytes(StandardCharsets.US_ASCII));
                    return;
                }
            }
        }
        Files.copy(dtb, session.resolve("guest.dtb"));
        Files.copy(marker, session.resolve("apk-staged"));
    }

    /** Rewrites the size cell of /memory@40000000 in the reference device tree. */
    private static byte[] resizeMemory(byte[] dtb, int mib) throws IOException {
        java.nio.ByteBuffer fdt = java.nio.ByteBuffer.wrap(dtb).order(java.nio.ByteOrder.BIG_ENDIAN);
        if (fdt.getInt(0) != 0xd00dfeed) throw new IOException("Not a device tree");
        int structOffset = fdt.getInt(8), stringsOffset = fdt.getInt(12);
        int p = structOffset, depth = 0;
        boolean inMemory = false;
        while (p + 4 <= dtb.length) {
            int token = fdt.getInt(p);
            p += 4;
            if (token == 1) {
                int end = p;
                while (dtb[end] != 0) end++;
                String name = new String(dtb, p, end - p, StandardCharsets.US_ASCII);
                depth++;
                inMemory = depth == 2 && name.equals("memory@40000000");
                p = (end + 4) & ~3;
            } else if (token == 2) {
                depth--;
                inMemory = false;
            } else if (token == 3) {
                int length = fdt.getInt(p), nameOffset = fdt.getInt(p + 4);
                p += 8;
                int end = stringsOffset + nameOffset;
                while (dtb[end] != 0) end++;
                String name = new String(dtb, stringsOffset + nameOffset, end - stringsOffset - nameOffset,
                    StandardCharsets.US_ASCII);
                if (inMemory && name.equals("reg") && length == 16 && fdt.getLong(p) == 0x40000000L) {
                    byte[] copy = dtb.clone();
                    java.nio.ByteBuffer.wrap(copy).order(java.nio.ByteOrder.BIG_ENDIAN)
                        .putLong(p + 8, (long) mib * MIB);
                    return copy;
                }
                p = (p + length + 3) & ~3;
            } else if (token == 4) {
                continue;
            } else {
                break;
            }
        }
        throw new IOException("Device tree has no /memory@40000000 reg");
    }

    static String runStagedReference(Context context, String name, Consumer<String> progress,
                                     BiConsumer<Bitmap, Path> preview) throws Exception {
        return runStagedReference(context, name, progress, preview, true);
    }

    private static String runStagedReference(Context context, String name, Consumer<String> progress,
                                             BiConsumer<Bitmap, Path> preview, boolean diagnostics) throws Exception {
        if (!name.matches("phone-graphics\\.[a-zA-Z0-9]+")) throw new IOException("Invalid lab session");
        Path cache = context.getCacheDir().toPath().toRealPath();
        Path session = cache.resolve(name);
        if (!session.toRealPath().equals(session)) throw new IOException("Invalid lab session directory");
        for (String file : new String[]{"guest.dtb", "system.qcow2", "vendor.qcow2", "initrd.img",
                "userdata.qcow2", "sample-vcpus.sh", "arm-vcpus.sh"}) {
            if (!Files.isRegularFile(session.resolve(file), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Missing staged file: " + file);
            }
        }
        Path marker = session.resolve("apk-staged");
        if (!Files.isRegularFile(marker, java.nio.file.LinkOption.NOFOLLOW_LINKS)
            || Files.size(marker) != 19) {
            throw new IOException("Reference session is not staged or was already used");
        }
        String profile = new String(Files.readAllBytes(marker), StandardCharsets.US_ASCII);
        if (!profile.matches("kurumi-reference-v[123]")) throw new IOException("Unknown reference profile");
        boolean comparison = !profile.endsWith("v1");
        int ram = profile.endsWith("v3") ? EXPANDED_MIB : FULL_REFERENCE_GUEST_MIB;
        Path sized = session.resolve("guest-mib");
        if (profile.endsWith("v3") && Files.isRegularFile(sized, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                && Files.size(sized) <= 8) {
            String text = new String(Files.readAllBytes(sized), StandardCharsets.US_ASCII).trim();
            if (text.matches("[0-9]{4}")) {
                int value = Integer.parseInt(text);
                if (value >= FULL_REFERENCE_GUEST_MIB && value <= 4096 && value % 256 == 0) ram = value;
            }
        }
        Files.move(marker, session.resolve("apk-active"), java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        Path image = context.getFilesDir().toPath().resolve("images/harmonyos-5.0.5-17-arm64-r1");
        return boot(context, image, session.resolve("system.qcow2"), session.resolve("vendor.qcow2"),
            session.resolve("initrd.img"), session.resolve("userdata.qcow2"), session,
            UserdataMode.REFERENCE, comparison ? 2000 : 1100,
            new EngineProfile(comparison ? STARTUP_COMPARISON_HZ : SLOW_COUNTER_HZ, 256, false, ram),
            progress, preview, true, diagnostics);
    }

    private static String run(Context context, Path image, UserdataMode mode, int deadline,
                              EngineProfile engine, Consumer<String> progress,
                              BiConsumer<Bitmap, Path> preview) throws Exception {
        int maximum = engine.counterHz() == STARTUP_COMPARISON_HZ ? 2400 : 1500;
        if (deadline < 1 || deadline > maximum) throw new IllegalArgumentException("Invalid boot timeout");
        boolean installed = mode == UserdataMode.INSTANCE && preview != null;
        if (!installed && (engine.counterHz() != DEFAULT_COUNTER_HZ || engine.cacheMib() != 0
            || engine.compactDisplay() || engine.guestMib() != DEFAULT_GUEST_MIB)
            && mode != UserdataMode.REFERENCE) {
            throw new IllegalArgumentException("Engine comparison requires reference userdata");
        }
        for (String name : new String[]{"kernel", "source_ramdisk", "system", "vendor", "sys_prod", "userdata"}) {
            if (!Files.isRegularFile(image.resolve(name))) {
                throw new IOException("Download the ARM64 image first (missing " + name + ")");
            }
        }
        Path instance = context.getFilesDir().toPath().resolve("instances").resolve(image.getFileName());
        Files.createDirectories(instance);
        Path diagnostic = instance.resolve("diagnostic-userdata.qcow2");
        Path session = Files.createTempDirectory(context.getCacheDir().toPath(), "arm64-boot-");
        try (FileChannel channel = FileChannel.open(instance.resolve("boot.lock"),
             StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock lock = channel.tryLock()) {
            if (lock == null) throw new IOException("The ARM64 instance is already running");
            Path base = image.resolve("userdata");
            Path userdata;
            Path system = image.resolve("system");
            Path vendor = image.resolve("vendor");
            Path ramdisk = session.resolve("ramdisk.img");
            if (mode == UserdataMode.REFERENCE) {
                Path fixture = context.getFilesDir().toPath().resolve("reference-boot");
                Path seed = fixture.resolve("userdata.qcow2");
                Path stockSeed = fixture.resolve("userdata-stock.qcow2");
                if (preview != null && Files.isRegularFile(stockSeed)) seed = stockSeed;
                system = instance.resolve("display-order-system.img");
                ramdisk = fixture.resolve("initrd.img");
                if (!Files.isRegularFile(seed) || !Files.isRegularFile(system)
                    || !Files.isRegularFile(ramdisk)) {
                    throw new IOException("The reference boot fixture is incomplete");
                }
                Path systemOverlay = fixture.resolve("system.qcow2");
                Path stockSystem = fixture.resolve("system-stock.qcow2");
                if (preview != null && Files.isRegularFile(stockSystem)) systemOverlay = stockSystem;
                Path vendorOverlay = fixture.resolve("vendor.qcow2");
                if (Files.isRegularFile(systemOverlay) && Files.isRegularFile(vendorOverlay)) {
                    ArmUserdata.validate(context, system, systemOverlay, session);
                    ArmUserdata.validate(context, vendor, vendorOverlay, session);
                    system = systemOverlay;
                    vendor = vendorOverlay;
                }
                userdata = ArmUserdata.prepare(context, seed, session, session, "qcow2");
            } else if (mode == UserdataMode.PROVISIONED) {
                Path seed = instance.resolve("provisioned-userdata.qcow2");
                if (!Files.isRegularFile(seed)) throw new IOException("Provisioned userdata is missing");
                userdata = session.resolve("userdata.qcow2");
                Files.copy(seed, userdata);
                ArmUserdata.validate(context, base, userdata, session);
            } else {
                userdata = ArmUserdata.prepare(context, base,
                    mode == UserdataMode.INSTANCE ? instance : session, session);
            }
            if (mode != UserdataMode.REFERENCE) {
                ArmRamdisk.prepare(context, image.resolve("source_ramdisk"), ramdisk);
            }
            if (installed) {
                try (var input = new java.io.DataInputStream(context.getAssets().open("reference-1792.dtb"))) {
                    byte[] dtb = new byte[input.available()];
                    input.readFully(dtb);
                    Files.write(session.resolve("guest.dtb"), engine.guestMib() == FULL_REFERENCE_GUEST_MIB
                        ? dtb : resizeMemory(dtb, engine.guestMib()));
                }
                ArmRamdisk.appendTuning(context, ramdisk,
                    EngineTuning.setting(context, "KURUMI_GUEST_LOG_LEVEL"),
                    EngineTuning.setting(context, "KURUMI_GUEST_TRIM"));
                try {
                    return boot(context, image, system, vendor, ramdisk, userdata, session,
                        mode, deadline, engine, progress, preview, true, false);
                } finally {
                    keepLastSession(context, session);
                }
            }
            String result = boot(context, image, system, vendor, ramdisk, userdata, session,
                mode, deadline, engine, progress, preview, false, true);
            if (mode == UserdataMode.DIAGNOSTIC) {
                Files.move(userdata, diagnostic, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                return result + "\n\nDiagnostic overlay: "
                    + context.getFilesDir().toPath().relativize(diagnostic);
            }
            return result;
        } finally {
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(session)) {
                for (Path entry : entries) Files.deleteIfExists(entry);
            }
            Files.deleteIfExists(session);
        }
    }

    private static String boot(Context context, Path image, Path system, Path vendor, Path ramdisk,
                               Path userdata, Path session,
                               UserdataMode mode, int deadline, EngineProfile engine,
                               Consumer<String> progress, BiConsumer<Bitmap, Path> preview,
                               boolean staged, boolean diagnostics) throws Exception {
        ActivityManager manager = context.getSystemService(ActivityManager.class);
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        manager.getMemoryInfo(memory);
        int requiredMib = engine.guestMib() >= FULL_REFERENCE_GUEST_MIB
            ? FULL_REFERENCE_REQUIRED_MIB + (engine.guestMib() - FULL_REFERENCE_GUEST_MIB) : 1728;
        // A phone with 7 GiB or more frees cached apps for us (foreground app plus
        // foreground service); only refuse when it is already short.
        if (memory.totalMem >= 7L * 1024 * MIB) requiredMib = Math.min(requiredMib, 1536);
        if (memory.lowMemory || memory.availMem < requiredMib * MIB) {
            throw new IOException("Not enough available memory for ARM64 boot. Close other apps and retry.");
        }
        String deviceTreeName = "android-" + engine.guestMib() + ".dtb";
        Path deviceTree = session.resolve(deviceTreeName);
        if (staged) {
            deviceTree = session.resolve("guest.dtb");
        } else {
            try (var asset = context.getAssets().open(deviceTreeName)) {
                Files.copy(asset, deviceTree);
            }
        }
        Path log = staged ? session.resolve("serial.log") : context.getFilesDir().toPath().resolve("arm64-serial.log");
        Path frame = log.resolveSibling("arm64-frame.bmp");
        boolean live = preview != null;
        String commandLine = live
            ? COMMAND_LINE + " ip=10.0.2.15::10.0.2.2:255.255.255.0:kurumi:eth0:off"
            : COMMAND_LINE + ",express_touchscreen_init,express_keyboard_init";
        Path liveFrame = session.resolve("live.bmp");
        Path monitor = session.resolve("input.sock");
        // The app keeps its own monitor for live touch so tools can still use input.sock.
        Path touchMonitor = session.resolve("touch.sock");
        if (!live) Files.deleteIfExists(frame);
        ArrayList<String> command = new ArrayList<>(Arrays.asList(
            EngineSmoke.executable(context).getAbsolutePath(), "-nodefaults",
            "-machine", "virt-7.1,gic-version=3", "-accel",
            engine.cacheMib() != 0 ? "tcg,thread=multi,tb-size=" + engine.cacheMib() : "tcg,thread=multi",
            "-cpu", "cortex-a57,cntfrq=" + engine.counterHz(),
            "-dtb", deviceTree.toString(),
            "-smp", "4", "-m", Integer.toString(engine.guestMib()), "-display", "none", "-monitor", "none",
            "-serial", "stdio", "-no-reboot", "-kernel", image.resolve("kernel").toString(),
            "-initrd", ramdisk.toString(), "-append", commandLine));
        var devices = Arrays.asList("-device", "teleport", "-audiodev", "none,id=silent",
            "-device", "intel-hda", "-device", "hda-output,audiodev=silent");
        if (live) command.addAll(devices);
        Path[] disks = {system, vendor, image.resolve("sys_prod")};
        for (int i = 0; i < disks.length; i++) {
            String format = disks[i].getFileName().toString().endsWith(".qcow2") ? "qcow2" : "raw";
            // Only the disposable copy of the template can receive the wallpapers and browser assets.
            boolean sessionSystem = i == 0 && staged && mode == UserdataMode.REFERENCE
                && !diagnostics && system.equals(session.resolve("system.qcow2"));
            command.addAll(Arrays.asList("-drive", "if=none,id=disk" + i + ",format=" + format
                + (sessionSystem ? ",file=" : ",readonly=on,file=") + disks[i], "-device", "virtio-blk-pci,drive=disk" + i));
        }
        command.addAll(Arrays.asList("-drive", "if=none,id=disk3,format=qcow2,file=" + userdata,
            "-device", "virtio-blk-pci,drive=disk3"));
        if (!live) command.addAll(devices);
        if (live) {
            command.addAll(Arrays.asList("-qmp", "unix:" + monitor + ",server=on,wait=off",
                "-qmp", "unix:" + touchMonitor + ",server=on,wait=off",
                "-netdev", "user,id=lab,restrict=on" + (staged && mode == UserdataMode.REFERENCE ? ",hostfwd=tcp:127.0.0.1:" + BrowserInstaller.PORT + "-10.0.2.15:8710" : ""),
                "-device", "virtio-net-pci,netdev=lab,romfile="));
        }
        if (staged && diagnostics) {
            command.add("-S");
            command.addAll(0, Arrays.asList("/system/bin/sh", "-c",
                "echo $$ > \"$1\"; shift; exec \"$@\"", "_", session.resolve("qemu.pid").toString()));
        }

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(context.getFilesDir());
        builder.environment().put("TMPDIR", session.toString());
        builder.environment().put(live ? "TELEPORT_LIVE_PREVIEW" : "TELEPORT_SCANOUT_DUMP",
            (live ? liveFrame : frame).toString());
        if (diagnostics) builder.environment().put("TELEPORT_DRAW_PROBE", "1");
        Path rgba = session.resolve("preview.rgba");
        if (live && !diagnostics) {
            builder.environment().put("KURUMI_FAST_PREVIEW", "1");
            builder.environment().put("KURUMI_RGBA_PREVIEW", rgba.toString());
        }
        builder.environment().put("KURUMI_TELEPORT_POLL_OUTPUT", "1");
        if (live) builder.environment().put("KURUMI_TELEPORT_NATIVE_TOUCH", "1");
        if (staged && diagnostics) builder.environment().put("KURUMI_TELEPORT_COMMIT_TRACE", "1");
        if (engine.compactDisplay()) builder.environment().put("KURUMI_COMPACT_GUEST_DISPLAY", "1");
        // The clock governor may only speed the guest up once its boot is complete.
        Path timescaleArm = session.resolve("timescale-arm");
        Files.deleteIfExists(timescaleArm);
        builder.environment().put("KURUMI_TIMESCALE_ARM_FILE", timescaleArm.toString());
        builder.environment().put("LD_LIBRARY_PATH", context.getApplicationInfo().nativeLibraryDir);
        EngineTuning.apply(context, command, builder.environment());
        String applied = EngineTuning.describe(command, builder.environment());
        Files.write(session.resolve("engine-tuning.txt"), applied.getBytes(StandardCharsets.UTF_8));
        // Append mode lets a long session rotate the log without stopping QEMU.
        Files.deleteIfExists(log);
        Process process = builder.redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile())).start();
        Process sampler = null;
        String outcome;
        try (GuestFrameBuffer frames = new GuestFrameBuffer(rgba);
             PrintWriter health = staged ? new PrintWriter(session.resolve("app-health.log").toFile()) : null) {
            if (health != null) {
                health.printf("START app_pid=%d elapsed_ms=%d%n", android.os.Process.myPid(), SystemClock.elapsedRealtime());
                health.flush();
            }
            if (staged && diagnostics) {
                sampler = new ProcessBuilder("/system/bin/sh", "arm-vcpus.sh", "4")
                    .directory(session.toFile()).redirectErrorStream(true)
                    .redirectOutput(session.resolve("arm.log").toFile()).start();
                sampler.getOutputStream().close();
            }
            progress.accept("QEMU running. Waiting for guest output...");
            process.getOutputStream().close();
            outcome = "Boot timed out after " + deadline + " seconds without a frame";
            long start = SystemClock.elapsedRealtime();
            long nextConsole = start;
            long nextCheck = start;
            long firstFrameTime = 0;
            FileTime displayed = null;
            long sharedFrames = 0;
            long launcherTime = 0;
            boolean timescaleArmed = false;
            long scanned = 0;
            boolean published = false;
            // Diagnostic lab runs end after a fixed observation window; a user's session
            // runs until it is stopped.
            while (staged && firstFrameTime != 0
                    ? !diagnostics || SystemClock.elapsedRealtime() - firstFrameTime < 1_050_000L
                    : displayed != null || SystemClock.elapsedRealtime() - start < deadline * 1000L) {
                int waitMs = !live ? 1000 : displayed != null && !diagnostics ? 40 : 250;
                if (process.waitFor(waitMs, TimeUnit.MILLISECONDS)) {
                    outcome = "QEMU exited (" + process.exitValue() + ")";
                    break;
                }
                long now = SystemClock.elapsedRealtime();
                if (displayed == null && now >= nextConsole && EngineHost.booting()) {
                    nextConsole = now + 1000;
                    try {
                        String output = tail(log, 4096).trim();
                        EngineHost.setBootLog(output + "\nBooting HarmonyOS  " + (now - start) / 1000 + " s");
                    } catch (IOException ignored) {
                        // A missed console refresh must not interrupt the guest.
                    }
                }
                if (now >= nextCheck) {
                    nextCheck = now + 5000;
                    if (Files.size(log) >= (staged ? 16 : 2) * 1024 * 1024) {
                        if (diagnostics || !staged) {
                            outcome = "Serial log size limit reached";
                            break;
                        }
                        Files.write(session.resolve("serial-prev.log"),
                            tail(log, 1024 * 1024).getBytes(StandardCharsets.UTF_8));
                        try (FileChannel channel = FileChannel.open(log.toAbsolutePath(), StandardOpenOption.WRITE)) {
                            channel.truncate(0);
                        }
                        scanned = 0;
                    }
                    manager.getMemoryInfo(memory);
                    if (health != null) {
                        health.printf("HEALTH elapsed_ms=%d available_bytes=%d guest_mib=%d shared_frames=%d%n",
                            now, memory.availMem, engine.guestMib(), sharedFrames);
                        health.flush();
                    }
                    if (memory.lowMemory || memory.availMem < (staged ? 320 : 384) * MIB) {
                        outcome = "Boot stopped to preserve Android memory ("
                            + memory.availMem / MIB + " MiB available)";
                        break;
                    }
                    String serial = tail(log, 8192).trim();
                    int lastLine = serial.lastIndexOf('\n');
                    String latest = serial.substring(lastLine + 1);
                    if (latest.length() > 160) latest = latest.substring(0, 160);
                    if (displayed == null) {
                        progress.accept("QEMU running (" + (now - start) / 1000 + " s)"
                            + (latest.isEmpty() ? "" : "\n" + latest));
                    }
                    // Scan everything written since the last check: a marker can scroll out of
                    // the tail between two checks (the governor then never armed).
                    String fresh;
                    try (RandomAccessFile reader = new RandomAccessFile(log.toFile(), "r")) {
                        long size = reader.length();
                        long from = Math.max(0, Math.max(scanned - 256, size - 4 * 1024 * 1024));
                        byte[] bytes = new byte[(int) (size - from)];
                        reader.seek(from);
                        reader.readFully(bytes);
                        fresh = new String(bytes, StandardCharsets.UTF_8);
                        scanned = size;
                    }
                    if (fresh.contains("Kernel panic - not syncing")) {
                        outcome = "Guest kernel panicked";
                        break;
                    }
                    if (launcherTime == 0 && fresh.contains("bootfail stop timer launcher.ready")) {
                        launcherTime = now;
                        if (live && staged && !diagnostics && mode == UserdataMode.REFERENCE) {
                            BrowserInstaller.start(process, session);
                        }
                    }
                    // SceneBoard keeps initialising after launcher.ready; give it 30 s.
                    if (!timescaleArmed && launcherTime != 0 && now - launcherTime >= 30_000) {
                        Files.write(timescaleArm, new byte[0]);
                        timescaleArmed = true;
                        if (health != null) {
                            health.printf("TIMESCALE_ARMED elapsed_ms=%d%n", now);
                            health.flush();
                        }
                    }
                }
                if (live && Files.isRegularFile(liveFrame)) {
                    if (!published && frames.enabled()) {
                        EngineHost.publishFrames(frames, touchMonitor);
                        published = true;
                    }
                    FileTime updated = Files.getLastModifiedTime(liveFrame);
                    if (!updated.equals(displayed)) {
                        Bitmap bitmap = BitmapFactory.decodeFile(liveFrame.toString());
                        if (bitmap != null && (!staged || firstFrameTime != 0 || hasNonuniformPixels(bitmap))) {
                            if (displayed == null) {
                                if (!diagnostics) frames.enable(bitmap);
                                progress.accept("Guest preview running");
                                if (staged) {
                                    Files.copy(liveFrame, session.resolve("first-frame.bmp"));
                                    firstFrameTime = now;
                                    outcome = "Guest preview observation window complete";
                                    health.printf("FRAME elapsed_ms=%d%n", now);
                                    health.flush();
                                }
                            }
                            displayed = updated;
                            preview.accept(bitmap, monitor);
                            EngineHost.publishStill(bitmap, touchMonitor);
                        }
                    }
                } else if (!live && Files.isRegularFile(frame)) {
                    BitmapFactory.Options bounds = new BitmapFactory.Options();
                    bounds.inJustDecodeBounds = true;
                    BitmapFactory.decodeFile(frame.toString(), bounds);
                    outcome = bounds.outWidth > 0 && bounds.outHeight > 0
                        ? "Guest frame captured (" + bounds.outWidth + " x " + bounds.outHeight + ")"
                        : "QEMU produced an unreadable frame";
                    break;
                }
                if (staged && sampler != null && !sampler.isAlive() && sampler.exitValue() != 0) {
                    outcome = "Could not arm staged QEMU; see arm.log";
                    break;
                }
            }
            if (health != null) {
                health.printf("STOP elapsed_ms=%d result=%s%n", SystemClock.elapsedRealtime(), outcome);
                health.flush();
            }
        } finally {
            EngineHost.withdrawFrames();
            if (sampler != null && sampler.isAlive()) sampler.destroy();
            if (process.isAlive()) {
                process.destroy();
                try {
                    if (!process.waitFor(5, TimeUnit.SECONDS)) process.destroyForcibly();
                } catch (InterruptedException error) {
                    process.destroyForcibly();
                    throw error;
                }
            }
        }
        Files.write(log.resolveSibling("arm64-boot-result.txt"),
            (outcome + "\nUserdata: " + mode + "\nCounter: "
                + engine.counterHz() + " Hz\nGuest RAM: " + engine.guestMib() + " MiB\nTCG cache: "
                + (engine.cacheMib() == 0 ? "default" : engine.cacheMib() + " MiB")
                + "\nDisplay: " + (engine.compactDisplay() ? "672x1386" : "1344x2772") + "\n")
                .getBytes(StandardCharsets.UTF_8));
        android.util.Log.i("Kurumi", "Guest session ended: " + outcome);
        return outcome + "\n\n" + tail(log, 6000);
    }

    private static boolean hasNonuniformPixels(Bitmap bitmap) {
        int initial = bitmap.getPixel(0, 0);
        for (int row = 0; row <= 16; row++) {
            for (int col = 0; col <= 8; col++) {
                if (bitmap.getPixel(col * (bitmap.getWidth() - 1) / 8,
                        row * (bitmap.getHeight() - 1) / 16) != initial) return true;
            }
        }
        return false;
    }

    static String bootMilestone(Path path) throws IOException {
        String serial = tail(path, 512 * 1024);
        if (serial.contains("bootfail stop timer launcher.ready")) return "Launcher started";
        if (serial.contains("bootfail stop timer lockscreen.ready")) return "Lock screen started";
        if (serial.contains("bootfail stop timer wms.ready")) return "Window Manager ready";
        if (serial.contains("bootfail stop timer bms.main.bundles.ready")) return "Bundle Manager ready";
        if (serial.contains("bootfail stop timer renderservice.ready")) return "Render Service ready";
        return "";
    }

    private static String tail(Path path, int maximum) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(path.toFile(), "r")) {
            long size = file.length();
            byte[] tail = new byte[(int) Math.min(size, maximum)];
            file.seek(size - tail.length);
            file.readFully(tail);
            return new String(tail, StandardCharsets.UTF_8);
        }
    }
}
