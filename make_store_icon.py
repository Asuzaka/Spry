"""Draws the app icon as a 512x512 PNG for the store listings (no image libraries needed).

The shapes are the same as app/src/main/res/drawable/ic_launcher_foreground.xml on a 108-unit
canvas. Usage: python make_store_icon.py [out.png]
"""
import struct
import sys
import zlib

SIZE = 512
SS = 4  # samples per pixel per axis
ZOOM = 1.45

BG = (0x1A, 0x62, 0xC7)
SHAPES = [  # (colour, polygon in 108-unit icon space)
    ((0xFF, 0xFF, 0xFF), [(36, 30), (61, 30), (72, 41), (72, 78), (36, 78)]),
    ((0xB9, 0xD0, 0xF2), [(61, 30), (61, 41), (72, 41)]),
    ((0x1A, 0x62, 0xC7), [(58, 44), (44.5, 61), (53, 61), (49.5, 73), (64, 55), (55.5, 55)]),
]


def coverage(poly, scale):
    """Per-pixel coverage (0..SS*SS) of a polygon, by even-odd scanlines at SS x SS samples."""
    # Stores show the icon as a full square, not inside a launcher mask: enlarge the art.
    pts = [((54 + (x - 54) * ZOOM) * scale, (54 + (y - 54) * ZOOM) * scale) for x, y in poly]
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
    for colour, poly in SHAPES:
        cov = coverage(poly, scale)
        for y in range(SIZE):
            row, crow = img[y], cov[y]
            for x in range(SIZE):
                c = crow[x]
                if c:
                    a = c / full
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
