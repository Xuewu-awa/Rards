package com.xuewu.xards;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * 只搬字节、不重新压缩的 zip 读写器（端内注入的地基）。
 *
 * <p>为什么不用 {@link java.util.zip.ZipInputStream}：官方包 1.2 GB，游戏自带的
 * 资源大多是 STORE / 已经压过的 deflate，重新压一遍既慢又会改变字节（pak 尾部
 * 偏移、签名都会失效）。这里只读中央目录 + 局部头，把压缩后的数据原样搬过去，
 * 1.2 GB 也就是磁盘速度。
 *
 * <p>写出的包按 zipalign -p 4 的规则对齐：
 * <ul>
 *   <li>STORE 的条目按 4 字节对齐；</li>
 *   <li>STORE 的 {@code .so} 按 4096 字节对齐（{@code extractNativeLibs=false}
 *       要求页面边界，否则安装时直接 {@code INSTALL_FAILED_INVALID_APK}）。</li>
 * </ul>
 * 对齐用「局部头扩展字段」补齐，和 zipalign 的做法一致（0xD935 这个 id
 * 是 zipalign 自己用的，安卓不解释它）。
 *
 * <p>限制：不支持 zip64（官方 1.2 GB 远没到 4 GB，真到了就在 4 GB 之前抛错）。
 */
final class ZipIo implements Closeable {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int LOCAL_HEADER_SIZE = 30;
    private static final int CENTRAL_HEADER_SIZE = 46;
    private static final int EOCD_SIZE = 22;
    private static final int EOCD_SEARCH = 66000;

    /** 中央目录里的一条记录（只保留搬运需要的东西）。 */
    static final class Entry {
        String name;
        int flags;
        int method;
        int time;
        int date;
        long crc;
        long csize;
        long usize;
        long localOffset;
        int internalAttr;
        int externalAttr;

        boolean isDirectory() {
            return name.endsWith("/");
        }

        /** 没压过（可以对齐、可以直接读） */
        boolean isStored() {
            return method == 0;
        }
    }

    final File file;
    final RandomAccessFile raf;
    final List<Entry> entries = new ArrayList<>();
    private final Map<String, Entry> byName = new HashMap<>();

    ZipIo(File file) throws IOException {
        this.file = file;
        this.raf = new RandomAccessFile(file, "r");
        parseCentralDirectory();
    }

    // ==================== 读 ====================

    private void parseCentralDirectory() throws IOException {
        long length = raf.length();
        if (length < EOCD_SIZE) {
            throw new IOException("不是 zip（文件太短）");
        }
        int tailLen = (int) Math.min(length, EOCD_SEARCH);
        byte[] tail = new byte[tailLen];
        raf.seek(length - tailLen);
        raf.readFully(tail);

        int eocd = -1;
        for (int i = tailLen - EOCD_SIZE; i >= 0; i--) {
            if (tail[i] == 0x50 && tail[i + 1] == 0x4b && tail[i + 2] == 5 && tail[i + 3] == 6) {
                eocd = i;
                break;
            }
        }
        if (eocd < 0) {
            throw new IOException("不是 zip（找不到中央目录结尾）");
        }

        ByteBuffer e = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN);
        int count = e.getShort(eocd + 10) & 0xFFFF;
        long cdSize = e.getInt(eocd + 12) & 0xFFFFFFFFL;
        long cdOff = e.getInt(eocd + 16) & 0xFFFFFFFFL;
        if (count == 0xFFFF || cdSize == 0xFFFFFFFFL || cdOff == 0xFFFFFFFFL) {
            throw new IOException("不支持 zip64 包");
        }
        if (cdOff + cdSize > length) {
            throw new IOException("中央目录越界（文件被截断？）");
        }
        if (cdSize > Integer.MAX_VALUE) {
            throw new IOException("中央目录太大");
        }

        byte[] cd = new byte[(int) cdSize];
        raf.seek(cdOff);
        raf.readFully(cd);
        ByteBuffer c = ByteBuffer.wrap(cd).order(ByteOrder.LITTLE_ENDIAN);

        int p = 0;
        for (int i = 0; i < count; i++) {
            if (p + CENTRAL_HEADER_SIZE > cd.length) {
                throw new IOException("中央目录损坏（第 " + i + " 条越界）");
            }
            if (c.getInt(p) != 0x02014b50) {
                throw new IOException("中央目录损坏（第 " + i + " 条签名不对）");
            }
            Entry en = new Entry();
            en.flags = c.getShort(p + 8) & 0xFFFF;
            en.method = c.getShort(p + 10) & 0xFFFF;
            en.time = c.getShort(p + 12) & 0xFFFF;
            en.date = c.getShort(p + 14) & 0xFFFF;
            en.crc = c.getInt(p + 16) & 0xFFFFFFFFL;
            en.csize = c.getInt(p + 20) & 0xFFFFFFFFL;
            en.usize = c.getInt(p + 24) & 0xFFFFFFFFL;
            int nlen = c.getShort(p + 28) & 0xFFFF;
            int xlen = c.getShort(p + 30) & 0xFFFF;
            int clen = c.getShort(p + 32) & 0xFFFF;
            en.internalAttr = c.getShort(p + 36) & 0xFFFF;
            en.externalAttr = c.getInt(p + 38);
            en.localOffset = c.getInt(p + 42) & 0xFFFFFFFFL;
            en.name = new String(cd, p + CENTRAL_HEADER_SIZE, nlen, UTF8);
            entries.add(en);
            byName.put(en.name, en);
            p += CENTRAL_HEADER_SIZE + nlen + xlen + clen;
        }
    }

    Entry find(String name) {
        return byName.get(name);
    }

    boolean has(String name) {
        return byName.containsKey(name);
    }

    /** 条目数据（压缩后）在文件里的起点 */
    private long dataStart(Entry e) throws IOException {
        byte[] h = new byte[LOCAL_HEADER_SIZE];
        raf.seek(e.localOffset);
        raf.readFully(h);
        ByteBuffer b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        if (b.getInt(0) != 0x04034b50) {
            throw new IOException("局部头损坏：" + e.name);
        }
        int nlen = b.getShort(26) & 0xFFFF;
        int xlen = b.getShort(28) & 0xFFFF;
        return e.localOffset + LOCAL_HEADER_SIZE + nlen + xlen;
    }

    /** 条目数据在文件里的绝对偏移（测试用来验 4 / 4096 对齐） */
    long dataOffset(Entry e) throws IOException {
        return dataStart(e);
    }

    /** 把条目解压到内存；只给清单 / arsc 这种小条目用 */
    byte[] read(Entry e) throws IOException {
        if (e.usize > 64L * 1024 * 1024) {
            throw new IOException("条目太大，不能读进内存：" + e.name);
        }
        if (e.method != 0 && e.method != 8) {
            throw new IOException("不支持的压缩方式 " + e.method + "：" + e.name);
        }
        byte[] raw = new byte[(int) e.csize];
        raf.seek(dataStart(e));
        raf.readFully(raw);
        if (e.method == 0) {
            return raw;
        }
        Inflater inf = new Inflater(true);
        try {
            inf.setInput(raw);
            byte[] out = new byte[(int) e.usize];
            int n = 0;
            while (n < out.length) {
                int k = inf.inflate(out, n, out.length - n);
                if (k == 0) {
                    if (inf.finished() || inf.needsInput() || inf.needsDictionary()) {
                        break;
                    }
                }
                n += k;
            }
            if (n != out.length) {
                throw new IOException("解压长度不对（" + n + "/" + out.length + "）：" + e.name);
            }
            return out;
        } catch (java.util.zip.DataFormatException ex) {
            throw new IOException("解压失败：" + e.name, ex);
        } finally {
            inf.end();
        }
    }

    /** 流式把条目内容写到 sink（不整块进内存） */
    interface Sink {
        void write(byte[] buf, int len) throws IOException;
    }

    void stream(Entry e, Sink sink) throws IOException {
        raf.seek(dataStart(e));
        long left = e.csize;
        byte[] in = new byte[1 << 16];
        byte[] out = new byte[1 << 16];
        Inflater inf = e.method == 0 ? null : new Inflater(true);
        try {
            while (true) {
                if (inf == null || inf.needsInput()) {
                    if (left <= 0) {
                        break;
                    }
                    int n = raf.read(in, 0, (int) Math.min(in.length, left));
                    if (n <= 0) {
                        throw new EOFException(e.name);
                    }
                    left -= n;
                    if (inf == null) {
                        sink.write(in, n);
                        continue;
                    }
                    inf.setInput(in, 0, n);
                }
                int k;
                while ((k = inf.inflate(out)) > 0) {
                    sink.write(out, k);
                }
            }
        } catch (java.util.zip.DataFormatException ex) {
            throw new IOException("解压失败：" + e.name, ex);
        } finally {
            if (inf != null) {
                inf.end();
            }
        }
    }

    @Override
    public void close() throws IOException {
        raf.close();
    }

    // ==================== 写 ====================

    /**
     * 重打包器：按顺序搬条目，同时支持「替换」和「跳过」。
     *
     * <p>用法：
     * <pre>
     * try (ZipIo src = new ZipIo(in); ZipIo.Writer w = new ZipIo.Writer(out)) {
     *     for (ZipIo.Entry e : src.entries) {
     *         if (skip.contains(e.name)) continue;
     *         byte[] data = replace.get(e.name);
     *         if (data != null) w.add(e.name, data, true);
     *         else w.copy(src, e);
     *     }
     * }
     * </pre>
     */
    static final class Writer implements Closeable {
        private final OutputStream os;
        private long pos = 0;
        private final ByteArrayOutputStream cd = new ByteArrayOutputStream();
        private final Set<String> written = new HashSet<>();
        private int count = 0;

        Writer(File out) throws IOException {
            os = new BufferedOutputStream(new FileOutputStream(out), 1 << 20);
        }

        private void u16(OutputStream o, int v) throws IOException {
            o.write(v);
            o.write(v >>> 8);
        }

        private void u32(OutputStream o, long v) throws IOException {
            o.write((int) v);
            o.write((int) (v >>> 8));
            o.write((int) (v >>> 16));
            o.write((int) (v >>> 24));
        }

        /** STORE 的条目要按这个粒度对齐（zipalign -p 4） */
        private static int alignFor(String name, int method) {
            if (method != 0) {
                return 0;
            }
            return name.endsWith(".so") ? 4096 : 4;
        }

        private void header(String name, int flags, int method, int time, int date,
                            long crc, long csize, long usize,
                            int internalAttr, int externalAttr) throws IOException {
            if (written.contains(name)) {
                throw new IOException("重复的条目：" + name);
            }
            written.add(name);
            byte[] nb = name.getBytes(UTF8);

            int align = alignFor(name, method);
            int pad = 0;
            if (align > 0) {
                pad = (int) ((align - (pos + LOCAL_HEADER_SIZE + nb.length) % align) % align);
                // 扩展字段本身至少占 4 字节（id + size），不够就再加一个对齐块
                if (pad > 0 && pad < 4) {
                    pad += align;
                }
            }

            flags &= ~8;                 // 去掉 data descriptor：大小和 crc 直接写头里
            long local = pos;
            u32(os, 0x04034b50L);
            u16(os, 20);                 // version needed
            u16(os, flags);
            u16(os, method);
            u16(os, time);
            u16(os, date);
            u32(os, crc & 0xFFFFFFFFL);
            u32(os, csize);
            u32(os, usize);
            u16(os, nb.length);
            u16(os, pad);
            os.write(nb);
            if (pad > 0) {
                u16(os, 0xD935);         // zipalign 的扩展字段 id
                u16(os, pad - 4);
                for (int i = 0; i < pad - 4; i++) {
                    os.write(0);
                }
            }
            pos += LOCAL_HEADER_SIZE + nb.length + pad;

            u32(cd, 0x02014b50L);
            u16(cd, 0x031E);             // version made by（unix）
            u16(cd, 20);                 // version needed
            u16(cd, flags);
            u16(cd, method);
            u16(cd, time);
            u16(cd, date);
            u32(cd, crc & 0xFFFFFFFFL);
            u32(cd, csize);
            u32(cd, usize);
            u16(cd, nb.length);
            u16(cd, 0);                  // extra
            u16(cd, 0);                  // comment
            u16(cd, 0);                  // disk start
            u16(cd, internalAttr);
            u32(cd, externalAttr & 0xFFFFFFFFL);
            u32(cd, local);
            cd.write(nb);
            count++;
        }

        /** 原样搬一个条目（不重新压缩，时间戳 / 属性都保留） */
        void copy(ZipIo src, Entry e) throws IOException {
            header(e.name, e.flags, e.method, e.time, e.date, e.crc, e.csize, e.usize,
                    e.internalAttr, e.externalAttr);
            long start = src.dataStart(e);
            src.raf.seek(start);
            byte[] buf = new byte[1 << 16];
            long left = e.csize;
            while (left > 0) {
                int n = src.raf.read(buf, 0, (int) Math.min(buf.length, left));
                if (n <= 0) {
                    throw new EOFException(e.name);
                }
                os.write(buf, 0, n);
                left -= n;
            }
            pos += e.csize;
        }

        /** 新增或替换一个条目；deflate=false 时按 STORE 写（.so / arsc 用） */
        void add(String name, byte[] data, boolean deflate) throws IOException {
            CRC32 crc = new CRC32();
            crc.update(data);
            byte[] body = data;
            int method = 0;
            if (deflate) {
                body = deflate(data);
                method = 8;
            }
            header(name, 0x800, method, 0, 0x21, crc.getValue(), body.length, data.length, 0, 0);
            os.write(body);
            pos += body.length;
        }

        /**
         * 替换一个已有条目：内容换成 {@code data}，压缩方式 / 时间戳 / 属性沿用模板。
         *
         * <p>「沿用」是必须的：{@code resources.arsc} 和 {@code .so} 在 APK 里是 STORE +
         * 对齐的（{@code extractNativeLibs=false} 要求 .so 落在页面边界上），
         * 换成 deflate 就装不上了。
         */
        void addAs(Entry template, byte[] data) throws IOException {
            if (template.method != 0 && template.method != 8) {
                throw new IOException("不支持的压缩方式 " + template.method + "：" + template.name);
            }
            CRC32 crc = new CRC32();
            crc.update(data);
            byte[] body = data;
            if (template.method == 8) {
                body = deflate(data);
            }
            header(template.name, template.flags, template.method, template.time, template.date,
                    crc.getValue(), body.length, data.length,
                    template.internalAttr, template.externalAttr);
            os.write(body);
            pos += body.length;
        }

        /** 原始 deflate（zip 的 method 8，没有 zlib 头） */
        private static byte[] deflate(byte[] data) {
            Deflater d = new Deflater(6, true);
            try {
                d.setInput(data);
                d.finish();
                ByteArrayOutputStream bo = new ByteArrayOutputStream(Math.max(64, data.length / 2));
                byte[] buf = new byte[1 << 16];
                while (!d.finished()) {
                    int n = d.deflate(buf);
                    if (n > 0) {
                        bo.write(buf, 0, n);
                    }
                }
                return bo.toByteArray();
            } finally {
                d.end();
            }
        }

        /** 从另一个包原样搬一个条目，可以改名（用在「我们的 classes2.dex / assets」） */
        void copyAs(ZipIo src, Entry e, String newName) throws IOException {
            header(newName, e.flags, e.method, e.time, e.date, e.crc, e.csize, e.usize,
                    e.internalAttr, e.externalAttr);
            long start = src.dataStart(e);
            src.raf.seek(start);
            byte[] buf = new byte[1 << 16];
            long left = e.csize;
            while (left > 0) {
                int n = src.raf.read(buf, 0, (int) Math.min(buf.length, left));
                if (n <= 0) {
                    throw new EOFException(e.name);
                }
                os.write(buf, 0, n);
                left -= n;
            }
            pos += e.csize;
        }

        long size() {
            return pos;
        }

        @Override
        public void close() throws IOException {
            long cdOff = pos;
            byte[] c = cd.toByteArray();
            os.write(c);
            pos += c.length;
            if (pos >= 0xFFFFFFFFL || count >= 0xFFFF) {
                throw new IOException("结果超过了 zip32 能表示的大小");
            }
            u32(os, 0x06054b50L);
            u16(os, 0);
            u16(os, 0);
            u16(os, count);
            u16(os, count);
            u32(os, c.length);
            u32(os, cdOff);
            u16(os, 0);
            os.close();
        }
    }

    // ==================== 小工具 ====================

    /** 读一个不压缩的条目（比如 AndroidManifest.xml 有的包是 STORE） */
    static byte[] readEntry(File apk, String name) throws IOException {
        try (ZipIo z = new ZipIo(apk)) {
            Entry e = z.find(name);
            if (e == null) {
                throw new IOException("包里没有 " + name);
            }
            return z.read(e);
        }
    }

    /** 复制一个文件（注入时搬大文件用） */
    static void copyFile(File src, File dst) throws IOException {
        InputStream in = new FileInputStream(src);
        OutputStream out = new BufferedOutputStream(new FileOutputStream(dst), 1 << 20);
        try {
            byte[] buf = new byte[1 << 20];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
        } finally {
            try {
                in.close();
            } catch (Exception ignored) {
                // ignore
            }
            try {
                out.close();
            } catch (Exception ignored) {
                // ignore
            }
        }
    }
}
