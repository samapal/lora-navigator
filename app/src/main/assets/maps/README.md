# Офлайн-регионы (first-run)

Каталог `assets/maps/<key>/` — заранее подготовленный регион, который работает
из коробки (без докачки). Home-регион удалять нельзя (TileStore.deleteRegion
блокирует `home`).

## Структура региона

```
assets/maps/<key>/
  index.json              — метаданные (TileStore.Region): lat0, lon0, sizeKm,
                            osmZmin/max, demZmin/max, planetUrl (датированный
                            иммутабельный билд Protomaps), ready, fromAssets
  osm/<z>/<x>/<y>.pbf     — вектор OSM (plain protobuf; gzip уже снят)
  dem/<z>/<x>/<y>.png     — terrarium heightmap (R·256+G+B/256−32768)
```

## Генерация на десктопе

```bash
python3 tools/prepare-home-region.py \
  --lat 45.8326 --lon 6.8652 --size-km 9 \
  --planet-url https://build.protomaps.com/<ДАТА>.pmtiles
```

Скрипт (`tools/prepare-home-region.py`):
1. OSM: `pmtiles extract` из планеты (или `--planet-local /path/planet.pmtiles`)
   → plain .pbf по сетке региона;
2. DEM: per-tile GET `s3.amazonaws.com/elevation-tiles-prod/terrarium/{z}/{x}/{y}.png`
   (404 = нет покрытия, пропускается);
3. пишет `index.json` с ready=true и запинным planetUrl.

> [!IMPORTANT]
> planetUrl в index.json — датированный и иммутабельный. Он пинуется для
> resume докачки остальных регионов (If-Range); ротация mid-download
> недопустима — только новый датированный билд.

## Glyphs (кириллица 0x0400–0x04FF)

MapLibre v5 читает glyphs по протоколу Mapbox v1 (`glyphs/{fontstack}/{range}.pbf`).
Сгенерируйте protobuf-гейфы один раз и положите в `assets/vendor/glyphs/`:

```bash
# из NotoSans-Regular.ttf + NotoSans-Bold.ttf (диапазоны 0–255 и 1024–1279)
npx @mapbox/font-maker-generate NotoSansRegular \
  --start 0 --end 255 && cp out/* app/src/main/assets/vendor/glyphs/
```

Любой готовый набор Mapbox-v1 glyphs (например, с demotiles/tilehosting)
подойдёт — имена файлов: `Noto Sans Regular/{0–255,1024–1279}.pbf`.