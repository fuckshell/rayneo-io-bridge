package com.zeyu.rayneo.amapbridge;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;

/**
 * Strix 1.0.7.x navigation data frames (channel 32, field 2 = 32).
 *
 * Verified against the official 1.0.36 capture in docs/nav-capture-20261205.log:
 *
 *   field 3 (JSON) = {"sid","route_revision","stream_seq","data_type","total_len",
 *                     "fragment_index","fragment_count","fragment_offset","fragment_len","crc32"}
 *   field 4 (pb)   = 08 <data_type> | 1a <len> <payload> | 20 <len(payload)> | 2a 05 "1.0.0"
 *   crc32          = zlib CRC-32 over the whole inner protobuf (all three captured
 *                    status frames reproduce their header crc32 exactly)
 *
 * Without a data_type=2 route frame the glasses stay on "正在等待导航".
 */
final class NavFrames {
    static final int ROUTE = 2, GUIDE = 4, READY = 5, STATUS = 7, TEXT = 8, PROGRESS = 16, STATE = 18;

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final Object LOCK = new Object();

    private static int streamSeq;
    private static int routeRevision = 1;
    private static long routeId;
    private static volatile boolean playing;
    private static volatile boolean accepted;
    private static volatile int ackedSeq;
    private static volatile int lastCode = -1;
    /** The vendor pipeline owns the session; synthetic playback must stay out. */
    static volatile boolean delegated;
    /** Set while a reset wants the host to deliver its own end-of-navigation frame. */
    static volatile boolean releaseEnd;

    private NavFrames() { }

    /* ---------- protobuf writer ---------- */

    private static void varint(ByteArrayOutputStream out, long value) {
        while ((value & ~0x7fL) != 0) {
            out.write((int) (value & 0x7f) | 0x80);
            value >>>= 7;
        }
        out.write((int) value);
    }

    private static void tag(ByteArrayOutputStream out, int field, int wire) {
        varint(out, ((long) field << 3) | wire);
    }

    private static void vint(ByteArrayOutputStream out, int field, long value) {
        tag(out, field, 0);
        varint(out, value);
    }

    private static void bytes(ByteArrayOutputStream out, int field, byte[] value) {
        tag(out, field, 2);
        varint(out, value.length);
        out.write(value, 0, value.length);
    }

    private static void text(ByteArrayOutputStream out, int field, String value) {
        byte[] raw;
        try { raw = value.getBytes(UTF8); } catch (Throwable e) { raw = new byte[0]; }
        bytes(out, field, raw);
    }

    private static void dbl(ByteArrayOutputStream out, int field, double value) {
        tag(out, field, 1);
        long bits = Double.doubleToRawLongBits(value);
        for (int i = 0; i < 8; i++) out.write((int) ((bits >>> (8 * i)) & 0xff));
    }

    /** 18-byte point: f1 = longitude, f2 = latitude, both IEEE-754 little endian. */
    private static byte[] point(double lon, double lat) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(18);
        dbl(out, 1, lon);
        dbl(out, 2, lat);
        return out.toByteArray();
    }

    private static long crc32(byte[] data) {
        CRC32 crc = new CRC32();
        crc.update(data, 0, data.length);
        return crc.getValue();
    }

    /* ---------- frame assembly ---------- */

    /** 08 <type> | 1a <len> payload | 20 <len> | 2a 05 "1.0.0" */
    static byte[] inner(int dataType, byte[] payload) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(payload.length + 16);
        vint(out, 1, dataType);
        bytes(out, 3, payload);
        vint(out, 4, payload.length);
        text(out, 5, "1.0.0");
        return out.toByteArray();
    }

    /** Sends one data frame and returns the sequence number used. */
    static int send(int dataType, byte[] payload) throws Exception {
        String session = NavWake.sessionId();
        if (session == null || session.isEmpty()) throw new IllegalStateException("no navigation session");
        byte[] inner = inner(dataType, payload);
        int seq;
        synchronized (LOCK) { seq = ++streamSeq; }
        String json = "{\"sid\":\"" + session + "\",\"route_revision\":" + routeRevision
            + ",\"stream_seq\":" + seq
            + ",\"data_type\":" + dataType
            + ",\"total_len\":" + inner.length
            + ",\"fragment_index\":0,\"fragment_count\":1,\"fragment_offset\":0"
            + ",\"fragment_len\":" + inner.length
            + ",\"crc32\":" + crc32(inner) + "}";
        NavWake.sendFrame(32, json, inner, 0, 0);
        return seq;
    }

    /**
     * Forwards a frame the vendor SDK already packed. The byte[] handed to
     * e6.a is the finished inner message (08 <type> | 1a <pb> | 20 <len> |
     * 2a 05 "1.0.0"), so it must go out verbatim: wrapping it again makes
     * total_len disagree with the body and the glasses answer code=25
     * INVALID_FRAGMENT with data_type/stream_seq both zero.
     */
    static int sendRaw(int dataType, byte[] inner) throws Exception {
        String session = NavWake.sessionId();
        if (session == null || session.isEmpty()) throw new IllegalStateException("no navigation session");
        int seq;
        synchronized (LOCK) { seq = ++streamSeq; }
        String json = "{\"sid\":\"" + session + "\",\"route_revision\":" + routeRevision
            + ",\"stream_seq\":" + seq
            + ",\"data_type\":" + dataType
            + ",\"total_len\":" + inner.length
            + ",\"fragment_index\":0,\"fragment_count\":1,\"fragment_offset\":0"
            + ",\"fragment_len\":" + inner.length
            + ",\"crc32\":" + crc32(inner) + "}";
        NavWake.sendFrame(32, json, inner, 0, 0);
        return seq;
    }

    static void reset() {
        synchronized (LOCK) { streamSeq = 0; }
        routeRevision = 1;
        ackedSeq = 0;
        lastCode = -1;
        routeId = System.currentTimeMillis() & 0xffffffffL;
        playing = false;
        accepted = false;
    }

    /**
     * The glasses reject every frame with code 21 ROUTE_REVISION_MISMATCH until
     * the header repeats the revision the module already holds. It reports that
     * value in every acknowledgement, so follow it instead of guessing.
     */
    static void observeAck(String text) {
        try {
            org.json.JSONObject j = new org.json.JSONObject(text);
            int rev = j.optInt("route_revision", 0);
            if (rev > 0 && rev != routeRevision) {
                routeRevision = rev;
                BridgeDiagnostics.record("nav_revision adopted=" + rev);
            }
            int code = j.optInt("code", -1);
            int seq = j.optInt("stream_seq", -1);
            if (code >= 0) lastCode = code;
            if (seq > ackedSeq) ackedSeq = seq;
            String reason = j.optString("reason", "");
            BridgeDiagnostics.record("nav_ack dt=" + j.optInt("data_type", -1)
                + " seq=" + j.optInt("stream_seq", -1) + " code=" + code + " reason=" + reason);
            if (code == 0) accepted = true;
        } catch (Throwable error) {
            BridgeDiagnostics.record("nav_ack_parse type=" + error.getClass().getSimpleName());
        }
    }

    static boolean playing() { return playing; }

    /** Highest stream_seq the glasses answered; release the next frame on it. */
    static int acked() { return ackedSeq; }

    static int lastCode() { return lastCode; }

    /* ---------- payloads ---------- */

    /** data_type = 2: the route geometry the waiting screen is missing. */
    static byte[] routePayload(List<double[]> points, int totalMeters, int remainingMeters, String destination) {
        if (points == null || points.size() < 2) throw new IllegalArgumentException("route needs 2+ points");
        long id = routeId == 0 ? 1 : routeId;

        ByteArrayOutputStream body = new ByteArrayOutputStream(256);
        vint(body, 1, totalMeters);
        vint(body, 2, remainingMeters);

        ByteArrayOutputStream head = new ByteArrayOutputStream(40);
        bytes(head, 1, point(points.get(0)[0], points.get(0)[1]));
        bytes(head, 2, point(points.get(1)[0], points.get(1)[1]));
        bytes(body, 3, head.toByteArray());

        int last = points.size() - 1;
        bytes(body, 4, point(points.get(1)[0], points.get(1)[1]));
        bytes(body, 6, point(points.get(1)[0], points.get(1)[1]));
        bytes(body, 7, point(points.get(last)[0], points.get(last)[1]));

        ByteArrayOutputStream seg = new ByteArrayOutputStream(128);
        ByteArrayOutputStream line = new ByteArrayOutputStream(128);
        for (int i = 0; i < points.size(); i++) {
            double[] p = points.get(i);
            bytes(line, 1, point(p[0], p[1]));
        }
        vint(line, 2, 10);
        bytes(seg, 2, line.toByteArray());
        vint(seg, 9, -1);
        bytes(body, 8, seg.toByteArray());

        byte[] bodyBytes = body.toByteArray();

        ByteArrayOutputStream mid = new ByteArrayOutputStream(bodyBytes.length + 12);
        vint(mid, 1, id);
        bytes(mid, 2, bodyBytes);

        byte[] midBytes = mid.toByteArray();

        ByteArrayOutputStream top = new ByteArrayOutputStream(midBytes.length + 12);
        vint(top, 1, id);
        bytes(top, 2, midBytes);

        ByteArrayOutputStream payload = new ByteArrayOutputStream(midBytes.length + 16);
        vint(payload, 1, 2);
        bytes(payload, 3, top.toByteArray());
        return payload.toByteArray();
    }

    /** data_type = 4: turn card (icon, road, distances, remaining seconds). */
    static byte[] guidePayload(int icon, String road, String turn, int meters, int remaining, int seconds) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(96);
        vint(out, 1, icon);
        vint(out, 2, 3);
        text(out, 4, road == null ? "" : road);
        vint(out, 5, meters);
        vint(out, 6, remaining);
        vint(out, 8, seconds);
        vint(out, 9, seconds);
        vint(out, 11, -1);
        bytes(out, 17, new byte[0]);
        return out.toByteArray();
    }

    /** data_type = 8: one line of Chinese guidance text. */
    static byte[] textPayload(String line) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(96);
        vint(out, 1, 1);
        text(out, 2, line == null ? "" : line);
        return out.toByteArray();
    }

    /** data_type = 16: position, speed, remaining time/steps. */
    static byte[] progressPayload(double lon, double lat, double metersLeft, double secondsLeft) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        bytes(out, 1, point(lon, lat));
        dbl(out, 2, metersLeft);
        dbl(out, 4, secondsLeft);
        vint(out, 6, System.currentTimeMillis());
        vint(out, 7, 1);
        vint(out, 11, 1);
        return out.toByteArray();
    }

    /** data_type = 5 / 7 / 18 static status payloads, byte-identical to the capture. */
    static byte[] readyPayload()  { return new byte[]{0x08, 0x03}; }
    static byte[] statusPayload() { return new byte[]{0x08, 0x01, 0x10, 0x03}; }
    static byte[] statePayload()  { return new byte[]{0x08, 0x01}; }

    /* ---------- session playback ---------- */

    /** Full frame set in the official order, so the waiting screen turns into a route. */
    static void play(final String destination, final List<double[]> points,
                     final int totalMeters, final int remainingMeters, final int seconds,
                     final String road, final String turn, final int icon, final String line) {
        if (delegated) {
            BridgeDiagnostics.record("nav_play skipped: native relay owns the session");
            return;
        }
        reset();
        playing = true;
        new Thread(new Runnable() {
            public void run() {
                try {
                    Thread.sleep(300);
                    List<double[]> route = points == null ? new ArrayList<double[]>() : points;
                    if (route.size() < 2) {
                        BridgeDiagnostics.record("nav_play skipped: no route points");
                        playing = false;
                        return;
                    }
                    // Probe first: one tiny status frame teaches us the revision the
                    // module already holds (it answers 21 ROUTE_REVISION_MISMATCH plus
                    // its own route_revision), so the real route is not thrown away.
                    try {
                        send(STATUS, statusPayload());
                        BridgeDiagnostics.record("nav_play probe sent");
                    } catch (Throwable error) {
                        BridgeDiagnostics.record("nav_play probe failed " + PhoneChannel.errorMessage(error));
                    }
                    Thread.sleep(320);
                    if (routeRevision <= 0) routeRevision = 1;
                    BridgeDiagnostics.record("nav_play revision=" + routeRevision);
                    List<byte[]> frames = new ArrayList<byte[]>();
                    List<Integer> types = new ArrayList<Integer>();
                    types.add(ROUTE);    frames.add(routePayload(route, totalMeters, remainingMeters, destination));
                    types.add(STATUS);   frames.add(statusPayload());
                    types.add(STATE);    frames.add(statePayload());
                    types.add(GUIDE);    frames.add(guidePayload(icon, road, turn, totalMeters, remainingMeters, seconds));
                    types.add(READY);    frames.add(readyPayload());
                    types.add(TEXT);     frames.add(textPayload(line));
                    double[] at = route.get(0);
                    types.add(PROGRESS); frames.add(progressPayload(at[0], at[1], remainingMeters, seconds));

                    for (int i = 0; i < frames.size(); i++) {
                        try {
                            int seq = send(types.get(i), frames.get(i));
                            BridgeDiagnostics.record("nav_play out dt=" + types.get(i) + " seq=" + seq
                                + " len=" + frames.get(i).length);
                        } catch (Throwable error) {
                            BridgeDiagnostics.record("nav_play fail dt=" + types.get(i)
                                + " type=" + error.getClass().getSimpleName()
                                + " reason=" + PhoneChannel.errorMessage(error));
                            break;
                        }
                        Thread.sleep(70);
                    }
                    BridgeDiagnostics.record("nav_play done frames=" + frames.size() + " accepted=" + accepted);
                    if (!accepted) {
                        BridgeDiagnostics.record("nav_play releasing session: no frame accepted");
                        NavWake.end();
                    }
                } catch (Throwable error) {
                    BridgeDiagnostics.record("nav_play error type=" + error.getClass().getSimpleName()
                        + " reason=" + PhoneChannel.errorMessage(error));
                } finally {
                    playing = false;
                }
            }
        }, "nav-play").start();
    }
}
