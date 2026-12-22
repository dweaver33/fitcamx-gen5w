package fitcamx.app;

import android.app.Dialog;
import android.content.Context;
import android.os.Handler;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckedTextView;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import fitcamx.app.StorageProfiles.Destination;
import fitcamx.app.SyncBatch.Mode;
import fitcamx.app.SyncSelection.Preset;

/** One foreground dialog. Only a final, explicit Start or Test can hand off the radio. */
final class SyncDialog implements SyncTask.Listener {
    private static final int FILL = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private final Handler main = new Handler();
    final MainActivity host;
    final ThemeManager.Palette palette;
    private final WifiBridge wifi;
    private final CameraClient camera;
    private final UsbDownloader usb;
    private final Dialog dialog;
    final LinearLayout root;
    private StorageProfiles profiles;
    private StoragePicker setup;
    private SyncTask task;
    private int page;
    private TextView status;
    private ProgressBar meter;
    private Button cancel;
    private Mode mode;

    SyncDialog(MainActivity host, ThemeManager.Palette palette, WifiBridge wifi, CameraClient camera, UsbDownloader usb) {
        this.host = host;
        this.palette = palette;
        this.wifi = wifi;
        this.camera = camera;
        this.usb = usb;
        dialog = new Dialog(host) {
            @Override public void onBackPressed() { back(); }
        };
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(false);
        Window window = dialog.getWindow();
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        root = column();
        int pad = dp(14);
        root.setPadding(pad, dp(8), pad, dp(8));
        root.setBackgroundColor(palette.surface);
        dialog.setContentView(root);
    }

    private Runnable backAction;
    private void back() { backAction.run(); }

    void open() {
        dialog.show();
        dialog.getWindow().setLayout(FILL, FILL);
        if (profiles != null) { menu(); return; }
        screen(host.getString(R.string.nas_usb_sync), this::dismiss);
        final int current = page;
        new Thread(() -> {
            StorageProfiles loaded = new StorageProfiles(host.getSharedPreferences("manual_sync", Context.MODE_PRIVATE));
            main.post(() -> {
                if (page != current) return;
                profiles = loaded;
                menu();
            });
        }, "FitcamxSyncSettings").start();
    }

    boolean showing() { return dialog.isShowing(); }
    boolean running() { return task != null; }

    void background() {
        if (profiles != null) profiles.lock();
        if (running()) stop();
        dismiss();
    }

    private void dismiss() {
        page++;
        backAction = null;
        root.removeAllViews();
        dialog.dismiss();
    }

    void menu() {
        screen(host.getString(R.string.nas_usb_sync), this::dismiss);
        TextView intro = text("Stay in Park, keep the camera powered and leave this screen open. Playback can pause recording.\n"
                + "Use a writable USB drive. Originals stay on the camera. Wi-Fi returns to its previous mode after the transfer.", 16);
        intro.setGravity(Gravity.CENTER);
        root.addView(intro, fill());
        LinearLayout modes = row();
        button(modes, Mode.SYNC.label, true, () -> choose(Mode.SYNC));
        button(modes, Mode.DOWNLOAD.label, false, () -> prepare(Mode.DOWNLOAD));
        button(modes, Mode.UPLOAD.label, false, () -> choose(Mode.UPLOAD));
        LinearLayout nav = row();
        button(nav, "Close", false, this::dismiss);
        button(nav, "Network storage", false, () -> choose(null));
    }

    private void choose(Mode next) {
        new StoragePicker(this, profiles, next).destinations();
    }

    void offerSavedNetworks(LinearLayout fields, EditText ssid) {
        List<String> names;
        try {
            names = wifi.savedNetworks();
        } catch (SecurityException denied) {
            fields.addView(text("Android denied access to the saved Wi-Fi list. Check Wi-Fi permissions.", 14));
            return;
        }
        boolean first = true;
        for (String name : names) {
            if (!validHome(name)) continue;
            if (first) {
                fields.addView(text("Tap a saved network to fill in its exact name:", 14));
                first = false;
            }
            LinearLayout row = new LinearLayout(host);
            fields.addView(row, FILL, dp(48));
            button(row, name, false, () -> ssid.setText(name));
        }
        if (first) fields.addView(text("No saved home networks visible yet. Enter the exact name or use Connect now in HMG-API before opening FITCAMX.", 14));
    }

    boolean validHome(String home) {
        return !home.isEmpty() && !WifiBridge.isMatchingSsid(home) && !home.equals(wifi.getKnownSsid())
                && !home.equals(host.syncCameraSsid());
    }

    void prepare(Mode requested) {
        final List<ClipItem> snapshot = requested == Mode.UPLOAD ? null : host.syncRecordings();
        final String source = host.syncCameraSsid();
        if (requested != Mode.UPLOAD && snapshot == null) {
            prompt(requested, "Connect the camera and wait for SD Card to finish loading. To send earlier copies without the camera, choose Upload USB to NAS.");
            return;
        }
        screen("Looking for USB recordings…", this::menu);
        button(row(), "Back", false, this::menu);
        final int current = page;
        final String target = profiles.receiptTarget();
        new Thread(() -> {
            try {
                SyncStore store = new SyncStore(SyncStore.folder(DebugLogger.findUsbMountDirectories()), target);
                List<ClipItem> clips = snapshot == null ? store.pending() : store.camera(snapshot, false);
                List<ClipItem> fresh;
                if (requested == Mode.SYNC) {
                    fresh = new ArrayList<ClipItem>();
                    for (ClipItem clip : clips) if (!store.sent(clip)) fresh.add(clip);
                } else fresh = snapshot == null ? clips : store.camera(clips, true);
                SyncSelection selection = new SyncSelection(clips, fresh);
                main.post(() -> {
                    if (page != current) return;
                    if (clips.isEmpty()) prompt(requested, snapshot == null ? "No pending USB recordings in DashcamFootage." : "No camera recordings found.");
                    else picker(requested, store, selection, source);
                });
            } catch (IOException | SecurityException e) {
                main.post(() -> {
                    if (page == current) prompt(requested, "Insert the writable USB drive and tap Retry.\n" + e.getMessage());
                });
            }
        }, "FitcamxSyncList").start();
    }

    private void prompt(Mode requested, String message) {
        screen(requested.label, this::menu);
        root.addView(text(message, 17), fill());
        LinearLayout nav = row();
        button(nav, "Back", false, this::menu);
        button(nav, "Retry", true, () -> prepare(requested));
    }

    private void picker(Mode requested, SyncStore store, SyncSelection selection, String source) {
        Destination destination = requested == Mode.DOWNLOAD ? null : profiles.selected();
        screen(requested.label + "   /   " + (destination == null ? "Select recordings" : destination.name), this::menu);
        LinearLayout filters = row();
        ListView list = new ListView(host);
        root.addView(list, fill());
        LinearLayout nav = row();
        button(nav, "Back", false, this::menu);
        TextView count = text("", 15);
        count.setGravity(Gravity.CENTER);
        nav.addView(count, new LinearLayout.LayoutParams(0, FILL, 2));
        Button start = button(nav, "Start", true, () -> {
            if (requested != Mode.UPLOAD && !source.equals(host.syncCameraSsid())) {
                prompt(requested, "Camera disconnected. Reload the SD card.");
                return;
            }
            if (destination == null) {
                start(requested, store, selection.selected(), null, null);
            } else if (profiles.password(destination) != null) {
                authenticate(requested, store, selection, source, destination, profiles.password(destination));
            } else {
                passwordPrompt(requested, store, selection, source, destination, "");
            }
        });
        BaseAdapter rows = new BaseAdapter() {
            public int getCount() { return selection.clips.size(); }
            public ClipItem getItem(int index) { return selection.clips.get(index); }
            public long getItemId(int index) { return index; }
            public View getView(int index, View recycled, ViewGroup parent) {
                ClipItem clip = getItem(index);
                CheckedTextView line = recycled == null ? (CheckedTextView) host.getLayoutInflater().inflate(
                        android.R.layout.simple_list_item_multiple_choice, parent, false) : (CheckedTextView) recycled;
                line.setChecked(selection.checked(clip));
                line.setTextColor(selection.checked(clip) ? palette.onSecondaryContainer : palette.onSurface);
                line.setBackgroundColor(selection.checked(clip) ? palette.secondaryContainer : palette.surface);
                line.setTextSize(15);
                line.setText((clip.isLocked ? "Emergency   " : "") + (clip.isFront ? "Front   " : "Rear   ")
                        + clip.filename + "    " + clip.timeStr + "    " + clip.getFormattedSize() + (selection.isNew(clip) ? "" : "    Previously saved"));
                return line;
            }
        };
        list.setAdapter(rows);
        Runnable refresh = () -> {
            rows.notifyDataSetChanged();
            start.setEnabled(selection.count() > 0);
            count.setText(selection.count() + " of " + selection.clips.size() + " selected   /   "
                    + (selection.bytes() < 0 ? "Unknown size" : size(selection.bytes())));
        };
        list.setOnItemClickListener((parent, view, index, id) -> {
            selection.toggle(selection.clips.get(index));
            refresh.run();
        });
        for (Preset preset : Preset.values()) {
            if (requested == Mode.UPLOAD && preset == Preset.NEW) continue;
            String name = preset.name();
            button(filters, name.substring(0, 1) + name.substring(1).toLowerCase(Locale.US), false, () -> {
                selection.select(preset);
                refresh.run();
            });
        }
        refresh.run();
    }

    private void passwordPrompt(Mode requested, SyncStore store, SyncSelection selection, String source,
                                Destination destination, String error) {
        Runnable previous = () -> picker(requested, store, selection, source);
        screen("Sign in   /   " + destination.name, previous);
        root.addView(text(destination.url + "\n" + destination.user + "   ·   "
                + (destination.remember ? "Until leaving the app" : "This transfer only"), 16), fill());
        EditText secret = input(root, "Password", "WebDAV password", "", true);
        if (!error.isEmpty()) root.addView(text(error, 14));
        LinearLayout nav = row();
        button(nav, "Back", false, previous);
        button(nav, "Start", true, () -> authenticate(requested, store, selection, source, destination,
                secret.getText().toString()));
    }

    private void authenticate(Mode requested, SyncStore store, SyncSelection selection, String source,
                              Destination destination, String password) {
        if (requested == Mode.SYNC && !source.equals(host.syncCameraSsid())) {
            prompt(requested, "Camera connection changed. Reload the SD card.");
            return;
        }
        try {
            NasClient client = destination.client(password);
            profiles.remember(destination, password);
            start(requested, store, selection.selected(), client, destination);
        } catch (IOException e) {
            passwordPrompt(requested, store, selection, source, destination, e.getMessage());
        }
    }

    void startSetup(StoragePicker picker, StorageSession session, String home) {
        setup = picker;
        mode = Mode.SETUP;
        busy("Checking Park…");
        task = new SyncTask(host, this, wifi, usb, camera, null, null, home);
        task.startSetup(session);
    }

    private void start(Mode requested, SyncStore store, List<ClipItem> selected, NasClient client, Destination destination) {
        mode = requested;
        busy("Checking Park…");
        task = new SyncTask(host, this, wifi, usb, camera, requested == Mode.UPLOAD ? null : host.syncCameraSsid(),
                client, destination == null ? "" : destination.home);
        task.start(requested, store, selected, destination != null && destination.clean);
    }

    void busy(String message) {
        screen(mode.label, this::stop);
        status = text(message, 17);
        root.addView(status, fill());
        meter = new ProgressBar(host, null, android.R.attr.progressBarStyleHorizontal);
        meter.setIndeterminate(true);
        root.addView(meter, FILL, dp(24));
        root.addView(text(mode == Mode.SETUP ? "Stay in Park and keep FITCAMX open."
                : "Keep the USB drive connected until the operation ends.", 14));
        cancel = button(row(), "Cancel", false, this::stop);
    }

    void stop() {
        if (!running()) return;
        if (mode == Mode.SETUP && showing()) busy("Stopping and restoring Wi-Fi…");
        cancel.setEnabled(false);
        status.setText("Stopping and restoring Wi-Fi…");
        task.cancel();
    }

    @Override public void progress(String phase, long done, long total) {
        if (!running() || !showing() || !cancel.isEnabled()) return;
        status.setText(total > 0 ? phase + "\n" + size(done) + " / " + size(total) : phase);
        meter.setIndeterminate(total <= 0);
        if (total > 0) meter.setProgress((int) Math.min(100, 100L * done / total));
    }

    @Override public void finished(boolean success, String message) {
        task = null;
        if (setup != null) {
            setup.finish(success && showing());
            setup = null;
        } else if (!success && mode != Mode.DOWNLOAD) {
            profiles.remember(profiles.selected(), "");
        }
        host.syncFinished();
        if (!showing()) return;
        screen(success ? "Complete" : "Sync stopped", this::dismiss);
        String tip = mode == Mode.SETUP ? "" : "\nUse Upload USB to NAS for pending copies. Camera originals are unchanged.";
        root.addView(text(message + tip, 17), fill());
        LinearLayout nav = row();
        button(nav, "Done", false, this::dismiss);
        button(nav, "Sync menu", false, this::menu);
        button(nav, "Reconnect camera", true, () -> { dismiss(); host.reconnectAfterSync(); });
    }

    private static String size(long bytes) { return String.format(Locale.US, "%.1f MB", bytes / 1000000.0); }
    int dp(int value) { return ThemeManager.dp(host, value); }
    LinearLayout.LayoutParams fill() { return new LinearLayout.LayoutParams(FILL, 0, 1); }
    LinearLayout column() {
        LinearLayout col = new LinearLayout(host);
        col.setOrientation(LinearLayout.VERTICAL);
        return col;
    }
    void screen(String title, Runnable onBack) {
        page++;
        backAction = onBack;
        root.removeAllViews();
        TextView heading = text(title, 19);
        heading.setTextColor(palette.primary);
        root.addView(heading, FILL, dp(34));
    }
    LinearLayout row() {
        LinearLayout row = new LinearLayout(host);
        row.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(row, FILL, dp(48));
        return row;
    }
    TextView text(String value, int sp) {
        TextView label = new TextView(host);
        label.setText(value);
        label.setTextColor(palette.onSurface);
        label.setGravity(Gravity.CENTER_VERTICAL);
        label.setTextSize(sp);
        return label;
    }
    EditText input(LinearLayout fields, String label, String hint, String value, boolean secret) {
        LinearLayout line = new LinearLayout(host);
        line.setGravity(Gravity.CENTER_VERTICAL);
        fields.addView(line, FILL, dp(48));
        line.addView(text(label, 15), dp(158), WRAP);
        EditText field = new EditText(host);
        field.setSingleLine(true);
        field.setSaveEnabled(false);
        field.setInputType(InputType.TYPE_CLASS_TEXT | (secret ? InputType.TYPE_TEXT_VARIATION_PASSWORD : InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS));
        field.setTextSize(15);
        field.setTextColor(palette.onSurface);
        field.setHintTextColor(palette.onSurfaceVariant);
        field.setHint(hint);
        field.setText(value);
        line.addView(field, FILL, FILL);
        return field;
    }
    Button button(LinearLayout row, String label, boolean primary, Runnable click) {
        Button btn = action(row, label, primary);
        btn.setOnClickListener(v -> click.run());
        return btn;
    }
    Button action(LinearLayout row, String label, boolean primary) {
        Button btn = new Button(host);
        btn.setText(label);
        btn.setAllCaps(false);
        btn.setTextSize(15);
        btn.setMaxLines(2);
        btn.setEllipsize(TextUtils.TruncateAt.END);
        btn.setPadding(dp(4), 0, dp(4), 0);
        ThemeManager.stylePillButton(host, btn, primary ? palette.primary : palette.surfaceContainerHigh,
                primary ? palette.onPrimary : palette.onSurface, 0, 0, primary);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(42), 1);
        params.setMargins(dp(3), 0, dp(3), 0);
        row.addView(btn, params);
        return btn;
    }
}
