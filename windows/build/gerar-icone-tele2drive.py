"""Generates the Tele2Drive icon (PNG + multi-size ICO) with no external libraries.

Design: Telegram-blue rounded square, white "drive" body with two vents and an LED,
plus an upload arrow badge. Rendered with 4x supersampling for clean edges.
"""
import math
import os
import struct
import zlib

OUT_DIR = r"E:\Hermes\Projects\TeleDisco-EN\assets"
SS = 4  # supersampling factor

# palette
BG_TOP = (42, 171, 238)     # Telegram blue
BG_BOTTOM = (23, 118, 173)  # deeper blue
WHITE = (255, 255, 255)


def lerp(a, b, t):
    return tuple(int(round(a[i] + (b[i] - a[i]) * t)) for i in range(3))


def rounded_rect(x, y, x0, y0, x1, y1, r):
    """Signed inside test for a rounded rectangle."""
    if x < x0 or x > x1 or y < y0 or y > y1:
        return False
    cx = min(max(x, x0 + r), x1 - r)
    cy = min(max(y, y0 + r), y1 - r)
    dx, dy = x - cx, y - cy
    return dx * dx + dy * dy <= r * r


def circle(x, y, cx, cy, r):
    dx, dy = x - cx, y - cy
    return dx * dx + dy * dy <= r * r


def render(size):
    """Returns RGBA bytes for one square size (size*size*4)."""
    n = size * SS
    px = bytearray(n * n * 4)
    s = size  # design coordinates are the final pixel space

    # geometry in final-pixel units
    pad = s * 0.055
    radius = s * 0.235
    body_x0, body_x1 = s * 0.185, s * 0.815
    body_y0, body_y1 = s * 0.455, s * 0.725
    body_r = s * 0.075
    vent_x0, vent_x1 = s * 0.265, s * 0.615
    vents = [(s * 0.530, s * 0.575), (s * 0.605, s * 0.650)]   # y0, y1 for each vent
    led = (s * 0.725, s * 0.590, s * 0.040)          # cx, cy, r
    badge = (s * 0.700, s * 0.330, s * 0.135)        # cx, cy, r  (upload badge)
    arrow_w = s * 0.030

    for j in range(n):
        y = (j + 0.5) / SS
        for i in range(n):
            x = (i + 0.5) / SS
            idx = (j * n + i) * 4

            if not rounded_rect(x, y, pad, pad, s - pad, s - pad, radius):
                px[idx + 3] = 0
                continue

            # background gradient
            t = (y - pad) / max(1e-6, (s - 2 * pad))
            r, g, b = lerp(BG_TOP, BG_BOTTOM, max(0.0, min(1.0, t)))
            a = 255

            # drive body (white), then details cut into it
            if rounded_rect(x, y, body_x0, body_y0, body_x1, body_y1, body_r):
                r, g, b = WHITE
                if any(rounded_rect(x, y, vent_x0, vy0, vent_x1, vy1, s * 0.022) for vy0, vy1 in vents):
                    r, g, b = lerp(BG_TOP, BG_BOTTOM, 0.55)
                elif circle(x, y, led[0], led[1], led[2]):
                    r, g, b = (61, 255, 154)

            # upload badge on top of everything
            if circle(x, y, badge[0], badge[1], badge[2]):
                r, g, b = WHITE
                ax, ay = badge[0], badge[1]
                shaft = rounded_rect(x, y, ax - arrow_w / 2, ay - s * 0.040, ax + arrow_w / 2, ay + s * 0.060, arrow_w / 2)
                head_y = ay - s * 0.072
                head = (y >= head_y) and (y <= ay - s * 0.008) and abs(x - ax) <= (y - head_y) * 0.95
                if shaft or head:
                    r, g, b = lerp(BG_TOP, BG_BOTTOM, 0.35)

            px[idx], px[idx + 1], px[idx + 2], px[idx + 3] = r, g, b, a

    # downsample
    out = bytearray(size * size * 4)
    for y in range(size):
        for x in range(size):
            rs = gs = bs = as_ = 0
            for dy in range(SS):
                for dx in range(SS):
                    k = ((y * SS + dy) * n + (x * SS + dx)) * 4
                    al = px[k + 3]
                    rs += px[k] * al
                    gs += px[k + 1] * al
                    bs += px[k + 2] * al
                    as_ += al
            o = (y * size + x) * 4
            if as_ == 0:
                out[o:o + 4] = b"\0\0\0\0"
            else:
                out[o] = rs // as_
                out[o + 1] = gs // as_
                out[o + 2] = bs // as_
                out[o + 3] = as_ // (SS * SS)
    return bytes(out)


def png(size, rgba):
    def chunk(tag, data):
        c = struct.pack(">I", len(data)) + tag + data
        return c + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)

    raw = bytearray()
    stride = size * 4
    for y in range(size):
        raw.append(0)
        raw += rgba[y * stride:(y + 1) * stride]
    ihdr = struct.pack(">IIBBBBB", size, size, 8, 6, 0, 0, 0)
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr)
            + chunk(b"IDAT", zlib.compress(bytes(raw), 9)) + chunk(b"IEND", b""))


def ico(images):
    """images: list of (size, png_bytes). PNG-in-ICO, supported since Vista."""
    count = len(images)
    header = struct.pack("<HHH", 0, 1, count)
    offset = 6 + 16 * count
    entries, blobs = b"", b""
    for size, data in images:
        dim = 0 if size >= 256 else size
        entries += struct.pack("<BBBBHHII", dim, dim, 0, 0, 1, 32, len(data), offset)
        blobs += data
        offset += len(data)
    return header + entries + blobs


def main():
    os.makedirs(OUT_DIR, exist_ok=True)
    sizes = [256, 128, 64, 48, 32, 16]
    images = []
    for size in sizes:
        data = png(size, render(size))
        images.append((size, data))
    ico_bytes = ico(images)
    ico_path = os.path.join(OUT_DIR, "icon.ico")
    with open(ico_path, "wb") as f:
        f.write(ico_bytes)

    big = render(512)
    png_path = os.path.join(OUT_DIR, "icon.png")
    with open(png_path, "wb") as f:
        f.write(png(512, big))

    print("wrote", png_path, os.path.getsize(png_path), "bytes")
    print("wrote", ico_path, os.path.getsize(ico_path), "bytes | entries:", [s for s, _ in images])


if __name__ == "__main__":
    main()
