/* bridge.js — прослойка HTML ↔ Kotlin (NavigatorService через @JavascriptInterface).
 * Подключается после основного скрипта lora-navigator.html, расширяет window.LN.
 * Работает только в WebView приложения (есть window.Android); в обычном браузере
 * страница остаётся автономным симулятором. */
(function () {
  if (!window.Android || !window.LN) return;

  function cmd(c, a) { try { Android.cmd(c, a || ''); } catch (e) { /* мост ещё не готов */ } }
  function $(id) { return document.getElementById(id); }

  var lastNodesSig = '';
  /* Список online-узлов показываем ТОЛЬКО после явного нажатия «ИСКАТЬ»/«BLE». */
  var searchStarted = false;
  /* Все узлы, известные пеленгатору (id -> {id, num, name, lat, lon}). */
  var knownNodes = {};

  /* ── Компактный список модулей в эфире (только online) ─────────────────── */

  function renderNodes(nodes) {
    var box = $('nodesLive');
    if (!box) return;
    var sig = nodes.map(function (n) { return n.id; }).join(',');
    if (sig === lastNodesSig) return;
    lastNodesSig = sig;
    box.innerHTML = '';
    if (!nodes.length) {
      box.innerHTML = '<span class="dim">в эфире никого не слышно — подойдите к узлу и нажмите ИСКАТЬ</span>';
      return;
    }
    nodes.forEach(function (n) {
      var b = document.createElement('button');
      b.textContent = (n.name || n.id) + (n.hasPos ? ' 📍' : '');
      b.title = n.id;
      /* Клик по узлу = «искать его»: ID в поле, список сворачивается */
      b.onclick = function () { selectNode(n); };
      box.appendChild(b);
    });
  }

  /* Показать список online-узлов — только если пользователь нажал поиск. */
  function maybeShowNodes(s) {
    var box = $('nodesLive');
    if (!box || !searchStarted) return;
    if (Array.isArray(s.nodes)) {
      box.style.display = 'flex';
      renderNodes(s.nodes);
    }
  }

  function selectNode(n) {
    var idField = $('nid');
    if (idField) idField.value = n.id;
    /* список сворачиваем, иначе экран вытягивается */
    var box = $('nodesLive');
    if (box) box.style.display = 'none';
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
    /* ser.textContent = 'Пеленгатор USB';
    ser.onclick = function () { cmd('listUsbPorts'); LN.status('ПОИСК USB-ПЕЛЕНГАТОРА…'); }; */
  }

  var row = ser && ser.parentNode;
  if (row) {
    var ble = document.createElement('button');
    ble.id = 'bleBtn';
    ble.textContent = 'BLE';
    ble.onclick = function () {
      searchStarted = true;
      cmd('scanBle');
      LN.status('ПОИСК УЗЛОВ В ЭФИРЕ…');
    };
    row.insertBefore(ble, ser.nextSibling);

    var s360 = document.createElement('button');
    s360.textContent = 'Скан 360°';
    s360.onclick = function () {
      cmd('scan360Start');
      LN.status('СКАН 360°: прижмите пеленгатор к груди и медленно повернитесь на 360° за 20–30 с');
    };
    row.appendChild(s360);
  }

  /* «ИСКАТЬ» (кнопка панели 02): показать живой список online-узлов.
     Нативный обработчик в lora-navigator.html уже вызывает pick(v) —
     сюда вешаем второй слушатель, не трогая оригинал. */
  var nset = $('nset');
  if (nset) {
    nset.addEventListener('click', function () {
      searchStarted = true;
      var box = $('nodesLive');
      if (box) box.style.display = 'flex';
      LN.status('ПОИСК УЗЛОВ В ЭФИРЕ…');
      cmd('scanBle');
    });
  }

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
    panel.innerHTML = '<span class="dim">нажмите ИСКАТЬ или BLE для поиска узлов в эфире</span>';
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

    /* Авто-BLE при первом показе НЕ запускаем: список только по кнопке. */

    /* Все узлы (для подстановки имени/координат при выборе) */
    if (Array.isArray(s.nodes)) {
      s.nodes.forEach(function (n) {
        if (n.num != null) knownNodes[n.num] = n;
      });
    }

    /* Живой список online-модулей — только после «ИСКАТЬ»/«BLE» */
    maybeShowNodes(s);

    if (s.heading != null) LN.setNativeHeading(s.heading);

    /* «Моя позиция»: только GPS/A-GPS телефона (ownPos) */
    var fix = s.ownPos;
    if (fix && fix.lat != null) LN.setOwn(fix.lat, fix.lon);

    /* Выбранный маяк — отражаем в поле ID */
    if (s.selected != null) {
      var sid = '!' + ('00000000' + s.selected.toString(16)).slice(-8);
      var idField = $('nid');
      if (idField && idField.value !== sid) idField.value = sid;
      if (LN.getSelected() !== sid) LN.pick(sid);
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

  /* Список станций из BLE-скана (панель 02) */
  LN.onBleResults = function (list) {
    var box = $('nodesLive');
    if (!box || !list || !list.length) {
      if (box && (!list || !list.length)) box.innerHTML = '<span class="dim">в эфире никого не слышно — подойдите к узлу и нажмите ИСКАТЬ</span>';
      return;
    }
    lastNodesSig = list.map(function (d) { return d.address; }).join(',');
    box.style.display = 'flex';
    box.innerHTML = '';
    list.forEach(function (d) {
      var b = document.createElement('button');
      b.textContent = (d.nodeName || d.name) + ' · ' + (d.rssi != null ? d.rssi + 'дБ' : '—');
      b.title = d.address;
      b.onclick = function () { cmd('connectBle', d.address); LN.status('ПОДКЛЮЧЕНИЕ BLE ' + d.address + '…'); };
      box.appendChild(b);
    });
  };
})();