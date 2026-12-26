package re.keowu.kurumi.emulator;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Button;
import android.widget.ArrayAdapter;
import android.widget.Spinner;
import android.widget.ScrollView;
import android.view.WindowManager;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import org.json.JSONArray;
import org.json.JSONObject;
import android.widget.LinearLayout;
import android.widget.TextView;

public final class MainActivity extends Activity {
    private Thread worker;
    private Thread downloadWorker;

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
        ScrollView screen = new ScrollView(this);
        screen.setFitsSystemWindows(true);
        screen.addView(content);
        setContentView(screen);
        addImages(content);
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

    private void addImages(LinearLayout content) {
        ArrayList<JSONObject> images = new ArrayList<>();
        ArrayList<String> labels = new ArrayList<>();
        Spinner catalog = new Spinner(this);
        content.addView(catalog);
        Button download = new Button(this);
        download.setText("Download");
        content.addView(download);
        Button cancel = new Button(this);
        cancel.setText("Cancel");
        cancel.setEnabled(false);
        content.addView(cancel);
        TextView status = new TextView(this);
        status.setAccessibilityLiveRegion(TextView.ACCESSIBILITY_LIVE_REGION_POLITE);
        content.addView(status);

        Path library = getFilesDir().toPath().resolve("images");
        try (InputStream input = getAssets().open("downloads.json")) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) bytes.write(buffer, 0, count);
            JSONObject document = new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
            if (document.getInt("schema_version") != 1) throw new IllegalStateException("Unsupported catalog");
            JSONArray entries = document.getJSONArray("images");
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.getJSONObject(i);
                if (!entry.optBoolean("available") || !"arm64".equals(entry.optString("architecture"))) continue;
                images.add(entry);
                labels.add(entry.getString("display_name") + " | " + entry.getString("architecture"));
            }
        } catch (Exception error) {
            status.setText("Catalog unavailable: " + error.getMessage());
            download.setEnabled(false);
            return;
        }
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        catalog.setAdapter(adapter);
        download.setEnabled(!images.isEmpty());
        cancel.setOnClickListener(view -> {
            if (downloadWorker != null) {
                downloadWorker.interrupt();
                cancel.setEnabled(false);
                status.setText("Cancelling...");
            }
        });
        download.setOnClickListener(view -> {
            int selected = catalog.getSelectedItemPosition();
            if (downloadWorker != null || selected < 0 || selected >= images.size()) return;
            JSONObject image = images.get(selected);
            catalog.setEnabled(false);
            download.setEnabled(false);
            cancel.setEnabled(true);
            status.setText("Connecting to GitHub...");
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            downloadWorker = new Thread(() -> {
                String result;
                try {
                    ImageDownload.install(library, image, message -> runOnUiThread(() -> {
                        if (!isDestroyed() && cancel.isEnabled()) status.setText(message);
                    }));
                    runOnUiThread(() -> {
                        if (!isDestroyed() && cancel.isEnabled()) status.setText("Preparing local guest files...");
                    });
                    ArmImagePreparation.prepare(this, ImageDownload.destination(library, image));
                    result = "Image verified; local guest files prepared";
                } catch (InterruptedException error) {
                    result = "Download cancelled";
                } catch (Exception error) {
                    result = Thread.currentThread().isInterrupted()
                        ? "Download cancelled" : "Image setup failed: " + error.getMessage();
                }
                String message = result;
                runOnUiThread(() -> {
                    downloadWorker = null;
                    if (isDestroyed()) return;
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    status.setText(message);
                    cancel.setEnabled(false);
                    download.setEnabled(true);
                    catalog.setEnabled(true);
                });
            }, "kurumi-image-download");
            downloadWorker.start();
        });
    }

    @Override protected void onDestroy() {
        if (worker != null) worker.interrupt();
        if (downloadWorker != null) downloadWorker.interrupt();
        super.onDestroy();
    }
}
