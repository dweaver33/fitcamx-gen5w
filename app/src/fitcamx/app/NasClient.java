package fitcamx.app;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** Single-worker WebDAV client. Only cancel() is called from another thread. */
final class NasClient {
    private static final String HEX = "0123456789ABCDEF";
    private static final String INVALID_URL = "Enter an HTTPS URL for an existing NAS shared folder.";
    private static final String PRIVATE_ONLY = "The NAS must have a private LAN IPv4 address.";
    private static final String CONFLICT = "A different recording already exists on the NAS.";
    private static final String TLS_ERROR = "Check the NAS certificate, hostname, fingerprint and clock.";
    private static final String BAD_RESPONSE = "Invalid WebDAV response.";
    private static final String CANCELLED = "NAS transfer cancelled.";
    private static final String SOURCE_ERROR = "The USB recording changed or could not be read.";
    private static final byte[] PROBE = { 'F', 'I', 'T', 'C', 'A', 'M', 'X' };
    private static final byte[] PROPFIND = ("<?xml version=\"1.0\" encoding=\"utf-8\"?>"
            + "<D:propfind xmlns:D=\"DAV:\"><D:prop><D:resourcetype/></D:prop></D:propfind>")
            .getBytes(StandardCharsets.US_ASCII);

    private final String host, authority, root, authorization;
    private final int port;
    private final Network network;
    private final TrustManager[] trust;
    private SSLSocketFactory tls;
    private InetAddress local, remote;
    private volatile Socket active;
    private volatile boolean cancelled;

    static class Network {
        InetAddress[] resolve(String host) throws IOException { return InetAddress.getAllByName(host); }
        Socket socket() throws IOException { return new Socket(Proxy.NO_PROXY); }
    }

    NasClient(String httpsFolderUrl, String user, String password) throws IOException {
        this(httpsFolderUrl, user, password, null);
    }

    NasClient(String httpsFolderUrl, String user, String password, String sha256Pin) throws IOException {
        this(httpsFolderUrl, user, password, sha256Pin, new Network());
    }

    NasClient(String url, String user, String password, String pin, Network network) throws IOException {
        this(url, user, password, pin, network, false);
    }

    static NasClient browse(String httpsUrl, String user, String password, String pin) throws IOException {
        return browse(httpsUrl, user, password, pin, new Network());
    }

    static NasClient browse(String url, String user, String password, String pin, Network network) throws IOException {
        return new NasClient(url, user, password, pin, network, true);
    }

    private NasClient(String url, String user, String password, String pin, Network network, boolean allowRoot)
            throws IOException {
        if (url == null) throw new IOException(INVALID_URL);
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            throw new IOException(INVALID_URL);
        }
        host = uri.getHost();
        port = uri.getPort() == -1 ? 443 : uri.getPort();
        authority = host + (uri.getPort() == -1 ? "" : ":" + port);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || host == null || host.indexOf(':') >= 0
                || host.endsWith(".") || !authority.equals(uri.getRawAuthority()) || port < 1 || port > 65535) {
            throw new IOException(INVALID_URL);
        }
        root = collectionPath(uri);
        if (!allowRoot) requireFolder();
        if (host.matches("[0-9.]+")) {
            if (!host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) throw new IOException(INVALID_URL);
            String[] parts = host.split("\\.");
            byte[] ip = new byte[4];
            for (int i = 0; i < 4; ++i) {
                int n = Integer.parseInt(parts[i]);
                if (n > 255 || !Integer.toString(n).equals(parts[i])) throw new IOException(INVALID_URL);
                ip[i] = (byte) n;
            }
            remote = InetAddress.getByAddress(ip);
            if (!remote.isSiteLocalAddress()) throw new IOException(PRIVATE_ONLY);
        }
        if (user == null || user.trim().isEmpty() || user.indexOf(':') >= 0 || password == null
                || password.isEmpty() || hasControls(user) || hasControls(password)) {
            throw new IOException("Enter a NAS username and password.");
        }
        authorization = basic(user, password);
        this.network = network;
        trust = pin == null || pin.isEmpty() ? null : new TrustManager[] { new LeafPin(pin) };
    }

    // Canonicalize DAV hrefs exactly like a manually entered folder, without resolving dot segments.
    static String collectionPath(URI uri) throws IOException {
        String raw = uri.getRawPath();
        if (uri.getRawQuery() != null || uri.getRawFragment() != null || raw == null
                || raw.toLowerCase(Locale.US).contains("%2f")) throw new IOException(INVALID_URL);
        if (raw.isEmpty() || raw.equals("/")) return "/";
        if (!raw.startsWith("/")) throw new IOException(INVALID_URL);
        String folder = uri.getPath().substring(1);
        if (folder.endsWith("/")) folder = folder.substring(0, folder.length() - 1);
        return "/" + encodePath(folder) + "/";
    }

    private void requireFolder() throws IOException {
        if (root.equals("/")) throw new IOException(INVALID_URL);
    }

    private String url(String path) {
        return "https://" + authority + path;
    }

    String folderUrl() {
        return url(root);
    }

    String parentUrl() {
        if (root.equals("/")) return null;
        return url(root.substring(0, root.lastIndexOf('/', root.length() - 2) + 1));
    }

    private String childPath(String name) throws IOException {
        if (name == null || name.indexOf('/') >= 0) throw new IOException("Enter a single NAS folder name.");
        return root + encodePath(name) + "/";
    }

    String childUrl(String name) throws IOException {
        return url(childPath(name));
    }

    String createFolder(String name) throws IOException {
        String path = childPath(name);
        int status = request("MKCOL", path, null, null);
        check();
        if (status != 201) throw statusError(status);
        return url(path);
    }

    List<String> folders() throws IOException {
        DavListing listing = new DavListing(authority, root);
        int status = request("PROPFIND", root, null, null, listing);
        check();
        if (status != 207) throw statusError(status);
        return listing.folders();
    }

    private SSLSocketFactory socketFactory() throws SSLException {
        if (tls == null) {
            try {
                SSLContext context = SSLContext.getInstance("TLSv1.2");
                context.init(null, trust, null);
                tls = context.getSocketFactory();
            } catch (GeneralSecurityException e) {
                throw new SSLException(TLS_ERROR);
            }
        }
        return tls;
    }

    void bindWifi(InetAddress local) {
        if (!(local instanceof Inet4Address) || local.isAnyLocalAddress()) throw new IllegalArgumentException();
        this.local = local;
    }

    void cancel() {
        cancelled = true;
        Socket socket = active;
        if (socket != null) {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    private void check() throws IOException {
        if (cancelled) throw new IOException(CANCELLED);
    }

    void test() throws IOException {
        check();
        requireFolder();
        // Exercise the actual configured collection, not just OPTIONS on the WebDAV server.
        stage(root, null, new Transfer(null, null));
        check();
    }

    boolean upload(File source, String relativePath, SyncProgress progress) throws IOException {
        check();
        requireFolder();
        String path = root + encodePath(relativePath);
        if (source == null || !source.isFile()) throw new IOException(SOURCE_ERROR);
        Transfer transfer = new Transfer(source, progress);
        int status = request("GET", path, null, transfer);
        if (status == 200) {
            transfer.readSource(null);
            transfer.verify(CONFLICT);
            return false;
        }
        if (status != 404) throw statusError(status);
        for (int slash = path.indexOf('/', root.length()); slash >= 0; slash = path.indexOf('/', slash + 1)) {
            status = request("MKCOL", path.substring(0, slash + 1), null, null);
            if (status != 201 && status != 405) throw statusError(status); // Already a collection.
        }
        return stage(path.substring(0, path.lastIndexOf('/') + 1), path, transfer);
    }

    private boolean stage(String directory, String destination, Transfer transfer) throws IOException {
        String temp = directory + ".fitcamx-" + UUID.randomUUID() + ".part";
        try {
            int status = request("PUT", temp, null, transfer);
            if (status != 201) throw statusError(status);
            status = request("GET", temp, null, transfer);
            if (status != 200) throw statusError(status);
            transfer.verify("NAS copy failed verification.");
            if (destination == null) {
                transfer.pending = false;
                remove(temp);
                return true;
            }
            status = request("MOVE", temp, destination, null);
            if (status == 201) {
                transfer.pending = false;
                return true;
            }
            if (status != 412) throw statusError(status);
            // A concurrent uploader won. It counts as a duplicate only after another full comparison.
            status = request("GET", destination, null, transfer);
            if (status != 200) throw statusError(status);
            transfer.verify(CONFLICT);
            return false;
        } finally {
            if (transfer.pending) {
                try { remove(temp); } catch (IOException ignored) {} // Never delete the destination.
            }
        }
    }

    private void remove(String path) throws IOException {
        int status = request("DELETE", path, null, null);
        if (status != 204 && status != 200) throw statusError(status);
    }

    private static IOException statusError(int code) {
        if (code == 401 || code == 403) return new IOException("Check NAS credentials and shared folder permissions.");
        if (code == 404 || code == 409) return new IOException("Check that the NAS shared folder exists.");
        if (code == 507) return new IOException("Not enough space on the NAS.");
        if (code >= 300 && code < 400) return new IOException("NAS redirects are not allowed.");
        return new IOException("WebDAV request failed (HTTP " + code + ").");
    }

    // HttpURLConnection on KitKat cannot issue MKCOL/MOVE or pin DNS to the checked address.
    // One request per direct socket: no redirect, proxy, global authenticator or connection reuse.
    private int request(String method, String path, String destination, Transfer transfer) throws IOException {
        return request(method, path, destination, transfer, null);
    }

    private int request(String method, String path, String destination, Transfer transfer, DavListing listing)
            throws IOException {
        boolean cleanup = method.equals("DELETE");
        boolean put = method.equals("PUT");
        if (!cleanup) check();
        if (remote == null) {
            try {
                for (InetAddress address : network.resolve(host)) {
                    if (address instanceof Inet4Address && address.isSiteLocalAddress()) {
                        remote = address;
                        break;
                    }
                }
            } catch (IOException e) {
                throw new IOException("Cannot resolve the NAS hostname.");
            }
            if (remote == null) throw new IOException(PRIVATE_ONLY);
        }
        int timeout = cleanup ? 4000 : 15000;
        try (Socket raw = network.socket()) {
            active = raw;
            if (!cleanup) check();
            if (local != null) raw.bind(new InetSocketAddress(local, 0));
            raw.connect(new InetSocketAddress(remote, port), Math.min(timeout, 8000));
            raw.setSoTimeout(timeout);
            try (SSLSocket socket = (SSLSocket) socketFactory().createSocket(raw, host, port, true)) {
                socket.setSoTimeout(timeout);
                socket.setEnabledProtocols(new String[] { "TLSv1.2" });
                socket.startHandshake();
                X509Certificate cert = (X509Certificate) socket.getSession().getPeerCertificates()[0];
                cert.checkValidity();
                if (!matchesHost(cert)) throw new SSLException(TLS_ERROR);
                if (!cleanup) check();
                String headers = method + " " + path + " HTTP/1.1\r\nHost: " + authority
                        + "\r\nAuthorization: Basic " + authorization
                        + "\r\nConnection: close\r\nAccept-Encoding: identity\r\nCache-Control: no-cache\r\n"
                        + (put ? "If-None-Match: *\r\nContent-Type: application/octet-stream\r\n" : "")
                        + (listing == null ? "" : "Depth: 1\r\nContent-Type: application/xml; charset=utf-8\r\n")
                        + (destination == null ? "" : "Destination: " + url(destination) + "\r\nOverwrite: F\r\n")
                        + "Content-Length: " + (put ? transfer.size : listing != null ? PROPFIND.length : 0) + "\r\n\r\n";
                OutputStream out = socket.getOutputStream();
                out.write(headers.getBytes(StandardCharsets.US_ASCII));
                if (listing != null) out.write(PROPFIND);
                if (put) {
                    transfer.pending = true;
                    transfer.readSource(out);
                }
                out.flush();
                InputStream in = new BufferedInputStream(socket.getInputStream(), 16384);
                Response response = new Response(in);
                if (put && response.status != 201) transfer.pending = false; // In particular, a failed precondition.
                if (method.equals("GET") && response.status == 200) {
                    transfer.readRemote(in, response, transfer.pending && transfer.remoteDigest == null);
                } else if (listing != null && response.status == 207) {
                    listing.parse(new ListingBody(in, response));
                }
                return response.status;
            }
        } catch (CertificateException e) {
            throw new IOException(TLS_ERROR);
        } catch (SSLException e) {
            throw new IOException(cancelled && !cleanup ? CANCELLED : TLS_ERROR);
        } catch (IOException e) {
            if (cancelled && !cleanup) throw new IOException(CANCELLED);
            if (e instanceof TransferError) throw e;
            throw new IOException("NAS connection or transfer interrupted.");
        } finally {
            active = null;
        }
    }

    // Stream only the framed XML bytes to SAX. Bound even a close-delimited or chunked reply.
    private final class ListingBody extends InputStream {
        private final InputStream in;
        private final Response response;
        private final byte[] one = new byte[1];
        private int budget = 1024 * 1024;
        private int chunks;
        private long remaining;
        private boolean eof;

        ListingBody(InputStream in, Response response) {
            this.in = in;
            this.response = response;
            remaining = response.chunked ? 0 : response.length;
        }

        @Override public int read() throws IOException {
            return read(one, 0, 1) == -1 ? -1 : one[0] & 255;
        }

        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            if (length == 0) return 0;
            if (eof) return -1;
            check();
            if (response.chunked && remaining == 0) {
                if (chunks != 0 && (in.read() != '\r' || in.read() != '\n')) throw new TransferError(BAD_RESPONSE);
                if (++chunks > 8192) throw new TransferError(BAD_RESPONSE);
                remaining = response.chunkSize(in);
            }
            if (remaining == 0) {
                eof = true;
                return -1;
            }
            if (remaining > budget) throw new TransferError(BAD_RESPONSE);
            int count = in.read(bytes, offset, (int) Math.min(length, remaining < 0 ? budget + 1 : remaining));
            if (count == -1) {
                if (remaining > 0) throw new TransferError(BAD_RESPONSE);
                eof = true;
                return -1;
            }
            if (count > budget) throw new TransferError(BAD_RESPONSE);
            budget -= count;
            if (remaining > 0) remaining -= count;
            return count;
        }
    }

    private final class Transfer {
        final File source;
        final SyncProgress progress;
        final long size, modified;
        final byte[] buffer;
        long done;
        boolean pending;
        byte[] localDigest, remoteDigest;

        Transfer(File source, SyncProgress progress) throws IOException {
            this.source = source;
            this.progress = progress;
            size = source == null ? PROBE.length : source.length();
            modified = source == null ? 0 : source.lastModified();
            buffer = new byte[source == null ? PROBE.length : 65536];
            advance(0);
        }

        void advance(int count) throws IOException {
            done += count;
            if (progress != null) progress.update(Math.min(done, size * 2), size * 2);
            check();
        }

        void readSource(OutputStream out) throws IOException {
            MessageDigest hash = sha256();
            try (InputStream in = source == null ? new ByteArrayInputStream(PROBE) : new FileInputStream(source)) {
                long remaining = size;
                while (remaining > 0) {
                    check();
                    int n = in.read(buffer, 0, (int) Math.min(remaining, buffer.length));
                    if (n < 0) throw new TransferError(SOURCE_ERROR);
                    hash.update(buffer, 0, n);
                    if (out != null) out.write(buffer, 0, n);
                    remaining -= n;
                    advance(n);
                }
                if (in.read() != -1) throw new TransferError(SOURCE_ERROR);
            } catch (IOException e) {
                if (out == null) throw new TransferError(cancelled ? CANCELLED : SOURCE_ERROR);
                throw e;
            }
            localDigest = hash.digest();
        }

        void readRemote(InputStream in, Response response, boolean staging) throws IOException {
            MessageDigest hash = sha256();
            String mismatch = staging ? "NAS copy failed verification." : CONFLICT;
            long remaining = size;
            do {
                long count = response.chunked ? response.chunkSize(in) : response.length;
                if (count < 0) count = size; // Close-delimited response; check for extra bytes below.
                if (count > remaining || (!response.chunked && count != remaining)) throw new TransferError(mismatch);
                if (count == 0) break;
                while (count > 0) {
                    int n = in.read(buffer, 0, (int) Math.min(count, buffer.length));
                    if (n < 0) throw new TransferError(BAD_RESPONSE);
                    hash.update(buffer, 0, n);
                    count -= n;
                    remaining -= n;
                    advance(n);
                }
                if (response.chunked && (in.read() != '\r' || in.read() != '\n')) throw new TransferError(BAD_RESPONSE);
            } while (response.chunked);
            if (remaining != 0 || (!response.chunked && response.length < 0 && in.read() != -1)) {
                throw new TransferError(mismatch);
            }
            remoteDigest = hash.digest();
        }

        void verify(String mismatch) throws IOException {
            check();
            if (source != null && (!source.isFile() || source.length() != size || source.lastModified() != modified)) {
                throw new IOException(SOURCE_ERROR);
            }
            if (!MessageDigest.isEqual(localDigest, remoteDigest)) throw new IOException(mismatch);
        }
    }

    static final class TransferError extends IOException {
        TransferError(String message) { super(message); }
    }

    /** Bounded HTTP/1.1 response framing. No server-provided text escapes into diagnostics. */
    private static final class Response {
        final int status;
        long length = -1;
        boolean chunked;

        Response(InputStream in) throws IOException {
            String first = line(in);
            if (!first.matches("HTTP/1\\.[01] [1-5][0-9]{2}( .*)?")) throw new TransferError(BAD_RESPONSE);
            status = Integer.parseInt(first.substring(9, 12));
            for (int total = 0; ; ) {
                String header = line(in);
                if (header.isEmpty()) break;
                total += header.length();
                int colon = header.indexOf(':');
                if (total > 32768 || colon < 1) throw new TransferError(BAD_RESPONSE);
                String key = header.substring(0, colon);
                String value = header.substring(colon + 1).trim();
                if (key.equalsIgnoreCase("Content-Length")) {
                    if (length != -1 || chunked) throw new TransferError(BAD_RESPONSE);
                    length = number(value, 10);
                } else if (key.equalsIgnoreCase("Transfer-Encoding")) {
                    if (length != -1 || chunked || !value.equalsIgnoreCase("chunked")) throw new TransferError(BAD_RESPONSE);
                    chunked = true;
                } else if (key.equalsIgnoreCase("Content-Encoding") && !value.equalsIgnoreCase("identity")) {
                    throw new TransferError(BAD_RESPONSE);
                }
            }
        }

        long chunkSize(InputStream in) throws IOException {
            String chunk = line(in);
            int ext = chunk.indexOf(';');
            long size = number(ext < 0 ? chunk : chunk.substring(0, ext), 16);
            if (size == 0) {
                for (int total = 0; ; ) {
                    String trailer = line(in);
                    if (trailer.isEmpty()) break;
                    total += trailer.length();
                    if (total > 32768) throw new TransferError(BAD_RESPONSE);
                }
            }
            return size;
        }

        private static long number(String text, int radix) throws IOException {
            if (text.isEmpty()) throw new TransferError(BAD_RESPONSE);
            long result = 0;
            for (int i = 0; i < text.length(); i++) {
                int n = Character.digit(text.charAt(i), radix);
                if (n == -1 || result > (Long.MAX_VALUE - n) / radix) throw new TransferError(BAD_RESPONSE);
                result = result * radix + n;
            }
            return result;
        }

        private static String line(InputStream in) throws IOException {
            StringBuilder line = new StringBuilder();
            while (line.length() < 8192) {
                int b = in.read();
                if (b == '\r' && in.read() == '\n') return line.toString();
                if (b < 0 || b == '\r' || b == '\n') break;
                line.append((char) b);
            }
            throw new TransferError(BAD_RESPONSE);
        }
    }

    // KitKat lacks SSLParameters.setEndpointIdentificationAlgorithm. Require SANs, not a CN fallback.
    private boolean matchesHost(X509Certificate cert) throws CertificateException {
        Collection<List<?>> names = cert.getSubjectAlternativeNames();
        if (names == null) return false;
        boolean ip = host.equals(remote.getHostAddress());
        for (List<?> name : names) {
            if (!Integer.valueOf(ip ? 7 : 2).equals(name.get(0))) continue;
            String value = (String) name.get(1);
            if (host.equalsIgnoreCase(value)) return true;
            if (!ip && value.startsWith("*.") && value.indexOf('.', 2) > 2 && host.indexOf('.') > 0
                    && host.substring(host.indexOf('.')).equalsIgnoreCase(value.substring(1))) return true;
        }
        return false;
    }

    private static final class LeafPin implements X509TrustManager {
        private final byte[] pin = new byte[32];

        LeafPin(String text) throws IOException {
            if (!text.matches("(?i)([0-9a-f]{64}|([0-9a-f]{2}:){31}[0-9a-f]{2})")) {
                throw new IOException("Enter the certificate's SHA-256 fingerprint.");
            }
            text = text.replace(":", "");
            for (int i = 0; i < pin.length; i++) pin[i] = (byte) Integer.parseInt(text.substring(2 * i, 2 * i + 2), 16);
        }

        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            if (chain == null || chain.length == 0 || !MessageDigest.isEqual(pin, sha256().digest(chain[0].getEncoded()))) {
                throw new CertificateException();
            }
            chain[0].checkValidity();
            List<String> usage = chain[0].getExtendedKeyUsage();
            if (usage != null && !usage.contains("1.3.6.1.5.5.7.3.1") && !usage.contains("2.5.29.37.0")) {
                throw new CertificateException();
            }
        }

        public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            throw new CertificateException();
        }

        public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (GeneralSecurityException e) { throw new AssertionError(e); }
    }

    private static boolean hasControls(String value) {
        for (int i = 0; i < value.length(); i++) if (Character.isISOControl(value.charAt(i))) return true;
        return false;
    }

    private static String encodePath(String path) throws IOException {
        if (path == null || path.isEmpty() || path.startsWith("/") || path.endsWith("/") || path.contains("//")
                || path.indexOf('\\') >= 0 || path.indexOf('%') >= 0 || path.indexOf(':') >= 0
                || path.indexOf('\ufffd') >= 0 || hasControls(path) || !StandardCharsets.UTF_8.newEncoder().canEncode(path)) {
            throw new IOException("Invalid NAS folder or recording path.");
        }
        for (String part : path.split("/")) {
            if (part.equals(".") || part.equals("..") || !part.equals(part.trim())) {
                throw new IOException("Invalid NAS path segment.");
            }
        }
        StringBuilder result = new StringBuilder(path.length());
        for (byte b : path.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 255;
            if (c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || "-._~/".indexOf(c) >= 0) {
                result.append((char) c);
            } else {
                result.append('%').append(HEX.charAt(c >> 4)).append(HEX.charAt(c & 15));
            }
        }
        return result.toString();
    }

    // RFC 4648 without line wrapping. java.util.Base64 is not available on API 19.
    private static String basic(String user, String password) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        byte[] bytes = (user + ":" + password).getBytes(StandardCharsets.UTF_8);
        StringBuilder result = new StringBuilder((bytes.length + 2) / 3 * 4);
        for (int i = 0; i < bytes.length; i += 3) {
            int a = bytes[i] & 255;
            int b = i + 1 < bytes.length ? bytes[i + 1] & 255 : 0;
            int c = i + 2 < bytes.length ? bytes[i + 2] & 255 : 0;
            result.append(alphabet.charAt(a >> 2)).append(alphabet.charAt((a & 3) << 4 | b >> 4));
            result.append(i + 1 < bytes.length ? alphabet.charAt((b & 15) << 2 | c >> 6) : '=');
            result.append(i + 2 < bytes.length ? alphabet.charAt(c & 63) : '=');
        }
        return result.toString();
    }
}
