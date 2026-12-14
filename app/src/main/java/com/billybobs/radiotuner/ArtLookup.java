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

    /** Finds and downloads the cover (300x300 JPEG) off the main thread; answers on the main thread. */
    static void findCover(String artist, String title, CoverCallback cb) {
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
                String url = search(a, t);
                if (url == null && !a.isEmpty() && !t.isEmpty()) url = search(t, a);   // "Song - Artist"
                // A common-word artist ("Double") can fill the results with other songs: search the song alone.
                if (url == null && !a.isEmpty() && !t.isEmpty()) url = search(a, t, t);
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
        // "Hall & Oates" = "Daryl Hall & John Oates": every word of one is in the other.
        java.util.List<String> wa = words(a1), wb = words(b1);
        java.util.List<String> shortL = wa.size() <= wb.size() ? wa : wb, longL = shortL == wa ? wb : wa;
        return !shortL.isEmpty() && longL.containsAll(shortL);
    }

    private static java.util.List<String> words(String s) {
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String w : s.split(" ")) if (!w.isEmpty() && !w.equals("and") && !w.equals("the")) out.add(w);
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
