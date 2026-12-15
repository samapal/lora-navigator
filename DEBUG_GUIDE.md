# Руководство по отладке проблем выбора узлов

## Добавленное логирование

### 1. LinkManager (tag: `LinkManager`)
- 📦 **Packet** — каждый принятый пакет с параметрами (node, hops, rssi, port)
- ⏭️ **Skipping** — пропущенные пакеты в первые 10 секунд
- ✅ **Marking online** — узлы, помеченные как онлайн
- 📋 **Snapshot** — загрузка node-db
- ➕/🔄/🔴/🗑️ **Node changes** — изменения узлов
- 🔄 **rebuildOnline** — пересчёт онлайн-списка с деталями

### 2. NavigatorService (tag: `NavigatorService`)
- 🎯 **selectNode** — вызов выбора узла с ID

### 3. MainActivity (tag: `MainActivity`)
- 🔍 **selectById** — парсинг ID узла (hex/decimal/name)
- ✅/❌ **Parsing results** — успешный/неудачный парсинг

### 4. HTML (консоль браузера)
- 🎯 **pick** — выбор узла в HTML
- 📤 **selectNode** — отправка команды в Android
- 🔍 **ИСКАТЬ** — нажатие кнопки «ИСКАТЬ»

## Как смотреть логи

### Android Logcat
```bash
# Все логи приложения
adb logcat | grep -E "(LinkManager|NavigatorService|MainActivity)"

# Только ошибки и предупреждения
adb logcat | grep -E "(W|E)/.*(LinkManager|NavigatorService|MainActivity)"

# Конкретный тег
adb logcat -s LinkManager
adb logcat -s NavigatorService
adb logcat -s MainActivity
```

### HTML консоль
1. Подключитесь к WebView через Chrome DevTools:
   ```
   chrome://inspect/#devices
   ```
2. Найдите ваше приложение и нажмите "inspect"
3. Откройте вкладку Console

## Ожидаемое поведение

### При выборе узла:
1. **HTML**: `🎯 pick: !ea47ecc9` → `📤 Sending selectNode to Android: !ea47ecc9`
2. **MainActivity**: `🔍 selectById: '!ea47ecc9'` → `🔍 Parsing hex: 'ea47ecc9'` → `✅ Parsed hex 'ea47ecc9' -> 3930090697`
3. **NavigatorService**: `🎯 selectNode: 3930090697` → `🎯 selectedNode set to: 3930090697`

### При загрузке node-db:
1. **LinkManager**: `📋 Snapshot received: 80 nodes, clearing lastHeardMs`
2. **LinkManager**: `📋 Loaded 80 nodes from snapshot`
3. **LinkManager**: `🔄 rebuildOnline: 0 online nodes out of 80 total`

### При получении реального пакета:
1. **LinkManager**: `📦 Packet: node=3930090697 hops=0 rssi=-85 port=3 afterDelay=true`
2. **LinkManager**: `✅ Marking online: node=3930090697`
3. **LinkManager**: `🔄 rebuildOnline: 1 online nodes out of 80 total`

## Проблема с конвертацией ID

### Было (Int):
- `!ea47ecc9` = 0xEA47ECC9 = 3,930,090,697 (не помещается в Int!)
- Переполнение → другое значение

### Стало (Long):
- `!ea47ecc9` = 3,930,090,697L ( помещается в Long)
- Правильная конвертация

## Проблема со списком узлов

### Причина:
1. После реконнекта SDK проигрывает сохранённую историю (replay)
2. Все узлы из node-db получают "свежее" время
3. Отображается вся база (80 узлов) вместо реально слышимых (2)

### Решение:
1. **Задержка 10 секунд** после подключения (`INIT_DELAY_MS = 10_000L`)
2. **Игнорирование всех пакетов** в первые 10 секунд
3. **Очистка lastHeardMs** при получении Snapshot

## Проверка исправлений

### 1. Выберите узел и проверьте логи:
```bash
adb logcat -s MainActivity | grep "selectById"
```
Должно быть: `✅ Parsed hex 'ea47ecc9' -> 3930090697`

### 2. Проверьте, что selectedNode правильный:
```bash
adb logcat -s NavigatorService | grep "selectNode"
```
Должно быть: `🎯 selectedNode set to: 3930090697`

### 3. Проверьте онлайн-список:
```bash
adb logcat -s LinkManager | grep "rebuildOnline"
```
Должно быть: `🔄 rebuildOnline: 2 online nodes out of 80 total` (или другое число реально слышимых)

### 4. Проверьте HTML консоль:
Должно быть:
```
🎯 pick: !ea47ecc9 nodes: [...]
📤 Sending selectNode to Android: !ea47ecc9
```

## Если проблема сохранится

### Возможные причины:
1. **Пакеты приходят до инициализации** — увеличьте `INIT_DELAY_MS`
2. **Snapshot приходит после пакетов** — проверьте порядок событий в логах
3. **HTML не синхронизируется** — проверьте консоль браузера

### Дополнительные шаги:
1. Сделайте скриншот логов при воспроизведении проблемы
2. Проверьте, какие пакеты приходят в первые 10 секунд
3. Проверьте, когда приходит Snapshot относительно пакетов