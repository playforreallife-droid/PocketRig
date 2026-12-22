# PocketRig

**Turn an old Android phone into a live side panel for your Windows PC.**

[Русская версия](README.ru.md)

PocketRig shows your PC's sensors on a phone that sits next to the keyboard, and lets the phone
act as a remote: media keys, a touchpad and keyboard, and the PC screen itself as live video.
Everything stays on your own network: no account, no cloud.

[![PocketRig 0.3 video](docs/video.jpg)](https://youtu.be/tZnreoNe2qg)

*What is new in 0.3, one minute. The basics (live stats, Fn keys, touchpad, screen mirror) are in the [first video](https://youtu.be/gtQxi-SKfR4).*

![Dashboard with your own pictures and launch buttons](docs/custom.png)

![The PocketRig window on the PC](docs/window.png)

![What loads the PC](docs/programs.png)

| | | |
|---|---|---|
| ![Fn](docs/fn-keys.png) | ![Touchpad](docs/touchpad.png) | ![Errors](docs/errors.png) |

## What it does

- **Dashboard**: CPU and GPU load, temperature, clock and power, RAM and VRAM, network speed,
  battery, fans, and the FPS of the game in front.
- **Tiles you can change**: swipe up or down on a tile to flip through what it shows, or long-press it
  to pick from a list: FPS, CPU, GPU, memory, clock, animated weather, network, PC timer, fans, phone battery.
  Smart FPS shows the clock until a game starts.
- **A window on the PC to arrange it all**: 1 to 8 tiles of any size, colors, transparency, your own pictures for
  tiles and the background. Drag tiles around, pull their corners, drop a picture right onto one.
  Open it from the Start menu or from the icon next to the clock.
- **Launch buttons**: a tile with programs, files and sites that open on the PC with one tap.
- **Video on a tile**: drop a YouTube link or a video file onto a tile in the window and it plays there on the phone;
  tap for full screen. When it ends, the tile comes back.
- **What loads the PC**: tap the CPU or memory tile to see which programs use it, and close one from the phone
  (it asks first; parts of Windows cannot be closed).
- **Fn keys on the phone**: volume, mute, mic, brightness, media, screenshot, lock, sleep,
  a sleep/shutdown timer. Only the buttons your PC supports are shown
  (brightness on laptops, 60 Hz ↔ max refresh rate, fan modes and keyboard backlight on Lenovo Legion).
- **Touchpad and keyboard**: move, click, scroll and type on the PC from the phone.
- **PC screen**: the PC screen as low-latency H.264 video (up to 60 fps, hardware-encoded);
  tap to click, hold for a right click, pinch to zoom.
- **Errors and warnings**: blue screens, sudden power-offs, disk and driver errors, app crashes
  from the Windows event log, plus live warnings (overheating, full VRAM/RAM, low disk space).
- **Night clock with animated weather** when the PC is off (weather from Open-Meteo, only if you set a city).
- Works over a **USB cable** or **Wi‑Fi**. The phone can stay its home screen app.

## How it works

```
 Phone (PocketRig app) ── USB (adb reverse) or Wi‑Fi ──  PC (PocketRig agent)
                                                         ├─ LibreHardwareMonitor: sensors
                                                         ├─ PresentMon: FPS
                                                         ├─ FFmpeg: screen video (GPU capture + encoder)
                                                         └─ Windows event log: errors
```

The agent is a small Python program started by a scheduled task with administrator rights
(needed for CPU temperature and FPS). It listens on ports 28260–28263.

## Install

### On the PC (Windows 10/11)

1. Download `PocketRig-agent-<version>.zip` from [Releases](../../releases) and unzip it.
2. Run **`Install PocketRig.cmd`** and allow administrator rights. The installer:
   - finds Python 3.10+ or offers to install it with `winget`;
   - downloads LibreHardwareMonitor, PresentMon and Android platform-tools from their official sources;
   - offers to install FFmpeg with `winget` (needed only for the screen video);
   - opens LibreHardwareMonitor once so you can accept the **PawnIO** driver (CPU temperature);
   - registers the `PocketRig` scheduled task and shows a pairing code.

### On the phone (Android 8+)

1. Download `PocketRig-<version>.apk` from [Releases](../../releases) and install it
   (allow installing from your browser or file manager).
2. Connect the phone to the PC in one of two ways:
   - **Wi‑Fi**: same network as the PC. The app finds the PC by itself and asks for the code.
     To get a new code on the PC: *Start → PocketRig → Pair a phone*.
   - **USB cable**: enable *USB debugging* in the phone's developer options and plug it in.
     The agent pairs the phone automatically.
3. Optional: make PocketRig the phone's home app (Android asks when you press Home)
   so it is always on screen.

Long-press the bottom bar for the menu (it is also the last item when you long-press a tile): weather city, rotation, errors page, PC screen, pairing.

## Security and privacy

- Everything stays between your phone and your PC. Two things go to the internet, and only if you use them:
  weather requests to Open-Meteo when you set a city, and YouTube when you play a YouTube video
  (its own player on the phone, plus a request from the PC for the title).
- The window on the PC is a local page that answers only to this PC. Your pictures and video files stay in the agent's folder;
  a copied video is deleted when it ends.
- Programs opened with launch buttons start without administrator rights.
- Commands, input, video and sensor data over Wi‑Fi need a secret token. The phone gets it
  once, over the USB cable or with a 6-digit code that is shown only on the PC, valid for
  10 minutes, and cancelled after 5 wrong tries.
- The firewall rules the agent adds allow its ports from the local subnet only.
- The connection is not encrypted (plain HTTP/TCP on your LAN). Do not use PocketRig on
  networks you do not trust, and do not forward its ports to the internet.

## Uninstall

*Start → PocketRig → Uninstall PocketRig* (or run `Uninstall PocketRig.cmd`).
The PawnIO driver and FFmpeg, if installed, are removed in *Windows Settings → Apps*.

## Build from source

- **Agent**: plain Python 3.10+ (standard library only) and PowerShell scripts in `agent/`.
  Run `agent/Install PocketRig.cmd` from a checkout.
- **Android app**: no Gradle. Install the Android SDK (`build-tools;34.0.0`, `platforms;android-34`),
  JDK 17 and Python 3 with Pillow, then:

  ```powershell
  $env:ANDROID_HOME = "C:\path\to\Android\Sdk"
  $env:JAVA_HOME = "C:\path\to\jdk-17"
  powershell -ExecutionPolicy Bypass -File android\build.ps1
  ```

  The APK lands in `android/build/`. A local debug key is created on the first build;
  for releases set `POCKETRIG_KEYSTORE`, `POCKETRIG_KEY_ALIAS` and `POCKETRIG_KEY_PASS`.

## Known limits

- Windows only on the PC side; Android only on the phone side.
- The screen video shows the primary monitor; one phone at a time.
- Fan modes and keyboard backlight are implemented for Lenovo Legion only (more brands welcome).

## Found a bug?

Long-press the bottom bar → **Report a bug**. The app collects diagnostics (app and agent versions, phone model, which sensors were found, the last lines of the agent log), hides the PC name, user name, IP addresses and phone serial, shows you the text, and opens a prefilled issue on GitHub. Nothing is sent without your tap.

## License

PocketRig is released under the [MIT License](LICENSE).
It downloads and uses third-party software under their own licenses: see [THIRD_PARTY.md](THIRD_PARTY.md).
