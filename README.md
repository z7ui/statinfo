# StatInfo —— 三星状态栏网速 + 温度 + 功率

在三星 Galaxy S25 Ultra（One UI 8.5 / Android 16）状态栏右侧，像小米米客那样显示三项信息：

```
1.01 K/s
41.2°C 1.7W
```

第一行是系统原生的网速（数字+单位），第二行是温度 + 实时充放电功率，1 秒刷新。

## 原理

hook `com.android.systemui.statusbar.policy.NetspeedView.update(Observable, Object)`（网速刷新入口，参照 OneUIX 的做法），在系统设好网速文本后：

1. 把系统两行网速 `605.6\nK/s` 合并成一行 `605.6 K/s`
2. 追加第二行 `41.2°C 1.7W`
3. 起 1 秒定时器只刷新第二行（温度/功率），网速保留系统自己的刷新节奏

数据源（`/sys/class/power_supply/battery/`）：

- `temp` = 412 → 41.2°C
- `voltage_now` / `current_now` → 功率 = |电压 × 电流|
- 电流负值 = 放电，正值 = 充电，取绝对值

## One UI 8 / 9 兼容

One UI 9（Android 17 / SDK 37）改了两处状态栏时钟行为（8.5 对比所得）：

1. `status_bar.xml` 里 `QSClockIndicatorView` 的 `includeFontPadding` 从 false 变 true
2. `QSClockIndicatorView` 新增 `realignText()`，在 `onLayout()` 里用 `getTextBounds` 按**单行**算 `setTranslationY` 做垂直居中——两行文本会被算歪推到底部，且每次都覆盖外部 translationY

StatInfo 的适配（SDK ≥ 37 才生效，One UI 8 完全不动）：
- 行距压到 0.85 + `setIncludeFontPadding(false)` + 父链 `clipChildren=false` + 按文本实际高度撑开 TextView
- **hook 掉 `realignText()`**（跳过），让 TextView 走自身 gravity=CENTER_VERTICAL，回到 One UI 8 的居中行为

一套 APK 同时兼容 8 和 9，无需分开刷包。

## 1.3.8 补充

下排字号 13dp 会被系统 `NetspeedView.scaleView(F)` 重置回 `status_bar_netspeed_size`(8dp)。已 hook `scaleView` 并在 update 后按需重设；用「当前 px == 目标 px 才跳过」守卫避免与系统互相覆盖时反复 requestLayout。

## 使用

1. 确保系统设置里已开启「显示网速」（状态栏能看到网速数字）
2. LSPosed 启用本模块，作用域勾选「系统界面」，重启作用域一次
3. 打开本 App 开关即可，无需重启

## 心路历程（为什么绕了一大圈）

这个模块的 v1.0.0 ~ v1.0.2 是失败的，记录在此避免重复踩坑：

### 失败的尝试

1. **hook `TextView.setText`**：hook 装上了但从未命中——网速文本不走 `TextView.setText(CharSequence)` 这个重载
2. **放宽正则 + 加 HIT 日志**：仍无命中，确认不是正则问题
3. **hook `NetspeedView.onFinishInflate` + 自己起定时器**：思路对但时机不对，且设备多次断连未验证

### 转折点

用户点醒："为什么不直接看别的软件怎么显示网速的呢。不要重复造轮子。"

于是去看 **OneUIX**（`SoClear/OneUIX`）的源码，发现它的 `NetWorkSpeed.kt` 用 native C 代码 hook `NetspeedView.update(Observable, Object)`，直接操作 `mContentView` 字段 setText——这才是正确的 hook 点。

### 最终方案

照搬 OneUIX 的 hook 点，用纯 Java 实现（不依赖 native）：hook `NetspeedView.update`，after 里改文本。一次命中。

### 教训

- 遇到"显示某信息"的需求，**先看现成模块怎么做的**，别自己猜 hook 点
- hook 系统控件前先加 HIT 日志确认命中，别装上了就以为生效
- LSPosed 调试：不要 kill lspd（会导致 daemon 崩溃、数据库损坏），软重启 SystemUI 即可

## 编译

```bash
./gradlew assembleRelease
```

签名用 `keystore/keystore.properties`。

## 许可

GPL-3.0
