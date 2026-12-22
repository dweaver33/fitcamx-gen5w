package fitcamx.app;

import android.os.Handler;
import android.os.SystemClock;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Owns the camera and radio from Start through restoration, even if the Activity stops. */
final class SyncTask implements SyncBatch.Session {
    interface Listener {
        void progress(String phase, long done, long total);
        void finished(boolean success, String message);
    }

    private final Handler main = new Handler();
    private final ScheduledExecutorService guard = Executors.newSingleThreadScheduledExecutor();
    private final MainActivity activity;
    private final Listener listener;
    private final WifiBridge wifi;
    private final UsbDownloader usb;
    private final NasClient nas;
    private StorageSession setup;
    private InetAddress local;
    private final String home;
    private final String cameraSsid;
    private final CameraClient camera;
    private volatile String stopped;
    private volatile boolean released;
    private volatile boolean joined;
    private long lastProgress;
    private String lastPhase;

    SyncTask(MainActivity activity, Listener listener, WifiBridge wifi, UsbDownloader usb,
             CameraClient camera, String cameraSsid, NasClient nas, String home) {
        this.activity = activity;
        this.listener = listener;
        this.wifi = wifi;
        this.usb = usb;
        this.camera = camera;
        this.cameraSsid = cameraSsid;
        this.nas = nas;
        this.home = home;
    }

    void startSetup(StorageSession session) {
        setup = session;
        start(SyncBatch.Mode.SETUP, null, null, false);
    }

    void start(SyncBatch.Mode mode, SyncStore store, List<ClipItem> selected, boolean clean) {
        new Thread(() -> {
            boolean success = false;
            String message = "Sync interrupted.";
            try {
                if (!HmgapidClient.inPark()) throw new IOException("Put the vehicle in Park. Sync requires HMG-API with gear access.");
                guard.scheduleWithFixedDelay(this::monitor, 1, 1, TimeUnit.SECONDS);
                checkConnection();
                check();
                if (mode == SyncBatch.Mode.SETUP) {
                    connectHome();
                    message = setup.run(local);
                } else {
                    SyncBatch batch = new SyncBatch(store, this, usb, camera.getCameraIp(), camera.getHttpPort(),
                            camera.getSocType() == CameraClient.SocType.JIELI);
                    message = batch.run(mode, selected, clean);
                }
                success = true;
            } catch (IOException e) {
                message = e.getMessage() == null ? "Check the USB drive and NAS connection." : e.getMessage();
            } catch (InterruptedException e) {
                message = "Sync interrupted.";
            } catch (SecurityException e) {
                message = "Access denied. Check USB and Wi-Fi permissions.";
            } finally {
                guard.shutdownNow();
                final String result = message;
                final boolean ok = success;
                main.post(() -> release(() -> {
                    wifi.restoreAfterSync();
                    listener.finished(ok && stopped == null, stopped == null ? result : stopped);
                }));
            }
        }, "FitcamxSync").start();
    }

    private void monitor() {
        if (stopped == null) {
            if (!HmgapidClient.inPark()) stopped = "Park could not be confirmed. Sync stopped.";
            else checkConnection();
        }
        if (stopped != null && !guard.isShutdown()) {
            if (usb.isDownloading()) usb.cancelDownload();
            if (nas != null) nas.cancel();
            if (setup != null) setup.cancelIO();
        }
    }

    // Query Android once per guard tick, not for every block read from USB.
    private void checkConnection() {
        try {
            if (!released && cameraSsid != null && !wifi.connectedTo(cameraSsid) && !released) {
                stopped = "Camera connection changed. Reconnect the camera and try again.";
            }
            if (joined && !wifi.connectedTo(home)) stopped = "Home Wi-Fi disconnected. USB copies kept.";
        } catch (SecurityException e) {
            stopped = "Cannot verify Wi-Fi. Check permissions.";
        }
    }

    void cancel() {
        stopped = "Sync cancelled.";
        if (setup != null) setup.stop();
    }

    @Override public void check() throws IOException {
        if (stopped != null) throw new IOException(stopped);
    }

    @Override public void progress(String phase, long done, long total) {
        long now = SystemClock.elapsedRealtime();
        if (done < total && phase.equals(lastPhase) && now - lastProgress < 200) return;
        lastProgress = now;
        lastPhase = phase;
        main.post(() -> { if (stopped == null) listener.progress(phase, done, total); });
    }

    // CameraClient guarantees a main-thread callback, including its bounded timeout.
    private void release(Runnable after) {
        if (!released && activity.syncCameraSsid() != null) {
            listener.progress("Requesting camera recording resume…", 0, 0);
            camera.ensureRecordingBeforeTeardown(after, 5700L);
        } else {
            after.run();
        }
    }

    @Override public void connectHome() throws IOException, InterruptedException {
        CountDownLatch ready = new CountDownLatch(1);
        main.post(() -> release(() -> {
            released = true;
            try {
                if (stopped == null) wifi.prepareForHome(home);
            } catch (SecurityException denied) {
                stopped = "Cannot switch Wi-Fi. Check the app's Wi-Fi permissions.";
            } finally {
                ready.countDown();
            }
        }));
        ready.await();
        if (stopped != null) throw new IOException(stopped);
        progress("Joining saved home Wi-Fi…", 0, 0);
        try {
            local = wifi.joinHome(home, () -> stopped != null);
        } catch (IOException e) {
            DebugLogger.log("HOME_WIFI", e.getMessage());
            throw e;
        }
        DebugLogger.log("HOME_WIFI", "Home Wi-Fi connected, IPv4 ready");
        if (nas != null) nas.bindWifi(local);
        joined = true;
        checkConnection();
        check();
    }

    @Override public boolean upload(File file, String path, SyncProgress progress) throws IOException {
        return nas.upload(file, path, progress);
    }
}
