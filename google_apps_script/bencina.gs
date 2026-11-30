/**
 * The Cat – cuánto habría costado en bencina hacer lo mismo con un Kia Morning 1.0 (Google Apps Script de la planilla).
 *
 * Pestañas que arma este archivo:
 *  - "Precio bencina 93": Fecha, Precio ($/l), Fuente. Todos los días se agrega el promedio de la región de
 *    Valparaíso desde Bencina en Línea (CNE). La historia anterior la sube el computador (cambios semanales de ENAP).
 *  - "Bencina equivalente": Fecha, Km, Litros ficha, Litros uso real, Precio, Costo, Fuente.
 *    "Litros ficha" sale del modelo calibrado a la ficha oficial (laboratorio); en la calle un auto a bencina gasta
 *    más, así que el costo se calcula con "Litros uso real" = ficha × [FACTOR_USO_REAL].
 *      · Fuente "app": un viaje de la app (columna "Litros Morning" de Viajes: modelo segundo a segundo con
 *        velocidad y pendiente del terreno). Se rehacen en cada pasada.
 *      · Otras fuentes ("cronología", "kWh", "viajes grabados"): la historia de antes, estimada en el computador
 *        (tools/bencina_historia.py). Se guardan tal cual; aquí solo se les pone el precio de esa fecha.
 */

const REGION_BENCINA = 'Valparaíso';
/** Uso real vs ficha de homologación: los autos a bencina gastan típicamente 15–25 % más que su cifra oficial. */
const FACTOR_USO_REAL = 1.20;
const COLS_BENCINA = ['Fecha', 'Km', 'Litros ficha', 'Litros uso real', 'Precio', 'Costo', 'Fuente', 'Km sin ajuste', 'Litros sin ajuste'];
const MEDIDOS = ['app', 'viajes grabados'];      // km medidos por la app; el resto es estimado y se ajusta al odómetro

/** Pestaña Bencina equivalente con el encabezado al día (antes tenía 6 columnas). */
function hojaBencina(libro) {
  const sh = hoja(libro, 'Bencina equivalente', COLS_BENCINA);
  sh.getRange(1, 1, 1, COLS_BENCINA.length).setValues([COLS_BENCINA]).setFontWeight('bold');
  return sh;
}

/** Precio de hoy + filas de los viajes de la app + costos con el precio de cada fecha. */
function actualizarBencina() {
  const libro = SpreadsheetApp.getActiveSpreadsheet();
  const precios = hoja(libro, 'Precio bencina 93', ['Fecha', 'Precio', 'Fuente']);
  const hoy = Utilities.formatDate(new Date(), 'America/Santiago', 'yyyy-MM-dd');
  let precioHoy = null;
  try { precioHoy = precioRegion(); } catch (e) { console.warn('Bencina en Línea: ' + e); }
  if (precioHoy) {
    const filas = precios.getLastRow() > 1 ? precios.getRange(2, 1, precios.getLastRow() - 1, 1).getValues().map(r => fechaTexto(r[0])) : [];
    const i = filas.indexOf(hoy);
    const fila = [hoy, precioHoy, 'Bencina en Línea, promedio región de ' + REGION_BENCINA];
    if (i >= 0) precios.getRange(i + 2, 1, 1, 3).setValues([fila]);
    else precios.appendRow(fila);
    precios.getRange(2, 1, precios.getLastRow() - 1, 1).setNumberFormat('@');
  }
  const tabla = leerPrecios(precios);

  const eq = hojaBencina(libro);
  const actuales = eq.getLastRow() > 1 ? eq.getRange(2, 1, eq.getLastRow() - 1, 9).getValues() : [];
  // Historia sin ajustar (km y litros tal como se estimaron; el ajuste al odómetro se rehace cada vez)
  const historia = actuales.filter(r => r[6] && r[6] !== 'app')
    .map(r => [fechaTexto(r[0]), r[7] !== '' ? num(r[7]) : num(r[1]), r[8] !== '' ? num(r[8]) : num(r[2]), r[6]]);
  const app = viajesApp(libro);
  const crudas = historia.concat(app).sort((a, b) => String(a[0]).localeCompare(String(b[0])));
  const odo = ajusteOdometro(libro, crudas);
  const filas = crudas.map(r => {
    const f = MEDIDOS.includes(r[3]) ? 1 : odo.factor;
    const km = Math.round(r[1] * f * 10) / 10, ficha = Math.round(r[2] * f * 100) / 100;
    const p = precioEn(tabla, String(r[0]).slice(0, 10));
    const real = Math.round(ficha * FACTOR_USO_REAL * 100) / 100;
    return [r[0], km, ficha, real, p, Math.round(real * p), r[3], r[1], r[2]];
  });
  if (eq.getLastRow() > 1) eq.getRange(2, 1, eq.getLastRow() - 1, 9).clearContent();
  if (filas.length) {
    eq.getRange(2, 1, filas.length, 1).setNumberFormat('@');
    eq.getRange(2, 1, filas.length, 9).setValues(filas);
    eq.getRange(2, 2, filas.length, 1).setNumberFormat('0.0');
    eq.getRange(2, 3, filas.length, 2).setNumberFormat('0.00');
    eq.getRange(2, 5, filas.length, 2).setNumberFormat('"$"#,##0');
  }
  const litros = filas.reduce((s, f) => s + f[3], 0), costo = filas.reduce((s, f) => s + f[5], 0);
  return { precioHoy: precioHoy, filas: filas.length, viajesApp: app.length, litros: Math.round(litros), costo: costo, odometro: odo };
}

/** Viajes de la app con "Litros Morning": [fecha "AAAA-MM-DD HH:mm", km, litros, 'app']. */
function viajesApp(libro) {
  const fs = filas(libro.getSheetByName('Viajes'), true);
  return fs.filter(f => num(f['Litros Morning']) > 0 && f['Inicio'] instanceof Date).map(f => [
    Utilities.formatDate(f['Inicio'], 'America/Santiago', 'yyyy-MM-dd HH:mm'), num(f['Km']), num(f['Litros Morning']), 'app']);
}

/** Promedio de hoy de la 93 en las estaciones de la región (Bencina en Línea, CNE). */
function precioRegion() {
  const r = UrlFetchApp.fetch('https://api.bencinaenlinea.cl/api/busqueda_estacion_filtro', { muteHttpExceptions: true });
  if (r.getResponseCode() !== 200) throw new Error('HTTP ' + r.getResponseCode());
  const ps = [];
  for (const e of JSON.parse(r.getContentText()).data || []) {
    if (!String(e.region || '').startsWith(REGION_BENCINA)) continue;
    for (const c of e.combustibles || []) {
      const p = parseFloat(c.precio);
      if (c.nombre_corto === '93' && p > 500 && p < 5000) ps.push(p);
    }
  }
  if (ps.length < 10) throw new Error('pocas estaciones con precio: ' + ps.length);
  return Math.round(ps.reduce((s, p) => s + p, 0) / ps.length);
}

function leerPrecios(sh) {
  if (sh.getLastRow() < 2) return [];
  return sh.getRange(2, 1, sh.getLastRow() - 1, 2).getValues()
    .map(r => [fechaTexto(r[0]).slice(0, 10), num(r[1])]).filter(r => r[1] > 0).sort((a, b) => a[0].localeCompare(b[0]));
}

/** Precio vigente en esa fecha (el último informado hasta ese día; si es anterior a todos, el primero). */
function precioEn(tabla, fecha) {
  let p = tabla.length ? tabla[0][1] : 0;
  for (const [f, v] of tabla) { if (f <= fecha) p = v; else break; }
  return p;
}

/** Historia desde el computador: {precios: [[fecha, precio, fuente]…], historia: [[fecha, km, litros, fuente]…]}. */
function cargarHistoriaBencina(d) {
  const libro = SpreadsheetApp.getActiveSpreadsheet();
  if (d.precios) {
    const sh = hoja(libro, 'Precio bencina 93', ['Fecha', 'Precio', 'Fuente']);
    const hoy = leerPrecios(sh).length ? sh.getRange(2, 1, sh.getLastRow() - 1, 3).getValues().filter(r => r[0] && !/^ENAP/.test(r[2])) : [];
    const todas = d.precios.concat(hoy).sort((a, b) => String(a[0]).localeCompare(String(b[0])));
    if (sh.getLastRow() > 1) sh.getRange(2, 1, sh.getLastRow() - 1, 3).clearContent();
    sh.getRange(2, 1, todas.length, 1).setNumberFormat('@');
    sh.getRange(2, 1, todas.length, 3).setValues(todas);
    sh.getRange(2, 2, todas.length, 1).setNumberFormat('"$"#,##0');
  }
  if (d.historia) {
    const eq = hojaBencina(libro);
    if (eq.getLastRow() > 1) eq.getRange(2, 1, eq.getLastRow() - 1, 9).clearContent();
    if (d.historia.length) {
      eq.getRange(2, 1, d.historia.length, 1).setNumberFormat('@');
      eq.getRange(2, 1, d.historia.length, 9).setValues(d.historia.map(r => [r[0], r[1], r[2], '', '', '', r[3], r[1], r[2]]));
    }
  }
  return actualizarBencina();
}

/** Fecha guardada como texto "AAAA-MM-DD[ HH:mm]" (o Date, si la planilla la convirtió). */
function fechaTexto(v) { return v instanceof Date ? Utilities.formatDate(v, 'America/Santiago', 'yyyy-MM-dd HH:mm').replace(/ 00:00$/, '') : String(v); }

/**
 * Ajuste al odómetro: la lectura más reciente (pestaña Odómetro, que llena la app con la cámara, o Config
 * "odometro_manual" = "AAAA-MM-DD:KM"). El auto partió en 0, así que hasta esa fecha
 * km medidos + km estimados × factor = odómetro. El factor se aplica a todo lo estimado (no se sabe en qué meses faltan).
 */
function ajusteOdometro(libro, crudas) {
  const lecturas = [];
  for (const f of filas(libro.getSheetByName('Odómetro'), true)) {
    const km = num(f['Km']);
    if (km > 0 && f['Fecha']) lecturas.push([fechaTexto(f['Fecha']).slice(0, 10), km, 'cámara']);
  }
  const conf = libro.getSheetByName('Config');
  if (conf && conf.getLastRow() > 1) conf.getRange(2, 1, conf.getLastRow() - 1, 2).getValues().forEach(([k, v]) => {
    const m = k === 'odometro_manual' && /(\d{4}-\d{2}-\d{2}):(\d+)/.exec(String(v));
    if (m) lecturas.push([m[1], parseInt(m[2], 10), 'manual']);
  });
  if (!lecturas.length) return { factor: 1 };
  lecturas.sort((a, b) => a[0].localeCompare(b[0]) || a[1] - b[1]);
  const [fecha, km, fuente] = lecturas[lecturas.length - 1];
  const hasta = r => String(r[0]).slice(0, 10) <= fecha;
  const medido = crudas.filter(r => hasta(r) && MEDIDOS.includes(r[3])).reduce((s, r) => s + r[1], 0);
  const estimado = crudas.filter(r => hasta(r) && !MEDIDOS.includes(r[3])).reduce((s, r) => s + r[1], 0);
  if (estimado <= 0) return { factor: 1, fecha: fecha, km: km };
  // Acotado por si una lectura sale mala: no más que el doble ni menos que 70 %
  const factor = Math.min(2, Math.max(0.7, (km - medido) / estimado));
  return { factor: Math.round(factor * 1000) / 1000, fecha: fecha, km: km, fuente: fuente };
}
