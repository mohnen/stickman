package com.clean.stickman.daemon;

import com.clean.stickman.core.Actions;
import com.clean.stickman.core.Mqtt;
import com.clean.stickman.core.StickdConf;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.cert.X509Certificate;
import java.util.ArrayDeque;
import java.util.Random;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * MQTT publisher for button actions (the "Send MQTT message" action in core/Mqtt). A remap rule
 * {@code act mqtt <topic> <payload>} reaches stickd as the spool action "mqtt <topic> <payload>"; this class holds
 * one open connection to the broker (mqtt.* keys in stickd.conf) and writes each press straight to it, so a press
 * is not delayed by a TCP + CONNECT handshake. Only QoS 0 is sent (plain Java, no library: see core/Mqtt).
 *
 * Plain Java (runs under app_process as shell). A message made while the broker is out of reach waits at most
 * Mqtt.TTL_MS for the connection and is then dropped: an old press is not a command. Every conf change (ensure
 * -> reload -> loadConfs) reconnects with the new broker settings; losing the connection (including the Fire TV
 * bridge cutting the shell user's sockets) reconnects with a growing backoff. The broker is pinged while idle and
 * the connection is dropped when a ping is not answered.
 *
 * Reports as "STATUS mqtt state=off|connecting|connected|error broker=host:port [test=sent] [msg=why]" (see
 * core/Mqtt.status / describeStatus: Settings -> MQTT card).
 */
final class MqttLink {
    /** Most presses waiting for the broker; the oldest is dropped when it is full. */
    static final int MAX_QUEUE = 32;
    /** How long a message waits for a connection. Not final: host tests shorten it. */
    static long TTL_MS = 10_000;
    /** The broker is pinged after this long without a write, and dropped when the ping is not answered. For tests. */
    static int KEEPALIVE_SEC = 60;
    static int CONNECT_TIMEOUT_MS = 5_000;
    /** Reconnect delay after 1st, 2nd, ... failed attempt (the last value repeats). For tests. */
    static long[] BACKOFF_MS = { 1_000, 2_000, 5_000, 10_000, 30_000 };
    /** The worker looks after the connection and the conf this often, and wakes at once for a new message. */
    static long TICK_MS = 250;

    private final Stickd d;
    private final Object lock = new Object();
    private final ArrayDeque<Msg> queue = new ArrayDeque<>();
    private final String clientId = "stickman-" + Long.toHexString(new Random().nextLong() & 0xffffffL);

    /** The open connection, or null. Guarded by lock for the reference (the reader thread only touches its own Conn). */
    private Conn conn;
    /** The config conn was opened with. */
    private Cfg active;
    /** Last state reported to logcat ("off", "connecting", "connected", "error"). Worker thread only. */
    private String state = "off";
    private String lastError = "";
    private long nextAttempt;
    private int attempts;
    private long lastWrite;

    private static final class Msg {
        final String topic, payload;
        final boolean test;
        final long at;

        Msg(String topic, String payload, boolean test, long at) {
            this.topic = topic;
            this.payload = payload;
            this.test = test;
            this.at = at;
        }
    }

    /** The mqtt.* keys of stickd.conf, as the worker compares them. */
    static final class Cfg {
        final String host, user, pass;
        final int port;
        final boolean tls;

        Cfg(String host, int port, String user, String pass, boolean tls) {
            this.host = host == null ? "" : host.trim();
            this.port = port >= 1 && port <= 65535 ? port : 1883;
            this.user = user == null ? "" : user.trim();
            this.pass = pass == null ? "" : pass;
            this.tls = tls;
        }

        static Cfg from(StickdConf c) {
            return new Cfg(c.mqttHost, c.mqttPort, c.mqttUser, c.mqttPass, c.mqttTls);
        }

        boolean on() { return !host.isEmpty(); }

        boolean same(Cfg o) {
            return o != null && host.equals(o.host) && port == o.port && user.equals(o.user)
                && pass.equals(o.pass) && tls == o.tls;
        }
    }

    /** One connection. The reader thread owns the inbound side; the worker writes (pings and publishes). */
    private static final class Conn {
        final Socket sock;
        final InputStream in;
        final OutputStream out;
        volatile boolean dead;
        /** Set when PINGREQ went out; cleared by the reader on any inbound packet (PINGRESP). */
        volatile boolean pingPending;
        volatile long pingAt;

        Conn(Socket sock, InputStream in, OutputStream out) {
            this.sock = sock;
            this.in = in;
            this.out = out;
        }

        void close() {
            dead = true;
            try { sock.close(); } catch (IOException ignored) {}
        }
    }

    MqttLink(Stickd d) { this.d = d; }

    void install() {
        d.register(Actions.MQTT, this::onAction);
        d.register(Actions.MQTT_TEST, a -> onTest());
        Thread t = new Thread(this::loop, "stickd-mqtt");
        t.setDaemon(true);
        t.start();
    }

    /** Spool "mqtt <topic> <payload>" (from a rule "act mqtt …"). */
    void onAction(String arg) {
        String[] m = Mqtt.parseAction(arg);
        if (m == null) { Sh.log("mqtt: bad message: " + arg); return; }
        if (!Cfg.from(d.conf()).on()) { Sh.log("mqtt: no broker set up (Settings -> MQTT); dropped " + m[0]); return; }
        enqueue(m[0], m[1], false);
    }

    /** Settings -> MQTT -> "Send test message": publishes to core/Mqtt.TEST_TOPIC and reports test=sent. */
    void onTest() {
        Cfg c = Cfg.from(d.conf());
        if (!c.on()) { Sh.log(Mqtt.status("error", c.host, c.port, null, "no broker set up")); return; }
        enqueue(Mqtt.TEST_TOPIC, Mqtt.TEST_PAYLOAD, true);
    }

    private void enqueue(String topic, String payload, boolean test) {
        synchronized (lock) {
            while (queue.size() >= MAX_QUEUE) queue.removeFirst();
            queue.addLast(new Msg(topic, payload, test, System.currentTimeMillis()));
            lock.notifyAll();
        }
    }

    private void loop() {
        while (true) {
            try {
                tick();
            } catch (InterruptedException ie) {
                return;
            } catch (Throwable t) {
                Sh.log("mqtt: error: " + t);
                try { Thread.sleep(1000); } catch (InterruptedException ie) { return; }
            }
        }
    }

    /** One step: pick up conf changes, connect or retry, ping, publish what is queued, then wait a little. */
    private void tick() throws InterruptedException {
        Cfg want = Cfg.from(d.conf());
        if (!want.on()) {
            if (!"off".equals(state)) {
                politeClose();
                active = null;
                log("off", want, null, null);
            }
            waitTick();
            return;
        }
        if (conn != null && (active == null || !active.same(want))) {   // conf changed: reconnect to the new broker
            politeClose();
            attempts = 0;
            nextAttempt = 0;
        }
        long now = System.currentTimeMillis();
        if (conn == null) {
            if (now < nextAttempt) { waitTick(); return; }
            if (!"connecting".equals(state)) log("connecting", want, null, null);
            try {
                Conn c = open(want);
                synchronized (lock) { conn = c; active = want; }
                attempts = 0;
                log("connected", want, null, null);
            } catch (Exception e) {
                String why = reason(e);
                if (!"error".equals(state) || !why.equals(lastError)) log("error", want, null, why);
                scheduleRetry();
                waitTick();
                return;
            }
        }
        Conn c = conn;
        if (c == null) return;
        now = System.currentTimeMillis();
        if (c.dead || c.sock.isClosed()) {
            drop(c, "connection lost");
            return;
        }
        if (c.pingPending && now - c.pingAt > KEEPALIVE_SEC * 1000L) {
            drop(c, "no answer from the broker");
            return;
        }
        if (!c.pingPending && now - lastWrite >= KEEPALIVE_SEC * 500L) {
            try {
                c.out.write(Mqtt.PINGREQ_BYTES);
                c.out.flush();
                lastWrite = now;
                c.pingAt = now;
                c.pingPending = true;
            } catch (IOException e) {
                drop(c, "send failed");
                return;
            }
        }
        Msg m = poll();
        while (m != null) {
            if (System.currentTimeMillis() - m.at > TTL_MS) { m = poll(); continue; }   // stale: dropped
            try {
                c.out.write(Mqtt.publish(m.topic, m.payload, false));
                c.out.flush();
                lastWrite = System.currentTimeMillis();
                if (m.test) log("connected", active, "sent", null);
            } catch (IOException e) {
                if (System.currentTimeMillis() - m.at <= TTL_MS) requeueFront(m);
                drop(c, "send failed");
                return;
            }
            m = poll();
        }
        synchronized (lock) {
            if (queue.isEmpty() && conn != null) lock.wait(TICK_MS);
        }
    }

    private void waitTick() throws InterruptedException {
        synchronized (lock) { lock.wait(TICK_MS); }
    }

    private Msg poll() {
        synchronized (lock) { return queue.pollFirst(); }
    }

    private void requeueFront(Msg m) {
        synchronized (lock) {
            if (queue.size() >= MAX_QUEUE) queue.removeLast();
            queue.addFirst(m);
        }
    }

    /** Opens a connection (TCP, optional TLS, CONNECT/CONNACK) and starts its reader thread. */
    private Conn open(Cfg cfg) throws IOException {
        Socket s = new Socket();
        try {
            s.connect(new InetSocketAddress(cfg.host, cfg.port), CONNECT_TIMEOUT_MS);
            s.setSoTimeout(CONNECT_TIMEOUT_MS);
            if (cfg.tls) {
                SSLSocket ssl = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                    .createSocket(s, cfg.host, cfg.port, true);
                ssl.startHandshake();
                java.security.cert.Certificate[] chain;
                try { chain = ssl.getSession().getPeerCertificates(); }
                catch (IOException e) { chain = null; }   // no peer certificate (SSLPeerUnverifiedException)
                if (chain == null || chain.length == 0 || !(chain[0] instanceof X509Certificate)
                    || !Mqtt.certMatchesHost(cfg.host, (X509Certificate) chain[0])) {
                    throw new IOException("the certificate does not match " + cfg.host);
                }
                s = ssl;
                s.setSoTimeout(CONNECT_TIMEOUT_MS);
            }
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            out.write(Mqtt.connect(clientId, cfg.user, cfg.pass, KEEPALIVE_SEC, true));
            out.flush();
            Mqtt.Packet p = Mqtt.Packet.read(in);
            if (p == null) throw new IOException("the broker closed the connection");
            if (p.type != Mqtt.CONNACK) throw new IOException("unexpected answer from the broker");
            int rc = p.connAckCode();
            if (rc != 0) throw new IOException(Mqtt.connAckError(rc));
            s.setSoTimeout(0);   // the reader blocks; pings and closes end it
            Conn c = new Conn(s, in, out);
            lastWrite = System.currentTimeMillis();
            Thread r = new Thread(() -> readLoop(c), "stickd-mqtt-read");
            r.setDaemon(true);
            r.start();
            return c;
        } catch (IOException e) {
            try { s.close(); } catch (IOException ignored) {}
            throw e;
        }
    }

    private void readLoop(Conn c) {
        try {
            while (!c.dead) {
                Mqtt.Packet p = Mqtt.Packet.read(c.in);
                if (p == null) break;   // the broker closed the connection
                c.pingPending = false;  // anything inbound (PINGRESP) proves the connection is alive
            }
        } catch (IOException e) {
            // socket closed or broken
        } finally {
            c.close();
            synchronized (lock) { lock.notifyAll(); }
        }
    }

    private void drop(Conn c, String why) {
        closeConn();
        log("error", active, null, why);
        scheduleRetry();
    }

    private void closeConn() {
        Conn c;
        synchronized (lock) { c = conn; conn = null; }
        if (c != null) c.close();
    }

    /** Closes the connection saying goodbye (DISCONNECT) to the broker: conf change or MQTT turned off. */
    private void politeClose() {
        Conn c;
        synchronized (lock) { c = conn; conn = null; }
        if (c == null) return;
        try { c.out.write(Mqtt.DISCONNECT_BYTES); c.out.flush(); } catch (IOException ignored) {}
        c.close();
    }

    private void scheduleRetry() {
        int i = Math.min(attempts, BACKOFF_MS.length - 1);
        attempts = Math.min(attempts + 1, BACKOFF_MS.length - 1);
        nextAttempt = System.currentTimeMillis() + BACKOFF_MS[i];
    }

    private void log(String state, Cfg c, String test, String msg) {
        this.state = state;
        this.lastError = msg == null ? "" : msg;
        Sh.log(Mqtt.status(state, c == null ? "" : c.host, c == null ? 0 : c.port, test, msg));
    }

    /** A short one-line reason for a STATUS error line; a plain-language one for an untrusted TLS certificate. */
    static String reason(Exception e) {
        String m = e.getMessage();
        if (m == null || m.trim().isEmpty()) return e.getClass().getSimpleName();
        if (m.contains("PKIX path building failed") || m.contains("Trust anchor") || m.contains("certificate_unknown"))
            return "the broker's certificate is not trusted";
        m = m.replace('\n', ' ').replace('\r', ' ').trim();
        return m.length() > 120 ? m.substring(0, 120) : m;
    }
}
