# android-mic-stream

Android app that streams **microphone audio to a UDP destination** (IPv4 or IPv6)
with no connection handshake — datagrams are fired straight at the target. The
destination IP, port, audio codec, sample rate, channel count and an optional
Forward Error Correction layer are all configurable in the app.

<p align="center"><b>Mic → UDP Streamer</b></p>

## Features

- **UDP, connectionless.** No handshake, no ACKs. The app just sends datagrams
  to `IP:port`. Works to IPv4 and IPv6 destinations (address is parsed with
  `InetAddress.getByName`, so hostnames work too).
- **Configurable codec:**
  - **PCM (raw)** — signed 16-bit little-endian samples.
  - **AAC** — AAC-LC, each frame prefixed with a 7-byte ADTS header so standard
    tools (ffmpeg/VLC) can decode the stream directly.
  - **Opus** — raw Opus packets from the platform encoder (device dependent).
- **Configurable sample rate** (8000 / 16000 / 24000 / 44100 / 48000 Hz) and
  **mono or stereo**.
- **Forward Error Correction (FEC)** — optional codec-agnostic XOR parity. For
  every group of *N* data datagrams one parity datagram is sent, letting a
  receiver rebuild any single lost datagram in the group. See the wire format
  below.
- **Foreground service** so streaming continues when the app is backgrounded,
  with a live packet/byte counter in the UI.

## Download / Install

Each push builds a **signed release APK** via GitHub Actions and attaches it to a
GitHub Release. Grab `MicUdpStream-release.apk` from the
[Releases page](../../releases), copy it to an Android device (Android 5.0 / API
21 or newer), and install (you may have to allow "install from unknown sources").

You can also download the APK from the **Artifacts** section of the latest
[Actions run](../../actions).

## Usage

1. Enter the **destination IP** (IPv4 like `192.168.1.100`, or IPv6 like
   `fe80::1`) and **port**.
2. Pick a **codec**, **sample rate**, mono/stereo, and optionally enable **FEC**.
3. Tap **Start Streaming** and grant the microphone (and notification)
   permission. A notification shows while streaming; the screen shows packets and
   bytes sent.

### Receiving the stream

**AAC** (self-describing via ADTS) — plays directly:

```bash
# listen on UDP port 5004 and play
ffplay -f aac "udp://@:5004"
# or record to a file
ffmpeg -f aac -i "udp://@:5004" out.m4a
```

**PCM (raw)** — you must tell the receiver the format you selected in the app
(here: 48 kHz, mono, s16le):

```bash
ffplay -f s16le -ar 48000 -ch_layout mono "udp://@:5004"
```

**Opus** — raw Opus packets are sent (one packet per datagram). Decoding requires
framing the packets yourself; AAC or PCM are the most turnkey to receive.

> Enable FEC only when your receiver understands the FEC framing below —
> otherwise leave it off so payloads arrive as plain PCM/AAC/Opus.

## FEC wire format

When FEC is enabled every datagram starts with an 8-byte header (big-endian):

| Offset | Size | Field                                             |
|-------:|-----:|---------------------------------------------------|
| 0      | 1    | magic = `0xFE`                                    |
| 1      | 1    | type: `0` = data, `1` = parity                    |
| 2–3    | 2    | group id                                          |
| 4      | 1    | index within group (parity carries the group size)|
| 5      | 1    | group size *N* (data datagrams per parity)        |
| 6–7    | 2    | block length carried by this datagram             |

A **data** datagram's protected block is `[2-byte payloadLen][payload]`. The
**parity** datagram payload is the XOR of every block in the group, each
zero-padded to the longest block. If exactly one datagram in a group is lost, the
receiver XORs the parity with the remaining blocks to reconstruct the missing
block (its `payloadLen` is recovered too). When FEC is disabled, datagrams carry
the raw payload with no header.

## Building locally

Requires JDK 17 and the Android SDK (compileSdk 34, build-tools 34.0.0).

```bash
# optional: create keystore.properties to sign with your own key,
# otherwise the release build is signed with the debug key.
./gradlew assembleRelease
# APK: app/build/outputs/apk/release/app-release.apk
```

To sign with your own key, create `keystore.properties` in the repo root:

```properties
storeFile=/path/to/your.keystore
storePassword=...
keyAlias=...
keyPassword=...
```

## Project layout

```
app/src/main/java/com/example/micudpstream/
  MainActivity.java      # UI: IP/port/codec/rate/FEC config, permissions
  StreamingService.java  # foreground service hosting the streamer
  AudioStreamer.java     # AudioRecord capture, PCM/AAC/Opus encode, UDP send, FEC
.github/workflows/build.yml   # CI: builds & releases the signed APK
```

## Permissions

`RECORD_AUDIO`, `INTERNET`, `FOREGROUND_SERVICE`,
`FOREGROUND_SERVICE_MICROPHONE`, `POST_NOTIFICATIONS`.
