package com.fenghuo.musictv;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.IBinder;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.Charset;
import java.util.List;

/** 常驻播放服务：MediaPlayer + HTTP 服务 + 前台通知。 */
public class PlaybackService extends Service {
    public static final String ACTION_START = "com.fenghuo.musictv.START";
    private static final int NOTIF_ID = 1001;

    private MediaPlayer player;
    private AudioManager audioManager;
    private HttpServer http;
    private String currentPath = "";
    private boolean paused = false;
    /** 循环模式：0=列表循环，1=单曲循环，2=顺序播放（播完即停）。 */
    private int loopMode = 0;
    /** 播放倍速，1.0f = 原速。 */
    private float speed = 1.0f;
    private static final String PREF = "musictv_pref";
    private static final String PREF_FORCE_AV = "force_av";

    @Override public void onCreate() {
        super.onCreate();
        // 全局崩溃记录：Android 9+ 上服务一崩就要看堆栈，写文件方便取回
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override public void uncaughtException(Thread t, Throwable e) {
                try {
                    java.io.StringWriter sw = new java.io.StringWriter();
                    e.printStackTrace(new java.io.PrintWriter(sw));
                    FileOutputStream fo = openFileOutput("crash.txt", Context.MODE_PRIVATE);
                    fo.write(("thread=" + t.getName() + "\n" + sw.toString()).getBytes("UTF-8"));
                    fo.close();
                } catch (Exception ignore) {}
                android.os.Process.killProcess(android.os.Process.myPid());
            }
        });
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        MusicLibrary.ensureUploadDir();
        // 注入 app 在物理 U 盘上的私有目录（getExternalFilesDirs），无需 root 即可读写
        MusicLibrary.initAppUsbDirs(this);
        startForegroundCompat();
        http = new HttpServer(5678, api);
        http.start();
    }

    /** HTTP 请求线程没有 Looper，MediaPlayer 必须在主线程创建/操作；
     *  关键：主线程只发起 prepareAsync 后立即返回，绝不阻塞等待回调，否则自锁死。
     *  真正等待结果的，是调用本方法的 HTTP 请求线程。 */
    private String playOnMain(final String path) {
        final String[] out = new String[1];
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                try { playStart(path, out, done); }
                catch (Throwable t) {
                    java.io.StringWriter sw = new java.io.StringWriter();
                    t.printStackTrace(new java.io.PrintWriter(sw));
                    String stack = sw.toString();
                    try {
                        FileOutputStream fo = openFileOutput("crash.txt", Context.MODE_PRIVATE);
                        fo.write(("play:\n" + stack).getBytes("UTF-8"));
                        fo.close();
                    } catch (Exception ignore) {}
                    String line = "";
                    String[] ls = stack.split("\n");
                    for (String l : ls) if (l.contains("com.fenghuo.musictv")) { line = l.trim(); break; }
                    out[0] = err("播放异常:" + t + (line.length() > 0 ? " @" + line : ""));
                    done.countDown();
                }
            }
        });
        try {
            if (!done.await(15, java.util.concurrent.TimeUnit.SECONDS))
                return err("播放超时（MediaPlayer 未回调）");
        } catch (InterruptedException e) { return err("播放被中断"); }
        return out[0] == null ? err("播放无响应") : out[0];
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        if (http != null) http.stop();
        if (player != null) { try { player.release(); } catch (Exception e) {} player = null; }
        super.onDestroy();
    }

    private void startForegroundCompat() {
        Intent ni = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, ni,
                PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0));
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel("musictv", "音乐播放",
                    NotificationManager.IMPORTANCE_LOW);
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(ch);
            b = new Notification.Builder(this, "musictv");
        } else {
            b = new Notification.Builder(this);
        }
        Notification n = b.setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("音乐服务运行中")
                .setContentText("HTTP 控制端口 5678")
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        startForeground(NOTIF_ID, n);
    }

    // ---- API 实现 ----
    private final HttpServer.Api api = new HttpServer.Api() {
        @Override public String status() {
            StringBuilder sb = new StringBuilder();
            sb.append("{\"playing\":").append(player != null && player.isPlaying());
            sb.append(",\"paused\":").append(paused);
            sb.append(",\"path\":\"").append(esc(currentPath)).append("\"");
            sb.append(",\"position\":").append(player != null ? player.getCurrentPosition() : 0);
            sb.append(",\"duration\":").append(player != null ? player.getDuration() : 0);
            sb.append(",\"volume\":").append(volPercent());
            sb.append(",\"count\":").append(MusicLibrary.all().size());
            sb.append(",\"loop\":").append(loopMode);
            sb.append(",\"speed\":").append(Math.round(speed * 100));
            sb.append(",\"sdk\":").append(Build.VERSION.SDK_INT);
            sb.append(",\"speedok\":").append(Build.VERSION.SDK_INT >= 23);
            sb.append("}");
            return sb.toString();
        }

        @Override public String list() {
            StringBuilder sb = new StringBuilder("{\"tracks\":[");
            List<MusicLibrary.Track> tracks = MusicLibrary.all();
            for (int i = 0; i < tracks.size(); i++) {
                MusicLibrary.Track t = tracks.get(i);
                if (i > 0) sb.append(",");
                sb.append("{\"name\":\"").append(esc(t.name)).append("\"");
                sb.append(",\"path\":\"").append(esc(t.path)).append("\"");
                sb.append(",\"source\":\"").append(t.source).append("\"");
                sb.append(",\"size\":").append(t.size).append("}");
            }
            sb.append("]}");
            return sb.toString();
        }

        @Override public String action(String act, String path, int index, int value) {
            if ("play".equals(act)) {
                if (path != null && path.length() > 0) return playOnMain(path);
                List<MusicLibrary.Track> ts = MusicLibrary.all();
                if (ts.isEmpty()) return err("曲库为空");
                return playOnMain(ts.get(0).path);
            } else if ("pause".equals(act)) {
                if (player != null && player.isPlaying()) { player.pause(); paused = true; }
                return ok();
            } else if ("resume".equals(act)) {
                if (player != null && !player.isPlaying()) { player.start(); paused = false; }
                return ok();
            } else if ("stop".equals(act)) {
                if (player != null) { player.stop(); player.reset(); }
                paused = false;
                currentPath = "";
                return ok();
            } else if ("next".equals(act) || "prev".equals(act)) {
                return skipOnMain("next".equals(act) ? 1 : -1);
            } else if ("seek".equals(act)) {
                if (player != null && value >= 0) { player.seekTo(value * 1000); return ok(); }
                return err("未播放");
            } else if ("volume".equals(act)) {
                setVolPercent(value);
                return ok();
            } else if ("loop".equals(act)) {
                loopMode = (loopMode + 1) % 3;
                applyLoop();
                return "{\"ok\":true,\"loop\":" + loopMode + "}";
            } else if ("speed".equals(act)) {
                if (value > 0) {
                    speed = value / 100f;
                    // MediaPlayer 必须在创建它的主线程操作；HTTP 线程直接调 setPlaybackParams
                    // 在 Android 9 上会静默失败（异常被吞），导致倍速设了没反应。
                    new android.os.Handler(getMainLooper()).post(new Runnable() {
                        @Override public void run() { applySpeed(); }
                    });
                }
                return "{\"ok\":true,\"speed\":" + Math.round(speed * 100) + "}";
            }
            return err("未知动作:" + act);
        }

        @Override public String net() {
            StringBuilder sb = new StringBuilder();
            sb.append("{\"ip\":\"").append(esc(HttpServer.localIp())).append("\"");
            sb.append(",\"port\":5678}");
            return sb.toString();
        }

        @Override public String delete(String name) {
            if (name == null || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0)
                return err("非法文件名");
            File f = new File(MusicLibrary.UPLOAD_DIR, name);
            if (f.exists() && f.delete()) return ok();
            return err("删除失败");
        }

        @Override public String deletePath(String path) {
            File f = MusicLibrary.safeFile(path);
            if (f == null) return err("只允许删除曲库内的歌曲");
            if (!f.isFile()) return err("文件不存在");
            if (path.equals(currentPath)) {
                if (player != null) { try { player.stop(); player.reset(); } catch (Exception e) {} }
                paused = false;
                currentPath = "";
            }
            // 同名歌词一并删除
            String n = f.getName();
            int dot = n.lastIndexOf('.');
            if (dot > 0) {
                File lrc = new File(f.getParentFile(), n.substring(0, dot) + ".lrc");
                if (lrc.isFile()) lrc.delete();
            }
            boolean ok = f.delete();
            if (ok) MusicLibrary.invalidate(); // 删除后立即刷新缓存
            return ok ? ok() : err("删除失败(文件可能只读)");
        }

        @Override public String rename(String path, String name) {
            if (path == null || name == null || name.trim().length() == 0)
                return err("参数不完整");
            if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf("..") >= 0)
                return err("新文件名非法");
            File src = MusicLibrary.safeFile(path);
            // 只允许重命名两个音源目录下的文件，防止路径穿越
            if (src == null) return err("只允许重命名曲库内的歌曲");
            String parent = src.getParent();
            if (!src.exists()) return err("文件不存在");
            // 保留原扩展名；用户输入不含扩展名时自动补上
            String nn = name.trim();
            String dot = "";
            int di = src.getName().lastIndexOf('.');
            if (di > 0) dot = src.getName().substring(di);
            if (nn.lastIndexOf('.') <= 0) nn = nn + dot;
            File dst = new File(parent, nn);
            if (dst.exists() && !dst.equals(src)) return err("同名文件已存在");
            if (src.renameTo(dst)) {
                if (path.equals(currentPath)) currentPath = dst.getAbsolutePath();
                MusicLibrary.invalidate(); // 重命名后立即刷新缓存
                return ok();
            }
            return err("重命名失败(文件可能只读)");
        }

        @Override public String audio(String cmd) {
            // 强制 AV 功能已停用：现在走 HDMI 音频输出，不再改音频路由。
            return "{\"ok\":true,\"forceAv\":false,\"detail\":\"强制AV已停用\"}";
        }

        @Override public File streamFile(String path) { return MusicLibrary.safeFile(path); }

        @Override public File coverFile(String path) { return CoverArt.cover(MusicLibrary.safeFile(path)); }

        @Override public String crashLog() {
            try {
                FileInputStream in = openFileInput("crash.txt");
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                in.close();
                return "{\"ok\":true,\"text\":\"" + esc(new String(bos.toByteArray(), "UTF-8")) + "\"}";
            } catch (Exception e) {
                return "{\"ok\":true,\"text\":\"\"}";
            }
        }

        @Override public String meta(String path) {
            File f = MusicLibrary.safeFile(path);
            String[] m = f == null ? new String[]{"", ""} : CoverArt.meta(f);
            return "{\"ok\":true,\"title\":\"" + esc(m[0]) + "\",\"artist\":\"" + esc(m[1]) + "\"}";
        }

        @Override public String copyToUsb(String path) {
            File src = MusicLibrary.safeFile(path);
            if (src == null || !src.isFile()) return err("源文件不存在");
            String usb = MusicLibrary.usbDir();
            File dir = new File(usb);
            File dst = new File(dir, src.getName());
            if (dst.exists()) return err("U盘已有同名文件");
            // 1) Java 流直写
            try {
                java.io.FileInputStream in = new java.io.FileInputStream(src);
                java.io.FileOutputStream out = new java.io.FileOutputStream(dst);
                try {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                } finally { in.close(); out.close(); }
                MusicLibrary.invalidate();
                return "{\"ok\":true,\"msg\":\"已写入 " + esc(dst.getAbsolutePath()) + "\"}";
            } catch (Exception e) {}
            // 2) Java 写不了就试 shell cp。shell 与 app 同 uid，成功与否取决于盒子挂载策略。
            if (dst.exists()) dst.delete();
            try {
                Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c",
                        "cp \"" + src.getAbsolutePath() + "\" \"" + dst.getAbsolutePath() + "\""});
                int code = p.waitFor();
                if (code == 0 && dst.isFile() && dst.length() > 0) {
                    MusicLibrary.invalidate();
                    return "{\"ok\":true,\"msg\":\"已用 shell 复制到 " + esc(dst.getAbsolutePath()) + "\"}";
                }
                java.io.InputStream es = p.getErrorStream();
                String emsg = "";
                if (es != null) {
                    byte[] b = new byte[512];
                    int n = es.read(b);
                    if (n > 0) emsg = new String(b, 0, n).trim();
                }
                return err("shell cp 失败(" + code + "):" + emsg);
            } catch (Exception e) {
                return err("复制失败:" + e.getMessage());
            }
        }

        /** 真实写一次探针并列出各目录曲目数，用于判断 U 盘到底能不能写、歌到底在哪。 */
        @Override public String fsInfo() {
            StringBuilder sb = new StringBuilder("{\"ok\":true,\"dirs\":[");
            java.util.List<String> ds = new java.util.ArrayList<String>(HttpServer.usbMounts());
            // 把 app 在物理卡上的私有目录放最前：这才是真正可写的 U 盘落点
            for (String p : MusicLibrary.appUsbDirs()) if (!ds.contains(p)) ds.add(0, p);
            for (String p : new String[]{"/storage/sda1", "/mnt/usb/sda1", "/mnt/sdcard", "/sdcard"})
                if (!ds.contains(p)) ds.add(p);
            java.io.File upload = new java.io.File(MusicLibrary.UPLOAD_DIR);
            ds.add(upload.getAbsolutePath());
            boolean first = true;
            for (String p : ds) {
                File d = new File(p);
                int mp3 = 0;
                File[] fs = d.listFiles();
                if (fs != null) for (File f : fs)
                    if (f.getName().toLowerCase(java.util.Locale.US).endsWith(".mp3")) mp3++;
                String e = d.isDirectory() ? MusicLibrary.probeError(d) : "不存在";
                if (!first) sb.append(",");
                first = false;
                sb.append("{\"p\":\"").append(esc(p)).append("\"")
                        .append(",\"w\":").append(e == null)
                        .append(",\"e\":\"").append(esc(e == null ? "" : e))
                        .append(",\"mp3\":").append(mp3).append("}");
            }
            sb.append("]}");
            return sb.toString();
        }

        /** U盘诊断：挂载行/是否存在/真实可写/剩余空间/曲目数。 */
        @Override public String usbInfo() {
            String chosen = MusicLibrary.usbDir();
            File dir = new File(chosen);
            String mount = HttpServer.mountLine(dir.getAbsolutePath());
            boolean exists = dir.isDirectory();
            String err = exists ? MusicLibrary.probeError(dir) : "目录不存在";
            boolean writable = err == null;
            int count = 0;
            for (MusicLibrary.Track t : MusicLibrary.all()) if ("usb".equals(t.source)) count++;
            StringBuilder sb = new StringBuilder("{");
            sb.append("\"ok\":true");
            sb.append(",\"path\":\"").append(esc(chosen)).append("\"");
            sb.append(",\"exists\":").append(exists);
            sb.append(",\"writable\":").append(writable);
            sb.append(",\"error\":\"").append(esc(err == null ? "" : err)).append("\"");
            sb.append(",\"root\":").append(MusicLibrary.hasRoot());
            boolean perm = true;
            if (Build.VERSION.SDK_INT >= 23) {
                try {
                    perm = checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                            == android.content.pm.PackageManager.PERMISSION_GRANTED;
                } catch (Exception e) {}
            }
            sb.append(",\"perm\":").append(perm);
            sb.append(",\"free\":").append(dir.getUsableSpace());
            sb.append(",\"total\":").append(dir.getTotalSpace());
            sb.append(",\"tracks\":").append(count);
            sb.append(",\"mount\":\"").append(esc(mount == null ? "未找到挂载行(可能未插好)" : mount)).append("\"");
            sb.append(",\"candidates\":[");
            java.util.List<String> ds = new java.util.ArrayList<String>();
            for (String p : MusicLibrary.appUsbDirs()) if (!ds.contains(p)) ds.add(p);
            for (String p : MusicLibrary.storageVolumes()) if (!ds.contains(p)) ds.add(p);
            for (String p : HttpServer.usbMounts()) if (!ds.contains(p)) ds.add(p);
            for (String p : new String[]{"/mnt/usb/sda1", "/mnt/usb/sda2", "/mnt/usb/sdb1",
                    "/mnt/usbdisk", "/mnt/media_rw/sda1", "/storage/sda1"})
                if (!ds.contains(p)) ds.add(p);
            for (int i = 0; i < ds.size(); i++) {
                if (i > 0) sb.append(",");
                File f = new File(ds.get(i));
                String e = f.isDirectory() ? MusicLibrary.probeError(f) : "不存在";
                sb.append("{\"p\":\"").append(esc(ds.get(i))).append("\"")
                        .append(",\"w\":").append(e == null)
                        .append(",\"e\":\"").append(esc(e == null ? "" : e)).append("\"}");
            }
            sb.append("]}");
            return sb.toString();
        }

        @Override public String saveAsset(String path, String kind, byte[] data) {
            File song = MusicLibrary.safeFile(path);
            if (song == null) return err("歌曲不在曲库内");
            String name = song.getName();
            int dot = name.lastIndexOf('.');
            String base = dot > 0 ? name.substring(0, dot) : name;
            // 封面写「歌曲同名图」而不是共享的 cover.jpg，否则同目录所有歌都用同一张封面。
            // 网易云封面常是 PNG，按真实格式决定后缀。
            boolean png = data.length > 4 && data[0] == (byte) 0x89 && data[1] == 'P'
                    && data[2] == 'N' && data[3] == 'G';
            String target = "cover".equals(kind) ? base + (png ? ".png" : ".jpg") : base + ".lrc";
            File dst = new File(song.getParentFile(), target);
            try {
                FileOutputStream out = new FileOutputStream(dst);
                out.write(data);
                out.close();
                return "{\"ok\":true,\"path\":\"" + esc(dst.getAbsolutePath())
                        + "\",\"size\":" + data.length + "}";
            } catch (Exception e) {
                return err("写入失败:" + e.getMessage());
            }
        }

        @Override public String lyricText(String path) {
            File song = MusicLibrary.safeFile(path);
            if (song == null) return null;
            String n = song.getName();
            int dot = n.lastIndexOf('.');
            String base = dot > 0 ? n.substring(0, dot) : n;
            File lrc = new File(song.getParentFile(), base + ".lrc");
            if (lrc.isFile() && lrc.canRead()) {
                String text = decodeText(lrc);
                if (text != null && text.length() > 0) return text;
            }
            File cn = new File(song.getParentFile(), base + ".lrc.txt");
            return cn.isFile() && cn.canRead() ? decodeText(cn) : null;
        }

        @Override public void toast(final String msg) {
            // HTTP 请求线程没有 Looper，直接 Toast 会抛
            // "Can't create handler inside thread that has not called Looper.prepare()"，
            // 导致文件已写入、客户端却收到失败。必须 post 到主线程。
            new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                @Override public void run() {
                    try { Toast.makeText(PlaybackService.this, msg, Toast.LENGTH_SHORT).show(); }
                    catch (Exception ignore) {}
                }
            });
        }
    };

    /** 歌词/文本：优先 UTF-8，失败再按 GBK 解码，兼容下载来的老歌词。 */
    private static String decodeText(File f) {
        try {
            FileInputStream in = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0 && bos.size() < 512 * 1024) bos.write(buf, 0, n);
            } finally { in.close(); }
            byte[] b = bos.toByteArray();
            int off = 0;
            if (b.length >= 3 && (b[0] & 0xFF) == 0xEF && (b[1] & 0xFF) == 0xBB && (b[2] & 0xFF) == 0xBF) off = 3;
            CharsetDecoder dec = Charset.forName("UTF-8").newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT);
            try { return dec.decode(java.nio.ByteBuffer.wrap(b, off, b.length - off)).toString(); }
            catch (Exception e) { return new String(b, off, b.length - off, "GBK"); }
        } catch (Exception e) { return null; }
    }

    /** 必须在主线程调用。发起 prepareAsync 后立即返回，绝不在此阻塞——
     *  否则 OnPrepared 回调排队在主线程后面，永远得不到执行，形成自锁。
     *  结果通过 out[0] 回填，done 在回调里 countDown，由等待方（HTTP/调用线程）收取。 */
    private void playStart(final String path, final String[] out,
                           final java.util.concurrent.CountDownLatch done) {
        startInternal(path, out, done, false);
    }

    /** safe=true 为安全模式：legacy 音频流类型、不设变速/循环，用来救活解码初始化失败的机器。 */
    private void startInternal(final String path, final String[] out,
                               final java.util.concurrent.CountDownLatch done, final boolean safe) {
        MusicLibrary.Track t = MusicLibrary.find(path);
        if (t == null && !new java.io.File(path).exists()) {
            out[0] = err("文件不存在");
            done.countDown();
            return;
        }
        try {
            if (player != null) {
                try { player.reset(); } catch (Exception ignore) {}
                player.release();
            }
            player = new MediaPlayer();
            // Android 5.0+ 用 AudioAttributes；旧 setAudioStreamType 在部分 9.x ROM 抛 IllegalStateException。
            // 不再加 FLAG_AUDIBILITY_ENFORCED（对 USAGE_MEDIA 属误用，可能影响音量/路由）。
            if (!safe && Build.VERSION.SDK_INT >= 21) {
                player.setAudioAttributes(new android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build());
            } else {
                player.setAudioStreamType(AudioManager.STREAM_MUSIC);
            }
            player.setDataSource(path);
            player.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override public void onPrepared(MediaPlayer mp) {
                    try {
                        // 先 start：部分盒子 AudioTrack 初始化对调用顺序敏感，
                        // 先设 PlaybackParams/loop 会在 start 前触发 native 错误(-38)。
                        mp.start();
                        if (!safe) {
                            try { mp.setLooping(loopMode == 1); } catch (Exception ignore) {}
                            applySpeedInternal(mp);
                        }
                        currentPath = path;
                        paused = false;
                        out[0] = ok();
                    } catch (Throwable e) {
                        out[0] = err("启动失败:" + e);
                    } finally { done.countDown(); }
                }
            });
            player.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override public boolean onError(MediaPlayer mp, int what, int extra) {
                    // what=-38 = native ENOSYS：盒子音频链路不支持当前参数组合(AudioAttributes/变速)。
                    // 首次失败自动降级到安全模式重试一次：legacy 流类型、不设变速与循环。
                    if (!safe && what == -38) {
                        try { mp.reset(); } catch (Exception ignore) {}
                        startInternal(path, out, done, true);
                        return true;
                    }
                    out[0] = err("解码失败(what=" + what + ",extra=" + extra + ")"
                            + (safe ? "，安全模式仍失败：盒子音频输出不支持该文件/通道" : ""));
                    done.countDown();
                    return true;
                }
            });
            // 播完顺延：本回调已在主线程，直接发起下一首（playStart 非阻塞），不能再等待。
            player.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override public void onCompletion(MediaPlayer mp) {
                    if (!path.equals(currentPath)) return;
                    if (loopMode == 2) { paused = true; return; }
                    new android.os.Handler(getMainLooper()).postDelayed(new Runnable() {
                        @Override public void run() {
                            if (path.equals(currentPath))
                                skipStart(1, new String[1],
                                        new java.util.concurrent.CountDownLatch(1));
                        }
                    }, 200);
                }
            });
            player.prepareAsync();
        } catch (Exception e) {
            out[0] = err("播放失败:" + e);
            done.countDown();
        }
    }

    private void applyLoop() {
        if (player == null) return;
        try { player.setLooping(loopMode == 1); } catch (Exception ignore) {}
    }

    private void applySpeed() {
        if (player == null) return;
        applySpeedInternal(player);
    }

    /** API 23+ 才支持变速；低版本静默忽略，避免崩溃。
     *  1.0x 时绝不调用 setPlaybackParams：部分盒子音频链路不支持，native 返回 -38(ENOSYS)，
     *  会把本来能播的歌直接报成「解码失败」。 */
    private void applySpeedInternal(MediaPlayer mp) {
        if (mp == null || Build.VERSION.SDK_INT < 23) return;
        if (Math.abs(speed - 1.0f) < 0.001f) return;
        try {
            // 用新建 PlaybackParams 而非 getPlaybackParams()：后者在部分盒子 ROM 上
            // 返回的对象 setSpeed 静默无效，导致倍速设了没反应。
            android.media.PlaybackParams pp = new android.media.PlaybackParams();
            pp.setSpeed(speed);
            mp.setPlaybackParams(pp);
        } catch (Throwable t) {
            // 记下真实异常，方便从 /api/crash 判断是 ROM 不支持还是调用方式问题
            try {
                java.io.StringWriter sw = new java.io.StringWriter();
                t.printStackTrace(new java.io.PrintWriter(sw));
                FileOutputStream fo = openFileOutput("crash.txt", Context.MODE_PRIVATE);
                fo.write(("speed(speed=" + speed + "):\n" + sw.toString()).getBytes("UTF-8"));
                fo.close();
            } catch (Exception ignore) {}
        }
    }

    /** 必须在主线程调用，非阻塞：算出目标曲目后交给 playStart，结果由等待方收取。 */
    private void skipStart(int dir, String[] out, java.util.concurrent.CountDownLatch done) {
        List<MusicLibrary.Track> ts = MusicLibrary.all();
        if (ts.isEmpty()) { out[0] = err("曲库为空"); done.countDown(); return; }
        int idx = -1;
        for (int i = 0; i < ts.size(); i++) if (ts.get(i).path.equals(currentPath)) { idx = i; break; }
        idx = (idx + dir + ts.size()) % ts.size();
        playStart(ts.get(idx).path, out, done);
    }

    /** HTTP 线程调用：主线程只发起切歌，本线程等待结果，避免主线程自锁。 */
    private String skipOnMain(final int dir) {
        final String[] out = new String[1];
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                try { skipStart(dir, out, latch); }
                catch (Throwable t) { out[0] = err("切歌异常:" + t); latch.countDown(); }
            }
        });
        try {
            if (!latch.await(15, java.util.concurrent.TimeUnit.SECONDS))
                return err("切歌超时（MediaPlayer 未回调）");
        } catch (InterruptedException e) { return err("切歌被中断"); }
        return out[0] == null ? err("切歌无响应") : out[0];
    }

    private int volPercent() {
        int cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
        int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        return max > 0 ? cur * 100 / max : 0;
    }

    private void setVolPercent(int pct) {
        int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        int v = Math.max(0, Math.min(max, max * pct / 100));
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0);
    }

    private static String ok() { return "{\"ok\":true}"; }
    private static String err(String m) { return "{\"ok\":false,\"error\":\"" + esc(m) + "\"}"; }
    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ");
    }
}
