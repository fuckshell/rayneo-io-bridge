package com.zeyu.rayneo.amapbridge;

import android.os.SystemClock;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.ConcurrentHashMap;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The glasses navigation module has no network of its own. It asks the phone
 * with field 2 = 96 ({type:"http.request"}) and expects the phone to perform
 * the call and stream the answer back as 98 (status + headers), 99 (body
 * chunk with the bytes in field 4) and 100 (end). The official app does this
 * for its own sessions only; without it the module launches and then waits.
 */
final class NavProxy {
    static final int REQUEST = 96;
    static final int RESPONSE_HEAD = 98;
    static final int RESPONSE_BODY = 99;
    static final int RESPONSE_END = 100;

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final ExecutorService WORKER =
        Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "nav-proxy");
            t.setDaemon(true);
            return t;
        });
    private static volatile int served;
    private static final ConcurrentHashMap<String, Object> pending = new ConcurrentHashMap<>();
    private static final ThreadLocal<Boolean> writing = new ThreadLocal<>();

    // If the host handles or rejects a request, its decision is final.
    static void observeHostReply(byte[] json) {
        if (json == null || Boolean.TRUE.equals(writing.get())) return;
        try {
            JSONObject message = new JSONObject(new String(json, UTF8));
            String id = message.optString("requestId", message.optString("request_id", ""));
            pending.remove(message.optString("sid") + ":" + id);
        } catch (Exception ignored) { }
    }

    private NavProxy() { }

    static int served() { return served; }

    /** Called for every inbound channel-32 frame after it is decoded. */
    static void onFrame(int field, int exchange, byte[] json) {
        if (json == null) return;
        try {
            JSONObject event = new JSONObject(new String(json, UTF8));
            String sid = event.optString("sid");
            if (field == 50) {
                BridgeDiagnostics.record("nav_display state=" + event.optString("state")
                    + " sid=" + NavWake.shortSession(sid));
            }
            if (!NavWake.owns(sid)) return;
            if (field == NavWake.FIELD_ACK || field == 34) {
                NavFrames.observeAck(event.toString());
                return;
            }
            if (field == NavWake.FIELD_LAUNCHED && event.optInt("code", -1) == 0) {
                BridgeDiagnostics.record("nav_launched sid=" + NavWake.shortSession(sid));
                return;
            }
            String requestId = event.optString("requestId");
            String key = sid + ":" + requestId;
            if (field == 97) {
                pending.remove(key);
                BridgeDiagnostics.record("nav_proxy cancel exchange=" + exchange);
                return;
            }
            if (field != REQUEST || exchange < 1 || requestId.isEmpty()
                    || !"http.request".equals(event.optString("type"))) return;
            final Object ticket = new Object();
            if (pending.size() >= 32 || pending.putIfAbsent(key, ticket) != null) return;
            WORKER.execute(() -> {
                try {
                    if (NavWake.owns(sid) && pending.get(key) == ticket)
                        serve(event, sid, requestId, exchange, key, ticket);
                } catch (Exception error) {
                    BridgeDiagnostics.record("nav_proxy_failed type=" + error.getClass().getSimpleName());
                } finally {
                    pending.remove(key, ticket);
                }
            });
        } catch (Exception ignored) { }
    }

    private static void serve(JSONObject request, String sid, String requestId, int exchange,
            String key, Object ticket) throws Exception {
        URL target = new URL(request.getString("url"));
        String host = target.getHost().toLowerCase(Locale.ROOT);
        if (!"https".equals(target.getProtocol()) || target.getUserInfo() != null
                || (target.getPort() != -1 && target.getPort() != 443)
                || !(host.equals("restapi.amap.com") || host.equals("jsapi.amap.com")
                    || host.matches("jsapi-data[0-9]*[.]amap[.]com"))
                || !"GET".equals(request.optString("method","GET"))) return;
        long maxBytes = Math.min(1048576L, request.optLong("maxResponseBytes", 1048576L));
        long started = SystemClock.elapsedRealtime();
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) target.openConnection();
            connection.setConnectTimeout(8000);
            connection.setReadTimeout((int)Math.min(30000L, Math.max(3000L, request.optLong("timeoutMs", 12000L))));
            connection.setInstanceFollowRedirects(false);
            connection.setRequestProperty("Accept-Encoding", "identity");
            connection.setRequestProperty("User-Agent", "rtos3.2.0");
            int status = connection.getResponseCode();
            JSONObject head = reply(sid, requestId).put("httpStatusCode", status);
            JSONObject out = new JSONObject();
            for (Map.Entry<String, List<String>> entry : connection.getHeaderFields().entrySet()) {
                String name = entry.getKey();
                if (name == null) continue;
                String lower = name.toLowerCase(Locale.ROOT);
                // Transport headers Android adds for its own connection must not
                // reach the module; it manages framing on its side.
                if (lower.startsWith("x-android-") || "transfer-encoding".equals(lower)) continue;
                JSONArray values = new JSONArray();
                for (String value : entry.getValue()) values.put(value);
                out.put(lower, values);
            }
            head.put("headers", out);
            byte[] bytes = read(connection, status, maxBytes);
            if (pending.get(key) != ticket || !NavWake.owns(sid)) return;
            writing.set(true);
            NavWake.sendFrame(RESPONSE_HEAD, head.toString(), null, exchange, 2);
            for (int at = 0; at < bytes.length; at += 4096) {
                if (pending.get(key) != ticket || !NavWake.owns(sid)) return;
                byte[] part = java.util.Arrays.copyOfRange(bytes, at, Math.min(at + 4096, bytes.length));
                JSONObject chunk = reply(sid, requestId).put("bodySize", part.length);
                NavWake.sendFrame(RESPONSE_BODY, chunk.toString(), part, exchange, 2);
            }
            if (pending.get(key) != ticket || !NavWake.owns(sid)) return;
            NavWake.sendFrame(RESPONSE_END, reply(sid, requestId).toString(), null, exchange, 2);
            served++;
            BridgeDiagnostics.record("nav_proxy exchange=" + exchange + " host=" + host + " status=" + status
                + " bytes=" + bytes.length + " elapsed_ms=" + (SystemClock.elapsedRealtime()-started));
        } catch (Exception error) {
            if (pending.get(key) != ticket || !NavWake.owns(sid)) return;
            writing.set(true);
            JSONObject failure = reply(sid, requestId).put("proxySuccess", false)
                .put("proxyErrorCode", "EPROXY").put("proxyErrorMessage", error.getClass().getSimpleName());
            NavWake.sendFrame(RESPONSE_END, failure.toString(), null, exchange, 2);
            BridgeDiagnostics.record("nav_proxy error exchange=" + exchange + " type=" + error.getClass().getSimpleName());
        } finally {
            writing.remove();
            if (connection != null) connection.disconnect();
        }
    }

    private static JSONObject reply(String sid, String requestId) throws Exception {
        return new JSONObject().put("type", "http.response").put("sid", sid)
            .put("requestId", requestId).put("proxySuccess", true)
            .put("proxyErrorCode", JSONObject.NULL).put("proxyErrorMessage", JSONObject.NULL);
    }

    private static byte[] read(HttpURLConnection connection, int status, long maxBytes) throws IOException {
        InputStream in = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
        if (in == null) return new byte[0];
        try (InputStream source = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(8192);
            byte[] buffer = new byte[8192];
            long total = 0;
            int read;
            while ((read = source.read(buffer)) > 0) {
                total += read;
                if (total > maxBytes) throw new IOException("response too large");
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        }
    }

}
