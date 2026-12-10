/**
 * The Cat – estacionamientos pagados (Google Apps Script de la planilla).
 *
 * Pestaña "Estacionamientos": una fila por pago, desde los correos de Parking Digital de la App Copec
 * (parking@appcopec.com, "Pago de estacionamiento Parking Digital") y de la app Cenco Malls (appcencomalls@cencosud.cl,
 * "Detalles de tu pago de parking"; pagado con ticket, sin patente ni código: el Id es el del correo): Fecha, Lugar, Monto, Patente, Boleta, Id.
 * La boleta PDF del correo se guarda en Drive (Boletas/Estacionamientos).
 * El aviso de Copec Pay ("Compra en Parking Digital") es el mismo pago: no se cuenta.
 * Corre todos los días con las boletas. En los resúmenes por correo se resta del neto; para comparar con el
 * Kia Morning no cuenta (un auto a bencina paga el mismo estacionamiento).
 */

const ESTAC_DESDE = '2025/05/01';   // el auto es nuevo desde mayo de 2025
const COLS_ESTAC = ['Fecha', 'Lugar', 'Monto', 'Patente', 'Boleta', 'Id'];

function actualizarEstacionamientos() {
  const t0 = Date.now();
  const sh = hoja(SpreadsheetApp.getActiveSpreadsheet(), 'Estacionamientos', COLS_ESTAC);
  const vistos = new Set(sh.getLastRow() > 1 ? sh.getRange(2, 6, sh.getLastRow() - 1, 1).getValues().map(r => String(r[0])) : []);
  const props = PropertiesService.getScriptProperties();
  const leidos = new Set(JSON.parse(props.getProperty('ESTAC_CORREOS') || '[]'));     // correos ya leídos
  const nuevas = [], errores = [];
  let pendientes = 0;
  const fuentes = [
    { q: `from:parking@appcopec.com after:${ESTAC_DESDE}`, leer: m => parkingCopec(m.html) },
    { q: `from:appcencomalls@cencosud.cl subject:"Detalles de tu pago" after:${ESTAC_DESDE}`, leer: m => parkingCenco(m.html, m.id) },
  ];
  for (const f of fuentes) for (const id of gmailBuscar(f.q)) {
    if (leidos.has(id)) continue;
    if (Date.now() - t0 > 120000) { pendientes++; continue; }
    try {
      const m = gmailMensaje(id);
      m.id = id;
      const p = f.leer(m);
      leidos.add(id);
      if (!p || !(p.monto > 0) || vistos.has(p.id)) continue;      // $0: visita gratis
      let pdf = null;
      try { pdf = m.pdf(); } catch (e) { /* sin adjunto: queda el correo en PDF */ }
      const link = guardarPdf('Estacionamientos', { inicio: p.fecha, id: p.id }, pdf, m.html);
      nuevas.push([p.fecha, p.lugar, p.monto, p.patente, link ? '=HYPERLINK("' + link + '";"📄 Boleta")' : '', p.id]);
      vistos.add(p.id);
    } catch (err) { errores.push(`${id}: ${err}`); }
  }
  props.setProperty('ESTAC_CORREOS', JSON.stringify([...leidos]));
  if (nuevas.length) {
    const r0 = sh.getLastRow() + 1;
    sh.getRange(r0, 1, nuevas.length, 1).setNumberFormat('@');      // fecha como texto (si no, Sheets la convierte)
    sh.getRange(r0, 1, nuevas.length, COLS_ESTAC.length).setValues(nuevas);
  }
  ordenarEstacionamientos(sh);
  const total = sh.getLastRow() > 1 ? sh.getRange(2, 3, sh.getLastRow() - 1, 1).getValues().reduce((s, r) => s + (Number(r[0]) || 0), 0) : 0;
  return { nuevas: nuevas.length, pendientes: pendientes, errores: errores.slice(0, 5), total: total };
}

/** Fechas que Sheets convirtió a fecha → texto "AAAA-MM-DD HH:MM"; sin visitas gratis ($0); "Ticket" en Cenco; orden por fecha. */
function ordenarEstacionamientos(sh) {
  if (sh.getLastRow() < 2) return;
  const n = sh.getLastRow() - 1, rango = sh.getRange(2, 1, n, COLS_ESTAC.length);
  const vals = rango.getValues(), filasT = rango.getFormulas().map((fo, i) => fo.map((x, j) => x || vals[i][j]));
  const fmt = d => d instanceof Date ? Utilities.formatDate(d, 'America/Santiago', 'yyyy-MM-dd HH:mm') : String(d);
  const limpias = filasT.filter(f => Number(f[2]) > 0).map(f => [fmt(f[0]), f[1], f[2], f[3] || (/^cenco:/.test(f[5]) ? 'Ticket' : ''), f[4], f[5]])
    .sort((a, b) => a[0].localeCompare(b[0]));
  rango.clearContent();
  if (limpias.length) {
    sh.getRange(2, 1, limpias.length, 1).setNumberFormat('@');
    sh.getRange(2, 1, limpias.length, COLS_ESTAC.length).setValues(limpias);
    sh.getRange(2, 3, limpias.length, 1).setNumberFormat('"$"#,##0');
  }
}

/**
 * Lo que manda tools/cartolas_bancos.py (PC: abre las cartolas con la clave y busca movimientos del auto):
 *  - movimientos: [Fecha, Entidad, Concepto, Monto, Categoría, Nota, Archivo] → pestaña "Movimientos auto" (se reemplaza).
 *  - estacionamientos: [Fecha, Lugar, Monto, Medio, Id "cartola:…"] → pestaña Estacionamientos, salvo los que ya están
 *    por correo (mismo día y monto: Parking Digital de Copec, Cenco Malls).
 */
function cargarMovimientosAuto(d) {
  const libro = SpreadsheetApp.getActiveSpreadsheet();
  const cols = ['Fecha', 'Entidad', 'Concepto', 'Monto', 'Categoría', 'Nota', 'Archivo'];
  const mv = hoja(libro, 'Movimientos auto', cols);
  if (mv.getLastRow() > 1) mv.getRange(2, 1, mv.getLastRow() - 1, cols.length).clearContent();
  let filas = (d.movimientos || []).slice();
  // 10-dic (pedido del usuario): una carga de la cartola cuenta solo si tiene su factura en Boletas (mismo monto, ±3 días)
  const bol = libro.getSheetByName('Boletas');
  const facturas = [];
  if (bol && bol.getLastRow() > 1) {
    const dat = bol.getRange(1, 1, bol.getLastRow(), bol.getLastColumn()).getValues(), h = dat.shift(), c = n => h.indexOf(n);
    dat.forEach(r => { const t = Number(r[c('Total')]); const f = fechaTexto(r[c('Inicio')]).slice(0, 10);
      if (t > 0 && f) facturas.push({ t, f, que: [r[c('Proveedor')], r[c('Boleta')]].filter(String).join(' ') }); });
  }
  const dias = (a, b) => Math.abs(new Date(a + 'T12:00:00') - new Date(b + 'T12:00:00')) / 86400000;
  let sinFactura = 0;
  filas = filas.filter(r => {
    if (r[4] !== 'Carga') return true;
    const fa = facturas.find(x => Math.abs(x.t - Number(r[3])) <= 1 && dias(x.f, String(r[0]).slice(0, 10)) <= 3);
    if (!fa) { sinFactura++; return false; }
    r[5] = 'con factura (ya en Boletas): ' + fa.que; return true;
  });
  // Pagos a Bci Seguros por su portal (comprobante por correo): seguro del auto y SOAP; no se repiten si ya están en la cartola
  segurosBci().forEach(p => {
    if (filas.some(r => r[4] === 'Seguro' && Number(r[3]) === p.monto && dias(String(r[0]).slice(0, 10), p.fecha) <= 5)) return;
    filas.push([p.fecha, 'Bci Seguros (correo)', p.concepto, p.monto, 'Seguro', p.nota, p.tx]);
  });
  filas.sort((a, b) => String(a[0]).localeCompare(String(b[0])));
  if (filas.length) {
    mv.getRange(2, 1, filas.length, 1).setNumberFormat('@');
    mv.getRange(2, 1, filas.length, cols.length).setValues(filas);
    mv.getRange(2, 4, filas.length, 1).setNumberFormat('"$"#,##0');
  }
  const sh = hoja(libro, 'Estacionamientos', COLS_ESTAC);
  ordenarEstacionamientos(sh);
  const actuales = sh.getLastRow() > 1 ? sh.getRange(2, 1, sh.getLastRow() - 1, COLS_ESTAC.length).getValues() : [];
  const porCorreo = new Set(actuales.filter(f => !/^cartola:/.test(f[5])).map(f => String(f[0]).slice(0, 10) + '|' + Number(f[2])));
  const quedan = actuales.filter(f => !/^cartola:/.test(f[5]));
  const nuevas = (d.estacionamientos || []).filter(e => !porCorreo.has(String(e[0]).slice(0, 10) + '|' + Number(e[2])))
    .map(e => [e[0], e[1], e[2], e[3], '', e[4]]);
  if (actuales.length) sh.getRange(2, 1, actuales.length, COLS_ESTAC.length).clearContent();
  const todas = quedan.concat(nuevas);
  if (todas.length) { sh.getRange(2, 1, todas.length, 1).setNumberFormat('@'); sh.getRange(2, 1, todas.length, COLS_ESTAC.length).setValues(todas); }
  ordenarEstacionamientos(sh);
  return { movimientos: filas.length, cargasSinFactura: sinFactura, estacionamientos: nuevas.length, yaPorCorreo: (d.estacionamientos || []).length - nuevas.length };
}

/** Comprobantes del portal de pagos de Bci Seguros → [{ fecha, monto, tx, concepto, nota }] (SOAP si la transacción empieza con SOAP). */
function segurosBci() {
  const out = [];
  GmailApp.search('from:recaudacionweb@bciseguros.cl', 0, 100).forEach(th => th.getMessages().forEach(m => {
    const t = m.getPlainBody().replace(/[|*]/g, ' ').replace(/\s+/g, ' ');
    const tx = /\b((?:SOAP\d*|P)_\d+)\b/.exec(t) || /N[°º] ?Transacci[oó]n:?\s+([A-Z0-9]*_[A-Z0-9_]+)/i.exec(t);
    const mo = /Monto (?:pagado|aprobado):?\s+\$\s?([\d.]+)/i.exec(t) || /\$\s?([\d.]+)/.exec(t);
    if (!tx || !mo) return;
    const soap = /^SOAP/i.test(tx[1]);
    out.push({ fecha: Utilities.formatDate(m.getDate(), 'America/Santiago', 'yyyy-MM-dd'), monto: parseInt(mo[1].replace(/\./g, ''), 10),
      tx: tx[1], concepto: soap ? 'SOAP (Bci Seguros)' : 'Prima seguro del auto (Bci Seguros, vía Marsh)', nota: 'comprobante por correo' });
  }));
  return out;
}

/** Comprobante de Parking Digital (HTML del correo) → { fecha "AAAA-MM-DD HH:MM", lugar, monto, patente, id }. */
function parkingCopec(html) {
  const t = String(html).replace(/<style[\s\S]*?<\/style>/gi, ' ').replace(/<[^>]+>/g, ' ').replace(/&nbsp;/g, ' ').replace(/\s+/g, ' ');
  const monto = /Monto\s+\$?\s?([\d.]+)/.exec(t);
  const fh = /Fecha y\s+Hora\s+(\d{4}-\d{2}-\d{2})T(\d{2}:\d{2})/.exec(t);
  const tx = /C[oó]digo de Transacci[oó]n\s+([A-Za-z0-9]+)/.exec(t);
  if (!monto || !fh || !tx) return null;
  const pat = /Patente\s+([A-Z0-9]{5,7})\b/.exec(t);
  // Lo que sigue al código de transacción: "Mall Marina" (etiqueta "Mall"; otros recintos pueden traer otra)
  const lugar = /C[oó]digo de Transacci[oó]n\s+[A-Za-z0-9]+\s+(?:Mall|Lugar|Recinto|Estacionamiento)\s+(.{2,60}?)\s*$/.exec(t.trim());
  return { fecha: fh[1] + ' ' + fh[2], monto: parseInt(monto[1].replace(/\./g, ''), 10), patente: pat ? pat[1] : '',
           lugar: lugar ? lugar[1].trim() : '', id: 'parking:' + tx[1] };
}

/** Pago de parking de Cenco Malls (HTML del correo) → { fecha, lugar, monto, patente: 'Ticket', id }: se paga con el ticket, sin patente. */
function parkingCenco(html, idCorreo) {
  const t = String(html).replace(/<style[\s\S]*?<\/style>/gi, ' ').replace(/<[^>]+>/g, ' ').replace(/&nbsp;/g, ' ').replace(/\s+/g, ' ');
  const fh = /Fecha y hora\s+(\d{2})\/(\d{2})\/(\d{4})\s+a las\s+(\d{1,2}:\d{2})/i.exec(t);
  const total = /Total Pagado\s+(?:CLP\s+)?\$\s?([\d.]+)/i.exec(t);
  if (!fh || !total) return null;
  const lugar = /Mall\s+(.+?)\s+Tarjeta/.exec(t);
  return { fecha: `${fh[3]}-${fh[2]}-${fh[1]} ${fh[4].padStart(5, '0')}`, monto: parseInt(total[1].replace(/\./g, ''), 10), patente: 'Ticket',
           lugar: lugar ? lugar[1].trim() : 'Cenco Malls', id: 'cenco:' + idCorreo };
}

if (typeof module !== 'undefined') module.exports = { parkingCopec, parkingCenco };
