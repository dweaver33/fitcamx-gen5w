package fitcamx.app;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** One worker, one removable drive. Only a published sidecar makes a download a managed recording. */
final class SyncStore {
    private static final String FOLDER = "DashcamFootage";
    private static final String PREFIX = ".fitcamx-sync-";
    private static final Pattern UUID_NAME = Pattern.compile("[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}");
    private static final Pattern DATE = Pattern.compile("(?:^|\\D)((?:19|20)\\d\\d)[-_/]?(0[1-9]|1[012])[-_/]?(0[1-9]|[12]\\d|3[01])");
    private static final Pattern UNSAFE = Pattern.compile("[\\p{Cntrl}<>:\"\\\\|?*%]|(?:^|/)[. /]|[. ](?:/|$)");
    private static final Pattern PARTIAL = Pattern.compile("(?i)\\.(?:part|partial|tmp)\\.[^.]+$");
    private static final long HEADROOM = 4L * 1024 * 1024;
    private static final long MAX_FILE = 0xffffffffL;
    private static final int RECEIPT_MAGIC = 0x46585231; // FXR1
    private static final int MAX_RECEIPTS = 32768;
    private static final int HASH_LENGTH = 32;

    private final File folder, queue, journal;
    private final String targetId;
    private final Map<String, Recording> ready = new LinkedHashMap<String, Recording>();
    private final Map<String, File> downloads = new HashMap<String, File>();
    private final Set<String> receipts = new HashSet<String>();

    private static final class Recording {
        final ClipItem clip;
        final File file;
        final long modified;

        Recording(ClipItem clip, File file, long modified) {
            this.clip = clip;
            this.file = file;
            this.modified = modified;
        }
    }

    // Keep the usual filename-based channel and event detection, unlike OEM rear camera items.
    private static final class Export extends ClipItem {
        private static final long serialVersionUID = 1L;
        final long modified;

        Export(File file, long modified, SimpleDateFormat format) {
            super(file.getName(), file.length(), format.format(new Date(modified)), 0);
            this.modified = modified;
        }
    }

    /** Discovery may also return empty mount stubs. Never mkdir under one. */
    static File folder(List<File> mounts) throws IOException {
        for (File mount : mounts) {
            if (!mounted(mount) || !mount.canWrite()) continue;
            File dir = checked(new File(mount, FOLDER));
            if ((dir.isDirectory() || dir.mkdir()) && dir.canWrite()) return dir;
        }
        throw new IOException("Insert a writable USB drive to sync recordings.");
    }

    private static boolean mounted(File mount) throws IOException {
        String path = mount.getAbsolutePath();
        if ((!path.startsWith("/storage/") && !path.startsWith("/mnt/"))
                || path.contains("emulated") || path.contains("/self/") || path.endsWith("/sdcard0")
                || path.endsWith("/sdcard") || !mount.equals(mount.getCanonicalFile())) return false;
        try (BufferedReader in = new BufferedReader(new FileReader("/proc/mounts"))) {
            String line;
            while ((line = in.readLine()) != null) {
                String[] fields = line.split(" ", 4);
                if (fields.length == 4 && fields[1].equals(path) && !fields[2].equals("tmpfs")
                        && fields[3].startsWith("rw,")) return true;
            }
        }
        return false;
    }

    SyncStore(File folder) throws IOException {
        this(folder, "");
    }

    SyncStore(File folder, String target) throws IOException {
        if (folder == null || !FOLDER.equals(folder.getName()) || !folder.isDirectory() || !folder.canWrite())
            throw new IOException("USB recording folder is unavailable.");
        this.folder = checked(folder);
        if ("Dalvik".equals(System.getProperty("java.vm.name")) && !mounted(folder.getParentFile()))
            throw new IOException("USB drive is not mounted.");
        targetId = hash(target);

        // The random directory also pins this session to this drive if its mount point is reused.
        File found = null;
        for (String name : list(folder)) {
            if (name.startsWith(PREFIX) && UUID_NAME.matcher(name.substring(PREFIX.length())).matches()) {
                if (found != null) throw new IOException("Multiple USB sync queues found.");
                found = checked(new File(folder, name));
            }
        }
        if (found == null) {
            found = new File(folder, PREFIX + UUID.randomUUID());
            if (!found.mkdir()) throw new IOException("Cannot create USB sync queue.");
        }
        queue = found;
        journal = checked(new File(queue, "verified"));
        loadReceipts();
        for (String name : list(queue)) {
            if (!UUID_NAME.matcher(name).matches()) continue;
            File dir = checked(new File(queue, name));
            File marker = checked(new File(dir, ".ready"));
            if (!marker.isFile()) continue;
            if (marker.length() > 4096) throw new IOException("Invalid USB sync metadata.");
            try (DataInputStream in = new DataInputStream(new FileInputStream(marker))) {
                ClipItem clip = new ClipItem(in.readUTF(), in.readLong(), in.readUTF(), in.readBoolean() ? 1 : 0);
                validateCamera(clip);
                File file = checked(new File(dir, clip.filename));
                long modified = in.readLong();
                if (complete(file, clip, modified)) ready.put(id(clip), new Recording(clip, file, modified));
            }
        }
        connected();
    }

    private static File checked(File file) throws IOException {
        if (!file.equals(file.getCanonicalFile())) throw new IOException("Unsafe USB recording path.");
        return file;
    }

    private static String[] list(File dir) throws IOException {
        String[] names = checked(dir).list();
        if (names == null) throw new IOException("Cannot read USB recording folder.");
        return names;
    }

    private void connected() throws IOException {
        if (!checked(queue).isDirectory()) throw new IOException("USB drive disconnected or changed.");
    }

    private static boolean video(ClipItem clip) {
        return clip != null && !clip.isPhoto && !clip.isOemUsbClip && clip.localFilePath == null
                && ClipItem.isVideoFilename(clip.filename) && !PARTIAL.matcher(clip.filename).find();
    }

    private static boolean safe(ClipItem clip) {
        return clip.name.length() <= 1024 && clip.timeStr.length() <= 128
                && clip.filename.getBytes(StandardCharsets.UTF_8).length <= 240 && !UNSAFE.matcher(clip.name).find();
    }

    private static void validateCamera(ClipItem clip) throws IOException {
        if (!video(clip) || clip instanceof Export || !safe(clip)) throw new IOException("Invalid camera recording.");
        if (clip.sizeBytes <= 0) throw new IOException("Deselect recordings with unknown size before syncing.");
        if (clip.sizeBytes > MAX_FILE) throw new IOException("Recording exceeds the FAT32 file size limit.");
    }

    private static String hash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder(HASH_LENGTH);
            for (int i = 0; i < HASH_LENGTH / 2; i++) {
                result.append(Character.forDigit((digest[i] & 255) >>> 4, 16));
                result.append(Character.forDigit(digest[i] & 15, 16));
            }
            return result.toString();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private static String id(ClipItem clip) {
        String stamp = clip instanceof Export ? "usb:" + ((Export) clip).modified : "camera:" + clip.timeStr;
        return hash(clip.name + '\0' + clip.sizeBytes + '\0' + stamp);
    }

    private static final Comparator<ClipItem> EMERGENCY_FIRST = new Comparator<ClipItem>() {
        @Override public int compare(ClipItem a, ClipItem b) {
            return a.isLocked == b.isLocked ? 0 : a.isLocked ? -1 : 1;
        }
    };

    List<ClipItem> camera(List<ClipItem> clips, boolean newOnly) throws IOException {
        connected();
        List<ClipItem> result = new ArrayList<ClipItem>();
        Set<String> seen = new HashSet<String>();
        // A duplicate row can lack the camera's read-only attribute. Keep the locked one.
        for (int pass = 0; pass < 2; pass++) {
            for (ClipItem clip : clips) {
                if (clip == null || clip.isLocked != (pass == 0) || !video(clip) || clip instanceof Export || !safe(clip)) continue;
                String key = id(clip);
                if (!seen.add(key)) continue;
                if (newOnly && (receipts.contains(hash(targetId + key)) || managed(key) != null)) continue;
                result.add(clip);
            }
        }
        return result;
    }

    List<ClipItem> pending() throws IOException {
        connected();
        List<ClipItem> result = new ArrayList<ClipItem>();
        for (Map.Entry<String, Recording> entry : ready.entrySet()) {
            Recording rec = entry.getValue();
            if (!receipts.contains(hash(targetId + entry.getKey())) && complete(rec.file, rec.clip, rec.modified))
                result.add(rec.clip);
        }
        SimpleDateFormat format = new SimpleDateFormat("yyyy/MM/dd HH:mm:ss", Locale.US);
        for (String name : list(folder)) {
            if (!ClipItem.isVideoFilename(name) || name.startsWith(".") || PARTIAL.matcher(name).find()) continue;
            File file = new File(folder, name);
            if (!file.equals(file.getCanonicalFile()) || !file.isFile() || file.length() <= 0) continue;
            Export clip = new Export(file, file.lastModified(), format);
            if (clip.filename.equals(name) && safe(clip) && !receipts.contains(hash(targetId + id(clip)))) result.add(clip);
        }
        Collections.sort(result, EMERGENCY_FIRST);
        connected();
        return result;
    }

    void preflight(List<ClipItem> selected) throws IOException {
        connected();
        long available = queue.getUsableSpace() - HEADROOM;
        Set<String> unique = new HashSet<String>();
        for (ClipItem clip : selected) {
            validateCamera(clip);
            if (!unique.add(id(clip)) || staged(clip) != null) continue;
            // Reserve a directory, a sidecar and allocation rounding on the removable filesystem.
            available -= clip.sizeBytes + 3L * 65536;
            if (available < 0) throw new IOException("Not enough USB space for the selected recordings.");
        }
    }

    File destination(ClipItem clip) throws IOException {
        validateCamera(clip);
        if (staged(clip) != null) throw new IOException("Recording is already on USB.");
        // UsbDownloader replaces both <filename> and <filename>.part. Give it a fresh directory.
        File dir = new File(queue, UUID.randomUUID().toString());
        if (!dir.mkdir()) throw new IOException("Cannot create USB download folder.");
        downloads.put(id(clip), checked(dir));
        return dir;
    }

    private static boolean complete(File file, ClipItem clip, long modified) throws IOException {
        return checked(file).isFile() && file.length() == clip.sizeBytes && file.lastModified() == modified;
    }

    File staged(ClipItem clip) throws IOException {
        connected();
        if (clip instanceof Export) {
            File file = new File(folder, clip.filename);
            return complete(file, clip, ((Export) clip).modified) ? file : null;
        }
        return managed(id(clip));
    }

    private File managed(String key) throws IOException {
        Recording rec = ready.get(key);
        return rec != null && complete(rec.file, rec.clip, rec.modified) ? rec.file : null;
    }

    void commit(ClipItem clip, File downloaded, SyncProgress progress) throws IOException {
        connected();
        validateCamera(clip);
        String key = id(clip);
        File dir = downloads.get(key);
        if (dir == null || !new File(dir, clip.filename).equals(downloaded) || !checked(downloaded).isFile()
                || downloaded.length() != clip.sizeBytes) throw new IOException("Incomplete or unexpected USB download.");
        long modified = downloaded.lastModified();
        if (progress != null) progress.update(clip.sizeBytes, clip.sizeBytes);
        connected();
        File tmp = new File(checked(dir), ".ready.part");
        File marker = new File(dir, ".ready");
        if (!tmp.createNewFile()) throw new IOException("Cannot save USB sync metadata.");
        try (FileOutputStream stream = new FileOutputStream(tmp); DataOutputStream out = new DataOutputStream(stream)) {
            out.writeUTF(clip.name);
            out.writeLong(clip.sizeBytes);
            out.writeUTF(clip.timeStr);
            out.writeBoolean(clip.isLocked);
            out.writeLong(modified);
            out.flush();
            stream.getFD().sync();
        }
        if (!complete(downloaded, clip, modified) || marker.exists() || !tmp.renameTo(marker))
            throw new IOException("Cannot finish USB download.");
        downloads.remove(key);
        ready.put(key, new Recording(clip, downloaded, modified));
    }

    String remotePath(ClipItem clip) throws IOException {
        if (!video(clip) || !safe(clip)) throw new IOException("Invalid recording path.");
        Matcher m = DATE.matcher(clip instanceof Export ? clip.filename : clip.timeStr);
        if (!m.find()) {
            m = DATE.matcher(clip instanceof Export ? clip.timeStr : clip.filename);
            if (!m.find()) m = null;
        }
        String day = m == null ? "Undated" : m.group(1) + "-" + m.group(2) + "-" + m.group(3);
        int dot = clip.filename.lastIndexOf('.');
        String base = clip.filename.substring(0, Math.min(dot, 140)).replaceAll("[^a-zA-Z0-9_-]", "_");
        return day + (clip.isLocked ? "/Emergency/" : "/Normal/") + (clip.isFront ? "Front/" : "Rear/")
                + base + "-" + id(clip).substring(0, 20) + clip.filename.substring(dot);
    }

    boolean sent(ClipItem clip) throws IOException {
        connected();
        return receipts.contains(hash(targetId + id(clip)));
    }

    void sent(ClipItem clip, File verified, boolean remove) throws IOException {
        if (verified == null || !verified.equals(staged(clip))) throw new IOException("USB recording changed during upload.");
        String key = id(clip);
        String receipt = hash(targetId + key);
        if (!receipts.contains(receipt)) record(receipt);
        if (!remove || clip instanceof Export) return;
        File dir = verified.getParentFile();
        File marker = checked(new File(dir, ".ready"));
        if (!marker.isFile() || !verified.equals(staged(clip)) || !verified.delete())
            throw new IOException("Uploaded, but could not remove the managed USB copy.");
        ready.remove(key);
        marker.delete();
        dir.delete(); // only succeeds when empty
    }

    // Fixed-size FIFO of target + source hashes. Eviction can cause a WebDAV recheck, never deletion.
    private void loadReceipts() throws IOException {
        if (!journal.exists()) return;
        if (!journal.isFile() || journal.length() > 8L + HASH_LENGTH * MAX_RECEIPTS)
            throw new IOException("Invalid USB receipt file.");
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(journal)))) {
            if (in.readInt() != RECEIPT_MAGIC) throw new IOException("Invalid USB receipt file.");
            in.readInt(); // next write slot
            byte[] bytes = new byte[HASH_LENGTH];
            long count = (journal.length() - 8) / HASH_LENGTH;
            for (long i = 0; i < count; i++) {
                in.readFully(bytes);
                receipts.add(new String(bytes, StandardCharsets.US_ASCII));
            }
        }
    }

    private void record(String receipt) throws IOException {
        boolean fresh = checked(journal).createNewFile();
        if (!fresh && !journal.isFile()) throw new IOException("Invalid USB receipt file.");
        try (RandomAccessFile out = new RandomAccessFile(journal, "rw")) {
            if (fresh) {
                out.writeInt(RECEIPT_MAGIC);
                out.writeInt(0);
            }
            out.seek(0);
            if (out.readInt() != RECEIPT_MAGIC) throw new IOException("Invalid USB receipt file.");
            int slot = out.readInt();
            long offset = 8L + slot * HASH_LENGTH;
            if (slot < 0 || slot >= MAX_RECEIPTS || offset > out.length()) throw new IOException("Invalid USB receipt file.");
            if (out.length() >= offset + HASH_LENGTH) {
                out.seek(offset);
                byte[] old = new byte[HASH_LENGTH];
                out.readFully(old);
                receipts.remove(new String(old, StandardCharsets.US_ASCII));
            }
            out.seek(offset);
            out.write(receipt.getBytes(StandardCharsets.US_ASCII));
            out.seek(4);
            out.writeInt((slot + 1) % MAX_RECEIPTS);
            out.getFD().sync();
        }
        receipts.add(receipt);
    }
}
