package com.dyPlaySpeed.Onely;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 模块说明页（纯展示，无倍速输入）。
 *
 * 倍速的唯一来源是抖音：用户在抖音播放页手动改倍速，
 * hook 进程读取播放器实际速度并记录（dy_speed_follow），
 * 之后所有视频沿用该值，直到用户再次在抖音里修改。
 * 本页面只负责说明用法与展示项目信息。
 */
public class MainActivity extends Activity {

    /** 源码仓库地址，点击跳转浏览器 */
    private static final String SOURCE_URL = "https://github.com/ynhololens/DYSpeed";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        // 源码链接：显式用浏览器打开，避免 autoLink 在部分机型/无默认浏览器时失效
        TextView sourceUrl = findViewById(R.id.textSourceUrl);
        sourceUrl.setOnClickListener(v -> openSourceUrl());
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
}
