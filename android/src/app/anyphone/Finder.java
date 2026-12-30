// android/src/app/anyphone/Finder.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** Finds a paired Mac again after its address changed. The Mac announces itself under its id. */
final class Finder {
    private static final String TYPE = "_anyphone._tcp.";
    /** Long enough for a Mac to restart. */
    private static final long LOOK_MS = 10 * 60_000;
    private final LinkService link;
    private final NsdManager nsd;
    private Listener listener;
    private Codes codes;

    Finder(LinkService link) {
        this.link = link;
        nsd = (NsdManager) link.getSystemService(Context.NSD_SERVICE);
    }

    /** Looks only while something is missing; searching keeps the radio awake. */
    void restart() {
        stop();
        boolean missing = false;
        synchronized (LinkService.devices) {
            for (Wire.Device d : LinkService.devices.values()) {
                missing |= d.link != Wire.LinkState.Connected && d.link != Wire.LinkState.Parted;
            }
        }
        if (!missing) return;
        listener = new Listener();
        nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, listener);
        Listener mine = listener;
        link.main.postDelayed(() -> { if (listener == mine) stop(); }, LOOK_MS);
    }

    void stop() {
        if (listener != null && listener.started) nsd.stopServiceDiscovery(listener);
        listener = null;
    }

    private static String at(NsdServiceInfo i) {
        String host = i.getHost().getHostAddress();
        return host.contains(":") ? "[" + host + "]:" + i.getPort() : host + ":" + i.getPort();
    }

    /**
     * Where Macs show a code right now, for a code that was typed: they announce that only while it is on
     * their screen. {@code then} gets an empty list if there is none.
     */
    void codes(Consumer<List<String>> then) {
        stopCodes();
        codes = new Codes(then);
        nsd.discoverServices("_anyphone-code._tcp.", NsdManager.PROTOCOL_DNS_SD, codes);
        link.main.postDelayed(codes.end, 8000);
    }

    void stopCodes() {
        if (codes == null) return;
        link.main.removeCallbacks(codes.end);
        if (codes.started) nsd.stopServiceDiscovery(codes);
        codes = null;
    }

    private final class Codes extends Listener {
        private final List<String> all = new ArrayList<>();
        private final Runnable end;

        Codes(Consumer<List<String>> then) {
            end = () -> {
                if (codes != this) return;
                stopCodes();
                then.accept(all);
            };
        }

        @Override void resolved(NsdServiceInfo i) {
            link.main.post(() -> {
                if (codes != this || i.getHost() == null) return;
                all.add(at(i));
                // Another Mac may show one as well; it answers just as fast.
                link.main.removeCallbacks(end);
                link.main.postDelayed(end, 600);
            });
        }
    }

    private void found(NsdServiceInfo i) {
        if (i.getHost() == null) return;
        int number = -1;
        synchronized (LinkService.devices) {
            for (var e : LinkService.devices.entrySet()) {
                // The announced name is the start of the Mac's id; the engine verifies the key.
                if (e.getValue().id.startsWith(i.getServiceName()) && e.getValue().link != Wire.LinkState.Connected) number = e.getKey();
            }
        }
        if (number < 0) return;
        Wire.Addresses a = new Wire.Addresses();
        a.addrs.add(at(i));
        link.local(number, a);
        // It is there now: do not wait for the next try.
        link.local(new Wire.NetworkChanged());
    }

    private class Listener implements NsdManager.DiscoveryListener {
        volatile boolean started;

        void resolved(NsdServiceInfo i) {
            found(i);
        }

        @Override public void onDiscoveryStarted(String type) {
            started = true;
        }

        @Override public void onServiceFound(NsdServiceInfo i) {
            nsd.resolveService(i, new NsdManager.ResolveListener() {
                @Override public void onServiceResolved(NsdServiceInfo i) {
                    resolved(i);
                }

                @Override public void onResolveFailed(NsdServiceInfo i, int error) {}
            });
        }

        @Override public void onServiceLost(NsdServiceInfo i) {}

        @Override public void onDiscoveryStopped(String type) {}

        @Override public void onStartDiscoveryFailed(String type, int error) {}

        @Override public void onStopDiscoveryFailed(String type, int error) {}
    }
}
