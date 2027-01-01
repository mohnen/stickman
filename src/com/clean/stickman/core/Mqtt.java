package com.clean.stickman.core;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MQTT 3.1.1, the small publish-only part Stickman needs (the "Send MQTT message" button action, see daemon/MqttLink).
 * Pure Java and host-tested: no android.*, nothing newer than Android 5.1 (API 22).
 *
 * A button gesture stores {@code act mqtt <topic> <payload>} in remap.conf; remapd spools it to stickd like every
 * other act rule and stickd writes the PUBLISH to its one open connection. Messages are sent with QoS 1
 * (at-least-once): a press is written straight to the open socket and only counts once the broker answers PUBACK.
 * That matters on a Fire TV, where the app's bridge cuts the shell user's connections when it runs a command: a
 * PUBLISH caught by the cut is sent again (marked DUP) after the automatic reconnect while it is still fresh. A
 * press made while the broker is out of reach waits a few seconds in stickd and is dropped after that (an old press
 * is not a command).
 */
public final class Mqtt {
    private Mqtt() {}

    // ---- limits (remapd keeps a remap.conf action line in a 256-byte buffer; ButtonEditor.MAX_ACTION is 249) ----
    public static final int MAX_TOPIC = 128;
    public static final int MAX_MESSAGE = 200;
    /** Whole action line "act mqtt <topic> <payload>", in UTF-8 bytes (remapd's buffer is 256 bytes). */
    public static final int MAX_ACTION = 249;
    /** Where Settings -> MQTT -> "Send test message" publishes. */
    public static final String TEST_TOPIC = "stickman/test";
    public static final String TEST_PAYLOAD = "hello from Stickman";

    // ---- MQTT 3.1.1 packet types (fixed header high nibble) ----
    public static final int CONNECT = 1, CONNACK = 2, PUBLISH = 3, PUBACK = 4, PINGREQ = 12, PINGRESP = 13, DISCONNECT = 14;
    public static final byte[] PINGREQ_BYTES = { (byte) 0xC0, 0x00 };
    public static final byte[] DISCONNECT_BYTES = { (byte) 0xE0, 0x00 };
    /** No packet this client expects is bigger than this; a larger one from a broken broker is refused. */
    public static final int MAX_PACKET = 64 * 1024;

    // ---- the action: "act mqtt <topic> [payload]" ----

    /** The argument of an "act mqtt …" action ("<topic> [payload]", trimmed), or null when the action is not MQTT. */
    public static String actionArg(String action) {
        if (action == null) return null;
        String a = action.trim();
        if (a.equals("act mqtt")) return "";
        return a.startsWith("act mqtt ") ? a.substring(9).trim() : null;
    }

    /** Parses "<topic> [payload]" (the spool argument) into {topic, payload}; null when it is not a valid message. */
    public static String[] parseAction(String arg) {
        if (arg == null) return null;
        String s = arg.trim();
        if (s.isEmpty()) return null;
        int sp = s.indexOf(' ');
        String topic = sp < 0 ? s : s.substring(0, sp);
        String payload = sp < 0 ? "" : s.substring(sp + 1).trim();
        if (!validTopic(topic) || !validPayload(payload)) return null;
        return new String[] { topic, payload };
    }

    /** The rule text for a topic and message: "act mqtt <topic>" or "act mqtt <topic> <payload>". */
    public static String action(String topic, String payload) {
        return "act mqtt " + topic + (payload == null || payload.isEmpty() ? "" : " " + payload);
    }

    /** One line for the remote editor / remote page: "MQTT livingroom/tv/play_pause · “tap”". */
    public static String describe(String arg) {
        String[] p = parseAction(arg);
        if (p == null) {
            String a = arg == null ? "" : arg.trim();
            return a.isEmpty() ? "MQTT" : "MQTT " + a;
        }
        return "MQTT " + p[0] + (p[1].isEmpty() ? "" : " · “" + p[1] + "”");
    }

    /** Default topic for a button in the editor: "stickman/" + the button's name made lower-case with underscores. */
    public static String defaultTopic(String buttonName) {
        String base = "stickman/";
        StringBuilder b = new StringBuilder(base);
        boolean sep = false;
        if (buttonName != null) {
            for (int i = 0; i < buttonName.length(); i++) {
                char ch = Character.toLowerCase(buttonName.charAt(i));
                if ((ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9')) { b.append(ch); sep = false; }
                else if (!sep && b.length() > base.length()) { b.append('_'); sep = true; }
            }
        }
        while (b.length() > base.length() && b.charAt(b.length() - 1) == '_') b.setLength(b.length() - 1);
        if (b.length() == base.length()) b.append("button");
        return b.toString();
    }

    /** Default message for a gesture: its layer id ("tap", "double" or "hold"). */
    public static String defaultPayload(String layerId) {
        return "double".equals(layerId) || "hold".equals(layerId) ? layerId : "tap";
    }

    /** MQTT topic names: 1..128 characters, no spaces (they separate topic and message in the action), no wildcards. */
    public static boolean validTopic(String t) {
        if (t == null || t.isEmpty() || t.length() > MAX_TOPIC) return false;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c <= ' ' || c == 0x7f || c == '+' || c == '#') return false;
        }
        return true;
    }

    /** Messages are single-line, at most 200 characters (the payload may be empty: it clears a retained message). */
    public static boolean validPayload(String p) {
        if (p == null || p.length() > MAX_MESSAGE) return false;
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            if (c < ' ' || c == 0x7f) return false;
        }
        return true;
    }

    /** null when the topic and message may be saved, else what to tell the user (shown in the button editor). */
    public static String invalid(String topic, String payload) {
        String t = topic == null ? "" : topic.trim();
        String p = payload == null ? "" : payload.trim();
        if (t.isEmpty()) return "Type a topic, for example stickman/play_pause.";
        if (t.length() > MAX_TOPIC) return "The topic is too long (at most " + MAX_TOPIC + " characters).";
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c == '+' || c == '#') return "A topic can't contain + or #.";
            if (c <= ' ' || c == 0x7f) return "A topic can't contain spaces or control characters.";
        }
        if (p.length() > MAX_MESSAGE) return "The message is too long (at most " + MAX_MESSAGE + " characters).";
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            if (c < ' ' || c == 0x7f) return "The message must be a single line.";
        }
        if (action(t, p).getBytes(StandardCharsets.UTF_8).length > MAX_ACTION)
            return "Topic and message together are too long (at most " + MAX_ACTION + " bytes).";
        return null;
    }

    /**
     * null when the broker fields are fine, else what to tell the user. An empty host is allowed: it turns MQTT
     * off (the port is then not looked at).
     */
    public static String invalidBroker(String host, int port) {
        String h = host == null ? "" : host.trim();
        if (h.isEmpty()) return null;
        if (h.length() > 253) return "The broker address is too long.";
        for (int i = 0; i < h.length(); i++) {
            char c = h.charAt(i);
            if (c <= ' ' || c == '/' || c == '@' || c == ':' || c == '[' || c == ']')
                return "Type the broker's address only, for example 192.168.1.10 or homeassistant.local (no http://, no port).";
        }
        if (port < 1 || port > 65535) return "Type a port between 1 and 65535 (1883 normally, 8883 with TLS).";
        return null;
    }

    // ---- STATUS mqtt lines (stickd -> logcat -> Status page / Settings -> MQTT) ----

    /** "STATUS mqtt state=connected broker=host:port [test=sent] [msg=why]"; msg last, may contain spaces. */
    public static String status(String state, String host, int port, String test, String msg) {
        String broker = host == null || host.isEmpty() ? "-" : host + ":" + port;
        return "STATUS mqtt state=" + state + " broker=" + broker
            + (test == null || test.isEmpty() ? "" : " test=" + test)
            + (msg == null || msg.isEmpty() ? "" : " msg=" + msg.replace('\n', ' ').replace('\r', ' '));
    }

    /** The key=value fields of a "STATUS mqtt …" line's rest (after "STATUS mqtt "). */
    public static Map<String, String> parseStatus(String s) {
        Map<String, String> m = new HashMap<>();
        if (s == null) return m;
        int mi = s.indexOf(" msg=");
        String head = mi >= 0 ? s.substring(0, mi) : s;
        if (mi >= 0) m.put("msg", s.substring(mi + 5).trim());
        Matcher kv = Pattern.compile("(state|broker|test)=(\\S+)").matcher(head);
        while (kv.find()) m.put(kv.group(1), kv.group(2));
        return m;
    }

    /** One line for the Settings -> MQTT card. host/port = what is saved in stickd.conf (no status line yet). */
    public static String describeStatus(Map<String, String> st, String host, int port) {
        String saved = host == null || host.isEmpty() ? null : host + ":" + port;
        String state = st == null ? null : st.get("state");
        String b = st == null ? null : st.get("broker");
        if (b == null || b.isEmpty() || "-".equals(b)) b = saved == null ? "the broker" : saved;
        if (state == null || "off".equals(state)) return saved == null ? "Not set up yet." : "Broker " + saved + " saved.";
        switch (state) {
            case "connecting": return "Connecting to " + b + "…";
            case "connected": return "Connected to " + b + ("sent".equals(st.get("test")) ? " · test message sent." : ".");
            case "error": {
                String msg = st.get("msg");
                return "Can't use " + b + (msg == null || msg.isEmpty() ? "." : ": " + msg + ".");
            }
            default: return "Broker " + b + ".";
        }
    }

    // ---- wire format (MQTT 3.1.1, OASIS) ----

    /** Length-prefixed UTF-8 string (2-byte big-endian length, then the bytes). */
    static void writeUtf8(ByteArrayOutputStream o, String s) {
        byte[] b = (s == null ? "" : s).getBytes(StandardCharsets.UTF_8);
        o.write(b.length >>> 8);
        o.write(b.length & 0xff);
        o.write(b, 0, b.length);
    }

    /** Variable-length "remaining length" encoding: 7 bits per byte, high bit = more. */
    public static byte[] encodeRemainingLength(int n) {
        if (n < 0 || n > 268435455) throw new IllegalArgumentException("remaining length: " + n);
        ByteArrayOutputStream o = new ByteArrayOutputStream(4);
        do {
            int b = n % 128;
            n /= 128;
            if (n > 0) b |= 0x80;
            o.write(b);
        } while (n > 0);
        return o.toByteArray();
    }

    private static byte[] packet(int header, byte[] body) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(body.length + 5);
        o.write(header);
        byte[] rl = encodeRemainingLength(body.length);
        o.write(rl, 0, rl.length);
        o.write(body, 0, body.length);
        return o.toByteArray();
    }

    /**
     * CONNECT for MQTT 3.1.1: protocol name "MQTT", level 4, clean session, keepalive, client id, and the user /
     * password when given. MQTT 3.1.1 forbids a password without the user name flag, so a password alone is sent
     * with an empty user name.
     */
    public static byte[] connect(String clientId, String user, String pass, int keepaliveSec, boolean cleanSession) {
        String u = user == null ? "" : user;
        String p = pass == null ? "" : pass;
        boolean hasPass = !p.isEmpty();
        boolean hasUser = !u.isEmpty() || hasPass;
        int flags = (cleanSession ? 0x02 : 0) | (hasUser ? 0x80 : 0) | (hasPass ? 0x40 : 0);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeUtf8(body, "MQTT");
        body.write(4);
        body.write(flags);
        body.write(keepaliveSec >>> 8);
        body.write(keepaliveSec & 0xff);
        writeUtf8(body, clientId == null ? "" : clientId);
        if (hasUser) writeUtf8(body, u);
        if (hasPass) writeUtf8(body, p);
        return packet(0x10, body.toByteArray());
    }

    /** PUBLISH, QoS 0 (no packet id, no acknowledgement); retain sets the retain flag. */
    public static byte[] publish(String topic, String payload, boolean retain) {
        return publish(topic, payload, retain, 0, 0, false);
    }

    /**
     * PUBLISH with QoS 0 or QoS 1. QoS 1 is at-least-once: the variable header carries a 16-bit packet id
     * (1..65535) and the broker answers PUBACK with the same id; dup marks a retransmission. daemon/MqttLink sends
     * QoS 1 only.
     */
    public static byte[] publish(String topic, String payload, boolean retain, int qos, int packetId, boolean dup) {
        if (qos != 0 && qos != 1) throw new IllegalArgumentException("qos: " + qos);
        if (qos == 1 && (packetId < 1 || packetId > 65535)) throw new IllegalArgumentException("packet id: " + packetId);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeUtf8(body, topic);
        if (qos == 1) {
            body.write((packetId >>> 8) & 0xff);
            body.write(packetId & 0xff);
        }
        byte[] p = (payload == null ? "" : payload).getBytes(StandardCharsets.UTF_8);
        body.write(p, 0, p.length);
        int header = 0x30 | (dup ? 0x08 : 0) | (qos == 1 ? 0x02 : 0) | (retain ? 0x01 : 0);
        return packet(header, body.toByteArray());
    }

    /** One packet read whole from a stream, however many reads it takes. */
    public static final class Packet {
        public final int type, flags;
        public final byte[] body;

        Packet(int type, int flags, byte[] body) {
            this.type = type;
            this.flags = flags;
            this.body = body;
        }

        /** Reads one packet; null when the stream ends cleanly between packets. */
        public static Packet read(InputStream in) throws IOException {
            int h = in.read();
            if (h < 0) return null;
            int len = 0, mul = 1, count = 0;
            for (;;) {
                int b = in.read();
                if (b < 0) throw new EOFException("the connection ended inside a packet");
                count++;
                len += (b & 0x7f) * mul;
                if ((b & 0x80) == 0) break;
                if (count >= 4) throw new IOException("malformed packet length");
                mul *= 128;
            }
            if (len > MAX_PACKET) throw new IOException("packet too large: " + len);
            byte[] body = new byte[len];
            int got = 0;
            while (got < len) {
                int r = in.read(body, got, len - got);
                if (r < 0) throw new EOFException("the connection ended inside a packet");
                got += r;
            }
            return new Packet((h >>> 4) & 0x0f, h & 0x0f, body);
        }

        /** CONNACK's return code (0 = accepted), or -1 when this is not a CONNACK. */
        public int connAckCode() {
            return type == CONNACK && body.length >= 2 ? body[1] & 0xff : -1;
        }

        /** PUBACK's packet id, or -1 when this is not a (complete) PUBACK. */
        public int packetId() {
            return type == PUBACK && body.length >= 2 ? ((body[0] & 0xff) << 8) | (body[1] & 0xff) : -1;
        }
    }

    /**
     * Whether an X.509 certificate is issued for host (TLS connections): a subjectAltName DNS name or IP address
     * has to match, and only when the certificate has no name in its subjectAltName extension at all does its
     * Common Name count (old self-signed certificates, as openssl req makes them). A wildcard may only be the whole
     * left-most label (*.example.com). Raw SSLSocket does not check the host name by itself; daemon/MqttLink calls
     * this right after the handshake. (The platform HostnameVerifier is not dependable: on a plain SSLSocket the
     * JDK's own default verifier rejects even a correct certificate.)
     */
    public static boolean certMatchesHost(String host, X509Certificate cert) {
        if (host == null || cert == null) return false;
        String h = host.trim().toLowerCase(Locale.ROOT);
        while (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        if (h.isEmpty()) return false;
        boolean ip = isIpv4(h);
        List<String> dns = new ArrayList<>(), ips = new ArrayList<>();
        try {
            Collection<List<?>> sans = cert.getSubjectAlternativeNames();
            if (sans != null) {
                for (List<?> e : sans) {
                    if (e == null || e.size() < 2 || !(e.get(0) instanceof Integer) || !(e.get(1) instanceof String)) continue;
                    int type = (Integer) e.get(0);
                    String v = (String) e.get(1);
                    if (type == 2) dns.add(v.toLowerCase(Locale.ROOT));
                    else if (type == 7) ips.add(v);
                }
            }
        } catch (CertificateParsingException e) {
            return false;
        }
        if (!dns.isEmpty() || !ips.isEmpty()) {
            if (ip) return ips.contains(h);
            for (String d : dns) if (dnsMatches(h, d)) return true;
            return false;
        }
        String cn = commonName(cert.getSubjectX500Principal().getName());
        if (cn == null) return false;
        cn = cn.trim().toLowerCase(Locale.ROOT);
        return ip ? cn.equals(h) : dnsMatches(h, cn);
    }

    static boolean isIpv4(String h) {
        String[] p = h.split("\\.", -1);
        if (p.length != 4) return false;
        for (String x : p) {
            if (x.isEmpty() || x.length() > 3) return false;
            for (int i = 0; i < x.length(); i++) if (x.charAt(i) < '0' || x.charAt(i) > '9') return false;
            if (Integer.parseInt(x) > 255) return false;
        }
        return true;
    }

    /** DNS name match; "*." stands for exactly one label (a.example.com matches *.example.com, example.com does not). */
    static boolean dnsMatches(String host, String pattern) {
        if (pattern.startsWith("*.")) {
            String rest = pattern.substring(2);
            if (rest.indexOf('.') < 0 || !host.endsWith("." + rest)) return false;
            String label = host.substring(0, host.length() - rest.length() - 1);
            return !label.isEmpty() && label.indexOf('.') < 0;
        }
        return host.equals(pattern);
    }

    /** The CN attribute of an RFC 2253 subject name ("CN=host,O=…" or "O=…,CN=host"), or null. */
    public static String commonName(String dn) {
        if (dn == null) return null;
        int i = 0, n = dn.length();
        while (i < n) {
            int start = i;
            boolean escaped = false;
            while (i < n) {
                char c = dn.charAt(i);
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == ',' || c == ';') break;
                i++;
            }
            String part = dn.substring(start, i).trim();
            if (part.regionMatches(true, 0, "CN=", 0, 3)) return unescape(part.substring(3).trim());
            i++;   // skip the separator
        }
        return null;
    }

    private static String unescape(String s) {
        if (s.indexOf('\\') < 0) return s;
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) { b.append(s.charAt(++i)); continue; }
            b.append(c);
        }
        return b.toString();
    }

    /** What a CONNACK return code means, in the daemon's STATUS line words. */
    public static String connAckError(int rc) {
        switch (rc) {
            case 1: return "the broker doesn't accept MQTT 3.1.1";
            case 2: return "the broker refused the client name";
            case 3: return "the broker is unavailable";
            case 4: return "wrong username or password";
            case 5: return "not allowed (check the username and password)";
            default: return "the broker refused the connection (code " + rc + ")";
        }
    }
}
