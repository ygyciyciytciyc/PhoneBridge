# PhoneBridge Webcam

PhoneBridge Webcam has its own Android and Linux launchers. Use the Galaxy cameras, microphone or both as local inputs for OBS, Discord and conferencing software. Media travels over a Wi-Fi Direct group between the phone and desktop. The session uses a one-time code to authenticate TLS signaling and DTLS-SRTP for WebRTC media. The phone starts capture after the desktop authenticates.

## Start a session

1. On Android, open **PhoneBridge Webcam** and select **Camera**, **Microphone** or both. For video, choose the front or rear camera, CameraX or Camera2, resolution, frame rate, hardware encoder and bitrate.
2. Tap **Start session** and approve the requested Android permissions. Keep the app in the foreground during capture.
3. On Linux, open **PhoneBridge Webcam** and enter the one-time code. If the phone reuses an existing Wi-Fi Direct group, paste **Copy connection details** or enter the phone address while the PC is already connected to that group.
4. Once the receiver shows **Streaming**, choose **PhoneBridge Webcam** and **PhoneBridge Microphone** in the consuming app. In OBS, add a **Video Capture Device (V4L2)** and an **Audio Input Capture**. In Discord, select the devices under **Voice & Video**.
5. Use **Stop session** on the handset or **Disconnect** on the PC to release the devices. If the desktop borrowed the ordinary Wi-Fi adapter, it restores the previous connection.

## Formats and controls

The Android app offers 640 × 480, 1280 × 720, 1920 × 1080 and 3840 × 2160 with 15, 24, 30 or 60 fps. The codec list checks hardware MediaCodec support at the selected size, rate and bitrate. H.264, HEVC and AV1 availability depends on the handset. The bitrate limit ranges from 1 to 24 Mbit/s and can change while streaming. Capture resolution and frame rate also depend on the camera. The receiver publishes the selected output size and rate with the picture’s aspect ratio preserved, including when the phone is held vertically. Audio uses Opus on the wire and a 48 kHz mono PipeWire source on Linux.

## Build and install

From `phonebridge/` run the following with Android SDK Platform 37 and JDK 17.

```sh
./gradlew :webcam:assembleDebug :webcam:assembleDebugAndroidTest :webcam:lintDebug
adb -s <usb-serial> install -r webcam/build/outputs/apk/debug/webcam-debug.apk
```

The desktop bundle includes the receiver. Run `python3 install.py --frontend webcam` from the extracted archive, or run `python3 -B desktop/webcam/main.py` from the source checkout. The Linux setup guide lists the media dependencies and v4l2loopback command. [Desktop setup](../packaging/desktop/README.md#wireless-webcam-and-microphone)

## Verification

After installing the test APK, `python3 -B phonebridge/tools/verify_webcam.py` runs an opt-in live check on the USB-selected S26 Ultra. ADB starts the test and WebRTC carries the media on Wi-Fi Direct. The check reads and discards four V4L2 frames and a block of microphone samples, tests a live bitrate change, and reports the consumer format and counters. Use `--capture Camera2 --codec H265 --size 1920x1080 --fps 24`, `--audio-only` or `--video-only` to exercise individual modes.

Run `python3 -B phonebridge/tools/verify_webcam_receiver.py` for the Linux AV1 check. It sends a generated test pattern and tone over loopback WebRTC, then opens the real virtual devices. This check also works on a workstation whose phone lacks an AV1 hardware encoder.

### Workstation results

On the Galaxy S26 Ultra and the PC’s FastConnect 7800, CameraX delivered hardware H.264 at 1280 × 720 and 30 fps. Camera2 delivered hardware HEVC at 1920 × 1080 and 24 fps. Each session supplied both Linux inputs and accepted a live bitrate change from 4 to 2 Mbit/s. Separate 640 × 480 camera-only and 48 kHz microphone-only sessions passed. The S26 exposed H.264 and HEVC hardware encoders for the tested 720p30 preset.

A generated AV1 stream delivered a 320 × 240 pattern and a tone through WebRTC to the same Linux devices. OBS Studio 33.0.1 opened both native sources. Chromium and an isolated instance of the Discord desktop renderer opened both inputs through local media capture and returned decoded video frames and nonzero audio samples. The Discord test used a temporary profile with loopback networking. All streams ended, both phone sensors were released, and the PC returned to ordinary Wi-Fi.

The installed desktop launcher also connected using a freshly typed one-time code and, separately, connection details from an existing group. Disconnect restored the same NetworkManager profile on the FastConnect adapter. The on-device `WebcamDeviceTest#recoverInterruptedGroup` check passed with `-e directRecovery true`, replacing an idle group owned by a previous webcam session.
