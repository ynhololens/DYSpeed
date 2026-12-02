package com.dyPlaySpeed.Onely;

import android.app.Application;
import android.content.SharedPreferences;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

/**
 * 模块 App 侧：注册 libxposed service 监听，把配置暴露为 RemotePreferences。
 *
 * binder 是异步注入的（框架通过 XposedProvider.call("SendBinder", ...) 推送），
 * 因此 Activity.onCreate() 时 remotePrefs 可能仍为 null。这里维护一个等待队列：
 * 未连接时调用方注册回调，连接成功后统一触发，避免"服务未连接"的时机误判。
 */
public final class ModuleApplication extends Application {

    private static final String TAG = "DYSpeed";
    private static volatile SharedPreferences remotePrefs;
    private static volatile boolean registered = false;
    private static boolean connected = false;
    private static final List<Runnable> pendingCallbacks = new ArrayList<>();

    @Override
    public void onCreate() {
        super.onCreate();
        register();
    }

    public static void register() {
        if (registered) return;
        synchronized (ModuleApplication.class) {
            if (registered) return;
            registered = true;
        }
        XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
            @Override
            public void onServiceBind(XposedService service) {
                try {
                    remotePrefs = service.getRemotePreferences(PrefsConstants.PREFS_GROUP);
                    Log.i(TAG, "Xposed service 已连接，RemotePreferences 可用");
                    // 连接成功后触发所有等待中的回调（回到注册线程执行）
                    List<Runnable> callbacks;
                    synchronized (pendingCallbacks) {
                        connected = true;
                        callbacks = new ArrayList<>(pendingCallbacks);
                        pendingCallbacks.clear();
                    }
                    for (Runnable r : callbacks) {
                        try {
                            r.run();
                        } catch (Throwable t) {
                            Log.e(TAG, "service 连接回调执行失败", t);
                        }
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "获取 RemotePreferences 失败", t);
                }
            }

            @Override
            public void onServiceDied(XposedService service) {
                remotePrefs = null;
                synchronized (pendingCallbacks) {
                    connected = false;
                }
                Log.w(TAG, "Xposed service 已断开");
            }
        });
    }

    /** 未连接时返回 null；UI 应通过 {@link #runWhenConnected(Runnable)} 等待连接。 */
    public static SharedPreferences getRemotePreferences() {
        register();
        return remotePrefs;
    }

    /**
     * service 已连接则立即执行；否则排队，等待 binder 注入后执行。
     * 回调运行在 binder 线程，UI 更新需自行切回主线程。
     */
    public static void runWhenConnected(Runnable callback) {
        register();
        SharedPreferences prefs = remotePrefs;
        if (prefs != null) {
            callback.run();
            return;
        }
        synchronized (pendingCallbacks) {
            if (connected && remotePrefs != null) {
                callback.run();
            } else {
                pendingCallbacks.add(callback);
            }
        }
    }
}
