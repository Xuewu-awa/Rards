# -*- coding: utf-8 -*-
"""
把 ui/ 下的三个源文件拼成根目录的 manager.html（APK 打包的就是这一个）。

    python tools/build-ui.py

· ui/app.html   结构（含 /*__INLINE_CSS__*/ 和 /*__INLINE_JS__*/ 两个占位）
· ui/style.css  样式
· ui/app.js     界面逻辑

顺便做两件事：
· 检查 JS 里 $() / getElementById 用到的 id 是否都在结构里（防 null 崩）
· 生成 temp/preview/（manager.html + niko/）给无头浏览器截图用
"""
import json
import os
import re
import shutil
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
UI = os.path.join(ROOT, 'ui')


def read(p):
    with open(p, encoding='utf-8') as f:
        return f.read()


def main():
    app = read(os.path.join(UI, 'app.html'))
    css = read(os.path.join(UI, 'style.css'))
    js = read(os.path.join(UI, 'app.js'))

    if '</style>' in css:
        sys.exit('style.css 里不能出现 </style>')
    if '</script>' in js:
        sys.exit('app.js 里不能出现 </script>')
    for marker in ('/*__INLINE_CSS__*/', '/*__INLINE_JS__*/'):
        if marker not in app:
            sys.exit('app.html 缺少占位: ' + marker)

    # 更新日志灌进去当兜底：真机读 assets/changelog.json，浏览器预览读这一份，
    # 两边内容一样，预览里的页面才不会因为读不到 assets 而空着。
    marker = '/*__CHANGELOG_JSON__*/[]'
    if marker not in js:
        sys.exit('app.js 里少了 FALLBACK_CHANGELOG 占位: ' + marker)
    changelog = json.loads(read(os.path.join(ROOT, 'assets', 'changelog.json')))
    if not isinstance(changelog, list) or not changelog:
        sys.exit('assets/changelog.json 应该是非空数组')
    js = js.replace(marker, '/*__CHANGELOG_JSON__*/' +
                    json.dumps(changelog, ensure_ascii=False, indent=2))

    out = app.replace('/*__INLINE_CSS__*/', css.rstrip() + '\n')
    out = out.replace('/*__INLINE_JS__*/', js.rstrip() + '\n')

    dst = os.path.join(ROOT, 'manager.html')
    with open(dst, 'w', encoding='utf-8', newline='\n') as f:
        f.write(out)
    print('manager.html  %6.1f KB  %d 行' % (os.path.getsize(dst) / 1024, out.count('\n') + 1))

    # ------------------------------------------------------------ id 自检
    html = app
    ids = re.findall(r'\bid="([A-Za-z0-9_-]+)"', html)
    dup = sorted({x for x in ids if ids.count(x) > 1})
    refs = set(re.findall(r"\$\('#([A-Za-z0-9_-]+)'\)", js))
    refs |= set(re.findall(r"getElementById\('([A-Za-z0-9_-]+)'\)", js))
    refs |= set(re.findall(r"setText\('#([A-Za-z0-9_-]+)'", js))
    missing = sorted(refs - set(ids))
    print('id: %d 个，JS 引用 %d 个，重复 %s，缺失 %s'
          % (len(set(ids)), len(refs), dup or '无', missing or '无'))
    if dup or missing:
        sys.exit('id 自检没过')

    # ------------------------------------------------------------ 预览目录
    stage = os.path.join(ROOT, 'temp', 'preview')
    os.makedirs(stage, exist_ok=True)
    shutil.copy2(dst, os.path.join(stage, 'manager.html'))
    src_img = os.path.join(ROOT, 'assets', 'niko')
    dst_img = os.path.join(stage, 'niko')
    if os.path.isdir(dst_img):
        shutil.rmtree(dst_img)
    shutil.copytree(src_img, dst_img)
    shutil.copy2(os.path.join(UI, 'preview.html'), os.path.join(ROOT, 'temp', 'preview.html'))

    # 根目录 niko/ 里也补一份成品：直接双击 manager.html 时图片也能出来
    # （APK 只打包 assets/niko/，不受影响；niko/ 里的原始图不会被覆盖）
    root_img = os.path.join(ROOT, 'niko')
    for name in os.listdir(src_img):
        shutil.copy2(os.path.join(src_img, name), os.path.join(root_img, name))
    print('预览: temp/preview.html  (420×935)')
    print('根目录 niko/ 已补 %d 张成品（本地预览用）' % len(os.listdir(src_img)))


if __name__ == '__main__':
    main()
