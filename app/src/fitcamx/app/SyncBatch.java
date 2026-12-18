package fitcamx.app;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CountDownLatch;

/** Serial worker: finish the entire camera leg before yielding the radio to the NAS. */
final class SyncBatch {
    enum Mode {
        SYNC("Sync to NAS"), DOWNLOAD("Download to USB"), UPLOAD("Upload USB to NAS"), SETUP("Network storage");
        final String label;
        Mode(String label) { this.label = label; }
    }

    interface Session {
        void check() throws IOException;
        void progress(String phase, long done, long total);
        void connectHome() throws IOException, InterruptedException;
        boolean upload(File file, String path, SyncProgress progress) throws IOException;
    }

    private final SyncStore store;
    private final Session session;
    private final UsbDownloader downloader;
    private final String camera;
    private final int port;
    private final boolean jieLi;

    SyncBatch(SyncStore store, Session session, UsbDownloader downloader, String camera, int port, boolean jieLi) {
        this.store = store;
        this.session = session;
        this.downloader = downloader;
        this.camera = camera;
        this.port = port;
        this.jieLi = jieLi;
    }

    String run(Mode mode, List<ClipItem> selected, boolean clean) throws IOException, InterruptedException {
        if (selected.isEmpty()) throw new IOException("Select at least one recording.");
        session.check();
        int copied = 0, uploaded = 0;
        if (mode != Mode.UPLOAD) {
            store.preflight(selected);
            for (int i = 0; i < selected.size(); i++) {
                session.check();
                ClipItem clip = selected.get(i);
                if (store.staged(clip) != null) continue;
                String step = (i + 1) + " / " + selected.size() + "   " + clip.filename;
                session.progress("Saving to USB   " + step, 0, clip.sizeBytes);
                File file = download(clip, step);
                store.commit(clip, file, progress("Checking USB   " + step));
                copied++;
            }
            if (mode == Mode.DOWNLOAD) return copied + " saved to USB, " + (selected.size() - copied) + " already on USB.";
        }
        session.check();
        session.connectHome();
        for (int i = 0; i < selected.size(); i++) {
            session.check();
            ClipItem clip = selected.get(i);
            File file = store.staged(clip);
            if (file == null) throw new IOException("Recording missing. Reinsert the original USB drive.");
            String step = "Sending and verifying   " + (i + 1) + " / " + selected.size() + "   " + clip.filename;
            session.progress(step, 0, clip.sizeBytes);
            if (session.upload(file, store.remotePath(clip), progress(step))) uploaded++;
            session.check();
            store.sent(clip, file, clean);
        }
        return selected.size() + " verified on NAS: " + uploaded + " uploaded, " + (selected.size() - uploaded) + " already there.";
    }

    private SyncProgress progress(final String step) {
        return (done, total) -> {
            session.check();
            session.progress(step, done, total);
        };
    }

    // UsbDownloader delivers on the main thread. Only the serial worker waits here.
    private File download(ClipItem clip, final String step) throws IOException, InterruptedException {
        class Transfer implements UsbDownloader.DownloadCallback {
            final CountDownLatch finished = new CountDownLatch(1);
            File file;
            Exception failure;
            public void onComplete(File dest) { file = dest; finished.countDown(); }
            public void onError(Exception e) { failure = e; finished.countDown(); }
            public void onProgress(int percent, double rate, long done, long total) {
                session.progress("Saving to USB   " + step, done, total);
            }
        }
        Transfer t = new Transfer();
        File folder = store.destination(clip);
        session.check();
        downloader.downloadClipToFolder(clip, camera, jieLi, port, folder, t);
        try {
            t.finished.await();
        } catch (InterruptedException e) {
            downloader.cancelDownload();
            throw e;
        }
        if (t.failure != null) throw new IOException("USB download failed: " + clip.filename, t.failure);
        return t.file;
    }
}
