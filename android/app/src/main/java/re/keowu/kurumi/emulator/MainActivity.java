package re.keowu.kurumi.emulator;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

public final class MainActivity extends Activity {
    private Thread worker;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setFitsSystemWindows(true);
        Button test = new Button(this);
        test.setText("Test ARM64 engine");
        TextView result = new TextView(this);
        content.addView(test);
        content.addView(result);
        setContentView(content);
        test.setOnClickListener(view -> {
            test.setEnabled(false);
            result.setText("Starting QEMU...");
            worker = new Thread(() -> {
                String message;
                try {
                    message = EngineSmoke.run(this);
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception failure) {
                    message = "Engine test failed: " + failure.getMessage();
                }
                String outcome = message;
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    result.setText(outcome);
                    test.setEnabled(true);
                });
            }, "kurumi-engine-test");
            worker.start();
        });
    }

    @Override protected void onDestroy() {
        if (worker != null) worker.interrupt();
        super.onDestroy();
    }
}
