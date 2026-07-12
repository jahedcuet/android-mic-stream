package com.example.micudpstream;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.widget.Toast;

/**
 * Foreground service that owns the {@link AudioStreamer} so microphone capture
 * keeps running while the app is in the background.
 */
public class StreamingService extends Service {

    public static final String ACTION_START = "com.example.micudpstream.START";
    public static final String ACTION_STOP = "com.example.micudpstream.STOP";

    public static final String EXTRA_IP = "ip";
    public static final String EXTRA_PORT = "port";
    public static final String EXTRA_CODEC = "codec";
    public static final String EXTRA_SAMPLE_RATE = "sampleRate";
    public static final String EXTRA_CHANNELS = "channels";
    public static final String EXTRA_FEC = "fec";
    public static final String EXTRA_FEC_GROUP = "fecGroup";

    private static final String CHANNEL_ID = "mic_udp_stream";
    private static final int NOTIFICATION_ID = 1;

    // Exposed so the UI can reflect state without binding to the service.
    public static volatile boolean isStreaming = false;
    public static volatile String statusInfo = "";
    public static volatile String lastError = null;

    private AudioStreamer streamer;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            stopStreaming();
            return START_NOT_STICKY;
        }

        String ip = intent.getStringExtra(EXTRA_IP);
        int port = intent.getIntExtra(EXTRA_PORT, 5004);
        AudioStreamer.Codec codec = AudioStreamer.Codec.valueOf(
                intent.getStringExtra(EXTRA_CODEC));
        int sampleRate = intent.getIntExtra(EXTRA_SAMPLE_RATE, 48000);
        int channels = intent.getIntExtra(EXTRA_CHANNELS, 1);
        boolean fec = intent.getBooleanExtra(EXTRA_FEC, false);
        int fecGroup = intent.getIntExtra(EXTRA_FEC_GROUP, 4);

        startForegroundWithNotification("Streaming to " + ip + ":" + port);

        lastError = null;
        streamer = new AudioStreamer(ip, port, codec, sampleRate, channels, fec, fecGroup,
                new AudioStreamer.StatusListener() {
                    @Override
                    public void onStarted(String info) {
                        isStreaming = true;
                        statusInfo = info;
                    }

                    @Override
                    public void onError(final String message) {
                        lastError = message;
                        isStreaming = false;
                        postToast("Stream error: " + message);
                        stopSelf();
                    }

                    @Override
                    public void onStopped() {
                        isStreaming = false;
                    }
                });
        streamer.start();
        isStreaming = true;
        return START_NOT_STICKY;
    }

    private void stopStreaming() {
        if (streamer != null) {
            streamer.stop();
            streamer = null;
        }
        isStreaming = false;
        stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        stopStreaming();
        super.onDestroy();
    }

    private void startForegroundWithNotification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                    getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(channel);
        }

        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, openIntent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        Notification notification = builder
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private void postToast(final String message) {
        android.os.Handler main = new android.os.Handler(getMainLooper());
        main.post(() -> Toast.makeText(getApplicationContext(), message, Toast.LENGTH_LONG).show());
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
