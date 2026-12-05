package com.xuewu.xards;

import android.content.Context;
import android.os.StatFs;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.zip.Inflater;

/**
 * 端内更新：探测官方新包 → 下载 → 校验 → 注入 → 交给系统安装。
 *
 * <p>为什么值得做：官方出新包时，原来只能在电脑上跑
 * {@code tools/inject.py → tools/make-apk.ps1} 重新出包。手机上
 * 「下载 1.2 GB + 注入 + 重签 + 安装」全做完，才算真的不用电脑。
 *
 * <p>几个硬条件（都是踩过的坑）：
 * <ul>
 *   <li><b>空间</b>：官方包 + 注入产物的 unsigned / signed 会同时存在，
 *       峰值约 3 倍包体（1.2 GB 包要 ≈3 GB 空闲）；</li>
 *   <li><b>签名</b>：必须还是 testkey，否则覆盖安装一定失败（{@link SigningKey}）；</li>
 *   <li><b>断点</b>：1.2 GB 下载必须能续，`Range` + `.part` 文件；</li>
 *   <li><b>回滚</b>：注入失败就删临时文件，原安装不动；</li>
 *   <li><b>官方站不认 HEAD</b>：一律 GET + Range（EdgeOne 会对 HEAD 回 567）。</li>
 * </ul>
 */
final class RardsUpdater {

    static final String TAG = "RARDS.Update";
    /** 官方 APK 的下载地址（出包时由 tools/inject.py 写进 OfficialPackage） */
    static final String OFFICIAL_URL = OfficialPackage.URL;
    /** 峰值需要的空间 = 官方包 + unsigned + signed，留一点余量 */
    static final long SPACE_FACTOR = 3;
    static final long MIN_FREE_BYTES = 256L * 1024 * 1024;

    private static final String UA = "RARDS/" + KmodStore.RARDS_VERSION;

    interface Progress {
        void onProgress(int percent, String phase, String detail);
    }

    private RardsUpdater() {
    }

    // ==================== 目录 / 状态 ====================

    /** 下载和注入的临时目录：Android/media/<包名>/update/ */
    static File dir(Context ctx) {
        File media = new KmodStore(ctx).mediaRoot();
        return new File(media, "update");
    }

    static File officialFile(Context ctx) {
        return new File(dir(ctx), "official.apk");
    }

    static File partFile(Context ctx) {
        return new File(dir(ctx), "official.apk.part");
    }

    static File signedFile(Context ctx, String versionName) {
        String safe = versionName == null ? "new" : versionName.replaceAll("[^0-9A-Za-z._-]", "_");
        return new File(dir(ctx), "RARDS-" + safe + ".apk");
    }

    static long freeBytes(Context ctx) {
        try {
            StatFs fs = new StatFs(dir(ctx).getAbsolutePath());
            return fs.getAvailableBytes();
        } catch (Throwable t) {
            try {
                StatFs fs = new StatFs(new KmodStore(ctx).mediaRoot().getAbsolutePath());
                return fs.getAvailableBytes();
            } catch (Throwable ignored) {
                return -1L;
            }
        }
    }

    /** 界面用：这一版有没有带签名钥匙、还有多少空间、临时目录里有什么 */
    static JSONObject status(Context ctx) {
        JSONObject out = new JSONObject();
        try {
            File d = dir(ctx);
            out.put("ok", true);
            out.put("dir", d.getAbsolutePath());
            out.put("free", freeBytes(ctx));
            out.put("officialUrl", OFFICIAL_URL);
            out.put("localVersion", OfficialPackage.VERSION_NAME);
            out.put("localCode", OfficialPackage.VERSION_CODE);
            out.put("hasKey", RardsKeys.available(ctx));
            out.put("cert", RardsKeys.installedCertSha256(ctx));
            JSONObject files = new JSONObject();
            files.put("part", partFile(ctx).exists() ? partFile(ctx).length() : 0);
            files.put("official", officialFile(ctx).exists() ? officialFile(ctx).length() : 0);
            long signed = 0L;
            long tempBytes = 0L;
            int tempCount = 0;
            File[] kids = d.listFiles();
            if (kids != null) {
                for (File f : kids) {
                    if (!f.isFile()) {
                        continue;
                    }
                    String name = f.getName();
                    if (name.startsWith("RARDS-") && name.endsWith(".apk")) {
                        signed = Math.max(signed, f.length());
                    }
                    if (isTempName(name)) {
                        tempBytes += f.length();
                        tempCount++;
                    }
                }
            }
            files.put("signed", signed);
            out.put("files", files);
            // 界面上「临时文件」那一行：点一下就能清（含自更新留下的 1.2 GB）
            out.put("tempBytes", tempBytes);
            out.put("tempCount", tempCount);
            long need = OfficialPackage.SIZE > 0
                    ? OfficialPackage.SIZE * SPACE_FACTOR : 3L * 1024 * 1024 * 1024;
            out.put("need", Math.max(need, MIN_FREE_BYTES));
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(t.getMessage() == null ? t : t.getMessage()));
            } catch (Exception ignored) {
                // ignore
            }
        }
        return out;
    }

    /**
     * 启动时清理 update/：
     *
     * <p>规则三条，从狠到松：
     * <ol>
     *   <li><b>已经装上的版本</b>：{@code RARDS-self-x.y.z.apk} / {@code payload-x.y.z.zip}
     *       里的版本 ≤ 当前 {@link KmodStore#RARDS_VERSION}，说明那一版已经装上了，
     *       这两个文件就是纯垃圾（一个 1.2 GB），**当场删**；</li>
     *   <li>已经出好的包 / 小包（{@code RARDS-*} / {@code payload-*}）：留 1 小时
     *       （给「刚打完包、系统安装器还在装」留时间）；</li>
     *   <li>断点续传用的 {@code .part} / {@code .unsigned}：留 6 小时。</li>
     * </ol>
     */
    static void cleanup(Context ctx) {
        File d = dir(ctx);
        File[] kids = d.listFiles();
        if (kids == null) {
            return;
        }
        long now = System.currentTimeMillis();
        long resumeCutoff = now - 6L * 60 * 60 * 1000;
        long productCutoff = now - 60L * 60 * 1000;
        for (File f : kids) {
            if (!f.isFile()) {
                continue;
            }
            String name = f.getName();
            if (!isTempName(name)) {
                continue;
            }
            if (isSelfUpdateArtifact(name)) {
                String version = versionInName(name);
                if (version != null
                        && KmodStore.compareVersion(KmodStore.RARDS_VERSION, version) >= 0) {
                    // 这一版已经装上了，产物 / 小包不用留
                    Log.i(TAG, "已装到 " + KmodStore.RARDS_VERSION + "，删掉 " + name);
                    f.delete();
                    continue;
                }
            }
            long cutoff = isProduct(name) ? productCutoff : resumeCutoff;
            if (f.lastModified() < cutoff) {
                f.delete();
            }
        }
    }

    /** 自更新的两个文件：打好的新包 / 下载的小包 */
    private static boolean isSelfUpdateArtifact(String name) {
        return name.startsWith("RARDS-self-") || name.startsWith("payload-");
    }

    /** 从文件名里认 x.y.z（认不出返回 null） */
    private static String versionInName(String name) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("([0-9]+\\.[0-9]+\\.[0-9]+)").matcher(name == null ? "" : name);
        return m.find() ? m.group(1) : null;
    }

    /** 用户点了「取消下载 / 清掉临时文件」 */
    static void clearTemp(Context ctx) {
        File d = dir(ctx);
        File[] kids = d.listFiles();
        if (kids == null) {
            return;
        }
        for (File f : kids) {
            if (isTempName(f.getName())) {
                f.delete();
            }
        }
    }

    /**
     * 只清「自更新的产物」：打好的新包（{@code RARDS-self-*.apk}）和下载的小包
     * （{@code payload-*.zip}）。
     *
     * <p>装成功那一刻调用；新一次更新开始前也调用一次（上一次留下的 1.2 GB 白占地方）。
     * 不动 {@code .part}（另一个下载还在续传）和游戏整包的注入产物。
     */
    static void clearSelfUpdate(Context ctx) {
        File d = dir(ctx);
        File[] kids = d.listFiles();
        if (kids == null) {
            return;
        }
        for (File f : kids) {
            String name = f.getName();
            if (f.isFile() && (name.startsWith("RARDS-self-") || name.startsWith("payload-"))) {
                if (!f.delete()) {
                    Log.w(TAG, "删不掉 " + f.getAbsolutePath());
                }
            }
        }
    }

    /** 这一堆里哪些是「已经出好的包 / 小包」（可以早点删），哪些是断点（留久一点） */
    private static boolean isProduct(String name) {
        return name.startsWith("RARDS-") || name.startsWith("payload-");
    }

    /** update/ 里哪些文件算临时（官方包、断点、注入产物、自更新小包与自更新产物） */
    static boolean isTempName(String name) {
        if (name == null) {
            return false;
        }
        return name.endsWith(".part")
                || name.endsWith(".unsigned")
                || name.startsWith("RARDS-")
                || name.startsWith("payload-");
    }

    /** RARDS 自更新的小包放哪：update/payload-<版本>.zip */
    static File payloadFile(Context ctx, String version) {
        String safe = version == null ? "new" : version.replaceAll("[^0-9A-Za-z._-]", "_");
        return new File(dir(ctx), "payload-" + safe + ".zip");
    }

    /** RARDS 自更新的产物：update/RARDS-self-<版本>.apk */
    static File selfUpdateFile(Context ctx, String version) {
        String safe = version == null ? "new" : version.replaceAll("[^0-9A-Za-z._-]", "_");
        return new File(dir(ctx), "RARDS-self-" + safe + ".apk");
    }

    /** 打一个新包需要多少空闲空间：底包 + 新包（签名前后各一份是 apksig 自己管的） */
    static long selfUpdateNeed(long baseSize) {
        long one = baseSize > 0 ? baseSize : 1300L * 1024 * 1024;
        return one * 2 + MIN_FREE_BYTES;
    }

    // ==================== 远端探测 ====================

    /** 远端包的信息 */
    static final class Remote {
        long size;
        String etag = "";
        String lastModified = "";
        String versionName = "";
        int versionCode;
        String packageName = "";
        String error;

        boolean ok() {
            return error == null;
        }

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("ok", ok());
                o.put("size", size);
                o.put("etag", etag == null ? "" : etag);
                o.put("lastModified", lastModified == null ? "" : lastModified);
                o.put("versionName", versionName == null ? "" : versionName);
                o.put("versionCode", versionCode);
                o.put("packageName", packageName == null ? "" : packageName);
                if (error != null) {
                    o.put("error", error);
                }
            } catch (Exception ignored) {
                // ignore
            }
            return o;
        }
    }

    /**
     * 只下 3 小段（约 100~200 KB）读出远端包的版本：尾部 64 KB → 中央目录 → 清单那一段。
     * 官方站 1.2 GB，不这么干就只能整个下下来才知道版本。
     */
    static Remote probe(String url, int timeoutMs) {
        Remote r = new Remote();
        try {
            byte[] tail = httpRange(url, "bytes=-65536", timeoutMs, r);
            String contentRange = lastContentRange;
            if (contentRange == null || !contentRange.contains("/")) {
                throw new IOException("远端不支持 Range（拿不到总长度）");
            }
            r.size = parseLong(contentRange.substring(contentRange.lastIndexOf('/') + 1).trim());

            int eocd = lastIndexOf(tail, new byte[]{0x50, 0x4b, 0x05, 0x06});
            if (eocd < 0) {
                throw new IOException("远端不是 zip：尾部找不到中央目录结尾");
            }
            long cdSize = readU32(tail, eocd + 12);
            long cdOff = readU32(tail, eocd + 16);
            if (cdSize <= 0 || cdOff <= 0) {
                throw new IOException("远端中央目录异常");
            }
            byte[] cd = httpRange(url, "bytes=" + cdOff + "-" + (cdOff + cdSize - 1), timeoutMs, r);
            if (cd.length != cdSize) {
                throw new IOException("中央目录没下全（" + cd.length + "/" + cdSize + "）");
            }

            long manifestAt = -1;
            long manifestCsize = -1;
            int manifestMethod = 0;
            int cursor = 0;
            while (cursor + 46 <= cd.length) {
                if (readU32(cd, cursor) != 0x02014b50L) {
                    break;
                }
                int method = readU16(cd, cursor + 10);
                long csize = readU32(cd, cursor + 20);
                int nlen = readU16(cd, cursor + 28);
                int xlen = readU16(cd, cursor + 30);
                int clen = readU16(cd, cursor + 32);
                long local = readU32(cd, cursor + 42);
                if (cursor + 46 + nlen <= cd.length) {
                    String name = new String(cd, cursor + 46, nlen, "UTF-8");
                    if ("AndroidManifest.xml".equals(name)) {
                        manifestAt = local;
                        manifestCsize = csize;
                        manifestMethod = method;
                        break;
                    }
                }
                cursor += 46 + nlen + xlen + clen;
            }
            if (manifestAt < 0) {
                throw new IOException("远端包里没有 AndroidManifest.xml");
            }

            byte[] span = httpRange(url, "bytes=" + manifestAt + "-"
                    + (manifestAt + 30 + 1024 + manifestCsize - 1), timeoutMs, r);
            if (span.length < 30 || readU32(span, 0) != 0x04034b50L) {
                throw new IOException("远端清单的局部头损坏");
            }
            int nlen = readU16(span, 26);
            int xlen = readU16(span, 28);
            int start = 30 + nlen + xlen;
            int end = (int) Math.min(span.length, start + manifestCsize);
            byte[] body = new byte[end - start];
            System.arraycopy(span, start, body, 0, body.length);
            byte[] manifest;
            if (manifestMethod == 8) {
                manifest = inflateRaw(body, 4 * 1024 * 1024);
            } else {
                manifest = body;
            }
            r.packageName = AxmlEdit.manifestPackage(manifest);
            r.versionName = AxmlEdit.manifestVersionName(manifest);
            r.versionCode = AxmlEdit.manifestVersionCode(manifest);
        } catch (Throwable t) {
            r.error = t.getMessage() == null ? t.toString() : t.getMessage();
        }
        return r;
    }

    // ==================== 下载 ====================

    /** 下载结果 */
    static final class DownloadResult {
        boolean ok;
        boolean cancelled;
        long size;
        String error;
    }

    private static volatile boolean cancelRequested = false;

    static void cancelDownload() {
        cancelRequested = true;
    }

    /**
     * 断点续传下载官方包。
     *
     * <p>先写 `official.apk.part`，下完才改名：中途被杀不会留下一个「看起来完整」的包。
     * ETag 变了（官方重新传过包）就从 0 重下，避免把两代包的字节拼在一起。
     */
    static DownloadResult download(Context ctx, Remote remote, Progress progress) {
        DownloadResult result = new DownloadResult();
        cancelRequested = false;
        File part = partFile(ctx);
        File target = officialFile(ctx);
        HttpURLConnection conn = null;
        RandomAccessFile out = null;
        try {
            File d = dir(ctx);
            if (!d.exists() && !d.mkdirs() && !d.exists()) {
                throw new IOException("建不了目录：" + d.getAbsolutePath());
            }
            long have = part.exists() ? part.length() : 0L;
            if (have > 0 && remote.size > 0 && have > remote.size) {
                part.delete();
                have = 0L;
            }
            String savedEtag = readEtag(d);
            if (have > 0 && savedEtag != null && remote.etag != null
                    && !savedEtag.equals(remote.etag)) {
                part.delete();
                have = 0L;
            }
            writeEtag(d, remote.etag);

            conn = (HttpURLConnection) new URL(OFFICIAL_URL).openConnection();
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(30000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", UA);
            if (have > 0) {
                conn.setRequestProperty("Range", "bytes=" + have + "-");
            }
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                throw new IOException("官方站返回 HTTP " + code);
            }
            if (have > 0 && code != HttpURLConnection.HTTP_PARTIAL) {
                // 服务器不认续传：只能从头来
                have = 0L;
            }

            out = new RandomAccessFile(part, "rw");
            out.seek(have);
            InputStream in = conn.getInputStream();
            byte[] buf = new byte[1 << 16];
            long total = have;
            long lastReport = 0L;
            int n;
            while ((n = in.read(buf)) > 0) {
                if (cancelRequested) {
                    result.cancelled = true;
                    result.size = total;
                    return result;
                }
                out.write(buf, 0, n);
                total += n;
                if (total - lastReport > 4L * 1024 * 1024) {
                    lastReport = total;
                    int percent = remote.size > 0 ? (int) (total * 100 / remote.size) : -1;
                    if (progress != null) {
                        progress.onProgress(percent, "下载", (total / 1048576) + " / "
                                + (remote.size / 1048576) + " MB");
                    }
                }
            }
            out.getFD().sync();
            out.close();
            out = null;

            if (remote.size > 0 && part.length() != remote.size) {
                throw new IOException("下载不完整：" + part.length() + " / " + remote.size + " 字节");
            }
            if (target.exists() && !target.delete()) {
                throw new IOException("旧的 official.apk 删不掉");
            }
            if (!part.renameTo(target)) {
                ZipIo.copyFile(part, target);
                part.delete();
            }
            result.ok = true;
            result.size = target.length();
            if (progress != null) {
                progress.onProgress(100, "下载", "下好了");
            }
        } catch (Throwable t) {
            result.error = t.getMessage() == null ? t.toString() : t.getMessage();
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Exception ignored) {
                    // ignore
                }
            }
            if (conn != null) {
                conn.disconnect();
            }
        }
        return result;
    }

    // ==================== 注入 ====================

    static final class InjectResult {
        boolean ok;
        File apk;
        long size;
        String versionName = "";
        String dexName = "";
        boolean iconReplaced;
        boolean nameReplaced;
        String error;
    }

    /** 官方包 → 新的 RARDS APK（和当前这版同签名） */
    static InjectResult inject(Context ctx, File official, Progress progress) {
        InjectResult out = new InjectResult();
        try {
            SigningKey key = RardsKeys.load(ctx);
            if (!key.selfTest()) {
                throw new IOException("签名钥匙自检失败（私钥和证书不是一对）");
            }
            if (!RardsKeys.matchesInstalled(ctx, key)) {
                throw new IOException("这份包不是 testkey 签的（当前证书 "
                        + RardsKeys.installedCertSha256(ctx) + "），没法覆盖安装");
            }
            File self = new File(ctx.getApplicationInfo().sourceDir);
            final Progress p = progress;
            RardsInjector.Result r = RardsInjector.build(official, new File(dir(ctx),
                            "RARDS-injected.apk"),
                    self, key, new RardsInjector.Progress() {
                        @Override
                        public void step(String text) {
                            if (p != null) {
                                p.onProgress(-1, "注入", text);
                            }
                        }
                    });
            File target = signedFile(ctx, r.versionName);
            if (target.exists() && !target.delete()) {
                throw new IOException("旧的注入产物删不掉：" + target.getName());
            }
            if (!r.apk.renameTo(target)) {
                ZipIo.copyFile(r.apk, target);
                r.apk.delete();
            }
            out.ok = true;
            out.apk = target;
            out.size = r.size;
            out.versionName = r.versionName;
            out.dexName = r.dexName;
            out.iconReplaced = r.iconReplaced;
            out.nameReplaced = r.nameReplaced;
            if (progress != null) {
                progress.onProgress(100, "注入", "注入完成：" + target.getName());
            }
        } catch (Throwable t) {
            out.error = t.getMessage() == null ? t.toString() : t.getMessage();
        }
        return out;
    }

    // ==================== HTTP / zip 小工具 ====================

    private static String lastContentRange = null;

    private static byte[] httpRange(String url, String range, int timeoutMs, Remote remote)
            throws IOException {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("Range", range);
            conn.setRequestProperty("User-Agent", UA);
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                throw new IOException("官方站返回 HTTP " + code);
            }
            lastContentRange = conn.getHeaderField("Content-Range");
            if (remote != null) {
                String etag = conn.getHeaderField("ETag");
                if (etag != null) {
                    remote.etag = trimQuotes(etag);
                }
                String lm = conn.getHeaderField("Last-Modified");
                if (lm != null) {
                    remote.lastModified = lm.trim();
                }
            }
            InputStream in = conn.getInputStream();
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(1 << 16);
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            in.close();
            return out.toByteArray();
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static String trimQuotes(String s) {
        String v = s == null ? "" : s.trim();
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
            v = v.substring(1, v.length() - 1);
        }
        return v;
    }

    private static File etagFile(Context ctx) {
        return new File(dir(ctx), "official.etag");
    }

    private static String readEtag(File dir) {
        try {
            File f = new File(dir, "official.etag");
            if (!f.isFile()) {
                return null;
            }
            return new String(readAll(f), "UTF-8").trim();
        } catch (Throwable t) {
            return null;
        }
    }

    private static byte[] readAll(File f) throws IOException {
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        try {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            try {
                in.close();
            } catch (Exception ignored) {
                // ignore
            }
        }
    }

    private static void writeEtag(File dir, String etag) {
        try {
            File f = new File(dir, "official.etag");
            FileOutputStream out = new FileOutputStream(f);
            out.write((etag == null ? "" : etag).getBytes("UTF-8"));
            out.close();
        } catch (Throwable ignored) {
            // 写不了就算了，下次重下
        }
    }

    /** 原始 deflate 解压（zip 的 method 8 没有 zlib 头） */
    private static byte[] inflateRaw(byte[] data, int maxSize) throws IOException {
        Inflater inf = new Inflater(true);
        try {
            inf.setInput(data);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            while (!inf.finished()) {
                int n = inf.inflate(buf);
                if (n == 0) {
                    if (inf.needsInput() || inf.needsDictionary()) {
                        break;
                    }
                }
                out.write(buf, 0, n);
                if (out.size() > maxSize) {
                    throw new IOException("解压后太大");
                }
            }
            return out.toByteArray();
        } catch (java.util.zip.DataFormatException e) {
            throw new IOException("解压失败", e);
        } finally {
            inf.end();
        }
    }

    private static int lastIndexOf(byte[] data, byte[] needle) {
        outer:
        for (int i = data.length - needle.length; i >= 0; i--) {
            for (int j = 0; j < needle.length; j++) {
                if (data[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    private static int readU16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static long readU32(byte[] b, int off) {
        return ((long) (b[off] & 0xFF)) | ((long) (b[off + 1] & 0xFF) << 8)
                | ((long) (b[off + 2] & 0xFF) << 16) | ((long) (b[off + 3] & 0xFF) << 24);
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (Exception e) {
            return 0L;
        }
    }
}
