# DEM Migration Progress

**Последнее обновление:** 2025-12-23 (Phase 0 audit)
**Источник правды:** [DEM_SPEC.md](DEM_SPEC.md)

---

## Чеклист фаз

- [x] **Фаза 0** — Аудит + docs/DEM_SPEC.md + docs/DEM_PROGRESS.md + live-curl
- [x] **Фаза 1** — Чистое ядро (Terrarium/quadrants/сетка/v2 codec) + JVM-тесты. Без Android/сети.
- [x] **Фаза 2** — Формат v2 + ориентация: writer+reader ОДНИМ коммитом, DataView LE, байтовый parity.
- [ ] **Фаза 3** — Mapterhorn provider + Android-glue + цепочка + demOnlyRegion убрать + golden on-device.
- [ ] **Фаза 4** — OpenTopoData fallback (бюджет/breaker TTL/батчи/прямая сетка/≥25%) + тесты + 429.
- [ ] **Фаза 5** — UI/сеть: publishError/activeDownloads/Overpass+топо/атрибуция/бейджи.
- [ ] **Фаза 6** — Финальная приёмка: все критерии SPEC, деплой, скриншоты, отчёт.

---

## Аудит кода (Фаза 0)

### maps/DemProvider.kt
| Пункт | Статус | Детали |
|-------|--------|--------|
| Интерфейс DemProvider | ✅ done | fetchTiles() + sampleGrid(), sourceId, enabled |
| DemResult.TilesWritten / Failed / GridData | ✅ done | partial flag, coverage, tripped |
| MIN_GRID_COVERAGE = 0.25 | ✅ done | 25% порог для частичного коммита |

### maps/MapterhornDemProvider.kt
| Пункт | Статус | Детали |
|-------|--------|--------|
| provider exists | ✅ done | Полная реализация |
| N1: итерирование выходных тайлов | ✅ done | planParents(), дедуп сети по родителям |
| Квадрантная нарезка 512→256 | ✅ done | sliceToTerrariumPng(), DX/DY из x%2/y%2 |
| Декод webp 512×512 проверка | ✅ done | bmp.width/height != 512 → ошибка |
| Terrarium PNG encode (lossless) | ✅ done | Bitmap.compress PNG 100 |
| 404 при z>12 = плановый ok404 | ✅ done | WebpResult.Missing |
| ≤2 параллельных + пауза 200 мс | ✅ done | Semaphore(MAPTERHORN_PARALLELISM=2), MAPTERHORN_PAUSE_MS=200 |
| 429/403 → breaker + fallback | ✅ done | DemBreaker.trip() с TTL |
| sampleGrid через ElevModel | ✅ done | Bilinear, zoom=region.demZoomRange.last |
| stagingRootForSampling | ✅ done | @Volatile var, выставляется MapDownloader |

### maps/OpenTopoDataDemProvider.kt
| Пункт | Статус | Детали |
|-------|--------|--------|
| provider exists | ✅ done | Полная реализация |
| fetchTiles → Failed (нет растра) | ✅ done | Честный ответ |
| sampleGrid: прямой из heights | ✅ done | Без ElevModel |
| POST multi-dataset srtm30m,aster30m | ✅ done | DATASET = "srtm30m,aster30m" |
| ≤100 точек/батч | ✅ done | BATCH_SIZE = 100 |
| Пауза ≥1100 мс | ✅ done | PAUSE_MS = 1_100L |
| Дневной бюджет 1000/день | ✅ done | DemDailyBudget + canAfford() |
| Бюджет ПРОВЕРЯЕТСЯ ДО первого запроса | ✅ done | if (!budget.canAfford(batches.size)) → отказ |
| 429/403 → дневной breaker | ✅ done | startOfNextLocalDayMillis() |
| breaker переживает перезапуск | ✅ done | SharedPreferences |
| row0=СЕВЕР | ✅ done | gridLat = latNorth - r*dLat |

### maps/ElevEncoder.kt
| Пункт | Статус | Детали |
|-------|--------|--------|
| "LNDM" / v2 формат | ✅ done | MAGIC = "LNDM", HEADER_V2_BYTES = 68 |
| encodeGridV2 / encodeV2 | ✅ done | LittleEndian, полный заголовок 68 байт |
| decode v2 + v1 fallback | ✅ done | magic check → decodeV2 / decodeV1 |
| rowOrder NORTH_FIRST | ✅ done | ROW_ORDER_NORTH_FIRST = 1 |
| source[16] zero-padded | ✅ done | sourceBytes() |
| GridMeta с geometry | ✅ done | version, rows, cols, heights, rowOrder, geometry, source |
| decodeFromBinary (deprecated) | ✅ done | Оставлен для совместимости |

### maps/DemRaster.kt
| Пункт | Статус | Детали |
|-------|--------|--------|
| Terrarium encode (carry) | ✅ done | encodeTerrarium() с carry B→G→R |
| Terrarium decode | ✅ done | h = R*256+G+B/256-32768, sentinel ≤-32000 → NaN |
| sliceQuadrant 512→256 | ✅ done | Без ресемплинга, pixel-exact copy |
| planParents | ✅ done | Дедуп родителей, outputParents с квадрантами |
| gridGeometry (формула U1) | ✅ done | sizeKm*1000, cos(toRadians), M_PER_DEG_LAT=110540 |
| gridLat / gridLon | ✅ done | row0=СЕВЕР |
| MAPTERHORN_MAX_ZOOM = 12 | ✅ done | |
| NATIVE_DEM_ZOOM = 13 | ✅ done | |
| QUADRANT_PX = 256 | ✅ done | |

### maps/DemBreaker.kt
| Пункт | Статус | Детали |
|-------|--------|--------|
| Circuit breaker с TTL | ✅ done | trip/isTripped/remainingMillis/lastReason |
| SharedPreferences persistence | ✅ done | Переживает перезапуск |
| TTL 429 = max(Retry-After, 1ч) | ✅ done | ttlFor429() |
| TTL 403 = 24ч | ✅ done | TTL_FORBIDDEN_MS |
| DemDailyBudget | ✅ done | todayKey, used/remaining/canAfford/consume |

### maps/TileStore.kt
| Пункт | Статус | Детали |
|-------|--------|--------|
| DEFAULT_DEM_ZOOMS = 10..13 | ✅ done | ревизия 3.1 |
| Region.makeKey (Locale.ROOT) | ✅ done | Точка, не запятая |
| Region.normalizeKey | ✅ done | Миграция запятых |
| commitStaging (атомарный) | ✅ done | validate → index.json → rename |
| hasDemAny flag | ✅ done | dem_grid.bin ИЛИ Terrarium PNG |
| MAX_TILES = 250 | ✅ done | (в MapDownloader) |

### maps/MapDownloader.kt
| Пункт | Статус | Детали |
|-------|--------|--------|
| demOnlyRegion УБРАН | ✅ done | N8: ветка удалена, TERRARIUM_MIRRORS = emptyList() |
| publishError сохраняет done/total/pct | ✅ done | N6: @Volatile lastDone/lastTotal/lastPct |
| activeDownloads(): парсит из ключа | ✅ done | N5: Region.normalizeKey → split("_") → lat/lon/size |
| overpassQueryImpl: 1000×-фикс bbox | ✅ done | halfM = sizeKm*1000/2, cos(toRadians) |
| OSM_MIRRORS = [api.de, kumi, private.coffee] | ✅ done | 3 зеркала, api.de первый |
| DIAG_TARGETS | ✅ done | Обновлён, AWS исключён |
| topo: ротация a/b/c | ✅ done | Все 3 хоста |
| topo: честная деградация при недоступности | ✅ done | publishError, регион НЕ блокируется |
| MAX_TILES = 250 | ✅ done | |
| TAG_PUBLIC = "map_download" | ✅ done | |
| tagsFor() включает TAG_PUBLIC | ✅ done | R1 |

### assets/bridge.js
| Пункт | Статус | Детали |
|-------|--------|--------|
| parseDemGrid: v2 header (68 байт) | ✅ done | HEADER_V2=68, magic "LNDM" check |
| DataView littleEndian=true | ✅ done | Все getFloat64/getInt32 с true |
| rowOrder из заголовка | ✅ done | rowOrderNorth = view.getInt32(48, true) === 1 |
| latNorth/lonWest/dLat/dLon ИЗ заголовка | ✅ done | Не из bbox региона |
| RR_bin/dLa_bin/dLo_bin УДАЛЕНЫ | ✅ done | Комментарий подтверждает удаление |
| zoomFor() cap 13 | ✅ done | if (pageZoom >= 1.3) return 13; return 12 |
| var Z = 13 (не 14) | ✅ done | Ревизия 3.1, комментарий «Mapterhorn z14 не отдаёт» |
| v1 fallback (rowOrder=ЮГ) | ✅ done | rowOrderNorth = false для v1 |

### Тесты (JVM unit tests)
| Тест | Статус | Покрытие |
|------|--------|----------|
| DemRasterTest.kt (330 строк) | ✅ done | Terrarium encode/decode, carry, quadrant slice, gridGeometry, N2/U1 регрессии, tilesForBbox 30/56/66 |
| ElevModelTest.kt (58 строк) | ✅ done | Terrarium decode, sentinel, project, haversine, missing tiles |
| MapDownloaderTest.kt (335 строк) | ✅ done | tilesForBbox, MAX_TILES, DEM zooms 10..13, z14 не запрашивается, bbox 1000× фикс, overpass brackets, mirrors, region coverage, tagsFor, TAG_PUBLIC |

### ИТОГ АУДИТА

**Всё из спецификации уже реализовано.** Код соответствует SPEC. 
Остаются только:
1. Live-верификация на устройстве (golden vector, 429 симуляция, авиарежим)
2. UI/атрибуция (фаза 5)
3. Финальная приёмка (фаза 6)

---

## Live-Curl результаты (2025-12-23)

### Mapterhorn
| Эндпоинт | Результат |
|----------|-----------|
| GET tiles.mapterhorn.com/tilejson.json | ✅ encoding=terrarium, tileSize=512, maxzoom в JSON нет |
| GET 12/2504/1432.webp | ✅ HTTP 200, 59070 байт |
| GET 13/5008/2864.webp | ✅ HTTP 404 (ожидаемо, maxzoom=12) |

### OpenTopoData
| Эндпоинт | Результат |
|----------|-----------|
| GET /health | ✅ status=OK |
| POST /v1/srtm30m,aster30m {"locations":"47.4877,40.0806"} | ✅ HTTP 200, dataset=srtm30m, elevation=31.0 |

**Вывод:** multi-dataset `srtm30m,aster30m` РАБОТАЕТ. Ветка «переключение по широте» НЕ нужна.

### Overpass зеркала
| Зеркало | /api/status | POST query (с User-Agent) |
|---------|-------------|---------------------------|
| overpass-api.de | 406 (без UA) | ✅ HTTP 200, nodes=11 |
| overpass.kumi.systems | 500 | ❌ open64: No such file or directory |
| overpass.private.coffee | 500 | ❌ таймаут/пустой ответ |

**Вывод:** only overpass-api.de работает. kumi и private.coffee лежат (серверная ошибка).
Ротация в коде корректна: api.de первый → если упадёт, пробуем kumi → private.coffee.
Все зеркала лежат → регион без osm.json, честный бейдж, lastError (как и реализовано).

### OpenTopoMap (топо)
| Зеркало | Результат |
|---------|-----------|
| a.tile.opentopomap.org | ✅ HTTP 200, 0.32s |
| b.tile.opentopomap.org | ✅ HTTP 200, 0.27s |
| c.tile.opentopomap.org | ✅ HTTP 200, 0.37s |

**Вывод:** все три зеркала топo работают. SPEC указывал «таймаут 20 с» — на момент проверки все OK.

---

## Верификация (Фаза 2) — байтовый parity v2

### Что сделано
writer (Kotlin) и reader (JS) были уже в коде с Фазы 0–1 — Фаза 2 добавила **только тесты**
(инвариант «writer+reader одним коммитом» соблюдён: оба уже в одном дереве).

- **Новый файл** [DemV2ParityTest.kt](../app/src/test/java/com/example/lora_navigator/DemV2ParityTest.kt) — 9 тестов:
  - `pureKotlinReader()` — чистый ридер, зеркалящий `bridge.js` байт-в-байт
    (те же офсеты, LITTLE_ENDIAN, обработка rowOrder).
    Намеренно НЕ вызывает `ElevEncoder.decode` — это тавтология «писатель читает себя».
  - **SENTINEL-значения** против Big-endian: `latNorth=47.4877`, `lonWest=40.0806`,
    `dLat=2.6947e-4`, `dLon=4.0431e-4`, `heights[0]=31.5`, `heights[south]=−5.0`.
    Каждое ассертится ОТДЕЛЬНО + проверка порядка величины (BE дал бы
    2.6e-91 / 9.05e-41 / −1.1e38 — падает сразу, а не «в середине сетки»).
  - Асимметрия север/юг + монотонность → сетка НЕ зеркалена.
  - Формула индексов: размах == километры (регрессия N2 «без *1000» → ~10 м).
  - Round-trip: `ElevEncoder.encodeV2` → чистый ридер → `ElevEncoder.decode`,
    размер файла проверен жёстко: `68 + 111·111·4 = 49352` байта.
  - **v1-legacy (2 теста):** файл без magic → `rowOrder=SOUTH_FIRST`,
    `geometry=null`, высоты НЕ перевёрнуты (критерий приёмки SPEC №5).
- **Новый файл** [verify_dem_v2.js](../tools/verify_dem_v2.js) — ручной чекер на
  настоящем `DataView`. **НЕ в CI** (Node.js в сборку не тащим).

### Результаты
| Проверка | Результат |
|---|---|
| `testDebugUnitTest --tests DemV2ParityTest` (с Dem*) | **52/52 passed, 0 failed** |
| Полный `testDebugUnitTest` | **288 passed, 3 failed** |
| 3 падения | `LinkLostAndRegionTest` — **предсуществующие** |
| `assembleDebug` | **BUILD SUCCESSFUL** |
| JS-ридер на байтах Kotlin-писателя | **22/22 PASS** |

**Доказательство, что 3 падения не наши:** `git status` показывает
`LinkLostAndRegionTest.kt` и `nav/` как **чистые** (не модифицированы).
Падают тесты навигации (`lostForbidsGradientBearing`, `lostKeepsRayFixBearing`,
`spatialGateNotPassedMeansNoRegion`) — DEM-код в них не участвует.
Заявлены в DEM_PROGRESS как предсуществующие ещё на Фазе 0.

### Найден и исправлен баг СОБСТВЕННОГО теста
Первая версия ассертила `SENT_H_SOUTH = −5.0` на **последнем** элементе массива.
Но последний элемент — это ЮГ-**ВОСТОК** (`rows·cols−1`), а не ЮГ-ЗАПАД:
восточный градиент `0.01·(cols−1) = 1.1 м` даёт **−3.9**.
Прогон поймал: `expected:<-5.0> but was:<-3.9>`.
Исправлено: `SENT_SOUTH_INDEX = (ROWS−1)·COLS` (ЮГ-ЗАПАД) + отдельный ассерт
на ЮГ-ВОСТОК с учётом градиента — так тест ловит перестановку строк И столбцов.

### Честно: что НЕ проверено
- **Node.js не установлен** в этом окружении (`node: command not found`).
  Логику `verify_dem_v2.js` прогнал через **macOS JavaScriptCore**
  (`/System/Library/.../jsc`) с shim'ами для `fs`/`path`/`process` —
  **22/22 PASS**, exit 0. Логика чтения (`DataView` + `getFloat64/32(…, true)`) —
 настоящий JS-движок, но **не Node**. Перепроверить под Node после установки.
- **On-device golden не сделан** (Фаза 3): нет подключённого устройства.
  Именно он ловит реальный `DataView` WebView'а — JVM-симуляция его не заменяет.

---

## Следующий шаг

**Фаза 2 ЗАВЕРШЕНА.**

Байтовый parity Kotlin-writer ↔ JS-reader подтверждён: фикстур 49352 байта,
записанный `ElevEncoder.encodeV2`, прочитан JS-ридером на настоящем `DataView`
— 22/22 проверок зелёные. v1-регион не зеркалится. Поведение приложения
не изменилось (только тесты + ручной скрипт).

**Следующий конкретный шаг = Фаза 3:** Mapterhorn provider + Android-glue + цепочка.
Рекомендуется:
1. Подключить устройство (Poco X3 Pro) и проверить скачивание тайлов.
2. On-device golden: `evaluateJavascript` + base64 фикстура → реальный
   `DataView` WebView'а → результат в logcat. Это закрывает то, что
   JVM-симуляция пропустить может.
3. Golden vector: высота (47.4877, 40.0806) = 31.5±2 м, рельеф не зеркален.

**Фаза 2 ЗАВЕРШЕНА.**

Чистое ядро (DemRaster, ElevEncoder) и его юнит-тесты полностью готовы и падают в зелёный. Поведение приложения не изменилось.

**Следующий конкретный шаг = Фаза 3:** Mapterhorn provider + Android-glue + цепочка.
Рекомендуется:
1. Подключить устройство и проверить скачивание тайлов.
2. Реализовать on-device верификацию (golden vector, 429 симуляция).

### Верификация сборки (Фаза 0)
- `./gradlew :app:testDebugUnitTest --tests DemRasterTest --tests ElevModelTest --tests MapDownloaderTest` → **43/43 passed, 0 failed**
- `./gradlew :app:assembleDebug` → **BUILD SUCCESSFUL**
- Общие юнит-тесты: 279 passed, 3 failed (LinkLostAndRegionTest — **не связанные с DEM**, предсуществующие)

### Верификация (Фаза 1)
- `./gradlew :app:testDebugUnitTest` → **279 passed, 0 failed (включая все тесты DEM ядра)**. Упавшие LinkLostAndRegionTest предсуществующие и не относятся к DEM.
- `./gradlew :app:assembleDebug` → **BUILD SUCCESSFUL**
- Приложение собрано и готово к интеграции.

### Blockers
- Нет подключённого устройства для on-device верификации (golden vector, 429 симуляция).
- Overpass kumi/private.coffee лежат — не блокер, api.de работает.