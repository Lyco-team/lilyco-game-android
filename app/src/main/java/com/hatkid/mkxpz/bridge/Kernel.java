package com.hatkid.mkxpz.bridge;

import android.util.Log;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Loads the Lilyco game kernel with {@code dlopen} and talks to it through its C ABI.
 *
 * <p>The kernel is a plain shared object — {@code liblilyco_game.so} — that exports
 * {@code lyco_abi_version} plus a handful of entry points. Nothing in it knows about
 * Android, so the same file works on the desktop and inside a JNI host; this class is
 * the only Android-specific part.
 *
 * <p>Two reasons it is loaded this way instead of through {@code System.loadLibrary}:
 * the kernel is versioned independently of the app, and a mismatch has to be a
 * reported error rather than a crash in the game process.
 */
public final class Kernel {
    private static final String TAG = "mkxp-z[Kernel]";
    private static final String LIBRARY = "liblilyco_game.so";

    /** ABI this app knows how to drive. Bump it here when the kernel changes shape. */
    public static final int ABI = 3;

    private final long mHandle;
    private final File mFile;

    private Kernel(long handle, File file) {
        mHandle = handle;
        mFile = file;
    }

    /** Where the kernel lives inside the app. Null when the build did not ship one. */
    public static File file(android.content.Context context) {
        File direct = new File(context.getApplicationInfo().nativeLibraryDir, LIBRARY);
        if (direct.isFile())
            return direct;
        // A debug build may drop the .so next to the bridge scripts instead.
        File loose = new File(context.getFilesDir(), LIBRARY);
        return loose.isFile() ? loose : null;
    }

    /**
     * Loads the kernel and checks its ABI.
     *
     * @return the kernel, or null with a logged reason when it is absent or incompatible
     */
    public static Kernel load(android.content.Context context) {
        Kernel kernel = open(context);
        note(context, kernel == null ? "kernel unavailable" : "kernel " + kernel.describe());
        return kernel;
    }

    private static Kernel open(android.content.Context context) {
        if (!available()) {
            note(context, "the shim is not in this build");
            return null;
        }
        File file = file(context);
        if (file == null) {
            note(context, "no " + LIBRARY + " in this build");
            return null;
        }
        long handle = nativeOpen(file.getAbsolutePath());
        if (handle == 0) {
            note(context, "could not load " + file.getAbsolutePath() + ": " + lastError());
            return null;
        }
        int version = nativeAbi(handle);
        if (version != ABI) {
            note(context, "kernel at " + file.getAbsolutePath() + " speaks ABI " + version
                + ", this app drives " + ABI);
            nativeClose(handle);
            return null;
        }
        return new Kernel(handle, file);
    }

    /** One line describing the loaded kernel, shown in the launcher drawer. */
    public String describe() {
        return mFile.getName() + " ABI " + ABI + " (" + mFile.getParentFile().getName() + ")";
    }

    /**
     * Appends a line to {@code kernel.log} in the app's files directory.
     *
     * <p>logcat is unreadable inside some containers, so the launcher's own
     * diagnostics go to a file the user can pull with adb.
     */
    public static void note(android.content.Context context, String line) {
        Log.i(TAG, line);
        File log = new File(context.getFilesDir(), "kernel.log");
        try (java.io.FileWriter writer = new java.io.FileWriter(log, true)) {
            writer.write(new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                .format(new java.util.Date()));
            writer.write(' ');
            writer.write(line);
            writer.write('\n');
        } catch (Exception ignored) {}
    }

    /** RGSS generation of a game directory, or 0 when the kernel does not recognise it. */
    public int probe(File game) {
        return nativeProbe(mHandle, game.getAbsolutePath());
    }

    /** Entry count of an RGSS archive, negative on error. */
    public int archiveCount(File archive) {
        return nativeArchiveCount(mHandle, archive.getAbsolutePath());
    }

    /** Extracts an archive into {@code target}; returns how many files were written. */
    public int extract(File archive, File target) {
        return nativeExtract(mHandle, archive.getAbsolutePath(), target.getAbsolutePath());
    }

    /**
     * Asks the kernel to describe a game folder and returns the JSON it wrote.
     *
     * <p>The report carries {@code title_bytes} — the raw bytes of {@code Game.ini}'s
     * {@code Title=} — because Chinese translations ship GBK and the kernel has no
     * encoding tables. {@link #title(String)} decodes it.
     */
    public String boot(File game) {
        File output = new File(game.getParentFile() == null ? game : game.getParentFile(),
            ".lilyco-kernel.json");
        File report = new File(game, ".lilyco-kernel.json");
        int code = nativeBoot(mHandle, game.getAbsolutePath(), report.getAbsolutePath());
        if (code != 0) {
            Log.w(TAG, "boot failed with " + code + ": " + lastError());
            //noinspection ResultOfMethodCallIgnored
            output.delete();
            return null;
        }
        try {
            String body = read(report);
            //noinspection ResultOfMethodCallIgnored
            report.delete();
            return body;
        } catch (Exception error) {
            Log.w(TAG, "could not read the kernel report: " + error.getMessage());
            return null;
        }
    }

    /** Decodes {@code title_bytes} from a boot report the way RPG Maker translations need. */
    public static String title(String report) {
        if (report == null)
            return null;
        try {
            org.json.JSONObject json = new org.json.JSONObject(report);
            String hex = json.optString("title_bytes", "");
            if (hex.isEmpty())
                return json.optString("title", "");
            byte[] bytes = new byte[hex.length() / 2];
            for (int i = 0; i < bytes.length; i++)
                bytes[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
            for (String charset : new String[] {"UTF-8", "Shift_JIS", "GB18030"}) {
                try {
                    String text = new String(bytes, charset);
                    if (!text.contains("\uFFFD"))
                        return text;
                } catch (Exception ignored) {}
            }
            return new String(bytes, "GB18030");
        } catch (Exception error) {
            return null;
        }
    }

    /** Releases the handle. Safe to call twice. */
    public void close() {
        if (mHandle != 0)
            nativeClose(mHandle);
    }

    public File file() {
        return mFile;
    }

    private static String read(File file) throws java.io.IOException {
        byte[] data = new byte[(int) file.length()];
        try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
            int read = 0;
            while (read < data.length) {
                int step = in.read(data, read, data.length - read);
                if (step < 0)
                    break;
                read += step;
            }
        }
        return new String(data, "UTF-8");
    }

    private static String lastError() {
        int size = nativeError(null, 0);
        if (size <= 0)
            return "no detail";
        byte[] buffer = new byte[size + 1];
        int written = nativeError(buffer, buffer.length);
        if (written <= 0)
            return "no detail";
        try {
            return new String(buffer, 0, written, "UTF-8");
        } catch (Exception error) {
            return "unreadable detail";
        }
    }

    // The four entry points the app actually uses. Everything else in the kernel is
    // reachable through them, so the JNI surface stays small on purpose.
    private static native long nativeOpen(String path);
    private static native void nativeClose(long handle);
    private static native int nativeAbi(long handle);
    private static native int nativeProbe(long handle, String game);
    private static native int nativeArchiveCount(long handle, String archive);
    private static native int nativeExtract(long handle, String archive, String target);
    private static native int nativeBoot(long handle, String game, String output);
    private static native int nativeError(byte[] buffer, int capacity);

    private static final List<String> LOADED = new ArrayList<>();

    static {
        try {
            System.loadLibrary("lilyco_kernel");
            LOADED.add("lilyco_kernel");
        } catch (Throwable error) {
            Log.w(TAG, "the kernel shim is not in this build: " + error.getMessage());
        }
    }

    /** True when the shim (and therefore dlopen) is available. */
    public static boolean available() {
        return !LOADED.isEmpty();
    }
}
