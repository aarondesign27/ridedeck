# RideDeck

A CarPlay-style display for a motorcycle, made of two Android phones talking over Bluetooth.
One app, two roles, chosen on first launch:

- **Display** (mounted on the bike): map with motorcycle routing, turn-by-turn card, speed, and music controls. Two layouts, Dock (dark) and Daylight.
- **My phone** (in your pocket): shares its music player controls and its internet connection with the display.

The display needs no SIM or Wi-Fi. Every map tile, route and search request goes over Bluetooth to the pocket phone, which fetches it. Map tiles are kept on the display after the first download.

## Install

1. Copy `RideDeck.apk` to both phones and open it. Android will ask to allow installing from this source.
2. Pair the two phones in Android's Bluetooth settings.
3. Pocket phone: open RideDeck, choose **My phone**, allow Bluetooth, then allow music control (Android calls this "Notification access").
4. Bike phone: open RideDeck, choose **Display**, allow location and Bluetooth, open settings (bottom-left sliders icon) and tap your phone in the list.

## Build

    echo "sdk.dir=/path/to/android-sdk" > local.properties
    gradle testDebugUnitTest assembleDebug

Needs JDK 17+, Android SDK platform 34 and build-tools 34. The interface lives in `app/src/main/assets` and also runs in a desktop browser for quick testing (serve that folder and open `index.html`; turn on Demo ride in settings).

## Services used

Map tiles: OpenFreeMap (OpenStreetMap data). Routing: Valhalla on the FOSSGIS public server, motorcycle profile. Search: Photon. All are free public services with fair-use limits, fine for personal riding, not for distributing the app widely.
