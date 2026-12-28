# Архитектурный аудит: замечания к ARCHITECTURE.md и README.md

**Дата:** 27.12.2026
**Проект:** lora-navigator (Android, пеленгатор маяков Meshtastic)
**Проверено:** [`ARCHITECTURE.md`](ARCHITECTURE.md) (958 строк), [`README.md`](README.md) (226 строк), ключевые файлы кода
**Метод:** сверка каждого именованного константного утверждения документации с фактическим кодом (regex-поиск по `app/src/main/java/com/example/loranav`)

---

## Итоговая оценка

qwДокументация в целом **высокого качества и в основном точна**: стек, DEM-константы, RF-математика, потокобезопасность и большая часть констант ядра сверились один-в-один. Однако найдено **1 критический дефект кода (рассинхрон подсказок хвата)**, **6 устаревших констант в ARCHITECTURE.md**, **1 существенный архитектурный пробел** и несколько дефектов гигиены.

> [!IMPORTANT]
> **Правка от 27.12.2026 (второй заход).** Первоначальный вывод пункта 1 был **неверен**:
> он утверждал, что «код сам себе противоречит» и что выбор оси хвата — открытый вопрос
> без правильного ответа. Полное чтение [`AzimuthEstimator.kt`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt)
> опровергло это: рантайм **однозначно** использует горизонтальный хват (+Y), а «грудные»
> подсказки — мёртвый текст. Правильная сторона выбрана, и она не «решение владельца
> продукта», а факт кода. Ниже пункт 1 переписан; добавлен пункт 14 о мёртвых тестах.
>
> **Методологический урок:** regex-поиск по константам не видит *достигаемости* кода.
> Функция может существовать, быть задокументированной и покрытой тестами — и не
> вызываться никогда. Вывод «как работает X» требует чтения тела функции, а не поиска
> её имени.

| Категория | ARCHITECTURE.md | README.md |
|---|---|---|
| Стек технологий (§1) | ✅ сверено, точно | ✅ сверено, точно |
| DEM / офлайн-карты (§8.1) | ✅ сверено, точно | N/A |
| RF-математика (§6) | ✅ сверено, точно | N/A |
| Константы ядра (§4/§5) | ⚠️ 6 устарели | ✅ актуальны |
| Арбитраж стрелки (§4) | ❌ не описан HotCold | ✅ описан |
| Хват пеленгатора | ⚠️ подсказки разошлись с кодом | ✅ совпадает с кодом |
| Мёртвый код компаса | ❌ описан как активный | N/A |
| Технический долг (§9) | ⚠️ дубли блоков | N/A |
| Тесты (§10) | ⚠️ устаревшая инструкция | ⚠️ хрупкое утверждение |

---

## 🔴 P0 — Критические противоречия

### 1. Хват пеленгатора: рантайм горизонтальный, пять подсказок устарели

**Что показывает код (после полного чтения [`AzimuthEstimator.kt`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt)):**

[`trueAzimuthHeld()`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:188)
**жёстко присваивает** `hold.flatAxis = true` и вызывает `flatAxisAzimuth()`
([`:203-211`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:203)).
Выбор оси не происходит вовсе: `projY`/`projZ` вычисляются и уходят только в
диагностику. [`chooseFlatAxisByProjection()`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:246)
помечен `@Deprecated("Always use +Y axis; … kept for test compatibility")` и из
рантайма не вызывается; [`verticalAxisAzimuth()`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:283)
(ось −Z) не вызывается нигде. [`AxisHold.gripOverride`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:427)
объявлен, но **не читается ни в одном рантайм-пути**.

**Вывод: рантайм однозначно горизонтальный (+Y).** Правильная сторона уже выбрана —
это не открытый вопрос.

| Источник | Что говорит | Статус |
|---|---|---|
| [`bridge.js:678`](app/src/main/assets/bridge.js:678) | «ХВАТ: ГОРИЗОНТАЛЬНЫЙ (+Y · верх телефона вперёд)» | ✅ совпадает с кодом |
| [`README.md`](README.md) | «держите телефон горизонтально» | ✅ совпадает с кодом |
| [`NavigatorEngine.kt:3101`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:3101), [`:3208`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:3208), [`:3234`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:3234), [`:3241`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:3241) | «держите телефон перед собой горизонтально» | ✅ совпадает с кодом |
| [`NavigatorEngine.kt:765`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:765) (mount-watchdog), [`:2208`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:2208) (divergence), [`:643`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:643) (однотап), [`RssiCalibrationWizard.kt:67`](app/src/main/java/com/example/loranav/core/RssiCalibrationWizard.kt:67), [`SpatialLocator.kt:56`](app/src/main/java/com/example/loranav/core/SpatialLocator.kt:56) | «**прижат к груди**, антенна вертикально» | ❌ **устарело** |

**Почему это критично — практическое следствие важнее самого текста.** Оператор,
following advice «прижат к груди», держит телефон вертикально. Азимут при этом
считается по оси +Y, которая в таком положении смотрит **вверх/вниз, а не на цель** —
пеленг уходит в систематический офсет.

И [`azimuthTrusted`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:209)
это НЕ поймает: он проверяет `projY ≥ MIN_AXIS_PROJECTION = 0.3`, а при вертикальном
телефоне `projY` остаётся большим (ось +Y по-прежнему горизонтальна в плоскости земли,
просто «смотрит» не туда). **Отказов датчика не будет — будет молчаливо неверный курс.**
Это худший класс дефекта: диагностика показывает здоровый компас.

**Требуется правка кода, а не решение продукта:** пять мест со словами «прижат к груди»
привести к горизонтальному хвату. Альтернатива (если грудной хват нужен как штатный
режим) — снять `@Deprecated` с `chooseFlatAxisByProjection` и снова вызывать его из
`trueAzimuthHeld`, но тогда правке подлежат [`bridge.js:678`](app/src/main/assets/bridge.js:678)
и [`README.md`](README.md).

---

### 14. Мёртвый код компаса описан как активный; тесты его покрывают

Следствие пункта 1, отдельный пункт, потому что это дефект **процесса**, а не текста.

В коде остались три механизма, которые не достижимы из рантайма:

| Механизм | Где | Статус |
|---|---|---|
| `chooseFlatAxisByProjection()` | [`AzimuthEstimator.kt:246`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:246) | `@Deprecated`, не вызывается |
| `verticalAxisAzimuth()` | [`AzimuthEstimator.kt:283`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:283) | не вызывается нигде |
| `AxisHold.gripOverride` | [`AzimuthEstimator.kt:427`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:427) | поле живое, не читается |

**Опасность:** [`CoreMathTest.kt`](app/src/test/java/com/example/lora_navigator/CoreMathTest.kt)
покрывает все три — «оба хвата», «проекционный выбор оси T1–T5», «property-тест 500
поворотов», «gripOverride», «болтанка 45°±10° 60 с → 0 смен оси». Тесты **зелёные** и
создают ложную уверенность: они проверяют поведение, которого в приложении нет.
Регрессия в реальном пути (ось +Y) тестами не защищена.

**Вторичный дефект — устаревшие KDoc внутри самого кода.** Они и были источником
ошибочных значений в [`ARCHITECTURE.md`](ARCHITECTURE.md):

| KDoc говорит | Константа на самом деле |
|---|---|
| [`:95`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:95) «1.7 ≈ тангаж <30° или >60°» | `STRONG_AXIS_RATIO = 1.3` ([`:97`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:97)) |
| [`:102`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:102) «до 2.5 с задержки на честной смене хвата» | `MIN_AXIS_HOLD_MS = 600L` ([`:105`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:105)) |
| [`:233`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:233) «порог (1.5, либо 1.15 при !magnetOk)» | `PROJECTION_HYSTERESIS = 1.15` ([`:78`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:78)) |

Документ не был произвольно неточен — он **добросовестно скопировал комментарии,
которые сами устарели**. Это объясняет, почему расхождение было таким устойчивым.

**Рекомендация:** удалить мёртвые механизмы вместе с их тестами, либо явно пометить
тесты как «покрывают legacy-путь, не рантайм». И поправить три KDoc-блока.

---

### 2. HotColdTracker отсутствует в описании арбитража стрелки

[`ARCHITECTURE.md`](ARCHITECTURE.md) §4 «Арбитраж стрелки» перечисляет приоритеты (1–6), в которых **нет** HotCold. Фактически же:

- [`NavigatorEngine.kt`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:28) — `var arrowMode: ArrowMode = ArrowMode.HOT_COLD` — режим **включён по умолчанию**;
- [`NavigatorEngine.kt`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:2523) — ветка `ArrowMode.HOT_COLD` в `updateBlind()` полностью переопределяет стрелку;
- [`NavigatorEngine.kt`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:2130) — `publishBearing(blindRaw, nowMs, sourceOverride = "hotcold")` идёт **без фолбэка** на `computeBearing`;
- [`NavigatorEngine.kt`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:2836) — в режиме FOUND цепочка приоритетов начинается с `hotColdTracker.bestCell()`;
- [`HotColdTracker.kt`](app/src/main/java/com/example/loranav/core/HotColdTracker.kt) — 373 строки, три режима (DIST / TIME / CELL), собственная сетка 10×10 м.

**Вывод:** это не «мелкий компонент», а **первичный источник стрелки в дефолтной конфигурации**. Отсутствует в:
- §2 (диаграмма слоёв) — файл упомянут, но роль не описана;
- §4 (арбитраж) — нет в цепочке приоритетов;
- §5 (контракты) — нет описания `feed()` / `feedCell()` / `bestCell()` и их инвариантов.

README при этом описывает режим корректно («ТЕПЛО/ХОЛОД … включён по умолчанию»). Расхождение между документами по **центральному** механизму — самый серьёзный содержательный пробел аудита.

---

## 🟠 P1 — Устаревшие константы в ARCHITECTURE.md

### 3. `LINK_WARN_MS` / `LINK_LOST_MS`

| | Значение |
|---|---|
| ARCHITECTURE.md §5 | `18 с` / `36 с` |
| [`NavigatorEngine.kt`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:3510) | `90_000L` / `120_000L` (90 с / 120 с) |
| README.md | 90 с / 120 с ✅ |

**ARCHITECTURE.md устарел в 5 раз.** README прав.

---

### 4. `Scan360.Config.minSamplesPerBin`

| | Значение |
|---|---|
| ARCHITECTURE.md §4/§5 | `2` |
| [`Scan360.kt`](app/src/main/java/com/example/loranav/core/Scan360.kt:72) | default `2` |
| [`NavigatorEngine.kt`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:48) | боевая конфигурация **переопределяет на `3`** |

Документация описывает default, а не то, что реально работает. Нужно указать оба значения и явно отметить боевой override. Там же не задокументирован `rxLatencyOffsetMs = 550L` ([строка 52](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:52)) — компенсация задержки T_air/2 + BLE, которая materially влияет на атрибуцию пакета в бин.

---

### 5. Гистерезис `AzimuthEstimator`

| | Значение |
|---|---|
| ARCHITECTURE.md §4 и таблица «Закрыто B5» | «порог ×1.5 + удержание 2.5 с + сильный разрыв ×1.7» |
| [`AzimuthEstimator.kt`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:73) | `PROJECTION_HYSTERESIS = 1.15`, `PROJECTION_HYSTERESIS_MAGNET_DEGRADED = 1.15`, `STRONG_AXIS_RATIO = 1.3`, `MIN_AXIS_HOLD_MS = 600L` |
| ARCHITECTURE.md §6 | 1.15 / 600 мс / 1.3 ✅ |

**Документация внутренне противоречива:** §4 и §6 дают разные числа для одного и того же механизма. §6 верен, §4 устарел.

---

### 6. `MAX_JUMP_DEG` описан как активное поведение

[`AzimuthEstimator.kt`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:121):

```kotlin
@Deprecated("B6: заменён подтверждением двумя кадрами")
const val MAX_JUMP_DEG = 90.0
```

ARCHITECTURE.md §6 описывает его как действующий механизм отсечения скачков. Механизм заменён на двухкадровое подтверждение — в документации об этом ни слова.

---

### 7. Spatial-гейт стрелки

| | Значение |
|---|---|
| ARCHITECTURE.md §4/§5 | `sigmaM ≤ 150 м` |
| [`NavigatorEngine.kt`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:3523) | `SPATIAL_ARROW_SIGMA_M = 120.0` |
| [`NavigatorEngine.kt`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:3520) | `SPATIAL_REGION_SIGMA_M = 300.0` (гейт **региона на карте**) |
| README.md | 120 м ✅ |

Важно: в коде **разведены два разных гейта** — 120 м для стрелки и 300 м для региона. ARCHITECTURE.md описывает только один (устаревший) и не объясняет разделение.

---

### 8. `TRAIL_GAP_M` — документация противоречит сама себе

- ARCHITECTURE.md §8.1: `300 м`
- ARCHITECTURE.md таблица «Закрыто 24.12»: «понижен до `100 м`»

Значение в [`bridge.js`](app/src/main/assets/bridge.js) **не проверено** (поиск не выполнен). Требуется сверка с кодом и устранение противоречия.

---

## 🟡 P2 — Дефекты гигиены документации

### 9. Дословное дублирование в §9 «Технический долг»

Строки ~792–806: два блока пунктов повторяются дословно:
- `Scan360.noteWindowPosition()`
- `Scan360.fitStable()/buildPrompt()/topupTarget()/isReadyAround()`

### 10. Устаревшая инструкция про `ExampleUnitTest.kt`

ARCHITECTURE.md §10: «шаблонный тест (удалить при первом реальном тест-плане)». В репозитории **30+ реальных тест-классов** — инструкция потеряла смысл.

### 11. Хрупкие утверждения: количество тестов и строки файлов

- «480 тестов зелёных» (ARCHITECTURE.md §1 и README) — не проверено, inherently хрупкое утверждение.
- ARCHITECTURE.md §2: `Scan360.kt — 1503 строки`; README: `Scan360.kt — 1570 строк`. **Документы противоречат друг другу.**
- Аналогично: `NavigatorEngine.kt — 3391 строка` (фактически 3728), `bridge.js — 2055`, `lora-navigator.html — 1081`.

**Рекомендация:** убрать подсчёт строк и точное число тестов из документации — они устаревают при каждом коммите.

---

## 🔵 P3 — Дефекты в коде (не документация)

### 12. Дословное дублирование комментария в Gradle

[`app/build.gradle.kts`](app/build.gradle.kts:32) — строки 32–49: один и тот же блок объяснения про `resValues`/`app_name` продублирован дважды.

### 13. Мёртвые Protobuf-исходники

ARCHITECTURE.md §11 утверждает, что генерация идёт из артефакта `org.meshtastic:protobufs` через BOM. Фактически в [`app/build.gradle.kts`](app/build.gradle.kts) **нет** protobuf-плагина и нет зависимости `org.meshtastic:protobufs`. Файлы в [`app/src/main/proto/meshtastic/`](app/src/main/proto/meshtastic/) (`mesh.proto`, `channel.proto`, `portnums.proto`) не используются сборкой.

**Требуется решение:** либо удалить `.proto` и исправить §11, либо добавить плагин и задокументировать реальную генерацию.

---

## Что сверилось и подтвердилось ✅

Чтобы аудит был сбалансированным — зафиксировано, что **большинство** утверждений точно:

- **Стек (§1):** AGP 9.5.0, Kotlin 2.5.0, coroutines 1.11.0, Meshtastic SDK 0.9.1, compileSdk 36, minSdk 26, targetSdk 35, JVM 17 — всё сверено с [`gradle/libs.versions.toml`](gradle/libs.versions.toml) и [`app/build.gradle.kts`](app/build.gradle.kts).
- **DEM (§8.1):** `DEFAULT_DEM_ZOOMS = 10..13`, `MAPTERHORN_MAX_ZOOM = 12`, `NATIVE_DEM_ZOOM = 13`, `MAX_TILES = 250` — сверено с [`TileStore.kt`](app/src/main/java/com/example/loranav/maps/TileStore.kt:303), [`DemRaster.kt`](app/src/main/java/com/example/loranav/maps/DemRaster.kt:245), [`MapDownloader.kt`](app/src/main/java/com/example/loranav/maps/MapDownloader.kt:935).
- **RF-математика (§6):** `SATURATION_DBM = −40`, `CLOSE_DBM = −55`, `TIME_BASED_TAU_MS = 15 с`, `maxAlpha = 0.8`, `RAW_WINDOW = 3`, `GRADIENT_CONE_M = 250`, `GO_TO_SIGMA_M = 100`, `SOURCE_SWITCH_STREAK = 5`, `BEARING_EMA_ALPHA = 0.35`, `BEARING_MAX_SLEW_DPS = 30`, `SOURCE_DIVERGENCE_DEG = 45`, `SOURCE_DIVERGENCE_STREAK = 3`, `MOUNT_JUMP_DB = 6`, `SENSOR_ACCURACY_MIN = 2`, `B_MAX_DB = 6`, `PARALLAX_MIN_RATIO = 0.15`, `MIN_POINTS = 20`, `MIN_BASE_M = 50`, `MIN_BASE_DEG = 20`, `SHADOW_AMP2_MIN_DB = 2.5`, `PASSIVE_DRIFT_M = 20`, `ANCHOR_SNAP_M = 50`, `SCAN_RESULT_MAX_AGE_MS = 600_000`, `HEADING_MIN_INTERVAL_MS = 66`, `POSITION_WATCHDOG_MS = 45_000`, `UI_PUSH_MIN_INTERVAL_MS = 500`, `BONDED_SCAN_WINDOW_MS = 12_000`, `CACHE_TTL_MS = 60_000`, `ONLINE_WINDOW_SEC = 2ч`, `LIVE_WINDOW_MS = 5 мин`, `CLOCK_SKEW_TOLERANCE_SEC = 15 мин`, `FROZEN_RECOVERY_COOLDOWN_MS = 30_000` — **все сверены один-в-один**.
- **Потокобезопасность (§7):** модель «всё на engine-thread», `NavigatorEngine` не thread-safe, единые писатели `publishBearing()` / `LN.setNativeHeading` / `trailPush()` — соответствует коду.
- **Чистота ядра (§1):** «core — чистый Kotlin, единственное исключение `android.util.Log`» — подтверждается `unitTests.isReturnDefaultValues = true` в [`app/build.gradle.kts`](app/build.gradle.kts).

---

## План исправлений

### Приоритет 1 — правки кода (решение продукта НЕ требуется)
1. **Устранить рассинхрон подсказок хвата** (P0-1). Рантайм горизонтальный (+Y) — это
   факт кода, а не выбор. Привести к нему пять устаревших мест:
   [`NavigatorEngine.kt:765`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:765),
   [`:2208`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:2208),
   [`:643`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:643),
   [`RssiCalibrationWizard.kt:67`](app/src/main/java/com/example/loranav/core/RssiCalibrationWizard.kt:67),
   [`SpatialLocator.kt:56`](app/src/main/java/com/example/loranav/core/SpatialLocator.kt:56).
   [`README.md`](README.md) и [`bridge.js:678`](app/src/main/assets/bridge.js:678) уже верны.
2. **Разобраться с мёртвым кодом компаса** (P1-14): удалить `chooseFlatAxisByProjection`,
   `verticalAxisAzimuth`, `gripOverride` вместе с их тестами — либо явно пометить тесты
   как «legacy-путь, не рантайм». Поправить три устаревших KDoc-блока
   ([`:95`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:95),
   [`:102`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:102),
   [`:233`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt:233)) — именно
   они были источником ошибочных чисел в документации.
3. **Задокументировать HotColdTracker** (P0-2): добавить в §2 (роль), §4 (позиция в цепочке приоритетов `ArrowMode`), §5 (контракты `feed`/`feedCell`/`bestCell`, инварианты DIST/TIME/CELL, порог 3.5/5.0 дБ, сетка 10 м, `CELL_MAX_AGE_MS`).

### Приоритет 2 — выполнено в ARCHITECTURE.md 27.12.2026 ✅
- ✅ `LINK_WARN_MS`/`LINK_LOST_MS` → 90/120 с.
- ✅ `minSamplesPerBin` → таблица default 2 / боевой 3 + `rxLatencyOffsetMs = 550`.
- ✅ Гистерезис `AzimuthEstimator` → 1.15/600 мс/1.3, конфликт §4 vs §6 устранён.
- ✅ `SPATIAL_ARROW_SIGMA_M` → 120 м с пояснением разделения 120/300.
- ✅ `MAX_JUMP_DEG` → описан заменивший его механизм B6 (двухкадровое подтверждение).
- ✅ `TRAIL_GAP_M` → расхождение runtime 100 м vs JVM-модель 300 м зафиксировано в §8.1
  как открытый дефект кода (решение пользователя: источник истины — `TrailLog.kt`).
- ✅ Дубли блоков в §9 удалены; подсчёт строк и «480 тестов» убраны.
- ✅ HotColdTracker + ArrowMode добавлены в §2/§4/§5; добавлены `ownFrozen`,
  цепочка FOUND, B6-блок.
- ✅ Раздел про хват переписан: рантайм односклоносторонне-горизонтальный,
  мёртвые механизмы помечены как история правок, а не как текущее поведение.

### Приоритет 3 — остаётся открытым
4. **`TRAIL_GAP_M`**: рантайм [`lora-navigator.html:114`](app/src/main/assets/lora-navigator.html:114)
   = 100 м, JVM-модель [`TrailLog.kt:24`](app/src/main/java/com/example/loranav/core/TrailLog.kt:24)
   = 300 м. Тесты проверяют 300 м, работает 100 м. Требуется явное решение: привести
   рантайм к 300 м или модель к 100 м.
5. Удалить дублированный комментарий в [`app/build.gradle.kts`](app/build.gradle.kts:32)
   (строки 32–49).
6. Разобраться с [`app/src/main/proto/meshtastic/`](app/src/main/proto/meshtastic/):
   `.proto` не компилируются; классы `org.meshtastic.proto.*` приходят транзитивно через
   BOM `org.meshtastic:sdk-bom:0.9.1` ([`gradle/libs.versions.toml:22`](gradle/libs.versions.toml:22)) —
   прямой зависимости на protobuf-артефакт в [`app/build.gradle.kts:88`](app/build.gradle.kts:88) нет.
   Удалить `.proto` как мёртвые либо добавить protobuf-плагин.
   ⚠️ Имя и версия конкретного protobuf-артефакта в репозитории не зафиксированы —
   видны только через `./gradlew :app:dependencies`.
7. [`ExampleUnitTest.kt`](app/src/test/java/com/example/lora_navigator/ExampleUnitTest.kt) —
   шаблонный тест при 30+ реальных классах. Кандидат на удаление.

### Приоритет 4 — верификация
8. Запустить `./gradlew :app:testDebugUnitTest` и убедиться, что удаление мёртвых
   тестов компаса (пункт 2) не ломает сборку.
9. **Добавить тесты на реальный путь оси +Y** — сейчас он не защищён (см. пункт 14):
   существующие тесты проверяют только `@Deprecated`-функции.

---

**Аудит выполнил:** Roo, режим Architect