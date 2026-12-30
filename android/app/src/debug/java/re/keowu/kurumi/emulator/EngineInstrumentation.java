package re.keowu.kurumi.emulator;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.Bundle;

public final class EngineInstrumentation extends Instrumentation {
    private String image;
    private boolean graphics;
    private boolean fresh;
    private boolean keepFresh;
    private boolean provisioned;
    private boolean reference;
    private boolean slowCounter;
    private boolean boundedCache;
    private boolean startupComparison;
    private boolean compactDisplay;
    private String timeout;

    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        image = arguments.getString("image");
        graphics = "true".equals(arguments.getString("graphics"));
        fresh = "true".equals(arguments.getString("fresh"));
        keepFresh = "true".equals(arguments.getString("keepFresh"));
        provisioned = "true".equals(arguments.getString("provisioned"));
        reference = "true".equals(arguments.getString("reference"));
        slowCounter = "true".equals(arguments.getString("slowCounter"));
        boundedCache = "true".equals(arguments.getString("boundedCache"));
        startupComparison = "true".equals(arguments.getString("startupComparison"));
        compactDisplay = "true".equals(arguments.getString("compactDisplay"));
        timeout = arguments.getString("timeout");
        start();
    }

    @Override
    public void onStart() {
        Bundle result = new Bundle();
        try {
            String output;
            if (graphics) {
                output = graphicsProbe();
            } else if (image == null) {
                output = EngineSmoke.run(getTargetContext());
            } else {
                if (!image.matches("[a-z0-9][a-z0-9.-]*")) throw new IllegalArgumentException("Invalid image directory");
                if ((fresh ? 1 : 0) + (provisioned ? 1 : 0) + (reference ? 1 : 0) > 1) {
                    throw new IllegalArgumentException("Select only one userdata mode");
                }
                ArmBootProbe.UserdataMode mode = reference ? ArmBootProbe.UserdataMode.REFERENCE
                    : provisioned ? ArmBootProbe.UserdataMode.PROVISIONED
                    : fresh ? (keepFresh ? ArmBootProbe.UserdataMode.DIAGNOSTIC : ArmBootProbe.UserdataMode.FRESH)
                    : ArmBootProbe.UserdataMode.INSTANCE;
                var context = getTargetContext();
                var path = context.getFilesDir().toPath().resolve("images").resolve(image);
                if ((slowCounter || boundedCache) && timeout == null) {
                    throw new IllegalArgumentException("Engine comparison requires an explicit timeout");
                }
                if (compactDisplay && !startupComparison) {
                    throw new IllegalArgumentException("Compact display requires startup comparison");
                }
                if (startupComparison) {
                    if (!reference || timeout == null || slowCounter || boundedCache) {
                        throw new IllegalArgumentException("Startup comparison requires reference and timeout only");
                    }
                    output = ArmBootProbe.runStartupComparison(context, path, Integer.parseInt(timeout), compactDisplay);
                } else {
                    output = timeout == null ? ArmBootProbe.run(context, path, mode)
                        : ArmBootProbe.run(context, path, mode, Integer.parseInt(timeout),
                            slowCounter, boundedCache, message -> {});
                }
            }
            result.putString("stream", output + "\n");
            finish(Activity.RESULT_OK, result);
        } catch (Exception error) {
            result.putString("stream", error.toString() + "\n");
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private String graphicsProbe() throws Exception {
        java.io.File executable = new java.io.File(
            getTargetContext().getApplicationInfo().nativeLibraryDir, "libkurumi-egl-probe.so");
        Process process = new ProcessBuilder(executable.getAbsolutePath()).redirectErrorStream(true).start();
        try {
            if (!process.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)) {
                throw new java.io.IOException("EGL probe timed out");
            }
            byte[] data = new byte[4096];
            int count = process.getInputStream().read(data);
            String output = count > 0 ? new String(data, 0, count, java.nio.charset.StandardCharsets.UTF_8) : "";
            if (process.exitValue() != 0 || !output.startsWith("EGL_READBACK_OK:")) {
                throw new java.io.IOException("EGL probe failed: " + output);
            }
            return output.trim();
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
