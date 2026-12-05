package com.xuewu.xards;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 线上模组目录（P1-5）：读上游 kmod 的 index.json，下 {@code .kmod} 包，校验 SHA-256。
 *
 * <p>索引地址是 {@link #DEFAULT_INDEX}（CCB-TEAM/kmod-index 仓库 main 分支上的一个 JSON 文件）。
 * 格式（字段可能会缺，缺了按下面的默认值处理）：
 *
 * <pre>
 * {"schema":1,"generated":"2026-12-05T03:32:18Z","blocked":["id",…],
 *  "mods":[{"id":"card_art","name":"…","author":"…","description":"…",
 *           "icon":"icons/card_art.png","cover":"covers/card_art.jpg",
 *           "repo":"https://github.com/…","stars":0,"downloads":13,"updated":"2026-11-26",
 *           "versions":[{"version":"0.2.3","url":"https://github.com/…/card_art-0.2.3.kmod",
 *                        "sha256":"64 位十六进制","size":101010,"published":"2026-11-26",
 *                        "platforms":["Android","Windows"],"native":false,"paks":false,
 *                        "permissions":[],"depends":["kmod&gt;=0.4.0"],"downloads":13}]}]}
 * </pre>
 *
 * <p>规则照搬上游桌面版（{@code src-tauri/src/store.rs}），一条都不放松：
 *
 * <ol>
 *   <li>{@code schema} 必须是 1，否则「索引格式版本不认识，请更新启动器」——宁可报错也不猜新格式；</li>
 *   <li>{@code mods} 必须是数组；id 不合法的条目直接跳过（id 只认 {@code /^[a-z0-9_]+$/}，
 *       和 kmod 的 {@code mod.json} 同一个规矩）；</li>
 *   <li>{@code blocked} 里的 id 一律下架（这个名单是上游「撤包」用的，不能当没看见）；</li>
 *   <li>同一个 id 出现多次，<b>第一次</b>的那条赢；</li>
 *   <li>{@code icon} / {@code cover} / 版本的 {@code url} 相对索引地址解析：绝对 https 原样放行，
 *       相对路径拼在索引文件所在目录后面；空的、以 {@code /} 开头的、带 {@code ..} 段的、
 *       非 https 的一律丢掉——索引是外部数据，不能让它把下载引到别处去；</li>
 *   <li>版本没有合法 sha256（64 位十六进制）就丢掉：没有校验值的包不敢装；</li>
 *   <li>一个版本都不剩的模组整个丢掉。</li>
 * </ol>
 *
 * <p>顺序照索引原样留着，这里<b>不排序</b>：按最近更新还是按名字，是界面自己的事。
 * 索引里的 {@code stars} / {@code verified} / {@code generated} 这些字段没有往下传——
 * RARDS 的发现页不用它们，少一个字段就少一条要维护的约定。
 *
 * <p>下载那一半同样是「先校验、再落地、不对就删」：只认 https，只认带 sha256 的包，
 * 边下边算 SHA-256，对不上就把文件删掉再报错（绝不把一个没验过的包留在缓存里）。
 *
 * <p>线路：索引按 {@link #INDEX_URLS} 的顺序一条条试 —— 直连 GitHub 优先，不通就换 jsDelivr
 * 的静态 CDN（{@code cdn.jsdelivr.net/gh/<仓库>@<分支>/…}，国内一般能通），再不通才套
 * {@code https://gh-proxy.com/} 代理（和上游 {@code net.rs::mirrored} 同一个前缀规则，只认
 * github.com / raw.githubusercontent.com / api.github.com）。相对地址（图标 / 包地址）永远按
 * <b>真正取到索引的那个地址</b>解析，所以换线路不会把下载引到别处去。直连挂过一次之后
 * 10 分钟内直接走代理；反正落地前要过 SHA-256，走哪条线路都不影响「包对不对」。
 *
 * <p><b>为什么不用 org.json：</b>这个类要能在普通桌面 JDK 上跑（那里没有 org.json，
 * {@code android.jar} 里的 org.json 是运行时抛异常的桩）。所以 JSON 的读和写都由下面
 * 那个 {@link Json} 自己实现（一百多行，够用就行）。好处是整条链路零依赖：
 * Android、桌面、单元测试跑的是同一份代码，出包也不用多塞一个 jar。
 *
 * <p>线程模型：所有方法都是静态的，可以随便从哪个线程调。{@link #cancel()} 和
 * {@link #download} 之间靠一个 {@code volatile} 标记传话，下载循环每读一块看一眼。
 */
final class Catalog {

    /** 上游索引地址。 */
    static final String DEFAULT_INDEX =
            "https://raw.githubusercontent.com/CCB-TEAM/kmod-index/main/index.json";

    /**
     * 索引的几条线路，按顺序试：直连 → jsDelivr 静态 CDN → gh-proxy。
     *
     * <p>换线路只影响「这份 JSON 从哪个地址取」，取到之后相对地址一律按那个地址解析
     * （见 {@link #resolve}），所以三条线路读到的索引内容一样、下载目标也一样。
     */
    private static final String[] INDEX_URLS = {
            DEFAULT_INDEX,
            "https://cdn.jsdelivr.net/gh/CCB-TEAM/kmod-index@main/index.json",
            "https://gh-proxy.com/" + DEFAULT_INDEX,
    };

    /** 直连不通时用的 GitHub 代理（和上游 {@code net.rs::mirrored} 一个前缀）。 */
    private static final String MIRROR = "https://gh-proxy.com/";

    /** 只给这几个站套代理：别的地址套上去只会更慢。 */
    private static final String[] MIRROR_HOSTS = {
            "https://github.com/",
            "https://raw.githubusercontent.com/",
            "https://api.github.com/",
    };

    /** 索引最大 8 MB（上游 store.rs 的 INDEX_LIMIT）；再大肯定是出错了。 */
    private static final long INDEX_LIMIT = 8L * 1024L * 1024L;

    /** 缓存活 10 分钟：界面上翻来翻去不用每次都去 GitHub 打一趟。 */
    private static final long CACHE_TTL_MS = 10L * 60L * 1000L;

    /** 下载缓冲。64 KB 一块，边读边算哈希边写盘。 */
    private static final int CHUNK = 64 * 1024;

    /** 有代理兜底的地址，直连最多等 6 秒：TCP 连不上就是连不上，让用户干等满整个超时没意义。 */
    private static final int PROBE_CONNECT_MS = 6000;

    /** 直连 GitHub 挂过一次之后，10 分钟内直接走代理（别每个包都白等一遍）。 */
    private static final long GITHUB_DOWN_TTL_MS = 10L * 60L * 1000L;

    /** 上游桌面版报的是自己的版本；这里按协议固定成 RARDS 的目录客户端标识。 */
    private static final String USER_AGENT = "RARDS/" + KmodStore.RARDS_VERSION + " (+kmod)";

    /**
     * 下载进度回调。{@code percent} 是 0..100，长度未知（服务器没给 Content-Length，
     * 比如走代理的 chunked）时是 {@code -1}；{@code phase} 是给界面直接显示的中文短语。
     */
    interface Progress {
        void onProgress(int percent, String phase);
    }

    /** {@link #fetch} 的内存缓存：成功的 JSON 文本 + 落下来的时刻。 */
    private static final Object CACHE_LOCK = new Object();
    private static String cacheJson;
    private static long cacheAt;

    /** 直连 GitHub 上次失败的时刻（0 = 最近没失败过）。只影响「要不要先试直连」。 */
    private static volatile long githubDownAt;

    /** 取消标记：{@link #cancel()} 置位，{@link #download} 每块看一次（跨线程可见）。 */
    private static volatile boolean cancelled;

    private Catalog() {
    }

    // ── 目录 ────────────────────────────────────────────────────────────────

    /** 取目录，10 分钟内有缓存就直接给缓存。永不抛异常，失败也是 JSON。 */
    static String fetch(int timeoutMs) {
        return fetch(timeoutMs, false);
    }

    /**
     * 取目录。
     *
     * @param fresh true 表示不管缓存，一定重新去网上取（下拉刷新用）
     * @return {@code {"ok":true,"source":"…","mods":[…],"blocked":[…],"errors":[…],"count":N}}
     *         或 {@code {"ok":false,"error":"…"}}
     */
    static String fetch(int timeoutMs, boolean fresh) {
        if (!fresh) {
            synchronized (CACHE_LOCK) {
                if (cacheJson != null && System.currentTimeMillis() - cacheAt < CACHE_TTL_MS) {
                    return cacheJson;
                }
            }
        }
        StringBuilder errors = new StringBuilder();
        for (int i = 0; i < INDEX_URLS.length; i++) {
            String url = INDEX_URLS[i];
            // 直连刚挂过：这一轮别白等一次连接超时，直接从后面的线路开始
            if (i == 0 && githubLooksDown()) {
                appendError(errors, "直连", "上次没通");
                continue;
            }
            String text;
            try {
                text = getText(url, timeoutMs);
            } catch (Throwable t) {
                appendError(errors, label(i), message(t));
                if (i == 0) {
                    githubDownAt = System.currentTimeMillis();
                }
                continue;
            }
            githubDownAt = 0;
            // 相对地址按「真正取到索引的那个地址」解析（见 resolve）
            Norm norm = normalizeTo(text, url);
            if (norm.ok) {
                // 只有成功的结果才进缓存：失败了下次点还应该真的再试一次
                synchronized (CACHE_LOCK) {
                    cacheJson = norm.json;
                    cacheAt = System.currentTimeMillis();
                }
            }
            // 格式不对是数据的问题，换线路读到的是同一份 JSON，没必要再试
            return norm.json;
        }
        return errorJson(errors.length() == 0 ? "读不到索引" : errors.toString());
    }

    /** 出错时给用户看的线路名（和 {@link #INDEX_URLS} 一一对应）。 */
    private static String label(int index) {
        return index == 0 ? "直连" : (index == 1 ? "jsDelivr" : "代理");
    }

    private static void appendError(StringBuilder out, String label, String error) {
        if (out.length() > 0) {
            out.append('；');
        }
        out.append(label).append('：').append(error == null ? "失败" : error);
    }

    /**
     * 把一段索引文本规整成给界面用的 JSON（不联网，包内可见）。
     *
     * <p>本来是 {@link #fetch} 的一半，单独拆出来是为了桌面测试能直接喂一段假索引，
     * 验「相对地址怎么拼、blocked 怎么下架、没校验值的版本怎么丢」这几条规则。
     *
     * @param indexText 索引原文
     * @param source    这份索引是从哪个地址取的（相对地址按它解析，也会原样写进 {@code source}）
     */
    static String normalize(String indexText, String source) {
        return normalizeTo(indexText, source).json;
    }

    /** 规整结果：{@link #json} 是要返回的文本，{@link #ok} 是它成不成功（只有成功的才进缓存）。 */
    private static final class Norm {
        final String json;
        final boolean ok;

        Norm(String json, boolean ok) {
            this.json = json;
            this.ok = ok;
        }
    }

    private static Norm normalizeTo(String indexText, String source) {
        try {
            if (indexText == null) {
                return new Norm(errorJson("索引是空的"), false);
            }
            String text = indexText.trim();
            // 有的编辑器存出来会带 BOM，先切掉（store.rs 也是这么干的）
            while (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
                text = text.substring(1).trim();
            }
            Map<String, Object> index = Json.object(Json.parse(text));
            if (index == null) {
                return new Norm(errorJson("索引不是 JSON 对象"), false);
            }
            if (asLong(index.get("schema"), -1L) != 1L) {
                return new Norm(errorJson("索引格式版本不认识，请更新启动器"), false);
            }

            List<Object> blockedOut = new ArrayList<Object>();
            Set<String> blocked = new HashSet<String>();
            List<Object> blockedRaw = Json.array(index.get("blocked"));
            if (blockedRaw != null) {
                for (Object raw : blockedRaw) {
                    if (raw instanceof String) {
                        blockedOut.add(raw);
                        blocked.add((String) raw);
                    }
                }
            }

            List<Object> modsRaw = Json.array(index.get("mods"));
            if (modsRaw == null) {
                return new Norm(errorJson("索引里没有 mods"), false);
            }
            List<Object> mods = new ArrayList<Object>();
            Set<String> seen = new HashSet<String>();
            for (Object raw : modsRaw) {
                Map<String, Object> entry = Json.object(raw);
                if (entry == null) {
                    continue;
                }
                String id = text(entry.get("id"));
                if (!validId(id) || !seen.add(id)) {
                    // id 不合法 / 这个 id 已经出现过（第一条赢）
                    continue;
                }
                List<Object> versions = versionsOf(source, entry.get("versions"));
                if (versions.isEmpty()) {
                    // 一个能装的版本都没有，这个模组对界面没有意义
                    continue;
                }
                Map<String, Object> mod = new LinkedHashMap<String, Object>();
                mod.put("id", id);
                String name = text(entry.get("name"));
                mod.put("name", name.isEmpty() ? id : name);
                mod.put("author", text(entry.get("author")));
                mod.put("description", text(entry.get("description")));
                mod.put("repo", text(entry.get("repo")));
                mod.put("updated", text(entry.get("updated")));
                mod.put("downloads", Long.valueOf(asLong(entry.get("downloads"), 0L)));
                // 解析不了就是 null：界面按「没有图」画，别拿个坏地址去让 WebView 报错
                mod.put("icon", resolve(source, text(entry.get("icon"))));
                mod.put("cover", resolve(source, text(entry.get("cover"))));
                mod.put("versions", versions);
                mods.add(mod);
            }

            // blocked 最后统一过滤（和 store.rs 一样：先把所有模组收进来，再按名单下架）
            List<Object> kept = new ArrayList<Object>(mods.size());
            for (Object mod : mods) {
                String id = text(Json.object(mod).get("id"));
                if (!blocked.contains(id)) {
                    kept.add(mod);
                }
            }

            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("ok", Boolean.TRUE);
            out.put("source", source == null ? "" : source);
            out.put("mods", kept);
            out.put("blocked", blockedOut);
            out.put("errors", new ArrayList<Object>());
            out.put("count", Long.valueOf(kept.size()));
            return new Norm(Json.write(out), true);
        } catch (Throwable t) {
            return new Norm(errorJson("索引解析失败：" + message(t)), false);
        }
    }

    /** 一个模组的版本表：地址解析不了、没有校验值的版本在这里被丢掉。 */
    private static List<Object> versionsOf(String source, Object raw) {
        List<Object> out = new ArrayList<Object>();
        List<Object> list = Json.array(raw);
        if (list == null) {
            return out;
        }
        for (Object item : list) {
            Map<String, Object> version = Json.object(item);
            if (version == null) {
                continue;
            }
            String url = resolve(source, text(version.get("url")));
            if (url == null) {
                // 空地址 / 绝对路径 / .. / 非 https：一律当它没有
                continue;
            }
            String sha = text(version.get("sha256")).trim();
            if (!isSha256(sha)) {
                // 没有校验值的包装不了（store.rs 在这里只数了长度，这里连十六进制也一起认）
                continue;
            }
            Map<String, Object> v = new LinkedHashMap<String, Object>();
            v.put("version", text(version.get("version")));
            v.put("url", url);
            v.put("sha256", sha);
            v.put("size", Long.valueOf(asLong(version.get("size"), 0L)));
            v.put("published", text(version.get("published")));
            v.put("platforms", stringList(version.get("platforms")));
            v.put("native", Boolean.valueOf(asBool(version.get("native"))));
            v.put("paks", Boolean.valueOf(asBool(version.get("paks"))));
            v.put("permissions", stringList(version.get("permissions")));
            v.put("depends", stringList(version.get("depends")));
            v.put("downloads", Long.valueOf(asLong(version.get("downloads"), 0L)));
            out.add(v);
        }
        return out;
    }

    // ── 下载 ────────────────────────────────────────────────────────────────

    /**
     * 下一个包并校验。永不抛异常，结果都是 JSON。
     *
     * <p>流程：https / 校验值 / 目标目录三关先过 → 连上去看 Content-Length 对不对 →
     * 边读边写盘边算 SHA-256（进度按已下字节 / 总长报 0..100）→ 比 digest → 比字节数。
     * 任何一关不过都把文件删掉：缓存里不能留没验过的包。
     *
     * <p>直连 GitHub 失败（连不上 / 超时 / HTTP 非 200）时会自动换 {@code gh-proxy.com}
     * 再试一次，和索引那一半同一个规矩——国内直连 github.com 基本是不通的，
     * 不能指望每个调用方自己记得加代理。校验不过、大小不对这类「包本身有问题」的失败
     * <b>不会</b>换线路重试（换个线路也还是这个包）。直连挂过一次之后 10 分钟内直接走代理，
     * 免得每个包都先白等一遍；这期间换过代理还是不通，会把代理的错误老实报出来。
     *
     * @param url        包地址，必须 https（索引里已经解析成绝对地址了）
     * @param sha256    索引给的校验值，64 位十六进制；空的算「没法验」→ 直接报错
     * @param expectSize 索引给的大小，&gt;0 时实际字节数必须等于它
     * @param dest       落到哪个文件（调用方给应用缓存目录里的一个文件）
     * @param progress   进度回调，可以给 null
     * @param timeoutMs  连接 / 读取超时，&lt;=0 时用 15 / 30 秒
     * @return {@code {"ok":true,"path":"<绝对路径>","sha256":"<实际值>","size":N}} 或
     *         {@code {"ok":false,"error":"…"}}（取消时多一个 {@code "cancelled":true}）
     */
    static String download(String url, String sha256, long expectSize, File dest,
                           Progress progress, int timeoutMs) {
        cancelled = false;      // 每次下载都从「没取消」开始，上一次的取消不带到这一次
        if (!isHttps(url)) {
            return fail("只允许 https 下载", false);
        }
        String expect = sha256 == null ? "" : sha256.trim();
        if (expect.isEmpty()) {
            return fail("这个版本没有校验值", false);
        }
        if (!isSha256(expect)) {
            return fail("校验值格式不对（要 64 位十六进制）", false);
        }
        if (dest == null) {
            return fail("没给要保存的位置", false);
        }
        File parent = dest.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            return fail("建不了目录：" + parent.getAbsolutePath(), false);
        }

        String through = mirrored(url);
        boolean mirrorable = !through.equals(url);
        if (mirrorable && githubLooksDown()) {
            // 直连刚刚挂过：不试了，直接走代理（省掉一次连接超时）
            Attempt via = attempt(through, expect, expectSize, dest, progress, timeoutMs);
            if (via.ok || via.cancelled || !via.transport) {
                return via.result();
            }
            return fail("直连上次没通，这次只走了代理：" + via.error, false);
        }

        Attempt first = attempt(url, expect, expectSize, dest, progress, timeoutMs);
        if (first.ok) {
            if (mirrorable) {
                githubDownAt = 0;
            }
            return first.result();
        }
        if (first.cancelled || !first.transport || !mirrorable) {
            // 取消了 / 包本身有问题（校验、大小） / 这个地址压根没有代理可用
            return first.result();
        }
        githubDownAt = System.currentTimeMillis();
        report(progress, 0, "直连不通，换线路");
        Attempt second = attempt(through, expect, expectSize, dest, progress, timeoutMs);
        if (second.ok || second.cancelled || !second.transport) {
            return second.result();
        }
        return fail("直连：" + first.error + "；代理：" + second.error, false);
    }

    /** 让正在跑的 {@link #download} 在下一块停下（没在下载时调用无副作用）。 */
    static void cancel() {
        cancelled = true;
    }

    /** 一次尝试的结果。{@code transport} 表示「线路不通这类失败，值得换个线路再试」。 */
    private static final class Attempt {
        boolean ok;
        boolean cancelled;
        boolean transport;
        String error;
        String sha;
        long size;
        File dest;

        String result() {
            if (ok) {
                Map<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("ok", Boolean.TRUE);
                out.put("path", dest == null ? "" : dest.getAbsolutePath());
                out.put("sha256", sha);
                out.put("size", Long.valueOf(size));
                return Json.write(out);
            }
            if (cancelled) {
                Map<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("ok", Boolean.FALSE);
                out.put("error", error);
                out.put("cancelled", Boolean.TRUE);
                return Json.write(out);
            }
            return fail(error, false);
        }
    }

    /** 下载一条线路：返回的 {@link Attempt} 里 {@code transport} 决定要不要换代理再试一次。 */
    private static Attempt attempt(String url, String expect, long expectSize, File dest,
                                   Progress progress, int timeoutMs) {
        Attempt result = new Attempt();
        result.dest = dest;
        report(progress, 0, "连接");
        HttpURLConnection conn = null;
        InputStream in = null;
        OutputStream out = null;
        boolean created = false;
        boolean definitive = false;     // true = 包本身有问题（校验 / 大小），换线路也没用
        long total = 0;
        try {
            if (cancelled) {
                throw new Cancelled();
            }
            conn = open(url, timeoutMs);
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                // 4xx / 5xx 先当线路问题：换个代理有时真能拿到
                throw new IOException("下载失败：HTTP " + code);
            }
            long declared = conn.getContentLengthLong();
            if (expectSize > 0 && declared > 0 && declared != expectSize) {
                // 大小都摆不对，没必要下完再说
                throw new IOException("包大小对不上：索引说 " + expectSize + " 字节，服务器说 "
                        + declared + " 字节");
            }
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            in = conn.getInputStream();
            out = new FileOutputStream(dest);
            created = true;
            byte[] buffer = new byte[CHUNK];
            long reported = -2L;
            int read;
            while ((read = in.read(buffer)) > 0) {
                if (cancelled) {
                    throw new Cancelled();
                }
                out.write(buffer, 0, read);
                digest.update(buffer, 0, read);
                total += read;
                if (expectSize > 0 && total > expectSize) {
                    throw new IOException("包大小对不上：索引说 " + expectSize + " 字节，实际已经超过 "
                            + total + " 字节");
                }
                long percent = declared > 0 ? Math.min(100L, total * 100L / declared) : -1L;
                if (percent != reported) {
                    reported = percent;
                    report(progress, (int) percent, "下载");
                }
            }
            // Windows 上不关掉流就删不掉这个文件，所以验之前先收干净
            closeQuietly(out);
            out = null;
            closeQuietly(in);
            in = null;

            String actual = hex(digest.digest());
            result.sha = actual;
            result.size = total;
            if (!actual.equalsIgnoreCase(expect)) {
                // 校验不过就是包有问题，换线路也一样，直接报（顺便把文件删了）
                deleteQuietly(dest);
                definitive = true;
                throw new IOException("下载的文件校验不一致（SHA-256）：期望 " + expect
                        + "，实际 " + actual + "，已丢弃");
            }
            if (expectSize > 0 && total != expectSize) {
                deleteQuietly(dest);
                definitive = true;
                throw new IOException("包大小对不上：索引说 " + expectSize + " 字节，实际 " + total
                        + " 字节，已丢弃");
            }
            report(progress, 100, "完成");
            result.ok = true;
            return result;
        } catch (Cancelled c) {
            closeQuietly(out);
            out = null;
            closeQuietly(in);
            in = null;
            if (created) {
                deleteQuietly(dest);
            }
            result.cancelled = true;
            result.error = "已取消下载";
            return result;
        } catch (Throwable t) {
            closeQuietly(out);
            out = null;
            closeQuietly(in);
            in = null;
            if (created) {
                deleteQuietly(dest);
            }
            if (cancelled) {
                // 取消是在「等连接 / 等响应头」的时候按下的：按取消报，不算下载失败
                result.cancelled = true;
                result.error = "已取消下载";
                return result;
            }
            // 连接、DNS、TLS、读超时这些都算线路问题，值得换代理再试一次；
            // 校验 / 大小不对是包的问题，definitive 已经标好，不再重试
            result.transport = !definitive;
            result.error = message(t);
            if (result.error == null || result.error.isEmpty()) {
                result.error = "下载失败";
            }
            return result;
        } finally {
            closeQuietly(out);
            closeQuietly(in);
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {
                    // 断连接失败不影响结果
                }
            }
        }
    }

    // ── 网络小工具 ──────────────────────────────────────────────────────────

    /** 打开一个 GET 连接：超时、跟随跳转、UA 和 Accept 都按上游那套。 */
    private static HttpURLConnection open(String url, int timeoutMs) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(connectTimeout(url, timeoutMs));
        conn.setReadTimeout(timeoutMs > 0 ? timeoutMs : 30000);
        conn.setInstanceFollowRedirects(true);
        conn.setUseCaches(false);
        conn.setRequestProperty("Accept", "application/vnd.github+json");
        conn.setRequestProperty("User-Agent", USER_AGENT);
        return conn;
    }

    /** 连接超时：有代理兜底的地址只等 6 秒，没兜底的该等多久等多久。 */
    private static int connectTimeout(String url, int timeoutMs) {
        int base = timeoutMs > 0 ? timeoutMs : 15000;
        return mirrored(url).equals(url) ? base : Math.min(base, PROBE_CONNECT_MS);
    }

    /** 直连 GitHub 最近是不是挂过（挂过就先不用它，省一次连接超时）。 */
    private static boolean githubLooksDown() {
        long at = githubDownAt;
        return at != 0 && System.currentTimeMillis() - at < GITHUB_DOWN_TTL_MS;
    }

    /** 取一段文本（索引），最多 {@link #INDEX_LIMIT} 字节。 */
    private static String getText(String url, int timeoutMs) throws IOException {
        HttpURLConnection conn = null;
        InputStream in = null;
        try {
            conn = open(url, timeoutMs);
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + code);
            }
            long declared = conn.getContentLengthLong();
            if (declared > INDEX_LIMIT) {
                throw new IOException("索引太大（" + declared + " 字节，上限 8 MB）");
            }
            int initial = declared > 0 && declared < (256L * 1024L) ? (int) declared : 16 * 1024;
            in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream(initial);
            byte[] buffer = new byte[16 * 1024];
            long total = 0;
            int read;
            while ((read = in.read(buffer)) > 0) {
                total += read;
                if (total > INDEX_LIMIT) {
                    throw new IOException("索引太大（超过 8 MB）");
                }
                out.write(buffer, 0, read);
            }
            return out.toString("UTF-8");
        } finally {
            closeQuietly(in);
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {
                    // ignore
                }
            }
        }
    }

    /**
     * 给 GitHub 地址套上代理前缀（{@code net.rs::mirrored} 的翻版）：别的地址原样返回。
     * 包内可见，界面想在别处补一次代理重试可以直接用。
     */
    static String mirrored(String url) {
        if (url == null || url.isEmpty()) {
            return url;
        }
        for (String host : MIRROR_HOSTS) {
            if (url.startsWith(host)) {
                return MIRROR + url;
            }
        }
        return url;
    }

    // ── 校验 / 解析小工具 ───────────────────────────────────────────────────

    /** {@code rel} 相对 {@code base}（索引地址）解析；解析不了返回 null。规则见类注释第 5 条。 */
    private static String resolve(String base, String rel) {
        if (rel == null) {
            return null;
        }
        String path = rel.trim();
        if (path.isEmpty()) {
            return null;
        }
        if (path.indexOf("://") >= 0) {
            // 绝对地址：只放行 https，http / ftp / 自定义 scheme 一律不要
            return isHttps(path) ? path : null;
        }
        if (path.startsWith("/")) {
            // 绝对路径会把索引域名当根，等于让索引指定任意主机，不要
            return null;
        }
        String[] segments = path.split("/");
        for (String segment : segments) {
            if ("..".equals(segment)) {
                // 不许往上跳目录：这是把下载引到索引目录之外的另一种写法
                return null;
            }
        }
        if (!isHttps(base)) {
            return null;
        }
        int cut = base.lastIndexOf('/');
        if (cut < "https://".length()) {
            // 索引地址没有目录部分（比如 https://host），拼不了相对路径
            return null;
        }
        return base.substring(0, cut + 1) + path;
    }

    private static boolean isHttps(String url) {
        return url != null && url.toLowerCase(Locale.ROOT).startsWith("https://");
    }

    /** id 只认小写字母 / 数字 / 下划线，和 kmod 的 {@code mod.json} 同一条规矩。 */
    private static boolean validId(String id) {
        if (id == null || id.isEmpty()) {
            return false;
        }
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    /** 64 位十六进制（大小写都收）。 */
    private static boolean isSha256(String text) {
        if (text == null || text.length() != 64) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    /** 字符串字段：不是字符串就给空串（索引里字段缺得挺随意）。 */
    private static String text(Object value) {
        return value instanceof String ? (String) value : "";
    }

    /** 数字字段：小数、字符串、缺字段都退回 fallback。 */
    private static long asLong(Object value, long fallback) {
        if (value instanceof Number) {
            Number number = (Number) value;
            if (value instanceof Double || value instanceof Float) {
                double d = number.doubleValue();
                if (Double.isNaN(d) || Double.isInfinite(d) || d != Math.rint(d)) {
                    return fallback;
                }
                return (long) d;
            }
            return number.longValue();
        }
        return fallback;
    }

    private static boolean asBool(Object value) {
        return value instanceof Boolean && ((Boolean) value).booleanValue();
    }

    /** 字符串数组字段：只收字符串元素，其它类型跳过。 */
    private static List<Object> stringList(Object value) {
        List<Object> out = new ArrayList<Object>();
        List<Object> list = Json.array(value);
        if (list == null) {
            return out;
        }
        for (Object item : list) {
            if (item instanceof String) {
                out.add(item);
            }
        }
        return out;
    }

    private static String errorJson(String error) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.FALSE);
        out.put("error", error == null || error.isEmpty() ? "未知错误" : error);
        return Json.write(out);
    }

    private static String fail(String error, boolean wasCancelled) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("ok", Boolean.FALSE);
        out.put("error", error == null || error.isEmpty() ? "未知错误" : error);
        if (wasCancelled) {
            out.put("cancelled", Boolean.TRUE);
        }
        return Json.write(out);
    }

    private static void report(Progress progress, int percent, String phase) {
        if (progress == null) {
            return;
        }
        try {
            progress.onProgress(percent, phase);
        } catch (Throwable ignored) {
            // 回调自己炸了不该把下载带下水
        }
    }

    private static String message(Throwable t) {
        if (t == null) {
            return null;
        }
        String text = t.getMessage();
        return text == null || text.isEmpty() ? t.toString() : text;
    }

    private static String hex(byte[] data) {
        char[] digits = "0123456789abcdef".toCharArray();
        char[] out = new char[data.length * 2];
        for (int i = 0; i < data.length; i++) {
            int b = data[i] & 0xFF;
            out[i * 2] = digits[b >>> 4];
            out[i * 2 + 1] = digits[b & 0x0F];
        }
        return new String(out);
    }

    private static void deleteQuietly(File file) {
        if (file == null) {
            return;
        }
        try {
            if (file.exists() && !file.delete()) {
                // 删不掉就算了，反正调用方拿到的是 ok:false
                file.deleteOnExit();
            }
        } catch (Throwable ignored) {
            // ignore
        }
    }

    private static void closeQuietly(InputStream in) {
        if (in == null) {
            return;
        }
        try {
            in.close();
        } catch (Throwable ignored) {
            // ignore
        }
    }

    private static void closeQuietly(OutputStream out) {
        if (out == null) {
            return;
        }
        try {
            out.close();
        } catch (Throwable ignored) {
            // ignore
        }
    }

    /** 取消不是错误：单独一个异常类型，好和真的 IOException 分开处理。 */
    private static final class Cancelled extends IOException {
        private static final long serialVersionUID = 1L;

        Cancelled() {
            super("已取消下载");
        }
    }

    // ── 迷你 JSON ───────────────────────────────────────────────────────────

    /**
     * 够用的 JSON 读写（约 150 行）：解析出 {@code Map / List / String / Long / Double /
     * Boolean / null}，输出成合法 JSON 文本。
     *
     * <p>为什么不用 org.json：见类注释。这里只做目录用得上的那部分——数字、字符串、
     * 布尔、数组、对象，别的（注释、单引号、NaN）一概不认，认不出就抛
     * {@link IllegalArgumentException}，由调用方转成 {@code ok:false}。
     */
    static final class Json {

        private final String src;
        private int pos;

        private Json(String src) {
            this.src = src;
        }

        static Object parse(String text) {
            if (text == null) {
                throw new IllegalArgumentException("空内容");
            }
            Json parser = new Json(text);
            parser.space();
            Object value = parser.value();
            parser.space();
            if (parser.pos != parser.src.length()) {
                throw parser.error("后面还有多余内容");
            }
            return value;
        }

        static String write(Object value) {
            StringBuilder out = new StringBuilder(1024);
            writeTo(out, value);
            return out.toString();
        }

        @SuppressWarnings("unchecked")
        static Map<String, Object> object(Object value) {
            return value instanceof Map ? (Map<String, Object>) value : null;
        }

        @SuppressWarnings("unchecked")
        static List<Object> array(Object value) {
            return value instanceof List ? (List<Object>) value : null;
        }

        // 读 ────────────────────────────────────────────────────────────────

        private Object value() {
            if (pos >= src.length()) {
                throw error("内容不完整");
            }
            char c = src.charAt(pos);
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
                literal("true");
                return Boolean.TRUE;
            }
            if (c == 'f') {
                literal("false");
                return Boolean.FALSE;
            }
            if (c == 'n') {
                literal("null");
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
                char c = next();
                if (c == '}') {
                    return map;
                }
                if (c != ',') {
                    throw error("对象里少了逗号");
                }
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
                char c = next();
                if (c == ']') {
                    return list;
                }
                if (c != ',') {
                    throw error("数组里少了逗号");
                }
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
                switch (esc) {
                    case '"':
                        out.append('"');
                        break;
                    case '\\':
                        out.append('\\');
                        break;
                    case '/':
                        out.append('/');
                        break;
                    case 'b':
                        out.append('\b');
                        break;
                    case 'f':
                        out.append('\f');
                        break;
                    case 'n':
                        out.append('\n');
                        break;
                    case 'r':
                        out.append('\r');
                        break;
                    case 't':
                        out.append('\t');
                        break;
                    case 'u':
                        if (pos + 4 > src.length()) {
                            throw error("\\u 后面少了 4 位");
                        }
                        try {
                            out.append((char) Integer.parseInt(src.substring(pos, pos + 4), 16));
                        } catch (NumberFormatException e) {
                            throw error("\\u 后面不是十六进制");
                        }
                        pos += 4;
                        break;
                    default:
                        throw error("认不出的转义 \\" + esc);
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
                throw error("这里该有个值");
            }
            try {
                // 整数用 Long（size / downloads 这些不可能是小数），带小数点或指数的用 Double
                if (text.indexOf('.') < 0 && text.indexOf('e') < 0 && text.indexOf('E') < 0) {
                    return Long.valueOf(Long.parseLong(text));
                }
                return Double.valueOf(Double.parseDouble(text));
            } catch (NumberFormatException e) {
                throw error("数字写坏了：" + text);
            }
        }

        private void literal(String word) {
            if (!src.startsWith(word, pos)) {
                throw error("这里应该是 " + word);
            }
            pos += word.length();
        }

        private void expect(char c) {
            if (next() != c) {
                throw error("这里应该是 '" + c + "'");
            }
        }

        private char peek() {
            if (pos >= src.length()) {
                throw error("内容不完整");
            }
            return src.charAt(pos);
        }

        private char next() {
            if (pos >= src.length()) {
                throw error("内容不完整");
            }
            return src.charAt(pos++);
        }

        private void space() {
            while (pos < src.length()) {
                char c = src.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        private IllegalArgumentException error(String why) {
            return new IllegalArgumentException("JSON 第 " + (pos + 1) + " 个字符：" + why);
        }

        // 写 ────────────────────────────────────────────────────────────────

        private static void writeTo(StringBuilder out, Object value) {
            if (value == null) {
                out.append("null");
                return;
            }
            if (value instanceof String) {
                quote(out, (String) value);
                return;
            }
            if (value instanceof Boolean) {
                out.append(((Boolean) value).booleanValue() ? "true" : "false");
                return;
            }
            if (value instanceof Double || value instanceof Float) {
                double d = ((Number) value).doubleValue();
                if (Double.isNaN(d) || Double.isInfinite(d)) {
                    // JSON 没有 NaN / Infinity，写成 null 至少还是合法 JSON
                    out.append("null");
                } else if (d == Math.rint(d) && Math.abs(d) < 1e15) {
                    out.append((long) d);
                } else {
                    out.append(Double.toString(d));
                }
                return;
            }
            if (value instanceof Number) {
                out.append(value.toString());
                return;
            }
            if (value instanceof Map) {
                out.append('{');
                boolean first = true;
                for (Object entry : ((Map<?, ?>) value).entrySet()) {
                    Map.Entry<?, ?> pair = (Map.Entry<?, ?>) entry;
                    if (!first) {
                        out.append(',');
                    }
                    first = false;
                    quote(out, String.valueOf(pair.getKey()));
                    out.append(':');
                    writeTo(out, pair.getValue());
                }
                out.append('}');
                return;
            }
            if (value instanceof List) {
                out.append('[');
                boolean first = true;
                for (Object item : (List<?>) value) {
                    if (!first) {
                        out.append(',');
                    }
                    first = false;
                    writeTo(out, item);
                }
                out.append(']');
                return;
            }
            if (value instanceof Object[]) {
                out.append('[');
                Object[] items = (Object[]) value;
                for (int i = 0; i < items.length; i++) {
                    if (i > 0) {
                        out.append(',');
                    }
                    writeTo(out, items[i]);
                }
                out.append(']');
                return;
            }
            quote(out, value.toString());
        }

        private static void quote(StringBuilder out, String text) {
            out.append('"');
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                switch (c) {
                    case '"':
                        out.append("\\\"");
                        break;
                    case '\\':
                        out.append("\\\\");
                        break;
                    case '\b':
                        out.append("\\b");
                        break;
                    case '\f':
                        out.append("\\f");
                        break;
                    case '\n':
                        out.append("\\n");
                        break;
                    case '\r':
                        out.append("\\r");
                        break;
                    case '\t':
                        out.append("\\t");
                        break;
                    default:
                        if (c < 0x20) {
                            String hex = Integer.toHexString(c);
                            out.append("\\u");
                            for (int pad = hex.length(); pad < 4; pad++) {
                                out.append('0');
                            }
                            out.append(hex);
                        } else {
                            // 中文原样写：输出本来就是 UTF-8，读的一侧（JSON.parse / python）都认
                            out.append(c);
                        }
                }
            }
            out.append('"');
        }
    }
}
