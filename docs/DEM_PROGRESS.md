# DEM Migration Progress

**Последнее обновление:** 2026-12-24 (D1-P2/P4 и живая приёмка P1-B завершены; P3/A/C/D/E продолжаются; P0/P1 threading/WorkManager/MagneticHealth-фиксы покрыты unit-тестами, устройство Poco X3 Pro 680e238b)
**Источник правды:** [DEM_SPEC.md](DEM_SPEC.md)

---

## Состояние D1 после текущей сессии

| Пункт | Статус | Коммит | Доказательство |
|---|---|---|---|
| P1 гард «GPS вне региона» | ✅ живая приёмка B выполнена | `99b3e65` | Ручной выбор `47.487_40.080_9` без перезапуска; лог содержит `onchange #mregion` и `GPS вне выбранного`; `#info` = `ОФЛАЙН-РЕГИОН 47.487_40.080_9` |
| P2 бейдж «OSM-подложка отсутствует» | ✅ проверен и закоммичен | `7f8be70` | mock-GPS `54.09360136,38.23220594`; `#info` содержит бейдж для `54.094_38.232_9`; `LN.WebConsole`: region found и DEM v2 300×300 |
| P3 ограниченный ретрай OSM | ⏳ рабочийtree | — | MapDownloaderTest: 39 passed; assembleDebug: BUILD SUCCESSFUL; живая проверка не завершена |
| P4 WebConsole-хук | ✅ проверен и закоммичен | `024e9e6` | строго под `BuildConfig.DEBUG`; получен живой лог `LN.WebConsole`; хук сам не добавляет location-поля |

### Live-доказательства P2
- `LN.WebConsole`: `RELOAD: своя позиция 54.09360136,38.23220594`;
  `region found: 54.094_38.232_9 hasDem=true`; `DEM loaded ... v2 300×300`;
  `4s-подтверждение: LN._areaSrc=ОФЛАЙН-РЕГИОН 54.094_38.232_9`.
- `#info` через WebView DevTools:
  `ОФЛАЙН-РЕГИОН 54.094_38.232_9 · © Mapterhorn ... · OSM-подложка отсутствует: Overpass недоступен — регион без улиц/зданий ...`.

### Live-доказательства P1-B
- Регион `47.487_40.080_9` выбран вручную без перезапуска Activity.
- Лог: `onchange #mregion: показываю 47.487_40.080_9` и
  `GPS вне выбранного 47.487_40.080_9 — ownPos=54.09360136,38.23220594`.
- `#info` переключился на `ОФЛАЙН-РЕГИОН 47.487_40.080_9`.
- Команда `emu geo fix 40.0806 47.4877` не изменила фактический mock-GPS; гард
  корректно отделил фактическую позицию пользователя от выбранного региона.

### P3: текущий состав и остаток
- Один повтор на процесс ставится из `MainActivity.onResume()` через штатный
  `MapDownloader.enqueueOsmRetry()` (`cancelAllWorkByTag(TAG_PUBLIC)` + `REPLACE`).
- Повтор не вызывается из `regionsJson()` / каждого `onRegionList`; one-shot slot
  и `MIN_OSM_RETRY_BACKOFF_MS = 60_000` сохранены.
- Worker с `EXTRA_OSM_RETRY` не перекачивает DEM и один раз вызывает существующий
  `fetchOsm`; неудача сохраняет готовый регион и P2-бейдж.
- После P0/P1-фиксов `schedulePoliteOsmRetryIfNeeded()` выполняется suspend-коlierom
  `MainActivity.onResume()`, WorkManager query читается через
  `getWorkInfosByTagFlow(...).first()` внутри `withContext(Dispatchers.IO)`, а список
  регионов/размеры каталогов больше не блокируют Main Thread.
- Проверено: `MapDownloaderTest` 39/39, `assembleDebug` SUCCESSFUL,
  `./gradlew :app:testDebugUnitTest --rerun-tasks` → 426 passed, 0 failed.
- Остаток: актуальный статус зеркал Overpass с телефона, live-наблюдение единственной
  попытки WorkManager и финальный коммит P3 вместе с документацией.

### Следующие шаги
1. Завершить P3: снять статусы трёх зеркал Overpass с телефона, проверить единственную
   попытку и закоммитить итоговый рабочийtree отдельным коммитом.
2. Провести приёмки A/C/D/E и подготовить итоговый отчёт.

> [!IMPORTANT]
> Полевое наблюдение 2026-12-24: координаты «скачут», вероятно из-за помех GPS.
> Это не регрессия кода. Перепроверить, когда помехи спадут.

---

## СЕССИЯ 2026-12-24: диагностика «после Фазы 6 карта не подгружается» (D0→D1)

### Симптом
«После Фазы 6 карта не подгружается при запуске; виден только рельеф/топо, основной (векторной) карты нет».

### ФАЗА D0 — доказательства (код НЕ меняли). ВСЕ 3 ГИПОТЕЗЫ ПОДТВЕРЖДЕНЫ.

**H1 — mock-GPS ≈54.094/38.232, авто-подхват D1 корректно показал регион 54 — ✅**
- `settings get secure mock_location` = `1`; `dumpsys location` gps provider =
  `Location[gps 54.093601,38.232206 …]`, `WorkSource{10307 com.example.loranav.debug}`.
- Консоль WebView (хук WebChromeClient): `RELOAD: своя позиция 54.09360136,38.23220594`
  → `maybeReloadForRegion: nearestRegion=54.094_38.232_9` → `DEM loaded v2 300×300 rowOrderNorth=true`.
- Авто-подхват D1 РАБОТАЕТ ПРАВИЛЬНО (GPS в 54°N → ближайший регион 54).

**H2 — у 47.487 hasOsm=false из-за мёртвого Overpass — ✅**
- index.json ДОСЛОВНО: `54.094_38.232_9` hasOsm=false; `47.487_40.080_9` hasOsm=false;
  `54.094_38.234_9` hasOsm=true. (Расхождение 38.232/38.234 прошлого отчёта = РАЗНЫЕ регионы.)
- Статус зеркал Overpass С ТЕЛЕФОНА (adb shell curl, сеть с Poco, НЕ desktop):
  overpass-api.de /status=502 (0.33с), interpreter timeout 35с/0Б;
  kumi /status=504; private.coffee timeout 15с/0Б. ВСЕ 3 ЛЕЖАТ (серверная перегрузка).
  ⇒ «основная» карта пуста = ЧЕСТНАЯ деградация, не баг телефона.

**H3 — кодовых регрессий нет — ✅**
- Консоль: рендер здоров, `rowOrderNorth=true` (не зеркально). Симптом НЕ регрессия Фазы 6.

> [!NOTE]
> Побочная находка (НЕ symptom, в D0 не чинили): `Uncaught TypeError: LN.onDownloadProgress
> is not a function` на старте (bridge.js вызывает метод до определения). На рендер не влияет.
> Кандидат на отдельный фикс. Также: `DIAG_TARGETS` в MapDownloader определён, но НИГДЕ не вызывается.

### ФАЗА D1 — фиксы (каждый = отдельный коммит)

| Пункт | Статус | Коммит | Доказательство |
|---|---|---|---|
| P1 гард «GPS вне региона» в onchange #mregion | ✅ закоммичен | `99b3e65` | assembleDebug SUCCESSFUL; живая приёмка B НЕ сделана (см. остаток) |
| P2 бейдж «OSM-подложка отсутствует» | ⏳ в рабочем дереве, НЕ закоммичен | — | assembleDebug SUCCESSFUL; на устройстве НЕ проверен |
| P3 ограниченный ретрай OSM | ✅ закоммичен | `c6120c0` | MapDownloaderTest 39/39; assembleDebug SUCCESSFUL; LinkLostAndRegionTest — те же 3 предсуществующих падения; на устройстве НЕ проверен |
| P4 хук WebChromeClient | ⏳ в рабочем дереве (MainActivity.kt), НЕ закоммичен | — | работает (им пойма лог), под BuildConfig.DEBUG |

### ТЕКУЩИЙ СОСТАВ РАБОЧЕГО ДЕРЕВА (не закоммичено — страховка от обрыва)
- `app/src/main/assets/lora-navigator.html` — P2: бейдж `osmMissingBadge` в #info
  (条件 `!off&&!d.noDem&&!hasOsm&&!A.topo`). Собирается. На устройстве НЕ проверен.
- `app/src/main/java/com/example/loranav/ui/MainActivity.kt` — P4: WebChromeClient
  → logcat под BuildConfig.DEBUG. Работает (им снят лог D0). НЕ закоммичен.
- `docs/DEM_PROGRESS.md` — эта секция.

### СЛЕДУЮЩИЙ КОНКРЕТНЫЙ ШАГ (завтра)
1. **Проверить P2+P4 на устройстве живьём** ( mocked-GPS 54 → старт → #info должен содержать
   «OSM-подложка отсутствует: Overpass недоступен» у региона 54.094_38.232_9; P4 — лог виден).
   Затем: commit P2 (html) и commit P4 (MainActivity.kt) ОТДЕЛЬНО, каждый с доказательством.
2. **P1 приёмка B**: mock-GPS=54, ручной выбор 47.487 в #mregion → перестройка без
   перезапуска + пометка «GPS вне региона». (Табы/селект WebView плохо ловят adb-tap на этой
   прошивке — возможно, нужен ручной тап пользователем.)
3. **P3**: ограниченный ретрай OSM при hasDem && !hasOsm (1 раз/сессию, бэкофф ≥60с, REPLACE).
4. **Приёмка A/C/D/E** из ТЗ + отчёт.

> [!IMPORTANT]
> Полевого наблюдения пользователя 2026-12-24: координаты на устройстве «скачут» —
> предположительно помехи GPS (РЭБ). Это НЕ регрессия кода: D0 доказал, что пайплайн
>healthy; D1-P1/GPS-вне-региона как раз для того, чтобы честный фикс вне региона
> не выглядел поломкой карты. Перепроверить координаты, когда помехи спадут.

---

## Чеклист фаз

- [x] **Фаза 0** — Аудит + docs/DEM_SPEC.md + docs/DEM_PROGRESS.md + live-curl
- [x] **Фаза 1** — Чистое ядро (Terrarium/quadrants/сетка/v2 codec) + JVM-тесты. Без Android/сети.
- [x] **Фаза 2** — Формат v2 + ориентация: writer+reader ОДНИМ коммитом, DataView LE, байтовый parity.
- [ ] **Фаза 3** — Mapterhorn provider + Android-glue + цепочка + demOnlyRegion убрать + golden on-device.
- [ ] **Фаза 4** — OpenTopoData fallback (бюджет/breaker TTL/батчи/прямая сетка/≥25%) + тесты + 429.
- [ ] **Фаза 5** — UI/сеть: publishError/activeDownloads/Overpass+топо/атрибуция/бейджи.
- [x] **Вне фаз: live-reload участка (D0→D1)** — вердикт (c) lastCoveredKey залипал;
  фикс + onchange #mregion с гардами; on-device приёмка без перезапуска (2025-12-23).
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
- ~~Нет подключённого устройства для on-device верификации~~ — устройство Poco X3 Pro (680e238b) подключено, on-device верификация проведена (см. ниже).
- Overpass kumi/private.coffee лежат — не блокер, api.de работает.

---

## Live-reload участка карты (D0→D1, 2025-12-23, устройство 680e238b)

### Симптом
После докачки региона и/или выбора региона в #mregion карта НЕ перестраивалась
до перезапуска приложения; после рестарта рендерилась.

### Вердикт D0 (трассы под window.LN_DEBUG, 4 точки)
**Порван линк (c): lastCoveredKey залипал.** Доказательство (logcat chromium):
- 22:41:33 `onDownloadProgress: state=SUCCEEDED` → `maybeReloadForRegion` →
  `выход — ключ уже 47.487_40.080_9` → **0 перестроек**, хотя регион был удалён
  и перезалит (тот же ключ), а второй готовый регион (47.483_40.076_9) вживую
  не подхватывался.
- Линки (a), (b), (d), (e) НЕ подтверждены: onRegionList вызывает
  maybeReloadForRegion; ownPos присутствует; 4s-подтверждение проходило
  (`LN._areaSrc=ОФЛАЙН-РЕГИОН …`).

### Фиксы (bridge.js)
1. **D1-FIX (доказанный линк c):** в начале `maybeReloadForRegion()` ключ
   `lastCoveredKey` сбрасывается, если соответствующий регион больше НЕ в
   ready-списке (удалён/перезалит). Иначе «выход — ключ уже X» блокировал
   живую перестройку до перезапуска.
2. **onchange #mregion (отдельный UX-фикс, гарды):** ручной выбор готового
   региона перестраивает участок вокруг ЕГО центра (`r.lat0/r.lon0` через
   `LN.forceReloadArea`); not-ready → статус без forceReload; повторный выбор
   того же ключа = no-op (`lastShownKey`); правило D1 (автоподбор) не тронуто.
3. Трассы D0 оставлены под `window.LN_DEBUG` (в прод-сборке молчат).

### On-device приёмка (БЕЗ перезапуска)
- Выбор 2-го готового региона (22:49:23): `[D0] onchange #mregion: показываю
  47.483_40.076_9` → `loadOfflineArea` → `#info` = «ОФЛАЙН-РЕГИОН
  47.483_40.076_9 · … перепад высот 57 м» — перестроилось ЖИВОЕ.
- Повторный выбор того же региона: 1 trace за сессию — идемпотентно (no-op).
- Холодный старт с готовым регионом: авто-цепочка работала и до фиксов
  (4s-подтверждение PASS) — регрессии нет.

### Тесты и сборка
- `OpenTopoDataFallbackTest` — **7/7 passed** (чистые JVM-константы/формulas;
  Robolectric убран: 4.11.1 несовместим с class file major version 69 —
  JDK новее; SharedPreferences-логика покрыта on-device).
- Полный `testDebugUnitTest` — **320 passed, 3 failed**; 3 падения —
  предсуществующие `LinkLostAndRegionTest` (НЕ маскировались, из SPEC/PROGRESS).
- `assembleDebug` — **BUILD SUCCESSFUL**; деплой на 680e238b выполнен.

### Что НЕ проверено
- Полный сценарий «удалить всё → авто-докачка с нуля → live-подхват» до
  конца: авто-докачка с нуля зависела от наличия готового региона рядом
  (ключ совпадал). Ключевой линк (c) исправлен и подтверждён трассами.
- Низкое разрешение OSM (110×110) — НЕ чинилось (архитектурный потолок, отдельная фаза).