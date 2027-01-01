package com.clean.stickman;

import com.clean.stickman.core.cmd.SetupCmds;
import com.clean.stickman.core.cmd.SettingsCmds;
import com.clean.stickman.core.cmd.RemoteCmds;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.clean.stickman.core.Mqtt;
import com.clean.stickman.core.Originals;
import com.clean.stickman.core.Ota;
import com.clean.stickman.core.RemapModel;
import com.clean.stickman.core.ResultText;
import com.clean.stickman.core.Trouble;
import com.clean.stickman.core.Actions;
import com.clean.stickman.core.StickdConf;
import com.clean.stickman.core.Update;

import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** Master switch, restore defaults / undo everything, remote timings, fixes (clock, stuck proxy) and the last result. */
public class SettingsPage extends Page {
    static final int[] DOUBLE_MS = { 200, 250, 300, 400 };
    static final int[] HOLD_MS = { 500, 600, 800 };

    MainActivity a;
    Button master;
    TextView masterInfo, result, last;
    final Button[] doubleBtns = new Button[DOUBLE_MS.length], holdBtns = new Button[HOLD_MS.length];
    /** command -> how to describe its result */
    final Map<String, String> mine = new HashMap<>();
    String lastShown;

    @Override public String title() { return "Settings"; }

    @Override public String subtitle() { return "Turn Stickman off, undo what it changed, remote timing, fixes."; }

    @Override public View build(MainActivity act) {
        a = act;
        LinearLayout l = Theme.column(a);
        l.addView(Theme.title(a, title()));
        l.addView(Theme.subtitle(a, subtitle()));
        // one place for every outcome on this page (plus a toast, so it's seen wherever the focus is)
        result = Theme.autoHide(Theme.text(a, "", 15, Theme.ACCENT));
        result.setPadding(0, 0, 0, Theme.dp(a, 8));
        l.addView(result);

        LinearLayout c1 = Theme.card(a);
        c1.addView(Theme.heading(a, "Stickman"));
        masterInfo = Theme.text(a, "", 14, Theme.MUTED);
        c1.addView(masterInfo);
        master = Theme.button(a, "");
        master.setOnClickListener(v -> toggleMaster());
        c1.addView(master);
        l.addView(c1);

        if (!com.clean.stickman.core.Edition.STORE) {
            LinearLayout cu = Theme.card(a);
            cu.addView(Theme.heading(a, "Updates"));
            updInfo = Theme.text(a, "", 15, Theme.TEXT);
            cu.addView(updInfo);
            cu.addView(Theme.text(a, "Stickman checks GitHub for new versions. With automatic updates on, a new version "
                + "downloads by itself and installs while the TV is asleep, so it never interrupts you. Your settings" + " and "
                + "buttons are kept.", 14, Theme.MUTED));
            LinearLayout ru = Theme.row(a);
            Button chk = Theme.button(a, "Check now");
            chk.setOnClickListener(v -> updateAction(Actions.UPDATE_CHECK, "Checking GitHub for a new version…"));
            ru.addView(chk);
            Button now = Theme.button(a, "Update now");
            now.setOnClickListener(v -> ThemedDialog.confirm(a, "Update Stickman now?", "Stickman downloads the newest "
                + "version and installs it. It closes for a moment and restarts by itself; your settings" + " and buttons are kept.",
                "Update", () -> updateAction(Actions.UPDATE_NOW, "Updating… Stickman closes and restarts by itself.")));
            ru.addView(now);
            Button news = Theme.button(a, "What's new");
            news.setOnClickListener(v -> whatsNew());
            ru.addView(news);
            cu.addView(ru);
            cu.addView(Theme.text(a, "Automatic updates", 14, Theme.MUTED));
            LinearLayout rc = Theme.row(a);
            rc.setTag(Theme.CHIPS);
            autoBtns = new Button[2];
            String[] an = { "On", "Off" };
            for (int i = 0; i < 2; i++) {
                final boolean on = i == 0;
                autoBtns[i] = Theme.button(a, an[i]);
                autoBtns[i].setOnClickListener(v -> setAutoUpdate(on));
                rc.addView(autoBtns[i]);
            }
            cu.addView(rc);
            l.addView(cu);
        }

        LinearLayout c4 = Theme.card(a);
        c4.addView(Theme.heading(a, "Undo"));
        c4.addView(Theme.text(a, "Restore defaults puts back every setting Stickman changed on the stick (DNS, animations, sleep "
            + "and screensaver, TV control, memory and background limits, Fire OS updates) and turns the apps it disabled or "
            + "kept asleep back on. Stickman stays on and your button mappings are kept.\n"
            + "Undo everything does the same and turns Stickman off: the stick is back the way it was.", 14, Theme.MUTED));
        LinearLayout r4 = Theme.row(a);
        Button restore = Theme.button(a, "Restore defaults…");
        restore.setOnClickListener(v -> ThemedDialog.confirm(a, "Restore defaults?",
            "Put back every setting Stickman changed on the stick and turn the apps it disabled or kept asleep back on?\n\n"
            + "Stickman stays on and your button mappings are kept.", "Restore", this::restoreDefaults));
        r4.addView(restore);
        Button undo = Theme.button(a, "Undo everything…");
        undo.setOnClickListener(v -> ThemedDialog.confirm(a, "Undo everything?",
            "Stickman turns off: your remote works normally again, the apps Stickman disabled or kept asleep are turned "
            + "back on, and the stick's settings" + " go back to Amazon's values (Fire OS updates included).\n\n"
            + "Your button mappings are kept for when you turn Stickman on again.", "Undo everything", this::undoEverything));
        r4.addView(undo);
        c4.addView(r4);
        l.addView(c4);

        LinearLayout c2 = Theme.card(a);
        c2.addView(Theme.heading(a, "Remote timing"));
        c2.addView(Theme.text(a, "Double press: how long a button waits for a second press (only buttons with a double-press action).", 14, Theme.MUTED));
        LinearLayout r1 = Theme.row(a);
        r1.setTag(Theme.CHIPS);
        for (int i = 0; i < DOUBLE_MS.length; i++) {
            final int v = DOUBLE_MS[i];
            doubleBtns[i] = Theme.button(a, v + " ms");
            doubleBtns[i].setOnClickListener(b -> setTiming(v, -1));
            r1.addView(doubleBtns[i]);
        }
        c2.addView(r1);
        c2.addView(Theme.text(a, "Hold: how long you keep a button pressed before its hold action fires.", 14, Theme.MUTED));
        LinearLayout r2 = Theme.row(a);
        r2.setTag(Theme.CHIPS);
        for (int i = 0; i < HOLD_MS.length; i++) {
            final int v = HOLD_MS[i];
            holdBtns[i] = Theme.button(a, v + " ms");
            holdBtns[i].setOnClickListener(b -> setTiming(-1, v));
            r2.addView(holdBtns[i]);
        }
        c2.addView(r2);
        l.addView(c2);

        LinearLayout c6 = Theme.card(a);
        c6.addView(Theme.heading(a, "MQTT"));
        c6.addView(Theme.text(a, "Publish a message to an MQTT broker (for example Home Assistant) when a button is "
            + "pressed. Set the broker up here, then give a button the action “Send MQTT message…” in the remote editor.", 14, Theme.MUTED));
        mqttInfo = Theme.text(a, "", 15, Theme.TEXT);
        c6.addView(mqttInfo);
        LinearLayout r6 = Theme.row(a);
        Button mqttSet = Theme.button(a, "Set up…");
        mqttSet.setOnClickListener(v -> setupMqtt());
        r6.addView(mqttSet);
        Button mqttTest = Theme.button(a, "Send test message");
        mqttTest.setOnClickListener(v -> testMqtt());
        r6.addView(mqttTest);
        c6.addView(r6);
        l.addView(c6);

        LinearLayout c3 = Theme.card(a);
        c3.addView(Theme.heading(a, "Fixes"));
        c3.addView(Theme.text(a, "Fix clock: when the stick's date or time is wrong (apps may refuse to sign in or play). "
            + "Clear stuck proxy: when every app says there's no internet after a proxy app such as Net Filter was removed.", 14, Theme.MUTED));
        LinearLayout r3 = Theme.row(a);
        Button clock = Theme.button(a, "Fix clock");
        clock.setOnClickListener(v -> fixClock());
        r3.addView(clock);
        Button proxy = Theme.button(a, "Clear stuck proxy");
        proxy.setOnClickListener(v -> send(SettingsCmds.clearDeadProxy(), "proxy", "Checking the proxy…"));
        r3.addView(proxy);
        c3.addView(r3);
        l.addView(c3);

        LinearLayout c5 = Theme.card(a);
        c5.addView(Theme.heading(a, "Last change"));
        last = Theme.text(a, "", 14, Theme.TEXT);
        c5.addView(last);
        l.addView(c5);

        refresh();
        refreshMqtt(true);
        return Theme.scroll(a, l);
    }

    void refresh() {
        boolean on = Store.enabled(a);
        master.setText(on ? "Turn Stickman OFF" : "Turn Stickman ON");
        masterInfo.setText(on
            ? "ON: your remote buttons are remapped and the background automation runs. OFF gives the remote back instantly and stops both."
            : "OFF: the remote works normally and nothing runs in the background.");
        RemapModel m = Store.hasRemap(a) ? Store.remap(a) : null;
        int dbl = m == null ? 250 : m.doubleMs, hold = m == null ? 600 : m.holdMs;
        for (int i = 0; i < DOUBLE_MS.length; i++) doubleBtns[i].setSelected(DOUBLE_MS[i] == dbl);
        for (int i = 0; i < HOLD_MS.length; i++) holdBtns[i].setSelected(HOLD_MS[i] == hold);
    }

    // ---- MQTT broker (daemon/MqttLink: button actions and "Send test message" publish here) ----
    TextView mqttInfo;
    long mqttShownAt = -1;

    void refreshMqtt(boolean force) {
        if (mqttInfo == null) return;
        long at = LogTail.statusAt("mqtt");
        if (!force && at == mqttShownAt) return;
        mqttShownAt = at;
        StickdConf c = StickdConf.parse(Store.stickdText(a));
        mqttInfo.setText(Mqtt.describeStatus(Mqtt.parseStatus(LogTail.status("mqtt")), c.mqttHost, c.mqttPort));
    }

    TextView mqttLabel(String s) {
        TextView t = Theme.text(a, s, 14, Theme.MUTED);
        t.setPadding(0, Theme.dp(a, 10), 0, 0);
        return t;
    }

    void setupMqtt() {
        final StickdConf c = StickdConf.parse(Store.stickdText(a));
        final android.widget.EditText host = Theme.edit(a);
        host.setHint("192.168.1.10 or homeassistant.local");
        host.setText(c.mqttHost);
        final android.widget.EditText port = Theme.edit(a);
        port.setHint("1883");
        port.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        port.setText(Integer.toString(c.mqttPort >= 1 ? c.mqttPort : 1883));
        final android.widget.EditText user = Theme.edit(a);
        user.setHint("optional");
        user.setText(c.mqttUser);
        final android.widget.EditText pass = Theme.edit(a);
        pass.setHint("optional");
        pass.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        pass.setText(c.mqttPass);
        final boolean[] tls = { c.mqttTls };
        final Button tlsBtn = Theme.button(a, "Secure (TLS): " + (tls[0] ? "On" : "Off"));
        tlsBtn.setOnClickListener(v -> { tls[0] = !tls[0]; tlsBtn.setText("Secure (TLS): " + (tls[0] ? "On" : "Off")); });
        LinearLayout box = Theme.column(a);
        box.addView(mqttLabel("Broker address"));
        box.addView(host);
        box.addView(mqttLabel("Port"));
        box.addView(port);
        box.addView(mqttLabel("Username"));
        box.addView(user);
        box.addView(mqttLabel("Password"));
        box.addView(pass);
        box.addView(tlsBtn);
        final TextView err = Theme.text(a, "", 13, Theme.ACCENT);
        err.setVisibility(View.GONE);
        err.setPadding(0, Theme.dp(a, 6), 0, 0);
        box.addView(err);
        TextView note = Theme.text(a, "Leave the address empty to turn MQTT off. The broker details are kept in "
            + "Stickman's settings on the stick.", 13, Theme.MUTED);
        note.setPadding(0, Theme.dp(a, 8), 0, 0);
        box.addView(note);
        final ThemedDialog d = new ThemedDialog(a).title("MQTT broker").wide().view(box);
        d.buttonKeep("Save", v -> {
            String h = host.getText().toString().trim();
            int p;
            try { p = Integer.parseInt(port.getText().toString().trim()); }
            catch (NumberFormatException e) { p = -1; }
            String why = Mqtt.invalidBroker(h, p);
            if (why != null) { err.setText(why); err.setVisibility(View.VISIBLE); host.requestFocus(); return; }
            c.mqttHost = h;
            c.mqttPort = h.isEmpty() ? c.mqttPort : p;
            c.mqttUser = user.getText().toString().trim();
            c.mqttPass = pass.getText().toString();
            c.mqttTls = tls[0];
            Store.saveStickdText(a, c.serialize());
            d.dismiss();
            mqttShownAt = -1;
            if (Store.enabled(a)) send(Ensure.MARKER, "mqttsave", "Saving…");
            else {
                say(h.isEmpty() ? "MQTT turned off." : "Saved. Turn Stickman on to use it.");
                refreshMqtt(true);
            }
        });
        d.cancel("Cancel").focus(host).show();
    }

    void testMqtt() {
        StickdConf c = StickdConf.parse(Store.stickdText(a));
        if (c.mqttHost == null || c.mqttHost.isEmpty()) { say("Set up a broker first: press “Set up…”."); return; }
        if (!Store.enabled(a)) { say("Turn Stickman on first: the background daemon sends MQTT messages."); return; }
        mqttShownAt = -1;
        send(RemoteCmds.act(Actions.MQTT_TEST, null), "mqtttest",
            "Sending a test message to " + c.mqttHost + ":" + c.mqttPort + "…");
    }

    // ---- updates (GitHub edition) ----
    TextView updInfo;
    Button[] autoBtns;
    long updShownAt = -1;

    void updateAction(String id, String pending) {
        if (!Store.enabled(a)) { say("Turn Stickman on first: its background automation does the update."); return; }
        send(RemoteCmds.act(id, null), "update", pending);
    }

    void setAutoUpdate(boolean on) {
        StickdConf c = StickdConf.parse(Store.stickdText(a));
        c.updateAuto = on;
        Store.saveStickdText(a, c.serialize());
        refreshUpdates(true);
        if (Store.enabled(a)) send(Ensure.MARKER, "autoupdate", "Saving…");
        say(on ? "Automatic updates on: new versions install while the TV is asleep." : "Automatic updates off: use Update now when you like.");
    }

    /** Notes of the newest version Stickman knows about (the available one, else the installed one). */
    void whatsNew() {
        java.util.Map<String, String> st = Update.parseStatus(LogTail.status("update"));
        String installed = WhatsNew.installedVersion(a), latest = st.get("latest");
        String v = latest != null && !"-".equals(latest) && Update.newer(latest, installed) ? latest : installed;
        if (v == null) return;
        say("Fetching what's new in " + v + "…");
        WhatsNew.show(a, v, "What's new in " + v, () -> say("Couldn't load the notes for " + v + ": is the stick online?"));
    }

    void refreshUpdates(boolean force) {
        if (updInfo == null) return;
        long at = LogTail.statusAt("update");
        if (!force && at == updShownAt) return;
        updShownAt = at;
        java.util.Map<String, String> st = Update.parseStatus(LogTail.status("update"));
        String installed = WhatsNew.installedVersion(a), known = WhatsNew.lastKnownLatest;
        if (st.get("state") == null && known != null) {   // no recent report from stickd: use the app's own check
            st.put("state", Update.newer(known, installed) ? "available" : "uptodate");
            st.put("latest", known);
        }
        updInfo.setText(Update.describe(st, installed));
        boolean on = StickdConf.parse(Store.stickdText(a)).updateAuto;
        autoBtns[0].setSelected(on);
        autoBtns[1].setSelected(!on);
    }

    void say(String s) {
        result.setText(s);
        Toast.makeText(a, s, Toast.LENGTH_SHORT).show();
    }

    void send(String cmd, String kind, String pending) {
        if (cmd == null) return;
        mine.put(cmd, kind);
        a.run(() -> result.setText(pending), cmd);
    }

    void toggleMaster() {
        if (Store.enabled(a)) {
            // OFF stops remapping and automation: ask first (Cancel focused)
            ThemedDialog.confirm(a, "Turn Stickman off?", "Your remote goes back to normal and the background automation "
                + "stops until you turn Stickman on again.\n\nWhat Stickman changed on the stick (disabled apps, DNS, …) "
                + "stays as it is: Undo everything puts that back too.", "Turn off", () -> {
                mine.put(SetupCmds.stop(), "stop");
                a.run(() -> { Store.setEnabled(a, false); refresh(); }, SetupCmds.stop());
            });
        } else {
            a.run(() -> { Store.setEnabled(a, true); refresh(); }, Ensure.MARKER);
        }
    }

    /** The update-freeze undo: only the full edition can freeze, so only it thaws. */
    static String thaw() { return com.clean.stickman.core.Edition.STORE ? "" : Ota.thawScript() + "; "; }

    /** Replays the originals journal (and thaws OTA); Stickman stays on. */
    void restoreDefaults() {
        Store.setOtaFrozen(a, false);
        send(thaw() + Originals.restoreScript(), "restore", "Restoring…");
    }

    /** Master OFF followed by Restore defaults, in one go: exactly the two commands those buttons send. */
    void undoEverything() {
        final String stop = SetupCmds.stop();
        final String restore = thaw() + Originals.restoreScript();
        mine.put(stop, "undo-stop");
        mine.put(restore, "undo");
        a.run(() -> {
            Store.setOtaFrozen(a, false);
            Store.setEnabled(a, false);
            refresh();
            result.setText("Turning Stickman off and putting the stick back…");
        }, stop, restore);
    }

    void setTiming(int dbl, int hold) {
        if (!Store.hasRemap(a)) {
            say("Stickman hasn't connected to the stick yet: wait for “Running ✓” in the sidebar, then try again.");
            return;
        }
        RemapModel m = Store.remap(a);
        if (dbl > 0) m.doubleMs = dbl;
        if (hold > 0) m.holdMs = hold;
        Store.saveRemap(a, m);
        refresh();
        if (Store.enabled(a)) a.run(null, Ensure.MARKER);
    }

    void fixClock() {
        result.setText("Fetching the time from google.com…");
        new Thread(() -> {
            final long t = fetchTime();
            a.runOnUiThread(() -> {
                if (t <= 0) { say("Couldn't reach the time server. Is the stick online?"); return; }
                send(SettingsCmds.setTime(t), "clock", "Setting the clock to "
                    + new SimpleDateFormat("d MMM yyyy HH:mm", Locale.UK).format(new Date(t)) + "…");
            });
        }, "fixclock").start();
    }

    /** Date header of an https HEAD request (https only: a plain-http Date could be spoofed). */
    static long fetchTime() {
        for (String u : new String[] { "https://www.google.com" }) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(u).openConnection();
                c.setRequestMethod("HEAD");
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(5000);
                c.setReadTimeout(5000);
                c.connect();
                long t0 = System.nanoTime();
                long d = c.getHeaderFieldDate("Date", 0);
                if (d > 0) return d + (System.nanoTime() - t0) / 1000000;
            } catch (Exception ignored) {
            } finally {
                if (c != null) c.disconnect();
            }
        }
        return -1;
    }

    @Override public void onShow() { if (a != null) { refresh(); refreshUpdates(true); refreshMqtt(true); } }

    @Override public void onTick() {
        if (a == null) return;
        refreshUpdates(false);
        refreshMqtt(false);
        String s = Bridge.busy ? "Working…" : Bridge.lastResult.isEmpty() ? ResultText.human("")
            : ResultText.human(Bridge.lastResult) + "  ·  " + new SimpleDateFormat("HH:mm", Locale.ROOT).format(new Date(Bridge.lastResultAt));
        if (!s.equals(lastShown)) { lastShown = s; last.setText(s); }
    }

    @Override public void onResult(String cmd, String output, boolean ok) {
        if (a == null) return;
        String kind = mine.remove(cmd);
        if (kind == null) return;
        if (!ok) { say(Trouble.shortText(output)); return; }
        switch (kind) {
            case "proxy":
                if (output.contains("PROXY cleared")) say("Stuck proxy cleared.");
                else if (output.contains("PROXY kept")) say("The proxy is in use (e.g. Net Filter), so it was left alone.");
                else if (output.contains("PROXY none")) say("No proxy is set.");
                else say(output);
                break;
            case "clock": say("Clock set. " + output); break;
            case "restore": say("Defaults restored: the stick's settings" + " and apps are back to Amazon's. Stickman is still on."); break;
            case "stop": say("Stopped. The remote works normally."); break;
            case "undo-stop": break;   // the "undo" result reports the whole thing
            case "update": break;          // stickd reports through its STATUS update line (shown on the card)
            case "autoupdate": break;
            case "mqttsave": refreshMqtt(true); say("MQTT broker saved."); break;
            case "mqtttest": refreshMqtt(true); say("Sending the test message…"); break;   // stickd reports through STATUS mqtt
            case "undo": say("Everything is undone: Stickman is off and the stick is back the way it was."); break;
            default: say(output);
        }
    }
}
