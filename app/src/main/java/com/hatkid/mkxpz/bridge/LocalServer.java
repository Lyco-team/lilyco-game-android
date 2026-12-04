package com.hatkid.mkxpz.bridge;

import android.content.Context;
import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The in-app counterpart of the desktop dashboard.
 *
 * <p>On the desktop the game is driven by a Rust HTTP server that a browser
 * talks to. Android has no such server, which is why the phone only had the
 * native SDL surface. This class closes that gap: it serves the very same
 * dashboard (packaged under {@code assets/web}) from {@code 127.0.0.1} and
 * answers {@code /api/*} by forwarding to the Ruby bridge over the existing
 * {@code request.json} / {@code reply.json} files.
 *
 * <p>Everything stays on the loopback interface, and every API call needs the
 * per-run bearer token the page receives through its {@code game-capability}
 * meta tag.
 */
public final class LocalServer
{
    private static final String TAG = "mkxp-z[Local]";
    private static final String ASSETS = "web";
    private static final int FRAME_PREFIX = 4;

    private final Context context;
    private final Bridge bridge;
    private final File session;
    private final File gameRoot;
    private final File rtpRoot;
    private final String gameName;
    private final String runtime;
    private final String token;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ServerSocket socket;
    private Thread accept;

    public LocalServer(Context context, Bridge bridge, File session, File gameRoot, File rtpRoot,
                       String gameName, String runtime)
    {
        this.context = context.getApplicationContext();
        this.bridge = bridge;
        this.session = session;
        this.gameRoot = gameRoot;
        this.rtpRoot = rtpRoot;
        this.gameName = gameName == null ? "Game" : gameName;
        this.runtime = runtime == null ? "" : runtime;
        this.token = newToken();
    }

    private static String newToken()
    {
        byte[] raw = new byte[16];
        new SecureRandom().nextBytes(raw);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : raw)
            sb.append(String.format(Locale.ROOT, "%02x", b));
        return sb.toString();
    }

    /** The port the console is published on, so adb can forward to it. */
    public static final int PORT = 8429;

    /** Starts on the console port and returns the base URL. */
    public String start() throws IOException
    {
        if (!running.compareAndSet(false, true))
            return url();
        // A fixed port is what makes `adb forward tcp:8429 tcp:8429` work, and
        // that is the only way to reach the page from a desktop browser when
        // the phone has no shared display.
        socket = bind();
        accept = new Thread(this::loop, "lilyco-http");
        accept.setDaemon(true);
        accept.start();
        // Tell the game it may publish frames and observations now. The Ruby
        // side looks for a marker file because the two processes share no
        // lock family on Android.
        touch("live-state.on");
        touch("live-frame.on");
        return url();
    }

    private ServerSocket bind() throws IOException
    {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        ServerSocket server = new ServerSocket();
        server.setReuseAddress(true);
        try {
            server.bind(new java.net.InetSocketAddress(loopback, PORT), 32);
        } catch (IOException taken) {
            // Another console is still shutting down; any port will do because
            // the WebView learns the real one from url().
            trace("port " + PORT + " busy: " + taken.getMessage());
            server.bind(new java.net.InetSocketAddress(loopback, 0), 32);
        }
        return server;
    }

    public String url()
    {
        return "http://127.0.0.1:" + (socket == null ? 0 : socket.getLocalPort()) + "/";
    }

    /**
     * Appends a line to {@code console.log} in the session directory.
     *
     * <p>Waydroid ships without a usable logcat, so the only way to see what the
     * WebView did is to leave a file behind and read it over {@code lxc-attach}.
     */
    void trace(String text)
    {
        String stamp = new java.text.SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
            .format(new java.util.Date());
        String line = stamp + " " + text + "\n";
        Log.i(TAG, text);
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(
                new File(session, "console.log"), true)) {
            out.write(line.getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
        }
    }

    public void stop()
    {
        running.set(false);
        drop("live-state.on");
        drop("live-frame.on");
        try {
            if (socket != null)
                socket.close();
        } catch (IOException ignored) {
        }
    }

    private void touch(String name)
    {
        try {
            File file = new File(session, name);
            if (!file.exists() && !file.createNewFile())
                Log.w(TAG, "cannot create " + name);
        } catch (IOException e) {
            Log.w(TAG, "cannot create " + name + ": " + e.getMessage());
        }
    }

    private void drop(String name)
    {
        File file = new File(session, name);
        if (file.exists() && !file.delete())
            Log.w(TAG, "cannot remove " + name);
    }

    private void loop()
    {
        while (running.get()) {
            try {
                final Socket client = socket.accept();
                Thread worker = new Thread(() -> serve(client), "lilyco-http-c");
                worker.setDaemon(true);
                worker.start();
            } catch (IOException e) {
                if (running.get())
                    Log.w(TAG, "accept failed: " + e.getMessage());
            }
        }
    }

    // ------------------------------------------------------------------ HTTP

    private static final class Request
    {
        String method = "GET";
        String path = "/";
        String query = "";
        final Map<String, String> headers = new HashMap<>();
        byte[] body = new byte[0];
    }

    private void serve(Socket client)
    {
        try (Socket socket = client) {
            socket.setSoTimeout(15000);
            InputStream in = new BufferedInputStream(socket.getInputStream(), 8192);
            OutputStream out = socket.getOutputStream();
            Request request = read(in);
            if (request == null)
                return;
            trace(request.method + " " + request.path);
            route(request, out);
            out.flush();
        } catch (SocketException ignored) {
            // The page navigated away or the frame stream was cancelled.
        } catch (Exception e) {
            trace("request failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private Request read(InputStream in) throws IOException
    {
        Request request = new Request();
        String line = line(in);
        if (line == null || line.isEmpty())
            return null;
        String[] parts = line.split(" ");
        if (parts.length >= 2) {
            request.method = parts[0];
            String target = parts[1];
            int q = target.indexOf('?');
            request.path = q < 0 ? target : target.substring(0, q);
            request.query = q < 0 ? "" : target.substring(q + 1);
        }
        String header;
        while ((header = line(in)) != null && !header.isEmpty()) {
            int colon = header.indexOf(':');
            if (colon > 0)
                request.headers.put(header.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                    header.substring(colon + 1).trim());
        }
        int length = 0;
        String raw = request.headers.get("content-length");
        if (raw != null) {
            try {
                length = Integer.parseInt(raw.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        if (length > 0) {
            byte[] body = new byte[length];
            int read = 0;
            while (read < length) {
                int n = in.read(body, read, length - read);
                if (n < 0)
                    break;
                read += n;
            }
            request.body = body;
        }
        return request;
    }

    private static String line(InputStream in) throws IOException
    {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n')
                break;
            if (c != '\r')
                buffer.write(c);
            if (buffer.size() > 8192)
                break;
        }
        if (c < 0 && buffer.size() == 0)
            return null;
        return buffer.toString("UTF-8");
    }

    private void route(Request request, OutputStream out) throws IOException
    {
        String path = request.path;

        if (path.equals("/healthz")) {
            json(out, 200, "{\"status\":\"ok\"}");
            return;
        }
        if (path.equals("/readyz")) {
            boolean ready = bridge != null && bridge.state() != null;
            json(out, ready ? 200 : 503, ready ? "{\"status\":\"ok\"}" : "{\"status\":\"starting\"}");
            return;
        }

        if (path.startsWith("/api/")) {
            if (!authorized(request)) {
                json(out, 401, "{\"code\":\"unauthorized\",\"message\":\"Set the bearer token from the page.\"}");
                return;
            }
            if (path.equals("/api/live")) {
                stream(out);
                return;
            }
            api(request, out);
            return;
        }

        if (path.equals("/live-frame")) {
            frames(out);
            return;
        }

        if (path.startsWith("/media/")) {
            media(decode(path.substring("/media/".length())), out);
            return;
        }
        if (path.equals("/frame.png")) {
            framePng(out);
            return;
        }

        asset(path.equals("/") ? "/index.html" : path, out);
    }

    private boolean authorized(Request request)
    {
        String header = request.headers.get("authorization");
        if (header == null || !header.startsWith("Bearer "))
            return false;
        String given = header.substring("Bearer ".length()).trim();
        return MessageDigest.isEqual(given.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8));
    }

    // -------------------------------------------------------------- API glue

    private void api(Request request, OutputStream out) throws IOException
    {
        String path = request.path.substring("/api/".length());
        JSONObject payload = payload(request);
        try {
            switch (path) {
                case "status": {
                    JSONObject state = bridge == null ? null : bridge.state();
                    if (state == null)
                        json(out, 200, "null");
                    else
                        json(out, 200, state.toString());
                    return;
                }
                case "game/runtime":
                    json(out, 200, runtimeJson());
                    return;
                case "game/observe":
                    reply(out, bridge.call("observe", null));
                    return;
                case "game/act": {
                    JSONObject value = bridge.call("act", payload);
                    if (!value.has("observation"))
                        value.put("observation", JSONObject.NULL);
                    reply(out, value);
                    return;
                }
                case "game/window":
                    reply(out, bridge.call("window", payload));
                    return;
                case "game/scenes":
                    reply(out, bridge.call("scenes", null));
                    return;
                case "game/event":
                    reply(out, bridge.call("event", payload));
                    return;
                case "game/flags":
                    reply(out, bridge.call("flags", payload));
                    return;
                case "game/route":
                    reply(out, bridge.call("route", payload));
                    return;
                case "game/engine-api":
                    reply(out, bridge.call("catalog", payload));
                    return;
                case "game/gallery":
                    reply(out, bridge.call("gallery", payload));
                    return;
                case "game/trainer": {
                    if ("GET".equals(request.method)) {
                        reply(out, bridge.call("trainer-report", payload));
                    } else {
                        JSONObject value = bridge.call("trainer", payload);
                        if (!value.has("observation"))
                            value.put("observation", JSONObject.NULL);
                        reply(out, value);
                    }
                    return;
                }
                case "step":
                    reply(out, step(payload));
                    return;
                case "name":
                    reply(out, name(payload));
                    return;
                case "capture":
                    capture();
                    json(out, 200, String.valueOf(bridge.state()));
                    return;
                case "launch": {
                    JSONObject state = bridge.state();
                    json(out, 200, state == null ? "null" : state.toString());
                    return;
                }
                case "stop": {
                    JSONObject quit = new JSONObject();
                    quit.put("key", "quit");
                    bridge.send(quit);
                    json(out, 200, "null");
                    return;
                }
                case "history":
                    json(out, 200, "[]");
                    return;
                case "data":
                    json(out, 200, "[]");
                    return;
                case "records":
                case "assets":
                case "play":
                    json(out, 501, "{\"code\":\"device_unsupported\",\"message\":\"The in-app console does not expose this view yet.\"}");
                    return;
                default:
                    json(out, 404, "{\"code\":\"not_found\",\"message\":\"Unknown endpoint\"}");
            }
        } catch (Bridge.BridgeException e) {
            json(out, 409, error(e.getMessage()));
        } catch (Exception e) {
            json(out, 500, error(e.getClass().getSimpleName() + ": " + e.getMessage()));
        }
    }

    private JSONObject step(JSONObject payload) throws Exception
    {
        String key = payload.optString("key", "");
        int frames = payload.optInt("frames", 1);
        if (frames < 1)
            frames = 1;
        if (frames > 120)
            frames = 120;
        JSONObject request = new JSONObject();
        request.put("key", key);
        request.put("frames", frames);
        // The button handlers read `frames` from the request itself, so this one
        // has to go out flat: wrapping it in `payload` gets the request dropped
        // and the caller only sees a timeout.
        JSONObject reply = bridge.send(request);
        return reply.optJSONObject("state") == null ? new JSONObject() : reply.getJSONObject("state");
    }

    private JSONObject name(JSONObject payload) throws Exception
    {
        JSONObject request = new JSONObject();
        request.put("key", "name");
        request.put("text", payload.optString("name", ""));
        JSONObject reply = bridge.send(request);
        return reply.optJSONObject("state") == null ? new JSONObject() : reply.getJSONObject("state");
    }

    private void capture()
    {
        try {
            JSONObject request = new JSONObject();
            request.put("key", "capture");
            request.put("frames", 1);
            bridge.send(request);
        } catch (Exception e) {
            Log.w(TAG, "capture failed: " + e.getMessage());
        }
    }

    private String runtimeJson()
    {
        JSONObject runtime = new JSONObject();
        try {
            runtime.put("version", 3);
            // This build embeds mkxp-z and always injects the bridge, so the
            // backend is fixed here; the desktop side has to ask instead.
            runtime.put("backend", "mkxp-z");
            runtime.put("bridged", true);
            runtime.put("engine", "RPG Maker VX Ace");
            runtime.put("library", "RGSS300.dll");
            runtime.put("scripts", "Data/Scripts.rvdata2");
            runtime.put("data_extension", "rvdata2");
            runtime.put("archive_extension", "rgss3a");
        } catch (Exception ignored) {
        }
        return runtime.toString();
    }

    private static JSONObject payload(Request request) throws IOException
    {
        if (request.body.length == 0)
            return new JSONObject();
        String text = new String(request.body, StandardCharsets.UTF_8).trim();
        if (text.isEmpty() || "null".equals(text))
            return new JSONObject();
        try {
            return new JSONObject(text);
        } catch (Exception e) {
            throw new IOException("invalid JSON body");
        }
    }

    private static String error(String message)
    {
        JSONObject body = new JSONObject();
        try {
            body.put("code", "bridge_error");
            body.put("message", message == null ? "The game did not answer." : message);
        } catch (Exception ignored) {
        }
        return body.toString();
    }

    // ------------------------------------------------------------ live feeds

    /** Server-sent events: the connection banner plus every new observation. */
    private void stream(OutputStream out) throws IOException
    {
        out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-store\r\n"
            .concat("Connection: keep-alive\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        boolean supported = bridge != null && bridge.state() != null;
        event(out, "connection", "{\"running\":" + supported + ",\"streaming\":" + supported + "}");
        if (!supported) {
            out.flush();
            return;
        }
        File file = new File(session, "live-state.json");
        long seen = -1;
        long idle = 0;
        while (running.get()) {
            long stamp = file.isFile() ? file.lastModified() : -1;
            if (stamp > 0 && stamp != seen) {
                seen = stamp;
                String data = read(file);
                if (!data.isEmpty())
                    event(out, "observation", data);
            } else if (++idle % 100 == 0) {
                out.write(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8));
            }
            out.flush();
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static void event(OutputStream out, String name, String data) throws IOException
    {
        out.write(("event: " + name + "\ndata: " + data.replace("\n", "") + "\n\n")
            .getBytes(StandardCharsets.UTF_8));
    }

    /** Multipart JPEG stream built from the RGBA frames the game publishes. */
    private void frames(OutputStream out) throws IOException
    {
        if (bridge == null || bridge.state() == null) {
            json(out, 409, "{\"code\":\"not_running\",\"message\":\"Start the game first.\"}");
            return;
        }
        String boundary = "lilycoframe";
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=" + boundary
            + "\r\nCache-Control: no-store\r\nConnection: keep-alive\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        File file = new File(session, "live-frame.rgba");
        long seen = -1;
        while (running.get()) {
            long stamp = file.isFile() ? file.lastModified() : -1;
            if (stamp > 0 && stamp != seen) {
                seen = stamp;
                byte[] jpeg = jpeg(file);
                if (jpeg != null) {
                    out.write(("--" + boundary + "\r\nContent-Type: image/jpeg\r\nContent-Length: "
                        + jpeg.length + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                    out.write(jpeg);
                    out.write("\r\n".getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private byte[] jpeg(File file)
    {
        try {
            byte[] raw = readBytes(file);
            if (raw.length < FRAME_PREFIX)
                return null;
            int width = ((raw[0] & 0xFF) << 8) | (raw[1] & 0xFF);
            int height = ((raw[2] & 0xFF) << 8) | (raw[3] & 0xFF);
            long pixels = (long) width * height;
            if (width <= 0 || height <= 0 || pixels > 4096L * 4096L)
                return null;
            if (raw.length < FRAME_PREFIX + pixels * 4)
                return null;
            int[] argb = new int[(int) pixels];
            int offset = FRAME_PREFIX;
            for (int i = 0; i < argb.length; i++) {
                int r = raw[offset] & 0xFF;
                int g = raw[offset + 1] & 0xFF;
                int b = raw[offset + 2] & 0xFF;
                int a = raw[offset + 3] & 0xFF;
                argb[i] = (a << 24) | (r << 16) | (g << 8) | b;
                offset += 4;
            }
            Bitmap bitmap = Bitmap.createBitmap(argb, width, height, Bitmap.Config.ARGB_8888);
            ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.JPEG, 82, jpeg);
            bitmap.recycle();
            return jpeg.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    private void framePng(OutputStream out) throws IOException
    {
        File file = new File(session, "frame.png");
        if (!file.isFile()) {
            byte[] jpeg = new File(session, "live-frame.rgba").isFile() ? jpeg(new File(session, "live-frame.rgba")) : null;
            if (jpeg == null) {
                json(out, 404, "{\"code\":\"no_frame\",\"message\":\"No frame captured yet.\"}");
                return;
            }
            binary(out, "image/jpeg", jpeg);
            return;
        }
        binary(out, "image/png", readBytes(file));
    }

    // -------------------------------------------------------------- assets

    private void asset(String path, OutputStream out) throws IOException
    {
        String name = path.startsWith("/") ? path.substring(1) : path;
        if (name.contains("..")) {
            json(out, 400, "{\"code\":\"bad_path\",\"message\":\"Invalid path\"}");
            return;
        }
        AssetManager assets = context.getAssets();
        byte[] data;
        try (InputStream in = assets.open(ASSETS + "/" + name)) {
            data = readAll(in);
        } catch (IOException e) {
            // Unknown file: hand it to the module loader so a deep link does
            // not die on a missing favicon, but keep the 404 honest.
            json(out, 404, "{\"code\":\"not_found\",\"message\":\"No such file\"}");
            return;
        }
        if (name.equals("index.html")) {
            String html = new String(data, StandardCharsets.UTF_8)
                .replace("__CAPABILITY__", token)
                .replace("__GAME_NAME__", escape(gameName))
                .replace("__GAME_RUNTIME__", escape(runtime));
            data = html.getBytes(StandardCharsets.UTF_8);
        }
        binary(out, mime(name), data);
    }

    /**
     * Serves a game asset, the way the desktop server does.
     *
     * <p>The gallery addresses pictures and audio by their RGSS paths
     * ({@code Graphics/Pictures/x.jpg}, {@code Audio/BGM/y.ogg}), and a game
     * that ships without its runtime package prefixes them with {@code rtp/}.
     * Only the four media folders are reachable, so the console cannot read
     * {@code Data} or anything above the game folder.
     */
    private void media(String path, OutputStream out) throws IOException
    {
        File base = gameRoot;
        String relative = path;
        if (relative.startsWith("rtp/")) {
            base = rtpRoot;
            relative = relative.substring("rtp/".length());
        }
        File file = resolveMedia(base, relative);
        if (file == null) {
            trace("media miss " + path + " base=" + (base == null ? "null" : base.getAbsolutePath()));
            json(out, 404, "{\"code\":\"not_found\",\"message\":\"No such asset\"}");
            return;
        }
        long length = file.length();
        byte[] data = new byte[(int) length];
        try (InputStream in = new FileInputStream(file)) {
            int read = 0;
            while (read < data.length) {
                int step = in.read(data, read, data.length - read);
                if (step < 0)
                    break;
                read += step;
            }
        }
        binary(out, mediaType(file.getName()), data);
    }

    private static File resolveMedia(File base, String path) throws IOException
    {
        if (base == null)
            return null;
        String[] parts = path.split("/");
        if (parts.length < 2)
            return null;
        String section = parts[0];
        if (!section.equals("Graphics") && !section.equals("Audio") && !section.equals("Movies"))
            return null;
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".") || part.equals(".."))
                return null;
        }
        File root = base.getCanonicalFile();
        File file = new File(root, path).getCanonicalFile();
        if (!file.getPath().startsWith(root.getPath() + File.separator))
            return null;
        if (!file.isFile())
            return null;
        return file;
    }

    private static String mediaType(String name)
    {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".bmp")) return "image/bmp";
        if (lower.endsWith(".ogg")) return "audio/ogg";
        if (lower.endsWith(".wav")) return "audio/wav";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".m4a")) return "audio/mp4";
        if (lower.endsWith(".flac")) return "audio/flac";
        if (lower.endsWith(".mp4")) return "video/mp4";
        if (lower.endsWith(".webm")) return "video/webm";
        return "application/octet-stream";
    }

    /** Percent-decodes a path segment; names in RPG Maker games are rarely ASCII. */
    private static String decode(String value)
    {
        try {
            return java.net.URLDecoder.decode(value, "UTF-8");
        } catch (Exception e) {
            return value;
        }
    }

    private static String mime(String name)
    {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".html")) return "text/html; charset=utf-8";
        if (lower.endsWith(".js")) return "text/javascript; charset=utf-8";
        if (lower.endsWith(".css")) return "text/css; charset=utf-8";
        if (lower.endsWith(".json")) return "application/json; charset=utf-8";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".woff2")) return "font/woff2";
        if (lower.endsWith(".ico")) return "image/x-icon";
        return "application/octet-stream";
    }

    private static String escape(String text)
    {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    // ------------------------------------------------------------- responses

    private static void json(OutputStream out, int status, String body) throws IOException
    {
        byte[] data = body.getBytes(StandardCharsets.UTF_8);
        header(out, status, "application/json; charset=utf-8", data.length);
        out.write(data);
        out.flush();
    }

    private static void reply(OutputStream out, JSONObject value) throws IOException
    {
        json(out, 200, value == null ? "null" : value.toString());
    }

    private static void binary(OutputStream out, String type, byte[] data) throws IOException
    {
        header(out, 200, type, data.length);
        out.write(data);
        out.flush();
    }

    private static void header(OutputStream out, int status, String type, int length) throws IOException
    {
        String head = "HTTP/1.1 " + status + " " + reason(status) + "\r\n"
            + "Content-Type: " + type + "\r\n"
            + "Content-Length: " + length + "\r\n"
            + "Cache-Control: no-store\r\n"
            + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
    }

    private static String reason(int status)
    {
        switch (status) {
            case 200: return "OK";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 404: return "Not Found";
            case 409: return "Conflict";
            case 500: return "Internal Server Error";
            case 501: return "Not Implemented";
            case 503: return "Service Unavailable";
            default: return "OK";
        }
    }

    // ---------------------------------------------------------------- files

    private static String read(File file)
    {
        try {
            return new String(readBytes(file), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private static byte[] readBytes(File file)
    {
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            byte[] data = new byte[(int) raf.length()];
            raf.readFully(data);
            return data;
        } catch (Exception e) {
            return new byte[0];
        }
    }

    private static byte[] readAll(InputStream in) throws IOException
    {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int read;
        while ((read = in.read(chunk)) > 0)
            buffer.write(chunk, 0, read);
        return buffer.toByteArray();
    }
}
