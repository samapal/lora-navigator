# ARCHITECTURE.md — LoRa Navigator (пеленгатор Meshtastic-маяков)

> Документ сверен с фактическим кодом репозитория (`app/src/main`, assets, юнит-тесты)
> при ревизии **27.12.2026**. В эту ревизию документ актуализирован по коду: добавлены
> `HotColdTracker` / `ArrowMode` (§2, §4, §5), блок **B6** (подтверждение скачка двумя
> кадрами, tilt-гейт, latch источника RV↔accel+mag — §6), гейт `ownFrozen` /
> `OWN_FIX_MAX_AGE_MS` (§5), боевой конфиг Scan360 (§5); исправлены устаревшие константы
> (`LINK_WARN_MS`/`LINK_LOST_MS`, `SPATIAL_ARROW_SIGMA_M`, гистерезис `AzimuthEstimator`,
> `minSamplesPerBin`, `rxLatencyOffsetMs`); удалены дубли в §9 и хрупкие утверждения
> (число тестов, построчные счётчики файлов).
>
> Всё, что помечено «реализовано», существует в коде; раздел 9 отдельно перечисляет
> спроектированное, но отсутствующее. Офлайн-карты описаны по ревизии
> [DEM_SPEC.md](file:///Users/user/lora-navigator/docs/DEM_SPEC.md) 3.1
> и принятым D1/Фаза 6 (цепочка Mapterhorn → OpenTopoData, формат `dem_grid` v2, зумы
> 10..13, D1-фиксы P1–P4) + Фаза 7 (векторный OSM-оверлей) + P3-фикс индекса 24.12.
>
> **Правило сверки:** источник истины — исходный код, а не этот документ. Там, где код
> сам себе противоречит (см. блок про хват в §1 и `TRAIL_GAP_M` в §8.1), расхождение
> зафиксировано явно и помечено как открытый вопрос, а не «сглажено» молча.

## 1. Назначение и стек

Android-приложение «лисьей охоты»: поиск направления (и грубых координат)
Meshtastic-маяка по уровню сигнала (RSSI/SNR), курсу компаса и GNSS-фиксам телефона.
Маяк — любая станция Meshtastic в эфире; пеленгатор — подключённый по BLE или USB
(OTG) узел, через который телефон принимает радио.

| Слой | Технологии |
|---|---|
| Ядро (`core`) | чистый Kotlin, без Android (единственное исключение — `android.util.Log` для диагностики) |
| Транспорт (`mesh`) | `org.meshtastic:sdk-bom:0.9.1` (sdk-core, sdk-transport-ble, sdk-transport-serial); protobuf-классы `org.meshtastic.proto.*` приходят из артефакта `org.meshtastic:protobufs-android:2.8.3` через BOM, а **не** из [`app/src/main/proto/meshtastic/`](app/src/main/proto/meshtastic/) — эти `.proto` в сборке не компилируются (см. §11) |
| Сервис | Foreground-сервис, корутины/Flow (`kotlinx-coroutines-android:1.11.0`), `SupervisorJob + HandlerThread("nav-engine").asCoroutineDispatcher()` — **весь движок/сенсоры/тикер/BLE на одном выделенном потоке** (см. §7) |
| UI | WebView поверх assets (`lora-navigator.html` + `bridge.js`), компас — нативный `ROTATION_VECTOR`, слушается В СЕРВИСЕ |
| Сборка | AGP 9.5.0, Kotlin 2.5.0, JVM target 17, compileSdk 36, minSdk 26, targetSdk 35, `buildFeatures.buildConfig = true` (диагностика `BuildConfig.DEBUG`) |
| Тесты | JUnit 4.13.2, `unitTests.isReturnDefaultValues = true` (Log в движке — no-op на JVM) |

Один Gradle-модуль `:app`. Ядро тестируется юнит-тестами без устройства:
`./gradlew :app:testDebugUnitTest` — 30+ тест-классов в пакете
`com.example.lora_navigator` (точный счётчик намеренно не фиксируется: он устаревает
каждым коммитом; актуальное число печатает сам Gradle). После P0/P1-фиксов
threading/FGS-проверка включает
session logger на single-thread IO dispatcher, lifecycle-safe frozen-compass recovery
и async WorkManager/disk I/O в `MainActivity`. После полевого прогона 25.12
(Новочеркасск, ул. Кастановой) добавлены: отбраковка burst-pair corrupt RSSI и
omega-glitch сэмплов (`reject` в SessionLog), гигиена Scan360 DONE (откат стрелки
при LOW gate + сводка бинов в лог), якорь эллипса SpatialLocator на истинный пик
(`B_MAX_DB = 6`, физпроверка `d_strong` vs `d_weak`).

> [!WARNING]
> **Единый хват — ОТКРЫТЫЙ ВОПРОС: код сам себе противоречит.**
>
> Инвариант ТЗ v2, который в коде действительно соблюдается: положение и высота крепления
> **не меняются весь сеанс**; тень тела присутствует во ВСЕХ режимах, поэтому модели
> учитывают её явно (свободный теневой член), а не рассчитывают на её отсутствие:
> теневой член в градиенте (T2.4) и в SpatialLocator (T3.2), децимация журнала по сектору
> курса (T3.1), watchdog крепления (T3.3.4), сонификация как основной канал обратной
> связи, когда экран не виден (T3.3.3).
>
> **Какое именно положение тела — в коде зафиксированы ДВА взаимоисключающих:**
>
> | Что говорит код | Где | Какое положение |
> |---|---|---|
> | «он должен быть **прижат к груди** весь сеанс, антенна вертикально» | [`NavigatorEngine.kt:765`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:765) (mount-watchdog), [`:2208`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:2208) (divergence), [`:643`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:643) (однотап), [`RssiCalibrationWizard.kt:67`](app/src/main/java/com/example/loranav/core/RssiCalibrationWizard.kt:67), [`SpatialLocator.kt:56`](app/src/main/java/com/example/loranav/core/SpatialLocator.kt:56) | **грудь / ось −Z** |
> | «держите телефон **перед собой горизонтально** (верхним торцом по направлению движения), антенна вертикально» | [`NavigatorEngine.kt:3101`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:3101), [`:3208`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:3208), [`:3234`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:3234), [`:3241`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:3241) (advice) | **вытянутая рука / ось +Y** |
> | UI-подпись «ХВАТ: ГОРИЗОНТАЛЬНЫЙ (+Y · верх телефона вперёд)»; кнопки выбора хвата скрыты | [`bridge.js:678`](app/src/main/assets/bridge.js:678) | **горизонтальный / +Y** |
> | Инструкция оператора | [`README.md`](README.md) | **горизонтально** |
>
> Математика `AzimuthEstimator` **нейтральна**: она поддерживает обе оси (+Y горизонтальный,
> −Z грудной) и выбирает по величине горизонтальных проекций, поэтому сам движок не сломается
> ни при каком хвате. Ломаются **подсказки**: пользователь, читающий advice «держите
> горизонтально», стоит иначе, чем требует watchdog крепления («прижат к груди»), и получает
> ложный `mountSuspect` и `axisUntrusted`.
>
> **Статус: открытый продуктовый вопрос.** Документ намеренно НЕ выбирает сторону — до
> решения оператора все перечисленные места кода считаются действующими. Требуется либо
> привести все подсказки к одному хвату, либо снять инвариант «хват не менять» и
> документировать авто-выбор оси как штатный режим.

## 2. Слои

```
┌─ UI ────────────────────────────────────────────────────────────────┐
│ ui/MainActivity        permissions, WebView-host, bridge-команды,   │
│                        коллекторы heading/uiState, диагностика      │
│                        main-thread кадров (BuildConfig.DEBUG)       │
│ assets/lora-navigator.html  панели 01–06, компас-canvas (#cv),       │
│                            3D-карта (#mv), легаси-симулятор,        │
│                            angDiff/raf-gap/visibility-диагностика   │
│ assets/bridge.js       native↔DOM; единый писатель курса            │
│                        (lastHeadingRxMs + fallback), флаги          │
│                        LN.nativeNav / LN.simNodes, чанкованный DEM  │
└──────────────▲──────────────────────────────────┬────────────────────┘
               │ UiState/NavState JSON (1 Гц)     │ cmd(...), heading ~15 Гц
┌─ Service ────┴──────────────────────────────────▼────────────────────┐
│ service/NavigatorService  FGS(connectedDevice|location), GPS,        │
│   ticker 1 Гц, владеет LinkManager + NavigatorEngine, BLE-autoconnect│
│   (bonded), watchdog опроса позиции, UiState, лёгкий heading-поток;  │
│   КОМПАС (сенсоры + склонение + AzimuthEstimator) — здесь, на       │
│   потоке nav-engine; scope = engineHandler.asCoroutineDispatcher()   │
└──────────────▲──────────────────────────────────┬────────────────────┘
               │ MeshSample / OwnFix / heading    │ selectNode/ping/scan/blind/calibrate
┌─ Domain (core) ─────────────────────────────────▼────────────────────┐
│ NavigatorEngine  FSM + арбитраж стрелки + advice + blind + scan      │
│   (НЕ потокобезопасен: все мутации — на engine-thread)               │
│ Scan360  SignalMath  RssiModel(+GradientTracker)  Odometer  Geo      │
│ BeaconTracker  RayFix  BlindLocator  HotColdTracker                  │
│ SpatialLog + SpatialLocator                                          │
│ AzimuthEstimator (выбор оси ПО ПРОЕКЦИЯМ + временной гистерезис B5) │
│ MagneticHealth (норма поля)  RotationFreezeDetector (залипание B5)  │
│ RssiCalibrationWizard                                               │
│ Models (MeshSample/MeshNode/OwnFix/NavState/NavMode/MeshPosition)    │
└──────────────▲───────────────────────────────────────────────────────┘
               │ proto → domain
┌─ Mesh (транспорт) ───────────────────────────────────────────────────┐
│ LinkManager  RadioClient lifecycle, node-db, online vs live, ping 12 с│
│ MeshConvert  proto→MeshSample/MeshNode + кламп мусора                │
│ MeshtasticBle / MeshtasticUsb / RadioTransports   BLE/USB + кэш рекламы│
└──────────────────────────────────────────────────────────────────────┘
```

Файлы (построчные счётчики НАМЕРЕННО не указываются — они устаревали и врали:
`NavigatorEngine.kt` был задокументирован как 3391 строка при фактических 3728):

- [MainActivity.kt](file:///Users/user/lora-navigator/app/src/main/java/com/example/loranav/ui/MainActivity.kt) — WebView-host и bridge; maps/WorkManager/disk I/O вынесены в suspend+IO
- [lora-navigator.html](file:///Users/user/lora-navigator/app/src/main/assets/lora-navigator.html) — разметка блоков 01–06, компас-canvas, 3D-карта
- [bridge.js](file:///Users/user/lora-navigator/app/src/main/assets/bridge.js) — native↔DOM, единый писатель курса, `LN.setArrowMode`, `updateHotCold()`
- [NavigatorService.kt](file:///Users/user/lora-navigator/app/src/main/java/com/example/loranav/service/NavigatorService.kt) — FGS, engine-thread, sensors, session logger
- [NavigatorEngine.kt](file:///Users/user/lora-navigator/app/src/main/java/com/example/loranav/core/NavigatorEngine.kt) — FSM, арбитраж стрелки, `ArrowMode`, все константы движка
- [HotColdTracker.kt](file:///Users/user/lora-navigator/app/src/main/java/com/example/loranav/core/HotColdTracker.kt) — DIST/TIME/CELL-трекер (дефолтный источник стрелки)
- [AzimuthEstimator.kt](file:///Users/user/lora-navigator/app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt) — выбор оси, блок B6 (см. §6)
- [MagneticHealth.kt](file:///Users/user/lora-navigator/app/src/main/java/com/example/loranav/core/MagneticHealth.kt) — B5/Т2; T114 tolerance `0.60..1.40` от expected field
- [RotationFreezeDetector.kt](file:///Users/user/lora-navigator/app/src/main/java/com/example/loranav/core/RotationFreezeDetector.kt) — B5/Т3
- [Scan360.kt](file:///Users/user/lora-navigator/app/src/main/java/com/example/loranav/core/Scan360.kt) — ведомый обход, МНК-фит, тень тела
- [TrailLog.kt](file:///Users/user/lora-navigator/app/src/main/java/com/example/loranav/core/TrailLog.kt) — JVM-модель трека (источник истины по `gapM`)
- [MapDownloader.kt](file:///Users/user/lora-navigator/app/src/main/java/com/example/loranav/maps/MapDownloader.kt) — единый загрузчик региона
- [MapterhornDemProvider.kt](file:///Users/user/lora-navigator/app/src/main/java/com/example/loranav/maps/MapterhornDemProvider.kt) — основной DEM
- [OpenTopoDataDemProvider.kt](file:///Users/user/lora-navigator/app/src/main/java/com/example/loranav/maps/OpenTopoDataDemProvider.kt) — fallback DEM

## 3. Потоки данных

```mermaid
flowchart TD
  R[radio SX1262] --> SDK[Meshtastic SDK RadioClient]
  SDK --> LM[LinkManager.samples]
  LM --> EN[Engine.onSample]
  EN --> FILT{фильтры: selectedNode / viaMqtt}
  FILT --> POS[acceptBeaconPosition: beacon.accept + кросс-валидация G5]
  POS --> RTF{порт: portNum == 5 PORT_ROUTING?}
  RTF -->|да: ACK/маршрутизация| REJ[recompute + return:<br/>в RF-тракт не идёт]
  RTF -->|нет| SM[SignalMath.trueSignalDbm S]
  SM --> LOG[SpatialLog.add: t,lat,lon,heading,S]
  SM --> RAW[rawS / lastRawS: без медианы и EMA]
  SM --> MED[median-3 + RssiSmoother EMA по времени]
  MED --> MODE[recompute: mode, Δ-тест, advice]
  RAW --> GR[GradientTracker.add каждые 5 м пути]
  GR --> RF[RayFix.add: gradient-ray conf=0.3, рейт-лимит 30 с]
  GR --> WEDGE[detectShadowDrop → wedgeBearing]
  SC[Scan360.onPacket: бин по heading@rx] -->|DONE| RF
  LOG --> SP[SpatialLocator.estimate, рейт-лимит 30 с в tick]
  RF --> RS[raySolution]
  POS --> MODE
  SP --> BL[updateBlind: слепой арбитраж]
  RS --> MODE
  RS --> BL
  SC --> BL
  SM --> HCT[HotColdTracker: hybrid displacement/time]
  HCT --> BL
  MODE --> PB[publishBearing: гистерезис источника + круговой EMA + slew]
  BL --> PB
  PB --> NS[NavState]
  NS --> PS[service.pushUiState 1 Гц]
  PS --> MA[MainActivity buildStateJs]
  MA --> BJ[bridge.js LN.onState] --> DOM[панели/компас]

  SEN[NavigatorService compassListener ROTATION_VECTOR<br/>+ MAGNETIC_FIELD + ACCELEROMETER<br/>на nav-engine] --> FRZ[RotationFreezeDetector B5<br/>залипание → recovery r1/r2]
  SEN --> MH[MagneticHealth B5/T114<br/>норма поля ±40%/std]
  SEN --> AE[AzimuthEstimator.trueAzimuthHeld<br/>временной гистерезис выбора оси B5]
  AE --> SH[service.setHeading<br/>magneticUnreliable + matrixFrozen]
  SH --> EH[engine.setHeading wallClockMs<br/>headingLastRxMs: watchdog rx-vs-change]
  SH --> SOH[scan.onHeading: кольцо азимута wall-clock]
  SH --> HF[_heading SharedFlow ~15 Гц] --> DOM

  GPS[LocationManager GPS + NETWORK] --> OF[engine.onOwnFix]
  OF --> OWN[own / ownCoarse + Odometer + origin]
  OWN --> PS

  BJ -->|cmd| MA --> SVC[service: selectNode / startScan360 / setBlindMode / calibratePoint / connectBle]
  SVC --> EN
  SVC --> LM
```

ASCII-фолбэк (приём радио → UI):

```
radio → SDK → LinkManager.samples → Engine.onSample
   ├─ фильтры: nodeNum == selectedNode, не viaMqtt
   ├─ position → beacon.accept (time/source/sats/clock-skew) → кросс-валидация G5 (по lastRawS)
   ├─ portNum == 5 (PORT_ROUTING: ACK/маршрутизация) → recompute + return:
   │    в RF-тракт НЕ идёт (ФИКС 3.4); позиция уже принята — порядок
   │    «accept position → filter routing» сохраняется: координаты без rx_rssi
   │    продолжат включать GO_TO
   ├─ S = RSSI − 10·log10(1+10^(−SNR/10)) → lastRawS / rawS (без сглаживания)
   ├─ отбраковка мусора (фикс 25.12): |ω| > 500 °/с → reject "omega_glitch";
   │    прямой пакет (hops=0) в пределах 1500 мс после предыдущего с
   │    |Δrssi − Δsnr| > 6 дБ → reject "burst_rssi_snr" (SX1262 burst-артефакт:
   │    rx_rssi падает до 16 дБ при Δsnr < 2 дБ). Отклонённый сэмпл НЕ идёт в
   │    smoothedRssi/SpatialLog/Scan360/GradientTracker (позиция payload
   │    принимается), причина пишется в SessionLog.Entry.reject
   ├─ SpatialLog.add(t, lat, lon, heading, S)         [только при own != null]
   ├─ median-3 → RssiSmoother.step(α = 1 − exp(−Δt/τ)) → smoothedRssi
   ├─ Scan360.onPacket(S, packetId)                    [RUNNING или collecting]
   └─ GradientTracker.add(pathM, lastRawS, e, n)       [каждые 5 м пути]
        ├─ detectShadowDrop → wedgeBearing
        └─ reliable → RayFix.add(conf=0.3)             [рейт-лимит 30 с]
tick 1 Гц → tickScan (MOVE→ALIGN→HOLD / passive) + recomputeSpatial + recompute
   → computeBearing → updateBlind → publishBearing → NavState → pushUiState
   → MainActivity.buildStateJs → bridge.js LN.onState → DOM
```

Ключевое разделение сигнальных трактов (полевой провал, зафиксированный тестами):

| Что | Какой уровень | Почему |
|---|---|---|
| Бины скана, пассивная модель | сырой `S` | бины обязаны отражать пространственную картину, а не среднее за минуты |
| `GradientTracker` | `lastRawS` (сырой S) | медиана+EMA сдвигали градиент на 40–85 м при движении |
| Кросс-валидация координат (G5) | `lastRawS` | `smoothedRssi` отстаёт на 30–60 с и смещает допуск |
| Δ-тест (G4) | `lastRawS` | то же |
| Режимы CLOSE/FOUND, шкала UI, blind-CLOSE | `smoothedRssi` | здесь нужна устойчивость к одиночным всплескам |

## 4. Машины состояний

### NavMode

`COLD → GO_TO → GRADIENT → CLOSE → FOUND` — выбирается в `recompute()`:

| Переход | Условие |
|---|---|
| `FOUND` | `dist < 15 м` **и** `smoothedRssi ≥ SATURATION_DBM − 5` |
| `GO_TO` | `beacon.fix.sigmaM ≤ GO_TO_SIGMA_M (100 м)` **и** не заблокирован Δ-серией (R3: при `FIELD_FIT` — Δ-серия **без age-гейта**, цель подавляется в `state()` при ЛЮБОМ возрасте; у `ONE_TAP`/`DEFAULT` — прежняя формула Δ-серия + `age > 60 с`) |
| `CLOSE` | `smoothedRssi ≥ CLOSE_DBM (−55)` с гистерезисом `+CLOSE_HYSTERESIS_DB (4)` если уже были в CLOSE/FOUND |
| `GRADIENT` | `fix.sigmaM ≤ 400 м` |
| `COLD` | всё остальное |

Приоритет намеренно такой: насыщение приёмника → FOUND (дистанция по сигналу бессмысленна),
ближняя зона → CLOSE, валидный GPS маяка → GO_TO (RSSI служит валидатором, а не источником).

### Scan360

`Phase: IDLE / RUNNING / DONE`, отдельно флаг `collecting` (пассивное окно).

Боевой путь — **ведомый равномерный обход** (`scanPaced = true`, P3):

```
start(nowMs, keepBins, paced=true)
   sweepOrder = недобранные бины (samples < minSamplesPerBin),
                ближайший к текущему курсу, далее по Config.direction
tick 1 Гц:
   MOVE   — стрелка ползёт к центру бина (arrowSlewDegPerSec = 18 °/с)
   ALIGN  — ждём совмещения курса (alignTolDeg = 20°)
   HOLD   — копим ≥ minSamplesPerBin замеров; holdTimeoutMs = 60 с → идём дальше
финиш:
   все бины sweepOrder пройдены        → finish()
   nowMs − startMs ≥ runTimeoutMs 240 с → finish() по накопленному (не abort)
   пакеты молчат > stalePacketMs 40 с   → abort("нет пакетов маяка")
   насыщение подряд ≥ satAbortN = 6     → abort движком (inSaturationZone)
   finish() с пустой/вырожденной моделью→ abortReason, result = null
abort: бины НЕ стираются — уходят в carryover и подхватываются следующим start()
```

`paced = false` (свободный оборот + `isReadyAround(φ)` + `buildPrompt`/`topupTarget`)
сохранён только как путь юнит-тестов фита. Промпт в paced-режиме — `sweepPrompt()`
с `note`, `moving`, `alignErrDeg`, `etaMs` и диагностикой `бины X/8, дублей, без азимута,
выбросов, насыщение`.

Пассивное окно (`collecting`, включается движком в blind-режиме): фаза остаётся IDLE,
`tickCollecting()` сбрасывает окно по `collectMaxAgeMs = 600 с` и **всегда** публикует
фит в `result` с `passive = true` (повторно — только при изменении φ/depth). Позиционное
старение: `windowStale(lat, lon)` по `PASSIVE_DRIFT_M = 20 м`; движок сбрасывает окно
и пишет честный note «модель круга сброшена».

`Gate: HIGH / MEDIUM / LOW` из фита: `peak−антипод = 2·depth`, `peak−бока = depth`,
`depth = hypot(A, B)`. HIGH требует `2·depth ≥ gateAntipodeDb (8)`, покрытого антипода,
`depth ≥ minDepthDb (2)` и ≥ `bootstrapMinBins (5)` бинов. Confidence: HIGH 0.85,
MEDIUM 0.55, LOW 0.25.

#### Тень тела (Commit 0–1: детектор оси тела)

Фит может залочиться на **ось тела** (модуляция уровня курсом grabbing hand) вместо
диаграммы направленности → φ перевёрнут на 180°. Детектор — **амплитуда 2-й гармоники**
остатков 1-гармоничного фита:

```
r_i = S_i − m_fit(θ_i)                     // остатки
amp2 = (2/N) · hypot(Σ r_i·cos2θ_i, Σ r_i·sin2θ_i)   // N = число БИНОВ
```

Нормировка на **N_бинов** (не на Σw): при `sigmaR ≤ 0` (дефолт тестов)
`binWeight() = число замеров`, Σw = 2·N, и нормировка на Σw занижала бы амплитуду вдвое.

**Гейт** (`shadowSuspectOf(amp2Db, depthDb)`):
- `amp2 ≥ SHADOW_AMP2_MIN_DB (2.5 дБ)` И `amp2 ≥ SHADOW_RATIO_TOL (0.8) · depth`
- Двухкритериальность: ось 3 дБ при depth 5 дБ → `3.0 ≥ 2.5` ✔ но `3.0 < 0.8·5 = 4.0` ✘ → флага нет
- Калибровка: чистая 2-я гармоника = 6.0 дБ, шум ±1 дБ → 0.067…0.646 дБ (запас 4×)

Результат — `Result.shadowSuspect: Boolean`, используется арбитражем стрелки.

> [!WARNING]
> **Опровергнутые метрики — не возвращаться:** `rho2 = hypot(C2,S2)/Σ|r|` — на сетке 8 бинов
> `cos(2θ) ∈ {0,±1}`, косинусная компонента уничтожается сэмплированием; шум достигал 0.761 —
> выше сигнала оси. `imbalance = osc2·(1−balance)` — не инвариантна к повороту ψ оси тела.

#### Якорь и старение ручного скана (Commit 2)

После `finish()` Manual-скана замораживается **якорь** позиции (`scanAnchorLat/Lon/Ms`):
- `noteOwnForScanFinish(lat, lon, acc)` — боевой путь: own сообщается до finish()
- `finish(nowMs, ownLat, ownLon, ownAcc)` — явные параметры (тесты)
- Позиция пассивного окна (`collectLat/Lon`) НЕ годна для якоря — `noteWindowPosition()`
  перетягивает за позицией при дрейфе > `ANCHOR_SNAP_M (50 м)`

`manualResultStale(ownLat, ownLon, ownAccuracyM, estM, nowMs) → Boolean`:
- Возраст > `SCAN_RESULT_MAX_AGE_MS (600 с)` → stale
- Дистанция от якоря > `max(SCAN_STALE_MIN_M, 0.15·estM, acc·SCAN_STALE_ACC_FACTOR)` → stale
- Адаптивный порог: при `estM = 1400` → `0.15·1400 = 210 м`; при `acc = 40 м` → `40·1.5 = 60 м`

Используется в `computeBearing()` path 4 и `updateBlind()` — устаревший ручной скан
блокируется во ВСЕХ писателях стрелки.

### BlindLocator.Phase

`NEEDS_SCAN / FOLLOW_BEARING / GO_TO_FIX / CLOSE` — вычисляется в `BlindLocator.recommend()`
и перезаписывается слепым арбитражем в `updateBlind()`. `GO_TO_FIX` заполняется движком,
когда стрелку ведут лучи (`raysOk`).

### LinkManager.Status

`Disconnected / Connecting(label) / Connected(label, myNodeNum) / Error(message)`.
`online` ≠ `live`: `online` — `last_heard` из node-db (`ONLINE_WINDOW_SEC = 2 ч`,
плюс допуск `CLOCK_SKEW_TOLERANCE_SEC = 15 мин`), `live` — пакет принят **нашим**
радио за `LIVE_WINDOW_MS = 5 мин` при `hops == 0`, не MQTT, с ненулевым `rx_rssi`.

### ArrowMode — выбор режима стрелки

[`NavigatorEngine.kt:27-28`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:27) —
`enum class ArrowMode { HOT_COLD, SCAN_360, AUTO }`, дефолт **`HOT_COLD`**.
В `NavState` отдаётся строкой `arrowMode` ([`Models.kt:344`](app/src/main/java/com/example/loranav/core/Models.kt:344)),
переключается из UI командой `LN.setArrowMode` ([`bridge.js`](app/src/main/assets/bridge.js),
чтение — `syncArrowMode()`).

| Режим | Поведение |
|---|---|
| `HOT_COLD` | **дефолт.** Стрелку ведёт `HotColdTracker` (см. §5). `SCAN_360` в этом режиме не участвует в арбитраже |
| `SCAN_360` | `phase == RUNNING` → `null` (стрелку ведёт `scanPrompt.targetDeg` через `computeBearing()` path 1); `phase == DONE` при `gate != LOW` и достоверном компасе → `scanRes.bearingDeg` |
| `AUTO` | **обходит HotCold** — работает прежняя многоисточниковая арбитража `computeBearing()`/`updateBlind()` |

> [!WARNING]
> **`HOT_COLD` — дефолт, но в §4 «Арбитраж стрелки» ниже описан только путь `AUTO`.**
> При дефолтном режиме именно HotCold-ветка решает, куда смотреть стрелке;
> многоисточниковая арбитража в этом случае не вызывается вовсе.

### Арбитраж стрелки

`computeBearing()` — «навигационный» источник (активен в `AUTO`; в `HOT_COLD`
вызывается только для path 1 RUNNING-скана):

1. `scan.phase == RUNNING` → `scanPrompt.targetDeg` (стоп-и-смотри: целевой бин, **не** маяк);
2. `mode == FOUND` → `null`;
3. `mode == GO_TO` + фикс → bearing на GPS маяка (разрешён `ownCoarse`);
4. `raySolution != null` + хороший `own` → bearing на точку пересечения;
5. `grad.reliable` + `range ≤ GRADIENT_CONE_M (250 м)` + не против теневого клина → `grad.bearingDeg`;
6. `scan.result`, `gate ≠ LOW`, компас достоверен, `!shadowSuspect`, `confidence > SCAN_MIN_CONFIDENCE (0.3)`, passive не `windowStale`, `!scanManualResultStale(estM)` → `scan.result.bearingDeg`.

#### HOT_COLD-арбитраж (дефолтный путь, [`NavigatorEngine.kt:2509-2628`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:2509))

Выполняется ДО многоисточниковой арбитражи. При `hotColdArrowActive = true`
движок публикует стрелку с `sourceOverride = "hotcold"` ([`:2130-2131`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:2130)) —
**без фолбэка** на другие источники.

| Состояние `HotColdTracker` | Что делает движок |
|---|---|
| `deltaDb == null` (мало данных) | advice «СБОР БАЗЫ ТЕПЛО/ХОЛОД (пройдите ~40 м) — идите прямо», стрелка `null` |
| `saturated` (`FOUND` ИЛИ `currMedianDb ≥ SATURATION_ADVICE_DBM = −35`) | advice «МАЯК РЯДОМ (~5-15 м, насыщение) — повернитесь на месте, ищите пик», стрелка `null` |
| `RECEDE` + `bestCell` дальше `BEST_CELL_MIN_DIST_M = 15 м` | bearing на пиковую клетку, `hotColdArrowActive = true` |
| `RECEDE` без клетки | advice «ХОЛОДНЕЕ … вернитесь по своему следу», стрелка `null` |
| `APPROACH` + `spd ≥ 0.6f` + есть курс + `!compassUntrusted` | bearing по курсу движения, `hotColdArrowActive = true` |
| `FLAT` | **никогда** не заявляет стрелку, `null` |

> [!NOTE]
> **Полевой дефект 26.12.2026 (исправлен).** Старая ветка заявляла
> `hotColdArrowActive = true` на `FLAT`/стоя и при этом возвращала `null` —
> стрелка подавлялась даже при `S = −24 дБм`. Теперь `FLAT` не заявляет стрелку
> явно, а饱和ное состояние даёт advice вместо молчания.

`walkDistM` при `bearingSource == "hotcold"` или `hotColdArrowActive` —
**25 м** ([`:3021`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:3021)).

`updateBlind()` — слепой арбитраж (активен при `blindMode` **или** `fix == null || σ > 400 м`,
и **только** когда `mode != FOUND && scan.phase != RUNNING`), приоритеты:

```
1. ЛУЧИ      raySolution != null && rayFix.size() ≥ 3
             && sigmaMajorM ≤ 150 && baseSpreadDeg ≥ 30   → bearingToFix(evaluate = true)
2. СКАН/φ    scan.result.confidence > 0.3
             && !shadowSuspect
             && !(passive && windowStale)
             && !scanManualResultStale(estM)              → scan.result.bearingDeg
2b. ГРАДИЕНТ (при passive=true)  gradBrg приоритетнее scanBrg —
             живой градиент честнее пассивного φ           → gradBrg ?: scanBrg
2c. ГРАДИЕНТ (при passive=false) scanBrg приоритетнее gradBrg —
             ручной скан надёжнее градиента                → scanBrg ?: gradBrg
3. SPAТИАЛ   spatialFix != null && sigmaM ≤ SPATIAL_ARROW_SIGMA_M (120 м)
             → Geo.bearing(own → spatialFix)
             ДВЕ РАЗНЫЕ СИГМЫ, не путать: SPATIAL_ARROW_SIGMA_M = 120.0
             (NavigatorEngine.kt:3523) — допуск на стрелку;
             SPATIAL_REGION_SIGMA_M = 300.0 (NavigatorEngine.kt:3520) —
             допуск на отрисовку области поиска. В этом документе была одна
             цифра 150 м, которой в коде нет.
             фикс 25.12: spatialBrg подавляется при расхождении с достоверным
             gradBrg > 90° (живой градиент при движении честнее spatial)
4. ГРАДИЕНТ  reliable && компас достоверен && estM ≤ 250 м
             && не против клина (angularDistance < 90°)   → grad.bearingDeg
5. fallback  BlindLocator.recommend(scanShadowSuspect).
             scanShadowSuspect=true → «повторите скан», а не φ тени
```

**Гигиена Scan360 DONE (фикс 25.12):** при старте скана сохраняются pre-scan
`bearing`/`bearingSource` (`preScanBearing`/`preScanBearingSource`); при переходе
`scanPhase == DONE` с `gate < MEDIUM` (LOW) стрелка и источник НЕМЕДЛЕННО
откатываются к pre-scan значениям — UI никогда не показывает центр последнего
посещённого бина (например `337.5°`) как «результат скана». При DONE любого
гейта движок строит сводку `lastScanDoneSummary` (gate, φ, контраст
`2·depth` макс-vs-антипод, таблица бинов «центр → медиана S → число замеров»
через `Scan360.sampleCountOf`/`binMedianS`); сервис-тикер 1 Гц забирает её
`consumeScanDoneSummary()` (однократно, с обнулением) и пишет событием в
SessionLog. Правило «результат скана становится активным bearing только при
`gate ≥ MEDIUM`» сохранено.

`publishBearing()` — **единый писатель** стрелки (раньше bearing писался в трёх местах):

- RUNNING: `bearing = scanPrompt.targetDeg` **немедленно**, без EMA (пользователь замирает
  по команде, задержка запрещена), `bearingSource = "scan-target"`;
- иначе: смена источника только после `SOURCE_SWITCH_STREAK = 5` тиков преимущества
  (PHYS-фикс 24.12: поднято с 2 — конкурирующие RF-источники на мультипате расходятся
  на ~180° и дёргали стрелку «вперёд → назад → вбок»; 5 тиков при 1 Гц = 5 с гистерезиса),
  затем круговой EMA `BEARING_EMA_ALPHA = 0.35` c slew-limit `BEARING_MAX_SLEW_DPS = 30 °/с`.
  `bearingSource` — `"nav"` либо `"blind"`; доходит до UI полем `bearingSource`.
- **Adaptive slew-limit**: при `|d| > 120°` (разворот через 180°) используется
  повышенный slew-limit **90°/с** вместо штатного `BEARING_MAX_SLEW_DPS = 30 °/с` —
  разворот не телепортируется за 1 кадр и не растягивается на 10 с.
  Карта `bearingSmoothBySource` УДАЛЕНА (фикс регрессии «вперёд → назад → вбок»):
  синхронизация EMA при возврате источника более не нужна — adaptive slew
  обеспечивает плавный переход при любой величине скачка.
- **Transient null не рвёт память источника (фикс гистерезис-стопа):** при `raw == null`
  (пропадание источника на 1 тик — градиент/скан моргнуло) сброс `bearingSource = null` и
  `sourceStreak = 0` выполняется **только внутри `if (linkLost)`**. Раньше сброс был
  безусловным: после «моргнувшего» тика `source != bearingSource` триггерило ложную смену
  источника и стрелка замерла на `SOURCE_SWITCH_STREAK` (5 с). Теперь временный `null`
  просто делает ранний `return`, сохраняя активный источник и сглаженное значение.
- **Мгновенный снап после Scan360 DONE (`scanJustFinished`):** при завершении скана
  с `gate ≠ LOW` флаг `scanJustFinished = true`; в `publishBearing()` гистерезис
  `SOURCE_SWITCH_STREAK` пропускается для первого паблиша — стрелка «щёлкает» на
  результат скана без 5-секундной задержки. Флаг сбрасывается после первого
  использования или в `resetForNode()`.

**Фильтр PORT_ROUTING (ФИКС 3.4):** в `onSample` — ПОСЛЕ `acceptBeaconPosition` и ДО обновления `smoothedRssi`/`scan.onPacket`/`gradient.add`: безусловный `portNum == 5` (ACK/маршрутизация) → `recompute + return`. Служебные пакеты больше не загрязняют RF-тракт. Порядок «accept position → filter routing» сохраняется: координаты без `rx_rssi` продолжают включать GO_TO.

#### ARROW_TRACE (полевая отладка 24.12)

`traceArrow()` печатает в logcat (`Log.d`, тег `NavigatorEngine`) строку на каждый
значимый тик `publishBearing` с дедупликацией (печатать только при изменении source /
final ±2° / switched):

```
ARROW_TRACE: t=… src=blind raw_nav=… raw_blind=… final=… prev=… streak=… blindActive=… delta_deg=… switched=YES|no axis=+Y|−Z|?
```

Ключевой полевой сигнал: `switched=YES` с `delta_deg ≈ ±180°` — скачок источника.
Raw-азимуты nav/blind раздельно: `recompute()` запоминает их в `lastRawNav`/`lastRawBlind`
перед вызовом `publishBearing` (он получает уже слитое `blindRaw ?: rawBearing`).
Последние ≤10 строк едут в UI: `NavState.arrowTrace` → `navJson` → `LN._arrowTrace`
(bridge.js) → оверлей поверх розы компаса по долгому тапу (600 мс) на `#cv`
(lora-navigator.html) — полевая диагностика без adb.

## 5. Контракты

### NavState ([Models.kt](file:///Users/user/lora-navigator/app/src/main/java/com/example/loranav/core/Models.kt))

Навигация: `mode`, `targetLat/Lon`, `distanceM`, `rssiEstM`, `bearingDeg`, `rssiDb`
(сглаженное), `rawS` + `rawSAgeMs` (сырое), `snr`, `quality`, `trend`, `deltaDb`,
`gradientReliable`, `gradientSamples`, `gradientBaseM`, `beaconSigmaM/AgeS`,
`wedgeBearing`, `rayFixLat/Lon/SigmaM`, `rayCount`, `raySpreadDeg`,
`relativeBearingDeg`, `relativeSector`, `advice`.

Скан: `scanPhase`, `scanProgressDeg`, `scanBearing`, `scanFilledBins`, `scanBinsTotal`,
`scanRunPhase` (`"PACED"` во время RUNNING, иначе `null`), `scanTargetBearingDeg`,
`scanPaceHint`, `scanDiag`, `scanAbortReason`, `scanEtaMs`, `scanMoving`,
`scanAlignErrDeg`, `passiveBins`.

Слепой поиск: `blindPhase`, `blindMode`, `blindEstDistanceM`.

Режим стрелки: `arrowMode: String` (`"HOT_COLD"` / `"SCAN_360"` / `"AUTO"`,
[`Models.kt:344`](app/src/main/java/com/example/loranav/core/Models.kt:344)) — см. §4 «ArrowMode».

Гейт свежести своей позиции: `ownFrozen: Boolean` ([`Models.kt:347`](app/src/main/java/com/example/loranav/core/Models.kt:347)) —
см. блок «Гейт `ownFrozen`» ниже.

HotCold: `hotColdState` (`"APPROACH"` / `"RECEDE"` / `"FLAT"` / `null`) и
`hotColdDeltaDb` ([`Models.kt:329-331`](app/src/main/java/com/example/loranav/core/Models.kt:329)) —
читаются в `bridge.js` `updateHotCold()`.

### Гейт `ownFrozen` / `OWN_FIX_MAX_AGE_MS`

[`NavigatorEngine.kt:934-947`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:934) +
[`OWN_FIX_MAX_AGE_MS = 45_000L`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:3685).

Своя позиция считается **устаревшей** (`ownFrozen = true`), если с последнего
`onOwnFix` прошло `> 45 с`. Разморозка — новый фик, сместившийся `> 5.0 м`.
Геттер `freshOwn` ([`:103-104`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:103)) —
`own != null && (nowMs − lastOwnFixMs ≤ OWN_FIX_MAX_AGE_MS)`.

**Устаревший фик трактуется как ОТСУТСТВУЮЩИЙ** для: `SpatialLocator`, градиента,
Scan360, одометрии, accuracy-гейта и bearing. Это не косметика: без гейта движок
продолжал бы привязывать RF-модель к позиции, которая протухла на парковке или в
помещении, и стрелка вела бы на старый район.

### HotColdTracker ([HotColdTracker.kt](app/src/main/java/com/example/loranav/core/HotColdTracker.kt))

**Дефолтный источник стрелки** (`ArrowMode.HOT_COLD`). Три ортогональных режима;
движок создаёт единственный экземпляр ([`NavigatorEngine.kt:24`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:24)).

| Режим | Окна сравнения | Когда активен |
|---|---|---|
| **DIST** (первичный) | `[pathM−50, pathM−25)` vs `[pathM−25, pathM]` | есть валидный `pathM` (пройденный путь одометрии) |
| **TIME** (фолбэк) | `[now−60s, now−30s)` vs `[now−30s, now]` | `pathM == null` (нет одометрии) |
| **CELL** | сетка ~10 м, медиана по клеткам | всегда параллельно; питается `feedCell()` |

Каждое окно требует **≥ 2 сэмплов**, иначе состояние `FLAT`.

| Константа | Значение | Смысл |
|---|---|---|
| `CELL_SIZE_DEG` | `0.00009` | сторона клетки ≈ 10 м |
| `CAP_DBM` | `−4.0` | потолок уровня (насыщение) |
| `AGE_DECAY_MAX_PENALTY_DB` | `4.0` | максимум штрафа за возраст сэмпла |
| `CELL_MAX_AGE_MS` | `600_000` (10 мин) | TTL клетки |
| `THRESHOLD_DB_DENSE` | `3.5` | порог Δ при ≥ 2 сэмплах в обоих окнах |
| `THRESHOLD_DB_SPARSE` | `5.0` | порог Δ при稀疏ных окнах |
| `CELL_MAX_SAMPLES` | `64` | приватно: кольцевой буфер клетки |
| `CELL_MAX_COUNT` | `2048` | приватно: лимит клеток |
| `BACK_SEARCH_STEPS_M` | `[20,25,30,35,40]` | приватно: шаги обратного поиска |

**API:** `feed(nowMs, pathM, sDb)`, `feedCell(nowMs, lat, lon, sDb)`, `bestCell(nowMs)`,
`cellMedianAt`, `prevCellMedian`, `cellCount`, `diagSummary()`, `reset()`.

**Pruning:** DIST — выбрасывает `pathM < pathM−150` или возраст `> 600 с`;
TIME — возраст `> 120 с`.

> [!WARNING]
> **HOTFIX в `decayedSdb` — не возвращаться.** Прежняя формула
> `maxOf(medianSdb − 0.5·ageMinutes, CAP_DBM)` **поднимала каждый реальный уровень**
> (−60…−105 дБм) до `CAP_DBM` (−4 дБм): все клетки оказывались равны, и `bestCell`
> выбирал клетку произвольно. Сейчас штраф за возраст применяется **только к
> сравнению**, сам уровень не клампится.

### Цепочка FOUND и гейты «маяк рядом»

`FOUND` удерживается латчем из четырёх независимых условий
([`NavigatorEngine.kt:3701-3710`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:3701)):

| Константа | Значение | Условие |
|---|---|---|
| `FOUND_SPATIAL_SIGMA_M` | `120.0` | σ пространственной оценки ≤ 120 м |
| `FOUND_BEST_CELL_MAX_DIST_M` | `20.0` | пиковая клетка ≤ 20 м от себя |
| `FOUND_BEST_CELL_MAX_AGE_MS` | `600_000` | клетка не старше 10 мин |
| `FOUND_LATCH_MAX_AGE_MS` | `60_000` | латч держится ≤ 60 с |

Дополнительно: `SATURATION_ADVICE_DBM = −35.0` ([`:3692`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:3692)) —
порог «маяк рядом» для advice; `BEST_CELL_MIN_DIST_M = 15.0` ([`:3698`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:3698)) —
минимальная дистанция пиковой клетки, чтобы RECEDE-стрелка не дёргалась на месте.

Состояние тренда `trend2 == "STEADY"` при полном окне и
`|trendRawDeltaDb| < TREND_MIN_DELTA_DB = 3.0` ([`:3716`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:3716))
даёт advice «НЕЗНАЧИМО (|Δ| < 3 дБ)» — раньше в документе это состояние не описано.

Кросс-проверка источников: `SPATIAL_CROSS_CHECK_FACTOR = 2.0` при
`calibrationSource == FIELD_FIT` и `3.0` при некалиброванной кривой
([`:3562`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:3562),
[`3565`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:3565)).

Отладка стрелки (24.12): `arrowTrace: List<String>` — последние ≤10 строк ARROW_TRACE
(источник, raw-азимуты nav/blind, дельта, switched); сериализуется в `navJson` полем
`arrowTrace` и показывается в UI по долгому тапу на компас (см. §4 «Арбитраж стрелки»).

Компас: `compassUntrusted`, `compassNote`, `headingAccuracyUnreliable`.

Диагностика GO_TO (G0): `beaconRejectReason`, `deltaFailStreak`, `goToBlockedReason`,
`positionAgeS`, `positionSats`, `positionSource`, `lastPositionRxMs`, `ownCoarseUsed`.

**R3 (H1-фикс, полевые дефекты D3/D4 24.12) — Δ-подавление цели при ЛЮБОМ age.**
Маяк без GNSS-фиксации шлёт last-known координаты со свежими RTC-часами
(`timeSec=now`) → `beacon.accept()` принимает (`age≈0`) → старый age>60 гейт
блокировки GO_TO обходилась вечно (фантомный пин на карте). Реализация —
**недеструктивная**: `beacon.rejectCurrent()` внутри `recompute()` ОБНУЛИЛ бы
`lastFix` → `dist=null` → Δ-серия сбросилась в 0 и никогда не дожила бы до
порога. Поэтому серия `deltaFailStreak` копится в `recompute()` и читается
в точках потребления: `goToBlocked` (FIELD_FIT — без age-гейта) и `state()`
(`deltaSuppressed` → `targetLat=null`, пин/красная линия исчезают). ONE_TAP/
DEFAULT не подавляют (T3.3: наклон `n` не измерен, Δ-тест обвинил бы не GPS,
а незнание наклона) — для них сохранена прежняя защита Δ-серия + age>60 с.
Счётчик FIELD_FIT-only; регрессии: `DeltaRejectTest`, `GoToTest.deltaBlocking*`.

Потеря связи (задача A): `rssiAgeMs` (давность последнего ПРЯМОГО пакета),
`linkWarn` (молчание > `LINK_WARN_MS` = 90 с), `linkLost` (> `LINK_LOST_MS` = 120 с).
Было задокументировано 18/36 с — неверно; KDoc в `Models.kt:304`/`:307` и
`README.md` дают правильные 90/120 с.
При lost движок обнуляет RF-состояние (`smoothedRssi`/`rawWindow`/тренд/`lastSnr`),
`state()` отдаёт `rssiDb = rssiEstM = null`, `quality = 0.0`, `trend = STEADY`;
из стрелки запрещены живые RF-источники (градиент, `scan.result`, blind-совет),
разрешены координатные оценки (GPS маяка, RayFix, SpatialLocator) — стрелка
ВСЕГДА только на маяк, никогда на точку контакта/трек; advice — «НЕТ СВЯЗИ…
ВЕРНИТЕСЬ ПО ТРЕКУ НА КАРТЕ». Сервис на вход в lost пишет событие `link-lost`
в SessionLog и играет однократный двойной гудок+вибро; сонификация переходит
в паттерн «нет сигнала». UI: бейдж `#linkbadge` (жёлтый warn / красный lost),
шкала 0 с «НЕТ СВЯЗИ», `#dbm`/`#est` — «—», трек на карте подсвечивается
пунктиром как подсказка возврата (НЕ стрелка).

**R7 — снимок картового модуля (диагностика D1–D5 24.12).** `NavigatorService.
pushUiState()` пишет в SessionLog событие `event="map-snapshot"` с полем
`Entry.mapSnapshot: String?` (рейт-лимит 5 с): формат
`plotApprox=<lat,lon>;own=<lat,lon>,age=<Ns>;target=<lat,lon>|null,valid=<bool>;
streak=<N>;region=<gps|ray|spatial|none>`. Дублируется в logcat как
`MAP-SNAPSHOT <…>` (тег `NavigatorService`). `plotApprox` — намеренная
аппроксимация: нативный аналог центра участка = `ownDisplay` (центр = своя
позиция после R2-фикса); при РУЧНОМ выборе региона (#mregion) центр ≠ своя
позиция. Полевое воспроизведение D1–D5 читается из лога без chrome://inspect.

Область вероятности (задача B): `region: NavRegion?` — ОДИН регион за раз
с подписью источника; приоритет: свежий GPS маяка (σ ≤ `GO_TO_SIGMA_M`) >
RayFix (σ ≤ `RAY_REGION_SIGMA_M` = 150 м, разнос ≥ `RAY_REGION_BASE_DEG` = 30°) >
SpatialLocator (`informative`, σ ≤ `SPATIAL_REGION_SIGMA_M` = 300 м).
`NavRegion(source, lat, lon, semiMajorM, semiMinorM, azimuthDeg, sigmaM, mirror,
usedPoints, ageS)`; `mirror` = `SpatialLocator.Fix.bimodal` («ЗЕРКАЛО: 2 гипотезы»).
Плюс `walkBearingDeg` (= текущий bearing, единый писатель) и `walkDistM`
(GO_TO → дистанция до маяка; spatial → `adviceM`; ray → дистанция до пересечения;
иначе clamp 50..100 м). Карта рисует эллипс ПРОЕЦИРОВАННЫМ многоугольником
через `G()` после рельефа + линию «ИДИТЕ ~N м» (`LN.setRegion`/`LN.setWalkLine`
в bridge.js — единственный писатель, данные строго из `s.nav.*`).

### UiState / BleConn (NavigatorService)

`connection`, `nav: NavState?`, `nodes: List<MeshNode>`, `nodesTotal`, `ownNodeName`,
`heading`, `selected`, `ownPosFix`, `ble{connected, label, synced}`.
`synced` = пришёл `ownNode` из node-db (handshake SDK прошёл), независимо от `connected`.

### MeshSample / MeshNode / OwnFix / MeshPosition

- `MeshSample`: `nodeNum`, `rssiDb?`, `snr?`, `hops`, `viaMqtt`, `portNum`,
  `position?`, `rxTimeSec`, `packetId` (дедуп burst-повторов; 0 — дедуп выключен).
- `MeshNode`: `id`, `longName/shortName`, `lat/lon`, `lastHeardSec`, `lastSnr`,
  `hopsAway`, `viaMqtt` + live-поле `liveRssiDb`, `liveSnr`, `liveHops`, `liveAgeMs`, `live`;
  `hexId`, `displayName`, `networkAgeSec()`.
- `OwnFix`: `lat`, `lon`, `accuracyM`, `speedMps`, `tsMs` (без высоты).
- `MeshPosition`: `lat`, `lon`, `altM`, `timeSec`, `source: LocSource`, `sats`, `precisionBits`.

### Scan360.Prompt / Result / Config

- `Prompt`: `targetDeg?`, `sectorSamples`, `sectorTarget`, `filled`, `total`, `note`,
  `moving`, `alignErrDeg?`, `etaMs`.
- `Result`: `bearingDeg`, `gate`, `confidence`, `sigmaDeg`, `depthDb`, `residualDb`,
  `coveredSectors`, `totalSectors`, `passive`.
- `Config` — **дефолты в `Scan360.kt`** и **боевые значения в движке**
  ([`NavigatorEngine.kt:47-52`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:47))
  РАЗНЯТСЯ в двух полях; раньше в этом документе были перечислены только дефолты:

  | Поле | Дефолт `Scan360.kt` | Боевой конфиг движка |
  |---|---|---|
  | `minSamplesPerBin` | 2 ([`:72`](app/src/main/java/com/example/loranav/core/Scan360.kt:72)) | **3** |
  | `rxLatencyOffsetMs` | 0 ([`:121`](app/src/main/java/com/example/loranav/core/Scan360.kt:121)) | **550** |

  `rxLatencyOffsetMs` — компенсация задержки приёма между секторами: без неё пеленг
  смещается на угол поворота за время приёма пакета.

  Остальные (совпадают): `sectorDeg = 45`, `stalePacketMs = 40 000`,
  `dedupWindowMs = 3 000`, `runTimeoutMs = 240 000`,
  `saturateDb = SATURATION_DBM + 2 = −38`, `satAbortN = 6`, `outlierDb = 8`,
  `gateAntipodeDb = 8`, `minDepthDb = 2`, `weightCap = 8`, `collectMaxAgeMs = 600 000`,
  `arrowSlewDegPerSec = 18`, `alignTolDeg = 20`, `holdTimeoutMs = 60 000`,
  `direction = +1`, `pingPeriodMs = 12 000`.

### SpatialLog.Entry / SpatialLocator.Fix (T3.1 / T3.2)

- `Entry(tMs, lat, lon, headingDeg?, sDb, accuracyM, omegaDegPerSec, snrDb?)`.
  `sigmaEstimate(sigmaR)` — тот же `σ_i`, что в `Scan360`/`GradientTracker` (T2.2);
  `headingBin45` — сектор курса 0..7 (`-1` без курса).
  Журнал: децимация по ключу `(cell10м E, cell10м N, сектор курса 45°)` в ENU от origin,
  ≤ `MAX_PER_KEY = 3` на ключ (переполнение → вытесняется ХУДШАЯ по `σ_i`, если новая лучше);
  prune при вставке — старше 30 мин или дальше 500 м от позиции новой записи;
  `snapshot()` отдаёт хронологию. `decimate = false` — прежнее кольцо ≤ `MAX_POINTS = 500`.
- `Fix(lat, lon, sigmaM, usedPoints, baseSpreadM)` — контракт v1 сохранён (читается движком и
  гейтом `sigmaM`); v2 добавил `n, shadowDb, majorAxisM, minorAxisM, majorAxisBearingDeg,
  cloudSize, bimodal, adviceM, adviceBearingDeg, adviceText, informative`.
  Гейты `MIN_POINTS = 20`, `MIN_BASE_M = 50`.
- Commit 3 (гейты от fit-параметров): `dBestM: Double` — дистанция centroid → лучшая гипотеза
  (вход параллаксного гейта `baseSpread < PARALLAX_MIN_RATIO (0.15) · dBestM`),
  `sigmaPhysM: Double` — физическая неопределённость `dBest · ln10 · σ_eff / (10 · nFit)`;
  `σ_оценки ≥ σ_физ` (пол по неопределённости). `rssiEstM` в гейтах НЕ участвует —
  только в `searchRadiusM` (адаптивный радиус движка).

## 6. RF и математика

| Задача | Формула / реализация |
|---|---|
| Истинная мощность | `S = RSSI − 10·log10(1 + 10^(−SNR/10))`, `SNR` клампится лимитом пресета (`LONG_FAST = 250 кГц / −17.5 дБ`). Непрерывна на кроссовере сигнал≈шум — пол не нужен |
| Пол / чувствительность | `noiseFloorDbm(BW, NF=6) = −174 + 10·log10(BW) + NF`; `sensitivity = пол + snrLimit` |
| Сглаживание | медиана-3 (`RAW_WINDOW`) → EMA **по времени** `α = 1 − exp(−Δt/τ)`, `τ = TIME_BASED_TAU_MS = 15 с`, потолок `maxAlpha = 0.8`. В blind-режиме медиана отключена (медиана-1) |
| Модель пути | `RSSI(d) = rssi1m − 10·n·log10(d)`; по умолчанию `rssi1m = −30 дБм`, `n = 3.0`, `σ_r = 6 дБ`. `calibrationSource` (T3.3.1): `DEFAULT` / `ONE_TAP` / `FIELD_FIT` — **Δ-тест блокирует GO_TO только при `FIELD_FIT`** (однотап сдвигает кривую по вертикали, наклон `n` не измеряет) |
| Однотап-калибровка (T3.3.1) | «Я в 10 м от маяка, лицом к нему»: ≥ 3 пакета, **медиана** сырого S, отсев при `S > −45 дБм`, `rssi1m = S_med + 10·n·log10(10)`. Не «у маяка»: на 1 м `S ≈ −30 дБм` — насыщение SX1262, калибровка была бы мусорной |
| Градиент | МНК-плоскость `S = a + b·e + c·n` по **метрам одометрии**; окно `maxAgeSamples = 40` и **пространственное** окно `maxBaseM = 120 м`; `reliable` при `|∇|·база ≥ 2σ_r`; `minBaseM = 25` |
| Теневой клин | `detectShadowDrop(dropDb = 3, dropBaseM = 15)`: падение ≥3 дБ за 15–45 м пути → `wedgeBearing` = направление движения (цель не в этой полуплоскости). Падение считается **только** между сэмплами с разницей курса `< 30°` (T2.4): иначе «падение» — разворот корпуса, а не клин. **Истечение (фикс 25.12):** `wedgeBearing` обнуляется в `recompute()`, когда `nowMs − wedgeBearingAtMs > 60 с` ИЛИ появился достоверный градиент с `deltaDb > 3 дБ` (клиент двинулся и сигнал вырос — старый клин больше не актуален); сбрасывается и в `resetForNode()` |
| Теневой член градиента (T2.4) | единый хват: уровень модулируется курсом `+D·cos(θ−φ)`. Дизайн `[1, e, n, cosθ, sinθ]`, взвешенный МНК 5×5 (Гаусс с pivoting, контроль обусловленности); пеленг — из **пространственных** коэффициентов `atan2(b, c)`, косинусные — только компенсация. Включаем при разносе курса ≥45° и ≥6 сэмплах, иначе fallback на плоскость 3 параметра |
| Scan360 | взвешенный МНК 3×3 косинусоиды `m = a + A·cosθ + B·sinθ`, `w = min(n_i, weightCap)`, `solve3` с partial pivoting (det≈0 → null, φ не считаем); `φ = atan2(B, A)` (знак **+**), `depth = hypot(A, B)` |
| RayFix | взвешенное пересечение лучей: `Σ w·n·nᵀ·p = Σ w·n·(n·pᵢ)` в ENU, `w = confidence.clamp(0.05, 1)`; вырожденность при разносе базы `< MIN_BASE_DEG = 20°`; эллипс из `M⁻¹`, масштаб 150 м; `Tracker`: ≤ 6 лучей, возраст ≤ 3600 с |
| SpatialLocator (v2, T3.2 + Commit 3 + фикс 25.12) | для гипотезы `d_i = max(hypot(e_i−x, n_i−y), 5)`, `x_i = −10·log10(d_i)`, `φ_i = atan2(x−e_i, y−n_i)`, `c_i = cos(θ_i − φ_i)`; строка `[1, x_i, c_i]` → взвешенный МНК 3×3 → `[a, n, b]`, `R = Σw·(S−pred)²/Σw`. `n` свободен при `max_d/min_d ≥ 1.5` (иначе 3.0, 2 параметра), `n ∈ [1.5, 6]`, слабый ridge к 3.0; `b` включён **всегда** (хват один, гейта по хвату нет), `b ∈ [0, 6]` дБ (`B_MAX_DB = 6` — фикс 25.12: 15 дБ 허용овало мультипат-артефакты как «тень тела»), жёсткий ridge к 0 (`×B_RIDGE_NODIVERSITY_K = 10⁴`) без курсового разнообразия ≥60°. Сетка: грубая 50 м / `searchRadiusM` → top-3 → уточнение 10 м / 60 м; облако → полуоси; **гейты** (Commit 3): `parallaxFails = baseSpread < 0.15·dBest`, `physFails = σ_физ ≥ searchRadiusM·0.75`, `sigmaPhys = dBest·ln10·σ_eff/(10·nFit)` (при `sigmaR ≤ 0` → `σ_eff = QUALITY_SIGMA_R = 6.0`); `rssiEstM` в гейтах не участвует; guard `major ≥ 0.75·радиус`; **физпроверка пика (фикс 25.12):** у победившего кандидата средняя дистанция до top-20% сильнейших замеров `d_strong` vs до bottom-20% слабейших `d_weak`; `d_strong ≥ d_weak` — сигнал инвертирован → `informative = false`; совет вдоль большой оси |
| Nасыщение | SX1262 ≈ `SATURATION_DBM = −40 дБм`: выше — дистанция не считается, сэмпл «прокалывается», `CLOSE_DBM = −55` |
| Пинг | `PING_PERIOD_S = 12 с` для маяка; `PING_ALL_GAP_MS = 5 с` для массового опроса онлайн-узлов (duty cycle EU_868 — лимит **10%**, не 1%). T2.1: ускорение до 8 с только при EU_868 (869.4–869.65 МГц, `duty ≥ 10%`) и часовой бюджет TX `≤ 0.8·лимит`; откат на 12 с на всех выходах |
| Расхождение источников (T3.3.2) | попарная **круговая** разница достоверных пеленгов (φ скана при `gate ≥ MEDIUM` и живом окне / пространственная оценка при `informative` / RayFix / градиент `reliable` в конусе). Разнос `> SOURCE_DIVERGENCE_DEG = 45°` устойчиво `SOURCE_DIVERGENCE_STREAK = 3` тика → `quality ×0.5` + совет «повторите скан с другой точки» |
| Watchdog крепления (T3.3.4) | скачок медианы уровня `> MOUNT_JUMP_DB = 6 дБ` (≈ вдвое по мощности) БЕЗ смены позиции (`< 2 м`) и курса (`< 10°`) при едином хвате физически не объяснить расстоянием или тенью тела; подтверждение 2 замерами подряд; якорь ставится только на спокойную картину |
| Сонификация (T3.3.3) | нормировка S по `−120…−40 дБм` → логарифмический маппинг в `200…2000 Гц` (монотонно к цели); паттерны молчание / нет сигнала / «доберите сектор» / «цель рядом» / треккинг; `PARTIAL_WAKE_LOCK` на сессию (экран на груди не виден — звук обязан жить при выключенном) |
| Компас | `AzimuthEstimator.trueAzimuthHeld`: выбор оси +Y (горизонтальный хват) / −Z (хват у груди) **по величине горизонтальных проекций осей** `projY = hypot(R[1],R[4])`, `projZ = hypot(R[2],R[5])` (B5: `chooseFlatAxisByProjection(projY, projZ, prev, nowMs, axisSwitchedAtMs, magnetOk)` — **временной гистерезис**: смена оси требует ratio ≥ `PROJECTION_HYSTERESIS = 1.15` ([`:78`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:78)) И удержания оси ≥ `MIN_AXIS_HOLD_MS = 600 мс` ([`:105`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:105)); ratio ≥ `STRONG_AXIS_RATIO = 1.3` ([`:97`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:97)) — немедленная смена (реальная смена хвата); смена «против текущей оси» без причины запрещена — полевой лог 22.12: 44 переключения за сессию с ±90° скачками → «восток/запад вместо курсового направления». C1: при деградации магнитометра порог `PROJECTION_HYSTERESIS_MAGNET_DEGRADED = 1.15` ([`:89`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:89)) (совпадает с обычным — Fix 1.1 смягчил общий порог до того же значения); достоверность азимута при этом обеспечивает `magneticUnreliable` в движке. `AxisHold.azimuthTrusted` — ложь при проекции выбранной оси < `MIN_AXIS_PROJECTION = 0.3` ([`:111`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:111)) (atan2 считает шум). Legacy-выбор по `|R[8]|` (`FLAT_LOW/HIGH`) — `@Deprecated`, только диагностика. Ручной override: `AxisHold.gripOverride` + `cmd("grip","auto"/"flat"/"chest")` + UI-переключатель АВТО/ПЛОСКИЙ/У ГРУДИ и бейдж «ПЕРЕХОД ХВАТА» при смене оси (B4; `s.compass` в onState: режим/ось/\|R8\|/transition). **ВНИМАНИЕ: UI-переключатель хвата скрыт в [`bridge.js:666-684`](app/src/main/assets/bridge.js:666) — см. блок про хват в §1.** Перед EMA — **circular median-of-3 по сырому азимуту** (B3, Fix 1.2): медиана считается по круговым дельтам `circularDelta(base, it)` от первого элемента буфера, а не линейной сортировкой (баг: `[358, 1, 2]` давал 2.0 вместо 1.0). Угловой EMA `τ = 300 мс` на МОНОТОННОМ времени (защита `nowMs < lastMs`), reset при разрыве `> 1500 мс`. **Скачок азимута (блок B6 — см. ниже):** приём без сглаживания по одиночному скачку БОЛЬШЕ не делается; `MAX_JUMP_DEG = 90°` помечен `@Deprecated` ([`:121-122`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:121)). Состояние — в `AxisHold` в сервисе. **Шкала `onAccuracyChanged` — 0..3** (UNRELIABLE/LOW/MEDIUM/HIGH): `SENSOR_ACCURACY_MIN = 2` ([`NavigatorEngine.kt:3594`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:3594)), доверяем MEDIUM и HIGH. **B5: `acc` НЕ является достаточной проверкой** — Xiaomi/LineageOS держит SENSOR_STATUS_HIGH постоянно при деградированном магнитометре (полевой лог 22.12): достоверность проверяется по ДАННЫМ — `MagneticHealth` (норма поля вне `0.60..1.40` от `GeomagneticField.fieldStrength` ИЛИ std окна > 5 мкТл → `magneticUnreliable`, участвует в `compassUntrusted`, блокирует ведомый скан и градиент) |
| **B6: подтверждение скачка двумя кадрами** | [`AzimuthEstimator.kt:121-157`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:121). Заменил одиночный `MAX_JUMP_DEG = 90°` (сейчас `@Deprecated`): одиночный выброс больше не «прокалывает» EMA. Скачок принимается только если **два кадра подряд** в окне `JUMP_CONFIRM_WINDOW_MS = 1000 мс` ([`:128`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:128)) разошлись с предыдущим на `> JUMP_CONFIRM_DEG = 75°` ([`:125`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:125)) и при этом сами сходятся между собой в пределах `JUMP_CONFIRM_TOLERANCE_DEG = 30°` ([`:131`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:131)) — то есть это реальный разворот, а не выброс. Проверка идёт по **СЫРОМУ** азимуту, до median-of-3 ([`:319`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:319)). |
| **B6: tilt-гейт (гистерезис)** | [`tiltGateHysteresis(tiltUntrusted, tiltDeg)`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:516). Наклон вычисляется по EMA гравитации `GRAVITY_EMA_TAU_MS = 500 мс` ([`:136`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:136), шаг на [`:584`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:584)); при `‖g‖ < GRAVITY_NORM_MIN = 1e-3` ([`:157`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:157)) наклон не определён → гейт НЕ срабатывает (NaN-safe). Вход в недоверие при наклоне `> TILT_UNTRUSTED_ENTER_DEG = 60°` ([`:139`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:139)), выход — только при `> TILT_UNTRUSTED_EXIT_DEG = 50°` ([`:142`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:142)): гистерезис 10° исключает дребезг на границе. |
| **B6: latch источника RV ↔ accel+mag** | [`updateSourceLatch`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:526) + [`SourceLatchDecision`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:576). Когда rotation-вектор недостоверен (залипание/наклон), курс берётся из accel+mag ([`:615`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:615)). Переход на резерв — при расхождении двух источников `> RV_AM_DISAGREE_DEG = 30°` устойчиво `RV_AM_DISAGREE_MS = 2000 мс` ([`:145`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:145), [`:148`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:148)); возврат — при схождении `< RV_AM_AGREE_DEG = 15°` устойчиво `RV_AM_AGREE_MS = 3000 мс` ([`:151`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:151), [`:154`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:154)). Асимметрия порогов и времён (2 с на вход / 3 с на выход) — намеренная гистерезисная петля против дребезга. Таймер `NO_TIMER = -1L` ([`:573`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:573)) — сброс состояния. |
| Магнитный health (B5/Т2 + T114) | `MagneticHealth` (чистый объект, окно 10 замеров): слушатель `TYPE_MAGNETIC_FIELD` в сервисе (SENSOR_DELAY_UI, engineHandler), норма \|B\| = hypot(x,y,z); ожидаемая норма кэшируется вместе со склонением (`fieldStrength`, пересчёт при смене позиции / 60 с). **Ед. изм.: `GeomagneticField.getFieldStrength()` возвращает нТл (~49500), в `NavigatorService.compassDeclination()` делится на 1000.0 для перевода в мкТл (~49.5) — TYPE_MAGNETIC_FIELD отдаёт мкТл.** До первого ненулевого ожидания вердикт «достоверно» (мягкая деградация). T114: допуск `MIN_EXPECTED_FIELD_RATIO=0.60`, `MAX_EXPECTED_FIELD_RATIO=1.40` — static bias附近 платы пеленгатора не должен ложно отключать курс, saturation/failure всё ещё ловится. Бейдж «МАГНИТОМЕТР НЕДОСТОВЕРЕН» + advice с запретом скана/градиента |
| Залипание fusion (B5/Т3) | `RotationFreezeDetector` (чистый объект): rotation-вектор неподвижен > 8 с (tolerance 1e-4), а акселерометр за то же окно шевелится → `matrixFrozen` (телефон в руках, fusion отдаёт кэш; оба неподвижны — телефон лежит — НЕ залипание). Слушатели `TYPE_MAGNETIC_FIELD` и `TYPE_ACCELEROMETER` в сервисе. Recovery r1 (перерегистрация 9-axis листенера) → r2 (cancel + повторная регистрация через 3 с), rate-limit `FROZEN_RECOVERY_COOLDOWN_MS = 30 с`; отложенный r2 хранится в `frozenRecoveryJob`, отменяется перед новым recovery и до `unregisterListener` в `onDestroy()`. **БЕЗ авто-фолбэка на GAME_ROTATION_VECTOR** (C2: game-вектор не привязан к северу — врал бы постоянно; game-режим только вручную). Бейдж «КУРС ЗАЛИП (сенсор отдаёт кэш) — помахайте телефоном» |
| Склонение | `GeomagneticField.declination` + кэш последнего значения **в NavigatorService** (engine-thread; пересчёт при смене позиции или раз в 60 с); `fieldStrength` кэшируется там же для `MagneticHealth` (нТл → мкТл: `/ 1000.0`). Склонение применяется ко ВСЕМ осям одинаково без коэффициентов (корректно для любой горизонтальной проекции) |

Робастность скана (всё проверено тестами): дедуп `packetId` в окне `dedupWindowMs`
(не «всегда» — плановый пинг раз в 12 с несёт тот же `id`), насыщение-прокол,
outlier-гейт пассивного окна **по предсказанию текущей модели** `a + depth·cos(θ − φ)`
(медиана своего бина мертва, глобальная медиана вредит — отбрасывала бы информативные бока),
`carryover` бинов после abort.

## 7. Потоки и threading

> [!IMPORTANT]
> **Таблица часов (сквозной инвариант; смешение — источник багов компаса).**
>
> | Поле/вызов | Часы | Имя параметра |
> |---|---|---|
> | `AxisHold.lastMs`, `AxisHold.axisSwitchedAtMs`, gap-watchdog, рейт-лимит компас-листенера (B5/C3), `RotationFreezeDetector` (`*ChangeMs`, `frozen()`), `onRotationMatrix`/`smoothAzimuth` `nowMs` | монотонные (`event.timestamp/1e6`, elapsedRealtime) | `*ElapsedMs`/`nowMs` |
> | `engine.setHeading`, `headingLastChangeMs`, `headingLastRxMs`, watchdog `HEADING_*` | wall (`System.currentTimeMillis()`) | `wallClockMs` |
> | `engine.scanOnHeading`, кольцо Scan360, `rxLatencyOffsetMs` | wall (корреляция с приёмом пакетов) | `tsMs`/`wallClockMs` |
> | SessionLog, `rawSAtMs`, `lastPositionRxMs`, mount-watchdog | wall (не менять) | — |

- **Engine-thread (корень фикса компаса):**
  `NavigatorService.scope = CoroutineScope(SupervisorJob() + HandlerThread("nav-engine").asCoroutineDispatcher())`.
  `NavigatorEngine` НЕ потокобезопасен: все мутации и чтения его состояния — на ОДНОМ потоке
  (движок, сенсоры, тикер, BLE-парсинг). Чтение `StateFlow`/`SharedFlow` из других потоков разрешено.
  Отдельный файловый инвариант: `FileWriter`/`logBytes` session logger не belongs к engine-thread
  и не belongs к IO-pool; все open/write/rotate/close операций проходят через
  `Dispatchers.IO.limitedParallelism(1)` (`logDispatcher`). В `onDestroy()` flush/close
  выполняется `runBlocking(logDispatcher) { withContext(NonCancellable) { ... } }` до `scope.cancel()`.
  `onDestroy()` дополнительно отменяет `frozenRecoveryJob` до `unregisterListener`, чтобы
  отложенная re-registration compass listener не пришла в мёртвый Handler. После unregister:
  `scope.cancel()` → `engineThread.quitSafely()`.
  Публичные команды из Activity (main), трогающие engine/link (`selectNode`, `pingNow`,
  `startScan360`/`stopScan360`, `pingAllNodes`, `setCalibration`, `calibratePoint`,
  `begin/cancelOneTapCalibration`, `setGripOverride`, `toggleBlindMode`), обёрнуты в
  `scope.launch { … }`; результат калибровок — fire-and-forget через `toast()` (post на main-looper).
- **Ticker 1 Гц** (на nav-engine): `engine.tick()` → `tickScan()` + `recomputeSpatial()` + `recompute()`;
  затем watchdog опроса позиции (`POSITION_WATCHDOG_MS = 45 с` → перезапуск пинг-петли);
  затем `updateSonifier()` + `pushUiState()`.
- **Flow-обвязка** (`wireFlows()`): `link.samples → engine.onSample` + **коалесцированный**
  `pushUiState` (пакет выбранного маяка — сразу, остальные ≤1 раз в `UI_PUSH_MIN_INTERVAL_MS = 500 мс`;
  в сети ~80 узлов — полный onState на каждый пакет-grузил main/JS);
  `link.onlineNodes → pushUiState(nodes)`; `link.allNodes → pushUiState(nodesTotal)`;
  `link.ownNode → ownNodeName/ble.synced`; `link.status → connection + BleConn + перезапуск
  пинг-петли при reconнекте` (G7). BLE GATT-колбэки SDK (binder-потоки) только эмитают в flow
  (`_samples.tryEmit` — thread-safe).
- **Компас в сервисе:** сенсор `ROTATION_VECTOR` (`SENSOR_DELAY_UI`) регистрируется с
  `engineHandler` — события приходят на nav-engine, курс живёт пока жив сервис (экран выключен /
  Activity на паузе — `engine.headingDeg` продолжает обновляться, scan-бины копятся,
  сонификация слышна). `startCompass()` выставляет `rotationFusionIsGame` ЕДИНСТВЕННЫМ источником
  истины — по реальному `Sensor.type` зарегистрированного сенсора. Legacy-API
  `setRotationFusionIsGame()` / `fusionIsGameHint` в сервисе и `fusionSensorIsGame` в
  `MainActivity` УДАЛЕНЫ как избыточные (могли теоретически перезатереть корректное значение):
  сервис с C2 стартует в `onCreate()` и определяет тип сам до любого bind.
  B5: дополнительно зарегистрированы `TYPE_MAGNETIC_FIELD` (кормит
  `MagneticHealth`) и `TYPE_ACCELEROMETER` (кормит `RotationFreezeDetector`) — оба тоже на
  `engineHandler`; снятие всех трёх — в `onDestroy()`. Кадр: матрица → склонение (`GeomagneticField` по `engine.own`, кэш с
  пересчётом при смене позиции или раз в 60 с; там же кэш `fieldStrength / 1000.0` нТл→мкТл) → рейт-лимит
  `HEADING_MIN_INTERVAL_MS = 66 мс` (B5/C3: на МОНОТОННЫХ часах `event.timestamp/1e6`) →
  `RotationFreezeDetector.updateRotation` (залипание → recovery r1/r2, rate-limit 30 с) →
  `AzimuthEstimator.trueAzimuthHeld` (монотонное `nowMs`, `magnetOk = !magneticHealth.isUnreliable`) →
  `setHeading` (wall-clock, `magneticUnreliable`/`matrixFrozen`) →
  `engine.setHeading` + `scanOnHeading` + `_heading.tryEmit` → WebView `LN.setNativeHeading`.
  Диагностика (BuildConfig.DEBUG): `compass:` каждые 2 с (az, absR8, **projY/projZ**, flat,
  **magNorm, magBad, frozen, azTrusted, axisAge** — B5/Т5),
  `compass-gap` при зазоре событий >500 мс, `heading:` в движке. `SharedFlow(extraBufferCapacity = 8)`.
- **Watchdog курса (rx vs change):** `headingSilent` — от последнего ПРИЁМА (`headingLastRxMs`,
  >3 с); `headingStale` — от последнего ИЗМЕНЕНИЯ (>8 с) и подавлен silent. Раньше оба считались
  от изменения — ложный «КОМПАС МОЛЧИТ» при честном стоянии на месте.
- **GPS**: `GPS_PROVIDER` 1 с / 0 м и `NETWORK_PROVIDER` 2 с / 10 м, колбэки на
  `engineHandler.looper` (движок на nav-engine); мгновенный `getLastKnownLocation` из кэша;
  retry-цикл с экспоненциальной задержкой (`GPS_RETRY_MS = 5 с` → `10 с` → `20 с` → `30 с`
  cap), пока разрешение не выдано или провайдер недоступен; задержка сбрасывается при
  новом вызове `startGps()` / `stopGps()`.
- **BLE**: `autoConnectBonded()` — забондированные станции: сначала кэш рекламных пакетов
  (`CACHE_TTL_MS = 60 с`), иначе скан-окно `BONDED_SCAN_WINDOW_MS = 12 с`; паузы 10/15 с;
  после ручного `disconnect()` автоподключение останавливается. `connect/disconnect`
  через `runIo {}`; в `onDestroy()` — `NonCancellable` на `Dispatchers.IO`.
- **Диагностика конкуренции сборок** (com.example.loranav vs .debug): две установленные
  сборки конкурируют за единственный BLE-линк узла — проигравшая видит «система:
  подключено», но её сканы пусты (узел не advertising). Видимость без смены поведения:
  3 пустых скан-окна подряд при непустом bonded-списке → `pushUiState(connection =
  "спаренный узел не вещает — …другая сборка…")` + `Log.w` (порог
  `SILENT_NODE_WARN_WINDOWS = 3`, счётчик сбрасывается при успехе/смене bonded-состава);
  `LinkManager.onConnectionState` и `Bridge.cmd` логируют статус/команды под
  `BuildConfig.DEBUG` (уровень W — MIUI режет D/V); `Bridge.cmd` при `service == null`
  показывает toast «Сервис не подключён» вместо тихого no-op; `bridge.js updateBle`
  при `ble.connected == false` показывает `s.connection` в `#bleInfo` под кнопкой.
- **FGS**: тип строго по выданным разрешениям (`connectedDevice | location`),
  `startForeground()` **из `onStartCommand`** (Android 14+), extras `EXTRA_FGS_BT` /
  `EXTRA_FGS_LOCATION` от MainActivity, `START_STICKY`. Старт сервиса — только из колбэка
  `permissionLauncher` (иначе `ForegroundServiceDidNotStartInTimeException`).
- **MainActivity** (без сенсоров): `uiState.collectLatest` + `heading.collect` внутри
  `repeatOnLifecycle(STARTED)`; все `evaluateJavascript` — через `runOnUiThread`;
  maps-команды `downloadRegion`/`regionList`/`regionCancel`/`regionDelete`, автоскачивание
  вокруг себя и P3 OSM retry запускаются через `lifecycleScope.launch`, а WorkManager
  queries и `TileStore.dirSizeBytes/listRegions/hasTopo` выполняются в
  `withContext(Dispatchers.IO)` (`getWorkInfosByTagFlow(...).first()`, не blocking `.get()`).
  `selectById()` сохраняет порядок `!hex → decimal → exact node name → raw hex fallback`,
  чтобы узлы с именами `CAFE`/`BEEF` не перехватывались hex-парсингом.
  Инъекция курса — `setNativeHeading($deg)` (Kotlin `Double.toString`, локаль-безопасно —
  `"%.1f".format` на ru-локали давал `287,3` и квантовал курс); диагностика main-thread
  кадров (`frames: skips`, BuildConfig.DEBUG); `window.LN_DEBUG` инжектится в onPageFinished
  (JS: `raf-gap` >200 мс, `visibility`).
- **JS-контракт курса (bridge.js):** единый писатель — 15-Гц `LN.setNativeHeading`
  (`lastHeadingRxMs = performance.now()`); 1-Гц путь `onState.heading` — только fallback
  (>1.5 с тишины, bootstrap); бейдж `#cmpbadge`: высший приоритет «КОМПАС: НЕТ ДАННЫХ»
  при тишине rx >1.5 с. `buildRegionCache` (офлайн-DEM) чанкуется полосами ≤64 строк
  с `await setTimeout(0)` — renderer-thread не блокируется (раньше до ~1.6M px синхронно —
  весь JS вставал, компас замирал).

## 8. Реализовано vs спроектировано

**Реализовано (есть в коде):** всё из [project_map.md](file:///Users/user/lora-navigator/project_map.md),
включая ведомый скан MOVE→ALIGN→HOLD (P3/P6), единый писатель стрелки с гистерезисом
источника (T5), позиционную целостность пассивного окна (T3), слепой арбитраж с σ-гейтом
лучей (T4), immediateness RUNNING-стрелки, проекционный выбор оси хвата и угловой EMA
азимута на монотонном времени, кэш склонения (в сервисе), `onAccuracyChanged`,
watchdog курса rx-vs-change (`headingSilent`/`headingLastRxMs`), engine-thread сервиса
(сенсоры + движок + BLE на одном потоке), single-thread IO dispatcher для session JSONL,
lifecycle-safe frozen-compass recovery, async WorkManager/disk I/O в `MainActivity`,
единый писатель курса в JS с fallback и чанкованный офлайн-DEM, коалесцированный pushUiState,
пространственный оценщик из журнала ходьбы (`SpatialLog` + `SpatialLocator`, T8),
полный набор диагностики GO_TO (G0–G9), а также **Этап 3 целиком**:
SpatialLog v2 с децимацией по сектору курса и prune при вставке (T3.1),
SpatialLocator v2 — двухпроходная сетка, подгонка `n` из данных, теневой член,
эллипс облака с guard'ом неинформативности и советом вдоль большой оси (T3.2),
однотап-калибровка с источником `calibrationSource` и гейтом Δ-теста по `FIELD_FIT` (T3.3.1),
детектор расхождения независимых источников пеленга (T3.3.2), сонификация с wake-lock (T3.3.3)
и watchdog крепления (T3.3.4), а также **Commits 0–4** (тень тела / арбитраж / SpatialLocator):
детектор оси тела по amp2/depth в `Scan360` с blocking `shadowSuspect` во всех писателях стрелки,
якорь и старение ручного скана (`manualResultStale`), гейты SpatialLocator от fit-параметров
(`dBestM`, `sigmaPhys`), адаптивный `searchRadiusM` от `estM`, а также **полевые фиксы 25.12**
(Новочеркасск, ул. Кастановой): отбраковка burst-pair corrupt RSSI (`|Δrssi − Δsnr| > 6 дБ`
в окне 1500 мс → `reject: "burst_rssi_snr"`) и omega-glitch (`|ω| > 500 °/с` →
`reject: "omega_glitch"`) с записью причины в `SessionLog.Entry.reject`; гигиена
Scan360 DONE (откат стрелки при LOW gate к pre-scan значению + сводка бинов в
SessionLog через `consumeScanDoneSummary()`); подавление `spatialBrg` при расхождении с
достоверным градиентом > 90°; `B_MAX_DB = 6` и физпроверка пика `d_strong < d_weak` в
SpatialLocator (иначе `informative = false` + «НЕДОСТАТОЧНО ДАННЫХ — идите прямой ногой
20–30 м» в `blindNote`, `navRegion = null`).

Дополнительно к «Реализовано»:
- **HotColdTracker** — hybrid displacement-first tracker (distance mode primary, time mode fallback);
- **`scanJustFinished`** — мгновенный снап стрелки после Scan360 DONE (пропуск гистерезиса);
- **GPS exponential backoff** — 5 → 10 → 20 → 30 с cap, сброс при `startGps()`/`stopGps()`.

**Уже закрыто — не переделывать:** ~~единый хват во ВСЕХ подсказках~~ — **УТОЧНЕНО 27.12.2026:
хват НЕ единый, код сам себе противоречит** (см. `[!WARNING]` в §1: chest-подсказки в
[`NavigatorEngine.kt:765`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:765)
против horizontal-подсказки в [`bridge.js:678`](app/src/main/assets/bridge.js:678)); шаг
одометрии от последней
**принятой** точки с учётом точности GNSS (T1.2); динамический порог дрейфа пассивного окна
`max(20, acc·1.5)` (T1.3); компенсация задержки rx + ω-гейт пассивного сбора (T1.4); чистота ядра
и состояние компаса в сервисе (T1.5); JSONL-логгер сессии с экспортом (T1.6); UI-бейдж компаса (T1.7);
адаптивный пинг 8 с с бюджетом и откатом (T2.1); нормированные веса `(σ_r/σ_i)²` во всех фитах (T2.2);
робастный RayFix IRLS (T2.3); теневой член градиента (T2.4).

**Офлайн-карты (реализовано, см. §8.1):** цепочка провайдеров DEM
`maps/MapterhornDemProvider` (основной) → `maps/OpenTopoDataDemProvider` (fallback, только
при `ok==0`), слой `maps/DemProvider` (`fetchTiles`/`sampleGrid`, `DemResult`),
`maps/DemRaster` (Terrarium-кодек + квадрантная нарезка 512→256 + формула сетки U1),
`maps/ElevEncoder` (`dem_grid` v2, LE, magic `LNDM`, 68-байтный заголовок),
`maps/DemBreaker` (circuit-breaker c TTL + дневной бюджет), `maps/TileStore` (хранилище
регионов + `Region.makeKey`/`normalizeKey`), `maps/MapDownloader` (единый загрузчик:
DEM + OSM/Overpass + опциональный OpenTopoMap + P3-ретрай OSM), `maps/TileFileServer`
(локальный HTTP 127.0.0.1), `maps/ElevModel` (декод, bilinear, profile, buildContours),
`maps/MapsFeature` (флаг `maps_enabled`), `maps/MapsDebugLog` (файловый sink).
ЛЕГАСИ-prefetch участков 3×3 км в IndexedDB (блок 06) УДАЛЁН — единственный загрузчик
региона нативный; `TERRARIUM_MIRRORS = emptyList()` (AWS-ветка не активна).

**Спроектировано, кода нет:** PmTilesReader (векторные PMTiles), Advisor-FSM + Narrator,
ParticleFilter, BleChooser / DeviceConfigSync, LOS/«маяк за горой» (TerrainLos).

### 8.1 Офлайн-карты: единый пайплайн (ревизия 3.1 + D1/Фаза 6)

```mermaid
flowchart LR
  UI["блок 05 · WebView"] -->|"downloadRegion lat,lon,sizeKm"| MD["MapDownloader (CoroutineWorker)"]
  MD -->|"DEM z10..13: родитель 512² → квадрант 256²"| MH["Mapterhorn (tiles.mapterhorn.com, maxzoom 12)"]
  MH -->|"ok==0 → fallback"| OT["OpenTopoData (srtm30m,aster30m, ≤1000/день)"]
  MD -->|"POST Overpass, ротация 4 зеркал; P3-ретрай 1×/процесс"| OV["overpass mirrors"]
  OV -->|"osm.json"| OIB["OsmIndexBuilder (post-step, только при osmOk)"]
  OIB -->|"osm_index.json (бакеты 250 м)"| TS
  MD -->|"опц. растр z12..13, ≤1 req/s"| OP["OpenTopoMap"]
  MD -->|"staging → commitStaging"| TS["TileStore filesDir/maps/<key>"]
  TS --> TFS["TileFileServer 127.0.0.1:<порт>"]
  TFS -->|"/dem/, /dem_grid/, /osm/, /osm_index/, /topo/"| UI
  UI -->|"loadOfflineArea: region → dem_grid.bin v2 + osm.json + osm_index.json"| A["build() → A.Z / A.cols / A.osmIndex"]
  A -->|"A.osmIndex"| VO["drawVectorOsm() — векторный оверлей в drawMap()"]
```

| Элемент | Контракт |
|---|---|
| Ключ региона | `TileStore.Region.makeKey` — `String.format(Locale.ROOT, "%.3f_%.3f_%d")`; `normalizeKey` допускает старые «запятные» ключи (ru-локаль) и мигрирует каталог при commit |
| Цепочка DEM | `MapterhornDemProvider` (основной) → `OpenTopoDataDemProvider` (fallback **только при `ok==0`**); `Open-Meteo` исключён (`enabled=false`). Частичный Mapterhorn (`ok>0, <100%`) коммитится как есть с NaN-дырами, дневную квоту OpenTopoData не тратит |
| Зумы DEM | `DEFAULT_DEM_ZOOMS = 10..13` (ревизия 3.1): Mapterhorn z12@512px = standard z13@256px через **квадрантную нарезку** (`DemRaster.sliceToTerrariumPng`, без ресемплинга); **z14 НЕ запрашивается** — Mapterhorn отдаёт 404 выше z12 (`MAPTERHORN_MAX_ZOOM=12`, `NATIVE_DEM_ZOOM=13`) |
| Предохранитель | `MAX_TILES = 250`; 9×9 км z10..13 = **30** тайлов, 15×15 = **56** (при широте 47.5) |
| `dem_grid` v2 | `ElevEncoder.encodeGridV2`: magic `LNDM`, **68-байтный** LE-заголовок (version=2, rows, cols, latNorth, lonWest, dLat, dLon, rowOrder, source[16]), heights Float32 с offset 68, `row0=СЕВЕР` (`rowOrder=1`); v1-ридер (без magic) → `rowOrder=ЮГ`, геометрия из индекса. JS `bridge.js` читает **каждое** поле `DataView(…, true)` |
| Сетка U1 | все расстояния в **метрах** (`sizeKm*1000`); `latNorth=lat0+(sizeKm*1000/2)/110540`, `lonWest=lon0−(sizeKm*1000/2)/(111320·cos(toRadians(lat0)))`; `cos` **только в радианах**. Запрещено `sizeKm/2/(км-per-grad)` без ×1000 (1000×-баг) |
| Circuit-breaker (U3) | `DemBreaker` c TTL: 429 → `max(Retry-After, 1ч)`, 403 → 24ч; по истечении TTL источник снова пробуется (транзиентный 403 не уводит навсегда в fallback). `DemDailyBudget` для OpenTopoData переживает перезапуск (SharedPreferences) |
| OpenTopoData | `POST /v1/srtm30m,aster30m` (multi-dataset), ≤100 точек/батч, пауза ≥1100 мс, дневной бюджет 1000; проверка бюджета **до первого запроса**; частичные точки коммитятся при покрытии ≥25% (`MIN_GRID_COVERAGE`), `source="opentopodata"` |
| OSM/Overpass | `overpassQueryPure` — единственная строка запроса; скобочные селекторы; bbox-полуоси в метрах (1000×-фикс). `OSM_MIRRORS = [api.de, kumi, private.coffee, maps.mail.ru]` (mail.ru добавлен в Фазе 7: kumi+private.coffee вернули 504 24.12, mail.ru — 200), ротация при 429/504/timeout. Все зеркала легли → регион без `osm.json`, **честный бейдж**, регион не блокируется |
| Векторный оверлей (Фаза 7) | `docs/UNDERLAY_SPEC.md` — единственный источник правды. `OsmIndexBuilder` (чистый JVM, `OsmIndexBuilderTest`): osm.json → бакеты 250 м (grid 12/36), стилевые классы (highway/water/wood/scrub/bare_rock/landuse/leisure/building/place), координаты в ЛОКАЛЬНЫХ МЕТРАХ от центра региона (пересчёт lat/lon — в билдере, не в WebView). Строится post-step в `MapDownloader` **только при `osmOk=true`**; падение билдера → регион коммитится без индекса. `TileStore.Region.hasOsmIndex` (`optBoolean(…, false)` — backward compat). Маршрут `GET /osm_index/<key>.json`. JS: `bridge.js fetchOsmIndex()` — ОДИН фетч+парсинг на загрузку региона (не в rAF) → `A.osmIndex`. `drawVectorOsm()` в `drawMap()` после `drawTerrain()`, до crisp-оверлеев: LOD (<0.8 motorway/primary+place; 0.8–1.6 +secondary+buildings; >1.6 полный), толщины линий **в метрах** (`px = wм × sc`), фильтр way <2 px (хорда ИЛИ экранный периметр — хорда не годится для замкнутых колец: все здания отбрасывались), топо alpha 0.55. Названия улиц подписываются **вдоль** геометрии (середина экранного пути + наклон ±90°), collision-отбор: приоритет класса → длина экранного пути desc, AABB с зазором 3 px — пересекающаяся подпись не выводится. Адреса домов НЕ индексируются (карта перегружалась — решение пользователя 24.12). Нет индекса → растровый путь (fallback), бейдж «OSM: вектор» / «OSM: растр (старый регион)» |
| P3-ретрай OSM (D1) | `MainActivity.onResume()` → `schedulePoliteOsmRetryIfNeeded()`: для ready-региона с DEM и без OSM/топо — **один** вежливый повтор (`EXTRA_OSM_RETRY`) за процесс, backoff `MIN_OSM_RETRY_BACKOFF_MS=60_000`, через штатный enqueue (`cancelAllWorkByTag(TAG_PUBLIC)`+`REPLACE`); worker копирует готовый каталог в staging и вызывает только `fetchOsm` (DEM не перекачивает) |
| P3-фикс индекса (24.12, полевой провал «OSM не загружается») | **Два дефекта, оба исправлены:** (1) P3-ветка `downloadOnce` качала `osm.json`, но НЕ строила `osm_index.json` (шаг есть только в основном пути) → `commitStaging` писал `hasOsmIndex=false`, WebView получал 404 на `/osm_index/` → улицы/дома не рисовались при фактически скачанных 9.8 МБ osm.json. Теперь P3-ветка строит индекс сразу после успешного `fetchOsm` (тот же `OsmIndexBuilder`). (2) гейты P3 расходились: `MainActivity` фильтровал кандидатов по `shouldRetryMissingOsm` (расширен параметром `hasOsmIndex=true` default: кандидат = нет OSM **или** нет индекса), а внутри Worker стоял старый `committed.hasOsm → пропуск` — регион с osm.json без индекса отбрасывался («P3 OSM retry пропущен»). Теперь оба гейта зеркальны: `needsOsmWork = !hasOsm \|\| !hasOsmIndex` |
| Ошибки сети (T0.3) | в прогресс уходят `ok`, `ok404`, `fail`, `error`; `publishError` сохраняет снимок `done/total/pct`. Ноль успешных DEM-тайлов → `Result.failure()` + сообщение в `#mprog` (никакого «РЕГИОН ГОТОВ ✓» при провале) |
| Ключ ошибки (R5b/c, D5 24.12) | `lastKey` в каждом снимке прогресса (`publish`/`publishError`); необработанный `Throwable` в `doWork` → `Result.failure(workDataOf("error", "key"))` с причиной (вместо безликого «задача упала»); `MainActivity` прокидывает `key` в payload `LN.onDownloadProgress`; UI печатает «ОШИБКА ЗАГРУЗКИ: регион <key>: …» и **не перекрывает** статус готового региона ошибкой ДРУГОЙ задачи (`p.key !== lastShownKey` → только logcat) |
| FGS (T0.3) | `setForegroundSafe` ловит `ForegroundServiceStartNotAllowed*` (Android 15) и деградирует в обычный worker; тип навигационного FGS `connectedDevice\|location` НЕ меняется |
| Прогресс (T1.4) | `WorkManager.getWorkInfosByTagFlow(MapDownloader.TAG_PUBLIC)` — работает для ЛЮБОГО региона; `activeDownloads()` парсит lat/lon/size из ключа через `Region.normalizeKey` |
| Инициализация (T1.1) | `MapDownloader.init()` — в `NavApp.onCreate()`, не в `MainActivity` |
| Cleartext (T1.5) | `res/xml/network_security_config.xml`: `base-config cleartextTrafficPermitted=false`, исключение только для `127.0.0.1` / `localhost` / `::1`; плюс `WebSettings.MIXED_CONTENT_ALWAYS_ALLOW` как страховка |
| Маршруты сервера | `GET /dem/<key>/<z>/<x>/<y>.png`, `GET /dem_grid/<key>.bin`, `GET /osm/<key>.json` (application/json), `GET /osm_index/<key>.json` (Фаза 7, application/json), `GET /topo/<key>/<z>/<x>/<y>.png`; CORS `*`, 404 без онлайн-fallback, path-traversal через `canonicalFile` |
| JS local-first (T2.2) | `loadOfflineArea(lat,lon)` → `nearestRegion` (bbox+1км, правило D1) → `dem_grid.bin` (v2-заголовок: latNorth/lonWest/dLat/dLon/rowOrder ИЗ ЗАГОЛОВКА, не из bbox) + `osm.json` + `osm_index.json` (Фаза 7, опционально: 404/битый → null → растровый fallback); нет `osm.json` → рельеф без подложки (не `null`). Статус «ОФЛАЙН-РЕГИОН <key>» |
| Рендер (T2.3) | офлайн-DEM попадает в `A.Z`/`A.cols` штатного `build()`, поэтому цель/трек/эллипс области/линия «ИДИТЕ» рисуются всегда |
| Блок 06 (T2.4) | Удалён (`#rg`/`#pre`/`#saved` и обработчик предзагрузки); селектор 3/9/15 км переехал в блок 05 (`#msize`) |
| UI блока 05 (T1.6/T0.2) | «⬇ Вокруг меня» (`LN._ownPos` из `NavState.ownPosFix`), селектор `#msize`, «Отмена» (`regionCancel`), «Диагностика» (`#mdiagout`: код/ошибка по эндпоинтам `DIAG_TARGETS`, timeout 10 с) |
| Якорь участка (R2, D1/D2 24.12) | центр участка 3D-карты — **только своя позиция** (`LN._ownPos`): `ensureAreaFromTarget()` больше НЕ берёт цель первым источником (ложная цель last-known утягивала участок на старый район); `setOwn()` перестраивает участок при уходе >1200 м от центра `A` **даже при выбранной цели** (гейт `if(!tgt)` снят); `maybeReloadForRegion()` — фолбэк центра на цель УДАЛЁН; `tryAutoLoad()` на холодном старте вызывает `forceReloadArea(центр региона)` вместо `setTarget` — карта на готовом регионе, но БЕЗ цели (фантомная красная линия исключена); при отсутствии ownPos — статус R5d «НЕТ GNSS-ФИКСА…» без автоскачивания (R6) |
| Трек — МИРОВОЙ формат (trail-fix, 24.12) | `trail` хранит **absolute** `{lat,lon,tsMs,brk?}`, НЕ локальные метры от центра `A`. Раньше точки писались через `toXY()` (локально): при перестройке участка (`build()`, смена `A`) старый трек «телепортировался» на вектор смены центра, уезжал за ±R, а `G()` клампыровал его к краю → **фантомный диагональный луч к углу**. Теперь: единый писатель `trailPush(la,lon)` (вызывается только при `A!=null`) из `setOwn`/симуляторной ветки `frame()`/браузерного GPS-watch; отрисовка в `drawMap()` проектит каждую точку через `toXY()` ТЕКУЩЕГО `A` (трек переживает перестройку), точки вне ±R **обрывают сегмент** (`moveTo`, не кламп через `G()`); телепорт-гейт `TRAIL_GAP_M` → маркер `brk` (разрыв, точку НЕ выбрасывают); дедуп ≤8 м; лимиты `TRAIL_MAX_PTS=250` / `TRAIL_MAX_MS=30 мин`; `build()` трек НЕ чистит. JVM-модель для тестов — [TrailLog.kt](file:///Users/user/lora-navigator/app/src/main/java/com/example/loranav/core/TrailLog.kt) + [TrailGeometryTest.kt](file:///Users/user/lora-navigator/app/src/test/java/com/example/lora_navigator/TrailGeometryTest.kt) |
| **`TRAIL_GAP_M` — РАСХОЖДЕНИЕ runtime ↔ тест-модель** | **Три разных значения в трёх местах — это дефект кода, а не документация:**<br/>• [`lora-navigator.html:114`](app/src/main/assets/lora-navigator.html:114) — `var TRAIL_GAP_M=100;` — **то, что реально работает в рантайме**;<br/>• [`TrailLog.kt:24`](app/src/main/java/com/example/loranav/core/TrailLog.kt:24) — `gapM: Double = 300.0` — **то, что тестирует `TrailGeometryTest`**;<br/>• таблица «Закрыто 24.12» в §9 — утверждает, что гейт поднят на 100 м.<br/>**Следствие:** юнит-тесты проверяют модель с порогом 300 м, а в рантайме работает 100 м. Поведение «прыжок 150 м рвёт сегмент» в юнит-тестах НЕ покрыто — тесты прошли бы и при рантайме 300 м. Решение пользователя 27.12: источник истины — `TrailLog.kt`; значит, рантайм-HTML надо приводить к 300 м **либо** модель к 100 м — сейчас это не сделано и требует явного решения. `TRAIL_MAX_PTS=250` и `TRAIL_MAX_MS=30 мин` совпадают в обоих местах |
| Blind-пин подавлен (blind-suppress, 24.12) | при `blindMode=true` GPS-цель (пин + красная пунктирная линия + «N м») **НЕ рисуется**: движок в blind-режиме намеренно игнорирует GPS маяка, координата last-known без GNSS — фантом. Индикатор `LN._blindMode` пишет `bridge.js` из `nav.blindMode` (единый писатель); гейт в `drawMap()`: `tgt && … && !(window.LN&&LN._blindMode)`. `tgt` НЕ очищается — при выключении blind пин возвращается без перезагрузки участка. Движок (`NavigatorEngine`) НЕ менялся |
| Покрытие при скачивании (R5a, D5 24.12) | «⬇ Вокруг меня»: guard `nearestRegion(lat,lon)` — задача НЕ ставится, если bbox покрыт готовым регионом («ОБЛАСТЬ УЖЕ ПОКРЫТА ГОТОВЫМ РЕГИОНОМ»); «⬇ Скачать район» — явное действие, только предупреждение без блокировки |
| Бейдж OSM (D1-P2) | `#info`: при `!off && !d.noDem && !hasOsm && !A.topo` — «OSM-подложка отсутствует: Overpass недоступен — регион без улиц/зданий» (честная деградация вместо «поломки») |
| Гард GPS (D1-P1) | `onchange #mregion`: ручной выбор готового региона перестраивает участок вокруг его центра (`forceReloadArea`); если GPS вне выбранного региона — пометка «GPS вне региона», правило D1 (авто-подбор) не тронуто |
| WebConsole (D1-P4) | `MainActivity`: `WebChromeClient.onConsoleMessage` → logcat тег `LN.WebConsole` **строго под `BuildConfig.DEBUG`** (JS-ошибки видны без chromium-консоли) |
| Атрибуция DEM | точная строка по `source` из v2-заголовка: Mapterhorn → «© Mapterhorn (mapterhorn.com/attribution) · © OpenStreetMap contributors»; OpenTopoData → «© OpenTopoData (opentopodata.org) · …» |
| Топо-слой (T4.1) | OpenTopoMap z12..13, ≤1 req/s, `USER_AGENT`; `TOPO_MIRRORS=[a,b,c]` с ротацией; `tile.openstreetmap.org` НЕ качается (bulk/offline запрещён); все зеркала легли → «топо-слой недоступен», регион не блокируется; атрибуция «© OpenStreetMap contributors, SRTM \| © OpenTopoMap (CC-BY-SA)» |
| Горизонтали (T4.2) | `ElevModel.contours` → `buildContours(model, …)`: реальный `tilesDir` вместо `File(".")`, долгота через `/(111320·cos(lat))`, седло marching squares (`cnt == 4`) разрешается по центру квадрата |

## 9. Тех-долг / известные проблемы

Актуально на текущий код (закрытые пункты помечены и вынесены в §8 «Уже закрыто»):

- **Отложено (trail-fix, 24.12) — резидуальный статус загрузки (D3):** FAILED-статус
  терминальной WorkManager-задачи, завершившейся ДО старта процесса, проигрывается
  `observeMapsWork` при старте и выглядит как поломка готовой карты («ОШИБКА ЗАГРУЗКИ:
  задача упала»). Не критично для трека — отдельный заход: не показывать FAILED задачи
  с `endTime` раньше времени старта процесса; «задача упала» → «задача завершилась без
  причины» + всегда ключ региона (формат уже есть в R5b).
- ~~**Отложено (trail-fix, 24.12) — SpatialLocator / арбитраж стрелки:**~~
  **Закрыто (Commits 0–4):**
  1. **Тень тела** — детектор amp2/depth в `Scan360` (K1–K8 тесты, `shadowSuspect` в Result);
  2. **Арбитраж** — единые условия `!shadowSuspect + !scanManualResultStale + confidence > 0.3`
  в `computeBearing()` path 6 и `updateBlind()` path 2;
  3. **SpatialLocator** — параллаксный гейт от `dBest` (fit-параметр), `sigmaPhys` от
  `nFit`, `rssiEstM` исключён из гейтов; арбитры A/B в `SpatialLocatorV2Test`.
  Ревизия: `SHADOW_AMP2_MIN_DB = 2.5`, `SHADOW_RATIO_TOL = 0.8`, `PARALLAX_MIN_RATIO = 0.15`,
  `SCAN_STALE_MIN_M = 50`, `SCAN_STALE_PARALLAX_FACTOR = 0.15`, `SCAN_RESULT_MAX_AGE_MS = 600 с`.
- ~~`SpatialLocator.estimate()` — перебор сетки `O(k² · N)`…~~ **Закрыто (T3.2):** двухпроходная
  схема — грубая сетка 50 м / радиус 400 м → top-3 → уточнение 10 м / радиус 60 м вокруг каждой.
- ~~`SpatialLog` … фильтра по «давности» точки нет — журнал может смешать разные локации~~
  **Закрыто (T3.1):** prune при вставке — старше 30 мин или дальше 500 м от позиции новой записи,
  плюс децимация по клетке 10 м × сектору курса 45° (≤3 на ключ).
- `Scan360.noteWindowPosition()` вызывается только из тестов/легаси-пути: боевой путь
  **не** тянет якорь окна за пользователем, а сбрасывает окно при уходе > порога
  `max(PASSIVE_DRIFT_M, acc·1.5)` (T1.3) — это осознанное решение (систематический сдвиг φ),
  но при обходе парка пассивная модель гаснет чаще, чем хотелось бы.
- `Scan360.fitStable()`, `buildPrompt()`, `topupTarget()`, `isReadyAround()` мертвы в боевом
  (paced) пути — живут ради `paced = false` в тестах, помечены `@VisibleForTesting` (T1.5).
- ~~`NavState.rssiHistory`/`trend2`: `state()` пересчитывает тренд заново при каждом вызове~~
  **Закрыто (T1.5):** `rssiHistory` пополняется только в `onSample()`; `state()` — чистая функция
  (покрыто тестом «двойной `state()` не меняет trend»).
- ~~`NavState.scanProgressDeg` — мёртвое поле~~ **Закрыто (T1.5):** поле удалено.
- ~~`NavigatorEngine.offNodePackets` — счётчик общий на все экземпляры~~ **Закрыто (T1.5):**
  перенесён в поле экземпляра (покрыто тестом «два экземпляра не делят счётчик»).
- ~~`MainActivity` держит `rotationAccuracy` и `axisHold`~~ **Закрыто (T1.5):** состояние
  компаса переехало в `NavigatorService` (`onRotationMatrix`, сброс в `onDestroy()` и при
  разрыве потока сенсора > 1500 мс).
- ~~Нет watchdog «курс не меняется» на уровне UI~~ **Закрыто (T1.7):** отдельный бейдж
  `#cmpbadge` в bridge.js по `compassUntrusted` / `headingStale` / `headingSilent` /
  `headingAccuracyUnreliable`.
- `LinkManager.upsertFromSample()` создаёт запись узла без имени; если `Snapshot` не пришёл,
  в списке маяков висит узел с `hexId` до первого `NODEINFO`.
- `pingAllNodes()` опрашивает только онлайн-узлы с паузой 5 с — при 80 узлах это ~7 минут
  и ~8% duty cycle; UI-обратной связи о прогрессе нет.
- Магнитная помеха платы пеленгатора (T114) у корпуса телефона — код не лечит: нужен
  разнос телефон/плата 20–30 см; на vayu в логах стабильно `acc=3` (LOW) — обязательна
  калибровка «восьмёрка».

Уже закрыто (было в прошлом тех-долге, теперь исправлено — не повторять):

| Было | Стало |
|---|---|
| `AzimuthEstimator`: жёсткий `if` по `|R[8]|`, скачки ~90° | v1: `trueAzimuthHeld()` + гистерезис `0.65…0.75`; v2 (компас-фикс): проекционный выбор оси `chooseFlatAxisByProjection` + `gripOverride`; **v3 (B5, лог 22.12): временной гистерезис, `azimuthTrusted`, порог 1.15 при !magnetOk (C1)**. ⚠️ **УТОЧНЕНО 27.12.2026:** пороги в коде — `PROJECTION_HYSTERESIS = 1.15`, `STRONG_AXIS_RATIO = 1.3`, `MIN_AXIS_HOLD_MS = 600 мс` (не ×1.5 / ×1.7 / 2.5 с, как было записано здесь); актуальные значения — в §6 |
| Склонение обнуляется при пропадании GPS (прыжок ~11°) | кэш склонения (v1: MainActivity → v2: NavigatorService, пересчёт при смене позиции / 60 с); v3: там же кэш `fieldStrength` для `MagneticHealth` |
| `onAccuracyChanged` — заглушка | точность доходит до движка и участвует в `compassUntrusted`; **v3 (B5): `acc` признан НЕдостаточным (LineageOS держит 3) — добавлен `MagneticHealth` по нормам поля** |
| EMA поштучная α = 0.35 (задержка 70–110 с) | `α = 1 − exp(−Δt/τ)`, `τ = 15 с` |
| `rawS` нет в NavState | `rawS` + `rawSAgeMs` + `relativeBearingDeg`/`relativeSector` |
| `scanRunPhase` — мёртвый контракт | `"PACED"` во время ведомого обхода |
| Градиент получал сглаженный уровень | `GradientTracker` получает `lastRawS` (тест `gradientReceivesRawSignalLevels`) |
| Приложенный Scan360 (dwellMs/refineConfig) | устарел; мастер = ведомый обход + МНК `quickFit` |
| Пространственный оценщик v1: `n` задавался снаружи, один минимум на карте | v2 (T3.2): `n` подгоняется из данных, теневой член `b`, эллипс облака, guard неинформативности, совет вдоль большой оси |
| `SpatialLog` — «наивное» кольцо FIFO | v2 (T3.1): децимация по клетке × сектору курса с вытеснением худшего по качеству + prune при вставке |
| Δ-тест блокировал GO_TO по любому `isCalibrated` | блокировка только при `calibrationSource == FIELD_FIT` (T3.3.1) |

### Закрыто компас-фиксом (fd957c9) — не повторять:

| Было | Стало |
|---|---|
| Всё (`engine`, BLE, тикер, сенсоры, WebView) на `Dispatchers.Main.immediate` — под нагрузкой пакетов main застревал, компас «глючил» во время поиска | Выделенный `HandlerThread("nav-engine")`; публичные команды через `scope.launch` |
| Сенсоры в `MainActivity.onResume/onPause` — курс умирал при выключенном экране | `SensorEventListener` в сервисе на `engineHandler`; курс живёт пока жив FGS |
| Выбор оси по `|R[8]|` 0.65–0.75 — залипание при наклоне ~45° → полевой офсет 45–90° | Проекционный chooser (max(projY,projZ) ≥ √0.5) + `gripOverride` |
| `headingSilent`/`headingStale` оба от «изменения» — ложный «КОМПАС МОЛЧИТ» при стоянии | Silent от приёма (`headingLastRxMs`), stale подавлен silent (T8–T10) |
| `"%.1f".format(deg)` в JS-инъекции — ru-локаль квантовала курс | `setNativeHeading($deg)` (Double.toString) |
| Двойной EMA курса (нативный τ=300 мс + JS .25/кадр) — лаг зависел от FPS | `heading = sh`; в JS только симулятор |
| Стрелка: `(((tg-arrow)+540)%360)-180` ломалась при разнице <−540 | `angDiff(a,b)` |
| Два писателя курса (15 Гц + 1 Гц onState) без таймаута приёма | Единый писатель; onState — fallback >1.5 с; бейдж «КОМПАС: НЕТ ДАННЫХ» |
| `buildRegionCache` — синхронные проходы до ~1.6M px блокировали JS/rAF | Полосы ≤64 строк + `setTimeout(0)`; `cacheCanvas` публикуется целиком |
| `pushUiState` на КАЖДЫЙ пакет (~80 узлов) | Коалесцирование: маяк сразу, остальные ≤500 мс |

### Закрыто B5 (полевой лог 22.12: ±90° офсеты и залипание) — не повторять:

| Было | Стало |
|---|---|
| Ось хвата менялась каждый кадр при дребезже проекций — 44 переключения за сессию, ±90° скачки («восток/запад вместо курсового направления») | Временной гистерезис: порог `PROJECTION_HYSTERESIS = 1.15` + удержание `MIN_AXIS_HOLD_MS = 600 мс`; сильный разрыв `STRONG_AXIS_RATIO = 1.3` — немедленно; смена «против текущей оси» без причины запрещена (тест «болтанка»: 12 смен → 0). ⚠️ **УТОЧНЕНО 27.12.2026:** в этой строке были записаны ×1.5 / 2.5 с / ×1.7 — таких значений в [`AzimuthEstimator.kt`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt) нет |
|Chooser переключался `!prev` при любом ratio ≥ порога (даже если prev уже лучшая ось) | Смена только ПРОТИВ текущей оси: `candidateFlat == prev → prev` |
| Fusion отдавал идентичные кадры минутами при acc=3 — курс залип молча (watchdog мерял результат, не вход) | `RotationFreezeDetector` (вектор неподвижен >8 с при живом акселерометре) → бейдж + recovery r1/r2 (перерегистрация, cancel+restart; rate-limit 30 с) |
| Авто-фолбэк на game-сенсор при залипании рассматривался | **Запрещён (C2):** game-вектор не привязан к северу — врал бы постоянно; game-режим только вручную |
| Заморозка выбора оси при !magnetOk рассматривалась | **Запрещена (C1):** консервировала бы ошибку; порог понижен до 1.15, достоверность — через `magneticUnreliable`/бейдж |
| `acc=3` (SENSOR_STATUS_HIGH) считался достаточной проверкой магнитометра | `MagneticHealth`: норма поля вне ±40 % от модели ИЛИ std окна > 5 мкТл → `magneticUnreliable` (блокирует ведомый скан и градиент). `GeomagneticField.fieldStrength` (нТл) / 1000.0 → мкТл для сравнения |
| Рейт-лимит компас-листенера на wall-clock — NTP-подкрутка могла заморозить поток | Монотонные часы `event.timestamp/1e6` (C3; движковые watchdog'и — отдельной задачей, не тронуты) |
| Лог `compass:` без данных о магнитометре/залипании | + `magNorm`, `magBad`, `frozen`, `azTrusted`, `axisAge` (Т5) |

### Закрыто офлайн-пайплайном (фазы 0/1/2/4) — не повторять:

| Было | Стало |
|---|---|
| Overpass-фильтры без скобок (`way"building"`) → HTTP 400 | все селекторы `way["building"]` / `way["natural"~"…"]` / `relation["landuse"="forest"]` / `node["place"]` (T0.1) + тест на отсутствие «голых» селекторов |
| 404 и IOException/timeout давали один `null` — провал выглядел успехом | `TileFetch.Data/Missing/Error`; `ok`/`ok404`/`fail`/`error` в прогрессе; 0 успешных → `Result.failure()` (T0.3) |
| Прогресс только по unique-work имени дефолтного региона | `getWorkInfosByTagFlow(TAG_PUBLIC)` — любой регион, дедуп по `id\|state\|pct\|error` (T1.4) |
| `MapDownloader.init(activity)` в `startTileServerIfEnabled()` | `init()` в `NavApp.onCreate()` (T1.1) |
| `makeKey` без локали → на ru-локали «47,488» = другой ключ | `Locale.ROOT` + `normalizeKey`/миграция каталога (T1.2) |
| DEM z0..12 — при зуме страницы «DEM ПУСТ» | `DEFAULT_DEM_ZOOMS = 10..13` (ревизия 3.1: Mapterhorn maxzoom 12, z14 не отдаёт; квадрантная нарезка даёт нативный z13) |
| WebView резал `http://127.0.0.1` (`ERR_CLEARTEXT_NOT_PERMITTED`) | `network_security_config.xml` (loopback-only) + `MIXED_CONTENT_ALWAYS_ALLOW` (T1.5) |
| Два стека загрузки: легаси-prefetch 3×3 км в IndexedDB + нативный регион | один нативный загрузчик; IndexedDB — только онлайн-кэш; блок 06 удалён (T2.4) |
| `renderFrame` подменял `drawMap` — при включённых картах пропадали цель/трек/эллипс/«ИДИТЕ» | данные региона идут в `A.Z`/`A.cols` штатного `build()` (T2.3) |
| `osm.json` не сохранялся — офлайн-карта без подложки | Overpass с ротацией зеркал и backoff → `osm.json`; маршрут `/osm/<key>.json` (T2.1) |
| `ElevModel.contours` читал `File(".")` и путал долготу | `buildContours(model, …)`, `/cos(lat)`, седло по центру квадрата (T4.2) |
| `patch_engine.py` / `patch_service.py` в корне репозитория | удалены как разовые скрипты (T4.3) |
| DEM тянулся из AWS Terrarium S3 (TLS-reset из текущей сети) | цепочка `MapterhornDemProvider` → `OpenTopoDataDemProvider`; `TERRARIUM_MIRRORS = emptyList()` |
| `dem_grid` v1 без геометрии/ориентации — ридер угадывал bbox и ориентацию | `dem_grid` v2: 68-байтный LE-заголовок (magic `LNDM`, latNorth/lonWest/dLat/dLon/rowOrder/source), `row0=СЕВЕР`; parity writer↔reader (`DemV2ParityTest`) |
| 404/403 от источника DEM «съедали» попытку или роняли регион | `DemBreaker` c TTL (429→≥1ч, 403→24ч) + `DemDailyBudget` для OpenTopoData; транзиентный 403 не уводит навсегда в fallback |
| Пустая OSM-подложка выглядела как «карта сломалась» | честный бейдж «OSM-подложка отсутствует: Overpass недоступен» (D1-P2); P3 — один вежливый ретрай OSM за процесс (backoff ≥60с) |
| Ручной выбор региона требовал перезапуска; GPS-вне-региона молчал | живой подхват (`lastCoveredKey` сбрасывается), гард «GPS вне региона» (D1-P1) |
| JS-ошибки WebView невидимы без chromium-консоли | `WebChromeClient` → logcat `LN.WebConsole` строго под `BuildConfig.DEBUG` (D1-P4) |

### Закрыто 24.12 (полевые провалы: стрелка + OSM-индекс) — не повторять:

| Было | Стало |
|---|---|
| Стрелка в слепом поиске/Скан-360 скакала «вперёд → назад → вбок»: конкурирующие RF-источники (пассивная модель, градиент, spatial) на мультипате расходятся на ~180°, а гистерезис `SOURCE_SWITCH_STREAK=2` (2 с) не успевал гасить дребезг | `SOURCE_SWITCH_STREAK=5` (5 с) + синхронизация `bearingSmoothBySource` при ВОЗВРАТЕ источника (EMA стартует от собственного прошлого значения, а не от чужого курса) |
| Транзиентный `raw == null` в `publishBearing` безусловно гасил `bearingSource`/`sourceStreak`: пропадание источника на 1 тик (мультипат градиента) вызывало ложную «смену источника» и заморозку стрелки на 5 с (`SOURCE_SWITCH_STREAK`) | Сброс источника выполняется только при `linkLost` (или `resetForNode()`): транзитный `null` — ранний `return` без wiping активной памяти источника |
| `TRAIL_GAP_M=300` м рисовал ложные шипы трека: прыжок own-позиции 150–250 м (переход `own` → `ownCoarse`, cell/Wi-Fi fallback в лесу) проходил ниже гейта и соединялся прямой | `TRAIL_GAP_M=100` м: пешеход не проходит 100 м между смежными фиксами, любой ≥100 м шаг — телепорт/GPS-сбой → честный разрыв сегмента (`brk`) |
| Эллипс `NavRegion` на карте проектировался через `G()` — координаты клампились к ±R (±1500 м) и выступающая часть эллипса сплющивалась вдоль границы квадрата (ложная ориентация большой оси на дальних дистанциях, σ 300–800 м у края участка) | Точки периметра 48-угольника проектируются напрямую через `P(ex, ey, hAt(ex, ey) + 3)` (`hAt` безопасно клампит индексы сетки высот, `P` не обрезает координаты) — истинная форма и ориентация эллипса сохраняются |
| `loadOfflineArea()` в `bridge.js` логировала `nearestRegion=` ДО объявления `var region = nearestRegion(...)` (JS hoisting) — в debug-логе всегда «null», даже когда регион найден | Объявление и присваивание `region` перенесены в начало функции, до debug-блока |
| Тип fusion-сенсора дублировался в трёх местах (`fusionIsGameHint`/`setRotationFusionIsGame()` в сервисе, `fusionSensorIsGame` в Activity) и мог перезатереть корректное значение из `startCompass()` | Единый источник — `sensor.type` в `startCompass()`; весь legacy-API и поле удалены |
| Причина скачка не была видна без adb: `publishBearing` писал только слитый bearing | `ARROW_TRACE` в logcat (raw_nav/raw_blind раздельно, delta_deg, switched, дедуп ±2°/source/switched) + те же ≤10 строк в UI по долгому тапу на компас |
| Регион с `osm.json`, но без `osm_index.json` («карты в плохом качестве»: рельеф без улиц/домов): P3-ветка не строила индекс, а гейты P3 внутри Worker и в MainActivity расходились | P3-ветка строит `osm_index.json` сразу после `fetchOsm`; гейты зеркальны (`needsOsmWork = !hasOsm \|\| !hasOsmIndex` в обоих местах); `shouldRetryMissingOsm(+hasOsmIndex)` |
| Тесты гистерезиса жёстко кодировали «2 тика = стрелка» | циклы `until SOURCE_SWITCH_STREAK + 2` — тесты не зависят от значения константы (393/393 зелёных) |

### Закрыто полевым тестом пеленгации (устранение замечаний: circular median + PORT_ROUTING) — не повторять:

| Было | Стало |
|---|---|
| Линейная медиана углов `sorted()[size/2]` в `smoothAzimuth`: буфер `[358, 1, 2]` давал 2.0 вместо 1.0 (разрыв через 0° ломал сортировку) | Circular median: медиана по круговым дельтам `circularDelta(base, it)` от первого элемента буфера (`normalize(base + medDelta)`); `circularDelta` — `@VisibleForTesting internal` (тесты AzimuthEstimatorTest CM1–CM3 + CD1–CD5) |
| Служебные пакеты `PORT_ROUTING` (`portNum == 5`: ACK/маршрутизация) текли в `smoothedRssi`, бины скана и градиент — уровень загрязнялся не-RF данными | Безусловный фильтр в `onSample` ПОСЛЕ `acceptBeaconPosition` и ДО RF-тракта: `portNum == 5` → `recompute + return`. Порядок «accept position → filter routing» сохранён: координаты без `rx_rssi` продолжают включать GO_TO (тест `portRoutingFilterAcceptsPositionBeforeFiltering`) |
| Хелпер `beaconSample()` в фикстурах тестов использовал `portNum = 5` как дефолт | Дефолт `portNum = 3` (POSITION_APP — реальный broadcast маяка с RSSI). НЕ 0 (UNKNOWN_APP — «шифропакет», наращивает `encryptedFromTarget` и ломает advice-тесты) и НЕ 5 (ROUTING_ACK — отфильтровывается). Параметр `portNum` параметризован во всех шести файлах фикстур (NavigatorEngine/Advice/BlindArbitration/DeltaReject/GoTo/LinkLostAndRegion) |

## 10. Тесты и сборка

| Файл | Что покрывает |
|---|---|
| [CoreMathTest.kt](file:///Users/user/lora-navigator/app/src/test/java/com/example/lora_navigator/CoreMathTest.kt) | RayFix (ортогональные/параллельные лучи, Tracker), RssiCalibrationWizard.fit, AzimuthEstimator (оба хвата, **проекционный выбор оси T1–T5: наклон 80°/20°/45°, property-тест 500 поворотов ≥√0.5, gripOverride**, legacy `chooseFlatAxis`, `smoothAzimuth` + монотонная серия/backwards-time T6–T7, `trueAzimuthHeld`, `AxisHold.reset` не трогает gripOverride; **B5: болтанка 45°±10° 60 с → 0 смен оси и \|Δaz\|<30°, честная смена не раньше MIN_AXIS_HOLD_MS, сильный разрыв ×1.7 немедленно, деградация магнитометра (порог 1.15, C1), `azimuthTrusted`**, знаки склонения), **MagneticHealth (полоса T114 `0.60..1.40`, скачок, провал, шум ±5 %, std>5)**, **RotationFreezeDetector (залипание при живом акселерометре, телефон лежит — не залипание, живой вектор), GradientTracker (пространственное окно), BlindLocator (все фазы, `bearingToFix`) |
| [Scan360Test.kt](file:///Users/user/lora-navigator/app/src/test/java/com/example/lora_navigator/Scan360Test.kt) | знак фазы (не антипод), неравномерное покрытие, `weightCap`, дедуп по `packetId` при Cadence пинга, `carryover` после abort, счётчики `noHeading`/`rejected`/`saturated`, `solve3`, gate, пассивное окно, **тень тела K1–K8 (amp2/depth-гейт: чистая 2-я гармоника ψ=0/22.5/45/90, шум, неполное покрытие,锯齿ный spike, калибровочный контракт)**, **`manualResultStale` × 5 (уход 300 м stale, 60 м не stale, возраст > 10 мин, legacy-путь, адаптивный порог по точности)** |
| [SignalMathTest.kt](file:///Users/user/lora-navigator/app/src/test/java/com/example/lora_navigator/SignalMathTest.kt) | `trueSignalDbm` ниже пола, ≈RSSI при высоком SNR, `noiseFloorDbm`, кламп SNR |
| [GoToTest.kt](file:///Users/user/lora-navigator/app/src/test/java/com/example/lora_navigator/GoToTest.kt) | G1–G6/G9: приём позиции через ретранслятор и без `rx_rssi`, `sats`-гейты, `privacySigma`, деградация по возрасту, Δ-тест (калиброванный/нет; **R3: `deltaBlockingCalibratedStale`/`deltaBlockingFieldFitStale` — подавление цели при ЛЮБОМ age, старая семантика age-гейта = дефект D3**), кросс-валидация (3 км принимается, фантом в тысячи км отклоняется), GO_TO по `ownCoarse` |
| [DeltaRejectTest.kt](file:///Users/user/lora-navigator/app/src/test/java/com/example/lora_navigator/DeltaRejectTest.kt) | **R3 (H1-фикс, D3/D4):** last-known координаты со свежими RTC-часами (`age≈0`) подавляются Δ-серией при ЛЮБОМ возрасте (`state().targetLat=null`); Δ-валидный пакет восстанавливает цель (недеструктивное подавление: серия обнуляется, фикс не стирался); регрессия GO_TO при согласованной позиции |
| [NavigatorEngineTest.kt](file:///Users/user/lora-navigator/app/src/test/java/com/example/lora_navigator/NavigatorEngineTest.kt) | градиент получает сырые S, `rawS` не сглажен, сброс пассивной модели при уходе > 20 м и выживание при короткой ходьбе, приоритеты слепого арбитража (лучи vs φ vs вырожденные лучи), wedge-гейт, immediateness RUNNING-стрелки, `SOURCE_SWITCH_STREAK`, slew-limit, **watchdog курса T8–T10 (rx-vs-change)**, **арбитраж Commit 2–4: staleness блокирует стрелку (300 м → null; контроль: стоишь → φ), staleness вне blind-режима, shadowSuspect + confidence < 0.3 блокирует, константы staleness, устаревание по возрасту** |
| [SpatialLocatorTest.kt](file:///Users/user/lora-navigator/app/src/test/java/com/example/lora_navigator/SpatialLocatorTest.kt) | гейты (≥20 точек, база ≥50 м), восстановление цели ≤50 м при тихом шуме, ≤100 м при 2 дБ, вытеснение кольца |
| [SpatialLocatorV2Test.kt](file:///Users/user/lora-navigator/app/src/test/java/com/example/lora_navigator/SpatialLocatorV2Test.kt) | T3.2: восстановление ≤50 м в лесу (`n = 3.8`) и поле (`n = 2.2`), `b > 0` при данных с тенью и `b ≈ 0` без неё, ridge к `b → 0` без курсового разнообразия, совет вдоль большой оси, флаг зеркальной неоднозначности, облако ≥15 / ≤300 гипотез, guard неинформативности, **арбитры A/B (дальняя цель + малая база → неинформативно; ближняя цель — не self-blocking), инвариант по rssiEstM, sigmaPhys при sigmaR = 0** |
| [SpatialLogTest.kt](file:///Users/user/lora-navigator/app/src/test/java/com/example/lora_navigator/SpatialLogTest.kt) | T3.1: 25 пакетов с 8 курсами → все 8 секторов сохранены, 25 пакетов с одним курсом → `MAX_PER_KEY`; лучший сэмпл выживает при децимации; prune по возрасту и по дистанции; `decimate = false` = прежнее кольцо; хронология `snapshot()` |
| [SonifierTest.kt](file:///Users/user/lora-navigator/app/src/test/java/com/example/lora_navigator/SonifierTest.kt) | T3.3.3: монотонность S → частота, клампы диапазона, границы нормировки, выбор паттернов (молчание / нет сигнала / добор / цель рядом / треккинг), антидребезг `stateKey` |
| [TrailGeometryTest.kt](file:///Users/user/lora-navigator/app/src/test/java/com/example/lora_navigator/TrailGeometryTest.kt) | trail-fix (24.12): JVM-модель [TrailLog.kt](file:///Users/user/lora-navigator/app/src/main/java/com/example/loranav/core/TrailLog.kt) — первая точка без телепорт-гейта (холодный старт), дедуп ≤8 м (шум стояния), шаг-ходьба без разрыва, телепорт ≥300 м → `brk` (точку НЕ выбрасывает), граница `>=gap` включительно, мировые координаты не зависят от центра участка, обрезка по ≤250 точек и по ≤30 мин |
| [MapDownloaderTest.kt](file:///Users/user/lora-navigator/app/src/test/java/com/example/lora_navigator/MapDownloaderTest.kt) | сетка `tilesForBbox` (Web Mercator, z0/z12), предохранитель 250, **зумы `DEFAULT_DEM_ZOOMS = 10..13` и 30/56 тайлов для 9/15 км (z14 не запрашивается)**, **`Locale.ROOT`-ключ + `normalizeKey` миграции**, **OverpassQL со скобочными селекторами + 1000×-фикс bbox-полуосей**, **MIME-контракт `/dem/`, `/dem_grid/`, `/osm/`, `/topo/` и path-traversal**, **список диагностических эндпоинтов**, **три зеркала Overpass**, правило покрытия региона `regionCovers`, fallback-решение `shouldFallbackToOpenTopoData`, **P3: `shouldRetryMissingOsm`, one-shot `tryClaimOsmRetry`, backoff `MIN_OSM_RETRY_BACKOFF_MS ≥ 60с`** |
| [ElevModelTest.kt](file:///Users/user/lora-navigator/app/src/test/java/com/example/lora_navigator/ElevModelTest.kt) | декод terrarium (`R·256+G+B/256−32768`), sentinel ≤ −32000, Мёртвое море −430 м как легитимный no-sentinel, отсутствие DEM-тайлов без падения, `project`/`haversine` |
| [DemRasterTest.kt](file:///Users/user/lora-navigator/app/src/test/java/com/example/lora_navigator/DemRasterTest.kt) | Terrarium encode/decode (carry B→G→R), quadrant slice 512→256, `planParents` (дедуп родителей), `gridGeometry` (формула U1), N2/U1 регрессии, `tilesForBbox` 30/56/66 |
| [DemV2ParityTest.kt](file:///Users/user/lora-navigator/app/src/test/java/com/example/lora_navigator/DemV2ParityTest.kt) | байтовый parity Kotlin-writer ↔ чистый JS-ридер: sentinel-значения против Big-endian, round-trip `encodeGridV2` (фикстура 49352 Б), асимметрия север/юг, v1-legacy (rowOrder=ЮГ, heights не перевёрнуты) |
| [OpenTopoDataFallbackTest.kt](file:///Users/user/lora-navigator/app/src/test/java/com/example/lora_navigator/OpenTopoDataFallbackTest.kt) | конфигурация fallback-ветки: батчи/пауза/бюджет, чистые JVM-константы и формулы |
| [HotColdGuidanceTest.kt](file:///Users/user/lora-navigator/app/src/test/java/com/example/lora_navigator/HotColdGuidanceTest.kt) | HotColdTracker hybrid displacement/time: distance windows → APPROACH/RECEDE, stationary pause preserves distance state, short walk with valid pathM does NOT fall back to time, timeFallbackWhenPathMNull, feedTrackerSamples with pathM parameter (17 тестов) |
| ExampleUnitTest.kt | шаблонный тест — **всё ещё в репозитории**, хотя реальный тест-план давно есть (30+ классов). Кандидат на удаление |

> [!NOTE]
> **Таблица неполная.** В `app/src/test/java/com/example/lora_navigator/` лежит 30+ классов;
> здесь перечислены только ключевые. Отсутствуют, в частности: `AdviceContractTest`,
> `AzimuthEstimatorTest`, `BlindArbitrationTest`, `BlindSearchOverhaulTest`,
> `GridMirrorTest`, `LinkLostAndRegionTest`, `MapterhornDemProviderTest`,
> `NavigatorCompassDecisionTest`, `OdometerTest`, `OsmIndexBuilderTest`,
> `PermissionsDecisionTest`, `SessionLogTest`, `SessionReplayTest`, `TxBudgetTest`.
> Актуальный список — `ls app/src/test/java/com/example/lora_navigator/`.

Команды:

```bash
./gradlew :app:testDebugUnitTest     # JVM, без устройства; число тестов печатает сам Gradle
./gradlew :app:assembleDebug         # applicationId com.example.loranav.debug
./gradlew :app:connectedDebugAndroidTest   # instrumented: ExampleInstrumentedTest + DemBreaker429Test + ElevModelK5CacheTest
```

> [!NOTE]
> Число тестов намеренно НЕ фиксируется в этом документе: оно устаревает каждым
> коммитом. Раньше здесь стояло «480 тестов» — цифра, которую невозможно
> поддерживать вручную.

Отладка на устройстве — см. [DEBUG_GUIDE.md](file:///Users/user/lora-navigator/DEBUG_GUIDE.md):
`adb logcat -s LinkManager`, `-s NavigatorService`, `-s MainActivity`,
консоль WebView через `chrome://inspect/#devices`.

## 11. Сборка: что важно знать

- `namespace = com.example.loranav`, но **тесты лежат в пакете `com.example.lora_navigator`**
  (`app/src/test/java/com/example/lora_navigator/`) — расхождение историческое, тесты импортируют
  классы явно и работают.
- `unitTests.isReturnDefaultValues = true` — единственный способ гонять `NavigatorEngine`
  на JVM: его диагностика использует `android.util.Log`, а логика от лога не зависит.
- `applicationIdSuffix = ".debug"` + `manifestPlaceholders["APP_NAME_LABEL"]` — debug и
  release ставятся на телефон одновременно как разные приложения.
- Protobuf-исходники Meshtastic лежат в репозитории (`app/src/main/proto/meshtastic/*.proto`,
  4003 строки `mesh.proto`), но **в сборке не участвуют**: в [`app/build.gradle.kts`](app/build.gradle.kts)
  нет ни protobuf-плагина, ни `sourceSets` на `proto/`. Код реально использует классы
  `org.meshtastic.proto.*` (`MeshPacket`, `NodeInfo`, `Position`, `AdminMessage`, `Config` —
  см. [`MeshConvert.kt`](app/src/main/java/com/example/loranav/mesh/MeshConvert.kt),
  [`LinkManager.kt`](app/src/main/java/com/example/loranav/mesh/LinkManager.kt)), которые приходят
  из артефакта `org.meshtastic:protobufs-android:2.8.3` через BOM — подтверждается
  `app/build/outputs/logs/manifest-merger-debug-report.txt`. Локальные `.proto` — референс/задел,
  а не источник кодогенерации.