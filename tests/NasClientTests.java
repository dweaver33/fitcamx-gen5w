package fitcamx.app;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsServer;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

public class NasClientTests {
    private static final String ROOT = "/Home%20Videos/Palisade/";
    private static final String NAME = "nas.home.test";
    private static final String IP = "192.168.8.42";
    private static final String CLIP = "Front/2026/clip #1 + étoile.MOV";
    private static final String TARGET = ROOT + "Front/2026/clip%20%231%20%2B%20%C3%A9toile.MOV";

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private interface Operation { void run() throws IOException; }

    private static void rejects(Operation op, String message) {
        try {
            op.run();
            throw new AssertionError(message);
        } catch (IOException expected) {
            check(!expected.toString().contains("secret") && !expected.toString().contains("dXNlcjpzZWNyZXQ="),
                    "NAS error disclosed credentials or server response");
        }
    }

    public static void run() throws Exception {
        for (String url : new String[] {
                "http://192.168.1.2/share", "https://user:secret@nas/share", "https://nas/share?q=secret",
                "https://nas/share#secret", "https://nas:65536/share", "https://nas:0/share", "https://nas//",
                "https://nas/share//dir", "https://nas/share/%2E%2e", "https://nas/share/a%2fb",
                "https://nas/share/%252e%252e", "https://nas/share/%5c", "https://nas/share/%00",
                "https://[::1]/share", "https://127.0.0.1/share", "https://169.254.3.1/share",
                "https://172.32.0.1/share", "https://8.8.8.8/share", "https://2130706433/share" }) {
            rejects(() -> new NasClient(url, "user", "secret"), "accepted unsafe URL: " + url);
            rejects(() -> NasClient.browse(url, "user", "secret", null), "browsed unsafe URL: " + url);
        }
        for (String root : new String[] { "https://nas", "https://nas/" }) {
            rejects(() -> new NasClient(root, "user", "secret"), "configured server root as a destination");
            NasClient browser = NasClient.browse(root, "user", "secret", null);
            check(browser.folderUrl().equals("https://nas/") && browser.parentUrl() == null, "root normalization");
        }
        rejects(() -> new NasClient("https://nas/share", "user", "secret", "1234"), "accepted malformed pin");
        rejects(() -> new NasClient("https://nas/share", "user:root", "secret"), "ambiguous Basic username");
        File dir = File.createTempFile("fitcamx-nas-", ".tmp");
        check(dir.delete() && dir.mkdir(), "create scratch folder");
        File key = new File(dir, "nas.p12");
        File source = new File(dir, "clip.MOV");
        try {
            byte[] data = new byte[149371];
            for (int i = 0; i < data.length; i++) data[i] = (byte) (i * 31 + i / 1024);
            try (FileOutputStream out = new FileOutputStream(source)) { out.write(data); }
            Receiver receiver = new Receiver(key);
            try {
                receiver.exercise(source, data);
            } finally {
                receiver.server.stop(0);
                if (receiver.failure.get() != null) throw new AssertionError("WebDAV receiver", receiver.failure.get());
            }
        } finally {
            if (key.exists()) check(key.delete(), "remove test certificate");
            if (source.exists()) check(source.delete(), "remove test recording");
            check(dir.delete(), "remove scratch directory");
        }
    }

    private static final class Receiver extends NasClient.Network implements HttpHandler {
        final InetAddress lan = InetAddress.getByName(IP);
        final InetAddress loop = InetAddress.getByName("127.0.0.1");
        final InetAddress outside = InetAddress.getByName("203.0.113.10");
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final AtomicInteger requests = new AtomicInteger();
        final Set<String> dirs = Collections.synchronizedSet(new HashSet<String>());
        final Map<String, byte[]> files = Collections.synchronizedMap(new HashMap<String, byte[]>());
        final HttpsServer server;
        final String pin;
        final int port;
        volatile int puts, moves;
        volatile boolean corrupt, readOnly, redirect, chunked, refuseCreate;
        volatile byte[] competitor;
        volatile String listingPath, listing;
        volatile int listingStatus = 207, mkcolStatus;
        volatile CountDownLatch holdListing;
        final CountDownLatch releaseListing = new CountDownLatch(1);
        volatile CountDownLatch holdGet;
        final CountDownLatch release = new CountDownLatch(1);

        Receiver(File key) throws Exception {
            String password = UUID.randomUUID().toString();
            String keytool = new File(System.getProperty("java.home"), "bin/keytool").getAbsolutePath();
            Process process = new ProcessBuilder(keytool, "-genkeypair", "-alias", "nas", "-storetype", "PKCS12",
                    "-keystore", key.getAbsolutePath(), "-storepass", password, "-keypass", password,
                    "-keyalg", "RSA", "-keysize", "2048", "-validity", "1", "-dname", "CN=other.home.test",
                    "-ext", "SAN=dns:" + NAME + ",ip:" + IP, "-ext", "EKU=serverAuth", "-noprompt")
                    .redirectErrorStream(true).start();
            try (InputStream output = process.getInputStream()) {
                byte[] buf = new byte[1024];
                while (output.read(buf) != -1) { /* no keytool output in the test log */ }
            }
            check(process.waitFor() == 0, "keytool certificate generation");
            KeyStore store = KeyStore.getInstance("PKCS12");
            try (FileInputStream input = new FileInputStream(key)) { store.load(input, password.toCharArray()); }
            KeyManagerFactory km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            km.init(store, password.toCharArray());
            SSLContext context = SSLContext.getInstance("TLSv1.2");
            context.init(km.getKeyManagers(), null, null);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(store.getCertificate("nas").getEncoded());
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) {
                if (hex.length() != 0) hex.append(':');
                hex.append(String.format("%02X", b & 255));
            }
            pin = hex.toString();
            server = HttpsServer.create(new InetSocketAddress(loop, 0), 0);
            port = server.getAddress().getPort();
            dirs.add(ROOT);
            server.setHttpsConfigurator(new HttpsConfigurator(context));
            server.createContext("/", this);
            server.start();
        }

        @Override InetAddress[] resolve(String host) {
            if (host.equals("outside.test")) return new InetAddress[] { outside, loop };
            return new InetAddress[] { outside, lan };
        }

        // Only the test's physical route changes. DNS filtering, interface binding, TLS, certificate
        // verification, HTTP framing and the WebDAV operations are all exercised by the real client.
        @Override Socket socket() {
            return new Socket(Proxy.NO_PROXY) {
                @Override public void connect(SocketAddress address, int timeout) throws IOException {
                    check(address.equals(new InetSocketAddress(lan, port)), "client connected outside checked LAN");
                    check(isBound() && getLocalAddress().equals(loop), "client skipped Wi-Fi source binding");
                    super.connect(server.getAddress(), timeout);
                }
            };
        }

        NasClient client(String host, String fingerprint) throws IOException {
            NasClient c = new NasClient("https://" + host + ":" + port + ROOT, "user", "secret", fingerprint, this);
            c.bindWifi(loop);
            return c;
        }

        void exercise(File source, byte[] data) throws Exception {
            rejects(() -> client("outside.test", pin).test(), "non-LAN DNS answer");
            rejects(() -> client(NAME, null).test(), "self-signed without pin");
            String wrong = (pin.startsWith("0") ? "1" : "0") + pin.substring(1);
            rejects(() -> client(NAME, wrong).test(), "wrong pin");
            rejects(() -> client("other.home.test", pin).test(), "CN accepted despite mismatched SAN");
            NasClient c = client(NAME, pin);
            for (String path : new String[] { "", "/absolute", "a//b", "a/..", "./a", "a/", "a\\b",
                    "../other", "a/%2E%2E/b", "bad\r\nHeader", "https://outside.test/x" }) {
                rejects(() -> c.upload(source, path, null), "accepted unsafe recording path");
            }
            check(requests.get() == 0, "credentials sent before TLS or input validation");
            client(IP, pin.replace(":", "")).test();
            c.test();
            check(files.isEmpty() && puts == 2, "probe did not create and clean up a unique resource");
            readOnly = true;
            rejects(c::test, "read-only share passed connection test");
            readOnly = false;
            redirect = true;
            int before = requests.get();
            rejects(c::test, "redirect accepted");
            check(requests.get() == before + 1, "forwarded credentials on redirect");
            redirect = false;
            refuseCreate = true;
            rejects(c::test, "conditional PUT conflict ignored");
            check(files.size() == 1, "deleted a resource not created by this client");
            files.clear();
            refuseCreate = false;
            long[] last = { 0 };
            boolean[] verifying = { false };
            check(c.upload(source, CLIP, (done, total) -> {
                check(done >= last[0] && done <= total, "inconsistent transfer progress");
                if (done > data.length && done < total) verifying[0] = true;
                last[0] = done;
            }), "first upload not published");
            check(verifying[0] && last[0] == 2L * data.length, "verification progress missing");
            check(files.size() == 1 && Arrays.equals(data, files.get(TARGET)), "wrong path or published data");
            int published = moves, written = puts;
            chunked = true;
            check(!c.upload(source, CLIP, null), "identical chunked GET not recognized");
            byte[] different = data.clone();
            different[data.length - 1] ^= 1;
            files.put(TARGET, different);
            rejects(() -> c.upload(source, CLIP, null), "same size, different bytes counted as a duplicate");
            check(puts == written && moves == published && files.get(TARGET) == different, "existing file clobbered");
            files.clear();
            corrupt = true;
            rejects(() -> c.upload(source, CLIP, null), "corrupt staged data accepted");
            check(files.isEmpty() && moves == published, "corrupt staging file published or leaked");
            corrupt = false;
            chunked = false;
            competitor = different;
            rejects(() -> c.upload(source, CLIP, null), "lost MOVE race overwrote a different file");
            check(files.size() == 1 && files.remove(TARGET) == different, "race winner clobbered or temp leaked");
            competitor = data;
            check(!c.upload(source, CLIP, null), "identical race winner not recognized");
            check(files.size() == 1 && files.remove(TARGET) == data, "identical winner not preserved");
            competitor = null;
            rejects(() -> c.upload(source, CLIP, (done, total) -> {
                if (done > data.length) throw new IOException("abort during verification");
            }), "verification callback could not abort");
            check(files.isEmpty(), "callback abort leaked temporary file");
            exerciseBrowsing(source);
            cancelDuringProbe();
        }

        private NasClient browser(String url, String password) throws IOException {
            NasClient c = NasClient.browse(url, "user", password, pin, this);
            c.bindWifi(loop);
            return c;
        }

        private static String multi(String responses) {
            return "<d:multistatus xmlns:d=\"DAV:\">" + responses + "</d:multistatus>";
        }

        private static String property(String value, int code) {
            return "<d:propstat><d:prop>" + value + "</d:prop><d:status>HTTP/1.1 " + code
                    + " secret</d:status></d:propstat>";
        }

        private static String resource(String href, String properties) {
            return "<d:response><d:href>" + href + "</d:href>" + properties + "</d:response>";
        }

        private static String folder(String href) {
            return resource(href, property("<d:resourcetype><d:collection/></d:resourcetype>", 200));
        }

        private void exerciseBrowsing(File source) throws Exception {
            String origin = "https://" + NAME + ":" + port;
            NasClient top = browser(origin, "secret");
            int before = requests.get();
            rejects(top::test, "browser probed server root");
            rejects(() -> top.upload(source, CLIP, null), "browser uploaded to server root");
            check(requests.get() == before, "touched server root before explicit browse");
            listingPath = "/";
            listing = multi(folder("/") + folder("/Home%20Videos/") + folder(ROOT));
            check(top.folders().equals(Collections.singletonList("Home Videos")), "root showed self or grandchild");
            NasClient share = browser(top.childUrl("Home Videos"), "secret");
            check(share.parentUrl().equals(top.folderUrl()), "incorrect share parent");
            NasClient c = browser(share.childUrl("Palisade").replace("Palisade/", "%50alisade"), "secret");
            check(c.folderUrl().equals(origin + ROOT) && c.parentUrl().equals(share.folderUrl()), "bad folder URL");
            rejects(browser(origin, "bad")::folders, "wrong password could browse");
            listingStatus = 403;
            rejects(top::folders, "list-denied server presented as empty");
            c.test(); // A known path can be used directly without listing its parent.
            listingStatus = 200;
            rejects(top::folders, "accepted non-multistatus");
            listingStatus = 307;
            before = requests.get();
            rejects(top::folders, "followed listing redirect");
            check(requests.get() == before + 1, "retried redirected PROPFIND");
            listingStatus = 207;
            listingPath = ROOT;
            String type = "<d:resourcetype><d:collection/></d:resourcetype>";
            String file = property("<d:resourcetype/>", 200);
            String denied = property(type, 403);
            String ok = property(type, 200);
            StringBuilder rows = new StringBuilder(folder(ROOT))
                    .append(folder(origin + ROOT + "Zoo"))
                    .append(folder(ROOT + "A%20%23%2B%20%C3%A9/"))
                    .append(folder(ROOT + "%5aoo/"))
                    .append(folder(ROOT + "B&amp;C+/"))
                    .append(resource(ROOT + "File/", file))
                    .append(resource(ROOT + "Denied/", denied + file))
                    .append(resource(ROOT + "MissingStatus/", "<d:propstat><d:prop>" + type + "</d:prop></d:propstat>"))
                    .append(resource(ROOT + "Forbidden/", ok + "<d:status>HTTP/1.1 403 secret</d:status>"))
                    .append(resource(ROOT + "Foreign/", property(type.replace("<d:collection/>", "<collection/>"), 200)))
                    .append(resource(ROOT + "Nested/", property("<d:displayname>" + type + "</d:displayname>", 200)))
                    .append(resource(ROOT + "Valid/", property("<d:displayname/>", 404) + ok));
            for (String bad : new String[] {
                    "child/", "/other/", ROOT + "a/b/", ROOT + "x//", ROOT + "../", ROOT + "%2e%2e/",
                    ROOT + "x%2Fy", ROOT + "x%5cy", ROOT + "x\\y", ROOT + "x%252Fy", ROOT + "%ff/",
                    ROOT + "bad?secret", ROOT + "bad#secret", ROOT + "bad%00", ROOT + "bad%0d%0a",
                    "//" + NAME + ":" + port + ROOT + "child/", "https://other.test:" + port + ROOT + "child/",
                    "https://" + NAME + ROOT + "child/", "https://user@" + NAME + ":" + port + ROOT + "child/",
                    "http://" + NAME + ":" + port + ROOT + "child/" }) {
                rows.append(folder(bad));
            }
            listing = multi(rows.toString());
            chunked = true;
            readOnly = true;
            check(c.folders().equals(Arrays.asList("A #+ é", "B&C+", "Valid", "Zoo")), "unsafe or missing child folders");
            rejects(() -> c.createFolder("ReadOnly"), "created on read-only share");
            readOnly = false;
            chunked = false;
            before = requests.get();
            for (String name : new String[] { null, "", ".", "..", "a/b", "a\\b", "%2f", "x:y", " x", "x\n" }) {
                rejects(() -> c.childUrl(name), "unsafe child URL");
                rejects(() -> c.createFolder(name), "unsafe folder creation");
            }
            check(requests.get() == before, "invalid name issued a request");
            String name = "Test #+ é";
            String path = ROOT + "Test%20%23%2B%20%C3%A9/";
            check(c.childUrl(name).equals(origin + path) && c.createFolder(name).equals(origin + path)
                    && requests.get() == before + 1 && dirs.contains(path), "MKCOL not exactly one encoded child");
            rejects(() -> c.createFolder(name), "reported existing folder as newly created");
            rejects(() -> browser(origin + ROOT, "bad").createFolder("Denied"), "created with bad credentials");
            mkcolStatus = 204;
            rejects(() -> c.createFolder("NotCreated"), "MKCOL accepted non-201");
            mkcolStatus = 0;
            listing = multi(folder(ROOT)).replace("d:", "").replace("xmlns:d", "xmlns");
            check(c.folders().isEmpty(), "default DAV namespace or empty folder rejected");
            String valid = multi(folder(ROOT) + folder(ROOT + "child/"));
            for (String invalid : new String[] {
                    "<secret/>", valid.substring(0, valid.length() - 1), valid.replace("DAV:", "secret"),
                    multi(resource(ROOT, denied) + folder(ROOT + "child/")), multi(resource(ROOT, file)),
                    multi(resource(ROOT, "<d:status>HTTP/1.1 401 secret</d:status>")),
                    "<!DOCTYPE d:multistatus>" + valid,
                    "<!DOCTYPE d:multistatus [<!ENTITY x SYSTEM 'urn:secret'>]>" + valid.replace("child", "&x;"),
                    "<!DOCTYPE d:multistatus [<!ENTITY x 'secret'>]>" + valid.replace("child", "&x;") }) {
                listing = invalid;
                rejects(c::folders, "accepted invalid or denied metadata");
            }
            char[] padding = new char[1024 * 1024];
            Arrays.fill(padding, ' ');
            listing = valid + new String(padding);
            rejects(c::folders, "accepted oversized fixed-length listing");
            chunked = true;
            rejects(c::folders, "accepted oversized chunked listing");
            listing = valid;
            cancelDuringListing(c);
            chunked = false;
        }

        private void cancelDuringListing(NasClient pending) throws Exception {
            holdListing = new CountDownLatch(1);
            AtomicReference<Throwable> result = new AtomicReference<>();
            Thread worker = new Thread(() -> {
                try { pending.folders(); } catch (Throwable problem) { result.set(problem); }
            }, "NasListingTest");
            worker.start();
            try {
                check(holdListing.await(5, TimeUnit.SECONDS), "listing did not reach response body");
                pending.cancel();
                worker.join(3000);
                check(!worker.isAlive() && result.get() instanceof IOException, "listing cancellation failed to interrupt read");
            } finally {
                releaseListing.countDown();
                worker.join(6000);
            }
        }

        private void cancelDuringProbe() throws Exception {
            NasClient pending = client(NAME, pin);
            holdGet = new CountDownLatch(1);
            AtomicReference<Throwable> result = new AtomicReference<>();
            Thread worker = new Thread(() -> {
                try { pending.test(); } catch (Throwable problem) { result.set(problem); }
            }, "NasProbeTest");
            worker.start();
            try {
                check(holdGet.await(5, TimeUnit.SECONDS), "probe did not reach verification");
                pending.cancel();
            } finally {
                release.countDown();
                worker.join(6000);
            }
            check(!worker.isAlive() && result.get() instanceof IOException, "cancelled test reported success or hung");
            check(files.isEmpty(), "cancelled probe leaked staging resource");
        }

        @Override public void handle(HttpExchange exchange) throws IOException {
            try {
                requests.incrementAndGet();
                check("TLSv1.2".equals(((HttpsExchange) exchange).getSSLSession().getProtocol()), "wrong TLS version");
                String auth = exchange.getRequestHeaders().getFirst("Authorization");
                if ("Basic dXNlcjpiYWQ=".equals(auth)) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                check("Basic dXNlcjpzZWNyZXQ=".equals(auth), "bad Basic auth");
                String method = exchange.getRequestMethod();
                String path = exchange.getRequestURI().getRawPath();
                boolean find = method.equals("PROPFIND");
                check(find ? path.equals(listingPath) : path.startsWith(ROOT), "operation outside selected collection");
                String parent = path.substring(0, path.lastIndexOf('/') + 1);
                boolean temporary = path.matches(".*/\\.fitcamx-[a-f0-9-]+\\.part");
                int status;
                byte[] body = null;
                if (find) {
                    check("1".equals(exchange.getRequestHeaders().getFirst("Depth")), "wrong PROPFIND depth");
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    InputStream in = exchange.getRequestBody();
                    for (int b; (b = in.read()) != -1; ) bytes.write(b);
                    String request = bytes.toString("UTF-8");
                    check(request.contains("DAV:") && request.contains("resourcetype"), "missing property request");
                    status = listingStatus;
                    if (status == 307) exchange.getResponseHeaders().add("Location", "https://outside.test/secret");
                    exchange.getResponseHeaders().add("Content-Type", "application/xml; charset=utf-8");
                    body = listing.getBytes(StandardCharsets.UTF_8);
                } else if (method.equals("GET")) {
                    if (holdGet != null) {
                        holdGet.countDown();
                        check(release.await(5, TimeUnit.SECONDS), "cancellation latch timed out");
                    }
                    body = files.get(path);
                    status = body == null ? 404 : 200;
                    if (corrupt && body != null) {
                        body = body.clone();
                        body[0] ^= 1;
                    }
                } else if (method.equals("MKCOL")) {
                    check(!path.equals(ROOT) && path.endsWith("/"), "attempt to create configured root");
                    check(dirs.contains(path.substring(0, path.lastIndexOf('/', path.length() - 2) + 1)), "missing parent");
                    status = readOnly ? 403 : mkcolStatus != 0 ? mkcolStatus : dirs.add(path) ? 201 : 405;
                } else if (method.equals("PUT")) {
                    check(temporary && dirs.contains(parent), "PUT outside staging collection");
                    check("*".equals(exchange.getRequestHeaders().getFirst("If-None-Match")), "unguarded PUT");
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    byte[] buffer = new byte[8192];
                    InputStream in = exchange.getRequestBody();
                    for (int n; (n = in.read(buffer)) != -1; ) bytes.write(buffer, 0, n);
                    if (redirect) {
                        exchange.getResponseHeaders().add("Location", "https://outside.test/secret");
                        status = 307;
                    } else if (readOnly) {
                        status = 403;
                    } else if (refuseCreate) {
                        files.put(path, new byte[] { 1 });
                        status = 412;
                    } else {
                        check(files.put(path, bytes.toByteArray()) == null, "temp name reused");
                        puts++;
                        status = 201;
                    }
                } else if (method.equals("MOVE")) {
                    check(temporary && files.containsKey(path), "MOVE not from staging");
                    check("F".equals(exchange.getRequestHeaders().getFirst("Overwrite")), "MOVE allowed overwrite");
                    check(("https://" + NAME + ":" + port + TARGET).equals(exchange.getRequestHeaders().getFirst("Destination")),
                            "unsafe or incorrectly encoded MOVE destination");
                    if (competitor != null) files.put(TARGET, competitor);
                    if (files.containsKey(TARGET)) {
                        status = 412;
                    } else {
                        files.put(TARGET, files.remove(path));
                        moves++;
                        status = 201;
                    }
                } else {
                    check(method.equals("DELETE") && temporary, "unexpected method or deletion");
                    status = files.remove(path) != null ? 204 : 404;
                }
                exchange.sendResponseHeaders(status, body == null ? -1 : chunked ? 0 : body.length);
                if (find && holdListing != null) {
                    exchange.getResponseBody().write(body, 0, 12);
                    exchange.getResponseBody().flush();
                    holdListing.countDown();
                    check(releaseListing.await(5, TimeUnit.SECONDS), "listing cancellation latch timed out");
                    exchange.getResponseBody().write(body, 12, body.length - 12);
                } else if (body != null) exchange.getResponseBody().write(body);
            } catch (IOException e) {
                // Rejected or cancelled downloads/listings can close while the server is still writing.
                if (!exchange.getRequestMethod().equals("GET") && !exchange.getRequestMethod().equals("PROPFIND")) {
                    failure.compareAndSet(null, e);
                }
            } catch (AssertionError | InterruptedException e) {
                failure.compareAndSet(null, e);
            } finally {
                exchange.close();
            }
        }
    }
}
