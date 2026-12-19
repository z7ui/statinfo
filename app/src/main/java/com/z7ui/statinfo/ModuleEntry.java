package com.z7ui.statinfo;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * StatInfo —— 复用三星状态栏网速控件，追加温度与充放电功率。
 *
 * <p>hook NetspeedView.onFinishInflate，拿到mContentView(TextView)，
 * 起2秒定时器把文本改成 "网速 温度 功率"。网速从当前文本读取（去掉已追加部分），
 * 温度/功率从sysfs读。不新建View、不改布局。</p>
 */
public final class ModuleEntry extends XposedModule {

    private static final String TAG = "StatInfo";
    private static final String HOOK_ID = "statinfo.netspeed";
    private static final String KEY_ENABLED = "z7ui_statinfo_enabled";
    private static final String BATTERY = "/sys/class/power_supply/battery/";
    private static final long REFRESH_MS = 2000L;

    private static final ExecutorService POOL = Executors.newSingleThreadExecutor();
    private static volatile Handler mainHandler = null;

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        if (!"com.android.systemui".equals(param.getPackageName())) {
            return;
        }
        try {
            Class<?> netspeedView = Class.forName(
                    "com.android.systemui.statusbar.policy.NetspeedView", false,
                    param.getDefaultClassLoader());
            Method onFinishInflate = netspeedView.getDeclaredMethod("onFinishInflate");

            hook(onFinishInflate)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HOOK_ID)
                    .intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            Object self = chain.getThisObject();
                            Field f = findField(self.getClass(), "mContentView");
                            if (f == null) {
                                log(Log.WARN, TAG, "mContentView not found");
                                return result;
                            }
                            f.setAccessible(true);
                            final TextView content = (TextView) f.get(self);
                            if (content == null) {
                                return result;
                            }
                            if (mainHandler == null) {
                                mainHandler = new Handler(Looper.getMainLooper());
                            }
                            log(Log.INFO, TAG, "NetspeedView hooked, start ticker");
                            startTicker(content);
                        } catch (Throwable t) {
                            log(Log.WARN, TAG, "hook failed", t);
                        }
                        return result;
                    });
            log(Log.INFO, TAG, "hook installed on NetspeedView.onFinishInflate");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "install failed", t);
        }
    }

    private static void startTicker(final TextView content) {
        POOL.execute(() -> {
            while (true) {
                try {
                    Thread.sleep(REFRESH_MS);
                    if (!isEnabled(content)) {
                        continue;
                    }
                    String info = readInfo();
                    if (info.isEmpty()) {
                        continue;
                    }
                    mainHandler.post(() -> {
                        try {
                            String cur = content.getText() == null ? "" : content.getText().toString();
                            String base = stripInfo(cur);
                            if (base.isEmpty()) {
                                return;
                            }
                            String next = base + " " + info;
                            if (!cur.equals(next)) {
                                content.setText(next);
                            }
                        } catch (Throwable ignored) {
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
        });
    }

    /** 从当前文本里剥掉之前追加的温度功率，只留网速部分。 */
    private static String stripInfo(String s) {
        if (s == null) {
            return "";
        }
        int i = s.indexOf('°');
        if (i < 0) {
            i = s.indexOf("W");
        }
        if (i > 0) {
            return s.substring(0, i).trim();
        }
        return s.trim();
    }

    private static String readInfo() {
        try {
            int temp = readInt(BATTERY + "temp");
            int voltUv = readInt(BATTERY + "voltage_now");
            int currUa = readInt(BATTERY + "current_now");
            if (temp == Integer.MIN_VALUE || voltUv == Integer.MIN_VALUE || currUa == Integer.MIN_VALUE) {
                return "";
            }
            String t = String.format(Locale.US, "%.1f°C", temp / 10f);
            double watts = Math.abs(voltUv / 1_000_000.0 * currUa / 1_000_000.0);
            return t + " " + String.format(Locale.US, "%.1fW", watts);
        } catch (Throwable t) {
            return "";
        }
    }

    private static int readInt(String path) {
        java.io.BufferedReader r = null;
        try {
            r = new java.io.BufferedReader(new java.io.FileReader(path));
            String line = r.readLine();
            return line == null ? Integer.MIN_VALUE : Integer.parseInt(line.trim());
        } catch (Throwable t) {
            return Integer.MIN_VALUE;
        } finally {
            if (r != null) {
                try { r.close(); } catch (Throwable ignored) {}
            }
        }
    }

    private static Field findField(Class<?> c, String name) {
        while (c != null) {
            try {
                return c.getDeclaredField(name);
            } catch (Throwable ignored) {
                c = c.getSuperclass();
            }
        }
        return null;
    }

    private static boolean isEnabled(TextView tv) {
        try {
            Context c = (Context) tv.getClass().getMethod("getContext").invoke(tv);
            if (c != null) {
                return Settings.Global.getInt(c.getContentResolver(), KEY_ENABLED, 1) == 1;
            }
        } catch (Throwable ignored) {
        }
        return true;
    }
}
