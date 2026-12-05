# -*- coding: utf-8 -*-
"""
RARDS · NIKO OS 主题素材生成

把 niko/ 里原始的大图处理成 assets/niko/ 下打包用的成品：
裁剪掉不该出现的字 / 标 / 水印，压到适合 420×935 @3x webview 的尺寸。

用法：
    python tools/ui-assets.py

注意：
    niko/          原始图（人工挑的，见 SOURCES）
    assets/niko/   产物，make-apk.ps1 会把整个目录塞进 assets/niko/
"""
import os
import random
from PIL import Image, ImageDraw, ImageFilter

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
RAW = os.path.join(ROOT, 'niko')
OUT = os.path.join(ROOT, 'assets', 'niko')
os.makedirs(OUT, exist_ok=True)

# 源文件 → (输出名, 说明)
SOURCES = {
    'welcome': 'faed492dcf7153b8fe79661b0bc5711c.jpg',  # 夜晚星海，Niko 抱着灯和书（竖图）
    'home':    '413ff7a3ed7062fcb6cb5dfa8fdf80d3.jpg',  # 夜里抱灯，暖光照脸
    'mods':    '84a4ab3711b55e4c85b74b3adeca6011.jpg',  # 紫色星空，另一个角色抱着光球
    'logs':    '487c16d70d10dbe0bc3d5c5a7efcb0ca.png',  # 霓虹城市阳台，Niko 与灯笼
    'pet':     '6332ccdef1ff452076ae02f43d5bbbbc.png',  # 96px 像素 Niko（带透明底）
}


def load(key):
    p = os.path.join(RAW, SOURCES[key])
    if not os.path.exists(p):
        raise SystemExit('缺少原图: ' + p)
    return Image.open(p).convert('RGB')


def save_jpg(im, name, q=83):
    p = os.path.join(OUT, name)
    im.save(p, 'JPEG', quality=q, optimize=True, progressive=True)
    print('%-22s %5dx%-5d %6.1f KB' % (name, im.width, im.height, os.path.getsize(p) / 1024))


# ---------------------------------------------------------------- 场景图
# 开屏：整张竖图，顶部夜空正好放标题
im = load('welcome').resize((1000, 1778), Image.LANCZOS)
save_jpg(im, 'scene-welcome.jpg', 82)

# 首页 hero：裁掉原图下半部分手写的 "Thank you for your request!"
im = load('home').crop((0, 0, 900, 860)).resize((820, 783), Image.LANCZOS)
save_jpg(im, 'scene-home.jpg', 84)

# 模组页背景：整张压暗用的，尺寸小一点
im = load('mods').resize((820, 1004), Image.LANCZOS)
save_jpg(im, 'scene-mods.jpg', 80)

# 日志页背景：裁掉右下角作者签名，只留 Niko、狐狸和灯笼
im = load('logs').crop((700, 120, 1800, 1000)).resize((1000, 800), Image.LANCZOS)
save_jpg(im, 'scene-logs.jpg', 82)

# 像素伙伴：原图 96px，最近邻放大 3 倍，保证色块边缘干净
p = Image.open(os.path.join(RAW, SOURCES['pet'])).convert('RGBA')
p = p.crop(p.getbbox()) if p.getbbox() else p
p = p.resize((p.width * 3, p.height * 3), Image.NEAREST)
p.save(os.path.join(OUT, 'pet.png'), optimize=True)
print('%-22s %5dx%-5d %6.1f KB' % ('pet.png', p.width, p.height,
                                   os.path.getsize(os.path.join(OUT, 'pet.png')) / 1024))


# ---------------------------------------------------------------- 纸纹 / 颗粒
def paper(size=640, seed=7):
    rnd = random.Random(seed)
    base = Image.new('RGB', (size, size), (243, 233, 214))
    # 低频斑驳
    noise = Image.new('L', (size // 8, size // 8))
    noise.putdata([rnd.randint(118, 138) for _ in range((size // 8) ** 2)])
    noise = noise.resize((size, size), Image.BICUBIC).filter(ImageFilter.GaussianBlur(2))
    px = base.load()
    np_ = noise.load()
    for y in range(size):
        for x in range(size):
            d = (np_[x, y] - 128) // 3
            r, g, b = px[x, y]
            px[x, y] = (max(0, min(255, r + d)), max(0, min(255, g + d)), max(0, min(255, b + d - 2)))
    # 纤维：极淡的短斜线
    d = ImageDraw.Draw(base, 'RGBA')
    for _ in range(420):
        x, y = rnd.randrange(size), rnd.randrange(size)
        ln = rnd.randint(2, 9)
        a = rnd.choice([(255, 255, 255, 16), (150, 130, 100, 10), (255, 255, 255, 8)])
        d.line([(x, y), (x + ln, y + rnd.choice([-1, 0, 1]))], fill=a, width=1)
    return base


p = os.path.join(OUT, 'paper.jpg')
paper().save(p, 'JPEG', quality=86, optimize=True)
print('%-22s %5dx%-5d %6.1f KB' % ('paper.jpg', 640, 640, os.path.getsize(p) / 1024))

# 颗粒：整屏叠一层，压住大图的数码感（16 级灰度，压完 1 KB 出头）
size = 64
rnd = random.Random(11)
levels = [0, 40, 70, 100, 130, 160, 190, 220, 255]
grain = Image.new('L', (size, size))
grain.putdata([rnd.choice(levels) for _ in range(size * size)])
p = os.path.join(OUT, 'grain.png')
grain.save(p, optimize=True)
print('%-22s %5dx%-5d %6.1f KB' % ('grain.png', size, size, os.path.getsize(p) / 1024))

print('\n输出目录:', OUT)
