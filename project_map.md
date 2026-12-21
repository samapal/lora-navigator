# project_map.md — карта модулей LoRa Navigator

> Актуализировано по коду репозитория. Детали механики, FSM и RF-математики — в
> [ARCHITECTURE.md](file:///Users/user/lora-navigator/ARCHITECTURE.md).

## Дерево

```
app/
├─ build.gradle.kts               AGP 9.5.0 / Kotlin 2.5.0 / JVM 17; minSdk 26, targetSdk 35,
│                                 compileSdk 36; Meshtastic BOM 0.9.1; unitTests.returnDefaultValues
├─ src/main/
│  ├─ AndroidManifest.xml         permissions (BLE_SCAN neverForLocation, BLE_CONNECT,
│  │                              FINE_LOCATION, FGS_CONNECTED_DEVICE|LOCATION, POST_NOTIFICATIONS,
│  │                              WAKE_LOCK, VIBRATE (T3.3.3 сонификация), INTERNET);
│  │                              USB_DEVICE_ATTACHED intent-filter
│  ├─ proto/meshtastic/           mesh.proto (4003), channel.proto, portnums.proto
│  ├─ res/xml/device_filter.xml   USB VID/PID пеленгатора
│  ├─ assets/
│  │  ├─ lora-navigator.html      панели 01–06, компас-canvas #cv, 3D-карта #mv,
│  │  │                           бейджи #cmpbadge (T1.7) / #divbadge (T3.3.2 расхождение
│  │  │                           источников) / #mountbadge (T3.3.4 крепление) /
│  │  │                           #linkbadge (A: НЕТ СВЯЗИ · Н с — вернитесь по треку);
│  │  │                           drawMap: эллипс ОБЛАСТИ МАЯКА (LN.setRegion) и линия
│  │  │                           «ИДИТЕ ~N м» (LN.setWalkLine) — проекция через G(),
│  │  │                           подсветка трека пунктиром при linkLost;
│  │  │                           легаси-симулятор (OSM Overpass + тайлы Terrarium)
│  │  └─ bridge.js                native↔DOM: LN.onState/LN.setNativeHeading/LN.onBleResults,
│  │                              флаги LN.nativeNav + LN.simNodes, единый писатель стрелки,
│  │                              кнопки «Я В 10 М ОТ МАЯКА» (T3.3.1) и «ЗВУК ВКЛ/ВЫКЛ» (T3.3.3);
│  │                              A: бейдж #linkbadge (warn/lost из s.nav.linkWarn/linkLost),
│  │                              setScale→0 и #sct «НЕТ СВЯЗИ» при lost;
│  │                              B: LN.setRegion(region)/LN.setWalkLine(bearing,dist) из onState
│  └─ java/com/example/loranav/
│     ├─ NavApp.kt                Application (пустой: SDK-хуков не требует)
│     ├─ core/                    домен — чистый Kotlin без Android
│     │  ├─ NavigatorEngine.kt    FSM + арбитраж стрелки + advice + blind + scan-интеграция
│     │  │                        + SpatialLog/RayFix; T3.3.2 расхождение источников, T3.3.4
│     │  │                        watchdog крепления, T3.3.1 однотап-калибровка;
│     │  │                        A: watchdog тишины LINK_WARN_MS/LINK_LOST_MS
│     │  │                        (linkWarn/linkLost, очистка RF-тракта, запрет live-RF
│     │  │                        источников стрелки, advice «вернитесь по треку»);
│     │  │                        B: buildRegion (gps > ray > spatial) + walkBearing/walkDist
│     │  ├─ Scan360.kt            бины + ведомый обход MOVE→ALIGN→HOLD + МНК-фит + пассивное
│     │  │                        окно + prompts/abort/carryover; 878 строк
│     │  ├─ SignalMath.kt         S из RSSI+SNR; пол/чувствительность из BW; пресеты
│     │  ├─ RssiModel.kt          RssiCalibration, RssiSmoother (EMA по времени), GradientTracker
│     │  ├─ Odometer.kt           путь по GPS-фиксам (база градиента)
│     │  ├─ Geo.kt                haversine/bearing/toENU/angularDistance/angleDiff/hypot
│     │  ├─ BeaconTracker.kt      валидация GPS маяка + σ + деградация по возрасту
│     │  ├─ RayFix.kt             пересечение лучей → координаты + эллипс σ; Tracker
│     │  ├─ BlindLocator.kt       фазы слепого поиска + рекомендация азимута
│     │  ├─ SpatialLog.kt         журнал «t, lat, lon, heading, S, acc, ω, SNR» (T3.1 v2:
│     │  │                        децимация cell10м×сектор курса 45°, ≤3 на ключ с
│     │  │                        вытеснением худшего по σ_i; prune 30 мин / 500 м при вставке)
│     │  ├─ SpatialLocator.kt     v2 (T3.2): двухпроходная сетка 50/10 м, МНК [1, x, c] → [a, n, b],
│     │  │                        эллипс облака + совет вдоль большой оси, guard неинформативности
│     │  ├─ AzimuthEstimator.kt   rotation-matrix → азимут: два хвата, гистерезис, угловой EMA
│     │  ├─ RssiCalibrationWizard.kt  полевая калибровка (регрессия RSSI vs log d) +
│     │  │                        OneTap (T3.3.1: ≥3 пакета, медиана S, отсев S > −45)
│     │  ├─ Sonifier.kt           T3.3.3: чистый маппинг S→частота 200…2000 Гц + паттерны
│     │  │                        (молчание / нет сигнала / добор сектора / цель рядом / треккинг);
│     │  │                        A: паттерн «нет сигнала» (двойной+вибро) при linkLost
│     │  └─ Models.kt             MeshSample/MeshNode/MeshPosition/OwnFix/NavState/NavMode/LocSource;
│     │                           B: Region (эллипс области: source gps/ray/spatial, полуоси,
│     │                           azimuth, mirror, usedPoints, ageS)
│     ├─ mesh/
│     │  ├─ LinkManager.kt        RadioClient lifecycle, node-db, online vs live, пинг 12 с,
│     │  │                        samples-flow, онлайн-янитор
│     │  ├─ MeshConvert.kt        proto→домен + кламп мусора (rx_rssi/rx_snr/hops)
│     │  ├─ MeshtasticBle.kt      BLE-скан, transport-фарики, bonded, hasScanPermissions
│     │  ├─ MeshtasticUsb.kt      USB-порты, запрос разрешения, BroadcastReceiver
│     │  └─ RadioTransports.kt    bleByAddress/usbSerial/bondedBle + кэш рекламных пакетов
│     │                           (CACHE_TTL_MS) + BleResilience + BleCandidate
│     ├─ service/NavigatorService.kt  FGS/GPS+retry/ticker 1 Гц/UiState/heading-flow/
│     │                           autoconnect/bonded-поиск/калибровка/watchdog позиции;
│     │                           T3.3.3 сонификация (ToneGenerator+Vibrator) и PARTIAL_WAKE_LOCK;
│     │                           A: link-lost → двойной гудок+вибро (playDoubleBeep) и
│     │                           событие link-lost в SessionLog (logLinkEvent)
│     └─ ui/MainActivity.kt       сенсоры→азимут/permissions/WebView/bridge/declination-кэш/
│                                 selectById; команды oneTapCalibrate (T3.3.1) и sonifierToggle (T3.3.3);
│                                 navJson: проброс linkWarn/linkLost/rssiAge + region/walkBearing/walkDist
└─ src/test/java/com/example/lora_navigator/
   ├─ CoreMathTest.kt             RayFix, RssiCalibrationWizard, AzimuthEstimator,
   │                              GradientTracker, BlindLocator
   ├─ Scan360Test.kt              знак фазы, покрытия, weightCap, дедуп, carryover, счётчики
   ├─ SignalMathTest.kt           trueSignalDbm / noiseFloor / кламп SNR
   ├─ GoToTest.kt                 G1–G6/G9: приём позиций, sats-гейты, Δ-тест, кросс-валидация;
   │                              A: warn/lost/recover, quality=0 и rssiDb=null при lost,
   │                              запрет live-RF стрелки при lost, resetForNode
   ├─ LinkRegionTest.kt           B: приоритет региона gps>ray>spatial, гейт informative,
   │                              mirror-проброс, walkBearing/walkDist, resetForNode→регион пуст
   ├─ NavigatorEngineTest.kt      T1/T3/T4/T5: сырой S в градиент, пассивное окно, арбитраж,
   │                              immediateness, hysteresis источника, slew-limit
   ├─ SpatialLocatorTest.kt       T8: гейты, восстановление цели, кольцо
   ├─ SpatialLocatorV2Test.kt     T3.2: n из данных (лес/поле), теневой член, эллипс и совет,
   │                              зеркальная неоднозначность, границы облака
   ├─ SpatialLogTest.kt           T3.1: децимация с сектором курса, качество, prune при вставке
   ├─ SonifierTest.kt             T3.3.3: монотонность S→частота, клампы, паттерны, антидребезг
   └─ ExampleUnitTest.kt          шаблон (кандидат на удаление)

app/src/androidTest/java/com/example/lora_navigator/ExampleInstrumentedTest.kt  (шаблон)
Корень репозитория: DEBUG_GUIDE.md (online vs live, логи, кнопки), ARCHITECTURE.md,
patch_engine.py / patch_service.py (разовые патч-скрипты, в сборке не участвуют).
```

## Таблица модулей

| Модуль | Ответственность | Ключевой API | Зависит от |
|---|---|---|---|
| **mesh/LinkManager** | линк BLE/USB, node-db, `online` (last_heard 2 ч) vs `live` (наш приём 5 мин), авто-пинг 12 с, массовый опрос онлайн-узлов, janitor 60 с | `connect(identity, provider, label)`, `disconnect()`, `samples: SharedFlow<MeshSample>`, `allNodes`, `onlineNodes`, `ownNode`, `status`, `startPingLoop(nodeNum, periodSec)`, `stopPings()`, `pingAllNodes()` | SDK, MeshConvert, RadioTransports |
| **mesh/MeshConvert** | proto→домен; зашифрованные пакеты **не** отбрасываются (`portNum = 0`, живой RSSI); `rx_rssi != 0 && in −135..0`, `rx_snr != 0 && in ±20`, `hops = hop_start − hop_limit`, `packetId = p.id` | `toSample(MeshPacket)`, `toNode(NodeInfo)` | proto, PositionUtils |
| **mesh/MeshtasticBle** | BLE-скан станций-пеленгаторов, транспорт по advertisement/адресу, забондированные, проверка разрешений | `scan(): Flow<DiscoveredRadio>`, `transportOf()`, `transportByAddress()`, `bondedDevices()`, `hasScanPermissions()` | Android BT, SDK BLE |
| **mesh/MeshtasticUsb** | USB-порты, запрос runtime-разрешения, broadcast-receiver на выдачу | `listPorts()`, `allUsbDevices()`, `requestPermission()`, `openTransport()`, `registerPermissionReceiver()`, `permissionIntentFor()` | Android USB |
| **mesh/RadioTransports** | фабрики транспортов, кэш рекламных пакетов (TTL 60 с), автоподключение по bonded, устойчивость линка | `bleByAddress(addr)`, `cacheRadio()`, `recentBroadcastAddress()`, `usbSerial()`, `bondedBle()`, `BleCandidate` | SDK, MeshtasticBle/Usb |
| **core/SignalMath** | истинная мощность `S` (непрерывна на кроссовере), пол/чувствительность, пресеты | `trueSignalDbm(rssi, snr, snrFloorDb)`, `noiseFloorDbm(bw, nf)`, `sensitivityDbm()`, `LONG_FAST/MEDIUM_FAST/SHORT_FAST` | — |
| **core/RssiModel** | `RssiCalibration` (rssi1m/n/σ_r/isCalibrated, `predict`/`distanceFrom`, SATURATION −40, CLOSE −55); `RssiSmoother` (EMA по времени τ=15 с, maxAlpha 0.8); `GradientTracker` (МНК-плоскость по метрам, окно ≤40 сэмплов и ≤120 м базы, `reliable` при `|∇|·база ≥ 2σ_r`, `detectShadowDrop`, `sampleCount`, `sampleLevels`) | `RssiSmoother.step(x, tsMs)`, `GradientTracker.add/estimate(sigmaR)`, `Gradient(bearingDeg, gainDbPerM, baseM, deltaDb, reliable)` | Geo |
| **core/Odometer** | путь по GPS-фиксам; шаг `< minStepM (2.5)` игнорируется | `add(lat, lon, tsMs): Double`, `totalM`, `lastFixAtMs`, `reset()` | Geo |
| **core/Geo** | ENU/дистанция/азимут/углы | `distance`, `bearing`, `toENU`, `angleDiff`, `angularDistance`, `hypot` | — |
| **core/BeaconTracker** | валидация позиции маяка: `time != 0`, `source == LOCAL`, диапазон координат, clock-skew ≤300 с, `age ≤ MAX_USABLE_AGE_S (300)`; σ из `sats` (0 → 35 м, 1–3 → ∞) × stale-множитель + приватность `precision_bits`; причина отказа | `accept(pos, nowMs)`, `currentFix(nowMs)`, `rejectCurrent(reason)`, `reset()`, `lastRejectReason`, `lastPositionSource`, `beaconSigmaM()` | Models |
| **core/Scan360** | 8 бинов × 45°; **ведомый обход MOVE→ALIGN→HOLD** (`paced = true`, боевой путь); взвешенный МНК 3×3 косинусоиды `φ = atan2(B, A)`; gate HIGH/MEDIUM/LOW; пассивное окно (`collecting`, `windowStale` 20 м, авто-сброс 600 с); дедуп `packetId` в окне 3 с; насыщение-прокол + `satAbortN`; outlier-гейт по предсказанию модели; `carryover` бинов после abort; ETA | `start(nowMs, keepBins, paced)`, `onHeading`, `onPacket(rxMs, sDb, packetId)`, `tick(nowMs): Prompt?`, `finish()`, `abort(reason)`, `cancel()`, `startCollecting/stopCollecting`, `windowStale`, `filledBins()`, `sampleCountOf(bin)`, `inSaturationZone`, `hasCarryover`, `collectAnchorLat/Lon`, `solve3()` | Geo |
| **core/RayFix** | взвешенное пересечение лучей → координаты + эллипс σ; вырожденность при разносе `< 20°`; Tracker ≤6 лучей / ≤1 ч | `solve(rays, originLat, originLon)`, `Tracker.add/estimate/clear/size`, `bearingSigmaDeg`, `spreadDeg`, `baseLengthM`, `lastRejectReason` | Geo |
| **core/BlindLocator** | фазы `NEEDS_SCAN/FOLLOW_BEARING/GO_TO_FIX/CLOSE` + рекомендация азимута (скан conf > 0.3 > градиент), CLOSE при насыщении | `recommend(...)`, `bearingToFix(lat, lon, sol, evaluate)`, `preferScanOverGradient()`, `SCAN_MIN_CONFIDENCE` | RayFix, RssiModel |
| **core/SpatialLog** | журнал пространственных замеров `(t, lat, lon, heading, S)` + качество `(acc, ω, SNR)` (T3.1). Децимация по ключу `(cell10м E, cell10м N, сектор курса 45°)` в ENU от origin, ≤ `MAX_PER_KEY = 3` на ключ; при переполнении новая вытесняет ХУДШУЮ по `σ_i`, если сама лучше. Prune ПРИ ВСТАВКЕ: старше 30 мин или дальше 500 м от позиции новой. `snapshot()` отдаёт хронологию. `decimate = false` — прежнее кольцо | `add(entry)`, `snapshot()`, `size`, `clear()`, `Entry.sigmaEstimate(sigmaR)`, `Entry.headingBin45` | Geo |
| **core/SpatialLocator** | v2 (T3.2): для гипотезы `d_i = max(hypot, 5)`, `x_i = −10·log10(d_i)`, `c_i = cos(θ_i − φ_i)` → строка `[1, x, c]`, взвешенный МНК 3×3 → `[a, n, b]`; `n` свободен при `max_d/min_d ≥ 1.5` (иначе 3.0), `b` всегда (хват один) с ridge к 0 без курсового разнообразия ≥60°. Сетка грубая 50 м / 400 м → top-3 → уточнение 10 м / 60 м; облако по `R ≤ max(R_min·1.15, …)`, top-15…300; ковариация → полуоси + азимут большой оси; guard `major ≥ 0.75·радиус` → `informative = false`, σ = 300 м; 2-means → флаг ЗЕРКАЛО; совет вдоль большой оси `clamp(0.5·major, 30, 100)` м | `estimate(entries, n, searchRadiusM, sigmaR, estimateN): Fix?`, `Fix(lat, lon, sigmaM, usedPoints, baseSpreadM, n, shadowDb, majorAxisM, minorAxisM, majorAxisBearingDeg, cloudSize, bimodal, adviceM, adviceBearingDeg, adviceText, informative)` | Geo, SpatialLog |
| **core/AzimuthEstimator** | матрица → азимут: ось +Y (горизонтальный хват) / −Z (вертикальный «экраном к себе»); гистерезис `FLAT_LOW 0.65 / FLAT_HIGH 0.75` по `|R[8]|`; угловой EMA τ = 300 мс, reset при разрыве >1.5 с, приём без сглаживания при >90°; declination | `trueAzimuthHeld(matrix, absR8, decl, hold, nowMs, emaTauMs)`, `trueAzimuth()` (диагностика), `chooseFlatAxis()`, `smoothAzimuth()`, `flatAxisAzimuth()`, `verticalAxisAzimuth()`, `AxisHold` | — |
| **core/RssiCalibrationWizard** | точки → регрессия `rssi = rssi1m − 10·n·log10(d)`; `plausible` при `n ∈ 1.5..6`; план 10/30/100/300/800 м. T3.3.1: `OneTap` — «Я в 10 м от маяка, лицом к нему»: ≥ `ONE_TAP_MIN_PACKETS = 3` пакетов, медиана сырого S (не среднее), отсев при `S > ONE_TAP_SATURATION_DBM = −45`, `rssi1m = S_med + 10·n·log10(10)`; наклон `n` НЕ измеряется → источник `ONE_TAP`, Δ-тест не блокирует | `Point`, `Fit`, `fit(points)`, `OneTap.offer/medianS/result`, `OneTapResult`, `MIN_SAMPLES_PER_POINT`, `ONE_TAP_DIST_M`, `PLAN_DISTANCES_M` | — |
| **core/Sonifier** | T3.3.3: ЧИСТАЯ логика сонификации (экран на груди не виден на ходу). Нормировка S по −120…−40 дБм, логарифмический маппинг в 200…2000 Гц (монотонно к цели); паттерны молчание / нет сигнала / «доберите сектор» / «цель рядом» / треккинг; `stateKey` — антидребезг (квант 3 дБ) | `frequencyHz(sDb)`, `normalize(sDb)`, `patternFor(mode, sDb, scanRunning, binsFilled, binsTotal)`, `stateKey(...)`, `MIN_HZ/MAX_HZ/TOP_DBM/BOTTOM_DBM` | RssiModel |
| **core/Models** | контракты данных и снимок состояния | `MeshSample`, `MeshNode` (+`hexId`, `displayName`, `networkAgeSec`), `MeshPosition`, `OwnFix`, `NavState` (~55 полей), `NavMode`, `LocSource` | — |
| **core/NavigatorEngine** | FSM режимов, приём позиций до фильтров hops/RSSI, кросс-валидация G5, Δ-тест G4, арбитраж стрелки + `publishBearing` (гистерезис источника + EMA + slew), слепой арбитраж T4, градиент-лучи, интеграция Scan360 и SpatialLocator, advice с честными причинами | `onSample(s, nowMs)`, `onOwnFix(f)`, `setHeading(deg, fusionIsGame, accuracy)`, `scanOnHeading(ts, deg)`, `tick(nowMs)`, `startScan360/stopScan360`, `setBlindMode(on)`, `resetForNode()`, `state(): NavState`, `calibration`, `selectedNode`, `own/ownCoarse/ownDisplay`, `headingDeg`, `compassUntrusted`, `headingStale/Silent`, `rawS`, `relativeSector`, `scanRunning`, `scanPrompt`, `blindPhase`, + диагностика `*Debug` | весь core |
| **service/NavigatorService** | FGS `connectedDevice|location` (`START_STICKY`, `startForeground` из `onStartCommand`), GPS+retry 5 с, ticker 1 Гц (tick + watchdog позиции 45 с + pushUiState), `UiState`/`heading` flows, BLE-autoconnect по bonded, `BleConn.synced`, полевая калибровка | `selectNode`, `startScan360/stopScan360`, `setHeading`, `setCalibration`, `calibratePoint`, `connectBleByAddress`, `scanBle`, `listUsbPorts`, `connectUsb`, `disconnect`, `pingNow`, `pingAllNodes`, `uiState`, `heading`, `onBleResults/onUsbPorts`, `EXTRA_FGS_BT/EXTRA_FGS_LOCATION` | LinkManager, NavigatorEngine, transports |
| **ui/MainActivity** | `ROTATION_VECTOR` (fallback `GAME_ROTATION_VECTOR` с пометкой), `trueAzimuthHeld` + `AxisHold`, кэш `cachedDeclination`, `onAccuracyChanged`, permissions → старт FGS, WebView + `Bridge.cmd`, `selectById` (hex `!…` → decimal → имя узла), рейтинг heading 66 мс | `onSensorChanged`, `onAccuracyChanged`, `Bridge.cmd(command, arg)`, `buildStateJs/navJson`, `startNavigationService(btOk, locOk)` | Service, AzimuthEstimator |
| **assets/bridge.js + html** | рендер панелей 01–06 и компаса; `LN.onState` — единый писатель стрелки/полей; `LN.setNativeHeading`; список онлайн-узлов и счётчики; подсказки скана (`setScanHint`, `pad3`, `SCAN_ALIGN_DEG = 8`); гасит легаси `tick()/agent()` через `LN.nativeNav` | `cmd(c, a)`, `LN.onState(s)`, `LN.setNativeHeading(h)`, `LN.onBleResults(list)`, `LN.onUsbPorts(ports)`, `LN.setBearing/setTarget/setOwn` | MainActivity |
| **test/** | юнит-тесты ядра (190 тестов, зелёные) | CoreMathTest, Scan360Test, SignalMathTest, GoToTest, NavigatorEngineTest, SpatialLocatorTest, SpatialLocatorV2Test, SpatialLogTest, SonifierTest, OdometerTest, TxBudgetTest, SessionLogTest | core |

## Ключевые константы (шпаргалка)

| Где | Константа | Значение |
|---|---|---|
| RssiModel | `SATURATION_DBM` / `CLOSE_DBM` / `TIME_BASED_TAU_MS` | −40 / −55 дБм / 15 000 мс |
| NavigatorEngine | `GRADIENT_CONE_M`, `MAX_OWN_ACCURACY_M`, `CLOSE_HYSTERESIS_DB` | 250 м, 150 м, 4 дБ |
| NavigatorEngine | `GO_TO_SIGMA_M`, `CROSS_CHECK_MAX_M`, `DELTA_TOL_DB`, `DELTA_FAIL_MAX` | 100 м, 25 км, 15 дБ, 3 |
| NavigatorEngine | `GRADIENT_RAY_INTERVAL_MS`, `SPATIAL_FIX_INTERVAL_MS` | 30 000 / 30 000 мс |
| NavigatorEngine | `HEADING_STALE_MS`, `HEADING_SILENT_MS`, `SENSOR_ACCURACY_MIN` | 8 000 / 3 000 мс / 20 |
| NavigatorEngine | `SOURCE_SWITCH_STREAK`, `BEARING_EMA_ALPHA`, `BEARING_MAX_SLEW_DPS` | 2 тика, 0.35, 30 °/с |
| NavigatorEngine | `RAW_WINDOW`, `TREND_WINDOW`, `MIN_BINS_FOR_SECTOR` | 3, 6, 3 |
| Scan360 | `PASSIVE_DRIFT_M` | 20 м |
| Scan360.Config | `stalePacketMs`, `dedupWindowMs`, `runTimeoutMs`, `satAbortN`, `outlierDb` | 40 000 / 3 000 / 240 000 мс, 6, 8 дБ |
| Scan360.Config | `arrowSlewDegPerSec`, `alignTolDeg`, `holdTimeoutMs`, `collectMaxAgeMs` | 18 °/с, 20°, 60 000 / 600 000 мс |
| RayFix | `MIN_BASE_DEG` | 20° |
| BeaconTracker | `MAX_AGE_S`, `MAX_USABLE_AGE_S`, `CLOCK_SKEW_TOLERANCE_S` | 120 / 300 с, 300 с |
| SpatialLocator | `MIN_POINTS`, `MIN_BASE_M`, `DEFAULT_N` | 20, 50 м, 3.0 |
| SpatialLocator | `COARSE_STEP_M`/`FINE_STEP_M`/`FINE_RADIUS_M`, `MIN_D_M`, `MIN_DYN_RANGE`, `N_MIN..N_MAX` | 50/10 м, 60 м, 5 м, 1.5, 1.5…6.0 |
| SpatialLocator | `R_THRESH_K`, `CLOUD_DELTA_DB`, `MIN_CLOUD`/`MAX_CLOUD`, `UNINFORMATIVE_RATIO` | 1.15, 2 дБ, 15/300, 0.75 |
| SpatialLocator | `MIN_HEADING_SPREAD_DEG`, `B_MAX_DB`, `COVARIANCE_SCALE`, `ADVICE_MIN_M`/`ADVICE_MAX_M` | 60°, 15 дБ, 2.0, 30/100 м |
| SpatialLog | `MAX_POINTS`, `MAX_PER_KEY`, `CELL_M` | 500, 3, 10 м |
| SpatialLog | `PRUNE_AGE_MS`, `PRUNE_DISTANCE_M`, `QUALITY_SIGMA_R` | 30 мин, 500 м, 6 дБ |
| Sonifier | `MIN_HZ`/`MAX_HZ`, `TOP_DBM`/`BOTTOM_DBM` | 200/2000 Гц, −40/−120 дБм |
| RssiCalibrationWizard | `ONE_TAP_DIST_M`, `ONE_TAP_MIN_PACKETS`, `ONE_TAP_SATURATION_DBM` | 10 м, 3 пакета, −45 дБм |
| NavigatorEngine | `SOURCE_DIVERGENCE_DEG`, `SOURCE_DIVERGENCE_STREAK` | 45°, 3 тика (T3.3.2) |
| NavigatorEngine | `MOUNT_JUMP_DB`, `MOUNT_STILL_M`, `MOUNT_STILL_HEADING_DEG`, `MOUNT_WINDOW`, `MOUNT_JUMP_STREAK` | 6 дБ, 2 м, 10°, 5 замеров, 2 (T3.3.4) |
| LinkManager | `PING_PERIOD_S`, `PING_ALL_GAP_MS`, `ONLINE_WINDOW_SEC`, `LIVE_WINDOW_MS` | 12 с, 5 000 мс, 2 ч, 5 мин |
| NavigatorService | `GPS_RETRY_MS`, `POSITION_WATCHDOG_MS`, `AUTOCONNECT_RETRY_MS`, `BONDED_SCAN_WINDOW_MS` | 5 000 / 45 000 / 15 000 / 12 000 мс |
| MainActivity | `HEADING_MIN_INTERVAL_MS`, `COMPASS_LOG_INTERVAL_MS` | 66 мс (~15 Гц), 2 000 мс |

## Примечания

- **Пакеты тестов не совпадают с namespace**: исходники в `com.example.loranav`, тесты в
  `com.example.lora_navigator` (`app/src/test/java/com/example/lora_navigator/`). Работает,
  потому что тесты импортируют классы явно; при рефакторинге импортов не забыть про это.
- `NavApp.kt` намеренно пуст: Meshtastic SDK не требует Application-хуков, storage —
  `InMemoryStorageProvider` внутри `LinkManager`.
- `patch_engine.py` / `patch_service.py` в корне — разовые скрипты aplicации патчей,
  в Gradle-сборке не участвуют, можно удалять.
- `ExampleUnitTest.kt` и `ExampleInstrumentedTest.kt` — шаблоны Android Studio.
- Приложенный в диалоге `Scan360.kt` (`dwellMs` / `refineConfig` / пик-центроид) — **устарел**.
  Мастер в репозитории: ведомый обход `MOVE→ALIGN→HOLD` (`paced = true`) + `quickFit` (МНК 3×3)
  + пассивное окно, согласован с `NavigatorEngine.kt`.