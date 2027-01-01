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
import java.util.Arrays;
import java.util.List;

/**
 * daemon/MqttLink against a tiny loopback MQTT broker: CONNECT with credentials, queued and immediate PUBLISHes,
 * the test message, stale presses dropped, ping / silent broker reconnect, conf change and refused credentials.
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

    static String[] publishInfo(Mqtt.Packet p) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(p.body));
        String topic = in.readUTF();
        byte[] rest = new byte[in.available()];
        in.readFully(rest);
        return new String[] { topic, new String(rest, StandardCharsets.UTF_8) };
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
            String[] f = publishInfo(Mqtt.Packet.read(in));
            yes("livingroom/tv/play_pause".equals(f[0]) && "tap".equals(f[1]), "queued press: " + Arrays.toString(f));
            // while connected a press goes out at once
            d.dispatch("mqtt livingroom/tv/mute on");
            f = publishInfo(Mqtt.Packet.read(in));
            yes("livingroom/tv/mute".equals(f[0]) && "on".equals(f[1]), "second press: " + Arrays.toString(f));
            // payload with spaces
            d.dispatch("mqtt a/b hello world");
            f = publishInfo(Mqtt.Packet.read(in));
            yes("a/b".equals(f[0]) && "hello world".equals(f[1]), "payload with spaces: " + Arrays.toString(f));
            // Settings -> MQTT -> Send test message
            d.dispatch("mqtt_test");
            f = publishInfo(Mqtt.Packet.read(in));
            yes(Mqtt.TEST_TOPIC.equals(f[0]) && Mqtt.TEST_PAYLOAD.equals(f[1]), "test message: " + Arrays.toString(f));
            // a bad action is ignored (logged), nothing is published
            d.dispatch("mqtt a+b bad");
            d.dispatch("mqtt a/b ok");
            f = publishInfo(Mqtt.Packet.read(in));
            yes("a/b".equals(f[0]) && "ok".equals(f[1]), "bad action dropped, next one sent: " + Arrays.toString(f));
            s.close();
        } finally {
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
            String[] f = publishInfo(Mqtt.Packet.read(in2));
            yes("fresh/press".equals(f[0]) && "double".equals(f[1]), "only the fresh press is sent: " + Arrays.toString(f));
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
            String[] f = publishInfo(Mqtt.Packet.read(in1));
            yes("a/b".equals(f[0]) && "one".equals(f[1]), "publish after the ping answer: " + Arrays.toString(f));
            p = Mqtt.Packet.read(in1);
            yes(p != null && p.type == Mqtt.PINGREQ, "second ping");
            // left unanswered: the client must drop the connection and reconnect
            Socket s2 = accept(ss);
            InputStream in2 = s2.getInputStream();
            yes(Mqtt.Packet.read(in2).type == Mqtt.CONNECT, "reconnected after the unanswered ping");
            send(s2, connAck(0));
            d.dispatch("mqtt a/b two");
            f = publishInfo(Mqtt.Packet.read(in2));
            yes("a/b".equals(f[0]) && "two".equals(f[1]), "publish on the new connection: " + Arrays.toString(f));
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
            String[] f = publishInfo(Mqtt.Packet.read(in2));
            yes("a/b".equals(f[0]) && "hi".equals(f[1]), "published to the new broker: " + Arrays.toString(f));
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
            String[] f = publishInfo(Mqtt.Packet.read(in2));
            yes("a/b".equals(f[0]) && "ok".equals(f[1]), "published after the retry: " + Arrays.toString(f));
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
