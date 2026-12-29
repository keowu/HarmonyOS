package re.keowu.kurumi.emulator;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/**
 * Foreground service held while the emulator engine runs.
 *
 * Without it, Android moves the app and its QEMU child to the background
 * cpuset (LITTLE cores only on most phones) as soon as the screen turns off
 * or another app comes to the front, which slows the guest several-fold.
 */
public final class EngineService extends Service {
    private static final String CHANNEL = "engine";
    private static final int NOTIFICATION = 1;
    private static final String ACTION_STOP = "re.keowu.kurumi.emulator.STOP_ENGINE";

    static void start(Context context) {
        try {
            context.startForegroundService(new Intent(context, EngineService.class));
        } catch (RuntimeException error) {
            // Not allowed from the background; the engine still runs, only slower.
        }
    }

    static void stop(Context context) {
        context.stopService(new Intent(context, EngineService.class));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            EngineHost.stop();
            return START_NOT_STICKY;
        }
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "HarmonyOS engine",
            NotificationManager.IMPORTANCE_LOW));
        android.app.PendingIntent open = android.app.PendingIntent.getActivity(this, 0,
            new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            android.app.PendingIntent.FLAG_IMMUTABLE);
        android.app.PendingIntent stop = android.app.PendingIntent.getService(this, 1,
            new Intent(this, EngineService.class).setAction(ACTION_STOP),
            android.app.PendingIntent.FLAG_IMMUTABLE);
        Notification notification = new Notification.Builder(this, CHANNEL)
            .setContentTitle("HarmonyOS is running")
            .setContentText("Tap to return. The guest keeps running in the background.")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(open)
            .addAction(new Notification.Action.Builder(null, "Stop HarmonyOS", stop).build())
            .setOngoing(true)
            .build();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION, notification);
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
