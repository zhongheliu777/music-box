package com.fenghuo.musictv;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.util.Enumeration;
import java.util.Locale;
import java.util.Map;
import java.util.HashMap;

/** 极简 HTTP 服务：每请求独立线程，零第三方依赖，全程字节流。 */
final class HttpServer {
    /** 协议版本：3 = 块读上传(快)/封面/歌词写入/流式播放。手机端据此提示"电视端要更新"。 */
    static final int PROTOCOL_VERSION = 3;
    /** 应用版本名：必须与 tv/build.gradle 的 versionName 保持一致，每次发版同步更新。 */
    static final String APP_VERSION = "1.26";

    interface Api {
        String status();
        String list();
        String action(String act, String path, int index, int value);
        String net();
        String delete(String name);
        String deletePath(String path);
        String rename(String path, String name);
        String audio(String cmd);
        /** 流播放/歌词：返回白名单内的文件；非法路径返回 null。 */
        File streamFile(String path);
        String lyricText(String path);
        /** 封面文件（同名图片或 MP3 内嵌提取），没有返回 null。 */
        File coverFile(String path);
        /** MP3 内嵌的 ID3 标题/歌手，文件名写错时用它搜歌词。 */
        String meta(String path);
        /** U盘诊断：挂载点 / 挂载参数 / 可写性 / 剩余空间 / 曲库数量。 */
        String usbInfo();
        /** 文件系统诊断：各目录真实写探针结果与 mp3 数量。 */
        String fsInfo();
        /** 写入同名资源：kind=lyric 写 .lrc，kind=cover 写 cover.jpg。 */
        String saveAsset(String path, String kind, byte[] data);
        /** 把内部存储的歌复制到 U 盘：先 Java 流，失败再用 shell cp。 */
        String copyToUsb(String path);
        /** 崩溃堆栈（服务异常时写入 crash.txt）。 */
        String crashLog();
        void toast(String msg);
    }

    private final int port;
    private final Api api;
    private ServerSocket server;
    private volatile boolean running;

    HttpServer(int port, Api api) { this.port = port; this.api = api; }

    void start() {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    server = new ServerSocket(port);
                    server.setReuseAddress(true);
                    running = true;
                    while (running) {
                        final Socket s = server.accept();
                        new Thread(new Runnable() {
                            @Override public void run() { handle(s); }
                        }, "http-req").start();
                    }
                } catch (IOException e) { running = false; }
            }
        }, "http-accept").start();
    }

    void stop() {
        running = false;
        if (server != null) { try { server.close(); } catch (IOException e) {} }
    }

    private void handle(Socket s) {
        try {
            s.setSoTimeout(120000);
            // 关键：原始 socket 逐字节读会触发大量系统调用，2MB 音频要几分钟；
            // 包一层缓冲后上传提速一个数量级。
            CountingInputStream in = new CountingInputStream(
                    new BufferedInputStream(s.getInputStream(), 16384));
            String requestLine = readLine(in);
            if (requestLine == null) { s.close(); return; }
            String[] parts = requestLine.split(" ");
            String method = parts.length > 0 ? parts[0] : "GET";
            String uri = parts.length > 1 ? parts[1] : "/";

            Map<String, String> headers = new HashMap<String, String>();
            String line;
            while ((line = readLine(in)) != null && line.length() > 0) {
                int c = line.indexOf(':');
                if (c > 0) headers.put(line.substring(0, c).trim().toLowerCase(Locale.US),
                        line.substring(c + 1).trim());
            }

            String path = uri.split("\\?")[0];
            Map<String, String> q = parseQuery(uri.contains("?") ? uri.substring(uri.indexOf('?') + 1) : "");

            // 音频流与歌词不走 JSON，直接写原始字节
            if ("/api/stream".equals(path)) { serveStream(s, q.get("path"), headers.get("range")); return; }
            if ("/api/lyric".equals(path)) { serveLyric(s, q.get("path")); return; }
            if ("/api/cover".equals(path)) { serveCover(s, q.get("path")); return; }
            // 保存歌词/封面：body 是原始字节，走独立分支，不进 JSON
            if ("POST".equals(method) && "/api/saveAsset".equals(path)) {
                int len = parseInt(headers.get("content-length"), -1);
                byte[] data = len > 0 && len <= 4 * 1024 * 1024 ? readExact(in, len) : null;
                sendJson(s, data == null
                        ? "{\"ok\":false,\"error\":\"资源为空或过大\"}"
                        : api.saveAsset(q.get("path"), q.get("kind"), data));
                return;
            }

            String ctype = headers.get("content-type");
            String body = "";
            if (ctype != null && ctype.toLowerCase(Locale.US).startsWith("multipart/form-data")) {
                String boundary = extractBoundary(ctype);
                // 20MB 以上的歌在 2.4G/热点下可能传好几分钟，120 秒超时会把连接掐断，
                // 手机上就表现为「Broken pipe」。上传期间放宽到 10 分钟。
                try { s.setSoTimeout(600000); } catch (Exception ignore) {}
                // target=usb 传到U盘，否则传到内部存储
                String target = q.get("target");
                UploadResult ur = readMultipart(in, boundary, target,
                        parseInt(headers.get("content-length"), -1));
                if (ur != null && ur.error != null) {
                    body = "{\"ok\":false,\"error\":\"" + esc(ur.error) + "\"}";
                } else if (ur != null) {
                    String actualTarget = ur.source == null ? "internal" : ur.source;
                    body = "{\"ok\":true,\"name\":\"" + esc(ur.name) + "\",\"size\":" + ur.size
                            + ",\"target\":\"" + actualTarget + "\""
                            + ",\"fallback\":" + ur.fallback + "}";
                    try {
                        api.toast(ur.fallback
                                ? "U盘不可写，已存到内部存储:" + ur.name
                                : "收到音乐(" + (ur.source == null ? "内存" : "U盘") + "):" + ur.name);
                    } catch (Exception ignore) {}
                } else body = "{\"ok\":false,\"error\":\"上传失败:传输中断或格式错误(请用固定长度上传)\"}";
            }

            String resp = dispatch(method, path, q, body);
            sendJson(s, resp);
        } catch (Exception e) {
            try { sendJson(s, "{\"ok\":false,\"error\":\"" + esc(e.getMessage()) + "\"}"); } catch (Exception ignore) {}
        } finally {
            // 关键：大响应（封面/音频流）写完后如果直接 close，内核可能发 RST，
            // 客户端就会报 "unexpected end of stream"。先 shutdownOutput 让 FIN 排在数据之后。
            try { s.shutdownOutput(); } catch (Exception ignore) {}
            try { s.close(); } catch (IOException e) {}
        }
    }

    private String dispatch(String method, String path, Map<String, String> q, String body) {
        try {
            if ("GET".equals(method)) {
                if ("/api/status".equals(path)) return api.status();
                if ("/api/music".equals(path)) return api.list();
                if ("/api/net".equals(path)) return api.net();
                if ("/api/ping".equals(path))
                    return "{\"ok\":true,\"ver\":" + PROTOCOL_VERSION
                            + ",\"name\":\"" + APP_VERSION + "\""
                            + ",\"fastUpload\":" + (PROTOCOL_VERSION >= 3) + "}";
                if ("/api/meta".equals(path)) return api.meta(q.get("path"));
                if ("/api/audio".equals(path)) return api.audio(q.get("cmd") == null ? "probe" : q.get("cmd"));
                // U 盘诊断：挂载行、是否可写、剩余空间，手机端直接展示
                if ("/api/usb".equals(path)) return api.usbInfo();
                if ("/api/fs".equals(path)) return api.fsInfo();
                if ("/api/crash".equals(path)) return api.crashLog();
                // 浏览器直接点链接也要能用，GET 同样支持安全弹出
                if ("/api/eject".equals(path)) return UsbEject.json(UsbEject.eject());
                if ("/api/copy2usb".equals(path)) return api.copyToUsb(q.get("path"));
            } else if ("POST".equals(method)) {
                if ("/api/eject".equals(path)) return UsbEject.json(UsbEject.eject());
                if ("/api/action".equals(path)) {
                    String act = q.get("action");
                    String p = q.get("path");
                    int idx = parseInt(q.get("index"), -1);
                    int val = parseInt(q.get("value"), 0);
                    return api.action(act, p, idx, val);
                }
                if ("/api/rename".equals(path)) return api.rename(q.get("path"), q.get("name"));
                if ("/api/music".equals(path)) return body;
            } else if ("DELETE".equals(method)) {
                if ("/api/music".equals(path)) {
                    String full = q.get("path");
                    if (full != null && full.length() > 0) return api.deletePath(full);
                    return api.delete(q.get("name"));
                }
            }
            return "{\"ok\":false,\"error\":\"404\"}";
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"" + esc(e.getMessage()) + "\"}";
        }
    }

    /** 逐字节读一行(ISO-8859-1)，不预读 body 字节。 */
    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) >= 0) {
            if (b == '\n') break;
            if (b != '\r') buf.write(b);
            if (buf.size() > 16384) break;
        }
        if (b < 0 && buf.size() == 0) return null;
        return buf.toString("ISO-8859-1");
    }

    static final class UploadResult { String name; long size; String source; String error; boolean fallback; }

    /** 记下 socket 已经读走的字节数，失败时把剩余请求体读干净再回错误。 */
    static final class CountingInputStream extends java.io.FilterInputStream {
        long count;
        CountingInputStream(InputStream in) { super(in); }
        @Override public int read() throws IOException {
            int b = super.read(); if (b >= 0) count++; return b;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            int n = super.read(b, off, len); if (n > 0) count += n; return n;
        }
    }

    /** 服务端若提前关闭连接，客户端会收到 Broken pipe 且读不到真实错误；先 drain 再回。 */
    private static void drain(InputStream in, long remain) {
        if (remain <= 0) return;
        byte[] buf = new byte[8192];
        try {
            while (remain > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, remain));
                if (n < 0) break;
                remain -= n;
            }
        } catch (Exception ignore) {}
    }

    /** 从 /proc/mounts 和 mount 命令里找出包含该目录的那一行（含文件系统类型与挂载参数）。 */
    static String mountLine(String dir) {
        StringBuilder all = new StringBuilder();
        String[] files = {"/proc/mounts", "/proc/self/mounts"};
        for (String f : files) {
            try {
                java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader(f));
                try {
                    String l;
                    while ((l = br.readLine()) != null) all.append(l).append('\n');
                } finally { br.close(); }
            } catch (Exception ignore) {}
        }
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/mount"});
            java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream()));
            try {
                String l;
                while ((l = br.readLine()) != null) all.append(l).append('\n');
            } finally { br.close(); }
            try { p.waitFor(); } catch (InterruptedException ignore) {}
        } catch (Exception ignore) {}
        String text = all.toString();
        // 只看包含目标挂载点的行，避免别的 ro 挂载干扰判断
        String[] lines = text.split("\n");
        for (String l : lines) {
            if (l.contains(dir)) return l.trim();
        }
        return null;
    }

    /** 从 mount 输出里列出所有可能是 U 盘的挂载路径（vfat/exfat/fuse/FAT）。 */
    static java.util.List<String> usbMounts() {
        java.util.List<String> out = new java.util.ArrayList<String>();
        StringBuilder all = new StringBuilder();
        String[] files = {"/proc/mounts", "/proc/self/mounts"};
        for (String f : files) {
            try {
                java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader(f));
                try {
                    String l;
                    while ((l = br.readLine()) != null) all.append(l).append('\n');
                } finally { br.close(); }
            } catch (Exception ignore) {}
        }
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/mount"});
            java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream()));
            try {
                String l;
                while ((l = br.readLine()) != null) all.append(l).append('\n');
            } finally { br.close(); }
            try { p.waitFor(); } catch (InterruptedException ignore) {}
        } catch (Exception ignore) {}
        String[] lines = all.toString().split("\n");
        for (String l : lines) {
            String[] f = l.trim().split("\\s+");
            // /proc/mounts: dev path type opts ...   mount cmd: dev on path type type (opts)
            String path = null, type = null;
            if (f.length >= 4 && "on".equals(f[1]) && "type".equals(f[3])) {
                path = f[2]; type = f[4];
            } else if (f.length >= 3) {
                path = f[1]; type = f[2];
            }
            if (path == null || type == null) continue;
            String ty = type.toLowerCase(java.util.Locale.US);
            if (!ty.contains("fat") && !ty.contains("fuse") && !ty.contains("ntfs")
                    && !ty.contains("exfat") && !ty.contains("sdcardfs")) continue;
            if (path.startsWith("/system") || path.startsWith("/data") || path.startsWith("/cache")
                    || path.startsWith("/dev") || path.contains("/emulated") || path.contains("/runtime")
                    || path.contains("/asec") || path.contains("/obb") || path.contains("/shell")) continue;
            if (!out.contains(path)) out.add(path);
        }
        return out;
    }

    /** 该挂载点是 ro 还是 rw。 */
    private static String mountFlag(String dir) {
        String target = mountLine(dir);
        if (target == null) return "未知";
        boolean ro = target.contains("(ro,") || target.contains("(ro)")
                || target.contains(",ro,") || target.contains(" ro ");
        boolean rw = target.contains("(rw,") || target.contains("(rw)")
                || target.contains(",rw,") || target.contains(" rw ");
        return ro ? "ro" : (rw ? "rw" : "未知");
    }

    /** 流式 multipart 解析：边读边写盘，内存中只留 boundary 窗口。 */
    private UploadResult readMultipart(CountingInputStream in, String boundary, String target,
                                       int contentLength) throws IOException {
        if (boundary == null) return null;
        String firstDash = "--" + boundary;
        // 跳过起始 boundary 行
        String l;
        do { l = readLine(in); if (l == null) return null; } while (!l.startsWith(firstDash));

        // 读 part headers 到空行
        String filename = null;
        while ((l = readLine(in)) != null && l.length() > 0) {
            if (l.toLowerCase(Locale.US).startsWith("content-disposition:")) {
                int i = l.indexOf("filename=");
                if (i >= 0) {
                    String v = l.substring(i + 9).trim();
                    if (v.startsWith("\"")) {
                        int e = v.indexOf('"', 1);
                        v = e > 0 ? v.substring(1, e) : v.substring(1);
                    }
                    filename = new String(v.getBytes("ISO-8859-1"), "UTF-8");
                }
            }
        }
        if (filename == null || filename.length() == 0)
            filename = "music_" + System.currentTimeMillis() + ".mp3";
        filename = safeName(filename);

        boolean toUsb = "usb".equals(target);
        String dirPath = toUsb ? MusicLibrary.usbDir() : MusicLibrary.UPLOAD_DIR;
        boolean fallback = false;
        // U 盘卷存在但真实不可写（sdcardfs fsuid=1023 / vold 私有 / 只读挂载 / 未插入）时，
        // 自动回退内部存储，避免整次上传失败；返回 fallback=true 让手机端提示真实落点。
        if (toUsb && !MusicLibrary.probeWritable(new File(dirPath))) {
            dirPath = MusicLibrary.UPLOAD_DIR;
            fallback = true;
        }
        File dir = new File(dirPath);
        UploadResult fail = new UploadResult();
        if (!dir.exists() && !dir.mkdirs()) {
            fail.error = "目录不存在且无法创建:" + dirPath + "(U盘是否插好?)";
            drain(in, contentLength - in.count);
            return fail;
        }
        // 不再依赖 File.canWrite()：Android 4.4 对 U 盘挂载点的 canWrite() 经常误报，
        // 直接尝试打开文件写入，以真实结果为准。
        File dst = new File(dir, filename);
        // 先写隐藏临时文件，完整收完再改名。这样中途断线不会留下半个 mp3，
        // 更不会把手机缓存里的 up_xxx.tmp 当成最终文件名写进曲库。
        File part = new File(dir, ".up-" + System.currentTimeMillis()
                + "-" + (int) (Math.random() * 100000) + ".part");

        // 关键性能点：旧实现每读 1 字节就做一次 arraycopy + 1 次 write，
        // 3MB 的歌在 MStar 上要几十秒。这里改成 64KB 块读 + 块内查找分隔符，
        // 每块只写一两次，速度提升一到两个数量级（对齐 CS80 的块读思路）。
        byte[] delim = ("\r\n--" + boundary).getBytes("ISO-8859-1");
        final int CHUNK = 64 * 1024;
        byte[] work = new byte[CHUNK + delim.length + 16];
        int hold = 0;          // work 头部保存的上一块残余（一定短于 delim，防止跨界漏判）
        long written = 0;
        OutputStream os;
        try {
            os = new FileOutputStream(part);
        } catch (IOException e) {
            String msg = String.valueOf(e.getMessage());
            if (msg.indexOf("EACCES") >= 0 || msg.indexOf("Permission denied") >= 0
                    || msg.indexOf("Read-only") >= 0 || msg.indexOf("EROFS") >= 0) {
                fail.error = "U盘只读，无法写入(" + dirPath + "，挂载=" + mountFlag(dirPath)
                        + ")。FAT32 也可能因热拔留下脏标记而被系统挂成只读：正常弹出后再插回；"
                        + "仍只读就在电脑上修复/格式化 FAT32，或改传内部存储。";
            } else {
                fail.error = "无法写入:" + dirPath + " (" + msg
                        + "，挂载=" + mountFlag(dirPath) + ")";
            }
            drain(in, contentLength - in.count);
            return fail;
        }
        try {
            while (true) {
                int n = in.read(work, hold, CHUNK);
                if (n <= 0) break;
                int total = hold + n;
                int idx = indexOfDelim(work, total, delim);
                if (idx >= 0) {
                    if (idx > 0) { os.write(work, 0, idx); written += idx; }
                    break;  // 命中结束分隔符，分隔符本身不写盘
                }
                int safe = total - (delim.length - 1);
                if (safe > 0) {
                    os.write(work, 0, safe);
                    written += safe;
                    System.arraycopy(work, safe, work, 0, total - safe);
                    hold = total - safe;
                } else {
                    hold = total;
                }
            }
        } catch (IOException e) {
            try { os.close(); } catch (IOException ignore) {}
            part.delete();
            fail.error = "写盘失败(" + e.getMessage() + "，挂载=" + mountFlag(dirPath)
                    + ")。若为 EACCES/只读，正常弹出再插回，或格式化 FAT32 / 改传内部存储";
            drain(in, contentLength - in.count);
            return fail;
        } finally {
            try { os.close(); } catch (IOException ignore) {}
        }

        if (written == 0) {
            part.delete(); drain(in, contentLength - in.count); return null;
        }
        // 同名旧文件先删除再改名；U盘有时不允许覆盖但允许新建
        if (dst.exists() && !dst.delete()) {
            part.delete();
            fail.error = "同名文件已存在且无法覆盖:" + filename;
            drain(in, contentLength - in.count);
            return fail;
        }
        if (!part.renameTo(dst)) {
            part.delete();
            fail.error = "临时文件无法保存为 " + filename + "（U盘只读或空间不足，挂载="
                    + mountFlag(dirPath) + "）";
            drain(in, contentLength - in.count);
            return fail;
        }
        MusicLibrary.invalidate();   // 新歌落盘，曲库缓存立即失效
        UploadResult r = new UploadResult();
        r.name = filename;
        r.size = written;
        r.source = (toUsb && !fallback) ? "usb" : null;
        r.fallback = fallback;
        return r;
    }

    private static boolean matches(byte[] a, byte[] b) {
        for (int i = 0; i < b.length; i++) if (a[i] != b[i]) return false;
        return true;
    }

    /** 在 buf[0,len) 里找 delim 的起点；用首字节预筛，避免逐字节全比较。 */
    private static int indexOfDelim(byte[] buf, int len, byte[] delim) {
        byte first = delim[0];
        int limit = len - delim.length;
        for (int i = 0; i <= limit; i++) {
            if (buf[i] != first) continue;
            int j = 1;
            while (j < delim.length && buf[i + j] == delim[j]) j++;
            if (j == delim.length) return i;
        }
        return -1;
    }

    private static String safeName(String n) {
        n = new File(n).getName();
        n = n.replace("..", "_").replace("/", "_").replace("\\", "_")
                .replace(":", "_").replace("*", "_").replace("?", "_")
                .replace("\"", "_").replace("<", "_").replace(">", "_").replace("|", "_");
        if (n.length() > 120) n = n.substring(n.length() - 120);
        return n;
    }

    private String extractBoundary(String ct) {
        int i = ct.indexOf("boundary=");
        if (i < 0) return null;
        String b = ct.substring(i + 9).trim();
        if (b.startsWith("\"")) {
            int e = b.indexOf('"', 1);
            b = e > 0 ? b.substring(1, e) : b.substring(1);
        }
        return b;
    }

    private Map<String, String> parseQuery(String q) {
        Map<String, String> m = new HashMap<String, String>();
        if (q == null || q.length() == 0) return m;
        for (String kv : q.split("&")) {
            int i = kv.indexOf('=');
            if (i < 0) m.put(dec(kv), "");
            else m.put(dec(kv.substring(0, i)), dec(kv.substring(i + 1)));
        }
        return m;
    }

    private static String dec(String s) {
        try { return URLDecoder.decode(s, "UTF-8"); } catch (Exception e) { return s; }
    }

    private static int parseInt(String s, int def) {
        try { return Integer.parseInt(s); } catch (Exception e) { return def; }
    }

    /** 音频流：支持 Range，手机 MediaPlayer 可拖动进度。 */
    private void serveStream(Socket s, String path, String range) throws IOException {
        File f = api.streamFile(path);
        if (f == null || !f.isFile() || !f.canRead()) {
            sendJson(s, "{\"ok\":false,\"error\":\"文件不存在或不在曲库内\"}");
            return;
        }
        long total = f.length();
        long start = 0, end = total - 1;
        boolean partial = false;
        if (range != null && range.toLowerCase(Locale.US).startsWith("bytes=")) {
            String spec = range.substring(6).trim();
            int dash = spec.indexOf('-');
            if (dash >= 0) {
                try {
                    String a = spec.substring(0, dash).trim();
                    String b = spec.substring(dash + 1).trim();
                    if (a.length() > 0) start = Long.parseLong(a);
                    else if (b.length() > 0) start = Math.max(0, total - Long.parseLong(b));
                    if (b.length() > 0 && a.length() > 0) end = Long.parseLong(b);
                    if (start < 0) start = 0;
                    if (end >= total) end = total - 1;
                    partial = (start > 0 || end < total - 1) && end >= start;
                } catch (Exception e) { partial = false; }
            }
        }
        if (total <= 0) { sendJson(s, "{\"ok\":false,\"error\":\"空文件\"}"); return; }

        OutputStream os = s.getOutputStream();
        PrintWriter w = new PrintWriter(new OutputStreamWriter(os, "ISO-8859-1"));
        w.print("HTTP/1.1 " + (partial ? "206 Partial Content" : "200 OK") + "\r\n");
        w.print("Content-Type: " + mime(f.getName()) + "\r\n");
        w.print("Accept-Ranges: bytes\r\n");
        w.print("Content-Length: " + (end - start + 1) + "\r\n");
        if (partial) w.print("Content-Range: bytes " + start + "-" + end + "/" + total + "\r\n");
        w.print("Access-Control-Allow-Origin: *\r\n");
        w.print("Connection: close\r\n\r\n");
        w.flush();

        FileInputStream fis = new FileInputStream(f);
        try {
            if (start > 0) fis.skip(start);
            byte[] buf = new byte[16384];
            long remain = end - start + 1;
            while (remain > 0) {
                int n = fis.read(buf, 0, (int) Math.min(buf.length, remain));
                if (n < 0) break;
                os.write(buf, 0, n);
                remain -= n;
            }
            os.flush();
        } finally { fis.close(); }
    }

    private static String mime(String name) {
        String n = name.toLowerCase(Locale.US);
        if (n.endsWith(".m4a") || n.endsWith(".aac")) return "audio/mp4";
        if (n.endsWith(".ogg")) return "audio/ogg";
        if (n.endsWith(".flac")) return "audio/flac";
        if (n.endsWith(".wav")) return "audio/wav";
        if (n.endsWith(".wma")) return "audio/x-ms-wma";
        return "audio/mpeg";
    }

    /** 歌词：同名 .lrc，文本已由服务层按 UTF-8/GBK 解码，统一 UTF-8 输出。 */
    private void serveLyric(Socket s, String path) throws IOException {
        String text = api.lyricText(path);
        if (text == null) text = "";
        byte[] data = text.getBytes("UTF-8");
        OutputStream os = s.getOutputStream();
        PrintWriter w = new PrintWriter(new OutputStreamWriter(os, "ISO-8859-1"));
        w.print("HTTP/1.1 200 OK\r\n");
        w.print("Content-Type: text/plain; charset=UTF-8\r\n");
        w.print("Access-Control-Allow-Origin: *\r\n");
        w.print("Content-Length: " + data.length + "\r\n");
        w.print("Connection: close\r\n\r\n");
        w.flush();
        os.write(data);
        os.flush();
    }

    private static byte[] readExact(InputStream in, int len) throws IOException {
        byte[] b = new byte[len];
        int got = 0;
        while (got < len) {
            int n = in.read(b, got, len - got);
            if (n < 0) break;
            got += n;
        }
        return got == len ? b : null;
    }

    /** 封面图：同名图片或 MP3 内嵌 APIC，直接写图片字节。 */
    private void serveCover(Socket s, String songPath) throws IOException {
        File f = api.coverFile(songPath);
        byte[] data = null;
        if (f != null && f.isFile() && f.length() > 0 && f.length() < 8 * 1024 * 1024) {
            FileInputStream in = new FileInputStream(f);
            try { data = readExact(in, (int) f.length()); } finally { in.close(); }
        }
        if (data == null) {
            sendJson(s, "{\"ok\":false,\"error\":\"无封面\"}");
            return;
        }
        String name = f.getName().toLowerCase(Locale.US);
        String type = name.endsWith(".png") ? "image/png" : "image/jpeg";
        OutputStream os = s.getOutputStream();
        PrintWriter w = new PrintWriter(new OutputStreamWriter(os, "ISO-8859-1"));
        w.print("HTTP/1.1 200 OK\r\n");
        w.print("Content-Type: " + type + "\r\n");
        w.print("Content-Length: " + data.length + "\r\n");
        w.print("Cache-Control: max-age=86400\r\n");
        w.print("Access-Control-Allow-Origin: *\r\n");
        w.print("Connection: close\r\n\r\n");
        w.flush();
        os.write(data);
        os.flush();
        // 大图一次写完后立刻 close 容易被内核 RST 掉，客户端会报 unexpected end of stream
        try { s.shutdownOutput(); } catch (Exception ignore) {}
        try { Thread.sleep(30); } catch (InterruptedException ignore) {}
    }

    private void sendJson(Socket s, String json) throws IOException {
        OutputStream os = s.getOutputStream();
        PrintWriter w = new PrintWriter(new OutputStreamWriter(os, "UTF-8"));
        byte[] data = json.getBytes("UTF-8");
        w.print("HTTP/1.1 200 OK\r\n");
        w.print("Content-Type: application/json; charset=UTF-8\r\n");
        w.print("Access-Control-Allow-Origin: *\r\n");
        w.print("Content-Length: " + data.length + "\r\n");
        w.print("Connection: close\r\n\r\n");
        w.flush();
        os.write(data);
        os.flush();
    }

    static String localIp() {
        try {
            Enumeration<NetworkInterface> ns = NetworkInterface.getNetworkInterfaces();
            while (ns.hasMoreElements()) {
                NetworkInterface ni = ns.nextElement();
                Enumeration<InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    InetAddress a = as.nextElement();
                    if (!a.isLoopbackAddress() && a.getHostAddress().indexOf(':') < 0)
                        return a.getHostAddress();
                }
            }
        } catch (Exception e) {}
        return "未知";
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ");
    }
}
