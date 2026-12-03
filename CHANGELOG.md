# 更新说明（Changelog）

本项目为抖音播放倍速控制 LSPosed 模块。以下按版本记录变更，最新版本在最上方。

---

## v38.4.0-api102（2026-12-02）

> 对应产物：`release/DYSpeed-API102-20261203.apk`
> 框架要求：LSPosed 2.1+ / libxposed API 102

### 修复（2026-12-03）

- **抖音内调速无法改变倍速**：上一版把模块 UI 设置设为永久最高优先级，导致抖音里手动调倍速后
  `getSpeedConfig()` 仍返回 UI 固定值，用户被锁死在固定倍速。现改为**抖音捕获值最高优先级**：
  抖音手动设置的倍速会被捕获并持续沿用到后续所有视频，不改就沿用、改了就更新；
  模块 UI 设置退为"无捕获时的默认倍速"，仅在用户主动保存时生效一次。
- **滑动切几个视频后倍速变回 1.0**：`isManual()` 把 `onTouchEvent` / `dispatchTouchEvent` 也算作
  手动操作，而抖音滑动切视频时它们在调用栈里，导致切视频重置的 1.0 被误当成"用户手动设了 1 倍速"
  捕获，后续视频就全是 1 倍速。现只认倍速菜单的明确点击回调（onClick / performClick），
  非 1.0 倍速仍无条件捕获，不受影响。

### 新增

- **兼容抖音 41.3.0**：播放器核心由 `X.1IJQ.LJJJJI(F)` 更换为 `X.1U88.LJJJJI(F)`，
  改为候选列表自动探测，同时兼容 41.2.0 与 41.3.0（版本切换只需重启抖音，无需重装模块）
- **模块 UI 重做**：卡片式布局，明确展示已适配抖音版本、框架要求、模块版本与源码地址
- **源码链接可点击跳转**：点击即在浏览器打开 `https://github.com/ynhololens/DYSpeed`
- **命令行快捷设置倍速**：
  ```bash
  adb shell am start -n com.dyPlaySpeed.Onely/.MainActivity --ef speed 3.0
  ```

### 修复

- **模块 UI 设置倍速不生效**：保存时写入时间戳 `speed_ui_ts` 与来源标记 `speed_from_ui`，
  hook 检测到新时间戳会清掉残留捕获值，让 UI 设置能生效（该优先级后续已按用户需求调整为捕获值优先）
- **binder 异步注入时序问题**：`Activity.onCreate()` 时 service 可能尚未连接，
  现通过等待回调队列 + 本地缓存回填 + 连接后自动同步解决，输入框不再空白、设置不再丢失

### 变更

- 完成 libxposed API 102 全量迁移（入口改为 `META-INF/xposed/java_init.list` + `XposedModule`，
  Hook 改为拦截器链模型，配置改用 RemotePreferences，移除全部 legacy Xposed API 调用）
- 按抖音版本自动选择 Hook 策略（38.x 走 legacy，41.x 走新倍速路径），不再两套盲目挂载
- 输入框改为纯数字键盘，避免中文输入法干扰

---

## 历史版本

| 版本 / 日期 | 主要变更 |
|---|---|
| 2026-11-24 | 首次适配 41.2.0；按版本自动切换 Hook 策略；提供 API 102 构建产物 |
| API 102 迁移 | 从 legacy Xposed API 迁移到 libxposed API 102（`XposedModule` + Hooker 链） |
| v1.3.0 | 新增跟随模式：自动捕获抖音内设置的倍速并沿用到后续视频 |
| 早期 | 基础倍速控制：SimPlayer / 通用类扫描 / MediaPlayer 拦截 / 配置拦截多策略 Hook |

---

## 兼容矩阵

| 抖音版本 | 策略 | 播放器核心 |
|---|---|---|
| 38.4.0（380401） | legacy | SimPlayer + 通用类扫描 |
| 41.2.0（410201） | v41 | `DSpeedPlayProvider.LLIIJI` + `X.1IJQ.LJJJJI(F)` |
| 41.3.0（410301） | v41 | `DSpeedPlayProvider.LLIIJI` + `X.1U88.LJJJJI(F)` |

> 说明：`release/DYSpeed-v38.4.0.apk` 为旧版 legacy 构建，不能当作 API 102 版本使用。
