# Third-party software

PocketRig does **not** include any of the programs below in its repository or release files.
The agent installer downloads them from their official sources on the user's PC, or installs them
with `winget`; each one stays under its own license.

| Component | Used for | Source | License |
|---|---|---|---|
| LibreHardwareMonitor | sensors (temperatures, loads, clocks, fans) | https://github.com/LibreHardwareMonitor/LibreHardwareMonitor | MPL-2.0 |
| PawnIO driver | low-level access for CPU temperature; installed by LibreHardwareMonitor | https://pawnio.eu | see the project |
| PresentMon | FPS of the foreground game | https://github.com/GameTechDev/PresentMon | MIT |
| Android SDK Platform-Tools (adb) | USB link to the phone | https://developer.android.com/tools/releases/platform-tools | Android Software Development Kit License |
| FFmpeg (Gyan.dev build, via winget) | screen capture and hardware video encoding | https://www.gyan.dev/ffmpeg/builds/ | GPL-3.0 (this build) |
| Python | runs the agent | https://www.python.org | PSF License |
| YouTube embedded player | YouTube videos on a tile (web player, optional) | https://developers.google.com/youtube/iframe_api_reference | YouTube Terms of Service |
| Open-Meteo | weather on the night clock (web API, optional) | https://open-meteo.com | data CC BY 4.0 |

FFmpeg runs as a separate program that the agent starts; it is not linked into PocketRig.
