package com.xuewu.xards;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.StrictMode;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

public class ModManagerActivity extends Activity {
    
    private WebView mainWebView;
    private WebView loadingWebView;
    private FrameLayout container;
    
    private static final int FILE_EXPORT_LOG_CODE = 103;
    private static final int FILE_SELECT_KMOD_CODE = 105;
    
    // 启动游戏用的目标 Activity 类名（com.epicgames.unreal.SplashActivity）现在写死在
    // BootstrapActivity 里：启动器只负责启动 Bootstrap，游戏 Activity 由主进程那边拉起。
    
    // 模组文件夹：/data/data/<当前包名>/files/UnrealGame/kards/Engine/Content/Paks/
    // 只保留固定后缀，包名部分运行时拼接。
    private String currentPackageName = null;
    
    /** pak 索引缓存：路径|大小|时间 → 解析结果 */
    /** pak 名字 → 资源路径哈希集合（用于冲突检测） */
    
    // 修改蓝图卡牌逻辑的模组，单独提示「请谨慎安装」
    /** 弹窗里堆栈最多显示多少行；导出日志存档不受此限制 */
    private static final int MAX_DIALOG_STACK_LINES = 60;
    private static final int MAX_DEBUG_LOG_HISTORY = 400;
    
    // 「Ready 阶段等太久」的看门狗：任意进度回调都会重置这个计时
    private static final long READY_TIMEOUT_MS = 45L * 1000L;
    // 错误弹窗里展示的最近日志行数
    private static final int MAX_ERROR_LOG_LINES = 20;
    
    private final Object debugLogLock = new Object();
    private final List<String> debugLogHistory = new ArrayList<>();
    private String pendingDebugLogExportContent;
    
    // 整合包预览：暂停等待用户确认
    
    /** 背景音乐是我们自己按停的（进游戏 / 切后台），回来时要接着放 */
    
    private static final String PREF_NAME = "RARDS_Settings";
    private static final String PREF_KONGXIANG_HISTORY = "kongxiang_history";
    private SharedPreferences sharedPreferences;
    
    
    private boolean webViewLoaded = false;
    private Intent pendingIntent = null;
    private boolean isProcessing = false;
    
    // 安装看门狗
    private final Handler timeoutHandler = new Handler(Looper.getMainLooper());
    private final AtomicLong lastProgressTime = new AtomicLong(0L);
    private boolean watchdogArmed = false;
    private final Runnable readyTimeoutRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isProcessing) return;
            if (System.currentTimeMillis() - lastProgressTime.get() < READY_TIMEOUT_MS) {
                // 期间有过进度，重新计时
                timeoutHandler.postDelayed(this, READY_TIMEOUT_MS);
                return;
            }
            Log.e("ModManager", "安装超时：连续 " + (READY_TIMEOUT_MS / 1000) + " 秒没有进度回调");
            recordDebugLog("安装超时：连续 " + (READY_TIMEOUT_MS / 1000) + " 秒未收到任何进度更新，已中止等待并返回主界面");
            isProcessing = false;
            watchdogArmed = false;
            hideLoadingScreen();
            // 超时不是异常，没有堆栈可给，只能靠应用日志说明卡在哪一步
            showInstallErrorDialog(
                    null,
                    new InstallException("安装超时：连续 " + (READY_TIMEOUT_MS / 1000) + " 秒未收到任何进度更新"),
                    "安装长时间没有响应（等待超过 " + (READY_TIMEOUT_MS / 1000) + " 秒）");
        }
    };
    
    
    /** kmod 目录的读写放在这个线程里做，别卡 UI */
    private ExecutorService kmodExecutor = Executors.newSingleThreadExecutor();
    /** pak 扫描 / 索引解析 / 冲突检测专用（单线程，避免重复解析同一个包） */
    private KmodStore kmodStore;

    // ==================== 端内更新（P0-3） ====================

    /** 系统安装器回来的广播（PackageInstaller 的 PendingIntent 发到我们自己） */
    private static final String ACTION_INSTALL_RESULT = ".INSTALL_RESULT";
    private BroadcastReceiver installReceiver;
    /** 正在下载 / 注入 / 安装：同一时间只跑一条，避免两次下载把同一个文件写坏 */
    private volatile boolean updateRunning = false;

    /** 最近一次 RARDS 自更新检查的结果（点「更新 RARDS」直接用，不再查一遍发布源） */
    private volatile RardsSelfUpdate.Info radsInfo;
    /**
     * 这次安装是「游戏更新」还是「RARDS 自更新」：安装结果广播是同一个，
     * 靠它决定回 {@code updateOnInstalled} 还是 {@code radsOnInstalled}。
     */
    private volatile String installCallback = "updateOnInstalled";

    /** 正在交给安装器的那份包：装成功后连它自己和小包一起删掉，别在 update/ 里堆 1.2 GB */
    private volatile File pendingInstallFile;

    // ==================== 包名 / 路径解析 ====================
    
    /**
     * 实时获取当前 APK 的包名，不再硬编码。
     * 依次尝试：ApplicationInfo.packageName（等于 Manifest 里的 package）
     *        → getPackageName()
     *        → getApplicationContext().getPackageName()
     * 结果缓存，避免反复反射。
     */
    private String resolvePackageName() {
        if (currentPackageName != null && currentPackageName.length() > 0) {
            return currentPackageName;
        }
        
        String packageName = null;
        
        try {
            android.content.pm.ApplicationInfo info = getApplicationInfo();
            if (info != null && info.packageName != null && info.packageName.length() > 0) {
                packageName = info.packageName;
            }
        } catch (Exception e) {
            Log.w("ModManager", "读取 ApplicationInfo 包名失败", e);
        }
        
        if (packageName == null || packageName.length() == 0) {
            try {
                packageName = getPackageName();
            } catch (Exception e) {
                Log.w("ModManager", "读取 getPackageName 失败", e);
            }
        }
        
        if (packageName == null || packageName.length() == 0) {
            try {
                packageName = getApplicationContext().getPackageName();
            } catch (Exception e) {
                Log.e("ModManager", "无法获取包名", e);
            }
        }
        
        if (packageName == null) {
            packageName = "";
        }
        
        currentPackageName = packageName;
        Log.d("ModManager", "当前包名: " + currentPackageName);
        return currentPackageName;
    }
    
    /** 模组文件夹绝对路径，包名解析失败时返回空串 */
    /** 模组文件夹 File 对象，路径不可用时返回 null（调用方必须判空） */
    // ==================== 缓存相关 ====================
    
    
    // ==================== 优先级相关 ====================
    
    /**
     * 从文件名解析优先级
     * _n_P.pak → 100 * n + 100 (例如 _1_P = 200, _2_P = 300)
     * _P.pak → 100
     * 无后缀 → 0
     */
    /**
     * 提取基础名（去掉优先级后缀）
     * mod_2_P.pak → mod.pak
     * mod_P.pak → mod.pak
     * mod.pak → mod.pak
     */
    /**
     * 根据优先级生成文件名
     * priority = 100 → _P.pak
     * priority = 200 → _1_P.pak
     * priority = 300 → _2_P.pak
     * priority = 0 → .pak
     */
    // ==================== 游戏会话（P0-1 拆进程） ====================

    /**
     * 这一局游戏是否还没结束。
     *
     * <p>启动器跑在 {@code :launcher} 进程，游戏（BootstrapActivity + SplashActivity /
     * GameActivity）留在主进程，所以「游戏还在不在」= 主进程还在不在。
     * kmod 的加载已经搬到 {@link BootstrapActivity}（必须在游戏进程里、引擎之前），
     * 这里只负责看门：游戏进程没了就把启动器切回前台（正常情况系统已经切回来了）。
     */
    private boolean gameSessionActive = false;
    /** 这一局开始的时间，只用于日志与启动宽限 */
    private long gameSessionStartedAt = 0L;
    /** 有没有真的看见过游戏进程：主进程冷启动要几百毫秒，没看见过就不能当成「已经结束」 */
    private boolean gameProcessSeen = false;
    private static final long GAME_WATCHDOG_INTERVAL_MS = 500L;
    /** 点了「进入游戏」以后，等主进程出现的宽限时间 */
    private static final long GAME_START_GRACE_MS = 6000L;
    private final Handler gameWatchdog = new Handler(Looper.getMainLooper());
    private final Runnable gameWatchdogTick = new Runnable() {
        @Override
        public void run() {
            if (!gameSessionActive) {
                return;
            }
            if (isGameProcessAlive()) {
                gameProcessSeen = true;
                gameWatchdog.postDelayed(this, GAME_WATCHDOG_INTERVAL_MS);
                return;
            }
            long elapsed = System.currentTimeMillis() - gameSessionStartedAt;
            if (!gameProcessSeen && elapsed < GAME_START_GRACE_MS) {
                // 主进程还没起来（冷启动 / dex 很大），再等等
                gameWatchdog.postDelayed(this, GAME_WATCHDOG_INTERVAL_MS);
                return;
            }
            gameSessionActive = false;
            long seconds = Math.max(0L, elapsed / 1000L);
            Log.i("ModManager", "游戏进程已结束（这一局 " + seconds + " 秒）");
            debugLogInternal("游戏进程已结束（这一局 " + seconds + " 秒）");
            bringLauncherToFront();
        }
    };

    /** 游戏进程（主进程）还在不在 */
    private boolean isGameProcessAlive() {
        ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
        if (am == null) {
            return false;
        }
        List<ActivityManager.RunningAppProcessInfo> processes = am.getRunningAppProcesses();
        if (processes == null) {
            return false;
        }
        String self = getPackageName();
        for (ActivityManager.RunningAppProcessInfo info : processes) {
            if (info != null && self.equals(info.processName)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 把启动器拉回前台。
     *
     * <p>正常情况下走不到这里：游戏那个 task 结束以后，系统自己就把启动器所在的 task
     * 切回前台了。这一步是兜底（比如崩溃对话框把前台抢走）；Android 10+ 的后台启动
     * 限制可能把它拒掉，所以失败只记日志 —— 用户点一下图标回来，同样能看到崩溃卡。
     */
    private void bringLauncherToFront() {
        try {
            Intent intent = new Intent(this, ModManagerActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(intent);
        } catch (Throwable t) {
            Log.w("ModManager", "把自己拉回前台失败（不影响用户点图标回来）", t);
        }
    }

    private void startGameWatchdog() {
        gameWatchdog.removeCallbacks(gameWatchdogTick);
        gameWatchdog.postDelayed(gameWatchdogTick, GAME_WATCHDOG_INTERVAL_MS);
    }    private void stopGameWatchdog() {
        gameWatchdog.removeCallbacks(gameWatchdogTick);
    }

    // ==================== 生命周期 ====================

    /**
     * 把未捕获异常写进 kmod/logs/app-crash.log，再交回系统默认处理。
     *
     * 目的：RARDS 自己闪退时至少留下栈。以前只能靠 logcat，一清缓冲就什么都没了
     * （R-5 安全模式闪退就卡在「没有证据」）。文件是追加写，下一次启动可以直接导日志看到。
     */
    private void installCrashRecorder() {
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread thread, Throwable error) {
                try {
                    File log = new File(kmodStore.logsDir(), "app-crash.log");
                    File parent = log.getParentFile();
                    if (parent != null && !parent.exists()) parent.mkdirs();
                    StringBuilder sb = new StringBuilder();
                    sb.append("=== RARDS crash ")
                      .append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()))
                      .append(" ===\n");
                    sb.append("thread  : ").append(thread == null ? "?" : thread.getName()).append('\n');
                    sb.append("package : ").append(resolvePackageName()).append('\n');
                    sb.append("device  : ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
                    sb.append("android : ").append(Build.VERSION.RELEASE)
                      .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
                    sb.append("kmod    : ").append(KmodStore.KMOD_VERSION).append('\n');
                    StringWriter trace = new StringWriter();
                    error.printStackTrace(new PrintWriter(trace));
                    sb.append(trace).append('\n');
                    FileOutputStream out = new FileOutputStream(log, true);
                    try {
                        out.write(sb.toString().getBytes("UTF-8"));
                    } finally {
                        out.close();
                    }
                    Log.e("ModManager", "已记录崩溃到 " + log.getAbsolutePath(), error);
                } catch (Throwable ignored) {
                    // 记录本身失败时不要再抛，交给系统原样处理
                }
                if (previous != null) previous.uncaughtException(thread, error);
            }
        });
    }

    
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        
        // kmod 现在由 BootstrapActivity 在游戏进程里加载（启动器在 :launcher 进程，
        // 在这里加载对游戏进程没有任何作用）。见 P0-1 拆进程。
        
        // kmod 的数据目录（mods / data / logs / boot）
        kmodStore = new KmodStore(this);
        // 自己闪退时留一份栈：下次 adb pull kmod/logs/app-crash.log（R-5）
        installCrashRecorder();
        
        // 先把包名解析出来，后面所有路径都依赖它
        resolvePackageName();
        
        sharedPreferences = getSharedPreferences(PREF_NAME, MODE_PRIVATE);
        
        getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.BLACK));
        // 以前锁竖屏；0.6 起界面能两栏（P2-2），交给用户自己的旋转设置（平板 / 横屏都行）
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_USER);
        
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
        applyEdgeToEdge();

        container = new FrameLayout(this);
        container.setLayoutParams(new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ));
        
        mainWebView = createWebView();
        mainWebView.addJavascriptInterface(new JSInterface(), "Android");
        mainWebView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                webViewLoaded = true;
                handlePendingIntent();
            }
        });
        mainWebView.loadUrl("file:///android_asset/manager.html");
        
        container.addView(mainWebView);
        setContentView(container);

        handleReceivedIntent(getIntent());

        // 端内更新：系统安装器会往我们自己发结果广播；上次留下的临时包顺手清掉
        registerInstallReceiver();
        kmodExecutor.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    RardsUpdater.cleanup(ModManagerActivity.this);
                } catch (Throwable t) {
                    Log.w("ModManager", "清理更新临时文件失败", t);
                }
            }
        });
    }
    
    private WebView createWebView() {
        WebView webView = new WebView(this);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setAllowFileAccessFromFileURLs(true);
        settings.setAllowUniversalAccessFromFileURLs(true);
        settings.setDomStorageEnabled(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        // 前端出错时能在 logcat 里看到，不然只能盲猜
        webView.setWebChromeClient(new android.webkit.WebChromeClient() {
            @Override
            public boolean onConsoleMessage(android.webkit.ConsoleMessage message) {
                Log.i("ModManager", "console[" + message.messageLevel() + "] " + message.message()
                        + " @ " + message.sourceId() + ":" + message.lineNumber());
                return true;
            }
        });
        return webView;
    }
    
    private void showLoadingScreen() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (loadingWebView != null) {
                    container.removeView(loadingWebView);
                    loadingWebView.destroy();
                    loadingWebView = null;
                }
                
                loadingWebView = createWebView();
                loadingWebView.addJavascriptInterface(new JSInterface(), "Android");
                loadingWebView.setWebViewClient(new WebViewClient() {});
                loadingWebView.loadUrl("file:///android_asset/loading.html");
                
                container.addView(loadingWebView);
                mainWebView.setVisibility(View.GONE);
                loadingWebView.setVisibility(View.VISIBLE);
            }
        });
    }
    
    private void hideLoadingScreen() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                mainWebView.setVisibility(View.VISIBLE);
                
                if (loadingWebView != null) {
                    container.removeView(loadingWebView);
                    loadingWebView.destroy();
                    loadingWebView = null;
                }
                
                refreshModList();
                // 安装 / 选择文件期间被挂起的外部 intent，这里补处理
                handlePendingIntent();
            }
        });
    }

    // ==================== 模组列表扫描 ====================

    /** 一次扫描的中间结果：后台线程算完再整体交给 UI，避免 UI 线程做 IO */
    /**
     * 旧的「扫游戏 Paks 目录」入口。
     *
     * pak 现在统一放在 kmod/paks 里、由 kmod 自己挂载（0.4.1 起支持 pak-order.txt），
     * 所以这里不再扫文件系统，只让新界面的模组列表重读一次。
     * 下面 scanPakMods / sendModListToJs 保留着，导出整合包那条老路还在用。
     */
    /**
     * 已启用的 pak 之间如果有资源路径重叠，就是「装了两个改同一个东西」。
     * 只在启用集合里两两比较，用小的那一边做交集。
     */
    private void runJavascript(WebView webView, String jsCode) {
        if (webView == null) {
            return;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            webView.evaluateJavascript(jsCode, null);
        } else {
            webView.loadUrl("javascript:" + jsCode);
        }
    }
    
    private void sendToLoadingWebView(final String jsCode) {
        notifyProgress();
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (loadingWebView != null) {
                    runJavascript(loadingWebView, jsCode);
                }
            }
        });
    }
    
    /** 安装失败：回主界面并弹错误弹窗（应用日志 + Java 异常堆栈混合展示） */
    private void failInstall(final String installLog, final Throwable error, final String subtitle) {
        disarmWatchdog();
        isProcessing = false;
        hideLoadingScreen();
        showInstallErrorDialog(installLog, error, subtitle);
    }

    private String toJsString(String value) {
        return JSONObject.quote(value == null ? "" : value);
    }

    private void sendLoadingError(String message) {
        sendToLoadingWebView("onError(" + toJsString(message) + ")");
    }

    private void sendToDebugLog(String message) {
        sendToMainWebView("debugLog(" + toJsString(message) + ")");
    }

    private String formatDateTime(String pattern) {
        return new SimpleDateFormat(pattern, Locale.getDefault()).format(new Date());
    }

    private void recordDebugLog(String message) {
        String safeMessage = message == null ? "" : message;
        String[] lines = safeMessage.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        String time = formatDateTime("HH:mm:ss");

        synchronized (debugLogLock) {
            for (String line : lines) {
                debugLogHistory.add("[" + time + "] " + line);
            }
            while (debugLogHistory.size() > MAX_DEBUG_LOG_HISTORY) {
                debugLogHistory.remove(0);
            }
        }
    }
    private String buildDebugLogExportContent() {
        StringBuilder builder = new StringBuilder();
        builder.append("RARDS 导出日志\n");
        builder.append("导出时间: ").append(formatDateTime("yyyy-MM-dd HH:mm:ss")).append("\n\n");
        builder.append(buildDeviceInfo()).append('\n');
        builder.append(buildModStats()).append('\n');

        synchronized (debugLogLock) {
            if (debugLogHistory.isEmpty()) {
                builder.append("(暂无日志)\n");
            } else {
                for (String line : debugLogHistory) {
                    builder.append(line).append('\n');
                }
            }
        }

        // RARDS 自己闪退留下的栈：不附上的话，用户只能截屏，反馈里永远缺这一段
        if (kmodStore != null) {
            String appCrash = kmodStore.appCrashText();
            if (!appCrash.isEmpty()) {
                builder.append("\n---- RARDS 自身崩溃记录 ----\n");
                builder.append(appCrash).append('\n');
            }
        }

        return builder.toString();
    }
    
    /** 设备与运行环境信息，方便收日志的人快速定位 */
    private String buildDeviceInfo() {
        StringBuilder sb = new StringBuilder();
        sb.append("---- 设备信息 ----\n");
        sb.append("包名      : ").append(resolvePackageName()).append('\n');
        sb.append("机型      : ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n');
        sb.append("设备代号  : ").append(Build.DEVICE).append(" / ").append(Build.PRODUCT).append('\n');
        sb.append("Android   : ").append(Build.VERSION.RELEASE)
          .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("ABI       : ").append(Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0
                ? Build.SUPPORTED_ABIS[0] : "unknown").append('\n');
        sb.append("CPU 核心  : ").append(Runtime.getRuntime().availableProcessors()).append('\n');
        sb.append("屏幕      : ").append(getScreenDescription()).append('\n');
        sb.append("模组目录  : ").append(kmodStore == null ? "?"
                : kmodStore.modsDir().getAbsolutePath()).append('\n');
        
        try {
            android.content.pm.PackageInfo info = getPackageManager().getPackageInfo(resolvePackageName(), 0);
            sb.append("版本名    : ").append(info.versionName).append('\n');
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                sb.append("版本号    : ").append(info.getLongVersionCode()).append('\n');
            } else {
                sb.append("版本号    : ").append(info.versionCode).append('\n');
            }
        } catch (Exception e) {
            sb.append("版本信息  : 读取失败 (").append(e.getMessage()).append(")\n");
        }
        
        return sb.toString();
    }
    
    private String getScreenDescription() {
        try {
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            return dm.widthPixels + "x" + dm.heightPixels + " @" + dm.densityDpi + "dpi";
        } catch (Exception e) {
            return "unknown";
        }
    }
    
    /** 当前模组数量统计 */
    private String buildDebugLogFileName() {
        return "RARDS_log_" + formatDateTime("yyyyMMdd_HHmmss") + ".txt";
    }

    private void startExportDebugLog() {
        pendingDebugLogExportContent = buildDebugLogExportContent();

        try {
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("text/plain");
            intent.putExtra(Intent.EXTRA_TITLE, buildDebugLogFileName());
            startActivityForResult(intent, FILE_EXPORT_LOG_CODE);
            Toast.makeText(this, "请选择日志保存位置", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            pendingDebugLogExportContent = null;
            Log.e("ModManager", "启动日志导出失败", e);
            Toast.makeText(this, "导出日志失败: " + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void exportDebugLogToUri(final Uri uri) {
        final String exportContent = pendingDebugLogExportContent != null ? pendingDebugLogExportContent : buildDebugLogExportContent();
        pendingDebugLogExportContent = null;

        new Thread(new Runnable() {
            @Override
            public void run() {
                OutputStream outputStream = null;
                try {
                    outputStream = getContentResolver().openOutputStream(uri);
                    if (outputStream == null) {
                        throw new IOException("无法打开日志输出流");
                    }
                    outputStream.write(exportContent.getBytes("UTF-8"));
                    outputStream.flush();
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            Toast.makeText(ModManagerActivity.this, "日志导出成功", Toast.LENGTH_SHORT).show();
                        }
                    });
                } catch (final Exception e) {
                    Log.e("ModManager", "导出日志失败", e);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            Toast.makeText(ModManagerActivity.this, "导出日志失败: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                        }
                    });
                } finally {
                    try {
                        if (outputStream != null) outputStream.close();
                    } catch (Exception e) { }
                }
            }
        }).start();
    }

    /** 作弊检测警告弹窗（仅警告，不阻止、不自动删除） */
    /** 安装前的警告文案 */
    /** 安装完成后的警告文案 */
    /**
     * 判断这批文件里是否有「改了蓝图」的模组。
     * 用独立的扫描通道，与作弊检测缓存互不干扰。
     */
    /** 这批文件里是否有可疑模组（任意一个命中即算） */
    /** 是否为可疑模组（含改动蓝图）——两个集合的并集由调用方分别判断 */
    /** 收集全部可疑文件（用于同时判断作弊与蓝图） */
    /** 启动安装看门狗，任意进度回调都会把计时重置 */
    private void armWatchdog() {
        lastProgressTime.set(System.currentTimeMillis());
        if (watchdogArmed) {
            timeoutHandler.removeCallbacks(readyTimeoutRunnable);
        }
        watchdogArmed = true;
        timeoutHandler.postDelayed(readyTimeoutRunnable, READY_TIMEOUT_MS);
    }
    
    /** 安装正常结束后取消看门狗 */
    private void disarmWatchdog() {
        watchdogArmed = false;
        timeoutHandler.removeCallbacks(readyTimeoutRunnable);
    }
    
    /** 有任何进度迹象就重置看门狗 */
    private void notifyProgress() {
        lastProgressTime.set(System.currentTimeMillis());
    }
    
    /** 取最近的调试日志行，配合异常堆栈一起展示 */
    private List<String> buildRecentErrorLog(int limit) {
        List<String> recent = new ArrayList<>();
        synchronized (debugLogLock) {
            int from = Math.max(0, debugLogHistory.size() - limit);
            for (int i = from; i < debugLogHistory.size(); i++) {
                recent.add(debugLogHistory.get(i));
            }
        }
        return recent;
    }
    
    /**
     * 在主界面弹出错误弹窗。
     * 内容混合三部分：安装阶段日志（应用侧）+ Java 异常堆栈与原因链 + 最近应用日志。
     */
    private void showInstallErrorDialog(final String installLog, final Throwable error, final String subtitle) {
        final String sub = subtitle == null ? "" : subtitle;
        Log.e("ModManager", "安装错误: " + sub);
        if (error != null) {
            Log.e("ModManager", "异常: " + error.getClass().getName(), error);
        }
        
        try {
            JSONObject payload = new JSONObject();
            payload.put("subtitle", sub);
            
            // ① 安装阶段日志
            JSONArray installArr = new JSONArray();
            if (installLog != null) {
                for (String line : installLog.replace("\r\n", "\n").split("\n", -1)) {
                    if (line.trim().length() > 0) {
                        installArr.put(line);
                    }
                }
            }
            payload.put("installLog", installArr);
            
            // ② Java 异常：类型 + 消息 + 完整堆栈（含原因链）
            if (error != null) {
                JSONObject errObj = new JSONObject();
                errObj.put("type", error.getClass().getName());
                String msg = error.getMessage();
                errObj.put("message", msg == null ? "" : msg);
                
                JSONArray stackArr = new JSONArray();
                for (String line : getTrimmedStackTrace(error, MAX_DIALOG_STACK_LINES).split("\n", -1)) {
                    stackArr.put(line);
                }
                errObj.put("stack", stackArr);
                payload.put("exception", errObj);
            }
            
            // ③ 最近的应用日志
            JSONArray recentArr = new JSONArray();
            for (String line : buildRecentErrorLog(MAX_ERROR_LOG_LINES)) {
                recentArr.put(line);
            }
            payload.put("recentLog", recentArr);
            
            sendToMainWebView("showInstallError(" + payload.toString() + ", " + toJsString(sub) + ")");
            
        } catch (Exception e) {
            Log.e("ModManager", "构建错误弹窗内容失败", e);
            sendToMainWebView("showInstallError([], " + toJsString(sub) + ")");
        }
    }
    
    private void handlePendingIntent() {
        if (pendingIntent != null && webViewLoaded && !isProcessing) {
            Intent intent = pendingIntent;
            pendingIntent = null;
            handleReceivedIntent(intent);
        }
    }
    
    /**
     * 外部应用「打开方式」/「分享」发进来的文件。
     *
     * `.kmod` / `.zip` / `.pak` / `.xip` 都走 {@code kmodInstallFromUri}：进 mods/、paks/，
     * 或者解一个整合包。**不按后缀直接拒绝**——文件管理器给的 content:// 常常只剩一串 id，
     * 名字不可信，真正的类型交给 KmodStore 看内容判断（旧版能装 .pak / .xip，新版不能少）。
     * 界面还没加载好时先挂起，onPageFinished 之后再装（R-4）。
     */
    private void handleReceivedIntent(Intent intent) {
        if (intent == null) return;
        
        String action = intent.getAction();
        Uri uri = null;
        if (Intent.ACTION_VIEW.equals(action)) {
            uri = intent.getData();
        } else if (Intent.ACTION_SEND.equals(action)) {
            try {
                uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            } catch (Exception ignored) { }
            if (uri == null) uri = intent.getData();
        }
        if (uri == null) return;
        
        String fileName = getFileNameFromUri(uri);
        if (fileName == null || fileName.isEmpty()) {
            fileName = guessFileName(uri);
        }
        
        if (!webViewLoaded || isProcessing) {
            pendingIntent = intent;
            return;
        }
        
        final String displayName = fileName;
        debugLogInternal("外部打开: " + displayName + "  (" + uri + ")");
        kmodInstallFromUri(uri, displayName);
    }
    
    /** content provider 没给 DISPLAY_NAME 时，从 Uri 最后一段猜一个名字 */
    private String guessFileName(Uri uri) {
        try {
            String path = uri.getLastPathSegment();
            if (path != null && !path.isEmpty()) return path;
        } catch (Exception ignored) { }
        return "imported.kmod";
    }
    
    private void showToast(final String message) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(ModManagerActivity.this, message, Toast.LENGTH_SHORT).show();
            }
        });
    }
    
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        // 安装中是异步的，handleReceivedIntent 自己会挂起
        handleReceivedIntent(intent);
    }
    
    // ==================== 堆栈 / 报告 ====================

    /** 完整堆栈（含原因链），不截断——用于导出日志存档 */
    private String getUntruncatedStackTrace(Throwable error) {
        if (error == null) return "";
        StringWriter writer = new StringWriter();
        error.printStackTrace(new PrintWriter(writer));
        return writer.toString();
    }

    /** 弹窗用堆栈：截断到设定行数，末尾注明省略了多少行 */
    private String getTrimmedStackTrace(Throwable error, int maxLines) {
        String full = getUntruncatedStackTrace(error);
        if (full.length() == 0) return "";
        
        String[] lines = full.split("\\n");
        if (lines.length <= maxLines) {
            return full;
        }
        
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < maxLines; i++) {
            if (i > 0) builder.append('\n');
            builder.append(lines[i]);
        }
        builder.append("\n... 省略 ").append(lines.length - maxLines).append(" 行（完整内容见导出日志）");
        return builder.toString();
    }
    
    // ==================== 导出日志里的模组状态 ====================

    /** 导出日志用：模组 / pak 的数量、占用、冲突（读的是 kmod 那一套，不再扫游戏 Paks） */
    private String buildModStats() {
        StringBuilder sb = new StringBuilder();
        sb.append("---- 模组状态 ----\n");
        try {
            JSONObject list = new JSONObject(kmodStore.scanJson());
            JSONArray paks = list.optJSONArray("paks");
            JSONArray conflicts = list.optJSONArray("conflicts");
            sb.append("模组      : ").append(list.optInt("count")).append(" 个（亮着 ")
              .append(list.optInt("enabledCount")).append(" 个）\n");
            sb.append("pak       : ").append(paks == null ? 0 : paks.length()).append(" 个\n");
            sb.append("占用空间  : ").append(fmtBytes(list.optLong("totalSize"))).append('\n');
            sb.append("资源冲突  : ").append(conflicts == null ? 0 : conflicts.length()).append(" 条\n");
        } catch (Throwable t) {
            sb.append("读取失败  : ").append(t).append('\n');
        }
        return sb.toString();
    }

    /** 从 JS 线程调用时补一层日志记录 */
    private void debugLogInternal(String message) {
        Log.d("ModManager", message);
        recordDebugLog(message);
    }

    private void sendToMainWebView(final String jsCode) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (mainWebView != null) {
                    runJavascript(mainWebView, jsCode);
                }
            }
        });
    }

    /**
     * 装载页收起来以后刷新列表。
     *
     * <p>0.6 起只有 kmod 一套模组（游戏自带的 Paks 目录不再扫），
     * 所以这里就是让前端重新拉一遍。
     */
    private void refreshModList() {
        if (mainWebView != null) {
            runJavascript(mainWebView, "window.__radsRefresh && window.__radsRefresh()");
        }
    }

    private static class InstallException extends Exception {
        InstallException(String message) {
            super(message);
        }

        InstallException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    // ==================== 辅助方法 ====================
    
    private String getFileNameFromUri(Uri uri) {
        String fileName = null;
        
        try {
            if (DocumentsContract.isDocumentUri(this, uri)) {
                String[] projection = {DocumentsContract.Document.COLUMN_DISPLAY_NAME};
                android.database.Cursor cursor = getContentResolver().query(uri, projection, null, null, null);
                if (cursor != null && cursor.moveToFirst()) {
                    fileName = cursor.getString(0);
                    cursor.close();
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        
        if (fileName == null && "content".equals(uri.getScheme())) {
            try {
                String[] projection = {android.provider.MediaStore.MediaColumns.DISPLAY_NAME};
                android.database.Cursor cursor = getContentResolver().query(uri, projection, null, null, null);
                if (cursor != null && cursor.moveToFirst()) {
                    fileName = cursor.getString(0);
                    cursor.close();
                }
            } catch (Exception e) {
                e.printStackTrace();
            }
        }
        
        if (fileName == null) {
            String path = uri.getPath();
            if (path != null) {
                int lastSlash = path.lastIndexOf("/");
                if (lastSlash >= 0 && lastSlash < path.length() - 1) {
                    fileName = path.substring(lastSlash + 1);
                }
            }
        }
        
        return fileName;
    }
    
    // ==================== 媒体相关 ====================
    
    /** 真全屏：WebView 铺到状态栏/导航栏底下，别让界面被系统条压下去 104px。 */
    private void applyEdgeToEdge() {
        Window w = getWindow();
        View decor = w.getDecorView();   // 先确保 DecorView 建出来，否则 getInsetsController 会 NPE
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
            WindowInsetsController c = decor.getWindowInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        }
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            w.setAttributes(lp);
        }
        decor.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_FULLSCREEN);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyEdgeToEdge();
        }
    }

    /**
     * 回到启动器（从游戏回来、从最近任务切回来、选完文件回来）。
     *
     * <p>拆进程以后「这一局结束」是能感知到的：启动器在主进程之外活着，
     * 游戏那个 task 结束以后系统把我们切回前台，于是走到这里。
     * 这里做两件事：停掉看门狗、让界面重新拉一遍模组 / kmod 状态 / 崩溃记录。
     *
     * <p>崩溃卡的展示完全复用既有链路：{@code kmodOnCrash} 发现
     * {@code severity != none} 就会弹「上次启动异常退出」。
     */
    @Override
    protected void onResume() {
        super.onResume();
        if (gameSessionActive) {
            // 能看见启动器了，就说明这一局结束了（无论正常退出还是崩了）
            gameSessionActive = false;
            stopGameWatchdog();
        }
        if (webViewLoaded) {
            kmodNotify("kmodOnLauncherResume", "{}");
        }
    }

    /**
     * 离开启动器（进游戏、切到后台）。
     *
     * <p>0.6 起没有背景音乐了（那是旧横屏界面的东西），这里只留一个空实现：
     * 拆进程以后启动器一直在后台活着，以前得手动停 BGM。
     */
    @Override
    protected void onPause() {
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        gameSessionActive = false;
        gameWatchdog.removeCallbacksAndMessages(null);
        unregisterInstallReceiver();
        kmodExecutor.shutdown();
        if (mainWebView != null) {
            mainWebView.destroy();
        }
        if (loadingWebView != null) {
            loadingWebView.destroy();
        }
    }
    
    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);

        if (requestCode == FILE_EXPORT_LOG_CODE) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                exportDebugLogToUri(data.getData());
            } else {
                pendingDebugLogExportContent = null;
            }
            return;
        }
        
        if (requestCode == FILE_SELECT_KMOD_CODE) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                kmodInstallFromUri(data.getData());
            } else {
                kmodNotify("kmodOnInstalled", "{\"ok\":false,\"cancelled\":true}");
            }
            return;
        }
    }
    
    // ==================== kmod 辅助 ====================
    
    private interface KmodJob {
        String run() throws Exception;
    }
    
    /** 在后台线程跑一段 kmod 读写，完成后把 JSON 交给 JS 的回调函数 */
    private void kmodAsync(final String callback, final KmodJob job) {
        if (kmodStore == null) {
            kmodNotify(callback, "{\"ok\":false,\"error\":\"kmod 数据层未初始化\"}");
            return;
        }
        kmodExecutor.execute(new Runnable() {
            @Override
            public void run() {
                String result;
                try {
                    result = job.run();
                } catch (Throwable t) {
                    Log.e("ModManager", "kmod 操作失败", t);
                    result = "{\"ok\":false,\"error\":" + JSONObject.quote(String.valueOf(t)) + "}";
                }
                kmodNotify(callback, result);
            }
        });
    }
    
    private void kmodNotify(final String callback, final String json) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                // 外部打开 / 选择器安装：装完把装载页收起来（它会顺带刷新列表，
                // 并把安装期间挂起的外部 intent 补处理掉）
                if ("kmodOnInstalled".equals(callback) && isProcessing) {
                    isProcessing = false;
                    hideLoadingScreen();
                }
                runJavascript(mainWebView, callback + "(" + toJsString(json) + ")");
            }
        });
    }
    
    /** 从系统选择器拿到的 .kmod / .pak 先落到缓存，再交给 KmodStore 安装 */
    private void kmodInstallFromUri(final Uri uri) {
        kmodInstallFromUri(uri, getFileNameFromUri(uri));
    }
    
    /**
     * 安装一个外部 Uri。
     *
     * displayName 是用户看到的名字（file manager 的 DISPLAY_NAME），必须一路传下去：
     * 缓存文件只是中转，名字丢了 mods/ 里就会变成 kmod_upload_169…（R-2 回归）。
     *
     * 这条路上什么东西都可能来：QQ 的 fileprovider、文件管理器、系统选择器。所以：
     *   · 读流是三级兜底（openInputStream → openFileDescriptor → 直接当路径读）；
     *   · 大文件先亮装载页（旧版就是「点了就开始装」的感觉），小文件只弹 Toast；
     *   · 全过程进调试日志（导出日志里能看到 uri、名字、大小），别再出现「点了没反应」。
     */
    private void kmodInstallFromUri(final Uri uri, final String displayName) {
        final String display = (displayName == null || displayName.isEmpty())
                ? getFileNameFromUri(uri) : displayName;
        final long knownSize = querySize(uri);
        final boolean showLoading = knownSize <= 0 || knownSize > 4L * 1024 * 1024;
        if (showLoading) {
            isProcessing = true;
            showLoadingScreen();
            sendToLoadingWebView("onStart('装文件')");
        }
        debugLogInternal("开始安装: " + display + "（" + (knownSize > 0 ? knownSize + " B" : "大小未知")
                + "，来源 " + uri.getScheme() + "）");

        kmodAsync("kmodOnInstalled", new KmodJob() {
            @Override
            public String run() throws Exception {
                // 后缀要保留：KmodStore 靠它判断是模组包还是 pak（判断不出来的按内容认）
                String ext = ".kmod";
                if (display != null) {
                    String lower = display.toLowerCase();
                    if (lower.endsWith(".pak")) ext = ".pak";
                    else if (lower.endsWith(".xip")) ext = ".xip";
                    else if (lower.endsWith(".zip")) ext = ".zip";
                }
                File tmp = new File(getCacheDir(), "kmod_upload_" + System.currentTimeMillis() + ext);
                InputStream in = null;
                OutputStream out = null;
                try {
                    in = openUriStream(uri);
                    if (in == null) {
                        throw new IOException("读不到这个文件（" + uri + "）");
                    }
                    out = new FileOutputStream(tmp);
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    long total = 0L;
                    long lastReport = 0L;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        total += n;
                        if (showLoading && knownSize > 0 && total - lastReport > 2L * 1024 * 1024) {
                            lastReport = total;
                            int percent = 10 + (int) (total * 50 / knownSize);
                            sendToLoadingWebView("onProgress(" + Math.min(percent, 60) + ", '复制文件')");
                        }
                    }
                    out.flush();
                    debugLogInternal("已读到缓存: " + total + " B");
                } finally {
                    if (in != null) try { in.close(); } catch (Exception ignored) { }
                    if (out != null) try { out.close(); } catch (Exception ignored) { }
                }
                if (showLoading) {
                    sendToLoadingWebView("onProgress(65, '安装')");
                }
                try {
                    String result = kmodStore.install(tmp, display);
                    debugLogInternal("安装结果: " + result);
                    return result;
                } finally {
                    if (tmp.exists() && !tmp.delete()) {
                        Log.w("ModManager", "缓存文件删除失败: " + tmp);
                    }
                }
            }
        });
    }

    /**
     * 三级兜底地打开一个 Uri 的输入流。
     *
     * <p>第三方 App（QQ、各种文件管理器）给的 content:// 不一定规规矩矩：
     * 有的只实现 openFileDescriptor，有的只有文件路径。旧版遇到读不了就直接失败，
     * 用户看到的就是「点了 RARDS 什么也没发生」。
     */
    private InputStream openUriStream(Uri uri) {
        // 1. 标准姿势
        try {
            InputStream in = getContentResolver().openInputStream(uri);
            if (in != null) return in;
        } catch (Throwable t) {
            Log.w("ModManager", "openInputStream 失败: " + uri + " / " + t);
        }
        // 2. 有些 provider 只认 openFileDescriptor
        try {
            android.os.ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r");
            if (pfd != null) {
                // AutoCloseInputStream：流关掉的时候把 pfd 一起关掉
                return new android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd);
            }
        } catch (Throwable t) {
            Log.w("ModManager", "openFileDescriptor 失败: " + uri + " / " + t);
        }
        // 3. file:// 或带真实路径的 content://
        try {
            String path = uri.getPath();
            if (path != null && new File(path).isFile()) {
                return new FileInputStream(path);
            }
        } catch (Throwable t) {
            Log.w("ModManager", "按路径打开失败: " + uri + " / " + t);
        }
        return null;
    }

    /** 问 provider 要文件大小；要不到返回 0（装载页就不显示进度百分比） */
    private long querySize(Uri uri) {
        try {
            if ("file".equals(uri.getScheme())) {
                String path = uri.getPath();
                if (path != null) return new File(path).length();
            }
            android.os.ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r");
            if (pfd != null) {
                try {
                    return pfd.getStatSize();
                } finally {
                    pfd.close();
                }
            }
        } catch (Throwable ignored) { }
        try {
            android.database.Cursor cursor = getContentResolver().query(uri,
                    new String[]{android.provider.OpenableColumns.SIZE}, null, null, null);
            if (cursor != null) {
                try {
                    if (cursor.moveToFirst()) return cursor.getLong(0);
                } finally {
                    cursor.close();
                }
            }
        } catch (Throwable ignored) { }
        return 0L;
    }
    
    // ==================== 端内更新（P0-3） ====================

    private String installResultAction() {
        return resolvePackageName() + ACTION_INSTALL_RESULT;
    }

    /**
     * 系统安装器的结果会发到我们自己（PackageInstaller 的 PendingIntent）。
     *
     * <p>STATUS_PENDING_USER_ACTION 表示还要用户在系统弹窗里点一下「安装」，
     * 这时要把那个确认界面拉起来；其余状态直接回给界面。
     */
    private void registerInstallReceiver() {
        if (installReceiver != null) {
            return;
        }
        installReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS,
                        PackageInstaller.STATUS_FAILURE);
                String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                Log.i("ModManager", "安装结果 status=" + status + " message=" + message);
                recordDebugLog("安装结果 status=" + status
                        + (message == null || message.isEmpty() ? "" : "：" + message));

                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                    if (confirm != null) {
                        confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        try {
                            startActivity(confirm);
                            recordDebugLog("拉起安装确认界面");
                        } catch (Throwable t) {
                            Log.w("ModManager", "拉起安装确认界面失败", t);
                            recordDebugLog("拉起安装确认界面失败：" + t);
                        }
                    }
                    JSONObject o = new JSONObject();
                    try {
                        o.put("ok", true);
                        o.put("pending", true);
                        o.put("message", "在系统弹窗里点「安装」");
                    } catch (Exception ignored) {
                        // ignore
                    }
                    notifyUpdate(installCallback, o);
                    return;
                }

                updateRunning = false;
                String callback = installCallback;
                installCallback = "updateOnInstalled";
                File installed = pendingInstallFile;
                if (status == PackageInstaller.STATUS_SUCCESS) {
                    pendingInstallFile = null;
                    // 装成了：update/ 里那份 1.2 GB 的产物 + 小包就不用留了
                    if (installed != null && installed.exists() && !installed.delete()) {
                        Log.w("ModManager", "装完删不掉 " + installed.getAbsolutePath());
                    }
                    kmodExecutor.execute(new Runnable() {
                        @Override
                        public void run() {
                            RardsUpdater.clearSelfUpdate(ModManagerActivity.this);
                            notifyUpdateStatus();
                        }
                    });
                }
                JSONObject o = new JSONObject();
                try {
                    o.put("ok", status == PackageInstaller.STATUS_SUCCESS);
                    o.put("status", status);
                    o.put("message", status == PackageInstaller.STATUS_SUCCESS
                            ? "装好了，重新打开就是新版本" : ("安装器返回 " + status));
                    if (message != null && !message.isEmpty()) {
                        o.put("error", message);
                    }
                } catch (Exception ignored) {
                    // ignore
                }
                notifyUpdate(callback, o);
            }
        };
        IntentFilter filter = new IntentFilter(installResultAction());
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(installReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(installReceiver, filter);
            }
        } catch (Throwable t) {
            Log.w("ModManager", "注册安装结果广播失败", t);
            installReceiver = null;
        }
    }

    private void unregisterInstallReceiver() {
        if (installReceiver == null) {
            return;
        }
        try {
            unregisterReceiver(installReceiver);
        } catch (Throwable ignored) {
            // 没注册成功 / 已经注销
        }
        installReceiver = null;
    }

    private void notifyUpdate(final String callback, final JSONObject payload) {
        final String json = payload == null ? "{}" : payload.toString();
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                runJavascript(mainWebView, callback + "(" + toJsString(json) + ")");
            }
        });
    }

    /** 把 update/ 的状态推给界面（背景线程调用，别在 UI 线程扫目录） */
    private void notifyUpdateStatus() {
        JSONObject o = RardsUpdater.status(ModManagerActivity.this);
        try {
            o.put("busy", updateRunning);
        } catch (Exception ignored) {
            // ignore
        }
        notifyUpdate("updateOnStatus", o);
    }

    /**
     * 兜底：把打好的包交给系统安装器界面（{@code ACTION_VIEW} + {@code file://}）。
     *
     * <p>主路径是 {@link PackageInstaller} 会话，但有些 ROM（实测 MIUI 14）会用
     * {@code INSTALL_FAILED_ABORTED: User rejected permissions} 直接把这会话拒掉，
     * 连确认界面都不给看。这时把 APK 丢给系统安装器（用户自己点「安装」）还能装上。
     *
     * <p>{@code file://} 在 targetSdk ≥ 24 会被 StrictMode 拦成
     * {@code FileUriExposedException}，所以先把 VmPolicy 的这条检查关掉 ——
     * 交出去的只是我们自己刚打的那个包，不涉及用户数据。
     *
     * @return true 表示系统安装器已经被拉起（装没装由用户在系统界面里决定）
     */
    private boolean openWithSystemInstaller(final File apk) {
        if (apk == null || !apk.isFile()) {
            recordDebugLog("没有可交给系统安装器的包");
            return false;
        }
        try {
            StrictMode.setVmPolicy(new StrictMode.VmPolicy.Builder().build());
            Intent view = new Intent(Intent.ACTION_VIEW);
            view.setDataAndType(Uri.fromFile(apk), "application/vnd.android.package-archive");
            view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(view);
            recordDebugLog("改用系统安装器打开：" + apk.getName());
            notifyUpdateStage("安装", "改用系统安装器：在弹窗里点「安装」");
            return true;
        } catch (Throwable t) {
            Log.e("ModManager", "打开系统安装器失败", t);
            recordDebugLog("打开系统安装器失败：" + t);
            return false;
        }
    }

    private void notifyUpdateStage(final String phase, final String detail) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                runJavascript(mainWebView, "updateOnStage(" + toJsString(phase) + ","
                        + toJsString(detail) + ")");
            }
        });
    }

    private void notifyUpdateProgress(final int percent, final String phase, final String detail) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                runJavascript(mainWebView, "updateOnProgress(" + percent + ","
                        + toJsString(phase) + "," + toJsString(detail) + ")");
            }
        });
    }

    private void failUpdate(final String error, final String hint) {
        updateRunning = false;
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", error == null ? "未知错误" : error);
            if (hint != null) {
                o.put("hint", hint);
            }
        } catch (Exception ignored) {
            // ignore
        }
        Log.e("ModManager", "端内更新失败: " + error);
        recordDebugLog("端内更新失败: " + error);
        notifyUpdate("updateOnError", o);
    }

    private static String fmtBytes(long bytes) {
        if (bytes < 0) {
            return "?";
        }
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1048576) {
            return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        }
        if (bytes < 1073741824L) {
            return String.format(Locale.US, "%.1f MB", bytes / 1048576.0);
        }
        return String.format(Locale.US, "%.2f GB", bytes / 1073741824.0);
    }

    /**
     * 整条端内更新流水线：检查 → 下载（可续传）→ 注入 → 重签 → 丢给系统安装器。
     *
     * <p>全程在 kmodExecutor 这个后台线程上跑；失败只删临时文件，原安装不动。
     */
    private void startUpdateRun() {
        if (updateRunning) {
            return;
        }
        updateRunning = true;
        kmodExecutor.execute(new Runnable() {
            @Override
            public void run() {
                boolean keepRunningForInstall = false;
                try {
                    notifyUpdateStage("检查", "读官方包版本（只下几小段）");
                    RardsUpdater.Remote remote = RardsUpdater.probe(RardsUpdater.OFFICIAL_URL, 20000);
                    if (!remote.ok()) {
                        failUpdate("读不到官方包版本：" + remote.error,
                                "检查一下网络；官方站在国内，不需要梯子。");
                        return;
                    }
                    notifyUpdate("updateOnProbe", remote.toJson());

                    boolean sameVersion = remote.versionName != null
                            && remote.versionName.equals(OfficialPackage.VERSION_NAME);
                    // 已经下过同一个官方包：不重复下 1.2 GB，直接拿它重新注入
                    // （装失败想重试、或者想重新注入一次，都走这里）
                    boolean reuseDownload = sameVersion
                            && RardsUpdater.officialFile(ModManagerActivity.this).exists();

                    long need = (remote.size > 0 ? remote.size : OfficialPackage.SIZE) * 3L;
                    long free = RardsUpdater.freeBytes(ModManagerActivity.this);
                    if (need <= 0) {
                        need = 3L * 1024 * 1024 * 1024;
                    }
                    if (free > 0 && free < need) {
                        failUpdate("空间不够：注入过程峰值要 " + fmtBytes(need)
                                        + "，现在只剩 " + fmtBytes(free) + "。",
                                "清掉 update/ 里的旧临时文件，或者腾一点存储再来。");
                        return;
                    }

                    if (reuseDownload) {
                        notifyUpdateStage("下载", "update/ 里已经有官方 " + remote.versionName
                                + "，跳过下载");
                    } else {
                        notifyUpdateStage("下载", "官方包约 " + fmtBytes(remote.size) + "，可以断点续传");
                        RardsUpdater.DownloadResult download = RardsUpdater.download(
                                ModManagerActivity.this, remote, new RardsUpdater.Progress() {
                                    @Override
                                    public void onProgress(int percent, String phase, String detail) {
                                        notifyUpdateProgress(percent, phase, detail);
                                    }
                                });
                        if (download.cancelled) {
                            updateRunning = false;
                            failUpdate("下载已取消（.part 留着，下次续传）", "再点「下载并注入」会从断点继续。");
                            return;
                        }
                        if (!download.ok) {
                            failUpdate("下载失败：" + download.error, "断点已经存着，重试会接着下。");
                            return;
                        }
                    }

                    notifyUpdateStage("注入", "改清单 / 换名字 / 换图标 / 重签（1.2 GB 走磁盘速度）");
                    RardsUpdater.InjectResult injected = RardsUpdater.inject(
                            ModManagerActivity.this, RardsUpdater.officialFile(ModManagerActivity.this),
                            new RardsUpdater.Progress() {
                                @Override
                                public void onProgress(int percent, String phase, String detail) {
                                    if (detail != null) {
                                        notifyUpdateStage("注入", detail);
                                    }
                                }
                            });
                    if (!injected.ok) {
                        // 官方包留着：重试时走「跳过下载」，不用再下 1.2 GB
                        failUpdate("注入失败：" + injected.error,
                                "原来的安装没动；官方包留在 update/ 里，重试不用再下载。");
                        return;
                    }

                    notifyUpdateStage("安装", "注入好了：" + injected.apk.getName()
                            + "（" + fmtBytes(injected.size) + "）");
                    keepRunningForInstall = true;
                    installApk(injected.apk);
                } catch (Throwable t) {
                    Log.e("ModManager", "端内更新异常", t);
                    StringWriter sw = new StringWriter();
                    t.printStackTrace(new PrintWriter(sw));
                    failUpdate(String.valueOf(t.getMessage() == null ? t : t.getMessage()),
                            "堆栈已经写进日志，导出日志能看到。");
                } finally {
                    if (!keepRunningForInstall) {
                        updateRunning = false;
                    }
                }
            }
        });
    }

    /** 交给系统安装器：PackageInstaller 会话 + PendingIntent 回执 */
    private void installApk(final File apk) {
        installApk(apk, "updateOnInstalled");
    }

    /**
     * @param callback 安装结果 / 待确认 / 失败时回给界面的 JS 函数名
     */
    private void installApk(final File apk, final String callback) {
        installCallback = callback;
        pendingInstallFile = apk;
        // 写会话要把整个包（1.2 GB）搬进 /data/app/vmdl*.tmp，放 UI 线程会卡死界面、
        // MIUI 还会判「应用无响应」—— 所以整段都丢到 kmodExecutor 上。
        kmodExecutor.execute(new Runnable() {
            @Override
            public void run() {
                PackageInstaller.Session session = null;
                int sessionId = -1;
                try {
                    if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    Intent grant = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                            Uri.parse("package:" + getPackageName()));
                                    grant.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                    startActivity(grant);
                                } catch (Throwable t) {
                                    Log.w("ModManager", "打开「安装未知应用」设置失败", t);
                                }
                            }
                        });
                        updateRunning = false;
                        JSONObject o = new JSONObject();
                        o.put("ok", false);
                        o.put("error", "先去系统设置里允许 RARDS 安装应用，再回来点安装");
                        recordDebugLog("安装中止：没有「安装未知应用」权限");
                        notifyUpdate(callback, o);
                        installCallback = "updateOnInstalled";
                        return;
                    }

                    PackageInstaller installer = getPackageManager().getPackageInstaller();
                    PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                            PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                    // 自我更新必须写明「装的是哪个包」：不写的话会话没有归属，
                    // MIUI / Android 12+ 会在提交时按「装别人的包」处理，直接失败
                    params.setAppPackageName(getPackageName());
                    params.setInstallReason(PackageManager.INSTALL_REASON_USER);
                    params.setSize(apk.length());
                    sessionId = installer.createSession(params);
                    recordDebugLog("安装会话 " + sessionId + "：" + apk.getName()
                            + " " + fmtBytes(apk.length()));
                    session = installer.openSession(sessionId);

                    InputStream in = null;
                    OutputStream out = null;
                    try {
                        in = new FileInputStream(apk);
                        out = session.openWrite("base.apk", 0, apk.length());
                        byte[] buf = new byte[1 << 20];
                        long copied = 0;
                        long nextReport = 256L * 1024 * 1024;
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                            copied += n;
                            if (copied >= nextReport) {
                                recordDebugLog("写安装会话 " + fmtBytes(copied) + " / "
                                        + fmtBytes(apk.length()));
                                nextReport += 256L * 1024 * 1024;
                            }
                        }
                        session.fsync(out);
                    } finally {
                        if (in != null) try { in.close(); } catch (Exception ignored) { }
                        if (out != null) try { out.close(); } catch (Exception ignored) { }
                    }

                    Intent result = new Intent(installResultAction());
                    result.setPackage(getPackageName());
                    // ⚠️ 必须是 MUTABLE：安装结果（EXTRA_STATUS / EXTRA_STATUS_MESSAGE /
                    // EXTRA_INTENT）是**系统**在发送时填进去的，IMMUTABLE 会让它填不进来，
                    // 我们收到的永远是默认的 STATUS_FAILURE(1) + message=null —— 看起来就是
                    // 「安装失败」，其实系统连确认弹窗都没能让我们拉起（0.6.2 之前就是这个坑）。
                    int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
                    if (Build.VERSION.SDK_INT >= 31) {
                        pendingFlags |= PendingIntent.FLAG_MUTABLE;
                    }
                    PendingIntent pending = PendingIntent.getBroadcast(ModManagerActivity.this, 0,
                            result, pendingFlags);
                    session.commit(pending.getIntentSender());
                    Log.i("ModManager", "安装会话已提交 " + sessionId);
                    recordDebugLog("端内更新：已提交安装会话 " + sessionId);
                    notifyUpdateStage("安装", "已交给系统安装器，等它弹窗");
                } catch (Throwable t) {
                    Log.e("ModManager", "提交安装失败", t);
                    if (sessionId > 0) {
                        try { getPackageManager().getPackageInstaller().abandonSession(sessionId); }
                        catch (Throwable ignored) { }
                    }
                    recordDebugLog("提交安装失败：" + (t.getMessage() == null ? t : t.getMessage()));
                    failUpdate("提交安装失败：" + (t.getMessage() == null ? t : t.getMessage()),
                            "包还在 update/ 里，可以重新来一次。");
                } finally {
                    if (session != null) {
                        try { session.close(); } catch (Exception ignored) { }
                    }
                }
            }
        });
    }

    // ==================== RARDS 自更新（小包，P0-5） ====================

    /**
     * 「检查」：读 RARDS 自己的 release，再读里面的 payload.json。
     *
     * <p>不下载小包本身（几 MB 下载留给用户点「更新」）；这里只搞清楚
     * 「有没有新版 / 小包多大 / 要换几个文件 / 底包对不对得上」。
     * 永不抛异常，失败也是 JSON（{@code ok:false} + error）。
     */
    private JSONObject radsCheckInternal(int timeoutMs) {
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("local", KmodStore.RARDS_VERSION);
            out.put("source", SelfUpdate.RARDS_API == null ? "" : SelfUpdate.RARDS_API);

            SelfUpdate.Release release = SelfUpdate.queryRards(timeoutMs);
            JSONObject r = new JSONObject();
            r.put("ok", release.ok);
            if (release.ok) {
                r.put("tag", release.tag);
                r.put("title", release.title);
                r.put("url", release.url);
                r.put("published", release.published);
                if (release.notes != null) {
                    r.put("notes", release.notes);
                }
                RardsSelfUpdate.Info info = RardsSelfUpdate.resolve(release, timeoutMs);
                // release 标题里认不出 0.6.1 时，用 payload.json 里的版本兜底
                String latest = release.version == null ? info.version : release.version;
                boolean hasNew = latest != null && !latest.isEmpty()
                        && KmodStore.compareVersion(latest, KmodStore.RARDS_VERSION) > 0;
                // 只有真有新版才把信息留着给「更新 RARDS」用，避免手滑把版本装回去
                radsInfo = (info.ok && hasNew) ? info : null;
                r.put("latest", latest == null ? "" : latest);
                r.put("hasNew", hasNew);
                r.put("payload", new JSONObject(Catalog.Json.write(info.toMap())));
            } else {
                r.put("error", release.error);
                radsInfo = null;
            }
            out.put("release", r);
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(t.getMessage() == null ? t : t.getMessage()));
            } catch (Exception ignored) {
                // ignore
            }
            radsInfo = null;
        }
        return out;
    }

    private void notifyRadsStage(final String phase, final String detail) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                runJavascript(mainWebView, "radsOnStage(" + toJsString(phase) + ","
                        + toJsString(detail) + ")");
            }
        });
    }

    private void notifyRadsProgress(final int percent, final String phase, final String detail) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                runJavascript(mainWebView, "radsOnProgress(" + percent + ","
                        + toJsString(phase) + "," + toJsString(detail) + ")");
            }
        });
    }

    private void failRads(final String error, final String hint) {
        updateRunning = false;
        installCallback = "updateOnInstalled";
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", error == null ? "未知错误" : error);
            if (hint != null) {
                o.put("hint", hint);
            }
        } catch (Exception ignored) {
            // ignore
        }
        Log.e("ModManager", "RARDS 自更新失败: " + error);
        recordDebugLog("RARDS 自更新失败: " + error);
        notifyUpdate("radsOnError", o);
    }

    /**
     * 「更新 RARDS」：下小包 → 用已装的包换掉我们的文件 → 重签 → 交给系统安装。
     *
     * <p>和游戏本体更新（{@link #startUpdateRun()}）是两条流水线：那条要下 1.2 GB 官方包
     * 再整包注入；这条只下几 MB 小包，游戏数据一个字节都不碰。
     */
    private void startRadsUpdateRun() {
        if (updateRunning) {
            notifyRadsStage("等一下", "还有一条更新在跑，等它结束");
            return;
        }
        updateRunning = true;
        kmodExecutor.execute(new Runnable() {
            @Override
            public void run() {
                boolean keepRunningForInstall = false;
                try {
                    RardsSelfUpdate.Info info = radsInfo;
                    if (info == null || !info.ok) {
                        notifyRadsStage("检查", "读发布源和小包信息");
                        info = RardsSelfUpdate.resolve(SelfUpdate.queryRards(15000), 20000);
                        radsInfo = info.ok ? info : null;
                    }
                    if (info == null || !info.ok) {
                        failRads("读不到小包：" + (info == null ? "没有发布源" : info.error),
                                "也可以去 release 页下完整包覆盖安装。");
                        return;
                    }
                    // 兜底：release 被回滚 / 页面残留旧状态时，别把版本装回去
                    if (KmodStore.compareVersion(info.version, KmodStore.RARDS_VERSION) <= 0) {
                        radsInfo = null;
                        failRads("发布源里是 " + info.version + "，不比现在的 "
                                        + KmodStore.RARDS_VERSION + " 新。",
                                "已经是最新就不用更新；想重装可以下完整包。");
                        return;
                    }

                    // 上一次的产物（1.2 GB 的 RARDS-self-*.apk 和小包）先清掉，
                    // 免得「空间不够」是被自己上次留下的包撑出来的
                    RardsUpdater.clearSelfUpdate(ModManagerActivity.this);

                    File base = new File(getApplicationInfo().sourceDir);
                    long need = RardsUpdater.selfUpdateNeed(base.length());
                    long free = RardsUpdater.freeBytes(ModManagerActivity.this);
                    if (free > 0 && free < need) {
                        failRads("空间不够：打新包要 " + fmtBytes(need)
                                        + "，现在只剩 " + fmtBytes(free) + "。",
                                "清掉 update/ 里的临时文件，或者腾一点存储再来。");
                        return;
                    }

                    notifyRadsStage("下载小包", info.zipName + "（" + fmtBytes(info.zipSize) + "，"
                            + info.fileCount + " 个文件）");
                    File zip = RardsUpdater.payloadFile(ModManagerActivity.this, info.version);
                    JSONObject download = new JSONObject(Catalog.download(info.zipUrl,
                            info.zipSha256, info.zipSize, zip, new Catalog.Progress() {
                                @Override
                                public void onProgress(int percent, String phase) {
                                    notifyRadsProgress(percent, "下载小包", phase);
                                }
                            }, 30000));
                    if (!download.optBoolean("ok")) {
                        failRads("下载小包失败：" + download.optString("error"),
                                download.optBoolean("cancelled")
                                        ? "小包只有几 MB，再点一次会重新下。"
                                        : "GitHub 连不上时，可以在 release 页手动下完整包。");
                        return;
                    }

                    File out = RardsUpdater.selfUpdateFile(ModManagerActivity.this, info.version);
                    if (out.exists() && !out.delete()) {
                        failRads("旧的产物删不掉：" + out.getName(), "清一下 update/ 再试。");
                        return;
                    }
                    notifyRadsStage("换文件", "已装的 " + fmtBytes(base.length()) + " → 新包（只换 "
                            + info.fileCount + " 个文件，其余原样搬）");
                    RardsSelfUpdate.Result built = RardsSelfUpdate.apply(base, zip, out,
                            RardsKeys.load(ModManagerActivity.this), new RardsSelfUpdate.Progress() {
                                @Override
                                public void onProgress(int percent, String phase, String detail) {
                                    notifyRadsProgress(percent, phase, detail);
                                }
                            });
                    if (!built.ok) {
                        failRads("打新包失败：" + built.error,
                                "原来的安装没动；小包留在 update/ 里，重试不用再下。");
                        return;
                    }

                    notifyRadsStage("安装", built.apk.getName() + "（" + fmtBytes(built.size) + "，"
                            + built.replaced + " 个文件换新）");
                    keepRunningForInstall = true;
                    installApk(built.apk, "radsOnInstalled");
                } catch (Throwable t) {
                    Log.e("ModManager", "RARDS 自更新异常", t);
                    StringWriter sw = new StringWriter();
                    t.printStackTrace(new PrintWriter(sw));
                    failRads(String.valueOf(t.getMessage() == null ? t : t.getMessage()),
                            "堆栈已经写进日志，导出日志能看到。");
                } finally {
                    if (!keepRunningForInstall) {
                        updateRunning = false;
                    }
                }
            }
        });
    }

    // ==================== 发现 → 下载 → 安装（P1-5） ====================

    /**
     * 从 kmod 官方索引装一个模组。
     *
     * <p>索引里的 URL / sha256 都不信任界面传过来的参数：这里重新拉一遍索引，
     * 按 id + version 找条目，下载完先对 sha256，对了才交给 {@link KmodStore#install}。
     * 只允许 https，下载缓存放 getCacheDir()，装完删掉。
     */
    private String catalogInstallInternal(String id, String version) {
        JSONObject out = new JSONObject();
        File tmp = null;
        try {
            if (id == null || !id.matches("^[a-z0-9_]+$")) {
                throw new IOException("模组 id 不合法：" + id);
            }
            String catalogJson = Catalog.fetch(20000, true);
            JSONObject catalog = new JSONObject(catalogJson);
            if (!catalog.optBoolean("ok")) {
                throw new IOException(catalog.optString("error", "索引读不到"));
            }
            JSONArray mods = catalog.optJSONArray("mods");
            JSONObject mod = null;
            for (int i = 0; mods != null && i < mods.length(); i++) {
                JSONObject candidate = mods.optJSONObject(i);
                if (candidate != null && id.equals(candidate.optString("id"))) {
                    mod = candidate;
                    break;
                }
            }
            if (mod == null) {
                throw new IOException("索引里没有 " + id);
            }
            JSONArray versions = mod.optJSONArray("versions");
            JSONObject chosen = null;
            for (int i = 0; versions != null && i < versions.length(); i++) {
                JSONObject candidate = versions.optJSONObject(i);
                if (candidate == null) {
                    continue;
                }
                if (version != null && !version.isEmpty()
                        && !version.equals(candidate.optString("version"))) {
                    continue;
                }
                JSONArray platforms = candidate.optJSONArray("platforms");
                boolean android = platforms == null || platforms.length() == 0;
                for (int k = 0; platforms != null && k < platforms.length(); k++) {
                    if ("Android".equalsIgnoreCase(platforms.optString(k))) {
                        android = true;
                        break;
                    }
                }
                if (!android) {
                    continue;
                }
                if (candidate.optString("sha256").length() != 64) {
                    continue;
                }
                chosen = candidate;
                break;
            }
            if (chosen == null) {
                throw new IOException("索引里 " + id + " 没有可装的 Android 版本"
                        + (version == null || version.isEmpty() ? "" : "（" + version + "）"));
            }

            String url = chosen.optString("url");
            String sha256 = chosen.optString("sha256");
            long size = chosen.optLong("size", 0L);
            String displayVersion = chosen.optString("version", "0");
            File dir = new File(getCacheDir(), "catalog");
            if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
                throw new IOException("建不了缓存目录");
            }
            // 文件名保留 id + 版本：装进 mods/ 以后用户还能认出来
            tmp = new File(dir, id + "-" + displayVersion + ".kmod");
            final String phasePrefix = id + " v" + displayVersion;
            String downloadJson = Catalog.download(url, sha256, size, tmp, new Catalog.Progress() {
                @Override
                public void onProgress(int percent, String phase) {
                    notifyCatalogProgress(percent, phasePrefix + " · " + (phase == null ? "" : phase));
                }
            }, 60000);
            JSONObject download = new JSONObject(downloadJson);
            if (!download.optBoolean("ok")) {
                throw new IOException(download.optString("error", "下载失败"));
            }

            String installJson = kmodStore.install(tmp, tmp.getName());
            JSONObject installed = new JSONObject(installJson);
            if (!installed.optBoolean("ok")) {
                throw new IOException(installed.optString("error", "安装失败"));
            }

            out.put("ok", true);
            out.put("id", id);
            out.put("name", installed.optString("name", id));
            out.put("version", displayVersion);
            out.put("file", installed.optString("file", ""));
            out.put("sha256", sha256);
            recordDebugLog("发现页安装成功: " + id + " v" + displayVersion);
        } catch (Throwable t) {
            Log.e("ModManager", "发现页安装失败", t);
            try {
                out.put("ok", false);
                out.put("id", id == null ? "" : id);
                out.put("error", t.getMessage() == null ? String.valueOf(t) : t.getMessage());
            } catch (Exception ignored) {
                // ignore
            }
        } finally {
            if (tmp != null && tmp.exists() && !tmp.delete()) {
                Log.w("ModManager", "缓存包删不掉: " + tmp);
            }
        }
        return out.toString();
    }

    private void notifyCatalogProgress(final int percent, final String phase) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                runJavascript(mainWebView, "catalogOnProgress(" + percent + ","
                        + toJsString(phase) + ")");
            }
        });
    }

    // ==================== JS 接口 ====================
    
    public class JSInterface {
        @JavascriptInterface
        public void switchToMain() {
            hideLoadingScreen();
        }

        @JavascriptInterface
        public void logToDebug(final String message) {
            recordDebugLog(message);
        }

        @JavascriptInterface
        public void exportDebugLog() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    startExportDebugLog();
                }
            });
        }

        @JavascriptInterface
public void openInBrowser(final String url) {
    runOnUiThread(new Runnable() {
        @Override
        public void run() {
            try {
                Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
                intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
            } catch (Exception e) {
                Log.e("ModManager", "打开浏览器失败", e);
            }
        }
    });
}
        @JavascriptInterface
        public void refreshModList() {
            // 旧的「扫游戏 Paks 目录」已经不用了：pak 改由 kmod/paks 统一管理
            kmodList();
        }
        
        @JavascriptInterface
        public void launchGame() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        // 已按需求取消启动前拦截：这里不再扫描模组，直接启动。
                        // 作弊检测只在安装阶段进行。
                        startGame();
                    } catch (Exception e) {
                        Log.e("ModManager", "启动游戏时崩溃", e);
                        Toast.makeText(ModManagerActivity.this, "错误: " + e.getMessage(), Toast.LENGTH_LONG).show();
                    }
                }
            });
        }
        
        /** 整合包预览：用户点「继续安装」 */
        /** 整合包预览：用户点「取消」 */
        /** 重命名模组：只改主名，优先级后缀与 .disabled 后缀原样保留 */
        /** 把当前已启用的模组打包成整合包（zip / xip） */
        /** 安装警告弹窗里选「删除」：删掉刚刚安装的疑似作弊模组 */
        @JavascriptInterface
        public String readAssetText(String path) {
            try {
                if (path.startsWith("/")) {
                    path = path.substring(1);
                }
                if (path.startsWith("assets/")) {
                    path = path.substring(7);
                }
                InputStream is = getAssets().open(path);
                java.io.BufferedReader r = new java.io.BufferedReader(
                        new java.io.InputStreamReader(is, "UTF-8"));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = r.readLine()) != null) {
                    sb.append(line).append("\n");
                }
                r.close();
                return sb.toString();
            } catch (Exception e) {
                Log.e("ModManager", "readAssetText 失败: " + path, e);
                return null;
            }
        }

        @JavascriptInterface
        public String pickRandomLine() {
            try {
                // 读取所有行
                InputStream is = getAssets().open("text");
                java.io.BufferedReader r = new java.io.BufferedReader(
                        new java.io.InputStreamReader(is, "UTF-8"));
                List<String> allLines = new ArrayList<>();
                String line;
                while ((line = r.readLine()) != null) {
                    line = line.trim();
                    if (!line.isEmpty()) {
                        allLines.add(line);
                    }
                }
                r.close();

                if (allLines.isEmpty()) {
                    return null;
                }

                // 读取历史显示次数
                JSONObject history = new JSONObject();
                String raw = sharedPreferences.getString(PREF_KONGXIANG_HISTORY, "{}");
                try {
                    history = new JSONObject(raw);
                } catch (Exception e) {
                    history = new JSONObject();
                }

                // 计算每行权重：权重 = 1 / (1 + 显示次数)
                double[] weights = new double[allLines.size()];
                double totalWeight = 0.0;
                for (int i = 0; i < allLines.size(); i++) {
                    int shown = history.optInt(String.valueOf(i), 0);
                    weights[i] = 1.0 / (1.0 + shown);
                    totalWeight += weights[i];
                }

                // 加权随机选择
                double rand = Math.random() * totalWeight;
                int pickedIndex = 0;
                double cumulative = 0.0;
                for (int i = 0; i < allLines.size(); i++) {
                    cumulative += weights[i];
                    if (rand <= cumulative) {
                        pickedIndex = i;
                        break;
                    }
                }

                // 更新显示次数
                int newCount = history.optInt(String.valueOf(pickedIndex), 0) + 1;
                history.put(String.valueOf(pickedIndex), newCount);

                // 如果所有行都至少显示过一次，重置全部计数（新一轮循环）
                boolean allShown = true;
                for (int i = 0; i < allLines.size(); i++) {
                    if (history.optInt(String.valueOf(i), 0) == 0) {
                        allShown = false;
                        break;
                    }
                }
                if (allShown) {
                    history = new JSONObject();
                    history.put(String.valueOf(pickedIndex), 1);
                    Log.d("ModManager", "空响：所有行均已显示，重置权重");
                }

                sharedPreferences.edit()
                        .putString(PREF_KONGXIANG_HISTORY, history.toString())
                        .apply();

                String picked = allLines.get(pickedIndex);
                Log.d("ModManager", "空响：加权选中第 " + pickedIndex + " 行（已显示 " + newCount + " 次），共 " + allLines.size() + " 行");
                return picked;
            } catch (Exception e) {
                Log.e("ModManager", "pickRandomLine 失败", e);
                return null;
            }
        }
        
        // ==================== kmod 桥接 ====================
        
        @JavascriptInterface
        public void kmodList() {
            kmodAsync("kmodOnList", new KmodJob() {
                @Override public String run() { return kmodStore.scanJson(); }
            });
        }
        
        @JavascriptInterface
        public void kmodStatus() {
            kmodAsync("kmodOnStatus", new KmodJob() {
                @Override public String run() { return kmodStore.statusJson(); }
            });
        }
        
        @JavascriptInterface
        public void kmodToggle(final String id, final boolean enabled) {
            kmodAsync("kmodOnToggled", new KmodJob() {
                @Override public String run() { return kmodStore.setEnabled(id, enabled); }
            });
        }
        
        @JavascriptInterface
        public void kmodInstall() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("*/*");
                    startActivityForResult(intent, FILE_SELECT_KMOD_CODE);
                    Toast.makeText(ModManagerActivity.this, "请选择 .kmod / .zip / .pak / .xip 文件", Toast.LENGTH_SHORT).show();
                }
            });
        }
        
        @JavascriptInterface
        public void kmodDelete(final String id, final boolean withData) {
            kmodAsync("kmodOnDeleted", new KmodJob() {
                @Override public String run() { return kmodStore.delete(id, withData); }
            });
        }
        
        @JavascriptInterface
        public void kmodSettings(final String id) {
            kmodAsync("kmodOnSettings", new KmodJob() {
                @Override public String run() { return kmodStore.settingsJson(id); }
            });
        }
        
        @JavascriptInterface
        public void kmodSaveSettings(final String id, final String valuesJson) {
            kmodAsync("kmodOnSettingsSaved", new KmodJob() {
                @Override public String run() { return kmodStore.saveSettings(id, valuesJson); }
            });
        }
        
        @JavascriptInterface
        public void kmodLog(final int lines) {
            kmodAsync("kmodOnLog", new KmodJob() {
                @Override public String run() { return kmodStore.logText(lines); }
            });
        }
        
        @JavascriptInterface
        public void kmodCrash() {
            kmodAsync("kmodOnCrash", new KmodJob() {
                @Override public String run() { return kmodStore.crashJson(); }
            });
        }
        
        @JavascriptInterface
        public void kmodClearSafe() {
            kmodAsync("kmodOnSafeCleared", new KmodJob() {
                @Override public String run() { return kmodStore.clearSafeMode(); }
            });
        }
        
        @JavascriptInterface
        public void kmodUnquarantine(final String kind, final String name) {
            kmodAsync("kmodOnUnquarantined", new KmodJob() {
                @Override public String run() { return kmodStore.unquarantine(kind, name); }
            });
        }
        
        @JavascriptInterface
        public String kmodInfo() {
            return kmodStore == null ? "{}" : kmodStore.infoJson();
        }
        
        /** 用户点了错误弹窗的叉：这条崩溃记录别再提示了 */
        @JavascriptInterface
        public void kmodAckCrash() {
            kmodAsync("kmodOnCrashAcked", new KmodJob() {
                @Override public String run() { return kmodStore.ackCrash(); }
            });
        }
        
        // ==================== pak（kmod/paks） ====================
        
        @JavascriptInterface
        public void setPakEnabled(final String name, final boolean enabled) {
            kmodAsync("kmodOnPakChanged", new KmodJob() {
                @Override public String run() { return kmodStore.setPakEnabled(name, enabled); }
            });
        }
        
        @JavascriptInterface
        public void setPakOrder(final String orderJson) {
            kmodAsync("kmodOnPakOrdered", new KmodJob() {
                @Override public String run() { return kmodStore.setPakOrder(orderJson); }
            });
        }
        
        @JavascriptInterface
        public void deletePak(final String name) {
            kmodAsync("kmodOnPakDeleted", new KmodJob() {
                @Override public String run() { return kmodStore.deletePak(name); }
            });
        }

        /** 深度校验（P1-2）：逐文件 SHA-1 + 索引哈希；大包要读一遍，所以点了才做 */
        @JavascriptInterface
        public void kmodVerifyPak(final String name) {
            kmodAsync("kmodOnVerify", new KmodJob() {
                @Override public String run() { return kmodStore.verifyPak(name, true); }
            });
        }

        /**
         * 重载（P1-4）。
         *
         * <p>kmod 的 {@code reload_mod} 是**游戏进程里**的 Lua API，启动器在
         * {@code :launcher} 进程，跨进程叫不动。这里不假装能远程点一下，只把
         * 「现在该去哪儿重载」说清楚。
         */
        @JavascriptInterface
        public void kmodReload(final String id) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    boolean running = isGameProcessAlive();
                    JSONObject o = new JSONObject();
                    try {
                        o.put("ok", true);
                        o.put("id", id == null ? "" : id);
                        o.put("running", running);
                        o.put("message", running
                                ? "游戏正在跑：到游戏内 设置 → Mods 点「重载」"
                                : "游戏没在跑：下次进游戏就是新的模组状态");
                        o.put("hint", "kmod.reload_mod 只在游戏进程里有效，启动器调不到；"
                                + "kmod 0.4.1 的 Mods 页本身有逐模组 / 全部重载");
                    } catch (Exception ignored) {
                        // ignore
                    }
                    kmodNotify("kmodOnReload", o.toString());
                }
            });
        }

        // ==================== 发现（P1-5）：kmod-index ====================

        @JavascriptInterface
        public void kmodCatalog(final boolean fresh) {
            kmodExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    String json = Catalog.fetch(20000, fresh);
                    kmodNotify("kmodOnCatalog", json);
                }
            });
        }

        @JavascriptInterface
        public void kmodCatalogInstall(final String id, final String version) {
            kmodExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    String result = catalogInstallInternal(id, version);
                    kmodNotify("kmodOnCatalogInstalled", result);
                }
            });
        }

        // ==================== 端内更新（P0-3） ====================

        @JavascriptInterface
        public void kmodUpdateStatus() {
            kmodExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    notifyUpdateStatus();
                }
            });
        }

        @JavascriptInterface
        public void kmodUpdateCheck() {
            kmodExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    notifyUpdate("updateOnProbe",
                            RardsUpdater.probe(RardsUpdater.OFFICIAL_URL, 20000).toJson());
                }
            });
        }

        @JavascriptInterface
        public void kmodUpdateRun() {
            startUpdateRun();
        }

        @JavascriptInterface
        public void kmodUpdateCancel() {
            RardsUpdater.cancelDownload();
        }

        @JavascriptInterface
        public void kmodUpdateClear() {
            kmodExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    RardsUpdater.clearTemp(ModManagerActivity.this);
                    JSONObject o = RardsUpdater.status(ModManagerActivity.this);
                    try {
                        o.put("busy", updateRunning);
                    } catch (Exception ignored) {
                        // ignore
                    }
                    kmodNotify("updateOnStatus", o.toString());
                }
            });
        }
        
        // ==================== RARDS 自更新（小包） ====================

        @JavascriptInterface
        public void radsCheck(final boolean manual) {
            kmodExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    JSONObject out = radsCheckInternal(20000);
                    try {
                        out.put("manual", manual);
                    } catch (Exception ignored) {
                        // ignore
                    }
                    notifyUpdate("radsOnCheck", out);
                }
            });
        }

        @JavascriptInterface
        public void radsUpdate() {
            startRadsUpdateRun();
        }

        @JavascriptInterface
        public void radsCancel() {
            Catalog.cancel();
            RardsSelfUpdate.cancel();
        }

        /** 会话装不上时，界面上的「用系统安装器装」：把刚打好的包交给系统安装器界面 */
        @JavascriptInterface
        public void openInstallerFallback() {
            final File apk = pendingInstallFile;
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (!openWithSystemInstaller(apk)) {
                        Toast.makeText(ModManagerActivity.this,
                                "没有可安装的包了，重新点一次更新试试", Toast.LENGTH_LONG).show();
                    }
                }
            });
        }

        // ==================== kmod 上游检查（关于 → kmod 加载器） ====================

        @JavascriptInterface
        public void checkSelfUpdate() {
            // kmod 是内嵌的上游库：直接读 GitHub 的 latest release（标题里写着 loader 版本）。
            // 上游出了新版也得等下一版 RARDS 出包，所以界面只负责说一句「上游有了」；
            // RARDS 自己的更新走 radsCheck / radsUpdate（小包，见上面的 RARDS 自更新）。
            kmodExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    JSONObject out = new JSONObject();
                    try {
                        out.put("ok", true);
                        out.put("kmod", KmodStore.KMOD_VERSION);
                        out.put("rards", KmodStore.RARDS_VERSION);

                        SelfUpdate.Release release = SelfUpdate.queryKmod(12000);
                        JSONObject kmod = new JSONObject();
                        kmod.put("ok", release.ok);
                        if (release.ok) {
                            kmod.put("tag", release.tag);
                            kmod.put("title", release.title);
                            kmod.put("url", release.url);
                            kmod.put("published", release.published);
                            kmod.put("latest", release.loader == null ? "" : release.loader);
                            kmod.put("hasNew", release.loader != null
                                    && KmodStore.compareVersion(release.loader,
                                    KmodStore.KMOD_VERSION) > 0);
                            if (release.notes != null) kmod.put("notes", release.notes);
                        } else {
                            kmod.put("error", release.error);
                        }
                        out.put("kmodRelease", kmod);
                    } catch (Throwable t) {
                        try {
                            out.put("ok", false);
                            out.put("error", String.valueOf(t.getMessage() == null ? t : t.getMessage()));
                        } catch (Exception ignored) { }
                    }
                    kmodNotify("selfUpdateResult", out.toString());
                }
            });
        }
        
        private void startGame() {
            try {
                // 包名运行时获取，不再硬编码
                String targetPackage = resolvePackageName();
                if (targetPackage.length() == 0) {
                    Toast.makeText(ModManagerActivity.this, "无法获取包名，启动失败", Toast.LENGTH_LONG).show();
                    return;
                }

                // P0-1：不直接起游戏的 SplashActivity，而是先走主进程里的 BootstrapActivity。
                // 它在游戏进程里把 kmod 装好再起游戏，启动器留在 :launcher 进程看门。
                // 这里**不能 finish()**：启动器 activity 要留在 back stack 里，
                // 游戏崩了系统才有东西可切回来（以前 finish() 掉，所以只能回桌面）。
                gameSessionActive = true;
                gameSessionStartedAt = System.currentTimeMillis();
                Intent intent = new Intent(ModManagerActivity.this, BootstrapActivity.class);
                intent.putExtra(BootstrapActivity.EXTRA_TARGET_PACKAGE, targetPackage);
                intent.putExtra(BootstrapActivity.EXTRA_SESSION, gameSessionStartedAt);
                startActivity(intent);
                startGameWatchdog();
                debugLogInternal("进入游戏（启动器留在 :launcher 进程，游戏进程崩了就切回来）");
            } catch (Exception e) {
                gameSessionActive = false;
                stopGameWatchdog();
                Toast.makeText(ModManagerActivity.this, "启动游戏失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        }
    }
    
}
