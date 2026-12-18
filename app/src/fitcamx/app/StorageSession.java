package fitcamx.app;

import android.content.Context;
import android.os.Handler;

import java.io.IOException;
import java.net.InetAddress;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** A single foreground setup conversation. Only the SyncTask worker does network I/O. */
final class StorageSession {
    interface Action { void run() throws IOException, InterruptedException; }
    interface Failure { void show(String message); }

    private final Handler main = new Handler();
    private final ArrayBlockingQueue<Action> actions = new ArrayBlockingQueue<Action>(1);
    private volatile StorageDiscovery discovery;
    private volatile NasClient client;
    private volatile boolean stopped;
    private InetAddress local;
    private String saved;

    String run(InetAddress local) throws InterruptedException, IOException {
        this.local = local;
        try {
            while (!stopped && saved == null) {
                Action action = actions.poll(5, TimeUnit.MINUTES);
                if (action == null) throw new IOException("Network storage setup timed out. No destination saved.");
                if (!stopped) action.run();
            }
            if (stopped) throw new IOException("Storage setup cancelled.");
            return saved;
        } finally {
            stopped = true;
            client = null;
        }
    }

    // The UI replaces its controls with a busy screen while this action is outstanding.
    void submit(Action action, Failure failure) {
        if (stopped) return;
        actions.add(() -> {
            try {
                action.run();
            } catch (IOException e) {
                display(() -> failure.show(e.getMessage()));
            }
        });
    }

    void display(Runnable render) {
        main.post(() -> { if (!stopped) render.run(); });
    }

    List<StorageDiscovery.Server> discover(Context context) throws IOException, InterruptedException {
        StorageDiscovery search = new StorageDiscovery(context);
        discovery = search;
        try {
            if (stopped) throw new InterruptedException();
            return search.find(local);
        } finally {
            discovery = null;
        }
    }

    NasClient open(String url, String user, String password, String pin) throws IOException, InterruptedException {
        NasClient next = NasClient.browse(url, user, password, pin);
        next.bindWifi(local);
        client = next;
        if (stopped) throw new InterruptedException();
        return next;
    }

    void verify(NasClient nas) throws IOException {
        nas.test();
        saved = "Destination saved. The NAS accepted and returned the test file.";
    }

    // Wake an idle worker immediately. The guard closes active sockets off the UI thread.
    void stop() {
        stopped = true;
        actions.offer(() -> { throw new InterruptedException(); });
    }

    void cancelIO() {
        stop();
        NasClient active = client;
        if (active != null) active.cancel();
        StorageDiscovery search = discovery;
        if (search != null) search.cancel();
    }
}
