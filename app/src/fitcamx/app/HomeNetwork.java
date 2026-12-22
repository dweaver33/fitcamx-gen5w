package fitcamx.app;

import android.net.wifi.SupplicantState;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.SystemClock;

import java.io.IOException;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;

/** Only choose an existing profile. Never save a key, create a network or accept a different SSID. */
final class HomeNetwork {
    interface Cancelled { boolean get(); }

    static boolean matches(WifiInfo info, String ssid) {
        return info != null && info.getSupplicantState() == SupplicantState.COMPLETED
                && ssid.equals(WifiBridge.cleanSsid(info.getSSID())) && info.getIpAddress() != 0;
    }

    static List<String> savedNames(WifiManager wifi) {
        List<String> names = new ArrayList<>();
        if (wifi == null || !wifi.isWifiEnabled()) return names;
        List<WifiConfiguration> profiles = wifi.getConfiguredNetworks();
        if (profiles != null) {
            for (WifiConfiguration profile : profiles) {
                if (profile == null || profile.networkId < 0) continue;
                String name = WifiBridge.cleanSsid(profile.SSID);
                if (!name.isEmpty() && !names.contains(name)) names.add(name);
            }
        }
        return names;
    }

    private static void pause(Cancelled cancelled) throws InterruptedException {
        if (cancelled.get()) throw new InterruptedException();
        Thread.sleep(300);
        if (cancelled.get()) throw new InterruptedException();
    }

    private static void station(WifiManager wifi, boolean enable, Cancelled cancelled)
            throws IOException, InterruptedException {
        int target = enable ? WifiManager.WIFI_STATE_ENABLED : WifiManager.WIFI_STATE_DISABLED;
        long deadline = SystemClock.elapsedRealtime() + 15000;
        boolean requested = false;
        while (true) {
            if (cancelled.get()) throw new InterruptedException();
            int state = wifi.getWifiState();
            if (state == target) return;
            if (SystemClock.elapsedRealtime() >= deadline) throw new IOException("Wi-Fi did not switch modes. Check the hotspot in HMG-API.");
            if (!requested && (state == WifiManager.WIFI_STATE_ENABLED || state == WifiManager.WIFI_STATE_DISABLED)) {
                if (!wifi.setWifiEnabled(enable)) throw new IOException("Android refused to switch Wi-Fi modes.");
                requested = true;
            }
            pause(cancelled);
        }
    }

    private static int savedId(WifiManager wifi, String ssid, Cancelled cancelled) throws InterruptedException {
        // WIFI_STATE_ENABLED can precede the first complete list from the supplicant.
        long deadline = SystemClock.elapsedRealtime() + 4500;
        do {
            if (cancelled.get()) throw new InterruptedException();
            List<WifiConfiguration> saved = wifi.getConfiguredNetworks();
            if (saved != null) {
                for (WifiConfiguration network : saved) {
                    if (network != null && network.networkId >= 0 && ssid.equals(WifiBridge.cleanSsid(network.SSID))) {
                        return network.networkId;
                    }
                }
            }
            pause(cancelled);
        } while (SystemClock.elapsedRealtime() < deadline);
        return -1;
    }

    private static InetAddress address(WifiInfo info) throws IOException {
        int ip = info.getIpAddress();
        return InetAddress.getByAddress(new byte[] {(byte) ip, (byte) (ip >>> 8), (byte) (ip >>> 16), (byte) (ip >>> 24)});
    }

    static InetAddress join(WifiManager wifi, String ssid, Cancelled cancelled, boolean ownsStation)
            throws IOException, InterruptedException {
        boolean running = wifi.isWifiEnabled();
        station(wifi, true, cancelled);
        WifiInfo info = wifi.getConnectionInfo();
        if (matches(info, ssid) && info.getNetworkId() >= 0) {
            DebugLogger.log("HOME_WIFI", "Using existing connection");
            return address(info);
        }

        int id = savedId(wifi, ssid, cancelled);
        if (id < 0 && running && ownsStation) {
            // HMG saves directly to Android's config. Reload once if our camera session
            // predates the change. Never restart a client that was on before FITCAMX.
            DebugLogger.log("HOME_WIFI", "Reloading saved profiles");
            station(wifi, false, cancelled);
            station(wifi, true, cancelled);
            id = savedId(wifi, ssid, cancelled);
        }
        if (id < 0) throw new IOException("Android cannot see this saved network. Check the name and try Connect now in HMG-API → Home Wi-Fi.");

        if (cancelled.get()) throw new InterruptedException();
        info = wifi.getConnectionInfo();
        if (info == null || info.getNetworkId() != id || !WifiBridge.isHandshakeInFlight(info.getSupplicantState())) {
            if (!wifi.enableNetwork(id, true)) throw new IOException("Android could not select the saved network. Check it in HMG-API → Home Wi-Fi.");
            // Selecting a profile may already have started association. reconnect() is a
            // hint for an idle radio, not an acknowledgement of the selected network.
            info = wifi.getConnectionInfo();
            if (info == null || info.getNetworkId() != id || !WifiBridge.isHandshakeInFlight(info.getSupplicantState())) {
                wifi.reconnect();
            }
        }

        long deadline = SystemClock.elapsedRealtime() + 30000;
        boolean associated = false, authenticating = false;
        SupplicantState last = null;
        do {
            if (cancelled.get()) throw new InterruptedException();
            info = wifi.getConnectionInfo();
            if (info != null) {
                SupplicantState state = info.getSupplicantState();
                if (state != last) {
                    DebugLogger.log("HOME_WIFI", "Station: " + state);
                    last = state;
                }
                if (info.getNetworkId() == id && ssid.equals(WifiBridge.cleanSsid(info.getSSID()))) {
                    if (state == SupplicantState.COMPLETED) {
                        associated = true;
                        if (info.getIpAddress() != 0) return address(info);
                    }
                    if (state == SupplicantState.FOUR_WAY_HANDSHAKE || state == SupplicantState.GROUP_HANDSHAKE) {
                        authenticating = true;
                    }
                }
            }
            pause(cancelled);
        } while (SystemClock.elapsedRealtime() < deadline);
        if (associated) throw new IOException("Home Wi-Fi joined but no IP address was assigned. Check the router's DHCP settings.");
        if (authenticating) throw new IOException("Home Wi-Fi authentication did not finish. Check the saved password and WPA2 settings.");
        throw new IOException("Saved Wi-Fi did not associate. Check range and try Connect now in HMG-API → Home Wi-Fi.");
    }
}
