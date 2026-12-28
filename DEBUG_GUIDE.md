# Руководство по отладке: список онлайн-узлов и пеленг

## Как определяется «онлайн» (главное)

Онлайн-список строится **по `last_heard` из node-db** пеленгатора — тот же критерий,
что у фильтра «Онлайн» в приложении Meshtastic (`DEFAULT_ONLINE_THRESHOLD` = 2 часа).

## Почему маяк «захватывался» сам при запуске

`NavigatorService` — foreground-сервис с `START_STICKY`: он переживает закрытие и
пересоздание `MainActivity`, поэтому `engine.selectedNode` живёт дальше. Раньше
`bridge.js` при непустом `selected` не только заполнял поле ID, но и звал
`LN.pick(sid)` — а это включало режим поиска, цель и повторную отправку `selectNode`
в натив. Итог: при повторном открытии экрана маяк из прошлой сессии выбирался сам.
При холодном старте после force-stop `selectedNode == null` — ничего не выбирается.

Сейчас состояние только **отражается** (поле ID, подсветка, статус «ПРОДОЛЖАЮ ПЕЛЕНГ»);
режим поиска включается исключительно действием пользователя.

| Действие | Результат |
|---|---|
| Клик по узлу в списке | `selectNode <num>` — маяк выбран, авто-пинги раз в 12 с |
| Повторный клик по тому же узлу | `clearNode` → `selectNode(null)` — пеленг и пины остановлены |
| ID в поле + ИСКАТЬ | `selectById` (hex / decimal / имя узла) |

Следствия критерия онлайн:

* список доступен **сразу после handshake** (приходит `NodeChange.Snapshot`),
  ждать радио-пакетов не нужно;
* в списке все online-узлы сети, а не только те, кого слышит наш приёмник;
* в приложении Meshtastic «online» включает и саму станцию-пеленгатор, поэтому
  счётчик может быть на 1 больше: у нас она показывается в шапке как «пеленгатор X».

Пеленгование — отдельный признак **live**: пакет принят нашим радио
(`rx_rssi != null`, `hops == 0`, не MQTT). Только такие узлы годятся для пеленга
по уровню сигнала, у них в списке появляется RSSI и метка «● слышу».

| Признак | Источник | Где живёт |
|---|---|---|
| `online` | `NodeInfo.last_heard` из node-db | `LinkManager.rebuildOnline()` |
| `live` + RSSI/SNR | `MeshPacket.rx_rssi` / `rx_snr` | `LinkManager.liveRx` |
| `hops_away` | `NodeInfo.hops_away` | `MeshConvert.toNode()` |

## Константы (LinkManager.companion)

| Имя | Значение | Смысл |
|---|---|---|
| `ONLINE_WINDOW_SEC` | 2 часа | окно `last_heard` — как в приложении Meshtastic |
| `LIVE_WINDOW_MS` | 5 минут | сколько «свежим» считать приём нашим радио |
| `CLOCK_SKEW_TOLERANCE_SEC` | 15 минут | допуск: `last_heard` ставит пеленгатор своим часом |
| `PING_PERIOD_S` | 12 с | темп авто-пингов выбранного маяка (duty cycle) |

> [!NOTE]
> Константы `INIT_DELAY_MS` (15 с) и «окно online = 60 с по принятым пакетам»
> **удалены**. Именно из-за них список молчал ~20 секунд и показывал одну ноду.

## Как смотреть логи

```bash
adb logcat -s LinkManager        # онлайн-список, Snapshot, живые приёмы
adb logcat -s NavigatorService   # выбор маяка
adb logcat -s MainActivity       # разбор ID узла
```

Консоль WebView (кнопки, `LN.onState`): `chrome://inspect/#devices`.

### Что должно быть в логах сразу после подключения

```
D/LinkManager: 📋 Snapshot: 80 nodes from device node-db
D/LinkManager: 🔄 rebuildOnline: 1 online out of 80 nodes
D/LinkManager:    🏠 свой узел пеленгатора: HL-Home (в список маяков не входит)
D/LinkManager:    ✅ Half-life-2026 !ea47ecc9 last_heard=31с назад rssi=null hops_away=0 live=false pos=true
```

`rssi=null` здесь — это нормально: узел известен из node-db, но наше радио его
в этой сессии ещё не слышало. RSSI появляется после живого приёма:

```
D/LinkManager: 📡 Live: node=3930582217 rssi=-9 snr=6.25 hops=0 port=3
```

### Выбор маяка

```
D/MainActivity: ✅ Parsed hex 'ea47ecc9' -> 3930582217
D/NavigatorService: 🎯 selectedNode set to: 3930582217
```

## Кнопки панели «Связь и режимы»

| Кнопка | Что делает |
|---|---|
| **ИСКАТЬ** (пустое поле ID) | показать/скрыть список online-узлов |
| **ИСКАТЬ** (ID в поле) | выбрать этот узел маяком |
| **Обновить** | активный опрос `requestPosition` у online-узлов |
| **BLE** | скан Bluetooth-станций (это пеленгаторы, не mesh-узлы) |

> [!WARNING]
> `pingAllNodes()` опрашивает **только online-узлы**, а не всю node-db: рассылка
> `requestPosition` 200 узлам — это спам в эфир и часы под duty cycle (EU 868, 1%).

## Панель 02 в UI

Список ведёт `bridge.js` (переменная `onlineNodes`), нативный `nodeUI()` из
`lora-navigator.html` в WebView отключён флагом `LN.simNodes` — иначе кнопка
выбранного узла дублировалась в двух местах.

## Если список пуст

1. `Snapshot: 0 nodes` — handshake ещё не прошёл; подождать 5–10 с после подключения.
2. `Snapshot: 80 nodes`, но `0 online` — у всех узлов `last_heard` старше 2 часов:
   проверьте часы телефона и пеленгатора (окно считается по часам телефона).
3. Список есть, но без RSSI — узел слышен только сетью; для пеленга нужен прямой
   приём (`hops_away == 0`) и его нужно выбрать маяком, чтобы пошли авто-пинги.

## Офлайн-реплей сессии (SessionReplay)

Полевой лог сессии пишется в JSONL (`SessionLog`, кнопка **ПОДЕЛИТЬСЯ ЛОГОМ**).
[`SessionReplay.kt`](app/src/main/java/com/example/loranav/core/SessionReplay.kt) разбирает
его **без устройства и без телефона**: `parse(jsonl)` → список событий,
`simulate(jsonl, zonedArbiter)` → детерминированный прогон движка с оценкой стрелки на
каждом usable-пакете. Это единственный способ проверить правки арбитража стрелки на
**настоящих** данных, а не на синтетике.

### Где лежит эталонный лог

```
app/src/test/resources/replay/session-20261227-123436.jsonl.txt
```

> [!NOTE]
> Суффикс **`.txt`** — намеренный: `.gitignore` исключает `*.jsonl`, поэтому файл
> коммитится как `.txt`. Тест грузит его через classloader
> (`getResourceAsStream("replay/session-20261227-123436.jsonl.txt")`), так что путь
> в репозитории и путь в тесте совпадают.

### Как запустить

```bash
# Прогоняет эталонный лог, печатает таблицу метрик в stdout
# и пишет markdown-отчёт
./gradlew :app:testDebugUnitTest --tests "*SessionReplayTest*" --info

# Только парсинг (без прогона движка) — быстрее, для проверки формата
./gradlew :app:testDebugUnitTest --tests "*SessionReplayParseTest*"
```

Отчёт пишется в **`app/build/reports/replay.md`** (путь относительный к модулю `:app`,
не к корню репозитория — это частая причина «я не нашёл файл»).

### Что в отчёте

Таблица из **трёх колонок**: `field-log` (что реально записал телефон), `sim-legacy`
(реплей прежней цепочки) и `sim-v3` (реплей зонного арбитража). Метрики:

| Метрика | Смысл |
|---|---|
| Доля usable-пакетов со стрелкой | на «идущем» сегменте лога; цель для v3 ≥ 80 % |
| Отклонение в ZONE_GUIDE | угол стрелки vs направление на центр зоны; цель ≤ 30° на ≥ 90 % событий |
| Null-стрелка на CLOSE/FOUND | в поле было 10 из 10; цель для v3 — ноль |
| Смен источника / мин | отдельно всего и **только внутри ZONE_GUIDE** (цель ≤ 2) |
| Скачки bearing > 120° | между соседними usable-пакетами; v3 не хуже legacy |

> [!WARNING]
> **Ограничение реконструкции:** лучи (`RayFix`) и градиент в реплее **отсутствуют в обоих
> sim-прогонах** — лог не содержит достаточно данных для их восстановления. Поэтому
> `sim-legacy` и `sim-v3` сравниваются между собой, а не с абсолютом; допущение печатается
> в шапке отчёта.

### Как добавить свой лог

1. Скопируйте файл в `app/src/test/resources/replay/` с суффиксом `.txt`.
2. Укажите его имя в [`SessionReplayTest.kt`](app/src/test/java/com/example/lora_navigator/SessionReplayTest.kt)
   (строка с `getResourceAsStream`).
3. Запустите команду выше — таблица пересчитается на новых данных.

## Аварийный выключатель офлайн-карт (MapsFeature)

Карты работают всегда (сервер тайлов стартует безусловно в `MainActivity.onCreate`);
флаг `maps_enabled` в SharedPreferences (`maps_feature.xml`) — только аварийный
выключатель скачивания, без UI. Выключить на debug-сборке через run-as:

```bash
adb shell run-as com.example.loranav sh -c 'printf "%s" "<?xml version=\"1.0\" encoding=\"utf-8\" standalone=\"yes\"?><map><boolean name=\"maps_enabled\" value=\"false\" /></map>" > shared_prefs/maps_feature.xml'
```

Вернуть — та же команда с `value=\"true\"`; после изменения перезапустить
приложение. При `false`: `MapDownloader.doWork` отменяет загрузку регионов,
`downloadRegion` не ставит задачу (toast в UI); раздача уже скачанных регионов
локальным сервером продолжает работать.