package com.xuewu.xards;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;
import android.widget.Toast;

import java.io.File;

/**
 * 游戏进程（主进程）里的第一站 —— P0-1 拆进程的产物。
 *
 * <p>以前启动器、kmod、游戏在同一个进程里：游戏 SIGSEGV 整个进程就没了，
 * 而启动器在同一进程、还已经 finish() 掉了，所以只能回桌面。
 *
 * <p>现在：启动器（{@link ModManagerActivity}）在 {@code :launcher} 进程，
 * 这个 Activity 跟着游戏的 SplashActivity 留在主进程，职责只有两条：
 *
 * <ol>
 *   <li>在**任何游戏 Activity 起来之前**把 {@code libkmod.so} 装进这个进程 ——
 *       kmod 的 Lua 钩子必须在引擎初始化前生效；</li>
 *   <li>拉起游戏的 SplashActivity，然后立刻 {@link #finish()}（不画窗口，
 *       用户根本看不到它）。</li>
 * </ol>
 *
 * <p>于是游戏崩了只炸主进程，启动器那个 task 还在，系统会把启动器切回前台，
 * 启动器 {@code onResume} 时再去读 kmod 的崩溃记录弹崩溃卡。
 *
 * <p>注意：它不能带 {@code android:process}，必须和 SplashActivity 同进程，
 * 否则 {@code System.loadLibrary} 加不到游戏里（清单由
 * {@code tools/patch-manifest.py} 在出包时插入）。
 */
public class BootstrapActivity extends Activity {

    /** 目标游戏 Activity：UE4 的 SplashActivity（它会再拉起 GameActivity） */
    private static final String GAME_ACTIVITY = "com.epicgames.unreal.SplashActivity";

    /** 目标包名，由启动器传进来（默认就是自己） */
    public static final String EXTRA_TARGET_PACKAGE = "com.xuewu.xards.extra.TARGET_PACKAGE";

    /**
     * 这一局的编号（启动器传当前时间戳）。目前只写进 logcat，
     * 方便把「启动器说开始了」和「游戏进程说起来了」对上号。
     */
    public static final String EXTRA_SESSION = "com.xuewu.xards.extra.SESSION";

    private static volatile boolean kmodLoadAttempted = false;
    private static volatile String kmodLoadError = null;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // 顺序很重要：kmod 必须在游戏 Activity 之前进进程
        loadKmodLoader();

        Intent from = getIntent();
        String target = from == null ? null : from.getStringExtra(EXTRA_TARGET_PACKAGE);
        if (target == null || target.length() == 0) {
            target = getPackageName();
        }
        long session = from == null ? 0L : from.getLongExtra(EXTRA_SESSION, 0L);
        Log.i("ModManager", "bootstrap: 游戏进程起来（session=" + session
                + " 目标=" + target + "）" + (kmodLoadError == null ? "" : " kmod 没装上: " + kmodLoadError));

        try {
            Intent intent = new Intent();
            intent.setClassName(target, GAME_ACTIVITY);
            // SplashActivity 是 launchMode=singleTask，本来就会开新 task；这里写明更直观
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Throwable t) {
            Log.e("ModManager", "bootstrap: 启动游戏 Activity 失败", t);
            Toast.makeText(getApplicationContext(),
                    "启动游戏失败: " + t.getMessage(), Toast.LENGTH_LONG).show();
        }

        // 不画窗口：finish 在 onCreate 里，系统不会为它创建可见窗口
        finish();
    }

    /**
     * 把 kmod loader 装进当前进程。
     *
     * <p>kmod 是 Lua 模组框架：{@code libkmod.so} 是壳，{@code libkmodcore.so} 是核心。
     * 失败不影响游戏启动，只是这一局没有 Lua 模组。
     */
    private void loadKmodLoader() {
        if (kmodLoadAttempted) {
            return;
        }
        kmodLoadAttempted = true;

        try {
            File coreFile = new File(getApplicationInfo().nativeLibraryDir, "libkmodcore.so");
            if (!coreFile.exists()) {
                kmodLoadError = "内置库缺失: " + coreFile.getAbsolutePath();
                Log.w("ModManager", "kmod: " + kmodLoadError);
                return;
            }
            System.loadLibrary("kmod");
            Log.i("ModManager", "kmod: libkmod.so 已加载（游戏进程 " + getProcessNameHint() + "）");
        } catch (Throwable t) {
            kmodLoadError = String.valueOf(t);
            Log.e("ModManager", "kmod: 加载失败（游戏仍可启动，Lua 模组不可用）", t);
        }
    }

    /** 当前进程名，只用于日志（API 28 有 getCurrentProcessName，但这里保持兼容写法） */
    private String getProcessNameHint() {
        try {
            java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.FileReader("/proc/self/cmdline"));
            try {
                String line = reader.readLine();
                if (line != null) {
                    int zero = line.indexOf('\0');
                    return zero < 0 ? line : line.substring(0, zero);
                }
            } finally {
                reader.close();
            }
        } catch (Throwable ignored) {
            // 读不到就算了，日志而已
        }
        return getPackageName();
    }
}
