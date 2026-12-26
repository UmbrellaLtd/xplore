package xplore;

import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import javax.swing.filechooser.FileSystemView;

/** Detects mounted drives; local disks are separated from network drives. */
final class Drives {
    record Drive(Path path, String type, long total, long free, boolean network) {}

    private static final Set<String> PSEUDO = Set.of("proc", "sysfs", "devtmpfs", "devpts", "tmpfs", "cgroup",
            "cgroup2", "pstore", "securityfs", "debugfs", "tracefs", "configfs", "fusectl", "mqueue", "hugetlbfs",
            "bpf", "autofs", "binfmt_misc", "overlay", "squashfs", "ramfs", "efivarfs", "nsfs", "rpc_pipefs",
            "selinuxfs", "devfs", "fdescfs", "fuse.gvfsd-fuse", "fuse.portal", "fuse.lxcfs");
    private static final Set<String> NETWORK = Set.of("nfs", "nfs4", "cifs", "smbfs", "smb3", "afs", "ncpfs",
            "fuse.sshfs", "davfs", "fuse.davfs", "glusterfs", "ceph", "lustre", "9p", "fuse.rclone", "fuse.s3fs",
            "fuse.gcsfuse");
    private static final List<String> IGNORED_PREFIXES = List.of("/snap", "/var/snap", "/run", "/sys", "/proc",
            "/dev", "/var/lib/docker", "/var/lib/containers");

    private Drives() {}

    static List<Drive> detect(boolean includeNetwork) {
        List<Drive> all = Files.isReadable(Path.of("/proc/mounts")) ? fromProcMounts() : fromRoots();
        List<Drive> out = new ArrayList<>();
        for (Drive d : all) if (includeNetwork || !d.network()) out.add(d);
        out.sort(Comparator.comparing(d -> d.path().toString()));
        return out;
    }

    private static List<Drive> fromProcMounts() {
        List<Drive> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        try {
            for (String line : Files.readAllLines(Path.of("/proc/mounts"))) {
                String[] f = line.split(" ");
                if (f.length < 3) continue;
                String mount = unescape(f[1]), type = f[2];
                if (PSEUDO.contains(type) || ignored(mount) || !seen.add(mount)) continue;
                boolean net = NETWORK.contains(type);
                if (!net && !f[0].startsWith("/")) continue; // non-device sources such as "none"
                add(out, Path.of(mount), type, net);
            }
        } catch (IOException | InvalidPathException ignored) {
        }
        return out;
    }

    private static List<Drive> fromRoots() {
        List<Drive> out = new ArrayList<>();
        FileSystemView fsv = FileSystemView.getFileSystemView();
        for (File r : File.listRoots()) {
            String desc = Objects.toString(fsv.getSystemTypeDescription(r), "");
            add(out, r.toPath(), "", desc.toLowerCase().contains("network"));
        }
        File volumes = new File("/Volumes"); // macOS
        File[] vols = volumes.listFiles(File::isDirectory);
        if (vols != null) for (File v : vols) add(out, v.toPath(), "", false);
        return out;
    }

    private static void add(List<Drive> out, Path p, String type, boolean network) {
        try {
            FileStore fs = Files.getFileStore(p);
            if (fs.getTotalSpace() <= 0) return;
            out.add(new Drive(p, type.isEmpty() ? fs.type() : type, fs.getTotalSpace(), fs.getUsableSpace(), network));
        } catch (IOException | RuntimeException ignored) {
        }
    }

    private static boolean ignored(String mount) {
        for (String p : IGNORED_PREFIXES) if (mount.equals(p) || mount.startsWith(p + "/")) return true;
        return false;
    }

    /** /proc/mounts escapes space, tab, newline and backslash as octal. */
    private static String unescape(String s) {
        if (s.indexOf('\\') < 0) return s;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 3 < s.length() && s.substring(i + 1, i + 4).matches("[0-7]{3}")) {
                sb.append((char) Integer.parseInt(s.substring(i + 1, i + 4), 8));
                i += 3;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
