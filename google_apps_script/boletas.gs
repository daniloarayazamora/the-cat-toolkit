/**
 * The Cat – boletas de carga y de electricidad (Google Apps Script de la planilla "The Cat Toolkit – datos").
 *
 * Busca en Gmail las boletas de carga (Copec Voltex, Enel X Way, Enex) y las de Chilquinta de la casa, guarda cada
 * PDF en Drive (carpeta de la planilla → Boletas/<proveedor>) y anota una fila por boleta en la pestaña "Boletas".
 * The Cat Toolkit lee esa pestaña y la cruza con sus cargas (costo, $/kWh, link a la boleta) en la pestaña "Cargas".
 *
 * También lee los PDF que se dejen a mano en Boletas/Chilquinta casa (boletas bajadas del sitio de Chilquinta): esas
 * definen la dirección de la casa. Las que llegan por correo solo cuentan si tienen esa misma dirección de suministro
 * (así se ignoran, por ejemplo, las de la casa de un familiar). La dirección no va en el código.
 *
 * Instalar (una vez): elegir "instalarBoletas" → Ejecutar → autorizar (Gmail solo lectura, Drive, Documentos).
 * Queda corriendo todos los días; la app la llama al tocar "Actualizar boletas" (web app con clave, ver doGet).
 */

const DESDE_GMAIL = '2025/01/01';
const POR_VUELTA = 40;                     // boletas por ejecución (el resto, en la siguiente)
const LIMITE_MS = 4.5 * 60 * 1000;         // Apps Script corta a los 6 min
const COLUMNAS = ['Proveedor', 'Tipo', 'Inicio', 'kWh', 'Precio kWh', 'Total', 'Lugar', 'Boleta', 'ID',
                  'Periodo desde', 'Periodo hasta', 'kWh base', 'Precio marginal'];
const MESES_CORTOS = ['ene', 'feb', 'mar', 'abr', 'may', 'jun', 'jul', 'ago', 'sep', 'oct', 'nov', 'dic'];

// ------------------------------------------------------------ instalación y entrada

function instalarBoletas() {
  ScriptApp.getProjectTriggers().filter(t => t.getHandlerFunction() === 'actualizarBoletas').forEach(t => ScriptApp.deleteTrigger(t));
  ScriptApp.newTrigger('actualizarBoletas').timeBased().everyDays(1).atHour(6).create();
  const libro = SpreadsheetApp.getActiveSpreadsheet();
  hoja(libro, 'Boletas', COLUMNAS);
  // Consumo de la casa ANTES del auto, por mes de término de la boleta (sale del gráfico de 13 meses de una boleta
  // de antes del auto). Valores iniciales desde Boletas/base_sin_auto.json, si existe; después se editan en la planilla.
  const base = hoja(libro, 'Base sin auto', ['Mes', 'kWh']);
  const ini = carpeta('').getFilesByName('base_sin_auto.json');
  if (base.getLastRow() < 2 && ini.hasNext()) {
    const filas = Object.entries(JSON.parse(ini.next().getBlob().getDataAsString()));
    base.getRange(2, 1, filas.length, 2).setValues(filas);
  }
  // La app lee de aquí la dirección y la clave para su botón "Actualizar boletas" (nada de esto va en el código)
  const props = PropertiesService.getScriptProperties();
  if (!props.getProperty('CLAVE')) props.setProperty('CLAVE', Utilities.getUuid());
  const conf = hoja(libro, 'Config', ['Clave', 'Valor']);
  conf.getRange(2, 1, 2, 2).setValues([['boletas_url', ScriptApp.getService().getUrl() || ''], ['boletas_clave', props.getProperty('CLAVE')]]);
  conf.hideSheet();
  carpeta('Chilquinta casa');
  console.log(actualizarBoletas());
}

/** Llamada de la app: ?clave=… → busca boletas nuevas y responde un resumen en JSON. */
function doGet(e) {
  const ok = e && e.parameter && e.parameter.clave === PropertiesService.getScriptProperties().getProperty('CLAVE');
  const r = ok ? actualizarBoletas() : { error: 'clave incorrecta' };
  return ContentService.createTextOutput(JSON.stringify(r)).setMimeType(ContentService.MimeType.JSON);
}

/** Busca boletas nuevas (Gmail y carpeta de Chilquinta) y las agrega a la pestaña Boletas. */
function actualizarBoletas() {
  const t0 = Date.now();
  const libro = SpreadsheetApp.getActiveSpreadsheet();
  const sh = hoja(libro, 'Boletas', COLUMNAS);
  const vistos = new Set(sh.getLastRow() > 1 ? sh.getRange(2, 9, sh.getLastRow() - 1, 1).getValues().map(r => String(r[0])) : []);
  const props = PropertiesService.getScriptProperties();
  const hechos = new Set(JSON.parse(props.getProperty('MENSAJES') || '[]'));
  const nuevas = [];
  let pendientes = 0;
  const tiempo = () => Date.now() - t0 < LIMITE_MS && nuevas.length < POR_VUELTA;

  // Direcciones de suministro de la casa: las de las boletas dejadas en Boletas/Chilquinta casa
  const casa = new Set(JSON.parse(props.getProperty('DIRECCIONES_CASA') || '[]'));
  // PDF de Chilquinta dejados a mano en Drive
  const dir = carpeta('Chilquinta casa');
  const archivos = dir.getFilesByType(MimeType.PDF);
  while (archivos.hasNext()) {
    const a = archivos.next();
    if (hechos.has('drive:' + a.getId())) continue;
    if (!tiempo()) { pendientes++; continue; }
    try {
      for (const b of chilquinta(textoPdf(a.getBlob())) || []) {
        casa.add(b.direccion);
        if (vistos.has(b.id)) continue;
        b.proveedor = 'Chilquinta'; b.link = a.getUrl();
        nuevas.push(b); vistos.add(b.id);
      }
      hechos.add('drive:' + a.getId());
    } catch (err) { console.warn('Drive %s: %s', a.getName(), err); }
  }
  const fuentes = [
    { q: `from:info@appcopec.com subject:(comprobante) -subject:burger after:${DESDE_GMAIL}`, leer: m => copecDeHtml(m.getBody()), adjunto: false, prov: 'Copec' },
    { q: `from:noreply@bills.enelx.com subject:factura has:attachment after:${DESDE_GMAIL}`, leer: m => enelX(textoPdf(pdfDe(m))), adjunto: true, prov: 'Enel X' },
    { q: `from:gosocket.net subject:Enex has:attachment after:${DESDE_GMAIL}`, leer: m => enex(textoPdf(pdfDe(m)), m.getSubject()), adjunto: true, prov: 'Enex' },
    { q: `from:boletaelectronica@chilquinta.cl has:attachment after:${DESDE_GMAIL}`, leer: m => chilquinta(textoPdf(pdfDe(m))).filter(b => casa.has(b.direccion)), adjunto: true, prov: 'Chilquinta' },
  ];
  for (const f of fuentes) {
    for (const th of GmailApp.search(f.q, 0, 200)) {
      for (const m of th.getMessages()) {
        if (hechos.has(m.getId())) continue;
        if (!tiempo()) { pendientes++; continue; }
        try {
          for (const b of f.leer(m) || []) {
            if (vistos.has(b.id)) continue;
            b.proveedor = f.prov;
            b.link = guardarPdf(f.prov === 'Chilquinta' ? 'Chilquinta casa' : f.prov, b, f.adjunto ? pdfDe(m) : null);
            nuevas.push(b); vistos.add(b.id);
          }
          hechos.add(m.getId());
        } catch (err) { console.warn('%s %s: %s', f.prov, m.getId(), err); }
      }
    }
  }
  props.setProperty('DIRECCIONES_CASA', JSON.stringify([...casa]));
  props.setProperty('MENSAJES', JSON.stringify([...hechos]));

  const base = baseSinAuto(libro);
  if (nuevas.length) {
    const filasNuevas = nuevas.map(b => [b.proveedor, b.tipo, b.inicio, b.kwh, b.precio, b.total, b.lugar || '', b.link || '', b.id,
      b.desde || '', b.hasta || '', b.tipo === 'casa' ? (base[mesDe(b.hasta)] || '') : '', b.marginal || '']);
    sh.getRange(sh.getLastRow() + 1, 1, filasNuevas.length, COLUMNAS.length).setValues(filasNuevas);
    sh.getRange(2, 1, sh.getLastRow() - 1, COLUMNAS.length).sort({ column: 3, ascending: true });
  }
  if (pendientes) {
    // Quedó trabajo: sigue en un minuto (la primera vez hay muchas boletas antiguas)
    ScriptApp.getProjectTriggers().filter(t => t.getHandlerFunction() === 'seguirBoletas').forEach(t => ScriptApp.deleteTrigger(t));
    ScriptApp.newTrigger('seguirBoletas').timeBased().after(60 * 1000).create();
  }
  return { nuevas: nuevas.length, pendientes: pendientes, total: sh.getLastRow() - 1 };
}

function seguirBoletas() {
  ScriptApp.getProjectTriggers().filter(t => t.getHandlerFunction() === 'seguirBoletas').forEach(t => ScriptApp.deleteTrigger(t));
  actualizarBoletas();
}

// ------------------------------------------------------------ lectores (funciones puras, probadas con node)

/** Comprobante de Copec Voltex (formatos 2025 y 2026) desde el HTML del correo. */
function copecDeHtml(html) {
  const t = String(html).replace(/<style[\s\S]*?<\/style>/gi, ' ').replace(/<[^>]+>/g, ' ')
    .replace(/&nbsp;/g, ' ').replace(/&aacute;/g, 'á').replace(/&eacute;/g, 'é').replace(/&iacute;/g, 'í')
    .replace(/&oacute;/g, 'ó').replace(/&uacute;/g, 'ú').replace(/&ntilde;/g, 'ñ').replace(/\s+/g, ' ');
  const idm = /boletas\/([A-Za-z0-9]+)\.pdf/.exec(html) || /(?:ID transacci[oó]n|N° de transacci[oó]n)\s+([A-Za-z0-9]{15,})/.exec(t);
  if (!idm) return [];
  const precio = /\$\s?([\d.]+)\s*(?:\/\s*kWh|Precio por kWh)/i.exec(t);
  const kwh = /(?:\/\s*kWh|Precio por kWh)\s+([\d.,]+)/i.exec(t);
  const total = /(?:^|\s)Total\s+\$\s?([\d.]+)/.exec(t);
  const inicio = /(?:Inicio|Fecha)\s+(\d{2}\/\d{2}\/\d{4}\s+\d{2}:\d{2})/.exec(t);
  const lugar = /Direcci[oó]n:\s*(.+?)\s+Descarga/.exec(t);
  if (!kwh || !total || !inicio) return [];
  return [{ tipo: 'carga', id: 'copec:' + idm[1], inicio: fecha(inicio[1]), kwh: numero(kwh[1]), precio: precio ? entero(precio[1]) : '',
            total: entero(total[1]), lugar: lugar ? lugar[1].trim() : '', pdfUrl: 'https://apipr.muevovoltex.com/boletas/' + idm[1] + '.pdf' }];
}

/**
 * Boleta de Enel X Way (texto del PDF): una o más recargas con precio, kWh y subtotal, y sus fechas.
 * El orden del texto cambia según cómo se extrae, así que líneas y fechas se buscan por separado y se emparejan.
 */
function enelX(t) {
  const num = /N°\s*(\d{4,})/.exec(t);
  const lineas = [...t.matchAll(/([\d.]+,\d+)\s*\$\/kWh\s+([\d.]+,\d+)\s*kWh\s+([\d.]+)/g)];
  const fechas = [...t.matchAll(/(\d{2}\/\d{2}\/\d{4})\s+(\d{2}:\d{2})/g)];
  if (!lineas.length) {
    const tot = /TOTAL PAGAR\s+([\d.]+)/i.exec(t) || /([\d.]+)\s+TOTAL PAGAR/i.exec(t);
    const d = /D[IÍ]A:\s*(\d{1,2})[\s\S]{0,40}?MES:\s*(\d{1,2})[\s\S]{0,40}?A[NÑ]O:\s*(\d{4})/i.exec(t) ||
              /MES:\s*(\d{1,2})\s+A[NÑ]O:\s*(\d{4})\s+D[IÍ]A:\s*(\d{1,2})/i.exec(t);
    if (!tot || !d || !num) return [];
    const [dd, mm, yy] = d[0].toUpperCase().startsWith('MES') ? [d[3], d[1], d[2]] : [d[1], d[2], d[3]];
    return [{ tipo: 'carga', id: 'enelx:' + num[1], inicio: `${yy}-${mm.padStart(2, '0')}-${dd.padStart(2, '0')} 12:00`, kwh: '', precio: '',
              total: entero(tot[1]), lugar: 'Enel X Way (boleta sin detalle)' }];
  }
  return lineas.map((m, i) => {
    const f = fechas[i] || fechas[0];
    if (!f) return null;
    return { tipo: 'carga', id: 'enelx:' + (num ? num[1] : f[1]) + (i ? '-' + i : ''), inicio: fecha(f[1] + ' ' + f[2]),
             kwh: numero(m[2]), precio: Math.round(numero(m[1])), total: entero(m[3]), lugar: 'Enel X Way' };
  }).filter(Boolean);
}

/** Boleta de Enex (texto del PDF y asunto del correo, que trae la fecha: "… del 10/04/2026 …"). */
function enex(t, asunto) {
  const num = /N[º°]\s*:?\s*([\d.]{6,})/.exec(t);
  // Cantidad (kWh, coma decimal) y precio unitario neto (4 decimales)
  const wh = /([\d.]+),000\s+0,0000\s*KW\s+([\d,]+)\.\d{2}/i.exec(t);     // formato en Wh, con el neto en formato inglés
  const kwh = wh ? [null, String(numero(wh[1]) / 1000).replace('.', ',')] :
              /(\d*,\d{3})\s*KW\b/i.exec(t) || /(\d*,\d{3})\s+\d+,\d{4}/.exec(t) || /ENERG[IÍ]A\s+(\d*,\d{3})/i.exec(t) ||
              /(\d*,\d{3})\s+\d+\s+\d+,\d{4}/.exec(t);
  const unit = /(\d+,\d{4})/.exec(t);
  const total = /TOTAL A PAGAR\s+([\d.]+)/i.exec(t);
  const dia = /(\d{2})[\/_-](\d{2})[\/_-](\d{4})/.exec(asunto || '');
  if (!kwh || !dia) return [];
  const k = numero(kwh[1]);
  const tot = total ? entero(total[1]) : wh ? Math.round(parseInt(wh[2].replace(/,/g, ''), 10) * 1.19)
            : (unit && numero(unit[1]) > 0 ? Math.round(Math.round(k * numero(unit[1])) * 1.19) : null);
  if (!tot) return [];
  return [{ tipo: 'carga', id: 'enex:' + (num ? num[1].replace(/\./g, '') : dia.slice(1).join('')), inicio: `${dia[3]}-${dia[2]}-${dia[1]} 12:00`,
            kwh: k, precio: k > 0 ? Math.round(tot / k) : '', total: tot, lugar: 'Enex' }];
}

/**
 * Boleta de Chilquinta (texto del PDF), con su dirección de suministro para saber si es la de la casa. Precio marginal = lo que sube con cada kWh:
 * electricidad consumida + transporte + fondo de estabilización, dividido por los kWh.
 */
function chilquinta(t) {
  const dir = /Direcci[oó]n de Suministro:\s*([^\n]+?)(?:\s{2,}|\n|$)/i.exec(t);
  const per = /Monto del per[ií]odo:\s*(\d{1,2}\s+\w{3}\s+\d{4})\s*-\s*(\d{1,2}\s+\w{3}\s+\d{4})/i.exec(t);
  const elec = /Electricidad consumida\s+(\d+)\s*kWh\s+\$\s*([\d.]+)/i.exec(t);
  if (!per || !elec) return [];
  const transp = /transporte de electricidad\s+\$\s*([\d.]+)/i.exec(t);
  const fondo = /Estabilizaci[oó]n\s+\d+\s*kWh\s+\$\s*([\d.]+)/i.exec(t);
  const total = /Sector tarifario:\s*\S+\s+\$\s*([\d.]+)/i.exec(t) || /Total a pagar\s+\$?\s*([\d.]+)/i.exec(t);
  const kwh = parseInt(elec[1], 10);
  const variable = entero(elec[2]) + (transp ? entero(transp[1]) : 0) + (fondo ? entero(fondo[1]) : 0);
  const desde = fechaLarga(per[1]), hasta = fechaLarga(per[2]);
  return [{ tipo: 'casa', id: 'chilquinta:' + hasta, inicio: hasta + ' 23:59', kwh: kwh, precio: kwh ? Math.round(variable / kwh) : '',
            total: total ? entero(total[1]) : '', lugar: 'Casa', direccion: dir ? dir[1].trim().toUpperCase() : '', desde: desde, hasta: hasta, marginal: kwh ? Math.round(variable / kwh) : '' }];
}

function numero(s) { return parseFloat(String(s).replace(/\./g, '').replace(',', '.').replace(/^\./, '0.')); }
function entero(s) { return parseInt(String(s).replace(/\./g, ''), 10); }
/** "21/11/2026 16:13" → "2026-11-21 16:13" (texto: la planilla no lo cambia de zona horaria). */
function fecha(s) { const m = /(\d{2})\/(\d{2})\/(\d{4})\s+(\d{2}:\d{2})/.exec(s); return `${m[3]}-${m[2]}-${m[1]} ${m[4]}`; }
/** "15 abr 2026" → "2026-04-15". */
function fechaLarga(s) {
  const m = /(\d{1,2})\s+(\w{3})\s+(\d{4})/.exec(s);
  return `${m[3]}-${String(MESES_CORTOS.indexOf(m[2].toLowerCase()) + 1).padStart(2, '0')}-${m[1].padStart(2, '0')}`;
}
function mesDe(iso) { return MESES_CORTOS[parseInt(String(iso).slice(5, 7), 10) - 1]; }

// ------------------------------------------------------------ Gmail, Drive y planilla

function pdfDe(m) { return m.getAttachments().find(a => /pdf$/i.test(a.getContentType()) || /\.pdf$/i.test(a.getName())); }

/** Texto de un PDF: se convierte a Documento de Google, se lee y se borra (servicio avanzado Drive). */
function textoPdf(blob) {
  if (!blob) return '';
  const f = Drive.Files.create({ name: 'tmp-boleta', mimeType: MimeType.GOOGLE_DOCS }, blob);
  try { return DocumentApp.openById(f.id).getBody().getText(); }
  finally { DriveApp.getFileById(f.id).setTrashed(true); }
}

/** Guarda el PDF en Boletas/<proveedor> (si no está) y devuelve su link. */
function guardarPdf(prov, b, adjunto) {
  const dir = carpeta(prov);
  const nombre = `${prov} ${String(b.inicio).replace(':', '')} ${b.id.split(':')[1]}.pdf`;
  const ya = dir.getFilesByName(nombre);
  if (ya.hasNext()) return ya.next().getUrl();
  let blob = adjunto ? adjunto.copyBlob() : null;
  if (!blob && b.pdfUrl) {
    const r = UrlFetchApp.fetch(b.pdfUrl, { muteHttpExceptions: true });
    if (r.getResponseCode() === 200) blob = r.getBlob();
  }
  if (!blob) return '';
  return dir.createFile(blob.setName(nombre)).getUrl();
}

/** Carpeta Boletas/<nombre> junto a la planilla (la crea si falta); nombre vacío = la carpeta Boletas. */
function carpeta(nombre) {
  const padre = DriveApp.getFileById(SpreadsheetApp.getActiveSpreadsheet().getId()).getParents().next();
  const sub = (p, n) => { const it = p.getFoldersByName(n); return it.hasNext() ? it.next() : p.createFolder(n); };
  const boletas = sub(padre, 'Boletas');
  return nombre ? sub(boletas, nombre) : boletas;
}

function hoja(libro, nombre, encabezado) {
  let sh = libro.getSheetByName(nombre);
  if (!sh) {
    sh = libro.insertSheet(nombre);
    sh.getRange(1, 1, 1, encabezado.length).setValues([encabezado]).setFontWeight('bold');
    sh.setFrozenRows(1);
  }
  return sh;
}

function baseSinAuto(libro) {
  const sh = libro.getSheetByName('Base sin auto');
  const out = {};
  if (sh && sh.getLastRow() > 1) sh.getRange(2, 1, sh.getLastRow() - 1, 2).getValues().forEach(r => { out[String(r[0]).toLowerCase()] = r[1]; });
  return out;
}

if (typeof module !== 'undefined') module.exports = { copecDeHtml, enelX, enex, chilquinta, fechaLarga };
