/**
 * The Cat – estacionamientos pagados (Google Apps Script de la planilla).
 *
 * Pestaña "Estacionamientos": una fila por pago, desde los correos de Parking Digital de la App Copec
 * (parking@appcopec.com, "Pago de estacionamiento Parking Digital"): Fecha, Lugar, Monto, Patente, Boleta, Id.
 * La boleta PDF del correo se guarda en Drive (Boletas/Estacionamientos).
 * El aviso de Copec Pay ("Compra en Parking Digital") es el mismo pago: no se cuenta.
 * Corre todos los días con las boletas. En los resúmenes por correo se resta del neto; para comparar con el
 * Kia Morning no cuenta (un auto a bencina paga el mismo estacionamiento).
 */

const COLS_ESTAC = ['Fecha', 'Lugar', 'Monto', 'Patente', 'Boleta', 'Id'];

function actualizarEstacionamientos() {
  const t0 = Date.now();
  const sh = hoja(SpreadsheetApp.getActiveSpreadsheet(), 'Estacionamientos', COLS_ESTAC);
  const vistos = new Set(sh.getLastRow() > 1 ? sh.getRange(2, 6, sh.getLastRow() - 1, 1).getValues().map(r => String(r[0])) : []);
  const nuevas = [], errores = [];
  let pendientes = 0;
  for (const id of gmailBuscar(`from:parking@appcopec.com after:${DESDE_GMAIL}`)) {
    if (vistos.has('correo:' + id)) continue;
    if (Date.now() - t0 > 120000) { pendientes++; continue; }
    try {
      const m = gmailMensaje(id);
      const p = parkingCopec(m.html);
      vistos.add('correo:' + id);
      if (!p || vistos.has(p.id)) continue;
      const link = guardarPdf('Estacionamientos', { inicio: p.fecha, id: p.id }, m.pdf(), m.html);
      nuevas.push([p.fecha, p.lugar, p.monto, p.patente, link ? '=HYPERLINK("' + link + '";"📄 Boleta")' : '', p.id]);
      vistos.add(p.id);
    } catch (err) { errores.push(`${id}: ${err}`); }
  }
  if (nuevas.length) {
    sh.getRange(sh.getLastRow() + 1, 1, nuevas.length, COLS_ESTAC.length).setValues(nuevas);
    const n = sh.getLastRow() - 1;
    sh.getRange(2, 1, n, 1).setNumberFormat('@');
    sh.getRange(2, 1, n, COLS_ESTAC.length).sort({ column: 1, ascending: true });
    sh.getRange(2, 3, n, 1).setNumberFormat('"$"#,##0');
  }
  const total = sh.getLastRow() > 1 ? sh.getRange(2, 3, sh.getLastRow() - 1, 1).getValues().reduce((s, r) => s + (Number(r[0]) || 0), 0) : 0;
  return { nuevas: nuevas.length, pendientes: pendientes, errores: errores.slice(0, 5), total: total };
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

if (typeof module !== 'undefined') module.exports = { parkingCopec };
