#!/usr/bin/env python3
"""Draws the icon of the fork into the resources. Needs shapely and Pillow.

    python3 Tools/fork_icon.py TMessagesProj/src/main/res/

The drawing is a chat bubble with cat ears on a canvas of 512 x 512 units, which is the visible part of the icon.
The files it writes are not edited by hand: change the shapes here and run it again.
"""
import math
import os
import re
import sys

from PIL import Image, ImageDraw, ImageFilter
from shapely import affinity
from shapely.geometry import LineString, Point, Polygon, box
from shapely.geometry.polygon import orient
from shapely.ops import unary_union

RES = sys.argv[1]
BACKGROUND = (0x5B, 0x2E, 0xE5)  # fork_launcher_background in values/color_launcher.xml
DENSITIES = [('mdpi', 1), ('hdpi', 1.5), ('xhdpi', 2), ('xxhdpi', 3), ('xxxhdpi', 4)]


def cubic(p0, p1, p2, p3, n=24):
    return [tuple((1 - t) ** 3 * a + 3 * (1 - t) ** 2 * t * b + 3 * (1 - t) * t * t * c + t ** 3 * d
                  for a, b, c, d in zip(p0, p1, p2, p3)) for t in (i / n for i in range(n))]


def quad(p0, p1, p2, n=16):
    return [tuple((1 - t) ** 2 * a + 2 * (1 - t) * t * b + t * t * c for a, b, c in zip(p0, p1, p2))
            for t in (i / n for i in range(n + 1))]


def spark(cx, cy, r, k=1 / 3, j=1 / 12):
    at = lambda x, y: (cx + x * r, cy + y * r)
    points = []
    for a, b, c, d in [((0, -1), (j, -k), (k, -j), (1, 0)), ((1, 0), (k, j), (j, k), (0, 1)),
                       ((0, 1), (-j, k), (-k, j), (-1, 0)), ((-1, 0), (-k, -j), (-j, -k), (0, -1))]:
        points += cubic(at(*a), at(*b), at(*c), at(*d))
    return Polygon(points)


def ellipse(cx, cy, rx, ry):
    return affinity.scale(Point(cx, cy).buffer(1, quad_segs=24), rx, ry)


MIDDLE = (256, 270)  # of the drawing with its ears and tail; the canvas has it 14 units below its own middle


# the body: a rounded bubble, two ears and the tail of the bubble, each with a round outline of 16 units
bubble = box(96 + 88, 168 + 88, 416 - 88, 400 - 88).buffer(88, quad_segs=40)
body = unary_union([bubble, Polygon([(112, 240), (124, 96), (236, 172)]), Polygon([(400, 240), (388, 96), (276, 172)]),
                    Polygon([(160, 380), (140, 444), (236, 398)])]).buffer(8, quad_segs=12, join_style='round')
mouth = LineString(quad((232, 330), (244, 348), (256, 330)) + quad((256, 330), (268, 348), (280, 330))[1:]) \
    .buffer(4.5, quad_segs=8, cap_style='round', join_style='round')

# the launcher: an eye, a spark in place of the other eye and a mouth; smaller than the canvas has it, so that the
# tail of the bubble keeps away from the edge of the safe zone. It stays where the canvas has it: moved up until
# ears and tail are equally far from the edges, the head sits above the middle, and that is what the eye sees
launcher = affinity.scale(body.difference(unary_union([ellipse(200, 272, 20, 28), spark(312, 272, 48), mouth])),
                          0.94, 0.94, origin=MIDDLE)
# the status bar: fills the field, a larger eye and spark, no mouth, because at 24dp nothing smaller is seen
status = affinity.translate(affinity.scale(body.difference(unary_union([ellipse(194, 282, 27, 37), spark(318, 282, 64)])),
                                           1.29, 1.29, origin=MIDDLE), 0, 256 - MIDDLE[1])

farthest = max(math.hypot(x - 256, y - 256) for x, y in launcher.exterior.coords)
assert farthest < 66 / 72 * 256, 'outside the safe zone of an adaptive icon'
assert len(launcher.interiors) == 3 and len(status.interiors) == 2


def rings(shape, scale, dx=0, dy=0, tolerance=0.0):
    """The outline first, then the holes, which turn the other way: they stay holes where fillType is not known."""
    shape = orient(shape.simplify(tolerance) if tolerance else shape, 1.0)
    return [[(dx + x * scale, dy + y * scale) for x, y in ring.coords[:-1]]
            for ring in [shape.exterior] + list(shape.interiors)]


def path_data(shape, scale, dx, dy):
    number = lambda v: ('%.2f' % v).rstrip('0').rstrip('.')
    return ''.join('M' + 'L'.join(number(x) + ',' + number(y) for x, y in ring) + 'Z'
                   for ring in rings(shape, scale, dx, dy, tolerance=0.04))


def alpha(shape, size, scale, dx=0, dy=0, oversampling=8):
    image = Image.new('L', (size * oversampling, size * oversampling), 0)
    draw = ImageDraw.Draw(image)
    for i, ring in enumerate(rings(shape, scale * oversampling, dx * oversampling, dy * oversampling)):
        draw.polygon(ring, fill=0 if i else 255)
    return image.resize((size, size), Image.LANCZOS)


def white(shape, size):
    image = Image.new('RGBA', (size, size), (255, 255, 255, 0))
    image.putalpha(alpha(shape, size, size / 512))
    return image


# the foreground of the adaptive icon: the canvas is the visible 72dp in the middle of the 108dp layer. The holes
# make it the one-colour icon too, and let it lie on the backgrounds of the alternative icons
foreground = path_data(launcher, 72 / 512, 18, 18)
with open(RES + 'drawable/ic_launcher_foreground.xml', 'w') as file:
    file.write(f'''<vector xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:tools="http://schemas.android.com/tools"
    android:width="108dp"
    android:height="108dp"
    android:viewportWidth="108"
    android:viewportHeight="108">
    <!-- fork: written by Tools/fork_icon.py -->
    <path
        android:pathData="{foreground}"
        android:fillColor="#ffffff"
        android:fillType="evenOdd"
        tools:targetApi="n" />
</vector>
''')

# the splash screen animates the same layer
with open(RES + 'drawable/ic_launcher_animated.xml') as file:
    splash = file.read()
splash, count = re.subn(r'(android:name="cat"\s+android:pathData=")[^"]*"', lambda m: m.group(1) + foreground + '"', splash)
assert count == 1
with open(RES + 'drawable/ic_launcher_animated.xml', 'w') as file:
    file.write(splash)

# the status bar takes only the transparency
for name, density in DENSITIES:
    os.makedirs(RES + 'drawable-' + name, exist_ok=True)
    white(status, round(24 * density)).save(RES + f'drawable-{name}/notification.webp', 'WEBP', lossless=True, quality=100, method=6)

# the first screen of the introduction puts the drawing on its own circle
white(launcher, 400).save(RES + 'drawable/ic_launcher_intro.webp', 'WEBP', lossless=True, quality=100, method=6)

# Android 6 and 7 have no adaptive icons: a round one with a soft shadow
for name, density in DENSITIES:
    size, oversampling = round(48 * density), 8
    side = size * oversampling
    unit = side / 192
    diameter, left, top = 176 * unit, 8 * unit, 6 * unit
    circle = Image.new('L', (side, side), 0)
    ImageDraw.Draw(circle).ellipse([left, top, left + diameter, top + diameter], fill=255)
    shadow = Image.new('L', (side, side), 0)
    ImageDraw.Draw(shadow).ellipse([left, top + 3 * unit, left + diameter, top + diameter + 3 * unit], fill=90)
    icon = Image.new('RGBA', (side, side), (0, 0, 0, 0))
    icon.putalpha(shadow.filter(ImageFilter.GaussianBlur(3 * unit)))
    icon.paste(Image.new('RGBA', (side, side), BACKGROUND + (255,)), (0, 0), circle)
    drawing = Image.new('L', (side, side), 0)
    draw = ImageDraw.Draw(drawing)
    for i, ring in enumerate(rings(launcher, diameter / 512, left, top)):
        draw.polygon(ring, fill=0 if i else 255)
    icon.paste(Image.new('RGBA', (side, side), (255, 255, 255, 255)), (0, 0), drawing)
    icon.resize((size, size), Image.LANCZOS).save(RES + f'mipmap-{name}/ic_launcher.png', optimize=True)
