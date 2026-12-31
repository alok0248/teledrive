# Gera assets/icon.png (512) e assets/icon.ico (16-256): HD neon com símbolo de infinito e nuvem.
import math, os
from PIL import Image, ImageDraw, ImageFilter

S = 1024
AQUI = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(AQUI, '..', 'assets')
os.makedirs(OUT, exist_ok=True)

def grad(w, h, c1, c2):
    g = Image.new('RGBA', (w, h))
    px = g.load()
    for y in range(h):
        for x in range(w):
            t = (x / w * 0.6 + y / h * 0.4)
            px[x, y] = tuple(int(c1[i] + (c2[i] - c1[i]) * t) for i in range(3)) + (255,)
    return g

CIANO, VERDE = (34, 225, 255), (61, 255, 154)
img = Image.new('RGBA', (S, S), (0, 0, 0, 0))

# fundo: quadrado arredondado escuro
base = Image.new('RGBA', (S, S), (0, 0, 0, 0))
ImageDraw.Draw(base).rounded_rectangle((40, 40, S - 40, S - 40), 210, fill=(9, 16, 28, 255), outline=(28, 46, 70, 255), width=10)
img.alpha_composite(base)

# corpo do HD (máscara) com gradiente neon
mask = Image.new('L', (S, S), 0)
d = ImageDraw.Draw(mask)
d.rounded_rectangle((170, 330, S - 170, 760), 90, fill=255)
d.rounded_rectangle((200, 360, S - 200, 730), 70, fill=0)  # vazado: só contorno grosso
corpo = grad(S, S, CIANO, VERDE)
brilho = Image.new('RGBA', (S, S), (0, 0, 0, 0))
brilho.paste(corpo, (0, 0), mask)
glow = brilho.filter(ImageFilter.GaussianBlur(28))
img.alpha_composite(glow)
img.alpha_composite(brilho)

# símbolo de infinito (lemniscata) dentro do HD
inf = Image.new('L', (S, S), 0)
di = ImageDraw.Draw(inf)
cx, cy, a = S / 2, 545, 215
pts = []
for i in range(2881):
    t = i / 2880 * 2 * math.pi
    den = 1 + math.sin(t) ** 2
    pts.append((cx + a * math.cos(t) / den, cy + a * math.sin(t) * math.cos(t) / den * 1.25))
for (px_, py_) in pts:
    di.ellipse((px_ - 23, py_ - 23, px_ + 23, py_ + 23), fill=255)
inf_cor = Image.new('RGBA', (S, S), (0, 0, 0, 0))
inf_cor.paste(grad(S, S, VERDE, CIANO), (0, 0), inf)
img.alpha_composite(inf_cor.filter(ImageFilter.GaussianBlur(18)))
img.alpha_composite(inf_cor)

# LEDs do HD
dl = ImageDraw.Draw(img)
for i, c in enumerate([VERDE, CIANO]):
    x = S - 290 + i * 52
    dl.ellipse((x, 680, x + 26, 706), fill=c + (255,))

# avião de papel (envio) no canto superior — forma própria, não logotipo
plane = Image.new('RGBA', (S, S), (0, 0, 0, 0))
dp = ImageDraw.Draw(plane)
dp.polygon([(600, 250), (860, 150), (790, 330)], fill=(230, 245, 255, 255))
dp.polygon([(700, 268), (860, 150), (720, 320)], fill=(170, 220, 240, 255))
img.alpha_composite(plane.filter(ImageFilter.GaussianBlur(10)))
img.alpha_composite(plane)

png = img.resize((512, 512), Image.LANCZOS)
png.save(os.path.join(OUT, 'icon.png'))
img.save(os.path.join(OUT, 'icon.ico'), sizes=[(16, 16), (24, 24), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)])
print('ok')
