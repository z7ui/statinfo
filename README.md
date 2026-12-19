# StatInfo —— 失败记录（状态栏信息增强）

**状态：失败 / 未生效。此仓库仅作心路历程记录，不建议安装使用。**

## 目标

在三星 Galaxy S25 Ultra（One UI 8.5 / Android 16）状态栏右侧，像小米米客那样显示三项信息：

```
网速 0.1K  温度 28.9°C  功率 8.60W
```

数据源已确认全部可用（`/sys/class/power_supply/battery/`）：

- `voltage_now` = 3828000 µV
- `current_now` = -869531 µA（负 = 放电，正 = 充电）
- `temp` = 366（36.6°C）
- 功率 = |电压 × 电流|，实测放电约 3W

## 心路历程：为什么失败

### 尝试 1：hook `TextView.setText`，识别网速文本后追加

思路：三星状态栏网速显示是 `NetspeedView.mContentView`（`SwitchableDoubleShadowTextView`），它显示 `524.7 K/s`。hook `TextView.setText(CharSequence)`，当文本匹配网速格式时，改成 `524.7 K/s 36.6°C 3.3W`。

**结果**：hook 装上了（LSPosed 日志 `hook installed on TextView.setText`），但**从未命中**。网速文本的更新根本不走 `TextView.setText(CharSequence)` 这个重载——三星用的是别的路径（可能直接操作底层 text 或另一个重载）。

### 尝试 2：放宽匹配条件 + 加 HIT 日志

把正则从 `^\d+(\.\d+)?\s*[KMB]?B?/s$` 放宽到去掉所有空白后匹配，并加了 HIT 日志。

**结果**：仍然没有 HIT 日志。确认不是正则问题，是 hook 点根本不对。

### 尝试 3：hook `NetspeedView.onFinishInflate`，拿 mContentView 自己起定时器

思路：不依赖系统怎么设文本。hook `NetspeedView.onFinishInflate()`，反射拿到 `mContentView` 字段，起 2 秒定时器，从当前文本读出网速，拼上温度功率后自己 `setText`。

**结果**：编译安装成功，但设备多次 adb 断连，未能确认效果。用户最终反馈"没弄好"并卸载。

### 根本原因（事后总结）

1. **没有先看现成实现**：OneUIX、Notik SB 等模块都支持三星状态栏网速/温度，应该先看它们怎么 hook 的，而不是自己猜 hook 点。用户最后也点破了这一点："为什么不直接看别的软件怎么显示网速的呢。不要重复造轮子"。
2. **三星状态栏架构特殊**：时钟在 `com.samsung.systemui.notilus` 独立进程，状态栏图标用 `IndicatorGarden` 系列类，跟小米（米客）和 AOSP 都不同。照搬米客的 `StatusBarIconControllerImpl.setIcon` 注入方式不适用。
3. **调试成本高**：LSPosed 模块 hook SystemUI 需要反复软重启；kill lspd 会导致 daemon 与 system_server 失同步、数据库损坏，只能硬重启（会掉临时 root）。多次硬重启打断调试节奏。

## 正确的下一步（给后来人）

1. **先看 OneUIX 源码**（`SoClear/OneUIX`），它明确实现了三星 One UI 的网速 + 温度显示，hook 点是验证过的。
2. 复用它的 hook 点，而不是自己猜。
3. 温度/功率的 sysfs 读取逻辑可以直接用本仓库 `ModuleEntry.readInfo()`（已验证数据正确）。

## 本仓库内容

- `ModuleEntry.java`：三个尝试版本的最终形态（尝试 3，NetspeedView hook）
- `MainActivity.java`：开关 + 说明 + 更新检查（这部分是可用的）
- 各版本 APK：1.0.0 / 1.0.1 / 1.0.2

## 教训

- 遇到"显示某信息"的需求，**先搜现成模块怎么做的**，再动手。
- hook 系统控件前，先用日志确认 hook 是否真的命中（HIT 日志），别装上了就以为生效。
- LSPosed 调试：不要 kill lspd，软重启 SystemUI 即可；改数据库要在停 lspd 后操作，否则 WAL 覆盖。

## 许可

GPL-3.0
