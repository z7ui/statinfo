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

    private static volatile XposedModule selfModule = null;
    private static void dlog(String msg) {
        XposedModule m = selfModule;
        if (m != null) {
            try { m.log(Log.INFO, TAG, msg); } catch (Throwable ignored) {}
        }
    }

    private static final ExecutorService POOL = Executors.newSingleThreadExecutor();
    private static volatile Handler mainHandler = null;
    private static volatile TextView tickerView = null;   // 当前网速 TextView
    private static volatile String tickerBase = "";        // 当前网速基准文本（单行）

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        if (!"com.android.systemui".equals(param.getPackageName())) {
            return;
        }
        selfModule = this;
        hookClockLineSpacing();
        hookClockRealign(param.getDefaultClassLoader());
        try {
            Class<?> netspeedView = Class.forName(
                    "com.android.systemui.statusbar.policy.NetspeedView", false,
                    param.getDefaultClassLoader());
            // 参照 OneUIX：hook NetspeedView.update(Observable, Object) —— 网速刷新入口
            Method update = netspeedView.getDeclaredMethod("update", java.util.Observable.class, Object.class);
            Field contentField = findField(netspeedView, "mContentView");
            Field updatedField = findField(netspeedView, "mContentUpdated");
            if (contentField == null || updatedField == null) {
                log(Log.ERROR, TAG, "mContentView / mContentUpdated not found");
                return;
            }
            contentField.setAccessible(true);
            updatedField.setAccessible(true);

            hook(update)
                    .setPriority(XposedInterface.PRIORITY_DEFAULT)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HOOK_ID)
                    .intercept(chain -> {
                        Object result = chain.proceed(); // 先让系统设好网速文本
                        try {
                            Object self = chain.getThisObject();
                            if (!isEnabled((TextView) contentField.get(self))) {
                                return result;
                            }
                            TextView content = (TextView) contentField.get(self);
                            if (content == null) {
                                return result;
                            }
                            tryDualRow(self);
                            String cur = content.getText() == null ? "" : content.getText().toString();
                            // 先把系统原始的两行网速（605.6\nK/s）合并成一行
                            String flat = cur.replaceAll("\\s*\\n\\s*", " ");
                            String base = stripInfo(flat);
                            if (base.isEmpty()) {
                                return result;
                            }
                            String info = readInfo();
                            if (info.isEmpty()) {
                                return result;
                            }
                            // 温度功率放第二行
                            base = normalizeBase(base);
                            String next = base + " " + info;
                            tickerView = content;
                            tickerBase = base;
                            if (!cur.equals(next)) {
                                content.setText(next);
                                updatedField.setBoolean(self, true);
                            }
                            // 系统 scaleView() 会把字号重置回 status_bar_netspeed_size(8dp)，这里强制改回
                            applyNetspeedSize(content);
                            startTicker();
                            log(Log.INFO, TAG, "update: [" + cur.replace("\n", "\\n") + "] -> [" + next.replace("\n", "\\n") + "]");
                        } catch (Throwable t) {
                            log(Log.WARN, TAG, "render failed", t);
                        }
                        return result;
                    });
            // 系统 scaleView(float) 会按 status_bar_netspeed_size(8dp) 重设字号，hook 它之后改回 13sp
            try {
                Method scaleView = netspeedView.getDeclaredMethod("scaleView", float.class);
                hook(scaleView)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("statinfo.scaleview")
                        .intercept(chain -> {
                            Object r = chain.proceed();
                            try {
                                Object self = chain.getThisObject();
                                TextView c = (TextView) contentField.get(self);
                                if (c != null) {
                                    applyNetspeedSize(c);
                                }
                            } catch (Throwable ignored) {
                            }
                            return r;
                        });
            } catch (Throwable ignored) {
                // One UI 8.5 可能没有该方法
            }
            // 始终对 content 应用 13sp（首次进入时 scaleView 可能尚未触发）
            log(Log.INFO, TAG, "hook installed on NetspeedView.update (OneUIX style)");
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "install failed", t);
        }
    }


    /**
     * 网速控件字号统一设为 13dp。
     * 只有当前 px 值与目标不同才 setTextSize：避免每次 update 都 requestLayout，
     * 也避免与系统 scaleView(8dp) 互相覆盖时产生无意义的反复布局。
     */
    private static void applyNetspeedSize(TextView tv) {
        if (tv == null) {
            return;
        }
        float wantPx = 13f * tv.getResources().getDisplayMetrics().density;
        if (Math.abs(tv.getTextSize() - wantPx) > 0.5f) {
            tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, wantPx);
        }
    }

    /** 网速归一化：去掉 /s 和空格，"2.25 K/s" -> "2.25K"。 */
    private static String normalizeBase(String s) {
        if (s == null) {
            return "";
        }
        return s.replaceAll("(?i)/s", "").replaceAll("\\s+", "");
    }

    /** 兼容 One UI 8/9：App Freezer 写死的行距在 9 上让时钟两行被裁，按实际高度自适应压到安全值。 */
    private void hookClockLineSpacing() {
        try {
            Method m = TextView.class.getDeclaredMethod("setLineSpacing", float.class, float.class);
            hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("statinfo.linespacing")
                    .intercept(chain -> {
                        Object self = chain.getThisObject();
                        float extra = (Float) chain.getArg(0);
                        float mult = (Float) chain.getArg(1);
                        if (self instanceof TextView) {
                            TextView tv = (TextView) self;
                            String cn = tv.getClass().getName();
                            if (cn.contains("QSClockIndicatorView") && mult > 0.5f && mult < 1.5f) {
                                // One UI 9 (SDK 37+) 时钟容器高度收紧：1.0 行距会让第二行日期溢出被父容器裁掉。
                                // 解决：行距 0.85（放松又不至于过高）+ 关闭父链 clipChildren 让文字能画出容器
                                // + includeFontPadding=false 省出上下内边距。One UI 8 保持原样不动。
                                if (android.os.Build.VERSION.SDK_INT >= 37) {
                                    float want = 0.85f;
                                    Object[] args = chain.getArgs().toArray();
                                    args[1] = want;
                                    tv.setIncludeFontPadding(false);
                                    android.view.ViewParent pv = tv.getParent();
                                    int depth = 0;
                                    while (pv instanceof android.view.ViewGroup && depth < 4) {
                                        android.view.ViewGroup g = (android.view.ViewGroup) pv;
                                        if (g.getClipChildren()) {
                                            g.setClipChildren(false);
                                        }
                                        if (g.getClipToPadding()) {
                                            g.setClipToPadding(false);
                                        }
                                        pv = pv.getParent();
                                        depth++;
                                    }
                                    // 把 TextView 高度按文本实际需要撑开，避免日期底线被裁
                                    try {
                                        android.view.ViewGroup.LayoutParams lp = tv.getLayoutParams();
                                        android.text.Layout lay = tv.getLayout();
                                        if (lp != null && lp.height > 0 && lay != null) {
                                            int need = lay.getHeight() + tv.getPaddingTop() + tv.getPaddingBottom();
                                            if (lp.height < need) {
                                                lp.height = need;
                                                tv.setLayoutParams(lp);
                                            }
                                        }
                                    } catch (Throwable ignored) {
                                    }
                                    dlog("CLAMP sdk=37 " + mult + " -> " + want + " h=" + tv.getHeight()
                                            + " ty=" + tv.getTranslationY());
                                    return chain.proceed(args);
                                }
                            }
                        }
                        return chain.proceed();
                    });
            dlog("linespacing hook installed");
        } catch (Throwable t) {
            dlog("linespacing hook failed " + t);
        }
    }

    /**
     * One UI 9 新增 QSClockIndicatorView.realignText()：在 onLayout 里按 getTextBounds 单行宽度
     * 计算 setTranslationY 来"居中"。两行文本会被算歪（推到底部），且会覆盖任何外部 translationY。
     * 跳过它：让 TextView 走自身的 gravity(CENTER_VERTICAL) 居中，和 One UI 8 的行为一致。
     */
    private void hookClockRealign(ClassLoader cl) {
        try {
            Class<?> view = Class.forName(
                    "com.android.systemui.statusbar.policy.QSClockIndicatorView", false, cl);
            Method m = view.getDeclaredMethod("realignText");
            hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("statinfo.realign")
                    .intercept(chain -> {
                        if (android.os.Build.VERSION.SDK_INT >= 37) {
                            dlog("SKIP realignText");
                            return null; // 跳过原方法：不让它覆盖 translationY
                        }
                        return chain.proceed();
                    });
            dlog("realignText hook installed");
        } catch (Throwable t) {
            dlog("realignText hook skipped (8.x: no such method): " + t);
        }
    }

    private static volatile boolean dualDone = false;

    /**
     * 双排：不加大状态栏高度，把网速控件所在父容器重排成上下两半。
     * 参照米客 DualRowsStatusbarHook：用 layout_weight 均分原高度，上排放图标，下排放网速。
     */
    private static void tryDualRow(Object netspeedView) {
        if (dualDone || !(netspeedView instanceof android.view.View)) {
            return;
        }
        android.view.View nv = (android.view.View) netspeedView;
        android.view.ViewParent parent = nv.getParent();
        if (!(parent instanceof android.view.ViewGroup)) {
            return;
        }
        final android.view.ViewGroup oldParent = (android.view.ViewGroup) parent;
        android.view.View cur = nv;
        android.view.ViewGroup bar = null;
        while (cur.getParent() instanceof android.view.View) {
            cur = (android.view.View) cur.getParent();
            if (cur.getClass().getName().contains("PhoneStatusBarView")) {
                bar = (android.view.ViewGroup) cur;
                break;
            }
        }
        if (bar == null) {
            return;
        }
        dualDone = true;
        nv.post(() -> {
            try {
                android.content.Context ctx = nv.getContext();
                int idx = indexInParent(oldParent, nv);
                if (idx < 0) {
                    return;
                }
                android.widget.LinearLayout wrapper = new android.widget.LinearLayout(ctx);
                wrapper.setOrientation(android.widget.LinearLayout.VERTICAL);
                android.widget.LinearLayout upper = new android.widget.LinearLayout(ctx);
                upper.setGravity(android.view.Gravity.END | android.view.Gravity.CENTER_VERTICAL);
                android.widget.LinearLayout lower = new android.widget.LinearLayout(ctx);
                lower.setGravity(android.view.Gravity.END | android.view.Gravity.CENTER_VERTICAL);
                android.widget.LinearLayout.LayoutParams half =
                        new android.widget.LinearLayout.LayoutParams(-1, 0, 1f);
                upper.setLayoutParams(half);
                lower.setLayoutParams(half);
                wrapper.addView(upper);
                wrapper.addView(lower);
                android.view.ViewGroup host;
                int hostIdx;
                android.view.ViewParent gp = oldParent.getParent();
                if (gp instanceof android.view.ViewGroup) {
                    host = (android.view.ViewGroup) gp;
                    hostIdx = indexInParent(host, oldParent);
                } else {
                    return;
                }
                if (hostIdx < 0) {
                    return;
                }
                host.removeView(oldParent);
                host.addView(wrapper, hostIdx, oldParent.getLayoutParams());
                // 图标容器整体放到上排（不拆内部子view，避免双卡角标错位）
                oldParent.removeView(nv);
                upper.addView(oldParent, new android.widget.LinearLayout.LayoutParams(-1, -1));
                lower.addView(nv, new android.widget.LinearLayout.LayoutParams(-2, -1));
                // 下排文字略微下移，利用状态栏剩余空间
                nv.setTranslationY(1.5f * ctx.getResources().getDisplayMetrics().density);

                // 下排文字放大：找到网速内部的 TextView（mContentView）调大字号
                try {
                    java.lang.reflect.Field cf = findField(nv.getClass(), "mContentView");
                    if (cf != null) {
                        cf.setAccessible(true);
                        TextView tv = (TextView) cf.get(nv);
                        if (tv != null) {
                            applyNetspeedSize(tv);
                        }
                    }
                } catch (Throwable ignored) {
                }

                // 上排图标容器以右边缘为原点缩小：右边缘保持不动、只向左收。
                // 不再做 translationX（之前 +2.5dp 把电池推出右边界被裁掉）。
                // pivot 需在布局完成后设置，否则 width=0 时缩放原点会变成左边缘。
                oldParent.setScaleX(0.86f);
                oldParent.setScaleY(0.86f);
                oldParent.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
                    if (v.getWidth() > 0) {
                        v.setPivotX(v.getWidth());
                    }
                });
                if (oldParent.getWidth() > 0) {
                    oldParent.setPivotX(oldParent.getWidth());
                }
            } catch (Throwable ignored) {
            }
        });
    }

    private static int indexInParent(android.view.ViewGroup parent, android.view.View child) {
        for (int i = 0; i < parent.getChildCount(); i++) {
            if (parent.getChildAt(i) == child) {
                return i;
            }
        }
        return -1;
    }

    private static volatile boolean tickerStarted = false;

    /** 1 秒定时器：只刷新第二行的温度/功率，网速保留系统刷新的值。 */
    private static void startTicker() {
        if (tickerStarted) {
            return;
        }
        tickerStarted = true;
        if (mainHandler == null) {
            mainHandler = new Handler(Looper.getMainLooper());
        }
        POOL.execute(() -> {
            while (true) {
                try {
                    Thread.sleep(1000L);
                    final TextView tv = tickerView;
                    final String base = tickerBase;
                    if (tv == null || base == null || base.isEmpty()) {
                        continue;
                    }
                    String info = readInfo();
                    if (info.isEmpty()) {
                        continue;
                    }
                    mainHandler.post(() -> {
                        try {
                            String next = normalizeBase(base) + " " + info;
                            if (!next.equals(tv.getText().toString())) {
                                tv.setText(next);
                            }
                        } catch (Throwable ignored) {
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
        });
        // ticker started
    }

    /** 从当前文本里剥掉之前追加的温度功率，只留网速部分。 */
    private static String stripInfo(String s) {
        if (s == null) {
            return "";
        }
        // 新格式：网速\n温度功率 —— 取第一行
        String[] lines = s.split("\\n");
        if (lines.length >= 2) {
            return lines[0].trim();
        }
        // 旧格式兼容：网速 温度功率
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
