package com.billybobs.radiotuner;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;

/**
 * Album-art search for the app's screen. The page can't call Apple's iTunes
 * Search API itself (the WebView refuses it: "Failed to fetch"), so the page
 * asks here and gets the JSON back. Runs off the main thread; the answer goes
 * back to the page through window.__artResult(id, json, error).
 */
final class ArtLookup {
    private static final int TIMEOUT_MS = 6000;
    private static final int MAX_BYTES = 256 * 1024;

    private ArtLookup() {}

    // ---- Covers for Android Auto (same rules as the page's fetchAlbumArt) ----

    interface CoverCallback { void onCover(byte[] jpegOrNull); }

    private static final android.os.Handler MAIN = new android.os.Handler(android.os.Looper.getMainLooper());
    /** Last few covers (and misses), so a repeat of the same song costs no data. */
    private static final java.util.LinkedHashMap<String, byte[]> CACHE =
            new java.util.LinkedHashMap<String, byte[]>(32, 0.75f, true) {
                @Override protected boolean removeEldestEntry(java.util.Map.Entry<String, byte[]> e) { return size() > 30; }
            };
    private static final byte[] MISS = new byte[0];

    private static String key(String artist, String title) {
        return norm(artist) + "|" + norm(title);
    }

    /** A cached cover: the bytes, MISS if known to have none, or null if not looked up yet. */
    static synchronized byte[] cached(String artist, String title) {
        return CACHE.get(key(artist, title));
    }

    private static synchronized void remember(String artist, String title, byte[] cover) {
        CACHE.put(key(artist, title), cover == null ? MISS : cover);
    }

    static boolean isMiss(byte[] b) { return b == MISS; }

    // ---- Stations with their own cover feed (AzuraCast "now playing") ----
    // Their covers come first (they have sleeves iTunes doesn't); iTunes is the fallback.
    private static final String[][] FEEDS = {
            // Chili Classics: Chili Radio's own web player reads this feed.
            {"stream.chiliradio.app/chiliclassics", "https://dj.chiliradio.app/api/nowplaying/chili_radio_x"},
    };

    private static String feedFor(String streamUrl) {
        if (streamUrl == null) return null;
        String u = streamUrl.toLowerCase(java.util.Locale.ROOT);
        for (String[] f : FEEDS) if (u.contains(f[0])) return f[1];
        return null;
    }

    private static boolean sameSong(String want, String got) {
        String a = norm(clean(want)), b = norm(clean(got));
        return !a.isEmpty() && !b.isEmpty() && (a.equals(b) || a.startsWith(b) || b.startsWith(a));
    }

    /**
     * The station's own cover for this song, or null (no feed for this
     * station, song not found, or no picture). Looks at the song playing now,
     * the last few (the stream runs a little behind the feed) and the next one.
     */
    static String stationCover(String streamUrl, String artist, String title) {
        String api = feedFor(streamUrl);
        if (api == null || title == null || title.isEmpty()) return null;
        try {
            org.json.JSONObject o = new org.json.JSONObject(get(api));
            java.util.List<org.json.JSONObject> songs = new java.util.ArrayList<>();
            org.json.JSONObject np = o.optJSONObject("now_playing");
            if (np != null && np.optJSONObject("song") != null) songs.add(np.optJSONObject("song"));
            org.json.JSONArray hist = o.optJSONArray("song_history");
            for (int i = 0; hist != null && i < hist.length() && i < 5; i++) {
                org.json.JSONObject h = hist.optJSONObject(i);
                if (h != null && h.optJSONObject("song") != null) songs.add(h.optJSONObject("song"));
            }
            org.json.JSONObject nx = o.optJSONObject("playing_next");
            if (nx != null && nx.optJSONObject("song") != null) songs.add(nx.optJSONObject("song"));
            for (org.json.JSONObject s : songs) {
                if (!sameSong(title, s.optString("title", ""))) continue;
                if (!artist.isEmpty() && !artistOk(clean(artist), s.optString("artist", ""))) continue;
                String art = s.optString("art", "");
                if (art.isEmpty() || art.contains("generic_song")) return null;   // no picture of its own
                return art;
            }
        } catch (Exception e) {
            DiagLog.log("station cover feed failed (" + e.getClass().getSimpleName() + ")");
        }
        return null;
    }

    /** For the page: the station's own cover URL, or "" - answers via window.__artResult. */
    static void stationCover(MainActivity activity, int id, String streamUrl, String artist, String title) {
        new Thread(() -> answer(activity, id,
                stationCover(streamUrl, artist == null ? "" : artist, title == null ? "" : title)), "station-art").start();
    }

    /** For the page: a backup cover URL (Deezer, then MusicBrainz), or "" - answers via window.__artResult. */
    static void backupCover(MainActivity activity, int id, String artist, String title) {
        new Thread(() -> answer(activity, id,
                backupCover(artist == null ? "" : artist, title == null ? "" : title)), "backup-art").start();
    }

    private static void answer(MainActivity activity, int id, String url) {
        activity.runJs("window.__artResult && window.__artResult(" + id + ","
                + org.json.JSONObject.quote(url == null ? "" : url) + ",\"\");");
    }

    // ---- Backup cover sources, used only when iTunes has no match ----

    /**
     * Deezer, then MusicBrainz + Cover Art Archive. Needs the artist: the
     * result's artist and song must both match. null if neither has it.
     */
    static String backupCover(String artist, String title) {
        String a = clean(artist), t = clean(title);
        if (a.isEmpty() || t.isEmpty()) return null;
        String label = a + " - " + t;
        String url = null;
        try {
            url = deezerCover(a, t, title.trim());
            if (url != null) { DiagLog.log("art backup: Deezer found " + label); return url; }
        } catch (Exception e) {
            DiagLog.log("art backup: Deezer failed (" + e.getClass().getSimpleName() + ")");
        }
        try {
            url = musicBrainzCover(a, t);
            DiagLog.log("art backup: MusicBrainz " + (url != null ? "found " : "none for ") + label);
        } catch (Exception e) {
            DiagLog.log("art backup: MusicBrainz failed (" + e.getClass().getSimpleName() + ")");
        }
        return url;
    }

    private static String q(String s) { return s.replace("\"", " ").trim(); }

    private static String deezerCover(String a, String t, String fullTitle) throws Exception {
        // Last: the full song title alone, brackets and all, since some stations spell
        // the artist differently ("1996 Manchester United FC FA Cup Squad").
        String[] queries = { "artist:\"" + q(a) + "\" track:\"" + q(t) + "\"", q(a) + " " + q(t), q(fullTitle) };
        for (String query : queries) {
            String body = get("https://api.deezer.com/search?limit=25&q=" + URLEncoder.encode(query, "UTF-8"));
            org.json.JSONArray data = new org.json.JSONObject(body).optJSONArray("data");
            for (int i = 0; data != null && i < data.length(); i++) {
                org.json.JSONObject d = data.optJSONObject(i);
                if (d == null) continue;
                org.json.JSONObject ar = d.optJSONObject("artist"), al = d.optJSONObject("album");
                if (ar == null || al == null) continue;
                if (!artistOk(a, ar.optString("name", "")) || !sameSong(t, d.optString("title", ""))) continue;
                String cover = al.optString("cover_big", "");
                if (cover.isEmpty()) cover = al.optString("cover_medium", "");
                if (!cover.isEmpty()) return cover;
            }
        }
        return null;
    }

    private static final String MB_AGENT = "RadioWavehopper/1.3 ( https://github.com/OzRadio-3503/Radio-Wavehopper )";
    private static long lastMusicBrainz = 0;

    /** MusicBrainz asks apps for no more than one request a second. */
    private static synchronized void musicBrainzTurn() throws InterruptedException {
        long wait = lastMusicBrainz + 1100 - android.os.SystemClock.elapsedRealtime();
        if (wait > 0) Thread.sleep(wait);
        lastMusicBrainz = android.os.SystemClock.elapsedRealtime();
    }

    private static String musicBrainzCover(String a, String t) throws Exception {
        musicBrainzTurn();
        String query = "recording:\"" + q(t) + "\" AND artist:\"" + q(a) + "\"";
        HttpURLConnection c = (HttpURLConnection) new URL("https://musicbrainz.org/ws/2/recording/?fmt=json&limit=10&query="
                + URLEncoder.encode(query, "UTF-8")).openConnection();
        String body;
        try {
            c.setConnectTimeout(TIMEOUT_MS);
            c.setReadTimeout(TIMEOUT_MS);
            c.setRequestProperty("User-Agent", MB_AGENT);
            c.setRequestProperty("Accept", "application/json");
            if (c.getResponseCode() != 200) throw new java.io.IOException("HTTP " + c.getResponseCode());
            body = new String(readAll(c.getInputStream()), "UTF-8");
        } finally {
            c.disconnect();
        }
        org.json.JSONArray recs = new org.json.JSONObject(body).optJSONArray("recordings");
        java.util.LinkedHashSet<String> groups = new java.util.LinkedHashSet<>();
        for (int i = 0; recs != null && i < recs.length(); i++) {
            org.json.JSONObject r = recs.optJSONObject(i);
            if (r == null || !sameSong(t, r.optString("title", ""))) continue;
            StringBuilder who = new StringBuilder();
            org.json.JSONArray credit = r.optJSONArray("artist-credit");
            for (int k = 0; credit != null && k < credit.length(); k++) {
                org.json.JSONObject cr = credit.optJSONObject(k);
                if (cr != null) who.append(cr.optString("name", "")).append(' ');
            }
            if (!artistOk(a, who.toString())) continue;
            org.json.JSONArray rels = r.optJSONArray("releases");
            for (int k = 0; rels != null && k < rels.length(); k++) {
                org.json.JSONObject rg = rels.optJSONObject(k) == null ? null : rels.optJSONObject(k).optJSONObject("release-group");
                if (rg != null && !rg.optString("id", "").isEmpty()) groups.add(rg.optString("id"));
            }
        }
        // Cover Art Archive: first release that has a front cover (at most 6 checks).
        int checked = 0;
        for (String id : groups) {
            if (checked++ >= 6) break;
            String url = "https://coverartarchive.org/release-group/" + id + "/front-500";
            HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
            try {
                h.setRequestMethod("HEAD");
                h.setConnectTimeout(TIMEOUT_MS);
                h.setReadTimeout(TIMEOUT_MS);
                h.setRequestProperty("User-Agent", MB_AGENT);
                if (h.getResponseCode() == 200) return url;
            } catch (Exception ignored) {
                // try the next one
            } finally {
                h.disconnect();
            }
        }
        return null;
    }

    /** Finds and downloads the cover (300x300 JPEG) off the main thread; answers on the main thread. */
    static void findCover(String artist, String title, CoverCallback cb) {
        findCover(null, artist, title, cb);
    }

    static void findCover(String streamUrl, String artist, String title, CoverCallback cb) {
        new Thread(() -> {
            byte[] cover = null;
            String label = (artist.isEmpty() ? "" : artist + " - ") + title;
            try {
                // Community-radio style '"Song" by Artist' (or '... on Show on WFMU'): split it.
                java.util.regex.Matcher qb = QUOTED_BY.matcher((artist.isEmpty() ? "" : artist + " - ") + title);
                String a0 = artist, t0 = title;
                if (qb.matches()) { a0 = qb.group(2); t0 = qb.group(1); }
                String a = clean(a0), t = clean(t0);
                if (t.isEmpty()) t = title.trim();
                String url = stationCover(streamUrl, a, t);
                if (url != null) {
                    cover = download(url);
                    if (cover != null) {
                        DiagLog.log("carUI art: station cover for " + label);
                        remember(artist, title, cover);
                        final byte[] result = cover;
                        MAIN.post(() -> cb.onCover(result));
                        return;
                    }
                }
                url = search(a, t);
                if (url == null && !a.isEmpty() && !t.isEmpty()) url = search(t, a);   // "Song - Artist"
                // A common-word artist ("Double") can fill the results with other songs: search the song alone.
                if (url == null && !a.isEmpty() && !t.isEmpty()) url = search(a, t, t);
                if (url == null) url = backupCover(a0, t0);   // Deezer, then MusicBrainz
                if (url != null) cover = download(url);
                DiagLog.log("carUI art: " + (cover != null ? "found" : "none") + " for " + label);
            } catch (Exception e) {
                DiagLog.log("carUI art: failed for " + label + " (" + e.getClass().getSimpleName() + ")");
                cover = null;
                final byte[] none = null;
                MAIN.post(() -> cb.onCover(none));   // a failure isn't remembered: try again next time
                return;
            }
            remember(artist, title, cover);
            final byte[] result = cover;
            MAIN.post(() -> cb.onCover(result));
        }, "car-art").start();
    }

    private static String get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(TIMEOUT_MS);
            c.setReadTimeout(TIMEOUT_MS);
            c.setRequestProperty("User-Agent", "RadioWavehopper");
            if (c.getResponseCode() != 200) throw new java.io.IOException("HTTP " + c.getResponseCode());
            return new String(readAll(c.getInputStream()), "UTF-8");
        } finally {
            c.disconnect();
        }
    }

    private static byte[] download(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(TIMEOUT_MS);
            c.setReadTimeout(TIMEOUT_MS);
            c.setRequestProperty("User-Agent", "RadioWavehopper");
            if (c.getResponseCode() != 200) return null;
            byte[] b = readAll(c.getInputStream());
            return b.length > 0 ? b : null;
        } finally {
            c.disconnect();
        }
    }

    private static byte[] readAll(InputStream in) throws java.io.IOException {
        try (InputStream i = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = i.read(buf)) > 0 && out.size() < MAX_BYTES) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private static String search(String artist, String title) throws Exception {
        return search(artist, title, (artist.isEmpty() ? "" : artist + " ") + title);
    }

    /** The cover URL of the first of up to 25 iTunes results for term whose artist (or, with no artist, song) matches. */
    private static String search(String artist, String title, String term) throws Exception {
        String body = get("https://itunes.apple.com/search?term=" + URLEncoder.encode(term, "UTF-8") + "&entity=song&limit=25");
        org.json.JSONArray results = new org.json.JSONObject(body).optJSONArray("results");
        if (results == null) return null;
        String want = norm(title);
        String start = want.length() > 12 ? want.substring(0, 12) : want;
        for (int i = 0; i < results.length(); i++) {
            org.json.JSONObject r = results.optJSONObject(i);
            if (r == null) continue;
            String art = r.optString("artworkUrl100", "");
            if (art.isEmpty()) continue;
            boolean ok = artist.isEmpty()
                    ? norm(r.optString("trackName", "")).startsWith(start)
                    : artistOk(artist, r.optString("artistName", ""));
            if (ok) return art.replace("100x100bb", "300x300bb");
        }
        return null;
    }

    private static final java.util.regex.Pattern QUOTED_BY = java.util.regex.Pattern.compile(
            "^[\"\u201c](.+?)[\"\u201d]\\s+by\\s+(.+?)(?:\\s+on\\s+.+)?$", java.util.regex.Pattern.CASE_INSENSITIVE);

    static String norm(String s) {
        if (s == null) return "";
        String n = java.text.Normalizer.normalize(s.toLowerCase(java.util.Locale.ROOT), java.text.Normalizer.Form.NFKD)
                .replaceAll("\\p{M}+", "")
                // Apostrophes dropped: "Sniff N the Tears" = "Sniff 'n' the Tears".
                .replaceAll("['\u2018\u2019`]", "")
                .replace("&", " and ")
                .replaceAll("[^a-z0-9 ]+", " ")
                .replaceAll("\\s+", " ")
                .trim();
        return n;
    }

    /** "(Live) (1972)", "[Remastered]", "feat. X", " from 1973" confuse the search. */
    static String clean(String s) {
        if (s == null) return "";
        return s.replaceAll("\\s*[\\(\\[][^\\)\\]]*[\\)\\]]", " ")
                .replaceAll("(?i)\\s+(feat\\.?|ft\\.?|featuring)\\s+.*$", " ")
                .replaceAll("(?i)\\s+from\\s+(19|20)\\d\\d\\s*$", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    static boolean artistOk(String want, String got) {
        String a = norm(want), b = norm(got);
        if (a.isEmpty() || b.isEmpty()) return false;
        String a1 = a.replaceFirst("^the ", ""), b1 = b.replaceFirst("^the ", "");
        if (a1.equals(b1) || b1.contains(a1) || a1.contains(b1)) return true;
        // "Hoodoogurus" = "Hoodoo Gurus": the same once spaces are ignored.
        if (a1.replace(" ", "").equals(b1.replace(" ", ""))) return true;
        // "Hall & Oates" = "Daryl Hall & John Oates": every word of one is in the other.
        java.util.List<String> wa = words(a1), wb = words(b1);
        java.util.List<String> shortL = wa.size() <= wb.size() ? wa : wb, longL = shortL == wa ? wb : wa;
        return !shortL.isEmpty() && longL.containsAll(shortL);
    }

    private static java.util.List<String> words(String s) {
        java.util.List<String> out = new java.util.ArrayList<>();
        // Initials run together: "f a" (from "F.A.") = "fa", "r e m" = "rem".
        StringBuilder letters = new StringBuilder();
        for (String w : s.split(" ")) {
            if (w.length() == 1 && Character.isLetter(w.charAt(0))) { letters.append(w); continue; }
            if (letters.length() > 0) { out.add(letters.toString()); letters.setLength(0); }
            if (!w.isEmpty() && !w.equals("and") && !w.equals("the")) out.add(w);
        }
        if (letters.length() > 0) out.add(letters.toString());
        return out;
    }

    static void search(MainActivity activity, int id, String term) {
        new Thread(() -> {
            String body = "", error = "";
            HttpURLConnection c = null;
            try {
                String q = URLEncoder.encode(term == null ? "" : term, "UTF-8");
                c = (HttpURLConnection) new URL(
                        "https://itunes.apple.com/search?term=" + q + "&entity=song&limit=25").openConnection();
                c.setConnectTimeout(TIMEOUT_MS);
                c.setReadTimeout(TIMEOUT_MS);
                c.setRequestProperty("User-Agent", "RadioWavehopper");
                int code = c.getResponseCode();
                if (code != 200) {
                    error = "HTTP " + code;
                } else {
                    try (InputStream in = c.getInputStream()) {
                        ByteArrayOutputStream out = new ByteArrayOutputStream();
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = in.read(buf)) > 0 && out.size() < MAX_BYTES) out.write(buf, 0, n);
                        body = out.toString("UTF-8");
                    }
                }
            } catch (Exception e) {
                error = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
            } finally {
                if (c != null) c.disconnect();
            }
            activity.runJs("window.__artResult && window.__artResult(" + id + ","
                    + org.json.JSONObject.quote(body) + "," + org.json.JSONObject.quote(error) + ");");
        }, "art-lookup").start();
    }
}
