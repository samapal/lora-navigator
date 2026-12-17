#!/usr/bin/env python3
"""
prepare-home-region.py — офлайн-регион «home» для first-run (MAP_FIRST_RUN, rev.4).

Готовит assets/maps/home/ на десктопе:
  assets/maps/home/index.json          — метаданные (TileStore.Region: lat0/lon0/sizeKm, ready=true)
  assets/maps/home/osm/<z>/<x>/<y>.pbf — вектор OSM (Protomaps planet через pmtiles CLI)
  assets/maps/home/dem/<z>/<x>/<y>.png — terrarium PNG (per-tile GET)

Требования: pip install pmtiles requests; планета ~80–120 ГБ —
pmtiles extract тянет только нужные диапазоны, но planet-архив скачивается целиком,
если не задан --planet-local. Датированный URL пинуется в index.json (planetUrl).

Использование:
  python3 prepare-home-region.py --lat 45.8326 --lon 6.8652 --size-km 9 \
      [--planet-local /path/to/planet.pmtiles | --planet-url URL]
"""
import argparse, io, json, math, os, sys
from concurrent.futures import ThreadPoolExecutor

TERRARIUM = "https://s3.amazonaws.com/elevation-tiles-prod/terrarium"
# Датированный иммутабельный билд планеты (pin; ротации mid-download не бывает):
DEFAULT_PLANET_URL = "https://build.protomaps.com/20251201.pmtiles"

def zxy_bounds(lat0, lon0, size_km):
    half = size_km / 2 / 111.0
    lat_min, lat_max = lat0 - half, lat0 + half
    lon_half = half / max(0.01, math.cos(math.radians(lat0)))
    lon_min, lon_max = lon0 - lon_half, lon0 + lon_half
    def tile_x(lon, z): return min((z ** 1) and (2**z), max(0, int((lon + 180) / 360 * 2**z)))
    def tile_y(lat, z):
        r = math.radians(min(85.05, max(-85.05, lat)))
        return min(2**z - 1, max(0, int((1 - math.log(math.tan(r) + 1/math.cos(r)) / math.pi) / 2 * 2**z)))
    return lat_min, lat_max, lon_min, lon_max, tile_x, tile_y

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--lat", type=float, required=True)
    ap.add_argument("--lon", type=float, required=True)
    ap.add_argument("--size-km", type=float, default=9.0)
    ap.add_argument("--osm-zooms", default="6-14")
    ap.add_argument("--dem-zooms", default="0-12")
    ap.add_argument("--planet-local", help="локальный planet.pmtiles (иначе --planet-url)")
    ap.add_argument("--planet-url", default=DEFAULT_PLANET_URL)
    ap.add_argument("--out", default="app/src/main/assets/maps/home")
    ap.add_argument("--workers", type=int, default=8)
    a = ap.parse_args()

    lat_min, lat_max, lon_min, lon_max, tx, ty = zxy_bounds(a.lat, a.lon, a.size_km)
    osm_z = range(int(a.osm_zooms.split("-")[0]), int(a.osm_zooms.split("-")[1]) + 1)
    dem_z = range(int(a.dem_zooms.split("-")[0]), int(a.dem_zooms.split("-")[1]) + 1)
    out = os.path.abspath(a.out)
    os.makedirs(out, exist_ok=True)

    # 1) OSM: pmtiles extract по bbox (нужны z-диапазоны)
    archive = a.planet_local
    if archive is None:
        import pmtiles  # noqa
        # pmtiles CLI: pmtiles extract <url> <out.pmtiles> <zmin> <zmax> <xmin> <xmax> <ymin> <ymax>
        import subprocess
        x0 = tx(lon_min, osm_z.stop - 1); x1 = tx(lon_max, osm_z.stop - 1)
        y0 = ty(lat_max, osm_z.stop - 1); y1 = ty(lat_min, osm_z.stop - 1)
        tmp = "/tmp/planet-region.pmtiles"
        subprocess.check_call([
            "pmtiles", "extract", a.planet_url, tmp,
            str(osm_z.start), str(osm_z.stop - 1),
            str(x0), str(x1), str(y0), str(y1),
        ])
        archive = tmp
    import pmtiles
    src = pmtiles.PMTiles(archive) if not isinstance(archive, str) else None
    from pmtiles.reader import Reader, MmapSource
    with open(archive, "rb") as f:
        r = Reader(MmapSource(f))
        n = 0
        for z in osm_z:
            n_t = 2 ** z
            for x in range(tx(lon_min, z), tx(lon_max, z) + 1):
                for y in range(ty(lat_max, z), ty(lat_min, z) + 1):
                    try:
                        tile = r.get_metadata(z, x, y) if hasattr(r, "get_metadata") else None
                    except Exception:
                        tile = None
                    data = None
                    try:
                        data = r.get_tile(z, x, y)
                    except Exception:
                        data = None
                    if not data:
                        continue
                    p = os.path.join(out, "osm", str(z), str(x))
                    os.makedirs(p, exist_ok=True)
                    with open(os.path.join(p, f"{y}.pbf"), "wb") as tf:
                        tf.write(data)
                    n += 1
        print(f"OSM tiles: {n}")

    # 2) DEM: terrarium per-tile
    import urllib.request
    def grab(zxy):
        z, x, y = zxy
        url = f"{TERRARIUM}/{z}/{x}/{y}.png"
        p = os.path.join(out, "dem", str(z), str(x))
        try:
            with urllib.request.urlopen(url, timeout=30) as resp:
                data = resp.read()
            os.makedirs(p, exist_ok=True)
            with open(os.path.join(p, f"{y}.png"), "wb") as tf:
                tf.write(data)
            return 1
        except Exception:
            return 0  # 404 = нет покрытия (океан) — пропускаем
    jobs = [(z, tx(lon_min, z), ty(lat_max, z)) for z in dem_z]
    dem_jobs = []
    for z in dem_z:
        for x in range(tx(lon_min, z), tx(lon_max, z) + 1):
            for y in range(ty(lat_max, z), ty(lat_min, z) + 1):
                dem_jobs.append((z, x, y))
    with ThreadPoolExecutor(a.workers) as ex:
        got = sum(ex.map(grab, dem_jobs))
    print(f"DEM tiles: {got}/{len(dem_jobs)}")

    # 3) index.json (ready=true — assets-регион считается готовым сразу)
    idx = {
        "key": "home",
        "lat0": a.lat, "lon0": a.lon, "sizeKm": a.size_km,
        "osmZmin": osm_z.start, "osmZmax": osm_z.stop - 1,
        "demZmin": dem_z.start, "demZmax": dem_z.stop - 1,
        "planetUrl": a.planet_url,
        "ready": True,
        "fromAssets": True,
    }
    with open(os.path.join(out, "index.json"), "w") as f:
        json.dump(idx, f, ensure_ascii=False, indent=1)
    print(f"Готово: {out} (index.json записан)")

if __name__ == "__main__":
    main()
