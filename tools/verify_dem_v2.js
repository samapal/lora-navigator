#!/usr/bin/env node
/* verify_dem_v2.js — РУЧНАЯ проверка dem_grid.bin v2 через НАСТОЯЩИЙ DataView.
 *
 * НЕ часть CI (Node.js в сборке приложения не нужен). Нужен, чтобы поймать то,
 * что пропускает Kotlin-симуляция ридера: реальное поведение JS DataView,
 * которое по умолчанию BIG-endian.
 *
 * Логика чтения намеренно повторяет app/src/main/assets/bridge.js (оффсеты,
 * littleEndian=true, обработка rowOrder). Если этот скрипт и bridge.js когда-то
 * разойдутся — parity сломается, и это надо увидеть.
 *
 * ## Запуск
 *   1. Сгенерировать фикстур (JVM-тест кладёт его в build/):
 *        ./gradlew :app:testDebugUnitTest --tests DemV2ParityTest
 *   2. Проверить:
 *        node tools/verify_dem_v2.js app/build/dem_v2_fixture.bin
 *      Без аргумента ищется app/build/dem_v2_fixture.bin.
 *
 * ## Выход
 *   exit 0 — PASS, exit 1 — FAIL (причина печатается).
 */
'use strict';

const fs = require('fs');
const path = require('path');

/* Оффсеты и константы — из DemRaster.kt / ElevEncoder.kt / bridge.js. */
const HEADER_V2 = 68;
const SOURCE_FIELD_BYTES = 16;
const SOURCE_FIELD_OFFSET = HEADER_V2 - SOURCE_FIELD_BYTES; // 52
const M_PER_DEG_LAT = 110540.0;
const M_PER_DEG_LON_EQUATOR = 111320.0;

/* SENTINEL-значения фикстура — должны совпадать с DemV2ParityTest.kt.
 * Каждое из них при чтении как BIG-endian даёт мусор на 90+ порядков,
 * поэтому проверки «порядка величины» ниже — не косметика, а суть теста. */
const SENT_LAT_NORTH = 47.4877;
const SENT_LON_WEST = 40.0806;
const SENT_DLAT = 2.6947e-4;
const SENT_DLON = 4.0431e-4;
const SENT_H_NORTH = 31.5;
/* Высота ЮГ-ЗАПАДА. Последний элемент массива — ЮГ-ВОСТОК, он выше на
 * EAST_GRADIENT_M = 0.01*(cols-1) = 1.1 м из-за градиента по столбцам. */
const SENT_H_SOUTH = -5.0;
const SENT_SOURCE = 'mapterhorn';
const SENT_ROWS = 111;
const SENT_COLS = 111;
const EAST_GRADIENT_M = 0.01 * (SENT_COLS - 1);

let failures = 0;
let checks = 0;

/** Равенство с допуском (Float32-высоты не точны в double). */
function assertClose(label, actual, expected, eps) {
  checks++;
  const ok = Math.abs(actual - expected) <= eps;
  if (!ok) failures++;
  console.log(
    (ok ? '  PASS  ' : '  FAIL  ') + label +
    ': ' + actual + (ok ? '' : ' (ожидалось ' + expected + ' ±' + eps + ')')
  );
}

/** Проверка порядка величины — ловит чтение не в том endian. */
function assertTrue(label, cond, detail) {
  checks++;
  if (!cond) failures++;
  console.log((cond ? '  PASS  ' : '  FAIL  ') + label + (cond ? '' : ' — ' + detail));
}

/**
 * Читатель dem_grid.bin — зеркало bridge.js.
 * Возвращает { isV2, rows, cols, latNorth, lonWest, dLat, dLon,
 *              rowOrderNorth, source, rawZ }.
 */
function parseDemGrid(buffer) {
  const view = new DataView(buffer);

  // magic "LNDM" = 0x4C 0x4E 0x44 0x4D
  const isV2 = buffer.byteLength >= HEADER_V2 &&
    view.getUint8(0) === 0x4C && view.getUint8(1) === 0x4E &&
    view.getUint8(2) === 0x44 && view.getUint8(3) === 0x4D;

  /* КАЖДОЕ чтение — littleEndian=true. По умолчанию DataView берёт BIG → мусор. */
  if (isV2) {
    const version = view.getInt32(4, true);
    const rows = view.getInt32(8, true);
    const cols = view.getInt32(12, true);
    const latNorth = view.getFloat64(16, true);
    const lonWest = view.getFloat64(24, true);
    const dLat = view.getFloat64(32, true);
    const dLon = view.getFloat64(40, true);
    const rowOrderNorth = view.getInt32(48, true) === 1;

    if (version !== 2) throw new Error('version=' + version + ', ожидалось 2');
    if (rows <= 0 || cols <= 0) throw new Error('размеры ' + rows + '×' + cols);
    if (buffer.byteLength < HEADER_V2 + rows * cols * 4) {
      throw new Error('файл мал: ' + buffer.byteLength + ' байт для ' + rows + '×' + cols);
    }

    const rawZ = new Float32Array(rows * cols);
    for (let i = 0; i < rows * cols; i++) {
      rawZ[i] = view.getFloat32(HEADER_V2 + i * 4, true);
    }

    let source = '';
    for (let i = 0; i < SOURCE_FIELD_BYTES; i++) {
      const ch = view.getUint8(SOURCE_FIELD_OFFSET + i, true);
      if (ch === 0) break;
      source += String.fromCharCode(ch);
    }

    return {
      isV2: true, rows, cols, latNorth, lonWest, dLat, dLon,
      rowOrderNorth, source, rawZ,
    };
  }

  // v1: rows/cols в начале, heights с 8, ориентация — ЮГ.
  const rows = view.getInt32(0, true);
  const cols = view.getInt32(4, true);
  if (rows <= 0 || cols <= 0) throw new Error('v1 размеры ' + rows + '×' + cols);
  if (buffer.byteLength < 8 + rows * cols * 4) {
    throw new Error('v1 файл мал: ' + buffer.byteLength + ' байт');
  }
  const rawZ = new Float32Array(rows * cols);
  for (let i = 0; i < rows * cols; i++) rawZ[i] = view.getFloat32(8 + i * 4, true);
  return {
    isV2: false, rows, cols, latNorth: 0, lonWest: 0, dLat: 0, dLon: 0,
    rowOrderNorth: false, source: 'open-meteo', rawZ,
  };
}

function main() {
  const arg = process.argv[2];
  const file = arg
    ? path.resolve(arg)
    : path.resolve(__dirname, '..', 'app', 'build', 'dem_v2_fixture.bin');

  if (!fs.existsSync(file)) {
    console.error('Файл не найден: ' + file);
    console.error('Сгенерируйте фикстур:');
    console.error('  ./gradlew :app:testDebugUnitTest --tests DemV2ParityTest');
    process.exit(1);
  }

  const buffer = fs.readFileSync(file);
  console.log('Проверка: ' + file + ' (' + buffer.byteLength + ' байт)\n');

  let parsed;
  try {
    parsed = parseDemGrid(buffer);
  } catch (e) {
    console.log('  FAIL  разбор файла: ' + e.message);
    console.log('\n=== FAIL ===');
    process.exit(1);
  }

  console.log('--- Формат ---');
  assertTrue('распознан как v2 (magic "LNDM")', parsed.isV2 === true,
    'isV2=' + parsed.isV2);
  assertTrue('rows = ' + SENT_ROWS, parsed.rows === SENT_ROWS, 'rows=' + parsed.rows);
  assertTrue('cols = ' + SENT_COLS, parsed.cols === SENT_COLS, 'cols=' + parsed.cols);
  assertTrue('source = "' + SENT_SOURCE + '"', parsed.source === SENT_SOURCE,
    'source="' + parsed.source + '"');
  assertTrue('rowOrder = NORTH_FIRST (row0 = СЕВЕР)', parsed.rowOrderNorth === true,
    'rowOrderNorth=' + parsed.rowOrderNorth);

  console.log('\n--- SENTINEL-поля заголовка (ловят Big-endian) ---');
  assertClose('latNorth', parsed.latNorth, SENT_LAT_NORTH, 1e-9);
  assertClose('lonWest', parsed.lonWest, SENT_LON_WEST, 1e-9);
  assertClose('dLat', parsed.dLat, SENT_DLAT, 1e-12);
  assertClose('dLon', parsed.dLon, SENT_DLON, 1e-12);
  /* Порядок величины: BE-чтение dLat даёт ≈1.6e-299, latNorth ≈2.6e-91. */
  assertTrue('latNorth в физиологичном диапазоне (> 1°)', parsed.latNorth > 1.0,
    'latNorth=' + parsed.latNorth + ' — похоже прочитано как BIG-endian');
  assertTrue('dLat в диапазоне 1e-6..1e-2 градуса',
    parsed.dLat > 1e-6 && parsed.dLat < 1e-2, 'dLat=' + parsed.dLat);

  console.log('\n--- SENTINEL-углы сетки ---');
  const southWestIdx = (parsed.rows - 1) * parsed.cols;
  const last = parsed.rows * parsed.cols - 1;
  assertClose('heights[0] (СЕВЕР-ЗАПАД)', parsed.rawZ[0], SENT_H_NORTH, 1e-4);
  assertClose('heights[' + southWestIdx + '] (ЮГ-ЗАПАД)',
    parsed.rawZ[southWestIdx], SENT_H_SOUTH, 1e-4);
  assertClose('heights[' + last + '] (ЮГ-ВОСТОК = юг + восточный градиент)',
    parsed.rawZ[last], SENT_H_SOUTH + EAST_GRADIENT_M, 1e-4);
  assertTrue('heights[0] > 1 м (BE дал бы 9.05e-41)', parsed.rawZ[0] > 1.0,
    'heights[0]=' + parsed.rawZ[0]);
  assertTrue('heights[south] < 0 м (BE дал бы −1.1e38)',
    parsed.rawZ[southWestIdx] < 0.0, 'heights[south]=' + parsed.rawZ[southWestIdx]);

  console.log('\n--- Ориентация: сетка НЕ зеркалена ---');
  let northRowMax = -Infinity;
  let southRowMin = Infinity;
  for (let c = 0; c < parsed.cols; c++) {
    northRowMax = Math.max(northRowMax, parsed.rawZ[c]);
    southRowMin = Math.min(southRowMin, parsed.rawZ[(parsed.rows - 1) * parsed.cols + c]);
  }
  assertTrue('север (' + northRowMax.toFixed(2) + ' м) выше юга (' +
    southRowMin.toFixed(2) + ' м)', northRowMax > southRowMin,
    'сетка зеркалена относительно writer\'а');

  let monotonic = true;
  for (let row = 1; row < parsed.rows; row++) {
    const prev = parsed.rawZ[(row - 1) * parsed.cols];
    const cur = parsed.rawZ[row * parsed.cols];
    if (!(cur < prev)) { monotonic = false; break; }
  }
  assertTrue('высота монотонно падает с севера на юг', monotonic,
    'обнаружен рост высоты по строкам');

  console.log('\n--- Формула индексов: размах == километры, а не метры ---');
  const southLat = parsed.latNorth - (parsed.rows - 1) * parsed.dLat;
  const eastLon = parsed.lonWest + (parsed.cols - 1) * parsed.dLon;
  const spanLatM = (parsed.latNorth - southLat) * M_PER_DEG_LAT;
  const mPerDegLon = M_PER_DEG_LON_EQUATOR * Math.cos(parsed.latNorth * Math.PI / 180);
  const spanLonM = (eastLon - parsed.lonWest) * mPerDegLon;
  assertTrue('широтный размах в километрах: ' + spanLatM.toFixed(0) + ' м',
    spanLatM > 1000 && spanLatM < 30000,
    'размах ' + spanLatM + ' м — регрессия N2 (км/м без *1000)?');
  assertTrue('долготный размах в километрах: ' + spanLonM.toFixed(0) + ' м',
    spanLonM > 1000 && spanLonM < 30000,
    'размах ' + spanLonM + ' м — регрессия N2?');
  assertTrue('юг южнее севера', southLat < parsed.latNorth,
    'southLat=' + southLat);
  assertTrue('восток восточнее запада', eastLon > parsed.lonWest,
    'eastLon=' + eastLon + ', lonWest=' + parsed.lonWest);

  console.log('\n' + (failures === 0
    ? '=== PASS (' + checks + '/' + checks + ' проверок) ==='
    : '=== FAIL (' + failures + ' из ' + checks + ' проверок) ==='));
  process.exit(failures === 0 ? 0 : 1);
}

main();