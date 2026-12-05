package com.xuewu.xards;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 只读 UE pak 的「尾部信息 + 索引」，不碰资源数据。
 *
 * 能拿到的东西：
 *   - pak 版本（UE 5.6 一般是 11）
 *   - 索引偏移 / 大小 / SHA1（可以校验完整性）
 *   - 是否加密索引
 *   - 包里的资源路径列表（冲突检测用）
 *
 * 读的量级：footer 最后 4 KB + 索引区（通常是 pak 的千分之几），
 * 2 GB 的包也就几十毫秒，不会像全文件扫描那样慢。
 *
 * 深校验（{@link #verify}）才会把每个文件的数据也读一遍算 SHA-1，
 * 那是「用户主动点一下」的操作，不参与列表扫描。
 */
final class PakIndex {

    private static final String TAG = "RARDS.Pak";
    private static final int MAGIC = 0x5A6F12E1;
    private static final int MAX_TAIL = 4096;
    /** 索引区最大读入内存的量；超了就不展开路径，只做 footer 校验 */
    private static final long MAX_REGION = 16L * 1024 * 1024;
    /** 路径样本只留前几条给 UI 看，全量在 allPaths 里 */
    private static final int MAX_SAMPLE_PATHS = 8;
    /** 完整路径最多留这么多条：冲突下钻要具体路径，但不能无上限吃内存 */
    private static final int MAX_PATHS = 20000;
    /** 加密标志在 footer 里的偏移：magic(4) + version(4) + offset(8) + size(8) + hash(20) */
    private static final int FOOTER_ENCRYPTED_AT = 44;
    /** 一条 FPakEntry 最短就这么长：offset(8) + size(8) + usize(8) + method(4) + hash(20) + flags(1) */
    private static final int ENTRY_MIN = 49;
    /** 二级索引（文件索引）最大读入内存的量 */
    private static final long MAX_SECONDARY = 128L * 1024 * 1024;
    /** 逐文件校验：单个文件超过这么大就跳过（1 GB 的包整个扫一遍要几分钟） */
    private static final long MAX_VERIFY_FILE = 512L * 1024 * 1024;
    /** 逐文件校验最多算这么多个文件 */
    private static final int MAX_VERIFY_FILES = 5000;
    /** 错配样本最多留这么多条给 UI */
    private static final int MAX_MISMATCH = 10;
    /** 两种排布分不清时，用第一条记录试哈希；太大就不试了 */
    private static final long MAX_PROBE_SIZE = 64L * 1024 * 1024;

    int version;
    boolean encrypted;
    boolean indexHashOk;
    long indexSize;
    long indexOffset;
    long fileSize;
    int fileCount;
    String error;

    /** 资源路径样本（前几条，给 UI 看） */
    final List<String> paths = new ArrayList<>();
    /** 全部资源路径（按目录表顺序，冲突下钻用）；超过 MAX_PATHS 就截断 */
    final List<String> allPaths = new ArrayList<>();
    boolean pathsTruncated;
    final Set<Integer> pathHashes = new HashSet<>();

    // ---- 深校验（只有 verify() 会填） ----

    /** 逐文件哈希是否全部对得上；fileHashChecked=false 时别看这个值 */
    boolean fileHashOk;
    /** 真的逐文件算过哈希（格式没认出来 / 索引加密 / 没开深度校验 都是 false） */
    boolean fileHashChecked;
    /** 实际算过哈希的文件数 */
    int fileHashCount;
    int fileHashMismatchCount;
    /** 对不上的文件（最多 MAX_MISMATCH 条） */
    final List<String> fileHashMismatch = new ArrayList<>();
    /** 给人看的一句话结论 */
    String verifyNote;

    boolean ok() {
        return error == null;
    }

    /** 解析失败但可以只给个原因 */
    static PakIndex failed(File file, String reason) {
        PakIndex p = new PakIndex();
        p.fileSize = file == null ? 0 : file.length();
        p.error = reason;
        return p;
    }

    static PakIndex read(File file) {
        if (file == null || !file.isFile()) {
            return failed(file, "文件不存在");
        }
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(file, "r");
            long size = raf.length();
            if (size < 64) return failed(file, "文件太小，不是 pak");

            PakIndex p = new PakIndex();
            p.fileSize = size;

            // ---- footer ----
            int tailLen = (int) Math.min(MAX_TAIL, size);
            byte[] tail = new byte[tailLen];
            raf.seek(size - tailLen);
            raf.readFully(tail);

            int magicAt = -1;
            for (int i = tailLen - 4; i >= 0; i--) {
                if ((tail[i] & 0xFF) == (MAGIC & 0xFF)
                        && (tail[i + 1] & 0xFF) == ((MAGIC >> 8) & 0xFF)
                        && (tail[i + 2] & 0xFF) == ((MAGIC >> 16) & 0xFF)
                        && (tail[i + 3] & 0xFF) == ((MAGIC >> 24) & 0xFF)) {
                    magicAt = i;
                    break;
                }
            }
            if (magicAt < 0) return failed(file, "找不到 pak 尾部特征（可能不是 pak，或文件损坏）");

            long footerPos = size - tailLen + magicAt;
            // footer 至少要装得下 magic + 版本 + 偏移 + 大小 + 哈希，不够就是被截断了
            if (magicAt + 44 > tailLen) {
                return failed(file, "pak 尾部不完整（footer 被截断？）");
            }
            int version = readInt(tail, magicAt + 4);
            long indexOffset = readLong(tail, magicAt + 8);
            long indexSize = readLong(tail, magicAt + 16);

            byte[] hash = new byte[20];
            System.arraycopy(tail, magicAt + 24, hash, 0, 20);

            p.version = version;
            p.indexSize = indexSize;
            p.indexOffset = indexOffset;
            // 加密标志：UE 原生把 bEncryptedIndex 写在 hash 后面（magic+44，版本 ≥ 4 才有）。
            // footer 明说是 1 就信它；「magic 前一字节」那个旧线索不可靠（那是 footer 前面
            // 最后一个数据字节），只当提示，最后用目录表能不能解出来反证。
            boolean footerEnc = version >= 4 && magicAt + FOOTER_ENCRYPTED_AT + 1 <= tailLen
                    && tail[magicAt + FOOTER_ENCRYPTED_AT] == 1;
            boolean preMagicEnc = magicAt >= 1 && tail[magicAt - 1] != 0;
            p.encrypted = footerEnc;

            if (version < 1 || version > 12) {
                return failed(file, "pak 版本号异常: " + version);
            }
            // 用减法比较大小，别写 indexOffset + indexSize：两个 int64 一加就溢出了
            if (indexOffset < 0 || indexSize < 0 || indexOffset > footerPos
                    || indexSize > footerPos - indexOffset) {
                return failed(file, "索引区间越界（pak 被截断？）");
            }

            // ---- 索引区（含目录表，可能比 indexSize 长一点） ----
            long regionStart = indexOffset;
            long regionLen = footerPos - regionStart;
            if (regionLen <= 0) {
                p.error = "索引区长度异常: " + regionLen;
                return p;
            }
            if (regionLen > MAX_REGION) {
                // 异常/超大索引：不整块读进来，只对声明的索引段做流式 SHA1
                p.error = "索引过大（" + (regionLen / 1048576) + " MB），只校验完整性，没展开文件列表";
                if (indexSize > 0 && indexSize <= MAX_REGION) {
                    byte[] idx = new byte[(int) indexSize];
                    raf.seek(indexOffset);
                    raf.readFully(idx);
                    MessageDigest md = MessageDigest.getInstance("SHA-1");
                    md.update(idx, 0, idx.length);
                    p.indexHashOk = Arrays.equals(md.digest(), hash);
                }
                return p;
            }
            byte[] region = new byte[(int) regionLen];
            raf.seek(regionStart);
            raf.readFully(region);

            // 索引本身的 SHA1（只算声明的 indexSize 那段）
            if (indexSize > 0 && indexSize <= regionLen) {
                MessageDigest md = MessageDigest.getInstance("SHA-1");
                md.update(region, 0, (int) indexSize);
                p.indexHashOk = Arrays.equals(md.digest(), hash);
            }

            // 目录表：footer 明说索引加密的话，解出来只能是乱码，直接省掉这趟扫描
            if (footerEnc) return p;
            parseDirectoryIndex(p, region);
            // 「magic 前一字节」那个线索基本是随机的：解得出来就说明索引没加密
            p.encrypted = preMagicEnc && p.fileCount == 0;
            return p;
        } catch (Exception e) {
            Log.w(TAG, "解析 pak 失败: " + file, e);
            return failed(file, "解析失败: " + e.getMessage());
        } finally {
            if (raf != null) try { raf.close(); } catch (Exception ignored) { }
        }
    }

    /**
     * 目录表：一串 [目录字符串][文件数][文件名 + 4 字节 entry 索引] 的记录。
     * 用宽松扫描定位起点——前面还有文件索引，长度不固定。
     */
    private static void parseDirectoryIndex(PakIndex p, byte[] region) {
        int pos = 0;
        int end = region.length;
        while (pos + 8 < end) {
            String dir = readString(region, pos);
            if (dir == null || !dir.endsWith("/")) {
                pos++;
                continue;
            }
            int countAt = pos + fstringSize(dir);
            if (countAt + 4 > end) break;
            int count = readInt(region, countAt);
            if (count < 0 || count > 200000) {
                pos++;
                continue;
            }

            int cursor = countAt + 4;
            List<String> names = new ArrayList<>(Math.min(count, 64));
            boolean ok = true;
            for (int i = 0; i < count; i++) {
                String name = readString(region, cursor);
                if (name == null) {
                    ok = false;
                    break;
                }
                names.add(name);
                cursor += fstringSize(name) + 4;   // 名字后面紧跟 4 字节 entry 索引
            }
            if (!ok) {
                pos++;
                continue;
            }

            for (String name : names) {
                String full = dir + name;
                if (p.paths.size() < MAX_SAMPLE_PATHS) {
                    p.paths.add(full);
                }
                // 全量路径给冲突下钻；超上限只截断列表，哈希照样记
                if (p.allPaths.size() < MAX_PATHS) {
                    p.allPaths.add(full);
                } else {
                    p.pathsTruncated = true;
                }
                p.pathHashes.add(full.hashCode());
            }
            p.fileCount += names.size();
            pos = cursor;
        }
    }

    // ==================== 深校验 ====================

    /**
     * 深校验：把 footer + 索引区重读一遍算 SHA-1，deep=true 时再把每个文件的数据重读一遍算 SHA-1。
     *
     * 只做能确认的事：文件索引（二级索引）的排布对不上，就老实说「没认出来」，只给索引哈希，
     * 绝不拿猜的偏移去报「文件损坏」。
     */
    static PakIndex verify(File file, boolean deep) {
        PakIndex p = read(file);
        try {
            if (p.indexOffset <= 0) {
                // footer 都没读到（不是 pak / 被截断），没法再往下走
                p.verifyNote = "包读不了（" + (p.error == null ? "没有索引信息" : p.error) + "），只校验到索引";
                return p;
            }
            if (!deep) {
                p.verifyNote = "只校验了索引哈希（没开深度校验）";
                return p;
            }
            if (p.encrypted) {
                p.verifyNote = "索引加密，只能校验索引哈希";
                return p;
            }
            RandomAccessFile raf = null;
            try {
                raf = new RandomAccessFile(file, "r");
                verifyFileHashes(p, raf);
            } finally {
                if (raf != null) try { raf.close(); } catch (Exception ignored) { }
            }
            if (p.error != null && p.verifyNote == null) {
                p.verifyNote = p.error;
            }
        } catch (Exception e) {
            Log.w(TAG, "深度校验失败: " + file, e);
            p.fileHashChecked = false;
            p.fileHashOk = false;
            p.verifyNote = "深度校验失败: " + e.getMessage();
        }
        return p;
    }

    /** 一条文件索引记录：数据在文件里的位置 + 大小 + 声明的 SHA-1 */
    private static final class PakFileEntry {
        long offset;
        long size;
        byte[] hash;
    }

    /**
     * 逐文件算哈希。二级索引（文件索引）就躺在主索引前面：
     * {@code [二级索引][int64 它的大小][主索引 @ indexOffset]}，
     * 记录顺序和目录表里的文件一致。
     */
    private static void verifyFileHashes(PakIndex p, RandomAccessFile raf) throws Exception {
        long indexOffset = p.indexOffset;
        if (indexOffset <= ENTRY_MIN + 8) {
            notRecognized(p);
            return;
        }
        long secSize = readLongAt(raf, indexOffset - 8);
        long secStart = indexOffset - 8 - secSize;
        if (secSize <= 0 || secStart < 0 || secSize > MAX_SECONDARY) {
            notRecognized(p);
            return;
        }
        byte[] sec = new byte[(int) secSize];
        raf.seek(secStart);
        raf.readFully(sec);

        // 两种排布都试一下：先把结构对上（条数 / 顺序 / 范围），全对不上就放弃
        List<PakFileEntry> entries = parseEntries(sec, 0);
        boolean firstOk = plausible(entries, p, secStart);
        List<PakFileEntry> alt = parseEntries(sec, 1);
        boolean altOk = plausible(alt, p, secStart);
        if (!firstOk && !altOk) {
            notRecognized(p);
            return;
        }
        if (!firstOk) {
            entries = alt;
        } else if (altOk && probeLayout(raf, entries, alt) == 1) {
            // 文件全都没压缩时两种排布长度一样、结构都说得通，只能拿第一个文件的哈希认
            entries = alt;
        }

        // ---- 逐个文件重算 SHA-1（同一个文件只读一遍） ----
        byte[] buf = new byte[64 * 1024];
        int checked = 0;
        int skipped = 0;
        int mismatches = 0;
        boolean hitLimit = false;
        for (int i = 0; i < entries.size(); i++) {
            if (checked >= MAX_VERIFY_FILES) {
                hitLimit = true;
                break;
            }
            PakFileEntry e = entries.get(i);
            if (e.size > MAX_VERIFY_FILE) {
                skipped++;
                continue;
            }
            byte[] got = sha1Range(raf, e.offset, e.size, buf);
            checked++;
            if (!Arrays.equals(got, e.hash)) {
                mismatches++;
                if (p.fileHashMismatch.size() < MAX_MISMATCH) {
                    p.fileHashMismatch.add(nameOf(p, i));
                }
            }
        }

        p.fileHashChecked = true;
        p.fileHashCount = checked;
        p.fileHashMismatchCount = mismatches;
        p.fileHashOk = mismatches == 0;

        StringBuilder sb = new StringBuilder();
        if (p.fileHashOk) {
            sb.append("逐文件哈希全部对上（").append(checked).append(" 个）");
        } else {
            sb.append("有 ").append(mismatches).append(" 个文件的哈希对不上（文件被改过或损坏）");
        }
        if (skipped > 0) sb.append("；跳过了 ").append(skipped).append(" 个超过 512 MB 的文件");
        if (hitLimit) sb.append("；只校验了前 ").append(MAX_VERIFY_FILES).append(" 个文件");
        if (p.indexHashOk) {
            sb.append("；索引哈希正确");
        } else {
            sb.append("；但索引哈希对不上");
        }
        p.verifyNote = sb.toString();
    }

    /** 文件索引没认出来：不猜，退回只校验索引哈希 */
    private static void notRecognized(PakIndex p) {
        p.fileHashChecked = false;
        p.fileHashOk = false;
        p.verifyNote = "这个包的文件索引格式没认出来，只校验了索引哈希"
                + (p.indexHashOk ? "" : "（而且索引哈希对不上）");
    }

    /**
     * 解析一段文件索引。两种排布只差哈希和压缩方法谁在前：
     *   layout 0（本文件头注释里写的，也是工具链常见的）：offset / size / usize / method(u32) / hash(20) / flags(u8)
     *   layout 1（UE 原生 FPakEntry）：offset / size / usize / hash(20) / method(i32) / flags(u8)
     * 压缩过的记录（method != 0）后面还跟着 block 表。有一条对不上就整段返回 null。
     */
    private static List<PakFileEntry> parseEntries(byte[] sec, int layout) {
        List<PakFileEntry> out = new ArrayList<>();
        int pos = 0;
        int end = sec.length;
        while (pos < end) {
            if (end - pos < ENTRY_MIN) return null;
            PakFileEntry e = new PakFileEntry();
            e.offset = readLong(sec, pos);
            e.size = readLong(sec, pos + 8);
            long usize = readLong(sec, pos + 16);
            int method;
            int hashAt;
            if (layout == 0) {
                method = readInt(sec, pos + 24);
                hashAt = pos + 28;
            } else {
                hashAt = pos + 24;
                method = readInt(sec, pos + 44);
            }
            if (e.offset < 0 || e.size < 0 || usize < 0) return null;
            if (method < 0 || method > 32) return null;
            e.hash = new byte[20];
            System.arraycopy(sec, hashAt, e.hash, 0, 20);

            int cursor = pos + ENTRY_MIN;
            if (method != 0) {
                if (end - cursor < 4) return null;
                int blocks = readInt(sec, cursor);
                cursor += 4;
                if (blocks < 0 || blocks > 1000000) return null;
                if ((long) blocks * 16 > end - cursor) return null;
                long lastEnd = 0;
                for (int i = 0; i < blocks; i++) {
                    long bs = readLong(sec, cursor);
                    long be = readLong(sec, cursor + 8);
                    if (bs < 0 || be < bs || bs < lastEnd) return null;
                    lastEnd = be;
                    cursor += 16;
                }
            }
            out.add(e);
            pos = cursor;
        }
        if (out.isEmpty() || pos != end) return null;
        return out;
    }

    /** 结构自洽：条数跟目录表对得上、偏移递增、数据都在二级索引之前 */
    private static boolean plausible(List<PakFileEntry> entries, PakIndex p, long dataLimit) {
        if (entries == null || entries.isEmpty()) return false;
        if (p.fileCount > 0 && entries.size() != p.fileCount) return false;
        long last = -1;
        for (PakFileEntry e : entries) {
            if (e.offset < last) return false;
            if (e.size > dataLimit) return false;
            if (e.offset > dataLimit - e.size) return false;
            last = e.offset;
        }
        return true;
    }

    /** 两种排布都说得通时，拿第一条记录声明的哈希认一下是哪种；返回 1 表示该用 alt */
    private static int probeLayout(RandomAccessFile raf, List<PakFileEntry> a, List<PakFileEntry> b) {
        try {
            if (a == null || a.isEmpty() || b == null || b.isEmpty()) return 0;
            PakFileEntry fa = a.get(0);
            PakFileEntry fb = b.get(0);
            if (fa.size > MAX_PROBE_SIZE || fb.size > MAX_PROBE_SIZE) return 0;
            byte[] buf = new byte[64 * 1024];
            if (fa.offset == fb.offset && fa.size == fb.size) {
                byte[] h = sha1Range(raf, fa.offset, fa.size, buf);
                if (Arrays.equals(h, fa.hash)) return 0;
                if (Arrays.equals(h, fb.hash)) return 1;
                return 0;
            }
            if (Arrays.equals(sha1Range(raf, fa.offset, fa.size, buf), fa.hash)) return 0;
            if (Arrays.equals(sha1Range(raf, fb.offset, fb.size, buf), fb.hash)) return 1;
            return 0;
        } catch (Exception e) {
            return 0;
        }
    }

    /** 算一段文件区间的 SHA-1（流式，不整块读） */
    private static byte[] sha1Range(RandomAccessFile raf, long offset, long size, byte[] buf) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        raf.seek(offset);
        long left = size;
        while (left > 0) {
            int want = (int) Math.min(buf.length, left);
            int n = raf.read(buf, 0, want);
            if (n <= 0) throw new IOException("读到文件末尾了（包被截断？）");
            md.update(buf, 0, n);
            left -= n;
        }
        return md.digest();
    }

    private static long readLongAt(RandomAccessFile raf, long pos) throws IOException {
        byte[] b = new byte[8];
        raf.seek(pos);
        raf.readFully(b);
        return readLong(b, 0);
    }

    /** 第 i 条记录对应的路径（目录表顺序一致）；对不上就退回序号 */
    private static String nameOf(PakIndex p, int i) {
        if (i >= 0 && i < p.allPaths.size()) return p.allPaths.get(i);
        return "#" + (i + 1);
    }

    // ==================== 基础读 ====================

    /** UE FString：int32 长度（含结尾 \0）+ ASCII 内容 */
    private static String readString(byte[] buf, int pos) {
        if (pos + 4 > buf.length) return null;
        int len = readInt(buf, pos);
        if (len <= 0 || pos + 4 + len > buf.length) return null;
        int start = pos + 4;
        if (buf[start + len - 1] != 0) return null;
        for (int i = 0; i < len - 1; i++) {
            int c = buf[start + i] & 0xFF;
            if (c < 32 || c > 126) return null;
        }
        try {
            return new String(buf, start, len - 1, "UTF-8");
        } catch (Exception e) {
            return null;
        }
    }

    /** UE FString 序列化后的字节数：int32 长度 + 内容 + 结尾 \0（只支持 ASCII，前面已校验） */
    private static int fstringSize(String s) {
        return 4 + s.length() + 1;
    }

    private static int readInt(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    private static long readLong(byte[] b, int off) {
        long v = 0;
        for (int i = 7; i >= 0; i--) {
            v = (v << 8) | (b[off + i] & 0xFFL);
        }
        return v;
    }

    JSONObject toJson() throws Exception {
        JSONObject o = new JSONObject();
        o.put("version", version);
        o.put("encrypted", encrypted);
        o.put("indexHashOk", indexHashOk);
        o.put("indexSize", indexSize);
        o.put("fileCount", fileCount);
        o.put("fileSize", fileSize);
        o.put("fileHashOk", fileHashOk);
        o.put("fileHashChecked", fileHashChecked);
        o.put("fileHashCount", fileHashCount);
        o.put("fileHashMismatchCount", fileHashMismatchCount);
        if (verifyNote != null) o.put("verifyNote", verifyNote);
        if (error != null) o.put("error", error);
        if (!paths.isEmpty()) {
            JSONArray sample = new JSONArray();
            for (int i = 0; i < Math.min(5, paths.size()); i++) sample.put(paths.get(i));
            o.put("sample", sample);
        }
        if (!fileHashMismatch.isEmpty()) {
            JSONArray bad = new JSONArray();
            for (String s : fileHashMismatch) bad.put(s);
            o.put("mismatch", bad);
        }
        return o;
    }
}
