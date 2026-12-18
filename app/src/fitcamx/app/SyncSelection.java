package fitcamx.app;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** A preset replaces the selection; individual taps then refine it. Keep the store's emergency-first order. */
final class SyncSelection {
    enum Preset { NEW, ALL, FRONT, REAR, EMERGENCY, NONE }

    final List<ClipItem> clips;
    private final Set<ClipItem> fresh;
    private final Set<ClipItem> chosen = new HashSet<ClipItem>();
    private long bytes;
    private int unknown;

    SyncSelection(List<ClipItem> clips, List<ClipItem> fresh) {
        this.clips = clips;
        this.fresh = new HashSet<ClipItem>(fresh);
        select(Preset.NEW);
    }

    void select(Preset preset) {
        chosen.clear();
        bytes = 0;
        unknown = 0;
        for (ClipItem clip : clips) {
            if (preset == Preset.ALL || (preset == Preset.NEW && fresh.contains(clip))
                    || (preset == Preset.FRONT && clip.isFront) || (preset == Preset.REAR && !clip.isFront)
                    || (preset == Preset.EMERGENCY && clip.isLocked)) toggle(clip);
        }
    }

    void toggle(ClipItem clip) {
        int sign = chosen.remove(clip) ? -1 : 1;
        if (sign > 0) chosen.add(clip);
        if (clip.sizeBytes > 0) bytes += sign * clip.sizeBytes;
        else unknown += sign;
    }

    boolean checked(ClipItem clip) { return chosen.contains(clip); }
    boolean isNew(ClipItem clip) { return fresh.contains(clip); }
    int count() { return chosen.size(); }
    long bytes() { return unknown == 0 ? bytes : -1; }

    List<ClipItem> selected() {
        List<ClipItem> result = new ArrayList<ClipItem>(chosen.size());
        for (ClipItem clip : clips) if (checked(clip)) result.add(clip);
        return result;
    }
}
