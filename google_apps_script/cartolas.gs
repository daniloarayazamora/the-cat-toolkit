/**
 * The Cat – ingresos del auto desde las cartolas de BancoEstado (Google Apps Script de la planilla).
 *
 * Las cartolas llegan como PDF con clave (cifrado estándar AES-128, "AESV2"). Google no abre PDF con clave, así que
 * aquí hay un lector mínimo hecho a la medida de estas cartolas (generadas con Qt, una página, fuentes con tabla
 * Unicode): descifra (AES), descomprime (inflate) y arma las líneas de texto por posición. De cada movimiento se
 * toman los pagos de las apps:  Uber = "ABONO CONVENIO BANCO DE CHILE",  DiDi = "ABONO CONVENIO … DIDI".
 *
 * La clave de las cartolas se guarda cifrada (AES) en Drive (Banco/clave_cartolas.enc); la llave para descifrarla
 * queda en las propiedades privadas del script. Nada de eso está en el código ni en la planilla.
 * Probado con node contra las cartolas reales (tools/probar_cartolas.js).
 */

const APPS_INGRESOS = [['Uber', /ABONO CONVENIO BANCO DE CHILE/], ['DiDi', /ABONO CONVENIO.*DIDI/]];

// ------------------------------------------------------------ uso desde la planilla

/** Lee todas las cartolas de Banco/Cartolas y reemplaza la pestaña Ingresos con los pagos de las apps. */
function actualizarIngresos() {
  const clave = claveCartolas();
  if (!clave) return { error: 'falta guardar la clave de las cartolas' };
  const pagos = {}, luz = {}, problemas = [];
  const it = carpeta('Cartolas', 'Banco').getFiles();
  while (it.hasNext()) {
    const f = it.next();
    if (!/^Cartola .*\.pdf$/i.test(f.getName())) continue;
    try {
      const lineas = lineasCartola(u8(f.getBlob().getBytes()), clave);
      for (const p of pagosDeLineas(lineas)) pagos[p.join('|')] = p;
      for (const p of pagosLuzDeLineas(lineas)) luz[p.join('|')] = p;
    } catch (e) { problemas.push(`${f.getName()}: ${e}`); }
  }
  let boletasPorPago = null;
  try { boletasPorPago = boletasDesdePagos(Object.values(luz)); } catch (e) { problemas.push('pagos de luz: ' + e); }
  const filas = Object.values(pagos).sort((a, b) => a[0].localeCompare(b[0]));
  const sh = hoja(SpreadsheetApp.getActiveSpreadsheet(), 'Ingresos', ['Fecha', 'App', 'Monto', 'Descripción', 'Documento']);
  if (sh.getLastRow() > 1) sh.getRange(2, 1, sh.getLastRow() - 1, 5).clearContent();
  if (filas.length) {
    sh.getRange(2, 1, filas.length, 1).setNumberFormat('@');
    sh.getRange(2, 1, filas.length, 5).setValues(filas);
    sh.getRange(2, 3, filas.length, 1).setNumberFormat('"$"#,##0');
  }
  return { ingresos: filas.length, total: filas.reduce((s, f) => s + f[2], 0), pagosLuz: Object.keys(luz).length,
           boletasPorPago: boletasPorPago, problemas: problemas.slice(0, 5) };
}

/** Guarda la clave de las cartolas cifrada en Drive (la llave, en las propiedades del script). */
function guardarClaveCartolas(clave) {
  const props = PropertiesService.getScriptProperties();
  let llave = props.getProperty('LLAVE_CARTOLAS');
  if (!llave) { llave = Utilities.base64Encode(Utilities.getUuid() + Utilities.getUuid()).slice(0, 24); props.setProperty('LLAVE_CARTOLAS', llave); }
  const k = md5(texto8(llave)), iv = md5(texto8(Utilities.getUuid()));
  const datos = concat(iv, aesCbc(k, iv, pkcs7(texto8(clave)), true));
  const dir = carpeta('', 'Banco');
  const ya = dir.getFilesByName('clave_cartolas.enc');
  while (ya.hasNext()) ya.next().setTrashed(true);
  dir.createFile(Utilities.newBlob(Utilities.base64Encode(Array.from(datos)), 'text/plain', 'clave_cartolas.enc'));
}

function claveCartolas() {
  const llave = PropertiesService.getScriptProperties().getProperty('LLAVE_CARTOLAS');
  const it = carpeta('', 'Banco').getFilesByName('clave_cartolas.enc');
  if (!llave || !it.hasNext()) return null;
  const d = u8(Utilities.base64Decode(it.next().getBlob().getDataAsString()));
  const p = aesCbc(md5(texto8(llave)), d.slice(0, 16), d.slice(16), false);
  return String.fromCharCode.apply(null, Array.from(p.slice(0, p.length - p[p.length - 1])));
}

// ------------------------------------------------------------ cartola → pagos (funciones puras)

/** [[fecha "AAAA-MM-DD 12:00", app, monto, descripción, documento], …] de una cartola (bytes del PDF con clave). */
function pagosDeCartola(pdf, clave) { return pagosDeLineas(lineasCartola(pdf, clave)); }

function pagosDeLineas(lineas) {
  const out = [];
  for (const l of lineas) {
    const m = movimiento(l);
    if (!m || m.abono <= 0) continue;
    const app = APPS_INGRESOS.find(a => a[1].test(m.desc));
    if (app) out.push([`${m.fecha.slice(6)}-${m.fecha.slice(3, 5)}-${m.fecha.slice(0, 2)} 12:00`, app[0], m.abono, m.desc, m.doc]);
  }
  return out;
}

/** Pagos de la cuenta de luz de la casa (Chilquinta): [fecha "AAAA-MM-DD", monto, documento]. */
function pagosLuzDeLineas(lineas) {
  const out = [];
  for (const l of lineas) {
    const m = movimiento(l);
    if (m && m.cargo > 0 && /CHILQUINTA/.test(m.desc)) out.push([`${m.fecha.slice(6)}-${m.fecha.slice(3, 5)}-${m.fecha.slice(0, 2)}`, m.cargo, m.doc]);
  }
  return out;
}

/**
 * Meses sin boleta de Chilquinta pero con el pago en la cartola: cada pago se vuelve una "boleta por pago" en la pestaña
 * Boletas (Tipo casa), para estimar lo cargado en casa igual que con una boleta. Un pago cubre las boletas que
 * vencieron desde la última cubierta hasta unos días antes del pago (cortes mensuales, mismo día que la última boleta real).
 * kWh de la casa = (pago − cargo fijo × boletas) ÷ precio por kWh de la última boleta real.
 */
function boletasDesdePagos(pagos) {
  const libro = SpreadsheetApp.getActiveSpreadsheet();
  const sh = libro.getSheetByName('Boletas');
  if (!sh || sh.getLastRow() < 2) return null;
  const datos = sh.getRange(1, 1, sh.getLastRow(), sh.getLastColumn()).getValues();
  const h = datos.shift(), c = n => h.indexOf(n);
  // Se rehacen cada vez: se borran las anteriores
  for (let i = datos.length - 1; i >= 0; i--) if (/^pago-chilquinta:/.test(datos[i][c('ID')])) sh.deleteRow(i + 2);
  const reales = datos.filter(r => /^chilquinta:/.test(r[c('ID')]))
    .map(r => ({ hasta: fechaTexto(r[c('Periodo hasta')]).slice(0, 10), kwh: num(r[c('kWh')]), marginal: num(r[c('Precio marginal')]) }))
    .filter(b => b.marginal > 0).sort((a, b) => a.hasta.localeCompare(b.hasta));
  if (!reales.length) return null;
  const ult = reales[reales.length - 1];
  const dia = n => new Date(n + 'T12:00:00');
  const iso = d => Utilities.formatDate(d, 'America/Santiago', 'yyyy-MM-dd');
  const masMes = (n, k) => { const d = dia(n); d.setMonth(d.getMonth() + k); return iso(d); };
  pagos = pagos.slice().sort((a, b) => a[0].localeCompare(b[0]));
  // Cargo fijo: lo que el pago de la última boleta real tiene sobre kWh × precio (si se encuentra), o $2.500
  const pagoUlt = pagos.find(p => p[0] > ult.hasta && p[0] <= masMes(ult.hasta, 1) && Math.abs(p[1] - ult.kwh * ult.marginal) < ult.kwh * ult.marginal * 0.1);
  const fijo = pagoUlt ? Math.max(0, pagoUlt[1] - ult.kwh * ult.marginal) : 2500;
  const base = baseSinAuto(libro), filas = [];
  let cubierto = ult.hasta;
  for (const [fecha, monto, doc] of pagos) {
    if (fecha <= cubierto) continue;
    const limite = iso(new Date(dia(fecha).getTime() - 3 * 86400000));
    const cortes = [];
    for (let e = masMes(cubierto, 1); e <= limite; e = masMes(e, 1)) cortes.push(e);
    if (!cortes.length) continue;                         // pago de una boleta ya cubierta
    const hasta = cortes[cortes.length - 1];
    const kwh = Math.round((monto - fijo * cortes.length) / ult.marginal);
    const kwhBase = cortes.reduce((s, e) => s + num(base[mesDe(e)]), 0);
    const fila = new Array(h.length).fill('');
    Object.entries({ 'Proveedor': 'Chilquinta', 'Tipo': 'casa', 'Inicio': hasta + ' 23:59', 'kWh': kwh, 'Precio kWh': ult.marginal,
      'Total': monto, 'Lugar': 'Casa (estimada por pago en cartola)', 'Boleta': '', 'ID': 'pago-chilquinta:' + doc,
      'Periodo desde': cubierto, 'Periodo hasta': hasta, 'kWh base': kwhBase, 'Precio marginal': ult.marginal })
      .forEach(([k, v]) => { if (c(k) >= 0) fila[c(k)] = v; });
    filas.push(fila);
    cubierto = hasta;
  }
  if (filas.length) {
    const r0 = sh.getLastRow() + 1;
    sh.getRange(r0, 1, filas.length, h.length).setNumberFormat('@');
    sh.getRange(r0, 1, filas.length, h.length).setValues(filas);
  }
  return { filas: filas.length, cargoFijo: Math.round(fijo), desde: ult.hasta, hasta: cubierto,
           kwh: filas.map(f => f[c('kWh')] + ' kWh (' + f[c('Periodo desde')] + '→' + f[c('Periodo hasta')] + ', base ' + f[c('kWh base')] + ')') };
}

/** Una línea (lista de textos en orden) de movimiento: documento, descripción…, sucursal, cargo, abono, fecha, saldo. */
function movimiento(cols) {
  const n = cols.length;
  if (n < 7 || !/^\d{5,}$/.test(cols[0]) || !/^\d{2}\/\d{2}\/\d{4}$/.test(cols[n - 2])) return null;
  const num = s => parseInt(String(s).replace(/\./g, ''), 10);
  return { doc: cols[0], desc: cols.slice(1, n - 5).join(' ').replace(/\s+/g, ' ').trim(), suc: cols[n - 5],
           cargo: num(cols[n - 4]), abono: num(cols[n - 3]), fecha: cols[n - 2], saldo: num(cols[n - 1]) };
}

/** Líneas de texto de la cartola: cada una, la lista de textos de izquierda a derecha. */
function lineasCartola(pdf, clave) {
  const doc = abrirPdf(pdf, clave);
  const page = doc.dict(doc.ref(doc.dict(doc.ref(doc.dict(doc.root).match(/\/Pages (\d+) 0 R/)[1])).match(/\/Kids\s*\[\s*(\d+) 0 R/)[1]));
  const fuentes = {};
  const recursos = doc.dict(doc.ref(page.match(/\/Resources (\d+) 0 R/)[1]));
  for (const [, nombre, num] of recursos.matchAll(/\/(F\d+) (\d+) 0 R/g)) {
    const tu = doc.dict(doc.ref(num)).match(/\/ToUnicode (\d+) 0 R/);
    fuentes[nombre] = tu ? cmap(latin(doc.stream(doc.ref(tu[1])))) : {};
  }
  const contenidos = page.match(/\/Contents (\d+) 0 R/)[1];
  return lineas(textos(latin(doc.stream(doc.ref(contenidos))), fuentes));
}

/** Tabla ToUnicode: código (hex) → texto. */
function cmap(t) {
  const m = {};
  const hex = h => String.fromCharCode.apply(null, (h.match(/.{4}/g) || []).map(x => parseInt(x, 16)));
  for (const b of t.match(/beginbfchar([\s\S]*?)endbfchar/g) || [])
    for (const [, a, u] of b.matchAll(/<([0-9a-fA-F]+)>\s*<([0-9a-fA-F]+)>/g)) m[a.toLowerCase().padStart(4, '0')] = hex(u);
  for (const b of t.match(/beginbfrange([\s\S]*?)endbfrange/g) || []) {
    // Forma de lista: <a> <z> [<u1> <u2> …]
    for (const [, a, lista] of b.matchAll(/<([0-9a-fA-F]+)>\s*<[0-9a-fA-F]+>\s*\[([^\]]*)\]/g))
      (lista.match(/<([0-9a-fA-F]+)>/g) || []).forEach((u, k) => { m[(parseInt(a, 16) + k).toString(16).padStart(4, '0')] = hex(u.slice(1, -1)); });
    for (const [, a, z, u] of b.replace(/<[0-9a-fA-F]+>\s*<[0-9a-fA-F]+>\s*\[[^\]]*\]/g, '').matchAll(/<([0-9a-fA-F]+)>\s*<([0-9a-fA-F]+)>\s*<([0-9a-fA-F]+)>/g)) {
      for (let c = parseInt(a, 16), k = 0; c <= parseInt(z, 16); c++, k++)
        m[c.toString(16).padStart(4, '0')] = String.fromCharCode(parseInt(u, 16) + k);
    }
  }
  return m;
}

/** Recorre el contenido de la página y devuelve los trozos de texto con su posición {x, y, t}. */
function textos(cs, fuentes) {
  const out = [];
  let font = {}, tm = [1, 0, 0, 1, 0, 0], lm = tm.slice(), ctm = [1, 0, 0, 1, 0, 0], pila = [], lead = 0;
  const pila2 = [];
  const mult = (a, b) => [a[0] * b[0] + a[1] * b[2], a[0] * b[1] + a[1] * b[3], a[2] * b[0] + a[3] * b[2], a[2] * b[1] + a[3] * b[3],
                          a[4] * b[0] + a[5] * b[2] + b[4], a[4] * b[1] + a[5] * b[3] + b[5]];
  const decod = h => (h.toLowerCase().match(/.{4}/g) || []).map(g => font[g] || '').join('');
  const lit = s => s.replace(/\\([nrtbf()\\]|[0-7]{1,3})/g, (x, c) => /\d/.test(c) ? String.fromCharCode(parseInt(c, 8)) : c);
  const poner = s => { if (s) { const p = mult(tm, ctm); out.push({ x: p[4], y: p[5], t: s }); } };
  const tok = /<([0-9a-fA-F\s]*)>|\(((?:\\.|[^\\)])*)\)|\[|\]|\/[^\s\/\[\]()<>]+|-?[\d.]+|[A-Za-z'"*]+/g;
  let m;
  while ((m = tok.exec(cs))) {
    const s = m[0];
    if (s === '[') { pila2.push(pila); pila = []; continue; }
    if (s === ']') { const arr = pila; pila = pila2.pop() || []; pila.push(arr); continue; }
    if (m[1] !== undefined) { pila.push({ hex: m[1].replace(/\s/g, '') }); continue; }
    if (m[2] !== undefined) { pila.push({ lit: lit(m[2]) }); continue; }
    if (/^[-\d.]/.test(s) || s[0] === '/') { pila.push(s); continue; }
    const n = i => parseFloat(pila[pila.length - i]);
    switch (s) {
      case 'q': pila2.push(ctm.slice()); break;   // guarda la matriz (pila aparte de la de operandos)
      case 'Q': { const c = pila2.pop(); if (Array.isArray(c) && c.length === 6 && typeof c[0] === 'number') ctm = c; break; }
      case 'cm': ctm = mult([n(6), n(5), n(4), n(3), n(2), n(1)], ctm); break;
      case 'BT': tm = [1, 0, 0, 1, 0, 0]; lm = tm.slice(); break;
      case 'Tf': font = fuentes[String(pila[pila.length - 2]).slice(1)] || {}; break;
      case 'TL': lead = n(1); break;
      case 'Tm': tm = [n(6), n(5), n(4), n(3), n(2), n(1)]; lm = tm.slice(); break;
      case 'Td': lm = mult([1, 0, 0, 1, n(2), n(1)], lm); tm = lm.slice(); break;
      case 'TD': lead = -n(1); lm = mult([1, 0, 0, 1, n(2), n(1)], lm); tm = lm.slice(); break;
      case 'T*': lm = mult([1, 0, 0, 1, 0, -lead], lm); tm = lm.slice(); break;
      case 'Tj': case "'": { const a = pila[pila.length - 1]; poner(a && (a.hex !== undefined ? decod(a.hex) : a.lit)); break; }
      case 'TJ': {
        const arr = pila[pila.length - 1] || [];
        poner(arr.map(a => a && a.hex !== undefined ? decod(a.hex) : (a && a.lit) || (parseFloat(a) < -200 ? ' ' : '')).join(''));
        break;
      }
    }
    if (!/^(q)$/.test(s)) pila = [];
  }
  return out;
}

/** Agrupa los trozos por renglón (misma altura) y los ordena de izquierda a derecha. */
function lineas(trozos) {
  const filas = [];
  for (const t of trozos.filter(t => t.t !== '').sort((a, b) => a.y - b.y || a.x - b.x)) {
    const f = filas.find(f => Math.abs(f.y - t.y) < 2);
    if (f) f.items.push(t); else filas.push({ y: t.y, items: [t] });
  }
  // Qt pone cada letra por separado: se unen las que están juntas; un hueco grande separa columnas
  return filas.map(f => {
    const cols = [];
    let prev = null;
    for (const i of f.items.sort((a, b) => a.x - b.x)) {
      const gap = prev ? i.x - prev.x : Infinity;
      if (gap > 14) cols.push(i.t);                           // otra columna
      else cols[cols.length - 1] += i.t;
      prev = i;
    }
    return cols.map(c => c.replace(/\s+/g, ' ').trim()).filter(Boolean);
  });
}

// ------------------------------------------------------------ PDF con clave estándar (AESV2 / RC4 no)

function abrirPdf(pdf, clave) {
  const s = latin(pdf);
  const trailer = s.slice(s.lastIndexOf('trailer'));
  const id = hexA8(trailer.match(/\/ID\s*\[\s*<([0-9a-fA-F]+)>/)[1]);
  const encNum = (trailer.match(/\/Encrypt (\d+) 0 R/) || [])[1];
  const objs = {};
  for (const m of s.matchAll(/(\d+) 0 obj/g)) objs[m[1]] = m.index + m[0].length;
  const dict = i => { const a = objs[i], b = s.indexOf('stream', a), c = s.indexOf('endobj', a); return s.slice(a, b >= 0 && b < c ? b : c); };
  let key = null;
  if (encNum) {
    const e = dict(encNum);
    if (!/\/AESV2/.test(e)) throw new Error('cifrado no soportado (solo AESV2)');
    const O = hexA8(e.match(/\/O\s*<([0-9a-fA-F]+)>/)[1]), P = parseInt(e.match(/\/P (-?\d+)/)[1], 10);
    key = claveArchivo(texto8(clave), O, P, id);
  }
  const objKey = n => md5(concat(key, new Uint8Array([n & 255, (n >> 8) & 255, (n >> 16) & 255, 0, 0, 0x73, 0x41, 0x6c, 0x54]))).slice(0, 16);
  return {
    root: trailer.match(/\/Root (\d+) 0 R/)[1],
    ref: n => String(n),
    dict: dict,
    stream: n => {
      const d = dict(n), a = s.indexOf('stream', objs[n]) + 6;
      const ini = a + (s[a] === '\r' ? 2 : 1);
      const len = parseInt(d.match(/\/Length (\d+)/)[1], 10);
      let b = pdf.slice(ini, ini + len);
      if (key) { const k = objKey(parseInt(n, 10)); const p = aesCbc(k, b.slice(0, 16), b.slice(16), false); b = p.slice(0, p.length - p[p.length - 1]); }
      return /FlateDecode/.test(d) ? inflar(b) : b;
    },
  };
}

/** Algoritmo 2 de la norma PDF (R4): clave del archivo a partir de la clave del usuario. */
function claveArchivo(pw, O, P, id) {
  const PAD = hexA8('28BF4E5E4E758A4164004E56FFFA01082E2E00B6D0683E802F0CA9FE6453697A');
  const p32 = new Uint8Array(32); p32.set(pw.slice(0, 32)); p32.set(PAD.slice(0, 32 - Math.min(32, pw.length)), Math.min(32, pw.length));
  let h = md5(concat(p32, O, new Uint8Array([P & 255, (P >> 8) & 255, (P >> 16) & 255, (P >> 24) & 255]), id));
  for (let i = 0; i < 50; i++) h = md5(h.slice(0, 16));
  return h.slice(0, 16);
}

// ------------------------------------------------------------ utilidades de bytes

function u8(a) { return Uint8Array.from(a, b => b & 255); }
function latin(b) { let s = ''; for (let i = 0; i < b.length; i += 8192) s += String.fromCharCode.apply(null, Array.from(b.slice(i, i + 8192))); return s; }
function texto8(s) { return Uint8Array.from(unescape(encodeURIComponent(s)), c => c.charCodeAt(0)); }
function hexA8(h) { return Uint8Array.from(h.match(/../g), x => parseInt(x, 16)); }
function concat() { const n = [].reduce.call(arguments, (s, a) => s + a.length, 0), o = new Uint8Array(n); let k = 0; for (const a of arguments) { o.set(a, k); k += a.length; } return o; }
function pkcs7(b) { const n = 16 - b.length % 16; return concat(b, new Uint8Array(n).fill(n)); }
function md5(b) {
  if (typeof Utilities !== 'undefined') return u8(Utilities.computeDigest(Utilities.DigestAlgorithm.MD5, Array.from(b, x => x > 127 ? x - 256 : x)));
  return new Uint8Array(require('crypto').createHash('md5').update(Buffer.from(b)).digest());
}

// ------------------------------------------------------------ AES-128 (CBC), sin dependencias

const AES_ = (function () {
  const S = new Uint8Array(256), Si = new Uint8Array(256);
  let p = 1, q = 1;
  do {
    p = p ^ ((p << 1) & 0xff) ^ (p & 0x80 ? 0x1b : 0);
    q ^= q << 1; q ^= q << 2; q ^= q << 4; q &= 0xff; if (q & 0x80) q ^= 0x09;
    const x = q ^ ((q << 1) | (q >> 7)) & 0xff ^ ((q << 2) | (q >> 6)) & 0xff ^ ((q << 3) | (q >> 5)) & 0xff ^ ((q << 4) | (q >> 4)) & 0xff ^ 0x63;
    S[p] = x & 0xff; Si[x & 0xff] = p;
  } while (p !== 1);
  S[0] = 0x63; Si[0x63] = 0;
  const xt = a => ((a << 1) ^ (a & 0x80 ? 0x1b : 0)) & 0xff;
  const mul = (a, b) => { let r = 0; while (b) { if (b & 1) r ^= a; a = xt(a); b >>= 1; } return r; };
  return { S, Si, xt, mul };
})();

function aesExpand(k) {
  const w = new Uint8Array(176); w.set(k);
  let rcon = 1;
  for (let i = 16; i < 176; i += 4) {
    let t = w.slice(i - 4, i);
    if (i % 16 === 0) { t = new Uint8Array([AES_.S[t[1]] ^ rcon, AES_.S[t[2]], AES_.S[t[3]], AES_.S[t[0]]]); rcon = AES_.xt(rcon); }
    for (let j = 0; j < 4; j++) w[i + j] = w[i - 16 + j] ^ t[j];
  }
  return w;
}

function aesBloque(w, b, cifrar) {
  const s = b.slice(), mul = AES_.mul;
  const add = r => { for (let i = 0; i < 16; i++) s[i] ^= w[r * 16 + i]; };
  const sub = box => { for (let i = 0; i < 16; i++) s[i] = box[s[i]]; };
  const shift = inv => { const t = s.slice(); for (let c = 0; c < 4; c++) for (let r = 0; r < 4; r++) s[c * 4 + r] = t[((inv ? c - r + 4 : c + r) % 4) * 4 + r]; };
  const mix = inv => {
    const m = inv ? [14, 11, 13, 9] : [2, 3, 1, 1];
    for (let c = 0; c < 4; c++) {
      const a = s.slice(c * 4, c * 4 + 4);
      for (let r = 0; r < 4; r++) s[c * 4 + r] = mul(a[r], m[0]) ^ mul(a[(r + 1) % 4], m[1]) ^ mul(a[(r + 2) % 4], m[2]) ^ mul(a[(r + 3) % 4], m[3]);
    }
  };
  if (cifrar) {
    add(0);
    for (let r = 1; r < 10; r++) { sub(AES_.S); shift(false); mix(false); add(r); }
    sub(AES_.S); shift(false); add(10);
  } else {
    add(10);
    for (let r = 9; r > 0; r--) { shift(true); sub(AES_.Si); add(r); mix(true); }
    shift(true); sub(AES_.Si); add(0);
  }
  return s;
}

function aesCbc(k, iv, datos, cifrar) {
  const w = aesExpand(k), out = new Uint8Array(datos.length);
  let prev = iv;
  for (let i = 0; i + 16 <= datos.length; i += 16) {
    const blq = datos.slice(i, i + 16);
    if (cifrar) { for (let j = 0; j < 16; j++) blq[j] ^= prev[j]; prev = aesBloque(w, blq, true); out.set(prev, i); }
    else { const p = aesBloque(w, blq, false); for (let j = 0; j < 16; j++) p[j] ^= prev[j]; out.set(p, i); prev = blq; }
  }
  return out;
}

// ------------------------------------------------------------ inflate (zlib), sin dependencias

function inflar(src) {
  let pos = 2, bit = 0;                                    // salta el encabezado zlib
  const out = [];
  const leer = n => { let v = 0; for (let i = 0; i < n; i++) { v |= ((src[pos] >> bit) & 1) << i; if (++bit === 8) { bit = 0; pos++; } } return v; };
  const arbol = lens => {
    const cnt = new Uint16Array(16), offs = new Uint16Array(16), sym = new Uint16Array(lens.length);
    for (const l of lens) cnt[l]++;
    cnt[0] = 0;
    for (let i = 1; i < 16; i++) offs[i] = offs[i - 1] + cnt[i - 1];
    lens.forEach((l, s) => { if (l) sym[offs[l]++] = s; });
    return { cnt, sym };
  };
  const decod = t => {
    let code = 0, first = 0, index = 0;
    for (let len = 1; len < 16; len++) {
      code |= leer(1); const c = t.cnt[len];
      if (code - c < first) return t.sym[index + (code - first)];
      index += c; first += c; first <<= 1; code <<= 1;
    }
    throw new Error('inflate: código inválido');
  };
  const LB = [3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258];
  const LE = [0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0];
  const DB = [1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577];
  const DE = [0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13];
  let fin = 0;
  while (!fin) {
    fin = leer(1);
    const tipo = leer(2);
    if (tipo === 0) {
      if (bit) { bit = 0; pos++; }
      const len = src[pos] | (src[pos + 1] << 8); pos += 4;
      for (let i = 0; i < len; i++) out.push(src[pos++]);
      continue;
    }
    let lt, dt;
    if (tipo === 1) {
      const l = new Array(288).fill(8, 0, 144).fill(9, 144, 256).fill(7, 256, 280).fill(8, 280, 288);
      lt = arbol(l); dt = arbol(new Array(30).fill(5));
    } else {
      const hlit = leer(5) + 257, hdist = leer(5) + 1, hclen = leer(4) + 4;
      const ord = [16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15], cl = new Array(19).fill(0);
      for (let i = 0; i < hclen; i++) cl[ord[i]] = leer(3);
      const ct = arbol(cl), lens = [];
      while (lens.length < hlit + hdist) {
        const sy = decod(ct);
        if (sy < 16) lens.push(sy);
        else if (sy === 16) { const p = lens[lens.length - 1]; for (let r = 3 + leer(2); r > 0; r--) lens.push(p); }
        else if (sy === 17) { for (let r = 3 + leer(3); r > 0; r--) lens.push(0); }
        else { for (let r = 11 + leer(7); r > 0; r--) lens.push(0); }
      }
      lt = arbol(lens.slice(0, hlit)); dt = arbol(lens.slice(hlit));
    }
    for (;;) {
      const sy = decod(lt);
      if (sy < 256) out.push(sy);
      else if (sy === 256) break;
      else {
        const i = sy - 257, len = LB[i] + leer(LE[i]);
        const d = decod(dt), dist = DB[d] + leer(DE[d]);
        for (let k = 0; k < len; k++) out.push(out[out.length - dist]);
      }
    }
  }
  return Uint8Array.from(out);
}

if (typeof module !== 'undefined') module.exports = { pagosDeCartola, lineasCartola, abrirPdf, latin, textos, cmap, inflar, aesCbc, md5, pkcs7, texto8 };
