package com.fenghuo.musictv;

import android.content.Context;
import android.media.AudioManager;

/** 强制音频输出到 AV 红白口。
 *  背景：MStar 盒子 SPDIF 与 AV 模拟口共用电路，SPDIF 开着或路由到 HDMI 时 AV 无声。
 *  手段（全部运行时，绝不改 /system，避免触发 Secure Boot）：
 *   1) AudioManager.setRouting 强制 SPEAKER（4.4 上机顶盒的 SPEAKER 即 AV 红白口）
 *   2) 反射 AudioSystem.setDeviceConnectionState：断 HDMI/SPDIF、连 SPEAKER
 *   3) root 下 setprop 关闭 SPDIF / 设音频输出模式（仅当该属性真实存在才动）
 *  提供 probe() 列出本机实际音频属性，先探测再精准设置，不瞎猜属性名。 */
final class AudioRouter {
    private final Context ctx;
    private final AudioManager am;

    AudioRouter(Context c) {
        this.ctx = c;
        this.am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
    }

    // ---- 探测：列出本机所有音频相关属性 + su 状态 ----
    String probe() {
        StringBuilder sb = new StringBuilder("{\"ok\":true,\"su\":");
        sb.append(canSu());
        sb.append(",\"props\":[");
        String out = exec("getprop", false);
        boolean first = true;
        for (String line : out.split("\n")) {
            String s = line.trim();
            String low = s.toLowerCase();
            if (!(low.contains("audio") || low.contains("spdif") || low.contains("hdmi")
                    || low.contains("cvbs") || low.contains("mstar") || low.contains("sound"))) continue;
            String key = "", val = "";
            int a = s.indexOf('['), b = s.indexOf(']');
            if (a >= 0 && b > a) {
                key = s.substring(a + 1, b);
                int c = s.indexOf('[', b + 1), d = s.indexOf(']', c);
                if (c > b && d > c) val = s.substring(c + 1, d);
            }
            if (!first) sb.append(",");
            first = false;
            sb.append("{\"k\":\"").append(esc(key)).append("\",\"v\":\"").append(esc(val)).append("\"}");
        }
        sb.append("]}");
        return sb.toString();
    }

    // ---- 强制 AV ----
    String forceAv() {
        StringBuilder detail = new StringBuilder();
        boolean anyOk = false;

        // 手段1：公开（deprecated 但 4.4 有效）setRouting
        String r1 = callSetRouting(0, 8, 1); // MODE_NORMAL, ROUTE_SPEAKER, FORCE_SPEAKER
        detail.append("setRouting(SPEAKER)=").append(r1);
        if ("OK".equals(r1)) anyOk = true;

        // 手段2：反射 AudioSystem.setDeviceConnectionState
        //   SPEAKER=0x2, HDMI=0x400, SPDIF=0x800 ; state: 1=连接 0=断开
        int hdmi = setDevState(0x400, 0);
        int spdif = setDevState(0x800, 0);
        int spk = setDevState(0x2, 1);
        detail.append("; AudioSystem(HDMI断=").append(hdmi).append(",SPDIF断=").append(spdif)
              .append(",SPEAKER连=").append(spk).append(")");
        if (spk == 0 || hdmi == 0 || spdif == 0) anyOk = true;

        // 手段3：root setprop（仅对真实存在的属性动手）
        String r3 = trySetpropOff();
        detail.append("; setprop=").append(r3);
        if (!r3.startsWith("无")) anyOk = true;

        // 立刻把音乐流音量刷新一次，确保路由切换后生效
        try {
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            am.setStreamVolume(AudioManager.STREAM_MUSIC, cur, 0);
        } catch (Exception e) {}

        return "{\"ok\":" + anyOk + ",\"detail\":\"" + esc(detail.toString()) + "\"}";
    }

    // ---- 恢复默认路由 ----
    String restore() {
        StringBuilder detail = new StringBuilder();
        String r1 = callSetRouting(0, 8, 0); // FORCE_NONE
        detail.append("setRouting(NONE)=").append(r1);
        detail.append("; AudioSystem(HDMI连=").append(setDevState(0x400, 1))
              .append(",SPEAKER断=").append(setDevState(0x2, 0)).append(")");
        // 注意：setprop 改动不回滚，避免把用户原有设置弄乱；如确需回滚可对单个属性再 setprop。
        return "{\"ok\":true,\"detail\":\"" + esc(detail.toString()) + "\"}";
    }

    // ---- 内部实现 ----

    /** AudioManager.setRouting(int,int,int)：反射调用，避开编译期 API 差异。返回 OK / 错误。 */
    private String callSetRouting(int mode, int routes, int force) {
        try {
            java.lang.reflect.Method m = AudioManager.class.getMethod("setRouting",
                    int.class, int.class, int.class);
            m.invoke(am, mode, routes, force);
            return "OK";
        } catch (Throwable t) {
            return "FAIL:" + shortMsg(t);
        }
    }

    /** AudioSystem.setDeviceConnectionState(int,int,String)：返回 0=成功，其它=失败码。 */
    private int setDevState(int device, int state) {
        try {
            Class<?> cls = Class.forName("android.media.AudioSystem");
            java.lang.reflect.Method m = cls.getMethod("setDeviceConnectionState",
                    int.class, int.class, String.class);
            Object rv = m.invoke(null, device, state, "");
            return rv instanceof Integer ? (Integer) rv : -999;
        } catch (Throwable t) {
            return -999;
        }
    }

    /** 仅当属性真实存在时才 setprop：关闭 SPDIF、把输出模式设为 AV。 */
    private String trySetpropOff() {
        String[] keys = {
                "persist.sys.spdif", "persist.sys.audio.spdif", "sys.spdif.out",
                "persist.sys.audio.output", "sys.audio.output", "persist.audio.output.mode",
                "mstar.audio.output", "persist.mstar.audio.out"
        };
        String[] vals = {"0", "0", "0", "av", "av", "0", "av", "av"};
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < keys.length; i++) {
            String cur = exec("getprop " + keys[i], false).trim();
            if (cur.length() == 0) continue; // 属性不存在，跳过，绝不乱设
            String out = exec("setprop " + keys[i] + " " + vals[i], true).trim();
            if (sb.length() > 0) sb.append("; ");
            sb.append(keys[i]).append(":").append(cur).append("->").append(vals[i]);
            if (out.length() > 0) sb.append("(").append(out).append(")");
        }
        if (sb.length() == 0) return "无匹配属性(该机可能用HDMI热插拔自动路由)";
        return sb.toString();
    }

    private boolean canSu() {
        String id = exec("id", true);
        return id.contains("uid=0");
    }

    /** root=false 用 sh，root=true 用 su -c。 */
    private String exec(String cmd, boolean root) {
        try {
            String[] arr = root
                    ? new String[]{"su", "-c", cmd}
                    : new String[]{"/system/bin/sh", "-c", cmd};
            Process p = Runtime.getRuntime().exec(arr);
            java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append("\n");
            br.close();
            p.waitFor();
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static String shortMsg(Throwable t) {
        String m = t.getMessage();
        return m == null ? t.getClass().getSimpleName() : m;
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ");
    }
}
