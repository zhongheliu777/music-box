package com.fenghuo.musictv;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;

/** 封面读取：优先同名图片文件，其次 MP3 内嵌 ID3 APIC 封面。只读，不改 /system。 */
final class CoverArt {
    private CoverArt() {}

    /** 返回可读取的封面文件（可能是同名图片，也可能是临时提取出来的 jpg）。 */
    static File cover(File song) {
        if (song == null || !song.isFile()) return null;
        String name = song.getName();
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        File dir = song.getParentFile();
        // 老版本自动抓封面时把每首歌都写成同一个 cover.jpg，导致所有歌显示同一张图。
        // 这里不再使用共享的 cover.jpg，只认「歌曲同名图」和真正表示整张专辑的 album/folder。
        String[] names = {base + ".jpg", base + ".png", "album.jpg", "folder.jpg"};
        for (String n : names) {
            File f = new File(dir, n);
            if (f.isFile() && f.length() > 1024 && f.canRead()) return f;
        }
        byte[] pic = readId3Picture(song);
        if (pic == null || pic.length < 1024) return null;
        // ID3 APIC 里可能是 PNG，别一律写成 .jpg，否则服务端会按 JPEG 返回
        boolean png = pic[0] == (byte) 0x89 && pic[1] == 'P' && pic[2] == 'N' && pic[3] == 'G';
        File tmp = new File(dir, ".cover_" + base + (png ? ".png" : ".jpg"));
        try {
            FileOutputStream out = new FileOutputStream(tmp);
            out.write(pic);
            out.close();
            return tmp;
        } catch (IOException e) {
            return null;
        }
    }

    /** 读 ID3v2 的标题/歌手（TIT2/TPE1，v2.2 为 TT2/TP1）。文件名写错时按内嵌名字搜歌词。 */
    static String[] meta(File f) {
        String[] out = {"", ""};
        byte[] tag = readId3(f);
        if (tag == null) return out;
        int ver = tag.length > 3 ? (tag[3] & 0xFF) : 3;
        int p = (tag[5] & 0x40) != 0 ? (ver == 4 ? 6 : 10) : 0;
        while (p + (ver == 2 ? 6 : 10) <= tag.length) {
            String id;
            int frameSize, dataStart;
            if (ver == 2) {
                id = new String(tag, p, 3);
                frameSize = ((tag[p + 3] & 0xFF) << 16) | ((tag[p + 4] & 0xFF) << 8) | (tag[p + 5] & 0xFF);
                dataStart = p + 6;
            } else {
                id = new String(tag, p, 4);
                frameSize = ver == 4
                        ? (int) syncsafe(tag[p + 4], tag[p + 5], tag[p + 6], tag[p + 7])
                        : (((tag[p + 4] & 0xFF) << 24) | ((tag[p + 5] & 0xFF) << 16)
                        | ((tag[p + 6] & 0xFF) << 8) | (tag[p + 7] & 0xFF));
                dataStart = p + 10;
            }
            if (id.trim().length() == 0 || frameSize <= 0 || dataStart + frameSize > tag.length) break;
            if (("TIT2".equals(id) || "TT2".equals(id)) && out[0].length() == 0)
                out[0] = decodeText(tag, dataStart, frameSize);
            if (("TPE1".equals(id) || "TP1".equals(id)) && out[1].length() == 0)
                out[1] = decodeText(tag, dataStart, frameSize);
            if (out[0].length() > 0 && out[1].length() > 0) break;
            p = dataStart + frameSize;
        }
        return out;
    }

    private static String decodeText(byte[] tag, int at, int len) {
        if (len < 1 || at >= tag.length) return "";
        int enc = tag[at] & 0xFF;
        int from = at + 1;
        int n = Math.min(len - 1, tag.length - from);
        if (n <= 0) return "";
        try {
            if (enc == 1) {
                // UTF-16 带 BOM；去掉尾部 0
                if (n >= 2 && tag[from] == (byte) 0xFF && tag[from + 1] == (byte) 0xFE)
                    return new String(tag, from + 2, Math.max(0, n - 2), "UTF-16LE").replace("\u0000", "").trim();
                return new String(tag, from, n, "UTF-16BE").replace("\u0000", "").trim();
            }
            return new String(tag, from, n, enc == 3 ? "UTF-8" : "ISO-8859-1")
                    .replace("\u0000", "").trim();
        } catch (Exception e) { return ""; }
    }

    /** 读取整个 ID3v2 tag（去掉 10 字节头），失败返回 null。 */
    private static byte[] readId3(File f) {
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            byte[] head = new byte[10];
            if (in.read(head) != 10 || head[0] != 'I' || head[1] != 'D' || head[2] != '3') return null;
            long size = syncsafe(head[6], head[7], head[8], head[9]);
            if (size <= 0 || size > 8 * 1024 * 1024) return null;
            byte[] tag = new byte[(int) size];
            int got = 0;
            while (got < tag.length) {
                int n = in.read(tag, got, tag.length - got);
                if (n < 0) break;
                got += n;
            }
            return got == tag.length ? tag : null;
        } catch (Exception e) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (IOException e) {}
        }
    }

    /** 解析 ID3v2.2/2.3/2.4 的 APIC/PIC 帧，返回图片字节。 */
    private static byte[] readId3Picture(File f) {
        byte[] tag = readId3(f);
        if (tag == null || tag.length < 4) return null;
        int ver = tag[3] & 0xFF;
        int extended = (tag[5] & 0x40) != 0 ? (ver == 4 ? 6 : 10) : 0;
        int p = extended;
        try {
            while (p + (ver == 2 ? 6 : 10) <= tag.length) {
                String id;
                int frameSize;
                int dataStart;
                if (ver == 2) {
                    id = new String(tag, p, 3);
                    frameSize = ((tag[p + 3] & 0xFF) << 16) | ((tag[p + 4] & 0xFF) << 8) | (tag[p + 5] & 0xFF);
                    dataStart = p + 6;
                } else {
                    id = new String(tag, p, 4);
                    frameSize = ver == 4
                            ? (int) syncsafe(tag[p + 4], tag[p + 5], tag[p + 6], tag[p + 7])
                            : (((tag[p + 4] & 0xFF) << 24) | ((tag[p + 5] & 0xFF) << 16)
                            | ((tag[p + 6] & 0xFF) << 8) | (tag[p + 7] & 0xFF));
                    dataStart = p + 10;
                }
                if (id.trim().length() == 0 || frameSize <= 0 || dataStart + frameSize > tag.length) break;
                if ("APIC".equals(id) || "PIC".equals(id)) {
                    int q = dataStart;
                    int enc = tag[q++] & 0xFF;
                    if (ver == 2) q += 3; // 图片格式
                    else {
                        while (q < dataStart + frameSize && tag[q] != 0) q++; // MIME
                        q++;
                    }
                    q++; // 图片类型
                    // 描述：单字节编码以一个 0 结尾，UTF-16 以两个 0 结尾
                    int term = enc == 1 ? 2 : 1;
                    int zeros = 0;
                    while (q < dataStart + frameSize) {
                        if (tag[q] == 0) zeros++; else zeros = 0;
                        q++;
                        if (zeros >= term) break;
                    }
                    if (q < dataStart + frameSize) {
                        byte[] pic = new byte[dataStart + frameSize - q];
                        System.arraycopy(tag, q, pic, 0, pic.length);
                        return pic;
                    }
                }
                p = dataStart + frameSize;
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }

    private static long syncsafe(byte a, byte b, byte c, byte d) {
        return ((long) (a & 0x7F) << 21) | ((long) (b & 0x7F) << 14)
                | ((long) (c & 0x7F) << 7) | (d & 0x7F);
    }
}
