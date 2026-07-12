package com.example.micudpstream;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.example.micudpstream.databinding.ActivityMainBinding;

public class MainActivity extends AppCompatActivity {

    private static final int REQ_PERMISSIONS = 101;

    private static final String[] CODECS = {"PCM (raw)", "AAC", "Opus"};
    private static final AudioStreamer.Codec[] CODEC_VALUES = {
            AudioStreamer.Codec.PCM, AudioStreamer.Codec.AAC, AudioStreamer.Codec.OPUS
    };
    private static final Integer[] SAMPLE_RATES = {8000, 16000, 24000, 44100, 48000};

    private ActivityMainBinding binding;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Runnable poller;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        binding = ActivityMainBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());

        binding.spinnerCodec.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, CODECS));
        binding.spinnerSampleRate.setAdapter(new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_dropdown_item, SAMPLE_RATES));
        binding.spinnerSampleRate.setSelection(SAMPLE_RATES.length - 1); // 48000

        binding.btnToggle.setOnClickListener(v -> onToggle());
        setupPoller();
    }

    private void onToggle() {
        if (StreamingService.isStreaming) {
            stopStreaming();
        } else {
            if (ensurePermissions()) {
                startStreaming();
            }
        }
    }

    private boolean ensurePermissions() {
        java.util.List<String> needed = new java.util.ArrayList<>();
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!needed.isEmpty()) {
            ActivityCompat.requestPermissions(this,
                    needed.toArray(new String[0]), REQ_PERMISSIONS);
            return false;
        }
        return true;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMISSIONS) {
            boolean audioGranted = false;
            for (int i = 0; i < permissions.length; i++) {
                if (Manifest.permission.RECORD_AUDIO.equals(permissions[i])
                        && grantResults[i] == PackageManager.PERMISSION_GRANTED) {
                    audioGranted = true;
                }
            }
            if (audioGranted) {
                startStreaming();
            } else {
                toast("Microphone permission is required.");
            }
        }
    }

    private void startStreaming() {
        String ip = binding.editIp.getText() == null ? "" : binding.editIp.getText().toString().trim();
        String portStr = binding.editPort.getText() == null ? "" : binding.editPort.getText().toString().trim();

        if (TextUtils.isEmpty(ip)) {
            toast("Enter a destination IP.");
            return;
        }
        int port;
        try {
            port = Integer.parseInt(portStr);
        } catch (NumberFormatException e) {
            toast("Enter a valid port.");
            return;
        }
        if (port < 1 || port > 65535) {
            toast("Port must be 1-65535.");
            return;
        }

        AudioStreamer.Codec codec = CODEC_VALUES[binding.spinnerCodec.getSelectedItemPosition()];
        int sampleRate = SAMPLE_RATES[binding.spinnerSampleRate.getSelectedItemPosition()];
        int channels = binding.checkStereo.isChecked() ? 2 : 1;
        boolean fec = binding.checkFec.isChecked();
        int fecGroup = 4;

        Intent intent = new Intent(this, StreamingService.class);
        intent.setAction(StreamingService.ACTION_START);
        intent.putExtra(StreamingService.EXTRA_IP, ip);
        intent.putExtra(StreamingService.EXTRA_PORT, port);
        intent.putExtra(StreamingService.EXTRA_CODEC, codec.name());
        intent.putExtra(StreamingService.EXTRA_SAMPLE_RATE, sampleRate);
        intent.putExtra(StreamingService.EXTRA_CHANNELS, channels);
        intent.putExtra(StreamingService.EXTRA_FEC, fec);
        intent.putExtra(StreamingService.EXTRA_FEC_GROUP, fecGroup);
        ContextCompat.startForegroundService(this, intent);

        setControlsEnabled(false);
        binding.btnToggle.setText("Stop Streaming");
    }

    private void stopStreaming() {
        Intent intent = new Intent(this, StreamingService.class);
        intent.setAction(StreamingService.ACTION_STOP);
        startService(intent);
        setControlsEnabled(true);
        binding.btnToggle.setText("Start Streaming");
    }

    private void setControlsEnabled(boolean enabled) {
        binding.editIp.setEnabled(enabled);
        binding.editPort.setEnabled(enabled);
        binding.spinnerCodec.setEnabled(enabled);
        binding.spinnerSampleRate.setEnabled(enabled);
        binding.checkStereo.setEnabled(enabled);
        binding.checkFec.setEnabled(enabled);
    }

    private void setupPoller() {
        poller = new Runnable() {
            @Override
            public void run() {
                if (StreamingService.lastError != null) {
                    binding.textStatus.setText("Error: " + StreamingService.lastError);
                    setControlsEnabled(true);
                    binding.btnToggle.setText("Start Streaming");
                } else if (StreamingService.isStreaming) {
                    binding.btnToggle.setText("Stop Streaming");
                    setControlsEnabled(false);
                    binding.textStatus.setText(StreamingService.statusInfo
                            + "\n\nPackets sent: " + AudioStreamer.packetsSent.get()
                            + "\nBytes sent:   " + AudioStreamer.bytesSent.get());
                } else {
                    binding.textStatus.setText("Idle.");
                }
                handler.postDelayed(this, 500);
            }
        };
        handler.post(poller);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (poller != null) handler.removeCallbacks(poller);
        binding = null;
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
    }
}
