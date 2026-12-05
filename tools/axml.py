#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""二进制 AndroidManifest.xml（AXML）编辑器（纯标准库，可移植到 Java）。

只做一件事：把官方 KARDS 的清单改造成 RARDS 形态，也就是三次编辑：

  1. 把 ``<manifest package="...">`` 的包名改成新包名（字符串值改写）；
  2. 在 ``<application>`` 的**第一个子元素**位置插入一个新的 ``<activity>``，
     带 ``name`` / ``label``（写成 typeString，不是资源引用）/ ``exported`` /
     ``theme``（直接抄被顶替的启动 Activity 的资源 id）+ 一个含
     MAIN / LAUNCHER 的 ``<intent-filter>``；
  3. 把被顶替的 ``SplashActivity`` 上那个带 MAIN + LAUNCHER 的
     ``<intent-filter>`` 整块删掉，其余属性一个字节不动。

实现策略：**按块切分 + 局部字节替换**，不做「整体反序列化再重建」。
这样除了真正被编辑的区间之外，原始字节（字符串池里字符串的原有编码、
未知块、命名空间块、行号、注释、style 池等）全部原样保留，不会出现
「重排后 aapt2 能读但内容变味」的问题。为此我们只做三种区间操作：

  * 替换字符串池块（必须重建：要往里追加新字符串）；
  * 在 ``<application>`` 起始元素块之后插入新区块；
  * 删除 ``SplashActivity`` 的 intent-filter 区间（起始块 → 对应结束块）。

因为 AXML 的块都是「相对自己块的 size」而元素之间是**扁平**排列（没有父子
size 嵌套），所以插入/删除之后**只有根块（0x0003）的 size 和字符串池内部的
stringsStart/offsets 需要重算**，所有基于字符串池下标的引用（元素名、属性名、
命名空间、字符串值）都不受追加影响（追加发生在池尾）。

AXML 结构备忘（全部小端）：

  * 根块 ``0x0003`` XML：type u16 / headerSize u16 / size u32，size 就是整份文件长度。
  * 字符串池 ``0x0001``：headerSize=28，之后 stringCount/styleCount/flags/
    stringsStart/stylesStart 各 u32；紧随其后是 stringCount 个 u32 偏移
    （相对 stringsStart），styleCount 个 u32 偏移，然后是字符串数据、style 数据。
    flags 的 0x100 位表示 UTF-8（否则 UTF-16LE）。UTF-16 池每个字符串是
    「u16 长度 + 数据 + 0x0000」；UTF-8 池则是「UTF-16 长度 + UTF-8 长度 +
    数据 + 0x00」，两个长度各自 1~2 字节（高位为 1 表示 2 字节）。
  * 资源映射 ``0x0180``：u32 数组，与字符串池前 N 项并行，[i] 是第 i 个字符串
    对应的资源 id。aapt2 用它决定属性名是 ``android:xxx`` 还是普通属性。
  * 起始元素 ``0x0102``：lineNumber u32 / comment u32 / ns u32 / name u32，
    然后 attributeStart u16（**相对本块起始 + 16 处**，也就是相对 attrExt
    结构体自身的起点，通常 20）/ attributeSize u16（20）/ attributeCount u16 /
    idIndex u16 / classIndex u16 / styleIndex u16，之后是属性数组。
    每个属性 20 字节：ns u32（android 是**命名空间 URI** 的字符串下标，
    不是前缀下标）/ name u32 / rawValue u32（-1 表示没有）/
    typedValue{size u16=8, res0 u8, dataType u8, data u32}。
  * 结束元素 ``0x0103``：lineNumber u32 / comment u32 / ns u32 / name u32，共 24 字节。

已知限制（写作时不处理，阅读代码时请注意）：
  * 不新建/不删除命名空间块；新元素只能落在文件里**已有**的命名空间之下。
  * 只认 UTF-8 / UTF-16LE 两种字符串编码（AXML 规范之内也就这两种）。
  * 不重写 ``android:name`` 里的包名（例如 Permission、meta-data 里的旧包名
    会原样保留），这是故意为之：本模块只做上面列出的三次编辑。
  * 不解压/不重建 resources.arsc；包名与 arsc 不一致时由调用方负责（RARDS
    的正式产物另有工具重建资源）。

自测见 ``tools/axml_test.py``。
"""

import struct


# --------------------------------------------------------------------------
# 常量
# --------------------------------------------------------------------------

CHUNK_STRING_POOL = 0x0001          # 字符串池
CHUNK_TABLE = 0x0002                # 资源表（只可能出现在 resources.arsc 里）
CHUNK_XML = 0x0003                  # 根块
CHUNK_XML_START_NAMESPACE = 0x0100  # xmlns:xxx="..."
CHUNK_XML_END_NAMESPACE = 0x0101    # </xmlns>
CHUNK_XML_START_ELEMENT = 0x0102    # <tag ...>
CHUNK_XML_END_ELEMENT = 0x0103      # </tag>
CHUNK_XML_CDATA = 0x0104            # 文本节点
CHUNK_XML_RESOURCE_MAP = 0x0180     # 属性名 → 资源 id

NO_INDEX = 0xFFFFFFFF               # 「没有」：ns / name / rawValue 等字段的空值

TYPE_NULL = 0x00
TYPE_REFERENCE = 0x01               # @0x7f0d0120 这种资源引用
TYPE_ATTRIBUTE = 0x02               # ?attr/xxx
TYPE_STRING = 0x03                  # 指向字符串池的字符串
TYPE_INT_DEC = 0x10
TYPE_INT_HEX = 0x11
TYPE_INT_BOOLEAN = 0x12             # true/false，data 只有 0 / 0xFFFFFFFF

ANDROID_NS_URI = "http://schemas.android.com/apk/res/android"

# 我们用到的 android 属性 id（frameworks/base 里 public.xml 的固定值）
ATTR_ID_THEME = 0x01010000
ATTR_ID_LABEL = 0x01010001
ATTR_ID_NAME = 0x01010003
ATTR_ID_ENABLED = 0x0101000e
ATTR_ID_DEBUGGABLE = 0x0101000f
ATTR_ID_EXPORTED = 0x01010010
ATTR_ID_PROCESS = 0x01010011
ATTR_ID_LAUNCH_MODE = 0x0101001d
ATTR_ID_SCREEN_ORIENTATION = 0x0101001e
ATTR_ID_CONFIG_CHANGES = 0x0101001f
ATTR_ID_MIME_TYPE = 0x01010026
ATTR_ID_SCHEME = 0x01010027
ATTR_ID_NO_HISTORY = 0x0101022d

# 改属性时用的「属性名 → 资源 id」表（写清单的人只写名字，id 由这里查）
ANDROID_ATTR_IDS = {
    "theme": ATTR_ID_THEME,
    "label": ATTR_ID_LABEL,
    "name": ATTR_ID_NAME,
    "enabled": ATTR_ID_ENABLED,
    "debuggable": ATTR_ID_DEBUGGABLE,
    "exported": ATTR_ID_EXPORTED,
    "process": ATTR_ID_PROCESS,
    "launchMode": ATTR_ID_LAUNCH_MODE,
    "screenOrientation": ATTR_ID_SCREEN_ORIENTATION,
    "configChanges": ATTR_ID_CONFIG_CHANGES,
    "noHistory": ATTR_ID_NO_HISTORY,
}

# 新启动 Activity 的固定取值
MAIN_ACTION = "android.intent.action.MAIN"
VIEW_ACTION = "android.intent.action.VIEW"
BROWSABLE_CATEGORY = "android.intent.category.BROWSABLE"
LAUNCHER_CATEGORY = "android.intent.category.LAUNCHER"
DEFAULT_CATEGORY = "android.intent.category.DEFAULT"
SEND_ACTION = "android.intent.action.SEND"

# 起始元素块里 attrExt 部分的固定长度：ns(4) + name(4) + 6 个 u16
_ATTR_EXT_SIZE = 20
_ATTR_SIZE = 20                     # 单个属性 20 字节
_ELEMENT_HEADER = 16                # 起始/结束元素块的公共头（type/headerSize/size/line/comment）
_STRING_POOL_HEADER = 28


class AxmlError(ValueError):
    """AXML 结构不符合预期（解析失败或无法安全编辑）。"""


# --------------------------------------------------------------------------
# 字符串池
# --------------------------------------------------------------------------

def _decode_length8(data, pos):
    """读 UTF-8 池里的 1~2 字节长度字段，返回 (长度, 占用字节数)。

    高位为 0 时是 1 字节（0..0x7F），否则是 2 字节大端（低 15 位）。
    """
    first = data[pos]
    if first & 0x80:
        return ((first & 0x7F) << 8) | data[pos + 1], 2
    return first, 1


def _encode_length8(value):
    """写 UTF-8 池的 1~2 字节长度字段。"""
    if value > 0x7FFF:
        raise AxmlError("字符串太长，无法写入 UTF-8 字符串池：%d" % value)
    if value > 0x7F:
        return bytes((0x80 | (value >> 8), value & 0xFF))
    return bytes((value,))


def _decode_utf16_length(data, pos):
    """读 UTF-16 字符串的长度字段，返回 (字符个数, 长度字段占用的字节数)。"""
    first = struct.unpack_from("<H", data, pos)[0]
    if first & 0x8000:
        second = struct.unpack_from("<H", data, pos + 2)[0]
        return ((first & 0x7FFF) << 16) | second, 4
    return first, 2


def _decode_string(blob, offset, utf8):
    """按池的编码解出第 offset 处的一个字符串。

    UTF-8 池的每个条目是：UTF-16 长度 + UTF-8 长度 + UTF-8 数据 + 0 结尾
    （两个长度各自 1~2 字节，见 :func:`_decode_length8`）；
    UTF-16 池则是：UTF-16 长度（u16，0x8000 位表示双 u16）+ 数据 + 0x0000。
    """
    if utf8:
        _utf16_length, head = _decode_length8(blob, offset)
        byte_length, head2 = _decode_length8(blob, offset + head)
        start = offset + head + head2
        return blob[start:start + byte_length].decode("utf-8")
    count, head = _decode_utf16_length(blob, offset)
    start = offset + head
    return blob[start:start + 2 * count].decode("utf-16-le")


def _encode_string(value, utf8):
    """把 Python 字符串编码成 AXML 字符串池里的条目（长度 + 数据 + 0 结尾）。"""
    if utf8:
        raw = value.encode("utf-8")
        utf16_count = len(value.encode("utf-16-le")) // 2
        head = _encode_length8(utf16_count) + _encode_length8(len(raw))
        return head + raw + b"\x00"
    raw = value.encode("utf-16-le")
    count = len(raw) // 2
    if count > 0x7FFF:                                  # 超长：双 u16 长度（几乎用不到）
        head = struct.pack("<HH", 0x8000 | (count >> 16), count & 0xFFFF)
    else:
        head = struct.pack("<H", count)
    return head + raw + b"\x00\x00"


class StringPool(object):
    """字符串池块：解析、按值查找、追加、重新序列化。

    保留原始字符串数据区 ``raw_data`` 的**字节原样**，新字符串一律追加到末尾，
    因此老字符串的偏移量不需要改动（偏移是相对 stringsStart 的）。
    """

    def __init__(self, start, size, flags, offsets, strings, string_data,
                 style_offsets_raw, style_count, style_data):
        self.start = start              # 块在文件里的绝对偏移
        self.size = size                # 块大小
        self.flags = flags              # 原样保留（0x100 = UTF-8）
        self.utf8 = bool(flags & 0x100)
        self.offsets = offsets          # 原始 stringCount 个偏移
        self.strings = strings          # 解码后的字符串（与 offsets 等长）
        self.raw_data = string_data     # 字符串数据区原始字节
        self.style_offsets_raw = style_offsets_raw
        self.style_count = style_count
        self.style_data = style_data
        self.added = []                 # 本次新增的字符串（尚未进 offsets）
        self.replaced = False           # 有没有「就地改值」（改了就整池重建）

    # -- 解析 ------------------------------------------------------------

    @classmethod
    def parse(cls, data, start):
        type_, header_size, size = struct.unpack_from("<HHI", data, start)
        if type_ != CHUNK_STRING_POOL:
            raise AxmlError("这里不是字符串池块：type=%#06x" % type_)
        if header_size < _STRING_POOL_HEADER:
            raise AxmlError("字符串池 headerSize 异常：%d" % header_size)
        string_count, style_count, flags, strings_start, styles_start = \
            struct.unpack_from("<IIIII", data, start + 8)
        chunk_end = start + size
        if chunk_end > len(data):
            raise AxmlError("字符串池块越界")
        if string_count > 0x10000:
            raise AxmlError("字符串池过大：%d" % string_count)

        offsets = list(struct.unpack_from("<%dI" % string_count, data, start + header_size))
        pos = start + header_size + 4 * string_count
        style_offsets_raw = bytes(data[pos:pos + 4 * style_count])
        data_end = start + styles_start if styles_start else chunk_end
        if data_end > chunk_end or data_end < start + strings_start:
            raise AxmlError("字符串池数据区范围异常")
        string_data = bytes(data[start + strings_start:data_end])
        style_data = bytes(data[data_end:chunk_end]) if styles_start else b""

        # 解码每个字符串（只用于按值查找和改名判断）
        strings = []
        for off in offsets:
            if off >= len(string_data):
                raise AxmlError("字符串偏移越界：%d" % off)
            strings.append(_decode_string(string_data, off, bool(flags & 0x100)))
        return cls(start, size, flags, offsets, strings, string_data,
                   style_offsets_raw, style_count, style_data)

    # -- 查询 / 追加 ------------------------------------------------------

    def get(self, index):
        """按池下标取字符串；越界报错（便于定位结构问题）。"""
        if index < 0 or index >= len(self.strings):
            raise AxmlError("字符串池下标越界：%d（共 %d）" % (index, len(self.strings)))
        return self.strings[index]

    def find(self, value):
        """按值查下标，找不到返回 -1。"""
        try:
            return self.strings.index(value)
        except ValueError:
            return -1

    def add(self, value):
        """按值取下标；没有就追加到池尾并返回新下标。"""
        index = self.find(value)
        if index >= 0:
            return index
        self.strings.append(value)
        self.added.append(value)
        return len(self.strings) - 1

    @property
    def count(self):
        return len(self.strings)

    # -- 序列化 -----------------------------------------------------------

    def set(self, index, value):
        """改掉池里第 index 个字符串的值（**下标不变**，所有引用自动跟着变）。

        会让 ``build()`` 走「整池重建」：老数据区不能再原样保留了，因为被改的
        字符串长度可能变了，后面所有偏移都得重排。
        """
        if index < 0 or index >= len(self.strings):
            raise AxmlError("字符串池下标越界：%d（共 %d）" % (index, len(self.strings)))
        self.strings[index] = value
        self.replaced = True

    def build(self):
        """重建字符串池块的完整字节（长度变了，调用方负责其它偏移）。"""
        blob = bytearray()
        offsets = []
        if self.replaced:
            # 有就地改值：整池重新编码（保序，下标不变）
            for value in self.strings:
                offsets.append(len(blob))
                blob += _encode_string(value, self.utf8)
        else:
            # 只追加：原始数据区字节原样保留，老偏移一个都不用动
            blob = bytearray(self.raw_data)
            offsets = list(self.offsets)
            for value in self.added:
                offsets.append(len(blob))
                blob += _encode_string(value, self.utf8)
        while len(blob) % 4:                            # 数据区按 4 字节对齐（尾部补 0 无害）
            blob.append(0)

        string_count = len(offsets)
        strings_start = _STRING_POOL_HEADER + 4 * string_count + 4 * self.style_count
        styles_start = (strings_start + len(blob)) if self.style_count else 0
        total = strings_start + len(blob) + (len(self.style_data) if self.style_count else 0)

        out = bytearray()
        out += struct.pack("<HHI", CHUNK_STRING_POOL, _STRING_POOL_HEADER, total)
        out += struct.pack("<IIIII", string_count, self.style_count, self.flags,
                           strings_start, styles_start)
        out += struct.pack("<%dI" % string_count, *offsets)
        if self.style_count:
            out += self.style_offsets_raw
        out += blob
        if self.style_count:
            out += self.style_data
        return bytes(out)


# --------------------------------------------------------------------------
# 元素 / 属性
# --------------------------------------------------------------------------

class Attribute(object):
    """起始元素里的一个属性（保留它在文件里的绝对偏移，方便就地改写）。"""

    __slots__ = ("ns", "name_index", "name", "raw", "type", "data", "offset", "resid")

    def __init__(self, ns, name_index, name, raw, type_, data, offset, resid):
        self.ns = ns                    # 命名空间 URI 的字符串下标（NO_INDEX = 无）
        self.name_index = name_index    # 属性名的字符串下标
        self.name = name                # 属性名（解码后）
        self.raw = raw                  # rawValue 字符串下标（NO_INDEX = 无）
        self.type = type_               # typedValue.dataType
        self.data = data                # typedValue.data
        self.offset = offset            # 属性在文件里的绝对偏移（20 字节）
        self.resid = resid              # 资源 id（资源映射里有才有）

    def __repr__(self):
        return "<Attribute %s resid=%s type=%#x data=%#x>" % (
            self.name, ("%#010x" % self.resid) if self.resid else None,
            self.type, self.data)


class Element(object):
    """一个 XML 元素（起始块 + 对应结束块之间的整段）。"""

    __slots__ = ("name", "name_index", "ns", "line", "start", "end", "attrs",
                 "children", "parent", "depth")

    def __init__(self, name, name_index, ns, line, start):
        self.name = name
        self.name_index = name_index
        self.ns = ns
        self.line = line
        self.start = start              # 起始元素块的绝对偏移
        self.end = None                 # 对应结束元素块结束后的绝对偏移
        self.attrs = []
        self.children = []
        self.parent = None
        self.depth = 0

    def find_attr(self, name=None, resid=None):
        """按属性名或资源 id 找属性，找不到返回 None。"""
        for attr in self.attrs:
            if name is not None and attr.name == name:
                return attr
            if resid is not None and attr.resid == resid:
                return attr
        return None

    def android_string(self, pool, resid=None, name=None):
        """取一个 typeString 属性的值（自动跳字符串池），不是字符串就返回 None。"""
        attr = self.find_attr(name=name, resid=resid)
        if attr is None or attr.type != TYPE_STRING:
            return None
        return pool.get(attr.data)

    def iter_children(self, name):
        for child in self.children:
            if child.name == name:
                yield child

    def __repr__(self):
        return "<Element %s depth=%d attrs=%d children=%d>" % (
            self.name, self.depth, len(self.attrs), len(self.children))


class Document(object):
    """解析结果：字符串池、资源映射、元素树、根块信息。"""

    def __init__(self, data, root_size, pool, resmap, resmap_start, resmap_size,
                 elements, root):
        self.data = data
        self.root_size = root_size      # 根块（0x0003）声明的 size
        self.pool = pool
        self.resmap = resmap            # list[int]，与字符串池前 N 项并行
        self.resmap_start = resmap_start
        self.resmap_size = resmap_size
        self.elements = elements        # 按出现顺序的所有元素
        self.root = root                # 顶层元素（manifest）

    def resmap_index(self, resid):
        """资源 id → 属性名字符串下标；映射里没有返回 -1。"""
        try:
            return self.resmap.index(resid)
        except ValueError:
            return -1


def _parse_attributes(data, start, size, pool, resmap):
    """解析起始元素块里的属性数组。"""
    chunk_end = start + size
    (attr_start, attr_size, attr_count, _id_index, _class_index, _style_index) = \
        struct.unpack_from("<HHHHHH", data, start + _ELEMENT_HEADER + 8)

    if attr_size < _ATTR_SIZE:
        raise AxmlError("属性尺寸异常：%d" % attr_size)
    base = start + _ELEMENT_HEADER + attr_start
    if base < start + _ELEMENT_HEADER + 8:
        raise AxmlError("attributeStart 异常：%d" % attr_start)
    if base + attr_count * attr_size > chunk_end:
        raise AxmlError("属性数组越界（count=%d）" % attr_count)

    attrs = []
    for i in range(attr_count):
        offset = base + i * attr_size
        a_ns, a_name, a_raw, v_size, _res0, v_type, v_data = \
            struct.unpack_from("<IIIHBBI", data, offset)
        if v_size != 8:
            raise AxmlError("typedValue.size 异常：%d" % v_size)
        resid = resmap[a_name] if a_name < len(resmap) else None
        attrs.append(Attribute(a_ns, a_name, pool.get(a_name), a_raw,
                               v_type, v_data, offset, resid))
    return attrs


def parse(data):
    """把整份 AXML 解析成 :class:`Document`（元素树 + 字符串池 + 资源映射）。

    只做结构遍历，不改变任何字节；遇到不合法的结构抛 :class:`AxmlError`。
    """
    if len(data) < 12:
        raise AxmlError("文件太短，不是 AXML")
    type_, header_size, root_size = struct.unpack_from("<HHI", data, 0)
    if type_ != CHUNK_XML:
        raise AxmlError("不是 AXML 根块：type=%#06x" % type_)
    if header_size != 8:
        raise AxmlError("AXML 根块 headerSize 异常：%d" % header_size)

    # ---- 遍历所有块，记录区间与类型 ----
    chunks = []
    offset = 8
    while offset + 8 <= len(data):
        c_type, c_header, c_size = struct.unpack_from("<HHI", data, offset)
        if c_size < 8 or c_size % 4 != 0:
            raise AxmlError("块 %#06x @%#x 尺寸异常：%d" % (c_type, offset, c_size))
        if offset + c_size > len(data):
            raise AxmlError("块 %#06x @%#x 越界" % (c_type, offset))
        chunks.append((c_type, offset, c_header, c_size))
        offset += c_size
    if offset != len(data):
        raise AxmlError("末尾有 %d 字节残渣，拒绝处理" % (len(data) - offset))

    # ---- 字符串池（必须是第一个块）与资源映射 ----
    if not chunks or chunks[0][0] != CHUNK_STRING_POOL:
        raise AxmlError("第一个块不是字符串池")
    pool = StringPool.parse(data, chunks[0][1])

    resmap, resmap_start, resmap_size = [], 0, 0
    for c_type, c_off, c_header, c_size in chunks:
        if c_type == CHUNK_XML_RESOURCE_MAP:
            resmap_start, resmap_size = c_off, c_size
            resmap = list(struct.unpack_from(
                "<%dI" % ((c_size - c_header) // 4), data, c_off + c_header))
            break

    # ---- 元素树：起始块入栈，结束块出栈 ----
    elements = []
    root = None
    stack = []
    for c_type, c_off, c_header, c_size in chunks:
        if c_type == CHUNK_XML_START_ELEMENT:
            ns, name_index = struct.unpack_from("<II", data, c_off + 16)
            name = pool.get(name_index)
            node = Element(name, name_index, ns,
                           struct.unpack_from("<I", data, c_off + 8)[0], c_off)
            node.attrs = _parse_attributes(data, c_off, c_size, pool, resmap)
            if stack:
                node.parent = stack[-1]
                node.depth = stack[-1].depth + 1
                stack[-1].children.append(node)
            else:
                if root is not None:
                    raise AxmlError("出现第二个顶层元素 <%s>" % name)
                root = node
                node.depth = 0
            stack.append(node)
            elements.append(node)
        elif c_type == CHUNK_XML_END_ELEMENT:
            if not stack:
                raise AxmlError("结束元素没有匹配的起始元素（@%#x）" % c_off)
            node = stack.pop()
            end_name_index = struct.unpack_from("<I", data, c_off + 20)[0]
            if pool.get(end_name_index) != node.name:
                raise AxmlError("元素 <%s> 的结束标签是 <%s>"
                                % (node.name, pool.get(end_name_index)))
            node.end = c_off + c_size
    if stack:
        raise AxmlError("有 %d 个元素没有闭合" % len(stack))
    if root is None:
        raise AxmlError("没有顶层元素")

    return Document(data, root_size, pool, resmap, resmap_start, resmap_size,
                    elements, root)


# --------------------------------------------------------------------------
# 序列化辅助
# --------------------------------------------------------------------------

def _build_start_element(name_index, line, attrs):
    """生成一个起始元素块；attrs 是 (ns, name_index, raw, type, data) 的序列。"""
    size = _ELEMENT_HEADER + _ATTR_EXT_SIZE + _ATTR_SIZE * len(attrs)
    out = bytearray()
    out += struct.pack("<HHIII", CHUNK_XML_START_ELEMENT, _ELEMENT_HEADER,
                       size, line, NO_INDEX)
    out += struct.pack("<II", NO_INDEX, name_index)         # 元素自身没有命名空间
    out += struct.pack("<HHHHHH", _ATTR_EXT_SIZE, _ATTR_SIZE, len(attrs), 0, 0, 0)
    for a_ns, a_name, a_raw, v_type, v_data in attrs:
        out += struct.pack("<III", a_ns, a_name, a_raw)
        out += struct.pack("<HBBI", 8, 0, v_type, v_data)
    return bytes(out)


def _build_end_element(name_index, line):
    """生成一个结束元素块（24 字节，无属性）。"""
    return struct.pack("<HHIIIII", CHUNK_XML_END_ELEMENT, _ELEMENT_HEADER, 24,
                       line, NO_INDEX, NO_INDEX, name_index)


def _serialize_element(name_index, line, attrs, children):
    """递归生成元素子树：起始块 + 子元素 + 结束块。"""
    out = bytearray(_build_start_element(name_index, line, attrs))
    for child in children:
        out += _serialize_element(*child)
    out += _build_end_element(name_index, line)
    return bytes(out)


def _apply_edits(data, edits):
    """按 (start, end, replacement) 列表重写整份文件，区间不许重叠。"""
    ordered = sorted(edits, key=lambda e: (e[0], e[1]))
    out = bytearray()
    pos = 0
    for start, end, replacement in ordered:
        if start < pos:
            raise AxmlError("编辑区间重叠 @%#x（上一段结束于 %#x）" % (start, pos))
        if end < start or end > len(data):
            raise AxmlError("编辑区间越界 @%#x..%#x" % (start, end))
        out += data[pos:start]
        out += replacement
        pos = end
    out += data[pos:]
    return bytes(out)


def _require(condition, message):
    if not condition:
        raise AxmlError(message)


# --------------------------------------------------------------------------
# 对外接口
# --------------------------------------------------------------------------

def edit_manifest(data, *, package, activity, strip_launcher_from):
    """把官方清单改造成 RARDS 形态，返回新的 AXML 字节串。

    参数
    ----
    data : bytes
        原始 ``AndroidManifest.xml``（二进制 AXML）内容。
    package : str
        新的包名，写进 ``<manifest package="...">``（只改这一个属性的值；
        Permission、meta-data 等处的旧包名保持不变）。
    activity : dict
        要插入的启动 Activity，键：

        * ``name``      —— 必需，完整类名，如 ``com.xuewu.xards.ModManagerActivity``；
        * ``label``     —— 必需，显示名，如 ``RARDS``。**写成 typeString**
          （dataType 0x03 指向字符串池），不是资源引用——与 RARDS 参考包一致；
        * ``exported``  —— 可选，默认 ``True``（dataType 0x12，true = 0xFFFFFFFF）；
        * ``theme``     —— 可选，资源 id。默认从 ``strip_launcher_from`` 那个
          Activity 的 ``android:theme`` 上原样抄（dataType 0x01）；
        * ``actions``   —— 可选，默认 ``["android.intent.action.MAIN"]``；
        * ``categories``—— 可选，默认 ``["android.intent.category.LAUNCHER"]``。
    strip_launcher_from : str
        被顶替的 Activity 的 ``android:name``（如
        ``com.epicgames.unreal.SplashActivity``）；它那个带 MAIN + LAUNCHER 的
        ``<intent-filter>`` 会被整块删除，其余属性不动。

    返回
    ----
    bytes
        新的 AXML 内容。除三处编辑外，原始字节与输入完全一致（可逐字节 diff）。

    异常
    ----
    AxmlError
        结构不支持、找不到目标元素/属性，或结果自检不通过时抛出。
    """
    _require(isinstance(data, (bytes, bytearray)), "data 必须是 bytes")
    _require(isinstance(package, str) and package, "package 不能为空")
    _require(isinstance(activity, dict), "activity 必须是 dict")
    _require(isinstance(strip_launcher_from, str) and strip_launcher_from,
             "strip_launcher_from 不能为空")

    activity_name = activity.get("name")
    activity_label = activity.get("label")
    _require(isinstance(activity_name, str) and activity_name,
             "activity['name'] 不能为空")
    _require(isinstance(activity_label, str) and activity_label,
             "activity['label'] 不能为空")
    exported = bool(activity.get("exported", True))
    actions = list(activity.get("actions") or [MAIN_ACTION])
    categories = list(activity.get("categories") or [LAUNCHER_CATEGORY])

    data = bytes(data)
    doc = parse(data)
    pool = doc.pool
    _require(doc.root.name == "manifest",
             "顶层元素不是 <manifest>，而是 <%s>" % doc.root.name)
    # 根块 size 声明整份文件长度；不一致说明文件被截断或尾部有多余数据，拒绝编辑
    _require(doc.root_size == len(data),
             "根块 size（%d）与文件长度（%d）不一致" % (doc.root_size, len(data)))

    # ---- 1. 找 <manifest> 的 package 属性 ----
    pkg_attr = doc.root.find_attr(name="package")
    _require(pkg_attr is not None, "<manifest> 上没有 package 属性")
    _require(pkg_attr.resid is None, "package 属性意外带了资源 id")

    # ---- 2. 找 <application> ----
    application = next(doc.root.iter_children("application"), None)
    _require(application is not None, "<manifest> 下没有 <application>")

    # ---- 3. 找被顶替的 Activity（读它的 theme） ----
    target_activity = None
    for element in doc.elements:
        if element.name != "activity":
            continue
        if element.android_string(pool, resid=ATTR_ID_NAME) == strip_launcher_from:
            target_activity = element
            break
    _require(target_activity is not None,
             "找不到 android:name=%r 的 <activity>" % strip_launcher_from)

    theme_attr = target_activity.find_attr(resid=ATTR_ID_THEME)
    _require(theme_attr is not None,
             "%s 没有 android:theme，无法确定新 Activity 的主题" % strip_launcher_from)
    theme_type = theme_attr.type
    theme_data = theme_attr.data
    if "theme" in activity and activity["theme"] is not None:
        theme_type, theme_data = TYPE_REFERENCE, int(activity["theme"])

    # ---- 4. 找要删掉的 intent-filter（MAIN + LAUNCHER） ----
    launcher_filter = None
    for intent_filter in target_activity.iter_children("intent-filter"):
        filter_actions = set()
        filter_categories = set()
        for child in intent_filter.children:
            value = child.android_string(pool, resid=ATTR_ID_NAME)
            if value is None:
                continue
            if child.name == "action":
                filter_actions.add(value)
            elif child.name == "category":
                filter_categories.add(value)
        if all(a in filter_actions for a in actions) and \
                all(c in filter_categories for c in categories):
            launcher_filter = intent_filter
            break
    _require(launcher_filter is not None,
             "%s 上找不到带 %s / %s 的 <intent-filter>"
             % (strip_launcher_from, " + ".join(actions), " + ".join(categories)))

    # ---- 5. 预备字符串：新值字符串 + 需要的名字下标 ----
    package_index = pool.add(package)
    activity_name_index = pool.add(activity_name)
    label_index = pool.add(activity_label)

    android_ns_index = pool.find(ANDROID_NS_URI)
    _require(android_ns_index >= 0,
             "字符串池里没有 android 命名空间 URI，无法给新元素挂 android: 属性")

    element_name_index = {}
    for tag in ("activity", "intent-filter", "action", "category"):
        element_name_index[tag] = pool.find(tag)
        # 元素名不是属性名，不参与资源映射；池里没有就只能新加（下标在池尾，安全）
        if element_name_index[tag] < 0:
            element_name_index[tag] = pool.add(tag)

    resmap_extra = []                   # 需要往资源映射尾部补 (下标, 资源 id)

    def ensure_attr_index(resid, fallback_name):
        """取属性名字符串下标；池/映射里没有就追加并登记资源映射扩展。"""
        index = doc.resmap_index(resid)
        if index >= 0:
            return index
        index = pool.add(fallback_name)
        # 属性名要能被 aapt2 认出是 android:xxx，必须满足 resmap[index] == resid，
        # 因此把映射数组补齐到 index 再追加这个 id（补齐位写 0，aapt2 视作无 id）。
        resmap_extra.append((index, resid))
        return index

    attr_theme_index = ensure_attr_index(ATTR_ID_THEME, "theme")
    attr_label_index = ensure_attr_index(ATTR_ID_LABEL, "label")
    attr_name_index = ensure_attr_index(ATTR_ID_NAME, "name")
    attr_exported_index = ensure_attr_index(ATTR_ID_EXPORTED, "exported")

    action_value_indexes = []
    for action in actions:
        index = pool.add(action)
        action_value_indexes.append((index, action))
    category_value_indexes = []
    for category in categories:
        index = pool.add(category)
        category_value_indexes.append((index, category))

    # ---- 6. 组装新 Activity 子树 ----
    base_line = application.line
    exported_value = NO_INDEX if exported else 0

    def string_attr(name_index, value_index):
        """typeString 属性：rawValue 也指向同一个字符串（aapt2 会打印 (Raw: ...)）。"""
        return (android_ns_index, name_index, value_index, TYPE_STRING, value_index)

    activity_attrs = [
        (android_ns_index, attr_theme_index, NO_INDEX, theme_type, theme_data),
        string_attr(attr_label_index, label_index),
        string_attr(attr_name_index, activity_name_index),
        (android_ns_index, attr_exported_index, NO_INDEX, TYPE_INT_BOOLEAN, exported_value),
    ]
    filter_children = []
    for index, action in action_value_indexes:
        filter_children.append((element_name_index["action"], base_line + 3,
                                [string_attr(attr_name_index, index)], []))
    for index, category in category_value_indexes:
        filter_children.append((element_name_index["category"], base_line + 4,
                                [string_attr(attr_name_index, index)], []))
    intent_filter = (element_name_index["intent-filter"], base_line + 2,
                     [], filter_children)
    new_activity = _serialize_element(element_name_index["activity"], base_line + 1,
                                      activity_attrs, [intent_filter])

    # ---- 7. 拼编辑区间 ----
    edits = []

    # 7a. 字符串池整体替换（新池更长，后面的块靠区间重排自动后移）
    edits.append((pool.start, pool.start + pool.size, pool.build()))

    # 7b. 资源映射：只在需要补 id 时替换（追加到尾部的同时把中间补 0）
    if resmap_extra:
        _require(doc.resmap_start > 0, "需要扩展属性名，但文件里没有资源映射块")
        new_resmap = list(doc.resmap) + [0] * (resmap_extra[-1][0] + 1 - len(doc.resmap))
        for index, resid in resmap_extra:
            new_resmap[index] = resid
        # 补齐位不能超过下标本身；上面按最大下标补齐，中间的空位就是 0
        body = struct.pack("<%dI" % len(new_resmap), *new_resmap)
        edits.append((doc.resmap_start, doc.resmap_start + doc.resmap_size,
                      struct.pack("<HHI", CHUNK_XML_RESOURCE_MAP, 8, 8 + len(body)) + body))

    # 7c. package 属性就地改写：rawValue / typedValue 都换成新字符串下标
    package_offset = pkg_attr.offset
    edits.append((package_offset + 8, package_offset + 20,
                  struct.pack("<I", package_index)
                  + struct.pack("<HBBI", 8, 0, TYPE_STRING, package_index)))

    # 7d. 新 Activity 插到 <application> 起始块之后 = application 的第一个子元素
    app_start_end = _chunk_end(data, application.start)
    edits.append((app_start_end, app_start_end, new_activity))

    # 7e. 删掉被顶替 Activity 的 intent-filter（起始块直到对应结束块结束）
    _require(launcher_filter.end is not None, "intent-filter 结束块缺失")
    edits.append((launcher_filter.start, launcher_filter.end, b""))

    result = _apply_edits(data, edits)

    # ---- 8. 修根块 size（元素尺寸都是相对的、扁平排列，改这一处就够） ----
    result = result[:4] + struct.pack("<I", len(result)) + result[8:]

    _verify_result(result, package, activity_name, activity_label,
                   strip_launcher_from, actions, categories, theme_type, theme_data)
    return result


def _chunk_end(data, offset):
    """取某个块（起始元素）在文件里的结束偏移：块头是 type u16 / hdr u16 / size u32。"""
    size = struct.unpack_from("<I", data, offset + 4)[0]
    return offset + size


def add_intent_filter(data, *, activity, actions, categories=(DEFAULT_CATEGORY,),
                      mime_types=(), schemes=()):
    """给已有的 ``<activity>`` 追加一个 ``<intent-filter>``（就地插入，其余字节不动）。

    用途：RARDS 的清单是注入出来的，只能看到 ``VIEW``（文件管理器「打开方式」）。
    要支持「分享到 RARDS」还得补一个带 ``SEND`` 的 filter。

    幂等：如果这个 Activity 上已经有带全部 ``actions`` 的 ``<intent-filter>``，
    直接返回原字节（重复出包不会越加越多）。

    Parameters
    ----------
    data : bytes
        原始 ``AndroidManifest.xml``。
    activity : str
        目标 Activity 的完整类名（``android:name``）。
    actions : sequence[str]
        要匹配的 action，例如 ``[SEND_ACTION]``。
    categories : sequence[str]
        默认 ``["android.intent.category.DEFAULT"]``；SEND 的接收方必须有它。
    mime_types : sequence[str]
        ``<data android:mimeType="...">`` 列表，例如 ``["*/*"]``。
    schemes : sequence[str]
        ``<data android:scheme="...">`` 列表，一般不用。

    Returns
    -------
    bytes
        新的 AXML 内容；没有变化时就是入参本身。
    """
    _require(isinstance(data, (bytes, bytearray)), "data 必须是 bytes")
    _require(isinstance(activity, str) and activity, "activity 不能为空")
    actions = [a for a in (actions or []) if a]
    _require(actions, "actions 不能为空")
    categories = [c for c in (categories or []) if c]
    # mime_types=None 表示「要求这个 filter 不带 mimeType」：文件管理器发的无类型 VIEW
    # 只匹配不带 mimeType 的 filter，带 */* 的反而匹配不上。
    require_no_mime = mime_types is None
    mime_types = [] if mime_types is None else [m for m in mime_types if m]
    schemes = [s for s in (schemes or []) if s]

    data = bytes(data)
    doc = parse(data)
    pool = doc.pool
    _require(doc.root.name == "manifest",
             "顶层元素不是 <manifest>，而是 <%s>" % doc.root.name)
    _require(doc.root_size == len(data),
             "根块 size（%d）与文件长度（%d）不一致" % (doc.root_size, len(data)))

    target = None
    for element in doc.elements:
        if element.name != "activity":
            continue
        if element.android_string(pool, resid=ATTR_ID_NAME) == activity:
            target = element
            break
    _require(target is not None, "找不到 android:name=%r 的 <activity>" % activity)

    # ---- 幂等检查：已经有带这些 action / category / data 的 filter 就不再插 ----
    def filter_summary(intent_filter):
        got_actions, got_categories, got_mimes, got_schemes = set(), set(), set(), set()
        for child in intent_filter.children:
            if child.name in ("action", "category"):
                value = child.android_string(pool, resid=ATTR_ID_NAME)
                if not value:
                    continue
                (got_actions if child.name == "action" else got_categories).add(value)
            elif child.name == "data":
                mime = child.android_string(pool, resid=ATTR_ID_MIME_TYPE)
                if mime:
                    got_mimes.add(mime)
                scheme = child.android_string(pool, resid=ATTR_ID_SCHEME)
                if scheme:
                    got_schemes.add(scheme)
        return got_actions, got_categories, got_mimes, got_schemes

    def summary_matches(summary):
        got_actions, got_categories, got_mimes, got_schemes = summary
        if not all(a in got_actions for a in actions):
            return False
        if categories and not all(c in got_categories for c in categories):
            return False
        if require_no_mime:
            if got_mimes:
                return False
        elif mime_types and not all(m in got_mimes for m in mime_types):
            return False
        if schemes and not all(s in got_schemes for s in schemes):
            return False
        return True

    for intent_filter in target.iter_children("intent-filter"):
        if summary_matches(filter_summary(intent_filter)):
            return data        # 已经有了，别重复加

    # ---- 准备字符串与属性名下标 ----
    android_ns_index = pool.find(ANDROID_NS_URI)
    _require(android_ns_index >= 0, "字符串池里没有 android 命名空间 URI")

    element_name_index = {}
    for tag in ("intent-filter", "action", "category", "data"):
        element_name_index[tag] = pool.find(tag)
        if element_name_index[tag] < 0:
            element_name_index[tag] = pool.add(tag)

    resmap_extra = []

    def ensure_attr_index(resid, fallback_name):
        index = doc.resmap_index(resid)
        if index >= 0:
            return index
        index = pool.add(fallback_name)
        resmap_extra.append((index, resid))
        return index

    attr_name_index = ensure_attr_index(ATTR_ID_NAME, "name")
    attr_mime_index = ensure_attr_index(ATTR_ID_MIME_TYPE, "mimeType")
    attr_scheme_index = ensure_attr_index(ATTR_ID_SCHEME, "scheme") if schemes else None

    def string_attr(name_index, value_index):
        return (android_ns_index, name_index, value_index, TYPE_STRING, value_index)

    action_pairs = [(pool.add(value), value) for value in actions]
    category_pairs = [(pool.add(value), value) for value in categories]
    mime_pairs = [(pool.add(value), value) for value in mime_types]
    scheme_pairs = [(pool.add(value), value) for value in schemes]

    # ---- 组装 <intent-filter> ----
    base_line = target.line + 1
    children = []
    for index, _value in action_pairs:
        children.append((element_name_index["action"], base_line + 2,
                         [string_attr(attr_name_index, index)], []))
    for index, _value in category_pairs:
        children.append((element_name_index["category"], base_line + 3,
                         [string_attr(attr_name_index, index)], []))
    for index, _value in mime_pairs:
        children.append((element_name_index["data"], base_line + 4,
                         [string_attr(attr_mime_index, index)], []))
    for index, _value in scheme_pairs:
        children.append((element_name_index["data"], base_line + 4,
                         [string_attr(attr_scheme_index, index)], []))
    new_filter = _serialize_element(element_name_index["intent-filter"], base_line,
                                    [], children)

    # ---- 拼编辑区间 ----
    edits = [(pool.start, pool.start + pool.size, pool.build())]

    if resmap_extra:
        _require(doc.resmap_start > 0, "需要扩展属性名，但文件里没有资源映射块")
        new_resmap = list(doc.resmap) + [0] * (resmap_extra[-1][0] + 1 - len(doc.resmap))
        for index, resid in resmap_extra:
            new_resmap[index] = resid
        body = struct.pack("<%dI" % len(new_resmap), *new_resmap)
        edits.append((doc.resmap_start, doc.resmap_start + doc.resmap_size,
                      struct.pack("<HHI", CHUNK_XML_RESOURCE_MAP, 8, 8 + len(body)) + body))

    # 插到 Activity 的最后一个子元素之后（没有子元素就插在起始块之后）
    insert_at = target.children[-1].end if target.children else _chunk_end(data, target.start)
    edits.append((insert_at, insert_at, new_filter))

    result = _apply_edits(data, edits)
    result = result[:4] + struct.pack("<I", len(result)) + result[8:]

    # ---- 自检 ----
    check = parse(result)
    _require(len(result) == check.root_size, "根块 size 与文件长度不一致")
    found = None
    for element in check.elements:
        if element.name != "activity":
            continue
        if element.android_string(check.pool, resid=ATTR_ID_NAME) != activity:
            continue
        for intent_filter in element.iter_children("intent-filter"):
            if summary_matches(filter_summary(intent_filter)):
                found = intent_filter
                break
    _require(found is not None, "自检失败：没有插进 intent-filter")
    return result


# --------------------------------------------------------------------------
# 组件属性 / 新组件（P0-1 拆进程用）
# --------------------------------------------------------------------------

def _find_named_element(doc, pool, tag, name):
    """按 ``tag`` + ``android:name`` 找组件元素（activity / service / receiver）。"""
    for element in doc.elements:
        if element.name != tag:
            continue
        if element.android_string(pool, resid=ATTR_ID_NAME) == name:
            return element
    return None


def _find_element(doc, pool, tag, name):
    """按标签找元素；给了 name 就再按 android:name 过滤，没给就取第一个。"""
    if name is not None:
        return _find_named_element(doc, pool, tag, name)
    for element in doc.elements:
        if element.name == tag:
            return element
    return None


class _ManifestEditor(object):
    """改清单的公共脚手架：池 / 资源映射的尾部追加、编辑区间、收尾自检。

    只用「替换一个区间 + 在某个位置插入」两种编辑；所有区间都按**原始**偏移算，
    最后一次性应用，所以改了前面（字符串池）不会让后面算出来的偏移失效。
    """

    def __init__(self, data):
        _require(isinstance(data, (bytes, bytearray)), "data 必须是 bytes")
        self.data = bytes(data)
        self.doc = parse(self.data)
        self.pool = self.doc.pool
        _require(self.doc.root_size == len(self.data),
                 "根块 size（%d）与文件长度（%d）不一致"
                 % (self.doc.root_size, len(self.data)))
        self.edits = []
        self.resmap_extra = []          # [(池下标, 资源 id)]

    def attr_name_index(self, name):
        """android 属性名 → 池下标；池/资源映射里没有就往尾部补（老下标不动）。"""
        resid = ANDROID_ATTR_IDS.get(name)
        if resid is None:
            raise AxmlError("不认识的 android 属性：%r（可用：%s）"
                            % (name, ", ".join(sorted(ANDROID_ATTR_IDS))))
        index = self.doc.resmap_index(resid)
        if index >= 0:
            return index
        index = self.pool.add(name)
        self.resmap_extra.append((index, resid))
        return index

    def attr_tuple(self, name, value):
        """Python 值 → (ns, 属性名下标, raw, type, data)。

        支持 ``str``（池内字符串，dataType 0x03）、``bool``（0x12）、
        ``int``（资源引用，0x01，如 ``0x7f0d0121``）、
        ``("int", n)``（普通整数，0x10，比如 ``android:configChanges`` 的位掩码）。
        """
        name_index = self.attr_name_index(name)
        ns = self.pool.find(ANDROID_NS_URI)
        _require(ns >= 0, "字符串池里没有 android 命名空间 URI，无法挂 android: 属性")
        if isinstance(value, bool):
            return (ns, name_index, NO_INDEX, TYPE_INT_BOOLEAN,
                    0xFFFFFFFF if value else 0)
        if isinstance(value, str):
            index = self.pool.add(value)
            return (ns, name_index, index, TYPE_STRING, index)
        if isinstance(value, tuple) and len(value) == 2 and value[0] == "int":
            return (ns, name_index, NO_INDEX, TYPE_INT_DEC, int(value[1]))
        if isinstance(value, int):
            return (ns, name_index, NO_INDEX, TYPE_REFERENCE, value)
        raise AxmlError("属性 %s 的值类型不支持：%r" % (name, value))

    def finish(self, verify):
        """补上池 / 资源映射编辑，应用，修根块 size，再跑自检。"""
        if self.pool.added:
            self.edits.append((self.pool.start, self.pool.start + self.pool.size,
                               self.pool.build()))
        if self.resmap_extra:
            _require(self.doc.resmap_start > 0, "需要扩展属性名，但文件里没有资源映射块")
            size = max(len(self.doc.resmap),
                       max(index for index, _ in self.resmap_extra) + 1)
            new_resmap = list(self.doc.resmap) + [0] * (size - len(self.doc.resmap))
            for index, resid in self.resmap_extra:
                new_resmap[index] = resid
            body = struct.pack("<%dI" % len(new_resmap), *new_resmap)
            self.edits.append((self.doc.resmap_start,
                               self.doc.resmap_start + self.doc.resmap_size,
                               struct.pack("<HHI", CHUNK_XML_RESOURCE_MAP, 8,
                                           8 + len(body)) + body))
        result = _apply_edits(self.data, self.edits)
        result = result[:4] + struct.pack("<I", len(result)) + result[8:]
        verify(result)
        return result


def set_activity_attrs(data, *, activity=None, attrs, tag="activity"):
    """给已有的 ``<activity android:name=…>`` 加 / 改属性，返回新的 AXML 字节。

    用途：启动器要挪进独立进程（``android:process=":launcher"``）这类小改动。
    只重写目标元素的起始块，其它字节原样保留；字符串池与资源映射按需尾部追加。

    Parameters
    ----------
    data : bytes
        原始 ``AndroidManifest.xml``。
    activity : str or None
        目标组件的 ``android:name``（完整类名）。``None`` 表示「这个标签下的第一个元素」，
        用来改 ``<application>`` 这种没有 ``android:name`` 的元素。
    attrs : dict[str, str | bool | int]
        ``{属性名: 值}``；属性名必须是 :data:`ANDROID_ATTR_IDS` 里有的。
        字符串值写进池（typeString），``True`` / ``False`` 写成布尔，
        整数按资源引用（``@0x7f…``）写。同名的老属性会被替换，新属性追加在尾部。
    tag : str
        组件标签，默认 ``"activity"``；``service`` / ``receiver`` 同样适用。

    Returns
    -------
    bytes
        新的 AXML；目标元素的新属性已就位，且自检通过（否则抛 :class:`AxmlError`）。
    """
    _require(isinstance(attrs, dict) and attrs, "attrs 不能为空")
    for name in attrs:
        _require(name in ANDROID_ATTR_IDS, "不认识的 android 属性：%r" % (name,))

    editor = _ManifestEditor(data)
    element = _find_element(editor.doc, editor.pool, tag, activity)
    _require(element is not None, "找不到 <%s%s>"
             % (tag, "" if activity is None else " android:name=%r" % activity))

    replaced = set(ANDROID_ATTR_IDS[name] for name in attrs)
    merged = [(a.ns, a.name_index, a.raw, a.type, a.data)
              for a in element.attrs if a.resid not in replaced]
    merged += [editor.attr_tuple(name, value) for name, value in attrs.items()]
    old_end = _chunk_end(editor.data, element.start)
    editor.edits.append((element.start, old_end,
                         _build_start_element(element.name_index, element.line, merged)))

    def verify(result):
        doc = parse(result)
        _require(len(result) == doc.root_size, "自检失败：根块 size 与文件长度不一致")
        got = _find_element(doc, doc.pool, tag, activity)
        _require(got is not None, "自检失败：改完找不到 <%s>" % tag)
        _require(len(got.children) == len(element.children),
                 "自检失败：子元素数量变了（%d → %d）"
                 % (len(element.children), len(got.children)))
        for name, value in attrs.items():
            attr = got.find_attr(resid=ANDROID_ATTR_IDS[name])
            _require(attr is not None, "自检失败：%s 没写进去" % name)
            if isinstance(value, bool):
                _require(attr.type == TYPE_INT_BOOLEAN and bool(attr.data) == value,
                         "自检失败：%s 的布尔值不对" % name)
            elif isinstance(value, str):
                _require(attr.type == TYPE_STRING and doc.pool.get(attr.data) == value,
                         "自检失败：%s 的字符串值不对" % name)
            elif isinstance(value, tuple) and value and value[0] == "int":
                _require(attr.type == TYPE_INT_DEC and attr.data == int(value[1]),
                         "自检失败：%s 的整数值不对" % name)
            else:
                _require(attr.type == TYPE_REFERENCE and attr.data == value,
                         "自检失败：%s 的引用值不对" % name)

    return editor.finish(verify)


def add_activity(data, *, activity, attrs=None):
    """在 ``<application>`` 下插入一个新的 ``<activity>``（不带 intent-filter）。

    用途：拆进程后需要一个新的「游戏进程入口」Activity
    （``com.xuewu.xards.BootstrapActivity``），它只在应用内部被显式启动。

    幂等：清单里已经有同名 activity 时原样返回输入字节。

    Parameters
    ----------
    data : bytes
        原始 ``AndroidManifest.xml``。
    activity : str
        新 Activity 的完整类名（会写成 ``android:name``）。
    attrs : dict[str, str | bool | int], optional
        额外属性，取值规则同 :func:`set_activity_attrs`（``name`` 由参数给，别重复）。

    Returns
    -------
    bytes
        新的 AXML；新 Activity 是 ``<application>`` 的第一个子元素。
    """
    _require(isinstance(activity, str) and activity, "activity 不能为空")
    values = dict(attrs or {})
    values.pop("name", None)
    for name in values:
        _require(name in ANDROID_ATTR_IDS, "不认识的 android 属性：%r" % (name,))

    editor = _ManifestEditor(data)
    doc, pool = editor.doc, editor.pool
    application = next(doc.root.iter_children("application"), None)
    _require(application is not None, "<manifest> 下没有 <application>")
    if _find_named_element(doc, pool, "activity", activity) is not None:
        return editor.data                       # 已经有了，什么都不做

    tag_index = pool.find("activity")
    if tag_index < 0:
        tag_index = pool.add("activity")
    tuples = [editor.attr_tuple("name", activity)]
    tuples += [editor.attr_tuple(name, value) for name, value in values.items()]
    new_activity = _serialize_element(tag_index, application.line, tuples, [])
    insert_at = _chunk_end(editor.data, application.start)
    editor.edits.append((insert_at, insert_at, new_activity))

    def verify(result):
        doc2 = parse(result)
        _require(len(result) == doc2.root_size, "自检失败：根块 size 与文件长度不一致")
        got = _find_named_element(doc2, doc2.pool, "activity", activity)
        _require(got is not None, "自检失败：新 Activity 没插进去")
        _require(got.parent is not None and got.parent.name == "application",
                 "自检失败：新 Activity 不在 <application> 下")
        _require(not got.children, "自检失败：新 Activity 不该有子元素")
        _require(len(application.children) + 1
                 == len(next(doc2.root.iter_children("application")).children),
                 "自检失败：<application> 的子元素数量不对")
        for name, value in values.items():
            attr = got.find_attr(resid=ANDROID_ATTR_IDS[name])
            _require(attr is not None, "自检失败：%s 没写进去" % name)
            if isinstance(value, bool):
                _require(attr.type == TYPE_INT_BOOLEAN and bool(attr.data) == value,
                         "自检失败：%s 的布尔值不对" % name)
            elif isinstance(value, str):
                _require(attr.type == TYPE_STRING and doc2.pool.get(attr.data) == value,
                         "自检失败：%s 的字符串值不对" % name)
            elif isinstance(value, tuple) and value and value[0] == "int":
                _require(attr.type == TYPE_INT_DEC and attr.data == int(value[1]),
                         "自检失败：%s 的整数值不对" % name)
            else:
                _require(attr.type == TYPE_REFERENCE and attr.data == value,
                         "自检失败：%s 的引用值不对" % name)

    return editor.finish(verify)


def add_permission(data, *, permission):
    """在 ``<application>`` 之前插入一条 ``<uses-permission android:name=…>``。

    用途：端内更新要用 ``PackageInstaller`` 装新包，清单里必须有
    ``android.permission.REQUEST_INSTALL_PACKAGES``；官方包里没有，得自己补。
    插在 ``<application>`` 前面（和其它 uses-permission 挨着），不破坏原有顺序。

    幂等：已经有同名权限时原样返回输入字节。

    Parameters
    ----------
    data : bytes
        原始 ``AndroidManifest.xml``。
    permission : str
        完整权限名，如 ``android.permission.REQUEST_INSTALL_PACKAGES``。

    Returns
    -------
    bytes
        新的 AXML；插入后的清单会重新解析并自检。
    """
    _require(isinstance(permission, str) and permission, "permission 不能为空")

    editor = _ManifestEditor(data)
    doc, pool = editor.doc, editor.pool
    for element in doc.elements:
        if element.name == "uses-permission" \
                and element.android_string(pool, resid=ATTR_ID_NAME) == permission:
            return editor.data                       # 已经有了

    application = next(doc.root.iter_children("application"), None)
    _require(application is not None, "<manifest> 下没有 <application>")
    tag_index = pool.find("uses-permission")
    if tag_index < 0:
        tag_index = pool.add("uses-permission")

    tuples = [editor.attr_tuple("name", permission)]
    block = (_build_start_element(tag_index, application.line, tuples)
             + _build_end_element(tag_index, application.line))
    insert_at = application.start
    editor.edits.append((insert_at, insert_at, block))

    def verify(result):
        doc2 = parse(result)
        _require(len(result) == doc2.root_size, "自检失败：根块 size 与文件长度不一致")
        found = False
        for element in doc2.elements:
            if element.name == "uses-permission" \
                    and element.android_string(doc2.pool, resid=ATTR_ID_NAME) == permission:
                found = True
                break
        _require(found, "自检失败：权限没插进去")

    return editor.finish(verify)


def replace_strings(data, mapping):
    """把字符串池里「值等于 mapping 的键」的字符串换成新值，返回新的 AXML 字节。

    下标不变，所以所有引用（属性值、元素名、命名空间）都自动跟着改 —— 这正是
    「改包名以后要跟着包名走的那些字符串」需要的：权限名、provider authority
    必须改（否则和官方原包同装会 `INSTALL_FAILED_DUPLICATE_PERMISSION` /
    `DUPLICATE_PROVIDER_AUTHORITY`），而 Activity / Service 的**类名不能动**
    （dex 里的类名没变，改了就是 `ClassNotFoundException`）—— 调用方用
    :func:`component_class_names` 把类名挑出来排除即可。

    Parameters
    ----------
    data : bytes
        原始 ``AndroidManifest.xml``。
    mapping : dict[str, str]
        ``{老字符串: 新字符串}``。池里没有这个值时什么也不做（幂等）。

    Returns
    -------
    bytes
        新的 AXML；一个都没命中时原样返回。
    """
    _require(isinstance(mapping, dict) and mapping, "mapping 不能为空")
    data = bytes(data)
    doc = parse(data)
    pool = doc.pool

    hits = []
    for index, value in enumerate(pool.strings):
        if value in mapping:
            hits.append((index, value, mapping[value]))
    if not hits:
        return data

    for index, _old, new in hits:
        pool.set(index, new)
    result = _apply_edits(data, [(pool.start, pool.start + pool.size, pool.build())])
    result = result[:4] + struct.pack("<I", len(result)) + result[8:]

    check = parse(result)
    _require(len(result) == check.root_size, "自检失败：根块 size 与文件长度不一致")
    _require(len(check.pool.strings) == len(doc.pool.strings),
             "自检失败：字符串数量变了（%d → %d）"
             % (len(doc.pool.strings), len(check.pool.strings)))
    for index, _old, new in hits:
        got = check.pool.get(index)
        _require(got == new, "自检失败：下标 %d 应为 %r，实际 %r" % (index, new, got))
    return result


def component_class_names(data):
    """清单里所有 ``<activity/service/receiver/provider android:name>`` 的类名集合。

    这些字符串是 dex 里的类名，改包名时**不能**跟着改。
    """
    doc = parse(data)
    names = set()
    for element in doc.elements:
        if element.name not in ("activity", "service", "receiver", "provider"):
            continue
        value = element.android_string(doc.pool, resid=ATTR_ID_NAME)
        if value:
            names.add(value)
    return names


def _verify_result(result, package, activity_name, activity_label,
                   strip_launcher_from, actions, categories, theme_type, theme_data):
    """把产物重新解析一遍，逐条核对三处编辑（自检，失败直接抛异常）。"""
    doc = parse(result)
    pool = doc.pool
    _require(len(result) == doc.root_size, "根块 size 与文件长度不一致")

    # 1) 包名
    pkg_attr = doc.root.find_attr(name="package")
    _require(pkg_attr is not None and pkg_attr.type == TYPE_STRING
             and pool.get(pkg_attr.data) == package, "自检失败：package 未改写")

    # 2) 新 Activity 必须是 <application> 的第一个子元素，且带 theme/label/exported
    application = next(doc.root.iter_children("application"), None)
    _require(application is not None, "自检失败：<application> 丢了")
    _require(application.children and
             application.children[0].android_string(pool, resid=ATTR_ID_NAME) == activity_name,
             "自检失败：新 Activity 不在 <application> 第一位")

    new_activity = application.children[0]
    _require(new_activity.name == "activity", "自检失败：第一个子元素不是 <activity>")
    theme_attr = new_activity.find_attr(resid=ATTR_ID_THEME)
    _require(theme_attr is not None and theme_attr.type == theme_type
             and theme_attr.data == theme_data, "自检失败：theme 不对")
    label_attr = new_activity.find_attr(resid=ATTR_ID_LABEL)
    _require(label_attr is not None and label_attr.type == TYPE_STRING
             and pool.get(label_attr.data) == activity_label,
             "自检失败：label 不是字符串或值不对")
    exported_attr = new_activity.find_attr(resid=ATTR_ID_EXPORTED)
    _require(exported_attr is not None and exported_attr.type == TYPE_INT_BOOLEAN,
             "自检失败：exported 不对")

    found_filter = False
    for intent_filter in new_activity.iter_children("intent-filter"):
        got_actions = set()
        got_categories = set()
        for child in intent_filter.children:
            value = child.android_string(pool, resid=ATTR_ID_NAME)
            if value is None:
                continue
            if child.name == "action":
                got_actions.add(value)
            elif child.name == "category":
                got_categories.add(value)
        if all(a in got_actions for a in actions) and \
                all(c in got_categories for c in categories):
            found_filter = True
    _require(found_filter, "自检失败：新 Activity 没有 MAIN/LAUNCHER intent-filter")

    # 3) 被顶替的 Activity 不许再带 MAIN/LAUNCHER
    for element in doc.elements:
        if element.name != "activity":
            continue
        if element.android_string(pool, resid=ATTR_ID_NAME) != strip_launcher_from:
            continue
        for intent_filter in element.iter_children("intent-filter"):
            for child in intent_filter.children:
                value = child.android_string(pool, resid=ATTR_ID_NAME)
                if child.name == "action" and value in actions:
                    raise AxmlError("自检失败：%s 上还有 %s"
                                    % (strip_launcher_from, value))


# --------------------------------------------------------------------------
# 调试用：把 AXML 打成 aapt2 dump xmltree 风格的可读文本
# --------------------------------------------------------------------------

def dump(data):
    """返回可读的树状文本（调试用，不依赖 aapt2）。"""
    doc = parse(data)
    pool = doc.pool
    lines = []

    def hexval(v):
        return "%#010x" % v

    for element in doc.elements:
        indent = "  " * element.depth
        lines.append("%sE: %s (line=%d) @%#x" % (indent, element.name, element.line,
                                                 element.start))
        for attr in element.attrs:
            if attr.resid is not None:
                prefix = "android:%s(%s)" % (attr.name, hexval(attr.resid))
            elif attr.ns != NO_INDEX:
                prefix = "{%s}%s" % (pool.get(attr.ns), attr.name)
            else:
                prefix = attr.name
            if attr.type == TYPE_STRING:
                text = '"%s" (Raw: "%s")' % (pool.get(attr.data),
                                             pool.get(attr.raw) if attr.raw != NO_INDEX else "")
            elif attr.type == TYPE_REFERENCE:
                text = "@%s" % hexval(attr.data)
            elif attr.type == TYPE_INT_BOOLEAN:
                text = "true" if attr.data else "false"
            elif attr.type == TYPE_INT_HEX:
                text = hexval(attr.data)
            else:
                text = str(attr.data)
            lines.append("%s  A: %s=%s" % (indent, prefix, text))
    return "\n".join(lines)


# --------------------------------------------------------------------------
# 简易 CLI（手工验证用，不参与自测）
# --------------------------------------------------------------------------

def _main(argv=None):
    import argparse

    parser = argparse.ArgumentParser(description="二进制 AndroidManifest.xml 查看/编辑")
    sub = parser.add_subparsers(dest="command", required=True)
    p_dump = sub.add_parser("dump", help="打印元素树")
    p_dump.add_argument("manifest")
    p_edit = sub.add_parser("edit", help="改造成 RARDS 形态")
    p_edit.add_argument("src")
    p_edit.add_argument("out")
    p_edit.add_argument("--package", required=True)
    p_edit.add_argument("--activity-name", required=True)
    p_edit.add_argument("--label", required=True)
    p_edit.add_argument("--strip-launcher-from", required=True)
    p_filter = sub.add_parser("add-filter", help="给 Activity 补一个 intent-filter")
    p_filter.add_argument("src")
    p_filter.add_argument("out")
    p_filter.add_argument("--activity", required=True)
    p_filter.add_argument("--action", action="append", required=True)
    p_filter.add_argument("--category", action="append")
    p_filter.add_argument("--mime", action="append")
    args = parser.parse_args(argv)

    if args.command == "dump":
        with open(args.manifest, "rb") as fh:
            print(dump(fh.read()))
        return 0

    with open(args.src, "rb") as fh:
        data = fh.read()
    if args.command == "add-filter":
        result = add_intent_filter(data, activity=args.activity, actions=args.action,
                                   categories=args.category or (DEFAULT_CATEGORY,),
                                   mime_types=args.mime or ())
        with open(args.out, "wb") as fh:
            fh.write(result)
        print("%s → %s：%d → %d 字节%s"
              % (args.src, args.out, len(data), len(result),
                 "（已经有这个 filter，未改动）" if result == data else ""))
        return 0

    result = edit_manifest(data, package=args.package,
                           activity={"name": args.activity_name, "label": args.label},
                           strip_launcher_from=args.strip_launcher_from)
    with open(args.out, "wb") as fh:
        fh.write(result)
    print("%s → %s：%d → %d 字节" % (args.src, args.out, len(data), len(result)))
    return 0


if __name__ == "__main__":
    raise SystemExit(_main())
