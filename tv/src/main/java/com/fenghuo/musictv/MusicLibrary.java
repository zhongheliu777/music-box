package com.fenghuo.musictv;

import android.os.Environment;

import java.io.File;
import java.io.FilenameFilter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** 双音源曲库：上传目录(/sdcard/Music) + U盘(/mnt/usb/sda1)。 */
final class MusicLibrary {
    static final String UPLOAD_DIR =
            Environment.getExternalStorageDirectory().getAbsolutePath() + "/Music";
    static final String USB_DIR = "/mnt/usb/sda1";

    static final String AUDIO_EXT[] = {".mp3", ".m4a", ".aac", ".ogg", ".flac", ".wav", ".wma"};

    /** U盘可能挂到不同节点，逐个探测，找到第一个真正可写的位置。 */
    private static final String[] USB_CANDIDATES = {
            "/mnt/usb/sda1", "/mnt/usb/sda2", "/mnt/usb/sdb1",
            "/mnt/usbdisk", "/mnt/media_rw/sda1", "/storage/sda1"
    };

    private static String usbCache = null;
    private static long usbCacheAt = 0;

    /**
     * 物理外置卷(U盘)上的 app 私有目录，由 PlaybackService.onCreate 注入。
     * Context.getExternalFilesDirs(null) 第 2 项起是物理卡；sdcardfs 对该路径用 app uid
     * 映射，三方 app 可直接读写——这是唯一不依赖 root、不依赖授权弹窗的通用写法。
     * Android 4.4 已支持该 API（API 19）；无物理卡时返回 null，自动落到旧逻辑。
     */
    private static String[] appUsbDirs = null;
    static void initAppUsbDirs(android.content.Context ctx) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        try {
            File[] dirs = ctx.getExternalFilesDirs(null);
            if (dirs != null) {
                String internal = Environment.getExternalStorageDirectory().getAbsolutePath();
                for (File d : dirs) {
                    if (d == null) continue;
                    String p = d.getAbsolutePath();
                    // 跳过内部存储（第 1 项），只要物理卷
                    if (p.startsWith(internal)) continue;
                    if (!new File(p).exists() && !new File(p).mkdirs()) continue;
                    out.add(p);
                }
            }
        } catch (Throwable ignore) {}
        appUsbDirs = out.toArray(new String[0]);
        usbCache = null; usbCacheAt = 0;
        cacheAll = null; cacheAllAt = 0;
        android.util.Log.i("MusicLibrary", "appUsbDirs=" + java.util.Arrays.toString(appUsbDirs));
    }

    /** app 在物理 U 盘上的私有可写目录（0~N 个），供上传与扫描优先使用。 */
    static java.util.List<String> appUsbDirs() {
        java.util.List<String> out = new java.util.ArrayList<String>();
        if (appUsbDirs != null) for (String p : appUsbDirs) out.add(p);
        return out;
    }

    /** Android 6+ 把外置卷暴露成 /storage/XXXX-XXXX（FUSE/sdcardfs，带存储权限即可写）；
     *  /mnt/media_rw/... 是 vold 私有挂载点（uid=1023），普通 app 写不进。
     *  只挑形如 4 位-4 位（FAT 卷序列号）的目录，避开 emulated / self。 */
    static java.util.List<String> storageVolumes() {
        java.util.List<String> out = new java.util.ArrayList<String>();
        File[] fs = new File("/storage").listFiles();
        if (fs == null) return out;
        for (File f : fs) {
            String n = f.getName();
            if (!f.isDirectory()) continue;
            if ("emulated".equals(n) || "self".equals(n)) continue;
            if (n.length() < 9 || n.charAt(4) != '-') continue;
            out.add(f.getAbsolutePath());
        }
        return out;
    }

    /** 曲库列表缓存：状态轮询每秒都取一次数量，不能每次都扫盘。
     *  U 盘被反复扫描又慢又让劣质 U 盘发热，这里缓存 8 秒，上传/删除后立即失效。 */
    private static List<Track> cacheAll = null;
    private static long cacheAllAt = 0;
    private static final long CACHE_TTL_MS = 8000;

    static void invalidate() {
        cacheAll = null; cacheAllAt = 0;
        usbCache = null; usbCacheAt = 0;   // 拔插后立即重探测
    }

    /** U盘可能挂到不同节点，且 Android 4.4 的 canWrite() 常误报；
     *  这里用「真写一个探针文件」判断可写，结果缓存 5 秒，避免每次扫描都探测。 */
    static String usbDir() {
        long now = System.currentTimeMillis();
        if (usbCache != null && now - usbCacheAt < 30000) return usbCache;
        // 先把所有可能的挂载点都试一遍：盒子可能把 U 盘挂到 /mnt/usb/sda1、
        // /storage/usb、/mnt/media_rw/... 等不同位置，昨晚和今天可能就不一样。
        java.util.List<String> dirs = new java.util.ArrayList<String>();
        // 优先 app 在物理卡上的私有目录：sdcardfs 用 app uid 映射，必定可写，
        // 不依赖 root/授权弹窗。这是给别人用时唯一即插即写的通用路径。
        dirs.addAll(appUsbDirs());
        // Android 6+ 优先 /storage/XXXX-XXXX：这是 app 有权限直接写的用户视图；
        // /mnt/media_rw/... 是 vold 私有挂载点(uid=1023)，写不进只能当兜底。
        dirs.addAll(storageVolumes());
        dirs.addAll(HttpServer.usbMounts());
        for (String p : USB_CANDIDATES) if (!dirs.contains(p)) dirs.add(p);
        String found = null;
        for (String p : dirs) {
            File f = new File(p);
            if (f.isDirectory() && probeWritable(f)) { found = p; break; }
        }
        // vold 常把 U 盘挂成 uid=1023(media_rw)/gid=1023，普通 app 不在该组，
        // 挂载显示 rw 但 write 被拒。有 root 就 chmod 一次再试。
        if (found == null) {
            for (String p : dirs) {
                File f = new File(p);
                if (f.isDirectory() && chmodByRoot(f) && probeWritable(f)) { found = p; break; }
            }
        }
        if (found == null) {
            for (String p : dirs) {
                if (new File(p).isDirectory()) { found = p; break; }
            }
        }
        usbCache = found != null ? found : USB_DIR;
        usbCacheAt = now;
        return usbCache;
    }

    static boolean probeWritable(File dir) { return probeError(dir) == null; }

    /** 真写一个探针并返回错误原因；null = 可写。不要用 canWrite()，Android 4.4 常误报。 */
    static String probeError(File dir) {
        if (dir == null || !dir.isDirectory()) return "目录不存在";
        File probe = new File(dir, ".wb_probe_" + System.currentTimeMillis());
        try {
            java.io.FileOutputStream out = new java.io.FileOutputStream(probe);
            try { out.write(0); } finally { out.close(); }
            probe.delete();
            return null;
        } catch (Exception e) {
            probe.delete();
            return e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    /** 有 root 才执行 chmod 0777；返回是否成功。 */
    static boolean chmodByRoot(File dir) {
        try {
            String cmd = "su -c 'chmod 0777 \"" + dir.getAbsolutePath() + "\"'";
            Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c", cmd});
            try { p.getOutputStream().close(); } catch (Exception ignore) {}
            if (p.waitFor() != 0) return false;
            return probeWritable(dir);
        } catch (Exception e) { return false; }
    }

    static boolean hasRoot() {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c", "su -c id"});
            java.io.InputStream is = p.getInputStream();
            byte[] b = new byte[256];
            int n = is.read(b);
            p.destroy();
            return n > 0 && new String(b, 0, n).contains("uid=0");
        } catch (Exception e) { return false; }
    }

    /** 只允许访问两个曲库目录内的文件，防止路径穿越。 */
    static File safeFile(String path) {
        if (path == null || path.length() == 0) return null;
        try {
            File f = new File(path).getCanonicalFile();
            String cp = f.getAbsolutePath();
            String up = new File(UPLOAD_DIR).getCanonicalFile().getAbsolutePath();
            if (cp.equals(up) || cp.startsWith(up + File.separator)) return f;
            java.util.List<String> all = new java.util.ArrayList<String>();
            all.addAll(appUsbDirs());
            all.addAll(storageVolumes());
            all.addAll(HttpServer.usbMounts());
            for (String p : USB_CANDIDATES) if (!all.contains(p)) all.add(p);
            for (String p : all) {
                String d = new File(p).getCanonicalFile().getAbsolutePath();
                if (cp.equals(d) || cp.startsWith(d + File.separator)) return f;
            }
        } catch (Exception e) {}
        return null;
    }

    static final class Track {
        final String name;
        final String path;
        final String source; // "upload" | "usb"
        final long size;
        Track(String name, String path, String source, long size) {
            this.name = name;
            this.path = path;
            this.source = source;
            this.size = size;
        }
    }

    private static final FilenameFilter AUDIO_FILTER = new FilenameFilter() {
        @Override public boolean accept(File dir, String name) {
            String n = name.toLowerCase();
            for (String ext : AUDIO_EXT) if (n.endsWith(ext)) return true;
            return false;
        }
    };

    /** 扫描单个目录(仅一层)。 */
    static List<Track> scanDir(String dirPath, String source) {
        List<Track> out = new ArrayList<Track>();
        File dir = new File(dirPath);
        if (!dir.exists() || !dir.isDirectory()) return out;
        File[] files = dir.listFiles(AUDIO_FILTER);
        if (files == null) return out;
        for (File f : files) {
            if (f.isFile()) out.add(new Track(f.getName(), f.getAbsolutePath(), source, f.length()));
        }
        Collections.sort(out, new Comparator<Track>() {
            @Override public int compare(Track a, Track b) {
                return a.name.compareToIgnoreCase(b.name);
            }
        });
        return out;
    }

    /** 全部曲目：上传在前，U盘在后。带 8 秒缓存，避免状态轮询高频扫盘。 */
    static List<Track> all() {
        long now = System.currentTimeMillis();
        if (cacheAll != null && now - cacheAllAt < CACHE_TTL_MS) return cacheAll;
        List<Track> out = scanDir(UPLOAD_DIR, "upload");
        // U盘根目录（只读扫描 + app 私有目录可写）
        out.addAll(scanDir(usbDir(), "usb"));
        // app 在物理卡上的私有目录：上传落点，也要能播放
        for (String d : appUsbDirs()) {
            if (d.equals(usbDir())) continue;
            out.addAll(scanDir(d, "usb"));
        }
        cacheAll = out;
        cacheAllAt = now;
        return out;
    }

    /** 按路径找曲目。 */
    static Track find(String path) {
        for (Track t : all()) if (t.path.equals(path)) return t;
        return null;
    }

    static void ensureUploadDir() {
        new File(UPLOAD_DIR).mkdirs();
    }
}
