package com.xuewu.xards;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * {@link AxmlEdit} 的桌面自测：完全脱离 Android（只用 JDK），在电脑上跑一遍
 * RARDS 出包时改清单的完整序列，并把产物和 Python 参考实现（tools/axml.py）逐字节比对。
 *
 * <p>流程（对应桌面流水线 tools/inject.py → tools/patch-manifest.py）：
 * <ol>
 *   <li>用 {@link ZipFile} 从 kards.apk 里读出官方 {@code AndroidManifest.xml}；</li>
 *   <li>{@code editManifest}：改包名 + 首位插启动器 + 摘掉 SplashActivity 的 MAIN/LAUNCHER；</li>
 *   <li>{@code replaceStrings}：权限名 / provider authority 跟着包名改（组件类名不动）；</li>
 *   <li>{@code addIntentFilter} ×3：VIEW（带 MIME）、VIEW（无 MIME）、SEND；</li>
 *   <li>{@code setActivityAttrs}：启动器 {@code process=":launcher"}；</li>
 *   <li>{@code addActivity}：插入游戏进程入口 BootstrapActivity（exported=false）；</li>
 *   <li>{@code addPermission}：补 REQUEST_INSTALL_PACKAGES；</li>
 *   <li>写 {@code temp/axml-java/AndroidManifest.xml}（最终产物）和两个中间态；</li>
 *   <li>和 {@code temp/axml-java/manifest-ref*.xml}（Python 参考）逐字节比对；</li>
 *   <li>{@code describe()} 自检 + 幂等检查 + 坏输入必须抛 IOException；</li>
 *   <li>再加测一份 **UTF-8 字符串池** 的清单（官方清单是 UTF-16 池，两种都要能改）。</li>
 * </ol>
 *
 * <p>用法（在仓库根目录；参考产物用 tools/javatest/make_reference.py 生成，
 * 它需要先跑 tools/inject.py + tools/patch-manifest.py 得到参考清单）：
 * <pre>
 *   &amp; 'E:\ads\jbr\bin\javac.exe' --release 8 -encoding UTF-8 -nowarn `
 *       -cp 'E:\Android\Sdk\platforms\android-35\android.jar' -d temp\axml-javac `
 *       src\com\xuewu\xards\AxmlEdit.java
 *   &amp; 'E:\ads\jbr\bin\javac.exe' --release 8 -encoding UTF-8 -nowarn `
 *       -cp temp\axml-javac -d temp\axml-javac tools\javatest\AxmlEditTest.java
 *   &amp; 'E:\ads\jbr\bin\java.exe' '-Dfile.encoding=UTF-8' -cp temp\axml-javac `
 *       com.xuewu.xards.AxmlEditTest
 * </pre>
 *
 * <p>aapt2 那一半（两份 APK 的 xmltree 归一化对比）见 tools/javatest/normalize_aapt2.py。
 */
public final class AxmlEditTest {

    private static final String MANIFEST_ENTRY = "AndroidManifest.xml";

    // RARDS 出包参数（与 tools/inject.py / tools/patch-manifest.py 的默认值一致）
    private static final String PACKAGE = "com.xuewu.xards";
    private static final String ACTIVITY = "com.xuewu.xards.ModManagerActivity";
    private static final String LABEL = "RARDS";
    private static final String SPLASH = "com.epicgames.unreal.SplashActivity";
    private static final String BOOTSTRAP = "com.xuewu.xards.BootstrapActivity";
    private static final String OLD_PACKAGE = "com.android1939.kardsapk";
    private static final String LAUNCHER_PROCESS = ":launcher";
    private static final String INSTALL_PERMISSION =
            "android.permission.REQUEST_INSTALL_PACKAGES";

    private static final String VIEW = "android.intent.action.VIEW";
    private static final String SEND = "android.intent.action.SEND";
    private static final String DEFAULT_CATEGORY = "android.intent.category.DEFAULT";
    private static final String BROWSABLE_CATEGORY = "android.intent.category.BROWSABLE";

    private static int checks;
    private static int failures;

    private AxmlEditTest() {
    }

    public static void main(String[] args) throws Exception {
        File root = new File(args.length > 0 ? args[0] : ".");
        File outDir = new File(root, "temp/axml-java");
        ensureDirectory(outDir);
        System.out.println("AxmlEdit 桌面自测 · 仓库根目录 = " + root.getCanonicalPath());

        // ---------------- 0. 读官方清单（ZipFile + 字节流） ----------------
        File apk = firstExisting(root, "kards.apk", "build/axml-test/kards-axml-test.apk");
        byte[] official;
        if (apk != null) {
            official = readManifestFromApk(apk);
            System.out.println("[src] " + apk.getPath() + " → " + official.length
                    + " 字节（java.util.zip.ZipFile 读 " + MANIFEST_ENTRY + "）");
        } else {
            File raw = new File(root, "build/axml-test/official-AndroidManifest.xml");
            official = readFile(raw);
            System.out.println("[src] " + raw.getPath() + " → " + official.length + " 字节");
        }
        check(official.length > 0, "读到官方清单", official.length + " 字节");

        String before = AxmlEdit.describe(official);
        String oldPackage = jsonString(before, "package");
        System.out.println("[describe 官方] package=" + oldPackage
                + "，versionName=" + jsonString(before, "versionName")
                + "，launcherActivity=" + jsonString(before, "launcherActivity"));
        check(OLD_PACKAGE.equals(oldPackage), "官方包名是 " + OLD_PACKAGE, String.valueOf(oldPackage));

        // ---------------- 1. editManifest ----------------
        byte[] stage1 = AxmlEdit.editManifest(official, PACKAGE, ACTIVITY, LABEL, SPLASH);
        System.out.println("[1] editManifest: " + official.length + " → " + stage1.length + " 字节");
        check(stage1.length != official.length, "editManifest 改了字节", "");
        writeFile(new File(outDir, "manifest-stage1-java.xml"), stage1);
        compareWithReference("editManifest 与 Python 参考逐字节一致",
                stage1, new File(outDir, "manifest-ref0.xml"));

        // ---------------- 2. replaceStrings（跟着包名改的权限名 / authority） ----------------
        Set<String> componentClasses = AxmlEdit.componentClassNames(stage1);
        System.out.println("[2] 组件类名 " + componentClasses.size() + " 个（改包名时不能动）");
        Map<String, String> rename = new LinkedHashMap<>();
        for (String value : AxmlEdit.strings(stage1)) {
            if (!value.startsWith(oldPackage + ".")) {
                continue;
            }
            if (componentClasses.contains(value)) {
                continue;
            }
            rename.put(value, PACKAGE + value.substring(oldPackage.length()));
        }
        for (Map.Entry<String, String> entry : rename.entrySet()) {
            System.out.println("      " + entry.getKey() + " → " + entry.getValue());
        }
        byte[] stage2 = AxmlEdit.replaceStrings(stage1, rename);
        System.out.println("[2] replaceStrings(" + rename.size() + " 项): "
                + stage1.length + " → " + stage2.length + " 字节");
        check(!rename.isEmpty(), "有跟着包名改名的字符串", rename.size() + " 个");
        check(AxmlEdit.replaceStrings(stage2, rename) == stage2,
                "replaceStrings 幂等（第二次原样返回入参）", "");
        compareWithReference("replaceStrings 与 Python 参考（inject.py 产物）逐字节一致",
                stage2, new File(outDir, "manifest-ref1.xml"));

        // ---------------- 3. 三个 intent-filter（打开方式 + 分享） ----------------
        byte[] stage3 = AxmlEdit.addIntentFilter(stage2, ACTIVITY,
                new String[]{VIEW}, new String[]{DEFAULT_CATEGORY, BROWSABLE_CATEGORY},
                new String[]{"*/*"}, new String[]{"file", "content"});
        check(stage3 != stage2, "加了 VIEW（带 MIME）filter",
                stage2.length + " → " + stage3.length);
        check(AxmlEdit.addIntentFilter(stage3, ACTIVITY,
                new String[]{VIEW}, new String[]{DEFAULT_CATEGORY, BROWSABLE_CATEGORY},
                new String[]{"*/*"}, new String[]{"file", "content"}) == stage3,
                "VIEW（带 MIME）幂等", "");

        byte[] stage4 = AxmlEdit.addIntentFilter(stage3, ACTIVITY,
                new String[]{VIEW}, new String[]{DEFAULT_CATEGORY},
                null, new String[]{"file", "content"});
        check(stage4 != stage3, "加了 VIEW（无 MIME）filter",
                stage3.length + " → " + stage4.length);
        check(AxmlEdit.addIntentFilter(stage4, ACTIVITY,
                new String[]{VIEW}, new String[]{DEFAULT_CATEGORY},
                null, new String[]{"file", "content"}) == stage4,
                "VIEW（无 MIME）幂等", "");

        byte[] stage5 = AxmlEdit.addIntentFilter(stage4, ACTIVITY,
                new String[]{SEND}, new String[]{DEFAULT_CATEGORY},
                new String[]{"*/*"}, null);
        check(stage5 != stage4, "加了 SEND filter", stage4.length + " → " + stage5.length);
        check(AxmlEdit.addIntentFilter(stage5, ACTIVITY,
                new String[]{SEND}, new String[]{DEFAULT_CATEGORY},
                new String[]{"*/*"}, null) == stage5, "SEND 幂等", "");

        // ---------------- 4. 启动器挪进 :launcher 进程 ----------------
        Map<String, Object> process = new LinkedHashMap<>();
        process.put("process", LAUNCHER_PROCESS);
        byte[] stage6 = AxmlEdit.setActivityAttrs(stage5, ACTIVITY, process);
        check(stage6 != stage5, "setActivityAttrs(process=\":launcher\")",
                stage5.length + " → " + stage6.length);
        // setActivityAttrs 每次都重建目标元素的起始块（内容可能一样，数组是新的），
        // 所以幂等按「内容相等」判断，不像上面几个「没变化就返回入参」的函数。
        check(Arrays.equals(AxmlEdit.setActivityAttrs(stage6, ACTIVITY, process), stage6),
                "setActivityAttrs 幂等（同样取值再设一次字节不变）", "");

        // ---------------- 5. 插入 BootstrapActivity ----------------
        Map<String, Object> bootstrapAttrs = new LinkedHashMap<>();
        bootstrapAttrs.put("exported", Boolean.FALSE);
        byte[] stage7 = AxmlEdit.addActivity(stage6, BOOTSTRAP, bootstrapAttrs);
        check(stage7 != stage6, "addActivity(" + BOOTSTRAP + ")",
                stage6.length + " → " + stage7.length);
        check(AxmlEdit.addActivity(stage7, BOOTSTRAP, bootstrapAttrs) == stage7,
                "addActivity 幂等", "");
        writeFile(new File(outDir, "manifest-stage2-java.xml"), stage7);

        // ---------------- 6. 补 REQUEST_INSTALL_PACKAGES ----------------
        byte[] stage8 = AxmlEdit.addPermission(stage7, INSTALL_PERMISSION);
        check(stage8 != stage7, "addPermission(" + INSTALL_PERMISSION + ")",
                stage7.length + " → " + stage8.length);
        check(AxmlEdit.addPermission(stage8, INSTALL_PERMISSION) == stage8,
                "addPermission 幂等", "");
        writeFile(new File(outDir, "AndroidManifest.xml"), stage8);
        System.out.println("[out] " + new File(outDir, "AndroidManifest.xml").getPath()
                + "（最终产物）");

        // ---------------- 7. 与 Python 参考逐字节比对 ----------------
        compareWithReference("patch 序列（VIEW/SEND/process/Bootstrap）与 Python 参考逐字节一致",
                stage7, new File(outDir, "manifest-ref.xml"));
        compareWithReference("最终产物（+uses-permission）与 Python 参考逐字节一致",
                stage8, new File(outDir, "manifest-ref2.xml"));

        // ---------------- 8. describe() 自检 ----------------
        String after = AxmlEdit.describe(stage8);
        System.out.println("[describe 产物] " + after);
        check(("\"package\":\"" + PACKAGE + "\"").equals(findPair(after, "package")),
                "describe: package=" + PACKAGE, "");
        check(("\"launcherActivity\":\"" + ACTIVITY + "\"").equals(findPair(after, "launcherActivity")),
                "describe: launcherActivity=" + ACTIVITY, "");
        check(after.contains("\"label\":\"" + LABEL + "\""), "describe: label=RARDS", "");
        check(after.contains("\"process\":\"" + LAUNCHER_PROCESS + "\""),
                "describe: 启动器 process=\":launcher\"", "");
        check(after.contains("\"name\":\"" + BOOTSTRAP + "\",\"label\":null,\"process\":null"),
                "describe: BootstrapActivity 没有 process", "");
        check(after.contains("\"exported\":false"),
                "describe: BootstrapActivity exported=false", "");
        check(after.contains("\"launcher\":true") && !after.contains("\"launcher\":true,\"filters\":2,"),
                "describe: 只有启动器带 MAIN/LAUNCHER", "");
        check(countOccurrences(after, "\"launcher\":true") == 1,
                "describe: launcher=true 只有一个",
                countOccurrences(after, "\"launcher\":true") + " 个");
        check(after.contains("\"filters\":4"),
                "describe: 启动器有 4 个 intent-filter（MAIN+VIEW+VIEW+SEND）", "");
        check(after.contains("\"" + INSTALL_PERMISSION + "\""),
                "describe: 权限列表里有 REQUEST_INSTALL_PACKAGES", "");

        // ---------------- 9. 坏输入必须抛 IOException（不许产出坏包） ----------------
        expectFailure("空数组", new byte[0]);
        expectFailure("不是 AXML 的文本", "not an axml at all".getBytes("UTF-8"));
        expectFailure("截断到 256 字节", Arrays.copyOf(official, 0x100));

        // 根块 size 与文件长度不一致（截断 / 尾部拼了东西的典型症状）
        byte[] wrongRootSize = official.clone();
        putU32(wrongRootSize, 4, official.length - 4);
        expectFailure("根块 size 与文件长度不一致", wrongRootSize);

        // 结束标签名字对不上（元素嵌套写坏 / 块被移动过的典型症状）
        byte[] brokenEndTag = breakFirstEndTag(official);
        if (brokenEndTag != null) {
            expectFailure("结束标签与起始元素名字不一致", brokenEndTag);
        } else {
            System.out.println("[skip] 造不出结束标签损坏的样本");
        }

        // 结构合法但内容不符预期（没有 SplashActivity）也要报错，而不是瞎改
        try {
            AxmlEdit.editManifest(stage8, PACKAGE, ACTIVITY, LABEL, SPLASH);
            check(false, "重复 editManifest 被拒绝", "没有抛异常");
        } catch (IOException e) {
            check(true, "重复 editManifest 被拒绝（找不到 MAIN/LAUNCHER）",
                    "IOException: " + e.getMessage());
        }

        // ---------------- 10. 加测：UTF-8 字符串池 ----------------
        runUtf8Case(root, outDir);

        System.out.println();
        System.out.println(checks + " 条断言通过， " + failures + " 条失败");
        if (failures > 0) {
            System.exit(1);
        }
    }

    // ------------------------------------------------------------------
    // UTF-8 字符串池变体
    // ------------------------------------------------------------------

    /**
     * 官方清单的池是 UTF-16LE，但不少工具（以及 aapt2 编普通 XML）产出 UTF-8 池。
     * 这里拿 tools/axml_test.py 生成的 UTF-8 池清单再跑一遍改名 + patch 序列，
     * 和 Python 参考比对，验证两条编码分支都能改。
     */
    private static void runUtf8Case(File root, File outDir) throws Exception {
        File input = new File(root, "build/axml-test/edited-utf8-AndroidManifest.xml");
        if (!input.isFile()) {
            System.out.println("[skip] 没有 " + input.getPath()
                    + "（先跑 python tools/axml_test.py 生成 UTF-8 池变体）");
            return;
        }
        byte[] data = readFile(input);
        System.out.println("\n[UTF-8] " + input.getPath() + " → " + data.length + " 字节");

        Set<String> classes = AxmlEdit.componentClassNames(data);
        Map<String, String> rename = new LinkedHashMap<>();
        for (String value : AxmlEdit.strings(data)) {
            if (!value.startsWith(OLD_PACKAGE + ".") || classes.contains(value)) {
                continue;
            }
            rename.put(value, PACKAGE + value.substring(OLD_PACKAGE.length()));
        }
        byte[] renamed = AxmlEdit.replaceStrings(data, rename);
        check(renamed != data, "UTF-8 池：replaceStrings 成功",
                data.length + " → " + renamed.length + " 字节");
        writeFile(new File(outDir, "manifest-utf8-stage1-java.xml"), renamed);
        compareWithReference("UTF-8 池：replaceStrings 与 Python 参考一致",
                renamed, new File(outDir, "manifest-utf8-ref-rename.xml"));

        // patch 序列：VIEW（带 MIME）→ VIEW（无 MIME）→ SEND → process → Bootstrap
        byte[] patched = AxmlEdit.addIntentFilter(renamed, ACTIVITY,
                new String[]{VIEW}, new String[]{DEFAULT_CATEGORY, BROWSABLE_CATEGORY},
                new String[]{"*/*"}, new String[]{"file", "content"});
        patched = AxmlEdit.addIntentFilter(patched, ACTIVITY,
                new String[]{VIEW}, new String[]{DEFAULT_CATEGORY},
                null, new String[]{"file", "content"});
        patched = AxmlEdit.addIntentFilter(patched, ACTIVITY,
                new String[]{SEND}, new String[]{DEFAULT_CATEGORY},
                new String[]{"*/*"}, null);
        Map<String, Object> process = new LinkedHashMap<>();
        process.put("process", LAUNCHER_PROCESS);
        patched = AxmlEdit.setActivityAttrs(patched, ACTIVITY, process);
        Map<String, Object> bootstrapAttrs = new LinkedHashMap<>();
        bootstrapAttrs.put("exported", Boolean.FALSE);
        patched = AxmlEdit.addActivity(patched, BOOTSTRAP, bootstrapAttrs);
        writeFile(new File(outDir, "manifest-utf8-stage2-java.xml"), patched);
        compareWithReference("UTF-8 池：patch 序列与 Python 参考一致",
                patched, new File(outDir, "manifest-utf8-ref-patched.xml"));
        String json = AxmlEdit.describe(patched);
        check(json.contains("\"process\":\":launcher\"") && json.contains(BOOTSTRAP),
                "UTF-8 池：describe 认出 process 和 BootstrapActivity", "");
    }

    // ------------------------------------------------------------------
    // 断言 / 文件小工具
    // ------------------------------------------------------------------

    private static void check(boolean ok, String title, String detail) {
        checks++;
        if (!ok) {
            failures++;
        }
        System.out.println("[" + (ok ? "ok" : "FAIL") + "] " + title
                + (detail != null && !detail.isEmpty() ? "  —  " + detail : ""));
    }

    /** 和 Python 参考文件逐字节比对；不一致时打印首个差异，便于定位。 */
    private static void compareWithReference(String title, byte[] data, File refFile)
            throws IOException {
        if (!refFile.isFile()) {
            check(false, title, "参考文件不存在：" + refFile.getPath()
                    + "（先跑 python tools/javatest/make_reference.py）");
            return;
        }
        byte[] ref = readFile(refFile);
        boolean same = Arrays.equals(data, ref);
        check(same, title, same ? (data.length + " 字节，逐字节相同")
                : ("java " + data.length + " / python " + ref.length + "，" + diffInfo(data, ref)));
    }

    private static String diffInfo(byte[] a, byte[] b) {
        int common = Math.min(a.length, b.length);
        for (int i = 0; i < common; i++) {
            if (a[i] != b[i]) {
                return "首个不同 @0x" + Integer.toHexString(i)
                        + "（java 0x" + hexByte(a[i]) + " / python 0x" + hexByte(b[i]) + "）";
            }
        }
        return "前 " + common + " 字节相同，长度不同";
    }

    private static String hexByte(byte value) {
        String text = Integer.toHexString(value & 0xFF);
        return text.length() < 2 ? "0" + text : text;
    }

    private static void expectFailure(String title, byte[] bad) {
        try {
            AxmlEdit.editManifest(bad, PACKAGE, ACTIVITY, LABEL, SPLASH);
            check(false, "坏输入被拒绝（" + title + "）", "没有抛异常");
        } catch (IOException e) {
            check(true, "坏输入被拒绝（" + title + "）", "IOException: " + e.getMessage());
        }
    }

    /**
     * 造一个「结束标签名字对不上」的样本：把文件里第一个结束元素块的 name 下标换成
     * 另一个内容不同的合法下标，用来验证 parse 的元素嵌套 / 标签名检查真的会拦。
     * 返回 null 表示没找到可替换的下标。
     */
    private static byte[] breakFirstEndTag(byte[] data) throws IOException {
        List<String> pool = AxmlEdit.strings(data);
        int offset = 8;
        while (offset + 8 <= data.length) {
            int type = readU16(data, offset);
            int size = readU32(data, offset + 4);
            if (size < 8) {
                return null;
            }
            if (type == 0x0103) {                       // 结束元素块
                int nameIndex = readU32(data, offset + 20);
                int other = -1;
                for (int i = 0; i < pool.size(); i++) {
                    if (!pool.get(i).equals(pool.get(nameIndex))) {
                        other = i;
                        break;
                    }
                }
                if (other < 0) {
                    return null;
                }
                byte[] copy = data.clone();
                putU32(copy, offset + 20, other);
                return copy;
            }
            offset += size;
        }
        return null;
    }

    private static int readU16(byte[] data, int offset) {
        return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8);
    }

    private static int readU32(byte[] data, int offset) {
        return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8)
                | ((data[offset + 2] & 0xFF) << 16) | ((data[offset + 3] & 0xFF) << 24);
    }

    private static void putU32(byte[] data, int offset, int value) {
        data[offset] = (byte) (value & 0xFF);
        data[offset + 1] = (byte) ((value >>> 8) & 0xFF);
        data[offset + 2] = (byte) ((value >>> 16) & 0xFF);
        data[offset + 3] = (byte) ((value >>> 24) & 0xFF);
    }

    // describe() 的 JSON 是按固定格式手写的，这里做最朴素的取值（只用于自测）
    private static String jsonString(String json, String field) {
        String needle = "\"" + field + "\":";
        int at = json.indexOf(needle);
        if (at < 0) {
            return null;
        }
        int i = at + needle.length();
        if (!json.startsWith("\"", i)) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        i++;
        boolean escaped = false;
        while (i < json.length()) {
            char c = json.charAt(i++);
            if (escaped) {
                sb.append(c);
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == '"') {
                break;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String findPair(String json, String field) {
        int at = json.indexOf("\"" + field + "\":");
        if (at < 0) {
            return "";
        }
        int end = json.indexOf(',', at);
        if (end < 0) {
            end = json.length();
        }
        return json.substring(at, end);
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int at = text.indexOf(needle);
        while (at >= 0) {
            count++;
            at = text.indexOf(needle, at + needle.length());
        }
        return count;
    }

    private static File firstExisting(File root, String... paths) {
        for (String path : paths) {
            File file = new File(root, path);
            if (file.isFile()) {
                return file;
            }
        }
        return null;
    }

    private static byte[] readManifestFromApk(File apk) throws IOException {
        ZipFile zip = new ZipFile(apk);
        try {
            ZipEntry entry = zip.getEntry(MANIFEST_ENTRY);
            if (entry == null) {
                throw new IOException("APK 里没有 " + MANIFEST_ENTRY + "：" + apk.getPath());
            }
            InputStream in = zip.getInputStream(entry);
            try {
                return readAll(in);
            } finally {
                in.close();
            }
        } finally {
            zip.close();
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
        byte[] buffer = new byte[8192];
        int n;
        while ((n = in.read(buffer)) > 0) {
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }

    private static byte[] readFile(File file) throws IOException {
        InputStream in = new FileInputStream(file);
        try {
            return readAll(in);
        } finally {
            in.close();
        }
    }

    private static void writeFile(File file, byte[] data) throws IOException {
        OutputStream out = new FileOutputStream(file);
        try {
            out.write(data);
        } finally {
            out.close();
        }
    }

    private static void ensureDirectory(File dir) throws IOException {
        if (dir.isDirectory()) {
            return;
        }
        if (!dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("建不了目录：" + dir.getPath());
        }
    }
}
