package fitcamx.app;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.SupplicantState;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.SystemClock;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** One user-requested Bonjour window. Never connects to an advertised endpoint. */
final class StorageDiscovery {
    private static final String HTTPS = "_webdavs._tcp.";
    private static final String HTTP = "_webdav._tcp.";
    private static final String SMB = "_smb._tcp.";
    private static final String MANUAL = "Discovery unavailable. Enter the HTTPS WebDAV address manually.";
    private static final String LOST = "Home Wi-Fi changed. Reconnect or enter the HTTPS WebDAV address manually.";

    static final class Server {
        final String name, url;
        final boolean advertised;
        private final InetAddress address;
        private final int port;

        private Server(String instance, InetAddress address, int port, boolean advertised) {
            this.address = address;
            this.port = port;
            this.advertised = advertised;
            url = "https://" + address.getHostAddress() + ":" + port + "/";
            // Instance labels are untrusted, not hostnames. Drop controls, bidi overrides and URL syntax.
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < instance.length() && text.length() < 48; i++) {
                char c = instance.charAt(i);
                if (Character.isLetterOrDigit(c) || c == '-' || c == '.' || c == '_') text.append(c);
                else if (text.length() > 0 && text.charAt(text.length() - 1) != ' ') text.append(' ');
            }
            name = text.length() == 0 ? "Network host" : text.toString().trim();
        }
    }

    static final class Results {
        final List<Server> servers = new ArrayList<>();
        private final int local, mask;
        private int advertisedCount;

        Results(InetAddress local, int prefix) throws IOException {
            if (!(local instanceof Inet4Address) || !local.isSiteLocalAddress() || prefix < 1 || prefix > 32) {
                throw new IOException(MANUAL);
            }
            this.local = ipv4(local);
            mask = -1 << (32 - prefix);
        }

        void add(String type, String instance, InetAddress host, int port) {
            if (!(host instanceof Inet4Address) || !host.isSiteLocalAddress()) return;
            int ip = ipv4(host);
            if (ip == local || (ip & mask) != (local & mask)) return;
            if (~mask > 1 && ((ip & ~mask) == 0 || (ip & ~mask) == ~mask)) return;
            boolean advertised = HTTPS.equals(type);
            if (!advertised) {
                if (!SMB.equals(type) && !HTTP.equals(type)) return;
                port = 5006; // Editable HTTPS suggestion only; never reuse the SMB or HTTP port.
            } else if (port < 1 || port > 65535 || port == 139 || port == 445) return;

            // A real advertisement supersedes any host-only hint, but keep distinct HTTPS ports.
            for (int i = 0; i < servers.size(); i++) {
                Server prior = servers.get(i);
                if (!prior.address.equals(host)) continue;
                if (!advertised || (prior.advertised && prior.port == port)) return;
                if (!prior.advertised) {
                    servers.remove(i);
                    break;
                }
            }
            servers.add(advertised ? advertisedCount++ : servers.size(), new Server(instance, host, port, advertised));
        }
    }

    private static int ipv4(InetAddress address) {
        byte[] b = address.getAddress();
        return (b[0] << 24) | ((b[1] & 255) << 16) | ((b[2] & 255) << 8) | (b[3] & 255);
    }

    // KitKat NSD has no network selector. Check the joined Wi-Fi profile and address, and
    // accept only peers on the interface's actual subnet (not an assumed /24).
    private static int prefix(InetAddress local) throws IOException {
        if (!(local instanceof Inet4Address)) throw new IOException(MANUAL);
        try {
            NetworkInterface net = NetworkInterface.getByInetAddress(local);
            if (net != null) {
                for (InterfaceAddress address : net.getInterfaceAddresses()) {
                    if (local.equals(address.getAddress())) return address.getNetworkPrefixLength();
                }
            }
        } catch (SocketException e) {
            throw new IOException(MANUAL);
        }
        throw new IOException(LOST);
    }

    private static int networkId(WifiManager wifi, int local) throws IOException {
        WifiInfo info = wifi.getConnectionInfo();
        if (info == null || info.getSupplicantState() != SupplicantState.COMPLETED
                || info.getIpAddress() != Integer.reverseBytes(local) || info.getNetworkId() < 0) {
            throw new IOException(LOST);
        }
        return info.getNetworkId();
    }

    // NSD callbacks run on a system handler thread. A pending resolve cannot be cancelled on
    // API 19, so its callback retains just this signal, not the owner, context or result list.
    static final class Window {
        interface Ready { boolean get() throws IOException; }
        private volatile boolean cancelled;

        synchronized void cancel() {
            cancelled = true;
            notifyAll();
        }

        void check() throws IOException {
            if (cancelled) throw new IOException("Discovery cancelled.");
        }

        synchronized boolean await(long deadline, Ready ready) throws IOException, InterruptedException {
            while (true) {
                check();
                if (ready.get()) return true;
                long left = deadline - SystemClock.elapsedRealtime();
                if (left <= 0) return false;
                wait(left);
            }
        }
    }

    private static final class Browse implements NsdManager.DiscoveryListener {
        final Window window;
        final String type;
        final Map<String, NsdServiceInfo> found = new LinkedHashMap<>();
        boolean requested, started, failed, closed;

        Browse(Window window, String type) {
            this.window = window;
            this.type = type;
        }

        void start(NsdManager manager) {
            try {
                manager.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, this);
                requested = true;
            } catch (IllegalArgumentException | IllegalStateException | SecurityException e) {
                onStartDiscoveryFailed(type, 0);
            }
        }

        void stop(NsdManager manager) {
            synchronized (window) {
                closed = true;
                if (!requested || failed) return;
            }
            try {
                manager.stopServiceDiscovery(this);
            } catch (IllegalArgumentException | IllegalStateException | SecurityException ignored) {
                // NSD may have already removed a failed listener. Still stop the other searches.
            }
        }

        @Override public void onDiscoveryStarted(String serviceType) {
            synchronized (window) { if (!closed) started = true; }
        }

        @Override public void onStartDiscoveryFailed(String serviceType, int errorCode) {
            synchronized (window) {
                failed = true;
                window.notifyAll();
            }
        }

        @Override public void onDiscoveryStopped(String serviceType) {}
        @Override public void onStopDiscoveryFailed(String serviceType, int errorCode) {}

        @Override public void onServiceFound(NsdServiceInfo service) {
            String name = service.getServiceName();
            String reported = service.getServiceType();
            if (name == null || name.isEmpty() || (!type.equalsIgnoreCase(reported)
                    && !type.equalsIgnoreCase(reported + "."))) return;
            synchronized (window) {
                if (!closed && found.size() < 24) found.put(name, service);
            }
        }

        @Override public void onServiceLost(NsdServiceInfo service) {
            synchronized (window) {
                if (!closed) found.remove(service.getServiceName());
            }
        }
    }

    private static final class Answer implements NsdManager.ResolveListener {
        final Window window;
        boolean done;
        NsdServiceInfo result;

        Answer(Window window) { this.window = window; }

        @Override public void onResolveFailed(NsdServiceInfo service, int errorCode) { onServiceResolved(null); }

        @Override public void onServiceResolved(NsdServiceInfo service) {
            synchronized (window) {
                result = service;
                done = true;
                window.notifyAll();
            }
        }
    }

    private final Context context;
    private final Window window = new Window();
    private boolean used;

    StorageDiscovery(Context context) {
        this.context = context.getApplicationContext();
    }

    void cancel() { window.cancel(); }

    private NsdManager nsd() throws IOException {
        try {
            NsdManager manager = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
            if (manager == null) throw new IOException(MANUAL);
            return manager;
        } catch (RuntimeException e) {
            // KitKat throws a plain RuntimeException if it cannot initialize the NSD channel.
            throw new IOException(MANUAL);
        }
    }

    List<Server> find(InetAddress local) throws IOException, InterruptedException {
        synchronized (window) {
            window.check();
            if (used) throw new IllegalStateException("Discovery is one-shot.");
            used = true;
        }
        NsdManager manager = nsd();
        try {
            WifiManager wifi = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
            if (wifi == null) throw new IOException(MANUAL);
            Results results = new Results(local, prefix(local));
            int id = networkId(wifi, results.local);
            Browse[] searches = { new Browse(window, HTTPS), new Browse(window, HTTP), new Browse(window, SMB) };
            long start = SystemClock.elapsedRealtime();
            try {
                for (Browse search : searches) {
                    window.check();
                    search.start(manager);
                }
                window.await(start + 3000, () -> {
                    for (Browse search : searches) if (!search.failed) return false;
                    throw new IOException(MANUAL);
                });
            } finally {
                for (Browse search : searches) search.stop(manager);
            }

            // KitKat permits one resolution at a time. Resolve HTTPS first, with a single
            // shared deadline rather than multiplying the timeout by the number of services.
            long deadline = start + 7000;
            boolean started = false;
            for (Browse search : searches) {
                if (!search.started) continue;
                started = true;
                for (Map.Entry<String, NsdServiceInfo> entry : search.found.entrySet()) {
                    window.check();
                    if (SystemClock.elapsedRealtime() >= deadline) break;
                    if (networkId(wifi, results.local) != id) throw new IOException(LOST);
                    Answer answer = new Answer(window);
                    manager.resolveService(entry.getValue(), answer);
                    if (!window.await(deadline, () -> answer.done)) break;
                    NsdServiceInfo service = answer.result;
                    if (service != null) results.add(search.type, entry.getKey(), service.getHost(), service.getPort());
                }
            }
            window.check();
            if (!started) throw new IOException(MANUAL);
            if (networkId(wifi, results.local) != id) throw new IOException(LOST);
            window.check();
            return results.servers;
        } catch (IllegalArgumentException | IllegalStateException | SecurityException e) {
            throw new IOException(MANUAL);
        }
    }
}
