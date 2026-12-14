# tv-home

**Make a slow, ad-filled Android TV fast and clean again.** Debloat it over Wi-Fi and give it a
tiny Apple TV-style home screen with rotating nature wallpapers. You can hand the whole thing to
Claude Code with one prompt, or do it by hand with the scripts here.

![Before: Google TV home with a sponsored hero. After: clean dock over a Lake Louise wallpaper](before-after.png)

On a 2 GB TCL Google TV this disabled 25 bloat apps and cut the home screen's memory use from
192 MB to 83 MB. Everything is reversible: packages are disabled, never uninstalled.

## Do it with Claude Code (easiest)

1. On the TV: Settings → System → About → press OK on **Build** 7 times → back → Developer options
   → turn on **USB debugging**. Keep the TV on, on the same Wi-Fi as your computer.
2. Clone this repo, open Claude Code inside it (so it can reuse the launcher and scripts), and paste:

   ```text
   My Android TV is slow and full of ads. Find it on my Wi-Fi, connect over ADB, and debloat it:
   disable the manufacturer's ads, telemetry and junk (reversibly, never uninstall), asking me first
   about apps and features I might use. Then build and install a fast, minimal Apple TV-style home
   screen with a dock of my favourite apps and rotating nature wallpapers. Back up before changing
   anything, check every step with screenshots from the TV, and give me a restore script.

   Heads-up from people who've done this: use the adb-shell Python package if macOS blocks adb; on
   Google TV also disable com.google.android.tungsten.setupwraith or it hijacks the Home button; and
   test the Home button from inside an app.
   ```

3. Accept "Allow USB debugging?" on the TV when asked, then answer a few questions: which apps you
   use, which go in the dock, whether you want wallpapers.

The prompt is short on purpose; Claude works out the details. The gotchas below are there in case it gets stuck.

## Do it by hand (macOS)

```bash
./setup.sh                                                  # Python ADB client, JDK 17, Android SDK
tools/find-tv.sh                                            # finds the TV, saves its IP
tools/venv/bin/python -I tools/tv.py --probe                # model, Android version
tools/disable.sh examples/tcl-google-tv-g07/debloat.txt     # or your own list, see examples/
launcher/build-and-install.sh                               # build + install the launcher
```

Undo everything with `tools/restore.sh <the same list>`.

## What's here

| Path | What it is |
|---|---|
| [PROMPT.md](PROMPT.md) | The prompt for Claude Code / any coding agent |
| [launcher/](launcher/) | The home screen. 4.7 MB including the wallpapers; plain Android; network use is the weather, the fantasy scoreboard and updates from your own PC |
| [launcher/res/values/config.xml](launcher/res/values/config.xml) | Dock apps, hidden apps, Live TV app, grid columns |
| [tools/tv.py](tools/tv.py) | Pure-Python ADB client: shell, batch, screenshots, chunked APK push |
| [tools/find-tv.sh](tools/find-tv.sh) | Finds Android TVs on your Wi-Fi |
| [tools/type.sh](tools/type.sh) | Type into the TV's on-screen keyboard from your laptop (`tools/type.sh` alone prompts hidden, for passwords) |
| [tools/disable.sh](tools/disable.sh), [tools/restore.sh](tools/restore.sh) | Apply / undo a debloat list |
| [examples/](examples/) | Debloat lists per TV model |

## The launcher

- Clock, greeting and date top-left. Frosted quick buttons top-right: **Inputs** (HDMI/AV/Live TV
  dropdown; the remote's Menu key opens it too), **Wi-Fi** (shows the network name), **Sleep timer**
  (Sony's, as if you pressed the remote's Sleep), **Picture** (Sony's picture settings), **Screensaver**
  (Living Decor now) and **Settings**. Pick which show in Home settings > Quick buttons.
- **Home settings** (Settings button, or OK on the clock): a full-screen page for everything below:
  photos and day & night, weather location (search any town) and units, clock style, calendars,
  the fantasy scoreboard, quick buttons, Now playing, Smart idle, updates, and the TV's own settings.
- **Now playing**: while music plays (Spotify, YouTube Music...) a mini player under the buttons
  shows the song, artist and cover with previous, play/pause and next; big in Smart idle.
- Under the date: the weather (Open-Meteo, no account; set the place in `config.xml`) and up to three
  of today's events, or the next one this week. Events come from the calendars the TV's Google
  account syncs; tick which to show in Home settings > Calendar.
- A fantasy football scoreboard over whatever is playing: your Sleeper matchups with live
  projections, win chance and players left, plus touchdown alerts. Set your Sleeper username in
  `config.xml`; an ESPN private league goes in `launcher/espn.local` (see `espn.local.example`; the
  install script hands it to the app's private storage, never the APK). Turn it Auto (only during
  your games), On or Off, pick leagues, or switch to a compact card, in Home settings > Fantasy.
- A dock of your favourite apps. The focused app's name appears above it over a glow coloured from
  its banner. Press Down for every other app in a grid.
- Nature photos crossfade every 10 minutes (5 to 60 in Home settings > Look), with a scrim so text stays readable, and follow the sun
  over your home (`config.xml`'s weather location): each place has day, golden-hour, blue-hour and
  moonlit-night looks that crossfade as the sun moves, Apple dynamic-wallpaper style. Add a place as
  `launcher/assets/wallpapers/day-NN.jpg` (1920×1080) and run `tools/make-daynight.py` to make its
  other looks; credits in `launcher/WALLPAPER-CREDITS.md`. Home settings > Look switches Day & night
  between Same place, Different places (real night skies after dark) and Off, and hides photos you
  don't want.
- Weather effects: rain, thunderstorms, snow or fog over the photo when that's the weather outside.
- Smart idle: after a while untouched on the home screen (5 to 30 minutes, or off), everything fades
  but the photo and a big clock with the date and weather; darker overnight. Any button wakes it.
- Previews over ADB without waiting for the real thing:
  `adb shell am start -n com.mihir.tvhome/.MainActivity --es test_look night --ei test_weather 61`
  (`test_look` day/golden/blue/night or "" for the sun; `test_weather` a WMO code or -1;
  `--ez test_idle true` starts Smart idle).
- Deterministic D-pad focus, remembers the last tile, picks up newly installed apps on return.

**Updates on the TV, no ADB:** after the first ADB install, build on the PC and share it, then let
the TV install it (over Ethernet or Wi-Fi):

```bash
launcher/build-and-install.sh --build
tools/venv/Scripts/python -I tools/serve-update.py    # bin/python on macOS; Ctrl+C when done
```

Then press Home on the remote. The TV finds the new build and installs it itself, with no prompt
(Android 12+ lets an app update itself silently). The home restarts and says "Home screen updated".
The server window shows each step, ending with "checked in, running version <new>". Rebuilding while
it runs is fine. Turn off Home settings > Updates > Install automatically to get an Update button
instead. Only builds signed with the same key install over the app. Set the PC's address in
config.xml or Home settings > Updates.

Change the dock on the TV: long-press OK on any app for **Add to dock**, **Move** (Left/Right, then
OK), **Remove from dock** or **App info**. The arrangement is saved on the TV and survives updates.
`config.xml` sets the starting dock; editing it and running `launcher/build-and-install.sh` replaces
whatever was arranged on the TV.

## Gotchas we hit

- **macOS blocks the `adb` binary** on the local network ("No route to host"). `tools/tv.py` uses
  the `adb-shell` Python package instead.
- **Google TV hijacks the Home button.** With the stock launcher disabled, the setup app
  (`com.google.android.tungsten.setupwraith`) has a higher HOME priority than any third-party
  launcher. The install script disables it; `restore.sh` re-enables it.
- **Home opened the launcher behind the current app**, because of a stale home task from switching
  launchers. Force-stopping the launcher and `com.android.tv.settings` and pressing Home fixes it.
  The install script does this.
- **Chained `pm` commands** (`pm disable a; pm disable b`) can silently stop after the first. The
  scripts run one per shell call.
- **Apps installed from the Play Store didn't appear**, because the package broadcast was missed
  while another app was in front. The launcher re-checks with `getChangedPackages` on every return.
- **Unsplash blocks scripted downloads** with a bot check. The wallpapers come from Wikimedia
  Commons Featured Pictures instead.

## Supported TVs

Android TV and Google TV: TCL, Xiaomi/Redmi, Hisense, Sony, OnePlus, Realme, Nvidia Shield,
Chromecast with Google TV and most others. Not Samsung (Tizen), LG (webOS) or Fire TV.
Tested on: TCL Google TV (Android 11). Add yours to `examples/`.

## Credits

Inspired by [Gathin23/tv-vibehack](https://github.com/Gathin23/tv-vibehack). The weather effects,
sun position and Smart idle follow [Seagey/couch-tv](https://github.com/Seagey/couch-tv) (MIT). Wallpaper photos are
from Wikimedia Commons under their own licences, see
[launcher/WALLPAPER-CREDITS.md](launcher/WALLPAPER-CREDITS.md). Code is MIT, see [LICENSE](LICENSE).
