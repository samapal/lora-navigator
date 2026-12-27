# Архитектурный аудит: замечания к ARCHITECTURE.md и README.md

**Дата:** 27.12.2026
**Проект:** lora-navigator (Android, пеленгатор маяков Meshtastic)
**Проверено:** [`ARCHITECTURE.md`](ARCHITECTURE.md) (958 строк), [`README.md`](README.md) (226 строк), ключевые файлы кода
**Метод:** сверка каждого именованного константного утверждения документации с фактическим кодом (regex-поиск по `app/src/main/java/com/example/loranav`)

---

## Итоговая оценка

Документация в целом **высокого качества и в основном точна**: стек, DEM-константы, RF-математика, потокобезопасность и большая часть констант ядра сверились один-в-один. Однако найдено **1 критическое противоречие между документами**, **6 устаревших констант в ARCHITECTURE.md**, **1 существенный архитектурный пробел** и несколько дефектов гигиены.

| Категория | ARCHITECTURE.md | README.md |
|---|---|---|
| Стек технологий (§1) | ✅ сверено, точно | ✅ сверено, точно |
| DEM / офлайн-карты (§8.1) | ✅ сверено, точно | N/A |
| RF-математика (§6) | ✅ сверено, точно | N/A |
| Константы ядра (§4/§5) | ⚠️ 6 устарели | ✅ актуальны |
| Арбитраж стрелки (§4) | ❌ не описан HotCold | ✅ описан |
| Хват пеленгатора | ❌ противоречит коду | ❌ противоречит ARCHITECTURE |
| Технический долг (§9) | ⚠️ дубли блоков | N/A |
| Тесты (§10) | ⚠️ устаревшая инструкция | ⚠️ хрупкое утверждение |

---

## 🔴 P0 — Критические противоречия

### 1. Хват пеленгатора: три источника дают три разных ответа

| Источник | Что говорит |
|---|---|
| [`ARCHITECTURE.md`](ARCHITECTURE.md) | Блок «Единый хват»: **запрещает** вытянутую руку / горизонтальное положение, требует хват на груди, антенна вертикально |
| [`README.md`](README.md) | «держите телефон **горизонтально**» |
| [`NavigatorEngine.kt`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:3101) | `axisUntrusted -> "ТЕЛЕФОН НЕ ГОРИЗОНТАЛЬНО: держите телефон перед собой горизонтально (верхним торцом по направлению движения), антенна вертикально"` |

Дополнительно код сам себе противоречит: в [`NavigatorEngine.kt`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:765) mount-watchdog печатает «пеленгатор должен быть **прижат к груди** весь сеанс, антенна вертикально», а в advice ([строка 3101](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:3101), [3208](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:3208), [3234](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:3234), [3241](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:3241)) — «держите **горизонтально**».

**Почему это критично:** хват определяет, какая ось корпуса используется как пеленгующая (`+Y` плоский vs `−Z` вертикальный в [`AzimuthEstimator.kt`](app/src/main/java/com/example/loranav/core/AzimuthEstimator.kt)). Инструкции, разошедшиеся по трём местам, гарантированно дают систематический сдвиг азимута на 90° и делают mount-watchdog ([`NavigatorEngine.kt`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt:711)) бесполезным — он ловит скачки уровня, но не смену хвата, потому что сам «не знает», какой хват правильный.

**Требуется решение владельца продукта**, затем синхронизация всех трёх мест.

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

### Приоритет 1 — требует решения владельца продукта
1. **Определить единый стандарт хвата** (P0-1) и синхронизировать: ARCHITECTURE.md, README.md, 4 строки advice в [`NavigatorEngine.kt`](app/src/main/java/com/example/loranav/core/NavigatorEngine.kt), текст mount-watchdog.
2. **Задокументировать HotColdTracker** (P0-2): добавить в §2 (роль), §4 (позиция в цепочке приоритетов `ArrowMode`), §5 (контракты `feed`/`feedCell`/`bestCell`, инварианты DIST/TIME/CELL, порог 3.5/5.0 дБ, сетка 10 м, `CELL_MAX_AGE_MS`).

### Приоритет 2 — механические правки документации
3. Обновить в ARCHITECTURE.md: `LINK_WARN_MS`/`LINK_LOST_MS` → 90/120 с; `minSamplesPerBin` → default 2 / боевой 3 + `rxLatencyOffsetMs = 550`; гистерезис `AzimuthEstimator` → 1.15/600 мс/1.3 (устранить конфликт §4 vs §6); `SPATIAL_ARROW_SIGMA_M` → 120 м с пояснением разделения 120/300.
4. Удалить `MAX_JUMP_DEG` из §6, описать заменивший его механизм двухкадрового подтверждения.
5. Сверить `TRAIL_GAP_M` с [`bridge.js`](app/src/main/assets/bridge.js) и устранить противоречие 300 м vs 100 м.

### Приоритет 3 — гигиена
6. Удалить дубли блоков в §9.
7. Удалить инструкцию про `ExampleUnitTest.kt` из §10.
8. Убрать из документации подсчёт строк файлов и точное число тестов (или заменить на «>N», проверяемое в CI).
9. Удалить дублированный комментарий в [`app/build.gradle.kts`](app/build.gradle.kts:32).
10. Разобраться с [`app/src/main/proto/meshtastic/`](app/src/main/proto/meshtastic/): удалить мёртвые `.proto` либо добавить protobuf-плагин и переписать §11.

### Приоритет 4 — верификация
11. Запустить `./gradlew :app:testDebugUnitTest` и зафиксировать фактическое число тестов (для себя, не в документ).

---

**Аудит выполнил:** Roo, режим Architect