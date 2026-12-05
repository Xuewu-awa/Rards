package com.xuewu.xards;

import com.android.apksig.ApkVerifier;

import java.io.File;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * RARDS 自更新：从 GitHub release 下「小包」，换掉已装包里的我们自己的文件，重签，交给系统安装。
 *
 * <p>为什么不直接下新版 APK：RARDS 的 APK = 官方 KARDS 1.2 GB + 我们的启动器。改个界面
 * 就要用户下 1.2 GB 不现实。我们自己的东西（dex / manager.html / changelog / kmod so /
 * 清单 / arsc / 图标）一共几 MB，从**已经装在手机上的那个包**里换掉再重签，就是新安装包：
 *
 * <pre>
 *   release(payload.json + payload.zip) → 校验 sha256 → 已装 APK 换条目 → testkey 重签 → PackageInstaller
 * </pre>
 *
 * <p>几个前提，每一条都对应一个失败场景：
 * <ul>
 *   <li><b>底包要一致</b>：小包只换我们自己的文件，游戏数据（pak / libUnreal.so）一个字节都不动，
 *       所以必须是同一个官方包注入出来的（{@code base} 对不上就拒绝，让用户下完整包）；</li>
 *   <li><b>签名要一致</b>：还是 testkey（{@link RardsKeys}），否则覆盖安装必然失败；</li>
 *   <li><b>空间</b>：新包要另写一份（≈1.2 GB），峰值 2 倍包体；</li>
 *   <li><b>回滚</b>：失败只删临时文件，已装的包不动。</li>
 * </ul>
 *
 * <p>这个类不碰 Android API，也不用 org.json（桌面上没有），JSON 走
 * {@link Catalog.Json}。所以它能在电脑上直接端到端跑，见
 * {@code tools/javatest/PayloadTest.java}。
 */
final class RardsSelfUpdate {

    static final String TAG = "RARDS.SelfUpdate";

    /** 小包格式版本；以后改格式就加一，老版本会拒绝而不是乱换文件 */
    static final int FORMAT = 1;
    static final String PAYLOAD_JSON = "payload.json";

    private static final int MAX_ENTRIES = 4096;
    private static final int MAX_INFO_BYTES = 4 * 1024 * 1024;

    private static final Pattern SIGNATURE_ENTRY =
            Pattern.compile("^META-INF/[^/]+\\.(SF|RSA|DSA|EC|MF)$", Pattern.CASE_INSENSITIVE);

    interface Progress {
        void onProgress(int percent, String phase, String detail);
    }

    /** 取消标记：置位后 {@link #apply} 在下一个条目停下来（跨线程可见） */
    private static volatile boolean cancelRequested = false;

    /** 让正在跑的 {@link #apply} 停手（没在跑时调用无副作用） */
    static void cancel() {
        cancelRequested = true;
    }

    private RardsSelfUpdate() {
    }

    // ==================== payload.json ====================

    /** release 里那份 payload.json（外层多一个 {@code zip} 段） */
    static final class Info {
        boolean ok;
        int format;
        String version = "";
        /** 做小包时的官方底包版本（1.61.27596）；空 = 老工具没写，不校验 */
        String base = "";
        String packageName = "";
        String zipName = "";
        /** 小包在 release 里的下载地址（从资产列表里查出来） */
        String zipUrl = "";
        long zipSize;
        String zipSha256 = "";
        int fileCount;
        /** 所有替换文件解压后的总字节数 */
        long bytes;
        String error;

        /** 给界面用（Activity 再包成 JSONObject） */
        Map<String, Object> toMap() {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.valueOf(ok));
            out.put("format", Integer.valueOf(format));
            out.put("version", version == null ? "" : version);
            out.put("base", base == null ? "" : base);
            out.put("zipName", zipName == null ? "" : zipName);
            out.put("zipUrl", zipUrl == null ? "" : zipUrl);
            out.put("zipSize", Long.valueOf(zipSize));
            out.put("zipSha256", zipSha256 == null ? "" : zipSha256);
            out.put("fileCount", Integer.valueOf(fileCount));
            out.put("bytes", Long.valueOf(bytes));
            if (error != null) {
                out.put("error", error);
            }
            return out;
        }
    }

    /**
     * 从 release 里找 {@code payload.json}，读出小包信息。
     *
     * <p>没发 release / 这个 release 没带小包（比如 0.6.0 之前的）时 {@code ok=false}，
     * 界面退回「打开下载页」。
     */
    static Info resolve(SelfUpdate.Release release, int timeoutMs) {
        Info info = new Info();
        if (release == null || !release.ok) {
            info.error = release == null ? "没有 release 信息" : release.error;
            return info;
        }
        SelfUpdate.Asset payloadAsset = release.asset(PAYLOAD_JSON);
        if (payloadAsset == null || payloadAsset.url == null || payloadAsset.url.isEmpty()) {
            info.error = "这个 release 没带 " + PAYLOAD_JSON + "（旧版本，只能在下载页换整包）";
            return info;
        }
        try {
            info = parse(SelfUpdate.fetchText(payloadAsset.url, timeoutMs), true);
            if (!info.ok) {
                return info;
            }
            if (info.zipName.isEmpty()) {
                info.ok = false;
                info.error = "payload.json 里没有 zip 段";
                return info;
            }
            SelfUpdate.Asset zip = release.asset(info.zipName);
            if (zip == null || zip.url == null || zip.url.isEmpty()) {
                info.ok = false;
                info.error = "release 里找不到小包 " + info.zipName;
                return info;
            }
            info.zipUrl = zip.url;
            if (info.zipSize <= 0) {
                info.zipSize = zip.size;
            }
            return info;
        } catch (Throwable t) {
            info = new Info();
            info.error = message(t);
            return info;
        }
    }

    /**
     * 解析 payload.json。
     *
     * @param outer true = release 里那份（要求 {@code zip} 段）；false = 小包内嵌那份（不该有 zip 段）
     */
    static Info parse(String text, boolean outer) {
        Info info = new Info();
        try {
            String body = text == null ? "" : text.trim();
            if (body.isEmpty()) {
                info.error = "payload.json 是空的";
                return info;
            }
            if (body.length() > MAX_INFO_BYTES) {
                info.error = "payload.json 太大（" + body.length() + " 字节）";
                return info;
            }
            Map<String, Object> json = Catalog.Json.object(Catalog.Json.parse(body));
            if (json == null) {
                info.error = "payload.json 不是 JSON 对象";
                return info;
            }
            info.format = (int) num(json.get("format"), 0L);
            info.version = str(json.get("version"));
            info.base = str(json.get("base"));
            info.packageName = str(json.get("package"));
            info.bytes = num(json.get("bytes"), 0L);
            List<Object> files = Catalog.Json.array(json.get("files"));
            if (files != null) {
                info.fileCount = files.size();
            }
            if (outer) {
                Map<String, Object> zip = Catalog.Json.object(json.get("zip"));
                if (zip != null) {
                    info.zipName = str(zip.get("name"));
                    info.zipSize = num(zip.get("size"), 0L);
                    info.zipSha256 = normalizeSha(str(zip.get("sha256")));
                }
            }
            if (info.format != FORMAT) {
                info.error = "小包格式是 " + info.format + "，这一版只会 " + FORMAT + "（请用完整包）";
                return info;
            }
            if (info.version.isEmpty()) {
                info.error = "payload.json 里没有版本号";
                return info;
            }
            if (info.fileCount == 0) {
                // 允许「只删不加」，但那种情况也得有 deletes
                List<Object> deletes = Catalog.Json.array(json.get("deletes"));
                if (deletes == null || deletes.isEmpty()) {
                    info.error = "payload.json 里没有要换的文件";
                    return info;
                }
            }
            if (info.fileCount > MAX_ENTRIES) {
                info.error = "小包里的文件太多（" + info.fileCount + " 个）";
                return info;
            }
            if (info.packageName.isEmpty()) {
                info.packageName = RardsInjector.OUR_PACKAGE;
            }
            if (outer && info.zipSha256.isEmpty()) {
                info.error = "payload.json 里没有小包的 sha256";
                return info;
            }
            info.ok = true;
            return info;
        } catch (Throwable t) {
            info.ok = false;
            info.error = "payload.json 读不了：" + message(t);
            return info;
        }
    }

    // ==================== 换文件 + 重签 ====================

    static final class Result {
        boolean ok;
        File apk;
        long size;
        int replaced;
        int added;
        int deleted;
        int entries;
        String version = "";
        String error;
    }

    /**
     * 用已装的包做底，换掉小包里的文件，重签出一个新安装包。
     *
     * @param installedApk 当前已装的 APK（{@code ApplicationInfo.sourceDir}）
     * @param payloadZip   下好的小包（sha256 已经在下载时验过）
     * @param outApk       输出（旁边会有一个 {@code .unsigned} 临时文件）
     */
    static Result apply(File installedApk, File payloadZip, File outApk, SigningKey key,
                        Progress progress) {
        Result result = new Result();
        File unsigned = new File(outApk.getParentFile(), outApk.getName() + ".unsigned");
        ZipIo base = null;
        ZipIo payload = null;
        cancelRequested = false;
        try {
            step(progress, "打开小包");
            payload = new ZipIo(payloadZip);
            ZipIo.Entry infoEntry = payload.find(PAYLOAD_JSON);
            if (infoEntry == null) {
                throw new IOException("小包里没有 " + PAYLOAD_JSON);
            }
            String infoText = new String(payload.read(infoEntry), "UTF-8");
            Info info = parse(infoText, false);
            if (!info.ok) {
                throw new IOException(info.error);
            }
            result.version = info.version;
            if (info.packageName != null && !info.packageName.isEmpty()
                    && !RardsInjector.OUR_PACKAGE.equals(info.packageName)) {
                throw new IOException("小包是给 " + info.packageName + " 的，不是 RARDS");
            }

            step(progress, "校验小包里的 " + info.fileCount + " 个文件");
            Map<String, Object> json = Catalog.Json.object(Catalog.Json.parse(infoText));
            Map<String, byte[]> replacements = new LinkedHashMap<String, byte[]>();
            List<Object> files = Catalog.Json.array(json.get("files"));
            long total = 0L;
            for (int i = 0; files != null && i < files.size(); i++) {
                Map<String, Object> f = Catalog.Json.object(files.get(i));
                if (f == null) {
                    continue;
                }
                String name = str(f.get("name"));
                if (!safeEntryName(name)) {
                    throw new IOException("小包里的路径不合法：" + name);
                }
                ZipIo.Entry entry = payload.find(name);
                if (entry == null) {
                    throw new IOException("小包里少了 " + name + "（payload.json 里有）");
                }
                byte[] data = payload.read(entry);
                long expectSize = num(f.get("size"), -1L);
                if (expectSize >= 0 && data.length != expectSize) {
                    throw new IOException(name + " 大小不对（" + data.length + " / " + expectSize + "）");
                }
                String expectSha = normalizeSha(str(f.get("sha256")));
                if (expectSha.isEmpty() || !expectSha.equals(sha256(data))) {
                    throw new IOException(name + " 的 sha256 对不上");
                }
                replacements.put(name, data);
                total += data.length;
            }
            Set<String> deletes = new LinkedHashSet<String>();
            List<Object> deleteList = Catalog.Json.array(json.get("deletes"));
            for (int i = 0; deleteList != null && i < deleteList.size(); i++) {
                String name = str(deleteList.get(i));
                if (safeEntryName(name) && !"AndroidManifest.xml".equals(name)) {
                    deletes.add(name);
                }
            }

            step(progress, "打开已装的包");
            base = new ZipIo(installedApk);
            ZipIo.Entry manifestEntry = base.find("AndroidManifest.xml");
            if (manifestEntry == null) {
                throw new IOException("已装的包里没有 AndroidManifest.xml");
            }
            byte[] baseManifest = base.read(manifestEntry);
            String basePackage = AxmlEdit.manifestPackage(baseManifest);
            if (!RardsInjector.OUR_PACKAGE.equals(basePackage)) {
                throw new IOException("已装的包是 " + basePackage + "，不是 RARDS —— 不敢换文件");
            }
            String baseVersion = AxmlEdit.manifestVersionName(baseManifest);
            if (info.base != null && !info.base.isEmpty() && baseVersion != null
                    && !info.base.equals(baseVersion)) {
                throw new IOException("小包是给官方 " + info.base + " 底包的，你现在是 " + baseVersion
                        + "：请改用完整包");
            }

            step(progress, "换文件（" + replacements.size() + " 个，其余原样搬）");
            try (ZipIo.Writer writer = new ZipIo.Writer(unsigned)) {
                long done = 0L;
                long bytesTotal = Math.max(1L, installedApk.length());
                int lastPercent = -1;
                for (ZipIo.Entry entry : base.entries) {
                    if (cancelRequested) {
                        throw new IOException("已取消（新包没写完，原来的安装没动）");
                    }
                    if (SIGNATURE_ENTRY.matcher(entry.name).matches()) {
                        continue;                       // 旧签名一律丢掉，等会儿重签
                    }
                    byte[] data = replacements.get(entry.name);
                    if (data != null) {
                        writer.addAs(entry, data);
                        result.replaced++;
                        continue;
                    }
                    if (deletes.contains(entry.name)) {
                        result.deleted++;
                        continue;
                    }
                    writer.copy(base, entry);
                    done += entry.csize;
                    int percent = (int) Math.min(99L, done * 100 / bytesTotal);
                    if (progress != null && percent != lastPercent) {
                        lastPercent = percent;
                        progress.onProgress(percent, "换文件", fmt(done) + " / " + fmt(bytesTotal));
                    }
                }
                for (Map.Entry<String, byte[]> extra : replacements.entrySet()) {
                    if (!base.has(extra.getKey())) {
                        // .so 必须 STORE + 4096 对齐（extractNativeLibs=false 的硬要求）
                        writer.add(extra.getKey(), extra.getValue(),
                                !extra.getKey().endsWith(".so"));
                        result.added++;
                    }
                }
            }

            if (cancelRequested) {
                throw new IOException("已取消（还没开始签名）");
            }
            step(progress, "签名（v2 + v3，testkey）");
            RardsInjector.signApk(unsigned, outApk, key);

            step(progress, "验证");
            ApkVerifier.Result verified = new ApkVerifier.Builder(outApk).build().verify();
            if (!verified.isVerified()) {
                throw new IOException("签出来的包没通过验证：" + verified.getErrors());
            }
            try (ZipIo check = new ZipIo(outApk)) {
                ZipIo.Entry manifest = check.find("AndroidManifest.xml");
                if (manifest == null) {
                    throw new IOException("新包里没有清单");
                }
                String packageName = AxmlEdit.manifestPackage(check.read(manifest));
                if (!RardsInjector.OUR_PACKAGE.equals(packageName)) {
                    throw new IOException("新包的包名变成了 " + packageName);
                }
                result.entries = check.entries.size();
            }

            result.ok = true;
            result.apk = outApk;
            result.size = outApk.length();
            if (progress != null) {
                progress.onProgress(100, "打好了",
                        outApk.getName() + "（" + fmt(result.size) + "，" + result.replaced
                                + " 个文件换新）");
            }
            return result;
        } catch (Throwable t) {
            result.ok = false;
            result.error = message(t);
            return result;
        } finally {
            closeQuietly(payload);
            closeQuietly(base);
            if (unsigned.exists() && !unsigned.delete()) {
                unsigned.deleteOnExit();
            }
        }
    }

    // ==================== 小工具 ====================

    /** 只允许 APK 里该有的相对路径：不许 ..、不许绝对路径、不许反斜杠 */
    static boolean safeEntryName(String name) {
        if (name == null || name.isEmpty() || name.length() > 512) {
            return false;
        }
        if (name.startsWith("/") || name.startsWith("\\") || name.indexOf('\\') >= 0) {
            return false;
        }
        String[] parts = name.split("/");
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                return false;
            }
        }
        return true;
    }

    static String sha256(byte[] data) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] out = digest.digest(data);
            StringBuilder sb = new StringBuilder(out.length * 2);
            for (byte b : out) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    static String normalizeSha(String value) {
        if (value == null) {
            return "";
        }
        String v = value.trim().toLowerCase();
        if (v.length() != 64) {
            return "";
        }
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
            if (!hex) {
                return "";
            }
        }
        return v;
    }

    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static long num(Object value, long fallback) {
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        if (value == null) {
            return fallback;
        }
        try {
            return Long.parseLong(String.valueOf(value).trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private static void step(Progress progress, String text) {
        if (progress != null) {
            progress.onProgress(-1, "小包", text);
        }
    }

    private static String fmt(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1048576) {
            return String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0);
        }
        if (bytes < 1073741824L) {
            return String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576.0);
        }
        return String.format(java.util.Locale.US, "%.2f GB", bytes / 1073741824.0);
    }

    private static String message(Throwable t) {
        return t == null ? "未知错误" : (t.getMessage() == null ? t.toString() : t.getMessage());
    }

    private static void closeQuietly(ZipIo zip) {
        if (zip != null) {
            try {
                zip.close();
            } catch (Exception ignored) {
                // ignore
            }
        }
    }
}
