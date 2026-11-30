/**
 * The Cat – peajes de las autopistas (Google Apps Script de la planilla).
 *
 * Pestaña "Peajes": una fila por cuenta o boleta que llega al correo desde [PEAJES_DESDE].
 *   Fecha, Autopista, Peajes ($ de tránsitos), Otros cargos (intereses, arriendo del TAG), Total, Patentes, Correo, Id.
 * - RutaPass (Ruta 68 y Santiago–San Antonio): el monto viene en el cuerpo del correo ("MONTO A PAGAR $…").
 * - Las demás (Costanera Norte, Vespucio Sur, Vespucio Oriente, Nogales–Puchuncaví, …): el monto está en el PDF.
 *   El PDF se pasa a texto con la conversión de Google Drive (OCR) y la copia se borra al tiro.
 * Cada correo se lee una sola vez (columna Id). Corre todos los días con las boletas.
 * Para comparar con el Kia Morning los peajes no cuentan: un auto a bencina paga los mismos.
 */

const PEAJES_DESDE = '2025/05/01';   // el auto es nuevo desde mayo de 2025
const COLS_PEAJES = ['Fecha', 'Autopista', 'Peajes', 'Otros cargos', 'Total', 'Patentes', 'Correo', 'Id'];
const AUTOPISTAS = [
  [/rutapass/i, 'RutaPass (Ruta 68, Santiago–San Antonio)'],
  [/cnorte|costaneranorte/i, 'Costanera Norte'],
  [/vespuciosur/i, 'Vespucio Sur'],
  [/avo1?\.cl|bill-y/i, 'Vespucio Oriente (AVO)'],
  [/canopsa/i, 'Nogales–Puchuncaví'],
  [/vespucionorte|procobroproveedor/i, 'Vespucio Norte'],
  [/autopistacentral/i, 'Autopista Central'],
];

function actualizarPeajes() {
  const t0 = Date.now();
  const libro = SpreadsheetApp.getActiveSpreadsheet();
  const sh = hoja(libro, 'Peajes', COLS_PEAJES);
  const vistos = new Set(sh.getLastRow() > 1 ? sh.getRange(2, 8, sh.getLastRow() - 1, 1).getValues().map(r => String(r[0])) : []);
  const q = 'after:' + PEAJES_DESDE + ' (from:rutapass-prod.dbnetcorp.io OR from:comprobantes@info.cnorte.cl OR ' +
    'from:comprobantes@info.vespuciosur.cl OR from:bill-y.com OR from:canopsa-prod.dbnetcorp.io OR from:vespucionorte.cl OR ' +
    'from:autopistacentral.cl OR (from:vespucionorteinfo@email.integrocorp.cl subject:disponible)) -subject:(desvío OR restricciones OR trabajos OR encuesta OR clave)';
  const nuevas = [], sinMonto = [];
  let pendientes = 0;
  for (const t of GmailApp.search(q, 0, 200)) {
    for (const m of t.getMessages()) {
      const id = m.getId();
      if (vistos.has(id)) continue;
      if (Date.now() - t0 > 270000) { pendientes++; continue; }      // el resto, en la próxima pasada
      const de = m.getFrom(), autopista = (AUTOPISTAS.find(a => a[0].test(de)) || [null, de])[1];
      let r = null, por = '';
      try { r = /rutapass|vespucionorte/i.test(de) ? cuentaRutaPass(m.getPlainBody()) : boletaPdf(m); } catch (e) { por = String(e).slice(0, 160); }
      vistos.add(id);
      if (!r || !(r.total > 0)) {
        sinMonto.push(autopista + ' ' + Utilities.formatDate(m.getDate(), 'America/Santiago', 'yyyy-MM-dd') + (por ? ' · ' + por : (r && r.motivo ? ' · ' + r.motivo : '')));
        continue;
      }
      nuevas.push([Utilities.formatDate(r.fecha || m.getDate(), 'America/Santiago', 'yyyy-MM-dd'), autopista, r.peajes, r.total - r.peajes,
        r.total, r.patentes || '', '=HYPERLINK("https://mail.google.com/mail/#all/' + id + '";"✉ Ver")', id]);
    }
  }
  if (nuevas.length) {
    sh.getRange(sh.getLastRow() + 1, 1, nuevas.length, COLS_PEAJES.length).setValues(nuevas);
    const n = sh.getLastRow() - 1;
    sh.getRange(2, 1, n, COLS_PEAJES.length).sort({ column: 1, ascending: true });
    sh.getRange(2, 1, n, 1).setNumberFormat('@');
    sh.getRange(2, 3, n, 3).setNumberFormat('"$"#,##0');
  }
  // Peajes que detecta la app al terminar cada viaje (pestaña "Peajes viajes", la escribe la app)
  let app = 0;
  const pv = libro.getSheetByName('Peajes viajes');
  if (pv && pv.getLastRow() > 1) {
    const filasApp = pv.getRange(2, 1, pv.getLastRow() - 1, COLS_PEAJES.length).getValues().filter(r => String(r[7]).startsWith('app:'));
    app = cargarPeajesRecorridos(filasApp, 'app:').recorridos;
  }
  const total = sh.getLastRow() > 1 ? sh.getRange(2, 3, sh.getLastRow() - 1, 1).getValues().reduce((s, r) => s + num(r[0]), 0) : 0;
  return { nuevas: nuevas.length, pendientes: pendientes, sinMonto: sinMonto, deLaApp: app, peajesTotal: total };
}

/** Monto en el cuerpo del correo: RutaPass ("correspondiente al 04/11/2026 … MONTO A PAGAR $24.062", peajes del mes)
 *  y Vespucio Norte ("Monto a pagar $ 5.610"). */
function cuentaRutaPass(texto) {
  const m = /MONTO A PAGAR[^\d$]{0,30}\$\s*([\d.]+)/i.exec(texto);
  if (!m) return null;
  const f = /correspondiente al (\d{2})\/(\d{2})\/(\d{4})/i.exec(texto);
  const v = pesosCl(m[1]);
  return { peajes: v, total: v, fecha: f ? new Date(+f[3], +f[2] - 1, +f[1]) : null };
}

/** Boleta en PDF: texto por la conversión de Drive y los montos de peajes, intereses y cargos. */
function boletaPdf(m) {
  const pdf = m.getAttachments().find(a => /pdf/i.test(a.getContentType()) || /\.pdf$/i.test(a.getName()));
  if (!pdf) return null;
  const doc = Drive.Files.create({ name: 'peaje-temporal', mimeType: 'application/vnd.google-apps.document' },
    pdf.copyBlob().setContentType('application/pdf'), { ocrLanguage: 'es' });
  let texto = '';
  try { texto = DocumentApp.openById(doc.id).getBody().getText(); }
  finally { Drive.Files.remove(doc.id); }
  // Sin montos: el motivo (solo etiquetas y cuántos números, nada del cliente) para ajustar el lector
  return montosBoleta(texto) || { total: 0, motivo: texto.length + ' caracteres; etiquetas: ' +
    texto.split(/\n/).map(x => x.trim()).filter(x => /^\$?\s?[\d.,]+(\s+\$?\s?[\d.,]+)*$/.test(x) && !/-/.test(x) ||
      /^(Peajes periodo|Inter[eé]s|Gastos|TOTAL)/i.test(x)).slice(0, 45).join(' | ') };
}

/**
 * Montos de una boleta de autopista (texto del PDF; la conversión de Drive no respeta las columnas).
 * Costanera Norte y Vespucio Sur listan los cargos exentos ("Peajes periodo CN", "Interes…", "TOTAL EXENTO") y después,
 * en el mismo orden, sus montos: se busca la tira de números cuya última cifra es la suma de las anteriores.
 * Probado con tools/probar_peajes.js.
 */
function montosBoleta(t) {
  // La conversión de Drive junta los cargos en una línea: se corta antes de cada etiqueta
  const lin = t.replace(/[ \t]+(?=(Peajes periodo|Inter[eé]s|Gastos|Recargo|TOTAL EXENTO|CARGOS AFECTOS))/gi, '\n')
    .split(/\n|\|/).map(x => x.trim()).filter(x => x);
  const s = lin.join(' ');
  const patentes = Array.from(new Set(s.match(/\b[A-Z]{4}\d{2}\b/g) || [])).join(' ');
  const suma = re => { let x = 0, m; const r = new RegExp(re.source, 'gi'); while ((m = r.exec(s))) x += pesosCl(m[1]); return x; };
  // 1) Lista de cargos exentos y sus montos en el mismo orden
  const i = lin.findIndex(x => /Peajes periodo/i.test(x));
  if (i >= 0) {
    const et = [];
    for (let k = i; k < lin.length && et.length < 10; k++) {
      // La etiqueta desde su palabra clave (con columnas, el nombre del cliente queda a la izquierda en la misma línea)
      const m = /(Peajes periodo.*|Inter[eé]s.*|Gastos.*|Recargo.*|TOTAL EXENTO)/i.exec(lin[k].replace(/\s+\$?\s?[\d.]+$/, ''));
      if (!m || /afecto/i.test(m[1])) continue;            // los cargos afectos a IVA van en otra lista
      et.push(m[1].trim());
      if (/^TOTAL EXENTO/i.test(m[1])) break;
    }
    const nums = lin.map(x => /^\$?\s?[\d.]+$/.test(x) ? pesosCl(x.replace('$', '')) : null);
    // Con columnas, cada etiqueta trae su monto en la misma línea
    const mismas = et.map(e => { const m = new RegExp(e.replace(/[.*+?^${}()|[\]\\]/g, '\\$&') + '\\s+\\$?\\s?([\\d.]+)', 'i').exec(s); return m ? pesosCl(m[1]) : null; });
    let vals = mismas.every(v => v !== null) ? mismas : null;
    for (let k = 0; !vals && k + et.length <= nums.length; k++) {
      const w = nums.slice(k, k + et.length);
      if (w.every(v => v !== null) && w[w.length - 1] > 0 && w.slice(0, -1).reduce((a, b) => a + b, 0) === w[w.length - 1]) vals = w;
    }
    if (vals) {
      let peajes = 0, otros = 0;
      et.slice(0, -1).forEach((e, j) => { if (/^Peajes/i.test(e)) peajes += vals[j]; else otros += vals[j]; });
      if (peajes) return { peajes: peajes, total: peajes + otros, patentes: patentes };
    }
  }
  // 2) Otras autopistas (Vespucio Oriente, Nogales–Puchuncaví): el total a pagar; si hay intereses, el texto trae
  //    los dos montos que suman ese total (consumo + intereses) y los peajes son el mayor
  const tot = /TOTAL (?:A )?PAGAR[^$]{0,120}?\$\s?([\d.]+)/i.exec(s) ||
    /TOTAL DETALLE CONSUMO[^$]{0,60}?\$\s?([\d.]+)/i.exec(s) || /PAGAR[^$]{0,40}?\$\s?([\d.]+)/i.exec(s) || /TOTAL EXENTO[^$]{0,60}?\$\s?([\d.]+)/i.exec(s);
  if (tot) {
    const T = pesosCl(tot[1]);
    const montos = (s.match(/\$\s?[\d.]+(?!,\d)/g) || []).map(x => pesosCl(x.replace('$', '')));
    let peajes = T;
    for (let k = 0; k + 1 < montos.length; k++) if (montos[k] + montos[k + 1] === T && montos[k] > 0 && montos[k + 1] > 0) { peajes = Math.max(montos[k], montos[k + 1]); break; }
    if (T > 0) return { peajes: peajes, total: T, patentes: patentes };
  }
  // 3) Último recurso (la conversión separó etiquetas y montos): el monto en pesos que más se repite, si aparece 3+ veces
  const veces = {};
  for (const x of s.match(/\$\s?[\d.]+(?![,\d])/g) || []) { const v = pesosCl(x.replace('$', '')); if (v > 0) veces[v] = (veces[v] || 0) + 1; }
  const top = Object.entries(veces).sort((a, b) => b[1] - a[1])[0];
  if (top && top[1] >= 3) return { peajes: +top[0], total: +top[0], patentes: patentes };
  return null;
}

/**
 * Peajes que no llegan por correo (plazas manuales y Autopase), estimados con los recorridos en el computador:
 * reemplaza las filas con Id "recorrido:…".
 */
function cargarPeajesRecorridos(filasNuevas, prefijo) {
  prefijo = prefijo || 'recorrido:';
  const sh = hoja(SpreadsheetApp.getActiveSpreadsheet(), 'Peajes', COLS_PEAJES);
  const n = sh.getLastRow() - 1;
  const quedan = n > 0 ? sh.getRange(2, 1, n, COLS_PEAJES.length).getFormulas().map((f, i) => f) : [];
  const vals = n > 0 ? sh.getRange(2, 1, n, COLS_PEAJES.length).getValues() : [];
  const todas = vals.map((v, i) => v.map((x, j) => quedan[i][j] || x)).filter(v => !String(v[7]).startsWith(prefijo))
    .concat(filasNuevas).sort((a, b) => String(fechaTexto(a[0])).localeCompare(String(fechaTexto(b[0]))));
  if (n > 0) sh.getRange(2, 1, n, COLS_PEAJES.length).clearContent();
  sh.getRange(2, 1, todas.length, 1).setNumberFormat('@');
  sh.getRange(2, 1, todas.length, COLS_PEAJES.length).setValues(todas.map(r => [fechaTexto(r[0])].concat(r.slice(1))));
  sh.getRange(2, 3, todas.length, 3).setNumberFormat('"$"#,##0');
  return { filas: todas.length, recorridos: filasNuevas.length, total: todas.reduce((s, r) => s + num(r[2]), 0) };
}

function pesosCl(x) { return parseInt(String(x).replace(/\./g, ''), 10) || 0; }

if (typeof module !== 'undefined') module.exports = Object.assign(module.exports || {}, { montosBoleta, cuentaRutaPass });
