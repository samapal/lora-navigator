/* bridge.js — прослойка HTML ↔ Kotlin (NavigatorService через @JavascriptInterface).
 * Подключается после основного скрипта lora-navigator.html, расширяет window.LN.
 * Работает только в WebView приложения (есть window.Android); в обычном браузере
 * страница остаётся автономным симулятором.
 *
 * Панель 01 «Модули в эфире» показывает ТОЛЬКО онлайн-узлы — тот же список, что
 * даёт фильтр «Онлайн» в приложении Meshtastic: online = last_heard из node-db
 * пеленгатора свежее 2 часов. Список приходит сразу после подключения, ждать
 * радио-пакетов не нужно. */
(function () {
  if (!window.Android || !window.LN) return;

  function cmd(c, a) { try { Android.cmd(c, a || ''); } catch (e) { /* мост ещё не готов */ } }
  function $(id) { return document.getElementById(id); }
  /* A4: монотонные часы (performance не везде определён — browser-fallback). */
  function nowMs() { return (typeof performance !== 'undefined' ? performance.now() : Date.now()); }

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
  /* A4: момент последнего приёма курса от 15-Гц потока (performance.now(), мс).
     null — ещё не приходил ни одного кадра. Нужен для fallback (1-Гц onState)
     и бейджа «КОМПАС: НЕТ ДАННЫХ». */
  var lastHeadingRxMs = null;
  var origSetNativeHeading = LN.setNativeHeading;
  LN.setNativeHeading = function (h) {
    lastHeadingDeg = h;
    lastHeadingRxMs = nowMs();
    if (origSetNativeHeading) origSetNativeHeading(h);
  };
  /** 57 → «057» — единый формат углов в подсказках. */
  function pad3(d) { return String(Math.round(d) % 360).padStart(3, '0'); }
  /* Выделенная строка подсказок режима 360°: отдельный colour, чтобы не терялась
     среди «НАВИГАТОР · …». Создаётся лениво под панелью 03. */
  function setScanHint(txt) {
    var el = $('scanHint');
    if (!el) return;
    if (!txt) { el.style.display = 'none'; el.textContent = ''; return; }
    el.style.display = 'block';
    el.textContent = txt;
  }
  /* Полевое: запрос старта скана отправлен, но native мог его отклонить
     (компас/насыщение). true пока ждём confirm scanPhase=RUNNING; сбрасывается
     в syncScanUi по факту RUNNING или по scanAbortReason. */
  var scanStartPending = false;
  var scanRunningToastShown = false;
  var lastAbortSeen = null;
  /* v5.5 (ФИКС 3): edge-detect перехода RUNNING → не-RUNNING для честного
     итога скана в статусе (один тост на прогон). */
  var lastScanPhase = null;
  var scanDoneSeen = false;
  /* Единственный писатель состояния кнопки СКАН 360°: кнопка и подсказка
     следуют за ФАКТИЧЕСКИМ scanPhase native, а не за кликом. Отказ движка
     (scanAbortReason при scanPhase!=RUNNING) показываем явно — раньше режим
     выглядел включённым, стрелка не вела, и причина терялась в advice. */
  function syncScanUi(nav) {
    var b = $('modeScan360');
    var scanning = nav.scanPhase === 'RUNNING';
    if (scanning) {
      scanStartPending = false;
      lastAbortSeen = null;
    } else if (scanStartPending && nav.scanAbortReason && nav.scanAbortReason !== lastAbortSeen) {
      lastAbortSeen = nav.scanAbortReason;
      scanStartPending = false;
    }
    if (b) {
      b.classList.toggle('scanning', scanning);
    }
    return scanning;
  }
  /* Симуляторный список узлов отключён: панелью 01 владеет bridge.js. */
  LN.simNodes = true;
  /* 🔴 Единый источник истины для блоков 02/03 — нативный NavigatorEngine
     (NavState через LN.onState). Гасит легаси tick()/agent() в
     lora-navigator.html: они писали #dist/#dbm/#est/#scd/#sct/#ag своим
     EMA по сырому rssiHW без клампа и чередовались с нативными показаниями
     («уровень прыгает», «ПО СИГНАЛУ» в миллионы метров). */
  LN.nativeNav = true;

  /* ── Задача B: область вероятности и «куда идти» — ЕДИНСТВЕННЫЙ писатель ──
     Нативный NavState (s.nav.region / s.nav.walkBearing+walkDist) →
     LN._region / LN._walk; рисует их html drawMap() ПРОЕЦИРОВАННЫМИ
     через G() ПОСЛЕ рельефа, чтобы ложилось на 3D-карту. Никаких других
     писателей быть не должно (LN.nativeNav). */
  LN.setRegion = function (region) { LN._region = region || null; };
  LN.setWalkLine = function (bearingDeg, distM) {
    LN._walk = (bearingDeg != null && distM != null) ? { bearing: bearingDeg, dist: distM } : null;
  };

  /* ── Block C: слои карты (переключатели в панели 04) ──────────────────────
     Тепловой трек / Зона Spatial / Лучи. Значения переживают перерисовку;
     drawMap (lora-navigator.html) читает их как LN._layer*.
     По умолчанию: трек и зона включены, лучи выключены (лучи вырождены чаще,
     чем полезны в поле). */
  LN._layerTrail = true;
  LN._layerRegion = true;
  LN._layerRays = false;

  /** Цвет точки теплового трека по уровню S: −115 дБм (красный) → −85 (жёлтый)
   *  → −50 (ярко-зелёный). Линейная интерполяция в двух сегментах. */
  function heatColor(sDb) {
    if (sDb == null) return '#4a7fd8';
    var stops = [[-115, [220, 40, 40]], [-85, [230, 200, 40]], [-50, [60, 255, 90]]];
    if (sDb <= stops[0][0]) return 'rgb(' + stops[0][1].join(',') + ')';
    if (sDb >= stops[2][0]) return 'rgb(' + stops[2][1].join(',') + ')';
    for (var i = 0; i < stops.length - 1; i++) {
      if (sDb >= stops[i][0] && sDb <= stops[i + 1][0]) {
        var t = (sDb - stops[i][0]) / (stops[i + 1][0] - stops[i][0]);
        var a = stops[i][1], b = stops[i + 1][1];
        return 'rgb(' + Math.round(a[0] + t * (b[0] - a[0])) + ',' +
          Math.round(a[1] + t * (b[1] - a[1])) + ',' +
          Math.round(a[2] + t * (b[2] - a[2])) + ')';
      }
    }
    return '#4a7fd8';
  }
  LN.heatColor = heatColor;

  /* ── Arrow Mode and Layer Toggle functions ─────────────────────────────── */
  LN.setArrowMode = function(mode) {
    /* v5.4 FIX 2.2: повторный клик по SCAN_360 (или клик, когда скан уже
       идёт) — выход: переключаемся на HOT_COLD и НЕ шлём scan360Start.
       Фактический выход подтверждается нативным scanPhase != RUNNING. */
    if (mode === 'SCAN_360' && (LN._arrowMode === 'SCAN_360' || LN._scanRunning)) {
      LN.setArrowMode('HOT_COLD');
      return;
    }
    cmd('arrowMode', mode);
    // Update button states
    var modes = ['modeHotCold', 'modeScan360', 'modeAuto'];
    modes.forEach(function(id) {
      var btn = $(id);
      if (btn) btn.classList.remove('on');
    });
    var activeBtn = $(mode === 'HOT_COLD' ? 'modeHotCold' : mode === 'SCAN_360' ? 'modeScan360' : 'modeAuto');
    if (activeBtn) activeBtn.classList.add('on');
    // When switching to SCAN_360, auto-start scan if not already scanning
    if (mode === 'SCAN_360') {
      var s360Btn = $('modeScan360');
      if (s360Btn && !s360Btn.classList.contains('scanning')) {
        cmd('scan360Start');
      }
    }
  };

  LN.toggleLayer = function(layer) {
    if (layer === 'trail') {
      LN._layerTrail = !LN._layerTrail;
      var btn = $('btnLayerTrail');
      if (btn) {
        btn.classList.toggle('on', LN._layerTrail);
        btn.textContent = LN._layerTrail ? 'ТРЕК: ВКЛ' : 'ТРЕК: ВЫКЛ';
      }
    } else if (layer === 'region') {
      LN._layerRegion = !LN._layerRegion;
      var btn = $('btnLayerRegion');
      if (btn) {
        btn.classList.toggle('on', LN._layerRegion);
        btn.textContent = LN._layerRegion ? 'ЗОНА SPATIAL: ВКЛ' : 'ЗОНА SPATIAL: ВЫКЛ';
      }
    } else if (layer === 'rays') {
      LN._layerRays = !LN._layerRays;
      var btn = $('btnLayerRays');
      if (btn) {
        btn.classList.toggle('on', LN._layerRays);
        btn.textContent = LN._layerRays ? 'ЛУЧИ: ВКЛ' : 'ЛУЧИ: ВЫКЛ';
      }
    }
  };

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
  /* v5.8.1 S1: lastIsUsb — модульная переменная актуального транспорта,
     обновляется в updateBle; bleBtn читает её при клике. */
  var lastIsUsb = false;
  if (ser) {
    ser.style.display = '';
    ser.onclick = function () { cmd('switchTransport', 'USB'); };
  }

  /* Симуляторный браузерный движок ИИ отключён: нативный движок ведёт навигацию. */
  ['cmp', 'auto', 'demo', 'ai'].forEach(function(id) {
    var btn = $(id);
    if (btn) btn.style.display = 'none';
  });

  var row = ser && ser.parentNode;
  /* Кнопка BLE: подсвечивается классом .on, пока линк до станции установлен */
  var bleBtn = null;
  if (row) {
    /* BLE — подключение к самой станции-пеленгатору (не к mesh-узлам). */
    var ble = document.createElement('button');
    ble.id = 'bleBtn';
    ble.textContent = 'BLE';
    /* v5.8.1 S1: ЕДИНСТВЕННЫЙ onclick — при USB-линке кнопка означает
       «ПЕРЕЙТИ НА BLE» (атомарный switch), иначе — поиск станций. */
    ble.onclick = function () {
      if (lastIsUsb) {
        cmd('switchTransport', 'BLE');
        LN.status('ПЕРЕКЛЮЧЕНИЕ НА BLE…');
      } else {
        cmd('scanBle');
        LN.status('ПОИСК СТАНЦИЙ В ЭФИРЕ…');
      }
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

    /* СКАН 360° кнопка — единственный экземпляр в #modeScan360 (Panel 02 mode bar).
         Транспортный дубликат удалён: синхронизация — через syncScanUi(nav). */

    /* Подсказки режима 360° — отдельной выделенной строкой под панелью 02,
       чтобы не сливались с «НАВИГАТОР · …» в блоке компаса. */
    var scanHint = document.createElement('div');
    scanHint.id = 'scanHint';
    scanHint.style.cssText = 'width:100%;display:none;font-size:12px;text-align:center;' +
      'letter-spacing:.04em;margin-top:4px;padding:6px 8px;color:#2de05f;' +
      'border:1px solid #2a4a2a;background:#0a140a;white-space:pre-line';
    row.parentNode.insertBefore(scanHint, row.nextSibling);

    /* Block C: переключатели слоёв карты — Тепловой трек / Зона Spatial / Лучи.
       Флаги живут в LN._layer* (их читает drawMap в lora-navigator.html);
       состояние перерисовки — за rAF-циклом карты, отдельный invalidate не
       нужен. Лучи по умолчанию ВЫКЛЮЧЕНЫ (см. LN._layerRays выше). */
    (function wireLayerToggles() {
      var map = { lyTrail: '_layerTrail', lyRegion: '_layerRegion', lyRays: '_layerRays' };
      Object.keys(map).forEach(function (id) {
        var el = $(id);
        if (!el) return;
        el.checked = !!LN[map[id]];
        el.onchange = function () {
          LN[map[id]] = !!el.checked;
          LN.status('СЛОЙ КАРТЫ: ' + el.parentNode.textContent.trim() + ' — ' +
            (el.checked ? 'ВКЛ' : 'ВЫКЛ'));
        };
      });
    })();

    /* «ПОИСК БЕЗ КООРДИНАТ» → слепой режим нативного движка (азимут по сигналу/
       сканам, GPS маяка игнорируется). Браузерный blind-симулятор отключён. */
    var blindBtn = $('blind');
    if (blindBtn) {
      blindBtn.onclick = function () {
        cmd('blindToggle');
        LN.status('ПОИСК БЕЗ КООРДИНАТ: включите СКАН 360°, затем идите змейкой по стрелке — подсказки в блоке КОМПАС');
      };
    }

    /* B4: переключатель хвата компаса — фиксация оси выбора азимута.
       AUTO — авто-выбор по горизонтальным проекциям (оси +Y / −Z);
       FLAT — всегда +Y (телефон в вытянутой руке); CHEST — всегда −Z (хват
       у груди). При постоянном хвате фиксируем ось — flip 90–180° при
       переходе телефона в вертикаль исчезает. Активная кнопка и строка
       состояния обновляются из onState (s.compass). */
    (function () {
      var modes = { grauto: 'auto', grflat: 'flat', grchest: 'chest' };
      Object.keys(modes).forEach(function (id) {
        var b = $(id);
        if (!b) return;
        b.onclick = function () { cmd('grip', modes[id]); };
      });
    })();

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

    /* Строка статуса BLE-линк под кнопками панели 02 «СВЯЗЬ И РЕЖИМЫ» */
    var bleInfo = document.createElement('div');
    bleInfo.id = 'bleInfo';
    bleInfo.className = 'dim';
    bleInfo.style.cssText = 'width:100%;font-size:11px;text-align:center;letter-spacing:.06em;margin-top:2px';
    bleInfo.textContent = 'BLE не подключён — нажмите BLE для поиска станции';
    row.parentNode.insertBefore(bleInfo, row.nextSibling);
  }

  /* Отражение BLE-линка: кнопка + строка под панелью 02.
     synced — узел пеленгатора синхронизирован с mesh (ownNode из node-db
     получен): имя/номер станции и размер базы узлов. */
  var lastBleSig = '';
  function updateBle(s) {
    // Диагностика состояния BLE в консоль WebView (chrome://inspect).
    console.warn('ble-state:', JSON.stringify(s && s.ble));
    if (!bleBtn) return;
    var b = s.ble;
    var conn = s && s.connection ? String(s.connection) : '';
    /* v5.8.1 S1: честная индикация транспорта — usbConnected приходит из
       UiState натива; USB-линк не зависит от b.connected (BLE-статус). */
    var isUsb = s.usbConnected === true;
    var isBle = !!(b && b.connected && !isUsb);
    lastIsUsb = isUsb;
    var sig = b ? (b.connected ? '1' + (b.label || '') + (b.synced ? '1' : '0') + (ownName || '') : '0' + conn) : 'x';
    sig += (isUsb ? '1' : '0');
    if (sig === lastBleSig) return;
    lastBleSig = sig;
    var info = $('bleInfo');
    if (isUsb) {
      /* v5.8.1 S1: USB-линк подсвечен и назван честно (S1: #ser не был
         подсвечен, #bleInfo врала «BLE не подключён»). */
      if (ser) { ser.classList.add('on'); ser.textContent = 'USB: ПОДКЛЮЧЁН'; }
      if (bleBtn) { bleBtn.classList.remove('on'); bleBtn.textContent = 'ПЕРЕЙТИ НА BLE'; }
      if (info) {
        info.textContent = 'ПОДКЛЮЧЕН К USB: ' + (ownName || 'Heltec') +
          (nodesTotal ? ' · ' + nodesTotal + ' узлов' : '');
        info.style.color = '#2de05f';
      }
    } else if (isBle) {
      bleBtn.classList.add('on');
      var txt = 'ПОДКЛЮЧЕН К BLE: ' + (b.label || '—');
      if (b.synced) {
        txt += ' · ' + (ownName || 'узел mesh') + (nodesTotal ? ' · синхронизирован с mesh (' + nodesTotal + ' узлов)' : '');
      } else {
        txt += ' · ожидание синхронизации с mesh (node-db)…';
      }
      if (info) { info.textContent = txt; info.style.color = b.synced ? '#2de05f' : '#d9a13b'; }
      if (ser) { ser.classList.remove('on'); ser.textContent = 'ПЕРЕЙТИ НА USB'; }
      if (bleBtn) { bleBtn.textContent = 'BLE'; }
    } else {
      bleBtn.classList.remove('on');
      /* Причина видимости под кнопкой: s.connection несёт статус линка из
         NavigatorService (включая «спаренный узел не вещает — …другая сборка»). */
      var msg = conn ? ('BLE не подключён — ' + conn) : 'BLE не подключён — нажмите BLE для поиска станции';
      if (info) { info.textContent = msg; info.style.color = ''; }
      if (ser) { ser.classList.remove('on'); ser.textContent = 'Heltec (USB)'; }
      if (bleBtn) { bleBtn.textContent = 'BLE'; }
    }
  }

  /* v5.8 ч.2: авто-коннекта по attach больше нет — нативный код только
     сообщает, что USB-пеленгатор на месте; подключаем по явной кнопке. */
  LN.onUsbAttached = function () {
    if (ser) { ser.textContent = 'ПЕРЕЙТИ НА USB'; LN.status('USB-пеленгатор на месте — нажмите «ПЕРЕЙТИ НА USB»'); }
  };

  /* «ИСКАТЬ» (панель 01): показать живой онлайн-список.
     Нативный обработчик в lora-navigator.html вызывает pick(v) при непустом поле,
     а при пустом зовёт LN.onSearchRequest() — сюда вешаем второй слушатель. */
  LN.onSearchRequest = function () {
    var btn = $('nset');
    listShown = !listShown;
    /* Переключаем текст кнопки: ИСКАТЬ ↔ СКРЫТЬ */
    if (btn) {
      btn.textContent = listShown ? 'СКРЫТЬ' : 'ИСКАТЬ';
    }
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

  /* ── Панель 01: отдельный живой список (не ломает симулятор) ───────────── */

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
    var nav = s.nav;

    /* v5 P3: зонный арбитраж стрелки — контракт UI поверх FSM NavMode.
       Четыре поля читает ТОЛЬКО нативный писатель (NavState): режим, чем
       удерживается азимут, возраст удержания и свежесть своей позиции.
       Значения по умолчанию дублируют дефолты NavState, чтобы старый
       WebView-кэш (assets не обновился) не рисовал «НЕТ ПЕЛЕНГА» на
       живом тике. */
    LN._regime = nav ? (nav.regime || 'BOOTSTRAP') : LN._regime;
    LN._arrowHold = nav ? (nav.arrowHold || 'NONE') : LN._arrowHold;
    LN._holdAgeMs = nav ? (nav.holdAgeMs || 0) : LN._holdAgeMs;
    LN._ownFresh = nav ? (nav.ownFresh !== false) : LN._ownFresh;
    /* v5.4 FIX 2.2: последнее известное состояние режима/скана — для
       toggle-выхода из SCAN_360 в LN.setArrowMode. */
    LN._arrowMode = (nav && nav.arrowMode) || LN._arrowMode;
    LN._scanRunning = nav ? (nav.scanPhase === 'RUNNING') : LN._scanRunning;
    /* v5.4 FIX 1.3: целевой угол скана для дуги компаса — тот же nav-ключ,
       что и в подсказках ниже (nav.scanTargetBearing, см. tgtBrg);
       null когда скан не RUNNING. */
    LN._scanTargetDeg = (nav && nav.scanPhase === 'RUNNING' && nav.scanTargetBearing != null)
      ? nav.scanTargetBearing : null;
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
      /* Сброс кнопки обратно на ИСКАТЬ, когда список пуст и список открыт */
      if (s.nodes.length === 0 && listShown) {
        var btn = $('nset');
        if (btn) btn.textContent = 'ИСКАТЬ';
        listShown = false;
      }
    }
    if (typeof s.nodesTotal === 'number') { nodesTotal = s.nodesTotal; renderNodes(); }
    if (s.ownName && s.ownName !== ownName) { ownName = s.ownName; lastSig = ''; renderNodes(); }

    /* Кнопка BLE и строка «Подключен к …» под панелью 02 */
    updateBle(s);

    /* A4: 1-Гц путь onState — bootstrap/fallback, а не основной писатель.
       Основной — 15-Гц LN.setNativeHeading из Kotlin-коллектора _heading
       (локаль-безопасен: Double.toString). JSON-числа сами по себе
       локаль-безопасны, но дублировать курс каждую секунду не нужно: если
       лёгкий поток жив (< 1.5 с назад), состояние из onState игнорируем —
       иначе роза дёргается между двумя писателями. */
    if (s.heading != null &&
        (lastHeadingRxMs == null || nowMs() - lastHeadingRxMs > 1500)) {
      LN.setNativeHeading(s.heading);
    }

    /* T1.7: отдельный бейдж состояния компаса — раньше статус жил только
       в advice/compassNote (простыня текста внизу) и на ходу его не видно.
       Приоритеты: калибровка → курс не меняется → компас молчит. */
    (function updateCompassBadge() {
      var b = document.getElementById("cmpbadge");
      if (!b) return;
      var txt = null;
      /* A4: высший приоритет — поток курса реально молчит (живой бейдж,
         не зависящий от 1-Гц onState): если роза застыла, нативный курс
         уже другой, и это видно сразу. */
      if (lastHeadingRxMs != null && nowMs() - lastHeadingRxMs > 1500) {
        txt = 'КОМПАС: НЕТ ДАННЫХ';
      } else if (s.headingAccUnreliable || (s.compassUntrusted && !s.headingAccUnreliable && s.compassNote && s.compassNote.indexOf('НЕОТКАЛИБРОВАН') >= 0)) {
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

    /* B4: Grip selector hidden — operator only uses horizontal grip (+Y).
       Static label replaces dynamic grip state. */
    (function updateGrip(s) {
      var c = s.compass;
      if (!c) return;
      // Hide grip buttons
      ['grauto', 'grflat', 'grchest'].forEach(function (id) {
        var b = $(id);
        if (b) b.style.display = 'none';
      });
      var info = $('gripinfo');
      if (info) {
        info.textContent = 'ХВАТ: ГОРИЗОНТАЛЬНЫЙ (+Y · верх телефона вперёд)';
      }
      var gb = $('gripbadge');
      if (gb) {
        gb.style.display = 'none';
      }
    })(s);

    /* «Моя позиция»: только GPS/A-GPS телефона (ownPos) */
    var fix = s.ownPos;
    if (fix && fix.lat != null) { LN.setOwn(fix.lat, fix.lon); LN._ownPos = { lat: fix.lat, lon: fix.lon }; }

    /* Block C: бейдж режима — крупно и отдельно от advice. Режим FSM ключевой:
       на ходу простыню advice не читают, а «БЛИЖНЯЯ ЗОНА» против «ГРАДИЕНТ»
       меняет действие пользователя принципиально. */
    (function updateModeBadge() {
      var b = $('modebadge');
      if (!b) return;
      var names = {
        COLD: 'ХОЛОДНО · КООРДИНАТ НЕТ', GO_TO: 'ИДТИ К GPS-ТОЧКЕ',
        GRADIENT: 'ГРАДИЕНТ', CLOSE: 'БЛИЖНЯЯ ЗОНА', FOUND: 'ЦЕЛЬ РЯДОМ'
      };
      /* v5 P3: режим зонного арбитража — ВТОРАЯ строка бейджа. Режим FSM
         говорит «ЧТО мы знаем», Regime — «КЕМ сейчас ведётся стрелка»;
         на месте это разные действия, поэтому подписываем оба. */
      var regimeNames = {
        BOOTSTRAP: 'ПОИСК · КООРДИНАТ ЗОНЫ НЕТ',
        ZONE_GUIDE: 'ИДИТЕ К ОБЛАСТИ',
        NEAR_ZONE: 'ЛОКАЛЬНЫЙ ПОИСК',
        PROXIMITY: 'МАЯК В 5–15 М — ПОВОРАЧИВАЙТЕСЬ, ИЩИТЕ МАКСИМУМ дБм'
      };
      var r = LN._regime;
      b.textContent = 'РЕЖИМ: ' + (names[nav.mode] || nav.mode) +
        (r ? '\nАРБИТРАЖ: ' + (regimeNames[r] || r) : '');
    })();

    /* v5 P3: бейдж удержания стрелки. Смысл — не «стрелки нет», а
       «стрелка ЕСТЬ, но это память, а не измерение»: движок держит
       последний валидный азимут в бюджете (20 с в BOOT/NEAR/ZONE,
       300 с в PROXIMITY) и только по истечении бюджета гасит стрелку.
       Приоритет сообщений: нет связи → нет своей позиции → нет пеленга. */
    (function updateArrowHoldBadge() {
      var b = $('holdbadge');
      if (!b) return;
      /* v5.4 FIX 1.3: во время скана бейдж удержания скрыт — стрелку ведёт
         команда «ЗАМИРАЙТЕ на N°», удержание пеленга здесь бессмысленно. */
      if (nav.scanPhase === 'RUNNING') { b.style.display = 'none'; return; }
      var hold = LN._arrowHold || 'NONE';
      var ageSec = Math.max(0, Math.round((LN._holdAgeMs || 0) / 1000));
      var msg = null, color = '#d9a13b';
      if (nav.linkLost) {
        msg = 'НЕТ СВЯЗИ — ВЕРНИТЕСЬ ПО ТРЕКУ';
        color = '#ff2a2a';
      } else if (LN._regime === 'ZONE_GUIDE' && LN._ownFresh === false) {
        /* Без своей позиции направление на зону не имеет смысла: движок
           сам вернул null из decideArrow (badge BADGE_NO_OWN). */
        msg = 'НЕТ СВОЕЙ ПОЗИЦИИ';
        color = '#ff2a2a';
      } else if (hold !== 'NONE' && nav.bearing == null) {
        /* v5.1: фактический ключ navJson — "bearing" (MainActivity.navJson);
           поля "bearingDeg" НЕ существует вовсе, и nav.bearingDeg == null
           было ИСТИННЫМ ВСЕГДА: янтарный бейдж удержания и «НЕТ ПЕЛЕНГА»
           висели поверх живой стрелки. Контракт v5: badge ⇔ азимута нет. */
        msg = hold === 'COURSE' ? 'ПО КУРСУ · ' + ageSec + ' с'
          : hold === 'PEAK' ? 'ПО ПИКУ · ' + ageSec + ' с'
            : 'УДЕРЖАНИЕ ' + ageSec + ' с';
      } else if (hold === 'NONE' && nav.bearing == null && !nav.linkLost) {
        /* Бюджет истёк: движок обнулил bearing и перевёл hold в NONE. */
        msg = 'НЕТ ПЕЛЕНГА';
        color = '#ff2a2a';
      }
      if (msg == null) { b.style.display = 'none'; return; }
      b.textContent = msg;
      b.style.display = 'block';
      b.style.borderColor = color;
      b.style.color = color;
    })();

    /* Sync arrow mode buttons from native state. */
    (function syncArrowMode() {
      var mode = nav.arrowMode;
      if (!mode) return;
      var modes = ['modeHotCold', 'modeScan360', 'modeAuto'];
      modes.forEach(function(id) {
        var btn = $(id);
        if (btn) btn.classList.remove('on');
      });
      var activeBtn = $(mode === 'HOT_COLD' ? 'modeHotCold' : mode === 'SCAN_360' ? 'modeScan360' : 'modeAuto');
      if (activeBtn) activeBtn.classList.add('on');
    })();

    /* Block C: ТЕПЛОВОЙ ТРЕК — точка трека пишется СМЕСТНО с уровнем S этого
       пакета: цвет сегмента — именно «сколько было В ЭТОЙ точке», а не
       «сколько сейчас». Поэтому трек ведётся отсюда: LN.setOwn в
       lora-navigator.html пишет точку без уровня (красилась бы нейтральным),
       а свежий пакет маяка (rawSAge < 20 с) — это замер здесь и сейчас. */
    var trailS = nav.rssiFast != null ? nav.rssiFast
      : (nav.rawS != null ? nav.rawS : null);
    LN._lastS = trailS;
    if (LN.pushTrailPoint != null && nav.rawSAge != null && nav.rawSAge < 20000) {
      LN.pushTrailPoint(trailS);
    }

    /* Block C: слой «Лучи» — снимок RayFix + точка пересечения (LN._rayFixPt).
       drawMap рисует их только при LN._layerRays (по умолчанию выключено). */
    if (nav.rays) LN._rays = nav.rays;
    if (nav.rayLat != null && nav.rayLon != null) {
      LN._rayFixPt = { lat: nav.rayLat, lon: nav.rayLon };
    }

    /* H: диагностика GPS-подписки — «нет разрешения» / «геолокация выключена» /
       «подписка ok, фиксов нет N с» / «фиксы приходят». По полевому тесту
       провал GNSS был невидим: стрелка прыгала, а в UI не было ни причины,
       ни признака жизни. Показываем постоянно, пока состояние не OK. */
    (function updateGpsBadge() {
      var g = document.getElementById("gpsbadge");
      if (!g) return;
      var txt = s.gpsDiag;
      var pts = s.spatialPoints;
      if (txt) {
        /* Счётчик точек журнада ходьбы рядом: гейт SpatialLocator ≥ 20 точек
           при базе ≥ 50 м — сразу видно, копятся ли они для пеленга. */
        g.textContent = txt + (typeof pts === "number" ? " · точек " + pts + "/20" : "");
        g.style.display = "block";
        g.style.background = txt.indexOf("фиксы приходят") >= 0 ? "#123a1e" : "#5a1414";
      } else {
        g.style.display = "none";
      }
    })();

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

    /* T2.5: нативная цель исчезла («✕ сбросить маяк» → nav.targetLat=null) —
       сбрасываем только НАТИВНУЮ цель (LN._tgtNative): иначе старая цель
       вечно держит камеру и блокирует карту вокруг пеленгатора.
       Ручная цель через координаты удалена из UI; нативную не сбрасываем.
       При !nav цель не трогаем — это не признак сброса маяка. */
    if (nav && nav.targetLat == null && LN._tgtNative) LN.clearTarget();
    if (!nav) return;
    navDiag(nav);

    /* Пеленг: нативный движок управляет стрелкой компаса */
    LN.setBearing(nav.bearing != null ? nav.bearing : null);

    /* Все показания компаса — ТОЛЬКО из нативного NavState (единый писатель #dbm).
       null → «—»: иначе старое значение зависало бы в DOM после потери сигнала.
       Block B: ПЕРВИЧНОЕ число — быстрый уровень (медиана 5 пакетов, rssiFast):
       сглаженное живёт минуты (EMA по времени) и на подходе к цели систематически
       отстаёт, из-за чего CLOSE/FOUND не приходили вовремя. Сглаженное уходит
       вторым числом в строку sigTxt (ниже). */
    var dbmPrimary = nav.rssiFast != null ? nav.rssiFast : nav.rssi;
    $('dbm').textContent = dbmPrimary != null ? String(Math.round(dbmPrimary)) : '—';
    var dist = nav.dist != null ? nav.dist : null;
    var est = nav.rssiEst != null ? nav.rssiEst : null;
    $('dist').textContent = dist != null ? (dist < 15 ? '0' : String(Math.round(dist))) : '—';
    $('est').textContent = est != null ? (est < 15 ? '0' : String(Math.round(est))) : '—';
    /* Задача A: при потере связи шкала — 0 и «НЕТ СВЯЗИ» красным;
       #dbm/#est уже «—» (nav.rssi/nav.rssiEst = null из движка). */
    if (nav.linkLost) {
      setScale(0, 'STEADY');
      var sctEl = $('sct');
      if (sctEl) { sctEl.textContent = 'НЕТ СВЯЗИ'; sctEl.style.color = '#ff2a2a'; }
    } else {
      /* v5.1: при активной hot/cold-подсказке тренд шкалы берём ИЗ НЕЁ —
         иначе «▼ УДАЛЯЕТЕСЬ» (nav.trend по RSSI-шкале) противоречило бы
         «ТЕПЛЕЕ» (hotColdState) в одном кадре. Без hot/cold — nav.trend. */
      var hcTrend = nav.hotColdState === 'APPROACH' ? 'APPROACH'
        : nav.hotColdState === 'RECEDE' ? 'RECEDE' : 'STEADY';
      setScale(nav.quality, nav.hotColdState != null ? hcTrend : nav.trend);
    }

    /* Задача A: бейдж потери связи. warn — жёлтый «МАЯК МОЛЧИТ N с»;
       lost — красный «НЕТ СВЯЗИ · N с — ВЕРНИТЕСЬ ПО ТРЕКУ» (стрелки-возврата
       НЕТ: трек подсвечивается на карте как подсказка возврата).
       Читается строго из s.nav.* (единый нативный писатель). */
    (function updateLinkBadge() {
      var b = $('linkbadge');
      if (!b) return;
      var ageSec = nav.rssiAge != null ? Math.max(0, Math.round(nav.rssiAge / 1000)) : null;
      if (nav.linkLost) {
        b.textContent = 'НЕТ СВЯЗИ' + (ageSec != null ? ' · ' + ageSec + ' с' : '') +
          ' — ВЕРНИТЕСЬ ПО ТРЕКУ';
        b.style.display = 'block';
        b.style.borderColor = '#ff2a2a';
        b.style.color = '#ff2a2a';
      } else if (nav.linkWarn) {
        b.textContent = 'МАЯК МОЛЧИТ' + (ageSec != null ? ' ' + ageSec + ' с' : '');
        b.style.display = 'block';
        b.style.borderColor = '#d9a13b';
        b.style.color = '#d9a13b';
      } else {
        b.style.display = 'none';
      }
    })();
    /* Block C: баннер горячо/холодно — ТЕПЛЕЕ/ХОЛОДНЕЕ/РОВНО + Δ дБ.
       ЕДИНСТВЕННЫЙ источник — нативный NavState (nav.hotColdState /
       hotColdDeltaDb): движок сам решает, когда hot/cold ведёт стрелку.
       Цвет: Approach — зелёный (идите прямо), Recede — красный (развернитесь),
       Flat — нейтральный. */
    (function updateHotCold() {
      var b = $('hotcoldbadge');
      if (!b) return;
      var st = nav.hotColdState;
      if (!st || nav.mode === 'FOUND') { b.style.display = 'none'; return; }
      var d = nav.hotColdDeltaDb;
      var dTxt = d != null ? ' Δ' + (d >= 0 ? '+' : '') + d.toFixed(1) + ' дБ' : '';
      if (st === 'APPROACH') {
        b.textContent = 'ТЕПЛЕЕ' + dTxt + ' — идите прямо';
        b.style.borderColor = '#2de05f'; b.style.color = '#2de05f';
      } else if (st === 'RECEDE') {
        /* v5.3 §1: разворот НЕ ведётся вслепую — стрелку держит hold,
           текст честный (parity с blindNote движка). */
        b.textContent = 'ХОЛОДНЕЕ' + dTxt + ' — разворот не подтверждён';
        b.style.borderColor = '#d9a13b'; b.style.color = '#d9a13b';
      } else {
        b.textContent = 'РОВНО' + dTxt + ' — пройдите 25 м прямо или СКАН 360°';
        b.style.borderColor = '#ffb020'; b.style.color = '#ffb020';
      }
      b.style.display = 'block';
    })();

    /* v5.3 §3: бейдж отклонения координат маяка — когда beacon.reject != null,
       пользователю видно, что координаты маяка НЕ приняты (Δ-тест/кросс-
       валидация) и GO_TO к ним не включится. Display-строка, геометрию не
       трогаем. */
    (function updateBeaconRejectBadge() {
      var b = $('beaconRejectBadge');
      if (!b) return;
      if (nav.beaconReject) {
        /* v5.6 WP-5: короткий текст бейджа — раньше печатался сырой
           toString() всей позиции. Извлекаем source=/sats= регуляркой;
           если не вышло — первые 60 символов с многоточием.
           Display-only: движок и содержимое nav.beaconReject не трогаем. */
        var rej = String(nav.beaconReject);
        var srcM = rej.match(/source=(\w+)/);
        var satsM = rej.match(/sats=(\d+)/);
        if (srcM || satsM) {
          b.textContent = 'КООРДИНАТЫ МАЯКА ОТКЛОНЕНЫ: source=' +
            (srcM ? srcM[1] : '?') + ', sats=' + (satsM ? satsM[1] : '?');
        } else {
          b.textContent = 'КООРДИНАТЫ МАЯКА ОТКЛОНЕНЫ: ' +
            (rej.length > 60 ? rej.substring(0, 60) + '…' : rej);
        }
        b.style.display = 'block';
      } else {
        b.style.display = 'none';
      }
    })();

    /* Задача A: подсветка трека на карте при linkLost (drawMap читает флаг).
       НЕ стрелка: возврат — по треку на карте. */
    LN.linkLost = !!nav.linkLost;

    /* Задача B: область вероятности + «куда идти» — строго из s.nav.*. */
    LN.setRegion(nav.region || null);
    LN.setWalkLine(
      nav.walkBearing != null ? nav.walkBearing : null,
      nav.walkDist != null ? nav.walkDist : null,
    );

    /* Слепой поиск («ПОИСК БЕЗ КООРДИНАТ»): подсвечиваем кнопку и показываем
       фазу.Advice (nav.advice) уже содержит пошаговую инструкцию движка.
       D2 (blind-suppress): единый писатель индикатора для drawMap() — при
       blindMode=true GPS-цель (пин + красная пунктирная линия) НЕ рисуется:
       движок в этом режиме намеренно игнорирует GPS маяка (updateBlind),
       а координата last-known без GNSS — фантом (поле 24.12: пин на 1.4 км
       при зелёной зоне spatial ±24 м). Гейт — в drawMap (lora-navigator.html). */
    window.LN._blindMode = !!nav.blindMode;
    var blindBtn = $('blind');
    if (blindBtn) blindBtn.classList.toggle('on', !!nav.blindMode);

    /* Скан 360°: кнопка следует за ФАКТИЧЕСКИМ scanPhase native (syncScanUi),
       а не за кликом: при отказе движка (насыщение — блокировка магнитометра
       снята по решению разработчика) режим больше не выглядит включённым,
       а причина показывается статусом. Подсказки режима — отдельным цветом
       (#scanHint), чтобы их было видно среди прочих строк блока КОМПАС. */
    var scanning = syncScanUi(nav);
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
      /* Статусный тост «повернитесь по стрелке» — только после ПОДТВЕРЖДЕНИЯ
         RUNNING native (раньше печатался сразу по клику и врал при отказе). */
      if (!scanRunningToastShown) {
        scanRunningToastShown = true;
        LN.status('СКАН 360°: повернитесь по стрелке и ЗАМИРАЙТЕ — бин копится по принятым пакетам');
      }
    } else {
      scanRunningToastShown = false;
      /* Отказ/прерывание: кнопка уже неактивна (syncScanUi), а причину
         показываем статусом — раньше она жила только в простыне advice. */
      if (lastAbortSeen) {
        LN.status('СКАН 360° НЕ ЗАПУЩЕН: ' + lastAbortSeen.toUpperCase());
      }
      if (nav.scanBearing != null) {
        /* v5.5 (ФИКС 3): честный исход DONE в UI-статусе. Статус ставим
           ОДИН РАЗ на переход в не-RUNNING (edge-detect), чтобы не спамить;
           «учтён в поиске» без прохода гейта не утверждаем никогда. */
        if (!scanDoneSeen && lastScanPhase === 'RUNNING') {
          var adv = nav.advice || '';
          var diag = (nav.scanDiag || '') + ' ' + adv;
          var binsM = diag.match(/бины[= ](\d+)\/(\d+)/);
          if (adv.indexOf('СТРЕЛКА НЕ ИЗМЕНЕНА') >= 0) {
            LN.status(adv.toUpperCase());
          } else if (binsM && parseInt(binsM[1], 10) < 5) {
            LN.status('СКАН 360°: бинов ' + binsM[1] + '/' + binsM[2] + ' <5 — доберите секторы');
          } else if (nav.scanBearing != null) {
            LN.status('СКАН 360°: пик ' + Math.round(nav.scanBearing) + '° — стрелка ведёт по скану');
          }
        }
        scanDoneSeen = true;
      }
      lastScanPhase = nav.scanPhase;
      if (nav.scanPhase === 'RUNNING') scanDoneSeen = false;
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
    /* Источник стрелки: видно, КЕМ сейчас ведётся пеленг (прозрачность T5/T7).
       v5.2: добавочные display-строки для новых regime-меток decision.source. */
    var srcNames = { 'scan-target': 'СТОП-И-СМОТРИ', 'nav': 'НАВИГАЦИЯ', 'blind': 'СЛЕПОЙ',
      'hotcold-approach': 'ТЕПЛЕЕ (ХОДЬБА)', 'hotcold-recede': 'ХОЛОДНЕЕ (ВОЗВРАТ)',
      'gradient': 'ГРАДИЕНТ', 'zone': 'ЗОНА', 'zone-near': 'ЗОНА (БЛИЗКО)',
      'prox-cell': 'ПИК РЯДОМ', 'latch': 'УДЕРЖАНИЕ', 'scan-manual': 'СКАН 360°',
      'scan-passive': 'ПАССИВНЫЙ КРУГ', 'passive': 'ПАССИВНЫЙ КРУГ',
      'scan-running': 'СТОП-И-СМОТРИ', 'beacon-gps': 'GPS МАЯКА', 'rays': 'ЛУЧИ' };
    if (nav.bearingSource) counters.push('источник: ' + (srcNames[nav.bearingSource] || nav.bearingSource));
    /* v5.5 (ФИКС 4.2): компактный токен режима — полевая диагностика режима
       сохраняется после скрытия плашки #modebadge. Только display-строка. */
    var regimeTok = { BOOTSTRAP: 'ПОИСК', ZONE_GUIDE: 'ЗОНА', NEAR_ZONE: 'БЛИЖНЯЯ', PROXIMITY: 'У ЦЕЛИ' };
    if (nav.regime) counters.push('· АРБ: ' + (regimeTok[nav.regime] || nav.regime));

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

    /* ARROW_TRACE (полевая отладка 24.12): последние 10 строк трейса писателя
       стрелки — видны по долгому тапу на компас (#cv), без adb в поле.
       Ключевой сигнал: switched=YES с delta_deg ≈ ±180° — скачок источника. */
    window.LN._arrowTrace = nav.arrowTrace || [];

    if (nav.targetLat != null && nav.targetLon != null) {
      /* T2.5: помечаем цель как нативную — при исчезновении nav.targetLat
         её сбросит LN.clearTarget() (см. начало onState). */
      LN._tgtNative = true;
      /* Сохраняем координаты цели для reloadCurrentArea() при приходе PORT
         (участок мог отрисоваться до установки порта и needs rebuild). */
      LN._tgtLat = nav.targetLat;
      LN._tgtLon = nav.targetLon;
      LN.setTarget(nav.targetLat, nav.targetLon, true);
    }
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


/* ═══════════════════════════════════════════════════════════════════════════
 * LN.maps — изолированный модуль офлайн-карт (Block 04, Вариант B).
 * НИЧЕГО из кода блоков 01–03 не переопределяется: ни onState, ни selectNode,
 * ни setScale, ни drawMap. При port === 0 управление <canvas id="mv"> остаётся
 * у штатной drawMap() (lora-navigator.html).
 *
 * Рендер: DEM-тайлы Terrarium (z10–z14, T1.3) с локального 127.0.0.1-сервера →
 * hillshade + горизонтали в скрытый offscreen-canvas. Кэш строится ПОД ТЕКУЩИЙ
 * ЗУМ страницы (переменная zoom): при ＋/−/щипке буфер перестраивается из
 * тайлов z13/z14 — приближение поднимает РЕАЛЬНОЕ разрешение (z14 ≈ 9.5 м/px),
 * а не растягивает старый кэш. На кадрах — кроп центральной части буфера.
 * Регион подбирается АВТОМАТИЧЕСКИ по координатам участка (nearestRegion):
 * выбор из списка не нужен; список/удаление — только для управления памятью.
 *
 * T2.2/T2.3 (единый офлайн-пайплайн): LN.maps.loadOffline() строит СЕТКУ
 * З/ЦВЕТ для штатного build() из локального региона (DEM z14 → A.Z/A.cols),
 * osm.json → OSM-подложка. renderFrame больше НЕ подменяет drawMap: цель,
 * трек, эллипс области и линия «ИДИТЕ» рисуются всегда.
 * ═══════════════════════════════════════════════════════════════════════ */
(function () {
  if (!window.Android || !window.LN) return; // только Android WebView

  /* Весь модуль обёрнут в try/catch: любая ошибка DOM/Canvas показывается
     в статус-строке вместо «молча ничего не происходит». */
  try {

  var PORT = 0;            // 0 = сервер тайлов ещё не ответил (порт придёт через mapsPort)
  var cacheCanvas = null;  // offscreen-буфер DEM под текущий зум
  var cacheZoom = 0;       // зум, для которого построен кэш
  var cacheKey = null;
  var building = false;
  var regionList = [];
  var autoLoadDone = false; // одноразовая авто-показ первого офлайн-региона

  function cmd(c, a) { try { Android.cmd(c, a || ''); } catch (e) { /* мост не готов */ } }
  function $(id) { return document.getElementById(id); }
  function st(t) { try { LN.status(t); } catch (e) {} }
  /* Диагностика: видим любую ошибку модуля в статус-строке (logcat на MIUI режет). */
  function bootError(e) {
    try { LN.status('LN.maps ОШИБКА: ' + (e && e.message ? e.message : e)); } catch (x) {}
  }

  /* ── Активация ──────────────────────────────────────────────────────── */

  /* Панель #mapsPanel видна ВСЕГДА внутри Android-моста (в браузере — нет).
     Переключателей больше нет: карты работают всегда, при PORT == 0 гасим
     только действия (скачать/удалить/отменить/список). */
  function paintPanel() {
    var panel = $('mapsPanel');
    if (panel) panel.style.display = 'flex';
    var dl = $('mdownload'), del = $('mdelete');
    var near = $('mnear'), cancel = $('mcancel'), size = $('msize');
    if (dl) dl.disabled = PORT <= 0;
    if (del) del.disabled = PORT <= 0;
    if (near) near.disabled = PORT <= 0;
    if (cancel) cancel.disabled = PORT <= 0;
    if (size) size.disabled = PORT <= 0;
    var sel = $('mregion');
    if (sel) sel.disabled = PORT <= 0;
  }

  function activate(port) {
    var prevPort = PORT;
    PORT = port | 0;
    paintPanel();
    if (PORT > 0) {
      /* ВАЖНО: setPort вызывается ИЗ колбэка evaluateJavascript (WebView-поток):
         синхронный cmd() отсюда не доходит до @JavascriptInterface — Android
         режет вложенные вызовы моста внутри JS-колбэка (в логе виден только
         'cmd(mapsPort)', 'regionList' не приходит → PORT навсегда 0, все
         кнопки блока 04 гаснут, loadOfflineArea выходит по «нет PORT»).
         Отдаём управление event loop через setTimeout(0) — тогда вызов моста
         идёт уже из обычного тика и доходит. */
      setTimeout(function () { cmd('regionList'); }, 0);
      /* ГОНКА PORT: участок карты мог загрузиться ЕЩЁ ДО прихода порта
         (GPS-фикс / цель приходят раньше mapsPort) → loadOfflineArea вышел
         по «нет PORT» и отрисовался демо/онлайн-рельеф. Когда порт впервые
         стал доступен — принудительно перестроить текущий участок, чтобы
         офлайн-подложка подхватилась. Без цели reloadArea(); с целью —
         повторный setTarget на текущую цель (keep). */
      if (prevPort <= 0) {
        setTimeout(reloadCurrentArea, 0);
      }
      /* PORT теперь > 0: пробуем авто-показать первый офлайн-регион, если он
         уже в списке. Если regionList ещё пуст — tryAutoLoad повторится из
         onRegionList, когда список придёт. */
      setTimeout(tryAutoLoad, 0);
    } else {
      cacheCanvas = null; cacheKey = null;
      st('ЛОКАЛЬНЫЙ СЕРВЕР КАРТ НЕДОСТУПЕН');
    }
  }

  /* Пересоздать ТЕКУЩИЙ участок после прихода PORT: если есть цель —
     setTarget(keep=true) перезапустит loadArea вокруг неё; иначе —
     reloadArea() вокруг своей позиции. Нужен, когда участок успел
     отрисоваться до установки порта (демо/онлайн) и теперь надо
     подменить офлайн-подложкой. */
  function reloadCurrentArea() {
    if (PORT <= 0) return;
    var tgtLat = window.LN && LN._tgtNative ? (LN._tgtLat) : null;
    var tgtLon = window.LN && LN._tgtNative ? (LN._tgtLon) : null;
    if (tgtLat != null && tgtLon != null) {
      console.log('RELOAD: цель ' + tgtLat + ',' + tgtLon + ' — перестраиваю с PORT=' + PORT);
      if (LN.forceReloadArea) LN.forceReloadArea(tgtLat, tgtLon);
      else if (LN.setTarget) LN.setTarget(tgtLat, tgtLon, true);
    } else if (LN._ownPos && LN._ownPos.lat != null && LN._ownPos.lon != null) {
      console.log('RELOAD: своя позиция ' + LN._ownPos.lat + ',' + LN._ownPos.lon + ' — перестраиваю с PORT=' + PORT);
      if (LN.forceReloadArea) LN.forceReloadArea(LN._ownPos.lat, LN._ownPos.lon);
      else if (LN.reloadArea) LN.reloadArea();
    }
  }

  /* AUTO-LOAD (одноразовый): показать карту вокруг первого ГОТОВОГО
     офлайн-региона, если нет ни GPS-фикса (LN._ownPos), ни выбранной цели
     (LN._tgtNative). Решает «карты скачаны, но не отображаются» без GNSS.
     Вызывается из activate() (PORT>0) и из onRegionList — whichever наступит
     позже. tryAutoLoad сам проверяет ВСЕ условия (PORT>0 + готовый регион),
     поэтому гонка порядка setPort/onRegionList больше не ломает показ.
     setTarget → loadArea → loadOfflineArea (теперь с PORT>0) → build(). */
  function tryAutoLoad() {
    if (autoLoadDone) return;
    if (PORT <= 0) return;                 // сервер тайлов ещё не готов
    if (LN._ownPos || window.LN._tgtNative) return; // есть фикс/цель — не вмешиваемся
    var ready = regionList.filter(function (r) { return r.ready; });
    if (ready.length === 0) return;        // список ещё не пришёл или пусто
    autoLoadDone = true;
    var fr = ready[0];
    console.log('AUTO-LOAD: показываю регион ' + fr.key + ' @ ' + fr.lat0 + ',' + fr.lon0 + ' (нет GPS-фикса, PORT=' + PORT + ')');
    /* R2/R6 (D1-фикс, полевые 24.12): показываем КАРТУ региона, но НЕ ставим
       его целью. Раньше setTarget(центр региона) делал центр последнего
       скачанного района ЦЕЛЬЮ на холодном старте: фантомная красная линия
       и якорь участка на старом районе (дефект D1). forceReloadArea грузит
       участок вокруг центра региона и tgt НЕ трогает (статус «цель не
       выбрана» — честно). */
    if (LN.forceReloadArea) LN.forceReloadArea(fr.lat0, fr.lon0);
    else if (LN.setTarget) LN.setTarget(fr.lat0, fr.lon0);
  }

  /* Публичный API модуля (вызывается из Kotlin через evaluateJavascript). */
  LN.maps = {
    setPort: function (p) { activate(p); },
    /* C1: Kotlin присылает {totalBytes, regions:[{key,lat0,lon0,sizeKm,
       ready,hasOsm,hasTopo,sizeBytes,downloading?,pct?}]} — список готовых
       И докачивающихся регионов + строка «Занято: … МБ» под списком. */
    onRegionList: function (payload) {
      var list = payload && Array.isArray(payload.regions) ? payload.regions : [];
      var total = (payload && payload.totalBytes) | 0;
      regionList = list;
      var readyCount = list.filter(function(r){ return r.ready; }).length;
      if (window.LN_DEBUG) console.warn('[D0] onRegionList: ' + list.length + ' регионов, ready=' +
        readyCount + ', ключи=[' + list.map(function(r){ return r.key; }).join(',') + '], PORT=' + PORT);
      console.warn('[LN.maps] onRegionList:', list.length, 'регионов,',
        list.map(function(r){ return r.key + '(ready=' + r.ready + ',hasDem=' + r.hasDem + ')'; }).join(', '));
      var sel = $('mregion');
      if (sel) {
        sel.innerHTML = '';
        var o = document.createElement('option');
        o.value = '';
        o.textContent = regionList.length ? 'регион…' : 'регионов нет';
        sel.appendChild(o);
        regionList.forEach(function (r) {
          var op = document.createElement('option');
          op.value = r.key;
          op.textContent = r.key + ' · ' + (r.sizeKm | 0) + '×' + (r.sizeKm | 0) + ' км · ' +
            (r.downloading ? 'загрузка… ' + (r.pct | 0) + '%' : (r.ready ? '✓' : '—'));
          sel.appendChild(op);
        });
      }
      var occ = $('mocc');
      if (occ) {
        var sizeStr;
        if (total >= 1048576) sizeStr = (Math.round(total / 104857.6) / 10) + ' МБ';
        else if (total >= 1024) sizeStr = (Math.round(total / 102.4) / 10) + ' КБ';
        else sizeStr = total + ' Б';
        occ.textContent = total > 0 ? 'Занято: ' + sizeStr : 'Занято: 0';
      }
      /* R4/2.5: появился ГОТОВЫЙ регион, покрывающий пеленгатор — перестроить
         текущий участок, не дожидаясь ухода >1200 м от центра A. */
      maybeReloadForRegion();

      /* AUTO-LOAD: авто-показ первого офлайн-региона вынесен в tryAutoLoad(),
         которая вызывается и из activate() (PORT>0), и здесь — whichever
         наступит позже. tryAutoLoad сам проверяет PORT>0 + готовый регион. */
      tryAutoLoad();
    },
    port: function () { return PORT; },
    /** T2.2: список регионов для loadArea (local-first). */
    regions: function () { return regionList.slice(); },
    /** T2.2: DEM-сетка + OSM из нативного региона (см. реализацию ниже). */
    loadOffline: function (lat, lon) { return loadOfflineArea(lat, lon); },
  };

  /* Тонкий обёртка над cmd() для вызовОВ ИЗ WebView-колбэков (evaluateJavascript).
     Вложенный @JavascriptInterface-вызов внутри колбэка Android режет —
     см. комментарий в activate(). Здесь откладываем на следующий тик. */
  function cmdLater(c, a) { setTimeout(function () { cmd(c, a || ''); }, 0); }

  /* T0.3: прогресс докачки региона.
     WorkManager → MainActivity → LN.onDownloadProgress({pct,ok,ok404,fail,error,state}).
     При провале (#fail>0 или state=FAILED или error непустой) показываем
     ошибку и число failed — НИКОГДА не «РЕГИОН ГОТОВ ✓» при 0 успешных.
     Вызывается ИЗ evaluateJavascript → все cmd() только через cmdLater(). */
  LN.onDownloadProgress = function (p) {
    var el = $('mprog');
    if (typeof p === 'number') { // legacy-вызов (процент) — насякий случай
      if (el) el.textContent = p >= 100 ? 'РЕГИОН ГОТОВ ✓' : 'прогресс: ' + (p | 0) + '%';
      if (p >= 100) { cmdLater('regionList'); cacheCanvas = null; cacheKey = null; }
      return;
    }
    if (!p) return;
    var failed = p.fail | 0, ok = p.ok | 0, err = p.error || '';
    var state = p.state || '';
    if (state === 'FAILED' || (err && ok === 0)) {
      /* «задача упала» — заглушка без диагностики. Если Kotlin не прислал
         текст ошибки, но failed>0, показываем счётчик и подсказку о сети:
         молчаливый отказ («ОШИБКА ЗАГРУЗКИ: задача упала») не позволял
         отличить блокировку тайлов сетью от бага в коде.
         R5b (D5-фикс): ошибка печатается С КЛЮЧОМ региона и фазой; если это
         ошибка ДРУГОГО ключа (p.key !== lastShownKey, а показан другой
         регион) — статус готового региона НЕ перекрываем (только log). */
      var msg = err || (failed > 0
        ? 'все DEM-тайлы не загружены (' + failed + ') — источник рельефа недоступен; OSM/топо-слой можно скачать отдельно'
        : 'задача упала');
      var keyTxt = p.key ? ('регион ' + p.key + ': ') : '';
      var showsOtherRegion = lastShownKey != null && p.key != null && p.key !== lastShownKey;
      if (el && !showsOtherRegion) {
        el.textContent = 'ОШИБКА ЗАГРУЗКИ: ' + keyTxt + msg + (failed && err ? ' · failed: ' + failed : '');
        el.style.color = '#ff6a5a';
      } else if (window.LN_DEBUG) {
        console.warn('[D0] onDownloadProgress: ошибка ДРУГОГО региона пропущена (показан ' + lastShownKey + ', задача ' + p.key + ')');
      }
      cmdLater('regionList');
      return;
    }
    if (state === 'SUCCEEDED') {
      if (window.LN_DEBUG) console.warn('[D0] onDownloadProgress: state=SUCCEEDED ok=' + ok +
        ' failed=' + failed + ' — вызываю maybeReloadForRegion()');
      if (el) { el.textContent = 'РЕГИОН ГОТОВ ✓ · ok: ' + ok + (failed ? ' · failed: ' + failed : ''); el.style.color = ''; }
      cmdLater('regionList');
      cacheCanvas = null; cacheKey = null; // регион свежий — перерисовать
      /* P3-ретрай: сброшен кэш покрытия — maybeReloadForRegion() не пропустит
         новый регион из-за «ключ уже X». Без этого скачанный в фоне osm.json
         появлялся на карте только после перезапуска приложения. */
      lastCoveredKey = null;
      /* R4/2.5: сразу после успеха пробуем подхватить регион сами —
         onRegionList придёт следом и тоже вызовет maybeReloadForRegion(),
         но здесь не зависим от очереди Kotlin. */
      maybeReloadForRegion();
      return;
    }
    if (el) el.textContent = 'прогресс: ' + (p.pct | 0) + '% · ok: ' + ok + (failed ? ' · failed: ' + failed : '');
  };

  /* T1.6: сообщение об отмене задачи (MainActivity → regionCancel). */
  LN.maps.onDownloadError = function (msg) {
    var el = $('mprog');
    if (el) { el.textContent = String(msg || 'ошибка загрузки'); el.style.color = '#ffb020'; }
  };


  /* ── Панель управления (только секция 04).
     Состав панели зафиксирован (раздел B промпта): #mlatlon, #msize,
     #mnear, #mdownload, #mprog, #mregion + #mdelete/#mcancel, #mocc.
     #mflag/#mmap/#mtopo/#mdiag УДАЛЕНЫ: переключателей нет — рельеф
     всегда, топослой рисуется автоматически при наличии топотайлов. */

  /* T1.6: размер региона из селектора #msize (3/9/15 км). */
  function selectedSizeKm() {
    var s = $('msize');
    var v = s ? parseInt(s.value, 10) : 9;
    return (v === 3 || v === 9 || v === 15) ? v : 9;
  }

  var dlBtn = $('mdownload');
  if (dlBtn) dlBtn.onclick = function () {
    if (PORT <= 0) { st('ЛОКАЛЬНЫЙ СЕРВЕР КАРТ НЕДОСТУПЕН — скачивание невозможно'); return; }
    var m = (($('mlatlon') || {}).value || '').match(/(-?\d+\.?\d*)\s*[,; ]\s*(-?\d+\.?\d*)/);
    var lat = m ? m[1] : '47.4877', lon = m ? m[2] : '40.0806';
    var size = selectedSizeKm();
    /* R5b (D5-фикс, полевые 24.12): явное действие — НЕ блокируем, но
       честно предупреждаем, что область уже покрыта готовым регионом
       (иначе пользователь качает зря и получает «ОШИБКА ЗАГРУЗКИ» поверх
       рабочего региона). */
    var covWarn = nearestRegion(parseFloat(lat), parseFloat(lon));
    if (covWarn) st('ВНИМАНИЕ: область уже покрыта регионом ' + covWarn.key + ' — перезаписываем по явному запросу');
    cmd('downloadRegion', lat + ',' + lon + ',' + size);
    st('СКАЧИВАНИЕ РАЙОНА ' + lat + ', ' + lon + ' (' + size + '×' + size + ' км)…');
    var el = $('mprog');
    if (el) { el.textContent = 'прогресс: 0%'; el.style.color = ''; }
  };

  /* T1.6: «⬇ Вокруг меня» — центр из последнего ownPos (LN.setOwn из
     NavState.ownPosFix). Нет фикса — понятный статус, а не дефолтный район. */
  var nearBtn = $('mnear');
  if (nearBtn) nearBtn.onclick = function () {
    if (PORT <= 0) { st('ЛОКАЛЬНЫЙ СЕРВЕР КАРТ НЕДОСТУПЕН — скачивание невозможно'); return; }
    var op = LN._ownPos;
    if (!op || op.lat == null || op.lon == null) {
      st('НЕТ ФИКСА ПОЗИЦИИ — включите GPS / дождитесь первого фикса');
      return;
    }
    var lat = op.lat.toFixed(5), lon = op.lon.toFixed(5);
    // T1.6: поле координат предзаполняется из ownPos
    var inp = $('mlatlon');
    if (inp) inp.value = lat + ', ' + lon;
    var size = selectedSizeKm();
    /* R5a (D5-фикс, полевые 24.12): НЕ ставить задачу, если область уже
       покрыта готовым регионом. Раньше «Вокруг меня» ставило WorkManager-задачу
       на новый ключ даже при покрытом bbox; её провал («Mapterhorn: ни одного
       тайла» / «задача упала») печатался в #mprog как «ОШИБКА ЗАГРУЗКИ» и
       перекрывал статус ГОТОВОГО региона (дефект D5). */
    var cov = nearestRegion(parseFloat(lat), parseFloat(lon));
    if (cov) {
      st('ОБЛАСТЬ УЖЕ ПОКРЫТА ГОТОВЫМ РЕГИОНОМ (' + cov.key + ') — скачивание не требуется');
      return;
    }
    cmd('downloadRegion', lat + ',' + lon + ',' + size);
    st('СКАЧИВАНИЕ ВОКРУГ МЕНЯ ' + lat + ', ' + lon + ' (' + size + '×' + size + ' км)…');
    var el = $('mprog');
    if (el) { el.textContent = 'прогресс: 0%'; el.style.color = ''; }
  };

  /* T1.6: «Отмена» — MapDownloader.cancel по ключу выбранного региона. */
  var cancelBtn = $('mcancel');
  if (cancelBtn) cancelBtn.onclick = function () {
    var sel = $('mregion');
    if (!sel || !sel.value) { st('ВЫБЕРИТЕ РЕГИОН В СПИСКЕ ДЛЯ ОТМЕНЫ'); return; }
    cmd('regionCancel', sel.value);
    st('ОТМЕНА СКАЧИВАНИЯ: ' + sel.value);
  };

  var delBtn = $('mdelete');
  if (delBtn) delBtn.onclick = function () {
    var sel = $('mregion');
    if (!sel || !sel.value) return;
    cmd('regionDelete', sel.value);
    st('РЕГИОН УДАЛЯЕТСЯ: ' + sel.value);
  };

  /* R4-UX (ОТДЕЛЬНЫЙ фикс от авто-пути): ручной выбор готового региона в
     #mregion — перестроить участок вокруг ЕГО центра без перезапуска.
     Гарды: (1) только ready-регионы — not-ready даёт статус без forceReload;
     (2) идемпотентно — повторный выбор того же ключа = no-op (lastShownKey);
     (3) правило D1 (автоподбор по покрытию) не ломается: ручной показ только
     по явному выбору пользователя; координаты — из записи regionList
     (r.lat0/r.lon0) через LN.forceReloadArea. */
  var lastShownKey = null;
  var regionSel = $('mregion');
  if (regionSel) {
    regionSel.onchange = function () {
      var key = this.value;
      if (!key) return; // пустой выбор — no-op
      if (key === lastShownKey) return; // идемпотентно: тот же регион — no-op
      var region = null;
      for (var i = 0; i < regionList.length; i++) {
        if (regionList[i].key === key) { region = regionList[i]; break; }
      }
      if (!region) { st('РЕГИОН НЕ НАЙДЕН: ' + key); return; }
      if (!region.ready) { st('РЕГИОН ЕЩЁ НЕ ЗАГРУЖЕН: ' + key); return; }
      if (window.LN_DEBUG) console.warn('[D0] onchange #mregion: показываю ' + key +
        ' @ ' + region.lat0 + ',' + region.lon0);
      lastShownKey = key;
      /* D1-P1 гард «GPS вне региона»: если у пеленгатора ЕСТЬ фикс и выбранный
         регион его НЕ покрывает — перестраиваем всё равно вокруг выбранного
         региона (ручной выбор приоритетнее авто-правила D1), но ЧЕСТНО помечаем,
         что текущий GPS-фикс лежит вне этого региона. Пользователь не должен
         думать, что карта «сломалась»: точка на канве останется на своём месте,
         а участок перестроится вокруг центра выбранного региона. */
      var op = LN._ownPos;
      var gpsOutside = !!(op && op.lat != null && op.lon != null && !regionCovers(region, op.lat, op.lon));
      var statusMsg = 'ПОКАЗ РЕГИОНА: ' + key + ' @ ' +
        region.lat0.toFixed(5) + ', ' + region.lon0.toFixed(5);
      if (gpsOutside) statusMsg += ' · GPS вне региона (фикс ' +
        op.lat.toFixed(4) + ',' + op.lon.toFixed(4) + ')';
      st(statusMsg);
      if (window.LN_DEBUG && gpsOutside) console.warn('[D0] onchange #mregion: GPS вне выбранного ' +
        key + ' — ownPos=' + op.lat + ',' + op.lon);
      if (LN.forceReloadArea) LN.forceReloadArea(region.lat0, region.lon0);
      else if (LN.setTarget) LN.setTarget(region.lat0, region.lon0);
    };
  }

  /* ── Кэширующий рендер DEM в offscreen-canvas (z12–z14) ───────────────── */

  var SIZE_KM = 9;

  /* Зум Terrarium под масштаб страницы zoom (0.6–4): далеко — z12 (≈38 м/px),
     ближе — z13 (≈19 м/px). Ревизия 3.1: максимум 13 — Mapterhorn z14 НЕ
     отдаёт (404); z12@512px даёт нативный z13@256px. Кэш перестраивается
     при смене зума: приближение даёт РЕАЛЬНОЕ разрешение. Пропуски
     заполняются интерполяцией, картинка не рвётся. */
  function zoomFor(pageZoom) {
    if (pageZoom >= 1.3) return 13;
    return 12;
  }

  function terrariumH(d, p) {
    // h = R*256 + G + B/256 - 32768; sentinel <= -32000 → NaN
    var h = d[p] * 256 + d[p + 1] + d[p + 2] / 256 - 32768;
    return h <= -32000 ? NaN : h;
  }

  /* Fallback для offline-регионов без DEM (OSM/топо-only). Совпадает с
     demoElev() в lora-navigator.html, чтобы источник не отличался визуально. */
  function demoElevForOffline(R, N) {
    var Z = new Float32Array((N + 1) * (N + 1));
    for (var j = 0; j <= N; j++) {
      for (var i = 0; i <= N; i++) {
        var x = -R + i * 2 * R / N, y = -R + j * 2 * R / N;
        Z[j * (N + 1) + i] = 300 + 60 * Math.sin(x / 400) * Math.cos(y / 500) + 30 * Math.sin((x + y) / 260);
      }
    }
    return Z;
  }

  /* Целочисленная проекция Web Mercator (номер тайла x,y при зуме z). */
  function tileXY(lat, lon, z) {
    var n = Math.pow(2, z);
    var r = lat * Math.PI / 180;
    return [
      Math.floor((lon + 180) / 360 * n),
      Math.floor((1 - Math.log(Math.tan(r) + 1 / Math.cos(r)) / Math.PI) / 2 * n),
    ];
  }

  /* D1: АВТОПОДБОР региона ПО ПОКРЫТИЮ. Регион подходит, если точка
     попадает в его bbox с допуском 1 км (не «порог по центру»): точка в
     10 км за границей чужой регион НЕ подхватывает. Из нескольких
     подходящих — ближайший по центру. Логика продублирована нативно
     (MapDownloader.regionCovers) — тесты на RuleParity. */
  function regionCovers(r, lat, lon) {
    var sizeKm = r.sizeKm || 9;
    var tolLat = (sizeKm / 2 + 1) / 110.54;                 // ° широты, +1 км
    var mLon = Math.max(1, 111.32 * Math.cos(lat * Math.PI / 180));
    var tolLon = (sizeKm / 2 + 1) / mLon;                   // ° долготы, +1 км
    return Math.abs(lat - r.lat0) <= tolLat && Math.abs(lon - r.lon0) <= tolLon;
  }
  /* R=1500 м — половина стороны участка рендера (константа loadOfflineArea:
     RR=1500). Регион «надёжен на участок», если его половина (sizeKm/2 км)
     ≥ AREA_HALF_KM + запас на стык тайлов. Малый регион 3×3 км (half=1.5 км)
     НЕ накрывает участок R=1500 м целиком → на стыке 404 → DEM пуст →
     «серая область». Берём регион, реально покрывающий весь участок. */
  var AREA_HALF_KM = 1.5; // R=1500 м участка рендера
  /* Покрытие участка регионом: запас 1 км на стык/дрейф GPS. */
  function regionCoversArea(r) {
    var sizeKm = r.sizeKm || 9;
    return (sizeKm / 2) >= (AREA_HALF_KM + 1);
  }
  function nearestRegion(lat0, lon0) {
    var covering = []; // покрывают ВЕСЬ участок рендера
    var anyCover = []; // хотя бы точку (старое правило bbox+1км)
    regionList.forEach(function (r) {
      if (!r.ready) return;
      if (!regionCovers(r, lat0, lon0)) return;
      anyCover.push(r);
      if (regionCoversArea(r)) covering.push(r);
    });
    /* Предпочитаем регион, накрывающий весь участок; при нескольких —
       наибольший (больше гарантированно всех тайлов), затем ближайший. */
    var pool = covering.length ? covering : anyCover;
    var best = null, bs = -1, bd = 1e9;
    pool.forEach(function (r) {
      var d = Math.hypot(r.lat0 - lat0, r.lon0 - lon0);
      var sizeKm = r.sizeKm || 9;
      /* Скоринг: сначала покрытие участка (sizeKm), потом близость к точке. */
      if (sizeKm > bs + 1e-6 || (Math.abs(sizeKm - bs) < 1e-6 && d < bd)) {
        bs = sizeKm; bd = d; best = r;
      }
    });
    return best;
  }

  /* R4/2.5: АВТОПОДХВАТ готового региона. Вызывается из onRegionList и из
     onDownloadProgress(SUCCEEDED). Если у пеленгатора есть фикс (LN._ownPos)
     и готовый регион его ПОКРЫВАЕТ (regionCovers, правило D1) — просим
     HTML перестроить текущий участок (LN.reloadArea → ensureAreaAround).
     После перестройки #info обязан показать «ОФЛАЙН-РЕГИОН <key>» без
     перезапуска и без смещения точки.

     ВАЖНО про дедуп: ключ запоминается ТОЛЬКО после подтверждённого успеха
     (A построен и его источник — именно этот регион). Раньше ключ ставился
     ДО попытки: если loadOfflineArea в тот момент вернула null (порт ещё не
     пришёл, участка нет, OSM/DEM ещё не читается), ключ оставался
     запомненным и повторной попытки НЕ БЫЛО НИКОГДА — «регион скачан, но
     на карте его нет» до перезапуска приложения. Теперь неудача
     освобождает ключ, и следующий onRegionList/onDownloadProgress
     повторяет попытку.

     D1-FIX (доказан трассами 22:41:33): если ЗАПОМНИВШИЙСЯ регион исчез из
     ГОТОВЫХ (удалён/перезалит — тот же ключ), ключ сбрасывается — иначе
     «выход — ключ уже X» блокировал живую перестройку до перезапуска
     приложения (линк (c): lastCoveredKey залипал). */
  var lastCoveredKey = null;
  function maybeReloadForRegion() {
    /* Ключ валиден, только пока соответствующий регион ЕЩЁ в ready-списке. */
    if (lastCoveredKey) {
      var stillReady = false;
      for (var ri = 0; ri < regionList.length; ri++) {
        if (regionList[ri].key === lastCoveredKey && regionList[ri].ready) {
          stillReady = true; break;
        }
      }
      if (!stillReady) {
        if (window.LN_DEBUG) console.warn('[D0] maybeReloadForRegion: ключ ' +
          lastCoveredKey + ' больше не ready — сброс (D1-FIX линк c)');
        lastCoveredKey = null;
      }
    }
    var dlog0 = window.LN_DEBUG ? function (m) { console.warn('[D0] ' + m); } : function () {};
    dlog0('maybeReloadForRegion: вход ownPos=' + JSON.stringify(LN._ownPos) +
      ' tgt=' + LN._tgtNative + ',' + LN._tgtLat + ',' + LN._tgtLon +
      ' lastCoveredKey=' + lastCoveredKey);

    var op = LN._ownPos;
    var lat = op && op.lat != null ? op.lat : null;
    var lon = op && op.lon != null ? op.lon : null;
    /* R2 (D2-фикс, полевые 24.12): фолбэк центра на ЦЕЛЬ УБРАН — участок
       перестраивается только вокруг своей позиции. Раньше ложная цель
       (last-known маяка без GNSS) утягивала here участок на старый район
       через минуту после холодного старта (синяя точка «прыгала»). */
    if (lat == null || lon == null) {
      dlog0('maybeReloadForRegion: выход — нет ownPos (линк d; фолбэк на цель запрещён R2)');
      return;
    }
    var r = nearestRegion(lat, lon);
    dlog0('maybeReloadForRegion: (' + lat + ',' + lon + ') nearestRegion=' +
      (r ? r.key : 'null') + ' lastCoveredKey=' + lastCoveredKey);
    if (!r) { lastCoveredKey = null; return; }
    if (r.key === lastCoveredKey) { dlog0('maybeReloadForRegion: выход — ключ уже ' + r.key); return; }
    lastCoveredKey = r.key;
    if (!LN.reloadArea) { dlog0('maybeReloadForRegion: выход — нет LN.reloadArea'); return; }
    st('РЕГИОН ГОТОВ: ' + r.key + ' — участок перестраивается офлайн');
    dlog0('maybeReloadForRegion: forceReloadArea(' + lat + ',' + lon + ') key=' + r.key);
    if (LN.forceReloadArea) LN.forceReloadArea(lat, lon);
    else LN.reloadArea();
    /* Успех подтверждаем асинхронно: если участок не построился
       (loadOfflineArea вернула null / A не обновился), ключ сбрасываем —
       на следующий onRegionList будет новая попытка. */
    setTimeout(function () {
      /* A объявлена в inline-IIFE lora-navigator.html и из bridge.js НЕ видна:
         прямое обращение давало ReferenceError: A is not defined (лог chromium),
         maybeReloadForRegion умирал на этой строке — готовый регион не
         подтверждался и не перестраивался. Единственная публичная проверка —
         LN._areaSrc ('ОФЛАЙН-РЕГИОН <key>'), который build() выставляет
         перед отрисовкой участка. */
      dlog0('4s-подтверждение: LN._areaSrc=' + LN._areaSrc + ' ожидаем ' + r.key);
      if (!LN._areaSrc || LN._areaSrc.indexOf(r.key) < 0) {
        lastCoveredKey = null;
        dlog0('4s-подтверждение: ПРОВАЛ — ключ сброшен (линк e?)');
        return;
      }
      if (LN._areaSrc && LN._areaSrc.indexOf(r.key) < 0) lastCoveredKey = null;
    }, 4000);
  }

  /* ══ T2.2: ЕДИНЫЙ ОФЛАЙН-ПАЙПЛАЙН — loadOfflineArea ══════════════════════
     Строит данные участка для штатного build() из нативного региона:
       1. nearestRegion(lat,lon) — готовый регион, ПОКРЫВАЮЩИЙ точку (D1);
       2. DEM z14 с http://127.0.0.1:PORT/dem/<key>/14/… → высота в сетку
          W×W (как getElev: R=1500 м вокруг цели, N=110, W=111);
       3. osm.json с /osm/<key>.json (опционально — нет файла = нет подложки).
     Возвращает null, если региона нет или DEM пуст — loadArea пойдёт дальше
     (IndexedDB → онлайн → демо). Сетевых запросов, кроме 127.0.0.1, нет.

     Фаза 7: дополнительно osm_index.json с /osm_index/<key>.json — лёгкий
     пространственный индекс для ВЕКТОРНОГО оверлея. Фетч и парсинг — ОДИН
     РАЗ при загрузке региона (НЕ в rAF-цикле drawMap): распарсенный объект
     едет в build() как d.osmIndex → A.osmIndex. 404 (старый регион без
     индекса) → osmIndex=null → честный fallback на растровый путь. */
  async function fetchOsmIndex(regionKey) {
    try {
      var r = await fetch('http://127.0.0.1:' + PORT + '/osm_index/' + encodeURIComponent(regionKey) + '.json');
      if (!r.ok) return null; // 404: старый регион без индекса — растровый путь
      var idx = await r.json();
      // Валидация формата: version + buckets — иначе считаем индекс битым
      // (повреждённый файл → fallback, SPEC E: console.warn + растровый путь).
      if (!idx || idx.version !== 1 || !Array.isArray(idx.buckets)) {
        if (window.LN_DEBUG) console.warn('osm_index: невалидный формат — fallback на растр');
        return null;
      }
      return idx;
    } catch (e) {
      if (window.LN_DEBUG) console.warn('osm_index fetch failed:', e && e.message);
      return null;
    }
  }
  function pxX(lon, z) { return (lon + 180) / 360 * Math.pow(2, z) * 256; }
  function pxY(lat, z) {
    var r = lat * Math.PI / 180;
    return (1 - Math.log(Math.tan(r) + 1 / Math.cos(r)) / Math.PI) / 2 * Math.pow(2, z) * 256;
  }

  async function loadOfflineArea(lat, lon) {
    var dlog = window.LN_DEBUG
      ? function (m) { console.warn('offline:', m); } : function () {};
    dlog('loadOfflineArea(' + lat + ',' + lon + ') PORT=' + PORT +
      ' регионов=' + regionList.length + ' готовых=' +
      regionList.filter(function (r) { return r.ready; }).length);
    if (PORT <= 0) { dlog('нет PORT'); return null; }
    var region = nearestRegion(lat, lon);
    if (window.LN_DEBUG) console.warn('[D0] loadOfflineArea: вызван lat=' + lat + ' lon=' + lon +
      ' регионов=' + regionList.length + ' готовых=' + regionList.filter(function(r){return r.ready;}).length +
      ' nearestRegion=' + (region ? region.key : 'null'));
    if (!region) {
      dlog('регион, покрывающий точку (bbox + 1 км), не найден');
      return null;
    }
    dlog('регион ' + region.key + ' z14');
    console.warn('[LN.maps] region found:', region.key, 'hasDem=' + region.hasDem, 'PORT=' + PORT);

    /* ── ПРОВЕРКА: есть ли бинарный DEM-файл? ──────────────── */
    if (PORT > 0 && region && region.hasDem) {
      try {
        var binResp = await fetch('http://127.0.0.1:' + PORT + '/dem_grid/' + encodeURIComponent(region.key) + '.bin');
        if (binResp.ok) {
          var buffer = await binResp.arrayBuffer();
          var view = new DataView(buffer);

          // Ревизия 3.1 / U2: читатель dem_grid v2. Заголовок 68 байт
          // (magic "LNDM", version=2, rows, cols, latNorth, lonWest, dLat,
          // dLon, rowOrder, source[16]); heights — Float32 со смещения 68.
          // КАЖДОЕ чтение DataView — littleEndian=true (по умолчанию BIG → мусор).
          // v1 (без magic): rowOrder=ЮГ, геометрии нет — bbox из региона.
          // RR_bin/dLa_bin/dLo_bin УДАЛЕНЫ: поля берутся ИЗ ЗАГОЛОВКА.
          var HEADER_V2 = 68;
          var isV2 = buffer.byteLength >= HEADER_V2 &&
            view.getUint8(0) === 0x4C && view.getUint8(1) === 0x4E && // "LN"
            view.getUint8(2) === 0x44 && view.getUint8(3) === 0x4D;   // "DM"

          var rows, cols, rawZ;
          var latNorth, lonWest, dLat, dLon, rowOrderNorth;

          if (isV2) {
            var version = view.getInt32(4, true);
            rows = view.getInt32(8, true);
            cols = view.getInt32(12, true);
            latNorth = view.getFloat64(16, true);
            lonWest = view.getFloat64(24, true);
            dLat = view.getFloat64(32, true);
            dLon = view.getFloat64(40, true);
            rowOrderNorth = view.getInt32(48, true) === 1;
            if (version !== 2 || rows <= 0 || cols <= 0 ||
                buffer.byteLength < HEADER_V2 + rows * cols * 4) {
              throw new Error('dem_grid v2 повреждён: version=' + version +
                ' rows=' + rows + ' cols=' + cols);
            }
            rawZ = new Float32Array(rows * cols);
            for (var ri = 0; ri < rows * cols; ri++) {
              rawZ[ri] = view.getFloat32(HEADER_V2 + ri * 4, true);
            }
          } else {
            // v1: rows/cols в начале, heights с 8; ориентация — ЮГ (row0 = юг).
            rows = view.getInt32(0, true);
            cols = view.getInt32(4, true);
            if (rows <= 0 || cols <= 0 || buffer.byteLength < 8 + rows * cols * 4) {
              throw new Error('dem_grid v1 повреждён');
            }
            rawZ = new Float32Array(rows * cols);
            for (var rj = 0; rj < rows * cols; rj++) {
              rawZ[rj] = view.getFloat32(8 + rj * 4, true);
            }
            // Геометрия v1 выводится из bbox региона (как раньше).
            var halfM_v1 = (region.sizeKm || 9) * 1000 / 2;
            var mLon_v1 = 111320 * Math.cos(region.lat0 * Math.PI / 180);
            latNorth = region.lat0 + halfM_v1 / 110540;
            lonWest = region.lon0 - halfM_v1 / mLon_v1;
            dLat = (region.sizeKm || 9) * 1000 / (rows - 1) / 110540;
            dLon = (region.sizeKm || 9) * 1000 / (cols - 1) / mLon_v1;
            rowOrderNorth = false;
          }

          console.warn('[LN.maps] DEM loaded from bin file:',
            (isV2 ? 'v2' : 'v1') + ' ' + rows + '×' + cols + ' = ' + (rows * cols) +
            ' points, rowOrderNorth=' + rowOrderNorth);

          // Маппинг сетки региона в сетку участка 111×111 (R=1500 м)
          var RR_bin = 1500, NN_bin = 110, WW_bin = NN_bin + 1;
          var Zg = new Float32Array(WW_bin * WW_bin);
          var k_bin = 111320 * Math.cos(lat * Math.PI / 180);

          for (var j = 0; j < WW_bin; j++) {
            for (var i = 0; i < WW_bin; i++) {
              // Координаты пикселя участка (3×3 км вокруг lat, lon).
              // K1-фикс: row0 участка = СЕВЕР. curLat ОБЯЗАН начинаться с ЮГА
              // (-RR при j=0) — иначе bjf индексируется от СЕВЕРА и рельеф
              // ЗЕРКАЛится (строка 0 участка брала;heighty юг региона).
              // Индексация bj ниже (rowOrderNorth ? round(bjf) : ...) НЕ меняется.
              var curLat = lat + (-RR_bin + j * 2 * RR_bin / NN_bin) / 110540;
              var curLon = lon + (-RR_bin + i * 2 * RR_bin / NN_bin) / k_bin;

              // Индекс в сетке региона: строка — от СЕВЕРА (rowOrder=1, v2)
              // или от ЮГА (rowOrder=0, v1); столбец — всегда от ЗАПАДА.
              // Geometрия берётся ИЗ ЗАГОЛОВКА (latNorth/lonWest/dLat/dLon),
              // не из bbox региона — parity с Kotlin-ридером точный.
              var bjf = (latNorth - curLat) / dLat;
              var bj = rowOrderNorth ? Math.round(bjf)
                : (rows - 1) - Math.round(bjf);
              var bi = Math.round((curLon - lonWest) / dLon);

              if (bi >= 0 && bi < cols && bj >= 0 && bj < rows) {
                var val = rawZ[bj * cols + bi];
                // NaN внутри региона → 0 (заполнится медианой ниже)
                Zg[j * WW_bin + i] = (val === val) ? val : 0;
              } else {
                Zg[j * WW_bin + i] = NaN; // За регионом — нет данных
              }
            }
          }

          // Нормализация: NaN внутри региона → медиана валидных значений
          // (сортировка — иначе «медиана» брала неотсортированный элемент).
          var validZ = [];
          for (var vi = 0; vi < Zg.length; vi++) {
            if (Zg[vi] === Zg[vi] && Zg[vi] !== 0) validZ.push(Zg[vi]); // not NaN and not 0
          }
          if (validZ.length > 0) {
            validZ.sort(function (a, b) { return a - b; });
            var median = validZ[Math.floor(validZ.length / 2)];
            for (var vm = 0; vm < Zg.length; vm++) {
              if (Zg[vm] !== Zg[vm]) Zg[vm] = median; // NaN → медиана
            }
          }

          // OSM: загружаем osm.json И osm_index.json ПАРАЛЛЕЛЬНО.
          // osm.json (~10 МБ) нужен для hasOsm=true → тёмная тактическая
          // палитра #1b1f24 в build(). osm_index.json (~50 КБ) — для
          // векторного оверлея (Phase 7). Promise.all: оба запроса идут
          // одновременно, SocketTimeout=15s в TileFileServer покрывает
          // холодное чтение. Если какой-то из файлов недоступен —
          // graceful fallback без обрывания другого.
          var osm = { elements: [] };
          var osmIndex = null;
          var fetchResults = await Promise.all([
            fetch('http://127.0.0.1:' + PORT + '/osm/' + encodeURIComponent(region.key) + '.json')
              .then(function (r) { return r.ok ? r.json() : null; })
              .catch(function (e) { if (window.LN_DEBUG) console.warn('[LN.maps] osm.json fetch failed:', e && e.message); return null; }),
            fetchOsmIndex(region.key).catch(function () { return null; }),
          ]);
          osm = fetchResults[0] || { elements: [] };
          osmIndex = fetchResults[1];

          var topo = !!region.hasTopo;
          // U4: источник DEM для атрибуции в #info (из заголовка v2 / вывода v1).
          var demSrc = isV2 ? (function () {
            var s = '';
            for (var si = 52; si < 68; si++) {
              var ch = view.getUint8(si, true);
              if (ch === 0) break;
              s += String.fromCharCode(ch);
            }
            return s;
          })() : 'open-meteo';
          return { Z: Zg, osm: osm, osmIndex: osmIndex, key: region.key, lat0: lat, lon0: lon, topo: topo, noDem: false, demSource: demSrc };
        }
      } catch (e) {
        console.warn('[LN.maps] Failed to read dem_grid.bin:', e);
      }
    }
    /* ── КОНЕЦ ПРОВЕРКИ ────────────────────────────────────────── */

    // Ревизия 3.1: максимальный зум DEM — 13 (Mapterhorn z14 не отдаёт, 404).
    var Z = 13;
    var RR = 1500, NN = 110, WW = NN + 1; // те же константы, что в lora-navigator.html
    var k = 111320 * Math.cos(lat * Math.PI / 180);
    var dLa = RR / 110540, dLo = RR / k;
    /* Область тайлов под 3×3 км вокруг цели (z14) */
    var x0 = Math.floor(pxX(lon - dLo, Z) / 256), x1 = Math.floor(pxX(lon + dLo, Z) / 256);
    var y0 = Math.floor(pxY(lat + dLa, Z) / 256), y1 = Math.floor(pxY(lat - dLa, Z) / 256);
    var spanX = x1 - x0 + 1, spanY = y1 - y0 + 1;
    if (spanX > 8 || spanY > 8) {
      dlog('область тайлов ' + spanX + '×' + spanY + ' > 8 — отказ');
      return null; // страховка: некачественный выбор
    }
    var cv = document.createElement('canvas');
    cv.width = spanX * 256; cv.height = spanY * 256;
    var c = cv.getContext('2d');
    var jobs = [];
    var nOk = 0, nErr = 0;
    for (var tx = x0; tx <= x1; tx++) {
      for (var ty = y0; ty <= y1; ty++) {
        (function (tx, ty) {
          jobs.push(new Promise(function (ok) {
            var im = new Image();
            im.crossOrigin = 'anonymous';
            im.onload = function () {
              try { c.drawImage(im, (tx - x0) * 256, (ty - y0) * 256); nOk++; } catch (e) { dlog('drawImage err: ' + e.message); }
              ok();
            };
            im.onerror = function () { nErr++; dlog('tile ERROR ' + tx + '/' + ty + ' (404/blocked)'); ok(); };
            im.src = 'http://127.0.0.1:' + PORT + '/dem/' + encodeURIComponent(region.key) + '/' + Z + '/' + tx + '/' + ty + '.png';
          }));
        })(tx, ty);
      }
    }
    await Promise.all(jobs);
    dlog('загружено тайлов: ok=' + nOk + ' err=' + nErr + ' сетка ' + cv.width + '×' + cv.height);
    var D;
    try { D = c.getImageData(0, 0, cv.width, cv.height).data; } catch (e) { dlog('getImageData err: ' + e.message); return null; }
    /* Выборка высот в сетку W×W (nearest-pixel, как getElev) */
    var Zg = new Float32Array(WW * WW), any = false;
    for (var j = 0; j < WW; j++) {
      for (var i = 0; i < WW; i++) {
        var la = lat + (-RR + j * 2 * RR / NN) / 110540;
        var lo = lon + (-RR + i * 2 * RR / NN) / k;
        var X = Math.round(pxX(lo, Z) - x0 * 256), Y = Math.round(pxY(la, Z) - y0 * 256);
        X = Math.max(0, Math.min(cv.width - 1, X));
        Y = Math.max(0, Math.min(cv.height - 1, Y));
        var p = (Y * cv.width + X) * 4;
        var h = (D[p + 3] === 0) ? NaN : terrariumH(D, p);
        if (h === h) any = true;
        Zg[j * WW + i] = h;
      }
    }
    /* osm.json — опционально (404 = регион без подложки). */
    var osm = { elements: [] };
    var hasOsm = false;
    try {
      var r2 = await fetch('http://127.0.0.1:' + PORT + '/osm/' + encodeURIComponent(region.key) + '.json');
      if (r2.ok) { osm = await r2.json(); hasOsm = true; }
    } catch (e) { /* нет osm.json — рельеф без подложки */ }
    /* Фаза 7: векторный индекс — один фетч+парсинг на загрузку региона
       (404 = старый регион → osmIndex=null → растровый путь). */
    var osmIndex = await fetchOsmIndex(region.key);
    var topo = !!region.hasTopo;
    /* Регион, скачанный когда AWS Terrarium был недоступен, может содержать
       только OSM/топо. Тогда не возвращаем null: build() отрисует подложку
       поверх демо-рельефа, а выбор региона перестанет выглядеть «пустым». */
    if (!any && !hasOsm && !topo) {
      dlog('DEM пуст и OSM/топо нет после выборки');
      return null;
    }
    if (!any) Zg = demoElevForOffline(RR, NN);
    // U4: растровый путь — источник DEM всегда Mapterhorn (z13, единственное
    // покрытие в цепочке).
    return { Z: Zg, osm: osm, osmIndex: osmIndex, key: region.key, lat0: lat, lon0: lon, topo: topo, noDem: !any, demSource: 'mapterhorn' };
  }

  function buildRegionCache(region, zoom) {
    if (building) return;
    building = true;
    var lat = region.lat0, lon = region.lon0, key = region.key;
    var t0 = tileXY(lat, lon, zoom);
    var mPerPx = 156543.03392 * Math.cos(lat * Math.PI / 180) / Math.pow(2, zoom);
    var halfPx = (SIZE_KM * 1000 / 2) / mPerPx;
    var span = Math.max(1, Math.ceil(halfPx / 256));
    var W = (span * 2 + 1) * 256, H = W;
    var cv = document.createElement('canvas');
    cv.width = W; cv.height = H;
    var c = cv.getContext('2d');
    var jobs = [];
    for (var dx = -span; dx <= span; dx++) {
      for (var dy = -span; dy <= span; dy++) {
        (function (tx, ty) {
          jobs.push(new Promise(function (ok) {
            var im = new Image();
            im.crossOrigin = 'anonymous';
            im.onload = function () {
              try { c.drawImage(im, (tx - t0[0] + span) * 256, (ty - t0[1] + span) * 256); } catch (e) {}
              ok();
            };
            im.onerror = ok; // 404 (не скачан этот зум / нет покрытия) — пропускаем
            im.src = 'http://127.0.0.1:' + PORT + '/dem/' + key + '/' + zoom + '/' + tx + '/' + ty + '.png';
          }));
        })(t0[0] + dx, t0[1] + dy);
      }
    }
    Promise.all(jobs).then(async function () {
      /* A5: синхронные per-pixel проходы (до ~1.6M px на z14) блокировали
         renderer-thread на сотни мс — весь JS вставал, включая применение
         курса и rAF: компас замирал при построении кэша (регрессия
         «offline maps try»). Теперь: полосы ≤64 строк, между полосами
         yield в event loop; building=true до полного завершения;
         cacheCanvas присваивается ТОЛЬКО в конце. renderFrame не менялся. */
      var BAND = 64; // строк в полосе: ≤50 мс задачи на SD732G
      var yieldNow = function () { return new Promise(function (r) { setTimeout(r, 0); }); };
      var tBuild = nowMs(), worst = 0;
      var D;
      try { D = c.getImageData(0, 0, W, H).data; } catch (e) { building = false; cacheCanvas = null; return; }
      // 1) Матрица высот; непрозрачный альфа-канал = тайл реально загружен.
      // getImageData+heights — атомарная задача (не рвётся): меряем за LN_DEBUG.
      var tPix = nowMs();
      var Z = new Float32Array(W * H);
      var zmin = 1e9, zmax = -1e9, any = false;
      for (var i = 0; i < W * H; i++) {
        if (D[i * 4 + 3] === 0) continue; // тайл не загружен — останется NaN
        var h = terrariumH(D, i * 4);
        Z[i] = h;
        if (h === h) { any = true; if (h < zmin) zmin = h; if (h > zmax) zmax = h; }
      }
      if (window.LN_DEBUG) console.warn('dem: heights ' + Math.round(nowMs() - tPix) + ' мс');
      if (!any || zmax <= zmin) {
        building = false;
        cacheCanvas = null; cacheKey = null;
        st('DEM ПУСТ: ' + key + ' z' + zoom + ' — нет покрытия');
        return;
      }
      // 2) Заполнение пропусков (не скачанные z13/z14): diffusion 2 прохода.
      // Полосы по 64 строки: значение строки j зависит только от j−1 и j+1,
      // поэтому граница полосы «свежая» — результат идентичен одному проходу.
      for (var pass = 0; pass < 2; pass++) {
        for (var j0 = 1; j0 < H - 1; j0 += BAND) {
          var j1 = Math.min(j0 + BAND, H - 1);
          var tB = nowMs();
          for (var j = j0; j < j1; j++) for (var ii = 1; ii < W - 1; ii++) {
            var k = j * W + ii;
            if (Z[k] === Z[k]) continue;
            var s = 0, n = 0;
            if (Z[k - 1] === Z[k - 1]) { s += Z[k - 1]; n++; }
            if (Z[k + 1] === Z[k + 1]) { s += Z[k + 1]; n++; }
            if (Z[k - W] === Z[k - W]) { s += Z[k - W]; n++; }
            if (Z[k + W] === Z[k + W]) { s += Z[k + W]; n++; }
            if (n) Z[k] = s / n;
          }
          if (nowMs() - tB > worst) worst = nowMs() - tB;
          await yieldNow();
        }
      }
      // 3) Hillshade + горизонтали в один буферный canvas (построчно —
      // пиксель jj читает только Z, состояние не несёт: чанковка безопасна)
      var out = document.createElement('canvas');
      out.width = W; out.height = H;
      var o = out.getContext('2d');
      var img = o.createImageData(W, H), OD = img.data;
      var ivl = 10; // горизонтали каждые 10 м
      for (var jj0 = 0; jj0 < H; jj0 += BAND) {
        var jj1 = Math.min(jj0 + BAND, H);
        var tC = nowMs();
        for (var jj = jj0; jj < jj1; jj++) {
          for (var iii = 0; iii < W; iii++) {
            var kk = jj * W + iii;
            var hz = Z[kk];
            if (hz !== hz) { OD[kk * 4 + 3] = 0; continue; }
            var hr = Z[iii < W - 1 ? kk + 1 : kk];
            var hd = Z[jj < H - 1 ? kk + W : kk];
            var sh = Math.max(0.55, Math.min(1.45, 1 + ((hr - hz) - (hd - hz)) * 0.012));
            var t = (hz - zmin) / (zmax - zmin);
            OD[kk * 4] = Math.min(255, (22 + t * 150) * sh);
            OD[kk * 4 + 1] = Math.min(255, (58 + t * 118) * sh);
            OD[kk * 4 + 2] = Math.min(255, (26 + t * 78) * sh);
            OD[kk * 4 + 3] = 255;
            if ((Math.floor(hz / ivl) !== Math.floor(hr / ivl)) ||
                (Math.floor(hz / ivl) !== Math.floor(hd / ivl))) {
              OD[kk * 4] = 217; OD[kk * 4 + 1] = 161; OD[kk * 4 + 2] = 59;
            }
          }
        }
        if (nowMs() - tC > worst) worst = nowMs() - tC;
        await yieldNow();
      }
      o.putImageData(img, 0, 0);
      /* Кэш виден рендеру только ЦЕЛИКОМ и в конце — renderFrame никогда
         не прочитает半成品-состояние. building снимаем после публикации. */
      cacheCanvas = out;
      cacheZoom = zoom;
      cacheKey = key;
      building = false;
      if (window.LN_DEBUG) console.warn('dem: построено ' + Math.round(nowMs() - tBuild) +
        ' мс, худшая задача ' + Math.round(worst) + ' мс');
      st('РЕЛЬЕФ ГОТОВ: ' + key + ' · z' + zoom + ' · ' +
         (Math.round(mPerPx * 10) / 10) + ' м/px · горизонтали 10 м');
    }).catch(function () {
      building = false;
      cacheCanvas = null;
      cacheKey = null;
    });
  }

  /* T2.3: renderFrame УДАЛЁН. Офлайн-DEM больше не подменяет drawMap:
     loadOfflineArea() кладёт сетку З/ЦВЕТ в A.Z/A.cols штатного build(),
     поэтому цель/трек/эллипс области/линия «ИДИТЕ» рисуются всегда.
     «Карты на карте» УДАЛЕНЫ: рельеф рендерится всегда при наличии
     региона и порта (buildRegionCache/cacheCanvas — легаси-кэш зумов,
     не рисует ничего сам по себе). */

  /* E2/E3: ТОПОСЛОЙ БЕЗ КНОПКИ. Нативная часть кладёт растр в
     filesDir/maps/<key>/topo/ и отдаёт его на /topo/<key>/<z>/<x>/<y>.png.
     Если у АКТИВНОГО региона есть топотайлы (hasTopo из regionList) —
     loadOfflineArea помечает участок topo:true, а build() (HTML) рисует
     такую подложку всегда и печатает ОБЯЗАТЕЛЬНУЮ атрибуцию:
     «© OpenStreetMap contributors, SRTM | © OpenTopoMap (CC-BY-SA)».
     Топотайлов нет — штатный рендер: hillshade + горизонтали 10 м,
     атрибуция не печатается.
     ВАЖНО: тайлы tile.openstreetmap.org НЕ качаются (bulk/offline запрещён). */

  /* F1: источник участка («ОФЛАЙН-РЕГИОН <key>» / «КЭШ» / «ОНЛАЙН» /
     «ДЕМО-РЕЛЬЕФ») печатаЕТСЯ единственно в #info под канвой — это делает
     build() в lora-navigator.html. #st остаётся только для событий. */
  LN.setAreaSource = function () { /* намеренно no-op: см. #info выше */ };

  /* ── Инициализация без гонок: спрашиваем порт у Kotlin сами ───────────── */
  /* Панель показываем СРАЗУ (до ответа mapsPort): переключателей больше нет,
     панели нечего «включать» (display:none в HTML — только для браузерного
     режима, где Android-моста нет). */
  var panel0 = $('mapsPanel');
  if (panel0) panel0.style.display = 'flex';
  paintPanel();
  cmd('mapsPort');

  } catch (bootErr) { bootError(bootErr); }
})();
