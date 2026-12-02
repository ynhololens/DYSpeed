# 更新说明（Changelog）

本项目为抖音播放倍速控制 LSPosed 模块。以下按版本记录变更，最新版本在最上方。

---

## v38.4.0-api102（2026-12-02）

> 对应产物：`release/DYSpeed-API102-20261202.apk`
> 框架要求：LSPosed 2.1+ / libxposed API 102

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

- **模块 UI 设置倍速不生效**：根因是抖音进程的捕获值（`captured`）优先级最高，永久压住 UI 配置。
  现改为 UI 主动设置优先——保存时写入时间戳 `speed_ui_ts` 与来源标记 `speed_from_ui`，
  hook 检测到新时间戳会清掉残留捕获值，UI 设置立即生效；抖音内手动调倍速仍可实时捕获，随时切回跟随模式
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
