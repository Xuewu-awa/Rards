package com.xuewu.xards;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Environment;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * kmod 数据目录的读写层。
 *
 * 只碰共享存储里的 kmod 目录，不跑 Lua、不碰游戏：
 *
 *   Android/media/&lt;包名&gt;/kmod/
 *   ├── mods/          &lt;id&gt;/ 文件夹 或 &lt;id&gt;.kmod
 *   ├── data/&lt;id&gt;/settings.json   模组的设置值（扁平 map）
 *   ├── logs/kmod.log             轮转日志，格式 "YYYY-MM-DD HH:MM:SS.mmm I/tag: msg"
 *   ├── state.json                 {"enabled":[ids],"language":"auto"}
 *   └── boot/                      崩溃相关的三个文件
 *
 * boot 三个文件的格式来自 kmod 的 kmod_boot.cpp：
 *   state.txt      crashes=&lt;n&gt;\nsafe=&lt;0|1&gt;\nphase=&lt;starting|stable&gt;\n
 *   crash.mark     首行 "kmod-crash"，第二行是崩溃时在跑的东西："mod:&lt;id&gt;:&lt;what&gt;" / "pak:&lt;name&gt;"，可能为空
 *   quarantine.txt 每行一个 "mod:&lt;id&gt;" 或 "pak:&lt;name&gt;"
 */
final class KmodStore {

    private static final String TAG = "RARDS.Kmod";

    /** 内嵌的 kmod 版本，换 .so 时要一起改（只用于依赖检查和显示） */
    static final String KMOD_VERSION = "0.4.1";

    /** RARDS 自己的版本（APK 的 versionName 沿用游戏版本号，所以另立一个） */
    static final String RARDS_VERSION = "0.6.3";

    /** 一个模组最多记这么多条 pak，防病态包把列表撑爆 */
    private static final int MAX_MOD_PAKS = 2000;
    /** 文件夹里找 pak 最多递归这么深 */
    private static final int MAX_PAK_DEPTH = 16;
    /** 每个 pak 最多列出这么多条冲突路径 */
    private static final int MAX_CONFLICT_PATHS = 10;
    /** 顶层「哪个资源被谁改了」最多列这么多条，剩下的只报 conflictsTruncated */
    private static final int MAX_TOP_CONFLICTS = 20;

    private final Context ctx;

    /**
     * pak 索引缓存：键是 {@code 名字|大小|修改时间}，文件一变键就变，旧的自然淘汰。
     * 只解析索引区（几十毫秒），第二次扫列表就不用再读了（P1-1 的冲突下钻靠这个提速）。
     */
    private final Map<String, PakIndex> pakIndexCache = new HashMap<>();

    KmodStore(Context ctx) {
        this.ctx = ctx;
    }

    // ==================== 路径 ====================

    /** Android/media/&lt;包名&gt;；拿不到时退回 /storage/emulated/0/Android/media/&lt;包名&gt; */
    File mediaRoot() {
        File[] dirs = ctx.getExternalMediaDirs();
        if (dirs != null) {
            for (File d : dirs) {
                if (d != null && d.getName().equals(ctx.getPackageName())) {
                    return d;
                }
            }
            if (dirs.length > 0 && dirs[0] != null) {
                return dirs[0];
            }
        }
        return new File(Environment.getExternalStorageDirectory(),
                "Android/media/" + ctx.getPackageName());
    }

    File kmodRoot()     { return new File(mediaRoot(), "kmod"); }
    File modsDir()      { return new File(kmodRoot(), "mods"); }
    File paksDir()      { return new File(kmodRoot(), "paks"); }
    File pakOrderFile() { return new File(kmodRoot(), "pak-order.txt"); }
    File dataDir()      { return new File(kmodRoot(), "data"); }
    File bootDir()      { return new File(kmodRoot(), "boot"); }
    File logsDir()      { return new File(kmodRoot(), "logs"); }
    File stateFile()    { return new File(kmodRoot(), "state.json"); }
    File logFile()      { return new File(logsDir(), "kmod.log"); }
    File dataOf(String id) { return new File(dataDir(), id); }
    File settingsOf(String id) { return new File(dataOf(id), "settings.json"); }

    // ==================== 基础 IO ====================

    private static String readText(File f) {
        if (f == null || !f.exists()) return null;
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(f.length() + 16, 1 << 20));
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } catch (Exception e) {
            Log.w(TAG, "读取失败: " + f, e);
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) { }
        }
    }

    private static boolean writeText(File f, String text) {
        File parent = f.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.exists()) {
            Log.w(TAG, "无法创建目录: " + parent);
            return false;
        }
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(f);
            out.write(text.getBytes("UTF-8"));
            return true;
        } catch (Exception e) {
            Log.w(TAG, "写入失败: " + f, e);
            return false;
        } finally {
            if (out != null) try { out.close(); } catch (Exception ignored) { }
        }
    }

    private static JSONObject readJsonObject(File f) {
        String text = readText(f);
        if (text == null) return null;
        try {
            return new JSONObject(text);
        } catch (Exception e) {
            return null;
        }
    }

    private static long dirSize(File f) {
        if (f == null || !f.exists()) return 0L;
        if (f.isFile()) return f.length();
        long total = 0L;
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) total += dirSize(k);
        }
        return total;
    }

    private static boolean deleteRecursive(File f) {
        if (f == null || !f.exists()) return false;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) deleteRecursive(k);
            }
        }
        return f.delete();
    }

    // ==================== 版本比较 ====================

    /** 按 x.y.z 逐段比较，缺的段补 0（1.101 &gt; 1.61，这一点和 kmod 一致） */
    static int compareVersion(String a, String b) {
        String[] pa = (a == null ? "0" : a).split("\\.");
        String[] pb = (b == null ? "0" : b).split("\\.");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            long va = i < pa.length ? parseLong(pa[i]) : 0L;
            long vb = i < pb.length ? parseLong(pb[i]) : 0L;
            if (va != vb) return va < vb ? -1 : 1;
        }
        return 0;
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s.trim());
        } catch (Exception e) {
            return 0L;
        }
    }

    /** cond 形如 "&gt;=0.2.0, &lt;2.0.0"，全部满足才算通过 */
    static boolean versionSatisfies(String have, String cond) {
        if (cond == null || cond.trim().isEmpty()) return true;
        for (String raw : cond.split(",")) {
            String c = raw.trim();
            if (c.isEmpty()) continue;
            String op = "=";
            String want;
            if (c.startsWith(">="))      { op = ">="; want = c.substring(2); }
            else if (c.startsWith("<=")) { op = "<="; want = c.substring(2); }
            else if (c.startsWith("==")) { op = "=";  want = c.substring(2); }
            else if (c.startsWith(">"))  { op = ">";  want = c.substring(1); }
            else if (c.startsWith("<"))  { op = "<";  want = c.substring(1); }
            else if (c.startsWith("="))  { op = "=";  want = c.substring(1); }
            else                          { want = c; }
            int cmp = compareVersion(have, want.trim());
            boolean ok;
            switch (op) {
                case ">=": ok = cmp >= 0; break;
                case "<=": ok = cmp <= 0; break;
                case ">":  ok = cmp > 0;  break;
                case "<":  ok = cmp < 0;  break;
                default:   ok = cmp == 0; break;
            }
            if (!ok) return false;
        }
        return true;
    }

    /** 把 "id>=1.0" 拆成 {id, ">=1.0"}；没有条件时条件为空串 */
    private static String[] splitDependency(String dep) {
        String s = dep.trim();
        int cut = -1;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '>' || c == '<' || c == '=') { cut = i; break; }
        }
        if (cut < 0) return new String[]{ s, "" };
        return new String[]{ s.substring(0, cut).trim(), s.substring(cut).trim() };
    }

    // ==================== 游戏版本 ====================

    String gameVersionFull() {
        try {
            PackageInfo info = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return info.versionName == null ? "" : info.versionName;
        } catch (Exception e) {
            return "";
        }
    }

    /** "1.61.27596" → "1.61"，kmod 的 kards 依赖条件用的就是这个 */
    String gameVersionShort() {
        String v = gameVersionFull();
        int first = v.indexOf('.');
        if (first < 0) return v;
        int second = v.indexOf('.', first + 1);
        return second < 0 ? v : v.substring(0, second);
    }

    // ==================== pak（kmod/paks） ====================

    /**
     * kmod 0.4 起自己挂载 kmod/paks 里的 pak，优先级高于游戏自带的包。
     * 顺序由 pak-order.txt 决定：一行一个文件名，按行挂载，越靠后优先级越高。
     * 停用用 .disabled 后缀——不是 .pak 结尾，kmod 就不会挂它。
     */
    List<String> readPakOrder() {
        List<String> out = new ArrayList<>();
        String text = readText(pakOrderFile());
        if (text == null) return out;
        for (String line : text.replace("\r\n", "\n").split("\n")) {
            String s = line.trim();
            if (!s.isEmpty() && !out.contains(s)) out.add(s);
        }
        return out;
    }

    private boolean writePakOrder(List<String> order) {
        StringBuilder sb = new StringBuilder();
        for (String s : order) sb.append(s).append('\n');
        return writeText(pakOrderFile(), sb.toString());
    }

    /** 一次 pak 扫描的结果：列表 + 全局冲突（哪个资源被两个以上的 pak 改了） */
    private static final class PakScan {
        final JSONArray paks = new JSONArray();
        final JSONArray conflicts = new JSONArray();
        boolean conflictsTruncated;
    }

    /** 一个 pak 的冲突情况：跟谁撞了、撞了几条路径、具体是哪几条 */
    private static final class PakConflicts {
        final Set<String> paks = new TreeSet<>();
        int count;
        final List<String> paths = new ArrayList<>();
    }

    /**
     * 扫 kmod/paks：pak 列表 + 索引信息 + 冲突下钻（替代原来的 pakListJson）。
     *
     * 排序还是 pak-order.txt 在前、剩下的按名字，**不按 enabled**（R-1）。
     * 索引走 {@link #pakIndexCache}：每次只读 footer + 索引区，文件没变就直接命中缓存，
     * 所以列表扫描不会因为放了几个 1 GB 的包就变慢。
     */
    private PakScan scanPaks() {
        PakScan out = new PakScan();
        try {
            final List<String> order = readPakOrder();
            List<File> files = new ArrayList<>();
            File[] kids = paksDir().listFiles();
            if (kids != null) {
                for (File f : kids) {
                    if (!f.isFile()) continue;
                    String n = f.getName().toLowerCase();
                    if (n.endsWith(".pak") || n.endsWith(".pak.disabled")) files.add(f);
                }
            }
            Collections.sort(files, new Comparator<File>() {
                @Override
                public int compare(File a, File b) {
                    int ia = order.indexOf(a.getName());
                    int ib = order.indexOf(b.getName());
                    if (ia < 0 && ib < 0) return a.getName().compareToIgnoreCase(b.getName());
                    if (ia < 0) return 1;
                    if (ib < 0) return -1;
                    return ia - ib;
                }
            });

            // 1. 读索引（带缓存）
            Map<String, PakIndex> indexes = new HashMap<>();
            Set<String> live = new HashSet<>();
            for (File f : files) {
                String key = pakCacheKey(f);
                live.add(key);
                indexes.put(f.getName(), cachedPakIndex(f, key));
            }
            prunePakCache(live);

            // 2. 路径哈希 -> 哪些 pak 里有这条路径。只有索引读得出来、没加密的能参加
            Map<Integer, List<String>> owners = new HashMap<>();
            Map<Integer, String> pathOfHash = new HashMap<>();
            for (File f : files) {
                PakIndex p = indexes.get(f.getName());
                if (!comparable(p)) continue;
                for (String path : p.allPaths) {
                    Integer h = Integer.valueOf(path.hashCode());
                    List<String> list = owners.get(h);
                    if (list == null) {
                        list = new ArrayList<>(2);
                        owners.put(h, list);
                        pathOfHash.put(h, path);
                    }
                    if (!list.contains(f.getName())) list.add(f.getName());
                }
            }

            // 3. 顶层：哪个资源被两个以上的 pak 改了（按路径排序，最多 MAX_TOP_CONFLICTS 条）
            List<String> shared = new ArrayList<>();
            for (Map.Entry<Integer, List<String>> e : owners.entrySet()) {
                if (e.getValue().size() < 2) continue;
                String path = pathOfHash.get(e.getKey());
                if (path != null) shared.add(path);
            }
            Collections.sort(shared);
            for (int i = 0; i < shared.size(); i++) {
                if (i >= MAX_TOP_CONFLICTS) {
                    out.conflictsTruncated = true;
                    break;
                }
                String path = shared.get(i);
                JSONObject o = new JSONObject();
                o.put("path", path);
                o.put("paks", new JSONArray(owners.get(Integer.valueOf(path.hashCode()))));
                out.conflicts.put(o);
            }

            // 4. 每个 pak：索引信息 + 自己的冲突
            for (int i = 0; i < files.size(); i++) {
                File f = files.get(i);
                PakIndex p = indexes.get(f.getName());
                JSONObject o = new JSONObject();
                o.put("name", f.getName());
                o.put("size", f.length());
                o.put("enabled", !f.getName().toLowerCase().endsWith(".disabled"));
                o.put("order", i);
                // 索引信息（P1-2 的界面直接读这几个；读不出来就用默认值，字段不能缺）
                o.put("pakVersion", p == null ? 0 : p.version);
                o.put("fileCount", p == null ? 0 : p.fileCount);
                o.put("encrypted", p != null && p.encrypted);
                o.put("indexHashOk", p != null && p.indexHashOk);
                o.put("indexSize", p == null ? 0L : p.indexSize);
                if (p != null && !p.ok()) o.put("pakError", p.error);
                // 路径超过 PakIndex.MAX_PATHS 时冲突只统计了前 20000 条，界面可以提示一句
                if (p != null && p.pathsTruncated) o.put("pathsTruncated", true);
                // 冲突下钻（P1-1）
                PakConflicts c = conflictsOf(f.getName(), p, owners);
                o.put("conflicts", new JSONArray(c.paks));
                o.put("conflictCount", c.count);
                o.put("conflictPaths", new JSONArray(c.paths));
                out.paks.put(o);
            }
        } catch (Throwable t) {
            // 一个坏 pak 不能把整个列表带崩：能扫出多少算多少
            Log.w(TAG, "读 pak 列表失败", t);
        }
        return out;
    }

    /** 这个 pak 能不能参加冲突比较：索引读出来了、没加密、有路径 */
    private static boolean comparable(PakIndex p) {
        return p != null && p.ok() && !p.encrypted && !p.allPaths.isEmpty();
    }

    /** 一个 pak 的冲突：哪些 pak 跟它改过同一个资源、一共几条路径、具体哪几条（最多 10 条） */
    private static PakConflicts conflictsOf(String name, PakIndex p, Map<Integer, List<String>> owners) {
        PakConflicts c = new PakConflicts();
        if (!comparable(p)) return c;
        Set<Integer> counted = new HashSet<>();
        for (String path : p.allPaths) {
            Integer h = Integer.valueOf(path.hashCode());
            List<String> list = owners.get(h);
            if (list == null || list.size() < 2) continue;
            boolean others = false;
            for (int i = 0; i < list.size(); i++) {
                if (!name.equals(list.get(i))) {
                    others = true;
                    break;
                }
            }
            if (!others) continue;
            if (counted.add(h)) c.count++;
            for (int i = 0; i < list.size(); i++) {
                String n = list.get(i);
                if (!name.equals(n)) c.paks.add(n);
            }
            if (c.paths.size() < MAX_CONFLICT_PATHS) c.paths.add(path);
        }
        return c;
    }

    private static String pakCacheKey(File f) {
        return f.getName() + "|" + f.length() + "|" + f.lastModified();
    }

    private PakIndex cachedPakIndex(File f, String key) {
        synchronized (pakIndexCache) {
            PakIndex p = pakIndexCache.get(key);
            if (p != null) return p;
            p = PakIndex.read(f);
            pakIndexCache.put(key, p);
            return p;
        }
    }

    /** 只留这一轮见过的键：文件改过 / 删掉了的旧条目顺手扔掉 */
    private void prunePakCache(Set<String> live) {
        synchronized (pakIndexCache) {
            Iterator<String> it = pakIndexCache.keySet().iterator();
            while (it.hasNext()) {
                if (!live.contains(it.next())) it.remove();
            }
        }
    }

    /** 深度校验完把结果放回缓存，下次扫列表不用再解析一遍索引 */
    private void rememberPakIndex(File f, PakIndex p) {
        if (f == null || p == null) return;
        synchronized (pakIndexCache) {
            pakIndexCache.put(pakCacheKey(f), p);
        }
    }

    /**
     * 深度校验一个 pak（名字带不带 `.disabled` 都行）。
     *
     * 返回 JSON：
     * {@code {ok,name,size,version,encrypted,indexHashOk,indexSize,fileCount,
     *          fileHashOk,fileHashChecked,fileHashCount,mismatchCount,mismatch,note,pathsSample}}
     *
     * deep=false 只重算索引哈希（毫秒级）；deep=true 会把每个文件的数据读一遍算 SHA-1，
     * 大包要几秒，所以只在用户点「深度校验」时调用。
     */
    String verifyPak(String name, boolean deep) {
        JSONObject out = new JSONObject();
        String asked = name == null ? "" : name.trim();
        try {
            File f = findPakFile(asked);
            if (f == null) {
                out.put("ok", false);
                out.put("name", asked);
                out.put("error", "kmod/paks 里没有 " + asked);
                return out.toString();
            }
            PakIndex p = PakIndex.verify(f, deep);
            out.put("ok", p.ok());
            out.put("name", f.getName());
            out.put("size", p.fileSize);
            out.put("version", p.version);
            out.put("encrypted", p.encrypted);
            out.put("indexHashOk", p.indexHashOk);
            out.put("indexSize", p.indexSize);
            out.put("fileCount", p.fileCount);
            out.put("fileHashOk", p.fileHashOk);
            out.put("fileHashChecked", p.fileHashChecked);
            out.put("fileHashCount", p.fileHashCount);
            out.put("mismatchCount", p.fileHashMismatchCount);
            out.put("mismatch", new JSONArray(p.fileHashMismatch));
            out.put("note", p.verifyNote == null ? "" : p.verifyNote);
            out.put("pathsSample", new JSONArray(p.paths));
            if (!p.ok()) out.put("error", p.error == null ? "pak 读不出来" : p.error);
            rememberPakIndex(f, p);
        } catch (Exception e) {
            Log.w(TAG, "校验 pak 失败: " + name, e);
            try {
                out.put("ok", false);
                out.put("name", asked);
                out.put("error", e.getMessage() == null ? String.valueOf(e) : e.getMessage());
            } catch (Exception ignored) { }
        }
        return out.toString();
    }

    /** 按名字在 kmod/paks 里找 pak：允许带 / 不带 `.disabled`，只认目录里那一个文件 */
    private File findPakFile(String name) {
        if (name == null) return null;
        String base = name.trim();
        int slash = Math.max(base.lastIndexOf('/'), base.lastIndexOf('\\'));
        if (slash >= 0) base = base.substring(slash + 1);
        if (base.isEmpty()) return null;
        File dir = paksDir();
        File f = new File(dir, base);
        if (f.isFile()) return f;
        String lower = base.toLowerCase();
        File alt;
        if (lower.endsWith(".disabled")) {
            alt = new File(dir, base.substring(0, base.length() - ".disabled".length()));
        } else {
            alt = new File(dir, base + ".disabled");
        }
        return alt.isFile() ? alt : null;
    }

    /** 启用/停用只是改文件名后缀，同时把顺序表里的名字跟着改 */
    String setPakEnabled(String name, boolean enable) {
        JSONObject out = new JSONObject();
        try {
            File src = new File(paksDir(), name);
            if (!src.isFile()) {
                out.put("ok", false);
                out.put("error", "找不到 " + name);
                return out.toString();
            }
            String target = name;
            if (enable) {
                if (target.toLowerCase().endsWith(".disabled")) {
                    target = target.substring(0, target.length() - 9);
                }
            } else if (!target.toLowerCase().endsWith(".disabled")) {
                target = target + ".disabled";
            }

            File dst = new File(paksDir(), target);
            boolean ok = target.equals(name) || src.renameTo(dst);

            List<String> order = readPakOrder();
            int at = order.indexOf(name);
            if (at >= 0) order.set(at, target);
            else if (ok) order.add(target);
            writePakOrder(order);

            out.put("ok", ok);
            out.put("name", target);
            out.put("enabled", enable);
            if (!ok) out.put("error", "改名失败");
        } catch (Exception e) {
            try { out.put("ok", false); out.put("error", String.valueOf(e)); } catch (Exception ignored) { }
        }
        return out.toString();
    }

    String setPakOrder(String orderJson) {
        JSONObject out = new JSONObject();
        try {
            List<String> order = new ArrayList<>();
            JSONArray arr = new JSONArray(orderJson == null ? "[]" : orderJson);
            for (int i = 0; i < arr.length(); i++) {
                String s = arr.optString(i, "");
                if (!s.isEmpty()) order.add(s);
            }
            boolean ok = writePakOrder(order);
            out.put("ok", ok);
            out.put("count", order.size());
        } catch (Exception e) {
            try { out.put("ok", false); out.put("error", String.valueOf(e)); } catch (Exception ignored) { }
        }
        return out.toString();
    }

    String deletePak(String name) {
        JSONObject out = new JSONObject();
        try {
            File f = new File(paksDir(), name);
            boolean ok = !f.exists() || f.delete();
            List<String> order = readPakOrder();
            order.remove(name);
            writePakOrder(order);
            out.put("ok", ok);
            out.put("name", name);
        } catch (Exception e) {
            try { out.put("ok", false); out.put("error", String.valueOf(e)); } catch (Exception ignored) { }
        }
        return out.toString();
    }

    // ==================== 模组扫描 ====================

    static final class Mod {
        String id;
        /** mods/ 里的实际名字：`<id>/` 或用户装进来时的原文件名 */
        String fileName;
        String name;
        String version;
        String author;
        String description;
        String source;          // "folder" / "kmod"
        String status;          // 见 status 说明
        String statusDetail;
        boolean enabled;
        boolean platformOk = true;
        boolean hasNative;
        boolean quarantined;
        boolean hasSettings;
        long size;
        long mtime;
        /** mod.json 里声明的 paks + 包里/文件夹里真找到的（声明在前） */
        List<String> paks = new ArrayList<>();
        /** pak 是哪来的：manifest / zip / folder / 空串 */
        String pakSource = "";
        boolean hasPaks;
        List<String> depends = new ArrayList<>();
        List<String> permissions = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        JSONArray settingsSchema = new JSONArray();
    }

    /** 扫一遍 mods/，返回 JSON：{"ok":true,"root":..,"mods":[..]} */
    String scanJson() {
        JSONObject out = new JSONObject();
        List<Mod> mods = new ArrayList<>();
        try {
            File dir = modsDir();
            JSONObject state = readState();
            List<String> enabledIds = enabledIds(state);
            List<String> quarantined = quarantineList("mod");
            String kards = gameVersionShort();

            Map<String, String> versionsById = new HashMap<>();

            File[] kids = dir.listFiles();
            if (kids != null) {
                for (File kid : kids) {
                    String lower = kid.getName().toLowerCase();
                    if (kid.isDirectory()) {
                        Mod m = readFromFolder(kid);
                        if (m != null) mods.add(m);
                    } else if (lower.endsWith(".kmod") || lower.endsWith(".zip")) {
                        Mod m = readFromPackage(kid);
                        if (m != null) mods.add(m);
                    }
                }
            }

            // 同一个 id 只留一条：文件夹优先（kmod 也是文件夹优先），否则留最新的包。
            // 不然升级时残留的旧文件会变成两张一模一样的卡。
            Map<String, Mod> byId = new HashMap<>();
            List<Mod> unique = new ArrayList<>();
            for (Mod m : mods) {
                Mod prev = byId.get(m.id);
                if (prev == null) {
                    byId.put(m.id, m);
                    unique.add(m);
                    continue;
                }
                boolean prevFolder = "folder".equals(prev.source);
                boolean thisFolder = "folder".equals(m.source);
                if (prevFolder) continue;
                if (thisFolder || m.mtime > prev.mtime) {
                    unique.set(unique.indexOf(prev), m);
                    byId.put(m.id, m);
                }
            }
            mods = unique;

            for (Mod m : mods) {
                m.enabled = enabledIds.contains(m.id);
                m.quarantined = quarantined.contains(m.id);
                versionsById.put(m.id, m.version);
            }

            // 依赖检查（要等所有 mod 的版本都读出来）
            for (Mod m : mods) {
                checkDependencies(m, versionsById, kards);
                m.status = computeStatus(m);
            }

            // 固定顺序：新装的在上，其次按 id。
            // 这里**不能**按 enabled 排——一开关卡片就会换位置（R-1 回归）。
            Collections.sort(mods, new Comparator<Mod>() {
                @Override
                public int compare(Mod a, Mod b) {
                    if (a.mtime != b.mtime) return a.mtime > b.mtime ? -1 : 1;
                    return a.id.compareToIgnoreCase(b.id);
                }
            });

            JSONArray arr = new JSONArray();
            for (Mod m : mods) arr.put(modToJson(m));

            // pak 列表 + 冲突下钻（索引有缓存，模组再多也只多读一遍目录）
            PakScan paks = scanPaks();

            out.put("ok", true);
            out.put("root", kmodRoot().getAbsolutePath());
            out.put("mods", arr);
            out.put("paks", paks.paks);
            out.put("conflicts", paks.conflicts);
            out.put("conflictsTruncated", paks.conflictsTruncated);
            out.put("paksDir", paksDir().getAbsolutePath());
            out.put("count", mods.size());
            out.put("enabledCount", countEnabled(mods));
            out.put("totalSize", sumSize(mods));
            out.put("kmodVersion", KMOD_VERSION);
            out.put("gameVersion", gameVersionFull());
        } catch (Exception e) {
            Log.e(TAG, "扫描模组失败", e);
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(e));
            } catch (Exception ignored) { }
        }
        return out.toString();
    }

    private int countEnabled(List<Mod> mods) {
        int n = 0;
        for (Mod m : mods) if (m.enabled) n++;
        return n;
    }

    private long sumSize(List<Mod> mods) {
        long n = 0;
        for (Mod m : mods) n += m.size;
        return n;
    }

    private Mod readFromFolder(File dir) {
        Mod m = new Mod();
        m.id = dir.getName();
        m.fileName = dir.getName();
        m.source = "folder";
        m.size = dirSize(dir);
        m.mtime = dir.lastModified();

        JSONObject manifest = readJsonObject(new File(dir, "mod.json"));
        if (manifest == null) {
            m.problems.add("缺少 mod.json");
            return m;
        }
        fillManifest(m, manifest);
        // 文件夹里物理带的 *.pak（P1-3），路径相对模组文件夹，如 "paks/card.pak"
        List<String> found = new ArrayList<>();
        collectFolderPaks(dir, "", found, 0);
        Collections.sort(found);
        mergePaks(m, found, "folder");
        m.hasNative = new File(dir, "native").isDirectory();
        boolean hasLua = new File(dir, "main.lua").isFile() || new File(dir, "Scripts/main.lua").isFile();
        if (!hasLua && !m.hasNative) m.problems.add("缺少 main.lua");
        return m;
    }

    private Mod readFromPackage(File zipFile) {
        Mod m = new Mod();
        String base = zipFile.getName();
        int dot = base.lastIndexOf('.');
        m.id = dot > 0 ? base.substring(0, dot) : base;   // 暂时用文件名兜底，读到 mod.json 后以 id 为准
        m.fileName = base;
        m.source = "kmod";
        m.size = zipFile.length();
        m.mtime = zipFile.lastModified();

        ZipFile zf = null;
        try {
            zf = new ZipFile(zipFile);
            String prefix = findManifestPrefix(zf);
            if (prefix == null) {
                m.problems.add("包里没有 mod.json");
                return m;
            }
            JSONObject manifest = new JSONObject(readZipEntryText(zf, prefix + "mod.json"));
            fillManifest(m, manifest);
            // 包里物理带的 *.pak（P1-3）：kmod 自己会把它们装进 paks/，更新模组时会覆盖同名 pak
            mergePaks(m, collectZipPaks(zf), "zip");
            if (containsPrefix(zf, prefix + "native/")) m.hasNative = true;
            boolean hasLua = zf.getEntry(prefix + "main.lua") != null
                    || zf.getEntry(prefix + "Scripts/main.lua") != null;
            if (!hasLua && !m.hasNative) m.problems.add("缺少 main.lua");
        } catch (Exception e) {
            m.problems.add("包损坏: " + e.getMessage());
        } finally {
            if (zf != null) try { zf.close(); } catch (Exception ignored) { }
        }
        return m;
    }

    /**
     * 合并 pak 清单（P1-3）：`mod.json` 里声明的放前面，包里 / 文件夹里真找到的补在后面（不重复）。
     * pakSource 优先 "manifest"——作者声明过就以声明为准。
     */
    private static void mergePaks(Mod m, List<String> found, String source) {
        boolean declared = !m.paks.isEmpty();
        if (found != null) {
            for (String s : found) {
                if (s == null || s.isEmpty() || m.paks.contains(s)) continue;
                if (m.paks.size() >= MAX_MOD_PAKS) break;
                m.paks.add(s);
            }
        }
        if (!m.paks.isEmpty() && !declared) m.pakSource = source;
        m.hasPaks = !m.paks.isEmpty();
    }

    /** 文件夹里递归找 *.pak（`.pak.disabled` 不算：它不是 .pak 结尾，kmod 也不会挂它） */
    private static void collectFolderPaks(File dir, String prefix, List<String> out, int depth) {
        if (dir == null || depth > MAX_PAK_DEPTH || out.size() >= MAX_MOD_PAKS) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (out.size() >= MAX_MOD_PAKS) return;
            String name = k.getName();
            if (k.isDirectory()) {
                collectFolderPaks(k, prefix + name + "/", out, depth + 1);
            } else if (name.toLowerCase().endsWith(".pak")) {
                out.add(prefix + name);
            }
        }
    }

    /** 包里物理带的 *.pak 条目（跳过目录，条目名原样保留） */
    private static List<String> collectZipPaks(ZipFile zf) {
        List<String> out = new ArrayList<>();
        if (zf == null) return out;
        java.util.Enumeration<? extends ZipEntry> en = zf.entries();
        while (en.hasMoreElements()) {
            if (out.size() >= MAX_MOD_PAKS) break;
            ZipEntry e = en.nextElement();
            if (e.isDirectory()) continue;
            String n = e.getName();
            if (!n.toLowerCase().endsWith(".pak")) continue;
            if (!out.contains(n)) out.add(n);
        }
        Collections.sort(out);
        return out;
    }

    private static boolean containsPrefix(ZipFile zf, String prefix) {
        java.util.Enumeration<? extends ZipEntry> en = zf.entries();
        while (en.hasMoreElements()) {
            if (en.nextElement().getName().startsWith(prefix)) return true;
        }
        return false;
    }

    /** .kmod 里 mod.json 可能在根，也可能被塞进一层目录 */
    private static String findManifestPrefix(ZipFile zf) {
        if (zf.getEntry("mod.json") != null) return "";
        java.util.Enumeration<? extends ZipEntry> en = zf.entries();
        while (en.hasMoreElements()) {
            String n = en.nextElement().getName();
            if (n.endsWith("/mod.json") && n.indexOf('/') == n.lastIndexOf('/')) {
                return n.substring(0, n.length() - "mod.json".length());
            }
        }
        return null;
    }

    private static String readZipEntryText(ZipFile zf, String name) throws IOException {
        ZipEntry e = zf.getEntry(name);
        if (e == null) return null;
        InputStream in = zf.getInputStream(e);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } finally {
            try { in.close(); } catch (Exception ignored) { }
        }
    }

    private void fillManifest(Mod m, JSONObject manifest) {
        // mod.json 里的 id 才是 kmod 认的 id，文件名只是给人看的（R-2）
        String declaredId = manifest.optString("id", "").trim();
        if (!declaredId.isEmpty()) {
            if (declaredId.matches("^[a-z0-9_]+$")) {
                m.id = declaredId;
            } else {
                m.problems.add("id 只能用小写字母、数字、下划线（" + declaredId + "）");
            }
        }
        m.name = firstNonEmpty(manifest.optString("name", ""), m.id);
        m.version = manifest.optString("version", "");
        m.author = manifest.optString("author", "");
        m.description = manifest.optString("description", "");

        JSONArray deps = manifest.optJSONArray("depends");
        if (deps != null) {
            for (int i = 0; i < deps.length(); i++) {
                String d = deps.optString(i, "").trim();
                if (!d.isEmpty()) m.depends.add(d);
            }
        }

        JSONArray perms = manifest.optJSONArray("permissions");
        if (perms != null) {
            for (int i = 0; i < perms.length(); i++) {
                String p = perms.optString(i, "").trim();
                if (!p.isEmpty()) m.permissions.add(p);
            }
        }

        JSONArray platforms = manifest.optJSONArray("platform");
        if (platforms != null && platforms.length() > 0) {
            boolean android = false;
            for (int i = 0; i < platforms.length(); i++) {
                String p = platforms.optString(i, "");
                if ("Android".equalsIgnoreCase(p)) { android = true; break; }
            }
            m.platformOk = android;
        }

        JSONArray settings = manifest.optJSONArray("settings");
        if (settings != null) {
            m.settingsSchema = settings;
            m.hasSettings = settings.length() > 0;
        }

        // paks：作者声明的先在前面（P1-3），真找到的由 mergePaks 补在后面
        JSONArray paks = manifest.optJSONArray("paks");
        if (paks != null) {
            for (int i = 0; i < paks.length(); i++) {
                String p = paks.optString(i, "").trim();
                if (!p.isEmpty() && !m.paks.contains(p) && m.paks.size() < MAX_MOD_PAKS) {
                    m.paks.add(p);
                }
            }
            if (!m.paks.isEmpty()) m.pakSource = "manifest";
        }

        m.hasNative = manifest.has("native");
    }

    private static String firstNonEmpty(String a, String b) {
        return (a != null && !a.isEmpty()) ? a : b;
    }

    private void checkDependencies(Mod m, Map<String, String> versionsById, String kards) {
        for (String dep : m.depends) {
            String[] parts = splitDependency(dep);
            String id = parts[0];
            String cond = parts[1];
            if (id.isEmpty()) continue;
            String have;
            if ("kmod".equals(id)) {
                have = KMOD_VERSION;
            } else if ("kards".equals(id)) {
                have = kards;
            } else {
                have = versionsById.get(id);
                if (have == null) {
                    m.problems.add("缺少依赖: " + id);
                    continue;
                }
            }
            if (!versionSatisfies(have, cond)) {
                m.problems.add("依赖版本不符: " + dep + "（当前 " + have + "）");
            }
        }
    }

    private String computeStatus(Mod m) {
        if (m.quarantined) {
            m.statusDetail = "上次崩溃时正在运行它，已被隔离；重新启用后下次启动会再试一次";
            return "crashed";
        }
        if (!m.problems.isEmpty()) {
            m.statusDetail = m.problems.get(0);
            return "error";
        }
        if (!m.platformOk) {
            m.statusDetail = "这个模组不支持 Android，加载器会跳过它";
            return "platform";
        }
        if (!m.enabled) {
            m.statusDetail = "已停用";
            return "disabled";
        }
        m.statusDetail = "已启用，下次启动游戏时由 kmod 加载";
        return "enabled";
    }

    private JSONObject modToJson(Mod m) throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", m.id);
        o.put("name", m.name);
        o.put("file", m.fileName == null ? "" : m.fileName);
        o.put("version", m.version);
        o.put("author", m.author);
        o.put("description", m.description);
        o.put("source", m.source);
        o.put("status", m.status);
        o.put("statusDetail", m.statusDetail == null ? "" : m.statusDetail);
        o.put("enabled", m.enabled);
        o.put("quarantined", m.quarantined);
        o.put("hasSettings", m.hasSettings);
        o.put("hasNative", m.hasNative);
        o.put("size", m.size);
        o.put("mtime", m.mtime);
        o.put("depends", new JSONArray(m.depends));
        o.put("permissions", new JSONArray(m.permissions));
        o.put("problems", new JSONArray(m.problems));
        o.put("settingsCount", m.settingsSchema.length());
        // 包里带的 pak（P1-3）：pakCount 给角标，paks 给详情，pakNote 给一句「更新会覆盖」
        o.put("paks", new JSONArray(m.paks));
        o.put("pakCount", m.paks.size());
        o.put("pakSource", m.pakSource == null ? "" : m.pakSource);
        o.put("hasPaks", m.hasPaks);
        if (!m.paks.isEmpty()) o.put("pakNote", "更新这个模组会覆盖同名 pak");
        return o;
    }

    // ==================== state.json ====================

    private JSONObject readState() {
        JSONObject o = readJsonObject(stateFile());
        if (o == null) o = new JSONObject();
        return o;
    }

    private List<String> enabledIds(JSONObject state) {
        List<String> list = new ArrayList<>();
        JSONArray arr = state.optJSONArray("enabled");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                String id = arr.optString(i, "");
                if (!id.isEmpty() && !list.contains(id)) list.add(id);
            }
        }
        return list;
    }

    /** 只改 enabled，其它字段（language 等）原样保留 */
    String setEnabled(String id, boolean enable) {
        JSONObject out = new JSONObject();
        try {
            JSONObject state = readState();
            List<String> ids = enabledIds(state);
            if (enable) {
                if (!ids.contains(id)) ids.add(id);
            } else {
                ids.remove(id);
            }
            JSONArray arr = new JSONArray();
            for (String s : ids) arr.put(s);
            state.put("enabled", arr);
            if (!state.has("language")) state.put("language", "auto");

            boolean ok = writeText(stateFile(), state.toString(2));
            out.put("ok", ok);
            out.put("id", id);
            out.put("enabled", enable);
            if (!ok) out.put("error", "写入 state.json 失败: " + stateFile().getAbsolutePath());
        } catch (Exception e) {
            Log.e(TAG, "写 state.json 失败", e);
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(e));
            } catch (Exception ignored) { }
        }
        return out.toString();
    }

    /** 导出整合包用：已启用的模组源（.kmod 文件或模组文件夹） */
    List<File> enabledModFiles() {
        List<File> out = new ArrayList<>();
        JSONObject state = readState();
        for (String id : enabledIds(state)) {
            File folder = new File(modsDir(), id);
            if (folder.isDirectory()) {
                out.add(folder);
                continue;
            }
            // 文件名不再等于 id，得按 mod.json 的 id 找（R-2）
            File pkg = findModPackage(id);
            if (pkg != null) out.add(pkg);
        }
        return out;
    }

    // ==================== 安装 / 删除 ====================

    /** 兼容旧调用：文件名就是显示名 */
    String install(File src) {
        return install(src, src == null ? null : src.getName());
    }

    /**
     * 装一个 .kmod / .zip / .pak / .xip。
     *
     * 从 0.4.3 起保留用户装进来的原文件名（只清理路径分隔符等非法字符），
     * 不再改写成 `&lt;id&gt;.kmod`——kmod 认的是 mod.json 里的 id，文件名只是给人看的。
     * 同一个 id 升级时替换掉旧文件（哪怕旧文件叫别的名字）。
     *
     * 类型判断先看名字、再看内容：文件管理器给的 content:// 经常只剩一串 id，
     * 光看后缀会把好好的 pak 挡在门外（旧版支持 .pak / .xip，新版不能少）。
     */
    String install(File src, String displayName) {
        JSONObject out = new JSONObject();
        ZipFile zf = null;
        try {
            if (src == null || !src.exists()) throw new IOException("文件不存在");

            String kind = classify(src, displayName);
            if ("pak".equals(kind)) {
                return installPak(src, displayName);
            }
            if ("xip".equals(kind)) {
                return installXip(src, displayName);
            }
            if (!"mod".equals(kind)) {
                throw new IOException("认不出这个文件：脚本模组要含 mod.json（.kmod / .zip），"
                        + "pak 要看尾部索引（.pak），整合包是装着 pak 的 zip（.xip）"
                        + (displayName == null ? "" : "：" + displayName));
            }

            zf = new ZipFile(src);
            String prefix = findManifestPrefix(zf);
            if (prefix == null) throw new IOException("不是有效的 .kmod（包里没有 mod.json）");

            JSONObject manifest = new JSONObject(readZipEntryText(zf, prefix + "mod.json"));
            String id = manifest.optString("id", "").trim();
            if (id.isEmpty()) throw new IOException("mod.json 里没有 id");
            if (!id.matches("^[a-z0-9_]+$")) throw new IOException("id 只能用小写字母、数字、下划线：" + id);

            File targetDir = modsDir();
            if (!targetDir.exists() && !targetDir.mkdirs() && !targetDir.exists()) {
                throw new IOException("无法创建 " + targetDir.getAbsolutePath());
            }

            String name = safeFileName(displayName, id, ".kmod");
            File target = new File(targetDir, name);

            // 同 id 的旧包（可能叫别的名字）：升级就是换掉它
            File sameId = findModPackage(id);
            if (sameId != null && !sameId.equals(target)) {
                // 目标名已经被别的模组占着时，别覆盖别人：换个文件名
                if (target.exists() && !id.equals(readPackageId(target))) {
                    target = uniqueTarget(target);
                }
                if (sameId.exists() && !sameId.delete()) {
                    throw new IOException("旧版本正在使用，无法覆盖: " + sameId.getName());
                }
            } else if (target.exists() && sameId == null && !id.equals(readPackageId(target))) {
                // 没有同 id 的包，但目标文件名被另一个模组用着
                target = uniqueTarget(target);
            }

            // 先写临时文件再改名：中途失败不会留下半个包
            File tmp = new File(targetDir, target.getName() + ".part");
            deleteRecursive(tmp);
            try {
                copyFile(src, tmp);
                if (target.exists() && !target.delete()) throw new IOException("旧文件删不掉: " + target.getName());
                if (!tmp.renameTo(target)) {
                    copyFile(tmp, target);
                    deleteRecursive(tmp);
                }
            } catch (IOException e) {
                deleteRecursive(tmp);
                throw e;
            }

            // 同 id 的文件夹版本会被 kmod 认成同一个 mod，文件夹优先，提示一下
            File folderTwin = new File(targetDir, id);
            boolean folderExists = folderTwin.isDirectory();

            out.put("ok", true);
            out.put("id", id);
            out.put("name", manifest.optString("name", id));
            out.put("file", target.getName());
            out.put("folderTwin", folderExists);
            out.put("path", target.getAbsolutePath());
        } catch (Exception e) {
            Log.e(TAG, "安装失败", e);
            try {
                out.put("ok", false);
                out.put("error", e.getMessage() == null ? String.valueOf(e) : e.getMessage());
            } catch (Exception ignored) { }
        } finally {
            if (zf != null) try { zf.close(); } catch (Exception ignored) { }
        }
        return out.toString();
    }

    private static boolean looksLikePak(String name) {
        return name != null && name.toLowerCase().endsWith(".pak");
    }

    /**
     * 判断一个来源文件是哪种东西：``mod`` / ``pak`` / ``xip``，认不出来返回 null。
     *
     * 先看内容、再看名字：
     *   1. zip 里有 mod.json          → mod
     *   2. zip 里有 .pak（整合包）     → xip
     *   3. pak 尾部索引能读到          → pak
     *   4. 都没认出来，才信后缀
     *
     * 名字只当提示：content:// 的 DISPLAY_NAME 有时是空的，`uri.getLastPathSegment()`
     * 又是一串数字。顺序也不能反——整合包本身是个 zip，里面那个 pak 的尾部特征就躺在
     * 文件末尾 4 KB 里，先看 footer 会把整合包误判成 pak。
     */
    private String classify(File src, String displayName) {
        String lower = displayName == null ? "" : displayName.toLowerCase();
        boolean nameSaysPak = lower.endsWith(".pak") || lower.endsWith(".pak.disabled");
        boolean nameSaysXip = lower.endsWith(".xip");
        boolean nameSaysMod = lower.endsWith(".kmod") || lower.endsWith(".zip");

        if (hasModManifest(src)) return "mod";
        if (countPakEntries(src) > 0) return "xip";
        if (looksLikePakFile(src)) return "pak";

        if (nameSaysXip) return "xip";          // 交给它报「里面没有 pak」
        if (nameSaysPak) return "pak";          // 交给 installPak 报尾部校验失败
        if (nameSaysMod) return "mod";          // 交给它报「没有 mod.json」
        return null;
    }

    /** 包里有没有 mod.json（zip 结构，任意一层） */
    private boolean hasModManifest(File src) {
        ZipFile zf = null;
        try {
            zf = new ZipFile(src);
            return findManifestPrefix(zf) != null;
        } catch (Exception e) {
            return false;
        } finally {
            if (zf != null) try { zf.close(); } catch (Exception ignored) { }
        }
    }

    /** 尾部有没有 pak v11 索引（zip 一律不算：pak 不是 zip，开头不会是 PK\x03\x04） */
    private static boolean looksLikePakFile(File src) {
        try {
            if (isZipFile(src)) return false;
            return PakIndex.read(src).ok();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 开头四个字节是不是 zip 本地文件头 */
    private static boolean isZipFile(File src) {
        InputStream in = null;
        try {
            in = new FileInputStream(src);
            byte[] head = new byte[4];
            int got = 0;
            while (got < 4) {
                int n = in.read(head, got, 4 - got);
                if (n <= 0) return false;
                got += n;
            }
            return head[0] == 'P' && head[1] == 'K' && head[2] == 3 && head[3] == 4;
        } catch (Exception e) {
            return false;
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) { }
        }
    }

    /** zip 里有多少个 .pak（整合包判定用） */
    private static int countPakEntries(File src) {
        ZipFile zf = null;
        try {
            zf = new ZipFile(src);
            int n = 0;
            for (java.util.Enumeration<? extends java.util.zip.ZipEntry> e = zf.entries();
                 e.hasMoreElements(); ) {
                java.util.zip.ZipEntry entry = e.nextElement();
                if (!entry.isDirectory() && entry.getName().toLowerCase().endsWith(".pak")) n++;
            }
            return n;
        } catch (Exception e) {
            return 0;
        } finally {
            if (zf != null) try { zf.close(); } catch (Exception ignored) { }
        }
    }

    /**
     * 装一个 .xip 整合包：它就是个 zip，里面装着一堆 .pak（旧版也是这么处理的）。
     *
     * 解到缓存目录 → 按包里的顺序一个个走 {@link #installPak}（校验尾部、保留原名、
     * 追加到 pak-order.txt）→ 删掉解压出来的临时文件。
     */
    private String installXip(File src, String displayName) {
        JSONObject out = new JSONObject();
        File tempDir = new File(ctx.getCacheDir(), "xip_" + System.currentTimeMillis());
        ZipFile zf = null;
        try {
            zf = new ZipFile(src);
            List<String> entries = new ArrayList<>();
            for (java.util.Enumeration<? extends java.util.zip.ZipEntry> e = zf.entries();
                 e.hasMoreElements(); ) {
                java.util.zip.ZipEntry entry = e.nextElement();
                if (entry.isDirectory()) continue;
                if (!entry.getName().toLowerCase().endsWith(".pak")) continue;
                entries.add(entry.getName());
            }
            if (entries.isEmpty()) throw new IOException("整合包里没有 .pak 文件");
            if (!tempDir.exists() && !tempDir.mkdirs() && !tempDir.exists()) {
                throw new IOException("无法创建解压目录");
            }

            JSONArray installed = new JSONArray();
            JSONArray failed = new JSONArray();
            for (String entryName : entries) {
                File extracted = new File(tempDir, safeFileName(entryName, "pak", ".pak"));
                copyZipEntry(zf, entryName, extracted);
                JSONObject one = new JSONObject(installPak(extracted, extracted.getName()));
                if (one.optBoolean("ok")) {
                    installed.put(one.optString("name", extracted.getName()));
                } else {
                    failed.put(extracted.getName() + "：" + one.optString("error", "安装失败"));
                }
                if (!extracted.delete()) Log.w(TAG, "整合包临时文件删不掉: " + extracted);
            }

            out.put("ok", installed.length() > 0);
            out.put("kind", "xip");
            out.put("count", installed.length());
            out.put("names", installed);
            out.put("name", displayName == null ? "整合包" : displayName);
            out.put("id", installed.length() > 0 ? installed.optString(0) : "");
            if (installed.length() > 0) out.put("file", installed.optString(0));
            if (failed.length() > 0) out.put("failed", failed);
            if (installed.length() == 0) {
                out.put("error", "整合包里的 pak 一个都没装上: " + failed.toString());
            }
        } catch (Exception e) {
            Log.e(TAG, "安装整合包失败", e);
            try {
                out.put("ok", false);
                out.put("error", e.getMessage() == null ? String.valueOf(e) : e.getMessage());
            } catch (Exception ignored) { }
        } finally {
            if (zf != null) try { zf.close(); } catch (Exception ignored) { }
            deleteRecursive(tempDir);
        }
        return out.toString();
    }

    /** 把 zip 里的一个条目解到目标文件 */
    private static void copyZipEntry(ZipFile zf, String entryName, File dst) throws IOException {
        java.util.zip.ZipEntry entry = zf.getEntry(entryName);
        if (entry == null) throw new IOException("整合包里找不到: " + entryName);
        InputStream in = zf.getInputStream(entry);
        FileOutputStream out = new FileOutputStream(dst);
        try {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
        } finally {
            try { in.close(); } catch (Exception ignored) { }
            try { out.close(); } catch (Exception ignored) { }
        }
    }

    /**
     * 装一个 pak：校验尾部特征 → 复制进 kmod/paks → 追加到 pak-order.txt。
     * 文件名保留用户原来的名字（R-2），只清理非法字符。
     *
     * 校验只是**尽量**把关：名字明说是 `.pak`（用户从 QQ / 文件管理器里选的就是它），
     * 就算尾部解析不过也照拷不误 —— 旧版就是直接拷的，拷坏了 kmod 会在日志里说，
     * 但什么都不做等于把人挡在门外（QQ 发来的 pak 因为校验不过装不上就是这个坑）。
     * 真正认不出来的（没有后缀、内容也不像）才由 {@link #classify} 挡在外面。
     */
    private String installPak(File src, String displayName) {
        JSONObject out = new JSONObject();
        try {
            PakIndex idx = PakIndex.read(src);
            String warn = null;
            if (!idx.ok()) {
                boolean declaredPak = looksLikePak(displayName) || looksLikePak(src.getName());
                if (!declaredPak) throw new IOException(idx.error);
                warn = "尾部校验没过（" + idx.error + "），先按 pak 装进去；游戏里挂不上就删掉它";
                Log.w(TAG, "pak 校验失败但名字是 .pak，照装: " + displayName + " / " + idx.error);
            }

            File dir = paksDir();
            if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
                throw new IOException("无法创建 " + dir.getAbsolutePath());
            }
            String name = safeFileName(displayName, "pak", ".pak");
            // 升级时保持原来的启用状态：之前是 .pak.disabled 就还写回 .disabled
            if (!name.toLowerCase().endsWith(".disabled") && !new File(dir, name).exists()
                    && new File(dir, name + ".disabled").exists()) {
                name = name + ".disabled";
            }
            File dst = new File(dir, name);
            copyFile(src, dst);

            List<String> order = readPakOrder();
            String orderName = name.toLowerCase().endsWith(".disabled")
                    ? name.substring(0, name.length() - ".disabled".length()) : name;
            if (!order.contains(orderName) && !order.contains(name)) {
                order.add(orderName);
                writePakOrder(order);
            }

            out.put("ok", true);
            out.put("kind", "pak");
            out.put("id", name);
            out.put("name", name);
            out.put("file", name);
            out.put("path", dst.getAbsolutePath());
            if (warn != null) out.put("warning", warn);
        } catch (Exception e) {
            Log.e(TAG, "安装 pak 失败", e);
            try {
                out.put("ok", false);
                out.put("error", e.getMessage() == null ? String.valueOf(e) : e.getMessage());
            } catch (Exception ignored) { }
        }
        return out.toString();
    }

    /**
     * 把用户给的文件名变成能落在共享存储里的文件名：
     * 只取最后一段、去掉路径分隔符 / 控制字符，`.` 开头的隐藏文件去掉前导点。
     * .zip 统一改成 .kmod（kmod 只认 .kmod），没有扩展名的补上。
     */
    static String safeFileName(String raw, String fallbackBase, String ext) {
        String name = raw == null ? "" : raw.trim();
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) name = name.substring(slash + 1);
        name = name.replaceAll("[\\x00-\\x1f]", "_")
                   .replaceAll("[/\\\\:*?\"<>|]", "_")
                   .replaceAll("^[.\\s]+", "")
                   .replaceAll("[.\\s]+$", "");
        if (name.isEmpty()) name = fallbackBase + ext;

        String lower = name.toLowerCase();
        if (lower.endsWith(".zip")) {
            name = name.substring(0, name.length() - 4) + ".kmod";
        } else if (!lower.endsWith(".kmod") && !lower.endsWith(".pak")
                && !lower.endsWith(".pak.disabled")) {
            name = name + ext;
        }
        return name;
    }

    /** 目标重名时换一个不冲突的名字：`名字 (2).kmod` */
    private File uniqueTarget(File target) {
        String name = target.getName();
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        for (int i = 2; i < 1000; i++) {
            File f = new File(target.getParentFile(), base + " (" + i + ")" + ext);
            if (!f.exists()) return f;
        }
        return new File(target.getParentFile(), base + "-" + System.currentTimeMillis() + ext);
    }

    /** 读一个 .kmod 包里的 mod.json id；读不到返回 null */
    private static String readPackageId(File f) {
        if (f == null || !f.isFile()) return null;
        ZipFile zf = null;
        try {
            zf = new ZipFile(f);
            String prefix = findManifestPrefix(zf);
            if (prefix == null) return null;
            JSONObject manifest = new JSONObject(readZipEntryText(zf, prefix + "mod.json"));
            String id = manifest.optString("id", "").trim();
            return id.isEmpty() ? null : id;
        } catch (Exception e) {
            return null;
        } finally {
            if (zf != null) try { zf.close(); } catch (Exception ignored) { }
        }
    }

    /** 按 manifest id 在 mods/ 里找包（文件名可能是任意名字） */
    private File findModPackage(String id) {
        File dir = modsDir();
        File[] kids = dir.listFiles();
        if (kids == null) return null;
        File nameMatch = null;
        for (File f : kids) {
            if (!f.isFile()) continue;
            String lower = f.getName().toLowerCase();
            if (!lower.endsWith(".kmod") && !lower.endsWith(".zip")) continue;
            if (id.equals(readPackageId(f))) return f;
            // 没有 mod.json id 的老包只好按文件名认
            int dot = f.getName().lastIndexOf('.');
            String base = dot > 0 ? f.getName().substring(0, dot) : f.getName();
            if (id.equals(base)) nameMatch = f;
        }
        return nameMatch;
    }

    private static void copyFile(File src, File dst) throws IOException {        InputStream in = new FileInputStream(src);
        FileOutputStream out = new FileOutputStream(dst);
        try {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
        } finally {
            try { in.close(); } catch (Exception ignored) { }
            try { out.close(); } catch (Exception ignored) { }
        }
    }

    String delete(String id, boolean withData) {
        JSONObject out = new JSONObject();
        try {
            File dir = modsDir();
            boolean removed = false;
            File folder = new File(dir, id);
            if (folder.exists()) removed = deleteRecursive(folder);

            // 文件名不等于 id：把 manifest id 对得上的包全删掉（同 id 只该有一个）
            File[] kids = dir.listFiles();
            if (kids != null) {
                for (File f : kids) {
                    if (!f.isFile()) continue;
                    String lower = f.getName().toLowerCase();
                    if (!lower.endsWith(".kmod") && !lower.endsWith(".zip")) continue;
                    String pkgId = readPackageId(f);
                    int dot = f.getName().lastIndexOf('.');
                    String base = dot > 0 ? f.getName().substring(0, dot) : f.getName();
                    if (id.equals(pkgId) || (pkgId == null && id.equals(base))) {
                        removed = deleteRecursive(f) || removed;
                    }
                }
            }

            // 从启用列表里去掉
            JSONObject state = readState();
            List<String> ids = enabledIds(state);
            if (ids.remove(id)) {
                JSONArray arr = new JSONArray();
                for (String s : ids) arr.put(s);
                state.put("enabled", arr);
                writeText(stateFile(), state.toString(2));
            }
            if (withData) deleteRecursive(dataOf(id));

            out.put("ok", removed);
            out.put("id", id);
            if (!removed) out.put("error", "没找到这个模组的文件");
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(e));
            } catch (Exception ignored) { }
        }
        return out.toString();
    }

    // ==================== 模组设置 ====================

    String settingsJson(String id) {
        JSONObject out = new JSONObject();
        try {
            Mod m = findMod(id);
            if (m == null) throw new IOException("找不到模组: " + id);
            JSONObject values = readJsonObject(settingsOf(id));
            out.put("ok", true);
            out.put("id", id);
            out.put("name", m.name);
            out.put("schema", m.settingsSchema);
            out.put("values", values == null ? new JSONObject() : values);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(e));
            } catch (Exception ignored) { }
        }
        return out.toString();
    }

    String saveSettings(String id, String valuesJson) {
        JSONObject out = new JSONObject();
        try {
            JSONObject values = new JSONObject(valuesJson);
            JSONObject existing = readJsonObject(settingsOf(id));
            if (existing == null) existing = new JSONObject();
            java.util.Iterator<String> it = values.keys();
            while (it.hasNext()) {
                String k = it.next();
                existing.put(k, values.get(k));
            }
            File f = settingsOf(id);
            boolean ok = writeText(f, existing.toString(2));
            out.put("ok", ok);
            out.put("id", id);
            if (!ok) out.put("error", "写入失败: " + f.getAbsolutePath());
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(e));
            } catch (Exception ignored) { }
        }
        return out.toString();
    }

    private Mod findMod(String id) {
        File dir = modsDir();
        File folder = new File(dir, id);
        if (folder.isDirectory()) return readFromFolder(folder);
        // 文件名可能是用户原来的名字，按 mod.json id 找（R-2）
        File pkg = findModPackage(id);
        if (pkg != null) return readFromPackage(pkg);
        return null;
    }

    // ==================== 加载器状态 / 崩溃信息 ====================

    /** 读 boot/state.txt：crashes= / safe= / phase= */
    JSONObject bootState() {
        JSONObject o = new JSONObject();
        String text = readText(new File(bootDir(), "state.txt"));
        try {
            o.put("crashes", 0);
            o.put("safe", false);
            o.put("phase", "");
            if (text != null) {
                for (String line : text.split("\n")) {
                    int eq = line.indexOf('=');
                    if (eq <= 0) continue;
                    String k = line.substring(0, eq).trim();
                    String v = line.substring(eq + 1).trim();
                    if ("crashes".equals(k)) o.put("crashes", parseIntSafe(v));
                    else if ("safe".equals(k)) o.put("safe", "1".equals(v) || "true".equalsIgnoreCase(v));
                    else if ("phase".equals(k)) o.put("phase", v);
                }
            }
        } catch (Exception ignored) { }
        return o;
    }

    private static int parseIntSafe(String s) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return 0; }
    }

    /** 读 crash.mark：首行 kmod-crash，第二行是活动标记 */
    String lastCrashActivity() {
        String text = readText(new File(bootDir(), "crash.mark"));
        if (text == null) return null;
        text = text.replace("\r\n", "\n");
        if (!text.startsWith("kmod-crash")) return null;
        int nl = text.indexOf('\n');
        if (nl < 0) return "";
        String act = text.substring(nl + 1).trim();
        return act;
    }

    List<String> quarantineList(String kind) {
        List<String> list = new ArrayList<>();
        String text = readText(new File(bootDir(), "quarantine.txt"));
        if (text == null) return list;
        for (String line : text.replace("\r\n", "\n").split("\n")) {
            String s = line.trim();
            if (s.isEmpty()) continue;
            int c = s.indexOf(':');
            if (c <= 0) continue;
            if (kind.equals(s.substring(0, c))) list.add(s.substring(c + 1));
        }
        return list;
    }

    String statusJson() {
        JSONObject out = new JSONObject();
        try {
            JSONObject boot = bootState();
            JSONArray q = new JSONArray();
            for (String s : quarantineList("mod")) q.put("mod:" + s);
            for (String s : quarantineList("pak")) q.put("pak:" + s);

            out.put("ok", true);
            out.put("kmodVersion", KMOD_VERSION);
            out.put("gameVersion", gameVersionFull());
            out.put("root", kmodRoot().getAbsolutePath());
            out.put("installed", logFile().exists() || kmodRoot().exists());
            out.put("safe", boot.optBoolean("safe"));
            out.put("crashes", boot.optInt("crashes"));
            out.put("phase", boot.optString("phase"));
            out.put("quarantine", q);
            out.put("lastCrash", lastCrashActivity() == null ? "" : lastCrashActivity());
            out.put("modsDir", modsDir().getAbsolutePath());
            out.put("logSize", logFile().exists() ? logFile().length() : 0);
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(e));
            } catch (Exception ignored) { }
        }
        return out.toString();
    }

    // ==================== 日志 ====================

    /** 读 kmod.log 的尾部若干行；文件大时只读最后 256 KB */
    String logText(int maxLines) {
        File f = logFile();
        if (!f.exists() || f.length() == 0) return "";
        RandomAccessFile raf = null;
        try {
            long limit = 256 * 1024;
            long start = Math.max(0, f.length() - limit);
            raf = new RandomAccessFile(f, "r");
            raf.seek(start);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = raf.read(buf)) > 0) out.write(buf, 0, n);
            String text = out.toString("UTF-8");
            if (start > 0) {
                int nl = text.indexOf('\n');
                if (nl >= 0) text = text.substring(nl + 1);
            }
            return tailLines(text, maxLines);
        } catch (Exception e) {
            Log.w(TAG, "读日志失败", e);
            return "";
        } finally {
            if (raf != null) try { raf.close(); } catch (Exception ignored) { }
        }
    }

    /** RARDS 自身崩溃记录（logs/app-crash.log）的尾部；导出日志时附上，别让栈丢掉 */
    String appCrashText() {
        String text = readText(new File(logsDir(), "app-crash.log"));
        if (text == null) return "";
        text = text.replace("\r\n", "\n").trim();
        if (text.isEmpty()) return "";
        return tailLines(text, 200);
    }

    static String tailLines(String text, int maxLines) {
        if (maxLines <= 0) return text;
        String[] lines = text.split("\n", -1);
        if (lines.length <= maxLines) return text;
        StringBuilder sb = new StringBuilder();
        for (int i = lines.length - maxLines; i < lines.length; i++) {
            sb.append(lines[i]);
            if (i != lines.length - 1) sb.append('\n');
        }
        return sb.toString();
    }

    // ==================== 崩溃报告 ====================

    /**
     * 把 boot 里的几个文件 + 日志尾部拼成一张"上次运行怎么了"的卡片。
     * 规则直接照搬 kmod 自己的判断（kmod_boot.cpp）：
     *   crash.mark 里有 mod/pak → 那次崩溃算在它头上
     *   crash.mark 空且 phase=starting → 没跑到稳定状态就没了（被杀 / 早期崩溃）
     */
    String crashJson() {
        JSONObject out = new JSONObject();
        try {
            JSONObject boot = bootState();
            String act = lastCrashActivity();

            String kind = "";
            String culprit = "";
            if (act != null && act.length() > 0) {
                int c = act.indexOf(':');
                kind = c > 0 ? act.substring(0, c) : "";
                String rest = c > 0 ? act.substring(c + 1) : act;
                int c2 = rest.indexOf(':');
                culprit = c2 > 0 ? rest.substring(0, c2) : rest;
            }

            String cause;
            String advice;
            String severity;

            if ("mod".equals(kind)) {
                cause = "崩溃发生在运行模组「" + culprit + "」时";
                advice = "加载器已经把它隔离了。可以先关掉它再启动确认，然后决定是删掉还是等作者更新。";
                severity = "mod";
            } else if ("pak".equals(kind)) {
                cause = "崩溃发生在挂载 pak「" + culprit + "」时";
                advice = "这个 pak 已被隔离。它可能改坏了游戏资源，先停用它再试。";
                severity = "pak";
            } else if (act != null && act.length() > 0) {
                cause = "崩溃了，但加载器没记录到具体是哪个模组";
                advice = "试试进安全模式（不加载任何模组）确认是不是模组引起的。";
                severity = "unknown";
            } else if (boot.optInt("crashes") > 0) {
                cause = "上次启动没有跑到稳定状态就退出了（进程被杀，或者崩在加载器启动之前）";
                advice = "连续发生的话加载器会自动进安全模式。可以把日志导出来看看。";
                severity = "startup";
            } else {
                cause = "";
                severity = "none";
                advice = "";
            }

            out.put("ok", true);
            out.put("severity", severity);
            out.put("cause", cause);
            out.put("advice", advice);
            out.put("activity", act == null ? "" : act);
            out.put("crashes", boot.optInt("crashes"));
            out.put("safe", boot.optBoolean("safe"));
            out.put("phase", boot.optString("phase"));
            JSONArray q = new JSONArray();
            for (String s : quarantineList("mod")) q.put("mod:" + s);
            for (String s : quarantineList("pak")) q.put("pak:" + s);
            out.put("quarantine", q);
            out.put("log", logText(80));
        } catch (Exception e) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(e));
            } catch (Exception ignored) { }
        }
        return out.toString();
    }

    /**
     * 用户在错误弹窗上点了叉：这条记录不再提示。
     *
     * 做三件事：
     *   1. crash.mark 里写了具体模组的话，先把它记进 quarantine.txt —— 删记录不等于放过它
     *   2. 删掉 crash.mark
     *   3. state.txt 归零（crashes=0、phase=stable），否则下次启动 kmod 会当成"上次没跑完"再报一次
     */
    String ackCrash() {
        JSONObject out = new JSONObject();
        try {
            File mark = new File(bootDir(), "crash.mark");
            String text = readText(mark);
            if (text != null && text.startsWith("kmod-crash")) {
                int nl = text.indexOf('\n');
                String act = nl < 0 ? "" : text.substring(nl + 1).trim();
                if (act.startsWith("mod:") || act.startsWith("pak:")) {
                    int c = act.indexOf(':', 4);
                    String key = (c < 0 ? act : act.substring(0, c)).trim();
                    File qf = new File(bootDir(), "quarantine.txt");
                    String q = readText(qf);
                    if (key.length() > 0 && (q == null || q.indexOf(key) < 0)) {
                        StringBuilder sb = new StringBuilder(q == null ? "" : q);
                        if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
                        sb.append(key).append('\n');
                        writeText(qf, sb.toString());
                    }
                }
            }

            boolean removed = !mark.exists() || mark.delete();

            JSONObject boot = bootState();
            writeText(new File(bootDir(), "state.txt"),
                    "crashes=0\nsafe=" + (boot.optBoolean("safe") ? "1" : "0") + "\nphase=stable\n");

            out.put("ok", removed);
            if (!removed) out.put("error", "crash.mark 删不掉");
        } catch (Exception e) {
            try { out.put("ok", false); out.put("error", String.valueOf(e)); } catch (Exception ignored) { }
        }
        return out.toString();
    }

    /** 退出安全模式 / 解除隔离，直接改 boot 目录里的文件（下次启动生效） */
    String clearSafeMode() {
        JSONObject out = new JSONObject();
        try {
            File state = new File(bootDir(), "state.txt");
            JSONObject boot = bootState();
            String text = "crashes=0\nsafe=0\nphase=" + boot.optString("phase", "stable") + "\n";
            boolean ok = writeText(state, text);
            out.put("ok", ok);
        } catch (Exception e) {
            try { out.put("ok", false); out.put("error", String.valueOf(e)); } catch (Exception ignored) { }
        }
        return out.toString();
    }

    String unquarantine(String kind, String name) {
        JSONObject out = new JSONObject();
        try {
            File f = new File(bootDir(), "quarantine.txt");
            String text = readText(f);
            StringBuilder sb = new StringBuilder();
            String target = kind + ":" + name;
            if (text != null) {
                for (String line : text.replace("\r\n", "\n").split("\n")) {
                    String s = line.trim();
                    if (s.isEmpty() || s.equals(target)) continue;
                    sb.append(s).append('\n');
                }
            }
            writeText(f, sb.toString());
            out.put("ok", true);
        } catch (Exception e) {
            try { out.put("ok", false); out.put("error", String.valueOf(e)); } catch (Exception ignored) { }
        }
        return out.toString();
    }

    // ==================== 便于外部读的元信息 ====================

    String infoJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("root", kmodRoot().getAbsolutePath());
            o.put("mediaRoot", mediaRoot().getAbsolutePath());
            o.put("modsDir", modsDir().getAbsolutePath());
            o.put("paksDir", paksDir().getAbsolutePath());
            o.put("exists", kmodRoot().exists());
            o.put("version", appVersionName());
            o.put("rardsVersion", RARDS_VERSION);
            o.put("kmodVersion", KMOD_VERSION);
            o.put("gameVersion", gameVersionFull());
            o.put("gameShort", gameVersionShort());
            o.put("package", ctx.getPackageName());
        } catch (Exception ignored) { }
        return o.toString();
    }

    /** RARDS 自己的版本号（APK 的 versionName） */
    String appVersionName() {
        try {
            PackageInfo info = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return info.versionName == null ? "" : info.versionName;
        } catch (Exception e) {
            return "";
        }
    }
}
