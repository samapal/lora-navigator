# Руководство по отладке: список онлайн-узлов и пеленг

## Как определяется «онлайн» (главное)

Онлайн-список строится **по `last_heard` из node-db** пеленгатора — тот же критерий,
что у фильтра «Онлайн» в приложении Meshtastic (`DEFAULT_ONLINE_THRESHOLD` = 2 часа).

Следствия:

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