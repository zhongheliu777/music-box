package com.fenghuo.musictv;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 启动入口：拉起常驻服务，显示控制地址；盒子上可直接安全弹出 U 盘。 */
public class MainActivity extends Activity {
    private TextView result;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        int pad = dp(24);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF101418);
        root.setPadding(pad, pad, pad, pad);

        TextView tv = new TextView(this);
        tv.setTextSize(20);
        tv.setTextColor(0xFFE8EAED);
        tv.setText("音乐盒子服务 v" + HttpServer.APP_VERSION + "\n\n控制端口: 5678\n地址: "
                + HttpServer.localIp() + ":5678\n\n上传目录: " + MusicLibrary.UPLOAD_DIR
                + "\nU盘目录: " + MusicLibrary.USB_DIR + "\n\n服务常驻运行，可退出本界面。");
        root.addView(tv);

        Button eject = new Button(this);
        eject.setText("安全弹出 U 盘（先刷盘，再尝试卸载）");
        eject.setTextSize(16);
        eject.setMinHeight(dp(56));
        eject.setAllCaps(false);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bp.topMargin = dp(24);
        root.addView(eject, bp);
        eject.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                result.setText("正在刷盘…");
                final UsbEject.Result r = UsbEject.eject();
                result.setText(r.warn ? "⚠ " + r.detail : "✔ " + r.detail);
            }
        });

        result = new TextView(this);
        result.setTextSize(14);
        result.setTextColor(0xFFB8C1CC);
        result.setPadding(0, dp(16), 0, 0);
        root.addView(result);

        setContentView(root);
        // targetSdk 22：Android 6.0+ 安装时自动授予 Manifest 权限，不弹运行时权限窗。
        // 无界面盒子无法点确认，所以走这条路；权限状态仍可在 /api/usb 的 perm 字段查看。
        startService(new Intent(this, PlaybackService.class));
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
