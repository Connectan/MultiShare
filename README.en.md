# MultiShare

[日本語](README.md) | **English**

An Android app that sends photos and files between phones of different brands, with no pairing and no Google services.

**Version 1.0 — there may be bugs.** Check that a file opens on the other side before deleting the original.

[Download (APK)](https://github.com/Connectan/MultiShare/releases/latest)

## Usage
- **Android to Android**: turn on Bluetooth and open the app on both → choose files → tap the other phone → it accepts
- **iPhone or devices without the app**: tap "Connect by QR" and open the page in a browser
- **No shared Wi-Fi**: one of the phones starts a hotspot automatically
- **Quick Settings**: add the MultiShare tile to receive in the background

## How it works
Peers are found over Bluetooth LE. Transfers try the same LAN, the receiver's hotspot, the sender's hotspot, then Bluetooth.
Wi-Fi uploads are checked in 4 KB blocks and damaged blocks are resent.

## Limitations
- Android 8+ (app-to-app discovery needs Android 10+)
- Not AirDrop compatible
- Traffic is not encrypted
- Downloads made in a browser are not verified
- On Android 12 and lower, starting a hotspot needs location permission
- Tested only on a vivo (Android 14) and a HUAWEI (Android 12) phone; not tested on a real iPhone

## Build
`sh build.sh` (Android SDK 35 and JDK 17; no Gradle).
