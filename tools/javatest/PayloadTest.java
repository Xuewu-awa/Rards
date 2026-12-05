package com.xuewu.xards;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * RARDS 自更新小包的桌面测试。
 *
 * <p>两种跑法：
 *
 * <pre>
 * // 1. 合成包单测：几十 KB 的假 APK + 假小包，验「换 / 加 / 删 / 校验 / 对齐 / 失败路径」
 * java -cp "temp/paytest;build/javac;&lt;apksigner.jar&gt;" com.xuewu.xards.PayloadTest
 *
 * // 2. 真包端到端：拿已发布的 0.6.0 当「用户已装」，用小包升到 0.6.1，再和整包比对
 * java ... com.xuewu.xards.PayloadTest --base out/RARDS-0.6.0.apk \
 *      --payload out/payload/RARDS-payload-0.6.1.zip --out out/RARDS-self-0.6.1.apk \
 *      --compare out/RARDS-0.6.1.apk
 * </pre>
 *
 * <p>桌面上跑得通不代表手机上一定行（手机还要过 PackageInstaller 的签名 / 版本检查），
 * 但「换完以后和整包一模一样」这条在桌面上能验到字节级。
 */
public final class PayloadTest {

    private static int failed = 0;
    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        Map<String, String> opt = parseArgs(args);
        if (opt.containsKey("base")) {
            realRun(opt);
        } else {
            syntheticRun();
        }
        System.out.println();
        System.out.println("passed " + passed + ", failed " + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    // ==================== 1. 合成包 ====================

    private static void syntheticRun() throws Exception {
        System.out.println("== 合成包单测 ==");
        File dir = new File("temp/paytest");
        mkdirs(dir);
        SigningKey key = SigningKey.load(
                read(new File("tools/keys/testkey.pk8")),
                read(new File("tools/keys/testkey.x509.pem")));

        // 真清单：包名 / 版本号要能被 AxmlEdit 读出来（假的二进制清单它读不了）
        File real = new File("out/RARDS-0.6.0.apk");
        if (!real.isFile()) {
            real = new File("build/tmp/RARDS-base.apk");
        }
        ZipIo src = new ZipIo(real);
        byte[] manifest;
        byte[] arsc;
        try {
            manifest = src.read(src.find("AndroidManifest.xml"));
            arsc = src.read(src.find("resources.arsc"));
        } finally {
            src.close();
        }

        File base = new File(dir, "base.apk");
        if (base.exists() && !base.delete()) {
            throw new IOException("旧的 base.apk 删不掉");
        }
        byte[] oldHtml = "old manager.html".getBytes("UTF-8");
        byte[] oldDex = "old dex".getBytes("UTF-8");
        byte[] stale = "stale".getBytes("UTF-8");
        byte[] gameData = new byte[512 * 1024];
        for (int i = 0; i < gameData.length; i++) {
            gameData[i] = (byte) (i * 31);
        }
        byte[] gameSo = new byte[64 * 1024];
        for (int i = 0; i < gameSo.length; i++) {
            gameSo[i] = (byte) (i * 7);
        }
        try (ZipIo.Writer w = new ZipIo.Writer(base)) {
            w.add("AndroidManifest.xml", manifest, true);
            w.add("resources.arsc", arsc, false);
            w.add("assets/manager.html", oldHtml, true);
            w.add("classes2.dex", oldDex, true);
            w.add("assets/old.json", stale, true);
            w.add("assets/kards-Android_ASTC.pak", gameData, false);
            w.add("lib/arm64-v8a/libUnreal.so", gameSo, false);
        }

        // 小包：换 manager.html + classes2.dex，加一个 libkmod.so，删掉 assets/old.json
        byte[] newHtml = "<html>new</html>".getBytes("UTF-8");
        byte[] newDex = "new dex bytes".getBytes("UTF-8");
        byte[] kmodSo = new byte[32 * 1024];
        for (int i = 0; i < kmodSo.length; i++) {
            kmodSo[i] = (byte) (i * 13);
        }
        String version = "9.9.9";
        String baseVersion = AxmlEdit.manifestVersionName(manifest);
        File payloadZip = new File(dir, "payload.zip");
        if (payloadZip.exists() && !payloadZip.delete()) {
            throw new IOException("旧的 payload.zip 删不掉");
        }
        String info = payloadJson(version, baseVersion, new String[][]{
                {"assets/manager.html", sha256(newHtml), String.valueOf(newHtml.length)},
                {"classes2.dex", sha256(newDex), String.valueOf(newDex.length)},
                {"lib/arm64-v8a/libkmod.so", sha256(kmodSo), String.valueOf(kmodSo.length)},
        }, new String[]{"assets/old.json"});
        try (ZipIo.Writer w = new ZipIo.Writer(payloadZip)) {
            w.add("payload.json", info.getBytes("UTF-8"), true);
            w.add("assets/manager.html", newHtml, true);
            w.add("classes2.dex", newDex, true);
            w.add("lib/arm64-v8a/libkmod.so", kmodSo, false);
        }

        File out = new File(dir, "out.apk");
        RardsSelfUpdate.Result result = RardsSelfUpdate.apply(base, payloadZip, out, key,
                new RardsSelfUpdate.Progress() {
                    @Override
                    public void onProgress(int percent, String phase, String detail) {
                        // 单测不打印每条进度，太吵
                    }
                });
        check("apply-ok", result.ok, result.error);
        check("replaced-2", result.replaced == 2, "replaced=" + result.replaced);
        check("added-1", result.added == 1, "added=" + result.added);
        check("deleted-1", result.deleted == 1, "deleted=" + result.deleted);
        check("version", "9.9.9".equals(result.version), result.version);

        ZipIo outZip = new ZipIo(out);
        try {
            check("entry-html", bytesEqual(newHtml, outZip.read(outZip.find("assets/manager.html"))), "");
            check("entry-dex", bytesEqual(newDex, outZip.read(outZip.find("classes2.dex"))), "");
            check("entry-kmod", bytesEqual(kmodSo, outZip.read(outZip.find("lib/arm64-v8a/libkmod.so"))), "");
            check("deleted-gone", outZip.find("assets/old.json") == null);
            check("game-data-kept", bytesEqual(gameData,
                    outZip.read(outZip.find("assets/kards-Android_ASTC.pak"))), "");
            check("game-so-kept", bytesEqual(gameSo,
                    outZip.read(outZip.find("lib/arm64-v8a/libUnreal.so"))), "");
            check("manifest-kept", outZip.find("AndroidManifest.xml") != null);
            check("arsc-stored", outZip.find("resources.arsc").method == 0);
            check("arsc-aligned", outZip.dataOffset(outZip.find("resources.arsc")) % 4 == 0);
            check("game-so-4096", outZip.dataOffset(outZip.find("lib/arm64-v8a/libUnreal.so")) % 4096 == 0);
            check("kmod-so-4096", outZip.dataOffset(outZip.find("lib/arm64-v8a/libkmod.so")) % 4096 == 0);
            check("kmod-so-stored", outZip.find("lib/arm64-v8a/libkmod.so").method == 0);
            // v1 没开，所以不该有 META-INF 签名条目（v2/v3 在 APK Signing Block 里）
            check("no-v1-signature", outZip.find("META-INF/RARDS.RSA") == null
                    && outZip.find("META-INF/RARDS.SF") == null);

            byte[] outManifest = outZip.read(outZip.find("AndroidManifest.xml"));
            check("package-unchanged",
                    RardsInjector.OUR_PACKAGE.equals(AxmlEdit.manifestPackage(outManifest)));
            check("version-unchanged", baseVersion != null
                    && baseVersion.equals(AxmlEdit.manifestVersionName(outManifest)));
        } finally {
            outZip.close();
        }

        com.android.apksig.ApkVerifier.Result verified =
                new com.android.apksig.ApkVerifier.Builder(out).build().verify();
        check("apksig-verifies", verified.isVerified(), String.valueOf(verified.getErrors()));

        // 失败路径：sha256 不对 / 路径穿越 / 底包版本不对 / 格式版本不对
        // （用不含 libkmod 的两文件清单，保证失败是那一条规则拦的，不是「少了文件」）
        String small = payloadJson(version, baseVersion, new String[][]{
                {"assets/manager.html", sha256(newHtml), String.valueOf(newHtml.length)},
                {"classes2.dex", sha256(newDex), String.valueOf(newDex.length)},
        }, new String[]{"assets/old.json"});
        String badSha = small.replace(sha256(newHtml), repeat('0', 64));
        check("reject-bad-sha256", expectFail(base, key, badSha, newHtml, newDex), "");
        String evil = small.replace("\"assets/manager.html\"", "\"../escape.html\"");
        check("reject-traversal", expectFail(base, key, evil, newHtml, newDex), "");
        String otherBase = small.replace(baseVersion, "0.0.1");
        check("reject-base-mismatch", expectFail(base, key, otherBase, newHtml, newDex), "");
        String badFormat = small.replace("\"format\": 1", "\"format\": 99");
        check("reject-format", expectFail(base, key, badFormat, newHtml, newDex), "");
    }

    /**
     * 用一份被改坏的 payload.json 重新打一个小包，apply 必须失败。
     *
     * <p>文件内容都是对的：这样能证明失败是 payload.json 里那条规则拦住的，
     * 而不是「小包里少了文件」之类的副作用。
     */
    private static boolean expectFail(File base, SigningKey key, String infoText,
                                      byte[] html, byte[] dex) throws Exception {
        File dir = new File("temp/paytest");
        File bad = new File(dir, "bad-payload.zip");
        if (bad.exists() && !bad.delete()) {
            throw new IOException("旧的 bad-payload.zip 删不掉");
        }
        try (ZipIo.Writer w = new ZipIo.Writer(bad)) {
            w.add("payload.json", infoText.getBytes("UTF-8"), true);
            w.add("assets/manager.html", html, true);
            w.add("classes2.dex", dex, true);
        }
        File out = new File(dir, "bad-out.apk");
        RardsSelfUpdate.Result result = RardsSelfUpdate.apply(base, bad, out, key, null);
        if (result.ok) {
            System.out.println("    应该失败却成功了");
            return false;
        }
        System.out.println("    拒绝：" + result.error);
        return true;
    }

    // ==================== 2. 真包端到端 ====================

    private static void realRun(Map<String, String> opt) throws Exception {
        File base = new File(opt.get("base"));
        File payload = new File(opt.get("payload"));
        File out = new File(opt.containsKey("out") ? opt.get("out") : "temp/paytest/real-out.apk");
        mkdirs(out.getParentFile());
        SigningKey key = SigningKey.load(
                read(new File("tools/keys/testkey.pk8")),
                read(new File("tools/keys/testkey.x509.pem")));

        System.out.println("== 真包端到端 ==");
        System.out.println("已装 : " + base.getAbsolutePath() + "  ("
                + round(base.length()) + " MB)");
        System.out.println("小包 : " + payload.getAbsolutePath() + "  ("
                + round(payload.length()) + " MB)");

        final long[] last = {0};
        long started = System.currentTimeMillis();
        RardsSelfUpdate.Result result = RardsSelfUpdate.apply(base, payload, out, key,
                new RardsSelfUpdate.Progress() {
                    @Override
                    public void onProgress(int percent, String phase, String detail) {
                        long now = System.currentTimeMillis();
                        if (percent >= 0 && now - last[0] > 3000) {
                            last[0] = now;
                            System.out.println("  · " + percent + "% " + phase + "  " + detail);
                        }
                    }
                });
        long ms = System.currentTimeMillis() - started;
        check("apply-ok", result.ok, result.error);
        if (!result.ok) {
            return;
        }
        System.out.println("新包 : " + out.getAbsolutePath() + "  (" + round(result.size) + " MB)");
        System.out.println("time : " + ms + " ms，换了 " + result.replaced + " 个文件，加了 "
                + result.added + " 个，删了 " + result.deleted + " 个");

        com.android.apksig.ApkVerifier.Result verified =
                new com.android.apksig.ApkVerifier.Builder(out).build().verify();
        check("apksig-verifies", verified.isVerified(), String.valueOf(verified.getErrors()));

        ZipIo z = new ZipIo(out);
        try {
            check("package", RardsInjector.OUR_PACKAGE.equals(
                    AxmlEdit.manifestPackage(z.read(z.find("AndroidManifest.xml")))));
        } finally {
            z.close();
        }

        if (opt.containsKey("compare")) {
            File target = new File(opt.get("compare"));
            System.out.println("比对 : " + target.getAbsolutePath());
            compare(out, target);
        }
    }

    /** 逐条目比对：名字 / 大小 / CRC（签名条目跳过，每次签都不一样） */
    private static void compare(File produced, File target) throws Exception {
        Map<String, String> a = entrySignatures(produced);
        Map<String, String> b = entrySignatures(target);
        List<String> missing = new ArrayList<String>();
        List<String> extra = new ArrayList<String>();
        List<String> differ = new ArrayList<String>();
        for (Map.Entry<String, String> e : b.entrySet()) {
            String mine = a.get(e.getKey());
            if (mine == null) {
                missing.add(e.getKey());
            } else if (!mine.equals(e.getValue())) {
                differ.add(e.getKey() + " " + mine + " != " + e.getValue());
            }
        }
        for (String name : a.keySet()) {
            if (!b.containsKey(name)) {
                extra.add(name);
            }
        }
        check("compare-no-missing", missing.isEmpty(), missing.toString());
        check("compare-no-extra", extra.isEmpty(), extra.toString());
        check("compare-same-bytes", differ.isEmpty(), differ.toString());
        check("compare-count", a.size() == b.size(), a.size() + " / " + b.size());
    }

    private static Map<String, String> entrySignatures(File apk) throws Exception {
        Map<String, String> out = new LinkedHashMap<String, String>();
        ZipIo z = new ZipIo(apk);
        try {
            for (ZipIo.Entry e : z.entries) {
                if (e.name.startsWith("META-INF/")) {
                    continue;               // 签名块每次都不一样
                }
                out.put(e.name, e.usize + "/" + Long.toHexString(e.crc));
            }
        } finally {
            z.close();
        }
        return out;
    }

    // ==================== 小工具 ====================

    private static String payloadJson(String version, String base, String[][] files,
                                      String[] deletes) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n  \"format\": 1,\n  \"app\": \"RARDS\",\n");
        sb.append("  \"version\": \"").append(version).append("\",\n");
        sb.append("  \"base\": \"").append(base).append("\",\n");
        sb.append("  \"package\": \"").append(RardsInjector.OUR_PACKAGE).append("\",\n");
        sb.append("  \"files\": [\n");
        for (int i = 0; i < files.length; i++) {
            sb.append("    {\"name\": \"").append(files[i][0]).append("\", \"sha256\": \"")
                    .append(files[i][1]).append("\", \"size\": ").append(files[i][2]).append("}");
            sb.append(i + 1 < files.length ? ",\n" : "\n");
        }
        sb.append("  ],\n  \"deletes\": [");
        for (int i = 0; i < deletes.length; i++) {
            sb.append(i > 0 ? ", " : "").append('"').append(deletes[i]).append('"');
        }
        sb.append("]\n}\n");
        return sb.toString();
    }

    private static Map<String, String> parseArgs(String[] args) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.startsWith("--")) {
                String key = a.substring(2);
                if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                    out.put(key, args[++i]);
                } else {
                    out.put(key, "true");
                }
            }
        }
        return out;
    }

    private static void check(String name, boolean cond) {
        check(name, cond, "");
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

    private static boolean bytesEqual(byte[] a, byte[] b) {
        if (a == null || b == null || a.length != b.length) {
            return false;
        }
        for (int i = 0; i < a.length; i++) {
            if (a[i] != b[i]) {
                return false;
            }
        }
        return true;
    }

    private static String sha256(byte[] data) {
        return RardsSelfUpdate.sha256(data);
    }

    private static String repeat(char c, int n) {
        StringBuilder sb = new StringBuilder(n);
        for (int i = 0; i < n; i++) {
            sb.append(c);
        }
        return sb.toString();
    }

    private static String round(long bytes) {
        return String.format(java.util.Locale.US, "%.1f", bytes / 1048576.0);
    }

    private static byte[] read(File f) throws IOException {
        FileInputStream in = new FileInputStream(f);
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

    private static void mkdirs(File dir) {
        if (dir != null && !dir.exists() && !dir.mkdirs() && !dir.exists()) {
            throw new IllegalStateException("建不了目录: " + dir);
        }
    }

    private PayloadTest() {
    }
}
