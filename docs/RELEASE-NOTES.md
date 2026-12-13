TSLink streams apps from your Android phone to the Tesla browser over the
phone's hotspot, with touch, notifications and an app launcher. Sound stays on
the car's Bluetooth.

**Status: pre-release.** Tested in a 2023 Model 3 with a Pixel 9 Pro XL
(Android 17).

## New in 0.3.2

- The phone always sends up to 60 fps: in the car the lower frame rate didn't
  make the picture arrive faster, only less smooth. On a slow link the bitrate
  still goes down.
- The weak connection notice and Wi-Fi icon now show when the picture stalls or
  the bitrate is low, and clear 5 s after the link recovers.

## New in 0.3.1

- Fix: stopping TSLink or updating the app no longer crashes the phone engine
  (drive log).
- Dependency updates (build tools and libraries).

## New in 0.3.0

- The car hotspot runs on 5 GHz, on the same channel as the phone's own
  Wi-Fi, so the car no longer lands on slow, crowded 2.4 GHz. Radar channels
  fall back to the usual hotspot. TSLink's More section and the car page's
  debug view show the band and channel.
- On a slow link the phone lowers the frame rate (60 down to 30 fps, then back
  up step by step) instead of freezing the picture; the car page shows a short
  notice and a Wi-Fi icon while it does.
- Lower delay: the car display runs at 60 Hz (it followed the phone's 120 Hz
  screen and doubled the encoding time). The debug view splits the delay into
  phone, network and decode.
- Drive log: TSLink keeps a log with connection numbers per drive on the phone
  (at most 50 MB) and shares it as a file from More > Log.

## Files

| File | What it is |
|---|---|
| `tslink-car-page-<version>.zip` | The car page, only if you want to host it yourself |
| `SHA256SUMS.txt` | Checksums |

There is no APK: build the phone app from source and install it over USB
(see the README, "Build from source"). The car page is served at
**https://tslink.app/**.

## Setup

1. **Shizuku** (gives TSLink the rights it needs, no root):
   [Google Play](https://play.google.com/store/apps/details?id=moe.shizuku.privileged.api).
   Start it via Wireless debugging or over USB (Shizuku shows how).
2. **Build and install TSLink** over USB with `adb install` (Play Protect
   blocks installing it from a browser or file manager).
3. **Open TSLink** and follow Setup: Shizuku, then Battery & hotspot
   (WPA2-Personal, "Turn off hotspot automatically" off), then the optional
   extras (car notifications, start with the car). TSLink then starts by itself.
4. **Car hotspot:** tap Turn on car hotspot on TSLink's main screen.
5. **In the car:** join the phone's hotspot and open https://tslink.app/.
   In TSLink tap Pair a car (scan QR) and scan the code on the car screen.
   Or tap Type the code instead and enter the code the phone shows.

Checklist and troubleshooting:
[docs/CAR-TEST.md](https://github.com/tslink-app/tslink/blob/main/docs/CAR-TEST.md).

## Known limits

- Tapping a notification opens its app in the car, not always the exact screen (Android restriction).
- Settings, Shizuku, Play Store, installers, file managers and camera apps are
  not offered in the car (the car screen works while the phone is locked).
- Apps with secure screens (banking) show black.
- On phones where the car screen shares the phone's power state (Pixel,
  Android 17), the phone stays awake, locked and dark while the car is
  connected.
- Shizuku must be restarted after a phone reboot (Wi-Fi or USB).

License: PolyForm Noncommercial 1.0.0 (personal and other noncommercial use).
