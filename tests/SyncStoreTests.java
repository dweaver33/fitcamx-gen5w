package fitcamx.app;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;

public class SyncStoreTests {
    private interface Operation { void run() throws IOException; }

    private static void expectFailure(Operation op) throws IOException {
        try {
            op.run();
        } catch (IOException expected) {
            return;
        }
        throw new AssertionError("Unsafe USB operation was accepted");
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static File directory(File root, String name) {
        File file = new File(root, name);
        check(file.mkdir(), "Cannot create test directory");
        return file;
    }

    private static File write(File dir, String name, int size) throws IOException {
        File file = new File(dir, name);
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(new byte[size]);
        }
        return file;
    }

    private static void cleanup(File file) throws IOException {
        if (file.equals(file.getCanonicalFile()) && file.isDirectory()) {
            for (File child : file.listFiles()) cleanup(child);
        }
        check(file.delete(), "Cannot remove test file");
    }

    public static void run() throws Exception {
        File root = File.createTempFile("fitcamx-usb-", ".tmp").getCanonicalFile();
        check(root.delete() && root.mkdir(), "Cannot create scratch USB");
        try {
            expectFailure(() -> SyncStore.folder(Arrays.asList(root)));
            expectFailure(() -> new SyncStore(root));
            File folder = directory(root, "DashcamFootage");
            selectionAndResume(folder);
            exports(directory(directory(root, "exports"), "DashcamFootage"));
            containment(directory(root, "safety"));
        } finally {
            cleanup(root);
        }
    }

    private static void selectionAndResume(File folder) throws Exception {
        SyncStore store = new SyncStore(folder, "https://nas.example/one");
        String name = "CARDV/MOVIE/REAR/clip.MP4";
        String time = "2026/12/01 12:13:14";
        ClipItem first = new ClipItem(name, 4, time, 0);
        ClipItem locked = new ClipItem(name, 4, time, 1);
        ClipItem changedTime = new ClipItem(name, 4, "2026/12/01 12:14:14", 0);
        ClipItem changedSize = new ClipItem(name, 5, time, 0);
        ClipItem front = new ClipItem("CARDV/EMR/clip.MP4", 4, time, 0);
        ClipItem local = ClipItem.fromOemUsbFile(new File(folder, "local.ts"), time, true, false, null);
        List<ClipItem> mixed = Arrays.asList(first, changedTime, new ClipItem("photo.jpg", 3, time, 0),
                front, locked, local, changedSize, changedSize, new ClipItem("note.txt", 9, time, 0));
        List<ClipItem> expected = Arrays.asList(front, locked, changedTime, changedSize);
        check(store.camera(mixed, false).equals(expected) && store.camera(mixed, true).equals(expected),
                "Camera selection lost identity, lock priority or distinct same-name recordings");
        check(store.remotePath(locked).startsWith("2026-12-01/Emergency/Rear/")
                && !store.remotePath(changedTime).equals(store.remotePath(changedSize)), "NAS path collision");
        expectFailure(() -> store.preflight(Arrays.asList(new ClipItem(name, 0, time, 0))));
        expectFailure(() -> store.preflight(Arrays.asList(first, new ClipItem(name, 1L << 32, time, 0))));
        expectFailure(() -> store.destination(local));
        store.preflight(expected);

        File rearDir = store.destination(locked);
        File rear = write(rearDir, locked.filename, 3);
        expectFailure(() -> store.commit(locked, rear, null));
        write(rearDir, locked.filename, 4);
        expectFailure(() -> store.commit(locked, rear, (done, total) -> { throw new IOException("Cancelled"); }));
        check(new SyncStore(folder).pending().isEmpty(), "Interrupted copy was published");
        store.commit(locked, rear, null);
        File frontDir = store.destination(front);
        File frontFile = write(frontDir, front.filename, 4);
        expectFailure(() -> store.commit(front, rear, null));
        store.commit(front, frontFile, null);
        check(!frontFile.equals(rear) && rear.isFile(), "Same-name download overwrote an existing copy");
        expectFailure(() -> store.destination(front));

        SyncStore resumed = new SyncStore(folder, "https://nas.example/one");
        check(resumed.camera(mixed, true).equals(Arrays.asList(changedTime, changedSize)), "Wrong new recordings");
        List<ClipItem> pending = resumed.pending();
        check(pending.size() == 2 && !resumed.sent(locked), "Unsynced downloads did not survive restart");
        for (ClipItem clip : pending) {
            check(clip.isLocked && resumed.staged(clip).equals(clip.isFront ? frontFile : rear),
                    "Lost channel or emergency metadata");
        }
        expectFailure(() -> resumed.sent(locked, frontFile, true));
        check(!resumed.sent(locked) && frontFile.isFile(), "Wrong-file receipt or deletion");
        resumed.sent(locked, rear, false);
        resumed.sent(front, frontFile, true);
        SyncStore sameTarget = new SyncStore(folder, "https://nas.example/one");
        check(rear.isFile() && !frontFile.exists() && sameTarget.pending().isEmpty()
                && sameTarget.sent(front) && sameTarget.sent(locked)
                && sameTarget.camera(mixed, true).equals(Arrays.asList(changedTime, changedSize)),
                "Receipt retention or verified cleanup failed");
        SyncStore other = new SyncStore(folder, "https://nas.example/two");
        check(!other.sent(front) && other.pending().size() == 1 && other.camera(mixed, true).contains(front),
                "One NAS target hid another's pending recordings");
        check(rear.setLastModified(rear.lastModified() + 60000), "Cannot change recording timestamp");
        expectFailure(() -> other.sent(locked, rear, true));
        check(rear.isFile() && !other.sent(locked), "Changed recording was deleted or marked sent");
    }

    private static void exports(File folder) throws Exception {
        File userFile = write(folder, "EMR_2026_1202_070000_001R.TS", 8);
        write(folder, "20261202_070001F.MOV", 3);
        write(folder, "clip.mp4.part", 3);
        write(folder, "clip.part.mp4", 3);
        write(folder, ".hidden.mp4", 3);
        write(folder, "empty.avi", 0);
        write(folder, "image.jpg", 3);
        SyncStore store = new SyncStore(folder);
        List<ClipItem> pending = store.pending();
        check(pending.size() == 2 && pending.get(0).isLocked && pending.get(1).isFront,
                "USB-only filtering, emergency priority or channel detection failed");
        ClipItem item = pending.get(0);
        check(store.remotePath(item).startsWith("2026-12-02/Emergency/Rear/") && userFile.equals(store.staged(item)),
                "Standalone export was not resolved correctly");
        check(store.camera(pending, false).isEmpty(), "Standalone USB files appeared in camera selection");
        store.sent(item, userFile, true);
        check(userFile.isFile() && new SyncStore(folder).pending().size() == 1, "Ordinary export deleted or requeued");
        write(folder, userFile.getName(), 9);
        check(store.staged(item) == null && new SyncStore(folder).pending().size() == 2,
                "Receipt for an older export hid a replacement");
    }

    private static void containment(File root) throws Exception {
        File folder = directory(root, "DashcamFootage");
        SyncStore store = new SyncStore(folder);
        for (String path : Arrays.asList("CARDV/../file.ts", "a//file.ts", "%2e%2e/file.ts", "clip?.ts")) {
            ClipItem bad = new ClipItem(path, 5, "", 0);
            expectFailure(() -> store.destination(bad));
            expectFailure(() -> store.remotePath(bad));
        }
        File victim = write(root, "outside.ts", 5);
        ClipItem clip = new ClipItem("camera.ts", 5, "", 0);
        File link = new File(store.destination(clip), clip.filename);
        check(new ProcessBuilder("ln", "-s", victim.getPath(), link.getPath()).start().waitFor() == 0,
                "Cannot set up symlink test");
        expectFailure(() -> store.commit(clip, link, null));
        check(folder.renameTo(new File(root, "ejected")), "Cannot simulate USB removal");
        directory(root, "DashcamFootage");
        expectFailure(() -> store.destination(clip));
        expectFailure(() -> store.pending());
        check(folder.list().length == 0 && victim.length() == 5, "Sync wrote outside the original USB queue");
    }
}
