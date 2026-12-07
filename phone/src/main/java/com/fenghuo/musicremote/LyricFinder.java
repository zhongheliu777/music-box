package com.fenghuo.musicremote;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 歌词/封面抓取，逻辑对齐 CS80 的 lyrics.py：
 * 变量名严格匹配（歌名互相包含 + 歌手互相包含）、优先录音室版、多源兜底、质量评分选最优。
 */
final class LyricFinder {
    private LyricFinder() {}

    static final class Result {
        String lrc = "";
        List<Lrc> lines = new ArrayList<Lrc>();
        String source = "";
        String song = "";
        String singer = "";
        String coverUrl = "";
        long neteaseId = 0;
    }

    private static final Pattern BAD_VERSION = Pattern.compile(
            "(live|现场|翻唱|dj|remix|伴奏|cover|卡拉|纯音乐|instrumental|网友改编)", Pattern.CASE_INSENSITIVE);

    /** "爱情一阵风 - 林翠萍.mp3" -> {"爱情一阵风","林翠萍"} */
    static String[] parseFileName(String fileName) {
        String base = fileName == null ? "" : fileName;
        int dot = base.lastIndexOf('.');
        if (dot > 0) base = base.substring(0, dot);
        base = base.replaceAll("(?i)\\s*[(（](Remastered|Live|DJ版|翻自[^)）]*)[)）]", "").trim();
        int d = base.indexOf(" - ");
        if (d > 0) return new String[]{base.substring(0, d).trim(), base.substring(d + 3).trim()};
        return new String[]{base.trim(), ""};
    }

    /** 规范化：去空格/括号/符号，小写。 */
    static String norm(String s) {
        if (s == null) return "";
        return s.replaceAll("[\\s()（）\\[\\]【】\\-_'’·、,，.。!！?？]+", "").toLowerCase();
    }

    /** 严格匹配：歌名可互相包含；歌手（若已知）也必须互相包含。 */
    static boolean nameMatch(String title, String artist, String song, String singer) {
        String t = norm(title), s = norm(song);
        if (t.length() == 0 || s.length() == 0) return false;
        if (!(t.contains(s) || s.contains(t))) return false;
        String a = norm(artist), g = norm(singer);
        if (a.length() == 0) return true;
        if (g.length() == 0) return false;
        return a.contains(g) || g.contains(a);
    }

    // ================= 入口 =================
    /** 依次试多个源，返回质量最好的结果；全失败返回 null。 */
    static Result find(String title, String artist) {
        Result best = null;
        double bestQ = -1;
        Result r1 = netease(title, artist);
        double q1 = r1 == null ? -1 : LyricParser.quality(r1.lines);
        if (q1 > bestQ) { best = r1; bestQ = q1; }
        if (bestQ >= 25) return best;

        Result r2 = kugou(title, artist);
        double q2 = r2 == null ? -1 : LyricParser.quality(r2.lines);
        if (q2 > bestQ) { best = r2; bestQ = q2; }
        return best;
    }

    /** 只要封面 URL（歌词已经存在时用）。 */
    static String coverUrl(String title, String artist) {
        try {
            List<Map<String, Object>> songs = neteaseSearch((title + " " + artist).trim());
            for (Map<String, Object> s : songs) {
                String nm = MiniJson.str(s.get("name"));
                String sg = artistsOf(s);
                if (!nameMatch(title, artist, nm, sg)) continue;
                String url = neteaseCover(MiniJson.num(s.get("id")));
                if (validCoverUrl(url)) return url;
            }
        } catch (Exception ignore) {}
        return "";
    }

    // ================= 网易云 =================
    private static List<Map<String, Object>> neteaseSearch(String keyword) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        try {
            String u = "https://music.163.com/api/search/get?s=" + enc(keyword)
                    + "&type=1&offset=0&limit=8";
            Object root = MiniJson.parse(http(u, "https://music.163.com/"));
            List<Object> songs = MiniJson.arr(MiniJson.path(root, "result.songs"));
            if (songs == null) return out;
            for (Object o : songs) {
                Map<String, Object> m = MiniJson.obj(o);
                if (m != null) out.add(m);
            }
            // 录音室版优先
            Collections.sort(out, new Comparator<Map<String, Object>>() {
                @Override public int compare(Map<String, Object> a, Map<String, Object> b) {
                    return rank(a) - rank(b);
                }
            });
        } catch (Exception ignore) {}
        return out;
    }

    private static int rank(Map<String, Object> song) {
        return BAD_VERSION.matcher(MiniJson.str(song.get("name"))).find() ? 1 : 0;
    }

    private static String artistsOf(Map<String, Object> song) {
        List<Object> as = MiniJson.arr(song.get("artists"));
        if (as == null) return "";
        StringBuilder sb = new StringBuilder();
        for (Object o : as) {
            Map<String, Object> a = MiniJson.obj(o);
            if (a == null) continue;
            if (sb.length() > 0) sb.append('/');
            sb.append(MiniJson.str(a.get("name")));
        }
        return sb.toString();
    }

    private static Result netease(String title, String artist) {
        List<Map<String, Object>> songs = neteaseSearch((title + " " + artist).trim());
        for (Map<String, Object> s : songs) {
            String nm = MiniJson.str(s.get("name"));
            String sg = artistsOf(s);
            if (!nameMatch(title, artist, nm, sg)) continue;
            long id = MiniJson.num(s.get("id"));
            if (id <= 0) continue;
            String lrc = neteaseLyric(id);
            List<Lrc> lines = LyricParser.parse(lrc);
            if (lines.isEmpty()) continue;
            Result r = new Result();
            r.lrc = lrc;
            r.lines = lines;
            r.source = "网易云";
            r.song = nm;
            r.singer = sg;
            r.neteaseId = id;
            r.coverUrl = neteaseCover(id);
            return r;
        }
        return null;
    }

    private static String neteaseLyric(long id) {
        try {
            Object root = MiniJson.parse(http(
                    "https://music.163.com/api/song/lyric?id=" + id + "&lv=1&kv=1&tv=-1",
                    "https://music.163.com/"));
            Object lrc = MiniJson.path(root, "lrc.lyric");
            return lrc == null ? "" : MiniJson.str(lrc).trim();
        } catch (Exception e) { return ""; }
    }

    private static String neteaseCover(long id) {
        try {
            Object root = MiniJson.parse(http(
                    "https://music.163.com/api/song/detail?ids=[" + id + "]",
                    "https://music.163.com/"));
            List<Object> songs = MiniJson.arr(root == null ? null : MiniJson.obj(root).get("songs"));
            if (songs == null || songs.isEmpty()) return "";
            Map<String, Object> song = MiniJson.obj(songs.get(0));
            if (song == null) return "";
            Map<String, Object> album = MiniJson.obj(song.get("album"));
            if (album == null) return "";
            String url = MiniJson.str(album.get("picUrl"));
            return validCoverUrl(url) ? url : "";
        } catch (Exception e) { return ""; }
    }

    /** 网易云无封面时返回一张灰色占位图，不要把它当成专辑封面存下来。 */
    static boolean validCoverUrl(String url) {
        if (url == null || url.length() < 10) return false;
        if (url.contains("6y-UleORITEDbvrOLV0Q8A==")) return false;
        return url.startsWith("http://") || url.startsWith("https://");
    }

    // ================= 酷狗（兜底） =================
    private static Result kugou(String title, String artist) {
        try {
            String u = "https://songsearch.kugou.com/song_search_v2?keyword="
                    + enc((title + " " + artist).trim()) + "&page=1&pagesize=8";
            Object root = MiniJson.parse(http(u, "https://www.kugou.com/"));
            List<Object> lists = MiniJson.arr(MiniJson.path(root, "data.lists"));
            if (lists == null) return null;
            List<Map<String, Object>> songs = new ArrayList<Map<String, Object>>();
            for (Object o : lists) {
                Map<String, Object> m = MiniJson.obj(o);
                if (m != null) songs.add(m);
            }
            Collections.sort(songs, new Comparator<Map<String, Object>>() {
                @Override public int compare(Map<String, Object> a, Map<String, Object> b) {
                    return rank2(a) - rank2(b);
                }
            });
            for (Map<String, Object> s : songs) {
                String song = MiniJson.str(s.get("SongName"));
                String singer = MiniJson.str(s.get("SingerName"));
                if (!nameMatch(title, artist, song, singer)) continue;
                String hash = MiniJson.str(s.get("FileHash"));
                if (hash.length() == 0) continue;
                Object sr = MiniJson.parse(http(
                        "https://lyrics.kugou.com/search?ver=1&man=1&hash=" + enc(hash),
                        "https://www.kugou.com/"));
                List<Object> cands = MiniJson.arr(sr == null ? null : MiniJson.obj(sr).get("candidates"));
                if (cands == null) continue;
                for (Object co : cands) {
                    Map<String, Object> cd = MiniJson.obj(co);
                    if (cd == null) continue;
                    if (!nameMatch(title, artist, MiniJson.str(cd.get("song")), MiniJson.str(cd.get("singer"))))
                        continue;
                    String id = MiniJson.str(cd.get("id"));
                    String key = MiniJson.str(cd.get("accesskey"));
                    if (id.length() == 0 || key.length() == 0) continue;
                    Object dl = MiniJson.parse(http("https://lyrics.kugou.com/download?ver=1&client=pc&id="
                            + enc(id) + "&accesskey=" + enc(key) + "&fmt=lrc&charset=utf8",
                            "https://www.kugou.com/"));
                    String content = dl == null ? "" : MiniJson.str(MiniJson.obj(dl).get("content"));
                    if (content.length() == 0) continue;
                    String lrc;
                    try {
                        lrc = new String(android.util.Base64.decode(content, android.util.Base64.DEFAULT), "UTF-8");
                    } catch (Exception e) { lrc = content; }
                    List<Lrc> lines = LyricParser.parse(lrc);
                    if (lines.isEmpty()) continue;
                    Result r = new Result();
                    r.lrc = lrc;
                    r.lines = lines;
                    r.source = "酷狗";
                    r.song = MiniJson.str(cd.get("song"));
                    r.singer = MiniJson.str(cd.get("singer"));
                    return r;
                }
            }
        } catch (Exception ignore) {}
        return null;
    }

    private static int rank2(Map<String, Object> song) {
        return BAD_VERSION.matcher(MiniJson.str(song.get("SongName"))).find() ? 1 : 0;
    }

    // ================= HTTP =================
    static byte[] httpBytes(String url, String referer) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("GET");
        c.setConnectTimeout(6000);
        c.setReadTimeout(10000);
        c.setRequestProperty("User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/120.0 Safari/537.36");
        if (referer != null) c.setRequestProperty("Referer", referer);
        try {
            InputStream in = c.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0 && bos.size() < 8 * 1024 * 1024) bos.write(buf, 0, n);
            in.close();
            return bos.toByteArray();
        } finally { c.disconnect(); }
    }

    static String http(String url, String referer) throws Exception {
        return new String(httpBytes(url, referer), "UTF-8");
    }

    private static String enc(String s) throws Exception { return URLEncoder.encode(s, "UTF-8"); }
}
