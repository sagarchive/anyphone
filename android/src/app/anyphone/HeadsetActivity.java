// android/src/app/anyphone/HeadsetActivity.java
// Copyright (c) 2026 Sagar Parmar. Free for noncommercial use only, see LICENSE.
package app.anyphone;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;

/**
 * Pairs this phone with the Mac's headset, so that calls can be spoken there. Android itself asks the
 * question and shows the number; it goes to the Mac over the encrypted link, which compares it. Nothing
 * of its own to see, but Android shows its question at once only for an app in front.
 */
@SuppressLint("MissingPermission")
public final class HeadsetActivity extends Activity {
    private String address;
    private boolean isListening;

    static void open(LinkService link, String address) {
        link.ask(new Intent(link, HeadsetActivity.class).putExtra("address", address), "Talk through your Mac?", "Tap to pair it for calls");
    }

    private final BroadcastReceiver pairing = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            if (d == null || !d.getAddress().equals(address)) return;
            if (BluetoothDevice.ACTION_PAIRING_REQUEST.equals(i.getAction())) {
                int number = i.getIntExtra(BluetoothDevice.EXTRA_PAIRING_KEY, -1);
                if (number >= 0) tell(number, null);
                return;
            }
            int now = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE);
            if (now == BluetoothDevice.BOND_BONDING) return;
            if (now == BluetoothDevice.BOND_NONE) tell(null, "The phone was not paired for calls. Try again, and tap Pair on the phone.");
            finish();
        }
    };

    private void tell(Integer number, String problem) {
        LinkService l = LinkService.get();
        if (l == null) return;
        Wire.Headset h = new Wire.Headset();
        h.address = address;
        h.number = number;
        h.problem = problem;
        l.tell(h);
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        address = getIntent().getStringExtra("address");
        if (Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) begin();
        else if (saved == null) requestPermissions(new String[] {Manifest.permission.BLUETOOTH_CONNECT}, 1);
    }

    @Override public void onRequestPermissionsResult(int request, String[] names, int[] results) {
        if (results.length == 0) return;
        if (results[0] == PackageManager.PERMISSION_GRANTED) begin();
        else stop("The phone does not let AnyPhone use Bluetooth. Allow Nearby devices for it in Android's settings.");
    }

    private void begin() {
        BluetoothManager m = getSystemService(BluetoothManager.class);
        BluetoothAdapter a = m == null ? null : m.getAdapter();
        if (a == null || !BluetoothAdapter.checkBluetoothAddress(address)) {
            stop("This phone has no Bluetooth.");
            return;
        }
        if (!a.isEnabled()) {
            stop("Turn on Bluetooth on the phone, then try again.");
            return;
        }
        BluetoothDevice d = a.getRemoteDevice(address);
        if (d.getBondState() == BluetoothDevice.BOND_BONDED) {
            // Only the phone still knows it. An app may not remove that.
            stop("The phone still has an old pairing. In its Bluetooth settings, forget the entry that ends in Calls, then try again.");
            startActivity(new Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS));
            return;
        }
        IntentFilter f = new IntentFilter(BluetoothDevice.ACTION_PAIRING_REQUEST);
        f.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        // From Android's Bluetooth, which is another app.
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(pairing, f, Context.RECEIVER_EXPORTED);
        else registerReceiver(pairing, f);
        isListening = true;
        if (!d.createBond()) stop("The phone could not start pairing. Turn Bluetooth off and on there, then try again.");
    }

    private void stop(String problem) {
        tell(null, problem);
        finish();
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        if (isListening) unregisterReceiver(pairing);
    }
}
