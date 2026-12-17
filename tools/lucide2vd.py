#!/usr/bin/env python3
"""Converts Lucide SVG icons (https://lucide.dev, ISC licence) into Android vector drawables.

    npm i lucide-static
    python3 tools/lucide2vd.py node_modules/lucide-static/icons

Writes app/src/main/res/drawable/ic_<name>.xml for every icon in ICONS. Strokes are slightly
thinner than Lucide's 2px (One UI's icons are lighter); tint them with ImageView.setColorFilter.
"""
import os
import re
import sys
import xml.etree.ElementTree as ET

# Orion name -> Lucide name
ICONS = {
    "link": "link", "shield": "shield", "shield_off": "shield-off", "search": "search",
    "star": "star", "share": "share-2", "desktop": "monitor", "phone": "smartphone",
    "lift_up": "arrow-up-to-line", "lift_down": "arrow-down-to-line", "reader": "book-open",
    "translate": "languages", "text_size": "a-large-small", "reload": "rotate-cw",
    "forward": "arrow-right", "back": "arrow-left", "plus": "plus", "incognito": "venetian-mask",
    "bookmark": "bookmark", "history": "history", "download": "arrow-down-to-line",
    "settings": "settings", "close": "x", "globe": "globe", "play": "play", "pause": "pause",
    "check": "check", "lock": "lock", "tabs": "layers", "trash": "trash-2", "more": "ellipsis",
    "chevron_right": "chevron-right", "chevron_down": "chevron-down", "home": "house",
    "copy": "copy", "external": "external-link", "image": "image", "find": "text-search",
    "location": "map-pin", "camera": "camera", "mic": "mic", "bell": "bell", "alert": "triangle-alert",
    "file": "file", "clipboard": "clipboard", "sparkles": "sparkles", "sun": "sun", "moon": "moon",
    "palette": "palette", "info": "info", "refresh": "refresh-cw", "key": "key-round",
    "app": "app-window", "eye_off": "eye-off", "cookie": "cookie", "zoom": "zoom-in",
    "pin": "pin", "pdf": "file-down", "fullscreen": "maximize", "edit": "pencil",
    "extensions": "puzzle",
}

STROKE = 2.3


def num(s):
    return float(s) if s is not None else 0.0


def fmt(v):
    s = f"{v:.3f}".rstrip("0").rstrip(".")
    return s if s not in ("-0", "") else "0"


def element_path(el):
    tag = el.tag.split("}")[-1]
    a = el.attrib
    if tag == "path":
        return a["d"]
    if tag == "circle":
        cx, cy, r = num(a.get("cx")), num(a.get("cy")), num(a.get("r"))
        return (f"M{fmt(cx - r)},{fmt(cy)} a{fmt(r)},{fmt(r)} 0 1,0 {fmt(2 * r)},0 "
                f"a{fmt(r)},{fmt(r)} 0 1,0 {fmt(-2 * r)},0")
    if tag == "ellipse":
        cx, cy, rx, ry = num(a.get("cx")), num(a.get("cy")), num(a.get("rx")), num(a.get("ry"))
        return (f"M{fmt(cx - rx)},{fmt(cy)} a{fmt(rx)},{fmt(ry)} 0 1,0 {fmt(2 * rx)},0 "
                f"a{fmt(rx)},{fmt(ry)} 0 1,0 {fmt(-2 * rx)},0")
    if tag == "line":
        return f"M{fmt(num(a.get('x1')))},{fmt(num(a.get('y1')))} L{fmt(num(a.get('x2')))},{fmt(num(a.get('y2')))}"
    if tag in ("polyline", "polygon"):
        pts = re.split(r"[\s,]+", a["points"].strip())
        pairs = [f"{pts[i]},{pts[i + 1]}" for i in range(0, len(pts) - 1, 2)]
        return "M" + " L".join(pairs) + (" Z" if tag == "polygon" else "")
    if tag == "rect":
        x, y, w, h = num(a.get("x")), num(a.get("y")), num(a.get("width")), num(a.get("height"))
        rx = num(a.get("rx", a.get("ry")))
        ry = num(a.get("ry", a.get("rx")))
        if rx == 0:
            return f"M{fmt(x)},{fmt(y)} h{fmt(w)} v{fmt(h)} h{fmt(-w)} Z"
        return (f"M{fmt(x + rx)},{fmt(y)} h{fmt(w - 2 * rx)} a{fmt(rx)},{fmt(ry)} 0 0 1 {fmt(rx)},{fmt(ry)} "
                f"v{fmt(h - 2 * ry)} a{fmt(rx)},{fmt(ry)} 0 0 1 {fmt(-rx)},{fmt(ry)} h{fmt(-(w - 2 * rx))} "
                f"a{fmt(rx)},{fmt(ry)} 0 0 1 {fmt(-rx)},{fmt(-ry)} v{fmt(-(h - 2 * ry))} "
                f"a{fmt(rx)},{fmt(ry)} 0 0 1 {fmt(rx)},{fmt(-ry)} Z")
    raise ValueError(f"unsupported element {tag}")


def convert(svg_file):
    root = ET.parse(svg_file).getroot()
    paths = []
    for el in root.iter():
        tag = el.tag.split("}")[-1]
        if tag in ("svg", "g", "title", "desc"):
            continue
        paths.append(element_path(el))
    body = "\n".join(
        f'    <path android:pathData="{p}" android:strokeColor="#FFFFFFFF" android:strokeWidth="{STROKE}"\n'
        f'        android:strokeLineCap="round" android:strokeLineJoin="round" android:fillColor="#00000000"/>'
        for p in paths)
    return ('<?xml version="1.0" encoding="utf-8"?>\n'
            '<!-- Lucide icon (ISC licence, https://lucide.dev), converted by tools/lucide2vd.py -->\n'
            '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
            '    android:width="24dp" android:height="24dp" android:viewportWidth="24" android:viewportHeight="24">\n'
            f"{body}\n</vector>\n")


def main():
    src = sys.argv[1]
    out = os.path.join(os.path.dirname(__file__), "..", "app", "src", "main", "res", "drawable")
    for name, lucide in ICONS.items():
        with open(os.path.join(out, f"ic_{name}.xml"), "w") as f:
            f.write(convert(os.path.join(src, f"{lucide}.svg")))
    print(f"{len(ICONS)} icons → {os.path.normpath(out)}")


if __name__ == "__main__":
    main()
