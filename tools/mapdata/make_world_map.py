"""Builds app/src/main/assets/world_map.bin from Natural Earth (public domain) 1:50m GeoJSON:
ne_50m_land.geojson, ne_50m_lakes.geojson and ne_50m_admin_0_boundary_lines_land.geojson saved as
borders.geojson (github.com/nvkelso/natural-earth-vector, geojson folder).
Usage: python make_world_map.py <dir with the .geojson files> <output .bin>

Format (little endian): b"BLKM", int32 version (1), then three sections (land polygons, lakes,
border lines), each: int32 count, then per shape int32 n and n pairs of int16 (lon * 32767/180,
lat * 32767/90). Shapes are simplified (Douglas-Peucker, 0.03 degrees)."""
import json, struct, sys, os

TOL = 0.03

def simplify(pts, tol):
    if len(pts) < 3:
        return pts
    keep = [False] * len(pts)
    keep[0] = keep[-1] = True
    stack = [(0, len(pts) - 1)]
    while stack:
        a, b = stack.pop()
        ax, ay = pts[a]; bx, by = pts[b]
        dx, dy = bx - ax, by - ay
        l2 = dx * dx + dy * dy
        best, bi = -1.0, -1
        for i in range(a + 1, b):
            px, py = pts[i]
            if l2 == 0:
                d = (px - ax) ** 2 + (py - ay) ** 2
            else:
                t = max(0, min(1, ((px - ax) * dx + (py - ay) * dy) / l2))
                d = (px - ax - t * dx) ** 2 + (py - ay - t * dy) ** 2
            if d > best:
                best, bi = d, i
        if bi >= 0 and best > tol * tol:
            keep[bi] = True
            stack.append((a, bi)); stack.append((bi, b))
    return [p for p, k in zip(pts, keep) if k]

def shapes(path, rings):
    out = []
    for f in json.load(open(path, encoding="utf-8"))["features"]:
        g = f["geometry"]
        if g is None:
            continue
        t, c = g["type"], g["coordinates"]
        if t == "Polygon":
            parts = [c[0]] if rings == "outer" else c
        elif t == "MultiPolygon":
            parts = [p[0] for p in c] if rings == "outer" else [r for p in c for r in p]
        elif t == "LineString":
            parts = [c]
        elif t == "MultiLineString":
            parts = c
        else:
            continue
        for p in parts:
            s = simplify([(float(x), float(y)) for x, y, *_ in p], TOL)
            if len(s) >= (2 if t.endswith("LineString") else 4):
                out.append(s)
    return out

def section(shps):
    b = struct.pack("<i", len(shps))
    for s in shps:
        b += struct.pack("<i", len(s))
        for x, y in s:
            b += struct.pack("<hh", round(max(-180, min(180, x)) * 32767 / 180), round(max(-90, min(90, y)) * 32767 / 90))
    return b

src, dst = sys.argv[1], sys.argv[2]
land = shapes(os.path.join(src, "ne_50m_land.geojson"), "outer")
lakes = shapes(os.path.join(src, "ne_50m_lakes.geojson"), "outer")
borders = shapes(os.path.join(src, "borders.geojson"), "lines")
data = b"BLKM" + struct.pack("<i", 1) + section(land) + section(lakes) + section(borders)
open(dst, "wb").write(data)
print(len(land), "land", len(lakes), "lakes", len(borders), "borders,",
      sum(map(len, land + lakes + borders)), "points,", len(data), "bytes")
