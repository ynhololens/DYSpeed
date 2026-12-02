package com.dyPlaySpeed.Onely;

/**
 * 模块 App 与 hook 进程共享的配置键约定。
 *
 * group 必须使用模块包名；hook 进程通过
 * XposedInterface.getRemotePreferences(PREFS_GROUP) 只读访问，
 * 模块 App 通过 XposedService.getRemotePreferences(PREFS_GROUP) 写入。
 */
public final class PrefsConstants {

    public static final String PREFS_GROUP = "com.dyPlaySpeed.Onely";
    public static final String KEY_SPEED = "speed";
    /**
     * 倍速来源标记：1 = 用户在模块 UI 主动设置（固定倍速模式），
     * 0/缺失 = 仅抖音内捕获的跟随值。UI 主动设置优先级高于捕获值，
     * 否则用户在 UI 改倍速会永远被抖音进程残留的捕获值压住、看似无效。
     */
    public static final String KEY_SPEED_FROM_UI = "speed_from_ui";
    /**
     * UI 设置的毫秒时间戳。hook 进程据此判断配置是否更新：
     * 一旦变化就清掉抖音进程里残留的旧捕获倍速，让 UI 设置真正生效。
     */
    public static final String KEY_SPEED_UI_TS = "speed_ui_ts";
    public static final float DEFAULT_SPEED = 1.5f;

    private PrefsConstants() {
    }
}
