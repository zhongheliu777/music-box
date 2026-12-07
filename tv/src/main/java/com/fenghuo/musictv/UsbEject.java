package com.fenghuo.musictv;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;

/** U 盘安全弹出：无条件先 sync 刷盘；有 root 时再 umount 真正卸载。 */
final class UsbEject {
    private UsbEject() {}

    static final class Result {
        boolean ok;
        boolean warn;
        String detail;
        Result(boolean ok, boolean warn, String detail) {
            this.ok = ok; this.warn = warn; this.detail = detail;
        }
    }

    static Result eject() {
        StringBuilder done = new StringBuilder();
        try {
            runCmd("sync", 8000);
            done.append("已把缓存刷入U盘");
        } catch (Exception e) {
            done.append("刷盘命令未成功(").append(e.getMessage()).append(")");
        }
        String mnt = findMount();
        if (mnt == null)
            return new Result(true, false, done.toString() + "，未检测到已挂载的U盘，可以拔出");
        try {
            runCmd("umount " + mnt, 8000);
            if (!new File(mnt).isDirectory())
                return new Result(true, false, done.toString() + "，已卸载 " + mnt + "，可以安全拔出U盘");
        } catch (Exception ignore) {}
        try {
            runCmd("sync", 4000);
        } catch (Exception ignore) {}
        return new Result(true, true, done.toString()
                + "；但系统未授予卸载权限(需root)，无法真正卸载。建议关机后再拔U盘");
    }

    static String findMount() {
        String[] dirs = {"/mnt/usb/sda1", "/mnt/usb/sda2", "/mnt/usb/sdb1",
                "/mnt/usbdisk", "/mnt/media_rw/sda1", "/storage/sda1"};
        for (String d : dirs) {
            File f = new File(d);
            if (f.isDirectory() && f.list() != null) return d;
        }
        return null;
    }

    private static String runCmd(String cmd, long timeoutMs) throws Exception {
        Process p = Runtime.getRuntime().exec(new String[]{"/system/bin/sh", "-c", cmd});
        StringBuilder sb = new StringBuilder();
        BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), "UTF-8"));
        try {
            String l;
            while ((l = br.readLine()) != null && sb.length() < 4096) sb.append(l).append('\n');
        } finally { br.close(); }
        int code = p.waitFor();
        if (code != 0 && sb.length() == 0) throw new IOException("cmd exit " + code);
        return sb.toString();
    }

    static String json(Result r) {
        return "{\"ok\":" + r.ok + ",\"warn\":" + r.warn
                + ",\"detail\":\"" + esc(r.detail) + "\"}";
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ");
    }
}
