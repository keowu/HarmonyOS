package re.keowu.kurumi.emulator;

import android.app.ActivityManager;
import android.content.Context;
import android.os.SystemClock;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

final class LifecycleProbe {
    private static final long LIMIT_MS = 90_000;
    private static final long MEMORY_FLOOR = 320L * 1024 * 1024;

    static String run(Context context) {
        Process vm = null;
        try {
            Path work = Files.createTempDirectory(context.getCacheDir().toPath(), "activity-proof-");
            try (PrintWriter log = new PrintWriter(work.resolve("status.log").toFile())) {
                ProcessBuilder builder = new ProcessBuilder(
                    EngineSmoke.executable(context).getAbsolutePath(),
                    "-nodefaults", "-machine", "virt,gic-version=3", "-cpu", "cortex-a57",
                    "-accel", "tcg,thread=multi", "-smp", "2", "-m", "64", "-S",
                    "-display", "none", "-serial", "none", "-monitor", "none");
                builder.directory(work.toFile()).redirectErrorStream(true)
                    .redirectOutput(work.resolve("qemu.log").toFile());
                builder.environment().put("LD_LIBRARY_PATH", context.getApplicationInfo().nativeLibraryDir);
                ActivityManager manager = context.getSystemService(ActivityManager.class);
                ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
                manager.getMemoryInfo(memory);
                if (memory.lowMemory || memory.availMem < MEMORY_FLOOR) {
                    log.println("STOP reason=admission-memory");
                    return "QEMU lifecycle test: insufficient memory";
                }
                vm = builder.start();
                vm.getOutputStream().close();
                long start = SystemClock.elapsedRealtime();
                log.printf("START app_pid=%d elapsed_ms=%d%n", android.os.Process.myPid(), start);
                log.flush();
                String reason = "deadline";
                try {
                    while (SystemClock.elapsedRealtime() - start < LIMIT_MS) {
                        if (vm.waitFor(3, TimeUnit.SECONDS)) {
                            reason = "child-exit";
                            break;
                        }
                        manager.getMemoryInfo(memory);
                        log.printf("HEALTH elapsed_ms=%d available_bytes=%d%n",
                            SystemClock.elapsedRealtime(), memory.availMem);
                        log.flush();
                        if (memory.lowMemory || memory.availMem < MEMORY_FLOOR) {
                            reason = "memory";
                            break;
                        }
                    }
                } catch (InterruptedException cancelled) {
                    reason = "activity-closed";
                }
                if (vm.isAlive()) {
                    vm.destroy();
                    if (!vm.waitFor(3, TimeUnit.SECONDS)) vm.destroyForcibly();
                }
                boolean ended = vm.waitFor(3, TimeUnit.SECONDS);
                log.printf("STOP reason=%s elapsed_ms=%d exit=%s%n", reason,
                    SystemClock.elapsedRealtime(), ended ? Integer.toString(vm.exitValue()) : "pending");
                return "QEMU lifecycle test: " + reason;
            }
        } catch (Exception error) {
            return "QEMU lifecycle test failed: " + error.getMessage();
        } finally {
            if (vm != null && vm.isAlive()) vm.destroyForcibly();
        }
    }
}
