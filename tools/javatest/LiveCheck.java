package com.xuewu.xards;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 发布后的真机前最后一步：**用 App 里那份代码**打一次线上 release。
 *
 * <pre>
 * javac -cp "build\javac;&lt;apksigner.jar&gt;&lt;android.jar&gt;" -d temp\live tools\javatest\LiveCheck.java
 * java -cp "temp\live;build\javac;&lt;apksigner.jar&gt;&lt;android.jar&gt;" com.xuewu.xards.LiveCheck \
 *      --base out\RARDS-0.6.1.apk --compare out\RARDS-0.6.2.apk
 *
 * # 版本号从 --compare 的文件名（RARDS-x.y.z.apk）认；想显式给：
 *      --expect 0.6.2 --from 0.6.1 --files 4
 * # 国内直连不通时给 JVM 挂代理：
 *      -Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=7877
 * </pre>
 *
 * <p>和 App 里走的是同一条路：
 * {@code SelfUpdate.queryRards → RardsSelfUpdate.resolve → Catalog.download → RardsSelfUpdate.apply}，
 * 区别只有两处：用桌面的 org.json 替代（这里自己用 {@link Catalog.Json} 读 API 响应）、
 * 以及最后没走 {@code PackageInstaller}（那步只能在手机上）。
 */
public final class LiveCheck {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        Map<String, String> opt = new LinkedHashMap<String, String>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].startsWith("--")) {
                String key = args[i].substring(2);
                if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                    opt.put(key, args[++i]);
                } else {
                    opt.put(key, "true");
                }
            }
        }
        String comparePath = opt.containsKey("compare") ? opt.get("compare") : "";
        String expect = opt.containsKey("expect") ? opt.get("expect") : versionOf(comparePath);
        if (expect == null || expect.isEmpty()) {
            expect = "0.6.1";      // 老版本的行为：没给 --expect 也没法从 --compare 认出来
        }
        String from = opt.containsKey("from") ? opt.get("from") : "";
        long files = opt.containsKey("files") ? parse(opt.get("files")) : -1L;
        System.out.println("期望版本 " + expect
                + (from.isEmpty() ? "" : "（比 " + from + " 新）")
                + (files > 0 ? "，小包里 " + files + " 个文件" : ""));

        String api = opt.containsKey("api") ? opt.get("api") : SelfUpdate.RARDS_API;
        check("有发布源", api != null && !api.isEmpty(), String.valueOf(api));
        if (api == null || api.isEmpty()) {
            finish();
            return;
        }
        System.out.println("发布源: " + api);

        // 1. 读 latest release（App 里是 SelfUpdate.query，这里用 Catalog.Json 摆一份一样的）
        String raw = SelfUpdate.fetchText(api, 20000);
        Map<String, Object> json = Catalog.Json.object(Catalog.Json.parse(raw));
        SelfUpdate.Release release = new SelfUpdate.Release();
        release.ok = true;
        release.tag = str(json.get("tag_name"));
        release.title = str(json.get("name"));
        release.url = str(json.get("html_url"));
        Map<String, Object> version = null;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("v?([0-9]+\\.[0-9]+\\.[0-9]+)")
                .matcher(release.title + "\n" + release.tag);
        if (m.find()) {
            release.version = m.group(1);
        }
        List<Object> assets = Catalog.Json.array(json.get("assets"));
        for (int i = 0; assets != null && i < assets.size(); i++) {
            Map<String, Object> a = Catalog.Json.object(assets.get(i));
            if (a == null) {
                continue;
            }
            SelfUpdate.Asset asset = new SelfUpdate.Asset();
            asset.name = str(a.get("name"));
            asset.url = str(a.get("browser_download_url"));
            asset.size = num(a.get("size"));
            release.assets.add(asset);
        }
        System.out.println("release: " + release.tag + "  " + release.title + "  资产 "
                + release.assets.size() + " 个");
        check("版本号认出来了", expect.equals(release.version), String.valueOf(release.version));
        check("有 payload.json 资产", release.asset("payload.json") != null, "");
        if (from.isEmpty()) {
            check("release 里有版本号", release.version != null, "");
        } else {
            check("比 " + from + " 新", release.version != null
                    && KmodStore.compareVersion(release.version, from) > 0, "");
        }

        // 2. 读 payload.json（App 里 RardsSelfUpdate.resolve）
        RardsSelfUpdate.Info info = RardsSelfUpdate.resolve(release, 20000);
        System.out.println("小包: " + info.zipName + "  " + info.zipSize + " 字节  sha256 "
                + info.zipSha256);
        check("payload.json 读得通", info.ok, info.error);
        if (!info.ok) {
            finish();
            return;
        }
        check("版本对得上", expect.equals(info.version), info.version);
        check("底包写的是 1.61.27596", "1.61.27596".equals(info.base), info.base);
        if (files > 0) {
            check("要换 " + files + " 个文件", info.fileCount == files, String.valueOf(info.fileCount));
        } else {
            check("小包里有文件", info.fileCount > 0, String.valueOf(info.fileCount));
        }
        check("小包不到 1 MB", info.zipSize > 0 && info.zipSize < 1048576,
                String.valueOf(info.zipSize));

        // 3. 下小包（App 里 Catalog.download，会自己验 sha256）
        File zip = new File("temp/paytest/live-payload.zip");
        if (zip.exists() && !zip.delete()) {
            throw new IllegalStateException("删不掉 " + zip);
        }
        String download = Catalog.download(info.zipUrl, info.zipSha256, info.zipSize, zip,
                new Catalog.Progress() {
                    @Override
                    public void onProgress(int percent, String phase) {
                        System.out.println("  · " + percent + "% " + phase);
                    }
                }, 30000);
        check("小包下载 + sha256 通过", download.contains("\"ok\":true"), download);

        // 4. 换文件 + 重签（App 里点「更新 RARDS」那一步）
        File base = new File(opt.containsKey("base") ? opt.get("base") : "out/RARDS-0.6.0.apk");
        File out = new File("temp/paytest/live-self.apk");
        SigningKey key = SigningKey.load(
                read(new File("tools/keys/testkey.pk8")),
                read(new File("tools/keys/testkey.x509.pem")));
        RardsSelfUpdate.Result result = RardsSelfUpdate.apply(base, zip, out, key, null);
        check("打新包", result.ok, result.error);
        if (!result.ok) {
            finish();
            return;
        }
        System.out.println("新包: " + out.getAbsolutePath() + "  " + result.size + " 字节，换了 "
                + result.replaced + " 个文件，用时见上");
        com.android.apksig.ApkVerifier.Result verified =
                new com.android.apksig.ApkVerifier.Builder(out).build().verify();
        check("签名能验过", verified.isVerified(), String.valueOf(verified.getErrors()));

        // 5. 和线上下载的整包逐条目比对
        if (opt.containsKey("compare")) {
            Map<String, String> mine = entrySignatures(out);
            Map<String, String> target = entrySignatures(new File(opt.get("compare")));
            List<String> differ = new ArrayList<String>();
            List<String> missing = new ArrayList<String>();
            for (Map.Entry<String, String> e : target.entrySet()) {
                String got = mine.get(e.getKey());
                if (got == null) {
                    missing.add(e.getKey());
                } else if (!got.equals(e.getValue())) {
                    differ.add(e.getKey());
                }
            }
            check("条目数一致", mine.size() == target.size(),
                    mine.size() + " / " + target.size());
            check("没有缺条目", missing.isEmpty(), missing.toString());
            check("内容逐条目一致", differ.isEmpty(), differ.toString());
        }
        finish();
    }

    private static Map<String, String> entrySignatures(File apk) throws Exception {
        Map<String, String> out = new LinkedHashMap<String, String>();
        ZipIo z = new ZipIo(apk);
        try {
            for (ZipIo.Entry e : z.entries) {
                if (e.name.startsWith("META-INF/")) {
                    continue;
                }
                out.put(e.name, e.usize + "/" + Long.toHexString(e.crc));
            }
        } finally {
            z.close();
        }
        return out;
    }

    private static String str(Object v) {
        return v == null ? "" : String.valueOf(v);
    }

    /** 从 `out/RARDS-0.6.2.apk` 这种文件名里认版本号；认不出返回空串 */
    private static String versionOf(String path) {
        if (path == null) {
            return "";
        }
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("RARDS-([0-9]+\\.[0-9]+\\.[0-9]+)\\.apk").matcher(path);
        return m.find() ? m.group(1) : "";
    }

    private static long parse(String text) {
        try {
            return Long.parseLong(String.valueOf(text).trim());
        } catch (Exception e) {
            return -1L;
        }
    }

    private static long num(Object v) {
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        try {
            return Long.parseLong(String.valueOf(v).trim());
        } catch (Exception e) {
            return 0L;
        }
    }

    private static byte[] read(File f) throws Exception {
        java.io.FileInputStream in = new java.io.FileInputStream(f);
        try {
            byte[] data = new byte[(int) f.length()];
            int off = 0;
            while (off < data.length) {
                int n = in.read(data, off, data.length - off);
                if (n <= 0) {
                    break;
                }
                off += n;
            }
            return data;
        } finally {
            in.close();
        }
    }

    private static void check(String name, boolean cond, String detail) {
        if (cond) {
            passed++;
            System.out.println("PASS " + name);
        } else {
            failed++;
            System.out.println("FAIL " + name + (detail == null || detail.isEmpty()
                    ? "" : "  [" + detail + "]"));
        }
    }

    private static void finish() {
        System.out.println();
        System.out.println("passed " + passed + ", failed " + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    private LiveCheck() {
    }
}
