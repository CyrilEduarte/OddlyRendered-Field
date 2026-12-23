# OddlyRendered Field — experimental alpha
Independent USB PTP diagnostic prototype, NOT yet a Remote Your Cam OSS fork. Original repository could not be fetched in the authoring environment. No upstream code included. No APK has been compiled or tested.

## Build
Upload the contents of this directory (including hidden .github directory) to a GitHub repository. In Actions, run Build alpha APK, then download and extract its artifact. Install the debug APK on your phone. Alternatively use Android Studio with JDK 17, SDK 36 and Gradle 8.11.1.

## Test
Turn on D3400, connect via USB data cable and USB-C OTG adapter. Open app, Connect, approve permission, share logs. Try Live view, Stop, then Capture. Capture uses standard PTP InitiateCapture only. Video support is only an advertised-operation check, not a recording control. Exposure properties are listed as hex codes, not values. Nikon live view commands are experimental; the camera may reject them. Preview uses JPEG marker detection, not a model-specific decoder. USB packet framing and lifecycle handling require real-device testing. Disconnect or turn camera off if it becomes unresponsive. No firmware modifications are performed. No network permission.
