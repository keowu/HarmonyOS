package re.keowu.kurumi.emulator;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

final class GuestPreviewInput {
    private static final int PRESS_HOLD_MS = 120;
    private static final int SWIPE_STEPS = 12;
    private static final int SWIPE_STEP_MS = 80;

    static boolean monitorResponds(Path monitor) {
        try (LocalSocket socket = new LocalSocket()) {
            socket.connect(new LocalSocketAddress(monitor.toString(), LocalSocketAddress.Namespace.FILESYSTEM));
            socket.setSoTimeout(1000);
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            String greeting = in.readLine();
            return greeting != null && new JSONObject(greeting).has("QMP");
        } catch (IOException | org.json.JSONException ignored) {
            return false;
        }
    }

    static void gesture(Path monitor, float x0, float y0, float x1, float y1, boolean swipe) throws Exception {
        try (LocalSocket socket = new LocalSocket()) {
            socket.connect(new LocalSocketAddress(monitor.toString(), LocalSocketAddress.Namespace.FILESYSTEM));
            socket.setSoTimeout(2000);
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            BufferedWriter out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
            String greeting = in.readLine();
            if (greeting == null || !new JSONObject(greeting).has("QMP")) {
                throw new IOException("QEMU input monitor unavailable");
            }
            send(in, out, new JSONObject().put("execute", "qmp_capabilities"));
            send(in, out, input(position(x0, y0).put(button(true))));
            try {
                // Let the guest consume the press before sending movement or release.
                Thread.sleep(PRESS_HOLD_MS);
                if (swipe) {
                    for (int step = 1; step <= SWIPE_STEPS; step++) {
                        float fraction = (float) step / SWIPE_STEPS;
                        send(in, out, input(position(x0 + fraction * (x1 - x0), y0 + fraction * (y1 - y0))));
                        Thread.sleep(SWIPE_STEP_MS);
                    }
                }
            } finally {
                send(in, out, input(new JSONArray().put(button(false))));
            }
        }
    }

    private static JSONArray position(float x, float y) throws Exception {
        return new JSONArray().put(axis("x", x)).put(axis("y", y));
    }

    private static JSONObject axis(String axis, float fraction) throws Exception {
        int coordinate = Math.round(Math.max(0f, Math.min(1f, fraction)) * 0x7fff);
        return new JSONObject().put("type", "abs")
            .put("data", new JSONObject().put("axis", axis).put("value", coordinate));
    }

    private static JSONObject button(boolean down) throws Exception {
        return new JSONObject().put("type", "btn")
            .put("data", new JSONObject().put("button", "left").put("down", down));
    }

    private static JSONObject input(JSONArray events) throws Exception {
        return new JSONObject().put("execute", "input-send-event")
            .put("arguments", new JSONObject().put("events", events));
    }

    private static void send(BufferedReader in, BufferedWriter out, JSONObject request) throws Exception {
        out.write(request.toString());
        out.newLine();
        out.flush();
        for (String line; (line = in.readLine()) != null;) {
            JSONObject response = new JSONObject(line);
            if (response.has("return")) return;
            if (response.has("error")) throw new IOException(response.getJSONObject("error").optString("desc"));
        }
        throw new IOException("QEMU input monitor disconnected");
    }
}
