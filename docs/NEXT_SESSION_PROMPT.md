# ПРОМПТ СЛЕДУЮЩЕЙ СЕССИИ (чистый контекст) — продолжить D1 «повышение качества карт»

Скопируй весь текст ниже в новую сессию с чистым контекстом.

---

РОЛЬ/КОНТЕКСТ: senior Android/Kotlin-инженер. Репо: lora-navigator, ветка main.
Источник правды: docs/DEM_SPEC.md (рев. 3.1). Прогресс: docs/DEM_PROGRESS.md —
ЧИТАЙ ЕГО ПЕРВЫМ ДЕЛОМ, особенно секцию «СЕССИЯ 2026-12-24: диагностика
«карта не подгружается» (D0→D1)».

УСТРОЙСТВО: Poco X3 Pro (Android 15), adb serial 680e238b, package com.example.loranav.debug.
СБОРКА: export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home";
export PATH="$JAVA_HOME/bin:$PATH"; ./gradlew :app:assembleDebug
ЮНИТ-ТЕСТЫ: ./gradlew :app:testDebugUnitTest  (3 предсуществующих падения
LinkLostAndRegionTest НЕ маскировать — файл чистый, 0 упоминаний DEM).
INSTRUMENTED: ./gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=<FQN>

ПЕРВЫМ ДЕЛОМ: сверь состояние с реальностью (не верь промпту на веру):
- git log --oneline -6  и  git status --porcelain
- adb -s 680e238b shell "run-as com.example.loranav.debug ls files/maps/"
- Логи grep по .kt/.js с Cyrillic на этой машине ловлько через `grep -a` (binary-detect),
  либо python3. Обычный grep молчит — это не «нет совпадений».

## ЧТО УЖЕ СДЕЛАНО (не переделывать)
Диагностика «после Фазы 6 карта не подгружается, виден только рельеф/топо» — ЗАКРЫТА.
Фаза D0 доказала (с ТЕСТА, не с desktop): H1 mock-GPS≈54 → авто-подхват D1 корректно
показал 54.094_38.232_9; H2 у 47.487_40.080_9 hasOsm=false, т.к. ВСЕ 3 зеркала Overpass
лежат (502/504/timeout с телефона); H3 кодовых регрессий нет. Симптом = ЧЕСТНАЯ деградация
от мёртвого Overpass, НЕ баг карты. Полный разбор — в DEM_PROGRESS.md.

Полевое наблюдение пользователя 2026-12-24: координаты «скачут» — предположительно помехи
GPS (РЭБ). Это НЕ регрессия кода. Перепроверить, когда помехи спадут.

## НЕЗАВЕРШЕНО — РАБОЧЕЕ ДЕРЕВО (не закоммичено, собирает):
1. app/src/main/assets/lora-navigator.html — D1-P2: бейдж `osmMissingBadge` в #info
   (условие `!off&&!d.noDem&&!hasOsm&&!A.topo` → «OSM-подложка отсутствует: Overpass
   недоступен — регион без улиц/зданий»). assembleDebug SUCCESSFUL. На устройстве НЕ проверен.
2. app/src/main/java/com/example/loranav/ui/MainActivity.kt — D1-P4: WebChromeClient →
   logcat-хук JS-консоли под BuildConfig.DEBUG (тег LN.WebConsole). Работает (им снят лог D0).
   Проверить: НЕТ персональных данных в logcat; строго под DEBUG. НЕ закоммичен.
3. docs/DEM_PROGRESS.md — секция диагностики (обнови по ходу).

## ЗАДАЧА НА СЕССИЮ (каждый пункт = ОТДЕЛЬНЫЙ коммит с доказательством):
П2. Завершить: собрать, задеплоить (adb install -r), mock-GPS=54 → старт → проверить,
    что у региона 54.094_38.232_9 в #info появился бейдж «OSM-подложка отсутствует…».
    Скриншот + строка лога LN.WebConsole. Затем commit html ОТДЕЛЬНО.
П4. Commit MainActivity.kt ОТДЕЛЬНО ( diagnostic-хук под DEBUG, без ПД в логе).
П1-приёмка B. mock-GPS=54, РУЧНОЙ выбор 47.487 в #mregion → перестройка БЕЗ перезапуска
    + пометка «GPS вне региона». Гард уже в коде (коммит 99b3e65). ВНИМАНИЕ: табы/<select>
    WebView плохо ловят adb-tap на этой прошивке — попроси пользователя тапнуть вручную
    и сними #info/#mstatus.
П3. Ограниченный ретрай OSM: при старте/открытии региона если hasDem && !hasOsm → ОДИН
    вежливый повтор докачки того же ключа (cancelAllWorkByTag(TAG_PUBLIC)+REPLACE), бэкофф
    ≥60с, НЕ чаще 1 раза за сессию; неудача → бейдж П2. Никаких циклов/долбёжки зеркал.
    Реализация в MapDownloader/MainActivity (enqueue уже есть: cancelAllWorkByTag+REPLACE).
Приёмка A/C/D/E (см. ТЗ в DEM_PROGRESS): A mock-GPS=47.4877,40.0806 → ≤5с «ОФЛАЙН-РЕГИОН
    47.487_40.080_9»; C авиарежим (cmd connectivity airplane-mode enable) → рендер готового
    региона, 0 внешних обращений; D тесты зелёные + assembleDebug + деплой; E отчёт
    «файл→изменение→чем проверено» + статус зеркал С ТЕЛЕФОНА с временем + что НЕ проверено.

## ЗАПРЕТЫ (жёстко):
- «Фикс» рендера/цепочки DEM/правила D1/зеркал/скобок OverpassQL — НЕ делать (D0: регрессий нет).
- Никаких новых источников (Яндекс/2GIS/Google, bulk OSM), VPN/прокси.
- НЕ трогать компас/BLE/FGS/NavigatorService.
- НЕ маскировать 3 предсуществующих LinkLostAndRegionTest.
- НЕ заявлять «исправлено» без скриншота ЖИВОЙ проверки на устройстве.
- После КАЖДОГО коммита обновлять docs/DEM_PROGRESS.md ([x]/остаток/следующий шаг/blockers).
- Контекст на исходе → остановись на границе подшага, закоммить годное, запиши точный остаток.

## ПОЛЕЗНЫЕ ФАКТЫ СЭКОНОМЯТ ВРЕМЯ:
- Регионы на устройстве сейчас: 47.487_40.080_9, 54.094_38.232_9 (hasOsm=false),
  54.094_38.234_9 (hasOsm=true).adb install -r ИНОГДА меняет UID и стирает files/maps —
  после установки ВСЕГДА проверяй `run-as … ls files/maps/`; если стёрло — перекачай регион.
- JS-консоль видна только через хук P4: `adb logcat -s LN.WebConsole` (пиши в файл, buffer
  вытесняется). Ключевые теги в логе: onRegionList / region found / RELOAD / maybeReloadForRegion.
- Overpass-зеркала лежат с серверов (не телефона): overpass-api.de=502, kumi=504,
  private.coffee=timeout. Проверяй заново С ТЕЛЕФОНА: adb shell "timeout 20 curl -sS -o /dev/null
  -w 'HTTP %{http_code} t=%{time_total}s' --connect-timeout 12 <URL>".
- DIAG_TARGETS в MapDownloader определён, но нигде не вызывается (мёртвый список).
- Побочный баг (отдельный, LOW): `Uncaught TypeError: LN.onDownloadProgress is not a function`
  на старте — bridge.js вызывает метод до определения; на рендер не влияет.