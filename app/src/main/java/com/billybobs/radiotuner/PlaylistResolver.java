package com.billybobs.radiotuner;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Many station websites hand out a playlist file (.pls or .m3u) instead of
 * the stream itself. The players can't open those, so when one is added or
 * tested in Settings we download it once and use the first stream address
 * inside it. HLS playlists (.m3u8) are left alone: the players handle those.
 * Must be called off the main thread (the page's JavaScript bridge thread is fine).
 */
final class PlaylistResolver {
    private PlaylistResolver() {}

    private static final int TIMEOUT_MS = 6000;
    private static final int MAX_BYTES = 64 * 1024;
    private static final Pattern PLS_FILE = Pattern.compile("(?im)^\\s*File\\d+\\s*=\\s*(https?://\\S+)\\s*$");

    /** True for an address whose path ends in .pls or .m3u (not .m3u8). */
    static boolean looksLikePlaylist(String url) {
        if (url == null) return false;
        String path = url.toLowerCase(Locale.ROOT);
        int q = path.indexOf('?');
        if (q >= 0) path = path.substring(0, q);
        int h = path.indexOf('#');
        if (h >= 0) path = path.substring(0, h);
        return path.endsWith(".pls") || path.endsWith(".m3u");
    }

    /** The first stream address inside the playlist, or "" if none could be found. */
    static String resolve(String url) {
        if (!looksLikePlaylist(url)) return "";
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(TIMEOUT_MS);
            c.setReadTimeout(TIMEOUT_MS);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", "RadioWavehopper");
            int code = c.getResponseCode();
            if (code < 200 || code >= 300) {
                DiagLog.log("playlist: HTTP " + code + " for " + url);
                return "";
            }
            String text = readSome(c.getInputStream());
            String found = firstStream(text);
            DiagLog.log("playlist: " + url + " -> " + (found.isEmpty() ? "(no stream found)" : found));
            return found;
        } catch (Exception e) {
            DiagLog.log("playlist: could not read " + url + " (" + e.getClass().getSimpleName() + ")");
            return "";
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Package-private for testing: the first stream address in .pls or .m3u text. */
    static String firstStream(String text) {
        if (text == null) return "";
        Matcher m = PLS_FILE.matcher(text);
        if (m.find()) return m.group(1);
        // HLS playlist served with an .m3u name: leave it as it is.
        if (text.contains("#EXT-X-")) return "";
        for (String line : text.split("\\r?\\n")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("#")) continue;
            String lower = t.toLowerCase(Locale.ROOT);
            if (lower.startsWith("http://") || lower.startsWith("https://")) return t;
        }
        return "";
    }

    private static String readSome(InputStream in) throws java.io.IOException {
        try (InputStream is = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) > 0 && out.size() < MAX_BYTES) out.write(buf, 0, n);
            return out.toString("UTF-8");
        }
    }
}
