package com.fenghuo.musicremote;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** LRC 解析：对齐 CS80 lyrics.py 的 parse_lrc——过滤元信息、去重、一行多时间标签。 */
final class Lrc {
    final int at;        // 毫秒
    final String text;
    Lrc(int at, String text) { this.at = at; this.text = text; }
}

final class LyricParser {
    private LyricParser() {}

    private static final Pattern TIME =
            Pattern.compile("\\[(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?\\]");

    /** 词曲编曲/制作名单/片尾 staff，这些不是唱词，混进来就会"歌词显示不对"。 */
    private static final Pattern META = Pattern.compile(
            "^(作词|作曲|编曲|演唱|原唱|制作|监制|策划|出品|发行|吉他|贝斯|鼓|二胡|和声|"
                    + "录音|混音|母带|录音室|混音室|后期|统筹|企划|OP|SP|词|曲|lyrics|music|by|"
                    + "arranger|composer|lyricist)\\s*[:：]",
            Pattern.CASE_INSENSITIVE);

    /** "歌名 - 歌手" 形式的标题行。 */
    private static final Pattern TITLE_LINE = Pattern.compile("[\\s　]*[-－—][\\s　]*");

    static List<Lrc> parse(String text) {
        List<Lrc> out = new ArrayList<Lrc>();
        if (text == null || text.length() == 0) return out;
        String[] lines = text.split("\\r?\\n");
        for (String line : lines) {
            Matcher m = TIME.matcher(line);
            List<Integer> times = new ArrayList<Integer>();
            int lastEnd = -1;
            while (m.find()) {
                times.add(toMs(m.group(1), m.group(2), m.group(3)));
                lastEnd = m.end();
            }
            if (times.isEmpty() || lastEnd < 0) continue;

            String content = line.substring(lastEnd).trim();
            if (content.length() == 0) continue;
            // 去掉演奏/伴唱等纯符号行
            if (content.replaceAll("[\\s\\p{Punct}、，。！？…—·]", "").length() == 0) continue;
            if (META.matcher(content).find()) continue;

            for (int t : times) {
                // 开头 5 秒内的 "A - B" 基本是标题行（歌名 - 歌手），不是唱词
                if (t < 5000 && TITLE_LINE.matcher(content).find()) continue;
                out.add(new Lrc(t, content));
            }
        }
        Collections.sort(out, new Comparator<Lrc>() {
            @Override public int compare(Lrc a, Lrc b) { return a.at - b.at; }
        });
        // 同一时刻重复行去掉（有些源会给双语逐行重复）
        List<Lrc> dedup = new ArrayList<Lrc>();
        for (Lrc l : out) {
            if (!dedup.isEmpty() && Math.abs(dedup.get(dedup.size() - 1).at - l.at) < 20) {
                Lrc prev = dedup.get(dedup.size() - 1);
                if (prev.text.equals(l.text)) continue;
            }
            dedup.add(l);
        }
        return dedup;
    }

    private static int toMs(String mm, String ss, String frac) {
        int min = safe(mm);
        int sec = safe(ss);
        int ms = 0;
        if (frac != null && frac.length() > 0) {
            if (frac.length() == 1) ms = safe(frac) * 100;
            else if (frac.length() == 2) ms = safe(frac) * 10;
            else ms = safe(frac.substring(0, 3));
        }
        return min * 60000 + sec * 1000 + ms;
    }

    private static int safe(String s) {
        try { return Integer.parseInt(s); } catch (Exception e) { return 0; }
    }

    /** 质量评分：句数为主，句子过稀（长间奏/只有几句）扣分。 */
    static double quality(List<Lrc> lines) {
        if (lines == null) return -1;
        int n = lines.size();
        if (n < 2) return n == 1 ? 2 : 0;
        double span = (lines.get(n - 1).at - lines.get(0).at) / 1000.0;
        double avgGap = span / (n - 1);
        double score = Math.min(n, 60);
        if (avgGap > 12) score -= (avgGap - 12) * 1.5;
        return score;
    }
}
