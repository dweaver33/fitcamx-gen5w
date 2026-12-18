package fitcamx.app;

import com.sun.net.httpserver.HttpServer;
import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import fitcamx.app.SyncBatch.Mode;
import fitcamx.app.SyncSelection.Preset;

public class SyncBatchTests {
    private static void require(boolean condition, String name) {
        if (!condition) throw new AssertionError(name);
    }

    private static final class Session implements SyncBatch.Session {
        final List<String> events = new CopyOnWriteArrayList<String>();
        boolean parked = true;
        boolean stopAfterUpload;
        boolean unavailable;
        int uploaded;
        public void check() throws IOException {
            if (!parked) throw new IOException("not parked");
        }
        public void progress(String phase, long done, long total) {
            if (done > 0 && done == total && phase.startsWith("Saving")) events.add("download");
        }
        public void connectHome() throws IOException {
            events.add("home");
            if (unavailable) throw new IOException("offline");
        }
        public boolean upload(File source, String path, SyncProgress progress) throws IOException {
            byte[] bytes = Files.readAllBytes(source.toPath());
            require(Arrays.equals(bytes, new byte[]{0,1,2,3}), "Incorrect staged data");
            events.add(path.contains("Emergency/Rear/") ? "rear" : "front");
            progress.update(bytes.length, bytes.length);
            if (stopAfterUpload) parked = false;
            uploaded++;
            return !stopAfterUpload;
        }
    }

    public static void run() throws Exception {
        File root = Files.createTempDirectory("fitcamx-batch-").toFile().getCanonicalFile();
        File folder = Files.createDirectory(root.toPath().resolve("DashcamFootage")).toFile();
        HttpServer camera = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        UsbDownloader usb = new UsbDownloader();
        Session session = new Session();
        List<String> requests = new CopyOnWriteArrayList<String>();
        camera.createContext("/", exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
            exchange.sendResponseHeaders(200, 4);
            exchange.getResponseBody().write(new byte[]{0,1,2,3});
            exchange.close();
        });
        camera.start();
        try {
            String target = "https://nas.home:5006/Dashcam/Palisade/";
            SyncStore store = new SyncStore(folder, target);
            ClipItem front = new ClipItem("CARDV/MOVIE/0001F.MP4", 4, "2026/11/29 07:01", 0);
            ClipItem rear = new ClipItem("CARDV/RO/0001R.MP4", 4, "2026/11/29 07:00", 1);
            ClipItem other = new ClipItem("CARDV/MOVIE/0002F.MP4", 4, "2026/11/29 07:02", 0);
            List<ClipItem> source = Arrays.asList(front, rear, other);
            SyncSelection pick = new SyncSelection(store.camera(source, false), Arrays.asList(front, other));
            require(pick.selected().equals(Arrays.asList(front, other)) && pick.bytes() == 8, "New preset");
            pick.select(Preset.NONE);
            require(pick.count() == 0 && pick.bytes() == 0, "None preset");
            pick.select(Preset.FRONT);
            require(pick.selected().equals(Arrays.asList(front, other)), "Front preset");
            pick.select(Preset.REAR);
            require(pick.selected().equals(Collections.singletonList(rear)), "Rear preset");
            pick.select(Preset.EMERGENCY);
            require(pick.selected().equals(Collections.singletonList(rear)), "Emergency preset");
            pick.select(Preset.ALL);
            pick.toggle(other);
            require(pick.selected().equals(Arrays.asList(rear, front)) && pick.bytes() == 8, "Tap and emergency order");
            int port = camera.getAddress().getPort();
            SyncBatch batch = new SyncBatch(store, session, usb, "127.0.0.1", port, false);
            session.parked = false;
            try {
                batch.run(Mode.DOWNLOAD, pick.selected(), false);
                throw new AssertionError("Started without Park");
            } catch (IOException expected) { require(requests.isEmpty(), "Camera touched outside Park"); }
            session.parked = true;
            batch.run(Mode.DOWNLOAD, Collections.singletonList(rear), true);
            require(session.events.equals(Arrays.asList("download")) && store.staged(rear).isFile(), "USB-only handoff or deletion");
            session.unavailable = true;
            try {
                batch.run(Mode.SYNC, pick.selected(), true);
                throw new AssertionError("Unreachable Wi-Fi reported success");
            } catch (IOException expected) {
                require(session.events.equals(Arrays.asList("download", "download", "home")), "Radio handed off before staging");
            }
            require(requests.equals(Arrays.asList("GET /" + rear.name, "GET /" + front.name)), "Duplicate, unselected or destructive camera request");
            SyncStore resumed = new SyncStore(folder, target);
            require(resumed.pending().size() == 2 && !resumed.sent(front), "Offline retry lost recordings");
            session.unavailable = false;
            session.stopAfterUpload = true;
            SyncBatch retry = new SyncBatch(resumed, session, usb, "", 0, false);
            try {
                retry.run(Mode.UPLOAD, resumed.pending(), true);
                throw new AssertionError("Continued after leaving Park");
            } catch (IOException expected) {
                require(session.uploaded == 1 && resumed.pending().size() == 2 && resumed.staged(rear).isFile(), "Cancelled upload discarded staging");
            }
            session.events.clear();
            session.parked = true;
            session.stopAfterUpload = false;
            List<ClipItem> pending = resumed.pending();
            SyncSelection usbPick = new SyncSelection(pending, pending);
            usbPick.select(Preset.FRONT);
            retry.run(Mode.UPLOAD, usbPick.selected(), true);
            require(session.events.equals(Arrays.asList("home", "front")) && requests.size() == 2, "USB retry touched camera or wrong channel");
            require(resumed.staged(front) == null && resumed.staged(rear).isFile() && resumed.sent(front), "Wrong USB copy removed");
            session.events.clear();
            batch = new SyncBatch(resumed, session, usb, "127.0.0.1", port, false);
            batch.run(Mode.SYNC, Arrays.asList(rear, other), false);
            require(session.events.equals(Arrays.asList("download", "home", "rear", "front"))
                    && requests.size() == 3 && resumed.pending().isEmpty(), "Combined sync did not resume emergency-first");
            System.out.println("  [PASS] Individual selection, presets, offline staging, Park loss and USB-only recovery");
        } finally {
            camera.stop(0);
            usb.shutdown();
            delete(root);
        }
    }

    private static void delete(File file) throws IOException {
        File[] entries = file.listFiles();
        if (entries != null) for (File item : entries) delete(item);
        Files.delete(file.toPath());
    }
}
