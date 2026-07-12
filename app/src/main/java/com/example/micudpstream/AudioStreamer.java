package com.example.micudpstream;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.util.Log;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Captures microphone audio and streams it to a UDP destination.
 *
 * The transport is connectionless UDP: datagrams are fired at the destination
 * with no handshake or acknowledgement. Supported payload encodings:
 *
 *   PCM  - raw signed 16-bit little-endian samples.
 *   AAC  - AAC-LC frames, each prefixed with a 7-byte ADTS header so a standard
 *          decoder (e.g. ffmpeg) can play the stream directly.
 *   OPUS - raw Opus packets produced by the platform MediaCodec Opus encoder
 *          (availability depends on the device).
 *
 * Each datagram is kept under {@link #MAX_PAYLOAD} bytes so it fits within a
 * typical network MTU without IP fragmentation.
 *
 * Optional Forward Error Correction (FEC): when enabled, every datagram carries
 * an 8-byte FEC header and, for every {@code fecGroup} data datagrams, one extra
 * XOR-parity datagram is transmitted. A receiver can rebuild any single datagram
 * lost within a group. The wire format is documented in the project README.
 */
public class AudioStreamer {

    public enum Codec { PCM, AAC, OPUS }

    public interface StatusListener {
        void onStarted(String info);
        void onError(String message);
        void onStopped();
    }

    private static final String TAG = "AudioStreamer";
    private static final int MAX_PAYLOAD = 1200;

    // FEC wire constants.
    static final byte FEC_MAGIC = (byte) 0xFE;
    static final int FEC_HEADER = 8;
    static final byte FEC_TYPE_DATA = 0;
    static final byte FEC_TYPE_PARITY = 1;

    // Live counters that the UI can poll.
    public static final AtomicLong packetsSent = new AtomicLong(0);
    public static final AtomicLong bytesSent = new AtomicLong(0);

    private final String host;
    private final int port;
    private final Codec codec;
    private final int sampleRate;
    private final int channelCount;
    private final boolean fecEnabled;
    private final int fecGroup;
    private final StatusListener listener;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread thread;

    public AudioStreamer(String host, int port, Codec codec, int sampleRate,
                         int channelCount, boolean fecEnabled, int fecGroup,
                         StatusListener listener) {
        this.host = host;
        this.port = port;
        this.codec = codec;
        this.sampleRate = sampleRate;
        this.channelCount = channelCount;
        this.fecEnabled = fecEnabled;
        this.fecGroup = Math.max(1, fecGroup);
        this.listener = listener;
    }

    public void start() {
        if (running.getAndSet(true)) return;
        packetsSent.set(0);
        bytesSent.set(0);
        thread = new Thread(this::run, "audio-streamer");
        thread.start();
    }

    public void stop() {
        running.set(false);
        if (thread != null) {
            thread.interrupt();
            thread = null;
        }
    }

    public boolean isRunning() {
        return running.get();
    }

    private void run() {
        DatagramSocket socket = null;
        AudioRecord record = null;
        MediaCodec encoder = null;
        try {
            InetAddress address = InetAddress.getByName(host);
            socket = new DatagramSocket();
            PacketEmitter emitter = new PacketEmitter(socket, address);

            int channelConfig = channelCount == 2
                    ? AudioFormat.CHANNEL_IN_STEREO
                    : AudioFormat.CHANNEL_IN_MONO;

            int minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig,
                    AudioFormat.ENCODING_PCM_16BIT);
            if (minBuf <= 0) {
                fail("Unsupported audio parameters (rate=" + sampleRate
                        + ", channels=" + channelCount + ")");
                return;
            }
            // 20 ms frame of PCM.
            int frameSamples = sampleRate / 50;
            int frameBytes = frameSamples * channelCount * 2;
            int bufferSize = Math.max(minBuf, frameBytes * 4);

            record = new AudioRecord(MediaRecorder.AudioSource.MIC, sampleRate,
                    channelConfig, AudioFormat.ENCODING_PCM_16BIT, bufferSize);
            if (record.getState() != AudioRecord.STATE_INITIALIZED) {
                fail("AudioRecord failed to initialize (missing RECORD_AUDIO permission?)");
                return;
            }

            if (codec != Codec.PCM) {
                encoder = createEncoder(codec, frameBytes);
            }

            record.startRecording();
            String info = codec + " " + sampleRate + "Hz "
                    + (channelCount == 2 ? "stereo" : "mono")
                    + (fecEnabled ? " +FEC(1/" + fecGroup + ")" : "")
                    + " -> " + host + ":" + port;
            if (listener != null) listener.onStarted(info);
            Log.i(TAG, "Streaming " + info);

            if (codec == Codec.PCM) {
                runPcm(record, emitter, frameBytes);
            } else {
                runEncoded(record, encoder, emitter, frameBytes);
            }
            emitter.flush();
        } catch (Exception e) {
            Log.e(TAG, "Streaming error", e);
            fail(e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            if (record != null) {
                try { record.stop(); } catch (Exception ignored) {}
                record.release();
            }
            if (encoder != null) {
                try { encoder.stop(); } catch (Exception ignored) {}
                encoder.release();
            }
            if (socket != null) socket.close();
            running.set(false);
            if (listener != null) listener.onStopped();
            Log.i(TAG, "Streaming stopped");
        }
    }

    // ---- Raw PCM path ----------------------------------------------------

    private void runPcm(AudioRecord record, PacketEmitter emitter,
                        int frameBytes) throws Exception {
        byte[] buffer = new byte[frameBytes];
        while (running.get()) {
            int read = record.read(buffer, 0, buffer.length);
            if (read > 0) {
                emitter.send(buffer, read);
            } else if (read < 0) {
                throw new IllegalStateException("AudioRecord.read error " + read);
            }
        }
    }

    // ---- Encoded (AAC / Opus) path --------------------------------------

    private void runEncoded(AudioRecord record, MediaCodec encoder,
                            PacketEmitter emitter, int frameBytes) throws Exception {
        byte[] pcm = new byte[frameBytes];
        MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();

        while (running.get()) {
            int read = record.read(pcm, 0, pcm.length);
            if (read < 0) {
                throw new IllegalStateException("AudioRecord.read error " + read);
            }
            if (read == 0) continue;

            int inIndex = encoder.dequeueInputBuffer(10_000);
            if (inIndex >= 0) {
                ByteBuffer inBuf = encoder.getInputBuffer(inIndex);
                inBuf.clear();
                inBuf.put(pcm, 0, read);
                long pts = System.nanoTime() / 1000;
                encoder.queueInputBuffer(inIndex, 0, read, pts, 0);
            }

            int outIndex = encoder.dequeueOutputBuffer(bufferInfo, 0);
            while (outIndex >= 0) {
                if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        && bufferInfo.size > 0) {
                    ByteBuffer outBuf = encoder.getOutputBuffer(outIndex);
                    outBuf.position(bufferInfo.offset);
                    outBuf.limit(bufferInfo.offset + bufferInfo.size);

                    byte[] payload;
                    if (codec == Codec.AAC) {
                        payload = new byte[7 + bufferInfo.size];
                        addAdtsHeader(payload, bufferInfo.size);
                        outBuf.get(payload, 7, bufferInfo.size);
                    } else {
                        payload = new byte[bufferInfo.size];
                        outBuf.get(payload, 0, bufferInfo.size);
                    }
                    emitter.send(payload, payload.length);
                }
                encoder.releaseOutputBuffer(outIndex, false);
                outIndex = encoder.dequeueOutputBuffer(bufferInfo, 0);
            }
        }
    }

    private MediaCodec createEncoder(Codec codec, int frameBytes) throws Exception {
        String mime = codec == Codec.AAC ? MediaFormat.MIMETYPE_AUDIO_AAC
                : MediaFormat.MIMETYPE_AUDIO_OPUS;
        MediaFormat format = MediaFormat.createAudioFormat(mime, sampleRate, channelCount);
        if (codec == Codec.AAC) {
            format.setInteger(MediaFormat.KEY_AAC_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            format.setInteger(MediaFormat.KEY_BIT_RATE, 128_000);
        } else {
            format.setInteger(MediaFormat.KEY_BIT_RATE, 64_000);
            // Ask the Opus encoder for in-band FEC when the platform supports it.
            format.setInteger("fec", 1);
        }
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, frameBytes * 2);

        MediaCodec encoder;
        try {
            encoder = MediaCodec.createEncoderByType(mime);
        } catch (Exception e) {
            throw new IllegalStateException(
                    "No " + codec + " encoder available on this device", e);
        }
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        encoder.start();
        return encoder;
    }

    /**
     * Builds a 7-byte ADTS header (no CRC) in front of an AAC-LC frame.
     */
    private void addAdtsHeader(byte[] packet, int frameLen) {
        int profile = 2; // AAC LC
        int freqIdx = samplingFrequencyIndex(sampleRate);
        int chanCfg = channelCount;
        int fullLen = frameLen + 7;

        packet[0] = (byte) 0xFF;
        packet[1] = (byte) 0xF1; // MPEG-4, no CRC
        packet[2] = (byte) (((profile - 1) << 6) | (freqIdx << 2) | (chanCfg >> 2));
        packet[3] = (byte) (((chanCfg & 3) << 6) | (fullLen >> 11));
        packet[4] = (byte) ((fullLen & 0x7FF) >> 3);
        packet[5] = (byte) (((fullLen & 7) << 5) | 0x1F);
        packet[6] = (byte) 0xFC;
    }

    private static int samplingFrequencyIndex(int rate) {
        switch (rate) {
            case 96000: return 0;
            case 88200: return 1;
            case 64000: return 2;
            case 48000: return 3;
            case 44100: return 4;
            case 32000: return 5;
            case 24000: return 6;
            case 22050: return 7;
            case 16000: return 8;
            case 12000: return 9;
            case 11025: return 10;
            case 8000: return 11;
            default: return 4;
        }
    }

    private void fail(String message) {
        running.set(false);
        if (listener != null) listener.onError(message);
    }

    /**
     * Fragments payloads to fit the MTU and, when FEC is enabled, wraps each
     * datagram with an 8-byte FEC header and periodically emits an XOR-parity
     * datagram that protects a group of data datagrams.
     *
     * FEC header layout (big-endian):
     *   [0]   magic  = 0xFE
     *   [1]   type   = 0 data, 1 parity
     *   [2-3] groupId
     *   [4]   index within group (0..fecGroup-1; parity carries fecGroup)
     *   [5]   fecGroup (data datagrams per parity)
     *   [6-7] block length (payload length carried by this datagram)
     *
     * Each data datagram's protected block is [2-byte payloadLen][payload]. The
     * parity datagram's payload is the XOR of every block in the group, each
     * zero-padded to the longest block, so a receiver can recover the single
     * missing block (payloadLen included) within any group.
     */
    private final class PacketEmitter {
        private final DatagramSocket socket;
        private final InetAddress address;
        private final int chunkMax;

        private int groupId = 0;
        private int index = 0;
        private byte[] parity = new byte[MAX_PAYLOAD];
        private int parityLen = 0;

        PacketEmitter(DatagramSocket socket, InetAddress address) {
            this.socket = socket;
            this.address = address;
            // Reserve room for the FEC header and 2-byte block-length prefix.
            this.chunkMax = fecEnabled ? MAX_PAYLOAD - FEC_HEADER - 2 : MAX_PAYLOAD;
        }

        void send(byte[] data, int length) throws Exception {
            int offset = 0;
            while (offset < length) {
                int chunk = Math.min(chunkMax, length - offset);
                if (fecEnabled) {
                    sendFec(data, offset, chunk);
                } else {
                    sendRaw(data, offset, chunk);
                }
                offset += chunk;
            }
        }

        private void sendRaw(byte[] data, int offset, int length) throws Exception {
            DatagramPacket packet = new DatagramPacket(data, offset, length, address, port);
            socket.send(packet);
            packetsSent.incrementAndGet();
            bytesSent.addAndGet(length);
        }

        private void sendFec(byte[] data, int offset, int length) throws Exception {
            int blockLen = 2 + length;
            byte[] packet = new byte[FEC_HEADER + blockLen];
            writeHeader(packet, FEC_TYPE_DATA, index, blockLen);
            packet[FEC_HEADER] = (byte) ((length >> 8) & 0xFF);
            packet[FEC_HEADER + 1] = (byte) (length & 0xFF);
            System.arraycopy(data, offset, packet, FEC_HEADER + 2, length);
            sendPacket(packet);

            // Accumulate XOR parity over the protected block.
            if (blockLen > parityLen) parityLen = blockLen;
            for (int i = 0; i < blockLen; i++) {
                parity[i] ^= packet[FEC_HEADER + i];
            }

            index++;
            if (index >= fecGroup) {
                emitParity();
            }
        }

        void flush() throws Exception {
            if (fecEnabled && index > 0) {
                emitParity();
            }
        }

        private void emitParity() throws Exception {
            byte[] packet = new byte[FEC_HEADER + parityLen];
            writeHeader(packet, FEC_TYPE_PARITY, fecGroup, parityLen);
            System.arraycopy(parity, 0, packet, FEC_HEADER, parityLen);
            sendPacket(packet);

            // Reset for the next group.
            java.util.Arrays.fill(parity, 0, parityLen, (byte) 0);
            parityLen = 0;
            index = 0;
            groupId = (groupId + 1) & 0xFFFF;
        }

        private void writeHeader(byte[] packet, byte type, int idx, int blockLen) {
            packet[0] = FEC_MAGIC;
            packet[1] = type;
            packet[2] = (byte) ((groupId >> 8) & 0xFF);
            packet[3] = (byte) (groupId & 0xFF);
            packet[4] = (byte) (idx & 0xFF);
            packet[5] = (byte) (fecGroup & 0xFF);
            packet[6] = (byte) ((blockLen >> 8) & 0xFF);
            packet[7] = (byte) (blockLen & 0xFF);
        }

        private void sendPacket(byte[] packet) throws Exception {
            socket.send(new DatagramPacket(packet, packet.length, address, port));
            packetsSent.incrementAndGet();
            bytesSent.addAndGet(packet.length);
        }
    }
}
