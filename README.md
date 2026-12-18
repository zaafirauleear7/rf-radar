# RF Radar

A small Android app that senses motion and presence from radio signal strength (RSSI),
shown on a military-style radar screen. No camera, no microphone, no internet needed.

## What it listens to

| Source | Needs | Speed |
|---|---|---|
| Wi-Fi the phone is connected to | being connected | about 1 reading/s |
| Bluetooth devices around (earbuds, watches, TVs...) | Bluetooth on | several readings/s |
| Nearby Wi-Fi networks, without connecting | Location on | every 3 s at best |

Each source is a "link". Each link calibrates for its first 20 seconds; only links that were
steady are trusted, so devices that move by themselves are ignored.

## Screen

* Dots are sources. Closer to the centre = stronger signal. The square is your Wi-Fi connection.
* Green = trusted, red = disturbed (motion), yellow = signal lower than usual (someone in the way),
  grey = not trusted (too unsteady, or still calibrating).
* Bearings are symbolic: signal strength cannot tell where a source is.
* RECALIBRATE: forget everything and learn the empty room again (keep clear for 20 s).
* SENS - / SENS +: less / more sensitive.

## Build it with GitHub

1. Create a new **private** repository on your personal GitHub account.
2. Upload all the files of this folder (keep the folders as they are, including `.github`).
3. GitHub builds the app automatically (tab **Actions**, about 3-5 minutes).
4. On your phone, open the repository's **Releases** page, tap **RFRadar.apk**, and install
   (allow "Install unknown apps" for your browser when Android asks).

Each new upload rebuilds the app. If Android refuses to install an update over the old one
("App not installed"), uninstall RF Radar first: every build is signed with a new test key.

## Tips

* Faster Wi-Fi scans: Settings > Developer options > **Wi-Fi scan throttling** > off.
* Leave the phone still while it runs; moving it changes every signal.
* Best results: a Wi-Fi connection with the router a few metres away, across the area to watch.
