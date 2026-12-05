package com.xuewu.xards;

import java.io.IOException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;

/**
 * {@code resources.arsc} 里的应用名换成 RARDS（原地等长替换）。
 *
 * <p>为什么不改清单：{@code <application android:label>} 只能写资源 id。写成字符串的话
 * {@code PackageParser} 只按 {@code labelRes} 读，读不到就退回显示类名
 * （{@code com.epicgames.unreal.GameApplication}），比原来的 KARDS 更难看。
 * 所以换的是 arsc 全局字符串池里那个字符串本身。
 *
 * <p>arsc 开头的全局字符串池和 AXML 的池是同一种格式；{@code KARDS} 和
 * {@code RARDS} 都是 5 个 ASCII 字符，编码后字节数一样，于是可以原地改字节，
 * 池里所有偏移一个都不用动（文件 CRC 由重打包器重算）。
 *
 * <p>只做等长替换：长度不等就报错退出——那要整池重建 + 修一堆偏移，端内不值得做。
 */
final class ResourceName {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int RES_TABLE = 0x0002;
    private static final int RES_TABLE_HEADER = 12;
    private static final int CHUNK_STRING_POOL = 0x0001;
    private static final int STRING_POOL_HEADER = 28;

    private ResourceName() {
    }

    /** 结果；改了 0 处时 {@link #changed} 为 false（官方包里的名字不是 KARDS）。 */
    static final class Result {
        byte[] data;
        int count;
        boolean changed;
        String note;
    }

    /**
     * 把 arsc 池里的 {@code find} 等长换成 {@code replace}。
     *
     * @throws IOException 结构不认识、或者两个字符串编码后长度不一样
     */
    static Result patch(byte[] data, String find, String replace) throws IOException {
        Result result = new Result();
        result.data = data;
        if (data == null || data.length < RES_TABLE_HEADER) {
            throw new IOException("resources.arsc 太短");
        }
        int type = readU16(data, 0);
        int headerSize = readU16(data, 2);
        if (type != RES_TABLE) {
            throw new IOException("不是 resources.arsc（type=" + Integer.toHexString(type) + "）");
        }
        if (headerSize < RES_TABLE_HEADER) {
            throw new IOException("ResTable 头长度异常：" + headerSize);
        }

        Pool pool = Pool.parse(data, headerSize);
        if (!pool.utf8) {
            // UTF-16 池也能改，只是这里只实现等长替换
        }
        List<Integer> hits = new ArrayList<>();
        for (int i = 0; i < pool.strings.size(); i++) {
            if (find.equals(pool.strings.get(i))) {
                hits.add(i);
            }
        }
        if (hits.isEmpty()) {
            result.note = "池里没有 " + find + "，应用名没改";
            return result;
        }
        if (hits.size() > 4) {
            throw new IOException("池里有 " + hits.size() + " 个 " + find + "，太多，怕误伤");
        }

        byte[] oldBlob = encode(find, pool.utf8);
        byte[] newBlob = encode(replace, pool.utf8);
        if (oldBlob.length != newBlob.length) {
            throw new IOException("长度不相等（" + oldBlob.length + " vs " + newBlob.length
                    + " 字节），这里只做原地等长替换");
        }

        byte[] out = data.clone();
        int stringsStart = readU32(out, pool.start + 20);
        for (int index : hits) {
            long off = pool.offsets.get(index) & 0xFFFFFFFFL;
            int pos = pool.start + stringsStart + (int) off;
            if (pos + oldBlob.length > out.length) {
                throw new IOException("字符串越界（下标 " + index + "）");
            }
            for (int i = 0; i < oldBlob.length; i++) {
                if (out[pos + i] != oldBlob[i]) {
                    throw new IOException("下标 " + index + " 的字节对不上，池结构可能和想象的不一样");
                }
            }
            System.arraycopy(newBlob, 0, out, pos, newBlob.length);
        }

        result.data = out;
        result.count = hits.size();
        result.changed = true;
        result.note = "应用名 " + find + " → " + replace + "（" + hits.size() + " 处）";
        return result;
    }

    // ==================== 池解析 ====================

    private static final class Pool {
        int start;
        boolean utf8;
        List<Integer> offsets = new ArrayList<>();
        List<String> strings = new ArrayList<>();

        static Pool parse(byte[] data, int start) throws IOException {
            if (start + STRING_POOL_HEADER > data.length) {
                throw new IOException("字符串池越界");
            }
            int type = readU16(data, start);
            int headerSize = readU16(data, start + 2);
            long size = readU32(data, start + 4) & 0xFFFFFFFFL;
            if (type != CHUNK_STRING_POOL) {
                throw new IOException("这里不是字符串池块（type=" + Integer.toHexString(type) + "）");
            }
            if (headerSize < STRING_POOL_HEADER) {
                throw new IOException("字符串池 headerSize 异常：" + headerSize);
            }
            if (start + size > data.length) {
                throw new IOException("字符串池块越界");
            }
            int count = readU32(data, start + 8);
            int styleCount = readU32(data, start + 12);
            int flags = readU32(data, start + 16);
            long stringsStart = readU32(data, start + 20) & 0xFFFFFFFFL;
            long stylesStart = readU32(data, start + 24) & 0xFFFFFFFFL;
            if (count > 0x10000) {
                throw new IOException("字符串池过大：" + count);
            }

            Pool p = new Pool();
            p.start = start;
            p.utf8 = (flags & 0x100) != 0;
            for (int i = 0; i < count; i++) {
                p.offsets.add(readU32(data, start + headerSize + 4 * i));
            }

            long dataEnd = stylesStart != 0 ? start + stylesStart : start + size;
            if (dataEnd > start + size || dataEnd < start + stringsStart) {
                throw new IOException("字符串池数据区范围异常");
            }
            int stringsBase = start + (int) stringsStart;
            for (int i = 0; i < count; i++) {
                int off = (int) (p.offsets.get(i) & 0xFFFFFFFFL);
                if (off < 0 || stringsBase + off >= dataEnd) {
                    throw new IOException("字符串偏移越界：" + off);
                }
                p.strings.add(decode(data, stringsBase + off, p.utf8));
            }
            // styleCount 只用于校验，不参与改名
            if (styleCount > 0x10000) {
                throw new IOException("样式池异常：" + styleCount);
            }
            return p;
        }
    }

    // ==================== 字符串编解码（和 AXML 池一致） ====================

    private static int[] decodeLength8(byte[] data, int pos) throws IOException {
        if (pos >= data.length) {
            throw new IOException("长度字段越界");
        }
        int first = data[pos] & 0xFF;
        if ((first & 0x80) != 0) {
            if (pos + 1 >= data.length) {
                throw new IOException("长度字段越界");
            }
            return new int[]{((first & 0x7F) << 8) | (data[pos + 1] & 0xFF), 2};
        }
        return new int[]{first, 1};
    }

    private static String decode(byte[] data, int offset, boolean utf8) throws IOException {
        if (utf8) {
            int[] a = decodeLength8(data, offset);
            int[] b = decodeLength8(data, offset + a[1]);
            int start = offset + a[1] + b[1];
            if (start + b[0] > data.length) {
                throw new IOException("字符串数据越界");
            }
            return new String(data, start, b[0], UTF8);
        }
        int count = readU16(data, offset);
        int head = 2;
        if ((count & 0x8000) != 0) {
            count = ((count & 0x7FFF) << 16) | readU16(data, offset + 2);
            head = 4;
        }
        int start = offset + head;
        if (start + count * 2 > data.length) {
            throw new IOException("字符串数据越界");
        }
        return new String(data, start, count * 2, Charset.forName("UTF-16LE"));
    }

    private static byte[] encode(String value, boolean utf8) throws IOException {
        if (utf8) {
            byte[] raw = value.getBytes(UTF8);
            int utf16 = value.getBytes(Charset.forName("UTF-16LE")).length / 2;
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            writeLength8(out, utf16);
            writeLength8(out, raw.length);
            out.write(raw);
            out.write(0);
            return out.toByteArray();
        }
        byte[] raw = value.getBytes(Charset.forName("UTF-16LE"));
        int count = raw.length / 2;
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        if (count > 0x7FFF) {
            int hi = 0x8000 | (count >>> 16);
            out.write(hi & 0xFF);
            out.write((hi >>> 8) & 0xFF);
        } else {
            out.write(count & 0xFF);
            out.write((count >>> 8) & 0xFF);
        }
        out.write(raw);
        out.write(0);
        out.write(0);
        return out.toByteArray();
    }

    private static void writeLength8(java.io.ByteArrayOutputStream out, int value) throws IOException {
        if (value > 0x7FFF) {
            throw new IOException("字符串太长，无法写进 UTF-8 池：" + value);
        }
        if (value > 0x7F) {
            out.write(0x80 | (value >>> 8));
            out.write(value & 0xFF);
        } else {
            out.write(value);
        }
    }

    // ==================== 小端读取 ====================

    private static int readU16(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static int readU32(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }
}
