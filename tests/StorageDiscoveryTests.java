package fitcamx.app;

import android.content.Context;
import android.os.SystemClock;
import java.io.IOException;
import java.net.InetAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class StorageDiscoveryTests {
    private static final String HTTPS = "_webdavs._tcp.";
    private static final String HTTP = "_webdav._tcp.";
    private static final String SMB = "_smb._tcp.";

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void run() throws Exception {
        InetAddress local = InetAddress.getByName("192.168.6.100");
        StorageDiscovery.Results results = new StorageDiscovery.Results(local, 23);
        for (String ip : new String[] { "192.168.6.100", "192.168.6.0", "192.168.7.255", "192.168.8.2",
                "10.0.0.3", "127.0.0.1", "169.254.0.2", "203.0.113.6", "::1", "fd00::3" }) {
            results.add(HTTPS, "Other host", InetAddress.getByName(ip), 443);
            check(results.servers.isEmpty(), "Off-link, special or local address suggested: " + ip);
        }
        InetAddress peer = InetAddress.getByName("192.168.7.42");
        for (int port : new int[] { -1, 0, 139, 445, 65536 }) results.add(HTTPS, "Other", peer, port);
        results.add("_https._tcp.", "Unrelated web server", peer, 443);
        results.add(HTTPS, "Missing address", null, 443);
        check(results.servers.isEmpty(), "Invalid endpoint or unrelated HTTPS service offered as WebDAV");

        results.add(SMB, "Files", peer, 445);
        results.add(HTTP, "Files over HTTP", peer, 5005);
        check(results.servers.size() == 1 && !results.servers.get(0).advertised
                && results.servers.get(0).url.equals("https://192.168.7.42:5006/"),
                "SMB must be a single host hint, not a WebDAV assertion or SMB port");
        results.add(HTTP, "\n\t\u202e", InetAddress.getByName("192.168.6.255"), 80);
        results.add(HTTPS, "  Vidéo\r\n\u202edisks ", peer, 8443);
        results.add(HTTPS, "Second instance", peer, 8443);
        results.add(HTTPS, "Distinct HTTPS port", peer, 443);
        results.add(SMB, "Another hint", peer, 445);
        check(results.servers.size() == 3, "Duplicate endpoints, or a hint hid a distinct HTTPS service");
        StorageDiscovery.Server first = results.servers.get(0);
        check(first.advertised && first.name.equals("Vidéo disks") && first.url.equals("https://192.168.7.42:8443/"),
                "HTTPS did not replace the hint with a safe label and reported endpoint");
        check(results.servers.get(1).advertised && results.servers.get(1).url.equals("https://192.168.7.42:443/"),
                "Additional WebDAV port not listed ahead of unverified hints");
        StorageDiscovery.Server hint = results.servers.get(2);
        check(!hint.advertised && !hint.name.isEmpty() && !hint.name.contains("\u202e")
                && hint.url.equals("https://192.168.6.255:5006/"),
                "HTTP port or spoofed label leaked into an HTTPS suggestion");

        StorageDiscovery discovery = new StorageDiscovery(new Context() {});
        try {
            discovery.find(local);
            throw new AssertionError("Unavailable NSD must give a manual alternative");
        } catch (IOException expected) {
            check(expected.getMessage().contains("manually"), "No manual entry guidance");
        }
        StorageDiscovery cancelled = new StorageDiscovery(new Context() {});
        cancelled.cancel();
        try {
            cancelled.find(local);
            throw new AssertionError("Cancellation before start was ignored");
        } catch (IOException expected) {
            check(expected.getMessage().contains("cancelled"), "Pre-cancel attempted discovery");
        }
        StorageDiscovery.Window expired = new StorageDiscovery.Window();
        check(!expired.await(SystemClock.elapsedRealtime(), () -> false),
                "A timed-out resolution was mistaken for a completed callback");
        cancelWhileWaiting();
    }

    private static void cancelWhileWaiting() throws Exception {
        StorageDiscovery.Window window = new StorageDiscovery.Window();
        CountDownLatch waiting = new CountDownLatch(1);
        AtomicReference<Exception> error = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            try {
                window.await(SystemClock.elapsedRealtime() + 30000, () -> {
                    waiting.countDown();
                    return false;
                });
            } catch (IOException | InterruptedException e) {
                error.set(e);
            }
        });
        worker.start();
        try {
            check(waiting.await(2, TimeUnit.SECONDS), "Discovery window never opened");
            window.cancel();
            worker.join(2000);
            check(!worker.isAlive() && error.get() instanceof IOException, "Cancel did not wake the blocked worker");
        } finally {
            worker.interrupt();
            worker.join(2000);
        }
    }
}
