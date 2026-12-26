package re.keowu.kurumi.emulator;

import android.app.Activity;
import android.app.Instrumentation;
import android.os.Bundle;

public final class SmokeInstrumentation extends Instrumentation {
    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            result.putString("stream", EngineSmoke.run(getTargetContext()) + "\n");
            finish(Activity.RESULT_OK, result);
        } catch (Exception failure) {
            result.putString("stream", "Engine smoke failed: " + failure + "\n");
            finish(Activity.RESULT_CANCELED, result);
        }
    }
}
