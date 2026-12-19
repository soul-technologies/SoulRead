from PIL import Image, ImageDraw
S = 1024
GOLD = (242, 180, 65, 255)
GOLD_D = (198, 141, 43, 255)
INK = (11, 18, 32, 255)
PAPER = (233, 238, 245, 255)
TEAL = (72, 209, 190, 255)

def rounded(draw, box, r, fill=None, outline=None, width=1):
    draw.rounded_rectangle(box, radius=r, fill=fill, outline=outline, width=width)

def glyph(size=1024):
    img = Image.new('RGBA', (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    u = size / 1024.0
    def s(v): return v * u
    # gold ring: the "soul" of the drive
    d.ellipse([s(150), s(150), s(874), s(874)], outline=GOLD, width=int(s(30)))
    # open page / book lines above the drive
    for i, w in enumerate((300, 240, 170)):
        y = s(300 + i * 62)
        rounded(d, [s(512 - w / 2), y, s(512 + w / 2), y + s(34)], s(17), fill=GOLD if i == 0 else GOLD_D)
    # drive body
    rounded(d, [s(266), s(520), s(758), s(742)], s(46), fill=PAPER)
    # drive slot
    rounded(d, [s(330), s(586), s(560), s(602)], s(8), fill=(150, 163, 180, 255))
    # connector notch
    rounded(d, [s(596), s(580), s(700), s(608)], s(12), fill=INK)
    # LED
    d.ellipse([s(600), s(660), s(668), s(728)], fill=TEAL)
    return img

def background(size=1024):
    img = Image.new('RGBA', (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    u = size / 1024.0
    def s(v): return v * u
    rounded(d, [0, 0, size - 1, size - 1], int(s(220)), fill=INK)
    # faint inner glow band
    for i in range(40):
        a = int(10 * (1 - i / 40.0))
        rounded(d, [s(40 + i), s(40 + i), s(984 - i), s(984 - i)], int(s(200)), outline=(242, 180, 65, a), width=int(s(2)))
    return img

bg = background()
g = glyph()
icon = Image.alpha_composite(bg, g)
icon.save('art/icon-1024.png')

# launcher foreground: glyph only, sized to the adaptive-icon safe zone
fg = Image.new('RGBA', (432, 432), (0, 0, 0, 0))
inner = glyph(432).resize((int(432 * 0.62), int(432 * 0.62)), Image.LANCZOS)
off = (432 - inner.width) // 2
fg.paste(inner, (off, off), inner)
fg.save('art/ic_launcher_foreground.png')

# in-app logo (transparent, for the empty state)
logo = Image.new('RGBA', (512, 512), (0, 0, 0, 0))
inner = glyph(512).resize((512, 512), Image.LANCZOS)
logo.paste(inner, (0, 0), inner)
logo.save('art/logo.png')
print('ok')
