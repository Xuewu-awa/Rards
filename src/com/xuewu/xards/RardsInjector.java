package com.xuewu.xards;

import com.android.apksig.ApkSigner;
import com.android.apksig.ApkVerifier;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 端内注入：官方 APK → 一份可以直接覆盖安装的 RARDS APK。
 *
 * <p>这就是电脑上 {@code tools/inject.py} + {@code tools/make-apk.ps1} 那两步的 Java 版。
 * 输入是刚从官方站下下来的新包，输出是「和当前这版同签名、同包名」的新 RARDS：
 *
 * <ol>
 *   <li><b>改清单</b>（{@link AxmlEdit}）：包名改成 {@code com.xuewu.xards}、插入启动器
 *       {@code ModManagerActivity}、摘掉官方 SplashActivity 的 MAIN/LAUNCHER、补
 *       VIEW / SEND（「打开方式」「分享到 RARDS」）、启动器搬到 {@code :launcher} 进程、
 *       插入游戏进程入口 {@code BootstrapActivity}、加安装权限；</li>
 *   <li><b>换资源名</b>（{@link ResourceName}）：resources.arsc 池里 KARDS → RARDS；</li>
 *   <li><b>换图标</b>：官方包里那几个图标条目换成当前包里那张（{@code RardsBuild.ICON_ENTRIES}）；</li>
 *   <li><b>塞我们自己的东西</b>：{@code classes2.dex}（从当前 APK 里读，不重复打包）、
 *       {@code assets/} 下我们的文件、{@code libkmod*.so}、签名钥匙；</li>
 *   <li><b>重签名</b>（apksig）：v2 + v3，minSdk 28 不需要 v1。</li>
 * </ol>
 *
 * <p>其余条目（游戏的 pak / 资源 / dex）逐字节搬运，不重新压缩——1.2 GB 的包
 * 在手机上也是几十秒到两分钟的量级，不会像「解压再压」那样炸内存。
 *
 * <p>这个类不碰 Android API（只有 {@link ApkSigner}），所以能在电脑上直接跑端到端测试，
 * 见 {@code tools/javatest/InjectTest.java}。
 */
final class RardsInjector {

    static final String OUR_PACKAGE = "com.xuewu.xards";
    static final String LAUNCHER_ACTIVITY = "com.xuewu.xards.ModManagerActivity";
    static final String BOOTSTRAP_ACTIVITY = "com.xuewu.xards.BootstrapActivity";
    static final String LAUNCHER_PROCESS = ":launcher";
    static final String APP_LABEL = "RARDS";
    /** 被顶替的官方启动 Activity（它的 MAIN/LAUNCHER 要摘掉） */
    static final String OFFICIAL_SPLASH = "com.epicgames.unreal.SplashActivity";

    static final String VIEW_ACTION = "android.intent.action.VIEW";
    static final String SEND_ACTION = "android.intent.action.SEND";
    static final String MAIN_ACTION = "android.intent.action.MAIN";
    static final String LAUNCHER_CATEGORY = "android.intent.category.LAUNCHER";
    static final String DEFAULT_CATEGORY = "android.intent.category.DEFAULT";
    static final String BROWSABLE_CATEGORY = "android.intent.category.BROWSABLE";
    static final String INSTALL_PERMISSION = "android.permission.REQUEST_INSTALL_PACKAGES";

    /** configChanges：orientation|screenSize|screenLayout|keyboardHidden|uiMode|smallestScreenSize */
    static final int CONFIG_CHANGES = 0x0FA0;

    private static final Pattern SIGNATURE_ENTRY =
            Pattern.compile("^META-INF/[^/]+\\.(SF|RSA|DSA|EC|MF)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern DEX_ENTRY =
            Pattern.compile("^classes(\\d*)\\.dex$", Pattern.CASE_INSENSITIVE);

    interface Progress {
        void step(String text);
    }

    static final class Result {
        File apk;
        long size;
        String originalPackage;
        String versionName;
        int versionCode;
        /** 写进新包的 dex 名字（官方已经有 classes2.dex 时会顺延成 classes3.dex） */
        String dexName;
        boolean iconReplaced;
        boolean nameReplaced;
        List<String> steps = new ArrayList<>();
        String note = "";
    }

    private RardsInjector() {
    }

    /**
     * 组装并签名。
     *
     * @param officialApk 刚下下来的官方包
     * @param outApk      输出（会和 unsigned 临时文件在同一个目录）
     * @param selfApk     当前安装包（我们自己；从这里读 dex / assets / 图标 / so）
     */
    static Result build(File officialApk, File outApk, File selfApk, SigningKey key,
                        Progress progress) throws Exception {
        Result result = new Result();
        File unsigned = new File(outApk.getParentFile(), outApk.getName() + ".unsigned");
        ZipIo official = null;
        ZipIo self = null;
        try {
            official = new ZipIo(officialApk);
            self = new ZipIo(selfApk);
            progress.step("读取官方清单");

            ZipIo.Entry manifestEntry = official.find("AndroidManifest.xml");
            if (manifestEntry == null) {
                throw new IOException("官方包里没有 AndroidManifest.xml，不是 APK");
            }
            byte[] manifest = official.read(manifestEntry);
            result.originalPackage = AxmlEdit.manifestPackage(manifest);
            result.versionName = AxmlEdit.manifestVersionName(manifest);
            result.versionCode = AxmlEdit.manifestVersionCode(manifest);

            progress.step("改清单（包名 / 启动器 / VIEW / SEND / 拆进程）");
            byte[] patchedManifest = patchManifest(manifest, progress);

            progress.step("换应用名（resources.arsc）");
            ZipIo.Entry arscEntry = official.find("resources.arsc");
            if (arscEntry == null) {
                throw new IOException("官方包里没有 resources.arsc");
            }
            ResourceName.Result arsc = ResourceName.patch(official.read(arscEntry), "KARDS", "RARDS");
            result.nameReplaced = arsc.changed;
            if (arsc.note != null && !arsc.note.isEmpty()) {
                result.steps.add(arsc.note);
            }

            progress.step("换图标");
            Map<String, byte[]> replacements = new LinkedHashMap<>();
            replacements.put("AndroidManifest.xml", patchedManifest);
            replacements.put("resources.arsc", arsc.data);
            if (RardsBuild.ICON_ENTRIES != null) {
                for (String name : RardsBuild.ICON_ENTRIES) {
                    ZipIo.Entry mine = self.find(name);
                    ZipIo.Entry theirs = official.find(name);
                    if (mine != null && theirs != null) {
                        replacements.put(name, self.read(mine));
                        result.iconReplaced = true;
                    }
                }
            }
            if (!result.iconReplaced) {
                result.steps.add("官方包的图标条目名变了，这次没换图标（还是官方那张）");
            }

            progress.step("找我们的 dex");
            Dex dex = findOurDex(self);
            String dexName = nextDexName(official);
            result.dexName = dexName;

            progress.step("重打包（不重新压缩，1.2 GB 走磁盘速度）");
            try (ZipIo.Writer writer = new ZipIo.Writer(unsigned)) {
                for (ZipIo.Entry entry : official.entries) {
                    if (SIGNATURE_ENTRY.matcher(entry.name).matches()) {
                        continue;                       // 旧签名一律丢掉
                    }
                    if (replacements.containsKey(entry.name)) {
                        continue;                       // 稍后写我们改过的版本
                    }
                    if (isOurEntry(entry.name)) {
                        continue;                       // 我们的文件以当前包为准
                    }
                    if (entry.name.equals(dex.name)) {
                        continue;                       // 我们的 dex 改名后重新加
                    }
                    writer.copy(official, entry);
                }

                writer.add("AndroidManifest.xml", patchedManifest, true);
                writer.add("resources.arsc", arsc.data, false);
                for (Map.Entry<String, byte[]> replacement : replacements.entrySet()) {
                    if ("AndroidManifest.xml".equals(replacement.getKey())
                            || "resources.arsc".equals(replacement.getKey())) {
                        continue;
                    }
                    writer.add(replacement.getKey(), replacement.getValue(), true);
                }

                for (ZipIo.Entry entry : self.entries) {
                    if (!isOurEntry(entry.name)) {
                        continue;
                    }
                    if (entry.name.equals(dex.name)) {
                        continue;
                    }
                    writer.copyAs(self, entry, entry.name);
                }
                writer.add(dexName, dex.data, true);
            }

            progress.step("签名（v2 + v3，testkey）");
            signApk(unsigned, outApk, key);

            progress.step("验证签名");
            ApkVerifier.Result verified = new ApkVerifier.Builder(outApk).build().verify();
            if (!verified.isVerified()) {
                throw new IOException("签出来的包没通过验证：" + verified.getErrors());
            }

            result.apk = outApk;
            result.size = outApk.length();
            return result;
        } finally {
            if (official != null) {
                try {
                    official.close();
                } catch (Exception ignored) {
                    // ignore
                }
            }
            if (self != null) {
                try {
                    self.close();
                } catch (Exception ignored) {
                    // ignore
                }
            }
            if (unsigned.exists() && !unsigned.delete()) {
                // 删不掉就留着，下次启动清理
            }
        }
    }

    // ==================== 清单 ====================

    /**
     * 把官方清单改成 RARDS 形态。每一步都是幂等的：已经在的不会重复加。
     */
    private static byte[] patchManifest(byte[] manifest, Progress progress) throws Exception {
        byte[] m = manifest;
        String oldPackage = AxmlEdit.manifestPackage(m);
        if (oldPackage == null || oldPackage.isEmpty()) {
            throw new IOException("清单里没有 package 属性");
        }

        if (!OUR_PACKAGE.equals(oldPackage)) {
            progress.step("  包名 " + oldPackage + " → " + OUR_PACKAGE);
            m = AxmlEdit.editManifest(m, OUR_PACKAGE, LAUNCHER_ACTIVITY, APP_LABEL, OFFICIAL_SPLASH);

            // 跟着包名走的字符串（权限 / provider authority）也要改，否则和官方原包
            // 同时安装会 DUPLICATE_PERMISSION / DUPLICATE_PROVIDER_AUTHORITY。
            // 组件类名一个都不能动：dex 里的类名还是老的。
            Set<String> components = new LinkedHashSet<>(AxmlEdit.componentClassNames(m));
            List<String> strings = AxmlEdit.strings(m);
            String prefix = oldPackage + ".";
            Map<String, String> renamed = new LinkedHashMap<>();
            for (String value : strings) {
                if (value != null && value.startsWith(prefix) && !components.contains(value)) {
                    renamed.put(value, OUR_PACKAGE + value.substring(oldPackage.length()));
                }
            }
            if (!renamed.isEmpty()) {
                m = AxmlEdit.replaceStrings(m, renamed);
                progress.step("  跟着包名改名 " + renamed.size() + " 个字符串（权限 / authority）");
            }
        }

        // 「打开方式」：带 MIME 的一条 + 不带 MIME 的一条（无类型 intent 靠后一条）
        m = AxmlEdit.addIntentFilter(m, LAUNCHER_ACTIVITY,
                new String[]{VIEW_ACTION},
                new String[]{DEFAULT_CATEGORY, BROWSABLE_CATEGORY},
                new String[]{"*/*"}, new String[]{"file", "content"});
        m = AxmlEdit.addIntentFilter(m, LAUNCHER_ACTIVITY,
                new String[]{VIEW_ACTION},
                new String[]{DEFAULT_CATEGORY},
                null, new String[]{"file", "content"});
        // 「分享到 RARDS」
        m = AxmlEdit.addIntentFilter(m, LAUNCHER_ACTIVITY,
                new String[]{SEND_ACTION},
                new String[]{DEFAULT_CATEGORY},
                new String[]{"*/*"}, null);

        Map<String, Object> launcherAttrs = new LinkedHashMap<>();
        launcherAttrs.put("process", LAUNCHER_PROCESS);
        launcherAttrs.put("configChanges", Integer.valueOf(CONFIG_CHANGES));
        m = AxmlEdit.setActivityAttrs(m, LAUNCHER_ACTIVITY, launcherAttrs);

        Map<String, Object> bootstrapAttrs = new LinkedHashMap<>();
        bootstrapAttrs.put("exported", Boolean.FALSE);
        m = AxmlEdit.addActivity(m, BOOTSTRAP_ACTIVITY, bootstrapAttrs);

        // 端内安装新包要这个权限；官方清单里没有，得自己加
        m = AxmlEdit.addPermission(m, INSTALL_PERMISSION);
        return m;
    }

    // ==================== 我们的 / 别人的 ====================

    /**
     * 从当前 APK 里读我们自己的东西（不重复打包，和 APK 同版本）。
     *
     * <p>白名单是刻意的：当前包里也有官方旧版的 assets，全抄会把旧版游戏资源
     * 带进新包（新官方包删掉的东西又活过来了）。
     */
    private static boolean isOurEntry(String name) {
        if (name == null) {
            return false;
        }
        if (name.startsWith("assets/niko/") || name.startsWith("assets/sign/")) {
            return true;
        }
        if ("assets/manager.html".equals(name)
                || "assets/loading.html".equals(name)
                || "assets/changelog.json".equals(name)
                || "assets/text".equals(name)
                || "assets/mono.ttf".equals(name)
                || "assets/picture1.png".equals(name)
                || "assets/picture2.png".equals(name)
                || "assets/sample-bundle.xip".equals(name)
                || "assets/video.mp4".equals(name)
                || "assets/icon/rards.png".equals(name)) {
            return true;
        }
        if ("lib/arm64-v8a/libkmod.so".equals(name)
                || "lib/arm64-v8a/libkmodcore.so".equals(name)) {
            return true;
        }
        return false;
    }

    static final class Dex {
        String name;
        byte[] data;
    }

    /** 找当前包里那个带 RARDS 类的 dex（不依赖文件名，官方以后加了 classes2.dex 也不会认错） */
    private static Dex findOurDex(ZipIo self) throws IOException {
        byte[] marker = "Lcom/xuewu/xards/ModManagerActivity;".getBytes("UTF-8");
        Dex fallback = null;
        for (ZipIo.Entry entry : self.entries) {
            if (!DEX_ENTRY.matcher(entry.name).matches()) {
                continue;
            }
            if (fallback == null || entry.name.length() > fallback.name.length()) {
                Dex candidate = new Dex();
                candidate.name = entry.name;
                fallback = candidate;
            }
            if (contains(self, entry, marker)) {
                Dex found = new Dex();
                found.name = entry.name;
                found.data = self.read(entry);
                return found;
            }
        }
        if (fallback != null) {
            fallback.data = self.read(self.find(fallback.name));
            return fallback;
        }
        throw new IOException("当前包里找不到我们的 dex（classes*.dex）");
    }

    /** 官方包里已有 classes.dex..classesN.dex，我们的 dex 顺延到 N+1 */
    private static String nextDexName(ZipIo official) {
        int max = 1;
        for (ZipIo.Entry entry : official.entries) {
            java.util.regex.Matcher m = DEX_ENTRY.matcher(entry.name);
            if (!m.matches()) {
                continue;
            }
            String digits = m.group(1);
            int index = (digits == null || digits.isEmpty()) ? 1 : parseIntSafe(digits);
            if (index > max) {
                max = index;
            }
        }
        return "classes" + (max + 1) + ".dex";
    }

    private static int parseIntSafe(String s) {
        try {
            return Integer.parseInt(s);
        } catch (Exception e) {
            return 1;
        }
    }

    /** 流式看条目里有没有一段字节（dex 里的类描述符） */
    private static boolean contains(ZipIo zip, ZipIo.Entry entry, final byte[] marker)
            throws IOException {
        final boolean[] found = {false};
        final byte[] carry = new byte[Math.max(0, marker.length - 1)];
        final int[] carryLen = {0};
        zip.stream(entry, new ZipIo.Sink() {
            @Override
            public void write(byte[] buf, int len) {
                if (found[0]) {
                    return;
                }
                // 简单做法：把上一块的尾巴接在前面再找
                byte[] joined = new byte[carryLen[0] + len];
                System.arraycopy(carry, 0, joined, 0, carryLen[0]);
                System.arraycopy(buf, 0, joined, carryLen[0], len);
                if (indexOf(joined, marker) >= 0) {
                    found[0] = true;
                    return;
                }
                int keep = Math.min(carry.length, joined.length);
                System.arraycopy(joined, joined.length - keep, carry, 0, keep);
                carryLen[0] = keep;
            }
        });
        return found[0];
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= haystack.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    // ==================== 签名 ====================

    /** 签名（注入和自更新小包共用；输入必须已经按 zipalign -p 4 排好） */
    static void signApk(File in, File out, SigningKey key) throws Exception {
        ApkSigner.SignerConfig signerConfig = new ApkSigner.SignerConfig.Builder(
                "RARDS", key.key, Collections.singletonList(key.cert)).build();
        ApkSigner signer = new ApkSigner.Builder(Collections.singletonList(signerConfig))
                .setInputApk(in)
                .setOutputApk(out)
                .setMinSdkVersion(28)
                .setV1SigningEnabled(false)     // minSdk 28：v2 就够了，v1 还会让包变大
                .setV2SigningEnabled(true)
                .setV3SigningEnabled(true)
                // 输入已经是按 zipalign -p 4 排好的（STORE 4 字节、.so 4096 字节）。
                // 不锁住的话 apksig 会按自己的规则重排，.so 的页面边界就没了
                // （extractNativeLibs=false 的包会因此装不上）。
                .setAlignmentPreserved(true)
                .build();
        signer.sign();
    }
}
