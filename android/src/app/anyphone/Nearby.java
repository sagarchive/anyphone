// android/src/app/anyphone/Nearby.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.Manifest;
import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.wifi.SoftApConfiguration;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.ParcelUuid;
import android.util.Base64;
import android.util.Log;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Without a Wi-Fi both can use: the Mac finds this phone over Bluetooth, and the phone opens a network of
 * its own for it. Everything else goes over that network as usual.
 *
 * What the Mac reads, by its first byte: 0 and 16 bytes to prove itself with; 1, wait; 2, the network,
 * encrypted; 3, it did not work. What it writes: the first 16 bytes of HMAC-SHA256(key, "open" + those 16);
 * later, encrypted and therefore longer, its own address in that network.
 * The key came over the encrypted link while the two were connected.
 */
@SuppressLint("MissingPermission")
@TargetApi(33)
final class Nearby {
    static final String[] NEEDS = {Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.NEARBY_WIFI_DEVICES};
    private static final UUID SERVICE = UUID.fromString("7a1c0001-5b7e-4a53-9d0e-2f6a3c9b1e55"), ITEM = UUID.fromString("7a1c0002-5b7e-4a53-9d0e-2f6a3c9b1e55");
    private static final byte PROVE = 0, WAIT = 1, NETWORK = 2, FAILED = 3;
    /** Without the Mac for this long, the network closes again. */
    private static final long ALONE = 60_000;

    private final LinkService link;
    private final SharedPreferences keys;
    private final SecureRandom random = new SecureRandom();
    private final Runnable alone = this::close;
    private BluetoothGattServer server;
    private BluetoothLeAdvertiser air;
    private WifiManager.LocalOnlyHotspotReservation network;
    private boolean isOpening;
    /** The Mac has said that it is in the network. What it said before may arrive only now, and means nothing. */
    private boolean isUsed;
    private byte[] answer;
    /** A long answer is read in parts, which must belong together. */
    private final Map<String, byte[]> reading = new HashMap<>();

    Nearby(LinkService link) {
        this.link = link;
        keys = link.getSharedPreferences("nearby", Context.MODE_PRIVATE);
        link.registerReceiver(bluetooth, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED));
    }

    private final BroadcastReceiver bluetooth = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            int now = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, 0);
            // What was started before is gone with it.
            if (now == BluetoothAdapter.STATE_OFF) hide();
            if (now == BluetoothAdapter.STATE_ON) update();
        }
    };

    static boolean isPossible(Context c) {
        return Build.VERSION.SDK_INT >= 33 && c.getPackageManager().hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE);
    }

    private boolean isAllowed() {
        if (!isPossible(link)) return false;
        for (String n : NEEDS) if (link.checkSelfPermission(n) != PackageManager.PERMISSION_GRANTED) return false;
        return true;
    }

    /** Lets the Mac know whether to offer it. */
    void tell() {
        Wire.NearbyState s = new Wire.NearbyState();
        s.on = isAllowed();
        link.tell(s);
        link.main.post(this::update);
    }

    /** From the Mac, whenever it connects and when it goes back to an ordinary network. */
    void take(String mac, Wire.Nearby n) {
        if (n.key.length == 32) keys.edit().putString(mac, Base64.encodeToString(n.key, Base64.NO_WRAP)).apply();
        link.main.post(() -> {
            if (n.open && network != null) {
                isUsed = true;
                update();
            } else if (!n.open && isUsed) {
                close();
            }
        });
    }

    void forget(String mac) {
        keys.edit().remove(mac).apply();
        update();
    }

    /** To be found only while it is of use. Main thread, as is all that follows unless it says otherwise. */
    void update() {
        boolean isHere = LinkService.connected() != null;
        link.main.removeCallbacks(alone);
        if (network != null && !(isHere && isUsed)) link.main.postDelayed(alone, ALONE);
        if (isHere || keys.getAll().isEmpty() || !isAllowed()) hide();
        else show();
    }

    private void show() {
        if (server != null) return;
        BluetoothManager m = link.getSystemService(BluetoothManager.class);
        BluetoothAdapter a = m == null ? null : m.getAdapter();
        if (a == null || !a.isEnabled() || (air = a.getBluetoothLeAdvertiser()) == null) return;
        renew();
        server = m.openGattServer(link, calls);
        if (server == null) return;
        BluetoothGattService s = new BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY);
        s.addCharacteristic(new BluetoothGattCharacteristic(ITEM, BluetoothGattCharacteristic.PROPERTY_READ | BluetoothGattCharacteristic.PROPERTY_WRITE,
                BluetoothGattCharacteristic.PERMISSION_READ | BluetoothGattCharacteristic.PERMISSION_WRITE));
        server.addService(s);
        // Once a second costs next to nothing; the Mac listens all the time while it looks.
        air.startAdvertising(new AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER).setConnectable(true).build(),
                new AdvertiseData.Builder().addServiceUuid(new ParcelUuid(SERVICE)).build(), said);
    }

    private void hide() {
        if (server == null) return;
        try {
            air.stopAdvertising(said);
            server.close();
        } catch (RuntimeException e) {
            Log.w(LinkService.TAG, "nearby", e);
        }
        server = null;
        synchronized (reading) {
            reading.clear();
        }
    }

    void stop() {
        link.unregisterReceiver(bluetooth);
        link.main.removeCallbacks(alone);
        hide();
        close();
    }

    private final AdvertiseCallback said = new AdvertiseCallback() {
        @Override public void onStartFailure(int why) {
            Log.w(LinkService.TAG, "nearby: not to be found, " + why);
        }
    };

    /** On Bluetooth's own threads. */
    private final BluetoothGattServerCallback calls = new BluetoothGattServerCallback() {
        @Override public void onCharacteristicReadRequest(BluetoothDevice d, int id, int from, BluetoothGattCharacteristic c) {
            byte[] all;
            synchronized (reading) {
                if (from == 0) reading.put(d.getAddress(), answer);
                all = reading.get(d.getAddress());
            }
            reply(d, id, from, all == null || from >= all.length ? new byte[0] : Arrays.copyOfRange(all, from, all.length));
        }

        @Override public void onCharacteristicWriteRequest(BluetoothDevice d, int id, BluetoothGattCharacteristic c, boolean prepared, boolean wantsReply, int from, byte[] proof) {
            if (wantsReply) reply(d, id, 0, null);
            if (!prepared && from == 0 && proof != null) link.main.post(() -> {
                if (proof.length > 16) called(proof);
                else asked(proof);
            });
        }

        @Override public void onConnectionStateChange(BluetoothDevice d, int status, int now) {
            if (now != BluetoothGatt.STATE_DISCONNECTED) return;
            synchronized (reading) {
                reading.remove(d.getAddress());
            }
        }

        private void reply(BluetoothDevice d, int id, int from, byte[] with) {
            BluetoothGattServer s = server;
            if (s != null) s.sendResponse(d, id, BluetoothGatt.GATT_SUCCESS, from, with);
        }
    };

    private void answer(byte kind, byte[] with) {
        byte[] all = new byte[1 + with.length];
        all[0] = kind;
        System.arraycopy(with, 0, all, 1, with.length);
        synchronized (reading) {
            answer = all;
        }
    }

    /** Something new to prove oneself with, so that a proof overheard is worth nothing. */
    private void renew() {
        byte[] b = new byte[16];
        random.nextBytes(b);
        answer(PROVE, b);
    }

    private void asked(byte[] proof) {
        byte[] now;
        synchronized (reading) {
            now = answer;
        }
        if (now == null || now[0] != PROVE || isOpening) return;
        for (Object k : keys.getAll().values()) {
            byte[] key = Base64.decode((String) k, Base64.NO_WRAP);
            if (!MessageDigest.isEqual(proof, proof(key, Arrays.copyOfRange(now, 1, now.length)))) continue;
            answer(WAIT, new byte[0]);
            open(key);
            return;
        }
        Log.w(LinkService.TAG, "nearby: a stranger asked");
        renew();
    }

    /** The Mac is in the network and says where. This phone calls it, as always. */
    private void called(byte[] sealed) {
        for (Map.Entry<String, ?> k : keys.getAll().entrySet()) {
            String at;
            try {
                Cipher x = Cipher.getInstance("AES/GCM/NoPadding");
                x.init(Cipher.DECRYPT_MODE, new SecretKeySpec(Base64.decode((String) k.getValue(), Base64.NO_WRAP), "AES"), new GCMParameterSpec(128, sealed, 0, 12));
                at = new String(x.doFinal(sealed, 12, sealed.length - 12), StandardCharsets.UTF_8);
            } catch (GeneralSecurityException another) {
                continue;
            }
            Wire.Addresses a = new Wire.Addresses();
            a.addrs.add(at);
            int number = link.number(k.getKey());
            link.local(number, a);
            // Somebody at the Mac asked for this.
            if (LinkService.isParted(number)) link.part(number, false);
            link.local(new Wire.NetworkChanged());
            Log.i(LinkService.TAG, "nearby: the Mac is there");
            return;
        }
    }

    static byte[] proof(byte[] key, byte[] of) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(key, "HmacSHA256"));
            m.update("open".getBytes(StandardCharsets.US_ASCII));
            return Arrays.copyOf(m.doFinal(of), 16);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private void open(byte[] key) {
        if (network != null) close();
        isOpening = true;
        isUsed = false;
        Set<String> before = addresses();
        try {
            link.getSystemService(WifiManager.class).startLocalOnlyHotspot(new WifiManager.LocalOnlyHotspotCallback() {
                @Override public void onStarted(WifiManager.LocalOnlyHotspotReservation r) {
                    network = r;
                    link.main.postDelayed(alone, ALONE);
                    describe(key, before, 40);
                }

                @Override public void onFailed(int why) {
                    failed("network, " + why);
                }

                @Override public void onStopped() {
                    network = null;
                }
            }, link.main);
        } catch (RuntimeException e) {
            // Its own hotspot is on, or the user forbids it.
            failed(e.toString());
        }
    }

    private void failed(String why) {
        Log.w(LinkService.TAG, "nearby: " + why);
        isOpening = false;
        answer(FAILED, new byte[0]);
        // Long enough for the Mac to hear of it, then it may ask again.
        link.main.postDelayed(this::renew, 3000);
    }

    /** The phone's own address in it comes a moment after the network. */
    private void describe(byte[] key, Set<String> before, int more) {
        Set<String> mine = addresses();
        mine.removeAll(before);
        if (mine.isEmpty() && more > 0) {
            link.main.postDelayed(() -> describe(key, before, more - 1), 50);
            return;
        }
        isOpening = false;
        SoftApConfiguration c = network == null ? null : network.getSoftApConfiguration();
        if (c == null || mine.isEmpty()) {
            close();
            failed("no address");
            return;
        }
        String name = c.getWifiSsid() == null ? c.getSsid() : new String(c.getWifiSsid().getBytes(), StandardCharsets.UTF_8);
        try {
            byte[] iv = new byte[12];
            random.nextBytes(iv);
            Cipher x = Cipher.getInstance("AES/GCM/NoPadding");
            x.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            byte[] e = x.doFinal((name + "\n" + c.getPassphrase() + "\n" + String.join("\n", mine)).getBytes(StandardCharsets.UTF_8));
            byte[] all = Arrays.copyOf(iv, iv.length + e.length);
            System.arraycopy(e, 0, all, iv.length, e.length);
            answer(NETWORK, all);
            Log.i(LinkService.TAG, "nearby: network open");
        } catch (GeneralSecurityException e) {
            close();
            failed(e.toString());
        }
    }

    private void close() {
        link.main.removeCallbacks(alone);
        WifiManager.LocalOnlyHotspotReservation r = network;
        network = null;
        if (r == null) return;
        r.close();
        renew();
        Log.i(LinkService.TAG, "nearby: network closed");
    }

    private static Set<String> addresses() {
        Set<String> all = new TreeSet<>();
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                for (InetAddress a : Collections.list(n.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) all.add(a.getHostAddress());
                }
            }
        } catch (SocketException e) {
            Log.w(LinkService.TAG, "nearby", e);
        }
        return all;
    }
}
