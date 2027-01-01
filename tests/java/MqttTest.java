import com.clean.stickman.core.*;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Map;

/** core/Mqtt: MQTT 3.1.1 packet bytes, the "act mqtt <topic> <payload>" action, validation and STATUS text. */
public class MqttTest {
    static byte[] b(int... v) {
        byte[] r = new byte[v.length];
        for (int i = 0; i < v.length; i++) r[i] = (byte) v[i];
        return r;
    }

    static String hex(byte[] a) {
        StringBuilder s = new StringBuilder();
        for (byte x : a) s.append(String.format("%02x ", x & 0xff));
        return s.toString().trim();
    }

    static void bytes(byte[] exp, byte[] act, String msg) {
        T.yes(Arrays.equals(exp, act), msg + ": expected [" + hex(exp) + "] but was [" + hex(act) + "]");
    }

    static String rep(char c, int n) {
        char[] a = new char[n];
        Arrays.fill(a, c);
        return new String(a);
    }

    public void testConnectPacket() {
        byte[] p = Mqtt.connect("cid", "u", "pw", 60, true);
        bytes(b(0x10, 0x16,
            0x00, 0x04, 'M', 'Q', 'T', 'T',
            0x04, 0xC2, 0x00, 0x3C,
            0x00, 0x03, 'c', 'i', 'd',
            0x00, 0x01, 'u',
            0x00, 0x02, 'p', 'w'), p, "CONNECT with user and password");
    }

    public void testConnectWithoutCredentials() {
        byte[] p = Mqtt.connect("cid", "", "", 30, true);
        bytes(b(0x10, 0x0F,
            0x00, 0x04, 'M', 'Q', 'T', 'T',
            0x04, 0x02, 0x00, 0x1E,
            0x00, 0x03, 'c', 'i', 'd'), p, "CONNECT anonymous: clean session, no user/pass flags");
        // MQTT 3.1.1 forbids a password flag without the user name flag: a password alone goes with an empty user name
        p = Mqtt.connect("c", null, "pw", 60, true);
        bytes(b(0x10, 0x13,
            0x00, 0x04, 'M', 'Q', 'T', 'T',
            0x04, 0xC2, 0x00, 0x3C,
            0x00, 0x01, 'c',
            0x00, 0x00,
            0x00, 0x02, 'p', 'w'), p, "password without user name");
    }

    public void testPublishPacket() {
        bytes(b(0x30, 0x07,
            0x00, 0x03, 'a', '/', 'b',
            'h', 'i'), Mqtt.publish("a/b", "hi", false), "PUBLISH QoS 0");
        bytes(b(0x31, 0x07,
            0x00, 0x03, 'a', '/', 'b',
            'h', 'i'), Mqtt.publish("a/b", "hi", true), "PUBLISH retained");
        bytes(b(0x30, 0x05,
            0x00, 0x03, 'a', '/', 'b'), Mqtt.publish("a/b", "", false), "empty payload");
        bytes(b(0x30, 0x07,
            0x00, 0x03, 'a', '/', 'b',
            0xC3, 0xA9), Mqtt.publish("a/b", "é", false), "payload in UTF-8");
    }

    public void testPublishQos1Packet() {
        bytes(b(0x32, 0x09,
            0x00, 0x03, 'a', '/', 'b',
            0x12, 0x34,
            'h', 'i'), Mqtt.publish("a/b", "hi", false, 1, 0x1234, false), "PUBLISH QoS 1 with packet id");
        bytes(b(0x3A, 0x09,
            0x00, 0x03, 'a', '/', 'b',
            0x12, 0x34,
            'h', 'i'), Mqtt.publish("a/b", "hi", false, 1, 0x1234, true), "retransmission (DUP)");
        bytes(b(0x33, 0x09,
            0x00, 0x03, 'a', '/', 'b',
            0x00, 0x01,
            'h', 'i'), Mqtt.publish("a/b", "hi", true, 1, 1, false), "QoS 1 retained, packet id 1");
        boolean threw = false;
        try { Mqtt.publish("a/b", "hi", false, 2, 1, false); } catch (IllegalArgumentException e) { threw = true; }
        T.yes(threw, "QoS 2 refused");
        threw = false;
        try { Mqtt.publish("a/b", "hi", false, 1, 0, false); } catch (IllegalArgumentException e) { threw = true; }
        T.yes(threw, "packet id 0 refused");
    }

    public void testPingAndDisconnect() {
        bytes(b(0xC0, 0x00), Mqtt.PINGREQ_BYTES, "PINGREQ");
        bytes(b(0xE0, 0x00), Mqtt.DISCONNECT_BYTES, "DISCONNECT");
    }

    public void testRemainingLength() {
        bytes(b(0x00), Mqtt.encodeRemainingLength(0), "0");
        bytes(b(0x7F), Mqtt.encodeRemainingLength(127), "127");
        bytes(b(0x80, 0x01), Mqtt.encodeRemainingLength(128), "128");
        bytes(b(0xFF, 0x7F), Mqtt.encodeRemainingLength(16383), "16383");
        bytes(b(0x80, 0x80, 0x01), Mqtt.encodeRemainingLength(16384), "16384");
        bytes(b(0xFF, 0xFF, 0xFF, 0x7F), Mqtt.encodeRemainingLength(268435455), "max");
        boolean threw = false;
        try { Mqtt.encodeRemainingLength(-1); } catch (IllegalArgumentException e) { threw = true; }
        T.yes(threw, "negative length refused");
        threw = false;
        try { Mqtt.encodeRemainingLength(268435456); } catch (IllegalArgumentException e) { threw = true; }
        T.yes(threw, "oversized length refused");
    }

    public void testPacketRead() throws Exception {
        Mqtt.Packet a = Mqtt.Packet.read(new ByteArrayInputStream(b(0x20, 0x02, 0x00, 0x00)));
        T.yes(a != null && a.type == Mqtt.CONNACK && a.flags == 0 && a.body.length == 2, "CONNACK header");
        T.eq(0, a.connAckCode(), "accepted");
        T.eq(4, Mqtt.Packet.read(new ByteArrayInputStream(b(0x20, 0x02, 0x00, 0x04))).connAckCode(), "bad credentials code");
        T.eq(-1, Mqtt.Packet.read(new ByteArrayInputStream(b(0xD0, 0x00))).connAckCode(), "not a CONNACK");
        T.eq(0x1234, Mqtt.Packet.read(new ByteArrayInputStream(b(0x40, 0x02, 0x12, 0x34))).packetId(), "PUBACK packet id");
        T.eq(-1, Mqtt.Packet.read(new ByteArrayInputStream(b(0xD0, 0x00))).packetId(), "no packet id on PINGRESP");
        T.eq(-1, Mqtt.Packet.read(new ByteArrayInputStream(b(0x40, 0x01, 0x12))).packetId(), "short PUBACK");
        T.yes(Mqtt.Packet.read(new ByteArrayInputStream(b(0xD0, 0x00))).type == Mqtt.PINGRESP, "PINGRESP");
        T.yes(Mqtt.Packet.read(new ByteArrayInputStream(new byte[0])) == null, "clean end of stream");
    }

    public void testPacketReadReassemblesShortReads() throws Exception {
        final byte[] whole = Mqtt.publish("livingroom/tv/play_pause", "hello there", false);
        InputStream slow = new InputStream() {
            int i = 0;
            public int read() { return i < whole.length ? whole[i++] & 0xff : -1; }
            public int read(byte[] buf, int off, int len) {
                if (i >= whole.length) return -1;
                buf[off] = whole[i++];
                return 1;
            }
        };
        Mqtt.Packet p = Mqtt.Packet.read(slow);
        T.yes(p != null && p.type == Mqtt.PUBLISH, "PUBLISH read one byte at a time");
        T.eq(whole.length - 2, p.body.length, "whole body (1-byte header + 1-byte length + body)");
    }

    public void testPacketReadRefusesBrokenStreams() {
        boolean eof = false;
        try { Mqtt.Packet.read(new ByteArrayInputStream(b(0x20, 0x02, 0x00))); }
        catch (EOFException e) { eof = true; }
        catch (IOException e) { }
        T.yes(eof, "truncated body is EOF");

        boolean bad = false;
        try { Mqtt.Packet.read(new ByteArrayInputStream(b(0x30, 0x80, 0x80, 0x80, 0x80, 0x00))); }
        catch (EOFException e) { T.yes(false, "EOF instead of a bad length"); }
        catch (IOException e) { bad = true; }
        T.yes(bad, "5-byte remaining length refused");

        boolean big = false;
        byte[] over = new byte[] { 0x30, (byte) 0x81, (byte) 0x80, 0x04 };   // 65537 bytes
        try { Mqtt.Packet.read(new ByteArrayInputStream(over)); }
        catch (IOException e) { big = true; }
        T.yes(big, "oversized packet refused before reading its body");
    }

    static X509Certificate cert(String name) throws Exception {
        try (InputStream in = new FileInputStream("tests/fixtures/mqtt/" + name)) {
            return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
        }
    }

    public void testCertMatchesHost() throws Exception {
        // CN=ignored.invalid, SAN DNS:localhost, DNS:*.example.com, IP:127.0.0.1
        X509Certificate san = cert("san-cert.pem");
        T.yes(Mqtt.certMatchesHost("localhost", san), "SAN DNS name");
        T.yes(Mqtt.certMatchesHost("LOCALHOST", san), "case-insensitive");
        T.yes(Mqtt.certMatchesHost("localhost.", san), "trailing dot");
        T.yes(Mqtt.certMatchesHost("tv.example.com", san), "wildcard matches one label");
        T.yes(!Mqtt.certMatchesHost("example.com", san), "wildcard does not match the bare domain");
        T.yes(!Mqtt.certMatchesHost("a.b.example.com", san), "wildcard matches only one label");
        T.yes(!Mqtt.certMatchesHost("evil-example.com", san), "wildcard needs the dot");
        T.yes(!Mqtt.certMatchesHost("a.example.com.evil.net", san), "suffix after the wildcard");
        T.yes(Mqtt.certMatchesHost("127.0.0.1", san), "SAN IP address");
        T.yes(!Mqtt.certMatchesHost("127.0.0.2", san), "another IP");
        T.yes(!Mqtt.certMatchesHost("ignored.invalid", san), "the CN is ignored when the SAN has names");
        T.yes(!Mqtt.certMatchesHost("", san), "empty host");
        T.yes(!Mqtt.certMatchesHost(null, san), "null host");
        T.yes(!Mqtt.certMatchesHost("localhost", null), "null certificate");

        // no SAN at all: CN=cn-only.local, the old self-signed style
        X509Certificate cn = cert("cn-cert.pem");
        T.yes(Mqtt.certMatchesHost("cn-only.local", cn), "CN fallback");
        T.yes(!Mqtt.certMatchesHost("localhost", cn), "another name");
        T.eq("cn-only.local", Mqtt.commonName("CN=cn-only.local"), "DN parsing");
        T.eq("a,b.local", Mqtt.commonName("O=Some Org,CN=a\\,b.local"), "escaped comma in the DN");
        T.eq(null, Mqtt.commonName("O=No Common Name"), "no CN");
    }

    public void testConnAckErrors() {
        T.yes(Mqtt.connAckError(4).contains("username"), "rc 4 names the credentials");
        T.yes(Mqtt.connAckError(5).contains("allowed"), "rc 5");
        T.yes(Mqtt.connAckError(9).contains("9"), "unknown code shown");
    }

    public void testActionText() {
        T.eq("act mqtt a/b hi", Mqtt.action("a/b", "hi"), "with message");
        T.eq("act mqtt a/b", Mqtt.action("a/b", ""), "empty message");
        T.eq("act mqtt a/b", Mqtt.action("a/b", null), "null message");

        T.eq("a/b hi", Mqtt.actionArg("act mqtt a/b hi"), "arg with message");
        T.eq("a/b hello world", Mqtt.actionArg("act mqtt a/b hello world"), "arg with spaces");
        T.eq("", Mqtt.actionArg("act mqtt"), "arg missing");
        T.eq(null, Mqtt.actionArg("act mqttx a/b"), "not the mqtt id");
        T.eq(null, Mqtt.actionArg("act boost"), "another action");
        T.eq(null, Mqtt.actionArg("sh echo mqtt"), "shell action");
        T.eq(null, Mqtt.actionArg(null), "null action");

        T.eq(new String[] { "a/b", "hi there" }, Mqtt.parseAction("a/b hi there"), "parse with spaces");
        T.eq(new String[] { "a/b", "" }, Mqtt.parseAction("a/b"), "parse topic only");
        T.eq(new String[] { "a/b", "hi" }, Mqtt.parseAction("  a/b  hi "), "surrounding spaces trimmed");
        T.eq(null, Mqtt.parseAction(""), "empty");
        T.eq(null, Mqtt.parseAction(null), "null");
        T.eq(null, Mqtt.parseAction("a+b hi"), "wildcard topic");
        T.eq(null, Mqtt.parseAction("a/b two\nlines"), "two-line message");
    }

    public void testDescribe() {
        T.eq("MQTT a/b · “hi there”", Mqtt.describe("a/b hi there"), "with message");
        T.eq("MQTT a/b", Mqtt.describe("a/b"), "topic only");
        T.eq("MQTT a/b · “hi”", Actions.describe("act mqtt a/b hi", null), "Actions.describe");
        T.eq("Send MQTT message", Actions.actName(Actions.MQTT), "named");
    }

    public void testDefaultTopicAndMessage() {
        T.eq("stickman/play_pause", Mqtt.defaultTopic("Play/Pause"), "slash to underscore");
        T.eq("stickman/d_pad_up", Mqtt.defaultTopic("D-pad UP"), "spaces and dashes");
        T.eq("stickman/ok", Mqtt.defaultTopic("OK"), "lower case");
        T.eq("stickman/button", Mqtt.defaultTopic(""), "empty name");
        T.eq("stickman/button", Mqtt.defaultTopic(null), "null name");
        T.eq("stickman/button", Mqtt.defaultTopic("  "), "separators only");
        T.eq("stickman/button", Mqtt.defaultTopic("ÄÖ"), "non-ASCII name");
        T.eq("tap", Mqtt.defaultPayload("tap"), "tap");
        T.eq("double", Mqtt.defaultPayload("double"), "double");
        T.eq("hold", Mqtt.defaultPayload("hold"), "hold");
        T.eq("tap", Mqtt.defaultPayload("other"), "unknown layer");
    }

    public void testValidation() {
        T.yes(Mqtt.validTopic("livingroom/tv/play_pause"), "plain topic");
        T.yes(Mqtt.validTopic(rep('a', Mqtt.MAX_TOPIC)), "longest topic");
        T.yes(!Mqtt.validTopic(rep('a', Mqtt.MAX_TOPIC + 1)), "too long");
        T.yes(!Mqtt.validTopic(""), "empty");
        T.yes(!Mqtt.validTopic(null), "null");
        T.yes(!Mqtt.validTopic("a b"), "space");
        T.yes(!Mqtt.validTopic("a\tb"), "tab");
        T.yes(!Mqtt.validTopic("a+b"), "+");
        T.yes(!Mqtt.validTopic("a/#"), "#");
        T.yes(!Mqtt.validTopic("a\u0001b"), "control character");

        T.yes(Mqtt.validPayload(""), "empty payload allowed");
        T.yes(Mqtt.validPayload("hello world"), "plain");
        T.yes(Mqtt.validPayload("héllo ✓"), "unicode");
        T.yes(Mqtt.validPayload(rep('a', Mqtt.MAX_MESSAGE)), "longest message");
        T.yes(!Mqtt.validPayload(rep('a', Mqtt.MAX_MESSAGE + 1)), "too long");
        T.yes(!Mqtt.validPayload(null), "null");
        T.yes(!Mqtt.validPayload("a\nb"), "newline");
        T.yes(!Mqtt.validPayload("a\rb"), "carriage return");
        T.yes(!Mqtt.validPayload("a\tb"), "tab");

        T.eq(null, Mqtt.invalid("a/b", "hi"), "valid pair");
        T.eq(null, Mqtt.invalid("a/b", ""), "empty message allowed");
        T.yes(Mqtt.invalid("", "hi") != null, "missing topic");
        T.yes(Mqtt.invalid("a b", "hi") != null, "space in topic");
        T.yes(Mqtt.invalid("a+", "hi") != null, "wildcard");
        T.yes(Mqtt.invalid("a/b", "line\nbreak") != null, "newline in message");
        T.yes(Mqtt.invalid("a/b", rep('x', Mqtt.MAX_MESSAGE + 1)) != null, "message too long");
        // 100 chars of "é" are 200 bytes: chars fit the limits, the UTF-8 action line does not fit remapd's buffer
        String longTopic = rep('é', 100);
        T.eq(null, Mqtt.invalid(longTopic, rep('x', 10)), "multi-byte topic still within bytes");
        T.yes(Mqtt.invalid(longTopic, rep('x', 40)) != null, "byte length over MAX_ACTION refused");
    }

    public void testBrokerValidation() {
        T.eq(null, Mqtt.invalidBroker("", 1883), "empty host turns it off");
        T.eq(null, Mqtt.invalidBroker("", -1), "empty host ignores the port");
        T.eq(null, Mqtt.invalidBroker(null, 1883), "null host");
        T.eq(null, Mqtt.invalidBroker("192.168.1.10", 1883), "ip");
        T.eq(null, Mqtt.invalidBroker("homeassistant.local", 8883), "hostname");
        T.yes(Mqtt.invalidBroker("http://broker", 1883) != null, "url refused");
        T.yes(Mqtt.invalidBroker("broker:1883", 1883) != null, "host:port refused");
        T.yes(Mqtt.invalidBroker("two words", 1883) != null, "space refused");
        T.yes(Mqtt.invalidBroker("broker", 0) != null, "port 0");
        T.yes(Mqtt.invalidBroker("broker", 70000) != null, "port too big");
    }

    public void testStatusLines() {
        T.eq("STATUS mqtt state=connecting broker=192.168.1.10:1883",
            Mqtt.status("connecting", "192.168.1.10", 1883, null, null), "connecting");
        T.eq("STATUS mqtt state=connected broker=h:1883 test=sent",
            Mqtt.status("connected", "h", 1883, "sent", null), "test sent");
        T.eq("STATUS mqtt state=error broker=h:1883 msg=Connection refused",
            Mqtt.status("error", "h", 1883, null, "Connection refused"), "error");
        T.eq("STATUS mqtt state=off broker=-",
            Mqtt.status("off", "", 0, null, null), "off");

        Map<String, String> st = Mqtt.parseStatus(Mqtt.status("error", "h", 1883, null, "Connection refused by peer"));
        T.eq("error", st.get("state"), "state");
        T.eq("h:1883", st.get("broker"), "broker");
        T.eq("Connection refused by peer", st.get("msg"), "message with spaces");
        T.yes(Mqtt.parseStatus(Mqtt.status("connected", "h", 1883, "sent", null)).containsKey("test"), "test field");
        T.yes(Mqtt.parseStatus(null).isEmpty(), "null status");
    }

    public void testStatusDescription() {
        T.eq("Not set up yet.", Mqtt.describeStatus(Mqtt.parseStatus(null), "", 1883), "no broker saved, no status");
        T.eq("Broker h:1883 saved.", Mqtt.describeStatus(Mqtt.parseStatus(null), "h", 1883), "saved, daemon silent");
        T.eq("Broker h:1883 saved.", Mqtt.describeStatus(Mqtt.parseStatus(Mqtt.status("off", "", 0, null, null)), "h", 1883), "off but saved");
        T.eq("Not set up yet.", Mqtt.describeStatus(Mqtt.parseStatus(Mqtt.status("off", "", 0, null, null)), "", 1883), "off");
        T.eq("Connecting to h:1883…", Mqtt.describeStatus(Mqtt.parseStatus(Mqtt.status("connecting", "h", 1883, null, null)), "h", 1883), "connecting");
        T.eq("Connected to h:1883.", Mqtt.describeStatus(Mqtt.parseStatus(Mqtt.status("connected", "h", 1883, null, null)), "h", 1883), "connected");
        T.eq("Connected to h:1883 · test message sent.",
            Mqtt.describeStatus(Mqtt.parseStatus(Mqtt.status("connected", "h", 1883, "sent", null)), "h", 1883), "test sent");
        T.eq("Can't use h:1883: Connection refused.",
            Mqtt.describeStatus(Mqtt.parseStatus(Mqtt.status("error", "h", 1883, null, "Connection refused")), "h", 1883), "error");
        T.eq("Can't use h:1883.", Mqtt.describeStatus(Mqtt.parseStatus(Mqtt.status("error", "h", 1883, null, null)), "h", 1883), "error without text");
    }

    public void testMqttIsASubmenuActionLikeOpenScreen() {
        T.yes(!Actions.menu().contains(Actions.MQTT), "mqtt is not in the flat menu (it needs a topic)");
        T.yes(Actions.needsArg(Actions.MQTT), "needs an argument");
        T.yes(Actions.ALL.length > 0 && Arrays.asList(Actions.ALL).contains(Actions.MQTT), "listed in ALL");
        T.yes(!Arrays.asList(Actions.ALL).contains(Actions.MQTT_TEST), "test action is not a button action");
        T.yes(Actions.internal(Actions.MQTT_TEST), "test action is internal");
        String hint = Actions.actHint(Actions.MQTT);
        T.yes(!hint.isEmpty() && Character.isLowerCase(hint.charAt(0)) && hint.length() <= 60, "hint: " + hint);
        T.eq("Send MQTT message…  ·  " + hint, Actions.menuLabel(Actions.MQTT, true), "submenu label");
    }
}
