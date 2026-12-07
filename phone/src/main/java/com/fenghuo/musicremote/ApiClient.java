package com.fenghuo.musicremote;

import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;

/** 轻量 HTTP 客户端 + 极简 JSON 解析，零第三方依赖。 */
final class ApiClient {
    private final String base;
    /** 容忍用户粘贴完整地址：去掉 http://、路径、以及自带的端口号。 */
    static String normalizeHost(String ip) {
        String h = ip == null ? "" : ip.trim();
        if (h.regionMatches(true, 0, "http://", 0, 7)) h = h.substring(7);
        if (h.regionMatches(true, 0, "https://", 0, 8)) h = h.substring(8);
        int slash = h.indexOf('/');
        if (slash >= 0) h = h.substring(0, slash);
        int colon = h.lastIndexOf(':');
        if (colon > 0 && colon == h.indexOf(':') && h.substring(colon + 1).matches("\\d+"))
            h = h.substring(0, colon);
        return h;
    }
    ApiClient(String ip) { this.base = "http://" + normalizeHost(ip) + ":5678"; }

    static final class Track {
        String name, path, source;
        long size;
    }

    static final class Status {
        boolean playing, paused;
        String path;
        int position, duration, volume, count;
        int loop, speed, sdk;   // loop:0列表 1单曲 2顺序；speed:百分比(100=原速)
        boolean speedok;
    }

    String get(String path) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(base + path).openConnection();
        c.setRequestMethod("GET");
        c.setConnectTimeout(6000);
        c.setReadTimeout(6000);
        try {
            int code = c.getResponseCode();
            BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String l;
            while ((l = br.readLine()) != null) sb.append(l);
            br.close();
            if (code != 200) throw new Exception("HTTP " + code);
            return sb.toString();
        } finally { c.disconnect(); }
    }

    /** U盘诊断：挂载行/可写/剩余空间/曲目数。 */
    String usbInfo() throws Exception { return get("/api/usb"); }

    /** 文件系统诊断：各目录真实写探针 + mp3 数量。 */
    String fsInfo() throws Exception { return get("/api/fs"); }

    /** 把内部存储的歌复制到 U 盘。 */
    String copyToUsb(String path) throws Exception {
        return get("/api/copy2usb?path=" + enc(path));
    }

    /** MP3 内嵌 ID3 标题/歌手。 */
    String meta(String path) throws Exception {
        return get("/api/meta?path=" + enc(path));
    }

    String action(String act, String path, int value) throws Exception {
        StringBuilder u = new StringBuilder(base + "/api/action?action=" + enc(act));
        if (path != null) u.append("&path=").append(enc(path));
        if ("seek".equals(act) || "volume".equals(act) || "speed".equals(act))
            u.append("&value=").append(value);
        HttpURLConnection c = (HttpURLConnection) new URL(u.toString()).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(6000);
        c.setReadTimeout(6000);
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new Exception("HTTP " + code);
            BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
            String r = br.readLine();
            br.close();
            return r == null ? "" : r;
        } finally { c.disconnect(); }
    }

    /** 上传进度回调（sent 已发送字节，total 总字节）。 */
    interface Progress { void onProgress(long sent, long total); }

    /**  multipart 上传音乐，流式读文件。target: internal=内部存储, usb=U盘。 */
    String upload(File file, String target) throws Exception {
        return upload(file, target, null);
    }

    String upload(File file, String target, Progress cb) throws Exception {
        return upload(file, target, cb, file.getName());
    }

    /** displayName 是盒子最终保存的文件名；不要用缓存临时文件名，否则大文件会存成 up_xxx.tmp。 */
    String upload(File file, String target, Progress cb, String displayName) throws Exception {
        String boundary = "----MusicBox" + System.currentTimeMillis();
        String url = base + "/api/music" + ("usb".equals(target) ? "?target=usb" : "");
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(10000);
        c.setReadTimeout(600000);
        c.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        // 服务端是手写 HTTP 解析器，不认 Transfer-Encoding: chunked，
        // 必须给出精确 Content-Length，否则边界识别失败/文件被写入分块头。
        String fnIso = new String(encHeader(displayName == null ? file.getName() : displayName)
                .getBytes("UTF-8"), "ISO-8859-1");
        String head = "--" + boundary + "\r\n" +
                "Content-Disposition: form-data; name=\"file\"; filename=\"" +
                fnIso + "\"\r\n" +
                "Content-Type: application/octet-stream\r\n\r\n";
        String tail = "\r\n--" + boundary + "--\r\n";
        byte[] headBytes = head.getBytes("ISO-8859-1");
        byte[] tailBytes = tail.getBytes("ISO-8859-1");
        long total = headBytes.length + file.length() + tailBytes.length;
        if (total <= Integer.MAX_VALUE) c.setFixedLengthStreamingMode((int) total);
        else c.setFixedLengthStreamingMode(total);
        if (cb != null) cb.onProgress(0, total);
        try {
            OutputStream os;
            try {
                os = c.getOutputStream();
            } catch (java.io.IOException e) {
                throw new Exception("盒子在接收前就断开了连接（" + e.getMessage()
                        + "），请先看盒子上的提示或 /proc/mounts 挂载状态");
            }
            // 关键修复：中文文件名先转 UTF-8 字节，再用 ISO-8859-1 做「字节保真」映射，
            // 这样 header 的每个字节在传输中不被截断。服务端 readLine 按 ISO-8859-1
            // 读回后再 new String(bytes, "UTF-8") 即可还原中文。
            os.write(headBytes);
            os.flush();
            long sent = headBytes.length;
            final java.io.IOException[] writeError = new java.io.IOException[1];
            FileInputStream fis = new FileInputStream(file);
            try {
                byte[] buf = new byte[32768];
                int n;
                while ((n = fis.read(buf)) > 0) {
                    try {
                        os.write(buf, 0, n);
                    } catch (java.io.IOException e) {
                        // 盒子在读完整 body 前关闭连接（U盘只读/空间不足/读超时）时会 Broken pipe。
                        // 记下原始错误，继续读服务端响应，把真实原因带回来。
                        writeError[0] = e;
                        break;
                    }
                    sent += n;
                    if (cb != null) cb.onProgress(sent, total);
                }
                os.flush();
            } finally { fis.close(); }
            try {
                os.write(tailBytes);
                os.flush();
            } catch (java.io.IOException e) {
                if (writeError[0] == null) writeError[0] = e;
            }
            if (cb != null) cb.onProgress(total, total);
            int code;
            try {
                code = c.getResponseCode();
            } catch (Exception e) {
                String hint = writeError[0] == null ? "" : "（" + writeError[0].getMessage() + "）";
                throw new Exception("盒子提前断开连接，未返回错误原因" + hint
                        + "。常见原因：U盘只读/未挂载、盒子存储已满、文件超过盒子可写大小");
            }
            BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
            String r = br.readLine();
            br.close();
            if (code != 200) throw new Exception("HTTP " + code);
            return r == null ? "" : r;
        } finally { c.disconnect(); }
    }

    /** 保留旧签名，默认传内部存储。 */
    String upload(File file) throws Exception { return upload(file, "internal"); }

    /** 重命名歌曲：path 为完整路径，name 为新文件名。 */
    String rename(String path, String name) throws Exception {
        String u = base + "/api/rename?path=" + enc(path) + "&name=" + enc(name);
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(6000);
        c.setReadTimeout(6000);
        try {
            int code = c.getResponseCode();
            BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
            String r = br.readLine();
            br.close();
            if (code != 200) throw new Exception("HTTP " + code);
            return r == null ? "" : r;
        } finally { c.disconnect(); }
    }

    /** 音频输出控制：cmd = probe(探测属性) / av(强制AV) / restore(恢复) / state(查询开关状态)。 */
    String audio(String cmd) throws Exception {
        String u = base + "/api/audio?cmd=" + enc(cmd);
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setRequestMethod("GET");
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        try {
            int code = c.getResponseCode();
            BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String l;
            while ((l = br.readLine()) != null) sb.append(l);
            br.close();
            if (code != 200) throw new Exception("HTTP " + code);
            return sb.toString();
        } finally { c.disconnect(); }
    }

    /** 安全弹出U盘：先 sync 刷盘，盒子有 root 时再 umount。 */
    String eject() throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(base + "/api/eject").openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(6000);
        c.setReadTimeout(30000);
        try {
            int code = c.getResponseCode();
            BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String l;
            while ((l = br.readLine()) != null) sb.append(l);
            br.close();
            if (code != 200) throw new Exception("盒子版本过低(HTTP " + code + ")，请先更新电视端 APK");
            return sb.toString();
        } finally { c.disconnect(); }
    }

    /** 手机流播放地址（不落盘）。 */
    String streamUrl(String path) throws Exception {
        return base + "/api/stream?path=" + enc(path);
    }

    /** 同名 .lrc 歌词原文；没有歌词返回空串。
     *  注意：不能用 readLine 拼接——会把换行全吃掉，导致整首歌词挤成一行、时间轴全乱。 */
    String lyric(String path) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(base + "/api/lyric?path=" + enc(path)).openConnection();
        c.setRequestMethod("GET");
        c.setConnectTimeout(6000);
        c.setReadTimeout(10000);
        try {
            java.io.InputStream in = c.getInputStream();
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            in.close();
            return new String(bos.toByteArray(), "UTF-8");
        } finally { c.disconnect(); }
    }

    /** 封面图片地址（没有封面时服务端返回 JSON 而非图片）。 */
    String coverUrl(String path) throws Exception {
        return base + "/api/cover?path=" + enc(path);
    }

    /** 把歌词/封面原始字节写进盒子上的歌曲目录。 */
    String saveAsset(String path, String kind, byte[] data) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(base
                + "/api/saveAsset?path=" + enc(path) + "&kind=" + enc(kind)).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(6000);
        c.setReadTimeout(20000);
        c.setFixedLengthStreamingMode(data.length);
        try {
            OutputStream os = c.getOutputStream();
            os.write(data);
            os.close();
            BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
            String r = br.readLine();
            br.close();
            return r == null ? "" : r;
        } finally { c.disconnect(); }
    }

    /** 离开盒子的公网请求：搜索歌曲 / 下载歌词和封面。 */
    static final class Net {
        private static final String UA = "Mozilla/5.0";
        private static final String REFERER = "https://music.163.com/";

        static byte[] getBytes(String url) throws Exception {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod("GET");
            c.setConnectTimeout(6000);
            c.setReadTimeout(10000);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Referer", REFERER);
            try {
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                java.io.InputStream in = c.getInputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0 && bos.size() < 8 * 1024 * 1024) bos.write(buf, 0, n);
                in.close();
                return bos.toByteArray();
            } finally { c.disconnect(); }
        }

        static String getText(String url) throws Exception {
            return new String(getBytes(url), "UTF-8");
        }

        /** 按歌名搜索，返回最佳匹配的音乐 id；失败返回 -1。 */
        static long search(String keyword) {
            try {
                String u = "https://music.163.com/api/search/get?s=" + enc(keyword)
                        + "&type=1&offset=0&limit=1";
                String j = getText(u);
                int i = j.indexOf("\"songs\":[");
                if (i < 0) return -1;
                int id = j.indexOf("\"id\":", i);
                if (id < 0) return -1;
                String num = j.substring(id + 5).replaceFirst("[^0-9].*$", "");
                return Long.parseLong(num);
            } catch (Exception e) { return -1; }
        }

        /** 歌词原文；无歌词返回空串。 */
        static String lyric(long id) {
            if (id <= 0) return "";
            try {
                String j = getText("https://music.163.com/api/song/lyric?id=" + id + "&lv=1&kv=1&tv=-1");
                int i = j.indexOf("\"lrc\":{");
                if (i < 0) return "";
                int q = j.indexOf("\"lyric\":\"", i);
                if (q < 0) return "";
                String tail = j.substring(q + 9);
                int e = tail.indexOf('"');
                while (e > 0 && tail.charAt(e - 1) == '\\') e = tail.indexOf('"', e + 1);
                if (e < 0) return "";
                return tail.substring(0, e).replace("\\n", "\n").replace("\\\"", "\"")
                        .replace("\\r", "").replace("\\/", "/");
            } catch (Exception e) { return ""; }
        }

        /** 专辑封面 URL；失败返回空串。 */
        static String coverUrl(long id) {
            if (id <= 0) return "";
            try {
                String j = getText("https://music.163.com/api/song/detail?ids=[" + id + "]");
                int i = j.indexOf("\"album\":{");
                if (i < 0) return "";
                int q = j.indexOf("\"picUrl\":\"", i);
                if (q < 0) return "";
                String tail = j.substring(q + 10);
                int e = tail.indexOf('"');
                if (e < 0) return "";
                return tail.substring(0, e).replace("\\/", "/");
            } catch (Exception e) { return ""; }
        }
    }

    int serverVer = 0;        // 电视端协议版本，0=老版本
    String serverName = "";   // 电视端应用版本（如 1.03），空=旧包没上报
    boolean fastUpload = false;

    boolean ping() throws Exception {
        String j = get("/api/ping");
        if (!respOk(j)) return false;
        try { serverVer = Integer.parseInt(num(j, "ver")); } catch (Exception e) { serverVer = 0; }
        String nm = str(j, "name");
        serverName = nm == null ? "" : nm;
        fastUpload = j.contains("\"fastUpload\":true");
        return true;
    }

    static boolean respOk(String json) { return bool(json, "ok"); }
    static String respError(String json) { return str(json, "error"); }
    static String respDetail(String json) { return str(json, "detail"); }
    static String respForceAv(String json) {
        if (json.contains("\"forceAv\":true")) return "on";
        if (json.contains("\"forceAv\":false")) return "off";
        return "";
    }

    /** 按完整路径删除（内部存储/U盘都支持）。 */
    String deleteByPath(String path) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(base + "/api/music?path=" + enc(path)).openConnection();
        c.setRequestMethod("DELETE");
        c.setConnectTimeout(6000);
        c.setReadTimeout(6000);
        try {
            BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
            String r = br.readLine();
            br.close();
            return r == null ? "" : r;
        } finally { c.disconnect(); }
    }

    String delete(String name) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(base + "/api/music?name=" + enc(name)).openConnection();
        c.setRequestMethod("DELETE");
        c.setConnectTimeout(6000);
        c.setReadTimeout(6000);
        try {
            BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
            String r = br.readLine();
            br.close();
            return r == null ? "" : r;
        } finally { c.disconnect(); }
    }

    List<Track> listTracks() throws Exception {
        String json = get("/api/music");
        List<Track> out = new ArrayList<Track>();
        int i = 0;
        while ((i = json.indexOf("{\"name\":", i)) >= 0) {
            int end = json.indexOf('}', i);
            if (end < 0) break;
            String obj = json.substring(i, end + 1);
            Track t = new Track();
            t.name = str(obj, "name");
            t.path = str(obj, "path");
            t.source = str(obj, "source");
            try { t.size = Long.parseLong(num(obj, "size")); } catch (Exception e) {}
            out.add(t);
            i = end + 1;
        }
        return out;
    }

    Status status() throws Exception {
        String json = get("/api/status");
        Status s = new Status();
        s.playing = bool(json, "playing");
        s.paused = bool(json, "paused");
        s.path = str(json, "path");
        try {
            s.position = Integer.parseInt(num(json, "position"));
            s.duration = Integer.parseInt(num(json, "duration"));
            s.volume = Integer.parseInt(num(json, "volume"));
            s.count = Integer.parseInt(num(json, "count"));
        } catch (Exception e) {}
        try {
            s.loop = Integer.parseInt(num(json, "loop"));
            s.speed = Integer.parseInt(num(json, "speed"));
        } catch (Exception e) { s.loop = 0; s.speed = 100; }
        try {
            s.sdk = Integer.parseInt(num(json, "sdk"));
            s.speedok = bool(json, "speedok");
        } catch (Exception e) { s.speedok = s.sdk >= 23; }
        return s;
    }

    private static String str(String json, String key) {
        String k = "\"" + key + "\":\"";
        int i = json.indexOf(k);
        if (i < 0) return "";
        i += k.length();
        StringBuilder sb = new StringBuilder();
        for (; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '\\' && i + 1 < json.length()) { sb.append(json.charAt(++i)); continue; }
            if (c == '"') break;
            sb.append(c);
        }
        return sb.toString();
    }
    private static String num(String json, String key) {
        String k = "\"" + key + "\":";
        int i = json.indexOf(k);
        if (i < 0) return "0";
        i += k.length();
        while (i < json.length() && json.charAt(i) == ' ') i++;
        int j = i;
        while (j < json.length() && (Character.isDigit(json.charAt(j)) || json.charAt(j) == '-')) j++;
        return json.substring(i, j);
    }
    private static boolean bool(String json, String key) {
        return json.contains("\"" + key + "\":true");
    }

    static String firstStrPublic(String json, String key) { return firstStr(json, key); }
    static String numPublic(String json, String key) { return num(json, key); }

    private static String firstStr(String json, String key) {
        String k = "\"" + key + "\":\"";
        int i = json.indexOf(k);
        if (i < 0) return "";
        i += k.length();
        StringBuilder sb = new StringBuilder();
        while (i < json.length() && json.charAt(i) != '"') sb.append(json.charAt(i++));
        return sb.toString();
    }

    static final class UsbInfo {
        boolean exists, writable;
        long free, total;
        int tracks;
        String mount, error;
        boolean root, perm = true;
        java.util.List<String[]> candidates = new java.util.ArrayList<String[]>();
    }

    static UsbInfo usb(String json) {
        UsbInfo u = new UsbInfo();
        if (json == null) return u;
        u.exists = bool(json, "exists");
        u.writable = bool(json, "writable");
        try { u.free = Long.parseLong(num(json, "free")); } catch (Exception ignore) {}
        try { u.total = Long.parseLong(num(json, "total")); } catch (Exception ignore) {}
        try { u.tracks = Integer.parseInt(num(json, "tracks")); } catch (Exception ignore) {}
        String k = "\"mount\":\"";
        int i = json.indexOf(k);
        if (i >= 0) {
            i += k.length();
            StringBuilder sb = new StringBuilder();
            while (i < json.length() && json.charAt(i) != '"') sb.append(json.charAt(i++));
            u.mount = sb.toString();
        }
        k = "\"error\":\"";
        i = json.indexOf(k);
        if (i >= 0) {
            i += k.length();
            StringBuilder sb = new StringBuilder();
            while (i < json.length() && json.charAt(i) != '"') sb.append(json.charAt(i++));
            u.error = sb.toString();
        }
        u.root = bool(json, "root");
        if (json.contains("\"perm\":false")) u.perm = false;
        // candidates:[{"p":..,"w":bool,"e":..}, ...]
        int ci = json.indexOf("\"candidates\":[");
        if (ci >= 0) {
            ci += "\"candidates\":[".length();
            while (ci < json.length() && json.charAt(ci) != ']') {
                int o = json.indexOf('{', ci);
                int e = json.indexOf('}', o < 0 ? ci : o);
                if (o < 0 || e < 0 || o > e) break;
                String obj = json.substring(o, e + 1);
                String p = firstStr(obj, "p");
                String er = firstStr(obj, "e");
                u.candidates.add(new String[]{p, bool(obj, "w") ? "可写" : "不可写", er});
                ci = e + 1;
            }
        }
        return u;
    }
    private static String enc(String s) throws Exception { return URLEncoder.encode(s, "UTF-8"); }
    /** 文件名清洗：去危险字符；编码交由调用方用 ISO-8859-1 逐字节写出。 */
    private static String encHeader(String s) {
        s = s.replace("\"", "").replace("\r", "").replace("\n", "").replace("..", "_");
        for (char c : new char[]{'/', '\\', ':', '*', '?', '<', '>', '|'})
            s = s.replace(c, '_');
        return s;
    }
}
