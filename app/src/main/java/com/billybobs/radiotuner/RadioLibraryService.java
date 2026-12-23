package com.billybobs.radiotuner;

import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.ForwardingPlayer;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DefaultDataSource;
import androidx.media3.datasource.ResolvingDataSource;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.session.CommandButton;
import androidx.media3.session.LibraryResult;
import androidx.media3.session.MediaLibraryService;
import androidx.media3.session.MediaSession;
import androidx.media3.session.SessionCommand;
import androidx.media3.session.SessionCommands;
import androidx.media3.session.SessionResult;
import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;

import java.util.ArrayList;
import java.util.List;

import okhttp3.OkHttpClient;

/**
 * Exposes the station list to Android Auto / Android Automotive via Media3's
 * MediaLibraryService, so the car's head unit can browse and play stations
 * with its own ExoPlayer instance.
 *
 * Note on architecture: this runs its own independent ExoPlayer, separate
 * from the one PlaybackService owns for the phone screen (station data is
 * shared via StationLibrary, but the two playback engines are not — they
 * don't share playback state, so switching stations from the car won't
 * update the phone UI and vice versa). What they DO share is Android's
 * audio focus system: both players' audio attributes are configured with
 * automatic focus handling (see onCreate), which is what keeps the car and
 * the phone from fighting over the speaker when both happen to start up —
 * and more importantly, what correctly yields to a completely different
 * app (a podcast player, etc.) the same reliable way, since this is
 * ExoPlayer's own built-in, already-proven focus handling rather than a
 * hand-rolled one.
 */
public class RadioLibraryService extends MediaLibraryService {

    private static final String ROOT_ID = "root_id";

    // Extra Now Playing buttons in the car: jump a whole group of stations
    // (Sport, Talk, NSW, ...), alongside the standard skip buttons that step
    // one station. Same as the speakers on the phone screen.
    private static final String CMD_PREV_GROUP = "com.billybobs.radiotuner.PREV_GROUP";
    private static final String CMD_NEXT_GROUP = "com.billybobs.radiotuner.NEXT_GROUP";
    private final SessionCommand prevGroupCommand = new SessionCommand(CMD_PREV_GROUP, android.os.Bundle.EMPTY);
    private final SessionCommand nextGroupCommand = new SessionCommand(CMD_NEXT_GROUP, android.os.Bundle.EMPTY);
    private ImmutableList<CommandButton> groupButtons;
    private boolean logoRefreshPending = false;

    // Three more Now Playing buttons: lock the skip buttons to one band -
    // AM, FM (one button, toggling between the two), or DAB/Internet
    // combined (the car's own split there, coarser than the phone's, since
    // a small screen has less room for it) - or back to every station.
    // Car-only; doesn't touch the phone's own band lock.
    private static final String CMD_BAND_AMFM = "com.billybobs.radiotuner.BAND_AMFM";
    private static final String CMD_BAND_DABNET = "com.billybobs.radiotuner.BAND_DABNET";
    private static final String CMD_BAND_ALL = "com.billybobs.radiotuner.BAND_ALL";
    private final SessionCommand bandAmfmCommand = new SessionCommand(CMD_BAND_AMFM, android.os.Bundle.EMPTY);
    private final SessionCommand bandDabnetCommand = new SessionCommand(CMD_BAND_DABNET, android.os.Bundle.EMPTY);
    private final SessionCommand bandAllCommand = new SessionCommand(CMD_BAND_ALL, android.os.Bundle.EMPTY);
    /** null (no filter / "All"), "am", "fm" or "dabnet". */
    private String carBandFilter = null;

    /**
     * The car filter bucket this station falls into: its own exact "am" or
     * "fm", or "dabnet" for a DAB/Internet station (those two stay combined
     * on the car - see CMD_BAND_DABNET). Unlike the AM/FM button, which
     * toggles between the two real bands one at a time.
     */
    private static String carFilterBandOf(StationLibrary.Station s) {
        String b = StationLibrary.realBand(s);
        return (b.equals("am") || b.equals("fm")) ? b : "dabnet";
    }

    private static final String TAG = "RadioLibraryService";

    // Same stall watchdog as PlaybackService - see its comment for the full
    // story (confirmed via logcat: some StreamTheWorld ad-stitched stations
    // silently stop the native AudioTrack mid-stream and never restart it).
    private static final long STALL_POLL_INTERVAL_MS = 2000L;
    private static final int STALL_POLLS_BEFORE_RECONNECT = 3;
    private static final long STALL_RECONNECT_COOLDOWN_MS = 8000L;
    private static final int STALL_POLLS_BEFORE_FIRST_PLAY = 8;
    private boolean currentStationHasPlayed = false;

    private ExoPlayer player;
    private final LiveResume liveResume = new LiveResume();
    private int lastPlaybackState = Player.STATE_IDLE;
    private MediaLibrarySession mediaLibrarySession;

    // ---- One player while Android Auto is connected ----
    // The phone app has its own player (PlaybackService). While Android Auto
    // is connected, the phone app hands its play/pause to this (the car's)
    // player instead, so the car screen and its buttons always control what
    // you hear. Same process, main thread on both sides.
    private static final String ANDROID_AUTO = "com.google.android.projection.gearhead";
    private static RadioLibraryService instance;
    private static boolean lastCarConnected = false;
    private static final String KEY_AA_CAR_MODE_SEEN = "aa_car_mode_seen";

    /**
     * True while Android Auto is really connected. Counting Android Auto's
     * connections isn't enough: in the car log it connects twice but
     * disconnects only once, so a count stayed above zero after you'd left
     * the car. So this needs both: an Android Auto controller still connected
     * to the session, and the phone actually in car mode (which Android Auto
     * switches on while it's running and off when it stops). Until the app
     * has once seen car mode come on with Android Auto, it doesn't rely on it
     * (so a phone where Android Auto doesn't use car mode still works, just
     * without that extra check).
     */
    static boolean carConnected() {
        RadioLibraryService car = instance;
        if (car == null || car.mediaLibrarySession == null) return false;
        boolean aa = false;
        for (MediaSession.ControllerInfo c : car.mediaLibrarySession.getConnectedControllers()) {
            if (ANDROID_AUTO.equals(c.getPackageName())) { aa = true; break; }
        }
        android.app.UiModeManager ui = (android.app.UiModeManager) car.getSystemService(UI_MODE_SERVICE);
        boolean carMode = ui != null
                && ui.getCurrentModeType() == android.content.res.Configuration.UI_MODE_TYPE_CAR;
        android.content.SharedPreferences prefs = car.getSharedPreferences(PREFS, MODE_PRIVATE);
        if (aa && carMode && !prefs.getBoolean(KEY_AA_CAR_MODE_SEEN, false)) {
            prefs.edit().putBoolean(KEY_AA_CAR_MODE_SEEN, true).apply();
        }
        int projection = projectionState(car);
        boolean connected;
        if (projection >= 0) {
            // Android Auto's own answer: is the phone actually projecting to
            // a car right now? Android Auto can stay connected to the app's
            // player in the background long after you've left the car, so
            // that on its own isn't enough.
            connected = aa && projection > 0;
        } else {
            connected = aa && (carMode || !prefs.getBoolean(KEY_AA_CAR_MODE_SEEN, false));
        }
        if (connected != lastCarConnected) {
            lastCarConnected = connected;
            if (connected) {
                new Handler(Looper.getMainLooper()).post(PlaybackService::moveToCarIfPlaying);
                startLeftCarWatch();
            }
            DiagLog.log("carUI carConnected=" + connected + " (androidAuto=" + aa + " carMode=" + carMode
                    + " projection=" + projection + ")");
        }
        return connected;
    }

    /**
     * Android Auto has just opened the station list. Look a few times over
     * the next few seconds for the car actually projecting, instead of only
     * noticing when something else happens to ask - so a station the phone
     * was playing moves to the car straight away (see moveToCarIfPlaying),
     * without having to switch modes or pick the station again.
     */
    private static void watchForCarStarting() {
        Handler h = new Handler(Looper.getMainLooper());
        for (long ms : new long[] {500, 2500, 5000, 9000, 15000}) {
            h.postDelayed(RadioLibraryService::carConnected, ms);
        }
    }

    private static long projectionCheckedAt;
    private static int projectionCached = -1;

    /**
     * Asks Android Auto whether it's projecting to a car right now, the same
     * way Google's car library does (its "car connection" provider): 0 = not
     * connected, 1 = built-in car system, 2 = phone projecting to the car.
     * -1 if Android Auto doesn't answer (not installed, older version) - the
     * caller then falls back to the old check. Cached for 2 seconds, as it's
     * asked often.
     */
    private static int projectionState(android.content.Context context) {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - projectionCheckedAt < 2000) return projectionCached;
        int state = -1;
        try (android.database.Cursor c = context.getContentResolver().query(
                Uri.parse("content://androidx.car.app.connection"),
                new String[]{"CarConnectionState"}, null, null, null)) {
            if (c != null && c.moveToNext()) {
                int col = c.getColumnIndex("CarConnectionState");
                if (col >= 0) state = c.getInt(col);
            }
        } catch (Exception e) {
            state = -1;
        }
        projectionCheckedAt = now;
        projectionCached = state;
        return state;
    }

    /**
     * You've left the car (or Android Auto stopped) but the car's player is
     * still loaded: stop it, and make the car's station the phone's "last
     * station", so the phone app, widget and notification all show what you
     * were listening to and play carries on from there on the phone.
     * Safe to call any time; does nothing while still connected.
     */
    /**
     * True once the car's player has been used with Android Auto connected,
     * since the last hand-back. The service also starts when the phone app
     * opens and loads a station without any drive; that must not be handed
     * back as "the car's station" (it overwrote the phone's station).
     */
    private static volatile boolean usedInCar = false;

    // Android Auto often stays bound after you unplug or switch the car off,
    // so its disconnect callback doesn't come. While the car has been used,
    // look every few seconds; once it's gone, hand back straight away, so the
    // app's screen shows the car's station before you next press play there.
    private static final Handler leftCarHandler = new Handler(Looper.getMainLooper());
    private static final Runnable leftCarCheck = new Runnable() {
        @Override
        public void run() {
            if (instance == null) return;
            if (carConnected()) { leftCarHandler.postDelayed(this, 3000); return; }
            handBackToPhone();
        }
    };

    private static void startLeftCarWatch() {
        leftCarHandler.removeCallbacks(leftCarCheck);
        leftCarHandler.postDelayed(leftCarCheck, 3000);
    }

    static void handBackToPhone() {
        RadioLibraryService car = instance;
        if (car == null || carConnected() || car.player == null) return;
        if (!usedInCar) return;
        usedInCar = false;
        StationLibrary.Station on = car.currentStationAnywhere();
        boolean wasPlaying = car.player.getPlayWhenReady()
                && car.player.getPlaybackState() != Player.STATE_IDLE;
        if (!wasPlaying && on == null) return;
        // Unload it, so this happens once: afterwards there's nothing left to
        // hand back, and the phone's own choices aren't overwritten. (The car
        // resumes from the saved last station next time it connects.)
        car.player.stop();
        car.player.clearMediaItems();
        if (on != null) {
            StationLibrary.Station s = on;
            car.getSharedPreferences("RadioPrefs", MODE_PRIVATE).edit()
                    .putString("last_station_title", s.name)
                    .putString("last_station_sub", s.real + (s.region.isEmpty() ? "" : " \u00b7 " + s.region))
                    .putLong("last_station_freq_bits", Double.doubleToLongBits(s.freq))
                    .putLong("last_station_at", System.currentTimeMillis())
                    .putBoolean("is_playing", false)
                    .apply();
            DiagLog.log("carUI handBackToPhone: " + s.name + (wasPlaying ? " (was playing, paused)" : ""));
            // Move the app's dial to it now (not playing), so pressing play there
            // continues the car's station rather than one from before the drive.
            MainActivity act = MainActivity.instance;
            if (act != null) {
                act.runJs("window.NativeControls && window.NativeControls.onAppResume && "
                        + "window.NativeControls.onAppResume(" + org.json.JSONObject.quote(s.name) + ");");
            }
        }
        RadioWidgetProvider.refresh(car);
    }

    /**
     * While the car's player is the one playing, keep the phone's "last
     * station" (which the home-screen widget and the app read) on the car's
     * station, so the widget shows what you're actually hearing rather than
     * whatever the phone last played before you got in the car.
     */
    private void mirrorToPhoneWidget() {
        if (!carConnected() || player == null) return;
        StationLibrary.Station s = currentStationAnywhere();
        if (s == null) return;
        boolean playing = player.getPlayWhenReady() && player.getPlaybackState() != Player.STATE_IDLE;
        getSharedPreferences("RadioPrefs", MODE_PRIVATE).edit()
                .putString("last_station_title", s.name)
                .putString("last_station_sub", s.real + (s.region.isEmpty() ? "" : " \u00b7 " + s.region))
                .putLong("last_station_freq_bits", Double.doubleToLongBits(s.freq))
                .putLong("last_station_at", System.currentTimeMillis())
                .putBoolean("is_playing", playing)
                .apply();
        RadioWidgetProvider.refresh(this);
    }

    /** Plays a station picked on the phone on the car's player. False if no car. */
    static boolean playFromPhone(String name, double freq) {
        RadioLibraryService car = instance;
        if (!carConnected() || car.stations == null || car.stations.isEmpty()) return false;
        int idx = car.indexOfStationNamed(name);
        if (idx < 0) {
            // Not in what the car shows (e.g. Android Auto has its own list):
            // play it anyway, slotted into the car's playlist at its place on
            // the dial, so next/previous step on from it into the car's list.
            StationLibrary.Station outside = null;
            for (StationLibrary.Station s : StationLibrary.getAllStations()) {
                if (s.name.equals(name)) { outside = s; break; }
            }
            if (outside == null) return false;
            MediaItem cur = car.player.getCurrentMediaItem();
            if (cur != null && cur.mediaId.equals(mediaIdFor(outside)) && car.player.getPlayWhenReady()
                    && car.player.getPlaybackState() != Player.STATE_IDLE) {
                DiagLog.log("carUI fromPhone: already on " + outside.name + " (not in the car's list)");
                return true;
            }
            List<MediaItem> items = new ArrayList<>();
            int at = 0;
            for (StationLibrary.Station s : car.stations) {
                if (s.freq < outside.freq) at++;
                items.add(car.buildMediaItem(s));
            }
            items.add(at, car.buildMediaItem(outside));
            DiagLog.log("carUI fromPhone: play " + outside.name + " (not in the car's list, played anyway)");
            car.player.setMediaItems(items, at, 0L);
            car.player.prepare();
            car.player.play();
            car.checkCarStarts();
            return true;
        }
        if (idx == car.currentStationIndex() && car.player.getPlayWhenReady()
                && car.player.getPlaybackState() != Player.STATE_IDLE) {
            DiagLog.log("carUI fromPhone: already on " + car.stations.get(idx).name);
            return true;
        }
        DiagLog.log("carUI fromPhone: play " + car.stations.get(idx).name);
        car.tuneTo(idx);
        car.checkCarStarts();
        return true;
    }

    /** The phone app's pause button, while Android Auto is connected. */
    static boolean pauseFromPhone() {
        if (!carConnected()) return false;
        DiagLog.log("carUI fromPhone: pause");
        instance.carStartHandler.removeCallbacks(instance.carStartCheck);
        instance.player.pause();
        return true;
    }

    /** The phone's play button (widget/notification) with no station picked, while Android Auto is connected. */
    static boolean resumeFromPhone() {
        if (!carConnected() || instance.player.getMediaItemCount() == 0) return false;
        DiagLog.log("carUI fromPhone: resume");
        instance.player.prepare();
        instance.player.play();
        instance.checkCarStarts();
        return true;
    }

    /** What the car is on, for the phone app to open on ("" if no car). */
    static String carStationName() {
        if (!carConnected()) return "";
        StationLibrary.Station s = instance.currentStationAnywhere();
        return s != null ? s.name : "";
    }

    /** The station the car's player is on, even one played from outside the car's list. */
    private StationLibrary.Station currentStationAnywhere() {
        int idx = currentStationIndex();
        if (idx >= 0) return stations.get(idx);
        MediaItem item = player == null ? null : player.getCurrentMediaItem();
        if (item == null) return null;
        for (StationLibrary.Station s : StationLibrary.getAllStations()) {
            if (mediaIdFor(s).equals(item.mediaId)) return s;
        }
        return null;
    }

    private static volatile boolean lastCarIsPlaying;

    static boolean carIsPlaying() {
        // The player can only be asked on the main thread; elsewhere (e.g. the
        // widget redrawn when a logo arrives) use the last answer.
        if (Looper.myLooper() != Looper.getMainLooper()) return lastCarIsPlaying;
        lastCarIsPlaying = carConnected() && instance.player != null && instance.player.getPlayWhenReady()
                && instance.player.getPlaybackState() != Player.STATE_IDLE;
        return lastCarIsPlaying;
    }
    private List<StationLibrary.Station> stations;

    // Live stations never genuinely "end" - see PlaybackService's
    // ENDED-reconnect comment. Here, with REPEAT_MODE_ALL over the whole
    // station list, a stream whose server closes the connection doesn't go
    // silent: ExoPlayer auto-advances to the NEXT station instead. So an
    // automatic (non-user) transition means "the station we were on dropped";
    // we go back to it and reconnect. Capped the same way as the phone.
    private static final int MAX_ENDED_RECONNECTS_PER_WINDOW = 10;
    private static final long ENDED_RECONNECT_WINDOW_MS = 60_000L;
    private int endedReconnectCount = 0;
    private long endedReconnectWindowStartMs = 0;
    private int lastStationIndex = -1;

    private final Handler stallWatchdogHandler = new Handler(Looper.getMainLooper());
    private long lastKnownPositionMs = -1;
    private int stallPollCount = 0;
    private long lastStallReconnectAtMs = 0;
    private final Runnable stallWatchdogTick = new Runnable() {
        @Override
        public void run() {
            checkForStall();
            stallWatchdogHandler.postDelayed(this, STALL_POLL_INTERVAL_MS);
        }
    };

    private static String mediaIdFor(StationLibrary.Station s) {
        return "station_" + s.freq;
    }

    /** Index of the station with this media ID in the ordered {@link #stations} list, or -1. */
    private int indexOfStation(String mediaId) {
        for (int i = 0; i < stations.size(); i++) {
            if (mediaIdFor(stations.get(i)).equals(mediaId)) return i;
        }
        return -1;
    }

    /**
     * Where the current station sits in {@code stations}, found by its ID.
     * The player's own position only matches the station list when it holds
     * the full playlist - starting from a browse list or a resume can give
     * it a shorter one, which threw the first band/group step off.
     */
    private int currentStationIndex() {
        if (stations == null) return -1;
        MediaItem item = player.getCurrentMediaItem();
        if (item != null) {
            int i = indexOfStation(item.mediaId);
            if (i >= 0) return i;
        }
        return player.getMediaItemCount() == stations.size() ? player.getCurrentMediaItemIndex() : -1;
    }

    /**
     * A voice/search request that named no station at all - just the app
     * itself ("play Radio Wavehopper"), or nothing ("play" with an empty
     * search query). Resolved the same way onPlaybackResumption resolves a
     * bare resume, instead of matching nothing and silently doing nothing.
     */
    private static final java.util.Set<String> APP_NAME_QUERIES = new java.util.HashSet<>(java.util.Arrays.asList(
            "", "radiowavehopper", "billybobsradiotuner", "billybobsradio", "billybobradiotuner", "billybobradio"));

    /**
     * Index of the best name/frequency match for a free-text query, or -1
     * only if even the app-name/empty fallback above doesn't apply. This is
     * what lets a voice command ("Ok Google, tune to 2BRW" / "...play ABC
     * News on Radio Wavehopper") actually resolve to a station: Assistant
     * and Android Auto hand voice requests to onSetMediaItems as a single
     * MediaItem with no mediaId at all, just this raw spoken text in its
     * RequestMetadata.searchQuery, so matching only by mediaId (as tapping
     * a station from the browse list does) would silently fail to resolve
     * it and never actually start playing anything.
     */
    private int indexOfQuery(String query) {
        List<Integer> matches = searchStations(query);
        if (!matches.isEmpty()) return matches.get(0);
        if (APP_NAME_QUERIES.contains(normalise(query == null ? "" : query))) {
            return combinedLastStationIndex();
        }
        return -1;
    }

    private static final String[] NUMBER_WORDS = {
            "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten"};

    /** A spoken/typed real frequency, with an optional band: "97.3fm", "873am", "97.3". */
    private static final java.util.regex.Pattern REAL_FREQ_QUERY =
            java.util.regex.Pattern.compile("^(\\d+(?:\\.\\d+)?)(fm|am|dab)?$");

    /**
     * Lower-cases, turns spoken numbers into digits and drops spaces and
     * punctuation, so voice input like "two g b" or "triple j" matches
     * "2GB" / "Triple J Hottest", and "power 100 f.m." matches "Power 100".
     */
    private static String normalise(String text) {
        String s = " " + text.toLowerCase(java.util.Locale.ROOT) + " ";
        // "tune to"/"tune in to"/"listen to" as well as "play" - name
        // matching already tolerated these via substring containment, but
        // the real-frequency match below needs the exact remaining text,
        // so strip the same filler words plain "play" was getting.
        s = s.replaceAll("^\\s*(play|tune( in)? to|listen to)\\s+", " ")
                .replaceAll("\\s+on (billy bob'?s( radio)?|radio wavehopper)\\s*$", " ");
        for (int n = 0; n < NUMBER_WORDS.length; n++) {
            s = s.replaceAll("(?<=[^a-z])" + NUMBER_WORDS[n] + "(?=[^a-z])", String.valueOf(n));
        }
        return s.replaceAll("[^a-z0-9.]", "");
    }

    /**
     * Station indices matching a typed or spoken query, best matches first:
     * a real-frequency match ("tune to 97.3 FM", "873 AM"), then an exact
     * name/dial-frequency match, then a partial one. Real-frequency matches
     * are checked against the station's actual broadcast label (see
     * StationLibrary.realBand/realFreqValue), not its position on our dial,
     * since that's what a listener means by "97.3 FM" - several stations
     * can share one real frequency across different states, so (as with
     * everything else here) the first one in dial order wins. A bare
     * number with no AM/FM/DAB word tries FM first, then AM, since that's
     * how most real frequencies people say are meant.
     */
    private List<Integer> searchStations(String query) {
        List<Integer> result = new ArrayList<>();
        java.util.Set<Integer> seen = new java.util.HashSet<>();
        if (query == null) return result;
        String q = normalise(query);
        if (q.isEmpty()) return result;

        java.util.regex.Matcher rm = REAL_FREQ_QUERY.matcher(q);
        if (rm.matches()) {
            double num = Double.parseDouble(rm.group(1));
            String wantBand = rm.group(2);
            String[] tryBands = wantBand != null ? new String[]{wantBand} : new String[]{"fm", "am"};
            for (String band : tryBands) {
                for (int i = 0; i < stations.size(); i++) {
                    StationLibrary.Station s = stations.get(i);
                    if (!StationLibrary.realBand(s).equals(band)) continue;
                    Double v = StationLibrary.realFreqValue(s);
                    if (v != null && Math.abs(v - num) < 0.05 && seen.add(i)) result.add(i);
                }
            }
        }

        List<Integer> partial = new ArrayList<>();
        for (int i = 0; i < stations.size(); i++) {
            StationLibrary.Station s = stations.get(i);
            String name = normalise(s.name);
            // "88.7", "88.70", "8870" and "887" all find 88.7; "88.65" finds 88.65.
            String freq = String.format(java.util.Locale.ROOT, "%.2f", s.freq);
            String shortFreq = freq.endsWith("0") ? freq.substring(0, freq.length() - 1) : freq;
            if (name.equals(q) || freq.equals(q) || shortFreq.equals(q)
                    || freq.replace(".", "").equals(q) || shortFreq.replace(".", "").equals(q)) {
                if (seen.add(i)) result.add(i);
            } else if (name.contains(q) || (name.length() >= 3 && q.contains(name)) || freq.startsWith(q)) {
                if (seen.add(i)) partial.add(i);
            }
        }
        result.addAll(partial);
        return result;
    }

    private List<MediaItem> fullPlaylist() {
        List<MediaItem> items = new ArrayList<>();
        for (StationLibrary.Station s : stations) items.add(buildMediaItem(s));
        return items;
    }

    private static final String PREFS = "RadioAutoPrefs";
    private static final String KEY_LAST_STATION = "last_station_id";
    /** + group name (e.g. "Sport", "NSW (and ACT)"): last station played in that group. */
    private static final String KEY_LAST_IN_GROUP_PREFIX = "last_in_group_";
    private static final String KEY_LAST_STATION_AT = "last_station_id_at";

    private static final String KEY_LAYOUT = "station_layout";

    /**
     * The dial was reorganised, and the saved station is stored by its old
     * frequency ("station_88.0"). Move it once to the station's new
     * frequency, so the car still resumes the same station.
     */
    private void migrateSavedStation() {
        android.content.SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        int layout = prefs.getInt(KEY_LAYOUT, 1);
        if (layout >= 12) return;
        android.content.SharedPreferences.Editor edit = prefs.edit().putInt(KEY_LAYOUT, 12);
        String id = prefs.getString(KEY_LAST_STATION, null);
        if (id != null && id.startsWith("station_")) {
            String freq = id.substring("station_".length());
            if (layout < 2) {
                String moved = StationLibrary.layout2FreqFor(freq);
                if (moved != null) freq = moved;
            }
            if (layout < 3) {
                String moved = StationLibrary.layout3FreqFor(freq);
                if (moved != null) freq = moved;
            }
            if (layout < 4) {
                String moved = StationLibrary.layout4FreqFor(freq);
                if (moved != null) freq = moved;
            }
            if (layout < 5) {
                String moved = StationLibrary.layout5FreqFor(freq);
                if (moved != null) freq = moved;
            }
            if (layout < 6) {
                String moved = StationLibrary.layout6FreqFor(freq);
                if (moved != null) freq = moved;
            }
            if (layout < 7) {
                String moved = StationLibrary.layout7FreqFor(freq);
                if (moved != null) freq = moved;
            }
            if (layout < 8) {
                String moved = StationLibrary.layout8FreqFor(freq);
                if (moved != null) freq = moved;
            }
            if (layout < 9) {
                String moved = StationLibrary.layout9FreqFor(freq);
                if (moved != null) freq = moved;
            }
            if (layout < 10) {
                String moved = StationLibrary.layout10FreqFor(freq);
                if (moved != null) freq = moved;
            }
            if (layout < 11) {
                String moved = StationLibrary.layout11FreqFor(freq);
                if (moved != null) freq = moved;
            }
            String moved = StationLibrary.layout12FreqFor(freq);
            if (moved != null) freq = moved;
            edit.putString(KEY_LAST_STATION, "station_" + freq);
        }
        edit.apply();
    }

    /**
     * Android Auto taking over playback cancels any sleep timer set on the
     * phone. The timer lives in PlaybackService (the phone's player), which
     * the car never uses, so left alone it would carry on in the background
     * and later stop the phone's radio unexpectedly.
     */
    private void cancelPhoneSleepTimer() {
        android.content.SharedPreferences prefs = getSharedPreferences("RadioPrefs", MODE_PRIVATE);
        if (prefs.getLong("sleep_end_at", 0L) <= 0L) return;
        prefs.edit().putLong("sleep_end_at", 0L).apply();
        if (PlaybackService.running) {
            try {
                Intent cancel = new Intent(this, PlaybackService.class)
                        .setAction(PlaybackService.ACTION_SET_SLEEP_TIMER)
                        .putExtra(PlaybackService.EXTRA_MINUTES, 0);
                startService(cancel);
            } catch (RuntimeException e) {
                Log.w(TAG, "Couldn't cancel the phone's sleep timer", e);
            }
        }
        if (MainActivity.instance != null) {
            MainActivity.instance.runJs("window.NativeControls && window.NativeControls.onSleepTimerCancelled"
                    + " && window.NativeControls.onSleepTimerCancelled();");
        }
        Log.i(TAG, "Android Auto started playing - cancelled the phone's sleep timer.");
    }

    private int savedStationIndex() {
        String id = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_LAST_STATION, null);
        return id != null ? indexOfStation(id) : -1;
    }

    /** Index of the station nearest this dial frequency, or -1 if there are none. */
    private int nearestStationIndex(double freq) {
        if (stations == null || stations.isEmpty()) return -1;
        int best = 0;
        double bestDiff = Math.abs(stations.get(0).freq - freq);
        for (int i = 1; i < stations.size(); i++) {
            double diff = Math.abs(stations.get(i).freq - freq);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = i;
            }
        }
        return best;
    }

    /**
     * Whichever was played more recently: the station last played in the
     * car, or the one last played on the phone - so getting in the car
     * after listening on the phone resumes that same station, instead of
     * whatever the car happened to have on last. Falls back to the car's
     * own last station when the phone's isn't in the car's stations (not on
     * the car list), has never saved one, or is older.
     */
    private int combinedLastStationIndex() {
        android.content.SharedPreferences carPrefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        long carAt = carPrefs.getLong(KEY_LAST_STATION_AT, 0L);
        int carIdx = savedStationIndex();

        android.content.SharedPreferences phonePrefs = getSharedPreferences("RadioPrefs", MODE_PRIVATE);
        long phoneAt = phonePrefs.getLong("last_station_at", 0L);
        double phoneFreq = Double.longBitsToDouble(
                phonePrefs.getLong("last_station_freq_bits", Double.doubleToLongBits(-1)));

        // The phone's station only if the car has it (e.g. it's on your car
        // list); otherwise carry on with what you last heard in the car.
        String phoneName = phonePrefs.getString("last_station_title", "");
        String carId = carPrefs.getString(KEY_LAST_STATION, "");
        int pick = carIdx;
        String why = "car's last";
        if (phoneAt > carAt && phoneFreq >= 0) {
            int idx = indexOfStationNamed(phoneName);
            if (idx >= 0) { pick = idx; why = "phone's last (newer, in car list)"; }
            // Not in the car's stations and nothing played in the car yet: start at the top.
            else if (carIdx < 0 && stations != null && !stations.isEmpty()) { pick = 0; why = "top of list (phone's not in car list, no car station)"; }
            else why = "car's last (phone's not in car list)";
        }
        DiagLog.log("carUI start station: " + why + " -> "
                + (pick >= 0 && stations != null && pick < stations.size() ? stations.get(pick).name : "none")
                + " | phone=" + phoneName + " car=" + carId + " (index " + carIdx + ")"
                + " | phone newer=" + (phoneAt > carAt));
        return pick;
    }

    /**
     * The phone's last station when it was played more recently than the
     * car's but isn't in the car's list; null otherwise.
     */
    private StationLibrary.Station newerPhoneStationOutsideList() {
        long carAt = getSharedPreferences(PREFS, MODE_PRIVATE).getLong(KEY_LAST_STATION_AT, 0L);
        android.content.SharedPreferences phonePrefs = getSharedPreferences("RadioPrefs", MODE_PRIVATE);
        if (phonePrefs.getLong("last_station_at", 0L) <= carAt) return null;
        String name = phonePrefs.getString("last_station_title", "");
        if (name.isEmpty() || indexOfStationNamed(name) >= 0) return null;
        for (StationLibrary.Station s : StationLibrary.getAllStations()) {
            if (s.name.equals(name)) return s;
        }
        return null;
    }

    /**
     * What to resume with (the car connecting, a "play" button, Assistant):
     * the station you last picked, wherever you picked it. One picked on the
     * phone that isn't in the car's list is slotted into the car's playlist
     * at its place on the dial, as playFromPhone does, so next/previous step
     * on from it. (Before, the car's own last station played instead - which
     * also meant a stray Bluetooth "play" at home started a different station.)
     */
    private MediaSession.MediaItemsWithStartPosition resumeItems() {
        StationLibrary.Station outside = newerPhoneStationOutsideList();
        if (outside != null && stations != null) {
            List<MediaItem> items = new ArrayList<>();
            int at = 0;
            for (StationLibrary.Station s : stations) {
                if (s.freq < outside.freq) at++;
                items.add(buildMediaItem(s));
            }
            items.add(at, buildMediaItem(outside));
            DiagLog.log("carUI start station: phone's last (newer, not in car list, played anyway) -> " + outside.name);
            return new MediaSession.MediaItemsWithStartPosition(items, at, 0L);
        }
        return new MediaSession.MediaItemsWithStartPosition(fullPlaylist(),
                Math.max(0, combinedLastStationIndex()), 0L);
    }

    /**
     * This player started without a car (a Bluetooth or lock-screen "play"
     * reached it): after a few seconds, if there's still no car, hand the
     * station to the phone's own player, so there's one player and the app's
     * screen matches what you hear.
     */
    /**
     * A play pressed on the phone went to this (the car's) player. If it
     * still isn't playing 5 s later, the car is probably gone even though it
     * still looked connected (20 Dec 16:35: Android Auto had disconnected,
     * the app had just been restarted, and "play" did nothing). Play it on
     * the phone instead, and keep the phone's buttons on the phone for 30 s
     * so it doesn't bounce straight back here.
     */
    private final Handler carStartHandler = new Handler(Looper.getMainLooper());
    private final Runnable carStartCheck = () -> {
        if (player == null || player.isPlaying() || player.getPlaybackState() == Player.STATE_BUFFERING) return;
        StationLibrary.Station s = currentStationAnywhere();
        if (s == null || !PlaybackService.canTakeOverFromCarPlayer(s.name)) return;
        DiagLog.log("carUI car player didn't start " + s.name + " (car gone?), playing it on the phone instead");
        player.pause();
        PlaybackService.playOnPhoneOnly(s.name);
    };

    private void checkCarStarts() {
        carStartHandler.removeCallbacks(carStartCheck);
        carStartHandler.postDelayed(carStartCheck, 5000);
    }

    private final Handler phoneHandOffHandler = new Handler(Looper.getMainLooper());
    private final Runnable phoneHandOffCheck = () -> {
        if (player == null || !player.isPlaying() || carConnected()) return;
        StationLibrary.Station s = currentStationAnywhere();
        if (s == null) return;
        if (!PlaybackService.canTakeOverFromCarPlayer(s.name)) {
            // Phone player not running: carry on here rather than go quiet.
            DiagLog.log("carUI hand-off: no car and no phone player to take " + s.name + ", carrying on here");
            return;
        }
        player.pause();
        PlaybackService.takeOverFromCarPlayer(s.name);
        DiagLog.log("carUI hand-off: no car, " + s.name + " moved to the phone player");
    };

    /**
     * Reconnects the current station without player.stop(). stop() puts the
     * player into IDLE, which Android Auto reads as "playback ended": it
     * closes the Now Playing screen and drops back to the station list, even
     * though the station then comes in a moment later in the background.
     * Seeking to the station's live position opens a fresh connection while
     * staying in the playing/buffering state the car expects.
     */
    private void reconnectCurrentStation() {
        player.seekToDefaultPosition(player.getCurrentMediaItemIndex());
        player.prepare();
        player.play();
        lastKnownPositionMs = -1;
        stallPollCount = 0;
    }

    private long behindLiveWindowStartMs = 0;
    private int behindLiveCount = 0;

    /** At most 5 behind-live-window recoveries a minute, so it can't loop forever. */
    private boolean behindLiveRecoveryAllowed() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - behindLiveWindowStartMs > 60_000) {
            behindLiveWindowStartMs = now;
            behindLiveCount = 0;
        }
        return ++behindLiveCount <= 5;
    }

    /** Drops the audio held over from a pause and goes back to live. */
    private void jumpToLive() {
        if (player.getMediaItemCount() == 0) return;
        Log.i(TAG, "Resumed after a pause - jumping back to live");
        player.seekToDefaultPosition(player.getCurrentMediaItemIndex());
        if (player.getPlaybackState() == Player.STATE_IDLE) player.prepare();
        lastKnownPositionMs = -1;
        stallPollCount = 0;
    }

    /**
     * Jumps to the first station of the next group (+1), or back (-1): to
     * the start of the current group, or the previous group if already at
     * its start. Wraps round at either end. Keeps the full playlist (so the normal
     * skip buttons still step one station) and never calls stop(), so the
     * car stays on Now Playing.
     */
    private void jumpGroup(int direction) {
        if (stations == null || stations.isEmpty()) return;
        if (UserStations.carShowing() != null) { jumpListSection(direction); return; }
        int current = currentStationIndex();
        if (current < 0) current = savedStationIndex();
        if (current < 0) current = 0;
        int groups = StationLibrary.GROUPS.length;
        int here = StationLibrary.groupIndexFor(stations.get(current).freq);
        // Next/previous group, wrapping round. Each group opens on the last
        // station you listened to in it (like the band button does for
        // bands), or on its first station if you haven't played one yet.
        // Categories with nothing showing (hidden, or not in your list) are
        // skipped; with only one left, this lands back in it.
        int group = here;
        for (int k = 1; k <= groups; k++) {
            int g = ((here + direction * k) % groups + groups) % groups;
            if (StationLibrary.firstStationOfGroup(stations, g) >= 0) { group = g; break; }
        }
        int target = -1;
        String remembered = getSharedPreferences(PREFS, MODE_PRIVATE)
                .getString(KEY_LAST_IN_GROUP_PREFIX + StationLibrary.GROUPS[group][1], null);
        int r = indexOfStationNamed(remembered);
        if (r >= 0 && StationLibrary.groupIndexFor(stations.get(r).freq) == group) target = r;
        if (target < 0) target = StationLibrary.firstStationOfGroup(stations, group);
        if (target < 0) return;
        DiagLog.log("carUI jumpGroup: from index " + current + " to " + target + " ("
                + StationLibrary.GROUPS[group][1] + ", " + stations.get(target).name
                + (target == r ? ", last played" : ", first") + ")");
        if (player.getMediaItemCount() == stations.size()) {
            player.seekToDefaultPosition(target);
        } else {
            player.setMediaItems(fullPlaylist(), target, 0L);
        }
        player.prepare();
        player.play();
        showNotice(StationLibrary.GROUPS[group][1]);
    }

    /**
     * The stations in the current band filter, in the order the car steps
     * through them: AM and FM by real broadcast frequency (lowest first,
     * mixing regions - like tuning a real radio), with stations on the same
     * frequency kept in dial order; DAB/Internet, which have no frequency,
     * as all the DAB stations A-Z then all the Internet ones A-Z. Indices
     * into {@code stations}.
     */
    private List<Integer> bandOrder() {
        List<Integer> band = new ArrayList<>();
        if (carBandFilter == null || stations == null) return band;
        for (int i = 0; i < stations.size(); i++) {
            if (carFilterBandOf(stations.get(i)).equals(carBandFilter)) band.add(i);
        }
        if ("am".equals(carBandFilter) || "fm".equals(carBandFilter)) {
            // Stable sort, so equal frequencies keep their dial order.
            java.util.Collections.sort(band, (a, b) -> {
                Double fa = StationLibrary.realFreqValue(stations.get(a));
                Double fb = StationLibrary.realFreqValue(stations.get(b));
                return Double.compare(fa == null ? 0 : fa, fb == null ? 0 : fb);
            });
        } else {
            // DAB/Internet: all DAB stations first, then Internet, each
            // alphabetical by name (ignoring case).
            java.util.Collections.sort(band, (a, b) -> {
                boolean da = StationLibrary.realBand(stations.get(a)).equals("dab");
                boolean db = StationLibrary.realBand(stations.get(b)).equals("dab");
                if (da != db) return da ? -1 : 1;
                return stations.get(a).name.compareToIgnoreCase(stations.get(b).name);
            });
        }
        return band;
    }

    /**
     * The order of the station list in Android Auto's browse screen: dial
     * order, unless one of your lists is on and set to A to Z or by frequency
     * (AM, then FM, then DAB, then Internet, each low to high / A to Z).
     * On Normal, next/previous follow this same order (see stepWithinList).
     */
    private List<StationLibrary.Station> browseOrder() {
        UserStations.Showing carList = UserStations.carShowing();
        if (carList != null) {
            // The list's stations first (in its order), then any categories
            // shown with it, in dial order.
            java.util.Set<String> inList = new java.util.HashSet<>(carList.stations);
            List<StationLibrary.Station> mine = new ArrayList<>(), rest = new ArrayList<>();
            for (StationLibrary.Station st : stations) (inList.contains(st.name) ? mine : rest).add(st);
            mine = sortedForList(mine, carList.sort);
            mine.addAll(rest);
            return mine;
        }
        return new ArrayList<>(stations);
    }

    private static List<StationLibrary.Station> sortedForList(List<StationLibrary.Station> in, String sort) {
        List<StationLibrary.Station> out = new ArrayList<>(in);
        if ("az".equals(sort)) {
            java.util.Collections.sort(out, (a, b) -> a.name.compareToIgnoreCase(b.name));
        } else if ("freq".equals(sort)) {
            java.util.Map<String, Integer> rank = new java.util.HashMap<>();
            rank.put("am", 0); rank.put("fm", 1); rank.put("dab", 2); rank.put("net", 3);
            java.util.Collections.sort(out, (a, b) -> {
                int c = Integer.compare(rank.get(StationLibrary.realBand(a)), rank.get(StationLibrary.realBand(b)));
                if (c != 0) return c;
                Double fa = StationLibrary.realFreqValue(a), fb = StationLibrary.realFreqValue(b);
                c = Double.compare(fa == null ? 0 : fa, fb == null ? 0 : fb);
                return c != 0 ? c : a.name.compareToIgnoreCase(b.name);
            });
        }
        return out;
    }

    /**
     * With one of your lists on, the double arrows move between sections: the
     * list itself first, then each category shown with it (its stations that
     * aren't in the list), in dial order, wrapping round. Each section opens
     * on the last station played in it, or its first. Sections with nothing
     * showing are skipped. With only the list showing, the sections are the
     * categories of its stations instead (thirds if they're all in one).
     */
    private void jumpListSection(int direction) {
        UserStations.Showing carList = UserStations.carShowing();
        if (carList == null) return;
        String listName = carList.name;
        java.util.Set<String> inList = new java.util.HashSet<>(carList.stations);
        List<String> labels = new ArrayList<>();
        List<List<Integer>> secs = new ArrayList<>();
        List<Integer> first = new ArrayList<>();
        for (int i = 0; i < stations.size(); i++) if (inList.contains(stations.get(i).name)) first.add(i);
        if (!first.isEmpty()) { labels.add(listName); secs.add(first); }
        for (int g = 0; g < StationLibrary.GROUPS.length; g++) {
            List<Integer> sec = new ArrayList<>();
            for (int i = 0; i < stations.size(); i++) {
                StationLibrary.Station st = stations.get(i);
                if (!inList.contains(st.name) && StationLibrary.groupIndexFor(st.freq) == g) sec.add(i);
            }
            if (!sec.isEmpty()) { labels.add(StationLibrary.GROUPS[g][1]); secs.add(sec); }
        }
        if (secs.isEmpty()) return;
        // Only the chosen stations showing: go category by category through
        // them (Sport, Talk, NSW ...), skipping categories with none chosen.
        // Thirds only if they're all in one category.
        boolean byGroup = false;
        if (secs.size() == 1 && !first.isEmpty()) {
            List<String> gLabels = new ArrayList<>();
            List<List<Integer>> gSecs = new ArrayList<>();
            for (int g = 0; g < StationLibrary.GROUPS.length; g++) {
                List<Integer> sec = new ArrayList<>();
                for (int i : first) if (StationLibrary.groupIndexFor(stations.get(i).freq) == g) sec.add(i);
                if (!sec.isEmpty()) { gLabels.add(StationLibrary.GROUPS[g][1]); gSecs.add(sec); }
            }
            if (gSecs.size() > 1) { labels = gLabels; secs = gSecs; byGroup = true; }
        }
        if (secs.size() == 1) { jumpListThird(secs.get(0), direction); return; }
        int current = currentStationIndex();
        int here = 0;
        for (int k = 0; k < secs.size(); k++) if (secs.get(k).contains(current)) { here = k; break; }
        int n = secs.size();
        int target = ((here + direction) % n + n) % n;
        List<Integer> sec = secs.get(target);
        String key = KEY_LAST_IN_GROUP_PREFIX + (!byGroup && target == 0 && !first.isEmpty() ? "list:" + listName : labels.get(target));
        int r = indexOfStationNamed(getSharedPreferences(PREFS, MODE_PRIVATE).getString(key, null));
        int idx = sec.contains(r) ? r : sec.get(0);
        DiagLog.log("carUI jumpListSection: " + labels.get(here) + " -> " + labels.get(target)
                + " (" + stations.get(idx).name + (idx == r ? ", last played" : ", first") + ")");
        if (idx != current) tuneTo(idx);
        showNotice(labels.get(target));
    }

    /**
     * browseOrder() as indices into {@code stations}, so stepping can follow
     * the list's own order (A to Z or real frequency) instead of the dial.
     */
    private List<Integer> listOrder() {
        List<Integer> out = new ArrayList<>();
        java.util.Map<String, Integer> at = new java.util.HashMap<>();
        for (int i = 0; i < stations.size(); i++) at.put(stations.get(i).name, i);
        for (StationLibrary.Station st : browseOrder()) {
            Integer i = at.get(st.name);
            if (i != null) out.add(i);
        }
        return out;
    }

    /**
     * On Normal with one of your lists showing in the car, next/previous
     * step through the list in the order it's sorted (so a list set to "by
     * frequency" goes AM low to high, then FM, then DAB, then Internet),
     * wrapping round, instead of dial order. Returns false - "step normally" -
     * when no list is showing or a band filter is on.
     */
    private boolean stepWithinList(int direction) {
        if (carBandFilter != null || stations == null || stations.isEmpty()) return false;
        if (UserStations.carShowing() == null) return false;
        List<Integer> order = categoryStepOrder();
        boolean byGroup = order != null;
        if (!byGroup) order = listOrder();
        int n = order.size();
        if (n == 0) return false;
        int current = currentStationIndex();
        int p = order.indexOf(current);
        int idx = p < 0 ? order.get(direction > 0 ? 0 : n - 1) : order.get(((p + direction) % n + n) % n);
        DiagLog.log("carUI step list" + (byGroup ? " (by category)" : "") + ": "
                + (current >= 0 ? stations.get(current).name : "?")
                + " -> " + stations.get(idx).name + " [" + stations.get(idx).real + "]");
        if (idx != current) tuneTo(idx);
        // Name the category when next/previous crosses into a new one.
        if (byGroup && current >= 0) {
            int gFrom = StationLibrary.groupIndexFor(stations.get(current).freq);
            int gTo = StationLibrary.groupIndexFor(stations.get(idx).freq);
            if (gFrom != gTo) showNotice(StationLibrary.GROUPS[gTo][1]);
        }
        return true;
    }

    /**
     * With only your chosen stations showing and them spread over more than
     * one category, next/previous go category by category (in dial order,
     * the same order as the double arrows), each category's stations by
     * real frequency, so a category jump isn't undone by the next step.
     * Null when that doesn't apply (categories shown with the list, or all
     * chosen stations in one category): then the list's own order is used.
     */
    private List<Integer> categoryStepOrder() {
        UserStations.Showing carList = UserStations.carShowing();
        if (carList == null) return null;
        java.util.Set<String> inList = new java.util.HashSet<>(carList.stations);
        for (StationLibrary.Station st : stations) if (!inList.contains(st.name)) return null;
        // Inside each category always by real frequency (AM, FM, DAB,
        // Internet, low to high / A to Z), whatever the list's own sort.
        java.util.Map<String, Integer> at = new java.util.HashMap<>();
        for (int i = 0; i < stations.size(); i++) at.put(stations.get(i).name, i);
        List<Integer> sorted = new ArrayList<>();
        for (StationLibrary.Station st : sortedForList(stations, "freq")) sorted.add(at.get(st.name));
        List<Integer> out = new ArrayList<>();
        int groupsUsed = 0;
        for (int g = 0; g < StationLibrary.GROUPS.length; g++) {
            int before = out.size();
            for (int i : sorted) if (StationLibrary.groupIndexFor(stations.get(i).freq) == g) out.add(i);
            if (out.size() > before) groupsUsed++;
        }
        return groupsUsed > 1 ? out : null;
    }

    /**
     * When your list is the only section (no categories ticked with it), the
     * double arrows jump through it in thirds, in the list's own order:
     * start -> 1/3 -> 2/3 -> back to the start, like AM/FM mode. -1 from
     * partway through a third goes to that third's start first.
     */
    private void jumpListThird(List<Integer> sec, int direction) {
        List<Integer> order = new ArrayList<>();
        for (int i : listOrder()) if (sec.contains(i)) order.add(i);
        int n = order.size();
        if (n == 0) return;
        int current = currentStationIndex();
        int p = order.indexOf(current);
        int sections = Math.min(3, n);
        int[] starts = new int[sections];
        for (int k = 0; k < sections; k++) starts[k] = k * n / sections;
        int target;
        int s = 0;
        if (p < 0) {
            target = 0;
        } else {
            for (int k = 0; k < sections; k++) if (starts[k] <= p) s = k;
            target = (direction < 0 && p != starts[s]) ? s
                    : ((s + direction) % sections + sections) % sections;
        }
        int idx = order.get(starts[target]);
        DiagLog.log("carUI jumpListThird: section " + (s + 1) + "/" + sections + " -> " + (target + 1)
                + "/" + sections + " (" + stations.get(idx).name + ")");
        if (idx != current) tuneTo(idx);
        // Name the category of the station landed on (the list's thirds
        // aren't categories, so "1/3" meant little in the car).
        showNotice(StationLibrary.GROUPS[StationLibrary.groupIndexFor(stations.get(idx).freq)][1]);
    }

    /** Whether any showing station is in this car band ("am", "fm" or "dabnet"). */
    private boolean bandHasStations(String band) {
        if (stations == null) return false;
        for (StationLibrary.Station st : stations) if (carFilterBandOf(st).equals(band)) return true;
        return false;
    }

    private void tuneTo(int idx) {
        if (player.getMediaItemCount() == stations.size()) {
            player.seekToDefaultPosition(idx);
        } else {
            player.setMediaItems(fullPlaylist(), idx, 0L);
        }
        player.prepare();
        player.play();
    }

    /**
     * Jumps to the first station of the current band filter - the lowest
     * frequency for AM/FM, the first on the dial for DAB/Internet. Used when
     * a band is picked with the band button.
     */
    private void jumpBandStart() {
        List<Integer> band = bandOrder();
        if (band.isEmpty()) return;
        int idx = band.get(0);
        DiagLog.log("carUI jumpBandStart: " + carBandFilter + " from index "
                + currentStationIndex() + " to " + idx + " (" + stations.get(idx).name + ")");
        tuneTo(idx);
    }

    /**
     * Picking a band with the band button: go back to the last station
     * tuned in that band - on the phone or in the car (see BandMemory) -
     * like a real radio remembering where each band was. For the combined
     * DAB/Internet band, whichever of the last DAB and last Internet station
     * was played more recently (the other one if that station is gone). If
     * nothing in the band has been played yet, go to its first station.
     */
    private void jumpBandRemembered() {
        if (carBandFilter == null || stations == null) return;
        String[] slots;
        if ("dabnet".equals(carBandFilter)) {
            boolean dabNewer = BandMemory.at(this, "dab") >= BandMemory.at(this, "net");
            slots = dabNewer ? new String[]{"dab", "net"} : new String[]{"net", "dab"};
        } else {
            slots = new String[]{carBandFilter};
        }
        for (String slot : slots) {
            int idx = indexOfStationNamed(BandMemory.name(this, slot));
            if (idx >= 0 && carFilterBandOf(stations.get(idx)).equals(carBandFilter)) {
                DiagLog.log("carUI jumpBandRemembered: " + carBandFilter + " (" + slot + ") from index "
                        + currentStationIndex() + " to " + idx + " (" + stations.get(idx).name + ")");
                if (idx != currentStationIndex()) tuneTo(idx);
                return;
            }
        }
        jumpBandStart();
    }

    private int indexOfStationNamed(String name) {
        if (name == null || stations == null) return -1;
        for (int i = 0; i < stations.size(); i++) {
            if (name.equals(stations.get(i).name)) return i;
        }
        return -1;
    }

    /**
     * With a band filter on, the double arrows move through that band in
     * thirds: the band's stations (in bandOrder) are split into three
     * sections, and +1 jumps to the start of the next section (start -> 1/3
     * -> 2/3 -> back to the start), -1 to the previous one. Like "previous
     * track", -1 from partway through a section goes to that section's own
     * start first. Bands with fewer than three stations just use fewer
     * sections.
     */
    private void jumpBandThird(int direction) {
        List<Integer> band = bandOrder();
        int n = band.size();
        if (n == 0) return;
        int current = currentStationIndex();
        int p = band.indexOf(current);
        if (p < 0) { // not on a station in this band - just go to its start
            jumpBandStart();
            return;
        }
        int sections = Math.min(3, n);
        int[] starts = new int[sections];
        for (int k = 0; k < sections; k++) starts[k] = k * n / sections;
        int s = 0;
        for (int k = 0; k < sections; k++) if (starts[k] <= p) s = k;
        int target;
        if (direction < 0 && p != starts[s]) {
            target = s;
        } else {
            target = ((s + direction) % sections + sections) % sections;
        }
        int idx = band.get(starts[target]);
        DiagLog.log("carUI jumpBandThird: " + carBandFilter + " section " + (s + 1) + "/" + sections
                + " -> " + (target + 1) + "/" + sections + ", index " + current + " -> " + idx
                + " (" + stations.get(idx).name + ")");
        tuneTo(idx);
        String bandName = "am".equals(carBandFilter) ? "AM" : "fm".equals(carBandFilter) ? "FM" : "DAB+ & Internet";
        showNotice(bandName + " · " + (target + 1) + "/" + sections);
    }

    /**
     * Steps to the next (direction +1) or previous (-1) station in the
     * current band (in bandOrder - so by real frequency for AM/FM), wrapping
     * past either end. Returns false - meaning "step normally, no filter is
     * on" - when there's no band filter active.
     */
    private boolean stepWithinBand(int direction) {
        if (carBandFilter == null || stations == null || stations.isEmpty()) return false;
        List<Integer> band = bandOrder();
        int n = band.size();
        if (n == 0) return false;
        int current = currentStationIndex();
        int p = band.indexOf(current);
        int idx;
        if (p < 0) {
            idx = band.get(direction > 0 ? 0 : n - 1); // off-band: start from the end you're heading into
        } else {
            idx = band.get(((p + direction) % n + n) % n);
        }
        DiagLog.log("carUI step " + carBandFilter + ": " + (current >= 0 ? stations.get(current).name : "?")
                + " -> " + stations.get(idx).name + " [" + stations.get(idx).real + "]");
        if (idx != current) tuneTo(idx);   // the only station in the band: stay on it
        return true;
    }

    /**
     * The Now Playing screen's custom buttons: the two group-jump buttons,
     * then ONE band button that cycles AM -> FM -> DAB/Internet -> Normal.
     * Its icon is four blocks in a row (AM, FM, DAB, Normal); the solid one
     * is the current mode, the rest are hollow. One button instead of three
     * because the Mazda only showed some of them on the main row - the rest
     * were tucked behind the "more" menu.
     */
    private ImmutableList<CommandButton> customLayout() {
        int icon;
        String label;
        if ("am".equals(carBandFilter)) {
            icon = R.drawable.ic_band_mode_am; label = "Band: AM";
        } else if ("fm".equals(carBandFilter)) {
            icon = R.drawable.ic_band_mode_fm; label = "Band: FM";
        } else if ("dabnet".equals(carBandFilter)) {
            icon = R.drawable.ic_band_mode_dab; label = "Band: DAB/Internet";
        } else {
            icon = R.drawable.ic_band_mode_normal; label = "Band: Normal";
        }
        return ImmutableList.<CommandButton>builder()
                .addAll(groupButtons)
                .add(new CommandButton.Builder()
                        .setDisplayName(label)
                        .setIconResId(icon)
                        .setSessionCommand(bandAmfmCommand)
                        .build())
                .build();
    }

    private void refreshCustomLayout() {
        DiagLog.log("carUI refreshCustomLayout: session=" + (mediaLibrarySession != null)
                + " carBandFilter=" + carBandFilter);
        if (mediaLibrarySession != null) mediaLibrarySession.setCustomLayout(customLayout());
    }

    private static MediaItem buildMediaItem(StationLibrary.Station s) {
        // e.g. "1269 AM · 2SM 1269 · NSW": real frequency first, so Now
        // Playing shows it the same prominent way the phone's dial does,
        // then the name, then the state or country.
        String title = s.real + " \u00b7 " + s.name + (s.region.isEmpty() ? "" : " \u00b7 " + s.region);
        MediaItem.Builder builder = new MediaItem.Builder()
                .setMediaId(mediaIdFor(s))
                .setUri(s.url)
                .setRequestMetadata(new MediaItem.RequestMetadata.Builder()
                        .setMediaUri(Uri.parse(s.url))
                        .build())
                .setMediaMetadata(new MediaMetadata.Builder()
                        .setTitle(title)
                        // Second line in the car: the station's group (Sport,
                        // Talk, NSW (and ACT), ...), so you always know where
                        // you are on the dial.
                        .setArtist(StationLibrary.GROUPS[StationLibrary.groupIndexFor(s.freq)][1])
                        .setSubtitle(StationLibrary.GROUPS[StationLibrary.groupIndexFor(s.freq)][1])
                        .setAlbumTitle("Radio Wavehopper")
                        // Station logo - see StationArtworkProvider.
                        .setArtworkUri(StationArtworkProvider.uriFor(s))
                        .setIsBrowsable(false)
                        .setIsPlayable(true)
                        .build());
        // Same mis-detection workaround as PlaybackService - null for every
        // station except the handful that need a pinned MIME type.
        if (s.mimeType != null) builder.setMimeType(s.mimeType);
        return builder.build();
    }

    /** Song titles for stations whose stream has none (BBC, status pages) - see BroadcasterNowPlaying. */
    private BroadcasterNowPlaying broadcasterNowPlaying;

    @Override
    public void onCreate() {
        super.onCreate();
        DiagLog.init(this); // in case the car binds here before PlaybackService has started
        broadcasterNowPlaying = new BroadcasterNowPlaying("carUI",
                new BroadcasterNowPlaying.Source() {
                    @Override public String url() {
                        StationLibrary.Station s = currentStationAnywhere();
                        return s == null ? null : s.url;
                    }
                    @Override public String name() {
                        StationLibrary.Station s = currentStationAnywhere();
                        return s == null ? "" : s.name;
                    }
                    @Override public boolean playing() { return player != null && player.isPlaying(); }
                },
                (artist, title) -> onStreamSong(artist, title));
        broadcasterNowPlaying.start();
        instance = this;
        UserStations.ensure(this);
        initializeStations();
        migrateSavedStation();

        // Same fix as PlaybackService (the phone) - several of these
        // relay/aggregator stations reject ExoPlayer's default generic
        // User-Agent with ERROR_CODE_IO_BAD_HTTP_STATUS, and some are
        // redirect chains that hop between http and https.
        // Same OkHttp-based client as PlaybackService uses now - see the
        // comment there for why: the default HttpURLConnection-based client
        // is the one concrete difference we've found between the ad-stitched
        // StreamTheWorld stations working (browser, WebView, RadioDroid -
        // all OkHttp or an equivalent modern client) and not working (us).
        OkHttpClient okHttpClient = new OkHttpClient.Builder().build();
        // Per-host User-Agent - see StreamHeaders. No setUserAgent() on the
        // factory, because that would silently override it.
        OkHttpDataSource.Factory httpDataSourceFactory = new OkHttpDataSource.Factory(okHttpClient);
        ResolvingDataSource.Factory userAgentFactory = new ResolvingDataSource.Factory(
                httpDataSourceFactory,
                dataSpec -> dataSpec.withAdditionalHeaders(java.util.Collections.singletonMap(
                        "User-Agent", StreamHeaders.userAgentFor(dataSpec.uri))));
        DataSource.Factory dataSourceFactory = new DefaultDataSource.Factory(this, userAgentFactory);

        // Stream "now playing" tags (Icecast StreamTitle, HLS ID3) are read,
        // but never passed to the car as they come: many streams resend them
        // every few seconds, and each change made Android Auto redraw Now
        // Playing (the background "flashed"). Instead onMetadata picks out the
        // song, and the car is told only when the song really changes - at
        // most every SONG_MIN_GAP_MS - as the second line under the station.
        DefaultRenderersFactory renderersFactory = new DefaultRenderersFactory(this);
        player = new ExoPlayer.Builder(this, renderersFactory)
                .setMediaSourceFactory(new DefaultMediaSourceFactory(dataSourceFactory))
                .build();
        // Hold the CPU and Wi-Fi awake while playing, so streams from distant
        // servers don't drop out when the phone's screen is off (Wi-Fi
        // power-save otherwise starves them). Media3 releases both when paused.
        player.setWakeMode(C.WAKE_MODE_NETWORK);
        // Let ExoPlayer request/abandon Android audio focus automatically.
        // This is what keeps the car's playback and the phone WebView's
        // <audio> playback from fighting over the speaker — see the class
        // Javadoc above for the full picture.
        player.setAudioAttributes(
                new AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .build(),
                /* handleAudioFocus= */ true);
        // Pause when the audio output goes away - Bluetooth or the car
        // disconnecting, headphones unplugged - instead of carrying on out of
        // the phone's speaker (Android's "audio becoming noisy" event).
        // Pressing play afterwards comes back live (see LiveResume).
        player.setHandleAudioBecomingNoisy(true);

        // Wrap around in both directions, same as the phone UI's prev/next
        // arrows — with REPEAT_MODE_ALL, ExoPlayer always reports a next and
        // a previous item available, so Android Auto's skip-next/skip-previous
        // transport buttons (the car's "up"/"down" controls) never grey out,
        // even at the first or last station in the list.
        player.setRepeatMode(Player.REPEAT_MODE_ALL);

        // Give this native engine the same resilience the phone/web player
        // already has: a station that errors out (dead relay, dropped
        // connection, bad stream) doesn't just sit there silent — it logs
        // *why* (visible in Logcat under this tag) and moves on to the next
        // station, same as a skip-next tap. Capped at 5 in a row so a bad
        // run of stations can't spin forever; it resets back to 0 the
        // moment something actually starts playing.
        player.addListener(new Player.Listener() {
            // Back to live after a pause - see LiveResume. Seeking (not
            // stop()) keeps the car on Now Playing, as in reconnectCurrentStation.
            @Override
            public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) {
                // Paused on purpose (car or phone button): nothing to rescue.
                if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) {
                    carStartHandler.removeCallbacks(carStartCheck);
                }
                if (liveResume.onPlayWhenReadyChanged(playWhenReady)) jumpToLive();
            }

            @Override
            public void onPlaybackSuppressionReasonChanged(int suppressionReason) {
                if (liveResume.onSuppressionChanged(
                        suppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE,
                        player.getPlayWhenReady())) {
                    jumpToLive();
                }
            }

            @Override
            public void onPlaybackStateChanged(int playbackState) {
                boolean wasIdle = lastPlaybackState == Player.STATE_IDLE;
                lastPlaybackState = playbackState;
                if (liveResume.onStateChanged(playbackState == Player.STATE_IDLE, wasIdle,
                        player.getPlayWhenReady())) {
                    jumpToLive();
                }
            }

            @Override
            public void onPlayerError(@NonNull PlaybackException error) {
                // Fell behind a live HLS station's window (see PlaybackService):
                // jump back to live on the same station rather than skipping
                // to the next one.
                if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW
                        && behindLiveRecoveryAllowed()) {
                    Log.w(TAG, "Fell behind the live window - jumping back to live");
                    player.seekToDefaultPosition();
                    player.prepare();
                    return;
                }
                MediaItem current = player.getCurrentMediaItem();
                String stationId = current != null ? current.mediaId : "unknown";
                Log.e(TAG, "Playback error on " + stationId + ": "
                        + error.getErrorCodeName() + " - " + error.getMessage(), error);
                int idx = currentStationIndex();
                DiagLog.log("carUI ERROR " + (stations != null && idx >= 0 && idx < stations.size()
                        ? stations.get(idx).name : stationId)
                        + ": " + error.getErrorCodeName() + " - " + error.getMessage());

                // Stay on the station that failed (it may be offline, or need
                // a VPN) and let the car show the error, rather than skipping
                // to the next station on its own. Pressing play tries it
                // again; next/previous move on.
            }

            @Override
            public void onMediaItemTransition(@Nullable MediaItem mediaItem, int reason) {
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
                        && lastStationIndex >= 0
                        && lastStationIndex < player.getMediaItemCount()) {
                    long now = android.os.SystemClock.elapsedRealtime();
                    if (now - endedReconnectWindowStartMs > ENDED_RECONNECT_WINDOW_MS) {
                        endedReconnectWindowStartMs = now;
                        endedReconnectCount = 0;
                    }
                    if (++endedReconnectCount <= MAX_ENDED_RECONNECTS_PER_WINDOW) {
                        Log.w(TAG, "Live stream at index " + lastStationIndex
                                + " ended (server closed the connection) - reconnecting "
                                + "instead of auto-advancing.");
                        player.seekToDefaultPosition(lastStationIndex);
                        player.prepare();
                        player.play();
                        return; // still on lastStationIndex (and still the saved station)
                    }
                    Log.e(TAG, "Station at index " + lastStationIndex
                            + " keeps ending immediately; letting it advance.");
                }
                if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                    // A user/controller pick or skip - fresh budget.
                    endedReconnectCount = 0;
                    endedReconnectWindowStartMs = android.os.SystemClock.elapsedRealtime();
                }
                liveResume.reset();
                clearCarSong();
                if (broadcasterNowPlaying != null) broadcasterNowPlaying.kick();
                lastStationIndex = player.getCurrentMediaItemIndex();
                // New station: the watchdog starts fresh and gives it time to
                // tune in before treating buffering as a stall.
                lastKnownPositionMs = -1;
                stallPollCount = 0;
                currentStationHasPlayed = false;
                // With a filter on, follow wherever you just went (e.g. a
                // station picked from browse, or by voice) instead of letting
                // the old filter immediately skip away from it on the next
                // next/previous press.
                int st = mediaItem != null ? indexOfStation(mediaItem.mediaId) : -1;
                if (carBandFilter != null && st >= 0) {
                    String newBand = carFilterBandOf(stations.get(st));
                    if (!newBand.equals(carBandFilter)) {
                        carBandFilter = newBand;
                        refreshCustomLayout();
                    }
                }
                mirrorToPhoneWidget();
                // Remember it for the next time the car connects - and, in
                // the memory shared with the phone, as the last station in
                // its band (AM, FM, DAB or Internet) for the band button.
                // Only while actually in the car: this service also starts
                // (and loads a station) whenever the phone app opens, and that
                // must not overwrite the car's own last station.
                boolean inCar = carConnected();
                if (inCar) usedInCar = true;
                if (inCar && mediaItem != null && !mediaItem.mediaId.isEmpty()) {
                    getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                            .putString(KEY_LAST_STATION, mediaItem.mediaId)
                            .putLong(KEY_LAST_STATION_AT, System.currentTimeMillis())
                            .apply();
                }
                if (inCar && mediaItem != null && !mediaItem.mediaId.isEmpty()) {
                    if (st >= 0) {
                        StationLibrary.Station s = stations.get(st);
                        BandMemory.remember(RadioLibraryService.this, StationLibrary.realBand(s), s.name);
                        // And the last station in its group, for the double
                        // arrows on All stations.
                        UserStations.Showing cl = UserStations.carShowing();
                        if (cl != null && cl.stations.contains(s.name)) {
                            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                                    .putString(KEY_LAST_IN_GROUP_PREFIX + "list:" + cl.name, s.name).apply();
                        }
                        int g = StationLibrary.groupIndexFor(s.freq);
                        if (g >= 0 && g < StationLibrary.GROUPS.length) {
                            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                                    .putString(KEY_LAST_IN_GROUP_PREFIX + StationLibrary.GROUPS[g][1], s.name)
                                    .apply();
                        }
                    }
                }
            }

            @Override
            public void onMetadata(@NonNull androidx.media3.common.Metadata metadata) {
                // Tidied by SongText: web codes like "&amp;", repeats, programme
                // codes, automation messages and the station's own name.
                String name = (currentStationAnywhere() != null ? currentStationAnywhere().name : "");
                String[] song = null;
                String tagArtist = null, tagTitle = null;
                for (int i = 0; i < metadata.length(); i++) {
                    androidx.media3.common.Metadata.Entry e = metadata.get(i);
                    if (e instanceof androidx.media3.extractor.metadata.icy.IcyInfo) {
                        String t = ((androidx.media3.extractor.metadata.icy.IcyInfo) e).title;
                        if (t != null && !t.trim().isEmpty()) song = SongText.fromIcy(t, name);
                    } else if (e instanceof androidx.media3.extractor.metadata.id3.TextInformationFrame) {
                        androidx.media3.extractor.metadata.id3.TextInformationFrame f = (androidx.media3.extractor.metadata.id3.TextInformationFrame) e;
                        if ("TIT2".equals(f.id)) tagTitle = (f.values.isEmpty() ? "" : f.values.get(0));
                        else if ("TPE1".equals(f.id)) tagArtist = (f.values.isEmpty() ? "" : f.values.get(0));
                    }
                }
                if (song == null && tagTitle != null) song = SongText.fromTags(tagArtist, tagTitle, name);
                if (song != null && broadcasterNowPlaying != null) song = broadcasterNowPlaying.ordered(song);   // "Title - Artist" stations
                if (song != null) {
                    // Lookup-first stations keep it as a backup (see BroadcasterNowPlaying.streamSong).
                    if (broadcasterNowPlaying != null && !broadcasterNowPlaying.streamSong(song[0], song[1])) return;
                    onStreamSong(song[0], song[1]);
                }
            }

            @Override
            public void onIsPlayingChanged(boolean isPlaying) {
                if (isPlaying && carConnected()) usedInCar = true;
                phoneHandOffHandler.removeCallbacks(phoneHandOffCheck);
                if (isPlaying && !carConnected()) phoneHandOffHandler.postDelayed(phoneHandOffCheck, 3000);
                mirrorToPhoneWidget();
                if (isPlaying) {
                    cancelPhoneSleepTimer();
                    currentStationHasPlayed = true;
                    lastKnownPositionMs = -1;
                    stallPollCount = 0;
                    stallWatchdogHandler.removeCallbacks(stallWatchdogTick);
                    stallWatchdogHandler.postDelayed(stallWatchdogTick, STALL_POLL_INTERVAL_MS);
                } else if (!player.getPlayWhenReady()) {
                    // Only a real pause/stop turns the watchdog off. A dead
                    // stream (BUFFERING/ENDED with playWhenReady still true)
                    // is exactly what it's there to catch.
                    stallWatchdogHandler.removeCallbacks(stallWatchdogTick);
                }
            }
        });

        groupButtons = ImmutableList.of(
                new CommandButton.Builder()
                        .setDisplayName("Previous group")
                        .setIconResId(R.drawable.ic_group_prev)
                        .setSessionCommand(prevGroupCommand)
                        .build(),
                new CommandButton.Builder()
                        .setDisplayName("Next group")
                        .setIconResId(R.drawable.ic_group_next)
                        .setSessionCommand(nextGroupCommand)
                        .build());

        MediaLibrarySession.Callback callback = new MediaLibrarySession.Callback() {
            // Allow the two group commands on top of the usual ones.
            @NonNull
            @Override
            public MediaSession.ConnectionResult onConnect(
                    @NonNull MediaSession session,
                    @NonNull MediaSession.ControllerInfo controller) {
                MediaSession.ConnectionResult defaults =
                        MediaLibrarySession.Callback.super.onConnect(session, controller);
                SessionCommands commands = defaults.availableSessionCommands.buildUpon()
                        .add(prevGroupCommand)
                        .add(nextGroupCommand)
                        .add(bandAmfmCommand)
                        .add(bandDabnetCommand)
                        .add(bandAllCommand)
                        .build();
                if (ANDROID_AUTO.equals(controller.getPackageName())) {
                    refreshStationsForCar();
                    loadStationIfEmpty();
                    // Log the car's screen updates afresh for this connection
                    // (otherwise a station already used on an earlier drive
                    // may have used up its 25 lines).
                    resetCarLog();
                }
                DiagLog.log("carUI onConnect: controller=" + controller.getPackageName()
                        + " trusted=" + controller.isTrusted()
                        + " legacy=" + controller.getControllerVersion());
                try {
                    return MediaSession.ConnectionResult.accept(commands, defaults.availablePlayerCommands);
                } catch (Throwable t) {
                    DiagLog.log("carUI onConnect THREW: " + android.util.Log.getStackTraceString(t));
                    throw t;
                }
            }

            @Override
            public void onPostConnect(
                    @NonNull MediaSession session,
                    @NonNull MediaSession.ControllerInfo controller) {
                DiagLog.log("carUI onPostConnect ENTERED: controller=" + controller.getPackageName());
                try {
                    ImmutableList<CommandButton> layout = customLayout();
                    DiagLog.log("carUI onPostConnect: controller=" + controller.getPackageName()
                            + " customLayout size=" + layout.size());
                    session.setCustomLayout(controller, layout);
                } catch (Throwable t) {
                    DiagLog.log("carUI onPostConnect THREW: " + android.util.Log.getStackTraceString(t));
                }
            }

            @Override
            public void onDisconnected(
                    @NonNull MediaSession session,
                    @NonNull MediaSession.ControllerInfo controller) {
                DiagLog.log("carUI onDisconnected: controller=" + controller.getPackageName()
                        + " trusted=" + controller.isTrusted());
                if (ANDROID_AUTO.equals(controller.getPackageName())) {
                    // Once the session has finished dropping it, check whether
                    // the car is really gone, and if so hand back to the phone.
                    new android.os.Handler(android.os.Looper.getMainLooper())
                            .postDelayed(RadioLibraryService::handBackToPhone, 1500);
                }
            }

            @NonNull
            @Override
            public ListenableFuture<SessionResult> onCustomCommand(
                    @NonNull MediaSession session,
                    @NonNull MediaSession.ControllerInfo controller,
                    @NonNull SessionCommand customCommand,
                    @NonNull android.os.Bundle args) {
                if (CMD_NEXT_GROUP.equals(customCommand.customAction)) {
                    DiagLog.log("carUI CMD_NEXT_GROUP: carBandFilter=" + carBandFilter);
                    if (carBandFilter != null) jumpBandThird(1); else jumpGroup(1);
                    return Futures.immediateFuture(new SessionResult(SessionResult.RESULT_SUCCESS));
                }
                if (CMD_PREV_GROUP.equals(customCommand.customAction)) {
                    DiagLog.log("carUI CMD_PREV_GROUP: carBandFilter=" + carBandFilter);
                    if (carBandFilter != null) jumpBandThird(-1); else jumpGroup(-1);
                    return Futures.immediateFuture(new SessionResult(SessionResult.RESULT_SUCCESS));
                }
                if (CMD_BAND_AMFM.equals(customCommand.customAction)) {
                    // The single band button: each tap moves one step round
                    // AM -> FM -> DAB/Internet -> Normal -> AM. Landing on a
                    // band goes back to the last station you played in it
                    // (or its first station, the first time); landing on
                    // Normal leaves you where you are.
                    // Bands with no stations showing are skipped.
                    stepBand(1);
                    return Futures.immediateFuture(new SessionResult(SessionResult.RESULT_SUCCESS));
                }
                if (CMD_BAND_DABNET.equals(customCommand.customAction)) {
                    carBandFilter = "dabnet";
                    refreshCustomLayout();
                    return Futures.immediateFuture(new SessionResult(SessionResult.RESULT_SUCCESS));
                }
                if (CMD_BAND_ALL.equals(customCommand.customAction)) {
                    carBandFilter = null;
                    refreshCustomLayout();
                    return Futures.immediateFuture(new SessionResult(SessionResult.RESULT_SUCCESS));
                }
                return MediaLibrarySession.Callback.super.onCustomCommand(session, controller, customCommand, args);
            }

            @NonNull
            @Override
            public ListenableFuture<LibraryResult<MediaItem>> onGetLibraryRoot(
                    @NonNull MediaLibrarySession session,
                    @NonNull MediaSession.ControllerInfo browser,
                    @Nullable LibraryParams params) {
                DiagLog.log("carUI onGetLibraryRoot: controller=" + browser.getPackageName());
                if (ANDROID_AUTO.equals(browser.getPackageName())) watchForCarStarting();
                MediaItem rootItem = new MediaItem.Builder()
                        .setMediaId(ROOT_ID)
                        .setMediaMetadata(new MediaMetadata.Builder()
                                .setTitle("Radio Stations")
                                .setIsBrowsable(true)
                                .setIsPlayable(false)
                                .build())
                        .build();
                return Futures.immediateFuture(LibraryResult.ofItem(rootItem, params));
            }

            @NonNull
            @Override
            public ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> onGetChildren(
                    @NonNull MediaLibrarySession session,
                    @NonNull MediaSession.ControllerInfo browser,
                    @NonNull String parentId,
                    int page,
                    int pageSize,
                    @Nullable LibraryParams params) {
                List<MediaItem> stationItems = new ArrayList<>();
                for (StationLibrary.Station s : browseOrder()) {
                    stationItems.add(buildMediaItem(s));
                }
                DiagLog.log("carUI onGetChildren: controller=" + browser.getPackageName()
                        + " parent=" + parentId + " -> " + stationItems.size() + " stations");
                return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(stationItems), params));
            }

            @NonNull
            @Override
            public ListenableFuture<LibraryResult<MediaItem>> onGetItem(
                    @NonNull MediaLibrarySession session,
                    @NonNull MediaSession.ControllerInfo browser,
                    @NonNull String mediaId) {
                for (StationLibrary.Station s : stations) {
                    if (mediaId.equals(mediaIdFor(s))) {
                        return Futures.immediateFuture(LibraryResult.ofItem(buildMediaItem(s), null));
                    }
                }
                return Futures.immediateFuture(LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE));
            }

            @NonNull
            @Override
            public ListenableFuture<LibraryResult<Void>> onSearch(
                    @NonNull MediaLibrarySession session,
                    @NonNull MediaSession.ControllerInfo browser,
                    @NonNull String query,
                    @Nullable LibraryParams params) {
                // The car waits for this notification before it fetches
                // results. Without it, search (typed or voice) shows a
                // spinner forever. Notify even for zero results, so the car
                // can show "no results" instead of spinning.
                session.notifySearchResultChanged(browser, query, searchStations(query).size(), params);
                return Futures.immediateFuture(LibraryResult.ofVoid());
            }

            // When Android Auto (or any controller) asks to play one station —
            // selecting it from the browse list, or via search — this swaps
            // that single request out for the FULL ordered station playlist,
            // started at the selected station's position. That's what lets
            // the car's native skip-previous/skip-next transport buttons step
            // one station up or down, the same way the phone UI's ‹ › arrows
            // do, instead of only ever being able to play one isolated
            // station with no way to move to an adjacent one.
            @NonNull
            @Override
            public ListenableFuture<MediaSession.MediaItemsWithStartPosition> onSetMediaItems(
                    @NonNull MediaSession mediaSession,
                    @NonNull MediaSession.ControllerInfo controller,
                    @NonNull List<MediaItem> mediaItems,
                    int startIndex,
                    long startPositionMs) {
                if (mediaItems.size() == 1) {
                    MediaItem requested = mediaItems.get(0);
                    int idx = indexOfStation(requested.mediaId);
                    if (idx < 0) {
                        // No mediaId match - this is very likely a voice
                        // request ("tune to 2BRW"), which arrives with no
                        // mediaId at all, just this free-text search query.
                        String query = requested.requestMetadata != null
                                ? requested.requestMetadata.searchQuery : null;
                        idx = indexOfQuery(query);
                    }
                    if (idx >= 0) {
                        return Futures.immediateFuture(
                                new MediaSession.MediaItemsWithStartPosition(fullPlaylist(), idx, 0L));
                    }
                }
                return Futures.immediateFuture(
                        new MediaSession.MediaItemsWithStartPosition(mediaItems, startIndex, startPositionMs));
            }

            // Android asks this when the car (or the system media controls)
            // wants to resume "whatever was playing last" - e.g. getting
            // back in the car and starting the engine. Without it, the car
            // had nothing to resume and forgot the station.
            @NonNull
            @Override
            public ListenableFuture<MediaSession.MediaItemsWithStartPosition> onPlaybackResumption(
                    @NonNull MediaSession mediaSession,
                    @NonNull MediaSession.ControllerInfo controller) {
                MediaSession.MediaItemsWithStartPosition resume = resumeItems();
                DiagLog.log("carUI onPlaybackResumption: controller=" + controller.getPackageName()
                        + " -> index " + resume.startIndex);
                return Futures.immediateFuture(resume);
            }

            // Some Assistant / Android Auto versions route a voice "play X"
            // request through onAddMediaItems instead of (or before)
            // onSetMediaItems. Same resolution logic, so a voice request
            // lands correctly whichever path the car/phone combo uses.
            @NonNull
            @Override
            public ListenableFuture<List<MediaItem>> onAddMediaItems(
                    @NonNull MediaSession mediaSession,
                    @NonNull MediaSession.ControllerInfo controller,
                    @NonNull List<MediaItem> mediaItems) {
                List<MediaItem> resolved = new ArrayList<>();
                for (MediaItem item : mediaItems) {
                    int idx = indexOfStation(item.mediaId);
                    if (idx < 0) {
                        String query = item.requestMetadata != null
                                ? item.requestMetadata.searchQuery : null;
                        idx = indexOfQuery(query);
                    }
                    resolved.add(idx >= 0 ? buildMediaItem(stations.get(idx)) : item);
                }
                return Futures.immediateFuture(resolved);
            }

            @NonNull
            @Override
            public ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> onGetSearchResult(
                    @NonNull MediaLibrarySession session,
                    @NonNull MediaSession.ControllerInfo browser,
                    @NonNull String query,
                    int page,
                    int pageSize,
                    @Nullable LibraryParams params) {
                List<Integer> matches = searchStations(query);
                int from = Math.max(0, page) * Math.max(1, pageSize);
                int to = Math.min(matches.size(), from + Math.max(1, pageSize));
                List<MediaItem> results = new ArrayList<>();
                for (int i = from; i < to; i++) results.add(buildMediaItem(stations.get(matches.get(i))));
                return Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(results), params));
            }
        };

        // The session sees the player through this wrapper so that holding
        // the tune button on the steering wheel jumps groups. Many cars send
        // "fast forward" / "rewind" on a long press (instead of next/previous):
        // these change band (see seekForward/seekBack below). Live
        // radio can't really be fast-forwarded, so those commands are always
        // offered, and every command the car sends is logged to show what
        // this particular car does.
        Player sessionPlayer = new ForwardingPlayer(player) {
            // Holding next/previous on the steering wheel changes band
            // (forward / backward round AM -> FM -> DAB+ & Internet -> All).
            // The on-screen double arrows still jump groups or thirds.
            @Override
            public void seekForward() {
                DiagLog.log("carUI seekForward (hold next): band from " + carBandFilter);
                stepBand(1);
            }

            @Override
            public void seekBack() {
                DiagLog.log("carUI seekBack (hold previous): band from " + carBandFilter);
                stepBand(-1);
            }

            // Single-station next/previous: stepped by real band while a
            // filter is on (AM/FM, or DAB/Internet), station by station,
            // wrapping past either end of the whole dial - normal stepping
            // otherwise.
            @Override
            public void seekToNext() {
                DiagLog.log("carUI seekToNext: carBandFilter=" + carBandFilter);
                if (!stepWithinBand(1) && !stepWithinList(1)) super.seekToNext();
            }

            @Override
            public void seekToNextMediaItem() {
                DiagLog.log("carUI seekToNextMediaItem: carBandFilter=" + carBandFilter);
                if (!stepWithinBand(1) && !stepWithinList(1)) super.seekToNextMediaItem();
            }

            @Override
            public void seekToPrevious() {
                DiagLog.log("carUI seekToPrevious: carBandFilter=" + carBandFilter);
                if (!stepWithinBand(-1) && !stepWithinList(-1)) super.seekToPrevious();
            }

            @Override
            public void seekToPreviousMediaItem() {
                DiagLog.log("carUI seekToPreviousMediaItem: carBandFilter=" + carBandFilter);
                if (!stepWithinBand(-1) && !stepWithinList(-1)) super.seekToPreviousMediaItem();
            }

            // Always the station's own fixed details (name, real frequency,
            // group, logo), never anything the stream sends - so Now Playing
            // stays still instead of redrawing.
            @NonNull
            @Override
            public MediaMetadata getMediaMetadata() {
                MediaItem item = getCurrentMediaItem();
                if (item == null) return super.getMediaMetadata();
                // The song playing, if the stream sends it, replaces the group
                // as the second line; the title (frequency, name) and logo stay.
                // For a few seconds after the band button, that line names the band.
                if (!bandNotice.isEmpty()) {
                    return item.mediaMetadata.buildUpon()
                            .setArtist(bandNotice)
                            .setSubtitle(bandNotice)
                            .build();
                }
                if (!carSong.isEmpty() && item.mediaId.equals(carSongMediaId)) {
                    MediaMetadata.Builder b = item.mediaMetadata.buildUpon()
                            .setArtist(carSong)
                            .setSubtitle(carSong);
                    // The song's album cover, when found, in place of the station logo.
                    if (carArt != null) {
                        b.setArtworkUri(null).setArtworkData(carArt, MediaMetadata.PICTURE_TYPE_FRONT_COVER);
                    }
                    return b.build();
                }
                return item.mediaMetadata;
            }

            // Live radio: no length, no position, not seekable. Without this
            // the car showed a running "0:15 / 0:00" counter and treated each
            // tick as a change to redraw. (The stall watchdog reads the real
            // player's position, not this.)
            @Override
            public long getDuration() { return C.TIME_UNSET; }

            @Override
            public long getContentDuration() { return C.TIME_UNSET; }

            @Override
            public long getCurrentPosition() { return 0L; }

            @Override
            public long getContentPosition() { return 0L; }

            @Override
            public long getBufferedPosition() { return 0L; }

            @Override
            public long getContentBufferedPosition() { return 0L; }

            @Override
            public long getTotalBufferedDuration() { return 0L; }

            @Override
            public boolean isCurrentMediaItemLive() { return getCurrentMediaItem() != null; }

            @Override
            public boolean isCurrentMediaItemSeekable() { return false; }

            // Only pass the car the updates that change what it shows. The
            // player's "loading more audio" on/off flips every few seconds
            // while a stream buffers, and isn't worth a redraw.

            @Override
            public void addListener(@NonNull Player.Listener listener) {
                CarQuietListener q = new CarQuietListener(listener, this);
                quiet.put(listener, q);
                super.addListener(q);
            }

            @Override
            public void removeListener(@NonNull Player.Listener listener) {
                CarQuietListener q = quiet.remove(listener);
                super.removeListener(q != null ? q : listener);
            }

            @Override
            public boolean isCommandAvailable(int command) {
                if (command == Player.COMMAND_SEEK_FORWARD || command == Player.COMMAND_SEEK_BACK) return true;
                return super.isCommandAvailable(command);
            }

            @Override
            public Player.Commands getAvailableCommands() {
                return super.getAvailableCommands().buildUpon()
                        .add(Player.COMMAND_SEEK_FORWARD)
                        .add(Player.COMMAND_SEEK_BACK)
                        .build();
            }
        };
        mediaLibrarySession = new MediaLibrarySession.Builder(this, sessionPlayer, callback).build();
        // Also the session-wide layout: Android Auto reads its extra Now
        // Playing buttons from this (as the session's custom actions).
        mediaLibrarySession.setCustomLayout(customLayout());

        // Real station logos: look them up from the stations' websites in the
        // background. Each time some arrive, tell the car the station list
        // changed (at most every few seconds) so it shows them - the items'
        // logo addresses change from the drawn tile to the real logo.
        LogoFetcher.setListener(stationName -> stallWatchdogHandler.post(() -> {
            if (logoRefreshPending) return;
            logoRefreshPending = true;
            stallWatchdogHandler.postDelayed(() -> {
                logoRefreshPending = false;
                if (mediaLibrarySession != null) {
                    mediaLibrarySession.notifyChildrenChanged(ROOT_ID, stations.size(), null);
                }
            }, 4000);
        }));
        LogoFetcher.prefetchAll(this);

        // Show the last station on the car's player as soon as it connects,
        // ready to play (not auto-playing, and not connecting until asked).
        MediaSession.MediaItemsWithStartPosition resume = resumeItems();
        if (!resume.mediaItems.isEmpty()) {
            player.setMediaItems(resume.mediaItems, resume.startIndex, 0L);
        }
    }

    /**
     * Android Auto connected: pick up any change made on the phone since the
     * list was read (lists, hidden categories, added stations). The player
     * keeps playing; next/previous and jumps use the new list from here on.
     */
    /**
     * Leaving the car empties the car's player (handBackToPhone). If this
     * service is still running at the next drive, onCreate's restore doesn't
     * run again, so the car connected with nothing loaded and showed no
     * station. Load the starting station again, ready to play (not playing).
     */
    private void loadStationIfEmpty() {
        if (player == null || player.getMediaItemCount() > 0) return;
        if (stations == null || stations.isEmpty()) return;
        MediaSession.MediaItemsWithStartPosition resume = resumeItems();
        if (resume.mediaItems.isEmpty()) return;
        DiagLog.log("carUI loadStationIfEmpty: index " + resume.startIndex);
        player.setMediaItems(resume.mediaItems, resume.startIndex, 0L);   // like onCreate: shown, not connecting until played
    }

    private void refreshStationsForCar() {
        List<StationLibrary.Station> fresh = StationLibrary.getCarStations();
        boolean same = stations != null && fresh.size() == stations.size();
        for (int i = 0; same && i < fresh.size(); i++) {
            same = fresh.get(i).name.equals(stations.get(i).name) && fresh.get(i).freq == stations.get(i).freq;
        }
        if (same) return;
        stations = fresh;
        DiagLog.log("carUI station list refreshed: " + fresh.size() + " stations");
        if (mediaLibrarySession != null) mediaLibrarySession.notifyChildrenChanged(ROOT_ID, stations.size(), null);
    }

    private void initializeStations() {
        // Canonical station data now lives in StationLibrary, shared with
        // PlaybackService (the phone), so both surfaces play from exactly
        // the same 147-station list and can never drift apart.
        stations = StationLibrary.getCarStations();
    }

    private void checkForStall() {
        // playWhenReady, not isPlaying() - see PlaybackService.checkForStall.
        if (player == null || !player.getPlayWhenReady()) return;
        if (player.getPlaybackSuppressionReason() != Player.PLAYBACK_SUPPRESSION_REASON_NONE) {
            stallPollCount = 0; // phone call / nav prompt, not a stall
            return;
        }

        long position = player.getCurrentPosition();
        if (lastKnownPositionMs >= 0 && position - lastKnownPositionMs < 300) {
            stallPollCount++;
        } else {
            stallPollCount = 0;
        }
        lastKnownPositionMs = position;

        // A station that hasn't started yet is tuning in, not stalled: give
        // it ~16s instead of ~6s before reconnecting.
        int pollsNeeded = currentStationHasPlayed
                ? STALL_POLLS_BEFORE_RECONNECT : STALL_POLLS_BEFORE_FIRST_PLAY;
        if (stallPollCount >= pollsNeeded) {
            stallPollCount = 0;
            long now = android.os.SystemClock.elapsedRealtime();
            if (now - lastStallReconnectAtMs > STALL_RECONNECT_COOLDOWN_MS) {
                lastStallReconnectAtMs = now;
                MediaItem current = player.getCurrentMediaItem();
                String stationId = current != null ? current.mediaId : "unknown";
                Log.w(TAG, "Detected a stalled stream on " + stationId
                        + " (no position progress while \"playing\") - reconnecting.");
                reconnectCurrentStation();
            }
        }
    }

    @Nullable
    @Override
    public MediaLibrarySession onGetSession(@NonNull MediaSession.ControllerInfo controllerInfo) {
        return mediaLibrarySession;
    }

    @Override
    public void onDestroy() {
        phoneHandOffHandler.removeCallbacksAndMessages(null);
        if (instance == this) instance = null;
        if (broadcasterNowPlaying != null) broadcasterNowPlaying.stop();
        lastCarConnected = false;
        stallWatchdogHandler.removeCallbacks(stallWatchdogTick);
        songHandler.removeCallbacksAndMessages(null);
        LogoFetcher.setListener(null);
        if (mediaLibrarySession != null) {
            mediaLibrarySession.getPlayer().release();
            mediaLibrarySession.release();
            mediaLibrarySession = null;
        }
        super.onDestroy();
    }
    // ---- Song titles in the car ----
    /** Listeners on the car's player (the session's), wrapped - see CarQuietListener. */
    private final java.util.Map<Player.Listener, CarQuietListener> quiet = new java.util.HashMap<>();
    /** "Artist – Title" of the song playing, for the station with this media ID; "" if none. */
    private String carSong = "";
    private String carSongMediaId = "";
    /** The newest song not yet shown, waiting for SONG_MIN_GAP_MS to pass. */
    private String pendingSong = "";
    private String pendingArtist = "", pendingTitle = "";
    /** Album cover for carSong (JPEG), or null: the station's logo shows. */
    private byte[] carArt = null;
    /** Bumped for every song shown and every station change, so a slow cover can't land on the wrong song. */
    private int carArtSeq = 0;
    private static final long COVER_WAIT_MS = 5_000L;
    private long carSongShownAt = 0;
    private static final long SONG_MIN_GAP_MS = 20_000L;
    private final Handler songHandler = new Handler(Looper.getMainLooper());
    private final Runnable showPendingSong = this::showPendingSong;

    /** A song title arrived in the stream (ICY StreamTitle, or HLS ID3 TIT2/TPE1). */
    private void onStreamSong(String artist, String title) {
        MediaItem item = player != null ? player.getCurrentMediaItem() : null;
        if (item == null || title.isEmpty()) return;
        StationLibrary.Station st = currentStationAnywhere();
        if (st != null && artist.isEmpty() && title.equalsIgnoreCase(st.name)) return;  // just the station's name
        String song = artist.isEmpty() ? title : artist + " \u2013 " + title;
        if (!item.mediaId.equals(carSongMediaId)) {
            carSongMediaId = item.mediaId;   // new station: nothing shown for it yet
            carSong = "";
            carSongShownAt = 0;
        }
        if (song.equals(carSong)) { pendingSong = ""; return; }
        pendingSong = song;
        pendingArtist = artist;
        pendingTitle = title;
        songHandler.removeCallbacks(showPendingSong);
        long wait = carSongShownAt + SONG_MIN_GAP_MS - android.os.SystemClock.elapsedRealtime();
        if (wait <= 0) showPendingSong(); else songHandler.postDelayed(showPendingSong, wait);
    }

    private void showPendingSong() {
        MediaItem item = player != null ? player.getCurrentMediaItem() : null;
        if (pendingSong.isEmpty() || item == null || !item.mediaId.equals(carSongMediaId)) return;
        final String song = pendingSong, artist = pendingArtist, title = pendingTitle;
        final String mediaId = carSongMediaId;
        pendingSong = "";
        carSongShownAt = android.os.SystemClock.elapsedRealtime();
        final int seq = ++carArtSeq;
        // The song's album cover replaces the station logo while it plays.
        // Text and cover go to the car together (one redraw), waiting up to
        // COVER_WAIT_MS for the cover; a repeat song comes from the cache.
        byte[] cached = ArtLookup.cached(artist, title);
        if (cached != null) {
            applyCarSong(song, ArtLookup.isMiss(cached) ? null : cached, mediaId, seq);
            return;
        }
        final boolean[] shown = {false};
        final Runnable showWithoutCover = () -> {
            if (shown[0]) return;
            shown[0] = true;
            applyCarSong(song, null, mediaId, seq);
        };
        songHandler.postDelayed(showWithoutCover, COVER_WAIT_MS);
        String streamUrl = item.localConfiguration != null ? item.localConfiguration.uri.toString()
                : (item.requestMetadata != null && item.requestMetadata.mediaUri != null ? item.requestMetadata.mediaUri.toString() : "");
        ArtLookup.findCover(streamUrl, artist, title, cover -> {
            if (seq != carArtSeq) return;                     // a newer song or station since
            if (!shown[0]) {
                shown[0] = true;
                songHandler.removeCallbacks(showWithoutCover);
                applyCarSong(song, cover, mediaId, seq);
            } else if (cover != null && song.equals(carSong)) {
                carArt = cover;                               // late cover: swap it in now
                tellCarDetailsChanged();
            }
        });
    }

    private void applyCarSong(String song, byte[] cover, String mediaId, int seq) {
        MediaItem item = player != null ? player.getCurrentMediaItem() : null;
        if (seq != carArtSeq || item == null || !item.mediaId.equals(mediaId)) return;
        carSong = song;
        carArt = cover;
        DiagLog.log("carUI song: " + carSong + (cover != null ? " (with cover)" : ""));
        tellCarDetailsChanged();
    }

    /** Station changed: forget the last station's song. */
    private void clearCarSong() {
        songHandler.removeCallbacks(showPendingSong);   // a waiting cover is dropped by carArtSeq
        carArtSeq++;
        carArt = null;
        carSong = "";
        pendingSong = "";
        carSongMediaId = "";
        carSongShownAt = 0;
    }

    /**
     * One step round the bands, forward (dir 1) or back (dir -1):
     * All -> AM -> FM -> DAB/Internet -> All. Landing on a band goes back to
     * the last station played in it (or its first); landing on All stays put.
     * Bands with no stations showing are skipped. Used by the band button and
     * by holding next/previous on the steering wheel.
     */
    private void stepBand(int dir) {
        String[] cycle = {null, "am", "fm", "dabnet"};
        int n = cycle.length, at = 0;
        for (int i = 0; i < n; i++) {
            if (cycle[i] == null ? carBandFilter == null : cycle[i].equals(carBandFilter)) at = i;
        }
        for (int k = 1; k <= n; k++) {
            String next = cycle[(((at + dir * k) % n) + n) % n];
            if (next == null || bandHasStations(next)) { carBandFilter = next; break; }
        }
        refreshCustomLayout();
        showBandNotice();
        if (carBandFilter != null) jumpBandRemembered();
    }

    // ---- Band or category name after the band button or « » ----
    /** Shown as the second line for BAND_NOTICE_MS after a band change or a « » jump; "" otherwise. */
    private String bandNotice = "";
    private static final long BAND_NOTICE_MS = 5_000L;
    private final Runnable clearBandNotice = () -> {
        bandNotice = "";
        tellCarDetailsChanged();
    };

    private void showBandNotice() {
        if ("am".equals(carBandFilter)) bandNotice = "AM band";
        else if ("fm".equals(carBandFilter)) bandNotice = "FM band";
        else if ("dabnet".equals(carBandFilter)) bandNotice = "DAB+ & Internet band";
        else bandNotice = "All bands";
        DiagLog.log("carUI band: " + bandNotice);
        restartNoticeTimer();
    }

    /** Names the category (or third) « or » just landed on, like the band name above. */
    private void showNotice(String text) {
        if (text == null || text.isEmpty()) return;
        bandNotice = text;
        DiagLog.log("carUI notice: " + text);
        restartNoticeTimer();
    }

    private void restartNoticeTimer() {
        songHandler.removeCallbacks(clearBandNotice);
        songHandler.postDelayed(clearBandNotice, BAND_NOTICE_MS);
        tellCarDetailsChanged();
    }

    /** Lets the car's screen updates be logged again (25 lines per station, see CarQuietListener). */
    private void resetCarLog() {
        for (CarQuietListener q : new ArrayList<>(quiet.values())) q.logged = 0;
    }

    private void tellCarDetailsChanged() {
        for (CarQuietListener q : new ArrayList<>(quiet.values())) {
            q.onMediaMetadataChanged(MediaMetadata.EMPTY);
        }
    }

    /**
     * Wraps the session's listener on the car's player: passes everything on
     * except the "loading" on/off flips and repeat "now playing details"
     * updates that haven't actually changed, and logs (the first few after
     * each station change) what it does pass on, to find any leftover
     * flicker in Android Auto.
     */
    private static final class CarQuietListener implements Player.Listener {
        private final Player.Listener inner;
        private MediaMetadata lastMetadata;
        private int logged;

        private final Player source;

        CarQuietListener(Player.Listener inner, Player source) { this.inner = inner; this.source = source; }

        private void note(String what) {
            if (logged < 25) { logged++; DiagLog.log("carUI update -> car: " + what); }
        }

        @Override public void onEvents(@NonNull Player player, @NonNull Player.Events events) { inner.onEvents(player, events); }
        // Live HLS streams refresh their playlist every few seconds, and each
        // refresh is a "timeline changed (source update)" - which made the
        // car redraw its background art (the flicker). Pass on the first one
        // after each station change, then ignore the repeats: the stations
        // in the playlist haven't changed.
        private boolean sourceUpdateSent;

        @Override public void onTimelineChanged(@NonNull androidx.media3.common.Timeline timeline, int reason) {
            if (reason == Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE) {
                if (sourceUpdateSent) return;
                sourceUpdateSent = true;
            } else {
                sourceUpdateSent = false;
            }
            note("timeline " + reason);
            inner.onTimelineChanged(timeline, reason);
        }
        @Override public void onMediaItemTransition(@Nullable MediaItem mediaItem, int reason) { logged = 0; sourceUpdateSent = false; note("station"); inner.onMediaItemTransition(mediaItem, reason); }
        @Override public void onTracksChanged(@NonNull androidx.media3.common.Tracks tracks) { note("tracks"); inner.onTracksChanged(tracks); }
        @Override public void onMediaMetadataChanged(@NonNull MediaMetadata ignored) {
            // Always what the car should show (station details, plus the
            // song when there is one) - never the stream's raw tags.
            MediaMetadata mediaMetadata = source.getMediaMetadata();
            if (mediaMetadata.equals(lastMetadata)) return;
            lastMetadata = mediaMetadata;
            note("details");
            inner.onMediaMetadataChanged(mediaMetadata);
        }
        @Override public void onPlaylistMetadataChanged(@NonNull MediaMetadata mediaMetadata) { inner.onPlaylistMetadataChanged(mediaMetadata); }
        @Override public void onIsLoadingChanged(boolean isLoading) { /* not shown in the car */ }
        @Override public void onAvailableCommandsChanged(@NonNull Player.Commands availableCommands) { note("commands"); inner.onAvailableCommandsChanged(availableCommands); }
        @Override public void onTrackSelectionParametersChanged(@NonNull androidx.media3.common.TrackSelectionParameters parameters) { inner.onTrackSelectionParametersChanged(parameters); }
        @Override public void onPlaybackStateChanged(int playbackState) { note("state " + playbackState); inner.onPlaybackStateChanged(playbackState); }
        @Override public void onPlayWhenReadyChanged(boolean playWhenReady, int reason) { note("playWhenReady " + playWhenReady); inner.onPlayWhenReadyChanged(playWhenReady, reason); }
        @Override public void onPlaybackSuppressionReasonChanged(int reason) { note("suppression " + reason); inner.onPlaybackSuppressionReasonChanged(reason); }
        @Override public void onIsPlayingChanged(boolean isPlaying) { note("playing " + isPlaying); inner.onIsPlayingChanged(isPlaying); }
        @Override public void onRepeatModeChanged(int repeatMode) { inner.onRepeatModeChanged(repeatMode); }
        @Override public void onShuffleModeEnabledChanged(boolean shuffleModeEnabled) { inner.onShuffleModeEnabledChanged(shuffleModeEnabled); }
        @Override public void onPlayerError(@NonNull PlaybackException error) { inner.onPlayerError(error); }
        @Override public void onPlayerErrorChanged(@Nullable PlaybackException error) { note("error"); inner.onPlayerErrorChanged(error); }
        @Override public void onPositionDiscontinuity(@NonNull Player.PositionInfo oldPosition, @NonNull Player.PositionInfo newPosition, int reason) { note("jump " + reason); inner.onPositionDiscontinuity(oldPosition, newPosition, reason); }
        @Override public void onPlaybackParametersChanged(@NonNull androidx.media3.common.PlaybackParameters playbackParameters) { inner.onPlaybackParametersChanged(playbackParameters); }
        @Override public void onSeekBackIncrementChanged(long seekBackIncrementMs) { inner.onSeekBackIncrementChanged(seekBackIncrementMs); }
        @Override public void onSeekForwardIncrementChanged(long seekForwardIncrementMs) { inner.onSeekForwardIncrementChanged(seekForwardIncrementMs); }
        @Override public void onMaxSeekToPreviousPositionChanged(long maxSeekToPreviousPositionMs) { inner.onMaxSeekToPreviousPositionChanged(maxSeekToPreviousPositionMs); }
        @Override public void onAudioSessionIdChanged(int audioSessionId) { inner.onAudioSessionIdChanged(audioSessionId); }
        @Override public void onAudioAttributesChanged(@NonNull AudioAttributes audioAttributes) { inner.onAudioAttributesChanged(audioAttributes); }
        @Override public void onVolumeChanged(float volume) { inner.onVolumeChanged(volume); }
        @Override public void onDeviceInfoChanged(@NonNull androidx.media3.common.DeviceInfo deviceInfo) { inner.onDeviceInfoChanged(deviceInfo); }
        @Override public void onDeviceVolumeChanged(int volume, boolean muted) { inner.onDeviceVolumeChanged(volume, muted); }

        @Override public boolean equals(Object o) { return o instanceof CarQuietListener && ((CarQuietListener) o).inner.equals(inner); }
        @Override public int hashCode() { return inner.hashCode(); }
    }
}
