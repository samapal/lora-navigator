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
  /* Симуляторный список узлов отключён: панелью 02 владеет bridge.js. */
  LN.simNodes = true;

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
    var sig = nodesTotal + '|' + onlineSig();
    if (sig === lastSig) return;
    lastSig = sig;
    box.innerHTML = '';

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

  function selectNode(n) {
    /* Повторное нажатие на текущего маяка = сброс выбора (пеленг останавливается). */
    if (n.num != null && n.num === selectedNum) {
      cmd('clearNode');
      selectedNum = null;
      var idField = $('nid');
      if (idField) idField.value = '';
      lastSig = '';
      renderNodes();
      LN.status('МАЯК СБРОШЕН — выберите модуль в списке');
      return;
    }
    var idField2 = $('nid');
    if (idField2) idField2.value = n.id;
    /* Список оставляем открытым: выбранный маяк подсвечивается в нём же. */
    selectedNum = n.num != null ? n.num : selectedNum;
    lastSig = '';
    /* нативный движок: выбрать маяк + авто-пинги */
    if (n.num != null) cmd('selectNode', String(n.num));
    if (n.lat != null && n.lon != null) LN.setBearingTarget(n.lat, n.lon);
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

    /* Обновить список — активный опрос онлайн-узлов (requestPosition). */
    var refresh = document.createElement('button');
    refresh.textContent = 'Обновить';
    refresh.onclick = function () {
      cmd('pingAll');
      LN.status('ОПРАШИВАЮ ОНЛАЙН-УЗЛОВ…');
    };
    row.appendChild(refresh);

    var s360 = document.createElement('button');
    s360.textContent = 'Скан 360°';
    s360.onclick = function () {
      cmd('scan360Start');
      LN.status('СКАН 360°: прижмите пеленгатор к груди и медленно повернитесь на 360° за 20–30 с');
    };
    row.appendChild(s360);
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
    if (s.connection) LN.status('ЛИНК: ' + s.connection);

    /* Список онлайн-модулей приходит уже отсортированным нативно */
    if (Array.isArray(s.nodes)) {
      onlineNodes = s.nodes;
      onlineNodes.forEach(function (n) { if (n.num != null) knownNodes[n.num] = n; });
      renderNodes();
    }
    if (typeof s.nodesTotal === 'number') { nodesTotal = s.nodesTotal; renderNodes(); }
    if (s.ownName && s.ownName !== ownName) { ownName = s.ownName; lastSig = ''; renderNodes(); }

    if (s.heading != null) LN.setNativeHeading(s.heading);

    /* «Моя позиция»: только GPS/A-GPS телефона (ownPos) */
    var fix = s.ownPos;
    if (fix && fix.lat != null) LN.setOwn(fix.lat, fix.lon);

    /* Синхронизация выбранного маяка. ВАЖНО: только отражаем состояние.
       pick() (режим поиска, цели, пины) вызываем ИСКЛЮЧИТЕЛЬНО по действию
       пользователя: раньше здесь был LN.pick(sid), и это давало два бага —
       1) пока жив сервис (он переживает перезапуск Activity) маяк из прошлой
          сессии «захватывался» сам при каждом открытии экрана;
       2) pick() дублировал команду selectNode в натив второй раз. */
    if (s.selected != null) {
      if (s.selected !== selectedNum) {
        selectedNum = s.selected;
        lastSig = '';
        renderNodes();
        var known = knownNodes[s.selected];
        LN.status('ПРОДОЛЖАЮ ПЕЛЕНГ: ' + (known ? known.name : ('!' + selectedNum.toString(16))) +
          ' — чтобы сменить маяк, выберите модуль в списке');
      }
      var sid = '!' + ('00000000' + s.selected.toString(16)).slice(-8);
      var idField = $('nid');
      if (idField && idField.value !== sid) idField.value = sid;
    } else if (selectedNum != null) {
      selectedNum = null;
      lastSig = '';
      renderNodes();
    }

    var nav = s.nav;
    if (!nav) return;

    /* Пеленг: нативный движок управляет стрелкой компаса */
    LN.setBearing(nav.bearing != null ? nav.bearing : null);

    if (nav.rssi != null) $('dbm').textContent = Math.round(nav.rssi);
    var dist = nav.dist != null ? nav.dist : null;
    var est = nav.rssiEst != null ? nav.rssiEst : null;
    $('dist').textContent = dist != null ? (dist < 15 ? '0' : String(Math.round(dist))) : '—';
    $('est').textContent = est != null ? (est < 15 ? '0' : String(Math.round(est))) : '—';
    setScale(nav.quality, nav.trend);

    var scanTxt = '';
    if (nav.scanPhase === 'RUNNING') scanTxt = '\nСКАН 360°: ' + Math.round(nav.scanProgress) + '°';
    else if (nav.scanBearing != null) scanTxt = '\nПИК 360°: ' + Math.round(nav.scanBearing) + '°';
    var ag = $('ag');
    if (ag) ag.textContent = 'НАВИГАТОР · ' + nav.mode +
      (nav.sigma != null ? ' · σ=' + Math.round(nav.sigma) + 'м' : '') +
      (nav.rssi != null ? ' · ' + Math.round(nav.rssi) + ' дБм' : '') +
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