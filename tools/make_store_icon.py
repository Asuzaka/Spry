"""Draws the Spry icon as a 512x512 PNG for the store listings (no image libraries needed).

The shapes match app/src/main/res/drawable/ic_launcher_foreground.xml on its 108-unit canvas.
Usage: python tools/make_store_icon.py [out.png]
"""
import math
import struct
import sys
import zlib

SIZE = 512
SS = 4  # samples per pixel per axis
# Stores show the icon as a full square, not inside a launcher mask: enlarge the art around
# its visual centre.
ZOOM = 1.4
CX, CY = 53, 55

BG = (0x43, 0x38, 0xCA)
WHITE = (0xFF, 0xFF, 0xFF)
FOLD = (0xA5, 0xB4, 0xFC)


def arc(cx, cy, r, a0, a1, steps=12):
    return [(cx + r * math.cos(math.radians(a0 + (a1 - a0) * i / steps)),
             cy + r * math.sin(math.radians(a0 + (a1 - a0) * i / steps))) for i in range(steps + 1)]


def page():
    """Page outline with the top-right corner cut for the fold and 4-unit rounded corners."""
    return ([(54, 34), (68, 34), (76, 42)] + arc(72, 72, 4, 0, 90) + arc(54, 72, 4, 90, 180)
            + arc(54, 38, 4, 180, 270))


def capsule(x0, x1, y, w=4.5):
    r = w / 2
    return arc(x1, y, r, -90, 90) + arc(x0, y, r, 90, 270)


SHAPES = [  # (colour, opacity, polygon in 108-unit icon space)
    (WHITE, 1.0, page()),
    (FOLD, 1.0, [(68, 34), (68, 42), (76, 42)]),
    (WHITE, 1.0, capsule(35, 44, 46)),
    (WHITE, 0.75, capsule(30, 44, 55)),
    (WHITE, 0.5, capsule(37, 44, 64)),
]


def coverage(poly, scale):
    """Per-pixel coverage (0..SS*SS) of a polygon, by even-odd scanlines at SS x SS samples."""
    pts = [((CX + (x - CX) * ZOOM) * scale, (CY + (y - CY) * ZOOM) * scale) for x, y in poly]
    cov = [bytearray(SIZE) for _ in range(SIZE)]
    n = len(pts)
    for sy in range(SIZE * SS):
        y = (sy + 0.5) / SS
        xs = []
        for i in range(n):
            x0, y0 = pts[i]
            x1, y1 = pts[(i + 1) % n]
            if (y0 <= y < y1) or (y1 <= y < y0):
                xs.append(x0 + (y - y0) * (x1 - x0) / (y1 - y0))
        xs.sort()
        row = cov[sy // SS]
        for a, b in zip(xs[0::2], xs[1::2]):
            s0 = max(0, int(a * SS + 0.5))
            s1 = min(SIZE * SS, int(b * SS + 0.5))
            for sx in range(s0, s1):
                row[sx // SS] += 1
    return cov


def main():
    out = sys.argv[1] if len(sys.argv) > 1 else "icon.png"
    scale = SIZE / 108.0
    img = [[list(BG) for _ in range(SIZE)] for _ in range(SIZE)]
    full = SS * SS
    for colour, opacity, poly in SHAPES:
        cov = coverage(poly, scale)
        for y in range(SIZE):
            row, crow = img[y], cov[y]
            for x in range(SIZE):
                c = crow[x]
                if c:
                    a = opacity * c / full
                    px = row[x]
                    for k in range(3):
                        px[k] = round(px[k] * (1 - a) + colour[k] * a)
    raw = b"".join(b"\x00" + bytes(v for px in row for v in px) for row in img)

    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data) & 0xFFFFFFFF)

    png = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", SIZE, SIZE, 8, 2, 0, 0, 0))
    png += chunk(b"IDAT", zlib.compress(raw, 9)) + chunk(b"IEND", b"")
    with open(out, "wb") as f:
        f.write(png)
    print(out)


if __name__ == "__main__":
    main()
