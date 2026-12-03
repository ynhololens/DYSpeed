package com.dyPlaySpeed.Onely;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.view.View;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.HotReloadingParam;
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam;

/**
 * 抖音播放倍速 - 主 Hook 类（libxposed API 102）
 *
 * 注意：API 102 禁止调用 de.robv.android.xposed.* 遗留 API，
 * 所有 hook / 配置读取 / 日志均使用 XposedModule 提供的现代接口。
 *
 * @author MarsGao
 */
public class MainHook extends XposedModule {

    private static final String TAG = "DYSpeed";
    private static final long RETRY_DELAY_MS = 3000L;
    /** 等待 Application 可用后再按版本挂载专属 Hook */
    private static final long VERSION_DETECT_DELAY_MS = 500L;
    // 抖音切视频时新播放器的 1.0 不经过任何被 hook 的 setSpeed 入口，
    // 只能靠强制循环轮询套用插件倍速。间隔压到 500ms，把“先 1 倍后 2 倍”的窗口缩到肉眼不可见。
    private static final long SPEED_FORCE_INTERVAL_MS = 500L;
    private static final int MAX_PLAYER_FAILURES = 5;
    private static final String CAPTURED_PREFS = "dy_speed_follow";
    /**
     * 播放器“年龄”门槛：登记超过该时长的播放器速度变成 1.0，
     * 视为用户手动恢复常速并捕获；新播放器的 1.0 视为切视频重置，不捕获。
     */
    private static final long PLAYER_AGE_MIN_MS = 2000L;
    /** 屏幕点击后的时间窗口：窗口内播放器变成 1.0 视为用户手动设置（点击倍速选项） */
    private static final long CLICK_WINDOW_MS = 1000L;
    /** 最近一次 View 点击（performClick）的时间戳；滑动切视频不触发点击，不会污染 */
    private static volatile long lastManualClickAt = 0L;
    /** 升级后清理一次旧版误捕获的 1.0，避免它一直压住模块配置 */
    private static final String CAPTURED_FIX_MARKER = "captured_reset_fix_v1";
    /** 41.3.0 更换播放器核心后再清一次，避免残留 1.0 压住模块配置 */
    private static final String CAPTURED_FIX_MARKER_V2 = "captured_reset_fix_v2";

    /** 抖音 41.x 新的倍速核心（旧 SimPlayer 已不存在） */
    private static final String CLS_SPEED_PROVIDER =
            "com.ss.android.ugc.aweme.o.oplayer.client.speed.provider.speed.DSpeedPlayProvider";
    // 41.2.0 用 X.1IJQ，41.3.0 换成 X.1U88；都在 DSpeedPlayProvider 里被调用
    private static final String[] CLS_PLAYER_CORES = {"X.1U88", "X.1IJQ"};

    /** 主版本号 >= 41（或 versionCode >= 410000）使用新架构策略 */
    private static final int NEW_ARCH_MAJOR_VERSION = 41;
    private static final long NEW_ARCH_MIN_VERSION_CODE = 410000L;

    public static final String HOOK_PACKAGE_DY0 = "com.ss.android.ugc.aweme";
    public static final String HOOK_PACKAGE_DY1 = "com.ss.android.ugc.aweme.lite";
    public static final String HOOK_PACKAGE_DY2 = "com.ss.android.ugc.live";
    public static final String HOOK_PACKAGE_DY3 = "com.ss.android.ugc.aweme.mobile";

    private static final AtomicInteger HOOK_SEQ = new AtomicInteger(0);
    private static final ArrayList<Object> discoveredPlayers = new ArrayList<>();

    /** 每个播放器对象首次被发现的时间戳，用于区分“切视频重置的 1.0”和“用户手动改的 1.0” */
    private static final IdentityHashMap<Object, Long> playerFirstSeen = new IdentityHashMap<>();
    /** 连续调用失败次数，避免切视频后一次失败就把播放器永久丢弃 */
    private static final IdentityHashMap<Object, Integer> playerFailures = new IdentityHashMap<>();

    private volatile String processName = "";
    private volatile String douyinVersion = "unknown";
    private volatile boolean versionKnown = false;
    private volatile boolean useLegacyHooks = true;
    private volatile boolean useV41Hooks = false;
    private volatile boolean strategy1Hooked = false;
    private volatile boolean strategy2Hooked = false;
    private volatile boolean strategy3Hooked = false;
    private volatile boolean strategy4Hooked = false;
    private volatile boolean v41SpeedHooked = false;
    private volatile boolean v41PlayerHooked = false;
    private volatile boolean loopRunning = false;
    private volatile boolean debugForceLogged = false;

    /** hook 进程内只读，来自模块 App 通过 libxposed service 写入的 RemotePreferences */
    private SharedPreferences modulePrefs;
    private static Application application;

    /**
     * 防止策略5（hook SharedPreferencesImpl.getFloat）与配置读取互相递归。
     * 旧版 XSharedPreferences 直接读文件，不经过 getFloat；API 102 改用
     * getSharedPreferences 后会重入同一个 hook，导致 native 栈溢出闪退。
     */
    private static final ThreadLocal<Boolean> readingConfig = new ThreadLocal<>();

    // ==================== 生命周期 ====================

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        processName = param.getProcessName();
        try {
            modulePrefs = getRemotePreferences(PrefsConstants.PREFS_GROUP);
            logi("模块已加载，进程=" + processName);
            debug("module loaded " + processName);
        } catch (Throwable t) {
            loge("RemotePreferences 不可用（使用默认倍速）: " + t);
        }
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        try {
            String pkg = param.getPackageName();
            if (!isDouyinPackage(pkg)) return;
            // 只处理主进程，避免子进程重复挂载
            if (!pkg.equals(processName)) return;

            detectDouyinVersion(pkg);

            // 清理升级前残留的误捕获倍速（抖音切视频重置为1.0时被记成“用户设置”）
            clearStaleCapturedOnce();

            ClassLoader cl = param.getClassLoader();
            // 以下为两个版本通用策略，立即挂载
            safeHook(this::hookMediaPlayer);
            safeHook(() -> hookActivity(cl));
            safeHook(this::hookPrefsRead);
            // 监听屏幕点击：用于识别“用户手动改倍速”动作（选 1.0 时与切视频重置区分）
            safeHook(this::hookViewClick);
            // 版本专属 Hook 放到短延迟线程里，等 Application 可用来准确识别版本
            scheduleRetryAndForce(cl, pkg);
        } catch (Throwable t) {
            loge("onPackageReady: " + t);
        }
    }

    /**
     * 本模块包含后台线程和定时循环，无法保证旧代码状态可安全交接，
     * 因此拒绝热重载（需要热重载时应重启目标应用）。
     */
    @Override
    public boolean onHotReloading(HotReloadingParam param) {
        logi("拒绝热重载：模块含后台定时循环");
        return false;
    }

    private boolean isDouyinPackage(String pkg) {
        return HOOK_PACKAGE_DY0.equals(pkg) || HOOK_PACKAGE_DY1.equals(pkg)
                || HOOK_PACKAGE_DY2.equals(pkg) || HOOK_PACKAGE_DY3.equals(pkg);
    }

    /**
     * 按抖音版本选择策略：38.x 用 SimPlayer 旧路径，41.x 用 DSpeedPlayProvider / X.1IJQ 新路径。
     * 版本号取不到时两套都挂，靠 loadClass 失败静默跳过，保证未知版本仍有兼容性。
     */
    private void detectDouyinVersion(String pkg) {
        String name = null;
        long code = -1L;
        android.content.pm.PackageInfo pi = null;
        try {
            Application app = currentApplication();
            if (app != null) pi = app.getPackageManager().getPackageInfo(pkg, 0);
        } catch (Throwable ignored) { /* 稍后重试 */ }
        if (pi == null) {
            try {
                // onPackageReady 阶段 Application 可能还没实例化，退而用系统 Context
                Object at = Class.forName("android.app.ActivityThread")
                        .getMethod("currentActivityThread").invoke(null);
                Object ctx = at.getClass().getMethod("getSystemContext").invoke(at);
                if (ctx instanceof Context) {
                    pi = ((Context) ctx).getPackageManager().getPackageInfo(pkg, 0);
                }
            } catch (Throwable ignored) { /* 稍后重试 */ }
        }
        if (pi != null) {
            name = pi.versionName;
            code = pi.getLongVersionCode();
        }

        int major = parseMajorVersion(name);
        boolean known = false;
        boolean newArch = false;
        if (major > 0) {
            known = true;
            newArch = major >= NEW_ARCH_MAJOR_VERSION;
        } else if (code > 0) {
            known = true;
            newArch = code >= NEW_ARCH_MIN_VERSION_CODE;
        }

        useLegacyHooks = !known || !newArch;
        useV41Hooks = !known || newArch;
        versionKnown = known;
        douyinVersion = (name == null ? "?" : name) + " (" + code + ")";
        logi("抖音版本 " + douyinVersion + " -> "
                + (useV41Hooks && !useLegacyHooks ? "v41 新策略"
                : useLegacyHooks && !useV41Hooks ? "legacy 旧策略" : "双策略兼容"));
        debug("version " + douyinVersion + " newArch=" + newArch + " known=" + known);
    }

    private static int parseMajorVersion(String versionName) {
        if (versionName == null) return -1;
        int i = 0;
        int len = versionName.length();
        while (i < len && !Character.isDigit(versionName.charAt(i))) i++;
        int start = i;
        while (i < len && Character.isDigit(versionName.charAt(i))) i++;
        if (start == i) return -1;
        try {
            return Integer.parseInt(versionName.substring(start, i));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** 任何被识别的播放器都登记进来，切视频后新播放器也能被后续循环覆盖 */
    private static void registerPlayer(Object player) {
        if (player == null) return;
        synchronized (discoveredPlayers) {
            if (!discoveredPlayers.contains(player)) {
                // 防止长时间刷视频导致播放器对象无限堆积
                if (discoveredPlayers.size() >= 32) {
                    Object oldest = discoveredPlayers.remove(0);
                    playerFailures.remove(oldest);
                    playerFirstSeen.remove(oldest);
                }
                discoveredPlayers.add(player);
                playerFailures.remove(player);
                long now = SystemClock.elapsedRealtime();
                playerFirstSeen.put(player, now);
                // 新对象首次登记 = 可能刚切视频；capture 判定 1.0 时用它排除切视频重置
                lastPlayerRegisteredAt = now;
            }
        }
    }

    private XposedInterface.HookHandle addHook(Method method, XposedInterface.Hooker hooker) {
        return hook(method)
                .setId("dyspeed." + HOOK_SEQ.incrementAndGet())
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(hooker);
    }

    private void safeHook(Runnable hook) {
        try {
            hook.run();
        } catch (Throwable t) {
            loge("hook 注册失败: " + t);
        }
    }

    // ==================== 延迟重试 + 强制倍速 ====================

    private void scheduleRetryAndForce(final ClassLoader cl, final String pkg) {
        new Thread(() -> {
            try {
                Thread.sleep(VERSION_DETECT_DELAY_MS);
            } catch (InterruptedException e) {
                return;
            }
            if (!versionKnown) detectDouyinVersion(pkg);

            // 按版本挂载专属 Hook（未知版本时两套都挂）
            if (useLegacyHooks) {
                if (!strategy1Hooked) safeHook(() -> hookSimPlayer(cl));
                if (!strategy2Hooked) safeHook(() -> hookGeneralScan(cl));
            }
            if (useV41Hooks) {
                safeHook(() -> hookV41SpeedProvider(cl));
                safeHook(() -> hookV41PlayerCore(cl));
            }

            try {
                Thread.sleep(Math.max(0L, RETRY_DELAY_MS - VERSION_DETECT_DELAY_MS));
            } catch (InterruptedException e) {
                return;
            }
            if (!strategy3Hooked) safeHook(this::hookMediaPlayer);
            if (!strategy4Hooked) safeHook(() -> hookActivity(cl));
            safeHook(this::hookPrefsRead);
            startForceLoop();
        }, "dyspeed-init").start();
    }

    // ==================== 策略1: SimPlayer ====================

    private void hookSimPlayer(ClassLoader cl) {
        if (strategy1Hooked) return;
        try {
            Class<?> clazz = cl.loadClass(
                    "com.ss.android.ugc.aweme.video.simplayer.SimPlayer");

            final String[] speedMethods = {
                    "setSpeed", "setPlaySpeed", "setPlaybackSpeed", "setSpeedInMultiplier"
            };

            // 1) 倍速方法：拦截参数并捕获抖音自身设置
            for (Method m : clazz.getDeclaredMethods()) {
                if (Modifier.isAbstract(m.getModifiers())) continue;
                if (!isOneOf(m.getName(), speedMethods)) continue;

                addHook(m, chain -> {
                    Object[] newArgs = null;
                    try {
                        // 前置登记：新 SimPlayer 首次出现即视为切视频信号
                        registerPlayer(chain.getThisObject());
                        List<Object> args = chain.getArgs();
                        if (!args.isEmpty() && args.get(0) instanceof Number) {
                            float cur = ((Number) args.get(0)).floatValue();
                            float target = getSpeedConfig();
                            // 捕获：抖音里改的倍速记进插件；切视频重置的 1.0 忽略（见 shouldCapture）
                            // 捕获后 target=cur，下一步 cur==target 不会改写，抖音的新倍速直接生效
                            if (Math.abs(cur - target) > 0.01f && shouldCapture(cur)) {
                                saveCapturedSpeed(cur);
                                target = cur;
                            }
                            if (Math.abs(cur - target) > 0.01f) {
                                if (Math.abs(cur - 1.0f) < 0.01f
                                        && SystemClock.elapsedRealtime() - lastPlayerRegisteredAt >= 3000L) {
                                    // 播放中途出现的 1.0（无新播放器）= 用户手动恢复常速：
                                    // 放行写入播放器，交由 force loop capture 记住
                                    noteOnePass();
                                    debug("放行1.0 等待年龄判定");
                                } else {
                                    // 切视频重置（新播放器 3 秒内登记过）或其他值：直接改写，无缝
                                    // getArgs() 返回的 List 不可变，必须用 proceed(Object[]) 传新参数
                                    newArgs = args.toArray();
                                    newArgs[0] = target;
                                    logi("拦截 " + cur + "->" + target + "x");
                                }
                            }
                        }
                    } catch (Throwable t) {
                        loge("策略1 前置: " + t);
                    }

                    Object result = newArgs != null ? chain.proceed(newArgs) : chain.proceed();
                    registerPlayer(chain.getThisObject());
                    try {
                        float target = getSpeedConfig();
                        // 刚放行 1.0 时跳过强制扫描，给 capture 的年龄判定留窗口，
                        // 否则会立刻把播放器拉回旧倍速，1.0 永远读不到
                        if (Math.abs(target - 1.0f) > 0.01f && !onePassRecently()) {
                            scanInternal(chain.getThisObject(), target);
                        }
                    } catch (Throwable t) { /* 静默 */ }
                    return result;
                });
            }

            // 2) 其余非抽象方法：调用后补齐倍速（保持原有行为）
            for (Method m : clazz.getDeclaredMethods()) {
                String mn = m.getName();
                if (mn.startsWith("access$") || mn.startsWith("get")
                        || mn.equals("toString") || mn.equals("hashCode")
                        || mn.equals("equals") || mn.equals("clone")
                        || Modifier.isAbstract(m.getModifiers())) continue;
                if (isOneOf(mn, speedMethods)) continue;

                addHook(m, chain -> {
                    Object result = chain.proceed();
                    try {
                        float target = getSpeedConfig();
                        // 刚放行 1.0 时跳过，理由同上：不能立刻把播放器拉回旧倍速
                        if (Math.abs(target - 1.0f) > 0.01f && !onePassRecently()) {
                            callMethodQuiet(chain.getThisObject(), "setSpeed", target);
                        }
                    } catch (Throwable t) { /* 静默 */ }
                    return result;
                });
            }

            strategy1Hooked = true;
            logi("策略1 SimPlayer 已挂载");
        } catch (Throwable t) {
            loge("策略1 挂载失败: " + t);
        }
    }

    private static boolean isOneOf(String name, String[] candidates) {
        for (String c : candidates) {
            if (c.equals(name)) return true;
        }
        return false;
    }

    // ==================== SimPlayer 内部扫描 ====================

    private void scanInternal(Object obj, float speed) {
        if (obj == null) return;
        IdentityHashMap<Object, Boolean> visited = new IdentityHashMap<>();
        recursiveScan(obj, speed, visited, 0);
    }

    private void recursiveScan(Object obj, float speed,
                               IdentityHashMap<Object, Boolean> visited, int depth) {
        if (obj == null || depth > 4 || visited.containsKey(obj)) return;
        visited.put(obj, Boolean.TRUE);

        String[] methods = {"setSpeed", "setPlaySpeed", "setPlaybackSpeed"};
        Class<?> clz = obj.getClass();
        String cn = clz.getName();
        if (cn.startsWith("java.") || cn.startsWith("android.")) return;

        int d = 0;
        while (clz != null && clz != Object.class && d < 6) {
            for (Field f : clz.getDeclaredFields()) {
                try {
                    f.setAccessible(true);
                    Object v = f.get(obj);
                    if (v == null) continue;
                    String fn = f.getName().toLowerCase();
                    String vcn = v.getClass().getName();
                    if (!fn.contains("player") && !fn.contains("delegate") && !fn.contains("inner")
                            && !fn.contains("impl") && !fn.contains("engine") && !fn.contains("session")
                            && !vcn.contains("Player") && !vcn.contains("Session")) continue;

                    for (String mn : methods) {
                        callMethodQuiet(v, mn, speed);
                        registerPlayer(v);
                    }
                    recursiveScan(v, speed, visited, depth + 1);
                } catch (Throwable t) { /* 跳过 */ }
            }
            clz = clz.getSuperclass();
            d++;
        }
    }

    // ==================== 策略2: 通用扫描 ====================

    private void hookGeneralScan(ClassLoader cl) {
        if (strategy2Hooked) return;
        String[][] candidates = {
                {"com.ss.android.ugc.aweme.video.simplayer", "SimPlayer"},
                {"com.ss.android.ugc.aweme.player", "AbsPlayer"},
                {"com.ss.android.ugc.aweme.player", "Player"},
                {"com.bytedance.playerkit.player", "Player"},
                {"com.bytedance.playerkit.player", "IMediaPlayer"},
                {"com.bytedance.android.horizon.player", "HorizonPlayerController"},
                {"com.ss.android.ugc.aweme.feed.controller", "FeedPlayerWrapper"},
                {"com.ss.android.ugc.aweme.horizon.horizonplayer", "DHorizonPlayerImpl"},
        };
        String[] speedMethods = {"setSpeed", "setPlaySpeed", "setPlaybackSpeed"};
        int hooked = 0;
        for (String[] pkgCls : candidates) {
            try {
                Class<?> clazz = cl.loadClass(pkgCls[0] + "." + pkgCls[1]);
                for (String mn : speedMethods) {
                    final Method m = findMethod(clazz, mn, float.class);
                    if (m == null) continue;

                    addHook(m, chain -> {
                        Object[] newArgs = null;
                        try {
                            registerPlayer(chain.getThisObject());
                            List<Object> args = chain.getArgs();
                            if (!args.isEmpty() && args.get(0) instanceof Number) {
                                float cur = ((Number) args.get(0)).floatValue();
                                float target = getSpeedConfig();
                                if (Math.abs(cur - target) > 0.01f && shouldCapture(cur)) {
                                    saveCapturedSpeed(cur);
                                    target = cur;
                                }
                                if (Math.abs(cur - target) > 0.01f) {
                                    if (Math.abs(cur - 1.0f) < 0.01f
                                            && SystemClock.elapsedRealtime() - lastPlayerRegisteredAt >= 3000L) {
                                        // 播放中途的 1.0 = 用户手动恢复常速：放行，交由 capture 记住
                                        noteOnePass();
                                        debug("策略2 放行1.0 等待年龄判定");
                                    } else {
                                        newArgs = args.toArray();
                                        newArgs[0] = target;
                                        logi("策略2 拦截 " + cur + "->" + target + "x");
                                    }
                                }
                            }
                        } catch (Throwable t) { /* 静默 */ }
                        Object result = newArgs != null ? chain.proceed(newArgs) : chain.proceed();
                        registerPlayer(chain.getThisObject());
                        return result;
                    });
                    hooked++;
                }
            } catch (Throwable t) { /* 忽略 */ }
        }
        if (hooked > 0) {
            strategy2Hooked = true;
            logi("策略2 通用扫描 已挂载 " + hooked + " 个方法");
        }
    }

    // ==================== 策略3: MediaPlayer ====================

    private void hookMediaPlayer() {
        if (strategy3Hooked) return;
        try {
            Method m = MediaPlayer.class.getDeclaredMethod(
                    "setPlaybackParams", PlaybackParams.class);
            addHook(m, chain -> {
                Object[] newArgs = null;
                try {
                    List<Object> args = chain.getArgs();
                    PlaybackParams params = (PlaybackParams) args.get(0);
                    float cur = params.getSpeed();
                    float target = getSpeedConfig();
                    if (Math.abs(cur - target) > 0.01f && shouldCapture(cur)) {
                        saveCapturedSpeed(cur);
                        target = cur;
                    }
                    // 1.0：切视频重置（新播放器 3 秒内登记过）改写为 target；播放中途的放行
                    if (Math.abs(cur - 1.0f) < 0.01f
                            && Math.abs(target - 1.0f) > 0.01f) {
                        if (SystemClock.elapsedRealtime() - lastPlayerRegisteredAt < 3000L) {
                            params.setSpeed(target);
                            newArgs = args.toArray();
                            newArgs[0] = params;
                        } else {
                            noteOnePass();
                            debug("策略3 放行1.0 等待年龄判定");
                        }
                    }
                } catch (Throwable t) { /* 静默 */ }
                Object result = newArgs != null ? chain.proceed(newArgs) : chain.proceed();
                registerPlayer(chain.getThisObject());
                return result;
            });
            strategy3Hooked = true;
            logi("策略3 MediaPlayer 已挂载");
        } catch (Throwable t) {
            loge("策略3 挂载失败: " + t);
        }
    }

    // ==================== 策略4: Activity 反射 ====================

    private void hookActivity(ClassLoader cl) {
        if (strategy4Hooked) return;
        try {
            Class<?> activityClass = cl.loadClass("android.app.Activity");
            Method onResume = findMethod(activityClass, "onResume");
            if (onResume == null) return;

            addHook(onResume, chain -> {
                Object result = chain.proceed();
                try {
                    Object self = chain.getThisObject();
                    String name = self == null ? "" : self.getClass().getName();
                    if (!name.contains("video") && !name.contains("Video")
                            && !name.contains("feed") && !name.contains("Feed")
                            && !name.contains("aweme") && !name.contains("Aweme")) return result;
                    new Handler(Looper.getMainLooper())
                            .postDelayed(() -> scanActivity(self), 800);
                } catch (Throwable t) { /* 静默 */ }
                return result;
            });
            strategy4Hooked = true;
            logi("策略4 Activity 反射 已挂载");
        } catch (Throwable t) {
            loge("策略4 挂载失败: " + t);
        }
    }

    /**
     * 强制套用之前，先读当前 Activity 里播放器的实际倍速。
     * 用户在抖音倍速菜单改的值（如 3.0）不走我们 hook 的方法，
     * 但会真实反映在播放器上——这里读出来并捕获，避免被随后的强制套用覆盖回旧值。
     * 必须在 scanActivity（会写入 target）之前调用，否则读到的就是旧值。
     */
    private void captureUserSpeedFromActivity(Object activity) {
        float target = getSpeedConfig();
        long now = SystemClock.elapsedRealtime();
        Class<?> clz = activity.getClass();
        int depth = 0;
        while (clz != null && clz != Object.class && depth < 8) {
            for (Field f : clz.getDeclaredFields()) {
                try {
                    f.setAccessible(true);
                    Object v = f.get(activity);
                    if (v == null) continue;
                    String vcn = v.getClass().getName();
                    if (!vcn.contains("Player") && !vcn.contains("Session")) continue;
                    float cur = readSpeedQuiet(v);
                    if (cur <= 0f || Math.abs(cur - target) <= 0.01f) continue;
                    if (Math.abs(cur - 1.0f) < 0.01f) {
                        // 1.0 有两种来源，值上完全相同，靠信号组合区分：
                        //  1) 点击窗口：用户刚点击屏幕（倍速面板选项）后 1 秒内出现 1.0 → 手动设置
                        //  2) 放行链路：hook 刚把 1.0 放行写入播放器（lastOnePassAt 近），
                        //     且最近 3 秒没有新播放器登记（排除切视频重置），
                        //     且播放器已在播一段时间（年龄 ≥2 秒或从未登记过的新发现）
                        //     → 播放中途手动恢复常速
                        //  都不满足（新播放器 + 无点击）= 切视频重置 → 不捕获
                        boolean clickWindow = now - lastManualClickAt < CLICK_WINDOW_MS;
                        Long seenAt;
                        synchronized (discoveredPlayers) {
                            seenAt = playerFirstSeen.get(v);
                        }
                        boolean oldPlayer = (seenAt == null)
                                || (now - seenAt >= PLAYER_AGE_MIN_MS);
                        boolean manualViaPass = onePassRecently()
                                && now - lastPlayerRegisteredAt >= 3000L
                                && oldPlayer;
                        if (!clickWindow && !manualViaPass) continue;
                    }
                    // 非 1.0 的新值（0.75/2.0/3.0 等）：切视频重置只会是 1.0，不会混淆，直接捕获
                    saveCapturedSpeed(cur);
                    debug("捕获用户倍速(播放器) " + target + "->" + cur
                            + (now - lastManualClickAt < CLICK_WINDOW_MS ? " (点击后)" : ""));
                    logi("捕获用户在抖音设置的倍速: " + cur + "x");
                    return; // 捕获一个即可，避免历史播放器残留值干扰
                } catch (Throwable t) { /* 跳过 */ }
            }
            clz = clz.getSuperclass();
            depth++;
        }
    }

    /**
     * 监听屏幕点击（android.view.View.performClick，framework 类不被混淆）。
     * 用户在倍速面板点选项时必然经过这里；滑动切视频不产生点击，不会误标记。
     * 点击时间戳供 force loop 判定“1.0 是手动设置还是切视频重置”。
     */
    private void hookViewClick() {
        try {
            java.lang.reflect.Method m = View.class.getDeclaredMethod("performClick");
            addHook(m, chain -> {
                lastManualClickAt = SystemClock.elapsedRealtime();
                return chain.proceed();
            });
            logi("屏幕点击监听 已挂载（用于识别手动倍速设置）");
        } catch (Throwable t) {
            loge("屏幕点击监听挂载失败: " + t);
        }
    }

    private void scanActivity(Object activity) {
        float speed = getSpeedConfig();
        Class<?> clz = activity.getClass();
        int depth = 0;
        while (clz != null && clz != Object.class && depth < 8) {
            for (Field f : clz.getDeclaredFields()) {
                try {
                    f.setAccessible(true);
                    Object v = f.get(activity);
                    if (v == null) continue;
                    String vcn = v.getClass().getName();
                    if (vcn.contains("Player") || vcn.contains("Session")) {
                        trySetSpeed(v, speed);
                        registerPlayer(v);
                    }
                } catch (Throwable t) { /* 跳过 */ }
            }
            clz = clz.getSuperclass();
            depth++;
        }
    }

    private static boolean trySetSpeed(Object obj, float speed) {
        if (obj == null) return false;
        if (callMethodQuiet(obj, "setSpeed", speed)) return true;
        if (callMethodQuiet(obj, "setPlaySpeed", speed)) return true;
        if (callMethodQuiet(obj, "setPlaybackSpeed", speed)) return true;
        if (callMethodQuiet(obj, "setSpeedRatio", speed)) return true;
        // 抖音 41.x 混淆后的方法名
        if (callMethodQuiet(obj, "LJJJJI", speed)) return true;
        if (callMethodQuiet(obj, "LJJIII", speed)) return true;
        if (obj instanceof MediaPlayer) {
            try {
                MediaPlayer mp = (MediaPlayer) obj;
                PlaybackParams params = mp.getPlaybackParams();
                params.setSpeed(speed);
                mp.setPlaybackParams(params);
                return true;
            } catch (Throwable t) { /* 忽略 */ }
        }
        return false;
    }

    // ==================== 抖音 41.x 新增策略 ====================

    /**
     * 新架构：DSpeedPlayProvider.LLIIJI(LX/0sli;) 是倍速配置的统一入口，
     * 参数对象的 LIZIZ 字段就是要设置的倍速。
     */
    private void hookV41SpeedProvider(ClassLoader cl) {
        if (v41SpeedHooked) return;
        try {
            Class<?> provider = cl.loadClass(CLS_SPEED_PROVIDER);
            Method method = null;
            for (Method m : provider.getDeclaredMethods()) {
                if ("LLIIJI".equals(m.getName()) && m.getParameterTypes().length == 1) {
                    method = m;
                    break;
                }
            }
            if (method == null) {
                debug("v41 speed provider method not found");
                return;
            }

            addHook(method, chain -> {
                try {
                    List<Object> args = chain.getArgs();
                    if (!args.isEmpty() && args.get(0) != null) {
                        Object cfg = args.get(0);
                        Field field = findField(cfg.getClass(), "LIZIZ");
                        if (field != null && field.getType() == float.class) {
                            float cur = field.getFloat(cfg);
                            float target = getSpeedConfig();
                            if (Math.abs(cur - target) > 0.01f && shouldCapture(cur)) {
                                saveCapturedSpeed(cur);
                                target = cur;
                            }
                            if (Math.abs(cur - target) > 0.01f) {
                                if (Math.abs(cur - 1.0f) < 0.01f
                                        && SystemClock.elapsedRealtime() - lastPlayerRegisteredAt >= 3000L) {
                                    // 播放中途的 1.0 = 用户手动恢复常速：放行，交由 capture 记住
                                    noteOnePass();
                                    debug("v41 provider 放行1.0");
                                } else {
                                    field.setFloat(cfg, target);
                                    debug("v41 provider " + cur + "->" + target);
                                }
                            }
                        }
                    }
                } catch (Throwable t) {
                    debug("v41 provider err: " + t);
                }
                return chain.proceed();
            });
            v41SpeedHooked = true;
            logi("抖音41 倍速配置入口已挂载");
            debug("v41 provider hooked");
        } catch (Throwable t) {
            loge("抖音41 倍速配置入口挂载失败: " + t);
            debug("v41 provider hook fail: " + t);
        }
    }

    /**
     * 新架构播放器核心真正下发倍速的方法：
     * 41.2.0 = X.1IJQ.LJJJJI(F)，41.3.0 = X.1U88.LJJJJI(F)
     */
    private void hookV41PlayerCore(ClassLoader cl) {
        if (v41PlayerHooked) return;
        int hooked = 0;
        for (String clsName : CLS_PLAYER_CORES) {
            try {
                Class<?> core = cl.loadClass(clsName);
                Method method = findMethod(core, "LJJJJI", float.class);
                if (method == null) {
                    debug("v41 player core method not found: " + clsName);
                    continue;
                }

                addHook(method, chain -> {
                    Object[] newArgs = null;
                    try {
                        registerPlayer(chain.getThisObject());
                        List<Object> args = chain.getArgs();
                        if (!args.isEmpty() && args.get(0) instanceof Number) {
                            float cur = ((Number) args.get(0)).floatValue();
                            float target = getSpeedConfig();
                            if (Math.abs(cur - target) > 0.01f && shouldCapture(cur)) {
                                saveCapturedSpeed(cur);
                                target = cur;
                            }
                            if (Math.abs(cur - target) > 0.01f) {
                                if (Math.abs(cur - 1.0f) < 0.01f
                                        && SystemClock.elapsedRealtime() - lastPlayerRegisteredAt >= 3000L) {
                                    // 播放中途的 1.0 = 用户手动恢复常速：放行，交由 capture 记住
                                    // （registerPlayer 已在前置执行，切视频的新 core 会走改写分支）
                                    noteOnePass();
                                    debug("v41 core 放行1.0");
                                } else {
                                    newArgs = args.toArray();
                                    newArgs[0] = target;
                                    debug("v41 core " + cur + "->" + target);
                                }
                            }
                        }
                    } catch (Throwable t) {
                        debug("v41 core err: " + t);
                    }
                    return newArgs != null ? chain.proceed(newArgs) : chain.proceed();
                });
                hooked++;
                logi("抖音41 播放器核心已挂载: " + clsName);
                debug("v41 core hooked " + clsName);
            } catch (Throwable t) {
                debug("v41 core hook fail " + clsName + ": " + t);
            }
        }
        if (hooked > 0) {
            v41PlayerHooked = true;
            // 核心类换代后清一次残留的 1.0，避免它压住模块配置
            clearCapturedSpeed(CAPTURED_FIX_MARKER_V2);
        }
    }

    private static Field findField(Class<?> clz, String name) {
        Class<?> c = clz;
        while (c != null && c != Object.class) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    // ==================== 策略5: 拦截配置读取 ====================

    private void hookPrefsRead() {
        try {
            Class<?> clz = Class.forName("android.app.SharedPreferencesImpl");
            Method getFloat = findMethod(clz, "getFloat", String.class, float.class);
            if (getFloat == null) return;

            addHook(getFloat, chain -> {
                // 模块自己读配置时直接放行，避免 getSpeedConfig -> getFloat -> hook 递归
                if (Boolean.TRUE.equals(readingConfig.get())) {
                    return chain.proceed();
                }
                Object result = chain.proceed();
                try {
                    List<Object> args = chain.getArgs();
                    String key = args.isEmpty() ? null : (String) args.get(0);
                    if (key != null && key.toLowerCase().contains("speed")
                            && result instanceof Float) {
                        float original = (Float) result;
                        float target = getSpeedConfig();
                        if (Math.abs(original - target) > 0.01f) result = target;
                    }
                } catch (Throwable t) { /* 静默 */ }
                return result;
            });
            logi("策略5 配置拦截 已挂载");
        } catch (Throwable t) {
            loge("策略5 挂载失败: " + t);
        }
    }

    // ==================== 强制倍速循环 ====================

    private void startForceLoop() {
        if (loopRunning) return;
        loopRunning = true;
        Handler handler = new Handler(Looper.getMainLooper());
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (!loopRunning) return;
                try {
                    // 每个视频都可能换播放器：每轮把当前 Activity 里的播放器重新扫一遍
                    Activity activity = currentActivity();
                    if (activity != null) {
                        // 先读后写：先捕获用户在抖音里改的倍速，再强制套用，否则会被旧值覆盖
                        captureUserSpeedFromActivity(activity);
                        scanActivity(activity);
                    }

                    float target = getSpeedConfig();
                    if (!debugForceLogged) {
                        debugForceLogged = true;
                        debug("force loop target=" + target
                                + " version=" + douyinVersion
                                + " mode=" + (useV41Hooks && !useLegacyHooks ? "v41"
                                : useLegacyHooks && !useV41Hooks ? "legacy" : "both")
                                + " players=" + discoveredPlayers.size()
                                + " v41Provider=" + v41SpeedHooked
                                + " v41Core=" + v41PlayerHooked);
                    }
                    if (Math.abs(target - 1.0f) > 0.01f) {
                        synchronized (discoveredPlayers) {
                            for (int i = discoveredPlayers.size() - 1; i >= 0; i--) {
                                Object player = discoveredPlayers.get(i);
                                if (trySetSpeed(player, target)) {
                                    playerFailures.remove(player);
                                } else {
                                    Integer failures = playerFailures.get(player);
                                    int next = failures == null ? 1 : failures + 1;
                                    if (next >= MAX_PLAYER_FAILURES) {
                                        discoveredPlayers.remove(i);
                                        playerFailures.remove(player);
                                    } else {
                                        playerFailures.put(player, next);
                                    }
                                }
                            }
                        }
                    }
                } catch (Throwable t) { /* 静默 */ }
                // 常驻循环，进程结束才停止；不再限制轮数
                handler.postDelayed(this, SPEED_FORCE_INTERVAL_MS);
            }
        });
        logi("强制倍速循环已启动（常驻）");
    }

    private static Activity currentActivity() {
        try {
            Object activity = Class.forName("android.app.ActivityThread")
                    .getMethod("currentActivity")
                    .invoke(null);
            return activity instanceof Activity ? (Activity) activity : null;
        } catch (Throwable t) {
            return null;
        }
    }

    // ==================== 配置 ====================

    /**
     * 判定一个倍速值是否来自用户手动设置、需要记入插件。
     * - 非 1.0（0.75/2.0/3.0 等）：切视频重置只会是 1.0，不会混淆，直接捕获。
     * - 1.0：点击窗口内（用户刚点了屏幕，倍速面板选项）视为手动，捕获；
     *   窗口外先不捕获，由改写点“放行”写入播放器后，再由 force loop
     *   按播放器年龄判定（老播放器突然变 1.0 = 手动恢复常速）。
     */
    private static boolean shouldCapture(float speed) {
        if (Math.abs(speed - 1.0f) < 0.01f) {
            return SystemClock.elapsedRealtime() - lastManualClickAt < CLICK_WINDOW_MS;
        }
        return true;
    }

    /** 最近一次放行 1.0 的时间戳：放行后 3 秒内禁止强制套用，给 capture 留出读取窗口 */
    private static volatile long lastOnePassAt = 0L;
    /** 最近一次新播放器对象首次登记的时间戳：切视频必伴随新播放器，用于区分切视频重置与手动设 1.0 */
    private static volatile long lastPlayerRegisteredAt = 0L;

    private static void noteOnePass() {
        lastOnePassAt = SystemClock.elapsedRealtime();
    }

    private static boolean onePassRecently() {
        return SystemClock.elapsedRealtime() - lastOnePassAt < 3000L;
    }

    /** 升级后只清一次：旧版本把抖音内部 1.0 重置误记成了跟随倍速 */
    private void clearStaleCapturedOnce() {
        clearCapturedSpeed(CAPTURED_FIX_MARKER);
    }

    /** 按 marker 清理一次误捕获的倍速，避免它一直压住模块配置 */
    private void clearCapturedSpeed(String marker) {
        readingConfig.set(Boolean.TRUE);
        try {
            Application app = currentApplication();
            if (app == null) return;
            SharedPreferences sp = app.getSharedPreferences(CAPTURED_PREFS, Context.MODE_PRIVATE);
            if (!sp.getBoolean(marker, false)) {
                sp.edit()
                        .remove(PrefsConstants.KEY_SPEED)
                        .putBoolean(marker, true)
                        .commit();
                logi("已清理残留的误捕获倍速: " + marker);
            }
        } catch (Throwable t) {
            loge("清理残留倍速失败: " + t);
        } finally {
            readingConfig.remove();
        }
    }

    private float getSpeedConfig() {
        // 重入时返回默认值，绝不再触发一轮配置读取（否则 getFloat hook 会无限递归）
        if (Boolean.TRUE.equals(readingConfig.get())) {
            return PrefsConstants.DEFAULT_SPEED;
        }
        readingConfig.set(Boolean.TRUE);
        try {
            // 1) 插件记录的倍速——唯一来源是用户在抖音里手动设置后被捕获存入的值。
            //    下一个视频不改就继续用这个值；用户改了就捕获新值覆盖，影响再下一个视频。
            float captured = getCapturedSpeed();
            if (captured > 0f) return captured;

            // 2) 无记录时的默认值（首次使用，等用户在抖音里第一次设置）
            return PrefsConstants.DEFAULT_SPEED;
        } finally {
            readingConfig.remove();
        }
    }

    private float getCapturedSpeed() {
        try {
            Application app = currentApplication();
            if (app != null) {
                return app.getSharedPreferences(CAPTURED_PREFS, Context.MODE_PRIVATE)
                        .getFloat(PrefsConstants.KEY_SPEED, 0f);
            }
        } catch (Throwable t) { /* 静默 */ }
        return 0f;
    }

    private void saveCapturedSpeed(float speed) {
        // 写配置也标记为“读取配置中”，避免 editor 内部读取触发策略5递归
        readingConfig.set(Boolean.TRUE);
        try {
            Application app = currentApplication();
            if (app == null) return;
            app.getSharedPreferences(CAPTURED_PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putFloat(PrefsConstants.KEY_SPEED, speed)
                    .commit();
            // 诊断：记录捕获发生时的调用栈，用于定位 1.0 误捕获的来源
            StringBuilder stack = new StringBuilder();
            StackTraceElement[] trace = Thread.currentThread().getStackTrace();
            for (int i = 3; i < Math.min(14, trace.length); i++) {
                stack.append(trace[i].getClassName()).append('.')
                        .append(trace[i].getMethodName()).append(" | ");
            }
            logi("捕获跟随倍速: " + speed + "x @ " + stack);
            // 说明：hook 进程内 RemotePreferences 只读，因此不再直接改写模块 App 的
            // shared_prefs 文件以同步 UI；模块 UI 显示的是用户配置值。
        } catch (Throwable t) {
            loge("保存跟随倍速失败: " + t);
        } finally {
            readingConfig.remove();
        }
    }

    private static Application currentApplication() {
        if (application != null) return application;
        try {
            application = (Application) Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication")
                    .invoke(null);
        } catch (Throwable t) { /* 静默 */ }
        return application;
    }

    // ==================== 反射与日志工具（替代 XposedHelpers） ====================

    private static Method findMethod(Class<?> clz, String name, Class<?>... params) {
        Class<?> c = clz;
        while (c != null && c != Object.class) {
            try {
                return c.getDeclaredMethod(name, params);
            } catch (NoSuchMethodException ignored) {
                c = c.getSuperclass();
            }
        }
        return null;
    }

    /**
     * 读取播放器当前实际倍速（无参 getter / 字段）。
     * 不依赖具体方法名——抖音混淆后方法名会变，但常见 getter 名和字段名覆盖多版本。
     * 用于在强制改写前感知用户在抖音里手动改的倍速。
     */
    private static float readSpeedQuiet(Object obj) {
        if (obj == null) return 0f;
        String[] getters = {"getSpeed", "getPlaySpeed", "getPlaybackSpeed",
                "getSpeedRatio", "getPlaybackRate", "LJJIII", "LJJIJIL"};
        for (String g : getters) {
            Object r = callNoArgForResultQuiet(obj, g);
            Float v = toSaneSpeed(r);
            if (v != null) return v;
        }
        String[] fields = {"LIZIZ", "speed", "mSpeed", "playbackSpeed", "speedRatio"};
        for (String f : fields) {
            Object r = getFieldQuiet(obj, f);
            Float v = toSaneSpeed(r);
            if (v != null) return v;
        }
        return 0f;
    }

    private static Float toSaneSpeed(Object r) {
        if (r instanceof Number) {
            float v = ((Number) r).floatValue();
            if (v > 0.5f && v < 10f) return v;
        }
        return null;
    }

    private static Object callNoArgForResultQuiet(Object target, String name) {
        if (target == null) return null;
        Class<?> clz = target.getClass();
        while (clz != null && clz != Object.class) {
            for (Method m : clz.getDeclaredMethods()) {
                if (!m.getName().equals(name) || m.getParameterTypes().length != 0) continue;
                try {
                    m.setAccessible(true);
                    return m.invoke(target);
                } catch (Throwable t) { /* 尝试下一个候选 */ }
            }
            clz = clz.getSuperclass();
        }
        return null;
    }

    private static Object getFieldQuiet(Object target, String name) {
        if (target == null) return null;
        Class<?> clz = target.getClass();
        while (clz != null && clz != Object.class) {
            for (Field f : clz.getDeclaredFields()) {
                if (!f.getName().equals(name)) continue;
                try {
                    f.setAccessible(true);
                    return f.get(target);
                } catch (Throwable t) { /* 尝试下一个候选 */ }
            }
            clz = clz.getSuperclass();
        }
        return null;
    }

    private static boolean callMethodQuiet(Object target, String name, Object... args) {
        if (target == null) return false;
        Class<?> clz = target.getClass();
        while (clz != null && clz != Object.class) {
            for (Method m : clz.getDeclaredMethods()) {
                if (!m.getName().equals(name)) continue;
                if (!matchesArguments(m.getParameterTypes(), args)) continue;
                try {
                    m.setAccessible(true);
                    Class<?>[] types = m.getParameterTypes();
                    Object[] coerced = new Object[args.length];
                    for (int i = 0; i < args.length; i++) {
                        coerced[i] = coerceNumber(args[i], types[i]);
                    }
                    m.invoke(target, coerced);
                    return true;
                } catch (Throwable t) { /* 尝试下一个候选 */ }
            }
            clz = clz.getSuperclass();
        }
        return false;
    }

    private static boolean matchesArguments(Class<?>[] types, Object[] args) {
        if (types.length != args.length) return false;
        for (int i = 0; i < types.length; i++) {
            Object arg = args[i];
            if (arg == null) {
                if (types[i].isPrimitive()) return false;
                continue;
            }
            Class<?> boxed = box(types[i]);
            if (boxed.isInstance(arg)) continue;
            // 播放器 setSpeed 可能是 double/int，允许 Number 自动转换
            if (arg instanceof Number && isNumeric(boxed)) continue;
            return false;
        }
        return true;
    }

    private static boolean isNumeric(Class<?> type) {
        return type == Float.class || type == Double.class || type == Integer.class
                || type == Long.class || type == Short.class;
    }

    private static Object coerceNumber(Object arg, Class<?> type) {
        if (!(arg instanceof Number)) return arg;
        Number n = (Number) arg;
        Class<?> boxed = box(type);
        if (boxed == Float.class) return n.floatValue();
        if (boxed == Double.class) return n.doubleValue();
        if (boxed == Integer.class) return n.intValue();
        if (boxed == Long.class) return n.longValue();
        if (boxed == Short.class) return n.shortValue();
        return arg;
    }

    private static Class<?> box(Class<?> type) {
        if (!type.isPrimitive()) return type;
        if (type == boolean.class) return Boolean.class;
        if (type == byte.class) return Byte.class;
        if (type == short.class) return Short.class;
        if (type == int.class) return Integer.class;
        if (type == long.class) return Long.class;
        if (type == float.class) return Float.class;
        if (type == double.class) return Double.class;
        if (type == char.class) return Character.class;
        return Void.class;
    }

    /** 临时诊断日志：写到抖音自己的外部文件目录，方便 adb pull 查看 Hook 是否触发 */
    private void debug(String msg) {
        try {
            Application app = currentApplication();
            if (app == null) return;
            java.io.File dir = app.getExternalFilesDir(null);
            if (dir == null) return;
            java.io.File file = new java.io.File(dir, "dyspeed-hook.log");
            java.io.FileWriter writer = new java.io.FileWriter(file, true);
            writer.write(new java.text.SimpleDateFormat("HH:mm:ss").format(new java.util.Date()));
            writer.write(" ");
            writer.write(msg);
            writer.write("\n");
            writer.close();
        } catch (Throwable ignored) { /* 诊断日志失败不影响功能 */ }
    }

    private void logi(String msg) {
        try {
            log(Log.INFO, TAG, msg);
        } catch (Throwable ignored) { /* 框架未就绪 */ }
    }

    private void loge(String msg) {
        try {
            log(Log.ERROR, TAG, msg);
        } catch (Throwable ignored) { /* 框架未就绪 */ }
    }
}
