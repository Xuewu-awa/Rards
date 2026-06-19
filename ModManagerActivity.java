package com.xuewu.xards;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.util.Base64;
import android.util.Log;
import android.view.View;
import android.view.Window;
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
import java.io.FileFilter;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public class ModManagerActivity extends Activity {
    
    private WebView mainWebView;
    private WebView loadingWebView;
    private FrameLayout container;
    
    private static final int FILE_SELECT_CODE = 100;
    private static final int FILE_SELECT_VIDEO_CODE = 101;
    private static final int FILE_SELECT_AUDIO_CODE = 102;
    private static final int FILE_EXPORT_LOG_CODE = 103;
    
    private static final String GAME_PACKAGE = "com.xuewu.xards";
    private static final String GAME_ACTIVITY = "com.epicgames.unreal.SplashActivity";
    private static final String GAME_PAK_PATH = "/data/data/com.xuewu.xards/files/UnrealGame/kards/Engine/Content/Paks/";
    
    private List<ModInfo> modList = new ArrayList<>();
    
    private static final List<String> BANNED_PATHS = Arrays.asList(
        "Blueprints/Cards/",
        "/Cards/"
    );
    private static final long MIN_PARALLEL_SCAN_SIZE = 16L * 1024 * 1024;
    private static final int MAX_SCAN_THREADS = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors()));
    private static final int SCAN_BUFFER_SIZE = 64 * 1024;
    private static final int MAX_BANNED_PATH_LENGTH = getMaxBannedPathLength();
    private static final int SCAN_OVERLAP_SIZE = Math.max(0, MAX_BANNED_PATH_LENGTH - 1);
    private static final long COPY_PROGRESS_UPDATE_INTERVAL_MS = 120L;
    private static final int MAX_INSTALL_STACK_LINES = 18;
    private static final int MAX_DEBUG_LOG_HISTORY = 400;
    
    private Map<String, Boolean> scanCache = new HashMap<>();
    private final Object debugLogLock = new Object();
    private final List<String> debugLogHistory = new ArrayList<>();
    private String pendingDebugLogExportContent;
    
    private MediaPlayer mediaPlayer;
    private float currentVolume = 0.2f;
    
    private static final String PREF_NAME = "RARDS_Settings";
    private static final String PREF_VIDEO_VOLUME = "video_volume";
    private static final String PREF_VIDEO_PATH = "video_path";
    private static final String PREF_AUDIO_PATH = "audio_path";
    private static final String PREF_THEME_PRESET = "theme_preset";
    private static final String PREF_KONGXIANG_HISTORY = "kongxiang_history";
    private SharedPreferences sharedPreferences;
    
    private String currentVideoPath = "file:///android_asset/video.mp4";
    private String currentAudioPath = null;
    private String currentThemePreset = "mint";
    
    private boolean webViewLoaded = false;
    private Intent pendingIntent = null;
    private boolean isProcessing = false;
    
    private ExecutorService copyExecutor = Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors());

    private static int getMaxBannedPathLength() {
        int maxLength = 0;
        for (String path : BANNED_PATHS) {
            maxLength = Math.max(maxLength, path.length());
        }
        return maxLength;
    }
    
    // ==================== 缓存相关 ====================
    
    private static class SimpleCrypto {
        private static final byte[] KEY = {(byte)0x5A, (byte)0x3F, (byte)0x2C, (byte)0x7E, (byte)0x1B, (byte)0x4D, (byte)0x6A, (byte)0x8F};
        
        public static String encrypt(String data) {
            try {
                byte[] bytes = data.getBytes("UTF-8");
                for (int i = 0; i < bytes.length; i++) {
                    bytes[i] = (byte)(bytes[i] ^ KEY[i % KEY.length]);
                }
                return Base64.encodeToString(bytes, Base64.NO_WRAP);
            } catch (Exception e) {
                return data;
            }
        }
        
        public static String decrypt(String encrypted) {
            try {
                byte[] bytes = Base64.decode(encrypted, Base64.NO_WRAP);
                for (int i = 0; i < bytes.length; i++) {
                    bytes[i] = (byte)(bytes[i] ^ KEY[i % KEY.length]);
                }
                return new String(bytes, "UTF-8");
            } catch (Exception e) {
                return encrypted;
            }
        }
    }
    
    private static class ModCache {
        String md5;
        boolean isCheat;
        long lastScan;
    }
    
    private static final String CACHE_FILE_NAME = "mod_scan_cache.dat";
    private Map<String, ModCache> scanResultCache = new HashMap<>();
    
    private void loadModCache() {
        try {
            File cacheFile = new File(getFilesDir(), CACHE_FILE_NAME);
            if (!cacheFile.exists()) {
                Log.d("ModManager", "缓存文件不存在");
                return;
            }
            
            FileInputStream fis = new FileInputStream(cacheFile);
            byte[] data = new byte[(int) cacheFile.length()];
            fis.read(data);
            fis.close();
            
            String json = SimpleCrypto.decrypt(new String(data, "UTF-8"));
            JSONObject obj = new JSONObject(json);
            JSONArray arr = obj.getJSONArray("caches");
            
            scanResultCache.clear();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.getJSONObject(i);
                ModCache cache = new ModCache();
                cache.md5 = item.getString("md5");
                cache.isCheat = item.getBoolean("isCheat");
                cache.lastScan = item.getLong("lastScan");
                scanResultCache.put(cache.md5, cache);
            }
            
            Log.d("ModManager", "加载缓存成功: " + scanResultCache.size() + " 条");
        } catch (Exception e) {
            Log.e("ModManager", "加载缓存失败", e);
        }
    }
    
    private void saveModCache() {
        try {
            JSONObject obj = new JSONObject();
            JSONArray arr = new JSONArray();
            for (Map.Entry<String, ModCache> entry : scanResultCache.entrySet()) {
                ModCache cache = entry.getValue();
                JSONObject item = new JSONObject();
                item.put("md5", cache.md5);
                item.put("isCheat", cache.isCheat);
                item.put("lastScan", cache.lastScan);
                arr.put(item);
            }
            obj.put("caches", arr);
            
            String json = obj.toString();
            String encrypted = SimpleCrypto.encrypt(json);
            
            FileOutputStream fos = openFileOutput(CACHE_FILE_NAME, MODE_PRIVATE);
            fos.write(encrypted.getBytes("UTF-8"));
            fos.close();
            
            Log.d("ModManager", "保存缓存成功: " + scanResultCache.size() + " 条");
        } catch (Exception e) {
            Log.e("ModManager", "保存缓存失败", e);
        }
    }
    
    private String calculateFileMd5(File file) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            FileInputStream fis = new FileInputStream(file);
            byte[] buffer = new byte[8192];
            int length;
            while ((length = fis.read(buffer)) != -1) {
                md.update(buffer, 0, length);
            }
            fis.close();
            byte[] digest = md.digest();
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }
    
    // ==================== 优先级相关 ====================
    
    /**
     * 从文件名解析优先级
     * _n_P.pak → 100 * n + 100 (例如 _1_P = 200, _2_P = 300)
     * _P.pak → 100
     * 无后缀 → 0
     */
    private int parsePriorityFromName(String fileName) {
        String cleanName = fileName.replace(".disabled", "");
        
        // 匹配 _数字_P.pak 格式
        Pattern pattern = Pattern.compile("_(\\d+)_P\\.pak$");
        Matcher matcher = pattern.matcher(cleanName);
        if (matcher.find()) {
            int n = Integer.parseInt(matcher.group(1));
            return 100 * n + 100;
        }
        
        // 匹配 _P.pak 格式
        if (cleanName.endsWith("_P.pak")) {
            return 100;
        }
        
        return 0;
    }
    
    /**
     * 提取基础名（去掉优先级后缀）
     * mod_2_P.pak → mod.pak
     * mod_P.pak → mod.pak
     * mod.pak → mod.pak
     */
    private String extractBaseName(String fileName) {
        String clean = fileName.replace(".disabled", "");
        String base = clean.replaceAll("_\\d+_P\\.pak$", ".pak");
        base = base.replace("_P.pak", ".pak");
        return base;
    }
    
    /**
     * 根据优先级生成文件名
     * priority = 100 → _P.pak
     * priority = 200 → _1_P.pak
     * priority = 300 → _2_P.pak
     * priority = 0 → .pak
     */
    private String generatePriorityFileName(String baseName, int priority, boolean enabled) {
        String nameWithoutExt = baseName.replace(".pak", "");
        
        String newName;
        if (priority == 100) {
            newName = nameWithoutExt + "_P.pak";
        } else if (priority > 100) {
            int n = (priority - 100) / 100;
            newName = nameWithoutExt + "_" + n + "_P.pak";
        } else {
            newName = nameWithoutExt + ".pak";
        }
        
        return enabled ? newName : newName + ".disabled";
    }
    
    // ==================== 生命周期 ====================
    
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        
        sharedPreferences = getSharedPreferences(PREF_NAME, MODE_PRIVATE);
        
        getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.BLACK));
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE);
        
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
        
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_FULLSCREEN);
        
        currentVolume = sharedPreferences.getFloat(PREF_VIDEO_VOLUME, 0.2f);
        currentVideoPath = sharedPreferences.getString(PREF_VIDEO_PATH, "file:///android_asset/video.mp4");
        currentAudioPath = sharedPreferences.getString(PREF_AUDIO_PATH, null);
        currentThemePreset = sharedPreferences.getString(PREF_THEME_PRESET, "mint");
        
        loadModCache();
        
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
        
        initMediaPlayer();
        
        if (currentAudioPath != null) {
            playBackgroundMusic(currentAudioPath);
        }
        
        handleReceivedIntent(getIntent());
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
            }
        });
    }

    private String getFileSize(File file) {
        if (file == null || !file.exists()) return "0MB";
        long mb = file.length() / (1024 * 1024);
        return mb + "MB";
    }
    
    private void refreshModList() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    File modDir = new File(GAME_PAK_PATH);
                    modList.clear();

                    if (modDir.exists()) {
                        File[] files = modDir.listFiles();
                        if (files != null) {
                            for (File file : files) {
                                String fileName = file.getName();
                                if (fileName.endsWith(".pak") || fileName.endsWith(".pak.disabled")) {
                                    String displayName = extractBaseName(fileName);
                                    String size = getFileSize(file);
                                    boolean enabled = !fileName.endsWith(".disabled");
                                    int priority = parsePriorityFromName(fileName);
                                    modList.add(new ModInfo(displayName, size, enabled, priority));
                                }
                            }
                        }
                    }

                    Collections.sort(modList, new Comparator<ModInfo>() {
                        @Override
                        public int compare(ModInfo a, ModInfo b) {
                            return Integer.compare(b.priority, a.priority);
                        }
                    });

                    sendModListToJs();
                } catch (Exception e) {
                    Log.e("ModManager", "刷新模组列表失败", e);
                }
            }
        });
    }

    private void sendModListToJs() {
        try {
            JSONArray jsonArray = new JSONArray();
            for (ModInfo mod : modList) {
                JSONObject obj = new JSONObject();
                obj.put("name", mod.name);
                obj.put("size", mod.size);
                obj.put("enabled", mod.enabled);
                obj.put("priority", mod.priority);
                jsonArray.put(obj);
            }
            runJavascript(mainWebView, "showModList(" + jsonArray.toString() + ")");
        } catch (Exception e) {
            Log.e("ModManager", "发送模组列表失败", e);
        }
    }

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
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (loadingWebView != null) {
                    runJavascript(loadingWebView, jsCode);
                }
            }
        });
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

        synchronized (debugLogLock) {
            if (debugLogHistory.isEmpty()) {
                builder.append("(暂无日志)\n");
            } else {
                for (String line : debugLogHistory) {
                    builder.append(line).append('\n');
                }
            }
        }

        return builder.toString();
    }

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

    private void showCheatBlockedMessage(String fileName, String message) {
        sendToMainWebView("showCheatBlocked(" + toJsString(fileName) + ", " + toJsString(message) + ")");
    }
    
    private void handlePendingIntent() {
        if (pendingIntent != null && webViewLoaded && !isProcessing) {
            handleReceivedIntent(pendingIntent);
            pendingIntent = null;
        }
    }
    
    private void handleReceivedIntent(Intent intent) {
        if (intent == null || isProcessing) return;
        
        String action = intent.getAction();
        if (Intent.ACTION_VIEW.equals(action)) {
            final Uri uri = intent.getData();
            if (uri != null) {
                final String fileName = getFileNameFromUri(uri);
                if (fileName != null) {
                    final String lowerName = fileName.toLowerCase();
                    if (lowerName.endsWith(".pak") || lowerName.endsWith(".xip")) {
                        if (!webViewLoaded) {
                            pendingIntent = intent;
                            return;
                        }
                        processFileInBackground(uri, fileName);
                    }
                }
            }
        }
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
        if (!isProcessing) {
            handleReceivedIntent(intent);
        } else {
            pendingIntent = intent;
        }
    }
    
    // ==================== 多线程复制 ====================
    
    private void copyFileParallel(File source, File dest, int threadCount, final ProgressCallback callback) throws Exception {
        long fileSize = source.length();
        long chunkSize = fileSize / threadCount;
        
        dest.getParentFile().mkdirs();
        
        RandomAccessFile destFile = new RandomAccessFile(dest, "rw");
        destFile.setLength(fileSize);
        destFile.close();
        
        final CountDownLatch latch = new CountDownLatch(threadCount);
        final List<Exception> errors = Collections.synchronizedList(new ArrayList<Exception>());
        final CopyProgressState progressState = new CopyProgressState();
        
        for (int i = 0; i < threadCount; i++) {
            final long start = i * chunkSize;
            final long end = (i == threadCount - 1) ? fileSize : (i + 1) * chunkSize;
            
            copyExecutor.submit(new Runnable() {
                @Override
                public void run() {
                    try {
                        copyChunk(source, dest, start, end, fileSize, callback, progressState);
                    } catch (Exception e) {
                        errors.add(e);
                    } finally {
                        latch.countDown();
                    }
                }
            });
        }
        
        latch.await();
        
        if (!errors.isEmpty()) {
            throw errors.get(0);
        }

        if (callback != null) {
            callback.onProgress(100);
        }
    }
    
    private void copyChunk(File source, File dest, long start, long end, long fileSize, ProgressCallback callback, CopyProgressState progressState) throws IOException {
        RandomAccessFile srcFile = new RandomAccessFile(source, "r");
        RandomAccessFile destFile = new RandomAccessFile(dest, "rw");
        
        srcFile.seek(start);
        destFile.seek(start);
        
        byte[] buffer = new byte[64 * 1024];
        long remaining = end - start;
        
        while (remaining > 0) {
            int readSize = (int) Math.min(buffer.length, remaining);
            int bytesRead = srcFile.read(buffer, 0, readSize);
            if (bytesRead == -1) break;
            destFile.write(buffer, 0, bytesRead);
            remaining -= bytesRead;
            reportCopyProgress(bytesRead, fileSize, callback, progressState);
        }
        
        srcFile.close();
        destFile.close();
    }

    private void copyFileSync(File source, File dest, ProgressCallback callback) throws IOException {
        FileInputStream inputStream = null;
        FileOutputStream outputStream = null;
        try {
            inputStream = new FileInputStream(source);
            outputStream = new FileOutputStream(dest);
            byte[] buffer = new byte[64 * 1024];
            int length;
            long fileSize = Math.max(1L, source.length());
            CopyProgressState progressState = new CopyProgressState();
            while ((length = inputStream.read(buffer)) > 0) {
                outputStream.write(buffer, 0, length);
                reportCopyProgress(length, fileSize, callback, progressState);
            }
            if (callback != null) {
                callback.onProgress(100);
            }
        } finally {
            if (inputStream != null) inputStream.close();
            if (outputStream != null) outputStream.close();
        }
    }

    private void reportCopyProgress(long delta, long fileSize, ProgressCallback callback, CopyProgressState progressState) {
        if (callback == null || progressState == null || delta <= 0 || fileSize <= 0) {
            return;
        }

        long copied = progressState.copiedBytes.addAndGet(delta);
        final int percent = (int) Math.min(100, (copied * 100) / fileSize);
        final long now = System.currentTimeMillis();

        synchronized (progressState) {
            if (percent <= progressState.lastPercent) {
                return;
            }

            if (percent < 100
                    && percent - progressState.lastPercent < 2
                    && now - progressState.lastUpdateTime < COPY_PROGRESS_UPDATE_INTERVAL_MS) {
                return;
            }

            progressState.lastPercent = percent;
            progressState.lastUpdateTime = now;
        }

        callback.onProgress(percent);
    }
    
    interface ProgressCallback {
        void onProgress(int percent);
    }

    private static class CopyProgressState {
        final AtomicLong copiedBytes = new AtomicLong(0);
        int lastPercent = -1;
        long lastUpdateTime = 0L;
    }

    private static class InstallException extends Exception {
        InstallException(String message) {
            super(message);
        }

        InstallException(String message, Throwable cause) {
            super(message, cause);
        }
    }
    
    // ==================== 模组检测（带缓存） ====================
    
    private boolean isSuspiciousPak(File file) {
        if (file == null || !file.exists()) return false;
        
        String md5 = calculateFileMd5(file);
        if (md5 != null && scanResultCache.containsKey(md5)) {
            ModCache cache = scanResultCache.get(md5);
            Log.d("ModManager", "缓存命中: " + file.getName() + " -> isCheat=" + cache.isCheat);
            return cache.isCheat;
        }
        
        Log.d("ModManager", "缓存未命中，扫描文件: " + file.getName());
        boolean result = scanFileForCheat(file);
        
        if (md5 != null) {
            ModCache cache = new ModCache();
            cache.md5 = md5;
            cache.isCheat = result;
            cache.lastScan = System.currentTimeMillis();
            scanResultCache.put(md5, cache);
            saveModCache();
        }
        
        return result;
    }
    
    private boolean scanFileForCheat(File file) {
        String cacheKey = file.getName() + "_" + file.lastModified();
        if (scanCache.containsKey(cacheKey)) {
            return scanCache.get(cacheKey);
        }
        
        try {
            long fileSize = file.length();
            boolean result;
            
            if (fileSize > 200 * 1024 * 1024) {
                boolean foundInHead = scanFileRegion(file, 0, 50 * 1024 * 1024);
                if (foundInHead) {
                    result = true;
                } else {
                    result = scanFileRegion(file, fileSize - 50 * 1024 * 1024, 50 * 1024 * 1024);
                }
            } else {
                result = scanFileRegion(file, 0, fileSize);
            }
            
            scanCache.put(cacheKey, result);
            return result;
        } catch (Exception e) {
            return false;
        }
    }
    
    private boolean scanFileRegion(File file, long offset, long length) {
        if (file == null || !file.exists() || length <= 0) {
            return false;
        }

        long safeOffset = Math.max(0, offset);
        long fileSize = file.length();
        if (safeOffset >= fileSize) {
            return false;
        }

        long safeLength = Math.min(length, fileSize - safeOffset);
        int threadCount = getScanThreadCount(safeLength);
        if (threadCount <= 1) {
            return scanFileChunk(file, safeOffset, safeLength, null);
        }

        return scanFileRegionParallel(file, safeOffset, safeLength, threadCount);
    }

    private int getScanThreadCount(long length) {
        if (length < MIN_PARALLEL_SCAN_SIZE || MAX_SCAN_THREADS <= 1) {
            return 1;
        }

        return (int) Math.max(1, Math.min(MAX_SCAN_THREADS, length / MIN_PARALLEL_SCAN_SIZE));
    }

    private boolean scanFileRegionParallel(final File file, final long offset, final long length, int threadCount) {
        final CountDownLatch latch = new CountDownLatch(threadCount);
        final AtomicBoolean found = new AtomicBoolean(false);
        final List<Exception> errors = Collections.synchronizedList(new ArrayList<Exception>());
        final long chunkSize = length / threadCount;

        for (int i = 0; i < threadCount; i++) {
            final long chunkStart = offset + i * chunkSize;
            final long chunkEnd = (i == threadCount - 1) ? (offset + length) : (offset + (i + 1) * chunkSize);
            final long scanStart = Math.max(offset, chunkStart - SCAN_OVERLAP_SIZE);
            final long scanEnd = Math.min(offset + length, chunkEnd + SCAN_OVERLAP_SIZE);

            copyExecutor.submit(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (!found.get() && scanFileChunk(file, scanStart, scanEnd - scanStart, found)) {
                            found.set(true);
                        }
                    } catch (Exception e) {
                        errors.add(e);
                    } finally {
                        latch.countDown();
                    }
                }
            });
        }

        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }

        if (!errors.isEmpty()) {
            return false;
        }

        return found.get();
    }

    private boolean scanFileChunk(File file, long offset, long length, AtomicBoolean stopFlag) {
        RandomAccessFile raf = null;
        try {
            byte[] buffer = new byte[SCAN_BUFFER_SIZE];
            long bytesToRead = length;
            StringBuilder current = new StringBuilder(MAX_BANNED_PATH_LENGTH);

            raf = new RandomAccessFile(file, "r");
            raf.seek(offset);

            while (bytesToRead > 0) {
                if (stopFlag != null && stopFlag.get()) {
                    return false;
                }

                int readSize = (int) Math.min(buffer.length, bytesToRead);
                int bytesRead = raf.read(buffer, 0, readSize);
                if (bytesRead == -1) break;

                for (int i = 0; i < bytesRead; i++) {
                    int unsignedB = buffer[i] & 0xFF;
                    if (unsignedB >= 32 && unsignedB <= 126) {
                        current.append((char) unsignedB);
                        if (current.length() > MAX_BANNED_PATH_LENGTH) {
                            current.delete(0, current.length() - MAX_BANNED_PATH_LENGTH);
                        }
                        if (containsBannedPath(current)) {
                            if (stopFlag != null) {
                                stopFlag.set(true);
                            }
                            return true;
                        }
                    } else {
                        current.setLength(0);
                    }
                }
                bytesToRead -= bytesRead;
            }

            return false;
        } catch (Exception e) {
            return false;
        } finally {
            try {
                if (raf != null) raf.close();
            } catch (Exception e) { }
        }
    }

    private boolean containsBannedPath(StringBuilder current) {
        for (String path : BANNED_PATHS) {
            if (current.length() >= path.length() && current.indexOf(path) >= 0) {
                return true;
            }
        }
        return false;
    }

    private void appendInstallLog(StringBuilder installLog, String message) {
        if (installLog == null || message == null || message.length() == 0) {
            return;
        }

        if (installLog.length() > 0) {
            installLog.append('\n');
        }
        installLog.append(message);
        Log.d("ModInstall", message);
    }

    private String buildInstallErrorLog(StringBuilder installLog, Throwable error) {
        StringBuilder builder = new StringBuilder();
        builder.append("安装失败");

        String errorMessage = error != null ? error.getMessage() : null;
        if (errorMessage != null && errorMessage.trim().length() > 0) {
            builder.append("：").append(errorMessage.trim());
        }

        if (installLog != null && installLog.length() > 0) {
            builder.append("\n\n安装日志：\n").append(installLog);
        }

        if (error != null) {
            builder.append("\n\n异常堆栈：\n").append(getTrimmedStackTrace(error));
        }

        return builder.toString();
    }

    private String getTrimmedStackTrace(Throwable error) {
        String stackTrace = Log.getStackTraceString(error);
        if (stackTrace == null || stackTrace.trim().length() == 0) {
            return error.getClass().getName();
        }

        String[] lines = stackTrace.trim().split("\\n");
        if (lines.length <= MAX_INSTALL_STACK_LINES) {
            return stackTrace.trim();
        }

        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < MAX_INSTALL_STACK_LINES; i++) {
            if (i > 0) {
                builder.append('\n');
            }
            builder.append(lines[i]);
        }
        builder.append("\n...(省略 ").append(lines.length - MAX_INSTALL_STACK_LINES).append(" 行)");
        return builder.toString();
    }
    
    // ==================== 文件处理 ====================
    
    private void processFileInBackground(final Uri uri, final String originalFileName) {
        if (isProcessing) {
            showToast("正在处理其他文件，请稍后");
            return;
        }
        
        isProcessing = true;
        showLoadingScreen();
        
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean success = false;
                StringBuilder installLog = new StringBuilder();
                
                try {
                    appendInstallLog(installLog, "开始处理文件: " + originalFileName);
                    appendInstallLog(installLog, "文件来源: " + uri);
                    sendToLoadingWebView("onStart('处理中')");
                    
                    String fileName = originalFileName;
                    File tempFile = null;
                    
                    appendInstallLog(installLog, "阶段 1/4：读取文件");
                    sendToLoadingWebView("onProgress(10, '读取文件')");
                    
                    String uriString = uri.toString();
                    if ("content".equals(uri.getScheme()) || uriString.contains("fileprovider")) {
                        String cleanFileName = getCleanFileName(uri);
                        if (cleanFileName != null && !cleanFileName.equals(fileName)) {
                            appendInstallLog(installLog, "识别到真实文件名: " + cleanFileName);
                            fileName = cleanFileName;
                        }
                        
                        InputStream inputStream = getContentResolver().openInputStream(uri);
                        if (inputStream == null) {
                            throw new InstallException("无法读取所选文件流");
                        }

                        tempFile = new File(getCacheDir(), fileName);
                        File tempDest = new File(getCacheDir(), fileName + ".tmp");
                        if (tempDest.exists() && !tempDest.delete()) {
                            throw new InstallException("无法清理旧的临时文件: " + tempDest.getAbsolutePath());
                        }
                        if (tempFile.exists() && !tempFile.delete()) {
                            throw new InstallException("无法清理旧的缓存文件: " + tempFile.getAbsolutePath());
                        }
                        appendInstallLog(installLog, "复制到缓存: " + tempDest.getAbsolutePath());

                        FileOutputStream outputStream = new FileOutputStream(tempDest);
                        try {
                            byte[] buffer = new byte[8192];
                            int length;
                            long total = 0;
                            long size = inputStream.available();
                            while ((length = inputStream.read(buffer)) > 0) {
                                outputStream.write(buffer, 0, length);
                                total += length;
                                if (size > 0) {
                                    int percent = 10 + (int)(total * 20 / size);
                                    sendToLoadingWebView("onProgress(" + percent + ", '复制文件')");
                                }
                            }
                        } finally {
                            try {
                                outputStream.close();
                            } finally {
                                inputStream.close();
                            }
                        }

                        if (!tempDest.renameTo(tempFile)) {
                            throw new InstallException("缓存文件落盘失败: " + tempDest.getAbsolutePath());
                        }

                        appendInstallLog(installLog, "缓存文件就绪: " + tempFile.getAbsolutePath());
                    } else if ("file".equals(uri.getScheme())) {
                        tempFile = new File(uri.getPath());
                        appendInstallLog(installLog, "直接读取本地文件: " + tempFile.getAbsolutePath());
                    } else {
                        throw new InstallException("不支持的文件来源: " + uri.getScheme());
                    }

                    if (tempFile == null || !tempFile.exists()) {
                        throw new InstallException("待安装文件不存在或读取失败");
                    }
                    
                    appendInstallLog(installLog, "阶段 2/4：检测模组");
                    sendToLoadingWebView("onProgress(30, '检测模组')");
                    
                    if (isSuspiciousPak(tempFile)) {
                        appendInstallLog(installLog, "检测结果: 命中禁止路径，已阻止安装");
                        showCheatBlockedMessage(fileName, "该模组包含卡牌逻辑修改，已阻止安装");
                        if (tempFile.getPath().contains(getCacheDir().getPath()) && !tempFile.delete()) {
                            appendInstallLog(installLog, "警告: 阻止安装后缓存文件删除失败: " + tempFile.getAbsolutePath());
                        }
                        sendToDebugLog(buildInstallErrorLog(installLog, new InstallException("安装被阻止")));
                        sendLoadingError("安装被阻止");
                        return;
                    }

                    appendInstallLog(installLog, "阶段 3/4：安装模组");
                    sendToLoadingWebView("onProgress(40, '安装模组')");

                    if (fileName.toLowerCase().endsWith(".pak")) {
                        appendInstallLog(installLog, "安装类型: PAK");
                        handlePakFile(tempFile, fileName, installLog);
                        success = true;
                    } else if (fileName.toLowerCase().endsWith(".xip")) {
                        appendInstallLog(installLog, "安装类型: XIP");
                        handleXipPackage(tempFile, fileName, installLog);
                        success = true;
                    } else {
                        throw new InstallException("仅支持安装 PAK 或 XIP 文件: " + fileName);
                    }

                    if (success) {
                        appendInstallLog(installLog, "阶段 4/4：刷新模组列表");
                        refreshModList();
                        appendInstallLog(installLog, "安装完成");
                        sendToLoadingWebView("onProgress(100, '完成')");
                        sendToLoadingWebView("onComplete()");
                    } else {
                        sendToDebugLog(buildInstallErrorLog(installLog, new InstallException("安装失败")));
                        sendLoadingError("安装失败");
                    }
                    
                } catch (Exception e) {
                    appendInstallLog(installLog, "异常中断: " + e.getClass().getSimpleName() + (e.getMessage() != null ? " - " + e.getMessage() : ""));
                    Log.e("ModManager", "后台处理失败", e);
                    sendToDebugLog(buildInstallErrorLog(installLog, e));
                    sendLoadingError("安装失败");
                } finally {
                    isProcessing = false;
                }
            }
        }).start();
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
    
    private void handlePakFile(File pakFile, String fileName, StringBuilder installLog) throws Exception {
        if (pakFile == null) {
            throw new InstallException("PAK 文件为空: " + fileName);
        }

        if (!pakFile.exists()) {
            throw new InstallException("PAK 文件不存在: " + pakFile.getAbsolutePath());
        }

        File destFile = new File(GAME_PAK_PATH, fileName);
        File parent = destFile.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw new InstallException("无法创建目标目录: " + parent.getAbsolutePath());
        }

        appendInstallLog(installLog, "复制 PAK 到游戏目录: " + destFile.getAbsolutePath());

        try {
            ProgressCallback progressCallback = createStageProgressCallback(40, 90, "安装模组");
            if (pakFile.length() > 50 * 1024 * 1024) {
                appendInstallLog(installLog, "使用并行复制，大文件大小: " + pakFile.length());
                copyFileParallel(pakFile, destFile, 4, progressCallback);
            } else {
                appendInstallLog(installLog, "使用普通复制，文件大小: " + pakFile.length());
                copyFileSync(pakFile, destFile, progressCallback);
            }
        } catch (Exception e) {
            throw new InstallException("复制 PAK 失败: " + fileName, e);
        }

        appendInstallLog(installLog, "PAK 安装完成: " + destFile.getName());

        if (pakFile.getPath().contains(getCacheDir().getPath()) && !pakFile.delete()) {
            appendInstallLog(installLog, "警告: 缓存 PAK 删除失败: " + pakFile.getAbsolutePath());
        }
    }
    
    private void handleXipPackage(File xipFile, String packageName, StringBuilder installLog) throws Exception {
        final File tempDir = new File(getCacheDir(), "xip_temp_" + System.currentTimeMillis());
        
        try {
            if (xipFile == null) {
                throw new InstallException("整合包文件为空: " + packageName);
            }

            if (!xipFile.exists()) {
                throw new InstallException("整合包不存在: " + xipFile.getAbsolutePath());
            }

            if (!tempDir.exists() && !tempDir.mkdirs() && !tempDir.exists()) {
                throw new InstallException("无法创建整合包解压目录: " + tempDir.getAbsolutePath());
            }
            appendInstallLog(installLog, "创建整合包临时目录: " + tempDir.getAbsolutePath());
            
            sendToLoadingWebView("onProgress(45, '解压整合包')");
            appendInstallLog(installLog, "开始解压整合包: " + packageName);
            
            List<File> extractedFiles;
            try {
                extractedFiles = extractXipFileSync(xipFile, tempDir);
            } catch (IOException e) {
                throw new InstallException("解压整合包失败: " + packageName, e);
            }
            appendInstallLog(installLog, "整合包解压完成，提取文件数: " + extractedFiles.size());
            
            final List<File> pakFiles = new ArrayList<>();
            for (File file : extractedFiles) {
                if (file.getName().toLowerCase().endsWith(".pak")) {
                    pakFiles.add(file);
                }
            }
            
            if (pakFiles.isEmpty()) {
                throw new InstallException("整合包中没有找到 PAK 文件");
            }
            appendInstallLog(installLog, "整合包内 PAK 数量: " + pakFiles.size());
            
            for (File pakFile : pakFiles) {
                if (isSuspiciousPak(pakFile)) {
                    appendInstallLog(installLog, "检测结果: 整合包内存在作弊模组: " + pakFile.getName());
                    showCheatBlockedMessage(packageName, "整合包包含作弊模组，已阻止安装");
                    throw new InstallException("整合包包含作弊模组，已阻止安装");
                }
            }
            
            int total = pakFiles.size();
            for (int i = 0; i < total; i++) {
                File pakFile = pakFiles.get(i);
                int startPercent = 50 + (int)(i * 45.0f / total);
                int endPercent = 50 + (int)((i + 1) * 45.0f / total);
                sendToLoadingWebView("onProgress(" + startPercent + ", '安装 " + (i + 1) + "/" + total + "')");
                appendInstallLog(installLog, "开始安装整合包内 PAK(" + (i + 1) + "/" + total + "): " + pakFile.getName());
                
                File destFile = new File(GAME_PAK_PATH, pakFile.getName());
                File parent = destFile.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.exists()) {
                    throw new InstallException("无法创建目标目录: " + parent.getAbsolutePath());
                }
                ProgressCallback progressCallback = createStageProgressCallback(startPercent, endPercent, "安装 " + (i + 1) + "/" + total);
                
                try {
                    if (pakFile.length() > 50 * 1024 * 1024) {
                        appendInstallLog(installLog, "使用并行复制: " + pakFile.length());
                        copyFileParallel(pakFile, destFile, 4, progressCallback);
                    } else {
                        appendInstallLog(installLog, "使用普通复制: " + pakFile.length());
                        copyFileSync(pakFile, destFile, progressCallback);
                    }
                } catch (Exception e) {
                    throw new InstallException("整合包内 PAK 安装失败: " + pakFile.getName(), e);
                }
                appendInstallLog(installLog, "安装完成: " + pakFile.getName());
            }
            
            if (xipFile.getPath().contains(getCacheDir().getPath()) && !xipFile.delete()) {
                appendInstallLog(installLog, "警告: 缓存整合包删除失败: " + xipFile.getAbsolutePath());
            }
            appendInstallLog(installLog, "整合包安装完成: " + packageName);
            
        } finally {
            cleanupTempDir(tempDir);
        }
    }
    
    private ProgressCallback createStageProgressCallback(final int startPercent, final int endPercent, final String message) {
        return new ProgressCallback() {
            @Override
            public void onProgress(int percent) {
                int safePercent = Math.max(0, Math.min(100, percent));
                int adjustedPercent = startPercent + (int) (((long) (endPercent - startPercent) * safePercent) / 100);
                sendToLoadingWebView("onProgress(" + adjustedPercent + ", '" + message + "')");
            }
        };
    }
    
    private List<File> extractXipFileSync(File xipFile, File destDir) throws IOException {
        List<File> extractedFiles = new ArrayList<>();
        ZipInputStream zis = null;
        
        try {
            zis = new ZipInputStream(new FileInputStream(xipFile));
            byte[] buffer = new byte[8192];
            ZipEntry entry;
            
            while ((entry = zis.getNextEntry()) != null) {
                String entryName = entry.getName();
                File outFile = new File(destDir, entryName);
                
                if (!outFile.getCanonicalPath().startsWith(destDir.getCanonicalPath())) {
                    continue;
                }
                
                if (entry.isDirectory()) {
                    outFile.mkdirs();
                } else {
                    outFile.getParentFile().mkdirs();
                    FileOutputStream fos = new FileOutputStream(outFile);
                    try {
                        int len;
                        while ((len = zis.read(buffer)) > 0) {
                            fos.write(buffer, 0, len);
                        }
                    } finally {
                        fos.close();
                    }
                    extractedFiles.add(outFile);
                }
                zis.closeEntry();
            }
        } finally {
            if (zis != null) zis.close();
        }
        
        return extractedFiles;
    }
    
    // ==================== 辅助方法 ====================
    
    private String getCleanFileName(Uri uri) {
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
        
        if (fileName != null && fileName.startsWith("imported_")) {
            int firstUnderscore = fileName.indexOf("_");
            if (firstUnderscore != -1 && firstUnderscore + 1 < fileName.length()) {
                String cleanName = fileName.substring(firstUnderscore + 1);
                int secondUnderscore = cleanName.indexOf("_");
                if (secondUnderscore > 0 && cleanName.substring(0, secondUnderscore).matches("\\d+")) {
                    fileName = cleanName.substring(secondUnderscore + 1);
                } else {
                    fileName = cleanName;
                }
            }
        }
        
        return fileName;
    }
    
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
    
    private List<String> scanAllPaks() {
        List<String> cheats = new ArrayList<>();
        File pakDir = new File(GAME_PAK_PATH);
        if (!pakDir.exists()) return cheats;
        
        File[] files = pakDir.listFiles(new FileFilter() {
            @Override
            public boolean accept(File file) {
                String name = file.getName();
                return name.endsWith(".pak") || name.endsWith(".pak.disabled");
            }
        });
        
        if (files != null) {
            for (File file : files) {
                if (isSuspiciousPak(file)) {
                    cheats.add(file.getName());
                }
            }
        }
        return cheats;
    }
    
    private void deleteCheatFiles(List<String> cheatNames) {
        for (String name : cheatNames) {
            File file1 = new File(GAME_PAK_PATH, name);
            File file2 = new File(GAME_PAK_PATH, name.replace(".disabled", ""));
            if (file1.exists()) file1.delete();
            if (file2.exists()) file2.delete();
        }
    }
    
    // ==================== 媒体相关 ====================
    
    private void initMediaPlayer() {
        mediaPlayer = new MediaPlayer();
        mediaPlayer.setAudioStreamType(AudioManager.STREAM_MUSIC);
        mediaPlayer.setVolume(currentVolume, currentVolume);
    }
    
    private void playBackgroundMusic(String filePath) {
        try {
            if (mediaPlayer != null) {
                mediaPlayer.reset();
                mediaPlayer.setDataSource(filePath);
                mediaPlayer.prepare();
                mediaPlayer.setLooping(true);
                mediaPlayer.start();
            }
        } catch (Exception e) {
            Log.e("ModManager", "播放背景音乐失败", e);
        }
    }
    
    private void copyVideoFile(final Uri uri) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String fileName = getFileNameFromUri(uri);
                    if (fileName == null) fileName = "custom_video.mp4";
                    
                    final File videoFile = new File(getCacheDir(), fileName);
                    InputStream inputStream = null;
                    FileOutputStream outputStream = null;
                    
                    try {
                        inputStream = getContentResolver().openInputStream(uri);
                        outputStream = new FileOutputStream(videoFile);
                        byte[] buffer = new byte[8192];
                        int length;
                        while ((length = inputStream.read(buffer)) > 0) {
                            outputStream.write(buffer, 0, length);
                        }
                    } finally {
                        if (inputStream != null) inputStream.close();
                        if (outputStream != null) outputStream.close();
                    }
                    
                    currentVideoPath = "file://" + videoFile.getAbsolutePath();
                    sharedPreferences.edit().putString(PREF_VIDEO_PATH, currentVideoPath).apply();
                    
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            String jsCode = "javascript:document.getElementById('bg-video').src = '" + currentVideoPath + "'; document.getElementById('bg-video').play();";
                            mainWebView.loadUrl(jsCode);
                            Toast.makeText(ModManagerActivity.this, "视频导入成功", Toast.LENGTH_SHORT).show();
                        }
                    });
                } catch (Exception e) {
                    Log.e("ModManager", "视频导入失败", e);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            Toast.makeText(ModManagerActivity.this, "视频导入失败: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                        }
                    });
                }
            }
        }).start();
    }
    
    private void copyAudioFile(final Uri uri) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    String fileName = getFileNameFromUri(uri);
                    if (fileName == null) fileName = "background_music.mp3";
                    
                    final File audioFile = new File(getCacheDir(), fileName);
                    InputStream inputStream = null;
                    FileOutputStream outputStream = null;
                    
                    try {
                        inputStream = getContentResolver().openInputStream(uri);
                        outputStream = new FileOutputStream(audioFile);
                        byte[] buffer = new byte[8192];
                        int length;
                        while ((length = inputStream.read(buffer)) > 0) {
                            outputStream.write(buffer, 0, length);
                        }
                    } finally {
                        if (inputStream != null) inputStream.close();
                        if (outputStream != null) outputStream.close();
                    }
                    
                    currentAudioPath = audioFile.getAbsolutePath();
                    sharedPreferences.edit().putString(PREF_AUDIO_PATH, currentAudioPath).apply();
                    
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            playBackgroundMusic(currentAudioPath);
                        }
                    });
                } catch (Exception e) {
                    Log.e("ModManager", "音频导入失败", e);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            Toast.makeText(ModManagerActivity.this, "音频导入失败: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                        }
                    });
                }
            }
        }).start();
    }
    
    private void cleanupTempDir(File tempDir) {
        if (tempDir != null && tempDir.exists()) {
            deleteRecursive(tempDir);
        }
    }
    
    private void deleteRecursive(File file) {
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursive(child);
                }
            }
        }
        file.delete();
    }
    
    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_FULLSCREEN);
        }
    }
    
    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (mediaPlayer != null) {
            mediaPlayer.release();
            mediaPlayer = null;
        }
        copyExecutor.shutdown();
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
        
        if (resultCode == RESULT_OK && data != null) {
            Uri uri = data.getData();
            if (uri != null) {
                switch (requestCode) {
                    case FILE_SELECT_CODE:
                        handleSelectedFile(uri);
                        break;
                    case FILE_SELECT_VIDEO_CODE:
                        copyVideoFile(uri);
                        break;
                    case FILE_SELECT_AUDIO_CODE:
                        copyAudioFile(uri);
                        break;
                }
            }
        }
    }
    
    private void handleSelectedFile(Uri uri) {
        String fileName = getFileNameFromUri(uri);
        if (fileName != null) {
            processFileInBackground(uri, fileName);
        }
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
            ModManagerActivity.this.refreshModList();
        }
        
        @JavascriptInterface
        public void saveModOrder(final String orderJson) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        JSONArray order = new JSONArray(orderJson);
                        File modDir = new File(GAME_PAK_PATH);
                        if (!modDir.exists()) return;
                        
                        // 获取所有启用的模组文件（按基础名映射）
                        final Map<String, File> enabledMods = new HashMap<String, File>();
                        File[] files = modDir.listFiles();
                        if (files != null) {
                            for (File f : files) {
                                String name = f.getName();
                                if (name.endsWith(".pak") && !name.contains(".disabled")) {
                                    String baseName = extractBaseName(name);
                                    enabledMods.put(baseName, f);
                                }
                            }
                        }
                        
                        // 逐个重命名
                        for (int i = 0; i < order.length(); i++) {
                            String baseName = order.getString(i);
                            File currentFile = enabledMods.get(baseName);
                            if (currentFile == null) continue;
                            
                            // 优先级：越靠前数字越大
                            int priority = (order.length() - i) * 100;
                            String newName = generatePriorityFileName(baseName, priority, true);
                            File targetFile = new File(GAME_PAK_PATH, newName);
                            
                            // 如果目标已存在且不是当前文件，先删除
                            if (targetFile.exists() && !targetFile.equals(currentFile)) {
                                targetFile.delete();
                            }
                            
                            // 如果路径不同才重命名
                            if (!currentFile.equals(targetFile)) {
                                boolean success = currentFile.renameTo(targetFile);
                                if (!success) {
                                    Log.e("ModManager", "重命名失败: " + currentFile.getName() + " → " + targetFile.getName());
                                }
                            }
                        }
                        
                        refreshModList();
                        
                    } catch (Exception e) {
                        Log.e("ModManager", "保存顺序失败", e);
                    }
                }
            });
        }
        
        @JavascriptInterface
        public void installMod() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("*/*");
                    startActivityForResult(intent, FILE_SELECT_CODE);
                    Toast.makeText(ModManagerActivity.this, "请选择 PAK 或 XIP 文件", Toast.LENGTH_SHORT).show();
                }
            });
        }
        
        @JavascriptInterface
        public void deleteMod(final String modName) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        String baseName = modName.replace(".pak", "");
                        File modFile1 = new File(GAME_PAK_PATH, baseName + ".pak");
                        File modFile2 = new File(GAME_PAK_PATH, baseName + "_P.pak");
                        File modFile3 = new File(GAME_PAK_PATH, baseName + "_P.pak.disabled");
                        File modFile4 = new File(GAME_PAK_PATH, baseName + ".pak.disabled");
                        
                        boolean deleted = false;
                        if (modFile1.exists()) deleted = modFile1.delete();
                        if (!deleted && modFile2.exists()) deleted = modFile2.delete();
                        if (!deleted && modFile3.exists()) deleted = modFile3.delete();
                        if (!deleted && modFile4.exists()) deleted = modFile4.delete();
                        
                        // 也尝试匹配 _数字_P 格式
                        File[] files = new File(GAME_PAK_PATH).listFiles();
                        if (files != null && !deleted) {
                            Pattern pattern = Pattern.compile(Pattern.quote(baseName) + "_\\d+_P\\.pak.*");
                            for (File f : files) {
                                if (pattern.matcher(f.getName()).matches()) {
                                    deleted = f.delete();
                                    break;
                                }
                            }
                        }
                        
                        if (deleted) {
                            Toast.makeText(ModManagerActivity.this, "删除成功: " + modName, Toast.LENGTH_SHORT).show();
                            refreshModList();
                        } else {
                            Toast.makeText(ModManagerActivity.this, "删除失败: " + modName, Toast.LENGTH_SHORT).show();
                        }
                    } catch (Exception e) {
                        e.printStackTrace();
                        Toast.makeText(ModManagerActivity.this, "删除出错: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                    }
                }
            });
        }
        
        @JavascriptInterface
        public void toggleMod(final String modName, final boolean enable) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        File modDir = new File(GAME_PAK_PATH);
                        if (!modDir.exists()) return;
                        
                        String baseName = modName.replace(".pak", "");
                        File currentFile = null;
                        String currentFileName = null;
                        
                        File[] files = modDir.listFiles();
                        if (files != null) {
                            for (File file : files) {
                                String name = file.getName();
                                String nameWithoutDisabled = name.replace(".disabled", "");
                                String base = extractBaseName(nameWithoutDisabled);
                                if (base.equals(modName)) {
                                    currentFile = file;
                                    currentFileName = name;
                                    break;
                                }
                            }
                        }
                        
                        if (currentFile == null) {
                            Toast.makeText(ModManagerActivity.this, "文件不存在: " + modName, Toast.LENGTH_SHORT).show();
                            return;
                        }
                        
                        if (enable) {
                            // 启用：去掉 .disabled 后缀
                            if (currentFileName.endsWith(".disabled")) {
                                String targetName = currentFileName.substring(0, currentFileName.length() - 9);
                                File targetFile = new File(GAME_PAK_PATH, targetName);
                                
                                // 启用前检测作弊
                                if (isSuspiciousPak(targetFile)) {
                                    mainWebView.loadUrl("javascript:showCheatBlocked('" + modName + "', '该模组包含卡牌逻辑修改，无法启用')");
                                    return;
                                }
                                
                                if (currentFile.renameTo(targetFile)) {
                                    refreshModList();
                                } else {
                                    Toast.makeText(ModManagerActivity.this, "启用失败: " + modName, Toast.LENGTH_SHORT).show();
                                }
                            }
                        } else {
                            // 禁用：加 .disabled 后缀，保留优先级部分
                            if (!currentFileName.endsWith(".disabled")) {
                                File targetFile = new File(GAME_PAK_PATH, currentFileName + ".disabled");
                                if (currentFile.renameTo(targetFile)) {
                                    refreshModList();
                                } else {
                                    Toast.makeText(ModManagerActivity.this, "禁用失败: " + modName, Toast.LENGTH_SHORT).show();
                                }
                            }
                        }
                        
                    } catch (Exception e) {
                        e.printStackTrace();
                        Toast.makeText(ModManagerActivity.this, "操作出错: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                    }
                }
            });
        }
        
        @JavascriptInterface
        public void launchGame() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        List<String> cheats = scanAllPaks();
                        if (!cheats.isEmpty()) {
                            JSONArray jsonArray = new JSONArray(cheats);
                            mainWebView.loadUrl("javascript:showLaunchBlocked(" + jsonArray.toString() + ")");
                            return;
                        }
                        startGame();
                    } catch (Exception e) {
                        Log.e("AntiCheat", "启动游戏时崩溃", e);
                        Toast.makeText(ModManagerActivity.this, "错误: " + e.getMessage(), Toast.LENGTH_LONG).show();
                    }
                }
            });
        }
        
        @JavascriptInterface
        public void deleteCheats(final String cheatListJson) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        JSONArray jsonArray = new JSONArray(cheatListJson);
                        final List<String> cheats = new ArrayList<String>();
                        for (int i = 0; i < jsonArray.length(); i++) {
                            cheats.add(jsonArray.getString(i));
                        }
                        deleteCheatFiles(cheats);
                        Toast.makeText(ModManagerActivity.this, "已删除" + cheats.size() + "个外挂模组", Toast.LENGTH_SHORT).show();
                        refreshModList();
                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                }
            });
        }
        
        @JavascriptInterface
        public void importVideo() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("video/mp4");
                    startActivityForResult(intent, FILE_SELECT_VIDEO_CODE);
                    Toast.makeText(ModManagerActivity.this, "请选择视频文件", Toast.LENGTH_SHORT).show();
                }
            });
        }
        
        @JavascriptInterface
        public void importAudio() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    intent.addCategory(Intent.CATEGORY_OPENABLE);
                    intent.setType("audio/mpeg");
                    startActivityForResult(intent, FILE_SELECT_AUDIO_CODE);
                    Toast.makeText(ModManagerActivity.this, "请选择音频文件", Toast.LENGTH_SHORT).show();
                }
            });
        }
        
        @JavascriptInterface
        public void setVideoVolume(final float volume) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    currentVolume = volume;
                    sharedPreferences.edit().putFloat(PREF_VIDEO_VOLUME, volume).apply();
                    mainWebView.loadUrl("javascript:document.getElementById('bg-video').volume = " + volume);
                    if (mediaPlayer != null) mediaPlayer.setVolume(volume, volume);
                }
            });
        }

        @JavascriptInterface
        public void setThemePreset(final String themePreset) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    String safeTheme = themePreset;
                    if (safeTheme == null || safeTheme.trim().isEmpty()) {
                        safeTheme = "mint";
                    }
                    currentThemePreset = safeTheme;
                    sharedPreferences.edit().putString(PREF_THEME_PRESET, safeTheme).apply();
                }
            });
        }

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
        
        @JavascriptInterface
        public void getSavedSettings() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        JSONObject settings = new JSONObject();
                        settings.put("volume", currentVolume);
                        settings.put("videoPath", currentVideoPath);
                        settings.put("audioPath", currentAudioPath != null ? currentAudioPath : "");
                        settings.put("themePreset", currentThemePreset != null ? currentThemePreset : "mint");
                        mainWebView.loadUrl("javascript:loadSavedSettings(" + settings.toString() + ")");
                    } catch (Exception e) {
                        e.printStackTrace();
                    }
                }
            });
        }
        
        private void startGame() {
            try {
                Intent intent = new Intent();
                intent.setClassName(GAME_PACKAGE, GAME_ACTIVITY);
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
                finish();
            } catch (Exception e) {
                Toast.makeText(ModManagerActivity.this, "启动游戏失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        }
    }
    
    private static class ModInfo {
        String name;
        String size;
        boolean enabled;
        int priority;
        ModInfo(String name, String size, boolean enabled, int priority) {
            this.name = name;
            this.size = size;
            this.enabled = enabled;
            this.priority = priority;
        }
    }
}
