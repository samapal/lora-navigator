# ARCHITECTURE.md — LoRa Navigator (пеленгатор Meshtastic-маяков)

> Документ сверен с фактическим кодом репозитория (`app/src/main`, 22 файла `.kt`,
> assets, юнит-тесты). Всё, что помечено «реализовано», существует в коде; раздел 9
> отдельно перечисляет спроектированное, но отсутствующее.

## 1. Назначение и стек

Android-приложение «лисьей охоты»: поиск направления (и грубых координат)
Meshtastic-маяка по уровню сигнала (RSSI/SNR), курсу компаса и GNSS-фиксам телефона.
Маяк — любая станция Meshtastic в эфире; пеленгатор — подключённый по BLE или USB
(OTG) узел, через который телефон принимает радио.

| Слой | Технологии |
|---|---|
| Ядро (`core`) | чистый Kotlin, без Android (единственное исключение — `android.util.Log` для диагностики) |
| Транспорт (`mesh`) | `org.meshtastic:sdk-bom:0.9.1` (sdk-core, sdk-transport-ble, sdk-transport-serial), protobuf из `app/src/main/proto/meshtastic` |
| Сервис | Foreground-сервис, корутины/Flow (`kotlinx-coroutines-android:1.11.0`), `SupervisorJob + Dispatchers.Main.immediate` |
| UI | WebView поверх assets (`lora-navigator.html` + `bridge.js`), компас — нативный `ROTATION_VECTOR` |
| Сборка | AGP 9.5.0, Kotlin 2.5.0, JVM target 17, compileSdk 36, minSdk 26, targetSdk 35 |
| Тесты | JUnit 4.13.2, `unitTests.isReturnDefaultValues = true` (Log в движке — no-op на JVM) |

Один Gradle-модуль `:app`. Ядро тестируется юнит-тестами без устройства:
**94 теста зелёные** (`:app:testDebugUnitTest`).

## 2. Слои

```
┌─ UI ────────────────────────────────────────────────────────────────┐
│ ui/MainActivity        сенсоры→азимут, permissions, WebView-host,    │
│                        bridge-команды, declination (кэш)             │
│ assets/lora-navigator.html  панели 01–06, компас-canvas (#cv),       │
│                            3D-карта (#mv), легаси-симулятор          │
│ assets/bridge.js       native↔DOM; единый писатель стрелки/полей,    │
│                        флаги LN.nativeNav / LN.simNodes              │
└──────────────▲──────────────────────────────────┬────────────────────┘
               │ UiState/NavState JSON (1 Гц)     │ cmd(...), heading ~15 Гц
┌─ Service ────┴──────────────────────────────────▼────────────────────┐
│ service/NavigatorService  FGS(connectedDevice|location), GPS,        │
│   ticker 1 Гц, владеет LinkManager + NavigatorEngine, BLE-autoconnect│
│   (bonded), watchdog опроса позиции, UiState, лёгкий heading-поток   │
└──────────────▲──────────────────────────────────┬────────────────────┘
               │ MeshSample / OwnFix / heading    │ selectNode/ping/scan/blind/calibrate
┌─ Domain (core) ─────────────────────────────────▼────────────────────┐
│ NavigatorEngine  FSM + арбитраж стрелки + advice + blind + scan      │
│ Scan360  SignalMath  RssiModel(+GradientTracker)  Odometer  Geo      │
│ BeaconTracker  RayFix  BlindLocator  SpatialLog + SpatialLocator     │
│ AzimuthEstimator  RssiCalibrationWizard                              │
│ Models (MeshSample/MeshNode/OwnFix/NavState/NavMode/MeshPosition)    │
└──────────────▲───────────────────────────────────────────────────────┘
               │ proto → domain
┌─ Mesh (транспорт) ───────────────────────────────────────────────────┐
│ LinkManager  RadioClient lifecycle, node-db, online vs live, ping 12 с│
│ MeshConvert  proto→MeshSample/MeshNode + кламп мусора                │
│ MeshtasticBle / MeshtasticUsb / RadioTransports   BLE/USB + кэш рекламы│
└──────────────────────────────────────────────────────────────────────┘
```

Файлы и строки:

- [MainActivity.kt](file:///Users/user/lora-navigator/app/src/main/java/com/example/loranav/ui/MainActivity.kt) — 644 строки
- [lora-navigator.html](file:///Users/user/lora-navigator/app/src/main/assets/lora-navigator.html) — 408 строк
- [bridge.js](file:///Users/user/lora-navigator/app/src/main/assets/bridge.js) — 592 строки
- [NavigatorService.kt](file:///Users/user/lora-navigator/app/src/main/java/com/example/loranav/service/NavigatorService.kt) — 655 строк
- [NavigatorEngine.kt](file:///Users/user/lora-navigator/app/src/main/java/com/example/loranav/core/NavigatorEngine.kt) — 1571 строка
- [Scan360.kt](file:///Users/user/lora-navigator/app/src/main/java/com/example/loranav/core/Scan360.kt) — 878 строк

## 3. Потоки данных

```mermaid
flowchart TD
  R[radio SX1262] --> SDK[Meshtastic SDK RadioClient]
  SDK --> LM[LinkManager.samples]
  LM --> EN[Engine.onSample]
  EN --> FILT{фильтры: selectedNode / viaMqtt}
  FILT --> POS[acceptBeaconPosition: beacon.accept + кросс-валидация G5]
  FILT --> SM[SignalMath.trueSignalDbm S]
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
  MODE --> PB[publishBearing: гистерезис источника + круговой EMA + slew]
  BL --> PB
  PB --> NS[NavState]
  NS --> PS[service.pushUiState 1 Гц]
  PS --> MA[MainActivity buildStateJs]
  MA --> BJ[bridge.js LN.onState] --> DOM[панели/компас]

  SEN[MainActivity ROTATION_VECTOR] --> AE[AzimuthEstimator.trueAzimuthHeld]
  AE --> SH[service.setHeading]
  SH --> EH[engine.setHeading]
  SH --> SOH[scan.onHeading: кольцо азимута]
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
   ├─ S = RSSI − 10·log10(1+10^(−SNR/10)) → lastRawS / rawS (без сглаживания)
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
| `GO_TO` | `beacon.fix.sigmaM ≤ GO_TO_SIGMA_M (100 м)` **и** не заблокирован Δ-серией |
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

### BlindLocator.Phase

`NEEDS_SCAN / FOLLOW_BEARING / GO_TO_FIX / CLOSE` — вычисляется в `BlindLocator.recommend()`
и перезаписывается слепым арбитражем в `updateBlind()`. `GO_TO_FIX` заполняется движком,
когда стрелку ведут лучи (`raysOk`).

### LinkManager.Status

`Disconnected / Connecting(label) / Connected(label, myNodeNum) / Error(message)`.
`online` ≠ `live`: `online` — `last_heard` из node-db (`ONLINE_WINDOW_SEC = 2 ч`,
плюс допуск `CLOCK_SKEW_TOLERANCE_SEC = 15 мин`), `live` — пакет принят **нашим**
радио за `LIVE_WINDOW_MS = 5 мин` при `hops == 0`, не MQTT, с ненулевым `rx_rssi`.

### Арбитраж стрелки

`computeBearing()` — «навигационный» источник:

1. `scan.phase == RUNNING` → `scanPrompt.targetDeg` (стоп-и-смотри: целевой бин, **не** маяк);
2. `mode == FOUND` → `null`;
3. `mode == GO_TO` + фикс → bearing на GPS маяка (разрешён `ownCoarse`);
4. `raySolution != null` + хороший `own` → bearing на точку пересечения;
5. `grad.reliable` + `range ≤ GRADIENT_CONE_M (250 м)` + не против теневого клина → `grad.bearingDeg`;
6. `scan.result`, `gate ≠ LOW`, компас достоверен, passive не `windowStale` → `scan.result.bearingDeg`.

`updateBlind()` — слепой арбитраж (активен при `blindMode` **или** `fix == null || σ > 400 м`,
и **только** когда `mode != FOUND && scan.phase != RUNNING`), приоритеты:

```
1. ЛУЧИ      raySolution != null && rayFix.size() ≥ 3
             && sigmaMajorM ≤ 150 && baseSpreadDeg ≥ 30   → bearingToFix(evaluate = true)
2. СКАН/φ    scan.result.confidence > 0.3
             && !(passive && windowStale)                 → scan.result.bearingDeg
3. SPAТИАЛ   spatialFix != null && sigmaM ≤ 150 м         → Geo.bearing(own → spatialFix)
4. ГРАДИЕНТ  reliable && компас достоверен && estM ≤ 250 м
             && не против клина (angularDistance < 90°)   → grad.bearingDeg
5. fallback  BlindLocator.recommend().bearingDeg
```

`publishBearing()` — **единый писатель** стрелки (раньше bearing писался в трёх местах):

- RUNNING: `bearing = scanPrompt.targetDeg` **немедленно**, без EMA (пользователь замирает
  по команде, задержка запрещена), `bearingSource = "scan-target"`;
- иначе: смена источника только после `SOURCE_SWITCH_STREAK = 2` тиков преимущества,
  затем круговой EMA `BEARING_EMA_ALPHA = 0.35` c slew-limit `BEARING_MAX_SLEW_DPS = 30 °/с`.
  `bearingSource` — `"nav"` либо `"blind"`; доходит до UI полем `bearingSource`.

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

Компас: `compassUntrusted`, `compassNote`, `headingAccuracyUnreliable`.

Диагностика GO_TO (G0): `beaconRejectReason`, `deltaFailStreak`, `goToBlockedReason`,
`positionAgeS`, `positionSats`, `positionSource`, `lastPositionRxMs`, `ownCoarseUsed`.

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
- `Config` (боевые значения в движке): `sectorDeg = 45`, `minSamplesPerBin = 2`,
  `stalePacketMs = 40 000`, `dedupWindowMs = 3 000`, `runTimeoutMs = 240 000`,
  `saturateDb = SATURATION_DBM + 2 = −38`, `satAbortN = 6`, `outlierDb = 8`,
  `gateAntipodeDb = 8`, `minDepthDb = 2`, `weightCap = 8`, `collectMaxAgeMs = 600 000`,
  `arrowSlewDegPerSec = 18`, `alignTolDeg = 20`, `holdTimeoutMs = 60 000`,
  `direction = +1`, `pingPeriodMs = 12 000`.

### SpatialLog.Entry / SpatialLocator.Fix

- `Entry(tMs, lat, lon, headingDeg?, sDb)`, кольцо ≤ `MAX_POINTS = 500`.
- `Fix(lat, lon, sigmaM, usedPoints, baseSpreadM)`; гейты `MIN_POINTS = 20`,
  `MIN_BASE_M = 50`, `DEFAULT_N = 3.0`.

## 6. RF и математика

| Задача | Формула / реализация |
|---|---|
| Истинная мощность | `S = RSSI − 10·log10(1 + 10^(−SNR/10))`, `SNR` клампится лимитом пресета (`LONG_FAST = 250 кГц / −17.5 дБ`). Непрерывна на кроссовере сигнал≈шум — пол не нужен |
| Пол / чувствительность | `noiseFloorDbm(BW, NF=6) = −174 + 10·log10(BW) + NF`; `sensitivity = пол + snrLimit` |
| Сглаживание | медиана-3 (`RAW_WINDOW`) → EMA **по времени** `α = 1 − exp(−Δt/τ)`, `τ = TIME_BASED_TAU_MS = 15 с`, потолок `maxAlpha = 0.8`. В blind-режиме медиана отключена (медиана-1) |
| Модель пути | `RSSI(d) = rssi1m − 10·n·log10(d)`; по умолчанию `rssi1m = −30 дБм`, `n = 3.0`, `σ_r = 6 дБ`; `isCalibrated` до полевой калибровки — Δ-тест не блокирует GO_TO |
| Градиент | МНК-плоскость `S = a + b·e + c·n` по **метрам одометрии**; окно `maxAgeSamples = 40` и **пространственное** окно `maxBaseM = 120 м`; `reliable` при `|∇|·база ≥ 2σ_r`; `minBaseM = 25` |
| Теневой клин | `detectShadowDrop(dropDb = 3, dropBaseM = 15)`: падение ≥3 дБ за 15–45 м пути → `wedgeBearing` = направление движения (цель не в этой полуплоскости) |
| Scan360 | взвешенный МНК 3×3 косинусоиды `m = a + A·cosθ + B·sinθ`, `w = min(n_i, weightCap)`, `solve3` с partial pivoting (det≈0 → null, φ не считаем); `φ = atan2(B, A)` (знак **+**), `depth = hypot(A, B)` |
| RayFix | взвешенное пересечение лучей: `Σ w·n·nᵀ·p = Σ w·n·(n·pᵢ)` в ENU, `w = confidence.clamp(0.05, 1)`; вырожденность при разносе базы `< MIN_BASE_DEG = 20°`; эллипс из `M⁻¹`, масштаб 150 м; `Tracker`: ≤ 6 лучей, возраст ≤ 3600 с |
| SpatialLocator | перебор сетки гипотез цели вокруг centroid журнала (шаг 20 м, радиус 400 м), для каждой — МНК по `S1m` и остаток; `σ = √остатка` в `5…300 м` |
| Nасыщение | SX1262 ≈ `SATURATION_DBM = −40 дБм`: выше — дистанция не считается, сэмпл «прокалывается», `CLOSE_DBM = −55` |
| Пинг | `PING_PERIOD_S = 12 с` для маяка; `PING_ALL_GAP_MS = 5 с` для массового опроса онлайн-узлов (duty cycle EU_868 — лимит **10%**, не 1%) |
| Компас | `AzimuthEstimator.trueAzimuthHeld`: выбор оси +Y (горизонтальный хват) / −Z (вертикальный «экраном к себе») с гистерезисом `FLAT_LOW = 0.65 … FLAT_HIGH = 0.75` по `|R[8]|`, состояние в `AxisHold` у вызывающего; угловой EMA `τ = 300 мс`, reset при разрыве потока `> 1500 мс`, приём без сглаживания при скачке `> MAX_JUMP_DEG = 90°` |
| Склонение | `GeomagneticField.declination` + кэш последнего значения в MainActivity |

Робастность скана (всё проверено тестами): дедуп `packetId` в окне `dedupWindowMs`
(не «всегда» — плановый пинг раз в 12 с несёт тот же `id`), насыщение-прокол,
outlier-гейт пассивного окна **по предсказанию текущей модели** `a + depth·cos(θ − φ)`
(медиана своего бина мертва, глобальная медиана вредит — отбрасывала бы информативные бока),
`carryover` бинов после abort.

## 7. Потоки и threading

- `NavigatorService.scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)`.
- **Ticker 1 Гц**: `engine.tick()` → `tickScan()` + `recomputeSpatial()` + `recompute()`;
  затем watchdog опроса позиции (`POSITION_WATCHDOG_MS = 45 с` → перезапуск пинг-петли);
  затем `pushUiState()`.
- **Flow-обвязка** (`wireFlows()`): `link.samples → engine.onSample + pushUiState`;
  `link.onlineNodes → pushUiState(nodes)`; `link.allNodes → pushUiState(nodesTotal)`;
  `link.ownNode → ownNodeName/ble.synced`; `link.status → connection + BleConn + перезапуск
  пинг-петли при reconнекте` (G7).
- **Heading**: сенсор `SENSOR_DELAY_UI` → `AzimuthEstimator.trueAzimuthHeld` →
  `service.setHeading` (рейт-лимит `HEADING_MIN_INTERVAL_MS = 66 мс`, ~15 Гц) →
  `engine.setHeading` + `engine.scanOnHeading` + `_heading.tryEmit` → WebView
  `LN.setNativeHeading`. Отдельный `SharedFlow(extraBufferCapacity = 8)` — стрелка
  не дёргается, тяжёлый `onState` с JSON узлов идёт 1 Гц.
- **GPS**: `GPS_PROVIDER` 1 с / 0 м и `NETWORK_PROVIDER` 2 с / 10 м, подписки по отдельности
  с логом; мгновенный `getLastKnownLocation` из кэша; retry-цикл `GPS_RETRY_MS = 5 с`,
  пока разрешение не выдано или провайдер недоступен (`gpsStarted` не «лечится» флагом).
- **BLE**: `autoConnectBonded()` — забондированные станции: сначала кэш рекламных пакетов
  (`CACHE_TTL_MS = 60 с`), иначе скан-окно `BONDED_SCAN_WINDOW_MS = 12 с`; паузы 10/15 с;
  после ручного `disconnect()` автоподключение останавливается. `connect/disconnect`
  через `runIo {}`; в `onDestroy()` — `NonCancellable` на `Dispatchers.IO`.
- **FGS**: тип строго по выданным разрешениям (`connectedDevice | location`),
  `startForeground()` **из `onStartCommand`** (Android 14+), extras `EXTRA_FGS_BT` /
  `EXTRA_FGS_LOCATION` от MainActivity, `START_STICKY`. Старт сервиса — только из колбэка
  `permissionLauncher` (иначе `ForegroundServiceDidNotStartInTimeException`).
- **MainActivity**: `uiState.collectLatest` + `heading.collect` внутри
  `repeatOnLifecycle(STARTED)`; все `evaluateJavascript` — через `runOnUiThread`.

## 8. Реализовано vs спроектировано

**Реализовано (есть в коде):** всё из [project_map.md](file:///Users/user/lora-navigator/project_map.md),
включая ведомый скан MOVE→ALIGN→HOLD (P3/P6), единый писатель стрелки с гистерезисом
источника (T5), позиционную целостность пассивного окна (T3), слепой арбитраж с σ-гейтом
лучей (T4), immediateness RUNNING-стрелки, компас-гистерезис и угловой EMA азимута,
кэш склонения, `onAccuracyChanged`, watchdog курса (`headingStale`/`headingSilent`),
пространственный оценщик из журнала ходьбы (`SpatialLog` + `SpatialLocator`, T8),
полный набор诊断 GO_TO (G0–G9).

**Спроектировано, кода нет:** офлайн-карты v1 (TileStore / PmTilesReader / MapDownloader /
TileFileServer / ElevModel / map.html) — в WebView сейчас OSM Overpass + тайлы Terrarium
по сети; Advisor-FSM + Narrator; ParticleFilter; BleChooser / DeviceConfigSync.

## 9. Тех-долг / известные проблемы

Актуально на текущий код:

- `SpatialLocator.estimate()` — перебор сетки `O(k² · N)` на каждом пересчёте; рейт-лимит
  30 с спасает, но при 500 точках и радиусе 400 м / шаге 20 м это 1681 гипотеза × 500 точек.
  Кандидат: двухпроходная схема (грубая сетка → уточнение вокруг минимума).
- `SpatialLog` наполняется **только** при `own != null` и на каждом пакете маяка; фильтра по
  «давности» точки внутри `estimate()` нет — журнал за 1.7 ч ходьбы может смешать разные
  локации (в отличие от `GradientTracker` с окном `maxBaseM`).
- `Scan360.noteWindowPosition()` вызывается только из тестов/легаси-пути: боевой путь
  **не** тянет якорь окна за пользователем, а сбрасывает окно при уходе > 20 м
  (`PASSIVE_DRIFT_M`) — это осознанное решение (систематический сдвиг φ), но при обходе
  парка пассивная модель гаснет чаще, чем хотелось бы.
- `Scan360.fitStable()`, `buildPrompt()`, `topupTarget()`, `isReadyAround()` мертвы в боевом
  (paced) пути — живут ради `paced = false` в тестах. Держить или удалить — на решение.
- `NavState.scanProgressDeg` — мёртвое поле, всегда `0.0`; `scanRunPhase` — `"PACED"` или
  `null` (прогона COARSE/REFINE больше нет).
- `NavState.rssiHistory`/`trend2`: `state()` пересчитывает тренд заново при каждом вызове
  (`rssiTrend()` мутирует `rssiHistory`) — вызов `state()` дважды за тик сдвигает окно.
- `NavigatorEngine.offNodePackets` — `private var` внутри `companion object`, счётчик общий
  на все экземпляры движка (в тестах и в проде).
- `MainActivity` держит `rotationAccuracy` и `axisHold` в Activity: при повороте экрана
  (declared `configChanges`, но не при process death) состояние гистерезиса теряется.
- `LinkManager.upsertFromSample()` создаёт запись узла без имени; если `Snapshot` не пришёл,
  в списке маяков висит узел с `hexId` до первого `NODEINFO`.
- `pingAllNodes()` опрашивает только онлайн-узлы с паузой 5 с — при 80 узлах это ~7 минут
  и ~8% duty cycle; UI-обратной связи о прогрессе нет.
- Нет watchdog «курс не меняется» на уровне UI: `headingStale`/`headingSilent` вычисляются
  в движке и попадают в `advice`/`compassNote`, но отдельного индикатора в bridge.js нет.

Уже закрыто (было в прошлом тех-долге, теперь исправлено — не повторять):

| Было | Стало |
|---|---|
| `AzimuthEstimator`: жёсткий `if` по `|R[8]|`, скачки ~90° | `trueAzimuthHeld()` + `AxisHold` с гистерезисом `0.65…0.75` и угловым EMA; состояние у вызывающего |
| Склонение обнуляется при пропадании GPS (прыжок ~11°) | `cachedDeclination` в MainActivity |
| `onAccuracyChanged` — заглушка | точность доходит до движка и участвует в `compassUntrusted` |
| EMA поштучная α = 0.35 (задержка 70–110 с) | `α = 1 − exp(−Δt/τ)`, `τ = 15 с` |
| `rawS` нет в NavState | `rawS` + `rawSAgeMs` + `relativeBearingDeg`/`relativeSector` |
| `scanRunPhase` — мёртвый контракт | `"PACED"` во время ведомого обхода |
| Градиент получал сглаженный уровень | `GradientTracker` получает `lastRawS` (тест `gradientReceivesRawSignalLevels`) |
| Приложенный Scan360 (dwellMs/refineConfig) | устарел; мастер = ведомый обход + МНК `quickFit` |

## 10. Тесты и сборка

| Файл | Что покрывает |
|---|---|
| [CoreMathTest.kt](file:///Users/user/lora-navigator/app/src/test/java/com/example/lora_navigator/CoreMathTest.kt) | RayFix (ортогональные/параллельные лучи, Tracker), RssiCalibrationWizard.fit, AzimuthEstimator (оба хвата, гистерезис `chooseFlatAxis`, `smoothAzimuth`, `trueAzimuthHeld`, `AxisHold.reset`), GradientTracker (пространственное окно), BlindLocator (все фазы, `bearingToFix`) |
| [Scan360Test.kt](file:///Users/user/lora-navigator/app/src/test/java/com/example/lora_navigator/Scan360Test.kt) | знак фазы (не антипод), неравномерное покрытие, `weightCap`, дедуп по `packetId` при Cadence пинга, `carryover` после abort, счётчики `noHeading`/`rejected`/`saturated`, `solve3`, gate, пассивное окно |
| [SignalMathTest.kt](file:///Users/user/lora-navigator/app/src/test/java/com/example/lora_navigator/SignalMathTest.kt) | `trueSignalDbm` ниже пола, ≈RSSI при высоком SNR, `noiseFloorDbm`, кламп SNR |
| [GoToTest.kt](file:///Users/user/lora-navigator/app/src/test/java/com/example/lora_navigator/GoToTest.kt) | G1–G6/G9: приём позиции через ретранслятор и без `rx_rssi`, `sats`-гейты, `privacySigma`, деградация по возрасту, Δ-тест (калиброванный/нет), кросс-валидация (3 км принимается, фантом в тысячи км отклоняется), GO_TO по `ownCoarse` |
| [NavigatorEngineTest.kt](file:///Users/user/lora-navigator/app/src/test/java/com/example/lora_navigator/NavigatorEngineTest.kt) | градиент получает сырые S, `rawS` не сглажен, сброс пассивной модели при уходе > 20 м и выживание при короткой ходьбе, приоритеты слепого арбитража (лучи vs φ vs вырожденные лучи), wedge-гейт, immediateness RUNNING-стрелки, `SOURCE_SWITCH_STREAK`, slew-limit |
| [SpatialLocatorTest.kt](file:///Users/user/lora-navigator/app/src/test/java/com/example/lora_navigator/SpatialLocatorTest.kt) | гейты (≥20 точек, база ≥50 м), восстановление цели ≤50 м при тихом шуме, ≤100 м при 2 дБ, вытеснение кольца |
| ExampleUnitTest.kt | шаблонный тест (удалить при первом реальном тест-плане) |

Команды:

```bash
./gradlew :app:testDebugUnitTest     # 94 теста, JVM, без устройства
./gradlew :app:assembleDebug         # applicationId com.example.loranav.debug
./gradlew :app:connectedDebugAndroidTest   # только ExampleInstrumentedTest (шаблон)
```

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
  4003 строки `mesh.proto`), но генерация идёт из артефакта `org.meshtastic:protobufs` через BOM.