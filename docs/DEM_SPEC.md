СПЕЦИФИКАЦИЯ: Офлайн-DEM без суточных квот. Mapterhorn → OpenTopoData → Open-Meteo(off).
Единственный источник правды. Ранние планы / «Open Questions» / cap z12 / «550 тайлов»
/ «заголовок 64 байта» / формула sizeKm/(111320*cos) без *1000 — ОТМЕНЕНЫ.

ЦЕЛЬ
DEM офлайн-регионов без суточных квот и заблокированных хостов. Цепочка:
Mapterhorn (основной) → OpenTopoData (fallback, только при Mapterhorn ok==0) →
Open-Meteo (ветка enabled=false, исключена). OSM-подложка и топо — опциональны,
деградируют честно (бейдж/lastError), регион не блокируется.
Компас/BLE/NavigatorService/навигационный FGS НЕ ТРОГАТЬ.

ПОДТВЕРЖДЕНО LIVE (принять как факт, не перепроверять наугад)
- tiles.mapterhorn.com/tilejson.json: encoding=terrarium, tileSize=512, maxzoom в
  TileJSON нет; фактически z13→404, z9..12→200 ⇒ maxzoom=12.
- Тайл 12/2504/1432.webp (47.4877,40.0806): 59070 Б, VP8L lossless 512×512;
  пиксель (14,254) RGB(128,31,128) → h=31.50 м; эталон OpenTopoData srtm30m 31.0 м (±2).
- Mapterhorn z12@512px = 12.9 м/px на 47.5° = standard z13@256px ⇒ квадрантная
  нарезка даёт нативный z13 без ресемплинга.
- api.opentopodata.org: /health OK, POST {"locations":"lat,lon|..."} работает;
  100 точек/запрос, 1 req/s, 1000 запросов/день; srtm30m −60..60, aster30m/mapzen глобально.
- api.open-meteo.com: 429 daily — не использовать. s3.amazonaws.com: TLS-reset.
- a.tile.opentopomap.org: таймаут 20 с. Overpass kumi/private.coffee: open64 (сервер).
- Скобки/bbox в OverpassQL корректны — не «чинить», только дедуп + тест + 1000×-фикс полуосей.
- Подсчёт тайлов (реплика tilesForBbox, сходится с комментарием TileStore «9×9=66»):
  9 км z10..13 = 30 {10:4,11:4,12:6,13:16}; 15 км = 56; z10..14 = 66/156.
  ⇒ MAX_TILES=250 НЕ срабатывает. DEFAULT_DEM_ZOOMS=10..13, cap z12 НЕ делать.

ЖЁСТКИЕ ИНВАРИАНТЫ
- 256px-контракт: маршруты TileFileServer (/dem/*.png,/dem_grid/*.bin,/osm/*.json,
  /topo/*.png), ElevModel.TILE_PX=256 (private, не обращаться), ключи регионов,
  атомарность staging→commit, MAX_TILES=250, троттлинг OpenTopoMap ≤1 req/s.
- Не качать tile.openstreetmap.org bulk/offline; не использовать Яндекс/2GIS/Google.
- Не строить основной путь на AWS S3; HGT-парсер НЕ писать.
- Не апскейлить/не добивать z13/z14 точечно; z14 не запрашивать.
- Writer и reader ориентация dem_grid — в ОДНОМ коммите (фаза 2).
- JVM-юнит-тесты: НИКАКИХ BitmapFactory/Bitmap.createBitmap/Canvas (Stub!).
  Bitmap-логика — в Android-glue; чистые функции на IntArray.
- Не заявлять «исправлено» без diff + проходящего теста/команды проверки.
- Каждая фаза оставляет приложение собираемым и работающим.

АРХИТЕКТУРА
A. MapterhornDemProvider:
   - Выходные тайлы = tilesForBbox(lat0,lon0,sizeKm,10..13) (standard 256px).
   - N1 (корректность): итерировать ВЫХОДНЫЕ тайлы; группировать по родителю
     (z-1,x/2,y/2); каждый уникальный родитель качать ОДИН раз (дедуп — только
     сеть); для каждого выходного тайла извлекать ЕГО квадрант (dx=x%2,dy=y%2)
     и писать dem/{z}/{x}/{y}.png. ВСЕ выходные тайлы записаны — без дыр.
   - Декод webp: BitmapFactory, inPreferredConfig=ARGB_8888; проверить
     width==512 && height==512, иначе честная ошибка. Lossless VP8L → RGB точный.
   - Квадрант (dx,dy)=(0,0)=верхний левый; пиксель (qx,qy)=
     source[(dy*256+qy)*512+(dx*256+qx)]. БЕЗ ресемплинга. Перекод в Terrarium
     PNG (Bitmap.compress PNG 100, lossless, RGB бит-в-бит).
   - 404 при z>12 — плановый ok404; 404 внутри z≤12 — ошибка покрытия.
   - Вежливость: ≤2 параллельных, пауза 150–250 мс, таймаут 20 с, 1 ретрай на
     сетевую ошибку. 429/403 → стоп + персистентный breaker (TTL ниже) + fallback.
B. Зумы: DEFAULT_DEM_ZOOMS=10..13; bridge.js zoomFor() cap 13; var Z=14 → 13;
   z14 не просить.
C. dem_grid.bin:
   - Mapterhorn-ветка: семплировать из скачанных dem/ через ElevModel (bilinear),
     zoom = region.demZoomRange.lastOrNull() ?: 13 (передавать явно).
   - OpenTopoData-ветка: dem/ пуст → сетка пишется НАПРЯМУЮ из heights, через
     ElevModel НЕ семплировать.
   - Сетка адаптивная: gridN = clamp(round(sizeKm*1000/30),111,320), row0=СЕВЕР.
D. OpenTopoDataDemProvider (fallback, ТОЛЬКО если Mapterhorn ok==0):
   - POST https://api.opentopodata.org/v1/srtm30m,aster30m (multi-dataset).
     Подтвердить одним curl ДО кода; при отказе — переключение по широте:
     |lat|≤60 → srtm30m, иначе aster30m.
   - {"locations":"lat,lon|..."} ≤100 точек, пауза ≥1100 мс, сетка 111×111
     (124 запроса), row0=СЕВЕР.
   - Бюджет ≤1000/день: счётчик+дата в SharedPreferences; ПЕРЕД первым запросом
     остаток ≥ числа батчей, иначе честный отказ ДО запроса.
   - 429/403: ноль ретраев, стоп, breaker переживает перезапуск процесса.
   - Частичные точки: сохранить в staging; коммит только при покрытии ≥25%.
     source="opentopodata". Без dem/: 3D/hillshade из сетки работает, горизонтали
     скрыты с честным бейджем (не падать).
E. Open-Meteo: ветка enabled=false, из цепочки исключена.
F. Частичный Mapterhorn: ok>0 но <100% — коммитить частичные тайлы, сетка с
   NaN-дырами (lowConfidence), НЕ добивать через OpenTopoData. Fallback при ok==0.

ФОРМУЛА СЕТКИ (U1: ВСЕ расстояния в МЕТРАХ sizeKm*1000; тригонометрия в РАДИАНАХ)
   latNorth = lat0 + (sizeKm*1000/2)/110540.0
   lonWest  = lon0 - (sizeKm*1000/2)/(111320.0*cos(Math.toRadians(lat0)))
   dLat = (sizeKm*1000)/(gridN-1)/110540.0            // град/строка, на юг
   dLon = (sizeKm*1000)/(gridN-1)/(111320.0*cos(Math.toRadians(lat0))) // град/колонка, на восток
   lat(r)=latNorth - r*dLat ; lon(c)=lonWest + c*dLon
   Симметрия: latNorth-(gridN-1)*dLat == lat0-(sizeKm*1000/2)/110540 (юг). ✓
   ЗАПРЕТ: sizeKm/(111320*cos) без *1000 — 1000× ошибка (9 м вместо 9 км).
   ЗАПРЕТ: cos(lat0) без toRadians — cos(47.4877 rad)=-0.93455 инвертирует долготу.
   Константы 110540/111320 совпадают с bridge.js → parity точный.
   bridge.js: удалить хардкод RR_bin/dLa_bin/dLo_bin, брать rows/cols/dLat/dLon/
   latNorth/lonWest ИЗ v2-заголовка.

ФОРМАТ dem_grid.bin v2 (little-endian, ЗАГОЛОВОК = 68 БАЙТ)
   offset 0  : magic[4] ASCII "LNDM"
   offset 4  : version Int32 = 2
   offset 8  : rows Int32
   offset 12 : cols Int32
   offset 16 : latNorth Float64
   offset 24 : lonWest Float64
   offset 32 : dLat Float64 (>0)
   offset 40 : dLon Float64 (>0)
   offset 48 : rowOrder Int32 (1=NORTH_FIRST, 0=SOUTH_FIRST)
   offset 52 : source[16] ASCII zero-padded ("mapterhorn"/"opentopodata")
   offset 68 : heights Float32[rows*cols], NaN=no-data
   Сумма: 4+4+4+4+8*4+4+16 = 68 (Float64-полей ЧЕТЫРЕ).
   Ридер: первые 4 байта=="LNDM" → v2 (heights с 68); иначе v1 (rows Int32,
   cols Int32, heights Float32 с 8), rowOrder=ЮГ, bbox из index региона.
   JS NORTH: lat(r)=latNorth-r*dLat; lon(c)=lonWest+c*dLon; rawZ[r*cols+c];
   rows/cols из заголовка (не хардкод 111).
   U2: Kotlin ByteBuffer — LITTLE_ENDIAN. JS DataView: КАЖДОЕ чтение
   getUint32/getFloat64/getFloat32 с littleEndian=true (по умолчанию BIG → мусор).

Terrarium encode (чистая функция, carry)
   v=h+32768; R=floor(v/256); G=floor(v-R*256); B=floor((v-R*256-G)*256+0.5);
   если B==256 {B=0; G+=1; если G==256 {G=0; R+=1}}; clamp 0..255.
   void/NaN → RGB(0,0,0) (sentinel h=-32768).
   Декод: h=R*256+G+B/256-32768; h≤-32000 → NaN. Round-trip ≤1/256 м.

BREAKER TTL (U3)
   Mapterhorn: 429 → пауза max(Retry-After,1ч); 403 → 24ч; сетевые ошибки →
   короткий ретрай, НЕ персистентный breaker. По истечении TTL источник снова
   пробуется. OpenTopoData: дневной breaker до следующего локального дня.
   Транзиентный 403 не должен навсегда уводить в fallback.

OVERPASS / ТОПО / UI
   - Overpass: дедуп buildOverpassQuery/overpassQueryImpl в одну; OSM_MIRRORS →
     [overpass-api.de/api/interpreter, overpass.kumi.systems, overpass.private.coffee];
     обновить DIAG_TARGETS; регрессионный тест (фильтры в скобках + bbox подставлен
     + полуоси в метрах). Live-curl elements>0; все зеркала лежат → регион без
     osm.json, честный бейдж, lastError в прогресс (не глотать).
   - 1000×-фикс bbox — ОТДЕЛЬНЫЙ коммит: halfLon=(sizeKm*1000)/2/(111320*cos(toRadians)),
     halfLat=(sizeKm*1000)/2/110540. Сейчас полуось по долготе ~6 м вместо 4.5 км.
   - Топо: ротация a/b/c.tile.opentopomap.org; все недоступны → честное сообщение
     «топо-слой недоступен из текущей сети», регион не блокируется.
   - publishError сохраняет done/total/pct (снимок в @Volatile поле Worker'а),
     добавляет только error.
   - enqueue: cancelAllWorkByTag(TAG_PUBLIC) + ExistingWorkPolicy.REPLACE.
   - activeDownloads(): lat/lon/sizeKm парсить из ключа через Region.normalizeKey
     (ru-ключи с запятыми), не нули.
   - Атрибуция в UI карты (постоянно, мелко): «© Mapterhorn
     (mapterhorn.com/attribution) · © OpenStreetMap contributors»; при топо —
     «© OpenTopoMap (CC-BY-SA)». Источник DEM (v2 source) показывать в инфо региона.
   - Бейдж hasDemAny проверить на обоих путях (Mapterhorn и fallback).

КРИТЕРИИ ПРИЁМКИ (финальные, все обязательны)
1. Регион 9×9 км (47.4877,40.0806): DEM через Mapterhorn ≤90 с; нет retry-циклов
   429; standard z10..13 заполнены (30 тайлов), z14 не запрашивается; регион НЕ
   отклонён MAX_TILES; «DEM пуст» при максимальном pageZoom отсутствует.
2. Golden vector: высота (47.4877,40.0806) из тайлов = 31.5±2 м (эталон 31.0);
   рельеф НЕ зеркален; размах сетки == sizeKm (НЕ 9 м).
3. Симуляция 429 OpenTopoData: 1 запрос → стоп → breaker переживает перезапуск;
   повтор в тот же день — 0 запросов; отказ по бюджету ДО первого запроса.
4. Авиарежим: готовый регион рендерится полностью, внешних обращений 0 (127.0.0.1).
5. Старый v1-регион не зеркалится после обновления.
6. Все существующие юнит-тесты + новые зелёные (./gradlew :app:testDebugUnitTest);
   assembleDebug ok; деплой на Poco X3 Pro.
7. Скриншоты: список регионов с бейджем DEM и атрибуцией, 3D-рельеф реального
   региона, ближний зум без «DEM пуст».
8. Отчёт: таблица «файл → изменение → чем проверено», live-curl зеркал
   Overpass/топо и multi-dataset OpenTopoData, фактический подсчёт тайлов (30/56),
   что НЕ проверено и почему. Каждый фикс — отдельный коммит; фаза 2 — одним.

СТОП-УСЛОВИЕ: источник недоступен с телефона — не подменять молча, вынести
в отчёт и остановиться на выборе альтернативы; VPN/прокси без спроса не включать.

КАРТА ФАЗ (каждая — отдельная сессия, приложение после каждой работает)
0 Аудит + docs/DEM_SPEC.md + docs/DEM_PROGRESS.md + live-curl.
1 Чистое ядро (Terrarium/quadrants/сетка/v2 codec) + JVM-тесты. Без Android/сети.
2 Формат v2 + ориентация: writer+reader ОДНИМ коммитом, DataView LE, байтовый parity.
3 Mapterhorn provider + Android-glue + цепочка + demOnlyRegion убрать + golden on-device.
4 OpenTopoData fallback (бюджет/breaker TTL/батчи/прямая сетка/≥25%) + тесты + 429.
5 UI/сеть: publishError/activeDownloads/Overpass+