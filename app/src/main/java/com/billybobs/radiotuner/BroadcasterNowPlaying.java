package com.billybobs.radiotuner;

import android.os.Handler;
import android.os.Looper;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Song titles for stations whose stream carries none, read from somewhere
 * else instead, and handed to the same place stream titles go (so the screen,
 * notification, Android Auto and album-art lookup all work as usual):
 *  - the BBC's own now-playing service (Radio 2: its HLS streams are audio only;
 *    only music is passed on, speech is skipped);
 *  - the station server's status page: AzuraCast's now-playing API, Icecast's
 *    status-json.xsl, Shoutcast v2's stats or old Shoutcast's 7.html. The page used to do this on its own,
 *    so Android Auto never got those titles; now both players do it here.
 * Polls every 30 s while the station plays, and stops for a station as soon
 * as its stream sends titles itself (noteStreamTitle). A server with no status
 * page is left alone for 10 minutes. One per service (phone, car).
 */
final class BroadcasterNowPlaying {
    interface Source { String url(); String name(); boolean playing(); }
    interface Sink { void song(String artist, String title); }

    private static final long POLL_MS = 30_000L;
    private static final int TIMEOUT_MS = 8000;
    /** BBC service ID inside the stream address, e.g. ".../bbc_radio_two.m3u8". */
    private static final Pattern BBC = Pattern.compile("/(bbc_[a-z0-9_]+?)(?:\\.m3u8|-audio|\\.isml)");

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Source source;
    private final Sink sink;
    private final String who;
    private String loggedFailureFor = "";
    private final Runnable tick = this::tick;
    private static final long NO_STATUS_RETRY_MS = 10 * 60_000L;
    /** Stations (by stream address) whose stream sends its own titles: nothing to poll. */
    private final java.util.Set<String> inFlight = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private final java.util.Set<String> streamHasTitles = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    /** Stream address -> how its titles were found ("azura", "icecast", "shoutcast"), or "none@<time>". */
    private final java.util.Map<String, String> method = java.util.Collections.synchronizedMap(new java.util.HashMap<>());

    BroadcasterNowPlaying(String who, Source source, Sink sink) {
        this.who = who;
        this.source = source;
        this.sink = sink;
    }

    void start() { handler.removeCallbacks(tick); handler.postDelayed(tick, 3000); }
    void stop() { handler.removeCallbacks(tick); }
    /** A new station: look now instead of waiting for the next poll. */
    void kick() { handler.removeCallbacks(tick); handler.postDelayed(tick, 2000); }

    /**
     * Stations where the lookup here (iHeart / website) comes first and the
     * stream's own text is only the backup: shown when the lookup has no song
     * (talk, ads) or fails. For streams that send show names or only some
     * songs. Matt asked for this (23 Dec 2026).
     */
    private static final String[] LOOKUP_FIRST = {
            "ba864be6-11d1-4e13-aa74-f8e8781f64f6",   // 2BRW Braidwood (Radiomast): sends show names
            "territoryfm.com:8443/territoryfm",       // Territory FM: sends songs only some of the time
            "s6.myradiostream.com:11056",             // Star FM St Helens: status page, order-checked (CHECK_ORDER)
            "mediaworks.streamguys1.com/breeze-akl",  // The Breeze Auckland: MediaWorks feed first, stream (turned round) as backup
            "livestream-redirect/xlfmaac",            // XLFM Cooma: stream text gets stuck, iHeart (9944) is right
    };

    static boolean lookupFirst(String url) {
        if (url == null) return false;
        String low = url.toLowerCase(java.util.Locale.ROOT);
        for (String k : LOOKUP_FIRST) if (low.contains(k)) return true;
        return false;
    }

    // Lookup-first stations: when the lookup last had a song, and the stream's last text.
    private volatile String lookupUrl;
    private volatile long lookupSongAt;
    private volatile String streamUrl;
    private volatile String[] streamText;

    /**
     * A song (or other text) from the stream itself. Returns true if the
     * player should show it now. For a lookup-first station it is kept as the
     * backup and only shown while the lookup has nothing.
     */
    boolean streamSong(String artist, String title) {
        String url = source.url();
        if (!lookupFirst(url)) { noteStreamTitle(); return true; }
        streamUrl = url;
        streamText = new String[]{artist, title};
        boolean lookupHasSong = url.equals(lookupUrl) && System.currentTimeMillis() - lookupSongAt < POLL_MS * 2 + 5000;
        return !lookupHasSong;
    }

    /**
     * A text field from a status page or feed, "" if missing. org.json's
     * optString turns a JSON null into the word "null", which 4RIM Boonah's
     * Icecast page showed as the song (23 Dec 2026).
     */
    static String str(org.json.JSONObject o, String key) {
        if (o == null || o.isNull(key)) return "";
        String v = o.optString(key, "");
        return "null".equalsIgnoreCase(v.trim()) ? "" : v;
    }

    /** The stream sent a title itself: no need to poll anything for this station. */
    void noteStreamTitle() {
        String url = source.url();
        if (url != null && bbcServiceFor(url) == null) streamHasTitles.add(url);
    }

    /**
     * Triton streams that send no titles, but whose station is on iHeartRadio,
     * which publishes the song: stream address part -> iHeart live station id.
     * Hutt Radio (NZME_209): iheart.com/live/hutt-radio-9000 (23 Dec 2026).
     */
    private static final String[][] IHEART = {
            {"nzme_209", "9000"},
            // Radio Hauraki (NZME_04): its stream sends titles only some of the
            // time; iheart.com/live/radio-hauraki-6191. Only used until the
            // stream sends one itself (streamHasTitles).
            {"nzme_04", "6191"},
            // Great Lakes FM 101.5 Tuncurry (Triton 2GLA): no website feed (REST
            // API locked); iheart.com/live/great-lakes-fm-9616. Answered 204
            // (nothing) when added at breakfast, 23 Dec 2026, so not yet seen
            // with a song.
            {"livestream-redirect/2gla", "9616"},
            // 2EAR 107.5 Moruya (Triton 2EAR): no website feed; iheart.com/live/
            // 2ear-11249, checked with The Flaming Lips on air, 23 Dec 2026.
            {"livestream-redirect/2ear", "11249"},
            {"livestream-redirect/xlfmaac", "9944"},     // XLFM 96.1 Cooma (Snowy Mountains Classic Hits)
            {"stream.2ghr.org.au", "9372"},              // 2GHR 96.7 Holbrook (2ghr-967-fm-9372)
            // Found by searching iheart.com for each station with no other
            // source, 23 Dec 2026. Seen with a song then:
            {"livestream-redirect/2sea_eden", "9048"},     // 2SEA Eden
            {"livestream-redirect/2mia", "9931"},          // 2MIA Griffith
            {"livestream-redirect/5kix", "9595"},          // 5KIX Kangaroo Island
            {"livestream-redirect/997bridgefm", "9042"},   // 99.7 Bridge FM
            {"livestream-redirect/4csb", "11421"},         // Crow FM
            // Braidwood FM 2BRW (Radiomast): its stream sends show names, so
            // iHeart comes first and the stream is only the backup (LOOKUP_FIRST).
            {"ba864be6-11d1-4e13-aa74-f8e8781f64f6", "9787"},
            // On iHeart but nothing on air when checked (talk at breakfast):
            {"livestream-redirect/2yas", "9783"},          // Yass FM
            {"livestream-redirect/3nrg", "11766"},         // Sunbury Radio
            {"livestream-redirect/941fm", "9044"},         // 94.1FM Gold Coast
            {"livestream-redirect/4cbl", "6325"},          // Radio Logan 101FM
            {"livestream-redirect/2bbb", "9932"},          // 2BBB Bellingen
            {"kehh7k7co2yvv", "10770"},                    // Tasman FM
            // Inner FM 96.5: its website feed (innerfm.org.au) exists but logs no
            // songs; iHeart has them. "3nraac", not "3nr" (Sunbury is 3NRG).
            {"livestream-redirect/3nraac", "6328"},
            // Website feeds that log no songs (23 Dec 2026), on iHeart instead:
            {"territoryfm.com:8443/territoryfm", "6326"},  // Territory FM (territory-fm-6326), LOOKUP_FIRST
            {"livestream-redirect/swrfm", "9047"},         // SWR 99.9 Blacktown (swr-999-fm-9047); stream also sends titles
            {"livestream-redirect/4bay", "9440"},          // Bay FM 100.3 Redlands (bay-fm-1003-9440)
            {"iheart.4zzz.org.au/4zzz", "6310"},           // 4ZZZ Brisbane (4zzz-6310); its Icecast stream has no titles
            {"livestream-redirect/3mdr", "9522"},          // 3MDR (3mdr-9522)
            {"livestream-redirect/2blu", "9364"},          // 2BLU (radio-blue-mountains-9364)
            {"livestream-redirect/3mgb", "9107"},          // 3MGB (3mgb-9107)
    };

    static String iheartFor(String url) {
        if (url == null) return null;
        String low = url.toLowerCase(java.util.Locale.ROOT);
        for (String[] f : IHEART) if (low.contains(f[0])) return f[1];
        return null;
    }

    /**
     * The song iHeartRadio says is on now, or null (none, or it has finished:
     * talk, news). Some stations (94.1FM Gold Coast, Great Lakes FM, Sunbury)
     * never fill currentTrackMeta (HTTP 204) but do log each song in
     * trackHistory, which is what the iHeart app itself shows, so that is
     * the fallback (23 Dec 2026).
     */
    private static String[] iheartNow(String id) throws Exception {
        String base = "https://api.iheart.com/api/v3/live-meta/stream/" + id + "/";
        String body = null;
        try {
            body = get(base + "currentTrackMeta");
        } catch (java.io.IOException e) {
            String m = e.getMessage();
            if (m == null || !m.contains("204")) throw e;   // 204 = nothing there: try the history
        }
        if (body != null && !body.trim().isEmpty()) {
            org.json.JSONObject j = new org.json.JSONObject(body);
            String[] song = iheartSong(j, 60_000L);
            if (song != null || !str(j, "title").trim().isEmpty()) return song;
        }
        org.json.JSONArray data = new org.json.JSONObject(get(base + "trackHistory?limit=1")).optJSONArray("data");
        return data == null ? null : iheartSong(data.optJSONObject(0), 120_000L);
    }

    /** Artist and title of one iHeart track entry, or null if it is empty or ended more than graceMs ago. */
    private static String[] iheartSong(org.json.JSONObject j, long graceMs) {
        if (j == null) return null;
        String a = str(j, "artist").trim(), t = str(j, "title").trim();
        long end = j.optLong("endTime", 0);
        if (end > 0 && end < 100_000_000_000L) end *= 1000L;   // trackHistory gives seconds, currentTrackMeta ms
        if (t.isEmpty() || (end > 0 && System.currentTimeMillis() > end + graceMs)) return null;
        return new String[]{a, t};
    }

    /**
     * Community stations whose website runs the CBAA "metaradio" WordPress
     * plugin (Radio Relativity theme): its stationnow feed lists the song on
     * air first in "recent", with start time and length. Stream address part
     * -> feed [-> time zone of the feed's "time", if not Sydney/Hobart].
     * City Park Radio (Triton 7LTN), found 23 Dec 2026.
     */
    private static final String[][] METARADIO = {
            {"7ltnaac", "https://www.cityparkradio.com/wp-json/metaradio/v1/stationnow/?station=1"},
            // Huon & Kingston FM (rcast.net 72445): same plugin; empty during
            // syndicated shows (Good Morning Country), so the logo stays then.
            {"rcast.net/72445", "https://www.huonfm.com/wp-json/metaradio/v1/stationnow/?station=1"},
            // Radio Blue Mountains 2BLU (Triton 2BLU / 2BLUAAC): checked with
            // Breakfast with Patrick Leonard on air, songs logged.
            // Valley FM Canberra (Triton 1VFM / 1VFMAAC): feed lists our stream;
            // empty during Mike in the Morning (no song log), 23 Dec 2026.
            {"livestream-redirect/1vfm", "https://www.valleyfm.com/wp-json/metaradio/v1/stationnow/?station=1"},
            // Alive 90.5 (Triton 2CCR): checked with songs, 23 Dec 2026.
            {"livestream-redirect/2ccr", "https://www.alive905.com.au/wp-json/metaradio/v1/stationnow/?station=1"},
            // Found 23 Dec 2026 by trying the feed on each Triton community
            // station's website; each feed lists the same stream as the app.
            {"livestream-redirect/2rrr", "https://www.2rrr.org.au/wp-json/metaradio/v1/stationnow/?station=1"},
            {"livestream-redirect/highland_fm", "https://www.highlandfm.org.au/wp-json/metaradio/v1/stationnow/?station=1"},
            {"livestream-redirect/3pvr", "https://www.pvfm.org.au/wp-json/metaradio/v1/stationnow/?station=1"},
            {"livestream-redirect/3ser", "https://www.caseyradio.com.au/wp-json/metaradio/v1/stationnow/?station=1"},
            {"livestream-redirect/4nsa", "https://www.noosafm.org/wp-json/metaradio/v1/stationnow/?station=1", "Australia/Brisbane"},
            {"livestream-redirect/6ccr", "https://www.radiofremantle.com.au/wp-json/metaradio/v1/stationnow/?station=1", "Australia/Perth"},
            {"livestream-redirect/5pba", "https://www.pbafm.org.au/wp-json/metaradio/v1/stationnow/?station=1", "Australia/Adelaide"},
            {"livestream-redirect/6nr", "https://www.curtinfm.com.au/wp-json/metaradio/v1/stationnow/?station=1", "Australia/Perth"},
            // VCA 88.5 Ellenbrook: its feed lists another Triton mount
            // (HSANTEST_ICE02), same station, so match on ours.
            // 2SSR 99.7 Sutherland Shire (its own Shoutcast on radio12 port 8000), 23 Dec 2026.
            {"radio12.shoutcast.net.au:8000/stream", "https://www.2ssr.com.au/wp-json/metaradio/v1/stationnow/?station=1"},
            // 2NUR 103.7 Newcastle (Triton 2NURFM); Matt spotted it, 23 Dec 2026.
            {"livestream-redirect/2nurfm", "https://www.2nurfm.com.au/wp-json/metaradio/v1/stationnow/?station=1"},
            {"livestream-redirect/6bcr", "https://www.bunburycommunityradio.com/wp-json/metaradio/v1/stationnow/?station=1", "Australia/Perth"},
            {"livestream-redirect/ellenbrook_rad", "https://885fm.com.au/wp-json/metaradio/v1/stationnow/?station=1", "Australia/Perth"},
    };

    /**
     * Stations whose own website has a simple now-playing feed
     * ({"artist":..,"title":..}): stream address part -> feed. Coast FM 96.3
     * Gosford (Triton 2CCC): coastfm.org.au, its "Coast-FM 2CCC" between
     * songs is the station name, not a song (23 Dec 2026).
     */
    private static final String[][] SITE_NOW = {
            {"livestream-redirect/2ccc", "https://coastfm.org.au/wp-json/coastfm/v1/nowplaying"},
            // The Breeze Auckland: MediaWorks' own feed (the one rova uses). Its
            // stream's titles went empty (23 Dec 2026); this has artist and title apart.
            {"mediaworks.streamguys1.com/breeze-akl", "https://radio-api.mediaworks.nz/radio-api/v3/station/thebreeze/auckland/web?unique=true"},
    };

    static String siteNowFor(String url) {
        if (url == null) return null;
        String low = url.toLowerCase(java.util.Locale.ROOT);
        for (String[] f : SITE_NOW) if (low.contains(f[0])) return f[1];
        return null;
    }

    /**
     * MediaWorks NZ (rova): nowPlaying[0] is {type:"Song", name, artist,
     * played_date "MM/dd/yyyy", played_time NZ local, length_in_secs}. Null
     * for ads/talk, or once the song is over (+2 min).
     */
    private static String[] mediaworksNow(String feed) throws Exception {
        org.json.JSONObject j = new org.json.JSONObject(get(feed + "&_c=" + (System.currentTimeMillis() / 30_000L),
                "Mozilla/5.0 (Linux; Android) RadioWavehopper"));
        org.json.JSONArray np = j.optJSONArray("nowPlaying");
        org.json.JSONObject now = np == null ? null : np.optJSONObject(0);
        if (now == null || !"song".equalsIgnoreCase(str(now, "type"))) return null;
        String a = str(now, "artist").trim(), t = str(now, "name").trim();
        if (t.isEmpty()) return null;
        try {
            java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("MM/dd/yyyy HH:mm:ss", java.util.Locale.ROOT);
            f.setTimeZone(java.util.TimeZone.getTimeZone("Pacific/Auckland"));
            long start = f.parse(str(now, "played_date") + " " + str(now, "played_time")).getTime();
            long len = (long) (Math.max(60, now.optDouble("length_in_secs", 0)) * 1000);
            if (System.currentTimeMillis() > start + len + 120_000L) return null;
        } catch (Exception ignored) { /* no usable time: show it anyway */ }
        return new String[]{a, t};
    }

    /** The song from a station website's own feed, or null (none, or just the station name). */
    private static String[] siteNow(String feed) throws Exception {
        if (feed.contains("radio-api.mediaworks.nz")) return mediaworksNow(feed);
        org.json.JSONObject j = new org.json.JSONObject(get(feed + "?_c=" + (System.currentTimeMillis() / 30_000L),
                "Mozilla/5.0 (Linux; Android) RadioWavehopper"));
        String a = str(j, "artist").trim(), t = str(j, "title").trim();
        if (a.isEmpty() || t.isEmpty()) return null;
        return new String[]{a, t};
    }

    static String metaradioFor(String url) {
        if (url == null) return null;
        String low = url.toLowerCase(java.util.Locale.ROOT);
        for (String[] f : METARADIO) if (low.contains(f[0])) return f[1];
        return null;
    }

    /** The zone the feed writes its song times in (Perth, Adelaide and Brisbane differ). */
    static String metaradioZone(String feed) {
        for (String[] f : METARADIO) if (f[1].equals(feed) && f.length > 2) return f[2];
        return "Australia/Sydney";
    }

    /** The song on air from a metaradio feed, or null (none, or it should have ended: talk, a show). */
    private static String[] metaradioNow(String feed) throws Exception {
        org.json.JSONObject j = new org.json.JSONObject(get(feed + "&_c=" + (System.currentTimeMillis() / 30_000L),
                "Mozilla/5.0 (Linux; Android) RadioWavehopper"));
        String[] song = metaradioSong(j, feed);
        return song != null ? song : showName(j.optJSONObject("program_now"));
    }

    private static String[] metaradioSong(org.json.JSONObject j, String feed) {
        // "now" is the song on air (null between songs or in a show with no
        // song log); older copies of the plugin only have "recent", newest first.
        org.json.JSONObject now = j.optJSONObject("now");
        org.json.JSONArray recent = j.optJSONArray("recent");
        if (now == null && !j.has("now") && recent != null) now = recent.optJSONObject(0);
        if (now == null) return null;
        String a = str(now, "artist").trim(), t = str(now, "title").trim();
        if (t.isEmpty()) return null;
        // "time" is the station's local time (Australian), "duration" seconds.
        try {
            java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT);
            f.setTimeZone(java.util.TimeZone.getTimeZone(metaradioZone(feed)));
            long start = f.parse(str(now, "time")).getTime();
            long len = Math.max(60, now.optLong("duration", 0)) * 1000L;
            if (System.currentTimeMillis() > start + len + 120_000L) return null;
        } catch (Exception ignored) { /* no usable time: show it anyway */ }
        return new String[]{a, t};
    }

    /**
     * The show on air ("Midweek Community Mixtape with Ethan Murray"), shown
     * when a station logs no song. Matt asked for this (23 Dec 2026).
     */
    private static String[] showName(org.json.JSONObject show) {
        if (show == null) return null;
        String name = str(show, "name").trim();
        if (name.isEmpty()) name = str(show, "title").trim();
        if (name.isEmpty()) return null;
        String who = str(show, "presenter").trim();
        if (!who.isEmpty() && !name.toLowerCase(java.util.Locale.ROOT).contains(who.toLowerCase(java.util.Locale.ROOT)))
            name = name + " with " + who;
        return new String[]{"", name};
    }

    /**
     * Stations with no song anywhere, but a website that says which show is
     * on: stream address part -> current-show feed. Three D Radio (radio-logic
     * plugin), 23 Dec 2026.
     */
    private static final String[][] SHOW_FEEDS = {
            {"sounds.threedradio.com", "https://threedradio.com/wp-json/radio-logic/v1/current-show"},
            // 2MCE Bathurst: no feed, but its homepage (OnAir2 theme) says
            // "Now On Air" + the show; read from the page, at most every 5 min.
            {"stream.2mce.org/2mce", "html:https://2mce.org/"},
    };

    static String showFeedFor(String url) {
        if (url == null) return null;
        String low = url.toLowerCase(java.util.Locale.ROOT);
        for (String[] f : SHOW_FEEDS) if (low.contains(f[0])) return f[1];
        return null;
    }

    private static String[] showFeedNow(String feed) throws Exception {
        if (feed.startsWith("html:")) return showFromPage(feed.substring(5));
        org.json.JSONObject j = new org.json.JSONObject(get(feed, "Mozilla/5.0 (Linux; Android) RadioWavehopper"));
        return showName(j.optJSONObject("show"));
    }

    // Show names read from a homepage: page -> {time read, show} (pages are big, so 5 min).
    private static final java.util.Map<String, Object[]> pageShows = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.regex.Pattern ON_AIR_TITLE = java.util.regex.Pattern.compile(
            "Now On Air[\\s\\S]{0,600}?class=\"qt-title[^\"]*\"[^>]*>\\s*<a[^>]*>([^<]+)</a>");

    /** The show in a homepage's "Now On Air" box (OnAir2 WordPress theme), or null. */
    private static String[] showFromPage(String page) throws Exception {
        Object[] c = pageShows.get(page);
        long nowMs = System.currentTimeMillis();
        if (c != null && nowMs - (Long) c[0] < 5 * 60_000L) return (String[]) c[1];
        java.util.regex.Matcher m = ON_AIR_TITLE.matcher(get(page, "Mozilla/5.0 (Linux; Android) RadioWavehopper"));
        String[] show = null;
        if (m.find()) {
            String name = android.text.Html.fromHtml(m.group(1).trim(), android.text.Html.FROM_HTML_MODE_LEGACY).toString().trim();
            if (!name.isEmpty()) show = new String[]{"", name};
        }
        pageShows.put(page, new Object[]{nowMs, show});
        return show;
    }

    /**
     * Stations whose stream always sends "Title - Artist": turned round before
     * showing. The Breeze Auckland: 12 of 12 songs in Matt's logs that way
     * ("Eternal Flame - Atomic Kitten", "Take On Me - A-ha"), 23 Dec 2026.
     */
    private static final String[] TITLE_FIRST = {
            "mediaworks.streamguys1.com/breeze-",   // The Breeze (MediaWorks NZ)
    };

    /** {artist, title} for a song from the playing station's stream, turned round for TITLE_FIRST stations. */
    String[] ordered(String[] song) {
        String url = source.url();
        if (song == null || url == null || song[0].isEmpty()) return song;
        String low = url.toLowerCase(java.util.Locale.ROOT);
        for (String k : TITLE_FIRST) if (low.contains(k)) return new String[]{song[1], song[0]};
        return song;
    }

    /**
     * Stations that send some songs as "Title - Artist" and others as
     * "Artist - Title" (Star FM St Helens: "Sleigh Ride - Spice Girls" but
     * "Roxy Music - Jealous Guy"). Their songs are checked against the
     * iTunes catalogue and turned round when it only knows them the other way.
     */
    private static final String[] CHECK_ORDER = {
            "s6.myradiostream.com:11056",   // Star FM St Helens
    };

    static boolean checksOrder(String url) {
        if (url == null) return false;
        String low = url.toLowerCase(java.util.Locale.ROOT);
        for (String k : CHECK_ORDER) if (low.contains(k)) return true;
        return false;
    }

    private static final java.util.Map<String, Boolean> swapCache =
            java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<String, Boolean>(64, 0.75f, true) {
                @Override protected boolean removeEldestEntry(java.util.Map.Entry<String, Boolean> e) { return size() > 200; }
            });

    /** Lower case, no brackets ("(Radio Edit)", "(Au)"), letters and digits only. */
    static String norm(String s) {
        if (s == null) return "";
        s = s.toLowerCase(java.util.Locale.ROOT).replaceAll("\\([^)]*\\)|\\[[^]]*\\]", " ");
        s = s.replace("&", " and ").replaceAll("^the\\s+", "");
        return s.replaceAll("[^a-z0-9]", "");
    }

    static boolean same(String x, String y) {
        if (x.isEmpty() || y.isEmpty()) return false;
        if (x.equals(y)) return true;
        return Math.min(x.length(), y.length()) >= 4 && (x.startsWith(y) || y.startsWith(x));
    }

    /** {artist, title}, turned round if the catalogue only knows it as {title, artist}. Network: call off the main thread. */
    static String[] fixOrder(String[] song) {
        if (song == null || song[0].isEmpty() || song[1].isEmpty()) return song;
        String key = song[0] + "\u0000" + song[1];
        Boolean swap = swapCache.get(key);
        if (swap == null) {
            swap = false;
            try {
                String a = norm(song[0]), t = norm(song[1]);
                org.json.JSONArray res = new org.json.JSONObject(get("https://itunes.apple.com/search?term="
                        + java.net.URLEncoder.encode(song[0] + " " + song[1], "UTF-8") + "&entity=song&limit=25"))
                        .optJSONArray("results");
                int fwd = 0, rev = 0;
                for (int i = 0; res != null && i < res.length(); i++) {
                    org.json.JSONObject r = res.optJSONObject(i);
                    String ra = norm(str(r, "artistName")), rt = norm(str(r, "trackName"));
                    if (same(ra, a) && same(rt, t)) fwd++;
                    if (same(ra, t) && same(rt, a)) rev++;
                }
                swap = rev > 0 && fwd == 0;
                swapCache.put(key, swap);
                if (swap) DiagLog.log("song order: turned round " + song[0] + " - " + song[1]);
            } catch (Exception e) {
                return song;   // no answer: leave it as sent, try again next time
            }
        }
        return swap ? new String[]{song[1], song[0]} : song;
    }

    static String bbcServiceFor(String url) {
        if (url == null) return null;
        Matcher m = BBC.matcher(url);
        return m.find() ? m.group(1) : null;
    }

    private void tick() {
        handler.removeCallbacks(tick);
        handler.postDelayed(tick, POLL_MS);
        final String url = source.url();
        if (url == null) return;
        if (!source.playing()) {
            // Still tuning in (or paused): look again shortly rather than in 30 s,
            // so a new station's first title doesn't wait a whole poll.
            handler.removeCallbacks(tick);
            handler.postDelayed(tick, 3000);
            return;
        }
        final String service = bbcServiceFor(url);
        final String iheart = service == null ? iheartFor(url) : null;
        final String metaradio = service == null && iheart == null ? metaradioFor(url) : null;
        final String site = service == null && iheart == null && metaradio == null ? siteNowFor(url) : null;
        final String showFeed = service == null && iheart == null && metaradio == null && site == null ? showFeedFor(url) : null;
        if ((iheart != null || metaradio != null || site != null) && streamHasTitles.contains(url)) return;
        if (service == null && iheart == null && metaradio == null && site == null) {
            // HLS and StreamTheWorld/Triton servers have no status page to read.
            String low = url.toLowerCase(java.util.Locale.ROOT);
            if (low.contains(".m3u8") || low.contains("streamtheworld.com")) return;
            if (streamHasTitles.contains(url)) return;
            String m = method.get(url);
            if (showFeed == null && m != null && m.startsWith("none@")
                    && System.currentTimeMillis() - Long.parseLong(m.substring(5)) < NO_STATUS_RETRY_MS) return;
        }
        final String name = source.name();
        // One look at a time per station: a slow server (three 8 s timeouts)
        // mustn't have the next poll start a second look alongside it.
        if (!inFlight.add(url)) return;
        new Thread(() -> {
          try {
            String[] song = null;
            String what = service != null ? service : iheart != null ? "iheart " + iheart
                    : metaradio != null ? "metaradio " + hostOf(metaradio)
                    : site != null ? "site " + hostOf(site) : hostOf(url);
            try {
                song = service != null ? bbcNow(service) : iheart != null ? iheartNow(iheart)
                        : metaradio != null ? metaradioNow(metaradio)
                        : site != null ? siteNow(site) : statusPageNow(url, name);
                if (song != null && checksOrder(url)) song = fixOrder(song);
            } catch (Exception e) {
                if (!what.equals(loggedFailureFor)) {   // log once per station, not every 30 s
                    loggedFailureFor = what;
                    DiagLog.log(who + " now playing (" + what + ") failed: " + e.getClass().getSimpleName()
                            + (e.getMessage() == null ? "" : " " + e.getMessage()));
                }
            }
            // No song, but the station's website says which show is on (Three D Radio).
            if (song == null && showFeed != null) {
                try { song = showFeedNow(showFeed); } catch (Exception ignored) { }
            }
            if (song == null) {
                // Lookup-first station with nothing from the lookup: back to the stream's own text.
                if (lookupFirst(url)) handler.post(() -> {
                    if (url.equals(lookupUrl)) lookupSongAt = 0;
                    String[] st = streamText;
                    String now = source.url();
                    if (st != null && url.equals(streamUrl) && now != null && now.equals(url) && source.playing())
                        sink.song(st[0], st[1]);
                });
                return;
            }
            final String[] s = song;
            handler.post(() -> {
                String now = source.url();
                if (now != null && now.equals(url) && source.playing()) {
                    lookupUrl = url;
                    lookupSongAt = System.currentTimeMillis();
                    sink.song(s[0], s[1]);
                }
            });
          } finally {
            inFlight.remove(url);
          }
        }, "now-playing").start();
    }

    private static String hostOf(String url) {
        try { return new URL(url).getHost(); } catch (Exception e) { return "?"; }
    }

    /** AzuraCast stream address: https://host/listen/<station>/<file>. */
    private static final Pattern AZURA = Pattern.compile("^(https?://[^/]+)/listen/([^/?#]+)/");

    /**
     * The song on the station server's status page, trying (once per station,
     * then remembering which works) AzuraCast, Icecast, then Shoutcast v2.
     */
    private String[] statusPageNow(String url, String stationName) throws Exception {
        String known = method.get(url);
        URL u = new URL(url);
        String base = u.getProtocol() + "://" + u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "");
        // The mount as the server writes it in listenurl: "/radio 2rdj", not "/radio%202rdj".
        String mount = java.net.URLDecoder.decode(u.getPath(), "UTF-8").toLowerCase(java.util.Locale.ROOT);
        Matcher az = AZURA.matcher(url);
        String[] order = known != null && !known.startsWith("none@") ? new String[]{known}
                : new String[]{"azura", "icecast", "shoutcast", "shoutcast1"};
        StringBuilder why = new StringBuilder();
        for (String m : order) {
            String text = null;
            try {
                if (m.equals("azura")) {
                    if (!az.find()) continue;
                    // The live API, or the static copy AzuraCast also writes (often allowed when the API isn't).
                    String body;
                    try {
                        body = get(az.group(1) + "/api/nowplaying/" + az.group(2));
                    } catch (Exception apiFailed) {
                        body = get(az.group(1) + "/api/nowplaying_static/" + az.group(2) + ".json");
                    }
                    org.json.JSONObject j = new org.json.JSONObject(body);
                    // AzuraCast says "Station Offline" when its own broadcast isn't the one
                    // on air (e.g. the stream is relayed from elsewhere): no song to show.
                    if (!j.optBoolean("is_online", true)) {
                        text = "";
                        if (!m.equals(known)) { method.put(url, m); DiagLog.log(who + " now playing: azura status says offline for " + stationName); }
                        return null;
                    }
                    org.json.JSONObject now = j.optJSONObject("now_playing");
                    org.json.JSONObject songJ = now == null ? null : now.optJSONObject("song");
                    if (songJ == null) throw new java.io.IOException("no song");
                    String a = str(songJ, "artist").trim(), t = str(songJ, "title").trim();
                    text = !a.isEmpty() && !t.isEmpty() ? a + " - " + t : str(songJ, "text").trim();
                } else if (m.equals("icecast")) {
                    org.json.JSONObject ice = new org.json.JSONObject(get(base + "/status-json.xsl")).optJSONObject("icestats");
                    if (ice == null) throw new java.io.IOException("no icestats");
                    org.json.JSONArray arr = ice.optJSONArray("source");
                    org.json.JSONObject pick = null;
                    if (arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            org.json.JSONObject src = arr.optJSONObject(i);
                            if (src == null) continue;
                            String lu = str(src, "listenurl");
                            try { lu = java.net.URLDecoder.decode(lu, "UTF-8"); } catch (Exception ignored) {}
                            if (!mount.isEmpty() && !mount.equals("/") && lu.toLowerCase(java.util.Locale.ROOT).endsWith(mount)) { pick = src; break; }
                        }
                        if (pick == null && arr.length() == 1) pick = arr.optJSONObject(0);
                    } else {
                        pick = ice.optJSONObject("source");
                    }
                    if (pick == null) throw new java.io.IOException("no matching source");
                    String a = str(pick, "artist").trim(), t = str(pick, "title").trim();
                    text = !a.isEmpty() && !t.isEmpty() && !t.contains(" - ") ? a + " - " + t : t;
                } else if (m.equals("shoutcast1")) {
                    // Old Shoutcast (v1): /7.html is "listeners,status,peak,max,unique,bitrate,song".
                    String page = getText(base + "/7.html");
                    String body = page.replaceAll("(?is)<[^>]*>", "").trim();
                    String[] f = body.split(",", 7);
                    if (f.length < 7 || !f[0].trim().matches("\\d+")) throw new java.io.IOException("not a Shoutcast v1 page");
                    text = f[6].trim();
                } else if (m.equals("shoutcast")) {
                    org.json.JSONObject sc = new org.json.JSONObject(get(base + "/stats?json=1"));
                    if (!sc.has("songtitle")) throw new java.io.IOException("no songtitle");
                    text = str(sc, "songtitle").trim();
                }
            } catch (Exception e) {
                if (known != null && known.equals(m)) throw e;   // what used to work failed: report it
                why.append(why.length() == 0 ? "" : ", ").append(m).append(": ")
                        .append(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
                continue;                                       // just probing: try the next kind
            }
            if (!m.equals(known)) {
                method.put(url, m);
                DiagLog.log(who + " now playing: using " + m + " status for " + stationName);
            }
            if (text != null && text.trim().equalsIgnoreCase("Station Offline")) text = "";
            String[] song = text == null || text.isEmpty() ? null : SongText.fromIcy(text, stationName);
            if (song == null && !m.equals(known)) {
                DiagLog.log(who + " now playing: " + m + " status has no song for " + stationName
                        + (text == null || text.isEmpty() ? "" : " (\"" + (text.length() > 60 ? text.substring(0, 60) : text) + "\")"));
            }
            return song;
        }
        // Logged on the first look and on each 10-minute retry, so every check shows why.
        DiagLog.log(who + " now playing: no status page for " + stationName + " (" + (why.length() > 160 ? why.substring(0, 160) : why) + ")");
        method.put(url, "none@" + System.currentTimeMillis());
        return null;
    }

    /** The music playing now on a BBC network: {artist, title}, or null (speech, or nothing marked as now). */
    private static String[] bbcNow(String service) throws Exception {
        String body = get("https://rms.api.bbc.co.uk/v2/services/" + service + "/segments/latest?experience=domestic&offset=0&limit=4");
        org.json.JSONArray data = new org.json.JSONObject(body).optJSONArray("data");
        if (data == null) return null;
        for (int i = 0; i < data.length(); i++) {
            org.json.JSONObject seg = data.optJSONObject(i);
            if (seg == null) continue;
            org.json.JSONObject offset = seg.optJSONObject("offset");
            if (offset == null || !offset.optBoolean("now_playing", false)) continue;
            if (!"music".equals(seg.optString("segment_type", "music"))) return null;
            org.json.JSONObject titles = seg.optJSONObject("titles");
            if (titles == null) return null;
            String artist = str(titles, "primary").trim();
            String title = str(titles, "secondary").trim();
            if (title.isEmpty()) return null;
            return new String[]{artist, title};
        }
        return null;
    }

    /**
     * A small text page (old Shoutcast's /7.html). Those servers send the audio
     * stream to anything that isn't a web browser, so ask as a browser, and
     * refuse anything that isn't text.
     */
    private static String getText(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(TIMEOUT_MS);
            c.setReadTimeout(TIMEOUT_MS);
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) RadioWavehopper");
            int code = c.getResponseCode();
            if (code != 200) throw new java.io.IOException("HTTP " + code);
            String type = c.getContentType();
            if (type == null || !type.toLowerCase(java.util.Locale.ROOT).startsWith("text/")) {
                throw new java.io.IOException("not text (" + type + ")");
            }
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0 && out.size() < 16 * 1024) out.write(buf, 0, n);
                return out.toString("UTF-8");
            }
        } finally {
            c.disconnect();
        }
    }

    private static String get(String url) throws Exception { return get(url, "RadioWavehopper"); }

    private static String get(String url, String userAgent) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(TIMEOUT_MS);
            c.setReadTimeout(TIMEOUT_MS);
            c.setRequestProperty("User-Agent", userAgent);
            c.setRequestProperty("Accept", "application/json");
            int code = c.getResponseCode();
            if (code != 200) throw new java.io.IOException("HTTP " + code);
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0 && out.size() < 512 * 1024) out.write(buf, 0, n);
                return out.toString("UTF-8");
            }
        } finally {
            c.disconnect();
        }
    }
}
