# MeterHub Android app

A thin Android shell for [MeterHub](https://130-210-49-208.sslip.io/). It shows the exact
same MeterHub website in a WebView and adds a native **USB‑serial bridge** so the optical
probe works over the phone's USB (OTG) cable. Web Serial, used by MeterHub on a PC, is not
available in phone browsers — this app fills that gap.

All meter logic (DLMS, keys, decoding) stays on the MeterHub server, exactly as in the
browser. The app only pipes raw bytes between the optical cable and the server, and holds
no passwords or keys.

## How it works

- `MainActivity` loads the server URL (see `app/src/main/res/values/strings.xml`).
- It exposes a JavaScript object `MeterHubUsb` to the page:
  `hello()`, `list()`, `open(baud)`, `setBaud(baud)`, `write(hex)`, `close()`.
- Incoming bytes are pushed to the page with `window.__mhUsbRx(hex)`; status with
  `window.__mhUsbEvent(name)` (`opened`, `perm_denied`, `closed`, `err:…`).
- USB serial uses [usb-serial-for-android](https://github.com/mik3y/usb-serial-for-android),
  which auto-detects FTDI, CP210x, CH340, PL2303 and CDC probes — so the probe chip does not
  need to be known.

## Getting the app

Every push to `main` builds a debug APK in GitHub Actions and publishes it as the **latest**
release. Download it on the phone:

**https://github.com/at9911314057-dot/meterhub-app/releases/latest/download/MeterHub.apk**

Open the file, allow installing from this source if asked, then open **MeterHub**. Plug the
optical probe into the phone with the OTG cable, open a meter, switch to **Optical** and tap
**Connect optical**; approve the USB permission when the phone asks.

## Building locally

Needs the Android SDK (platform 34, build-tools 34) and JDK 17:

```
gradle assembleDebug
```

The APK is at `app/build/outputs/apk/debug/app-debug.apk`.
