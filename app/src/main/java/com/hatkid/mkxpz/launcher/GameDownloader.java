package com.hatkid.mkxpz.launcher;

import android.content.Context;

import com.hatkid.mkxpz.AppPaths;
import com.hatkid.mkxpz.Prefs;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Downloads a game archive into the app cache so the launcher can install it.
 *
 * This is the "one tap" path: the player installs the APK, taps one button and
 * the game lands in the library by itself. Nobody has to copy a two gigabyte
 * folder from a PC, fight with the all-files permission or drive the SAF
 * picker.
 */
public final class GameDownloader
{
    /**
     * Archive offered when the library is empty. It is the same file that is
     * published on the release page, so the button and the manual download
     * install exactly the same thing.
     */
    public static final String DEFAULT_URL =
        "https://github.com/Lyco-team/lilyco-game/releases/download/v0.5.0/BlackSouls2-android.zip";

    /**
     * The RPG Maker VX Ace runtime package. Games ship without it because
     * Enterbrain's licence forbids redistributing it with a game, but they
     * still reference its battle themes and its stock sound effects, so a
     * game started without it dies on the first missing {@code Audio/SE}.
     */
    public static final String RTP_URL =
        "https://github.com/Lyco-team/lilyco-game-android/releases/download/v0.5.1/RTP-RPGVXAce.zip";

    private static final int TIMEOUT_MS = 30000;
    private static final int BUFFER = 256 * 1024;

    private GameDownloader() {}

    public interface Listener
    {
        /** Called from the download thread, throttled by the caller. */
        void progress(long done, long total);

        boolean isCancelled();
    }

    /**
     * Archive holding the runtime package for {@code version}, or null when
     * this build does not ship one. Only VX Ace is published so far: XP and VX
     * games are rare enough that nobody has asked, and a wrong package would
     * silently corrupt a game.
     */
    public static String rtpUrl(int version)
    {
        return version == 3 ? RTP_URL : null;
    }

    /** Folder name Enterbrain uses for each RGSS version's runtime package. */
    public static String rtpName(int version)
    {
        switch (version) {
            case 3: return "RPGVXAce";
            case 2: return "RPGVX";
            default: return "Standard";
        }
    }

    /**
     * The runtime package already on the device, or null when it is missing.
     *
     * <p>Lookup order matches {@code MainActivity}: shared storage first so a
     * package the player copied by hand wins, then app storage where the
     * in-app download puts it.
     */
    public static File rtpDir(Context ctx, int version)
    {
        String name = rtpName(version);
        for (File base : new File[] {
                new File(AppPaths.traditional(), "RTP"),
                new File(AppPaths.root(ctx), "RTP")}) {
            File d = new File(base, name);
            if (new File(d, "Graphics").isDirectory())
                return d;
            if (new File(base, "Graphics").isDirectory())
                return base;
        }
        return null;
    }

    /** Where the in-app download unpacks the runtime package. */
    public static File rtpTarget(Context ctx, int version)
    {
        return new File(new File(AppPaths.root(ctx), "RTP"), rtpName(version));
    }

    /** Remembered by the launcher so a custom mirror survives a restart. */
    public static String url(Context ctx)
    {
        String custom = Prefs.get(ctx).getString("game_url", "");
        if (custom != null && !custom.trim().isEmpty())
            return custom.trim();
        return DEFAULT_URL;
    }

    public static void setUrl(Context ctx, String url)
    {
        Prefs.get(ctx).edit().putString("game_url", url == null ? "" : url.trim()).apply();
    }

    /** Human readable name of the archive, used as the game folder name. */
    public static String archiveName(String url)
    {
        String path = url;
        int q = path.indexOf('?');
        if (q >= 0)
            path = path.substring(0, q);
        int slash = path.lastIndexOf('/');
        String name = slash >= 0 ? path.substring(slash + 1) : path;
        if (name.isEmpty())
            name = "game.zip";
        if (name.toLowerCase(java.util.Locale.ROOT).endsWith(".zip"))
            name = name.substring(0, name.length() - 4);
        return name;
    }

    /**
     * Streams {@code url} into {@code target}, following redirects (release
     * assets redirect to a CDN). Returns the number of bytes written.
     */
    public static long download(String url, File target, Listener listener) throws IOException
    {
        HttpURLConnection conn = open(url, 0);
        try {
            long total = contentLength(conn);
            long done = 0;
            try (InputStream in = new BufferedInputStream(conn.getInputStream(), BUFFER);
                 OutputStream out = new FileOutputStream(target)) {
                byte[] buf = new byte[BUFFER];
                int r;
                while ((r = in.read(buf)) > 0) {
                    if (listener != null && listener.isCancelled())
                        throw new IOException("Cancelled");
                    out.write(buf, 0, r);
                    done += r;
                    if (listener != null)
                        listener.progress(done, total);
                }
            }
            return done;
        } finally {
            conn.disconnect();
        }
    }

    /** Follows up to five redirects, which is what the GitHub CDN needs. */
    private static HttpURLConnection open(String url, int depth) throws IOException
    {
        if (depth > 5)
            throw new IOException("Too many redirects");
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(TIMEOUT_MS);
        conn.setReadTimeout(TIMEOUT_MS);
        conn.setInstanceFollowRedirects(false);
        conn.setRequestProperty("User-Agent", "lilyco-game-android");
        conn.setRequestProperty("Accept", "*/*");
        int code = conn.getResponseCode();
        if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
            String next = conn.getHeaderField("Location");
            conn.disconnect();
            if (next == null || next.isEmpty())
                throw new IOException("Redirect without a location");
            return open(next, depth + 1);
        }
        if (code != 200)
            throw new IOException("HTTP " + code + " for " + url);
        return conn;
    }

    private static long contentLength(HttpURLConnection conn)
    {
        String value = conn.getHeaderField("Content-Length");
        if (value == null)
            return 0;
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
