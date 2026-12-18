package fitcamx.app;

import android.content.SharedPreferences;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** App-private destinations. Credentials are keyed to the exact in-memory profile, never just a label. */
final class StorageProfiles {
    static final class Destination {
        final String name, home, url, user, pin;
        final boolean clean, remember;

        Destination(String name, String home, String url, String user, String pin, boolean clean, boolean remember) {
            this.name = name;
            this.home = home;
            this.url = url;
            this.user = user;
            this.pin = pin;
            this.clean = clean;
            this.remember = remember;
        }

        NasClient client(String password) throws IOException {
            return new NasClient(url, user, password, pin);
        }
    }

    private final SharedPreferences prefs;
    private final Map<String, Destination> entries = new HashMap<String, Destination>();
    private final Map<Destination, String> session = new HashMap<Destination, String>();
    private Destination selected;

    StorageProfiles(SharedPreferences prefs) {
        this.prefs = prefs;
        for (String name : prefs.getStringSet("names", Collections.<String>emptySet())) {
            entries.put(name, read(name, "." + name));
        }
        selected = entries.get(prefs.getString("selected", ""));
        if (entries.isEmpty() && prefs.contains("folder")) {
            // 1.2 stored one destination, without a name or password.
            save(null, read("My NAS", ""), "");
        }
    }

    private Destination read(String name, String suffix) {
        return new Destination(name, prefs.getString("home" + suffix, ""), prefs.getString("folder" + suffix, ""),
                prefs.getString("user" + suffix, ""), prefs.getString("pin" + suffix, ""),
                prefs.getBoolean("remove" + suffix, false), prefs.getBoolean("remember" + suffix, suffix.isEmpty()));
    }

    List<Destination> entries() {
        List<Destination> sorted = new ArrayList<Destination>(entries.values());
        Collections.sort(sorted, (a, b) -> a.name.compareToIgnoreCase(b.name));
        return sorted;
    }

    Destination selected() { return selected; }

    String receiptTarget() {
        if (selected == null) return "";
        // Private addresses can identify different servers on two Wi-Fi networks. Preserve
        // 1.2 receipts only for the original account, not another profile with the same URL.
        if (prefs.getBoolean("original." + selected.name, false)) return selected.url;
        return selected.home + '\0' + selected.user + '\0' + selected.url;
    }

    boolean available(String name, Destination editing) {
        for (Destination d : entries.values()) if (d != editing && name.equalsIgnoreCase(d.name)) return false;
        return !name.isEmpty() && name.length() <= 48;
    }

    void select(Destination destination) {
        if (selected == destination) return;
        selected = destination;
        prefs.edit().putString("selected", destination.name).apply();
    }

    void save(Destination old, Destination destination, String password) {
        SharedPreferences.Editor change = prefs.edit();
        boolean original = prefs.contains("folder") || (old != null && prefs.getBoolean("original." + old.name, false)
                && old.home.equals(destination.home) && old.user.equals(destination.user) && old.url.equals(destination.url));
        if (old != null) remove(change, old);
        if (prefs.contains("folder")) clearFields(change, "");
        selected = destination;
        entries.put(destination.name, destination);
        String suffix = "." + destination.name;
        change.putBoolean("original" + suffix, original);
        change.putString("home" + suffix, destination.home).putString("folder" + suffix, destination.url)
                .putString("user" + suffix, destination.user).putString("pin" + suffix, destination.pin)
                .putBoolean("remove" + suffix, destination.clean).putBoolean("remember" + suffix, destination.remember);
        publish(change);
        remember(destination, password);
    }

    void forget(Destination destination) {
        SharedPreferences.Editor change = prefs.edit();
        remove(change, destination);
        if (selected == destination) selected = entries.isEmpty() ? null : entries().get(0);
        publish(change);
    }

    private void publish(SharedPreferences.Editor change) {
        Set<String> names = new HashSet<String>(entries.keySet());
        change.putStringSet("names", names).putString("selected", selected == null ? "" : selected.name).apply();
    }

    private void remove(SharedPreferences.Editor change, Destination destination) {
        entries.remove(destination.name);
        session.remove(destination);
        clearFields(change, "." + destination.name);
    }

    private static void clearFields(SharedPreferences.Editor change, String suffix) {
        change.remove("original" + suffix).remove("home" + suffix).remove("folder" + suffix).remove("user" + suffix)
                .remove("pin" + suffix).remove("remove" + suffix).remove("remember" + suffix);
    }

    String password(Destination destination) { return session.get(destination); }
    void remember(Destination destination, String password) {
        if (destination.remember && !password.isEmpty()) session.put(destination, password);
        else session.remove(destination);
    }
    void lock() { session.clear(); }
}
