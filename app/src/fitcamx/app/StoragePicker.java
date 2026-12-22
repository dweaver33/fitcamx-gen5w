package fitcamx.app;

import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.IOException;
import java.util.Collections;
import java.util.List;

import fitcamx.app.StorageProfiles.Destination;
import fitcamx.app.SyncBatch.Mode;

/** Network storage screens share SyncDialog's Back, background and secure-window handling. */
final class StoragePicker {
    private final SyncDialog ui;
    private final StorageProfiles profiles;
    private final Mode next;
    private StorageSession session;
    private Destination editing;
    private String name, home, user, pin, url;
    private boolean clean, remember;
    private String password;
    private Destination verified;

    StoragePicker(SyncDialog ui, StorageProfiles profiles, Mode next) {
        this.ui = ui;
        this.profiles = profiles;
        this.next = next;
    }

    void destinations() {
        List<Destination> entries = profiles.entries();
        ui.screen(next == null ? "Network storage" : next.label + "   /   Choose destination", ui::menu);
        if (entries.isEmpty()) {
            ui.root.addView(ui.text("Add an HTTPS WebDAV destination. Save your home network in HMG-API first.\n"
                    + "Setup temporarily disconnects the camera. Stay in Park.", 17), ui.fill());
        } else {
            list(entries, d -> (d == profiles.selected() ? "Selected   /   " : "") + d.name + "   ·   " + d.home + "\n" + d.url,
                    d -> {
                        if (next == null) manage(d);
                        else {
                            profiles.select(d);
                            ui.prepare(next);
                        }
                    });
        }
        LinearLayout nav = ui.row();
        ui.button(nav, "Back", false, ui::menu);
        ui.button(nav, "Add destination", true, () -> setup(null));
    }

    private void manage(Destination d) {
        ui.screen(d.name, this::destinations);
        ui.root.addView(ui.text(d.url + "\n" + d.user + "   /   " + d.home + "\n"
                + (d.remember ? "Remember until app leaves foreground" : "Ask for password every time") + "\n"
                + (d.clean ? "Remove verified managed USB copies" : "Keep USB copies"), 16), ui.fill());
        LinearLayout nav = ui.row();
        ui.button(nav, "Back", false, this::destinations);
        ui.button(nav, "Forget", false, () -> confirmForget(d));
        ui.button(nav, "Edit or test", false, () -> setup(d));
        ui.button(nav, "Select", true, () -> { profiles.select(d); ui.menu(); });
    }

    private void confirmForget(Destination d) {
        ui.screen("Forget " + d.name + "?", () -> manage(d));
        ui.root.addView(ui.text("Only the saved destination is removed. Recordings on the NAS and USB stay untouched.", 17), ui.fill());
        LinearLayout nav = ui.row();
        ui.button(nav, "Keep", false, () -> manage(d));
        ui.button(nav, "Forget destination", true, () -> { profiles.forget(d); destinations(); });
    }

    private void setup(Destination existing) {
        editing = existing;
        url = existing == null ? "" : existing.url;
        user = existing == null ? "" : existing.user;
        pin = existing == null ? "" : existing.pin;
        clean = existing != null && existing.clean;
        remember = existing != null && existing.remember;
        ui.screen("Network storage   /   Home Wi-Fi", this::destinations);
        LinearLayout fields = fields();
        fields.addView(ui.text("Stay in Park. Setup disconnects the camera. Use a network saved in HMG-API → Home Wi-Fi.", 15));
        EditText label = ui.input(fields, "Destination name", "Home NAS", existing == null ? "" : existing.name, false);
        EditText ssid = ui.input(fields, "Saved Wi-Fi name", "Exact SSID", existing == null ? "" : existing.home, false);
        ui.offerSavedNetworks(fields, ssid);
        TextView error = error("");
        LinearLayout nav = ui.row();
        ui.button(nav, "Back", false, this::destinations);
        ui.button(nav, existing == null ? "Manual HTTPS" : "Edit HTTPS settings", existing != null,
                () -> begin(label, ssid, error, false));
        ui.button(nav, "Discover servers", existing == null, () -> begin(label, ssid, error, true));
    }

    private void begin(EditText label, EditText ssid, TextView error, boolean discover) {
        name = value(label);
        home = value(ssid);
        if (!profiles.available(name, editing)) {
            warn(error, "Choose a unique destination name (1–48 characters).");
        } else if (!ui.validHome(home)) {
            warn(error, "Choose your saved home network, not the camera.");
        } else {
            // The worker starts consuming actions only after Wi-Fi has a local address.
            session = new StorageSession();
            session.submit(() -> session.display(() -> {
                if (discover) discover();
                else login("");
            }), this::login);
            ui.startSetup(this, session, home);
        }
    }

    private void discover() {
        ui.busy("Looking for advertised storage on home Wi-Fi…");
        session.submit(() -> {
            List<StorageDiscovery.Server> found = session.discover(ui.host);
            session.display(() -> servers(found, ""));
        }, message -> servers(Collections.<StorageDiscovery.Server>emptyList(), message));
    }

    private void servers(List<StorageDiscovery.Server> found, String problem) {
        ui.screen("Network storage   /   " + home, ui::stop);
        if (found.isEmpty()) {
            ui.root.addView(ui.text((problem.isEmpty() ? "No storage servers advertised." : problem)
                    + "\nEnter the HTTPS WebDAV address manually, or refresh.", 16), ui.fill());
        } else {
            ui.root.addView(ui.text("Select a server to review its address. Host suggestions may not have WebDAV enabled.", 14));
            list(found, server -> server.name + "   /   " + (server.advertised ? "HTTPS WebDAV" : "Host suggestion")
                    + "\n" + server.url, server -> {
                url = server.url;
                pin = "";
                login("");
            });
        }
        LinearLayout nav = ui.row();
        ui.button(nav, "Cancel", false, ui::stop);
        ui.button(nav, "Refresh", false, this::discover);
        ui.button(nav, "Manual HTTPS", true, () -> login(""));
    }

    private void login(String problem) {
        // Never re-send an existing password to a changed host or certificate.
        password = null;
        ui.screen(name + "   /   Wi-Fi connected   /   Sign in to WebDAV", ui::stop);
        LinearLayout fields = fields();
        fields.addView(ui.text("Review the HTTPS address before signing in. Use the certificate hostname or matching IP."
                + " For restricted accounts enter the full folder URL and choose Test and save.", 14));
        EditText server = ui.input(fields, "HTTPS address", "https://nas.home:5006/", url, false);
        EditText account = ui.input(fields, "WebDAV user", "Dedicated account", user, false);
        EditText secret = ui.input(fields, "Password", "Not stored on disk", "", true);
        EditText fingerprint = ui.input(fields, "Certificate SHA-256", "Optional, independently verified fingerprint", pin, false);
        CheckBox cache = checkBox(fields, "Remember password until leaving the app (otherwise ask each time)", remember);
        CheckBox remove = checkBox(fields, "Remove managed USB copies only after NAS verification", clean);
        TextView error = error(problem);
        LinearLayout nav = ui.row();
        ui.button(nav, "Cancel", false, ui::stop);
        ui.button(nav, "Discover", false, this::discover);
        View.OnClickListener submit = v -> {
            url = value(server).replace(" ", "%20");
            user = value(account);
            pin = value(fingerprint);
            password = secret.getText().toString();
            remember = cache.isChecked();
            clean = remove.isChecked();
            if (password.isEmpty() || user.isEmpty()) { warn(error, "Enter the WebDAV username and password."); return; }
            boolean browse = v.getTag() != null;
            if (browse) browse(url);
            else verify(url, this::login);
        };
        ui.action(nav, "Test and save", false).setOnClickListener(submit);
        View browse = ui.action(nav, "Browse folders", true);
        browse.setTag(Boolean.TRUE);
        browse.setOnClickListener(submit);
    }

    private void browse(String address) {
        ui.busy("Reading accessible folders…");
        session.submit(() -> {
            NasClient current = session.open(address, user, password, pin);
            try {
                List<String> folders = current.folders();
                session.display(() -> folders(current, folders, null));
            } catch (IOException e) {
                session.display(() -> folders(current, Collections.<String>emptyList(), e.getMessage()));
            }
        }, this::login);
    }

    private void folders(NasClient current, List<String> names, String problem) {
        String here = current.folderUrl();
        String up = current.parentUrl();
        Runnable back = () -> { if (up == null) login(""); else browse(up); };
        ui.screen("Choose a folder", back);
        ui.root.addView(ui.text(here, 14));
        if (problem != null) {
            ui.root.addView(ui.text(problem + "\nCannot list this folder. Enter the permitted path directly or check sign-in.", 16), ui.fill());
        } else if (names.isEmpty()) {
            ui.root.addView(ui.text("No visible subfolders.", 16), ui.fill());
        } else {
            list(names, child -> child + "   ›", child -> {
                try { browse(current.childUrl(child)); }
                catch (IOException e) { folders(current, names, e.getMessage()); }
            });
        }
        LinearLayout nav = ui.row();
        ui.button(nav, "Cancel", false, ui::stop);
        if (up != null) ui.button(nav, "Up", false, back);
        ui.button(nav, "Sign in", false, () -> login(""));
        ui.button(nav, "Enter path", false, () -> direct(current, here, ""));
        if (problem == null) ui.button(nav, "New folder", false, () -> create(current, ""));
        if (up != null) ui.button(nav, "Test and save", true, () -> verify(here, message -> folders(current, names, message)));
    }

    private void direct(NasClient current, String address, String problem) {
        String here = current.folderUrl();
        int slash = here.indexOf('/', "https://".length());
        String origin = here.substring(0, slash);
        Runnable back = () -> browse(here);
        ui.screen("Enter folder path", back);
        LinearLayout fields = fields();
        fields.addView(ui.text(origin + "\nEnter the path from the WebDAV root. You do not need access to the parent folder.", 15));
        EditText path = ui.input(fields, "Folder path", "/Dashcam/Palisade/", address.substring(slash), false);
        error(problem);
        LinearLayout nav = ui.row();
        ui.button(nav, "Back", false, back);
        ui.button(nav, "Test and save", true, () -> {
            String target = value(path);
            if (!target.startsWith("/")) target = "/" + target;
            String folder = origin + target.replace(" ", "%20");
            verify(folder, message -> direct(current, folder, message));
        });
    }

    private void create(NasClient current, String problem) {
        Runnable back = () -> browse(current.folderUrl());
        ui.screen("Create one folder", back);
        LinearLayout fields = fields();
        fields.addView(ui.text(current.folderUrl(), 15));
        EditText field = ui.input(fields, "New folder", "Folder name", "", false);
        TextView error = error(problem);
        LinearLayout nav = ui.row();
        ui.button(nav, "Back", false, back);
        ui.button(nav, "Create", true, () -> {
            String child = value(field);
            try { current.childUrl(child); }
            catch (IOException e) { warn(error, e.getMessage()); return; }
            ui.busy("Creating folder…");
            session.submit(() -> {
                String created = current.createFolder(child);
                session.display(() -> browse(created));
            }, message -> create(current, message));
        });
    }

    private void verify(String address, StorageSession.Failure failure) {
        ui.busy("Testing read and write access before saving…");
        session.submit(() -> {
            NasClient nas = session.open(address, user, password, pin);
            session.verify(nas);
            verified = new Destination(name, home, nas.folderUrl(), user, pin, clean, remember);
        }, failure);
    }

    // Called on the main thread only after the worker confirms the probe and restores Wi-Fi.
    void finish(boolean success) {
        if (success) profiles.save(editing, verified, password);
        password = null;
    }

    private LinearLayout fields() {
        ScrollView scroll = new ScrollView(ui.host);
        LinearLayout fields = ui.column();
        scroll.addView(fields);
        ui.root.addView(scroll, ui.fill());
        return fields;
    }

    private CheckBox checkBox(LinearLayout fields, String text, boolean checked) {
        CheckBox box = new CheckBox(ui.host);
        box.setText(text);
        box.setTextColor(ui.palette.onSurface);
        box.setChecked(checked);
        fields.addView(box);
        return box;
    }

    private TextView error(String message) {
        TextView label = ui.text("", 14);
        label.setTextColor(ui.palette.error);
        if (message.isEmpty()) label.setVisibility(View.GONE);
        else warn(label, message);
        ui.root.addView(label);
        return label;
    }

    private static void warn(TextView label, String message) {
        label.setText(message);
        label.setVisibility(View.VISIBLE);
    }

    private static String value(EditText field) { return field.getText().toString().trim(); }
    private interface Label<T> { String label(T item); }
    private interface Pick<T> { void choose(T item); }

    private <T> void list(List<T> items, Label<T> label, Pick<T> pick) {
        ListView list = new ListView(ui.host);
        list.setAdapter(new BaseAdapter() {
            public int getCount() { return items.size(); }
            public T getItem(int index) { return items.get(index); }
            public long getItemId(int index) { return index; }
            public View getView(int index, View recycled, ViewGroup parent) {
                TextView line = recycled == null ? ui.text("", 16) : (TextView) recycled;
                line.setMinHeight(ui.dp(52));
                line.setMaxLines(3);
                line.setEllipsize(TextUtils.TruncateAt.END);
                line.setText(label.label(getItem(index)));
                return line;
            }
        });
        list.setOnItemClickListener((parent, view, index, id) -> pick.choose(items.get(index)));
        ui.root.addView(list, ui.fill());
    }
}
