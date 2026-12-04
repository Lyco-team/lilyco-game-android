package com.hatkid.mkxpz.bridge;

import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Talks to the Ruby bridge that runs inside the game process.
 *
 * <p>mkxp-z on Android has no HTTP server, so the desktop transport (an HTTP
 * dashboard the browser talks to) is not available here. Both sides already
 * speak a file protocol though: the Rust launcher writes {@code request.json}
 * and the Ruby side answers with {@code reply.json}. The bridge scripts are
 * extracted next to each other, so this class uses the same two files and the
 * same JSON shape, which keeps one bridge implementation for both platforms.
 *
 * <p>Every call is synchronous: the game loop picks the request up on its next
 * frame ({@code Input.update} is hooked), and the caller is already on a
 * background thread because Android forbids blocking the UI thread.
 */
public final class Bridge
{
    private static final String TAG = "mkxp-z[Bridge]";
    private static final long POLL_MS = 16;
    private static final long TIMEOUT_MS = 8000;

    private final File dir;

    public Bridge(File dir)
    {
        this.dir = dir;
    }

    public File directory()
    {
        return dir;
    }

    /** True when the bridge scripts were extracted and the game is running them. */
    public boolean isAvailable()
    {
        return new File(dir, "bridge.rb").isFile() && new File(dir, "reply.json").getParentFile().isDirectory();
    }

    /**
     * Sends one semantic request and returns the reply {@code value}.
     *
     * @throws BridgeException when the game does not answer or answers with an error
     */
    public JSONObject call(String key, JSONObject payload) throws BridgeException
    {
        String id = UUID.randomUUID().toString();
        JSONObject request = new JSONObject();
        try {
            request.put("id", id);
            request.put("key", key);
            request.put("payload", payload == null ? JSONObject.NULL : payload);
        } catch (Exception e) {
            throw new BridgeException("cannot build the request: " + e.getMessage());
        }

        File file = new File(dir, "request.json");
        if (file.exists() && !file.delete())
            throw new BridgeException("the game is busy with another request");

        File scratch = new File(dir, "request.json." + id + ".tmp");
        try (FileOutputStream out = new FileOutputStream(scratch)) {
            out.write(request.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new BridgeException("cannot write the request: " + e.getMessage());
        }
        if (!scratch.renameTo(file))
            throw new BridgeException("cannot hand the request to the game");

        JSONObject reply = await(id);
        try {
            JSONObject value = reply.optJSONObject("value");
            if (value == null)
                return new JSONObject();
            if (value.has("error") && !value.isNull("error")) {
                String error = value.optString("error", "");
                if (!error.isEmpty())
                    throw new BridgeException(error);
            }
            return value;
        } catch (BridgeException e) {
            throw e;
        } catch (Exception e) {
            throw new BridgeException("cannot read the reply: " + e.getMessage());
        }
    }

    /**
     * Like {@link #call} but returns the whole reply, which is what the button
     * requests answer with (they carry the fresh snapshot in {@code state}
     * instead of a {@code value}).
     */
    public JSONObject callRaw(String key, JSONObject payload) throws BridgeException
    {
        String id = UUID.randomUUID().toString();
        JSONObject request = new JSONObject();
        try {
            request.put("id", id);
            request.put("key", key);
            request.put("payload", payload == null ? JSONObject.NULL : payload);
        } catch (Exception e) {
            throw new BridgeException("cannot build the request: " + e.getMessage());
        }
        File file = new File(dir, "request.json");
        if (file.exists() && !file.delete())
            throw new BridgeException("the game is busy with another request");
        File scratch = new File(dir, "request.json." + id + ".tmp");
        try (FileOutputStream out = new FileOutputStream(scratch)) {
            out.write(request.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new BridgeException("cannot write the request: " + e.getMessage());
        }
        if (!scratch.renameTo(file))
            throw new BridgeException("cannot hand the request to the game");
        JSONObject reply = await(id);
        if (reply.has("error") && !reply.isNull("error")) {
            String error = reply.optString("error", "");
            if (!error.isEmpty())
                throw new BridgeException(error);
        }
        return reply;
    }

    /** Reads the snapshot the game publishes every few frames. */
    public JSONObject state()
    {
        String text = read(new File(dir, "state.json"));
        if (text.isEmpty())
            return null;
        try {
            return new JSONObject(text);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Sends an already shaped request. The button, name, capture and quit
     * requests carry their fields at the top level (the Ruby side reads
     * {@code request['frames']} and {@code request['text']} directly), so they
     * cannot go through {@link #call}, which nests everything under
     * {@code payload}.
     */
    public JSONObject send(JSONObject request) throws BridgeException
    {
        String id = UUID.randomUUID().toString();
        try {
            request.put("id", id);
        } catch (Exception e) {
            throw new BridgeException("cannot build the request: " + e.getMessage());
        }

        File file = new File(dir, "request.json");
        if (file.exists() && !file.delete())
            throw new BridgeException("the game is busy with another request");

        File scratch = new File(dir, "request.json." + id + ".tmp");
        try (FileOutputStream out = new FileOutputStream(scratch)) {
            out.write(request.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new BridgeException("cannot write the request: " + e.getMessage());
        }
        if (!scratch.renameTo(file))
            throw new BridgeException("cannot hand the request to the game");

        JSONObject reply = await(id);
        if (reply.has("error") && !reply.isNull("error")) {
            String error = reply.optString("error", "");
            if (!error.isEmpty())
                throw new BridgeException(error);
        }
        return reply;
    }

    private JSONObject await(String id) throws BridgeException
    {
        File reply = new File(dir, "reply.json");
        long deadline = System.currentTimeMillis() + TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            if (reply.isFile()) {
                String text = read(reply);
                if (!text.isEmpty()) {
                    try {
                        JSONObject parsed = new JSONObject(text);
                        if (id.equals(parsed.optString("id"))) {
                            reply.delete();
                            return parsed;
                        }
                    } catch (Exception ignored) {
                        // A half-written file: the game renames atomically, but a
                        // file manager or a previous run may have left junk.
                    }
                }
            }
            try {
                Thread.sleep(POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new BridgeException("interrupted while waiting for the game");
            }
        }
        Log.w(TAG, "no reply for " + id + " in " + TIMEOUT_MS + "ms");
        throw new BridgeException("the game did not answer (is it paused?)");
    }

    private static String read(File file)
    {
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            byte[] data = new byte[(int) raf.length()];
            raf.readFully(data);
            return new String(data, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    /** A trainer action failed, or the game never answered. */
    public static final class BridgeException extends Exception
    {
        public BridgeException(String message)
        {
            super(message);
        }
    }
}
