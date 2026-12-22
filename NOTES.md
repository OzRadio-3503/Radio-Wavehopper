# Billy Bob's Radio Tuner — notes for anyone changing the code

Read this before changing anything — person or AI assistant. Much of what
makes the app work is not obvious from the code, and several "tidy-ups" that
look harmless would quietly bring old bugs back. Build instructions are in
`README.md`.

Last updated: 9 Dec 2026 (1.2.7: Internet only category removed, see section 15; earlier: v1.2.3 released; targetSdk 36 for Google Play, car band letter icons, « » category names, chosen stations by category and tidier Settings, not yet released;
dial layout 8). Several older sections below have been corrected in place; the newest behaviour
is summarised in sections 10, 11 and 12.

---

## 1. How the app fits together

There are **three players** that share one station list.

| Part | File | What it is |
|---|---|---|
| Phone screen | `app/src/main/assets/index.html` | The whole tuner UI (dial, presets, volume, sleep timer, real-frequency toggle) in one HTML page, shown full-screen in a WebView. The same file is also the **web version**. |
| Phone audio | `PlaybackService.java` | Plays the phone's audio. Uses **classic ExoPlayer 2.18.2** (`com.google.android.exoplayer2.*`) with OkHttp. Also owns the notification, lock-screen controls and sleep timer. |
| Android Auto | `RadioLibraryService.java` | A separate player for the car. Uses **Media3 1.3.1** (`androidx.media3.*`) with OkHttp. Handles the car's station list, search, voice search and resume. |
| Bridge | `MainActivity.java` | Hosts the WebView and exposes `window.AndroidBridge` to the page (`playStation`, `pauseStation`, `getVolume`/`setVolume`, `setSleepTimer`, `identifySong` → opens Shazam, and so on). |
| Shared | `StationLibrary.java` | The station list the two native players use, the group list (`GROUPS`), and the frequency-migration maps. |
| Android Auto | `StationArtworkProvider.java`, `LogoFetcher.java`, `StationWebsites.java` | Station logos for the car (see section 4). |
| Shared | `StreamHeaders.java` | Picks the User-Agent sent to each stream host (see rule 3). |
| Shared | `LiveResume.java` | Decides when "play" must reconnect to live (see rule 5). |

- **Inside the app**, the page never plays audio itself. It calls `AndroidBridge.playStation(freq, name)`, and `PlaybackService` plays.
- **On the website** there is no `AndroidBridge`, so the page falls back to its own `<audio>` element. The page checks this with `isNativeApp = !!window.AndroidBridge`.
- **Two ExoPlayer libraries:** the phone and the car really do use different ones, on purpose. Classic ExoPlayer was kept for the phone during the StreamTheWorld investigation. Don't mix their imports. Moving the phone onto Media3 is possible, but it's a deliberate project, not a drive-by change.

---

## 2. The station list (read before adding, removing or moving a station)

### It exists twice, and both copies must match

- **`index.html`** has the `stations` array: `{freq:87.5, name:"talkSPORT", real:"1089 AM", url:"..."}`.
- **`StationLibrary.java`** has `getStations()`: `stations.add(new Station(87.5, "talkSPORT", "1089 AM", "..."));`.

Same frequency, same name, same real frequency, same URL, same order, in both files. If they differ, the phone dial and the car disagree about what's on a frequency.

### Dial rules

- The dial runs **87.50 to 102.10**. Stations started on 0.1 steps; since the two-decimal dial (see below) a station can sit between two others (e.g. 87.55), so adding one no longer means removing one. 165 built-in stations as of 1.2.2.
- **Within each group, stations are in real-frequency order:** AM stations first (lowest to highest), then FM, then DAB only, then Internet only. Keep that order when adding or moving a station.
- **Groups go up the dial in this order:**
  1. Sport
  2. Talk
  3. NSW (and ACT)
  4. Victoria
  5. Queensland
  6. South Australia
  7. Western Australia
  8. Tasmania
  9. Northern Territory
  10. Overseas and national stations: Australia (national), New Zealand, Pacific, Asia, Africa, Europe, Americas, each its own group. Since 1.2.6 (8 Dec 2026) the overseas ones are continents: Singapore renamed Asia, South Africa renamed Africa, UK + France + Germany merged into Europe (they were next to each other, so no dial keys moved), USA renamed Americas. Only the group starts/names changed; per-group "last station" memory (phone group_last, car last_in_group_) starts fresh for the renamed groups.
  (There used to be an 11th group, Internet only, from 101.3 to the end of the dial. It was removed in 1.2.7: see section 15.)

  Each group starts with a `// ---- Group ----` comment line, in both files.
- **The group list exists twice too:** `STATION_GROUPS` in `index.html` (for the speakers) and `GROUPS` in `StationLibrary.java` (for Android Auto's group buttons and the logo colours). Each entry is the group's name and its **first station's frequency**. If stations move, or a group is added, removed or renamed, update both lists to match the headings. The page warns in the browser console if a group start isn't on a station.
- **`hls:true`** is only in the page, and every `.m3u8` station needs it. The website plays HLS through hls.js only when this flag is set; without it, the stream goes to a plain `<audio>` element, which most desktop browsers can't play. The native players in the app detect HLS by themselves, so missing it only breaks the website.
- **`real`** is in both files: the page's `real:` and the third argument of Java's `Station(...)`. It's the station's real-world frequency, shown in the phone's frequency display, and in Android Auto in each station's title. Use the main analogue frequency (`"873 AM"`, `"104.1 FM"`), or `"DAB only"` / `"Internet only"`.
- **Optional extras on a `Station`:**
  - `mimeType`: set `"application/x-mpegURL"` when an HLS stream's URL doesn't end in `.m3u8`, such as a relay link. SEN 1170 has it pinned, which is harmless.
  - `forceMediaPlayer`: a legacy fallback, currently unused.
- **`stations_list.txt`** is a generated, human-readable copy. Regenerate it after changes; never edit it by hand as a source.

### Moving stations needs a "layout" migration

Presets (page `localStorage` `radio_presets`) and the car's last station (`SharedPreferences` `RadioAutoPrefs` → `last_station_id`, e.g. `station_88.5`) are saved **by frequency**. If stations shift, saved values must move too, or presets land on the wrong station.

Each reshuffle gets a new layout number. The current layout is **10** on the phone page (`radio_layout`) and **9** in the car (`KEY_LAYOUT`): the page had an extra step 8 → 9 for Station X's old 90.08 spot, which the car never needed, so the two numbers are one apart.

| Layout | Change |
|---|---|
| 1 → 2 | Dial reorganised into groups |
| 2 → 3 | Guerilla Cricket added at 88.0; RNZ Concert removed |
| 3 → 4 | SEN Fanatic added at 88.1; China Radio International removed |
| 4 → 5 | talkSPORT and talkSPORT 2 added at 88.2 and 88.3; World Radio Network and Double J removed |
| 5 → 6 | SKY News Radio moved to 88.9 to group with Australian talk/news; international talk shifted up |
| 6 → 7 | Stations reordered within sections by real frequency (AM/FM/DAB/Internet) |
| 7 → 8 | Pop 91.3 moved from Internet only into USA as 91.3 FM (KMHS, Coos Bay, Oregon) |
| page 9 → 10, car 8 → 9 | Internet only removed: Powerzone 101.6 → 99.16, The Fresh Mix 102.1 → 99.17 (Australia national), Retro Hit Radio 101.8 → 99.68 (NZ), Retro Stream 101.9 → 93.34 and Station X 102.0 → 93.36 (NSW). The US ones kept their spots (now Americas). |

To add the next layout (the steps below were written for 9; use the next numbers):
1. Make the station changes in **both** files, and update both group lists if any group's first station changed.
2. Build an **old → new frequency map** covering only the stations that moved.
3. **Page** (`migratePresets()` in `index.html`):
   - Add `const L8_TO_L9 = {...}`.
   - Change the early-return check from `'8'` to `'9'`.
   - Add `if (from < 9) move(L8_TO_L9);` after the existing steps. Each step only runs for older layouts, so every preset moves exactly once.
   - Save `radio_layout` as `'9'`.
4. **Java:**
   - In `StationLibrary`, add `LAYOUT8_TO_LAYOUT9` and `layout9FreqFor()`.
   - In `RadioLibraryService.migrateSavedStation()`:
     - Bump the `>= 8` check and the `putInt(KEY_LAYOUT, 8)` to 9.
     - Wrap the existing `layout8FreqFor` call in `if (layout < 8)`.
     - Add the `layout9FreqFor` step.
5. **Check the defaults** still point at the intended stations:
   - The default presets `[100.2, 102.1, 101.5]` appear several times in `index.html`.
   - The first-launch station is `render(90.3, ...)`, which is 2BRW.
6. A removed station's preset simply stays on its frequency and lands on whatever station is there now. That's accepted.

A small station change that doesn't shift anything doesn't need a new layout: swapping a URL, fixing a `real:` label, or renaming a station.

---

## 3. Stream rules (hard-won — don't undo)

1. **StreamTheWorld / Triton** (`*.streamtheworld.com`, `*.tritondigital.com`; 2GB, Power 100, talkSPORT and others) must get the **honest app User-Agent**, `BillyBobsRadioTuner/1.0 (Linux; Android …)`. With a fake Chrome UA, they cut the stream after about 2 seconds of audio.
   - `StreamHeaders.userAgentFor(uri)` picks the UA. Every other host gets a browser UA, because some hosts reject anything else.
   - The UA is added per request with `ResolvingDataSource`. **Never call `setUserAgent()` on the OkHttp data-source factory.** It silently overrides the per-host UA. This already caused one false test result.
2. **HLS needs the HLS module.** It's `exoplayer-hls` (classic) and `media3-exoplayer-hls` (car). Without it, `.m3u8` stations crash with "No suitable media source factory found". `setMediaItem` is wrapped in try/catch so one bad station can't crash the app.
3. **Live streams "end" when the server drops them.** Both players reconnect instead of moving on, with the reconnects capped. The phone reconnects on `STATE_ENDED`; the car reconnects on an `AUTO` media-item transition (it runs in `REPEAT_MODE_ALL`).
4. **Behind the live window:** live HLS stations only keep a short stretch of audio on the server. If playback falls behind it (a long stall, slow network), ExoPlayer fails with `ERROR_CODE_BEHIND_LIVE_WINDOW`. Both players catch that in `onPlayerError` and jump back to live with `seekToDefaultPosition()` + `prepare()`, at most 5 times a minute. The car must not treat it as a dead station and skip to the next one.
5. **Stall watchdog:** both players reconnect a stream that says it's playing but isn't progressing. It only runs while `playWhenReady` is true, and the car gives a new station a grace period before the first audio.
6. **MP3 file-header ID3 is disabled** (`Mp3Extractor.FLAG_DISABLE_ID3_METADATA`) on the phone. It was a workaround from the StreamTheWorld investigation; it's left in place because it does no harm. It doesn't affect song titles, which come from Icecast/ICY `StreamTitle` and HLS ID3 frames (see section 10).
7. **Plain `http://` streams** are allowed (`usesCleartextTraffic="true"` in the manifest). The **web version** served over https can't play them, though. Browsers block mixed content, so prefer `https://` links where a station offers one.
8. **No relay:** the old relay server (`billybobtuner.onrender.com`) is gone; every station URL is direct. The page's website-only fallback uses `corsproxy.io`.
9. **Merging user data:** built-in edits and hides are keyed by the built-in's original frequency and sealed with its name (`names`), so if a built-in moves, saved edits follow it by name. User-added stations are checked for duplicate URLs and clashing dial spots (`mergeUserStations()` in index.html, `StationLibrary.addUserStations()` in Java). Saved data is never destroyed by this.

## 4. Android Auto rules

- **Never call `player.stop()` in `RadioLibraryService` to reconnect.** `stop()` puts the player in IDLE, which Android Auto reads as "finished": the car leaves Now Playing and drops back to the station list. Reconnect with `seekToDefaultPosition(index)` + `prepare()` + `play()`, as `reconnectCurrentStation()` does.
- **Search:**
  - `onSearch` must call `session.notifySearchResultChanged(...)`, or the car spins forever.
  - Results are paged in `onGetSearchResult`.
  - The search text is normalised, so number words become digits ("two GB" → "2GB").
- **Resume after the car restarts:** the last station is saved in `RadioAutoPrefs`/`last_station_id`. `onPlaybackResumption()` and `onCreate()` restore the full playlist at that station.
- **Car takes over:** when the car starts playing, any phone sleep timer is cancelled (`cancelPhoneSleepTimer()`).
- **Group buttons:** Now Playing has two extra buttons, previous group and next group, next to the standard skip buttons. They're Media3 custom commands (`CMD_PREV_GROUP`/`CMD_NEXT_GROUP`), allowed in `onConnect`, shown with `setCustomLayout`, handled in `onCustomCommand` → `jumpGroup()`. On All they land on the station last played in the next/previous group with stations showing (or its first), wrapping round; on AM/FM/DAB they jump thirds of the band (`jumpBandThird()`); with a chosen list on, `jumpListSection()` (by category through the chosen stations since 1.2.4). Each jump names where it landed on the second line for 5 s (`showNotice()`, section 13). Like everything in the car, they move with a seek, never `stop()`.
- **Stream metadata in the car is filtered, not raw:** streams' "now playing" tags used to change the session metadata every few seconds and made Android Auto's Now Playing flash. Now `ForwardingPlayer.getMediaMetadata()` returns the station's own metadata plus at most one cleaned song line (`onStreamSong` → `SongText`, no more often than every 20 s, `SONG_MIN_GAP_MS`), and `CarQuietListener` drops loading flips and repeat timeline/metadata updates before they reach the car. Don't pass raw stream metadata through.
- **Second line in the car:** the station's group name (Sport, Talk, NSW (and ACT) ...), replaced by the song title when the stream sends one, and for 5 s after the band button by the band name ("AM band", "FM band", "DAB+ & Internet band", "All bands"). Since 1.2.4 « and » do the same with where they landed: the category ("Sport", "NSW (and ACT)"), the chosen-list section (with only your chosen stations showing, « » now go category by category through them, skipping categories with none chosen; thirds, still named by category, only if they're all in one category), or the third of the band ("FM · 2/3"). One shared `bandNotice` and timer, `showNotice()`.
- **Steering-wheel hold (doesn't work in our cars, not mentioned in the README):** tested Nov 2026, holding next/previous doesn't change band in the Mazda 2 or the Kia. The code is kept in case other cars send it. The session gets the player through a `ForwardingPlayer`. Its `seekForward()` (fast forward) and `seekBack()` (rewind) change band, forward and back round All → AM → FM → DAB+ & Internet (`stepBand()`, shared with the band button), with the band name shown for 5 s. (Before 1.2.2 they jumped groups/thirds like the screen buttons, which still do.) Many cars send these on a long press of next and previous. Fast forward and rewind are always offered, even though live radio can't seek. Every next, previous, fast forward and rewind the car sends is logged (tag `RadioLibraryService`), to see what a particular car does.
- **Station logos:** every station item has an artwork address from `StationArtworkProvider.uriFor(station)` (`content://com.billybobs.radiotuner.artwork/station/<name>.png`).
  - If `app/src/main/assets/logos/<slug>.png` exists, it's used, centred on white. The slug is the station name in lower case, with anything that isn't a letter or digit turned into `-`: `2GB Sydney` → `2gb-sydney.png`, `SEN 1170` → `sen-1170.png`. Logos are keyed by name, so they survive reshuffles.
  - Otherwise, the station's **real logo from its website**, if one has been found. `StationWebsites.java` lists each station's site, by name. `LogoFetcher.java` runs on the phone in the background, starting when Android Auto connects. It reads the site's declared icons (apple-touch-icon, then the largest icon, then a roughly square og:image), then `/apple-touch-icon.png`, then Google's favicon service. It takes the first image at least 96 px across and keeps it in the app's cache. A station with no usable logo is retried after a week; found logos are refreshed after a month. When new logos arrive, the car's station list is refreshed, and the logo address's `v=` value changes so Android Auto doesn't reuse the old tile. To fix a wrong or poor logo, correct the site in `StationWebsites.java`, or override it with an `assets/logos/` file.
  - Otherwise a tile is drawn: the station name on its group's colour.
  - **Logos show no frequency**, because Android Auto already shows the real frequency in each station's title. The logo address changes with `STYLE_VERSION` and the group, so the car picks up new images.
  - Logos are cached in the app's cache folder. Change `STYLE_VERSION` if you change the drawn design.
  - The provider is exported because Android Auto, a separate app, has to open the images. It only ever serves station images.

## 5. Resume = live, like a real radio (`LiveResume.java`)

- **The rule:** after a pause, a phone call, or the car switching off, pressing play must give what's on **now**, not where it stopped. Without this:
  - Plain streams (like 2SM) replay their queued-up backlog, which can be an hour old.
  - HLS stations (ABC, SEN, BBC) carry on from the paused point in the station's rewind window, permanently behind.
- **The trigger:**
  - Going quiet for 5 seconds or more triggers a jump to live on resume. Quiet means `playWhenReady` false, playback suppressed by a call or navigation, or the player IDLE.
  - Pauses shorter than that resume instantly.
  - A new station resets the timer.
- **How each player jumps:**
  - The **phone** jumps by re-setting the media item, so it gets a brand-new connection.
  - The **car** jumps with `seekToDefaultPosition`, never `stop()` (see section 4).
- **The web version** doesn't have this yet.

## 6. Other features, and where they live

- **Pause on disconnect:** both players use `setHandleAudioBecomingNoisy(true)`. When Bluetooth, the car or headphones disconnect, the radio pauses instead of switching to the phone's speaker. Pressing play resumes live.

- **Volume slider:** inside the app, it drives the phone's media volume (`AudioManager.STREAM_MUSIC`), through `getVolume`/`setVolume`. It follows hardware volume keys via a ContentObserver. On the web, it sets the `<audio>` volume.
- **Sleep timer:**
  - Hold the RADIO WAVEHOPPER badge to cycle 120 / 60 / 30 / 10 minutes / off. The timer itself is native, in `PlaybackService`, with a 15-second fade, saved as `RadioPrefs`/`sleep_end_at`.
  - The page only shows it: a 10-second message, then a 30-second countdown at the end, when holding the badge extends the time.
- **Real frequency only** (`userData.realOnly`; Settings shows it the other way round as **Browse by category**, ticked = categories. Since the 1.2.2 follow-up new installs start with categories; see section 11): the phone always uses the real AM/FM/DAB+/NET dial with Band Lock on, the CATEGORY / BAND button is hidden, and the speakers jump in thirds of the band. Unticked, the button appears and Band Lock off shows the **category window** (section 11).
- **The readout always shows the real frequency** ("88.9 / MHz FM · NSW", "873 / kHz AM", "9C / DAB+ BLOCK", "Internet only / STREAM"), with no "REAL" label. The old tap-to-switch to the app's dial number (87.50–102.10) was removed after 1.2.2; `show_real_freq` is no longer read.
- **Real-band dial:** with Band Lock on (always, with Real frequency only) the dial window redraws as the station's real band, and flips band as you step between stations:
  - **FM:** 88–108 MHz, needle on the real FM frequency.
  - **AM:** 531–1701 kHz, labelled 6–17 (hundreds of kHz) like a car radio.
  - **DAB only:** a DAB+ Band III block scale (5–13), needle on the station's block. The block is the page-only `dab:` field, e.g. `dab:"9C"`. Sydney's ABC/SBS stations are on 9C, Nova's on 9B (SKY News Radio's 9B is inferred from its Nova link), UK national BBC on 12B, Sound Digital (talkSPORT 2) on 11A, and Germany's second national multiplex mostly on 5D. A DAB station without a `dab:` value shows the scale with no needle.
  - **Internet only:** a stream panel ("INTERNET RADIO") instead of a dial.
  - Every station on that band shows as a dot at its real frequency. Internet stations show as evenly spaced dots, in alphabetical order, along the stream panel. The code is `updateDial()` and `buildBand()` in `index.html`.
- **Band Lock** (the CATEGORY / BAND button beside the presets, `#bandLockBtn`; the code still calls it Band Lock): unlocked it shows a grid icon and "CATEGORY" (category window), locked a radio icon and "BAND" (real dial). Tapping it flashes "FM BAND" (etc.) or "CATEGORIES". Hidden with Real frequency only, where it's always locked.
  - **Off** (the default at every launch, only with Real frequency only unticked): the dial window shows the station's category (section 11). The arrows go through Billy Bob's dial in section order (e.g. through NSW/ACT).
  - **On:** tuning follows real frequencies within the current station's band, across all sections. AM by kHz, FM by MHz, DAB+ by block (5A to 13F), Internet alphabetically; stations on the same frequency or block go alphabetically (`realOrder()`). The arrows (buttons, keys, headset next/previous) move one station per press and stop at each end of the band. Dragging the real dial or the stream panel tunes along the band and snaps to the nearest station (first alphabetically on a shared frequency).
  - Turned off by the speakers (which then jump by section, as before) and by leaving real-frequency mode. Presets still tune anything; the lock follows that station's band.
  - In real-frequency mode the digits roll like an odometer in the direction of travel (`rollReadout()`); Internet station names slide in instead.
  - **Band strip:** while locked, an AM | FM | DAB+ | NET strip under the dial jumps straight to a band. Each band opens on the last station tuned in it (kept in `band_last`), or its first station.
  - **Counter:** in the dial's corner, e.g. "FM · MHz · 12 of 61" (on the Internet panel: "INTERNET · 3 of 12"); counts only Australian stations when AU only is on.
  - The strip sits inside the dial window, and spacing tightens while it shows, so the song title still fits on short screens (checked down to 360×740 and a 564×690 Chromebook window).
  - Phone and web only: Android Auto keeps browsing by section.
- **Region:** every station has a `cc` code: the state for Australian stations (NSW, ACT, VIC, QLD, SA, WA, TAS, NT, or AU for national ones), otherwise the country (NZ, UK, US, CA, IE, ZA, SG, FJ, NC, FR, DE). It shows after the frequency on the phone ("MHz · NSW", "REAL · kHz AM · NSW") and in the Android Auto title ("2SM 1269 (1269 AM · NSW)"). Java keeps the same codes in `StationLibrary.Regions` (by station name) — **add both when adding a station**.
- **AU only** (the button beside BAND): skips overseas stations with the arrows, the dial, the speakers (sections with no Australian station are skipped) and the band strip, in every mode. Overseas dots are dimmed. Presets still tune anything. Remembered after closing (`au_only`). Phone and web only.
- **Dial drag:** each station passed gives a light buzz (needs the VIBRATE permission, now in the manifest). Hold your finger still on the dial for about 0.4 s to magnify it 6x: the window shows a close-up and the dial moves 6 times slower under your finger. Works on the real AM, FM and DAB+ dials (Band Lock on). The category window (Band Lock off) can be dragged along its dots but has no magnifier.
- **Speakers = group jumps** (categories, with Band Lock off; on the band dial - Real frequency only, or BAND on the CATEGORY / BAND button - they jump in thirds of the band and stay on the dial, `goToBandThird()`; with "Only my chosen stations" through the categories that have chosen stations, or in thirds of the list if they're all in one category - since 1.2.4, same as the car): tap the right speaker for the next group, the left for the previous one. Each lands on the station last tuned in that group (`group_last`, see section 11), or the group's first station if there's none yet. It wraps round at either end, and flashes the group name on the display. On a keyboard, PageUp and PageDown do the same. The code is `goToGroupStep()` in `index.html`, using `STATION_GROUPS`.
- **Song ID:** `identifySong` opens Shazam. The button shows only while a station is actually playing; it hides on pause (from anywhere) and on errors.

## 7. Saved state (what survives an update)

| Where | Key | What |
|---|---|---|
| Page `localStorage` | `radio_presets` | Preset frequencies |
| Page `localStorage` | `radio_layout` | Which dial layout the presets match (currently `'10'`) |
| Page `localStorage` | `show_real_freq` | Old real-frequency toggle; no longer read (left in place, harmless) |
| Page `localStorage` | `au_only`, `band_last` | AU only, last station per band |
| Page `localStorage` | `speaker_hint` | New-install speaker hint: launches shown so far (1-3), or `done` |
| Page `localStorage` | `group_last` | Last station tuned in each category, by group name (speakers, Band Lock off) |
| `UserStations` JSON (`user_stations_v1` on the web) | `added`, `hidden`, `edited`, `names`, `lists`, `activeList`, `carList`, `realOnly`, `sleepDefault` | Your stations and edits, the phone and car station lists, Real frequency only, default sleep |
| `RadioPrefs` | `sleep_end_at`, `last_station_title`, `is_playing` | Phone player state |
| `RadioAutoPrefs` | `last_station_id`, `station_layout` | Car's last station and its layout number |

All of these survive an update installed over the top. Android's "Clear storage" wipes them.

## 8. Known limits and open items

- **Geo-blocking:**
  - **87.9 BBC Radio 5 Sports Extra** only plays from a UK address. Common VPN addresses (e.g. M247) are blocked; Getflix Smart DNS was being looked at.
  - **88.1 SEN Fanatic** refuses Australian addresses in the browser and VLC, but has played in the app. Check that it still does with the VPN off.
- **talkSPORT** may replace live Premier League commentary outside the UK.
- **Nothing can be built or test-played from a sandbox** with no network access to stream hosts. A change to playback code is only proven once it's been built and played on a phone and in the car.

## 9. Checklist before handing back a change

- [ ] Station changes are made in **both** `index.html` and `StationLibrary.java`. Frequencies run 87.50 to 102.10 with no duplicates.
- [ ] If anything moved, there's a new layout migration on the page **and** in Java, and the default presets and first-launch station have been checked.
- [ ] `STATION_GROUPS` (page) and `GROUPS` (Java) still match the group headings.
- [ ] `stations_list.txt` has been regenerated.
- [ ] No `setUserAgent()` on the data-source factory, and no `stop()` in the car's reconnect paths.
- [ ] The page still loads with no JavaScript errors.
- [ ] Build the APK, then test the phone, the car and at least one HLS and one plain station.

## Screen-off dropouts (Wi-Fi lock)

- Some stations (KBRW 680 AM from Alaska, for one) dropped out every so often once the screen went off, recovered, then dropped again. The CPU wake lock was held, but Wi-Fi was left to drop into power-save, which starves a live stream from a distant server; the stall watchdog then reconnected and the cycle repeated.
- `PlaybackService` now holds a Wi-Fi lock (`WIFI_MODE_FULL_LOW_LATENCY` on Android 10+, `FULL_HIGH_PERF` before) alongside the wake lock, taken when playback starts and released on pause/stop, for both ExoPlayer and the MediaPlayer path. `RadioLibraryService` (Android Auto) uses Media3's `setWakeMode(C.WAKE_MODE_NETWORK)`, which does the same. No new permission is needed (WAKE_LOCK covers it).
- On mobile data this makes no difference; if a station still drops with the screen on, the fault is the station's server.

## Two-decimal dial (4 Nov 2026)

- Frequencies now show with two decimals (88.70, 102.10), so a station can sit halfway between two others (87.55) without moving anything already on the dial. No layout migration was needed: every existing station kept its frequency, so saved presets and Android Auto's last station are unaffected. Arrows still step one station at a time.
- Added: **SEN 1116** (87.55, 1116 AM · VIC, `http://13.54.221.214:8000/sen.mp3`), **WNYC** (88.65, 820 AM · US, `https://fm939.wnyc.org/wnycfm`), **2UE 954** (90.05, 954 AM · NSW, LiSTNR HLS `https://sa46.scastream.com.au/live/2ue_128.stream/playlist.m3u8?dist=listnr-web`). 150 stations.
- The readout font was trimmed slightly so "102.10" fits on narrow phones (checked to 320 px wide).
- Android Auto search accepts "88.7", "88.70" and "88.65".

## Home-screen widget
`RadioWidgetProvider` (also `RadioWidgetSmallProvider`, a 2x1, and `RadioWidgetTinyProvider`, a 1x1 tap-to-play-pause tile; the 2x1 with just logo + play/pause; 4x1, resizable sideways): station logo, name, "On air / Paused · real freq · region", and
previous / play-pause / next. Tapping the logo or name opens the app.
- State comes from `RadioPrefs` (`last_station_title`, `last_station_sub`, `last_station_freq_bits`, `is_playing`);
  `PlaybackService.updateState()` refreshes the widget on every change.
- **Song title (after 1.2.2):** while the phone is playing and the station sends a song, the 4x1's second line is "♪ Artist – Title" instead of "On air · ...". `updateState()` puts it in the static `PlaybackService.widgetSong` (cleared when a new station starts, `""` when there's no song); the widget reads it only while the phone player runs and the car isn't playing. Paused, or no song: the line is as before. `w_sub` in `widget_radio.xml` is a marquee (`singleLine`, `ellipsize="marquee"`, `focusable` + `<requestFocus />`, the only way to start a marquee in a widget), so long text scrolls and short text sits still. Some launchers may not scroll it; it then just cuts off as before. The 2x1 and 1x1 have no text and are unchanged.
- Play after the process was killed replays the last station (`playSavedStation`).
- Previous/next: app open = the page decides (Band Lock, AU only); app closed = steps through the normal dial order, wrapping.
- Buttons start the service with `getForegroundService`, so the service calls `ensureForeground()` first.
- Not compiled in the sandbox (no Android SDK) - build and test on the phone.
- Widget play/pause sends `ACTION_TOGGLE`; the service decides from the player's real state (playing -> pause, anything else ->
  fresh reconnect + audio focus), so it still works after another app (e.g. Podcast Addict) has taken the audio.

## Hidden diagnostic log
`DiagLog` keeps a capped (~300 KB) text log in the app's files dir: station plays, ExoPlayer state/isPlaying/errors,
buffer level, screen on/off, Doze, network changes, stall reconnects, and a 15 s heartbeat while playing.
Export: hold "DIGITAL TUNING" (under the title) for ~1.5 s -> share sheet (FileProvider, cache/shared/).
Page calls `AndroidBridge.shareLog()`; no-op on the web version.


## Name
The app is now called **Radio Wavehopper** (label, widgets, badge, notification, page title, log header).
The internal package id stays `com.billybobs.radiotuner` so updates install over existing copies.
Voice command phrase: "play <station> on Radio Wavehopper" (the old "on Billy Bob's Radio" still works).

## Logos notice
Station logos belong to their owners; they are included to identify the stations and will be removed on request.

## Edit screen: your own stations (stage 1: Add)
- Pencil icon (top right of the radio) opens the Edit screen; Back or CLOSE returns to the radio.
- Add form: name, category (existing blocks only), region (under MORE), band (Internet/FM/AM/DAB+), streaming URL with a TEST STREAM button. The dial slot is always automatic (hundredth steps, e.g. 90.04, placed by AM/FM/DAB/Internet order inside the category); the old "choose it myself" option was removed in 1.1.0.
- Saved on the phone only: `UserStations.java` (SharedPreferences "UserStations", key "data", JSON `{"added":[...]}`) via the bridge methods `getUserStations`, `saveUserStations`, `testStream`. On the website it uses localStorage `user_stations_v1`.
- `StationLibrary.getStations()` = built-in list + user stations, sorted by dial frequency, so the phone player, widgets and Android Auto see them. Android Auto reads the list when its service starts (next car connection).
- The page merges `userData.added` into `stations` before the ruler is built; closing the Edit screen after a change reloads the page.
- Test play sends `EXTRA_TEST_URL` to PlaybackService; it is not saved as the last station.
- Coming: stage 2 Edit/Delete for any station and Reset to defaults (the JSON will gain `hidden` and `edited`), stage 3 logos, stage 4 backup.

## Edit screen stage 2: edit, delete, reset
- "Edit a station": FIND by name or real frequency (e.g. "2GB" or "873"), or THIS ONE for the station tuned now. (Dial numbers are no longer shown in Settings.) Works for built-in and your own stations. Your own stations also have EDIT in the list.
- Built-in edits/removals are stored as overrides in the same JSON: `hidden` (dial keys like "87.80") and `edited` (key -> {name, real, cc, url, dab}). The built-in list in code is never changed. `StationLibrary.getStations()` applies them via `UserStations.applyOverrides`; the page applies them before building the dial.
- Built-in stations keep their dial slot. Group-start stations (the first station of each block) can be edited but not deleted, because the group buttons need them. Renaming a built-in drops its bundled logo (the drawn tile or website logo is used).
- RESET TO DEFAULTS (tap twice) clears added, hidden and edited and reloads.

## Edit screen stage 3: logos
- In the app, the Edit form has a Logo box: UPLOAD LOGO (system picker), the logo is fetched automatically when a STATION WEBSITE is entered, with a preview, (same finder as the built-in logo fetcher, `LogoFetcher.findLogo`), or USE DEFAULT. A preview shows the current logo. The logo is saved when the station is saved (Add or Save Changes); renaming a station moves its logo; deleting or Reset removes it.
- Stored only on the phone: `filesDir/userlogos/<slug>.png` (`UserLogos.java`), square on white. It beats bundled, website-fetched and drawn logos in `StationArtworkProvider`, so Android Auto and the widgets use it. Android Auto may show it the next time the car connects.
- Bridge: `pickLogo`, `fetchLogo` (result back through `window.__whLogoResult`), `saveUserLogo`, `getUserLogo`, `clearUserLogo`, `renameUserLogo`. The logo box is hidden on the plain website.
- Notice: the Edit screen says logos belong to their owners; keep the same wording in the README for GitHub (logos are the property of their owners; removed on request).

## Edit screen stage 4: backup
- (Since 1.1.0 there is one SAVE OR SHARE BACKUP button; backups also hold lists, Real frequency only and default sleep.) SAVE TO PHONE uses the system save dialog (ACTION_CREATE_DOCUMENT, `saveBackup`, result via `__whBackupDone`) so it can go into Files/Downloads. SHARE BACKUP (previously EXPORT) writes `radiowavehopper-backup.json` (cache/shared, FileProvider) and opens the share sheet (Drive, Files, email...). It holds `added`, `hidden`, `edited` and `logos` (name -> PNG data URL). On the website it downloads the file instead.
- IMPORT BACKUP opens a file picker (`pickBackup`), checks the file in the page (`cleanBackup`: only http(s) URLs, valid band text, slots that fit the dial and don't clash, known built-in keys, image data URLs only) and shows a summary. REPLACE WITH THIS BACKUP then swaps everything on the phone (stations, edits, removals and custom logos) and reloads.
- Files that aren't Radio Wavehopper backups are refused; entries that don't fit are skipped and counted.

## Edit screen: moving stations
- Editing a station can now change its category and band. When either changes, the station gets a new dial slot in the chosen category, placed by the usual AM/FM/DAB/Internet order. Renaming or changing the URL alone keeps its slot.
- Built-in moves are saved in the override as `edited[<original key>].freq`; `UserStations.applyOverrides` applies it and `StationLibrary.getStations()` always re-sorts. The first station of each block cannot be moved or deleted.
- Backups keep the moved slot (cleaned the same way as added stations).
- Order inside a category is still AM, FM, DAB, Internet by real frequency; Internet-only is alphabetical. Name is now only the tie-breaker between equal real frequencies. Renaming an Internet-only station re-slots it only if it is no longer in alphabetical place.

## Logo fetching start-up
- `LogoFetcher.prefetchAll` now also runs when the app opens (MainActivity), not only when Android Auto starts, so the widgets get real logos after a fresh install. When a logo arrives for the station shown on the widget, the widget redraws (`RadioWidgetProvider.refresh`).
- FM frequencies typed on the Edit screen keep one decimal ("88" is stored as "88.0 FM"), matching the built-in stations.

## Logo tiles without the white frame
- `StationArtworkProvider.composeOnWhite` now looks at the logo's outer edge. If it is mostly one solid, non-white colour (a black, green or red tile), the square is filled with that colour and the logo fills it, so there is no white border. Logos with a transparent or white edge, or a photo/gradient edge, keep the white square as before. `STYLE_VERSION` was bumped (4) so cached tiles are redrawn.
- `trimToSolidTile`: a logo that is a solid-coloured tile inside a white/transparent margin (SEN) is trimmed to the tile, which then fills the square. Only done when the trimmed edge is solid; otherwise the logo is left as it was. `STYLE_VERSION` is 5.
- Add/Edit: when the category is NSW (and ACT) the Region dropdown always shows, offering only NSW or ACT. Both stay in the same dial block.

---

## 10. Changes in 1.0.5 – 1.2.2 (Nov 2026)

### Settings (pencil screen)
- Sections: STATIONS TO SHOW, ADD OR EDIT A STATION, YOUR STATIONS, SLEEP TIMER, BACKUP & RESET (collapsible `<details>`). Regrouped after 1.2.3, see section 13.
- **Two lists only:** "My phone stations" (`PHONE_LIST`) and "My car stations" (`CAR_LIST`). Phone: All stations / Only my chosen stations (`activeList` '' or PHONE_LIST). Car: Same as phone / All stations / Only my chosen stations (`carList` '', '*' or CAR_LIST). Category ticks and hidden categories are gone (`hiddenGroups` is always `[]`).
- **Migration** (`twoLists()` in script 0, shared via `window.__wh`): the old car list becomes the car list, every other old list merges into the phone list. Data already in two-list form is left alone.
- An empty chosen list means all stations (`StationLibrary.showing()`).
- The add form's "also choose it for the phone/car" ticks only show for a side set to its chosen stations.

### Real frequency only (default on until the 1.2.2 follow-up; now only for existing users who never chose)
- See section 6. Widget/notification next/previous step within the current band and wrap (`PlaybackService.widgetStep`, `StationLibrary.realBand`/`realFreqValue`). The band label under the dial sits on its own line (`#realRuler` 88 px).

### Song titles
- Phone: `onMetadata` reads `IcyInfo` and HLS `TextInformationFrame` (TIT2/TPE1) → `SongText` → `NativeControls.onNativeTrack`. Car: see section 4.
- `SongText.java` cleans titles: HTML entities, `[+]` → `&`, duplicate halves, artist == title, junk (Asset Start/Stop, timestamps, `song_spot`, `MediaBaseId`), the station's own name or slogan, Title Case for ALL CAPS (with a `KEEP_CAPS` list).
- Now Playing box: always shown with Real frequency only ("Unavailable" when nothing is sent), two lines max.

### Default sleep timer
- `sleepDefault` (10/30/60/120 or 0) starts on any phone play (app, widget, notification), never in Android Auto (`maybeStartDefaultSleep`, 20 s grace on pause).

### Phone and car handing over
- `RadioLibraryService.carConnected()` asks `content://androidx.car.app.connection` (`CarConnectionState` 2 = projection), cached 2 s; needs the `<queries><provider android:authorities="androidx.car.app.connection"/>` manifest entry. Leaving the car calls `handBackToPhone()`, which saves the car's station as the phone's last station.
- **Play after a drive:** if the saved station has moved on from the one the phone player still has loaded, Play (widget, notification, lock screen, Bluetooth) plays the saved one (`savedStationMovedOn()`).
- **Car start station:** the phone's last station if it is in the car's stations, otherwise the car's own last station (`combinedLastStationIndex()`).
- **The car's memory is only written in the car:** `RadioLibraryService` also starts (and loads a station) whenever the phone app opens. Its last station (`last_station_id`), band memory and hand-back only count while Android Auto is connected (`carConnected()`, `usedInCar`). Before 1.2.2, opening the app could overwrite the car's last station and even hand it to the phone (log, 25 Nov 08:00: "handBackToPhone: ABC Sports" with no drive).
- **App screen resync:** `MainActivity.onResume` sends the current/saved station to `NativeControls.onAppResume(name)`, which moves the dial (or, if already playing, updates the display) without re-tuning.
- `MainActivity` is `singleTask`, and `instance` is set again in `onResume`, so the player's callbacks always reach the visible screen (the old "stuck on Connecting…" bug).

### Android Auto controls
- One band button cycling AM → FM → DAB+/Internet → Normal (four-block icon until 1.2.4, now letters, see section 13; host shows icons only, plain white mono-tint vectors). Next/previous follow frequency order; double arrows jump groups (since 1.2.4 also when the car shows only its chosen stations: the categories they're in; before, thirds of the list).
- Stations are reported as live (`C.TIME_UNSET` duration, position 0, not seekable), so no progress counter.

### Outages
- **Phone dropout retry:** a station that was playing and then fails to reconnect is retried every 10 s for up to 2 min (`retryAfterDropout()`, log lines `DROPOUT …`), with "Signal lost — reconnecting…" on screen. A station that fails on first tuning still errors at once. The car player is not covered yet.

### Station Finder (`tools/station-finder.html`)
- A stand-alone page, not part of the app: search Radio Browser, test a stream, copy what the station editor needs. Opened as a local file in Chrome (GitHub shows the source, not the page). Linked from the README under "Finding a stream URL".

### Open ideas (not built)
- Backup stream per station (e.g. ABC Sport when the ABC Sport DAB relay is down).
- More `SongText` clean-ups: XLFM "Duplicate", 3PBS "NOW: … | pbsfm.org.au", 5WOW slogan.
- Google Play closed testing (needs an .aab and the existing signing key).

---

## 11. Category window (released in 1.2.3)

Seen with **Browse by category** ticked (Real frequency only off, the default for new installs) and **Band Lock off**. Everything is in `index.html`; Java and Android Auto are unchanged, and no station moved (still layout 8).

- **The dial window shows the station's category** instead of a dial: a short name in big letters, a caption for the states, and a row of dots for that category's stations (current one pink, overseas ones dimmed with AU only).
  - Short names (`SHORT_GROUP` / `groupLabel()`): SPORT, TALK, NSW/ACT, VIC, QLD, SA, WA, TAS, NT, AUSTRALIA, NZ, PACIFIC, SINGAPORE, S. AFRICA, UK, FRANCE, GERMANY, USA, INTERNET. A new group without an entry shows its name in capitals.
  - The caption is the part of the `STATION_GROUPS` name after " – " ("MUSIC & COMMUNITY" for the states). Sport and Talk show "GLOBAL" (since 1.2.7; they had no caption before), because overseas talk and sport stations sit in those two groups. Every other group shows "MUSIC": the country groups and Australia (national) are music. Keep it that way when adding stations.
  - Dragging along the dots tunes within the category the drag started in (`groupDialTo()`); the arrows and speakers move between categories as before.
- **Band Lock on** brings the real AM/FM/DAB+ dial or the Internet panel back. `setBandLock()` now redraws the window (`updateDial()`), which picks `'cat'` when unlocked.
- **The old app dial** (`#ruler`, 87.50–102.10 with its numbers) is kept in the page but always hidden. Its frequencies still key presets, the car's last station, user stations and the layout migrations, so don't remove them.
- **`showRealFreq`** is now a constant `true`; its old `!showRealFreq` branches are dead code.
- **Unticking Real frequency only** opens the radio straight in category mode: `keepLockForReload()` doesn't carry Band Lock over the Settings reload (`wh_keep_lock`) when Real frequency only has just been switched off. Other Settings changes still keep the lock as it was.
- **Settings:** the checkbox is now **Browse by category** (ticked = `realOnly` false), with the note "Sport, Talk, each state and country. The CATEGORY / BAND button switches to the real AM, FM and DAB+ dial. Untick to always use the real dial." The summary says "Categories" or "Real dial only". RESET TO DEFAULTS now sets categories.
- **New installs start in categories; existing users keep what they had.** `realOnly` used to mean "on unless switched off". Now, if it isn't stored yet, the page checks `isNewInstall` (no `radio_layout` marker in `localStorage` before this start-up): new installs get `false` (categories), anyone who has run the app before gets `true` (the real dial they're used to). Either way it's saved straight away (`_defaulted`), so `UserStations.java` (which still treats a missing value as `true`) sees the same. Backups without the key still restore as `true`.
- **Speaker hint:** each speaker has a small centre cap with a skip-back / skip-forward arrow (`.spk-cap`), always. New installs also get a soft green glow on both speakers (`.speaker.hint`) and a tip under the top row (`#speakerTip`, 7 s): "Tap a speaker to change category", or "...to jump along the band" with the real dial only. It shows until the first speaker tap or for the first three launches (`speaker_hint`), then never again. Existing users don't get it.
- **Category memory:** every tuned station is saved as its category's last station (`rememberGroup()` in `render()`, not on the first load; `localStorage` `group_last`, keyed by the full `STATION_GROUPS` name). With Band Lock off, the speakers land on it (`goToGroupStep()`): right = next category, left = previous one. A remembered station that has gone, been hidden, or is skipped by AU only falls back to the category's first allowed station, and a category with no station to land on is skipped (e.g. every Talk station hidden). The left speaker no longer goes back to the start of the current category first. Not used by Real frequency only or BAND (thirds of the band). Since 1.2.4 "Only my chosen stations" uses it too (categories of the chosen stations; thirds of the list only if they're all in one category). Android Auto keeps its own memory (`last_in_group_`, section 4).
- **Presets show real frequencies:** "Preset 1 saved: 2BRW (88.9 FM)", the preset buttons' tooltips and the website's lock-screen info use `realLabel()` ("873 AM", "88.9 FM", "DAB+ 9C", "Internet only") instead of the app dial number. Presets are still *saved* by the app dial number (`radio_presets`), which the layout migrations rely on.
- **More Android Auto logging (after a drive home where the full screen wouldn't open):** when Android Auto connects, the 25-line limit on "carUI update -> car" lines is reset (`resetCarLog()`), so a station left over from an earlier drive logs again. New lines: `carUI onGetChildren` (Android Auto asking for the station list, with the count) and `carUI onPlaybackResumption` (Android Auto asking what to resume). Logging only; nothing plays differently.
- **Speakers on BAND:** with the CATEGORY / BAND button on BAND, the speakers now jump in thirds of the band ("FM · 1/3"), the same as Real frequency only, and Band Lock stays on. Before, they switched back to categories.
- **Unchanged:** the speakers' group-name flash in the number box (2.5 s), Real frequency only behaviour, notification and Android Auto. (The 4x1 widget gained the song title: see the Home-screen widget section.)

---

## 12. Targeting Android 16 (API 36) for Google Play (after 1.2.3, not yet released)

Google Play requires new apps and updates to target API 36 (since 31 Aug 2026). `app/build.gradle` now has `compileSdk 36` and `targetSdk 36` (was 34); `minSdk` is still 26. Android 15 and 16 change two things for apps that target them, and both are handled in `MainActivity`:

- **Edge to edge (Android 15+):** the window is drawn behind the status bar, navigation bar and keyboard, and `statusBarColor` / `navigationBarColor` in `themes.xml` no longer apply there (Android 16 removed the opt-out). The WebView now sits in a `FrameLayout` (`buildEdgeToEdgeFrame()`) that pads it by the system bars, display cutout and keyboard (`WindowInsets`, only on Android 15+; older versions still lay the app out between the bars, so padding stays 0) and paints the gap `#120A1E`, the old bar colour. The manifest sets `windowSoftInputMode="adjustResize"` so the keyboard insets arrive. Don't put the WebView back as the content view on its own: the top of the radio would sit under the status bar and the bottom under the gesture bar.
- **Back (Android 13+ / 16):** with targetSdk 36, Android 16 no longer calls `onBackPressed()` or sends `KEYCODE_BACK`. Back now goes through `handleBack()`: an `OnBackInvokedCallback` on Android 13+ (the activity has `enableOnBackInvokedCallback="true"`, so 13-15 use it too), `onBackPressed()` on 8-12. Same order as before: close the Edit screen, else page back, else send the app to the background (`moveTaskToBack`, which is what Back did on the app's home screen since Android 12).
- **Unchanged:** playback, both services, Android Auto, widgets, notification, presets and saved data. On big screens (Chromebooks, tablets) Android 16 may ignore `screenOrientation="portrait"`; the page copes with any width.
- **Test after building:** the radio's top and bottom aren't under the status or gesture bar; the Edit screen's text boxes stay above the keyboard; Back closes the Edit screen, then sends the app to the background (playback keeps going); Android Auto, widgets and the notification as usual.

## 13. Changes for 1.2.4 (not yet released): car band icons, « » names, chosen-stations by category, Settings layout

- **Car band button icons** (`res/drawable/ic_band_mode_{normal,am,fm,dab}.xml`): the four small boxes (filled box = current band) are replaced by the band itself: a 2×2 grid for All (by category, like the phone's CATEGORY icon), then the letters **AM**, **FM**, **DAB**. Drawn as round-capped strokes in black with `android:tint="#FFFFFF"`, 24 dp, because the car shows icons only and tints them. Set in `RadioLibraryService` with `setIconResId`, unchanged. Needs a check in the car that the host draws them clearly.
- **Settings** is now four sections; every element ID and handler is the same, only the HTML moved:
  - **PHONE** (`secShow`): Browse by category (+ note), STATIONS radios `edShowR` with CHOOSE STATIONS FOR THE PHONE…, then SLEEP TIMER (`edSleep`). Summary: "Categories · All stations · Sleep off".
  - **ANDROID AUTO** (`secCar`, new): STATIONS radios `edCarR` ("Same stations as the phone", All stations, Only my chosen stations) with CHOOSE STATIONS FOR THE CAR…, then IN THE CAR: a short note on the band button icons (DAB+ and Internet share the car's DAB band; kept as one on purpose, fewer taps while driving), « », and no sleep timer. Summary `sumCar`. Holding next/previous is deliberately not mentioned.
  - **STATIONS** (`secStation`): Add or edit a station, then YOUR STATIONS (`edList`; summary `sumMine` moved here). The old `secMine` and `secSleep` sections are gone.
  - **BACKUP & RESET**: unchanged.
- The station picker (`edListBox`) and its message (`edShowMsg`) are shared: `placeShowUi(forCar)` moves them into `edPhoneSlot` or `edCarSlot` when a phone or car option is changed or a picker opens, closing a picker left open on the other side.
- **« » name where they land** (car): the second line shows the category ("Sport", "NSW (and ACT)"), the list section, or the band third ("FM · 2/3") for 5 s, then the song title again. `showNotice()` shares `bandNotice` and its timer with the band button's "FM band" (`showBandNotice()`, `restartNoticeTimer()`). Tested in the car 29 Nov 2026.
- **Chosen stations by category** (phone and car): with "Only my chosen stations", the speakers / « » now step through the categories that have chosen stations, skipping empty ones, each opening on the last station played in it; thirds of the list only if all chosen stations are in one category. Phone: `goToGroupStep()` (the page's `stations` are already cut down to the list, so empty categories skip themselves; `goToListSection()` is now only the one-category fallback). Car: `jumpListSection()` splits the list by category (`byGroup`, memory key = the group name), `jumpListThird()` as the fallback, named by the landed station's category. Band mode (AM/FM/DAB) is unchanged: thirds of the band, counting only chosen stations. Tested on the phone and in the car 29 Nov 2026.
- **Next/previous by category with chosen stations** (car, after 1.2.4, not yet released): on All with only the chosen stations showing, next/previous used to follow the list's sort (by frequency: AM, then FM...), which jumped between categories straight after a « » jump (log 7 Dec 2026: Talk -> 2EC (NSW) -> The Sound (NZ) -> 4BRZ (QLD)). Now `stepWithinList()` uses `categoryStepOrder()`: categories in dial order (same as « »), real frequency inside each (AM, FM, DAB, Internet, low to high / A to Z, whatever the list's sort), flowing into the next category at the end, and naming the category (`showNotice`) when it crosses into a new one. Only when the list's stations span more than one category; otherwise the list's own order as before. The car's browse list order is unchanged, and AM/FM/DAB band mode still steps by real frequency.

## 14. Changes for 1.2.6 (not yet released): continents, country list

- **Continent categories** (see list item 10 above): Asia, Africa, Europe, Americas in `STATION_GROUPS` (index.html) and `StationLibrary.GROUPS`; `SHORT_GROUP` labels ASIA, AFRICA, EUROPE, AMERICAS. No station keys moved, no migration.
- **Country list in the add/edit form** (`REGIONS`): Australia, the states and New Zealand first, then "Other / not shown" (saved as an empty code), then every country A to Z. Names come from the phone (`Intl.DisplayNames`), codes from `WORLD_CODES`; GB is stored as "UK" to match the existing stations. The box is labelled COUNTRY / STATE (summary "MORE: COUNTRY / STATE").
- For continent categories (`CONTINENTS`: Pacific, Asia, Africa, Europe, Americas) the country box is always shown, opened automatically and starts on Other, so the right country gets picked (previously Asia filled in SG silently, e.g. Chilli Radio, which is Thai). Australian categories, Australia (national) and New Zealand still fill it in (`REGION_FOR_GROUP`); Internet only starts on Australia as before.
- Each continent category only offers its own countries (`CONTINENT_CODES`, Other first, using the same hide-the-options approach as NSW/ACT); Internet only offers the whole list. Saudi Arabia is stored as KSA because SA is South Australia (and would count as Australian for AU ONLY).
- The code shows on the display after the band ("STREAM · TH"). Existing stations keep their code until edited.
- **.pls / .m3u playlist links** (`PlaylistResolver.java`, bridge `resolvePlaylist`): many station sites give a playlist file instead of the stream, which the players can't open. When such a link is tested or saved in Settings, the app downloads it once (6 s timeout, 64 KB max), takes the first `FileN=` (.pls) or first http line (.m3u), puts that address in the box and saves it, with a note "That was a playlist link...". HLS (.m3u8, or an .m3u containing #EXT-X-) is left alone. Only in the app (not in a desktop browser preview). Logged as "playlist: ... -> ...".

## 15. Changes for 1.2.7 (not yet released): Internet only category removed

- The **Internet only** group (101.3 to the end) is gone from `STATION_GROUPS`, `StationLibrary.GROUPS`, `SHORT_GROUP` and `ASK_COUNTRY`. Its stations went to where they come from: the US ones (Aircheck Radio, Alt Boss Gold, Casey Kasem Classic AT40, Radio Free Phoenix) kept their keys and are now the end of **Americas**; Powerzone and The Fresh Mix → Australia (national) 99.16/99.17; Retro Hit Radio → New Zealand 99.68; Retro Stream and Station X → NSW 93.34/93.36. Their `real` stays "Internet only" (the readout still shows the stream panel).
- **Presets:** `migratePresets` layout 10 (`L9_TO_L10`, exact two-decimal match). The default preset 2 is now 99.17 (The Fresh Mix) instead of 102.1.
- **Edits and hidden stations:** `LEGACY_KEY_NAMES` (page and `UserStations.java`) has the five old keys, so `rekeySavedEdits` follows them by name. A built-in the listener had moved *within* the old block loses that move (it would otherwise stay in Americas).
- **Listeners' own stations at 101.3+:** on the first load after the update (`radio_layout` < 10, read in `mergeUserStations` before `migratePresets` saves 10) each one moves to the category of its country (`homeGroupFor`: AU states → their state, NZ → New Zealand, a continent's country → that continent via `CONTINENT_CODES`, US and the rest of the Americas stay, AU / Other / blank → Australia national), at a free spot via `freeSlot`. Presets follow through the usual `remap`. The car picks the new spots up when the phone saves them, so a tester should open the app on the phone once after updating.
- `CONTINENT_CODES` moved into the first script (needed by `mergeUserStations`) and is passed to the edit screen through `window.__wh`.
- **Car:** `layout9FreqFor` / `LAYOUT8_TO_LAYOUT9` in `StationLibrary`; `migrateSavedStation` now stops at layout 9. The yellow logo colour for Internet only is spare.
- Tested in headless Chrome with layout-9 data: presets 102.1/101.6/102.0 moved to 99.17/99.16/93.36, an NSW own station at 101.35 → NSW, a JP one → Asia, a blank-country one → Australia (national), a US one stayed; hidden Retro Hit Radio and an edited Station X followed; a second load changes nothing. Java and page station lists compared equal (165 stations).
- **Sport and Talk captions:** the category window now shows "GLOBAL" under SPORT and TALK (`groupLabel`), instead of nothing.
- **StreamTheWorld links (1.2.8, 14 Dec 2026):** 40 built-in stations pointed at one StreamTheWorld server (e.g. `https://23153.live.streamtheworld.com/2GB.mp3`), which breaks when StreamTheWorld moves the stream: 2GB had stopped. They now use `https://playerservices.streamtheworld.com/api/livestream-redirect/<mount>`, which always sends the player to a live server (all 40 checked that day; `FM702AAC_SC` → `FM702AAC.aac`, `4SFM_SC` → `4SFM.mp3`, 2GB → `2GBAAC.aac`). `steadyStreamUrl()` in the page does the same to listeners' own stations and edited links on every load (saved, so the car gets them) and to links typed into the editor. Only `*.live.streamtheworld.com` links are touched; ABC Sports and other hosts are left alone.
- **Ten listener stations made built-in (1.2.8, 14 Dec 2026)**, from Matt's backup, at the same dial spots they had on his phone so presets stay put: ABC Sports DAB 87.85 (link left exactly as it was), Triple M NRL 88.35, 6PR 88.86, FIVEAA 88.95, Triple M SYD 92.65, Gold 60 and 70s 97.35, Coast Auckland 99.67, Easy Rock Manila 99.92 (spelling fixed from his "Manilla"; his saved logo needs reattaching), Lite FM Penang 99.95, Chilli Radio 99.97. Names kept as he had them, because custom logos are saved by name. A listener's own copy with the same link is dropped by the usual check in `mergeUserStations` (links compared without http/https), so nothing doubles up. FIVEAA's country fixed to SA and Easy Rock's to PH; 6PR, FIVEAA, Coast Auckland and Easy Rock now use https.
- **Album art (14 Dec 2026):** on Coast and Chilli the cover rarely showed: a show name could pull in a random cover, and the real song's cover then didn't come. `fetchAlbumArt` now: takes up to 5 iTunes results and uses one only if its artist matches what the station sent (or, with no artist, its song name), so adverts and show names get the music note instead of a wrong cover; tidies titles first ("(Live)", "[Remastered]", "feat. …", "from 1973"); tries artist and song the other way round if the first search finds nothing; ignores a slow answer once a newer song has started its own lookup. Each lookup writes `art: found / none / failed for …` to the diagnostic log through the new `AndroidBridge.diag()` (MainActivity), so the next log shows whether iTunes is answering at all.
- **Album art, part 2 (14 Dec 2026):** Matt's log showed every lookup as `art: failed … (Failed to fetch)`. The page runs from `file:///android_asset/`, and the WebView refuses its fetch() to itunes.apple.com (cross-origin), so covers almost never showed. The search now goes through the Android side: `AndroidBridge.artSearch(id, term)` → new `ArtLookup.java` (HttpURLConnection, 6 s timeouts, off the main thread) → answer back via `window.__artResult(id, json, error)`. In a plain browser the page still uses fetch(). The cover image itself loads normally in an <img>.
- **Album art in Android Auto (14 Dec 2026):** when a song's cover is found, the car's Now Playing shows it in place of the station logo; the top line (real frequency · name · state) and the song on the second line are unchanged, and adverts, show names and stations without song titles keep the logo. `RadioLibraryService.showPendingSong()` asks `ArtLookup.findCover()` (same matching as the page: 5 results, artist must match, titles tidied, swapped retry; then downloads the 300x300 JPEG) and sends text and cover to the car together, waiting up to 5 s (`COVER_WAIT_MS`) so it's one redraw; a cover that arrives later is swapped in. `getMediaMetadata()` sets `artworkData` (artworkUri cleared) only while that song shows. `carArtSeq` stops a slow cover landing on a newer song or station. The last 30 covers (and misses) are cached, so repeats cost no data. Log lines: `carUI art: found / none / failed for …`, `carUI song: … (with cover)`.
- **Big now-playing view (phone only, 14 Dec 2026):** tapping the small album cover opens `#npBig`, a full-screen view like Chili Radio's: real frequency · station name at the top, a large picture, song title and artist, ‹ play ›, and "tap the picture to go back". The picture is the song's cover; without one, the station's picture as Android Auto shows it (new `AndroidBridge.getStationArt(name)` in MainActivity reads `StationArtworkProvider.uriFor()` and returns a data: URL: your logo, the app's, a website logo or the drawn tile), else the user logo, else a name card. The arrows use `bindHoldTune` (tap = next station, hold = scan) and play clicks the main play button. It follows the main screen through MutationObservers plus a 1 s tick while open. Closes on tapping the picture, Escape, or Android Back (`handleBack` checks `window.__whBigOpen` after the editor). Android Auto unchanged.
- **Cover matching ignores apostrophes (14 Dec 2026):** "Sniff N the tears" didn't match Apple's "Sniff 'n' the Tears" (log: `art: none`). `artNorm` (page) and `ArtLookup.norm` (car) now drop apostrophes, so these and "Guns N Roses" / "Guns N' Roses" match.
- **BBC song titles (14 Dec 2026):** BBC HLS streams carry no titles. New `BroadcasterNowPlaying.java` polls the BBC's own now-playing service (`rms.api.bbc.co.uk/v2/services/<service>/segments/latest`, the one BBC Sounds uses) every 30 s while a BBC station plays, and only passes on music segments marked `now_playing`. The service ID comes from the stream address (`/bbc_radio_two.m3u8` → `bbc_radio_two`). Wired into both players: phone (`PlaybackService` → `streamTitleChanged`) and car (`RadioLibraryService` → `onStreamSong`), so titles, album art, notification and Android Auto all work as for any stream title. `kick()` on station change looks after 2 s. Failures log once per station: `phone/carUI now playing (bbc_radio_two) failed: …`. Not testable from the dev machine (BBC address blocked there): first real test is on the phone. triple j / Double J not added (Matt's choice).
- **Status-page titles on the Android side (14 Dec 2026):** `BroadcasterNowPlaying` now also reads the station server's own status page for stations whose stream sends no titles: AzuraCast (`/api/nowplaying/<station>`, from `/listen/<station>/` addresses), Icecast (`/status-json.xsl`, the source whose `listenurl` matches the mount, else the only one) and Shoutcast v2 (`/stats?json=1`). Text goes through `SongText.fromIcy` (station name and junk filtered) then to the usual place, so Android Auto now gets these titles too (before, only the page polled them, via corsproxy, and only the phone screen showed them), covers work, and they're logged as `song:` / `carUI song:`. Skips HLS (.m3u8) and StreamTheWorld addresses, and any station once its stream sends a title itself (`noteStreamTitle()` from both `onMetadata`s). The kind that works is remembered per station (`now playing: using icecast status for X` in the log); a server with none is left for 10 min. The page's own polling is unchanged and stops itself once native titles arrive.
- **Status titles, first test (14 Dec 2026):** Gold FM Fiji found its Icecast status page straight away. Easy Rock Manila got nothing in 22 s because the first look (2 s after choosing the station) came before it was playing, and the next was 30 s later. Now, while a station is still tuning in, it looks again every 3 s. New log lines: `now playing: no status page for X` and `now playing: <kind> status has no song for X ("…")`.
- **Status titles, second test (14 Dec 2026):** Gold FM Fiji's Icecast page lists the stream but with no song title (`icecast status has no song`), so it can't get titles. 2RDJ showed `no status page`, but its mount has a space (`/radio%202rdj`) and the match compared the encoded path with the server's plain `/radio 2rdj`; mounts are now decoded and compared ignoring case. A slow server could start a second look while the first was still timing out (2RDJ was logged twice); now one look at a time per station.
- **Status titles, third test (14 Dec 2026):** status pages found but with no song filled in: Gold FM Fiji, Main FM (Icecast), Southern FM, 2SSR (Shoutcast). No status page: 2RDJ, Magic 828, LM Radio, and Easy Rock Manila (its AzuraCast now-playing API didn't answer). So the reader works, but most of these community stations simply don't publish the song. The "no status page" log line now says why each kind failed (e.g. `azura: HTTP 403, icecast: HTTP 404`).
- **Old Shoutcast (14 Dec 2026):** Magic 828 logged `no status page (icecast: HTTP 404, shoutcast: HTTP 404)`: likely an old Shoutcast v1 server. Added a fourth kind, `shoutcast1`: `/7.html` ("listeners,status,peak,max,unique,bitrate,song"), asked as a browser (v1 sends the audio itself to anything else) and refused unless the reply is text, read capped at 16 KB.
- **Status titles, fourth/fifth tests (14 Dec 2026):** working through Shoutcast v2 status: H FM Armadale (song + cover shown), 2TVR, Star FM St Helens. Easy Rock Manila played 8 minutes with no log line at all: it had been marked "none" a few minutes earlier, and the 10-minute retries were silent (only the first look logged). Now every failed look is logged with its reasons. AzuraCast now also tries `/api/nowplaying_static/<station>.json` when `/api/nowplaying/<station>` fails.
- **Easy Rock Manila / Magic 828 (14 Dec 2026):** the AzuraCast feed now answers for Easy Rock, but reports the station offline (the song text is "Station Offline"; the stream is evidently relayed from elsewhere), so there's no song to show. `is_online:false` and the text "Station Offline" are now ignored instead of shown as a song. Magic 828: no status page of any kind (Icecast, Shoutcast v2 and v1 all 404), so no titles possible.
- **'"Song" by Artist' titles (14 Dec 2026):** KFAI (and WFMU) send titles as `"Family Is Forever" by The Festive Memes` (WFMU adds ` on <show> on WFMU`). The cover search (page `fetchAlbumArt` and car `ArtLookup.findCover`, pattern `QUOTED_BY`) now splits these into artist and song before searching. Also confirmed in the same log: BBC Radio 2 titles work (The Detroit Spinners, M People, with covers); FIP's Icecast server refuses status pages (HTTP 403); KBRW has an Icecast page with no song.
- **Chilli Radio renamed Chili Classics (14 Dec 2026)**: the station is Chili Radio (Thailand) and this link is its Chili Classics channel (70s, 80s and more). Saved names "Chilli Radio" and "Chili Radio" both map to it. Page: `RENAMED_STATIONS` / `followRenames()` (runs before `rekeySavedEdits`) moves things saved under the old name: `userData.names`, an edit that set the old name, station lists, `group_last`, and on the phone the user logo (`renameUserLogo`) and band memory (`renameBandStation`). Car: `UserStations` treats a saved name of "Chilli Radio" or "Chili Radio" as "Chili Classics" until the phone has rewritten it. Tested with a saved edit, a list entry and category memory under the old name: all followed. To rename another built-in later, add it to both places.
- **Album art: more results and a song-only search (14 Dec 2026).** "Double - The Captain of Her Heart" on Chili gave `art: none`: with a common-word artist the 5 iTunes results were other songs. Now 25 results are checked (page and car), and if artist+song and song+artist both miss, the song alone is searched, still requiring the artist to match.
- **Screen stays on in the big view while charging (14 Dec 2026).** The page calls `AndroidBridge.setBigView(true/false)` when `#npBig` opens/closes. MainActivity sets `FLAG_KEEP_SCREEN_ON` only while the view is open, the radio is playing (`setAudioPlaying` from PlaybackService's onNativePlaying/onNativePaused/onNativeError; `is_playing` pref on resume), Android Auto is not connected, and the phone is plugged in (read from the sticky `ACTION_BATTERY_CHANGED` on resume, then set straight from `ACTION_POWER_CONNECTED/DISCONNECTED` while the app is showing: the sticky status can still say plugged in just after unplugging, which kept the screen on in the first version). Log line: `big view keep screen on=...`. Unplugging, pausing, a stream error, connecting Android Auto or closing the view lets the screen time out normally again.
- **Station's own covers: Chili Classics (14 Dec 2026).** Chili's web player (chiliradio.app) reads an AzuraCast feed, `https://dj.chiliradio.app/api/nowplaying/chili_radio_x` (station "Chili Radio", id 19), with a cover per song, including sleeves iTunes lacks (e.g. Windjammer - Tossing & Turning, 89 remix). `ArtLookup.FEEDS` maps a stream address to its feed; `stationCover()` looks for our song (title, then artist) in now_playing, the last 5 of song_history (the stream runs ~20 s behind) and playing_next, skipping AzuraCast's `generic_song` placeholder. Used first on the phone (`AndroidBridge.stationArt` → `__artResult`, log `art: station cover for ...`) and in the car (`findCover(streamUrl, ...)`, log `carUI art: station cover for ...`); iTunes is the fallback. To add another station with its own feed, add a line to FEEDS.
- **Backup covers: Deezer, then MusicBrainz (14 Dec 2026).** Order: station's own feed → iTunes (3 searches) → `ArtLookup.backupCover()` → station logo. Backups need an artist, and both artist (`artistOk`) and song (`sameSong`) must match.
  - Deezer: `api.deezer.com/search` with `artist:"A" track:"T"`, then plain `A T`; `album.cover_big`. No key. Has Double - The Captain of Her Heart; lacks Windjammer.
  - MusicBrainz: `musicbrainz.org/ws/2/recording` (UA `RadioWavehopper/1.3 ( github url )`, at most one request a second via `musicBrainzTurn`), then Cover Art Archive `release-group/<id>/front-500`, HEAD-checked, up to 6 release groups. Found Windjammer - Tossing and Turning (2nd group had a cover).
  - Phone: `AndroidBridge.backupArt` → `__artResult`, log `art: backup cover for ...`; native log `art backup: Deezer/MusicBrainz found/none/failed`. Car: `findCover` calls it after iTunes.
- **Artist names run together (14 Dec 2026).** The Fresh Mix sends "Hoodoogurus" for Hoodoo Gurus, so no cover matched. `artistOk` (page and ArtLookup) now also treats two names as the same when they're equal with spaces removed.
- **Initials and odd artist credits (14 Dec 2026).** The Fresh Mix sent "1996 Manchester United FC FA Cup Squad"; Deezer has "The 1996 Manchester United F.A. Cup Squad". `artistOk`'s word check now joins single letters ("f a" = "fa", "r e m" = "rem"), so every word of Deezer's name is in ours. Deezer also gets a third search, the full song title alone with brackets (`limit=25`), which is what finds this one; the backup is passed the title as sent, not the cleaned one.
- **Big view: swipe down to go back (15 Dec 2026).** Replaces tapping the picture (Matt: swiping down is what he does by instinct). Pointer events on `#npBig` (`touch-action:none`), ignored on `#npBigControls` so the arrows' hold-to-scan still works. The view follows the finger down and fades; let go past ~18% of the screen (max 140 px) or flick (>0.5 px/ms after 40 px) and it slides away and closes, otherwise it springs back. Sideways moves are ignored. Back button and Escape still close it. Hint now says SWIPE DOWN TO GO BACK.
- **Idea for later: hand back to the phone when the car can't play (16 Dec 2026).** Wireless Android Auto can stay "connected" for minutes after leaving the car. A station picked on the phone then goes to the car's player, which Android won't let start (the car already gave up the sound), so nothing plays: log 16 Dec 12:16-12:19, `fromPhone: play ...` then `playWhenReady true` → `false` within a second, after `suppression 1` at 12:16:57. Fix idea: if the car player can't start within ~2 s of `playFromPhone`, play on the phone instead (`handBackToPhone`). Also log the playWhenReady change reason. Matt chose to publish 1.4.0 to closed testing first; do this as its own release with real drives.
- **talkSPORT 2 moved 88.0 → 87.88 (18 Dec 2026, page layout 11, car KEY_LAYOUT 10).** Categories follow dial keys, so Sport's DAB stations showed BBC Radio 5 Sports Extra (12B) before talkSPORT 2 (11A). A new key (not a swap) so no key is reused. Followed by: `LEGACY_KEY_NAMES['88.00']` (page and UserStations) for edits/hidden saved under the old key; phone presets (`migratePresets`, from < 11); car last station (`layout10FreqFor`, and the layout-9 map now only runs for layout < 9). Lists, group memory, band memory, logos and `last_station_title` go by name, so nothing to do there.
- **A stray "play" started a different station at home (18 Dec 2026).** Log 18 Dec 21:29/21:35: away from the car, a Bluetooth/lock-screen "play" reached the Android Auto player (`carUI onPlaybackResumption: controller=com.billybobs.radiotuner`), which resumed its own last station (Station X) because the phone's newer pick (talkSPORT 2) wasn't in the car list. Music played while the app's screen still showed talkSPORT 2 - two players, screen showing the wrong one.
  - `resumeItems()` (onPlaybackResumption, onCreate restore, loadStationIfEmpty): resumes the station you last picked; a phone pick not in the car list is slotted into the car playlist at its dial place (as playFromPhone does). Log `carUI start station: phone's last (newer, not in car list, played anyway)`.
  - Hand-off: when the AA player starts playing and 3 s later there's still no car (`carConnected()` false), it pauses and `PlaybackService.takeOverFromCarPlayer(name)` plays that station on the phone player (log `carUI hand-off: no car, X moved to the phone player`). If the phone player isn't running it carries on (no pause), so no loop.
  - Reverse case, same evening 20:41: in the car, "play" reached the phone's player a moment before `carConnected()` turned true, so talkSPORT 2 played from the phone player while Android Auto's player sat on Station X (not playing) and AA showed only the station list. Now when `carConnected()` flips to true, `PlaybackService.moveToCarIfPlaying()` moves a playing phone station to the car player (via the usual ACTION_PLAY_STATION → playFromPhone path). Log `phone: car connected while playing X, moving it to the car`.
- **Leaving the car: the app's screen shows the car's station (19 Dec 2026, after 1.4.1 test).** Log 19 Dec 14:49/14:50: Matt unplugged Android Auto on purpose, then pressed play on the phone; the page still showed its pre-drive station (talkSPORT / SEN 1116), so that played instead of the car's (SEN 1170 / Sports Nation WLG NZ). Android Auto stays bound, so `onDisconnected` doesn't fire and the hand-back only happened lazily on that play press. Now `carConnected()` turning true starts `leftCarCheck` (every 3 s); once the car is gone it calls `handBackToPhone()`, which also tells the page `NativeControls.onAppResume(name)` so the dial moves to the car's station (not playing).
- **GitHub build to Play internal testing (19 Dec 2026).** `.github/workflows/play-internal.yml`, run by hand (Actions → "Play internal testing" → Run workflow, optional release notes box). Builds `:app:bundleRelease` with Gradle 9.6.0 (no gradlew in the repo), JDK 21, SDK 36, signs it with the `ci` signing config in `app/build.gradle` (only active when `KEYSTORE_FILE` is set, so Android Studio's own signing is unchanged), uploads to the internal track with r0adkll/upload-google-play. Secrets: KEYSTORE_BASE64, KEYSTORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD, PLAY_SERVICE_ACCOUNT_JSON (service account with "Release apps to testing tracks" only). Bump versionCode and push before running. Always pull on the Chromebook before working.

- **Getting into the car: Android Auto showed the station but didn't play (20 Dec 2026, 1.4.3).** Log 20 Dec 14:03: the phone was playing SEN 1116 when Android Auto connected. Android Auto took the sound at once (`playWhenReady=false reason=2`, audio focus loss), and `carConnected()` only turned true at 14:05:00, when Matt cycled modes and pressed play, so `moveToCarIfPlaying()` found the phone already paused and did nothing. Same again at 14:26. Now: the phone player notes when it's paused by losing the sound (`focusLostAt`), and `moveToCarIfPlaying()` treats a pause like that in the last 20 s as still playing; and `onGetLibraryRoot` from Android Auto starts `watchForCarStarting()`, which checks `carConnected()` at 0.5, 2.5, 5, 9 and 15 s so the switch is noticed straight away. Log `phone: car connected while playing X (paused by the car connecting), moving it to the car`. A phone call or another app taking the sound doesn't trigger it unless Android Auto connects within those 20 s.
- **1.4.3 car test, and a "play" that did nothing at home (20 Dec 2026, 1.4.4).** 16:12: the 1.4.3 fix worked - phone playing SEN 1116, Android Auto connected and paused it, 2 s later `phone: car connected while playing SEN 1116 (paused by the car connecting), moving it to the car`, playing in the car at 16:12:17. Then at home: Android Auto disconnected 16:34:20, Android had closed the app at 16:26, and a "play" at 16:35:48 still went to the car player (`carUI fromPhone: resume`) and nothing played; `carConnected=false` only at 16:36:35; Matt restarted it. Now after `playFromPhone`/`resumeFromPhone`, `checkCarStarts()` looks 5 s later: if the car player isn't playing or buffering (and wasn't paused on purpose), it pauses it and `PlaybackService.playOnPhoneOnly(name)` plays the station on the phone, with the phone's buttons kept on the phone for 30 s (`phoneOnlyUntil`) so it doesn't bounce back. Log `carUI car player didn't start X (car gone?), playing it on the phone instead`. This is also the 16 Dec "hand back when the car can't play" idea.
- **Added stations kept in dial order when the gap is full (22 Dec 2026, 1.4.5).** Keep Laughing Forever Radio (Internet only, NZ) belongs after Coast Auckland (99.67, FM) and before Retro Hit Radio (99.68), with no free hundredth between, so the nearest-free-spot rule picked 99.66 (ties go to the lower spot): an Internet station before an FM one. Now `slotOrderCost()` (global, used by the editor's `autoSlot` and the loader's `freeSlot`) scores each free spot: 1000 for every station of another kind (AM/FM/DAB/Internet) it would be on the wrong side of, 1 for one of its own kind; the lowest score wins, then the nearest. And on load, a hand-added station whose spot scores 1000 or more is moved to a better one if there is one (presets follow via `remap`; lists and the car go by name). Keep Laughing moves to 99.69, after Retro Hit (only the alphabetical order of the two Internet stations is off). The manual "choose spot" control is hidden in the editor, so there's no hand-picked spot to override.
- **Retro Hit Radio moved 99.68 → 99.69 (22 Dec 2026, 1.4.6, page layout 12, car KEY_LAYOUT 11).** After 1.4.5, Keep Laughing Forever Radio (Matt's own, Internet only, NZ) sat on 99.69 after Retro Hit, because Coast Auckland (99.67) and Retro Hit (99.68) left no gap; Matt wanted A-Z (K before R). Retro Hit's key moved up one, so on load the listener's station on 99.69 clashes and `freeSlot` puts it on 99.68. Presets: done inside `mergeUserStations`' preset pass (`builtinMoves`, only for layout 10/11), together with the user-station `remap`, so each preset moves once (Retro Hit's 99.68 → 99.69; Keep Laughing's 99.69 → 99.68); `L9_TO_L10` now sends old 101.80 straight to 99.69; `migratePresets` marks layout 12. Edits/hidden saved under 99.68: `LEGACY_KEY_NAMES['99.68']` (page and UserStations). Car last station: `layout11FreqFor` ("99.68=99.69"), and the layout-10 map now only runs for layout < 10.
- **Built-ins spread out where there was no gap (22 Dec 2026, 1.4.7, page layout 13, car KEY_LAYOUT 12).** A check of all built-ins for neighbours on consecutive hundredths (same category) found two: Talk's 4BC 88.85 / 6PR 88.86 / 2CC 88.87 (no spot for an AM station between 882 and 1206), and Australia (national)'s Yacht Rock 99.15 / Powerzone 99.16 / The Fresh Mix 99.17, which also weren't in A-Z (orderKey) order. Now 4BC 88.82, 6PR 88.84 (2CC stays 88.87); Powerzone 99.14, The Fresh Mix 99.16, Yacht Rock 99.18 ("the fresh mix" sorts under T). Two keys are reused (99.16, and the swap), which is safe because every saved edit/hidden entry already has `userData.names`, so no LEGACY_KEY_NAMES entries were added. Presets: `LAYOUT13_MOVES` in `mergeUserStations`' single preset pass (layout 10-12; with the Retro Hit move for 10/11); `L9_TO_L10` goes straight to today's spots; default preset 2 is now 99.16 (The Fresh Mix). Car: `layout12FreqFor`, each step looked up once. Re-running the check: no tight neighbours left except at category starts (Retro Hit 99.69 / NC 1'ere 99.70 is fine).
- **Bug in 1.4.7: two "Powerzone"s, no Fresh Mix (22 Dec 2026, fixed in 1.4.8).** Matt's screenshot: NET showed two lit dots, both Powerzone (ACT); log 19:13-19:22 never played The Fresh Mix, every "Powerzone" played Powerzone's link. Cause: 1.4.7 put The Fresh Mix on Powerzone's old key 99.16. `rekeySavedEdits` moved entries one at a time and wrote `userData.names` as it went: an entry for The Fresh Mix on 99.17 handled first moved to 99.16 and overwrote `names['99.16']` with "The Fresh Mix" (its own edit was dropped, as 99.16 already had one), so Powerzone's edit (name, link, cc ACT) then looked like it belonged there and stayed on The Fresh Mix. So the note under 1.4.7 that reusing keys was safe was wrong. Now `rekeySavedEdits` first works out where every entry belongs (entries still on their own station first), then rebuilds hidden/edited/names in one go. A repair step moves an edit that sets exactly another built-in's original name and link to that station (Matt's Powerzone edit goes back to 99.14). The Fresh Mix comes back with its own details; an edit Matt had made to it was lost in 1.4.7. Tested in node: the swap with both edits, the broken state, and a hidden Fresh Mix. Rule from now on: don't reuse a key in the same update unless the rekeying handles it (it now does).
- **Undoing a removal made because of the 1.4.7 bug (22 Dec 2026, 1.4.9, page layout 14).** Matt removed one of the two "Powerzone"s under 1.4.7, which hid either Powerzone (99.14) or The Fresh Mix (99.16, and dropped the Powerzone edit sitting on it). The editor has no per-station undo (only Reset to defaults), so `rekeySavedEdits` un-hides Powerzone and The Fresh Mix once, only when `radio_layout` is '13' (phones that ran 1.4.7); `migratePresets` now marks layout 14. Tested both cases in node. If he removed the copy on 99.16, his Powerzone edit (cc ACT) went with it and has to be made again.
- **Song titles for Hutt Radio from iHeartRadio (23 Dec 2026, 1.4.10).** Hutt Radio (Matt's own station, Triton NZME_209) sends no titles, and Triton's now-playing service (np.tritondigital.com, mount NZME_209AAC) returns an empty list. Its own site's player only shows the tagline. But the station is on iHeartRadio (iheart.com/live/hutt-radio-9000), and `https://api.iheart.com/api/v3/live-meta/stream/9000/currentTrackMeta` gives artist, title, album, cover and start/end times (checked: Go West - Faithful). `BroadcasterNowPlaying` now has an `IHEART` table (stream address part -> iHeart id, `nzme_209` -> 9000) polled like the BBC/status pages, every 30 s, phone and car; a song whose endTime is more than a minute past is ignored (talk, news). Other iHeart NZ stations on Triton can be added to the table the same way.
- **Radio Hauraki added to the iHeart table (23 Dec 2026, 1.4.11).** `nzme_04` -> iHeart 6191 (iheart.com/live/radio-hauraki-6191; there's also 6374 Radio Hauraki Auckland). Not checked with a song: at 7 am Sydney (Hauraki Breakfast, talk) both ids returned nothing. Hauraki's stream sends titles some of the time (Dec logs), so the iHeart look-up now also stops once the stream sends one (`streamHasTitles`), the same as the status pages, so the two can't fight. If the songs shown don't match what's on air, try 6374.
- **City Park Radio song titles from its website (23 Dec 2026, 1.4.12).** Its Triton stream (7LTN) sends none and Triton's now-playing list is empty, but cityparkradio.com (WordPress, Radio Relativity CBAA theme) shows current / recently played / up next. Found with the built-in browser's network list (the cloud browser and WebFetch get a Cloudflare check): `https://www.cityparkradio.com/wp-json/metaradio/v1/stationnow/?station=1`, JSON with `recent[0]` = the song on air (title, artist, album, `time` in station local time, `duration` s, iTunes artwork). `BroadcasterNowPlaying` has a `METARADIO` table (stream part `7ltnaac` -> feed), polled every 30 s like iHeart; a song past start + length + 2 min is ignored; stops if the stream sends titles. Sent with a browser-style User-Agent ("Mozilla/5.0 (Linux; Android) RadioWavehopper"). Not proven that Cloudflare lets the phone's request through: the first look logs `now playing (metaradio www.cityparkradio.com) failed: ... HTTP 403` if not. Other CBAA-theme community stations likely have the same feed.
- **Huon & Kingston FM: same metaradio feed (23 Dec 2026, 1.4.13).** huonfm.com runs the same Radio Relativity CBAA theme; feed `https://www.huonfm.com/wp-json/metaradio/v1/stationnow/?station=1`, its stream listed there is our `stream3.rcast.net/72445`. At 7:33 am both `now` and `recent` were empty (Good Morning Country, a syndicated show with no song log), so songs only show in the station's own programmes. The feed also has a `now` field (City Park Radio: the same song as `recent[0]`); `metaradioNow` now uses `now`, and only falls back to `recent[0]` if the feed has no `now` field at all (null `now` = nothing on air, so no old song is shown).
- **2BLU Katoomba (Radio Blue Mountains): metaradio feed too (23 Dec 2026, 1.4.14).** rbm.org.au uses the same CBAA theme; `https://www.rbm.org.au/wp-json/metaradio/v1/stationnow/?station=1` lists our Triton stream (2BLU.mp3, 2BLUAAC.aac) and at 7:40 am had `now` = MokkaMusic - Christmas Evening, during Breakfast with Patrick Leonard, with the last songs in `recent`. Triton's own now-playing list for 2BLU is empty and the stream sends no titles. Checked the same day with no usable source: Hobart FM (Everestcast /json/stream/8032 says nowplaying ""), Tasman FM (Zeno metadata SSE, streamTitle ""), 2BRW (iHeart 9787 answers 204; its stream sends show names, which stops the iHeart look-up anyway).
- **Valley FM (Canberra) added to the metaradio table (23 Dec 2026, 1.4.15).** `https://www.valleyfm.com/wp-json/metaradio/v1/stationnow/?station=1` lists our stream (1VFMAAC.aac, also 1VFM.mp3); at 7:45 am `now` was null and `recent` empty during Mike in the Morning, so songs show only when the programme logs them. Not yet seen with a song.
- **Alive 90.5 added to the metaradio table (23 Dec 2026, 1.4.16).** `https://www.alive905.com.au/wp-json/metaradio/v1/stationnow/?station=1` (stream 2CCRAAC listed; ours is 2CCR.mp3, same Triton station); at 7:46 am `now` = Missy Higgins - Dancing Dirt Into The Snow, with Mick Thomas and Gasolina before it.
- **Community stations checked in one go (23 Dec 2026, 1.4.17).** Listed the Australian built-ins with no song in any log, then tried `/wp-json/metaradio/v1/stationnow/?station=1` on each station's website in the built-in browser. Feed found and its stream matches ours, so added: 2RRR Ryde (2rrr.org.au), Highland FM (highlandfm.org.au), 3MDR (3mdr.com), Plenty Valley FM (pvfm.org.au), Casey Radio (caseyradio.com.au). No feed: Coast FM Gosford (coastfm.org.au, no route), 2EAR (2earfm.au), 101FM Logan, Crow FM, 2BBB (404); Great Lakes FM (REST API locked, 401). Not a community station: XLFM. Not checked yet (site not found or nav failed): Inner FM, Noosa FM, Radio Fremantle, Pulse Geelong, Sunbury, 3MGB, 3HHH (Horsham), Goldie, Bridge FM (997fm.com.au is Wix, no feed), 5PBA, 5KIX, VCA, Curtin, Bunbury, Yass, RAM FM, 2SEA, 2MIA. Overseas, asked by Matt: LM Radio (site has no feed; directories show songs, so the stream probably sends them); Magic 828 (no status page; one song seen right after it played, unclear which station); FIP (Radio France's api.radiofrance.fr/livemeta/pull/7 answered but its steps were a day old, and radiofrance.fr is a site the browser asks about every load) - none added.
- **Rest of the community stations checked (23 Dec 2026, 1.4.18).** Found the websites by search, then tried the metaradio feed. Added: 3MGB Mallacoota (3mgb.org.au), Noosa FM (noosafm.org), Radio Fremantle (radiofremantle.com.au), PBA FM (pbafm.org.au), Curtin FM (curtinfm.com.au, had songs), Inner FM (innerfm.org.au; matched on `3nraac` so Sunbury's 3NRG doesn't match), Radio VCA 88.5 Ellenbrook (885fm.com.au; its feed lists Triton mount HSANTEST_ICE02, we match on our ELLENBROOK_RADIOAAC). No feed (404 / no route): Pulse 94.7 (947thepulse.com), Sunbury Radio, Yass FM (yassfm.org), 2SEA (2sea.com.au), 94.1FM Gold Coast, RAM FM (ramfm.com.au), 2MIA (2miafm.org.au), 5KIX (5kixfm.org). Website not found: 3HHH Horsham, Bunbury 103.7. So 20 stations now use a metaradio feed.
- **Song times by time zone, plus Bunbury (23 Dec 2026, 1.4.19).** The metaradio feed's song "time" is the station's own local time, but every feed was read as Hobart time, so Perth stations (Radio Fremantle, Curtin FM, VCA 88.5) looked 3 hours old and never showed, and PBA FM (Adelaide) and Noosa FM (Brisbane) were also off. METARADIO entries now take an optional third field for the zone (default Australia/Sydney). Added Bunbury Community Radio 103.7 (bunburycommunityradio.com, Triton 6BCR, Perth time; Matt found the site).
- **Coast FM 96.3 Gosford song titles (23 Dec 2026, 1.4.20).** No metaradio feed, and iHeart (iheart.com/live/coast-fm-9599) answered 204 when checked, but coastfm.org.au has its own feed, `/wp-json/coastfm/v1/nowplaying` (`{"artist","title"}`; "Coast-FM 2CCC" with no artist between songs = station name, ignored). New small `SITE_NOW` table in BroadcasterNowPlaying, matched on `livestream-redirect/2ccc`, used until the stream sends titles itself.
- **Great Lakes FM via iHeart; 2MCR checked (23 Dec 2026, 1.4.21).** Matt found Great Lakes FM on iHeart: iheart.com/live/great-lakes-fm-9616, added to `IHEART` on `livestream-redirect/2gla` (currentTrackMeta answered 204 at breakfast, so not yet seen with a song). Coast FM is also iHeart 9599 (had Graham Bonnet "Warm Ride" on the second look), but it already uses its website feed. 2MCR: not on iHeart (search finds nothing), its Centova server (cast4.my-control-panel.com, streaminfo.get) has empty song/rawmeta, and 2mcr.org.au wouldn't load, so no source.
- **2NUR 103.7 Newcastle (23 Dec 2026, 1.4.22).** Matt sent a screenshot of the 2NUR website's player bar; 2nurfm.com.au has the metaradio feed (Wizzard "I Wish It Could Be Christmas Everyday" on air, matching). Added to METARADIO on `livestream-redirect/2nurfm` (Sydney time).
- **2EAR via iHeart (23 Dec 2026, 1.4.23).** 2EAR Moruya has no metaradio feed, but is iheart.com/live/2ear-11249; currentTrackMeta had The Flaming Lips "Do You Realize??". Added to `IHEART` on `livestream-redirect/2ear`.
- **iHeart sweep (23 Dec 2026, 1.4.24).** Searched iheart.com for every station still without a song source and tried currentTrackMeta. Song on air when checked: 2SEA 9048, 2MIA 9931, 5KIX 9595, Bridge FM 9042, Crow FM 11421, Braidwood 2BRW 9787 (its stream's show names still stop the lookup while sent). On iHeart, 204 at breakfast: Yass FM 9783, Sunbury 11766, 94.1FM Gold Coast 9044, Radio Logan 6325, 2BBB 9932, Tasman FM 10770. Not added: Hobart FM (iHeart's 7HOFM is 101.7, ours is 96.1), Star FM St Helens (iHeart "Star" stations are 90.7/101.9/102.7, not 93.7). Not on iHeart: RAM FM, Pulse 94.7, 3HHH, 2MCR.
