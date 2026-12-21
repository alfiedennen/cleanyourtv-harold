# Up Next

> **This add-on needs the Harold Road hub**, a small FastAPI server on my LAN that builds the Plex rows, runs the
> mic button's voice pipeline and drives the speakers. It does nothing useful on its own; it is published as a
> worked example of a launcher module. To build it for your own hub, copy `hub.properties.example` to
> `hub.properties` (gitignored) and set `hub_host` and `plex_profile`; the build turns them into `hub_url`,
> `library_url`, `plex_profile` and the cleartext-allowed host in `network_security_config.xml`.

What to watch next on the living-room TV, across every app: one screen with a hero area for the focused title and
a stack of rows. It reads the Harold Road hub (a small FastAPI server on the LAN) for the Plex side and for
Harold's recommendations, and Android's own Watch Next list for the other apps. For the [Clean Your TV](../../README.md)
launcher it declares a [module card](../../docs/modules.md) ("Up Next", amber glow); I keep it first in the dock.
It also makes the remote's mic button talk to Harold (below).

- **Continue watching:** everything part-watched or with a next episode, from Plex and from every other app
  that publishes to Watch Next (Disney+ does; Netflix doesn't publish readable rows). One card per show, the most
  recent first, whatever app it lives in. The label under each card says what OK does: "Resume · 21 min
  left", "Next · S2 E9", "New episode".
- **Picked for you:** Harold's recommendations we can watch right now, each with a one-line reason (shown in
  the hero) and where it plays: "On Plex" or a service.
- **Ready to watch:** arrived in the Plex library in the last month, newest first, nothing already started.
- **Worth getting:** recommendations that are on neither Plex nor our services; OK fetches one through
  Radarr/Sonarr via the hub, and the card then says "On its way".
- **Coming soon:** a new series of a show we follow, or a wanted film that isn't out yet. OK makes sure it's
  fetched on release.
- **Left part-way:** started more than six weeks ago and not touched since.
- **Hold OK** on a card to hide it: it shrinks and fades over two seconds, and letting go earlier keeps it. A
  Plex card stays hidden until that show has something newer; a suggestion is gone for good (the hub tells the
  recommender), and a spare suggestion takes its place.
- **New suggestions,** the last card in Picked for you and Worth getting, asks Harold for a fresh set for that
  row only. It says "Finding new ones…" for the minute or two that takes.
- Cards are 16:9 stills (the episode's own frame, or the film's backdrop) with a progress bar; the hero shows the
  backdrop, the title logo, a details line and the synopsis. It refreshes when opened and every two minutes
  while on screen, and comes back to the first card each time you return to it.

## The mic button → Harold

Up Next is the TV's default assistant (`HaroldVoiceService`), so the remote's mic button opens Harold instead
of Google. `HaroldSession` puts a lower third over whatever's playing — a warm fade up from the bottom, an amber
HAROLD caption, and a waveform that scrolls with your voice — records until a second of quiet, and sends the
audio to the hub, which runs it through Home Assistant's "Harold" pipeline (the same one the Atom Echos use)
from the TV's HA device, so it knows it's the living room. What it heard appears in italic serif, Harold's reply
in large Instrument Serif, and the reply is spoken at 55% of the TV's volume. Presses within five minutes carry
on the same conversation. Back closes it. Fonts: Instrument Serif and IBM Plex Sans (OFL, licences in
`assets/fonts/`). `HaroldRecognitionService` is a stub Android requires; apps' own mic buttons keep Google's
recogniser. The Harold Road repo's `docs/tv-voice.md` has the whole chain.

## Helpers in the same app

| Service | What it does |
|---|---|
| `PlexProfileService` (accessibility) | Answers "Who's watching?" with our profile in Plex (`plex_profile` in `strings.xml`) and the first profile in Disney+, so a card lands straight on the title. The rewritten Plex app (2026.20) asks on every launch, even with one Home user. It only acts in the first seconds after the app comes to the front, so Switch Profile still works. Netflix and Prime draw their pickers with no accessibility tree but focus the first profile, so on a **cold start** (their process ended since we last saw them in front, read from `getHistoricalProcessExitReasons`, which needs `DUMP`) it asks the hub (`POST /api/tv/press-ok`) to press OK through Home Assistant: 12 s after Netflix comes up (it also starts its DRM token service, so 6 s was too early), 6 s for Prime. The hub only presses while that app is still in front. |
| `NowPlayingListener` (notification listener) | Reports what's playing in any app (its media session: title, position, duration) to the hub, which records a play after 5 minutes or near the end. That's how Netflix, Disney+, iPlayer and the rest get into the household watch history, and how Harold answers "who's in this?". It follows only active sessions: Disney+ leaves its session saying "playing" after you stop and marks it inactive instead, so following inactive ones would count time nobody watched. |
| `OpenActivity` | A relay for links Home Assistant can't send as they are: `haroldroad://open?url=<link>&pkg=<package>&source=<value>[&fresh=1]` starts the real intent (Netflix needs the extra `source=30`, Channel 4 its package) and gets out of the way. `fresh=1` starts the app in a new task (below). |
| `EdifierVolume` (hosted by `PlexProfileService`) | The remote's volume buttons → the Edifier speakers. On optical the TV's volume is fixed and this TCL handles the volume keys before any app or accessibility service sees them, but it still moves the music stream's volume number and announces it (`VOLUME_CHANGED_ACTION`). Up/down → `POST /api/tv/volume` → the hub sends the Edifiers' IR code through HA. After the presses stop it puts the number back in the middle so there's always room either way. |
| `HaroldVoiceService` / `HaroldSessionService` / `HaroldRecognitionService` | The mic button (above). |

**Plex links open in a fresh task** (`FLAG_ACTIVITY_CLEAR_TASK`). Android keeps Plex's task with the link that
first opened it, and when Plex's process has been closed it rebuilds the screen from that old link and drops
the new one: a Phony card (and earlier Mr. Robot) opened the Paris Hilton documentary someone had opened
days before. Harold's Plex links go through the relay with `fresh=1` for the same reason.

Android switches the accessibility service and the notification listener off whenever the app is updated or
force-stopped. Opening Up Next switches them back on, which needs `WRITE_SECURE_SETTINGS` granted once over ADB.

## Search and download (2026-11-07)

**Search & download** at the top right of Up Next (Up from the first row) opens `SearchActivity`: the library
page's search (the hub's /library, the Harold Road repo's `HomeMedia/harold-curator`) for the remote. It is
voice only: press the remote's mic and say a title. While the search screen is in front,
`HaroldSession` records as usual but sends the audio to the hub's `POST /api/tv/hear` (Home Assistant
speech-to-text only, nothing goes to Harold) and passes the words to `voiceSearch()`; "play", "search for",
"find me" and a trailing "please" are dropped.

- A result that isn't in the library shows one row, "Add to Radarr / Sonarr…", so browsing never adds anything.
- A film: "Let Radarr choose" (`/api/trigger-search`) or a release list from the indexers
  (`/api/releases/movie/{id}`, about 40 s) → `/api/grab`.
- A show: seasons → get the missing episodes (`/api/season-search`), a season pack
  (`/api/releases/season/…`), or one episode (`/api/episode-grab`, which falls back to its release list).
- Nothing said yet: what's downloading now (`/api/activity`).
- **Streaming (2026-11-14):** once the results are in, the hub's `POST /api/tv/where` says which of our services
  streams each one (Netflix, Disney+, Prime Video, Apple TV+, BBC iPlayer, Channel 4; one JustWatch query per
  search, TMDB for the rest). A card that isn't in the library shows the service in its corner (blue), the detail
  line says "Streaming on …" or "Not on your services", and the film/show screen opens with **Watch now** rows
  that open the app on the title's page (iPlayer: the app itself), the same way as a Picked-for-you card.

It talks to the curator through the hub's nginx (`library_url`, built from `hub_host` in `hub.properties`)
with the web page's defaults: quality profile 7 (Compact HEVC), `/data/Movies` and `/data/TV`. For testing,
`adb shell am start -n road.harold.upnext/.UpNextActivity --es search "the bear"` opens it with a title.

## Critics' scores (2026-11-14)

Each card shows a score tag in its bottom-right corner, and the details line at the top repeats it: the
Tomatometer for films ("🍅 86%", red when fresh, green when rotten, as on Rotten Tomatoes) and the Metascore for
TV ("Metacritic 83", in Metacritic's green / yellow / red). They come from the hub (`rt` and `metacritic` on each
item, `backend/services/ratings.py`); a title without a score shows none.

## Home screen carousel (2026-11-14)

The launcher's wallpaper plays the cards in **Picked for you** and **Worth getting** as wide pictures, one every
3 seconds with a cross-fade. `Backdrops` draws each one here (the launcher has no internet access): the TMDB
backdrop at 1920x1080, shaded under the launcher's clock and dock, the title's logo top right under the
buttons, and "PICKED FOR YOU · ON PLEX" / "WORTH GETTING" under it. They're kept in `files/backdrops` and
served read-only by `BackdropProvider` (`content://road.harold.upnext.backdrops/list` and `/image/NAME`).
They refresh when the launcher asks and they're over 20 minutes old (it hears about the new set straight
away), and when Up Next opens if they're over 2 minutes old. The launcher side is `wallpaper_provider` in
`launcher/.../config.xml` (`ProviderWallpapers`, `WallpaperPlayer`); with no pictures it shows the theme's own
wallpapers.

## Install

```bash
adb install -r app/build/outputs/apk/release/app-release.apk
adb shell pm grant road.harold.upnext android.permission.READ_TV_LISTINGS
adb shell pm grant road.harold.upnext android.permission.WRITE_SECURE_SETTINGS
adb shell pm grant road.harold.upnext android.permission.DUMP
adb shell pm grant road.harold.upnext android.permission.RECORD_AUDIO
adb shell cmd appops set road.harold.upnext APP_AUTO_START allow   # TCL: or the services stay off after a reboot
adb shell appops write-settings
adb shell cmd notification allow_listener road.harold.upnext/road.harold.upnext.NowPlayingListener
adb shell settings put secure enabled_accessibility_services "$(adb shell settings get secure enabled_accessibility_services):road.harold.upnext/.PlexProfileService"
adb shell settings put secure voice_interaction_service road.harold.upnext/.HaroldVoiceService
adb shell settings put secure assistant road.harold.upnext/.HaroldVoiceService
```

The assistant setting survives our own updates, but not Google's: on 7 Nov 2026 the mic was found opening Google
again after the Google app updated itself. `AssistantGuard` now puts Harold back in both settings when the TV
starts, when Up Next opens, and within seconds if anything else writes them (it uses `WRITE_SECURE_SETTINGS`). To
give the mic back to Google for good, first `adb shell pm revoke road.harold.upnext
android.permission.WRITE_SECURE_SETTINGS`, then put both of the last two settings back to
`com.google.android.katniss/.search.serviceapi.KatnissVoiceInteractionService`.

Build with JDK 17 (`gradlew.bat assembleRelease`); `local.properties` needs `sdk.dir` with forward slashes on
Windows. The hub address is `hub_url` in `strings.xml`.

## Permissions

| Permission | Why |
|---|---|
| `INTERNET` | The Harold Road hub on the LAN (rows, images, reports, voice) and image URLs from TMDB and the apps. |
| `READ_TV_LISTINGS` | Other apps' Watch Next rows ([docs/watch-next.md](../../docs/watch-next.md)). |
| `RECORD_AUDIO` | The remote's mic, only while the Harold panel is open. Granted over ADB. |
| `WRITE_SECURE_SETTINGS` | Re-enabling its own services after an update. Granted over ADB only. |
| `DUMP` | Reading when Netflix or Prime last exited, to tell a cold start (profile picker) from switching back. Granted over ADB only. |
| `BIND_ACCESSIBILITY_SERVICE` / `BIND_NOTIFICATION_LISTENER_SERVICE` / `BIND_VOICE_INTERACTION` | Held by the system for the services above. |

What leaves the TV goes only to the hub on my LAN: what's playing (app, title, position), what you say to Harold
after pressing the mic, hidden cards, and "Get it" / "New suggestions" requests. Cleartext is allowed to the
hub's address only (`network_security_config.xml`).

## Hub endpoints it uses

`GET /api/tv/upnext` (rows), `GET /api/tv/art` (Plex images, resized), `POST /api/tv/dismiss`,
`POST /api/tv/get`, `POST /api/tv/refresh`, `POST /api/tv/nowplaying`, `POST /api/tv/press-ok`,
`POST /api/tv/voice` + `GET /api/tv/voice/audio/{id}`, `POST /api/tv/volume`, `POST /api/tv/where`
(`backend/services/where.py`). They're in the Harold Road repo: `backend/routes/tv.py`,
`backend/services/tv_upnext.py`, `backend/services/tv_voice.py`, `backend/services/watchlog.py`.
