An Android radio app that works like a real tuner dial. Tune the AM, FM,
DAB+ and Internet bands to live Australian and international internet radio
streams: commercial, community, sport, talk, music, and more.

> Station streams and logos belong to their owners. See [Logos and streams](#logos-and-streams).

## Features

- **Browse by category (the default):** Sport, Talk, NSW/ACT and the other
  states, New Zealand, Asia, Europe, the Americas ... Internet-only stations sit in
  the category of the place they come from. The **CATEGORY / BAND** button beside the
  presets switches to the real-frequency dial and back.
- **Real-frequency dial:** AM, FM, DAB+ and NET bands, with each station at its
  real on-air frequency. Prefer it all the time? Untick **Browse by category**
  in Settings.
- **Android Auto** support, with station logos, song titles and its own
  station list if you want one.
- **Now Playing:** live song titles and album covers where a station sends them (or, for stations whose stream sends none, from iHeartRadio or the station's own website; when a station logs no song, the show on air is shown instead) (covers from the station's own feed where it has one, such as Chili Classics, otherwise from iTunes, with Deezer and MusicBrainz as backups). Tap the small cover for a big now-playing screen (cover or station logo, song, play and station arrows); swipe down or press Back to return. While the radio is playing and the phone is charging, the screen stays on in that view (not with Android Auto connected).
- **Home screen widgets** in three sizes. The large one shows the song title
  while it plays, scrolling if it's long.
- **Sleep timer**, including an optional default timer that starts whenever
  the radio plays on the phone.
- **Choose your stations:** show all stations, or only the ones you pick,
  separately for the phone and for Android Auto.
- **Your own stations:** add, edit or delete any station, test the stream
  first, and set a logo. Back up and restore, or reset to the defaults.
- **Rides out short outages:** if a station drops out, the app keeps trying
  to reconnect for up to 2 minutes.
- **Hidden diagnostic log:** hold the "DIGITAL TUNING" badge for 1.5 seconds
  to share a log file if you need help with a stream. It is only shared when
  you choose to send it.

## Install

Download the latest APK from the **Releases** page, open it on your phone, and
allow "install unknown apps" for the app you used to open it. Requires
Android 8.0 (API 26) or newer.

## How to use

**Tuning.** The dial window shows the station's category. The arrows step to the
next or previous station, and you can drag along the row of dots. Tap the
**CATEGORY** button for the real dial: tap **AM**, **FM**, **DAB+** or **NET** to
pick a band, then turn or drag the dial, and the arrows step through that band.
Tap the button again (it now says **BAND**) to go back to categories.

**Shortcuts.**
- **Speakers:** in category mode the **right speaker** jumps to the next category
  and the **left speaker** to the previous one, back to the station you last
  listened to there. With **Only my chosen stations** they go through just the
  categories you've chosen stations in, skipping the rest (one Sport station
  chosen: Sport lands straight on it). (Their centre caps show skip arrows, and
  new users get a short hint.) On the band dial (the button on **BAND**, or **Browse by
  category** unticked), the right speaker jumps a
  third of the way along the band (start, 1/3, 2/3, then round again); the left
  goes back to the start of the current third, and a second tap goes to the
  previous one. With only your chosen stations, the thirds count just those.
- **Hold the dial still** to magnify it for fine tuning.
- **Hold the RADIO WAVEHOPPER badge** at the top to set the sleep timer (120, 60, 30, 10 minutes or off).
- **AU only:** skips overseas stations.
- **Shazam:** while a station is playing, tap it to identify the song.

**Settings.** Tap the **pencil** icon at the top right.
- **Phone:** **Browse by category** on or off (off = always the real dial),
  **All stations** or **Only my chosen stations** (use **Choose stations for
  the phone** to pick them, sorted by frequency or A to Z), and a **default
  sleep** timer that starts each time the radio plays on the phone.
- **Android Auto:** **Same stations as the phone**, **All stations** or **Only
  my chosen stations** (**Choose stations for the car**). "Same stations" means
  the same stations, not the same way of tuning: the car has its own band
  button.
- **Stations:** to add or edit a station, enter the name, category, band and frequency (or
  DAB+ block), paste the **streaming URL**, and press **Test stream** to check it
  works. A playlist link (.pls or .m3u) is fine: the app uses the stream inside it. Enter the station's website to fetch its logo (with a preview), or upload
  one. Its place on the dial is chosen for you. To change a station, find it by
  name or frequency and edit or delete it. **Your stations** lists the ones
  you've added.
- **Backup & reset:** save or share a backup, import one, or reset to the
  defaults. Deleting and resetting ask you to tap twice, so you can't do it by
  accident.

**Finding a stream URL.** The [Station Finder](tools/station-finder.html)
(`tools/station-finder.html`) searches the free Radio Browser directory, lets you
test a stream, and copies the details the station editor needs. GitHub shows its
code rather than running it, so download the file (open it on GitHub and use the
**Download raw file** button), then open it in Chrome on your computer or Chromebook.

**Android Auto.** Next and previous step through the stations in frequency
order. On the grid (All), next and previous go through the stations category by category, and the double arrows jump between categories (with only
your chosen stations, between the categories you've chosen stations in), back
to the station you last played there. On AM, FM or DAB they jump a third of
the way along the band. Either way, the line under the station name shows
where you've landed for a few seconds ("Sport", "FM · 2/3"), then the song
title comes back. The band button
shows where you are: a **grid** for all stations by category, then **AM**,
**FM** and **DAB** (DAB+ & Internet). Tap it to change, and the line under the
station name shows the band for a few seconds. The car starts on
the station you last had in the car (or the phone's, if that's newer and on your
car list).

**Back up your stations.** Your added stations, logos, lists and settings are saved
on the phone and are lost if you uninstall the app. Before uninstalling, open
Settings, go to **Backup & reset** and use **Save or share backup**. After
reinstalling, use **Import backup** to get them back.

**Updating.** Install the newer APK over the old one and your stations and settings
stay. It must come from the same Releases page, because updates only install over
apps signed with the same key.

## Build it yourself

1. Open the project in **Android Studio** (File > Open, select this folder).
2. Let Gradle sync finish (it downloads what it needs).
3. Run on a phone with USB debugging, or use
   **Build > Generate Signed Bundle / APK** to make an installable APK.

Package id: `com.billybobs.radiotuner` (kept so existing installs update in place).

The page is bundled as `app/src/main/assets/index.html` and runs in a WebView;
playback runs natively in `PlaybackService` (phone) and `RadioLibraryService`
(Android Auto). `NOTES.md` has the hard-won details about streams, Android Auto
and the station list, and is worth reading before changing playback code.

## Privacy

- Stations, edits and logos you add are stored only on your phone.
- Nothing is uploaded by the app. It connects to the radio streams you play,
  to station websites to fetch logos, and to some stations' "now playing"
  pages for song titles. Most song titles come from the stream itself.
- Every station plays straight from its own stream. There is no relay server.
- Your own stations and edits are merged with the built-in list on every
  update. If one of your stations lands on a dial spot a new built-in station
  now uses, yours is moved to the nearest free spot (AM, then FM, then DAB,
  then Internet) and nothing is deleted. Back up first from Settings > Backup & reset.

## Logos and streams

Station names and logos are the property of their respective owners. They are
included only so listeners can recognise stations, and they are not covered by
this project's licence. If you own a logo or stream and want it removed or
changed, please open an issue and it will be taken out promptly.

Streams are provided by the stations themselves and can change or stop at any
time. Please only add and use streams you have the right to listen to.


## Screenshots

<p>
  <img width="250" alt="image" src="https://github.com/user-attachments/assets/8e66e95b-0378-4cb3-a04c-23d8f269cc98" />
  <img width="250" alt="image" src="https://github.com/user-attachments/assets/4be3f4cf-a117-434a-8658-eccddd819a89" />
  <img width="250" alt="image" src="https://github.com/user-attachments/assets/1223a24b-f250-4907-895e-7b4b340afceb" />
  <img width="250" alt="image" src="https://github.com/user-attachments/assets/b887f641-2ab5-4580-82a2-8ee93a6852bb" />
  <img width="420" alt="image" src="https://github.com/user-attachments/assets/e46ec17b-e33b-414d-aa56-57ff0c2aff2d" />
</p>


## Licence

The code is released under the [MIT Licence](LICENSE).
