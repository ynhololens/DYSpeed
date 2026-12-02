package com.dyPlaySpeed.Onely;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 倍速设置 UI。
 *
 * API 102 下配置通过 libxposed service 的 RemotePreferences 读写。
 * binder 异步注入，onCreate 时可能尚未连接，因此：
 * 1) 先用模块 App 本地缓存回填输入框，避免空白；
 * 2) 连接成功后从 RemotePreferences 同步最新值；
 * 3) 保存时同时写本地缓存与 RemotePreferences（未连接则排队补写）。
 */
public class MainActivity extends Activity {

    /** 模块 App 本地缓存，仅用于 UI 回填，不参与 hook 进程的配置读取 */
    private static final String LOCAL_PREFS = "dyspeed_ui_cache";
    /** 源码仓库地址，点击跳转浏览器 */
    private static final String SOURCE_URL = "https://github.com/ynhololens/DYSpeed";

    private EditText speedEdit;
    private SharedPreferences localPrefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        speedEdit = findViewById(R.id.editTextText);
        Button button = findViewById(R.id.button);

        localPrefs = getSharedPreferences(LOCAL_PREFS, MODE_PRIVATE);
        float cached = localPrefs.getFloat(PrefsConstants.KEY_SPEED,
                PrefsConstants.DEFAULT_SPEED);
        speedEdit.setText(String.valueOf(cached));

        // binder 可能稍后到达：连接成功后用远程配置刷新输入框
        ModuleApplication.runWhenConnected(() -> {
            SharedPreferences prefs = ModuleApplication.getRemotePreferences();
            if (prefs == null) return;
            float remote = prefs.getFloat(PrefsConstants.KEY_SPEED,
                    PrefsConstants.DEFAULT_SPEED);
            mainHandler.post(() -> {
                speedEdit.setText(String.valueOf(remote));
                localPrefs.edit().putFloat(PrefsConstants.KEY_SPEED, remote).apply();
            });
        });

        button.setOnClickListener(v -> saveSpeed());

        // 源码链接：显式用浏览器打开，避免 autoLink 在部分机型/无默认浏览器时失效
        TextView sourceUrl = findViewById(R.id.textSourceUrl);
        sourceUrl.setText(SOURCE_URL);
        sourceUrl.setOnClickListener(v -> openSourceUrl());

        // 支持通过 am start --ef speed N 直接设置，便于自动化验证 / 快捷调用
        if (getIntent() != null && getIntent().hasExtra("speed")) {
            float s = getIntent().getFloatExtra("speed", -1f);
            if (s > 0) {
                speedEdit.setText(String.valueOf(s));
                saveSpeed();
            }
        }
    }

    /** 在浏览器中打开源码仓库，失败时给出提示 */
    private void openSourceUrl() {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(SOURCE_URL));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Throwable t) {
            Toast.makeText(this, "无法打开浏览器，请手动访问 " + SOURCE_URL,
                    Toast.LENGTH_LONG).show();
        }
    }

    private void saveSpeed() {
        final float speed;
        try {
            speed = Float.parseFloat(speedEdit.getText().toString());
            if (speed <= 0) throw new NumberFormatException("speed must be positive");
        } catch (NumberFormatException ignored) {
            Toast.makeText(this, "请输入合法的数字（如 1.5）", Toast.LENGTH_LONG).show();
            return;
        }

        // 本地缓存先写，UI 立即有反馈
        localPrefs.edit().putFloat(PrefsConstants.KEY_SPEED, speed).apply();

        SharedPreferences prefs = ModuleApplication.getRemotePreferences();
        if (prefs != null) {
            writeRemote(prefs, speed);
            Toast.makeText(this, "设置成功，下一个视频生效", Toast.LENGTH_LONG).show();
        } else {
            // service 未连接：排队等待连接后补写，避免设置丢失
            Toast.makeText(this, "服务连接中，设置将在连接后自动保存", Toast.LENGTH_LONG).show();
            ModuleApplication.runWhenConnected(() -> {
                SharedPreferences p = ModuleApplication.getRemotePreferences();
                if (p != null) writeRemote(p, speed);
            });
        }
    }

    /** 写入 RemotePreferences，并标记来源为 UI 主动设置（固定倍速模式） */
    private void writeRemote(SharedPreferences prefs, float speed) {
        try {
            prefs.edit()
                    .putFloat(PrefsConstants.KEY_SPEED, speed)
                    .putBoolean(PrefsConstants.KEY_SPEED_FROM_UI, true)
                    .putLong(PrefsConstants.KEY_SPEED_UI_TS, System.currentTimeMillis())
                    .commit();
            android.util.Log.i("DYSpeed", "UI 已保存倍速到 RemotePreferences: " + speed);
        } catch (Throwable t) {
            Toast.makeText(this, "写入配置失败：" + t.getMessage(), Toast.LENGTH_LONG).show();
        }
    }
}
