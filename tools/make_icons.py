"""Draws the Terminal tab icons (a ">_" prompt in a rounded window) as 34x34 PNGs.

Matches the editor's own tool tab icons: 34x34 pixels shown at 17x17, grey when
idle, white when selected or hovered. Standard library only.

    python tools/make_icons.py
"""

import os
import struct
import zlib

SIZE = 34
SCALE = 4  # supersampling factor for anti-aliasing
OUT = os.path.join(os.path.dirname(__file__), "..", "editor_terminal", "icons")
COLORS = {"grey": (127, 128, 131), "white": (255, 255, 255)}


def inside_rounded_rect(x, y, x0, y0, x1, y1, r):
    cx = min(max(x, x0 + r), x1 - r)
    cy = min(max(y, y0 + r), y1 - r)
    return (x - cx) ** 2 + (y - cy) ** 2 <= r * r and x0 <= x <= x1 and y0 <= y <= y1


def dist_to_segment(px, py, ax, ay, bx, by):
    dx, dy = bx - ax, by - ay
    t = max(0.0, min(1.0, ((px - ax) * dx + (py - ay) * dy) / (dx * dx + dy * dy)))
    qx, qy = ax + t * dx, ay + t * dy
    return ((px - qx) ** 2 + (py - qy) ** 2) ** 0.5


def coverage(x, y):
    """1 if the point (in 34x34 icon units) is ink, else 0."""
    # Window outline: outer rounded rect minus inner rounded rect.
    outer = inside_rounded_rect(x, y, 2, 4, 32, 30, 4)
    inner = inside_rounded_rect(x, y, 4.6, 6.6, 29.4, 27.4, 2)
    if outer and not inner:
        return 1
    # ">" chevron.
    if min(dist_to_segment(x, y, 9, 11.5, 15, 17), dist_to_segment(x, y, 15, 17, 9, 22.5)) <= 1.4:
        return 1
    # "_" cursor.
    if 17 <= x <= 25 and 21.2 <= y <= 23.8:
        return 1
    return 0


def png(width, height, rgba_rows):
    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data) & 0xFFFFFFFF)

    raw = b"".join(b"\x00" + bytes(row) for row in rgba_rows)
    return (b"\x89PNG\r\n\x1a\n"
            + chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 6, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(raw, 9))
            + chunk(b"IEND", b""))


def main():
    os.makedirs(OUT, exist_ok=True)
    alpha = []
    for py in range(SIZE):
        row = []
        for px in range(SIZE):
            hits = sum(coverage(px + (sx + 0.5) / SCALE, py + (sy + 0.5) / SCALE)
                       for sx in range(SCALE) for sy in range(SCALE))
            row.append(round(255 * hits / (SCALE * SCALE)))
        alpha.append(row)
    for name, (r, g, b) in COLORS.items():
        rows = [[c for a in row for c in (r, g, b, a)] for row in alpha]
        path = os.path.join(OUT, f"terminal-{name}.png")
        with open(path, "wb") as f:
            f.write(png(SIZE, SIZE, rows))
        print("wrote", os.path.normpath(path))


if __name__ == "__main__":
    main()
