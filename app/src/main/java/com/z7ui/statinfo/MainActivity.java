package com.z7ui.statinfo;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** StatInfo 配置页：开关 + 版本 + 更新检查 + 链接。 */
public class MainActivity extends Activity {

    private static final String KEY_ENABLED = "z7ui_statinfo_enabled";
    private static final String MANIFEST = "https://www.z7ui.cn/apps-archive/version.json";
    private static final String SITE_BASE = "https://www.z7ui.cn/d/";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle(R.string.app_name);

        final float dp = getResources().getDisplayMetrics().density;
        int pad = (int) (18 * dp);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, pad);

        addText(box, R.string.app_name, 20f, true);
        addText(box, getString(R.string.version_fmt, versionName(), versionCode()), 13f, false);
        addText(box, "\n" + getString(R.string.main_intro), 14f, false);

        Switch sw = new Switch(this);
        sw.setText(R.string.switch_enable);
        sw.setChecked(isEnabled());
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        swLp.topMargin = (int) (14 * dp);
        sw.setLayoutParams(swLp);
        sw.setOnCheckedChangeListener((v, checked) -> {
            setEnabled(checked);
            Toast.makeText(this, checked ? "已开启" : "已关闭（下一秒网速刷新后恢复）", Toast.LENGTH_SHORT).show();
        });
        box.addView(sw);

        addText(box, "\n" + getString(R.string.main_howto), 13f, false);

        addSpace(box, dp);
        addButton(box, R.string.btn_update, v -> checkUpdate());
        addButton(box, R.string.btn_source, v -> openUrl("https://github.com/z7ui/statinfo"));
        addButton(box, R.string.btn_article, v -> openUrl("https://www.z7ui.cn/statinfo/"));
        addButton(box, R.string.btn_more, v -> openUrl("https://www.z7ui.cn/apps/"));

        ScrollView root = new ScrollView(this);
        root.addView(box);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });
        setContentView(root);
    }

    private boolean isEnabled() {
        try {
            return Settings.Global.getInt(getContentResolver(), KEY_ENABLED, 1) == 1;
        } catch (Throwable t) {
            return true;
        }
    }

    private void setEnabled(boolean on) {
        try {
            Settings.Global.putInt(getContentResolver(), KEY_ENABLED, on ? 1 : 0);
        } catch (Throwable t) {
            Toast.makeText(this, R.string.toast_root_hint, Toast.LENGTH_SHORT).show();
        }
    }

    private void addText(LinearLayout box, int resId, float size, boolean bold) {
        addText(box, getString(resId), size, bold);
    }

    private void addText(LinearLayout box, String text, float size, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(size);
        tv.setTextIsSelectable(true);
        if (bold) tv.setTypeface(null, android.graphics.Typeface.BOLD);
        box.addView(tv);
    }

    private void addSpace(LinearLayout box, float dp) {
        View space = new View(this);
        space.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, (int) (10 * dp)));
        box.addView(space);
    }

    private void addButton(LinearLayout box, int label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = (int) (6 * getResources().getDisplayMetrics().density);
        b.setLayoutParams(lp);
        box.addView(b);
    }

    private String versionName() {
        try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
        catch (Exception e) { return "?"; }
    }

    private int versionCode() {
        try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionCode; }
        catch (Exception e) { return 0; }
    }

    private void openUrl(String url) {
        try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))); }
        catch (Exception ignored) { Toast.makeText(this, "无法打开浏览器", Toast.LENGTH_SHORT).show(); }
    }

    private void checkUpdate() {
        new Thread(() -> {
            String version = "", notes = "", apk = "";
            int code = 0;
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(MANIFEST).openConnection();
                conn.setConnectTimeout(7000);
                conn.setReadTimeout(7000);
                if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) throw new IllegalStateException();
                StringBuilder sb = new StringBuilder();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                }
                JSONObject app = new JSONObject(sb.toString()).getJSONObject("apps").getJSONObject("statinfo");
                version = app.optString("version", "");
                code = app.optInt("versionCode", 0);
                notes = app.optString("notes", "");
                apk = app.optString("apk", "");
            } catch (Exception ignored) {
                runOnUiThread(() -> Toast.makeText(this, R.string.update_fail, Toast.LENGTH_SHORT).show());
                return;
            } finally {
                if (conn != null) conn.disconnect();
            }
            final String fv = version, fn = notes, fu = SITE_BASE + apk.replaceFirst("\\.apk$", "");
            final int fc = code;
            runOnUiThread(() -> {
                if (fc <= versionCode()) {
                    Toast.makeText(this, R.string.update_latest, Toast.LENGTH_SHORT).show();
                    return;
                }
                new AlertDialog.Builder(this)
                        .setTitle(getString(R.string.update_new_title, fv))
                        .setMessage(fn)
                        .setPositiveButton(R.string.update_download, (d, w) -> openUrl(fu))
                        .setNegativeButton(android.R.string.cancel, null)
                        .show();
            });
        }, "statinfo-update").start();
    }
}
