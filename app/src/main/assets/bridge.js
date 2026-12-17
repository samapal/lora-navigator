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
    s360.textContent = 'Скан 360°';
    s360.onclick = function () {
      cmd('scan360Start');
      LN.status('СКАН 360°: прижмите пеленгатор к груди и медленно повернитесь на 360° за 20–30 с');
    };
    row.appendChild(s360);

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
  };

  /* ── Офлайн-регионы (панель 06, rev.4) ─────────────────────────────
   * Мост iframe ↔ parent ↔ Kotlin: addJavascriptInterface живёт в основном
   * фрейме — в map.html LN.* недоступен, всё идёт через postMessage.
   * Тест «команда из iframe доходит до Kotlin и обратно» — в Verification. */

  var PLANET_URL = 'https://build.protomaps.com/20251201.pmtiles'; // датированный иммутабельный билд
  var lastRegionSig = '';

  function frameCmd(obj) {
    var f = $('mapframe');
    if (f && f.contentWindow) { try { f.contentWindow.postMessage(obj, '*'); } catch (e) {} }
  }

  /* Команды для iframe-карты: init/setMe/addTarget/set3d */
  LN.mapInit = function (key) { frameCmd({ lnCmd: 'init', key: key }); };
  LN.mapAddTarget = function (lat, lon) { frameCmd({ lnCmd: 'addTarget', lat: lat, lon: lon }); };
  LN.mapSet3d = function (on) { frameCmd({ lnCmd: 'set3d', on: !!on }); };
  /* 🟡 троттлинг камеры: setMe приходит на 20 Гц, в iframe уйдёт ≤10 Гц
   * и только при смещении выше порога (второй фильтр — внутри map.html). */
  var lastSetMe = 0, lastMePos = null;
  LN.setMe = function (lat, lon, heading) {
    var now = Date.now();
    var moved = !lastMePos || Math.hypot(lat - lastMePos[0], lon - lastMePos[1]) > 5e-6; // ~0.5 м
    if (now - lastSetMe < 100 || !moved) return;
    lastSetMe = now; lastMePos = [lat, lon];
    frameCmd({ lnCmd: 'setMe', lat: lat, lon: lon, heading: heading });
  };

  /* Прогресс докачки: WorkInfo → LN.onDownloadProgress → панель 06 */
  LN.onDownloadProgress = function (p) {
    var el = $('rgprog');
    if (!el) return;
    if (p.state === 'RUNNING' || p.state === 'WORKING') {
      el.textContent = p.total > 0
        ? 'СКАЧИВАНИЕ: ' + p.done + '/' + p.total + (p.text ? ' · ' + p.text : '')
        : 'СКАЧИВАНИЕ… ' + (p.text || '');
    } else if (p.state === 'SUCCEEDED') {
      el.textContent = 'РЕГИОН ГОТОВ';
      cmd('regionList');
    } else if (p.state === 'FAILED') {
      el.textContent = 'ОШИБКА КАЧКИ — повторите';
    }
  };

  /* Список регионов (Kotlin → bridge): панель 06, home удалить нельзя */
  LN.regionList = function (list) {
    var box = $('saved');
    if (!box) return;
    var sig = (list || []).map(function (r) { return r.key + (r.ready ? '1' : '0'); }).join(',');
    if (sig === lastRegionSig) return;
    lastRegionSig = sig;
    box.innerHTML = '';
    if (!list || !list.length) {
      box.innerHTML = '<span class="dim">регионов нет — скачайте район заранее</span>';
      return;
    }
    list.forEach(function (r) {
      var b = document.createElement('button');
      b.textContent = r.key + (r.ready ? ' ✓' : ' …');
      if (r.fromAssets) { b.title = 'домашний регион (удаление заблокировано)'; }
      b.onclick = function () {
        if (r.ready) { LN.mapInit(r.key); LN.status('РЕГИОН: ' + r.key); }
      };
      box.appendChild(b);
      if (!r.fromAssets) {
        var d = document.createElement('button');
        d.textContent = '✕';
        d.title = 'удалить регион ' + r.key;
        d.onclick = function () { cmd('regionDelete', r.key); };
        box.appendChild(d);
      }
    });
  };

  /* «Скачать район»: координаты + размер → Bridge.downloadRegion */
  var preBtn = $('pre');
  if (preBtn) {
    preBtn.onclick = function () {
      var m = (($('rglat') && $('rglat').value) || '').match(/(-?\d+\.?\d*)\s*[,; ]\s*(-?\d+\.?\d*)/);
      var lat, lon;
      if (m) { lat = +m[1]; lon = +m[2]; }
      else if (LN.__me) { lat = LN.__me[0]; lon = LN.__me[1]; }
      else { LN.status('ВВЕДИТЕ КООРДИНАТЫ ЦЕНТРА РАЙОНА'); return; }
      var size = +(($('rg') && $('rg').value) || 9);
      cmd('downloadRegion', lat + ',' + lon + ',' + size + ',' + PLANET_URL);
      LN.status('ДОКАЧКА РЕГИОНА ' + lat.toFixed(3) + ',' + lon.toFixed(3) + ' (' + size + ' км)…');
    };
  }

  /* Инициализация карты после onState (home-first) */
  var mapKeyInited = null;
  var origOnState = LN.onState;
  LN.onState = function (s) {
    if (origOnState) origOnState(s);
    if (!s) return;
    if (s.ownPos && s.ownPos.lat != null) LN.__me = [s.ownPos.lat, s.ownPos.lon];
    if (mapKeyInited == null && s.regions) {
      var home = s.regions.filter(function (r) { return r.fromAssets && r.ready; })[0] ||
                 s.regions.filter(function (r) { return r.ready; })[0];
      if (home) { mapKeyInited = home.key; LN.mapInit(home.key); }
    }
    if (s.nav && s.nav.targetLat != null && s.nav.targetLon != null) {
      LN.mapAddTarget(s.nav.targetLat, s.nav.targetLon);
    }
  };

  /* WebGL2-fallback: iframe сообщает nowebgl2 → родитель скрывает его и
   * показывает свой canvas-рендер drawMap() (fallback в родителе, не в iframe) */
  window.addEventListener('message', function (ev) {
    var d = ev.data;
    if (!d || !d.lnMap) return;
    if (d.lnMap === 'nowebgl2') {
      var f = $('mapframe'), c = $('mv');
      if (f) f.style.display = 'none';
      if (c) c.style.display = 'block';
      LN.status('WEBGL2 НЕДОСТУПЕН — карта в fallback-режиме');
    } else if (d.lnMap === 'ready' && mapKeyInited) {
      LN.mapInit(mapKeyInited);
    }
  });

  /* Первый regionList — при загрузке */
  cmd('regionList');
})();