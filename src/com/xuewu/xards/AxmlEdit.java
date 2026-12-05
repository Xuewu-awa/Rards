package com.xuewu.xards;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 二进制 AndroidManifest.xml（AXML）编辑器 —— {@code tools/axml.py} 的 Java 移植。
 *
 * <p>手机端要「不连电脑也能换新官方包」（PLAN 里的 P0-3），第一步就是把桌面脚本
 * {@code tools/inject.py} + {@code tools/patch-manifest.py} 的逻辑搬进 APK。清单是
 * 二进制的（编译过的 AXML），改它不能用 DOM，所以这个类就是 axml.py 的等价实现：
 * 同一套块解析、同一套区间编辑、同一套自检，产物和桌面流水线**逐字节同序**，
 * 出问题两边可以对着 diff。
 *
 * <p><b>实现策略</b>：按块切分 + 局部字节替换，不做「整体反序列化再重建」。
 * 这样除了真正被编辑的区间之外，原始字节（字符串池里字符串的原有编码、未知块、
 * 命名空间块、行号、style 池等）全部原样保留，不会出现「重排后 aapt2 能读但内容
 * 变味」的问题。为此只用三种区间操作：
 * <ul>
 *   <li>替换字符串池块（要往里追加新字符串时重建；只在池尾追加时保留原数据区）；</li>
 *   <li>在某个块之后/之前插入新区块（新 Activity、intent-filter、uses-permission）；</li>
 *   <li>删除一段连续块（SplashActivity 的 MAIN/LAUNCHER intent-filter）。</li>
 * </ul>
 *
 * <p>AXML 的块都是「相对自己块的 size」，元素之间是**扁平**排列（没有父子 size
 * 嵌套），所以插入/删除之后只有根块（0x0003）的 size 和字符串池内部的
 * stringsStart/offsets 需要重算；所有基于字符串池下标的引用（元素名、属性名、
 * 命名空间、字符串值）都不受「追加发生在池尾」的影响。
 *
 * <p>AXML 结构备忘（全部小端）：
 * <ul>
 *   <li>根块 {@code 0x0003} XML：type u16 / headerSize u16 / size u32，size 就是整份文件长度；</li>
 *   <li>字符串池 {@code 0x0001}：headerSize=28，之后 stringCount/styleCount/flags/
 *       stringsStart/stylesStart 各 u32；紧随其后是 stringCount 个 u32 偏移
 *       （相对 stringsStart），styleCount 个 u32 偏移，然后是字符串数据、style 数据。
 *       flags 的 0x100 位表示 UTF-8（否则 UTF-16LE）。UTF-16 池每个字符串是
 *       「u16 长度 + 数据 + 0x0000」；UTF-8 池则是「UTF-16 长度 + UTF-8 长度 +
 *       数据 + 0x00」，两个长度各自 1~2 字节（高位为 1 表示 2 字节）；</li>
 *   <li>资源映射 {@code 0x0180}：u32 数组，与字符串池前 N 项并行，[i] 是第 i 个字符串
 *       对应的资源 id。aapt2 用它决定属性名是 {@code android:xxx} 还是普通属性；</li>
 *   <li>起始元素 {@code 0x0102}：lineNumber u32 / comment u32 / ns u32 / name u32，
 *       然后 attributeStart u16（相对本块起始 + 16，通常 20）/ attributeSize u16（20）/
 *       attributeCount u16 / idIndex u16 / classIndex u16 / styleIndex u16，之后是属性数组。
 *       每个属性 20 字节：ns u32 / name u32 / rawValue u32（-1 表示没有）/
 *       typedValue{size u16=8, res0 u8, dataType u8, data u32}；</li>
 *   <li>结束元素 {@code 0x0103}：lineNumber u32 / comment u32 / ns u32 / name u32，共 24 字节。</li>
 * </ul>
 *
 * <p><b>已知限制</b>（与 axml.py 一致，读代码时请注意）：
 * <ul>
 *   <li>不新建/不删除命名空间块；新元素只能落在文件里**已有**的命名空间之下；</li>
 *   <li>只认 UTF-8 / UTF-16LE 两种字符串编码（AXML 规范之内也就这两种）；</li>
 *   <li>不重写 {@code android:name} 里的包名（Permission、meta-data 里的旧包名会原样
 *       保留），跟着包名改字符串由调用方用 {@link #replaceStrings} 显式点名；</li>
 *   <li>不解压/不重建 resources.arsc；包名与 arsc 不一致时由调用方负责。</li>
 * </ul>
 *
 * <p><b>线程</b>：全部是静态方法，不持有可变全局状态，可以随意并发调用。
 *
 * <p><b>错误</b>：任何结构不符合预期（块越界、元素不闭合、结束标签对不上、
 * 根块 size 与文件长度不一致、自检不通过……）都抛 {@link IOException}，消息是
 * 中文且带偏移量，便于在手机日志里定位；**宁可失败，也不产出坏包**。
 */
final class AxmlEdit {

    // ------------------------------------------------------------------
    // 常量（与 axml.py 一一对应）
    // ------------------------------------------------------------------

    /** 字符串池 */
    private static final int CHUNK_STRING_POOL = 0x0001;
    /** 资源表（只可能出现在 resources.arsc 里） */
    private static final int CHUNK_TABLE = 0x0002;
    /** 根块 */
    private static final int CHUNK_XML = 0x0003;
    /** xmlns:xxx="..." */
    private static final int CHUNK_XML_START_NAMESPACE = 0x0100;
    /** </xmlns> */
    private static final int CHUNK_XML_END_NAMESPACE = 0x0101;
    /** <tag ...> */
    private static final int CHUNK_XML_START_ELEMENT = 0x0102;
    /** </tag> */
    private static final int CHUNK_XML_END_ELEMENT = 0x0103;
    /** 文本节点 */
    private static final int CHUNK_XML_CDATA = 0x0104;
    /** 属性名 → 资源 id */
    private static final int CHUNK_XML_RESOURCE_MAP = 0x0180;

    /** 「没有」：ns / name / rawValue 等字段的空值（u32 的 0xFFFFFFFF，按 int 读就是 -1） */
    private static final int NO_INDEX = 0xFFFFFFFF;

    private static final int TYPE_NULL = 0x00;
    /** @0x7f0d0120 这种资源引用 */
    private static final int TYPE_REFERENCE = 0x01;
    /** ?attr/xxx */
    private static final int TYPE_ATTRIBUTE = 0x02;
    /** 指向字符串池的字符串 */
    private static final int TYPE_STRING = 0x03;
    private static final int TYPE_INT_DEC = 0x10;
    private static final int TYPE_INT_HEX = 0x11;
    /** true/false，data 只有 0 / 0xFFFFFFFF */
    private static final int TYPE_INT_BOOLEAN = 0x12;

    private static final String ANDROID_NS_URI = "http://schemas.android.com/apk/res/android";

    // 我们用到的 android 属性 id（frameworks/base 里 public.xml 的固定值）
    private static final int ATTR_ID_THEME = 0x01010000;
    private static final int ATTR_ID_LABEL = 0x01010001;
    private static final int ATTR_ID_NAME = 0x01010003;
    private static final int ATTR_ID_ENABLED = 0x0101000e;
    private static final int ATTR_ID_DEBUGGABLE = 0x0101000f;
    private static final int ATTR_ID_EXPORTED = 0x01010010;
    private static final int ATTR_ID_PROCESS = 0x01010011;
    private static final int ATTR_ID_LAUNCH_MODE = 0x0101001d;
    private static final int ATTR_ID_SCREEN_ORIENTATION = 0x0101001e;
    private static final int ATTR_ID_CONFIG_CHANGES = 0x0101001f;
    private static final int ATTR_ID_MIME_TYPE = 0x01010026;
    private static final int ATTR_ID_SCHEME = 0x01010027;
    private static final int ATTR_ID_NO_HISTORY = 0x0101022d;

    /** 改属性时用的「属性名 → 资源 id」表（调用方只写名字，id 由这里查） */
    private static final Map<String, Integer> ANDROID_ATTR_IDS;

    static {
        Map<String, Integer> ids = new HashMap<>();
        ids.put("theme", ATTR_ID_THEME);
        ids.put("label", ATTR_ID_LABEL);
        ids.put("name", ATTR_ID_NAME);
        ids.put("enabled", ATTR_ID_ENABLED);
        ids.put("debuggable", ATTR_ID_DEBUGGABLE);
        ids.put("exported", ATTR_ID_EXPORTED);
        ids.put("process", ATTR_ID_PROCESS);
        ids.put("launchMode", ATTR_ID_LAUNCH_MODE);
        ids.put("screenOrientation", ATTR_ID_SCREEN_ORIENTATION);
        ids.put("configChanges", ATTR_ID_CONFIG_CHANGES);
        ids.put("noHistory", ATTR_ID_NO_HISTORY);
        ANDROID_ATTR_IDS = Collections.unmodifiableMap(ids);
    }

    // 新启动 Activity 的固定取值
    private static final String MAIN_ACTION = "android.intent.action.MAIN";
    private static final String VIEW_ACTION = "android.intent.action.VIEW";
    private static final String BROWSABLE_CATEGORY = "android.intent.category.BROWSABLE";
    private static final String LAUNCHER_CATEGORY = "android.intent.category.LAUNCHER";
    private static final String DEFAULT_CATEGORY = "android.intent.category.DEFAULT";
    private static final String SEND_ACTION = "android.intent.action.SEND";

    // 起始元素块里 attrExt 部分的固定长度：ns(4) + name(4) + 6 个 u16
    private static final int ATTR_EXT_SIZE = 20;
    /** 单个属性 20 字节 */
    private static final int ATTR_SIZE = 20;
    /** 起始/结束元素块的公共头（type/headerSize/size/line/comment） */
    private static final int ELEMENT_HEADER = 16;
    private static final int STRING_POOL_HEADER = 28;

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final char[] HEX_DIGITS = "0123456789abcdef".toCharArray();
    private static final byte[] EMPTY_BYTES = new byte[0];

    private AxmlEdit() {
        // 纯工具类，不实例化
    }

    // ------------------------------------------------------------------
    // 对外接口
    // ------------------------------------------------------------------

    /**
     * 把一个资源 id 包成「@0x7f0d0120 这种引用」的取值，供
     * {@link #setActivityAttrs} / {@link #addActivity} 的 attrs 使用。
     *
     * <p>为什么要包一层：{@link Integer} 在这个 API 里表示「十进制整数」
     * （dataType 0x10），不是资源引用；axml.py 里 int 表示引用，搬到 Java 后
     * 用包装类把两者分开，读代码时不会混。
     */
    static Object ref(int resid) {
        return new RefValue(resid);
    }

    /**
     * 把官方清单改造成 RARDS 形态（{@code axml.edit_manifest} 的移植）。
     *
     * <p>做三件事，其余字节一个不动：
     * <ol>
     *   <li>把 {@code <manifest package="...">} 的值改成 {@code pkg}（只改这一个属性，
     *       Permission / meta-data 里的旧包名保持原样，要改请另行调
     *       {@link #replaceStrings}）；</li>
     *   <li>在 {@code <application>} 的**第一个子元素**位置插入一个新 {@code <activity>}：
     *       {@code android:name=activity}、{@code android:label=label}（写成 typeString，
     *       不是资源引用）、{@code android:exported=true}、{@code android:theme} 直接抄
     *       {@code stripLauncherFrom} 那个 Activity 的（type + data 都抄），
     *       并挂一个 MAIN + LAUNCHER 的 {@code <intent-filter>}；</li>
     *   <li>把 {@code stripLauncherFrom} 上那个带 MAIN + LAUNCHER 的
     *       {@code <intent-filter>} 整块删掉。</li>
     * </ol>
     *
     * <p>**不幂等**（和 axml.py 一样）：第二次调用会因为找不到 MAIN/LAUNCHER filter
     * 而抛 IOException —— 这比「静默改坏」好。调用方先看清单里是不是已经有新包名 /
     * 启动器，有就跳过（inject.py 就是这么做的）。
     *
     * @param data               原始 AndroidManifest.xml（二进制 AXML）
     * @param pkg                新包名，如 {@code com.xuewu.xards}
     * @param activity           新启动 Activity 的完整类名
     * @param label              显示名（写成字符串，如 {@code RARDS}）
     * @param stripLauncherFrom  被顶替的 Activity 的 android:name
     * @return 新的 AXML 字节
     * @throws IOException 结构不支持、找不到目标元素/属性，或结果自检不通过
     */
    static byte[] editManifest(byte[] data, String pkg, String activity, String label,
                               String stripLauncherFrom) throws IOException {
        require(data != null, "清单内容不能为空");
        require(pkg != null && !pkg.isEmpty(), "package 不能为空");
        require(activity != null && !activity.isEmpty(), "activity 不能为空");
        require(label != null && !label.isEmpty(), "label 不能为空");
        require(stripLauncherFrom != null && !stripLauncherFrom.isEmpty(),
                "stripLauncherFrom 不能为空");

        Document doc = parse(data);
        StringPool pool = doc.pool;
        require("manifest".equals(doc.root.name),
                "顶层元素不是 <manifest>，而是 <" + doc.root.name + ">");
        // 根块 size 声明整份文件长度；不一致说明文件被截断或尾部有多余数据，拒绝编辑
        require(doc.rootSize == data.length,
                "根块 size（" + doc.rootSize + "）与文件长度（" + data.length + "）不一致");

        // ---- 1. 找 <manifest> 的 package 属性 ----
        Attribute pkgAttr = doc.root.findAttrByName("package");
        require(pkgAttr != null, "<manifest> 上没有 package 属性");
        require(pkgAttr.resid == 0, "package 属性意外带了资源 id");

        // ---- 2. 找 <application> ----
        Element application = doc.root.firstChild("application");
        require(application != null, "<manifest> 下没有 <application>");

        // ---- 3. 找被顶替的 Activity（读它的 theme） ----
        Element targetActivity = findNamedActivity(doc, pool, stripLauncherFrom);
        require(targetActivity != null,
                "找不到 android:name=\"" + stripLauncherFrom + "\" 的 <activity>");
        Attribute themeAttr = targetActivity.findAttrByResid(ATTR_ID_THEME);
        require(themeAttr != null,
                stripLauncherFrom + " 没有 android:theme，无法确定新 Activity 的主题");
        int themeType = themeAttr.type;
        int themeData = themeAttr.data;

        // ---- 4. 找要删掉的 intent-filter（MAIN + LAUNCHER） ----
        String[] actions = {MAIN_ACTION};
        String[] categories = {LAUNCHER_CATEGORY};
        Element launcherFilter = null;
        for (Element intentFilter : targetActivity.iterChildren("intent-filter")) {
            if (filterHas(filterSummary(intentFilter, pool), actions, categories)) {
                launcherFilter = intentFilter;
                break;
            }
        }
        require(launcherFilter != null,
                stripLauncherFrom + " 上找不到带 MAIN / LAUNCHER 的 <intent-filter>");

        // ---- 5. 预备字符串：新值字符串 + 需要的名字下标 ----
        // 追加顺序必须与 axml.py 完全一致：桌面流水线和端内产物才好逐字节 diff
        int packageIndex = pool.add(pkg);
        int activityNameIndex = pool.add(activity);
        int labelIndex = pool.add(label);

        int androidNsIndex = pool.find(ANDROID_NS_URI);
        require(androidNsIndex >= 0,
                "字符串池里没有 android 命名空间 URI，无法给新元素挂 android: 属性");

        Map<String, Integer> tagIndex = new HashMap<>();
        for (String tag : new String[]{"activity", "intent-filter", "action", "category"}) {
            int index = pool.find(tag);
            // 元素名不是属性名，不参与资源映射；池里没有就只能新加（下标在池尾，安全）
            if (index < 0) {
                index = pool.add(tag);
            }
            tagIndex.put(tag, Integer.valueOf(index));
        }

        // 需要往资源映射尾部补的 (池下标, 资源 id)
        List<int[]> resmapExtra = new ArrayList<>();
        int attrThemeIndex = ensureAttrIndex(doc, pool, resmapExtra, ATTR_ID_THEME, "theme");
        int attrLabelIndex = ensureAttrIndex(doc, pool, resmapExtra, ATTR_ID_LABEL, "label");
        int attrNameIndex = ensureAttrIndex(doc, pool, resmapExtra, ATTR_ID_NAME, "name");
        int attrExportedIndex = ensureAttrIndex(doc, pool, resmapExtra, ATTR_ID_EXPORTED,
                "exported");

        int actionValueIndex = pool.add(MAIN_ACTION);
        int categoryValueIndex = pool.add(LAUNCHER_CATEGORY);

        // ---- 6. 组装新 Activity 子树（行号照抄 application，与 axml.py 一致） ----
        int baseLine = application.line;

        List<AttrTuple> activityAttrs = new ArrayList<>();
        activityAttrs.add(new AttrTuple(androidNsIndex, attrThemeIndex, NO_INDEX,
                themeType, themeData));
        activityAttrs.add(stringAttr(androidNsIndex, attrLabelIndex, labelIndex));
        activityAttrs.add(stringAttr(androidNsIndex, attrNameIndex, activityNameIndex));
        // exported=true：dataType 0x12，data 0xFFFFFFFF
        activityAttrs.add(new AttrTuple(androidNsIndex, attrExportedIndex, NO_INDEX,
                TYPE_INT_BOOLEAN, NO_INDEX));

        Node filterNode = new Node(tagIndex.get("intent-filter").intValue(), baseLine + 2,
                new ArrayList<AttrTuple>());
        filterNode.children.add(new Node(tagIndex.get("action").intValue(), baseLine + 3,
                single(stringAttr(androidNsIndex, attrNameIndex, actionValueIndex))));
        filterNode.children.add(new Node(tagIndex.get("category").intValue(), baseLine + 4,
                single(stringAttr(androidNsIndex, attrNameIndex, categoryValueIndex))));

        Node activityNode = new Node(tagIndex.get("activity").intValue(), baseLine + 1,
                activityAttrs);
        activityNode.children.add(filterNode);
        byte[] newActivity = serializeElement(activityNode);

        // ---- 7. 拼编辑区间（全部按原始偏移算，最后一次性应用） ----
        List<Edit> edits = new ArrayList<>();

        // 7a. 字符串池整体替换（新池更长，后面的块靠区间重排自动后移）
        edits.add(new Edit(pool.start, pool.start + pool.size, pool.build()));

        // 7b. 资源映射：只在需要补 id 时替换（追加到尾部的同时把中间补 0）
        if (!resmapExtra.isEmpty()) {
            require(doc.resmapStart > 0, "需要扩展属性名，但文件里没有资源映射块");
            edits.add(new Edit(doc.resmapStart, doc.resmapStart + doc.resmapSize,
                    buildResourceMapChunk(doc.resmap, resmapExtra)));
        }

        // 7c. package 属性就地改写：rawValue / typedValue 都换成新字符串下标
        int pkgOffset = pkgAttr.offset;
        ByteArrayOutputStream packagePatch = new ByteArrayOutputStream(12);
        writeU32(packagePatch, packageIndex);          // rawValue
        writeU16(packagePatch, 8);                     // typedValue.size
        packagePatch.write(0);                         // res0
        packagePatch.write(TYPE_STRING);               // dataType
        writeU32(packagePatch, packageIndex);          // data
        edits.add(new Edit(pkgOffset + 8, pkgOffset + 20, packagePatch.toByteArray()));

        // 7d. 新 Activity 插到 <application> 起始块之后 = application 的第一个子元素
        int appStartEnd = chunkEnd(data, application.start);
        edits.add(new Edit(appStartEnd, appStartEnd, newActivity));

        // 7e. 删掉被顶替 Activity 的 intent-filter（起始块直到对应结束块结束）
        require(launcherFilter.end > 0, "intent-filter 结束块缺失");
        edits.add(new Edit(launcherFilter.start, launcherFilter.end, EMPTY_BYTES));

        byte[] result = fixRootSize(applyEdits(data, edits));

        // ---- 8. 自检（重新解析一遍，逐条核对三处编辑） ----
        verifyEditManifest(result, pkg, activity, label, stripLauncherFrom);
        return result;
    }

    /**
     * 给已有的 {@code <activity>} 追加一个 {@code <intent-filter>}（就地插入，其余字节不动）
     * —— {@code axml.add_intent_filter} 的移植。
     *
     * <p>用途：RARDS 的清单是注入出来的，只有 VIEW（文件管理器「打开方式」）。
     * 要支持「分享到 RARDS」得补 SEND；要让无类型 intent 也能进来，还得补一条
     * **不带 mimeType** 的 VIEW（Android 的 matchData 里「filter 有 type、intent 没有
     * type」是不匹配，所以一条 filter 不能两用）。
     *
     * <p>幂等：目标 Activity 上已经有「包含全部 actions / categories / data」的
     * {@code <intent-filter>} 时，**原样返回入参**（同一个数组引用），重复出包不会越加越多。
     *
     * @param data       原始 AndroidManifest.xml
     * @param activity   目标 Activity 的完整类名（android:name）
     * @param actions    要匹配的 action，如 {@code ["android.intent.action.SEND"]}
     * @param categories 要匹配的 category；空表示不限制。SEND / VIEW 的接收方都要
     *                   {@code android.intent.category.DEFAULT}
     * @param mimeTypes  {@code <data android:mimeType="...">} 列表；**null 表示「要求这个
     *                   filter 不带 mimeType」**（对应 axml.py 的 mime_types=None），
     *                   空数组表示不做 mimeType 限制、也不写 data
     * @param schemes    {@code <data android:scheme="...">} 列表，如 file / content
     * @return 新的 AXML 字节；已经有等价 filter 时返回入参本身
     * @throws IOException 结构异常、找不到目标 Activity，或自检不通过
     */
    static byte[] addIntentFilter(byte[] data, String activity, String[] actions,
                                  String[] categories, String[] mimeTypes,
                                  String[] schemes) throws IOException {
        require(data != null, "清单内容不能为空");
        require(activity != null && !activity.isEmpty(), "activity 不能为空");
        String[] acts = nonEmpty(actions);
        require(acts.length > 0, "actions 不能为空");
        String[] cats = nonEmpty(categories);
        // null 和空数组语义不同：null 要求「没有 mimeType」，空数组是「不限制」
        boolean requireNoMime = mimeTypes == null;
        String[] mimes = requireNoMime ? new String[0] : nonEmpty(mimeTypes);
        String[] schs = nonEmpty(schemes);

        Document doc = parse(data);
        StringPool pool = doc.pool;
        require("manifest".equals(doc.root.name),
                "顶层元素不是 <manifest>，而是 <" + doc.root.name + ">");
        require(doc.rootSize == data.length,
                "根块 size（" + doc.rootSize + "）与文件长度（" + data.length + "）不一致");

        Element target = findNamedActivity(doc, pool, activity);
        require(target != null, "找不到 android:name=\"" + activity + "\" 的 <activity>");

        // ---- 幂等检查：已经有等价的 filter 就不再插 ----
        for (Element intentFilter : target.iterChildren("intent-filter")) {
            if (summaryMatches(filterSummary(intentFilter, pool), acts, cats, mimes,
                    requireNoMime, schs)) {
                return data;        // 已经有了，别重复加
            }
        }

        // ---- 准备字符串与属性名下标（顺序与 axml.py 一致） ----
        int androidNsIndex = pool.find(ANDROID_NS_URI);
        require(androidNsIndex >= 0, "字符串池里没有 android 命名空间 URI");

        Map<String, Integer> tagIndex = new HashMap<>();
        for (String tag : new String[]{"intent-filter", "action", "category", "data"}) {
            int index = pool.find(tag);
            if (index < 0) {
                index = pool.add(tag);
            }
            tagIndex.put(tag, Integer.valueOf(index));
        }

        List<int[]> resmapExtra = new ArrayList<>();
        int attrNameIndex = ensureAttrIndex(doc, pool, resmapExtra, ATTR_ID_NAME, "name");
        int attrMimeIndex = ensureAttrIndex(doc, pool, resmapExtra, ATTR_ID_MIME_TYPE,
                "mimeType");
        int attrSchemeIndex = schs.length > 0
                ? ensureAttrIndex(doc, pool, resmapExtra, ATTR_ID_SCHEME, "scheme") : 0;

        int[] actionValueIndexes = new int[acts.length];
        for (int i = 0; i < acts.length; i++) {
            actionValueIndexes[i] = pool.add(acts[i]);
        }
        int[] categoryValueIndexes = new int[cats.length];
        for (int i = 0; i < cats.length; i++) {
            categoryValueIndexes[i] = pool.add(cats[i]);
        }
        int[] mimeValueIndexes = new int[mimes.length];
        for (int i = 0; i < mimes.length; i++) {
            mimeValueIndexes[i] = pool.add(mimes[i]);
        }
        int[] schemeValueIndexes = new int[schs.length];
        for (int i = 0; i < schs.length; i++) {
            schemeValueIndexes[i] = pool.add(schs[i]);
        }

        // ---- 组装 <intent-filter> ----
        int baseLine = target.line + 1;
        Node filterNode = new Node(tagIndex.get("intent-filter").intValue(), baseLine,
                new ArrayList<AttrTuple>());
        for (int index : actionValueIndexes) {
            filterNode.children.add(new Node(tagIndex.get("action").intValue(), baseLine + 2,
                    single(stringAttr(androidNsIndex, attrNameIndex, index))));
        }
        for (int index : categoryValueIndexes) {
            filterNode.children.add(new Node(tagIndex.get("category").intValue(), baseLine + 3,
                    single(stringAttr(androidNsIndex, attrNameIndex, index))));
        }
        for (int index : mimeValueIndexes) {
            filterNode.children.add(new Node(tagIndex.get("data").intValue(), baseLine + 4,
                    single(stringAttr(androidNsIndex, attrMimeIndex, index))));
        }
        for (int index : schemeValueIndexes) {
            filterNode.children.add(new Node(tagIndex.get("data").intValue(), baseLine + 4,
                    single(stringAttr(androidNsIndex, attrSchemeIndex, index))));
        }
        byte[] newFilter = serializeElement(filterNode);

        // ---- 拼编辑区间 ----
        List<Edit> edits = new ArrayList<>();
        edits.add(new Edit(pool.start, pool.start + pool.size, pool.build()));
        if (!resmapExtra.isEmpty()) {
            require(doc.resmapStart > 0, "需要扩展属性名，但文件里没有资源映射块");
            edits.add(new Edit(doc.resmapStart, doc.resmapStart + doc.resmapSize,
                    buildResourceMapChunk(doc.resmap, resmapExtra)));
        }

        // 插到 Activity 的最后一个子元素之后（没有子元素就插在起始块之后）
        int insertAt = target.children.isEmpty()
                ? chunkEnd(data, target.start)
                : target.children.get(target.children.size() - 1).end;
        edits.add(new Edit(insertAt, insertAt, newFilter));

        byte[] result = fixRootSize(applyEdits(data, edits));
        verifyAddIntentFilter(result, activity, acts, cats, mimes, requireNoMime, schs);
        return result;
    }

    /**
     * 给已有的 {@code <activity android:name=...>} 加 / 改属性
     * —— {@code axml.set_activity_attrs} 的移植。
     *
     * <p>用途：启动器要挪进独立进程（{@code android:process=":launcher"}）这类小改动。
     * 只重写目标元素的起始块，其它字节原样保留；字符串池与资源映射按需尾部追加。
     *
     * <p>取值规则：{@link String} 写成池内字符串（dataType 0x03）、{@link Boolean}
     * 写成布尔（0x12）、{@link Integer} 写成十进制整数（0x10）、
     * {@link #ref(int)} 写成资源引用（0x01）。同名老属性被替换（搬到属性表末尾），
     * 没给出的属性原序保留。
     *
     * <p>幂等：设置成同样的值再调一次，产物字节不变（新属性已经在末尾、字符串已在池里）。
     * 多属性时用 {@link LinkedHashMap} 保证属性追加顺序稳定，便于逐字节 diff。
     *
     * @param data     原始 AndroidManifest.xml
     * @param activity 目标组件的 android:name；null 表示「activity 标签下的第一个元素」
     * @param attrs    {属性名: 值}，属性名必须是本类里 ANDROID_ATTR_IDS 认得的
     * @return 新的 AXML 字节
     * @throws IOException 结构异常、找不到目标元素，或自检不通过
     */
    static byte[] setActivityAttrs(byte[] data, String activity,
                                   Map<String, Object> attrs) throws IOException {
        require(attrs != null && !attrs.isEmpty(), "attrs 不能为空");
        for (String name : attrs.keySet()) {
            require(ANDROID_ATTR_IDS.containsKey(name), "不认识的 android 属性：" + name);
        }

        ManifestEditor editor = new ManifestEditor(data);
        Element element = editor.findElement("activity", activity);
        require(element != null, "找不到 <activity"
                + (activity == null ? "" : " android:name=\"" + activity + "\"") + ">");

        Set<Integer> replaced = new HashSet<>();
        for (String name : attrs.keySet()) {
            replaced.add(ANDROID_ATTR_IDS.get(name));
        }
        List<AttrTuple> merged = new ArrayList<>();
        for (Attribute attr : element.attrs) {
            if (!replaced.contains(Integer.valueOf(attr.resid))) {
                merged.add(new AttrTuple(attr.ns, attr.nameIndex, attr.raw, attr.type, attr.data));
            }
        }
        for (Map.Entry<String, Object> entry : attrs.entrySet()) {
            merged.add(editor.attrTuple(entry.getKey(), entry.getValue()));
        }
        int oldEnd = chunkEnd(editor.data, element.start);
        editor.edits.add(new Edit(element.start, oldEnd,
                buildStartElement(element.nameIndex, element.line, merged)));

        byte[] result = editor.finish();
        verifySetActivityAttrs(result, activity, attrs, element.children.size());
        return result;
    }

    /**
     * 在 {@code <application>} 下插入一个新的 {@code <activity>}（不带 intent-filter）
     * —— {@code axml.add_activity} 的移植。
     *
     * <p>用途：拆进程后需要一个新的「游戏进程入口」Activity
     * （{@code com.xuewu.xards.BootstrapActivity}），它只在应用内部被显式启动。
     *
     * <p>**插入位置与 axml.py 一致**：插在 {@code <application>} 起始块之后，也就是
     * 第一个子元素（不是最后）。Android 对 {@code <activity>} 的先后次序没有语义要求，
     * 这样端内产物和桌面流水线产物的元素顺序完全相同，可以直接逐字节/逐元素 diff。
     *
     * <p>幂等：清单里已经有同名 activity 时**原样返回入参**（同一个数组引用）。
     *
     * @param data  原始 AndroidManifest.xml
     * @param name  新 Activity 的完整类名（会写成 android:name）
     * @param attrs 额外属性，取值规则同 {@link #setActivityAttrs}（name 由参数给，别重复）
     * @return 新的 AXML 字节
     * @throws IOException 结构异常、没有 {@code <application>}，或自检不通过
     */
    static byte[] addActivity(byte[] data, String name,
                              Map<String, Object> attrs) throws IOException {
        require(name != null && !name.isEmpty(), "activity 不能为空");
        Map<String, Object> values = new LinkedHashMap<>();
        if (attrs != null) {
            for (Map.Entry<String, Object> entry : attrs.entrySet()) {
                if ("name".equals(entry.getKey())) {
                    continue;
                }
                require(ANDROID_ATTR_IDS.containsKey(entry.getKey()),
                        "不认识的 android 属性：" + entry.getKey());
                values.put(entry.getKey(), entry.getValue());
            }
        }

        ManifestEditor editor = new ManifestEditor(data);
        Document doc = editor.doc;
        Element application = doc.root.firstChild("application");
        require(application != null, "<manifest> 下没有 <application>");
        if (findNamedActivity(doc, editor.pool, name) != null) {
            return data;                        // 已经有了，什么都不做
        }

        int tagIndex = editor.pool.find("activity");
        if (tagIndex < 0) {
            tagIndex = editor.pool.add("activity");
        }
        List<AttrTuple> tuples = new ArrayList<>();
        tuples.add(editor.attrTuple("name", name));
        for (Map.Entry<String, Object> entry : values.entrySet()) {
            tuples.add(editor.attrTuple(entry.getKey(), entry.getValue()));
        }
        byte[] newActivity = serializeElement(new Node(tagIndex, application.line, tuples));

        int insertAt = chunkEnd(editor.data, application.start);
        editor.edits.add(new Edit(insertAt, insertAt, newActivity));

        byte[] result = editor.finish();
        verifyAddActivity(result, name, values, application.children.size());
        return result;
    }

    /**
     * 在 {@code <application>} 之前补一条 {@code <uses-permission android:name="..."/>}。
     *
     * <p>用途：端内安装新包要用 {@code REQUEST_INSTALL_PACKAGES}（Android 8.0 起是
     * 普通权限，不声明的话 {@code PackageInstaller} 会话直接失败）。
     *
     * <p>位置：紧贴 {@code <application>} 起始块之前。放在这里一定在
     * {@code <uses-permission>} 允许出现的位置（{@code <application>} 之前），
     * 也不会打乱 {@code <queries>} / {@code <uses-feature>} 的相对顺序。
     *
     * <p>幂等：同名 uses-permission 已经存在时**原样返回入参**（同一个数组引用）。
     *
     * @param data       原始 AndroidManifest.xml
     * @param permission 权限名，如 {@code android.permission.REQUEST_INSTALL_PACKAGES}
     * @return 新的 AXML 字节
     * @throws IOException 结构异常、没有 {@code <application>}，或自检不通过
     */
    static byte[] addPermission(byte[] data, String permission) throws IOException {
        require(data != null, "清单内容不能为空");
        require(permission != null && !permission.isEmpty(), "permission 不能为空");

        ManifestEditor editor = new ManifestEditor(data);
        Document doc = editor.doc;
        StringPool pool = editor.pool;
        require("manifest".equals(doc.root.name),
                "顶层元素不是 <manifest>，而是 <" + doc.root.name + ">");

        // 已经有了就什么都不做（幂等）
        for (Element element : doc.elements) {
            if (!"uses-permission".equals(element.name)) {
                continue;
            }
            if (permission.equals(element.androidString(pool, ATTR_ID_NAME, "name"))) {
                return data;
            }
        }

        Element application = doc.root.firstChild("application");
        require(application != null, "<manifest> 下没有 <application>");

        int tagIndex = pool.find("uses-permission");
        if (tagIndex < 0) {
            tagIndex = pool.add("uses-permission");
        }
        int attrNameIndex = editor.attrNameIndex("name");
        int androidNsIndex = pool.find(ANDROID_NS_URI);
        require(androidNsIndex >= 0,
                "字符串池里没有 android 命名空间 URI，无法挂 android: 属性");
        int valueIndex = pool.add(permission);

        List<AttrTuple> tuples = single(
                stringAttr(androidNsIndex, attrNameIndex, valueIndex));
        // 注意：AXML 里 `<uses-permission .../>` 也是「起始块 + 结束块」一对，
        // 只插起始块会让后面的元素全部错位，所以必须走 serializeElement。
        byte[] chunk = serializeElement(new Node(tagIndex, application.line, tuples));
        editor.edits.add(new Edit(application.start, application.start, chunk));

        byte[] result = editor.finish();
        verifyAddPermission(result, permission);
        return result;
    }

    /**
     * 把字符串池里「值等于 mapping 的键」的字符串换成新值
     * —— {@code axml.replace_strings} 的移植；下标不变（池被整块重建），
     * 所以所有引用（属性值、元素名、命名空间）自动跟着改。
     *
     * <p>这正是「改包名以后要跟着包名走的那些字符串」需要的：权限名、provider
     * authority 必须改（否则和官方原包同装会 {@code INSTALL_FAILED_DUPLICATE_PERMISSION}
     * / {@code DUPLICATE_PROVIDER_AUTHORITY}），而 Activity / Service 的**类名不能动**
     * （dex 里的类名没变，改了就是 ClassNotFoundException）——调用方用
     * {@link #componentClassNames} 把类名挑出来排除即可。
     *
     * <p>值长度可以不同（池会整块重新编码，其他字符串的偏移自动重排）。
     * 幂等：映射的键已经不在池里时返回入参本身。
     *
     * @param data    原始 AndroidManifest.xml
     * @param mapping {老字符串: 新字符串}；池里没有这个值时什么也不做
     * @return 新的 AXML 字节；一个都没命中时原样返回入参
     * @throws IOException 结构异常，或自检不通过
     */
    static byte[] replaceStrings(byte[] data,
                                 Map<String, String> mapping) throws IOException {
        require(data != null, "清单内容不能为空");
        require(mapping != null && !mapping.isEmpty(), "mapping 不能为空");

        Document doc = parse(data);
        StringPool pool = doc.pool;

        List<Integer> hitIndexes = new ArrayList<>();
        List<String> newValues = new ArrayList<>();
        for (int index = 0; index < pool.count(); index++) {
            String value = pool.get(index);
            String replacement = mapping.get(value);
            if (replacement == null) {
                continue;
            }
            require(!replacement.isEmpty(), "替换后的字符串不能为空：" + value);
            hitIndexes.add(Integer.valueOf(index));
            newValues.add(replacement);
        }
        if (hitIndexes.isEmpty()) {
            return data;
        }

        for (int i = 0; i < hitIndexes.size(); i++) {
            pool.set(hitIndexes.get(i).intValue(), newValues.get(i));
        }
        List<Edit> edits = new ArrayList<>(1);
        edits.add(new Edit(pool.start, pool.start + pool.size, pool.build()));
        byte[] result = fixRootSize(applyEdits(data, edits));

        // 自检：字符串数量不变（下标不动），被改的下标值正确
        Document check = parse(result);
        require(result.length == check.rootSize, "自检失败：根块 size 与文件长度不一致");
        require(check.pool.count() == doc.pool.count(),
                "自检失败：字符串数量变了（" + doc.pool.count() + " → " + check.pool.count() + "）");
        for (int i = 0; i < hitIndexes.size(); i++) {
            int index = hitIndexes.get(i).intValue();
            String got = check.pool.get(index);
            require(newValues.get(i).equals(got),
                    "自检失败：下标 " + index + " 应为 \"" + newValues.get(i) + "\"，实际 \"" + got + "\"");
        }
        return result;
    }

    /**
     * 给人看的清单摘要（自检 / 日志用），返回手写的 JSON（不引第三方库，也不用
     * android.util.JsonWriter，保证桌面自测能跑）。
     *
     * <p>字段：{@code root}（顶层元素名）、{@code package}、{@code versionName}、
     * {@code versionCode}、{@code elementCount}、{@code launcherActivity}（第一个带
     * MAIN + LAUNCHER 的 Activity）、{@code activities}（数组，每个含 name / label /
     * process / theme / exported / launcher / filters）、{@code usesPermissions}。
     *
     * <p>{@code launcher=true} 就是「这个 Activity 有 MAIN/LAUNCHER filter」，
     * {@code process} 就是它的 {@code android:process}（没写时为 null）。
     *
     * @param data 原始 AndroidManifest.xml
     * @return JSON 字符串
     * @throws IOException 结构不符合预期
     */
    static String describe(byte[] data) throws IOException {
        Document doc = parse(data);
        StringPool pool = doc.pool;

        StringBuilder sb = new StringBuilder(1024);
        sb.append('{');
        jsonKey(sb, "root", true);
        sb.append(quote(doc.root.name));
        jsonKey(sb, "package", false);
        appendJsonString(sb, rootAttrString(doc, "package"));
        jsonKey(sb, "versionName", false);
        appendJsonString(sb, rootAttrString(doc, "versionName"));
        jsonKey(sb, "versionCode", false);
        Attribute versionCode = doc.root.findAttrByName("versionCode");
        if (versionCode == null) {
            sb.append("null");
        } else {
            sb.append(versionCode.data);
        }
        jsonKey(sb, "elementCount", false);
        sb.append(doc.elements.size());

        // ---- 所有 Activity：名字 / label / process / theme / exported / launcher ----
        jsonKey(sb, "activities", false);
        sb.append('[');
        String launcherActivity = null;
        boolean firstActivity = true;
        for (Element element : doc.elements) {
            if (!"activity".equals(element.name)) {
                continue;
            }
            String activityName = element.androidString(pool, ATTR_ID_NAME, "name");
            boolean launcher = false;
            int filterCount = 0;
            for (Element intentFilter : element.iterChildren("intent-filter")) {
                filterCount++;
                FilterSummary summary = filterSummary(intentFilter, pool);
                if (summary.actions.contains(MAIN_ACTION)
                        && summary.categories.contains(LAUNCHER_CATEGORY)) {
                    launcher = true;
                }
            }
            if (launcher && launcherActivity == null) {
                launcherActivity = activityName;
            }
            if (!firstActivity) {
                sb.append(',');
            }
            firstActivity = false;
            sb.append('{');
            jsonKey(sb, "name", true);
            appendJsonString(sb, activityName);
            jsonKey(sb, "label", false);
            Attribute label = element.findAttrByResid(ATTR_ID_LABEL);
            appendJsonString(sb, label != null && label.type == TYPE_STRING
                    ? pool.get(label.data) : null);
            jsonKey(sb, "process", false);
            appendJsonString(sb, element.androidString(pool, ATTR_ID_PROCESS, "process"));
            jsonKey(sb, "theme", false);
            Attribute theme = element.findAttrByResid(ATTR_ID_THEME);
            if (theme != null && theme.type == TYPE_REFERENCE) {
                sb.append(quote("@" + hex8(theme.data)));
            } else {
                sb.append("null");
            }
            jsonKey(sb, "exported", false);
            Attribute exported = element.findAttrByResid(ATTR_ID_EXPORTED);
            if (exported == null || exported.type != TYPE_INT_BOOLEAN) {
                sb.append("null");
            } else {
                sb.append(exported.data != 0 ? "true" : "false");
            }
            jsonKey(sb, "launcher", false);
            sb.append(launcher ? "true" : "false");
            jsonKey(sb, "filters", false);
            sb.append(filterCount);
            sb.append('}');
        }
        sb.append(']');

        jsonKey(sb, "launcherActivity", false);
        appendJsonString(sb, launcherActivity);

        // ---- 权限（诊断用：改名 / 补权限以后能直接从日志里看出来） ----
        jsonKey(sb, "usesPermissions", false);
        sb.append('[');
        boolean firstPermission = true;
        for (Element element : doc.elements) {
            if (!"uses-permission".equals(element.name)) {
                continue;
            }
            String permission = element.androidString(pool, ATTR_ID_NAME, "name");
            if (permission == null) {
                continue;
            }
            if (!firstPermission) {
                sb.append(',');
            }
            firstPermission = false;
            sb.append(quote(permission));
        }
        sb.append(']');

        sb.append('}');
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // 移植 axml.py 的辅助接口（Injector 组装清单时要用）
    // ------------------------------------------------------------------

    /**
     * 清单里所有 {@code <activity/service/receiver/provider android:name>} 的类名集合
     * —— {@code axml.component_class_names} 的移植。
     *
     * <p>这些字符串是 dex 里的类名，改包名时**不能**跟着改（改了就是
     * ClassNotFoundException）。{@link #replaceStrings} 的调用方先用它把类名排除。
     */
    static Set<String> componentClassNames(byte[] data) throws IOException {
        Document doc = parse(data);
        Set<String> names = new LinkedHashSet<>();
        for (Element element : doc.elements) {
            if (!"activity".equals(element.name) && !"service".equals(element.name)
                    && !"receiver".equals(element.name) && !"provider".equals(element.name)) {
                continue;
            }
            String value = element.androidString(doc.pool, ATTR_ID_NAME, "name");
            if (value != null && !value.isEmpty()) {
                names.add(value);
            }
        }
        return names;
    }

    /**
     * 字符串池里的全部字符串（按池下标顺序）——{@code axml.parse(data).pool.strings} 的移植。
     *
     * <p>注入流程要「按值」判断哪些字符串跟着包名走（权限名 / authority 要改，
     * 组件类名不能改），而池里没有现成的「按前缀列出」接口，所以把池暴露成只读列表；
     * 不会改变池的内容或下标。
     */
    static List<String> strings(byte[] data) throws IOException {
        Document doc = parse(data);
        return new ArrayList<>(doc.pool.strings);
    }

    /** {@code <manifest package>}（没有就返回空串）—— 端内更新要拿它判断「这份包注入过没有」 */
    static String manifestPackage(byte[] data) throws IOException {
        String value = rootAttrString(parse(data), "package");
        return value == null ? "" : value;
    }

    /** {@code <manifest versionName>}（没有就返回空串） */
    static String manifestVersionName(byte[] data) throws IOException {
        String value = rootAttrString(parse(data), "versionName");
        return value == null ? "" : value;
    }

    /** {@code <manifest versionCode>}（没有就返回 0） */
    static int manifestVersionCode(byte[] data) throws IOException {
        Document doc = parse(data);
        Attribute attr = doc.root.findAttrByName("versionCode");
        return attr == null ? 0 : attr.data;
    }

    // ------------------------------------------------------------------
    // 内部数据类型
    // ------------------------------------------------------------------

    /** {@link #ref(int)} 的载体：资源引用（dataType 0x01）。 */
    private static final class RefValue {
        final int resid;

        RefValue(int resid) {
            this.resid = resid;
        }
    }

    /** 一段待替换的区间：把 [start, end) 换成 bytes（start == end 就是插入）。 */
    private static final class Edit {
        final int start;
        final int end;
        final byte[] bytes;

        Edit(int start, int end, byte[] bytes) {
            this.start = start;
            this.end = end;
            this.bytes = bytes;
        }
    }

    /** 起始元素里的一个属性（保留它在文件里的绝对偏移，方便就地改写）。 */
    private static final class Attribute {
        /** 命名空间 URI 的字符串下标（NO_INDEX = 无） */
        final int ns;
        /** 属性名的字符串下标 */
        final int nameIndex;
        /** 属性名（解码后） */
        final String name;
        /** rawValue 字符串下标（NO_INDEX = 无） */
        final int raw;
        /** typedValue.dataType */
        final int type;
        /** typedValue.data */
        final int data;
        /** 属性在文件里的绝对偏移（20 字节） */
        final int offset;
        /** 资源 id（资源映射里有才有；0 = 没有） */
        final int resid;

        Attribute(int ns, int nameIndex, String name, int raw, int type, int data,
                  int offset, int resid) {
            this.ns = ns;
            this.nameIndex = nameIndex;
            this.name = name;
            this.raw = raw;
            this.type = type;
            this.data = data;
            this.offset = offset;
            this.resid = resid;
        }
    }

    /** 一个 XML 元素（起始块 + 对应结束块之间的整段）。 */
    private static final class Element {
        final String name;
        final int nameIndex;
        final int ns;
        final int line;
        /** 起始元素块的绝对偏移 */
        final int start;
        /** 对应结束元素块结束后的绝对偏移（-1 = 还没闭合） */
        int end = -1;
        List<Attribute> attrs = new ArrayList<>();
        final List<Element> children = new ArrayList<>();
        Element parent;
        int depth;

        Element(String name, int nameIndex, int ns, int line, int start) {
            this.name = name;
            this.nameIndex = nameIndex;
            this.ns = ns;
            this.line = line;
            this.start = start;
        }

        Element firstChild(String tag) {
            for (Element child : children) {
                if (tag.equals(child.name)) {
                    return child;
                }
            }
            return null;
        }

        List<Element> iterChildren(String tag) {
            List<Element> matched = new ArrayList<>();
            for (Element child : children) {
                if (tag.equals(child.name)) {
                    matched.add(child);
                }
            }
            return matched;
        }

        Attribute findAttrByName(String attrName) {
            for (Attribute attr : attrs) {
                if (attrName.equals(attr.name)) {
                    return attr;
                }
            }
            return null;
        }

        Attribute findAttrByResid(int resid) {
            for (Attribute attr : attrs) {
                if (attr.resid == resid) {
                    return attr;
                }
            }
            return null;
        }

        /**
         * 取一个 typeString 属性的值（自动跳字符串池），不是字符串就返回 null。
         * 优先按资源 id 找（aapt 编出来的清单都带 id），找不到再按属性名兜底。
         */
        String androidString(StringPool pool, int resid, String attrName) throws IOException {
            Attribute attr = resid != 0 ? findAttrByResid(resid) : null;
            if (attr == null && attrName != null) {
                attr = findAttrByName(attrName);
            }
            if (attr == null || attr.type != TYPE_STRING) {
                return null;
            }
            return pool.get(attr.data);
        }
    }

    /** 字符串池块：解析、按值查找、追加、重新序列化。 */
    private static final class StringPool {
        /** 块在文件里的绝对偏移 */
        int start;
        /** 块大小 */
        int size;
        /** 块的 headerSize（规范值 28；大于 28 时按原样留白） */
        int headerSize;
        /** 原样保留（0x100 = UTF-8） */
        int flags;
        boolean utf8;
        /** 原始 stringCount 个偏移（相对 stringsStart） */
        int[] offsets;
        /** 解码后的字符串（与 offsets 等长） */
        List<String> strings;
        /** 字符串数据区原始字节 */
        byte[] rawData;
        int styleCount;
        /** styleCount 个 u32 偏移的原始字节 */
        byte[] styleOffsets;
        byte[] styleData;
        /** 本次新加的字符串（尚未进 offsets） */
        final List<String> added = new ArrayList<>();
        /** 有没有「就地改值」（改了就整池重建） */
        boolean replaced;

        static StringPool parse(byte[] data, int start) throws IOException {
            int type = u16(data, start);
            if (type != CHUNK_STRING_POOL) {
                throw err("这里不是字符串池块：type=0x" + hex4(type));
            }
            int headerSize = u16(data, start + 2);
            int size = u32(data, start + 4);
            if (headerSize < STRING_POOL_HEADER) {
                throw err("字符串池 headerSize 异常：" + headerSize);
            }
            if (size < STRING_POOL_HEADER || (size & 3) != 0) {
                throw err("字符串池块尺寸异常：" + size);
            }
            int chunkEnd = start + size;
            if (chunkEnd > data.length) {
                throw err("字符串池块越界：" + chunkEnd + " > " + data.length);
            }
            int stringCount = u32(data, start + 8);
            int styleCount = u32(data, start + 12);
            int flags = u32(data, start + 16);
            int stringsStart = u32(data, start + 20);
            int stylesStart = u32(data, start + 24);
            if (stringCount < 0 || stringCount > 0x10000) {
                throw err("字符串池过大：" + stringCount);
            }
            if (styleCount < 0 || styleCount > 0x10000) {
                throw err("style 池过大：" + styleCount);
            }
            long offsetsEnd = (long) start + headerSize + 4L * stringCount + 4L * styleCount;
            if (offsetsEnd > chunkEnd) {
                throw err("字符串池偏移表越界（count=" + stringCount + "）");
            }
            int[] offsets = new int[stringCount];
            for (int i = 0; i < stringCount; i++) {
                offsets[i] = u32(data, start + headerSize + 4 * i);
            }
            byte[] styleOffsets = new byte[4 * styleCount];
            System.arraycopy(data, start + headerSize + 4 * stringCount,
                    styleOffsets, 0, styleOffsets.length);

            int dataEnd = stylesStart != 0 ? start + stylesStart : chunkEnd;
            if (dataEnd > chunkEnd || dataEnd < start + stringsStart) {
                throw err("字符串池数据区范围异常");
            }
            byte[] rawData = new byte[dataEnd - (start + stringsStart)];
            System.arraycopy(data, start + stringsStart, rawData, 0, rawData.length);
            byte[] styleData = new byte[stylesStart != 0 ? chunkEnd - dataEnd : 0];
            if (styleData.length > 0) {
                System.arraycopy(data, dataEnd, styleData, 0, styleData.length);
            }

            // 解码每个字符串（只用于按值查找和改名判断）
            StringPool pool = new StringPool();
            pool.start = start;
            pool.size = size;
            pool.headerSize = headerSize;
            pool.flags = flags;
            pool.utf8 = (flags & 0x100) != 0;
            pool.offsets = offsets;
            pool.rawData = rawData;
            pool.styleCount = styleCount;
            pool.styleOffsets = styleOffsets;
            pool.styleData = styleData;
            pool.strings = new ArrayList<>(stringCount);
            for (int i = 0; i < stringCount; i++) {
                if (offsets[i] < 0 || offsets[i] >= rawData.length) {
                    throw err("字符串偏移越界：" + offsets[i]);
                }
                pool.strings.add(decodeString(rawData, offsets[i], pool.utf8));
            }
            return pool;
        }

        int count() {
            return strings.size();
        }

        /** 按池下标取字符串；越界报错（便于定位结构问题）。 */
        String get(int index) throws IOException {
            if (index < 0 || index >= strings.size()) {
                throw err("字符串池下标越界：" + index + "（共 " + strings.size() + "）");
            }
            return strings.get(index);
        }

        /** 按值查下标，找不到返回 -1。 */
        int find(String value) {
            return strings.indexOf(value);
        }

        /** 按值取下标；没有就追加到池尾并返回新下标。 */
        int add(String value) throws IOException {
            require(value != null, "要加入字符串池的值不能为 null");
            int index = find(value);
            if (index >= 0) {
                return index;
            }
            if (strings.size() >= 0x10000) {
                // 池满：继续加会让本类自己都解析不回来，直接报错而不是产出坏包
                throw err("字符串池已满（0x10000 项），无法追加：" + value);
            }
            strings.add(value);
            added.add(value);
            return strings.size() - 1;
        }

        /**
         * 改掉池里第 index 个字符串的值（**下标不变**，所有引用自动跟着变）。
         *
         * <p>会让 {@link #build()} 走「整池重建」：老数据区不能再原样保留了，
         * 因为被改的字符串长度可能变了，后面所有偏移都得重排。
         */
        void set(int index, String value) throws IOException {
            get(index);                 // 越界检查
            strings.set(index, value);
            replaced = true;
        }

        /** 重建字符串池块的完整字节（长度变了，调用方负责其它偏移）。 */
        byte[] build() throws IOException {
            ByteArrayOutputStream blob = new ByteArrayOutputStream(rawData.length + 64);
            int[] newOffsets;
            if (replaced) {
                // 有就地改值：整池重新编码（保序，下标不变）
                newOffsets = new int[strings.size()];
                for (int i = 0; i < strings.size(); i++) {
                    newOffsets[i] = blob.size();
                    byte[] encoded = encodeString(strings.get(i), utf8);
                    blob.write(encoded, 0, encoded.length);
                }
            } else {
                // 只追加：原始数据区字节原样保留，老偏移一个都不用动
                blob.write(rawData, 0, rawData.length);
                newOffsets = Arrays.copyOf(offsets, offsets.length + added.size());
                for (int i = 0; i < added.size(); i++) {
                    newOffsets[offsets.length + i] = blob.size();
                    byte[] encoded = encodeString(added.get(i), utf8);
                    blob.write(encoded, 0, encoded.length);
                }
            }
            while (blob.size() % 4 != 0) {              // 数据区按 4 字节对齐（尾部补 0 无害）
                blob.write(0);
            }

            int stringCount = newOffsets.length;
            int stringsStart = headerSize + 4 * stringCount + 4 * styleCount;
            int stylesStart = styleCount != 0 ? stringsStart + blob.size() : 0;
            int total = stringsStart + blob.size()
                    + (styleCount != 0 ? styleData.length : 0);

            ByteArrayOutputStream out = new ByteArrayOutputStream(total);
            writeU16(out, CHUNK_STRING_POOL);
            writeU16(out, headerSize);
            writeU32(out, total);
            writeU32(out, stringCount);
            writeU32(out, styleCount);
            writeU32(out, flags);
            writeU32(out, stringsStart);
            writeU32(out, stylesStart);
            for (int i = STRING_POOL_HEADER; i < headerSize; i++) {
                out.write(0);                           // 非标准 header 留白（正常不会走到）
            }
            for (int offset : newOffsets) {
                writeU32(out, offset);
            }
            if (styleCount != 0) {
                out.write(styleOffsets, 0, styleOffsets.length);
            }
            byte[] blobBytes = blob.toByteArray();
            out.write(blobBytes, 0, blobBytes.length);
            if (styleCount != 0) {
                out.write(styleData, 0, styleData.length);
            }
            return out.toByteArray();
        }
    }

    /** 解析结果：字符串池、资源映射、元素树、根块信息。 */
    private static final class Document {
        final byte[] data;
        /** 根块（0x0003）声明的 size */
        final int rootSize;
        final StringPool pool;
        /** 资源 id 数组，与字符串池前 N 项并行 */
        final int[] resmap;
        final int resmapStart;
        final int resmapSize;
        /** 按出现顺序的所有元素 */
        final List<Element> elements;
        /** 顶层元素（manifest） */
        final Element root;

        Document(byte[] data, int rootSize, StringPool pool, int[] resmap, int resmapStart,
                 int resmapSize, List<Element> elements, Element root) {
            this.data = data;
            this.rootSize = rootSize;
            this.pool = pool;
            this.resmap = resmap;
            this.resmapStart = resmapStart;
            this.resmapSize = resmapSize;
            this.elements = elements;
            this.root = root;
        }

        /** 资源 id → 属性名字符串下标；映射里没有返回 -1。 */
        int resmapIndex(int resid) {
            for (int i = 0; i < resmap.length; i++) {
                if (resmap[i] == resid) {
                    return i;
                }
            }
            return -1;
        }
    }

    /** 块头：type u16 / headerSize u16 / size u32。 */
    private static final class Chunk {
        int type;
        int headerSize;
        int size;
        int offset;
    }

    /** 元素的「名字下标 + 行号 + 属性」，序列化时用的中间结构。 */
    private static final class Node {
        final int nameIndex;
        final int line;
        final List<AttrTuple> attrs;
        final List<Node> children = new ArrayList<>();

        Node(int nameIndex, int line, List<AttrTuple> attrs) {
            this.nameIndex = nameIndex;
            this.line = line;
            this.attrs = attrs;
        }
    }

    /** 一个属性在「待写入」状态下的样子：ns / 属性名下标 / raw / type / data。 */
    private static final class AttrTuple {
        final int ns;
        final int name;
        final int raw;
        final int type;
        final int data;

        AttrTuple(int ns, int name, int raw, int type, int data) {
            this.ns = ns;
            this.name = name;
            this.raw = raw;
            this.type = type;
            this.data = data;
        }
    }

    /** 一个 intent-filter 里出现的 action / category / mimeType / scheme 集合。 */
    private static final class FilterSummary {
        final Set<String> actions = new LinkedHashSet<>();
        final Set<String> categories = new LinkedHashSet<>();
        final Set<String> mimeTypes = new LinkedHashSet<>();
        final Set<String> schemes = new LinkedHashSet<>();
    }

    // ------------------------------------------------------------------
    // 解析
    // ------------------------------------------------------------------

    /**
     * 把整份 AXML 解析成 {@link Document}（元素树 + 字符串池 + 资源映射）。
     *
     * <p>只做结构遍历，不改变任何字节；遇到不合法的结构抛 {@link IOException}。
     * 校验点：根块类型 / headerSize、每个块的 size 与边界、末尾残渣、元素嵌套、
     * 结束标签名字、属性数组边界、typedValue.size。
     */
    private static Document parse(byte[] data) throws IOException {
        if (data == null) {
            throw err("清单内容为空");
        }
        if (data.length < 12) {
            throw err("文件太短，不是 AXML（" + data.length + " 字节）");
        }
        int type = u16(data, 0);
        int headerSize = u16(data, 2);
        int rootSize = u32(data, 4);
        if (type != CHUNK_XML) {
            throw err("不是 AXML 根块：type=0x" + hex4(type));
        }
        if (headerSize != 8) {
            throw err("AXML 根块 headerSize 异常：" + headerSize);
        }

        // ---- 遍历所有块，记录区间与类型 ----
        List<Chunk> chunks = new ArrayList<>();
        int offset = 8;
        while (offset + 8 <= data.length) {
            Chunk chunk = new Chunk();
            chunk.offset = offset;
            chunk.type = u16(data, offset);
            chunk.headerSize = u16(data, offset + 2);
            chunk.size = u32(data, offset + 4);
            if (chunk.size < 8 || (chunk.size & 3) != 0) {
                throw err("块 0x" + hex4(chunk.type) + " @" + hex(offset)
                        + " 尺寸异常：" + chunk.size);
            }
            if (chunk.headerSize < 8 || chunk.headerSize > chunk.size) {
                throw err("块 0x" + hex4(chunk.type) + " @" + hex(offset)
                        + " headerSize 异常：" + chunk.headerSize);
            }
            if (offset + chunk.size > data.length) {
                throw err("块 0x" + hex4(chunk.type) + " @" + hex(offset) + " 越界");
            }
            chunks.add(chunk);
            offset += chunk.size;
        }
        if (offset != data.length) {
            throw err("末尾有 " + (data.length - offset) + " 字节残渣，拒绝处理");
        }

        // ---- 字符串池（必须是第一个块）与资源映射 ----
        require(!chunks.isEmpty() && chunks.get(0).type == CHUNK_STRING_POOL,
                "第一个块不是字符串池");
        StringPool pool = StringPool.parse(data, chunks.get(0).offset);

        int[] resmap = new int[0];
        int resmapStart = 0;
        int resmapSize = 0;
        for (Chunk chunk : chunks) {
            if (chunk.type != CHUNK_XML_RESOURCE_MAP) {
                continue;
            }
            resmapStart = chunk.offset;
            resmapSize = chunk.size;
            int count = (chunk.size - chunk.headerSize) / 4;
            resmap = new int[count];
            for (int i = 0; i < count; i++) {
                resmap[i] = u32(data, chunk.offset + chunk.headerSize + 4 * i);
            }
            break;
        }

        // ---- 元素树：起始块入栈，结束块出栈 ----
        List<Element> elements = new ArrayList<>();
        Element root = null;
        List<Element> stack = new ArrayList<>();
        for (Chunk chunk : chunks) {
            if (chunk.type == CHUNK_XML_START_ELEMENT) {
                require(chunk.size >= ELEMENT_HEADER + 20,
                        "起始元素块太小：" + chunk.size + " @" + hex(chunk.offset));
                int ns = u32(data, chunk.offset + 16);
                int nameIndex = u32(data, chunk.offset + 20);
                String name = pool.get(nameIndex);
                Element node = new Element(name, nameIndex, ns,
                        u32(data, chunk.offset + 8), chunk.offset);
                node.attrs = parseAttributes(data, chunk, pool, resmap);
                if (!stack.isEmpty()) {
                    Element parent = stack.get(stack.size() - 1);
                    node.parent = parent;
                    node.depth = parent.depth + 1;
                    parent.children.add(node);
                } else {
                    if (root != null) {
                        throw err("出现第二个顶层元素 <" + name + ">");
                    }
                    root = node;
                    node.depth = 0;
                }
                stack.add(node);
                elements.add(node);
            } else if (chunk.type == CHUNK_XML_END_ELEMENT) {
                if (stack.isEmpty()) {
                    throw err("结束元素没有匹配的起始元素（@" + hex(chunk.offset) + "）");
                }
                require(chunk.size >= 24, "结束元素块太小：" + chunk.size + " @" + hex(chunk.offset));
                Element node = stack.remove(stack.size() - 1);
                String endName = pool.get(u32(data, chunk.offset + 20));
                if (!endName.equals(node.name)) {
                    throw err("元素 <" + node.name + "> 的结束标签是 <" + endName + ">");
                }
                node.end = chunk.offset + chunk.size;
            }
        }
        if (!stack.isEmpty()) {
            throw err("有 " + stack.size() + " 个元素没有闭合");
        }
        if (root == null) {
            throw err("没有顶层元素");
        }

        return new Document(data, rootSize, pool, resmap, resmapStart, resmapSize,
                elements, root);
    }

    /** 解析起始元素块里的属性数组。 */
    private static List<Attribute> parseAttributes(byte[] data, Chunk chunk,
                                                   StringPool pool, int[] resmap)
            throws IOException {
        int start = chunk.offset;
        int end = start + chunk.size;
        require(chunk.size >= ELEMENT_HEADER + 8 + 12,
                "起始元素块太小（属性头）" + chunk.size + " @" + hex(start));
        int attrStart = u16(data, start + ELEMENT_HEADER + 8);
        int attrSize = u16(data, start + ELEMENT_HEADER + 10);
        int attrCount = u16(data, start + ELEMENT_HEADER + 12);
        require(attrSize >= ATTR_SIZE, "属性尺寸异常：" + attrSize);
        long base = (long) start + ELEMENT_HEADER + attrStart;
        require(base >= (long) start + ELEMENT_HEADER + 8, "attributeStart 异常：" + attrStart);
        require(base + (long) attrCount * attrSize <= end,
                "属性数组越界（count=" + attrCount + "）");

        List<Attribute> attrs = new ArrayList<>(attrCount);
        for (int i = 0; i < attrCount; i++) {
            int offset = (int) base + i * attrSize;
            int aNs = u32(data, offset);
            int aName = u32(data, offset + 4);
            int aRaw = u32(data, offset + 8);
            int vSize = u16(data, offset + 12);
            int vType = u8(data, offset + 15);
            int vData = u32(data, offset + 16);
            require(vSize == 8, "typedValue.size 异常：" + vSize);
            int resid = (aName >= 0 && aName < resmap.length) ? resmap[aName] : 0;
            attrs.add(new Attribute(aNs, aName, pool.get(aName), aRaw, vType, vData,
                    offset, resid));
        }
        return attrs;
    }

    // ------------------------------------------------------------------
    // 字符串编解码（UTF-8 / UTF-16LE 两种池）
    // ------------------------------------------------------------------

    /** 按池的编码解出第 offset 处的一个字符串。 */
    private static String decodeString(byte[] blob, int offset, boolean utf8)
            throws IOException {
        if (utf8) {
            // UTF-8 池的每个条目是：UTF-16 长度 + UTF-8 长度 + UTF-8 数据 + 0 结尾
            // 两个长度各自 1~2 字节（高位为 1 表示 2 字节）；这里只需要第二个长度
            int pos = offset;
            int first = u8(blob, pos);
            pos += (first & 0x80) != 0 ? 2 : 1;
            int second = u8(blob, pos);
            int byteLength;
            if ((second & 0x80) != 0) {
                byteLength = ((second & 0x7F) << 8) | u8(blob, pos + 1);
                pos += 2;
            } else {
                byteLength = second;
                pos += 1;
            }
            if (pos + byteLength > blob.length) {
                throw err("字符串数据越界（UTF-8 池 @" + hex(offset) + "，需要 "
                        + byteLength + " 字节）");
            }
            return decodeUtf8(blob, pos, byteLength);
        }
        // UTF-16 池：u16 长度（0x8000 位表示双 u16）+ 数据 + 0x0000
        int first = u16(blob, offset);
        int count;
        int pos;
        if ((first & 0x8000) != 0) {
            count = ((first & 0x7FFF) << 16) | u16(blob, offset + 2);
            pos = offset + 4;
        } else {
            count = first;
            pos = offset + 2;
        }
        if (pos + 2L * count > blob.length) {
            throw err("字符串数据越界（UTF-16 池 @" + hex(offset) + "，需要 " + count + " 个字符）");
        }
        char[] chars = new char[count];
        for (int i = 0; i < count; i++) {
            chars[i] = (char) u16(blob, pos + 2 * i);
        }
        return new String(chars);
    }

    /** 严格的 UTF-8 解码：坏字节直接报错，不静默替换成 U+FFFD。 */
    private static String decodeUtf8(byte[] data, int offset, int length) throws IOException {
        CharsetDecoder decoder = UTF8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(data, offset, length)).toString();
        } catch (CharacterCodingException e) {
            throw err("字符串池里的 UTF-8 数据不合法 @" + hex(offset) + "：" + e.getMessage());
        }
    }

    /** 把字符串编码成 AXML 字符串池里的条目（长度 + 数据 + 0 结尾）。 */
    private static byte[] encodeString(String value, boolean utf8) throws IOException {
        if (utf8) {
            byte[] raw = value.getBytes(UTF8);
            ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length + 4);
            writeLength8(out, value.length());       // UTF-16 长度：Java 的 length() 就是 UTF-16 单元数
            writeLength8(out, raw.length);           // UTF-8 字节长度
            out.write(raw, 0, raw.length);
            out.write(0);
            return out.toByteArray();
        }
        int count = value.length();
        ByteArrayOutputStream out = new ByteArrayOutputStream(2 * count + 4);
        if (count > 0x7FFF) {                        // 超长：双 u16 长度（几乎用不到）
            writeU16(out, 0x8000 | (count >>> 16));
            writeU16(out, count & 0xFFFF);
        } else {
            writeU16(out, count);
        }
        for (int i = 0; i < count; i++) {
            writeU16(out, value.charAt(i));
        }
        out.write(0);
        out.write(0);
        return out.toByteArray();
    }

    /** 写 UTF-8 池的 1~2 字节长度字段。 */
    private static void writeLength8(ByteArrayOutputStream out, int value) throws IOException {
        if (value > 0x7FFF) {
            throw err("字符串太长，无法写入 UTF-8 字符串池：" + value);
        }
        if (value > 0x7F) {
            out.write(0x80 | (value >>> 8));
            out.write(value & 0xFF);
        } else {
            out.write(value);
        }
    }

    // ------------------------------------------------------------------
    // 序列化
    // ------------------------------------------------------------------

    /**
     * 生成一个起始元素块；attrs 是 {@link AttrTuple} 序列。
     *
     * <p>布局：16 字节公共头 + ns(4) + name(4) + attrExt(20) + 每个属性 20 字节。
     */
    private static byte[] buildStartElement(int nameIndex, int line, List<AttrTuple> attrs) {
        int size = ELEMENT_HEADER + ATTR_EXT_SIZE + ATTR_SIZE * attrs.size();
        ByteArrayOutputStream out = new ByteArrayOutputStream(size);
        writeU16(out, CHUNK_XML_START_ELEMENT);
        writeU16(out, ELEMENT_HEADER);
        writeU32(out, size);
        writeU32(out, line);
        writeU32(out, NO_INDEX);                        // comment
        writeU32(out, NO_INDEX);                        // 元素自身没有命名空间
        writeU32(out, nameIndex);
        writeU16(out, ATTR_EXT_SIZE);                   // attributeStart
        writeU16(out, ATTR_SIZE);                       // attributeSize
        writeU16(out, attrs.size());                    // attributeCount
        writeU16(out, 0);                               // idIndex
        writeU16(out, 0);                               // classIndex
        writeU16(out, 0);                               // styleIndex
        for (AttrTuple attr : attrs) {
            writeU32(out, attr.ns);
            writeU32(out, attr.name);
            writeU32(out, attr.raw);
            writeU16(out, 8);                           // typedValue.size
            out.write(0);                               // typedValue.res0
            out.write(attr.type);                       // typedValue.dataType
            writeU32(out, attr.data);                   // typedValue.data
        }
        return out.toByteArray();
    }

    /** 生成一个结束元素块（24 字节，无属性）。 */
    private static byte[] buildEndElement(int nameIndex, int line) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(24);
        writeU16(out, CHUNK_XML_END_ELEMENT);
        writeU16(out, ELEMENT_HEADER);
        writeU32(out, 24);
        writeU32(out, line);
        writeU32(out, NO_INDEX);                        // comment
        writeU32(out, NO_INDEX);                        // ns
        writeU32(out, nameIndex);
        return out.toByteArray();
    }

    /** 递归生成元素子树：起始块 + 子元素 + 结束块。 */
    private static byte[] serializeElement(Node node) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64 + 20 * node.attrs.size());
        byte[] start = buildStartElement(node.nameIndex, node.line, node.attrs);
        out.write(start, 0, start.length);
        for (Node child : node.children) {
            byte[] bytes = serializeElement(child);
            out.write(bytes, 0, bytes.length);
        }
        byte[] end = buildEndElement(node.nameIndex, node.line);
        out.write(end, 0, end.length);
        return out.toByteArray();
    }

    /**
     * 重写资源映射块：把新加的属性名（池尾下标）和它们的资源 id 接在原有数组后面。
     *
     * <p>属性名要能被 aapt2 认出是 {@code android:xxx}，必须满足
     * {@code resmap[index] == resid}；中间补齐的位置写 0（aapt2 视作无 id）。
     */
    private static byte[] buildResourceMapChunk(int[] oldResmap, List<int[]> extra) {
        int size = oldResmap.length;
        for (int[] pair : extra) {
            size = Math.max(size, pair[0] + 1);
        }
        int[] merged = Arrays.copyOf(oldResmap, size);
        for (int[] pair : extra) {
            merged[pair[0]] = pair[1];
        }
        int total = 8 + 4 * merged.length;
        byte[] out = new byte[total];
        putU16(out, 0, CHUNK_XML_RESOURCE_MAP);
        putU16(out, 2, 8);
        putU32(out, 4, total);
        for (int i = 0; i < merged.length; i++) {
            putU32(out, 8 + 4 * i, merged[i]);
        }
        return out;
    }

    /** 按 (start, end, replacement) 列表重写整份文件，区间不许重叠。 */
    private static byte[] applyEdits(byte[] data, List<Edit> edits) throws IOException {
        List<Edit> ordered = new ArrayList<>(edits);
        Collections.sort(ordered, new Comparator<Edit>() {
            @Override
            public int compare(Edit a, Edit b) {
                if (a.start != b.start) {
                    return a.start < b.start ? -1 : 1;
                }
                if (a.end != b.end) {
                    return a.end < b.end ? -1 : 1;
                }
                return 0;
            }
        });
        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length + 4096);
        int pos = 0;
        for (Edit edit : ordered) {
            if (edit.start < pos) {
                throw err("编辑区间重叠 @" + hex(edit.start) + "（上一段结束于 " + hex(pos) + "）");
            }
            if (edit.end < edit.start || edit.end > data.length) {
                throw err("编辑区间越界 @" + hex(edit.start) + ".." + hex(edit.end)
                        + "（文件 " + data.length + " 字节）");
            }
            out.write(data, pos, edit.start - pos);
            out.write(edit.bytes, 0, edit.bytes.length);
            pos = edit.end;
        }
        out.write(data, pos, data.length - pos);
        return out.toByteArray();
    }

    /**
     * 修根块 size（元素尺寸都是相对的、扁平排列，改这一处就够）。
     *
     * <p>入参一定是 {@link #applyEdits} 刚生成的新数组，直接就地改，不额外复制。
     */
    private static byte[] fixRootSize(byte[] data) {
        putU32(data, 4, data.length);
        return data;
    }

    /** 取某个块（起始元素）在文件里的结束偏移：块头是 type u16 / hdr u16 / size u32。 */
    private static int chunkEnd(byte[] data, int offset) throws IOException {
        int size = u32(data, offset + 4);
        if (size < 8 || offset + (long) size > data.length) {
            throw err("块尺寸异常 @" + hex(offset) + "：" + size);
        }
        return offset + size;
    }

    // ------------------------------------------------------------------
    // 公共脚手架：字符串池 / 资源映射尾部追加 + 编辑区间 + 收尾
    // ------------------------------------------------------------------

    /**
     * 改清单的公共脚手架：池 / 资源映射的尾部追加、编辑区间、收尾重建。
     *
     * <p>只用「替换一个区间 + 在某个位置插入」两种编辑；所有区间都按**原始**偏移算，
     * 最后一次性应用，所以改了前面（字符串池）不会让后面算出来的偏移失效。
     */
    private static final class ManifestEditor {
        final byte[] data;
        final Document doc;
        final StringPool pool;
        final List<Edit> edits = new ArrayList<>();
        /** [(池下标, 资源 id)] */
        final List<int[]> resmapExtra = new ArrayList<>();

        ManifestEditor(byte[] data) throws IOException {
            require(data != null, "清单内容不能为空");
            this.data = data;
            this.doc = parse(data);
            this.pool = doc.pool;
            require(doc.rootSize == data.length,
                    "根块 size（" + doc.rootSize + "）与文件长度（" + data.length + "）不一致");
        }

        /** android 属性名 → 池下标；池/资源映射里没有就往尾部补（老下标不动）。 */
        int attrNameIndex(String name) throws IOException {
            Integer resid = ANDROID_ATTR_IDS.get(name);
            if (resid == null) {
                throw err("不认识的 android 属性：" + name + "（可用："
                        + sortedAttrNames() + "）");
            }
            int index = doc.resmapIndex(resid.intValue());
            if (index >= 0) {
                return index;
            }
            index = pool.add(name);
            resmapExtra.add(new int[]{index, resid.intValue()});
            return index;
        }

        /** Java 值 → (ns, 属性名下标, raw, type, data)。 */
        AttrTuple attrTuple(String name, Object value) throws IOException {
            int nameIndex = attrNameIndex(name);
            int ns = pool.find(ANDROID_NS_URI);
            require(ns >= 0, "字符串池里没有 android 命名空间 URI，无法挂 android: 属性");
            if (value instanceof Boolean) {
                return new AttrTuple(ns, nameIndex, NO_INDEX, TYPE_INT_BOOLEAN,
                        ((Boolean) value).booleanValue() ? NO_INDEX : 0);
            }
            if (value instanceof String) {
                int index = pool.add((String) value);
                return new AttrTuple(ns, nameIndex, index, TYPE_STRING, index);
            }
            if (value instanceof RefValue) {
                return new AttrTuple(ns, nameIndex, NO_INDEX, TYPE_REFERENCE,
                        ((RefValue) value).resid);
            }
            if (value instanceof Integer) {
                return new AttrTuple(ns, nameIndex, NO_INDEX, TYPE_INT_DEC,
                        ((Integer) value).intValue());
            }
            throw err("属性 " + name + " 的值类型不支持：" + value);
        }

        /** 目标组件：{@code activity} 标签下 name 匹配的那个（name == null 时取第一个）。 */
        Element findElement(String tag, String name) throws IOException {
            if (name == null) {
                for (Element element : doc.elements) {
                    if (tag.equals(element.name)) {
                        return element;
                    }
                }
                return null;
            }
            for (Element element : doc.elements) {
                if (!tag.equals(element.name)) {
                    continue;
                }
                if (name.equals(element.androidString(pool, ATTR_ID_NAME, "name"))) {
                    return element;
                }
            }
            return null;
        }

        /** 补上池 / 资源映射编辑，应用，修根块 size（自检由调用方各自动手）。 */
        byte[] finish() throws IOException {
            if (!pool.added.isEmpty()) {
                edits.add(new Edit(pool.start, pool.start + pool.size, pool.build()));
            }
            if (!resmapExtra.isEmpty()) {
                require(doc.resmapStart > 0, "需要扩展属性名，但文件里没有资源映射块");
                edits.add(new Edit(doc.resmapStart, doc.resmapStart + doc.resmapSize,
                        buildResourceMapChunk(doc.resmap, resmapExtra)));
            }
            return fixRootSize(applyEdits(data, edits));
        }

        private static String sortedAttrNames() {
            List<String> names = new ArrayList<>(ANDROID_ATTR_IDS.keySet());
            Collections.sort(names);
            StringBuilder sb = new StringBuilder();
            for (String name : names) {
                if (sb.length() > 0) {
                    sb.append(", ");
                }
                sb.append(name);
            }
            return sb.toString();
        }
    }

    // ------------------------------------------------------------------
    // 小工具：查找、属性构造、intent-filter 摘要
    // ------------------------------------------------------------------

    /** 按 android:name 找 {@code <activity>}。 */
    private static Element findNamedActivity(Document doc, StringPool pool, String name)
            throws IOException {
        for (Element element : doc.elements) {
            if (!"activity".equals(element.name)) {
                continue;
            }
            if (name.equals(element.androidString(pool, ATTR_ID_NAME, "name"))) {
                return element;
            }
        }
        return null;
    }

    /** typeString 属性：rawValue 也指向同一个字符串（aapt2 会打印 (Raw: "...")）。 */
    private static AttrTuple stringAttr(int ns, int nameIndex, int valueIndex) {
        return new AttrTuple(ns, nameIndex, valueIndex, TYPE_STRING, valueIndex);
    }

    /** 单元素列表（避免到处写 Arrays.asList 的泛型噪音）。 */
    private static List<AttrTuple> single(AttrTuple value) {
        List<AttrTuple> list = new ArrayList<>(1);
        list.add(value);
        return list;
    }

    /** 取属性名字符串下标；资源映射里没有就追加到池尾并登记资源映射扩展。 */
    private static int ensureAttrIndex(Document doc, StringPool pool, List<int[]> extra,
                                       int resid, String fallbackName) throws IOException {
        int index = doc.resmapIndex(resid);
        if (index >= 0) {
            return index;
        }
        index = pool.add(fallbackName);
        // 属性名要能被 aapt2 认出是 android:xxx，必须满足 resmap[index] == resid
        extra.add(new int[]{index, resid});
        return index;
    }

    /** 把一个 {@code <intent-filter>} 里的 action / category / data 收集成摘要。 */
    private static FilterSummary filterSummary(Element intentFilter, StringPool pool)
            throws IOException {
        FilterSummary summary = new FilterSummary();
        for (Element child : intentFilter.children) {
            if ("action".equals(child.name) || "category".equals(child.name)) {
                String value = child.androidString(pool, ATTR_ID_NAME, "name");
                if (value == null || value.isEmpty()) {
                    continue;
                }
                if ("action".equals(child.name)) {
                    summary.actions.add(value);
                } else {
                    summary.categories.add(value);
                }
            } else if ("data".equals(child.name)) {
                String mime = child.androidString(pool, ATTR_ID_MIME_TYPE, "mimeType");
                if (mime != null && !mime.isEmpty()) {
                    summary.mimeTypes.add(mime);
                }
                String scheme = child.androidString(pool, ATTR_ID_SCHEME, "scheme");
                if (scheme != null && !scheme.isEmpty()) {
                    summary.schemes.add(scheme);
                }
            }
        }
        return summary;
    }

    /** filter 是否包含全部给定 action / category（editManifest 找 MAIN+LAUNCHER 用）。 */
    private static boolean filterHas(FilterSummary summary, String[] actions,
                                     String[] categories) {
        for (String action : actions) {
            if (!summary.actions.contains(action)) {
                return false;
            }
        }
        for (String category : categories) {
            if (!summary.categories.contains(category)) {
                return false;
            }
        }
        return true;
    }

    /**
     * 「已有 filter 是否等价」判断（幂等检查与自检共用）。
     *
     * <p>{@code requireNoMime} 为真时要求 filter **没有**任何 mimeType：文件管理器 /
     * QQ 发的无类型 VIEW 只匹配不带 mimeType 的 filter，带 {@code *&#47;*} 的反而匹配不上。
     */
    private static boolean summaryMatches(FilterSummary summary, String[] actions,
                                          String[] categories, String[] mimeTypes,
                                          boolean requireNoMime, String[] schemes) {
        for (String action : actions) {
            if (!summary.actions.contains(action)) {
                return false;
            }
        }
        if (categories.length > 0) {
            for (String category : categories) {
                if (!summary.categories.contains(category)) {
                    return false;
                }
            }
        }
        if (requireNoMime) {
            if (!summary.mimeTypes.isEmpty()) {
                return false;
            }
        } else if (mimeTypes.length > 0) {
            for (String mime : mimeTypes) {
                if (!summary.mimeTypes.contains(mime)) {
                    return false;
                }
            }
        }
        if (schemes.length > 0) {
            for (String scheme : schemes) {
                if (!summary.schemes.contains(scheme)) {
                    return false;
                }
            }
        }
        return true;
    }

    /** 过滤掉 null / 空串（axml.py 里的 `[a for a in values if a]`）。 */
    private static String[] nonEmpty(String[] values) {
        if (values == null) {
            return new String[0];
        }
        List<String> out = new ArrayList<>(values.length);
        for (String value : values) {
            if (value != null && !value.isEmpty()) {
                out.add(value);
            }
        }
        return out.toArray(new String[0]);
    }

    // ------------------------------------------------------------------
    // 自检（改完重新解析产物，逐条核对；失败直接抛 IOException）
    // ------------------------------------------------------------------

    private static void verifyEditManifest(byte[] result, String pkg, String activity,
                                           String label, String stripLauncherFrom)
            throws IOException {
        Document doc = parse(result);
        StringPool pool = doc.pool;
        require(result.length == doc.rootSize, "自检失败：根块 size 与文件长度不一致");

        // 1) 包名
        Attribute pkgAttr = doc.root.findAttrByName("package");
        require(pkgAttr != null && pkgAttr.type == TYPE_STRING
                && pkg.equals(pool.get(pkgAttr.data)), "自检失败：package 未改写");

        // 2) 新 Activity 必须是 <application> 的第一个子元素，且带 theme/label/exported
        Element application = doc.root.firstChild("application");
        require(application != null, "自检失败：<application> 丢了");
        require(!application.children.isEmpty(), "自检失败：<application> 没有子元素");
        Element first = application.children.get(0);
        require("activity".equals(first.name), "自检失败：第一个子元素不是 <activity>");
        require(activity.equals(first.androidString(pool, ATTR_ID_NAME, "name")),
                "自检失败：新 Activity 不在 <application> 第一位");

        Attribute themeAttr = first.findAttrByResid(ATTR_ID_THEME);
        require(themeAttr != null, "自检失败：新 Activity 没有 theme");
        Attribute labelAttr = first.findAttrByResid(ATTR_ID_LABEL);
        require(labelAttr != null && labelAttr.type == TYPE_STRING
                && label.equals(pool.get(labelAttr.data)),
                "自检失败：label 不是字符串或值不对");
        Attribute exportedAttr = first.findAttrByResid(ATTR_ID_EXPORTED);
        require(exportedAttr != null && exportedAttr.type == TYPE_INT_BOOLEAN
                && exportedAttr.data != 0, "自检失败：exported 不对");

        boolean foundFilter = false;
        for (Element intentFilter : first.iterChildren("intent-filter")) {
            FilterSummary summary = filterSummary(intentFilter, pool);
            if (summary.actions.contains(MAIN_ACTION)
                    && summary.categories.contains(LAUNCHER_CATEGORY)) {
                foundFilter = true;
            }
        }
        require(foundFilter, "自检失败：新 Activity 没有 MAIN/LAUNCHER intent-filter");

        // 3) theme 必须与被顶替 Activity 的一致；被顶替 Activity 不许再带 MAIN
        Element target = findNamedActivity(doc, pool, stripLauncherFrom);
        require(target != null, "自检失败：" + stripLauncherFrom + " 丢了");
        Attribute targetTheme = target.findAttrByResid(ATTR_ID_THEME);
        require(targetTheme != null && targetTheme.type == themeAttr.type
                && targetTheme.data == themeAttr.data, "自检失败：theme 没抄对");
        for (Element intentFilter : target.iterChildren("intent-filter")) {
            for (Element child : intentFilter.children) {
                if (!"action".equals(child.name)) {
                    continue;
                }
                String value = child.androidString(pool, ATTR_ID_NAME, "name");
                if (MAIN_ACTION.equals(value)) {
                    throw err("自检失败：" + stripLauncherFrom + " 上还有 " + value);
                }
            }
        }
    }

    private static void verifyAddIntentFilter(byte[] result, String activity, String[] actions,
                                              String[] categories, String[] mimeTypes,
                                              boolean requireNoMime, String[] schemes)
            throws IOException {
        Document doc = parse(result);
        require(result.length == doc.rootSize, "自检失败：根块 size 与文件长度不一致");
        Element target = findNamedActivity(doc, doc.pool, activity);
        require(target != null, "自检失败：改完找不到目标 <activity>");
        for (Element intentFilter : target.iterChildren("intent-filter")) {
            if (summaryMatches(filterSummary(intentFilter, doc.pool), actions, categories,
                    mimeTypes, requireNoMime, schemes)) {
                return;
            }
        }
        throw err("自检失败：没有插进 intent-filter");
    }

    private static void verifySetActivityAttrs(byte[] result, String activity,
                                               Map<String, Object> attrs, int childCount)
            throws IOException {
        Document doc = parse(result);
        require(result.length == doc.rootSize, "自检失败：根块 size 与文件长度不一致");
        Element got = doc.root.firstChild("application") == null ? null
                : findTagWithName(doc, "activity", activity);
        require(got != null, "自检失败：改完找不到 <activity>");
        require(got.children.size() == childCount,
                "自检失败：子元素数量变了（" + childCount + " → " + got.children.size() + "）");
        verifyAttrs(doc, got, attrs);
    }

    private static void verifyAddActivity(byte[] result, String name,
                                          Map<String, Object> values, int oldChildCount)
            throws IOException {
        Document doc = parse(result);
        require(result.length == doc.rootSize, "自检失败：根块 size 与文件长度不一致");
        Element got = findNamedActivity(doc, doc.pool, name);
        require(got != null, "自检失败：新 Activity 没插进去");
        require(got.parent != null && "application".equals(got.parent.name),
                "自检失败：新 Activity 不在 <application> 下");
        require(got.children.isEmpty(), "自检失败：新 Activity 不该有子元素");
        Element application = doc.root.firstChild("application");
        require(application != null && application.children.size() == oldChildCount + 1,
                "自检失败：<application> 的子元素数量不对");
        verifyAttrs(doc, got, values);
    }

    private static void verifyAddPermission(byte[] result, String permission)
            throws IOException {
        Document doc = parse(result);
        require(result.length == doc.rootSize, "自检失败：根块 size 与文件长度不一致");
        Element application = doc.root.firstChild("application");
        require(application != null, "自检失败：<application> 丢了");
        int applicationIndex = doc.root.children.indexOf(application);
        int permissionIndex = -1;
        for (int i = 0; i < doc.root.children.size(); i++) {
            Element child = doc.root.children.get(i);
            if ("uses-permission".equals(child.name)
                    && permission.equals(child.androidString(doc.pool, ATTR_ID_NAME, "name"))) {
                permissionIndex = i;
            }
        }
        require(permissionIndex >= 0, "自检失败：uses-permission 没插进去");
        require(permissionIndex < applicationIndex,
                "自检失败：uses-permission 不在 <application> 之前");
    }

    /** 按标签 + android:name 找元素（activity 以外的标签也能用）。 */
    private static Element findTagWithName(Document doc, String tag, String name)
            throws IOException {
        for (Element element : doc.elements) {
            if (!tag.equals(element.name)) {
                continue;
            }
            if (name == null || name.equals(element.androidString(doc.pool, ATTR_ID_NAME, "name"))) {
                return element;
            }
        }
        return null;
    }

    /** 校验一批属性确实按给定值写进去了（按取值类型分别核对）。 */
    private static void verifyAttrs(Document doc, Element element,
                                    Map<String, Object> attrs) throws IOException {
        for (Map.Entry<String, Object> entry : attrs.entrySet()) {
            Integer resid = ANDROID_ATTR_IDS.get(entry.getKey());
            if (resid == null) {
                continue;               // 调用方已校验过名字，这里只是兜底
            }
            Attribute attr = element.findAttrByResid(resid.intValue());
            require(attr != null, "自检失败：" + entry.getKey() + " 没写进去");
            Object value = entry.getValue();
            if (value instanceof Boolean) {
                require(attr.type == TYPE_INT_BOOLEAN
                                && (attr.data != 0) == ((Boolean) value).booleanValue(),
                        "自检失败：" + entry.getKey() + " 的布尔值不对");
            } else if (value instanceof String) {
                require(attr.type == TYPE_STRING && value.equals(doc.pool.get(attr.data)),
                        "自检失败：" + entry.getKey() + " 的字符串值不对");
            } else if (value instanceof RefValue) {
                require(attr.type == TYPE_REFERENCE
                                && attr.data == ((RefValue) value).resid,
                        "自检失败：" + entry.getKey() + " 的引用值不对");
            } else if (value instanceof Integer) {
                require(attr.type == TYPE_INT_DEC
                                && attr.data == ((Integer) value).intValue(),
                        "自检失败：" + entry.getKey() + " 的整数值不对");
            }
        }
    }

    // ------------------------------------------------------------------
    // JSON（手写，避免引第三方库，也避免 android.util.JsonWriter）
    // ------------------------------------------------------------------

    private static String rootAttrString(Document doc, String name) throws IOException {
        Attribute attr = doc.root.findAttrByName(name);
        if (attr == null || attr.type != TYPE_STRING) {
            return null;
        }
        return doc.pool.get(attr.data);
    }

    private static void jsonKey(StringBuilder sb, String name, boolean first) {
        if (!first) {
            sb.append(',');
        }
        sb.append(quote(name)).append(':');
    }

    private static void appendJsonString(StringBuilder sb, String value) {
        if (value == null) {
            sb.append("null");
        } else {
            sb.append(quote(value));
        }
    }

    /** JSON 字符串转义（引号 / 反斜杠 / 控制字符；中文原样保留 UTF-8）。 */
    private static String quote(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder(value.length() + 2);
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                case '\b':
                    sb.append("\\b");
                    break;
                case '\f':
                    sb.append("\\f");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append("\\u").append(hex4(c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // 字节读写 / 断言
    // ------------------------------------------------------------------

    private static int u8(byte[] data, int offset) throws IOException {
        if (offset < 0 || offset + 1 > data.length) {
            throw err("读取越界（1 字节 @" + hex(offset) + "，文件 " + data.length + " 字节）");
        }
        return data[offset] & 0xFF;
    }

    private static int u16(byte[] data, int offset) throws IOException {
        if (offset < 0 || offset + 2 > data.length) {
            throw err("读取越界（2 字节 @" + hex(offset) + "，文件 " + data.length + " 字节）");
        }
        return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8);
    }

    /** 读一个小端 u32，按 int 返回（0xFFFFFFFF 就是 NO_INDEX / -1）。 */
    private static int u32(byte[] data, int offset) throws IOException {
        if (offset < 0 || offset + 4 > data.length) {
            throw err("读取越界（4 字节 @" + hex(offset) + "，文件 " + data.length + " 字节）");
        }
        return (data[offset] & 0xFF)
                | ((data[offset + 1] & 0xFF) << 8)
                | ((data[offset + 2] & 0xFF) << 16)
                | ((data[offset + 3] & 0xFF) << 24);
    }

    private static void putU16(byte[] out, int offset, int value) {
        out[offset] = (byte) (value & 0xFF);
        out[offset + 1] = (byte) ((value >>> 8) & 0xFF);
    }

    private static void putU32(byte[] out, int offset, int value) {
        out[offset] = (byte) (value & 0xFF);
        out[offset + 1] = (byte) ((value >>> 8) & 0xFF);
        out[offset + 2] = (byte) ((value >>> 16) & 0xFF);
        out[offset + 3] = (byte) ((value >>> 24) & 0xFF);
    }

    private static void writeU16(ByteArrayOutputStream out, int value) {
        out.write(value & 0xFF);
        out.write((value >>> 8) & 0xFF);
    }

    private static void writeU32(ByteArrayOutputStream out, int value) {
        out.write(value & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 24) & 0xFF);
    }

    private static void require(boolean condition, String message) throws IOException {
        if (!condition) {
            throw new IOException(message);
        }
    }

    private static IOException err(String message) {
        return new IOException(message);
    }

    private static String hex(int value) {
        return "0x" + Integer.toHexString(value);
    }

    private static String hex4(int value) {
        return "" + HEX_DIGITS[(value >>> 12) & 0xF] + HEX_DIGITS[(value >>> 8) & 0xF]
                + HEX_DIGITS[(value >>> 4) & 0xF] + HEX_DIGITS[value & 0xF];
    }

    private static String hex8(int value) {
        return "" + HEX_DIGITS[(value >>> 28) & 0xF] + HEX_DIGITS[(value >>> 24) & 0xF]
                + HEX_DIGITS[(value >>> 20) & 0xF] + HEX_DIGITS[(value >>> 16) & 0xF]
                + HEX_DIGITS[(value >>> 12) & 0xF] + HEX_DIGITS[(value >>> 8) & 0xF]
                + HEX_DIGITS[(value >>> 4) & 0xF] + HEX_DIGITS[value & 0xF];
    }
}
