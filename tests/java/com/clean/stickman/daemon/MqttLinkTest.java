package com.clean.stickman.daemon;

import com.clean.stickman.core.Mqtt;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * daemon/MqttLink against a tiny loopback MQTT broker: CONNECT with credentials, QoS 1 PUBLISH with PUBACK,
 * queued and immediate messages, the test message, stale presses dropped, an unacknowledged PUBLISH retried
 * (connection cut and missing PUBACK), ping / silent broker reconnect, conf change and refused credentials.
 */
public class MqttLinkTest {
    static void yes(boolean c, String m) { if (!c) throw new AssertionError(m); }

    static Stickd daemon(int port, String user, String pass) throws Exception {
        File dir = Files.createTempDirectory("stickd-mqtt").toFile();
        Stickd d = new Stickd(dir.getPath());
        conf(d, port, user, pass);
        return d;
    }

    static void write(Stickd d, String text) throws Exception {
        try (FileOutputStream o = new FileOutputStream(new File(d.dir, "stickd.conf"))) {
            o.write(text.getBytes(StandardCharsets.UTF_8));
        }
        d.loadConfs();
    }

    static void conf(Stickd d, int port, String user, String pass) throws Exception {
        write(d, "mqtt.host=127.0.0.1\nmqtt.port=" + port + "\nmqtt.user=" + (user == null ? "" : user)
            + "\nmqtt.pass=" + (pass == null ? "" : pass) + "\n");
    }

    /** Empty host turns MQTT off, so the test's worker thread closes its socket and goes idle. */
    static void quiet(Stickd d) throws Exception {
        write(d, "mqtt.host=\n");
        Thread.sleep(600);
    }

    static byte[] connAck(int rc) { return new byte[] { 0x20, 0x02, 0x00, (byte) rc }; }

    static void send(Socket s, byte[] b) throws IOException {
        s.getOutputStream().write(b);
        s.getOutputStream().flush();
    }

    /** CONNECT body: {protocol, level, flags (hex), keepalive, clientId, [user], [pass]}. */
    static List<String> connectInfo(Mqtt.Packet p) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(p.body));
        List<String> out = new ArrayList<>();
        out.add(in.readUTF());
        out.add(Integer.toString(in.readUnsignedByte()));
        out.add(Integer.toHexString(in.readUnsignedByte()));
        out.add(Integer.toString(in.readUnsignedShort()));
        while (in.available() > 0) out.add(in.readUTF());
        return out;
    }

    /** A PUBLISH as the broker sees it. */
    static final class Pub {
        final String topic, payload;
        final int id, qos;
        final boolean dup;

        Pub(String topic, String payload, int id, int qos, boolean dup) {
            this.topic = topic;
            this.payload = payload;
            this.id = id;
            this.qos = qos;
            this.dup = dup;
        }
    }

    static Pub readPub(InputStream in) throws IOException {
        Mqtt.Packet p = Mqtt.Packet.read(in);
        yes(p != null && p.type == Mqtt.PUBLISH, "PUBLISH expected, got " + (p == null ? "EOF" : "type " + p.type));
        int qos = (p.flags >> 1) & 3;
        boolean dup = (p.flags & 0x08) != 0;
        byte[] body = p.body;
        int tl = ((body[0] & 0xff) << 8) | (body[1] & 0xff);
        int pos = 2 + tl, id = 0;
        if (qos > 0) {
            id = ((body[pos] & 0xff) << 8) | (body[pos + 1] & 0xff);
            pos += 2;
        }
        return new Pub(new String(body, 2, tl, StandardCharsets.UTF_8),
            new String(body, pos, body.length - pos, StandardCharsets.UTF_8), id, qos, dup);
    }

    static void ackPub(Socket s, Pub p) throws IOException {
        send(s, new byte[] { 0x40, 0x02, (byte) (p.id >> 8), (byte) (p.id & 0xff) });
    }

    /** Reads the next PUBLISH and PUBACKs it (the broker's side of a delivered message). */
    static Pub recvPublish(Socket s, InputStream in) throws IOException {
        Pub p = readPub(in);
        yes(p.qos == 1 && p.id > 0, "QoS 1 publish with a packet id, got qos " + p.qos + " id " + p.id);
        ackPub(s, p);
        return p;
    }

    static Socket accept(ServerSocket ss) throws IOException {
        ss.setSoTimeout(6000);
        Socket s = ss.accept();
        s.setSoTimeout(6000);
        return s;
    }

    public void testErrorReasons() {
        yes("the broker's certificate is not trusted".equals(MqttLink.reason(new java.io.IOException(
            "(certificate_unknown) PKIX path building failed: SunCertPathBuilderException: unable to find valid certification path"))),
            "JDK untrusted certificate message");
        yes("the broker's certificate is not trusted".equals(MqttLink.reason(new java.io.IOException(
            "Trust anchor for certification path not found."))), "Android untrusted certificate message");
        yes("the certificate does not match localhost".equals(MqttLink.reason(new java.io.IOException(
            "the certificate does not match localhost"))), "host name mismatch kept as written");
        yes("Connection refused".equals(MqttLink.reason(new java.net.ConnectException("Connection refused"))), "plain message");
        yes("SocketTimeoutException".equals(MqttLink.reason(new java.net.SocketTimeoutException())), "no message: class name");
    }

    public void testConnectsWithAuthAndPublishesActionsAndTest() throws Exception {
        ServerSocket ss = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
        Stickd d = null;
        try {
            d = daemon(ss.getLocalPort(), "bob", "s3cret");
            new MqttLink(d).install();
            // a press before the connection is up waits in the queue and goes out right after CONNACK
            d.dispatch("mqtt livingroom/tv/play_pause tap");
            Socket s = accept(ss);
            InputStream in = s.getInputStream();
            Mqtt.Packet cp = Mqtt.Packet.read(in);
            yes(cp != null && cp.type == Mqtt.CONNECT, "CONNECT first");
            List<String> info = connectInfo(cp);
            yes("MQTT".equals(info.get(0)) && "4".equals(info.get(1)), "protocol name and level 4: " + info);
            yes("c2".equals(info.get(2)), "clean session + user name + password flags: " + info);
            yes("60".equals(info.get(3)), "keepalive 60 s: " + info);
            yes(info.get(4).startsWith("stickman-"), "client id: " + info.get(4));
            yes("bob".equals(info.get(5)) && "s3cret".equals(info.get(6)), "user name and password: " + info);
            send(s, connAck(0));
            Pub p = recvPublish(s, in);
            yes("livingroom/tv/play_pause".equals(p.topic) && "tap".equals(p.payload), "queued press: " + p.topic + "=" + p.payload);
            yes(!p.dup, "a first attempt is not DUP");
            // while connected a press goes out at once, and the next one only after its PUBACK
            d.dispatch("mqtt livingroom/tv/mute on");
            p = recvPublish(s, in);
            yes("livingroom/tv/mute".equals(p.topic) && "on".equals(p.payload), "second press: " + p.topic + "=" + p.payload);
            // payload with spaces
            d.dispatch("mqtt a/b hello world");
            p = recvPublish(s, in);
            yes("a/b".equals(p.topic) && "hello world".equals(p.payload), "payload with spaces: " + p.payload);
            // Settings -> MQTT -> Send test message
            d.dispatch("mqtt_test");
            p = recvPublish(s, in);
            yes(Mqtt.TEST_TOPIC.equals(p.topic) && Mqtt.TEST_PAYLOAD.equals(p.payload), "test message: " + p.topic + "=" + p.payload);
            // a bad action is ignored (logged), nothing is published
            d.dispatch("mqtt a+b bad");
            d.dispatch("mqtt a/b ok");
            p = recvPublish(s, in);
            yes("a/b".equals(p.topic) && "ok".equals(p.payload), "bad action dropped, next one sent: " + p.topic + "=" + p.payload);
            s.close();
        } finally {
            if (d != null) quiet(d);
            ss.close();
        }
    }

    public void testUnacknowledgedPublishIsRetriedAfterReconnect() throws Exception {
        long oldTick = MqttLink.TICK_MS;
        long[] oldBackoff = MqttLink.BACKOFF_MS;
        MqttLink.TICK_MS = 50;
        MqttLink.BACKOFF_MS = new long[] { 50, 50 };
        ServerSocket ss = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
        Stickd d = null;
        try {
            d = daemon(ss.getLocalPort(), null, null);
            new MqttLink(d).install();
            Socket s1 = accept(ss);
            InputStream in1 = s1.getInputStream();
            yes(Mqtt.Packet.read(in1).type == Mqtt.CONNECT, "CONNECT");
            send(s1, connAck(0));
            d.dispatch("mqtt a/b hello");
            Pub first = readPub(in1);
            yes("a/b".equals(first.topic) && "hello".equals(first.payload), "first attempt: " + first.topic + "=" + first.payload);
            yes(first.qos == 1 && !first.dup, "QoS 1, not DUP: qos=" + first.qos + " dup=" + first.dup);
            s1.close();   // no PUBACK: the connection was cut (the Fire TV bridge does this when the app runs a command)
            Socket s2 = accept(ss);
            InputStream in2 = s2.getInputStream();
            yes(Mqtt.Packet.read(in2).type == Mqtt.CONNECT, "reconnected");
            send(s2, connAck(0));
            Pub retry = readPub(in2);
            yes(retry.dup, "the retry has DUP set");
            yes(retry.id == first.id && "a/b".equals(retry.topic) && "hello".equals(retry.payload),
                "same packet id and message: id " + retry.id + " vs " + first.id);
            ackPub(s2, retry);
            d.dispatch("mqtt a/b next");
            Pub second = recvPublish(s2, in2);
            yes("next".equals(second.payload) && second.id != retry.id && !second.dup,
                "next message after the PUBACK: " + second.payload + " id " + second.id);
            s2.close();
        } finally {
            MqttLink.TICK_MS = oldTick;
            MqttLink.BACKOFF_MS = oldBackoff;
            if (d != null) quiet(d);
            ss.close();
        }
    }

    public void testMissingPubAckReconnects() throws Exception {
        long oldTick = MqttLink.TICK_MS, oldAck = MqttLink.ACK_TIMEOUT_MS;
        long[] oldBackoff = MqttLink.BACKOFF_MS;
        MqttLink.TICK_MS = 50;
        MqttLink.ACK_TIMEOUT_MS = 200;
        MqttLink.BACKOFF_MS = new long[] { 50, 50 };
        ServerSocket ss = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
        Stickd d = null;
        try {
            d = daemon(ss.getLocalPort(), null, null);
            new MqttLink(d).install();
            Socket s1 = accept(ss);
            InputStream in1 = s1.getInputStream();
            yes(Mqtt.Packet.read(in1).type == Mqtt.CONNECT, "CONNECT");
            send(s1, connAck(0));
            d.dispatch("mqtt a/b unanswered");
            Pub first = readPub(in1);   // never PUBACKed; the connection stays open
            yes(first.qos == 1 && !first.dup, "first attempt");
            Socket s2 = accept(ss);
            InputStream in2 = s2.getInputStream();
            yes(Mqtt.Packet.read(in2).type == Mqtt.CONNECT, "reconnected after the missing PUBACK");
            send(s2, connAck(0));
            Pub retry = readPub(in2);
            yes(retry.dup && "a/b".equals(retry.topic) && "unanswered".equals(retry.payload), "retried with DUP");
            ackPub(s2, retry);
            d.dispatch("mqtt a/b done");
            Pub second = recvPublish(s2, in2);
            yes("done".equals(second.payload) && !second.dup, "continues after the PUBACK: " + second.payload);
            s1.close();
            s2.close();
        } finally {
            MqttLink.TICK_MS = oldTick;
            MqttLink.ACK_TIMEOUT_MS = oldAck;
            MqttLink.BACKOFF_MS = oldBackoff;
            if (d != null) quiet(d);
            ss.close();
        }
    }

    public void testOfflinePressWaitsBrieflyThenIsDropped() throws Exception {
        long oldTtl = MqttLink.TTL_MS, oldTick = MqttLink.TICK_MS;
        long[] oldBackoff = MqttLink.BACKOFF_MS;
        MqttLink.TTL_MS = 150;
        MqttLink.TICK_MS = 50;
        MqttLink.BACKOFF_MS = new long[] { 50, 50 };
        ServerSocket ss = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
        Stickd d = null;
        try {
            d = daemon(ss.getLocalPort(), null, null);
            new MqttLink(d).install();
            Socket s1 = accept(ss);
            InputStream in1 = s1.getInputStream();
            yes(Mqtt.Packet.read(in1).type == Mqtt.CONNECT, "first CONNECT");
            send(s1, connAck(0));
            s1.close();                                   // broker drops the connection
            d.dispatch("mqtt old/press tap");            // queued while disconnected
            Thread.sleep(500);                            // well past TTL_MS
            Socket s2 = accept(ss);
            InputStream in2 = s2.getInputStream();
            yes(Mqtt.Packet.read(in2).type == Mqtt.CONNECT, "client reconnected");
            send(s2, connAck(0));
            d.dispatch("mqtt fresh/press double");
            Pub p = recvPublish(s2, in2);
            yes("fresh/press".equals(p.topic) && "double".equals(p.payload), "only the fresh press is sent: " + p.topic + "=" + p.payload);
            s2.close();
        } finally {
            MqttLink.TTL_MS = oldTtl;
            MqttLink.TICK_MS = oldTick;
            MqttLink.BACKOFF_MS = oldBackoff;
            if (d != null) quiet(d);
            ss.close();
        }
    }

    public void testPingAndSilentBrokerReconnect() throws Exception {
        int oldKa = MqttLink.KEEPALIVE_SEC;
        long oldTick = MqttLink.TICK_MS;
        long[] oldBackoff = MqttLink.BACKOFF_MS;
        MqttLink.KEEPALIVE_SEC = 1;
        MqttLink.TICK_MS = 50;
        MqttLink.BACKOFF_MS = new long[] { 50, 50 };
        ServerSocket ss = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
        Stickd d = null;
        try {
            d = daemon(ss.getLocalPort(), null, null);
            new MqttLink(d).install();
            Socket s1 = accept(ss);
            InputStream in1 = s1.getInputStream();
            yes(Mqtt.Packet.read(in1).type == Mqtt.CONNECT, "CONNECT");
            send(s1, connAck(0));
            Mqtt.Packet p = Mqtt.Packet.read(in1);
            yes(p != null && p.type == Mqtt.PINGREQ, "idle client pings after half the keepalive, got " + (p == null ? "EOF" : "type " + p.type));
            send(s1, new byte[] { (byte) 0xD0, 0x00 });   // PINGRESP
            d.dispatch("mqtt a/b one");
            Pub one = recvPublish(s1, in1);
            yes("a/b".equals(one.topic) && "one".equals(one.payload), "publish after the ping answer: " + one.topic + "=" + one.payload);
            p = Mqtt.Packet.read(in1);
            yes(p != null && p.type == Mqtt.PINGREQ, "second ping");
            // left unanswered: the client must drop the connection and reconnect
            Socket s2 = accept(ss);
            InputStream in2 = s2.getInputStream();
            yes(Mqtt.Packet.read(in2).type == Mqtt.CONNECT, "reconnected after the unanswered ping");
            send(s2, connAck(0));
            d.dispatch("mqtt a/b two");
            Pub two = recvPublish(s2, in2);
            yes("a/b".equals(two.topic) && "two".equals(two.payload), "publish on the new connection: " + two.topic + "=" + two.payload);
            s1.close();
            s2.close();
        } finally {
            MqttLink.KEEPALIVE_SEC = oldKa;
            MqttLink.TICK_MS = oldTick;
            MqttLink.BACKOFF_MS = oldBackoff;
            if (d != null) quiet(d);
            ss.close();
        }
    }

    public void testConfigChangeReconnectsToNewBroker() throws Exception {
        ServerSocket ss1 = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
        ServerSocket ss2 = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
        Stickd d = null;
        try {
            d = daemon(ss1.getLocalPort(), null, null);
            new MqttLink(d).install();
            Socket s1 = accept(ss1);
            InputStream in1 = s1.getInputStream();
            yes(Mqtt.Packet.read(in1).type == Mqtt.CONNECT, "CONNECT to the first broker");
            send(s1, connAck(0));
            conf(d, ss2.getLocalPort(), null, null);      // reload with another port
            Socket s2 = accept(ss2);
            InputStream in2 = s2.getInputStream();
            yes(Mqtt.Packet.read(in2).type == Mqtt.CONNECT, "CONNECT to the new broker");
            send(s2, connAck(0));
            d.dispatch("mqtt a/b hi");
            Pub p = recvPublish(s2, in2);
            yes("a/b".equals(p.topic) && "hi".equals(p.payload), "published to the new broker: " + p.topic + "=" + p.payload);
            Mqtt.Packet bye = Mqtt.Packet.read(in1);
            yes(bye != null && bye.type == Mqtt.DISCONNECT, "the old connection said goodbye (DISCONNECT)");
            yes(Mqtt.Packet.read(in1) == null, "the old connection was closed");
            s1.close();
            s2.close();
        } finally {
            if (d != null) quiet(d);
            ss1.close();
            ss2.close();
        }
    }

    public void testRefusedConnectionRetries() throws Exception {
        long oldTick = MqttLink.TICK_MS;
        long[] oldBackoff = MqttLink.BACKOFF_MS;
        MqttLink.TICK_MS = 50;
        MqttLink.BACKOFF_MS = new long[] { 50, 50 };
        ServerSocket ss = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
        Stickd d = null;
        try {
            d = daemon(ss.getLocalPort(), "bob", "wrong");
            new MqttLink(d).install();
            Socket s1 = accept(ss);
            InputStream in1 = s1.getInputStream();
            yes(Mqtt.Packet.read(in1).type == Mqtt.CONNECT, "CONNECT");
            send(s1, connAck(4));                         // bad user name or password
            yes(Mqtt.Packet.read(in1) == null, "client closes after a refused CONNACK");
            Socket s2 = accept(ss);
            InputStream in2 = s2.getInputStream();
            yes(Mqtt.Packet.read(in2).type == Mqtt.CONNECT, "tries again");
            send(s2, connAck(0));
            d.dispatch("mqtt a/b ok");
            Pub p = recvPublish(s2, in2);
            yes("a/b".equals(p.topic) && "ok".equals(p.payload), "published after the retry: " + p.topic + "=" + p.payload);
            s1.close();
            s2.close();
        } finally {
            MqttLink.TICK_MS = oldTick;
            MqttLink.BACKOFF_MS = oldBackoff;
            if (d != null) quiet(d);
            ss.close();
        }
    }
}
