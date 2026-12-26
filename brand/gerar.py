"""Gera os SVGs da marca. Uso: python brand/gerar.py brand   (precisa de fonttools)"""
import os, sys

OUT = sys.argv[1]
ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..")
INK, DEEP, LAV, SNOW = "#15101F", "#7C5CFC", "#B49CFF", "#F6F2FF"
# Barras de som em forma de chama: (posição, topo, base) numa grade de 512. A do meio está acesa.
BARS = [(108, 236, 332), (182, 164, 372), (256, 92, 420), (330, 196, 388), (404, 262, 340)]
LIT = 2
W = 46


def bar(x, a, b, w=W, fill=INK):
    return f'<rect x="{x - w / 2:g}" y="{a:g}" width="{w:g}" height="{b - a:g}" rx="{w / 2:g}" fill="{fill}"/>'


def mark(fill, lit, bars=BARS, w=W, at=LIT):
    return "".join(bar(x, a, b, w, lit if i == at else fill) for i, (x, a, b) in enumerate(bars))


def svg(w, h, body, title):
    return f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 {w:g} {h:g}" role="img" aria-label="{title}"><title>{title}</title>{body}</svg>\n'


def save(name, s):
    open(os.path.join(OUT, name), "w", encoding="utf-8").write(s)


TILE = (
    f'<defs><linearGradient id="g" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#C2B0FF"/><stop offset="1" stop-color="#8460FA"/></linearGradient>'
    f'<radialGradient id="l" gradientUnits="userSpaceOnUse" cx="256" cy="236" r="210" gradientTransform="translate(256 0) scale(.72 1) translate(-256 0)"><stop offset="0" stop-color="#FFF" stop-opacity=".6"/><stop offset="1" stop-color="#FFF" stop-opacity="0"/></radialGradient></defs>'
)
save("icone-app.svg", svg(512, 512, TILE + '<rect width="512" height="512" rx="124" fill="url(#g)"/><rect width="512" height="512" rx="124" fill="url(#l)"/>' + mark(INK, "#FFFFFF"), "Lume"))
# 16 px: três barras largas em pixels inteiros.
small = [(4, 6, 11), (8, 3, 13), (12, 7, 12)]
save("icone-16.svg", svg(16, 16, '<rect width="16" height="16" rx="4" fill="#9A7DFF"/>' + mark(INK, "#FFF", small, 2, 1), "Lume"))
GRAD = f'<defs><linearGradient id="g" gradientUnits="userSpaceOnUse" x1="0" y1="110" x2="0" y2="425"><stop offset="0" stop-color="#E6DCFF"/><stop offset="1" stop-color="{DEEP}"/></linearGradient></defs>'
save("simbolo.svg", svg(512, 512, GRAD + mark("url(#g)", "#FFFFFF"), "Lume"))
save("simbolo-mono.svg", svg(512, 512, mark(INK, INK), "Lume"))


def text(s, size, x, y, fill):
    from fontTools.pens.svgPathPen import SVGPathPen
    from fontTools.pens.transformPen import TransformPen
    from fontTools.ttLib import TTFont
    from fontTools.varLib.instancer import instantiateVariableFont
    f = instantiateVariableFont(TTFont(os.path.join(ROOT, "crates/app/ui/fonts/Outfit.ttf")), {"wght": 600})
    gs, cmap, k, out = f.getGlyphSet(), f.getBestCmap(), size / f["head"].unitsPerEm, ""
    for c in s:
        p = SVGPathPen(gs, ntos=lambda v: f"{v:.1f}".rstrip("0").rstrip("."))
        gs[cmap[ord(c)]].draw(TransformPen(p, (k, 0, 0, -k, x, y)))
        out += p.getCommands()
        x += gs[cmap[ord(c)]].width * k - size * 0.012
    return f'<path d="{out}" fill="{fill}"/>', x


for name, ink, a, b, sp in (("escuro", SNOW, "#E6DCFF", "#8F70FF", "#FFFFFF"), ("claro", INK, "#8F70FF", "#5B3BE0", "#5B3BE0")):
    t, end = text("lume", 330, 470, 372, ink)
    g = f'<defs><linearGradient id="g" gradientUnits="userSpaceOnUse" x1="0" y1="110" x2="0" y2="425"><stop offset="0" stop-color="{a}"/><stop offset="1" stop-color="{b}"/></linearGradient></defs>'
    save(f"logotipo-{name}.svg", svg(end - 70, 336, g + f'<g transform="translate(-78 -88)">{mark("url(#g)", sp)}{t}</g>', "Lume"))

# Bandeja: cada estado tem uma forma, não só uma cor.
def tray(name, body):
    save(f"bandeja-{name}.svg", svg(16, 16, f'<rect width="16" height="16" rx="4" fill="{INK}"/>' + body, f"Lume: {name}"))
bars3 = lambda c, lit="#FFF": mark(c, lit, small, 2, 1)
tray("ocioso", bars3(LAV))
tray("gravando", '<circle cx="8" cy="8" r="4.5" fill="#FF5470"/>')
tray("pausado", '<rect x="4.5" y="4" width="2.5" height="8" rx="1" fill="#FFD27A"/><rect x="9" y="4" width="2.5" height="8" rx="1" fill="#FFD27A"/>')
tray("buffer", bars3("#5CE0B8") + '<circle cx="13" cy="3" r="2.5" fill="#5CE0B8"/>')
