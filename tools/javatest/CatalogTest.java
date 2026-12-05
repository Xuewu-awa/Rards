package com.xuewu.xards;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@link Catalog} 的桌面测试（`tools/javatest`，不进 APK）。
 *
 * <p>不需要 org.json、不需要 android.jar、不需要 JUnit：Catalog 自己实现了 JSON，
 * 这个测试为了读结果又写了一份更小的解析器（只在测试里用，故意的：一行依赖都不加）。
 *
 * <p>跑法（在仓库根目录）：
 *
 * <pre>
 * javac --release 8 -encoding UTF-8 -d temp/catalog-javac \
 *       src/com/xuewu/xards/Catalog.java tools/javatest/CatalogTest.java
 * java -cp temp/catalog-javac com.xuewu.xards.CatalogTest
 * </pre>
 *
 * <p>测四件事：
 *
 * <ol>
 *   <li><b>规整规则</b>（离线）：相对地址怎么拼、blocked 怎么下架、没校验值的版本怎么丢、
 *       重复 id 谁赢、schema 不对怎么报；</li>
 *   <li><b>取真索引</b>：{@code count} / 第一个模组的 id 和名字 / 版本数 / 绝对 https 地址，
 *       顺便把返回的 JSON 原样写到 {@code temp/catalog.json} 给 python 再验一遍；</li>
 *   <li><b>下真包</b>：拿索引里最小的版本下到 {@code temp/catalog-dl/a.kmod}，
 *       比大小、比 SHA-256；再用一个错的 sha256 下一次，要求 {@code ok:false} 且文件被删掉；</li>
 *   <li><b>取消</b>：下最大的那个包，200ms 内从主线程 {@link Catalog#cancel()}，
 *       要求 {@code cancelled:true} 且不留文件。</li>
 * </ol>
 *
 * <p>有失败会以退出码 1 结束，方便塞进脚本。
 */
public final class CatalogTest {

    /** 显式 UTF-8 输出：Windows 控制台默认按代码页走，中文会花。 */
    private static final PrintStream OUT = utf8Out();

    private static int passed;
    private static int failed;

    private CatalogTest() {
    }

    private static PrintStream utf8Out() {
        try {
            return new PrintStream(new FileOutputStream(FileDescriptor.out), true, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            return System.out;      // 不可能发生：UTF-8 是 JDK 必须实现的
        }
    }

    public static void main(String[] args) throws Exception {
        File temp = new File("temp");
        File cache = new File(temp, "catalog-dl");
        mkdirs(temp);
        mkdirs(cache);

        OUT.println("== CatalogTest: RARDS kmod 目录客户端 ==");
        OUT.println();

        rules();
        guards();

        String catalogue = live(cache, temp);
        if (catalogue != null) {
            downloadLive(cache, catalogue);
            tamper(cache, catalogue);
            cancelLive(cache, catalogue);
        }

        OUT.println();
        OUT.println("== " + passed + " 通过 / " + failed + " 失败 ==");
        OUT.flush();
        if (failed > 0) {
            System.exit(1);
        }
    }

    // ── 1. 规整规则（离线） ─────────────────────────────────────────────────

    private static void rules() {
        OUT.println("-- 规整规则（假索引，不联网）--");
        String base = "https://raw.githubusercontent.com/o/idx/main/index.json";
        String h1 = repeat("a", 64);
        String h2 = repeat("b", 64);
        String h3 = repeat("c", 64);
        String h4 = repeat("d", 64);
        String h5 = repeat("e", 64);
        String h6 = repeat("f", 64);
        String h7 = repeat("1", 64);
        String h8 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

        String index = "{"
                + "\"schema\":1,"
                + "\"generated\":\"2026-12-05T03:32:18Z\","
                + "\"blocked\":[\"blocked_mod\",\"ghost_mod\"],"
                + "\"mods\":["
                + "{\"id\":\"good_mod\",\"name\":\"好模组\",\"author\":\"某作者\","
                + "\"description\":\"说明\",\"repo\":\"https://github.com/o/r\","
                + "\"icon\":\"icons/good.png\",\"cover\":\"https://cdn.example.com/cover.jpg\","
                + "\"stars\":7,\"downloads\":42,\"updated\":\"2026-11-26\",\"versions\":["
                + "{\"version\":\"1.0.0\",\"url\":\"packages/good-1.0.0.kmod\",\"sha256\":\"" + h1 + "\","
                + "\"size\":123,\"published\":\"2026-11-26\",\"platforms\":[\"Android\",\"Windows\"],"
                + "\"native\":true,\"paks\":true,\"permissions\":[\"files.read\"],"
                + "\"depends\":[\"kmod>=0.4.0\"],\"downloads\":9},"
                // 校验值不够 64 位 → 丢
                + "{\"version\":\"0.9.0\",\"url\":\"packages/bad-sha.kmod\",\"sha256\":\"abc\",\"size\":1},"
                // 绝对路径 → 丢
                + "{\"version\":\"0.8.0\",\"url\":\"/abs/x.kmod\",\"sha256\":\"" + h2 + "\"},"
                // .. 往上跳 → 丢
                + "{\"version\":\"0.7.0\",\"url\":\"../up.kmod\",\"sha256\":\"" + h3 + "\"},"
                // 非 https → 丢
                + "{\"version\":\"0.6.0\",\"url\":\"http://insecure.example/x.kmod\",\"sha256\":\"" + h4 + "\"},"
                // 空地址 → 丢
                + "{\"version\":\"0.5.0\",\"url\":\"\",\"sha256\":\"" + h5 + "\"},"
                // 64 位但不是十六进制 → 丢
                + "{\"version\":\"0.4.0\",\"url\":\"packages/not-hex.kmod\",\"sha256\":\"" + repeat("z", 64) + "\"}"
                + "]},"
                // id 不合法 → 整条跳过
                + "{\"id\":\"Bad Id\",\"name\":\"坏 id\",\"versions\":[{\"version\":\"1\",\"url\":\"x.kmod\",\"sha256\":\"" + h6 + "\"}]},"
                // 重复 id → 第一条赢（这条的 9.9.9 不该出现）
                + "{\"id\":\"good_mod\",\"name\":\"重复的\",\"versions\":[{\"version\":\"9.9.9\",\"url\":\"dup.kmod\",\"sha256\":\"" + h7 + "\"}]},"
                // blocked → 下架
                + "{\"id\":\"blocked_mod\",\"name\":\"被下架\",\"versions\":[{\"version\":\"1.0\",\"url\":\"b.kmod\",\"sha256\":\"" + h8 + "\"}]},"
                // 一个版本都没有 → 整个模组丢
                + "{\"id\":\"no_versions\",\"name\":\"没有版本\",\"versions\":[]},"
                // 唯一的版本不合格 → 整个模组丢
                + "{\"id\":\"all_bad\",\"name\":\"全不合格\",\"versions\":[{\"url\":\"x.kmod\",\"sha256\":\"nope\"}]}"
                + "]}";

        Map<String, Object> got = obj(Catalog.normalize(index, base));
        check("schema=1 假索引返回 ok", Boolean.TRUE.equals(got.get("ok")), str(got.get("error")));
        check("count 只算留下来的模组（1 个）", num(got.get("count")) == 1, "count=" + num(got.get("count")));
        check("blocked 原样带出（2 个）", list(got.get("blocked")).size() == 2, "blocked=" + got.get("blocked"));
        check("errors 是空数组", list(got.get("errors")) != null && list(got.get("errors")).isEmpty(),
                "errors=" + got.get("errors"));
        check("source 原样回填", base.equals(str(got.get("source"))), "source=" + str(got.get("source")));

        List<Object> mods = list(got.get("mods"));
        Map<String, Object> mod = mods.isEmpty() ? new LinkedHashMap<String, Object>() : obj(mods.get(0));
        check("第一个模组是 good_mod（坏 id / 重复 / blocked 的都走了）",
                "good_mod".equals(str(mod.get("id"))), "id=" + str(mod.get("id")));
        check("name 保留", "好模组".equals(str(mod.get("name"))), "name=" + str(mod.get("name")));
        check("author / repo / updated 保留", "某作者".equals(str(mod.get("author")))
                && "https://github.com/o/r".equals(str(mod.get("repo")))
                && "2026-11-26".equals(str(mod.get("updated"))), mod.toString());
        check("downloads 是数字 42", num(mod.get("downloads")) == 42, "downloads=" + mod.get("downloads"));
        check("icon 相对索引目录解析",
                (base.substring(0, base.lastIndexOf('/') + 1) + "icons/good.png").equals(str(mod.get("icon"))),
                "icon=" + str(mod.get("icon")));
        check("cover 绝对 https 原样放行",
                "https://cdn.example.com/cover.jpg".equals(str(mod.get("cover"))), "cover=" + str(mod.get("cover")));

        List<Object> versions = list(mod.get("versions"));
        check("只剩 1 个合法版本（没有校验值的都丢了）", versions.size() == 1, "versions=" + versions.size());
        Map<String, Object> version = versions.isEmpty() ? new LinkedHashMap<String, Object>() : obj(versions.get(0));
        check("版本号 / sha256 / size 原样", "1.0.0".equals(str(version.get("version")))
                && h1.equals(str(version.get("sha256"))) && num(version.get("size")) == 123, version.toString());
        check("版本 url 相对索引目录解析", (base.substring(0, base.lastIndexOf('/') + 1)
                + "packages/good-1.0.0.kmod").equals(str(version.get("url"))), "url=" + str(version.get("url")));
        check("native / paks 是布尔 true",
                Boolean.TRUE.equals(version.get("native")) && Boolean.TRUE.equals(version.get("paks")),
                "native=" + version.get("native") + " paks=" + version.get("paks"));
        check("platforms / permissions / depends 是数组",
                list(version.get("platforms")).size() == 2 && list(version.get("permissions")).size() == 1
                        && list(version.get("depends")).size() == 1, version.toString());
        check("version downloads 是数字 9", num(version.get("downloads")) == 9,
                "downloads=" + version.get("downloads"));
        check("covered: 重复 id 的第二条名字没进来", !"重复的".equals(str(mod.get("name"))),
                "name=" + str(mod.get("name")));

        // schema 不是 1：一句固定的话，界面直接显示
        Map<String, Object> bad = obj(Catalog.normalize("{\"schema\":2,\"mods\":[]}", base));
        check("schema=2 报「索引格式版本不认识」",
                Boolean.FALSE.equals(bad.get("ok"))
                        && "索引格式版本不认识，请更新启动器".equals(str(bad.get("error"))),
                "error=" + str(bad.get("error")));
        // 没有 mods
        Map<String, Object> noMods = obj(Catalog.normalize("{\"schema\":1}", base));
        check("没有 mods 字段就报错", Boolean.FALSE.equals(noMods.get("ok"))
                && "索引里没有 mods".equals(str(noMods.get("error"))), "error=" + str(noMods.get("error")));
        // 坏 JSON / 空内容都不抛异常
        check("半截 JSON 不抛异常", Boolean.FALSE.equals(obj(Catalog.normalize("{", base)).get("ok")), "");
        check("空内容不抛异常", Boolean.FALSE.equals(obj(Catalog.normalize(null, base)).get("ok")), "");
        // 带 BOM 的索引（有的编辑器会存成这样）
        Map<String, Object> bom = obj(Catalog.normalize("\uFEFF{\"schema\":1,\"mods\":[]}", base));
        check("带 BOM 也能读", Boolean.TRUE.equals(bom.get("ok")), "error=" + str(bom.get("error")));

        // 索引本身是从代理取的：相对地址自然落到代理域名下（和 store.rs 委托 source 一致）
        String proxy = "https://gh-proxy.com/" + base;
        Map<String, Object> viaProxy = obj(Catalog.normalize(index, proxy));
        Map<String, Object> pm = obj(list(viaProxy.get("mods")).get(0));
        check("代理取来的索引，icon 落在代理域名下",
                "https://gh-proxy.com/https://raw.githubusercontent.com/o/idx/main/icons/good.png"
                        .equals(str(pm.get("icon"))), "icon=" + str(pm.get("icon")));

        // 代理前缀只套 GitHub
        check("mirrored 只套 GitHub 地址",
                "https://gh-proxy.com/https://github.com/a/b.kmod".equals(Catalog.mirrored("https://github.com/a/b.kmod"))
                        && "https://gh-proxy.com/https://raw.githubusercontent.com/a/b"
                        .equals(Catalog.mirrored("https://raw.githubusercontent.com/a/b"))
                        && "https://example.com/a".equals(Catalog.mirrored("https://example.com/a")),
                Catalog.mirrored("https://example.com/a"));
        OUT.println();
    }

    // ── 2. download 的几道关（离线） ────────────────────────────────────────

    private static void guards() {
        OUT.println("-- download 的关卡（不用联网）--");
        String sha = repeat("0", 64);
        File file = new File("temp/catalog-dl/guard.kmod");
        if (file.exists()) {
            file.delete();
        }
        Map<String, Object> plain = obj(Catalog.download("http://example.com/x.kmod", sha, 1, file, null, 5000));
        check("http 直接拒绝「只允许 https 下载」",
                Boolean.FALSE.equals(plain.get("ok")) && "只允许 https 下载".equals(str(plain.get("error"))),
                "error=" + str(plain.get("error")));
        Map<String, Object> empty = obj(Catalog.download("https://example.com/x.kmod", "", 0, file, null, 5000));
        check("空 sha256 拒绝「这个版本没有校验值」",
                Boolean.FALSE.equals(empty.get("ok")) && "这个版本没有校验值".equals(str(empty.get("error"))),
                "error=" + str(empty.get("error")));
        Map<String, Object> junk = obj(Catalog.download("https://example.com/x.kmod", "zz", 0, file, null, 5000));
        check("乱七八糟的 sha256 也拒绝",
                Boolean.FALSE.equals(junk.get("ok")) && str(junk.get("error")).startsWith("校验值格式不对"),
                "error=" + str(junk.get("error")));
        check("这三关都没落文件", !file.exists(), file.getAbsolutePath());
        OUT.println();
    }

    // ── 3. 真索引 + 真下载 ─────────────────────────────────────────────────

    private static String live(File cache, File temp) throws Exception {
        OUT.println("-- 取真索引 --");
        long start = System.currentTimeMillis();
        String json = Catalog.fetch(20000, true);
        long cost = System.currentTimeMillis() - start;
        write(new File(temp, "catalog.json"), json);
        OUT.println("   返回 " + json.length() + " 字节，用时 " + cost + "ms，已写 temp/catalog.json");

        Map<String, Object> root = obj(json);
        if (!Boolean.TRUE.equals(root.get("ok"))) {
            check("fetch 成功", false, "error=" + str(root.get("error")));
            OUT.println("   （网络不通：后面下载 / 取消两段跳过）");
            OUT.println();
            return null;
        }
        int count = (int) num(root.get("count"));
        List<Object> mods = list(root.get("mods"));
        check("fetch ok", true, "");
        check("count == mods.length", count == mods.size(), "count=" + count + " mods=" + mods.size());
        check("count > 0", count > 0, "count=" + count);
        OUT.println("   source = " + str(root.get("source")));
        OUT.println("   count  = " + count);
        OUT.println("   blocked= " + root.get("blocked") + "   errors=" + root.get("errors"));

        Map<String, Object> first = obj(mods.get(0));
        List<Object> firstVersions = list(first.get("versions"));
        OUT.println("   第一个 = " + str(first.get("id")) + " / " + str(first.get("name"))
                + " / " + firstVersions.size() + " 个版本");
        check("第一个模组 id 合法", str(first.get("id")).matches("[a-z0-9_]+"), str(first.get("id")));
        check("第一个模组有版本", !firstVersions.isEmpty(), "");
        check("icon 是绝对的 https 或 null",
                first.get("icon") == null || str(first.get("icon")).startsWith("https://"),
                "icon=" + str(first.get("icon")));
        check("cover 是绝对的 https 或 null",
                first.get("cover") == null || str(first.get("cover")).startsWith("https://"),
                "cover=" + str(first.get("cover")));

        int withVersions = 0;
        boolean allAbsolute = true;
        for (Object item : mods) {
            Map<String, Object> mod = obj(item);
            List<Object> versions = list(mod.get("versions"));
            if (versions != null && !versions.isEmpty()) {
                withVersions++;
                for (Object raw : versions) {
                    String url = str(obj(raw).get("url"));
                    if (!url.startsWith("https://")) {
                        allAbsolute = false;
                    }
                }
            }
        }
        check("每个模组都有版本（0 版本的已丢）", withVersions == mods.size(),
                withVersions + "/" + mods.size());
        check("所有版本 url 都是绝对 https", allAbsolute, "");

        // 时钟：10 分钟缓存，fresh=false 应该直接给缓存文本
        long again = System.currentTimeMillis();
        String cached = Catalog.fetch(20000);
        long cachedCost = System.currentTimeMillis() - again;
        check("10 分钟内第二次 fetch 走缓存（同一份文本，很快）",
                json.equals(cached) && cachedCost < 200, cachedCost + "ms");
        OUT.println();
        return json;
    }

    private static void downloadLive(File cache, String catalogue) throws Exception {
        OUT.println("-- 下真包（索引里最小的版本）--");
        Map<String, Object> pick = smallest(catalogue);
        if (pick == null) {
            check("找到可下载的版本", false, "索引里没有版本");
            return;
        }
        String id = str(pick.get("id"));
        Map<String, Object> version = obj(pick.get("version"));
        String url = str(version.get("url"));
        String sha = str(version.get("sha256"));
        long size = num(version.get("size"));
        OUT.println("   目标 = " + id + " " + str(version.get("version")) + " / " + size + " 字节");
        OUT.println("   url  = " + url);
        OUT.println("   sha  = " + sha);

        File dest = new File(cache, "a.kmod");
        if (dest.exists()) {
            dest.delete();
        }
        final List<String> phases = new ArrayList<String>();
        final int[] lastPercent = {-2};
        final int[] calls = {0};
        Catalog.Progress progress = new Catalog.Progress() {
            public void onProgress(int percent, String phase) {
                calls[0]++;
                lastPercent[0] = percent;
                if (!phases.contains(phase)) {
                    phases.add(phase);
                }
            }
        };
        long start = System.currentTimeMillis();
        Map<String, Object> result = obj(Catalog.download(url, sha, size, dest, progress, 30000));
        long cost = System.currentTimeMillis() - start;
        OUT.println("   结果 = " + summarize(result) + "（" + cost + "ms，" + calls[0]
                + " 次进度回调，阶段 " + phases + "）");

        boolean ok = Boolean.TRUE.equals(result.get("ok"));
        check("下载 ok:true", ok, "error=" + str(result.get("error")));
        if (!ok) {
            OUT.println();
            return;
        }
        check("文件存在", dest.isFile(), dest.getAbsolutePath());
        check("path 是绝对路径且对得上", dest.getAbsolutePath().equals(str(result.get("path"))),
                "path=" + str(result.get("path")));
        check("文件大小 == 索引 size", dest.length() == size,
                "实际 " + dest.length() + " / 索引 " + size);
        check("结果里的 size == 字节数", num(result.get("size")) == dest.length(),
                "size=" + result.get("size"));
        String actual = sha256Of(dest);
        check("返回的 sha256 == 索引值", sha.equalsIgnoreCase(str(result.get("sha256"))),
                "返回 " + str(result.get("sha256")));
        check("磁盘文件的 SHA-256 == 索引值", sha.equalsIgnoreCase(actual), "实际 " + actual);
        check("进度最后到 100", lastPercent[0] == 100, "最后 " + lastPercent[0]);
        check("进度报过「下载」和「完成」", phases.contains("下载") && phases.contains("完成"), phases.toString());
        OUT.println();
    }

    private static void tamper(File cache, String catalogue) throws Exception {
        OUT.println("-- 故意写错 sha256 --");
        Map<String, Object> pick = smallest(catalogue);
        if (pick == null) {
            check("找到可下载的版本", false, "索引里没有版本");
            return;
        }
        Map<String, Object> version = obj(pick.get("version"));
        String url = str(version.get("url"));
        String sha = str(version.get("sha256"));
        long size = num(version.get("size"));
        // 只改第一个字符：长度还是 64、还是十六进制，只有内容不对
        String wrong = (sha.startsWith("0") ? "1" : "0") + sha.substring(1);

        File dest = new File(cache, "b.kmod");
        if (dest.exists()) {
            dest.delete();
        }
        Map<String, Object> result = obj(Catalog.download(url, wrong, size, dest, null, 30000));
        String error = str(result.get("error"));
        OUT.println("   结果 = " + summarize(result));
        check("错 sha256 → ok:false", Boolean.FALSE.equals(result.get("ok")), error);
        check("错误信息点名「校验不一致」", error.contains("校验不一致"), error);
        check("错误信息里有期望值", error.contains(wrong), error);
        check("错误信息里有实际值", error.contains(sha), error);
        check("校验失败的包被删掉", !dest.exists(), dest.getAbsolutePath());
        OUT.println();
    }

    private static void cancelLive(File cache, String catalogue) throws Exception {
        OUT.println("-- 取消下载 --");
        Map<String, Object> pick = largest(catalogue);
        if (pick == null) {
            check("找到可下载的版本", false, "索引里没有版本");
            return;
        }
        Map<String, Object> version = obj(pick.get("version"));
        final String url = str(version.get("url"));
        final String sha = str(version.get("sha256"));
        final long size = num(version.get("size"));
        OUT.println("   目标 = " + str(pick.get("id")) + " " + str(version.get("version")) + " / " + size + " 字节");

        File dest = new File(cache, "c.kmod");
        final File target = dest;
        int[] delays = {200, 50, 10};
        Map<String, Object> result = null;
        int used = -1;
        for (int i = 0; i < delays.length; i++) {
            if (dest.exists()) {
                dest.delete();
            }
            final String[] holder = new String[1];
            Thread thread = new Thread(new Runnable() {
                public void run() {
                    holder[0] = Catalog.download(url, sha, size, target, null, 30000);
                }
            }, "catalog-dl");
            thread.start();
            Thread.sleep(delays[i]);
            Catalog.cancel();
            thread.join(60000);
            if (thread.isAlive()) {
                thread.interrupt();
                check("下载线程停下来了", false, "60 秒还没停");
                return;
            }
            result = obj(holder[0]);
            used = delays[i];
            if (Boolean.TRUE.equals(result.get("cancelled"))) {
                break;
            }
            // 下得太快、还没来得及取消就完了：换个更早的时间点再试
            OUT.println("   " + delays[i] + "ms 时取消没赶上（" + summarize(result) + "），缩短到下一档");
            result = null;
        }
        if (result == null) {
            check("取消生效", false, "三档时间点都没赶上，包太小或网太快");
            OUT.println();
            return;
        }
        String error = str(result.get("error"));
        OUT.println("   结果 = " + summarize(result) + "（" + used + "ms 后取消）");
        check("取消 → ok:false", Boolean.FALSE.equals(result.get("ok")), error);
        check("取消 → cancelled:true", Boolean.TRUE.equals(result.get("cancelled")), summarize(result));
        check("取消 → 不留半截文件", !dest.exists(), dest.getAbsolutePath());
        OUT.println();
    }

    // ── 索引里挑包 ──────────────────────────────────────────────────────────

    /** 索引里 size 最小、url 是 https 的那个版本（带上它所属的模组 id）。 */
    private static Map<String, Object> smallest(String catalogue) {
        return pick(catalogue, true);
    }

    /** size 最大的那个（取消要挑大一点的包才赶得上）。 */
    private static Map<String, Object> largest(String catalogue) {
        return pick(catalogue, false);
    }

    private static Map<String, Object> pick(String catalogue, boolean smallest) {
        Map<String, Object> root = obj(catalogue);
        List<Object> mods = list(root.get("mods"));
        if (mods == null) {
            return null;
        }
        Map<String, Object> best = null;
        long bestSize = smallest ? Long.MAX_VALUE : -1L;
        for (Object item : mods) {
            Map<String, Object> mod = obj(item);
            List<Object> versions = list(mod.get("versions"));
            if (versions == null) {
                continue;
            }
            for (Object raw : versions) {
                Map<String, Object> version = obj(raw);
                String url = str(version.get("url"));
                if (!url.startsWith("https://")) {
                    continue;
                }
                long size = num(version.get("size"));
                if (size <= 0) {
                    continue;
                }
                if ((smallest && size < bestSize) || (!smallest && size > bestSize)) {
                    bestSize = size;
                    Map<String, Object> hit = new LinkedHashMap<String, Object>();
                    hit.put("id", mod.get("id"));
                    hit.put("version", version);
                    best = hit;
                }
            }
        }
        return best;
    }

    // ── 断言 / 小工具 ──────────────────────────────────────────────────────

    private static void check(String label, boolean ok, String detail) {
        if (ok) {
            passed++;
            OUT.println("   [ok]   " + label);
        } else {
            failed++;
            OUT.println("   [FAIL] " + label + (detail == null || detail.isEmpty() ? "" : "  ← " + detail));
        }
    }

    private static String summarize(Map<String, Object> result) {
        if (result == null) {
            return "null";
        }
        if (Boolean.TRUE.equals(result.get("ok"))) {
            return "ok:true size=" + num(result.get("size")) + " sha=" + str(result.get("sha256"));
        }
        return "ok:false error=" + str(result.get("error"))
                + (Boolean.TRUE.equals(result.get("cancelled")) ? " cancelled:true" : "");
    }

    private static String repeat(String text, int times) {
        StringBuilder out = new StringBuilder(text.length() * times);
        for (int i = 0; i < times; i++) {
            out.append(text);
        }
        return out.toString();
    }

    private static void mkdirs(File dir) {        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IllegalStateException("建不了目录：" + dir.getAbsolutePath());
        }
    }

    private static void write(File file, String text) throws Exception {
        OutputStream out = new FileOutputStream(file);
        try {
            out.write(text.getBytes("UTF-8"));
        } finally {
            out.close();
        }
    }

    private static String sha256Of(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        InputStream in = new FileInputStream(file);
        try {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
        } finally {
            in.close();
        }
        byte[] hash = digest.digest();
        char[] digits = "0123456789abcdef".toCharArray();
        char[] out = new char[hash.length * 2];
        for (int i = 0; i < hash.length; i++) {
            out[i * 2] = digits[(hash[i] >> 4) & 0x0F];
            out[i * 2 + 1] = digits[hash[i] & 0x0F];
        }
        return new String(out);
    }

    private static String str(Object value) {
        return value instanceof String ? (String) value : (value == null ? "" : value.toString());
    }

    private static long num(Object value) {
        return value instanceof Number ? ((Number) value).longValue() : 0L;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> obj(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : new LinkedHashMap<String, Object>();
    }

    @SuppressWarnings("unchecked")
    private static List<Object> list(Object value) {
        return value instanceof List ? (List<Object>) value : null;
    }

    // ── 测试自己用的迷你 JSON（只读；Catalog 里那份是生产用的） ─────────────

    private static Map<String, Object> obj(String json) {
        Object value = parse(json);
        if (!(value instanceof Map)) {
            throw new IllegalArgumentException("不是 JSON 对象：" + json);
        }
        return obj(value);
    }

    private static Object parse(String text) {
        Reader reader = new Reader(text);
        reader.space();
        Object value = reader.value();
        reader.space();
        if (reader.pos != text.length()) {
            throw new IllegalArgumentException("JSON 后面还有内容：第 " + (reader.pos + 1) + " 个字符");
        }
        return value;
    }

    /** 测试用的最小 JSON 读器：够读 Catalog 自己写出来的东西就行。 */
    private static final class Reader {
        private final String src;
        private int pos;

        Reader(String src) {
            this.src = src;
        }

        Object value() {
            char c = peek();
            if (c == '{') {
                return object();
            }
            if (c == '[') {
                return array();
            }
            if (c == '"') {
                return string();
            }
            if (c == 't') {
                word("true");
                return Boolean.TRUE;
            }
            if (c == 'f') {
                word("false");
                return Boolean.FALSE;
            }
            if (c == 'n') {
                word("null");
                return null;
            }
            return number();
        }

        private Map<String, Object> object() {
            expect('{');
            Map<String, Object> map = new LinkedHashMap<String, Object>();
            space();
            if (peek() == '}') {
                pos++;
                return map;
            }
            while (true) {
                space();
                String key = string();
                space();
                expect(':');
                space();
                map.put(key, value());
                space();
                if (take('}')) {
                    return map;
                }
                expect(',');
            }
        }

        private List<Object> array() {
            expect('[');
            List<Object> list = new ArrayList<Object>();
            space();
            if (peek() == ']') {
                pos++;
                return list;
            }
            while (true) {
                space();
                list.add(value());
                space();
                if (take(']')) {
                    return list;
                }
                expect(',');
            }
        }

        private String string() {
            expect('"');
            StringBuilder out = new StringBuilder();
            while (true) {
                char c = next();
                if (c == '"') {
                    return out.toString();
                }
                if (c != '\\') {
                    out.append(c);
                    continue;
                }
                char esc = next();
                if (esc == 'n') {
                    out.append('\n');
                } else if (esc == 'r') {
                    out.append('\r');
                } else if (esc == 't') {
                    out.append('\t');
                } else if (esc == 'b') {
                    out.append('\b');
                } else if (esc == 'f') {
                    out.append('\f');
                } else if (esc == 'u') {
                    out.append((char) Integer.parseInt(src.substring(pos, pos + 4), 16));
                    pos += 4;
                } else {
                    out.append(esc);
                }
            }
        }

        private Object number() {
            int start = pos;
            while (pos < src.length()) {
                char c = src.charAt(pos);
                boolean part = (c >= '0' && c <= '9') || c == '-' || c == '+' || c == '.'
                        || c == 'e' || c == 'E';
                if (!part) {
                    break;
                }
                pos++;
            }
            String text = src.substring(start, pos);
            if (text.isEmpty()) {
                throw new IllegalArgumentException("第 " + (pos + 1) + " 个字符开始不是值");
            }
            if (text.indexOf('.') < 0 && text.indexOf('e') < 0 && text.indexOf('E') < 0) {
                return Long.valueOf(Long.parseLong(text));
            }
            return Double.valueOf(Double.parseDouble(text));
        }

        private void word(String expected) {
            if (!src.startsWith(expected, pos)) {
                throw new IllegalArgumentException("第 " + (pos + 1) + " 个字符应该是 " + expected);
            }
            pos += expected.length();
        }

        private void expect(char c) {
            if (next() != c) {
                throw new IllegalArgumentException("第 " + (pos + 1) + " 个字符应该是 '" + c + "'");
            }
        }

        private boolean take(char c) {
            if (pos < src.length() && src.charAt(pos) == c) {
                pos++;
                return true;
            }
            return false;
        }

        private char peek() {
            if (pos >= src.length()) {
                throw new IllegalArgumentException("内容完了");
            }
            return src.charAt(pos);
        }

        private char next() {
            if (pos >= src.length()) {
                throw new IllegalArgumentException("内容完了");
            }
            return src.charAt(pos++);
        }

        void space() {
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
        }
    }
}
