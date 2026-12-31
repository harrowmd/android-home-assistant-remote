# HA Remote

A phone remote for TVs and other media devices, for Android 10 and newer. Started from
[HA Keypad](https://github.com/harrowmd/android-home-assistant-keypad) (shared: Home Assistant
connection, debug log, self-update), with a new screen made for remote control.

## What it does (v0.4)

- **Android TV / Google TV** (TCL, Sony, Philips, Hisense…), **straight over Wi-Fi**, using the
  Android TV Remote protocol (v2). The same protocol is used by the Google TV app's remote.
  Pair once by typing the code the TV shows. Home Assistant is not needed for this.
- **Several phones on one TV** (0.2.2): each phone pairs under a name of its own
  ("HA Remote 1a2b3c4d"), so pairing one phone doesn't unpair another. Up to 0.2.1 every phone used
  the same name and the TV kept only the last one paired: if a phone says "The TV doesn't know this
  phone: pair again", pair it once more (Settings → the TV → Pair again) and it gets its own name.
- **Network debugging (optional, recommended):** some TVs (TCL among them) refuse "open this app"
  and input-switching requests over the remote protocol. With the TV's network debugging on, HA Remote
  opens **any app** by package name and switches **inputs directly** (HDMI 1–4, AV, aerial). The
  list of inputs and apps is read from the TV. On the TV: Settings → System → About → press OK on
  the build number 7 times; then Developer options → USB debugging (on TCL this also opens network
  debugging, port 5555). The first time, the TV asks to allow the phone: tick "Always allow".
  If no box appears, go to the TV's home screen and try again: some TVs don't show it while an app
  is playing, and then ignore new requests until they are restarted (from the TV's own Settings).
- **Through Home Assistant** when the Wi-Fi link is down: set the device's `remote.*` entity
  (from HA's *Android TV Remote* integration). Keys go out as `remote.send_command`, and apps as
  `remote.turn_on` with an `activity`.
- **Remote keys:**
  - power (hold, then confirm to turn off), input list, home (hold);
  - arrows + OK (hold OK for a long press), or a swipe pad; Options = a held OK (hold Options briefly);
  - back (hold briefly), keyboard, number pad;
  - volume and mute; channel up/down (in streaming apps these move up/down instead);
  - play/pause, rewind/fast-forward, previous/next;
  - a pad of numbers, colour keys, info, guide, subtitles, audio track, TV, search and Assistant.
- **Keyboard:** type on the phone and it appears in the TV's text box. The panel opens by itself
  when the TV asks for text. Typing needs the Wi-Fi link.
- **App buttons:** a row of apps to open on the TV (hold to open). Each is a package name or a link.
  In Settings, pick them from the TV's own app list, and reorder or remove them with ▲ ▼ ✕.
- **Inputs:** hold Input for the TV's inputs; hold one in the list to name it ("DVD") or mark it
  not in use (shown dimmed).
- **TV off:** the buttons dim and do nothing, except Power.
- **TV settings:** from the top of the app's Settings screen.
- **Volume buttons:** the phone's own volume buttons change the TV's volume while the remote is open.
- **Status strip** (new in 0.2): the app or input on screen ("Freeview Play", "HDMI 1 (DVD)"), what's
  playing ("▶ Title", for apps that report it) and the volume. Tap it for details: a **screenshot** of
  the TV (menus and home screen; protected video shows black), the app's package and version, the TV
  model, Android version and time since its last restart. Falls back to HA's media player when set.
- **Who's connected** (new in 0.2): name chips at the top replace the link dot, for this phone and
  anything else connected to the TV (other phones, Home Assistant, computers). Hold a chip for its
  model, address, connection type, how long it has had the remote open, and its last action. Set
  your name in Settings (default: the phone's own name). Phones running HA Remote share this
  through a small name card each leaves in the TV's temporary folder while the remote is open.
- **Restart the TV** (new in 0.2): hold Power → Restart…, a clean restart like the TV's own
  Settings → Restart. Needs network debugging.
- **Statistics** (new in 0.2): Today / 7 days / 30 days of TV on-time, time per app, time per input
  and who used the remote. The TV keeps only 24 hours of history, so each phone copies it into a
  shared history file on the TV when the remote opens (and every 15 minutes while open); days nobody
  opened the remote show as "no history". Needs network debugging.
- **"No connection" bubble** (0.2.2): if the remote can't reach the TV for a few seconds, or a
  button does nothing, a bubble says why: "No connection: is your Wi-Fi turned on?" when the phone
  is off Wi-Fi, "pair again" when the TV has forgotten the phone, or "is the TV switched on?".
- **IR blaster** (new in 0.3, phones that have one, e.g. Oscal/Blackview Pilot): work a device on
  one of the TV's inputs by IR, such as a Samsung Blu-ray player on HDMI 1. Hold Input, hold that
  input and pick the device's code set. While the TV shows that input, arrows, OK, Back,
  play/pause, ⏪ ⏩, ⏮ ⏭ and the 123 pad (numbers, stop, info, subtitles, audio, disc menu, colours)
  go to the device by IR; Options opens its Tools menu; volume stays with the TV. Hold Power for
  the device's power, eject and all its other buttons. A beep confirms each IR key (Settings →
  Options), where you can also choose to send each press once, twice (usual) or three times.
  Code sets built in so far: Samsung Blu-ray / DVD (BD-F5100, BD-E5300, BD-D5300…). Phones without
  an IR blaster don't see any of this.
- **0.5:** on an IR input, hold **Options** for a menu: Tools menu, Eject, More buttons… (also
  still under a held Power). Each key sent by IR flashes a bright **IR** where the ⓘ is, with a
  buzz (if "Vibrate on key press" is on; length in Settings → Options, 0.5.1: Long 0.4 s by
  default, as short buzzes can't be felt on the Pilot 6): the beep is silent when the phone is on silent.
  Wi-Fi link: TCL TVs go quiet (no pings) for a while as keys come in; the app no longer drops
  the link for that, and a key that finds no link waits 2.5 s before saying "No connection".
- **0.5.6: daily update check.** About 30 minutes after the first use of the day, HA Remote looks
  on GitHub for a newer release (at most once a day) and asks: **Install**, **Skip this version** or
  **Later** (ask again tomorrow). Switch it off in Settings → About. Settings → Check for update still
  offers any newer release, skipped or not. Also: no "tick Always allow" message and no
  remote-service repair while the TV is off (the TV can't show its Allow box then).
- **0.5.5: self-repair of the TV's remote service.** On TCL the TV's own remote service can hang
  while the TV runs on (every link refused or reset, until the TV restarts; seen 30 Dec 2026). After
  30 s of that the app restarts just that service through network debugging (at most every 5 min)
  and reconnects, showing "The TV's remote service had stopped: restarted it". Needs network
  debugging allowed, as for apps and inputs.
- **CH ∧ ∨ on HDMI / AV inputs** (0.3) no longer step through the TV's inputs: use Input.
- **Computer on an input: keyboard & touchpad over Wi-Fi** (new in 0.4), e.g. a Raspberry Pi on
  HDMI 2. Install the small helper on the computer (below), then hold Input, hold that input and
  type the computer's address. While the TV shows that input, the pad becomes a **touchpad** (drag
  to move, tap = click, two-finger tap = right click, two-finger drag = scroll, Left / Right buttons
  below: hold Left and drag to select), Pad ⇄ gives arrow keys (OK = Enter, Back = Esc), ⌨ types on
  the computer and the 123 pad sends digits. Volume, power and Input stay with the TV. Several phones
  can be connected at once (they share the pointer).
- **Several devices:** tap the name at the top to switch (the name shows only when there are several).

## Planned

1. **IR:** more code sets (other Blu-ray / DVD players, soundbars, TVs).
2. **Casting:** phone photos, videos and music to the TV; screen mirroring.
3. **Other media devices** in Home Assistant (`media_player.*`).

## Computer helper (keyboard & touchpad)

For a Raspberry Pi (Raspberry Pi OS Bookworm or later) or other Debian-based Linux computer on
one of the TV's inputs. The `pi/` folder holds `haremote-pi.py`, which makes a virtual keyboard
and mouse (like plugging in USB ones, so it works with any desktop, Wayland or X) and takes keys
and pointer moves from the app on TCP port 8790. Install, from a copy of the `pi/` folder:

    sudo sh install.sh

Then pair each phone once: on the computer run `sudo haremote-pi --pair`, and within 2 minutes,
in the app, hold Input, hold the computer's input, type its address and tap Save. Each phone has
its own random key, which the computer remembers. `sudo haremote-pi --list` shows paired phones;
`sudo haremote-pi --forget` forgets them all. Text is typed for the computer's keyboard layout
(`/etc/default/keyboard`; UK and US symbols). The link is not encrypted: it is meant for a home
network, so don't type important passwords through it, and don't forward port 8790 on your router.

## Building

`./gradlew assembleDebug` gives `app/build/outputs/apk/debug/m21haremote.apk`. Releases are
published on GitHub with the asset named `m21haremote.apk`; the app checks that name for updates
(Settings → About). Build releases on the same machine (same signing key), or updates won't install.

## Privacy

Everything is set on the phone: device addresses, the HA address and the token. Nothing about a
particular house is built into the app. The pairing and debugging keys are made on the phone, kept
in the app's private folder, and never leave it. With network debugging on, HA Remote keeps a few small
files on the TV, in `/data/local/tmp/haremote` (name cards, the viewing history and the remote-use log):
anyone with debugging access to the TV can read them, and they are cleared by deleting that folder. The debug log (`Documents/HARemote/ha-remote-log.txt`) never holds
the token.
