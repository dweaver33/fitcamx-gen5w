package fitcamx.app;

import android.net.wifi.SupplicantState;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.SystemClock;

import java.io.IOException;
import java.net.InetAddress;
import java.util.List;

/** Only choose an existing profile. Never save a key, create a network or accept a different SSID. */
final class HomeNetwork {
    interface Cancelled { boolean get(); }

    static boolean matches(WifiInfo info, String ssid) {
        return info != null && info.getSupplicantState() == SupplicantState.COMPLETED
                && ssid.equals(WifiBridge.cleanSsid(info.getSSID())) && info.getIpAddress() != 0;
    }

    static InetAddress join(WifiManager wifi, String ssid, Cancelled cancelled) throws IOException, InterruptedException {
        long deadline = SystemClock.elapsedRealtime() + 30000;
        int id = -1;
        while (!cancelled.get() && SystemClock.elapsedRealtime() < deadline) {
            if (!wifi.isWifiEnabled()) {
                if (wifi.getWifiState() == WifiManager.WIFI_STATE_DISABLED && !wifi.setWifiEnabled(true)) {
                    throw new IOException("Could not enable Wi-Fi client mode.");
                }
            } else if (id == -1) {
                List<WifiConfiguration> saved = wifi.getConfiguredNetworks();
                if (saved != null) {
                    for (WifiConfiguration network : saved) {
                        if (network != null && ssid.equals(WifiBridge.cleanSsid(network.SSID))) {
                            id = network.networkId;
                            break;
                        }
                    }
                    if (id == -1) throw new IOException("Save this network in HMG-API → Settings → Home Wi-Fi first. Check the exact name.");
                    if (!wifi.enableNetwork(id, true) || !wifi.reconnect()) throw new IOException("Cannot join the saved network.");
                }
            } else {
                WifiInfo info = wifi.getConnectionInfo();
                if (matches(info, ssid) && info.getNetworkId() == id) {
                    int ip = info.getIpAddress();
                    return InetAddress.getByAddress(new byte[] {(byte) ip, (byte) (ip >>> 8), (byte) (ip >>> 16), (byte) (ip >>> 24)});
                }
            }
            Thread.sleep(300);
        }
        throw new IOException("Home Wi-Fi did not connect. Check range and the saved network.");
    }
}
