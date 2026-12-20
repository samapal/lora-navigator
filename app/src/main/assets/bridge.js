/* bridge.js — прослойка HTML ↔ Kotlin (NavigatorService через @JavascriptInterface).
 * Подключается после основного скрипта lora-navigator.html, расширяет window.LN.
 * Работает только в WebView приложения (есть window.Android); в обычном браузере
 * страница остаётся автономным симулятором.
 *
 * Панель 02 «Модули в эфире» показывает ТОЛЬКО онлайн-узлы — тот же список, что
 * даёт фильтр «Онлайн» в приложении Meshtastic: online = last_heard из node-db
 * пеленгатора свежее 2 часов. Список приходит сразу после подключения, ждать
 * радио-пакетов не нужно. */
(function () {
  if (!window.Android || !window.LN) return;

  function cmd(c, a) { try { Android.cmd(c, a || ''); } catch (e) { /* мост ещё не готов */ } }
  function $(id) { return document.getElementById(id); }

  /* Список online-узлов показываем только по явному нажатию «ИСКАТЬ». */
  var listShown = false;
  /* Последнее состояние online-узлов от Kotlin (уже отсортировано нативно). */
  var onlineNodes = [];
  var nodesTotal = 0;
  /* Все узлы, известные пеленгатору (для подстановки имени/координат). */
  var knownNodes = {};
  /* Имя собственного узла пеленгатора — в приложении Meshtastic это тоже online-нода. */
  var ownName = null;
  /* Номер выбранного маяка (node num) — приходит из нативного движка. */
  var selectedNum = null;
  /* Последняя строка статуса линка: печатаем только при изменении, чтобы
     статус «МАЯК: … — иду по пеленгу» не затирался каждую секунду. */
  var lastConn = null;
  /* Диагностика компаса (adb logcat -s chromium / System.console): rssi/оценка
     дистанции из NavState печатаются только при заметном изменении, ≤1 строки в ~5 с.
     Если «прыжки» вернутся — по строкам видно, единственный ли писатель нативный
     движок (LNBridge) или снова полез легаси tick()/agent() из lora-navigator.html. */
  var lastDiagSig = '', diagN = 0;
  function navDiag(nav) {
    var sig = nav.mode + '|' + nav.rssi + '|est=' + (nav.rssiEst != null ? Math.round(nav.rssiEst) : '-') +
      '|dist=' + (nav.dist != null ? Math.round(nav.dist) : '-') + '|q=' + Number(nav.quality).toFixed(2);
    if (sig === lastDiagSig) return;
    lastDiagSig = sig;
    if (++diagN % 5 !== 1) return;
    console.log('LNBridge nav: ' + sig);
  }
  /* Скан 360°: всего бинов приходит из native (nav.scanBinsTotal): 8 бинов × 45°.
  Fallback 8 — только если поле ещё не пришло (REFINE-прогонов больше нет). */
  /* Допуск совпадения курса со стрелкой, ° — «пользователь встал на сектор». */
  var SCAN_ALIGN_DEG = 8;
  /* Последний азимут компаса: приходит лёгким потоком LN.setNativeHeading (15 Гц),
     нужен для команды «повернитесь / замерьте» в Скан-360°. */
  var lastHeadingDeg = null;
  var origSetNativeHeading = LN.setNativeHeading;
  LN.setNativeHeading = function (h) {
    lastHeadingDeg = h;
    if (origSetNativeHeading) origSetNativeHeading(h);
  };
  /** 57 → «057» — единый формат углов в подсказках. */
  function pad3(d) { return String(Math.round(d) % 360).padStart(3, '0'); }
  /* Выделенная строка подсказок режима 360°: отдельный colour, чтобы не терялась
     среди «НАВИГАТОР · …». Создаётся лениво под панелью 04. */
  function setScanHint(txt) {
    var el = $('scanHint');
    if (!el) return;
    if (!txt) { el.style.display = 'none'; el.textContent = ''; return; }
    el.style.display = 'block';
    el.textContent = txt;
  }
  /* Симуляторный список узлов отключён: панелью 02 владеет bridge.js. */
  LN.simNodes = true;
  /* 🔴 Единый источник истины для блоков 03/04 — нативный NavigatorEngine
     (NavState через LN.onState). Гасит легаси tick()/agent() в
     lora-navigator.html: они писали #dist/#dbm/#est/#scd/#sct/#ag своим
     EMA по сырому rssiHW без клампа и чередовались с нативными показаниями
     («уровень прыгает», «ПО СИГНАЛУ» в миллионы метров). */
  LN.nativeNav = true;

  /* 🔴 В WebView прячем браузерные кнопки, которые в рантайме не работают:
     «Датчик компаса» (азимут даёт нативный ROTATION_VECTOR), «Авто» и «ДЕМО»
     (симулятор движения/цели в браузере). Делается ЗДЕСЬ, а не в HTML: флаг
     LN.nativeNav ставится этим же файлом, который грузится после HTML-скрипта. */
  ['cmp', 'auto', 'demo'].forEach(function (id) {
    var b = $(id);
    if (b) b.style.display = 'none';
  });

  /* ── Форматы ───────────────────────────────────────────────────────────── */

  /** 75 → «1м», 3600 → «1ч», 90000 → «1д» — как «давно не слышали» в Meshtastic. */
  function fmtAge(sec) {
    if (sec == null) return 'никогда';
    if (sec < 60) return sec + 'с';
    if (sec < 3600) return Math.round(sec / 60) + 'м';
    if (sec < 86400) return Math.round(sec / 3600) + 'ч';
    return Math.round(sec / 86400) + 'д';
  }

  /* ── Список онлайн-модулей ─────────────────────────────────────────────── */

  function renderNodes() {
    var box = $('nodesLive');
    if (!box || !listShown) return;
    var sig = selectedNum + '|' + nodesTotal + '|' + onlineSig();
    if (sig === lastSig) return;
    lastSig = sig;
    box.innerHTML = '';

    /* Строка сброса: пока маяк выбран, у пользователя должна быть кнопка
       «stop пеленговать» — иначе он залипает на нём. */
    if (selectedNum != null) {
      var clr = document.createElement('button');
      clr.textContent = '✕ сбросить маяк ' + (knownNodes[selectedNum]?.name || ('!' + selectedNum.toString(16)));
      clr.title = 'Остановить пеленг и авто-пинги';
      clr.onclick = function () { clearBeacon(); };
      box.appendChild(clr);
    }

    var head = document.createElement('span');
    head.className = 'dim';
    var own = ownName ? 'пеленгатор ' + ownName + ' · ' : '';
    head.textContent = onlineNodes.length
      ? own + 'онлайн ' + onlineNodes.length +
        (nodesTotal > onlineNodes.length ? ' из ' + nodesTotal : '')
      : (nodesTotal ? own + 'в сети никого нет (всего узлов в базе: ' + nodesTotal + ')'
        : 'список загружается…');
    box.appendChild(head);

    onlineNodes.forEach(function (n) {
      var b = document.createElement('button');
      var bits = [n.name || n.id];
      if (n.rssi != null) bits.push(n.rssi + ' дБм');
      if (n.hops != null) bits.push('hop ' + n.hops);
      if (n.hasPos) bits.push('📍');
      if (n.live) bits.push('● слышу');
      bits.push(fmtAge(n.ageSec));
      b.textContent = bits.join(' · ');
      b.title = n.id + (n.live ? ' — пеленгуем по сигналу' : ' — слышен только сетью');
      /* Подсветка выбранного маяка: по номеру из натива либо по симуляторному sel */
      if (n.num === selectedNum || n.id === sel()) b.className = 'on';
      b.onclick = function () { selectNode(n); };
      box.appendChild(b);
    });
  }

  function onlineSig() {
    return onlineNodes.map(function (n) {
      return n.id + ':' + (n.rssi == null ? '-' : n.rssi) + ':' + (n.live ? 1 : 0) + ':' + (n.ageSec || 0);
    }).join(',');
  }

  function sel() { try { return LN.getSelected(); } catch (e) { return null; } }

  var lastSig = '';
  /* ── Выбор маяка ───────────────────────────────────────────────────────── */

  /** Остановить пеленг и авто-пинги (кнопка «✕ сбросить маяк»). */
  function clearBeacon() {
    cmd('clearNode');
    selectedNum = null;
    var f = $('nid');
    if (f) f.value = '';
    lastSig = '';
    renderNodes();
    LN.status('МАЯК СБРОШЕН — нажмите ИСКАТЬ и выберите модуль');
  }

  /** Ручной выбор маяка по ID из поля «ID искомого модуля» (кнопка «ВЫБРАТЬ»). */
  function pickFromField() {
    var el = $('nid');
    var v = el ? el.value.trim() : '';
    if (!v) { LN.status('ВВЕДИТЕ ID МОДУЛЯ: !ab12cd34 или имя узла'); return; }
    /* pick() разбирает ID в нативе (hex / decimal / имя) и сам шлёт selectNode */
    LN.pick(v);
    var known = null;
    onlineNodes.forEach(function (n) { if (n.id === v) known = n; });
    if (known) { selectedNum = known.num; lastSig = ''; renderNodes(); }
    LN.status('МАЯК ВЫБРАН ПО ВВЕДЁННОМУ ID: ' + v);
  }

  function selectNode(n) {
    /* Повторное нажатие на текущего маяка = сброс выбора (пеленг останавливается). */
    if (n.num != null && n.num === selectedNum) {
      clearBeacon();
      return;
    }
    var idField = $('nid');
    if (idField) idField.value = n.id;
    /* Список оставляем открытым: выбранный маяк подсвечивается в нём же. */
    selectedNum = n.num != null ? n.num : selectedNum;
    lastSig = '';
    /* нативный движок: выбрать маяк + авто-пинги */
    if (n.num != null) cmd('selectNode', String(n.num));
    /* Координаты из node-db — last-known (у узла без GNSS-лока они stale/manual).
       НЕ ставим их целью: достоверный фикс приходит из живых POSITION_APP-пакетов
       и отражается через nav.targetLat (кросс-валидирован с сигналом в движке).
       Узел с «no sats, no gps lock» больше не рисует fantomную ЦЕЛЬ в городах. */
    LN.status('МАЯК: ' + (n.name || n.id) + ' — иду по пеленгу');
  }

  /* ── Кнопки: нативные транспорты ───────────────────────────────────────── */

  var ser = $('ser');
  if (ser) {
    /* «Пеленгатор USB» отключён: работаем только по BLE.
       Код оставлен — раскомментировать и убрать display:none для включения. */
    ser.style.display = 'none';
  }

  var row = ser && ser.parentNode;
  /* Кнопка BLE: подсвечивается классом .on, пока линк до станции установлен */
  var bleBtn = null;
  if (row) {
    /* BLE — подключение к самой станции-пеленгатору (не к mesh-узлам). */
    var ble = document.createElement('button');
    ble.id = 'bleBtn';
    ble.textContent = 'BLE';
    ble.onclick = function () {
      cmd('scanBle');
      LN.status('ПОИСК СТАНЦИЙ В ЭФИРЕ…');
    };
    row.insertBefore(ble, ser.nextSibling);
    bleBtn = ble;

    /* Обновить список — активный опрос онлайн-узлов (requestPosition). */
    var refresh = document.createElement('button');
    refresh.textContent = 'Обновить';
    refresh.onclick = function () {
      cmd('pingAll');
      LN.status('ОПРАШИВАЮ ОНЛАЙН-УЗЛОВ…');
    };
    row.appendChild(refresh);

    var s360 = document.createElement('button');
    s360.id = 'scan360Btn';
    s360.textContent = 'Скан 360°';
    s360.onclick = function () {
      /* Toggle: во время скана кнопка становится «СТОП 360°» и гасит режим.
         Стрелку ведёт нативный Scan360 (nav.scanTargetBearing); подсказка
         темпа приходит динамически в #scanHint (см. onState). */
      if (s360.classList.contains('on')) {
        cmd('scan360Stop');
        s360.classList.remove('on');
        s360.textContent = 'Скан 360°';
        setScanHint('');
        LN.status('СКАН 360° ОСТАНОВЛЕН');
        return;
      }
      cmd('scan360Start');
      s360.classList.add('on');
      s360.textContent = 'СТОП 360°';
      LN.status('СКАН 360°: повернитесь по стрелке и ЗАМИРАЙТЕ — бин копится по принятым пакетам');
    };
    row.appendChild(s360);

    /* Подсказки режима 360° — отдельной выделенной строкой под панелью 03,
       чтобы не сливались с «НАВИГАТОР · …» в блоке компаса. */
    var scanHint = document.createElement('div');
    scanHint.id = 'scanHint';
    scanHint.style.cssText = 'width:100%;display:none;font-size:12px;text-align:center;' +
      'letter-spacing:.04em;margin-top:4px;padding:6px 8px;color:#2de05f;' +
      'border:1px solid #2a4a2a;background:#0a140a;white-space:pre-line';
    row.parentNode.insertBefore(scanHint, row.nextSibling);

    /* «ПОИСК БЕЗ КООРДИНАТ» → слепой режим нативного движка (азимут по сигналу/
       сканам, GPS маяка игнорируется). Браузерный blind-симулятор отключён. */
    var blindBtn = $('blind');
    if (blindBtn) {
      blindBtn.onclick = function () {
        cmd('blindToggle');
        LN.status('ПОИСК БЕЗ КООРДИНАТ: включите СКАН 360°, затем идите змейкой по стрелке — подсказки в блоке КОМПАС');
      };
    }

    /* T3.3: однотап-калибровка «Я в 10 М ОТ МАЯКА, ЛИЦОМ К НЕМУ».
       Не «У МАЯКА»: на 1 м S ≈ −30 дБм, SX1262 уже в насыщении (≈ −40 дБм),
       и rssi1m, снятый там, был бы мусором. 10 м — максимальная дистанция,
       которую пользователь называет уверенно (маяк видно, меряется шагами).
       Дальше нативный движок сам молчит 3 пакета, берёт медиану сырого S
       (отсев при S > −45 дБм) и пишет rssi1m = S_med + 10·n·log10(10). */
    var oneTapBtn = document.createElement('button');
    oneTapBtn.id = 'onetap';
    oneTapBtn.textContent = 'Я В 10 М ОТ МАЯКА';
    oneTapBtn.style.cssText = 'width:100%;margin-top:4px';
    var oneTapStarted = false;
    oneTapBtn.onclick = function () {
      if (!oneTapStarted) {
        cmd('oneTapCalibrate');
        oneTapStarted = true;
        oneTapBtn.textContent = 'СБОР 3 ПАКЕТОВ… (ОТМЕНА)';
        LN.status('ОДНОТАП-КАЛИБРОВКА: встаньте в 10 М от маяка, развернитесь к нему пеленгатором ' +
          '(прижат к груди, антенна вертикально) и не двигайтесь ~36 с');
      } else {
        cmd('oneTapCalibrate', '0');
        oneTapStarted = false;
        oneTapBtn.textContent = 'Я В 10 М ОТ МАЯКА';
        LN.status('ОДНОТАП-КАЛИБРОВКА: отменена');
      }
    };
    row.parentNode.insertBefore(oneTapBtn, row.nextSibling);

    /* T3.3.3: выключение сонификации кнопкой. По умолчанию ВКЛЮЧЕНА
       (ТЗ: приоритет повышен, экран на груди не виден — тон/вибро основной
       канал). Кнопка-переключатель «ЗВУК ВКЛ/ВЫКЛ», по образцу
       «Я В 10 М ОТ МАЯКА»: нативный код + cmd(...) в сервис. */
    var sonifierBtn = document.createElement('button');
    sonifierBtn.id = 'sonifierBtn';
    sonifierBtn.textContent = 'ЗВУК ВКЛ';
    sonifierBtn.classList.add('on');
    sonifierBtn.onclick = function () {
      cmd('sonifierToggle');
      /* Сервис вернёт актуальное состояние в toast; визуальный
         переключатель инвертируем локально — состояние toggle. */
      var on = !sonifierBtn.classList.contains('on');
      if (on) { sonifierBtn.classList.add('on'); sonifierBtn.textContent = 'ЗВУК ВКЛ'; }
      else { sonifierBtn.classList.remove('on'); sonifierBtn.textContent = 'ЗВУК ВЫКЛ'; }
      LN.status(on ? 'СОНИФИКАЦИЯ ВКЛ — тон/вибро по сигналу' : 'СОНИФИКАЦИЯ ВЫКЛ');
    };
    row.parentNode.insertBefore(sonifierBtn, oneTapBtn.nextSibling);

    /* T1.6: «Поделиться логом» — экспорт JSONL-лога сессии
       (нативный FileProvider + ACTION_SEND через Bridge.cmd). */
    var shareLogBtn = $('sharelog');
    if (shareLogBtn) {
      shareLogBtn.onclick = function () { cmd('shareLog'); };
    }

    /* Строка статуса BLE-линк под кнопками панели 03 «СВЯЗЬ И РЕЖИМЫ» */
    var bleInfo = document.createElement('div');
    bleInfo.id = 'bleInfo';
    bleInfo.className = 'dim';
    bleInfo.style.cssText = 'width:100%;font-size:11px;text-align:center;letter-spacing:.06em;margin-top:2px';
    bleInfo.textContent = 'BLE не подключён — нажмите BLE для поиска станции';
    row.parentNode.insertBefore(bleInfo, row.nextSibling);
  }

  /* Отражение BLE-линка: кнопка + строка под панелью 03.
     synced — узел пеленгатора синхронизирован с mesh (ownNode из node-db
     получен): имя/номер станции и размер базы узлов. */
  var lastBleSig = '';
  function updateBle(s) {
    if (!bleBtn) return;
    var b = s.ble;
    var sig = b ? (b.connected ? '1' + (b.label || '') + (b.synced ? '1' : '0') + (ownName || '') : '0') : 'x';
    if (sig === lastBleSig) return;
    lastBleSig = sig;
    var info = $('bleInfo');
    if (b && b.connected) {
      bleBtn.classList.add('on');
      var txt = 'ПОДКЛЮЧЕН К BLE: ' + (b.label || '—');
      if (b.synced) {
        txt += ' · ' + (ownName || 'узел mesh') + (nodesTotal ? ' · синхронизирован с mesh (' + nodesTotal + ' узлов)' : '');
      } else {
        txt += ' · ожидание синхронизации с mesh (node-db)…';
      }
      if (info) { info.textContent = txt; info.style.color = b.synced ? '#2de05f' : '#d9a13b'; }
    } else {
      bleBtn.classList.remove('on');
      if (info) { info.textContent = 'BLE не подключён — нажмите BLE для поиска станции'; info.style.color = ''; }
    }
  }

  /* «ИСКАТЬ» (панель 02): показать живой онлайн-список.
     Нативный обработчик в lora-navigator.html вызывает pick(v) при непустом поле,
     а при пустом зовёт LN.onSearchRequest() — сюда вешаем второй слушатель. */
  LN.onSearchRequest = function () {
    listShown = !listShown;
    var box = $('nodesLive');
    if (!box) return;
    if (!listShown) {
      box.style.display = 'none';
      LN.status('СПИСОК СКРЫТ');
      return;
    }
    box.style.display = 'flex';
    lastSig = '';
    renderNodes();
    if (!onlineNodes.length) LN.status('НЕТ ОНЛАЙН-УЗЛОВ — проверьте связь (кнопка BLE)');
    else LN.status('ОНЛАЙН-УЗЛОВ: ' + onlineNodes.length + (nodesTotal ? ' из ' + nodesTotal : ''));
  };

  /* ── «Моя позиция» отключена: координаты берутся из GPS/A-GPS телефона ──── */

  var gpsBtn = $('gps');
  if (gpsBtn) {
    /* Нативный GPS-фикс приходит сам через LN.setOwn (ownPos в состоянии);
       кнопка-переключатель веб-симулятора не нужна. */
    gpsBtn.style.display = 'none';
  }

  /* ── Панель 02: отдельный живой список (не ломает симулятор) ───────────── */

  var panel = $('nd');
  if (panel) {
    panel.innerHTML = '<span class="dim">подключитесь по BLE и нажмите ИСКАТЬ — ' +
      'здесь появятся модули, которые сейчас онлайн</span>';
    var live = document.createElement('div');
    live.id = 'nodesLive';
    live.className = 'row';
    live.style.display = 'none';
    panel.parentNode.insertBefore(live, panel.nextSibling);
  }

  /* «ВЫБРАТЬ» — единственный способ выбрать маяк по вручную введённому ID.
     «ИСКАТЬ» теперь занята списком онлайн-модулей, поэтому двойного смысла
     у кнопки больше нет (именно из-за него кнопка «переставала работать»). */
  var nidField = $('nid');
  if (nidField && nidField.parentNode) {
    var pickBtn = document.createElement('button');
    pickBtn.id = 'nidPick';
    pickBtn.textContent = 'Выбрать';
    pickBtn.onclick = function () { pickFromField(); };
    nidField.parentNode.insertBefore(pickBtn, $('nset'));
    /* Enter в поле = тот же выбор */
    nidField.addEventListener('keydown', function (e) { if (e.key === 'Enter') pickFromField(); });
  }

  /* ── Приём состояния от Kotlin ──────────────────────────────────────────── */

  function setScale(q, trend) {
    var scd = $('scd'), scm = $('scm'), sct = $('sct');
    if (!scd || q == null) return;
    scd.style.width = (100 - q * 100) + '%';
    scm.style.left = 'calc(' + (q * 100) + '% - 1px)';
    var col = q < .33 ? '#ff3030' : q < .66 ? '#ffd400' : '#2de05f';
    sct.style.color = col;
    sct.textContent = Math.round(q * 100) + '% ' +
      (trend === 'APPROACH' ? '▲ ПРИБЛИЖАЕТЕСЬ' : trend === 'RECEDE' ? '▼ УДАЛЯЕТЕСЬ' : '◆ СТАБИЛЬНО');
  }

  LN.onState = function (s) {
    if (!s) return;
    /* Статус линка — только при изменении: иначе он затирает сообщение
       «МАЯК: … — иду по пеленгу» каждую секунду (tick приходит часто). */
    if (s.connection && s.connection !== lastConn) {
      lastConn = s.connection;
      LN.status('ЛИНК: ' + s.connection);
    }

    /* Список онлайн-модулей приходит уже отсортированным нативно */
    if (Array.isArray(s.nodes)) {
      onlineNodes = s.nodes;
      onlineNodes.forEach(function (n) { if (n.num != null) knownNodes[n.num] = n; });
      renderNodes();
    }
    if (typeof s.nodesTotal === 'number') { nodesTotal = s.nodesTotal; renderNodes(); }
    if (s.ownName && s.ownName !== ownName) { ownName = s.ownName; lastSig = ''; renderNodes(); }

    /* Кнопка BLE и строка «Подключен к …» под панелью 03 */
    updateBle(s);

    if (s.heading != null) LN.setNativeHeading(s.heading);

    /* T1.7: отдельный бейдж состояния компаса — раньше статус жил только
       в advice/compassNote (простыня текста внизу) и на ходу его не видно.
       Приоритеты: калибровка → курс не меняется → компас молчит. */
    (function updateCompassBadge() {
      var b = document.getElementById("cmpbadge");
      if (!b) return;
      var txt = null;
      if (s.headingAccUnreliable || (s.compassUntrusted && !s.headingAccUnreliable && s.compassNote && s.compassNote.indexOf('НЕОТКАЛИБРОВАН') >= 0)) {
        txt = 'КОМПАС: калибруйте (восьмёрка)';
      } else if (s.compassNote && s.compassNote.indexOf('ЗАЛИП') >= 0) {
        txt = 'КУРС НЕ МЕНЯЕТСЯ';
      } else if (s.compassNote && (s.compassNote.indexOf('ОСТАНОВИЛСЯ') >= 0)) {
        txt = 'КОМПАС МОЛЧИТ';
      }
      if (txt) { b.textContent = txt; b.style.display = 'block'; }
      else { b.style.display = 'none'; }
    })();

    /* T3.3: бейдж РАСХОЖДЕНИЯ источников пеленга — на ходу (хват на груди)
       простыню advice внизу не видно, а идти по стрелке при разошедшихся
       каналах нельзя. Разнос > 45°, устойчиво 3 тика (нативный движок). */
    (function updateDivergenceBadge() {
      var b = document.getElementById("divbadge");
      if (!b) return;
      if (s.bearingDivergent) {
        var spread = s.bearingSpreadDeg != null ? Math.round(s.bearingSpreadDeg) : null;
        b.textContent = 'ПЕЛЕНГИ РАЗОШЛИСЬ' + (spread != null ? ' НА ' + spread + '°' : '') +
          ': ПОВТОРИТЕ СКАН С ДРУГОЙ ТОЧКИ';
        b.style.display = 'block';
      } else {
        b.style.display = 'none';
      }
    })();

    /* T3.3.4: бейдж КРЕПЛЕНИЯ — скачок уровня > 6 дБ без смены позиции (<2 м)
       и курса (<10°) при едином хвате физически невозможен: пеленгатор
       расшатался (крючок, антенна легла на тело). Подтверждено 2 замерами. */
    (function updateMountBadge() {
      var b = document.getElementById("mountbadge");
      if (!b) return;
      if (s.mountSuspect) {
        b.textContent = 'ПРОВЕРЬТЕ КРЕПЛЕНИЕ ПЕЛЕНГАТОРА';
        b.style.display = 'block';
      } else {
        b.style.display = 'none';
      }
    })();

    /* «Моя позиция»: только GPS/A-GPS телефона (ownPos) */
    var fix = s.ownPos;
    if (fix && fix.lat != null) LN.setOwn(fix.lat, fix.lon);

    /* Синхронизация выбранного маяка. ВАЖНО: только отражаем состояние.
       1) pick() (режим поиска, цели, пины) зовём ИСКЛЮЧИТЕЛЬНО по действию
          пользователя — иначе маяк из прошлой сессии «захватывался» сам;
       2) поле «ID искомого модуля» НЕ трогаем: сервис переживает свайп приложения
          из recents, и ежесекундная запись прошлой ноды в поле ломала кнопку
          ИСКАТЬ — пользователь очищал поле, натив возвращал номер обратно,
          и следующий клик уходил в pick(v) вместо показа списка. */
    if (s.selected != null) {
      if (s.selected !== selectedNum) {
        selectedNum = s.selected;
        lastSig = '';
        renderNodes();
        var known = knownNodes[s.selected];
        LN.status('В ЭФИРЕ ВЫБРАН МАЯК: ' + (known ? known.name : ('!' + selectedNum.toString(16))) +
          ' — нажмите ИСКАТЬ, чтобы сменить его');
      }
    } else if (selectedNum != null) {
      selectedNum = null;
      lastSig = '';
      renderNodes();
    }

    var nav = s.nav;
    if (!nav) return;
    navDiag(nav);

    /* Пеленг: нативный движок управляет стрелкой компаса */
    LN.setBearing(nav.bearing != null ? nav.bearing : null);

    /* Все показания компаса — ТОЛЬКО из нативного NavState (единый писатель #dbm).
       null → «—»: иначе старое значение зависало бы в DOM после потери сигнала. */
    $('dbm').textContent = nav.rssi != null ? String(Math.round(nav.rssi)) : '—';
    var dist = nav.dist != null ? nav.dist : null;
    var est = nav.rssiEst != null ? nav.rssiEst : null;
    $('dist').textContent = dist != null ? (dist < 15 ? '0' : String(Math.round(dist))) : '—';
    $('est').textContent = est != null ? (est < 15 ? '0' : String(Math.round(est))) : '—';
    setScale(nav.quality, nav.trend);

    /* Слепой поиск («ПОИСК БЕЗ КООРДИНАТ»): подсвечиваем кнопку и показываем
       фазу.Advice (nav.advice) уже содержит пошаговую инструкцию движка. */
    var blindBtn = $('blind');
    if (blindBtn) blindBtn.classList.toggle('on', !!nav.blindMode);

    /* Скан 360°: кнопка подсвечивается зелёным, пока скан идёт (раньше не
       подсвечивалась вовсе — пользователь не понимал, что режим активен).
       Подсказки режима — отдельным цветом (#scanHint), чтобы их было видно
       среди прочих строк блока КОМПАС. */
    var s360Btn = $('scan360Btn');
    var scanning = nav.scanPhase === 'RUNNING';
    if (s360Btn) {
      s360Btn.classList.toggle('on', scanning);
      s360Btn.textContent = scanning ? 'СТОП 360°' : 'Скан 360°';
    }
    var scanTxt = '';
    if (scanning) {
      /* Добор «стоп-и-смотри»: стрелка ведёт на целевой сектор
         (nav.scanTargetBearing). Bootstrap (target=null): свободногойте
         1–2 оборота — бины копятся по пакетам. Пользователь не должен
         угадывать, когда остановиться. */
      var tgtBrg = nav.scanTargetBearing != null ? Math.round(nav.scanTargetBearing) : null;
      var course = lastHeadingDeg;
      var aligned = tgtBrg != null && course != null &&
        Math.abs(((tgtBrg - course + 540) % 360) - 180) <= SCAN_ALIGN_DEG;
      var bins = nav.scanFilledBins || 0;
      /* Всего бинов — из native (8 при 45°/бин); знаменатель ФИКСИРОВАН
         на прогон, добор — отдельной строкой (не сменой знаменателя).
         fallback 8: поле могло не прийти в первом кадре прогона. */
      var binsTotal = nav.scanBinsTotal || 8;
      var hint;
      if (tgtBrg == null) {
        hint = 'СВОБОДНО СДЕЛАЙТЕ 1–2 ОБОРОТА — бины копятся по пакетам · ' + bins + '/' + binsTotal;
        scanTxt = '\nСКАН 360° ' + bins + '/' + binsTotal + ' бинов — свободный оборот';
      } else if (!aligned) {
        hint = '▶ ПОВЕРНИТЕСЬ НА ' + pad3(tgtBrg) + '° — совместите стрелку с треугольником сверху\n' +
          'Сбор: ' + bins + '/' + binsTotal + ' бинов · курс ' + (course != null ? pad3(Math.round(course)) + '°' : '—');
        scanTxt = '\nСКАН 360° ' + bins + '/' + binsTotal + ' бинов\nПОВЕРНИТЕСЬ НА ' +
          pad3(tgtBrg) + '° (сейчас ' + (course != null ? pad3(Math.round(course)) + '°' : '—') + ')';
      } else {
        hint = '⏸ ЗАМИРАЙТЕ — копим уровень в секторе ' + pad3(tgtBrg) + '°\n' +
          'Сбор: ' + bins + '/' + binsTotal + ' бинов';
        scanTxt = '\nЗАМИРАЙТЕ на ' + pad3(tgtBrg) + '° — копим уровень (' +
          bins + '/' + binsTotal + ' бинов)';
      }
      /* Диагностика под рукой: если бины не растут, сразу видно причину
         (нет сэмплов / нет азимута / копится сектор) без logcat. */
      if (nav.scanDiag) hint += '\n' + nav.scanDiag;
      setScanHint(hint);
    } else {
      if (nav.scanBearing != null) scanTxt = '\nПИК 360°: ' + Math.round(nav.scanBearing) + '°';
      setScanHint('');
    }
    /* Счётчики источников направления ОТДЕЛЬНО (T7). Формат плана:
       «градиент N/база M м · лучи K/6 (разнос D°) · бины X/8 · источник STR».
       Раньше «нав.бины 3/8» читалось как «программа копит всего 8 точек» —
       на деле это угловые бины пеленга, а направление ещё и по градиенту
       и по пересечению лучей. */
    var counters = [];
    if (nav.gradSamples) counters.push('градиент: ' + nav.gradSamples + '/база ' +
      Math.round(nav.gradBase || 0) + ' м' + (nav.gradientReliable ? ' ✓' : ''));
    if (nav.rayCount) counters.push('лучи: ' + nav.rayCount + '/6' +
      (nav.raySpread ? ' (разнос ' + Math.round(nav.raySpread) + '°)' : '') +
      (nav.raySigma != null ? ' (±' + Math.round(nav.raySigma) + 'м)' : ''));
    if (nav.passiveBins != null) counters.push('бины: ' + nav.passiveBins + '/' + (nav.scanBinsTotal || 8));
    if (nav.scanBinsFilled != null && nav.scanPhase === 'RUNNING') {
      /* P6: ведомый скан — счётчик бинов + режим + ETA + доворот. */
      var etaMin = nav.scanEtaMs ? Math.round(nav.scanEtaMs / 6000) / 10 : 0;
      var pace = '';
      if (nav.scanMoving) pace = ' · плавно за стрелкой';
      else if (nav.scanAlignErr) pace = ' · ДОВЕРНИТЕ (Δ' + Math.round(nav.scanAlignErr) + '°)';
      else pace = ' · стойте когда она стоит';
      counters.push('БИНЫ ' + nav.scanBinsFilled + '/' + (nav.scanBinsTotal || 8) +
        ' · осталось ~' + etaMin + ' мин' + pace);
    }
    /* Источник стрелки: видно, КЕМ сейчас ведётся пеленг (прозрачность T5/T7). */
    var srcNames = { 'scan-target': 'СТОП-И-СМОТРИ', 'nav': 'НАВИГАЦИЯ', 'blind': 'СЛЕПОЙ' };
    if (nav.bearingSource) counters.push('источник: ' + (srcNames[nav.bearingSource] || nav.bearingSource));

    /* Живой относительный сектор: φ модели − курс. Обновляется каждый кадр —
       при повороте на месте пакетов НЕТ, а «сзади → сбоку» должно смениться
       сразу. Раньше абсолютный φ не менялся и пользователь решал, что
       навигация игнорирует его поворот. */
    var relTxt = '';
    if (nav.relSector) {
      relTxt = '\nМАЯК: ' + nav.relSector +
        (nav.relBearing != null ? ' (' + pad3(Math.round(((nav.relBearing + 540) % 360) - 180)) + '° от курса)' : '') +
        ' · по бинам круга';
    }

    /* Сырой S рядом со сглаженным (T7): «S сырой X · сглаж Y (τ≈15 с)».
       Сглаженное живёт минуты (EMA по времени), сырое — момент приёма пакета.
       Сырой S обязан совпадать со списком «Модули в эфире» в пределах одного
       пакета — видно, фильтр врёт или сигнал таков. */
    var sigTxt = '';
    if (nav.rawS != null) {
      sigTxt = ' · S сырой ' + Math.round(nav.rawS) + ' дБм' +
        (nav.rawSAge != null ? ' (' + Math.round(nav.rawSAge / 1000) + 'с)' : '') +
        (nav.rssi != null ? ' · сглаж ' + Math.round(nav.rssi) + ' дБм' : '');
    }

    /* G8: строка диагностики GPS маяка — σ, возраст, sats, источник, пинг.
       Ответ на «почему GO_TO не включается» без logcat. */
    var gpsTxt = '';
    if (nav.posAge != null) {
      gpsTxt = '\nGPS маяка: σ±' + Math.round(nav.sigma != null ? nav.sigma : 0) + ' м' +
        ' · возраст ' + Math.round(nav.posAge) + ' с' +
        (nav.posSats != null ? ' · sats ' + nav.posSats : '') +
        (nav.posSource ? ' · source ' + nav.posSource : '') +
        (nav.posRxMs ? ' · пинг ' + Math.max(0, Math.round((Date.now() - nav.posRxMs) / 1000)) + ' с назад' : '');
    }
    if (nav.goToBlocked) gpsTxt += '\n⚠ GO_TO: ' + nav.goToBlocked;
    if (nav.beaconReject && nav.posAge == null) gpsTxt += '\n⚠ позиция маяка: ' + nav.beaconReject;
    if (nav.ownCoarseUsed) gpsTxt += '\n⚠ своя позиция грубая — точность ограничена';

    var ag = $('ag');
    if (ag) ag.textContent = 'НАВИГАТОР · ' + nav.mode +
      (nav.blindMode ? ' · ПОИСК БЕЗ КООРДИНАТ' : '') +
      (nav.sigma != null ? ' · σ=' + Math.round(nav.sigma) + 'м' : '') +
      /* Сглаженный уровень показывается ТОЛЬКО внутри sigTxt (иначе дубль
         при наличии сырого S): «S сырой X · сглаж Y». */
      (nav.rssi != null && nav.rawS == null ? ' · ' + Math.round(nav.rssi) + ' дБм' : '') + sigTxt +
      (counters.length ? '\n' + counters.join(' · ') : '') +
      (nav.compassNote ? '\n⚠ ' + nav.compassNote : '') +
      gpsTxt +
      relTxt +
      '\n' + (nav.advice || '') + scanTxt;

    if (nav.targetLat != null && nav.targetLon != null) LN.setTarget(nav.targetLat, nav.targetLon, true);
  };

  /* Список станций BLE — это станции-пеленгаторы, а не mesh-узлы: отдельная строка. */
  LN.onBleResults = function (list) {
    var box = $('nodesLive');
    if (!box) return;
    box.style.display = 'flex';
    box.innerHTML = '';
    if (!list || !list.length) {
      box.innerHTML = '<span class="dim">в эфире никого не слышно — включите Bluetooth и нажмите BLE</span>';
      return;
    }
    var head = document.createElement('span');
    head.className = 'dim';
    head.textContent = 'станции BLE (пеленгатор):';
    box.appendChild(head);
    list.forEach(function (d) {
      var b = document.createElement('button');
      b.textContent = (d.nodeName || d.name) + ' · ' + (d.rssi != null ? d.rssi + 'дБ' : '—');
      b.title = d.address;
      b.onclick = function () { cmd('connectBle', d.address); LN.status('ПОДКЛЮЧЕНИЕ BLE ' + d.address + '…'); };
      box.appendChild(b);
    });
  };
})();