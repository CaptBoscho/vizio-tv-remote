# VizRemote

An Android remote control for VIZIO SmartCast TVs. No ads, no account, no
subscription, no tracking, no analytics. It talks to your TV over your own
Wi-Fi and to nothing else.

Full remote: navigation ring, volume, channel, closed captions, playback,
power, input switching, and one-tap launching of Netflix, Prime Video and
Disney+.

The controls are shape-coded, the way a physical remote is. You find the
volume rocker because it is tall and the OK button because it is a ring, which
matters when the room is dark and you are not looking at your phone. Pressing
a sector lights it and fades out; that is the only animation in the app.

<p>
<img src="docs/screenshot.png" width="300" alt="The remote, paired to a TV">
<img src="docs/press.png" width="300" alt="Pressing the up sector of the navigation ring">
</p>

## Why

Lose your VIZIO remote and the app stores offer a wall of remote apps that are
ad-supported, subscription-gated, or both. SmartCast TVs expose a perfectly
good local HTTP API. This is a thin, honest client for it.

## Requirements

- A VIZIO SmartCast TV (2016 or later). Older VIZIO sets are infrared-only and
  cannot be controlled over the network at all.
- Android 8.0 (API 26) or newer.
- Phone and TV on the same Wi-Fi network.

## Install

Grab `VizRemote.apk` from [Releases](../../releases) and open it on your phone.
Android will ask you to allow installing from this source; that prompt is
expected for any app that does not come from the Play Store.

## Setup

1. Open the app and **long-press the "TV Remote" title**.
2. It scans your network and fills in the TV it finds. If it finds nothing,
   type the TV's IP (Menu → Network → Network Test on the TV).
3. Tap **Start**. A 4-digit PIN appears on the TV.
4. Type the PIN and tap **Pair**.

The pairing token is saved on the device. You only do this once.

**Several phones can stay paired at the same time.** The TV keeps one token per
device identity, so each install generates its own on first run. Before v1.3.0
every install identified itself as `vizremote`, which meant pairing a second
phone silently revoked the first phone's token; if you hit that, re-pair and it
will not happen again. Long-press the
title again any time to re-pair, which is also how you recover if your TV's IP
changes.

## Build from source

```sh
git clone https://github.com/CaptBoscho/vizio-tv-remote
cd vizio-tv-remote
./gradlew assembleRelease
```

Output lands in `app/build/outputs/apk/release/`. It needs signing before it
will install; `./gradlew assembleDebug` produces a directly installable APK
instead.

## How it works

SmartCast TVs run an HTTPS API on port 7345. Pairing exchanges a PIN for a
long-lived token, sent afterwards in an `AUTH` header.

Key presses are `PUT /key_command/` with a `CODESET`/`CODE` pair. The code
table in `MainActivity.kt` comes from [pyvizio](https://github.com/raman325/pyvizio).

Apps launch via `PUT /app/launch` with a `NAME_SPACE`/`APP_ID` pair, taken from
VIZIO's own `app_availability_prod.json` and the
[Vizio_SmartCast_API](https://github.com/exiva/Vizio_SmartCast_API) reference.

One wrinkle worth documenting, because it is not obvious and costs an hour if
you hit it: the TV **reports** inputs by their display label (`HDMI-1`,
`SMARTCAST`) but only **accepts** the internal name when you switch
(`hdmi1`, `cast`). Sending back the exact string the TV just gave you returns
`FAILURE`. The app shows the label and sends the CNAME.

## Limits and design notes

- **Discovery scans the local /24** on port 7345 rather than using SSDP.
  Multicast is dropped by plenty of home routers and by Android power saving,
  so the blunt approach is the one that actually works. A home network wider
  than a /24 will need the IP typed in.
- **TLS verification is disabled.** The TV presents a self-signed certificate
  with no stable identity to pin against; there is no option the hardware
  offers that would be better. Traffic stays on your LAN and carries only key
  codes. Treat it accordingly.
- **The pairing token is excluded from Android backup** and from
  device-to-device transfer, so it does not follow your Google account onto
  other phones.
- Anyone on your Wi-Fi can pair with the TV. That is the TV's design, not this
  app's; a physical remote has the same property within line of sight.
- **Prime Video is launched by trying two payloads.** Its `NAME_SPACE`/`APP_ID`
  pair differs across chipsets, and the TV reports `CHIPSET` as a bare integer
  that does not map onto the keys VIZIO's own availability file uses. The app
  tries the common payload, then the MediaTek one. Netflix and Disney+ each
  have a single known payload.
- No volume readout yet.
- **The navigation ring is one accessibility node, not five.** TalkBack
  announces it as a pad rather than offering Up/Down/Left/Right separately.
  Splitting it properly needs an `AccessibilityNodeProvider`, which is on the
  list. Every other control is a normal focusable view.

## Zero dependencies

No AndroidX, no Compose, no HTTP library. One Kotlin file against the Android
framework and `org.json`. The release APK is around 640 KB.

## Credits

Key codes and API behaviour from [pyvizio](https://github.com/raman325/pyvizio)
by raman325 (MIT).

## License

MIT. See [LICENSE](LICENSE).
