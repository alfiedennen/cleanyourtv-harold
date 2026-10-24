# Up Next

What to watch next on the living-room TV, across every app: one screen with a hero area for the focused title and
up to four rows. It reads the Harold Road hub (a small FastAPI server on the LAN) for the Plex side and for
Harold's recommendations, and Android's own Watch Next list for the other apps. For the [Clean Your TV](../../README.md)
launcher it declares a [module card](../../docs/modules.md) ("Up Next", amber glow); I keep it first in the dock.

- **Continue watching:** everything part-watched or with a next episode, from Plex and from every other app
  that publishes to Watch Next (Disney+ does; Netflix doesn't publish readable rows). One card per show, the most
  recent first, whatever app it lives in. The label under each card says what OK does: "Resume · 21 min
  left", "Next · S2 E9", "New episode".
- **Picked for you:** Harold's recommendations, each with a one-line reason (shown in the hero), and where it
  plays: "On Plex", a service, or **Get it** (fetches it through Radarr/Sonarr via the hub).
- **Ready to watch:** arrived in the Plex library in the last month, newest first, nothing already started.
- **Coming soon:** a new series of a show we follow, or a wanted film that isn't out yet. OK makes sure it's
  fetched on release.
- **Long-press OK** on a card hides it until that show has something newer.
- Cards are 16:9 stills (the episode's own frame, or the film's backdrop) with a progress bar; the hero shows the
  backdrop, the title logo, a details line and the synopsis. It refreshes when opened and every two minutes
  while on screen.

## Two helpers in the same app

| Service | What it does |
|---|---|
| `PlexProfileService` (accessibility) | Answers "Who's watching?" with our profile in Plex (`plex_profile` in `strings.xml`) and the first profile in Disney+, so a card lands straight on the title. The rewritten Plex app (2026.20) asks on every launch, even with one Home user. It only acts in the first seconds after the app comes to the front, so Switch Profile still works. Netflix and Prime draw their pickers with no accessibility tree but focus the first profile, so on a **cold start** (their process ended since we last saw them in front, read from `getHistoricalProcessExitReasons`, which needs `DUMP`) it asks the hub (`POST /api/tv/press-ok`) to press OK through Home Assistant: 12 s after Netflix comes up, 6 s for Prime. The hub only presses while that app is still in front. |
| `NowPlayingListener` (notification listener) | Reports what's playing in any app (its media session: title, position, duration) to the hub, which records a play after 5 minutes or near the end. That's how Netflix, Disney+, iPlayer and the rest get into the household watch history. Plex is skipped; the hub has its full history already. |

Android switches both off whenever the app is updated or force-stopped. Opening Up Next switches them back on,
which needs `WRITE_SECURE_SETTINGS` granted once over ADB.

## Install

```bash
adb install -r app/build/outputs/apk/release/app-release.apk
adb shell pm grant road.harold.upnext android.permission.READ_TV_LISTINGS
adb shell pm grant road.harold.upnext android.permission.WRITE_SECURE_SETTINGS
adb shell pm grant road.harold.upnext android.permission.DUMP
adb shell cmd appops set road.harold.upnext APP_AUTO_START allow   # TCL: or the services stay off after a reboot
adb shell appops write-settings
adb shell cmd notification allow_listener road.harold.upnext/road.harold.upnext.NowPlayingListener
adb shell settings put secure enabled_accessibility_services "$(adb shell settings get secure enabled_accessibility_services):road.harold.upnext/.PlexProfileService"
```

Build with JDK 17 (`gradlew.bat assembleRelease`); `local.properties` needs `sdk.dir` with forward slashes on
Windows. The hub address is `hub_url` in `strings.xml`.

## Permissions

| Permission | Why |
|---|---|
| `INTERNET` | The Harold Road hub on the LAN (rows, images, reports) and image URLs from TMDB and the apps. |
| `READ_TV_LISTINGS` | Other apps' Watch Next rows ([docs/watch-next.md](../../docs/watch-next.md)). |
| `WRITE_SECURE_SETTINGS` | Re-enabling its own two services after an update. Granted over ADB only. |
| `DUMP` | Reading when Netflix or Prime last exited, to tell a cold start (profile picker) from switching back. Granted over ADB only. |
| `BIND_ACCESSIBILITY_SERVICE` / `BIND_NOTIFICATION_LISTENER_SERVICE` | Held by the system for the two services above. |

What leaves the TV goes only to the hub on my LAN: what's playing (app, title, position), dismissals, and
"Get it" requests. Cleartext is allowed to the hub's address only (`network_security_config.xml`).

## Hub endpoints it uses

`GET /api/tv/upnext` (rows), `GET /api/tv/art` (Plex images, resized), `POST /api/tv/dismiss`,
`POST /api/tv/get`, `POST /api/tv/nowplaying`. They're in the Harold Road repo: `backend/routes/tv.py`,
`backend/services/tv_upnext.py`, `backend/services/watchlog.py`.
