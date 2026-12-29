# VizRemote

An Android remote control for VIZIO SmartCast and Roku TVs. No ads, no account,
no subscription, no tracking, no analytics. It talks to your TV over your own
Wi-Fi and to nothing else.

Set up as many TVs as you like and tap the name at the top to switch.

Full remote: navigation ring, volume, channel, closed captions, playback,
power, input switching, and one-tap launching of Netflix, Prime Video and
Disney+.

Four things a physical remote cannot do:

- **Drag the ring to scroll.** A press still sends one key, but sliding your
  thumb keeps sending them, so a row fourteen tiles deep is one stroke instead
  of fourteen taps.
- **Type on the TV** (Roku only). Tap **Keyboard**, type on the phone, send.
  Entering a title in a TV search box with a d-pad is the worst interaction a
  remote has.
- **Say what you want.** Tap the microphone and speak: *turn it up*, *pause*,
  *go home*, *open Netflix*, or *search bluey* on a Roku. Recognition is
  **on-device only** -- the app refuses to run voice rather than send your
  audio to anyone's cloud, so a phone with no offline model simply says so.
- **Change a setting without putting a menu on the TV** (VIZIO only). Tap
  **Controls** for the TV's live state as phone controls: volume as a real
  slider with the real number on it, mute as a fact rather than a blind
  toggle, picture mode, backlight, sleep timer, and the whole settings tree
  underneath. Turning on captions or dropping the backlight at night never
  interrupts what is playing, which is the one thing a remote structurally
  cannot manage.

Tap **Remote** to go back to the buttons.

There is also a **home screen widget**: volume and back, and a cross for up,
down, left, right and select, without opening anything. Long-press the home screen, pick **Widgets**, find
**TV Remote**. It sends to whichever TV the app is pointed at, and tapping its
title opens the app.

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

- A VIZIO SmartCast TV (2016 or later), or any Roku TV or Roku player. Older
  VIZIO sets are infrared-only and cannot be controlled over the network at all.
- Android 8.0 (API 26) or newer.
- Phone and TV on the same Wi-Fi network.

## Install

Grab `VizRemote.apk` from [Releases](../../releases) and open it on your phone.
Android will ask you to allow installing from this source; that prompt is
expected for any app that does not come from the Play Store.

## Setup

1. Open the app and tap **Find my TV**, or tap the name at the top and choose
   **Add another TV**.
2. It scans your network and offers what it finds. If it finds nothing, type
   the TV's IP (on a VIZIO: Menu → Network → Network Test).
3. On a **VIZIO**, a 4-digit PIN appears on the TV; type it and tap **Pair**.
   On a **Roku** there is no pairing step, so it is added straight away.

Settings are saved on the device. You only do this once per TV.

## Several TVs

Tap the name at the top — the one with the caret beside it — to switch between
TVs, add another, or forget the one you are on. Each TV keeps its own pairing, so a VIZIO in one room and a Roku in
another live side by side.

### If your Roku ignores every button

Roku ships some sets with mobile control restricted, and they refuse key
presses and app launches with HTTP 403 and "ECP command not allowed in Limited
mode", while still answering their own name. The app says so when it happens.
On the TV go to **Settings → System → Advanced system settings → Control by
mobile apps → Network access** and set it to **Permissive** (some firmware
calls it Enabled). **Default is not enough** — that is the restricted setting.
The change takes effect immediately.

A Roku in this state still reports `ecp-setting-mode` as `enabled` in its own
device info, so there is no way to warn about it before a button is pressed.

**Several phones can stay paired at the same time.** The TV keeps one token per
device identity, so each install generates its own on first run. Before v1.3.0
every install identified itself as `vizremote`, which meant pairing a second
phone silently revoked the first phone's token; if you hit that, re-pair and it
will not happen again. Long-press the title any time to re-pair.

If the TV stops answering because DHCP moved it, the app says so and the
message itself is a button: tap it and the app rescans and follows the TV to
its new address. The pairing token belongs to the install rather than to an
address, so it survives the move.

### The widget

Widgets are `RemoteViews`, which only understands the basic view set --
`TextView`, `ImageView`, `Button` and the simple layouts. None of this app's
controls are any of those: the ring, the rockers and the pills are all drawn in
`onDraw`. So the widget is a separate XML layout, with the cross laid out by
hand from plain `TextView`s, and it is the one part of this app with resource
files behind it.

A tap is a `PendingIntent` broadcast back to the provider. Each key needs its
own `data` Uri, because two `PendingIntent`s that differ only in their extras
are the same `PendingIntent` as far as the system is concerned -- without the
Uri, every button sends whichever key was registered last. The send itself
runs under `goAsync()`, since a receiver is dead the moment `onReceive`
returns.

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

### VIZIO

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

The **Controls** tab is not a hand-built settings screen. `GET
/menu_native/dynamic/tv_settings[/path]` returns the TV's own menu as JSON,
and every node carries a `TYPE` that names the widget it wants:

| `TYPE` | Drawn as |
| --- | --- |
| `T_VALUE_V1`, `T_VALUE_ABS_V1` | slider |
| `T_LIST_V1`, `T_LIST_X_V1` | picker |
| `T_MENU_V1` | a row you push into |
| everything else | a readout |

So the app walks the tree and draws what it is told, which is why a firmware
update that adds a setting needs no code change here. A slider's bounds and a
picker's choices come from the parallel `GET /menu_native/static/tv_settings/...`,
which also returns `ELEMENTS`, `MINIMUM` and `MAXIMUM`. Writes are `PUT` with
`{"REQUEST":"MODIFY","HASHVAL":...,"VALUE":...}`.

### Roku

Roku's [ECP](https://developer.roku.com/docs/developer-program/dev-tools/external-control-api.md)
is plain HTTP on port 8060 with no pairing and no auth: `POST /keypress/<key>`,
`POST /launch/<channel-id>`, `GET /query/device-info`. Inputs are keys
(`InputHDMI1`), not values, so the input list is fixed rather than read back.

Text entry is `POST /keypress/Lit_<char>`, one request per character, with the
character percent-encoded as UTF-8 (`Lit_%20` for a space, `Lit_%C3%A9` for
`e`-acute). Search is `POST /search/browse?keyword=<term>`, deliberately
without `launch=true`: showing results is helpful, starting playback by itself
is not, least of all from another room.

## Limits and design notes

- **Discovery scans the local /24** on ports 8060 and 7345 rather than using
  SSDP.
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
- **Prime Video is launched by trying two payloads, and checking.** Its
  `NAME_SPACE`/`APP_ID` pair differs across chipsets, and the TV reports
  `CHIPSET` as a bare integer that does not map onto the keys VIZIO's own
  availability file uses. Worse, the TV answers `SUCCESS` when asked for a
  namespace it does not carry: on a V655-H9, launching `2`/`4` returns success
  and leaves `/app/current` reading `0`/`1`, the home screen. So the app reads
  back what is actually on screen, polling for a few seconds because a cold app
  takes time to appear, and moves to the next candidate if nothing opened. The
  payload that worked is remembered for the rest of the session, so only the
  first launch pays for the wrong guess. Netflix and Disney+ each have a single
  known payload and skip the check entirely.
- **A Roku will not report which input is showing**, so no input chip is
  highlighted on one. Switching still works: Roku changes input by key press
  rather than by setting a value.
- **Cleartext HTTP is enabled** because Roku's ECP offers no TLS at all. VIZIO
  traffic still goes over HTTPS.
- **Controls is VIZIO-only.** Roku's ECP has no settings API to draw, so the
  toggle does not appear on a Roku.
- **A setting the TV will not describe becomes a readout.** If the static
  endpoint returns no `ELEMENTS`, the row still shows the live value but
  cannot be changed, rather than guessing at valid choices. The picture mode
  is the one exception: it is a `T_LIST_X_V1` and this firmware answers for it
  without `ELEMENTS`, so its choices come from `SYSTEM_PICTURE_MODES` in
  `deviceinfo` instead.
- **Some nodes answer with their own type name.** The headphones action
  reports a `VALUE` of `T_ACTION_V1`, so a readout drops a value that merely
  repeats the type.
- **`T_ACTION_V1` nodes are drawn but not tappable.** The ones in this tree
  are factory resets; none of them want a stray thumb.
- **The `HASHVAL` is read again immediately before every write.** It goes
  stale the moment anything changes the TV, this app included, and a stale one
  is rejected.
- **The first screen of Controls is a hardcoded shortlist** -- volume, mute,
  picture mode, backlight, sleep timer. Everything else is reached by walking
  the tree. A parent path a given TV does not have is skipped in silence.
- **The settings tree also carries your Wi-Fi SSID, both MAC addresses and the
  TV's serial number.** The app renders them on your phone and sends them
  nowhere; `T_PASSWORD_V1` values are not drawn at all.
- **The widget shows no live state.** No volume number, no mute indicator, no
  TV name beyond the one saved in the app. Reading state means a network call,
  and a widget that wakes the phone to poll a TV is a bad trade for a readout.
- **The widget has eight keys and no configuration.** It follows whichever TV
  the app is pointed at rather than letting you pin one widget per TV, which
  would need a configuration activity.
- **The widget cannot be pressed by feel.** No haptics, no shape coding, no
  press animation -- `RemoteViews` offers none of them.
- **Sliders send on release, not while dragging.** A drag is dozens of values
  and the TV would answer every one of them.
- **Voice is on-device or nothing.** `createOnDeviceSpeechRecognizer` needs
  Android 12, and a model the system has actually downloaded. The cloud
  recognizer would work everywhere and was not used, because this app has
  never sent a byte past the LAN. Spoken phrases are matched as substrings
  against a fixed list, longest first, so *volume up* is not read as *up*.

- **Typing and search are Roku-only.** VIZIO's SmartCast API exposes neither,
  so the Search and Keyboard buttons are hidden on a VIZIO rather than failing
  when pressed.

- **The ring sends its key on release, not on touch.** Firing on touch read
  as quicker, but a press that turned out to be the start of a drag had
  already moved the TV the wrong way. The sector still lights the instant you
  touch it, which is what the eye reads as response. Repeats during a drag are
  gated by travel, with a 40 ms floor as a valve against pathological input.

- **A dead pooled connection is retried once.** Both TVs keep HTTP connections
  alive and Android pools them, so a socket the TV dropped while idle surfaces
  as an EOF on the *next* command. Only `EOFException` is retried: the response
  never started, so the TV cannot have acted on the request. A refused or
  timed-out connection is a different problem and still reaches the user.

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
