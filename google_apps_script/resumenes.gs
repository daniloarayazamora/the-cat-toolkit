/**
 * The Cat – resúmenes por correo (Google Apps Script, pegado en la planilla "The Cat Toolkit – datos").
 *
 * Lee las pestañas Viajes y Cargas (las escribe The Cat Toolkit) y manda correos:
 *  - Semanal: domingos a las 20:00, últimos 7 días vs. los 7 anteriores.
 *  - Mensual: el día 1 a las 08:00, el mes que terminó vs. el mes anterior.
 *  - Anual:   el 1 de enero a las 08:00, el año que terminó (con el detalle por mes) vs. el año anterior.
 * Corre en los servidores de Google: no necesita el teléfono prendido.
 *
 * Instalar: Extensiones → Apps Script → pegar este archivo → Guardar → elegir "instalar" → Ejecutar.
 * "instalar" programa los envíos y manda al tiro 3 correos de prueba (semana, mes en curso y año en curso).
 */

const HORA_SEMANAL = 20;   // domingo 20:00
const HORA_MENSUAL = 8;    // día 1 a las 08:00 (el anual sale el 1 de enero con el mensual)
const MESES = ['enero', 'febrero', 'marzo', 'abril', 'mayo', 'junio', 'julio', 'agosto', 'septiembre', 'octubre', 'noviembre', 'diciembre'];

function instalar() {
  // Solo los disparadores de los resúmenes (los de las boletas son de boletas.gs)
  ScriptApp.getProjectTriggers().filter(t => /^resumen/.test(t.getHandlerFunction())).forEach(t => ScriptApp.deleteTrigger(t));
  ScriptApp.newTrigger('resumenSemanal').timeBased().onWeekDay(ScriptApp.WeekDay.SUNDAY).atHour(HORA_SEMANAL).create();
  ScriptApp.newTrigger('resumenMensualYAnual').timeBased().onMonthDay(1).atHour(HORA_MENSUAL).create();
  console.log('Programado: semanal (domingo %s:00) y mensual/anual (día 1, %s:00). Enviando pruebas…', HORA_SEMANAL, HORA_MENSUAL);
  probar();
}

/** Correos de prueba: la semana, el mes en curso y el año en curso (hasta hoy). */
function probar() {
  const hoy = new Date();
  enviar('semana', hace(hoy, 7), hoy, true);
  enviar('mes', new Date(hoy.getFullYear(), hoy.getMonth(), 1), hoy, true);
  enviar('año', new Date(hoy.getFullYear(), 0, 1), hoy, true);
}

function resumenSemanal() {
  const hoy = new Date();
  enviar('semana', hace(hoy, 7), hoy, false);
}

/** Día 1 de cada mes: el mes que terminó; si es enero, también el año que terminó. */
function resumenMensualYAnual() {
  const hoy = new Date();
  const finMes = new Date(hoy.getFullYear(), hoy.getMonth(), 1);
  enviar('mes', new Date(finMes.getFullYear(), finMes.getMonth() - 1, 1), finMes, false);
  if (hoy.getMonth() === 0) enviar('año', new Date(hoy.getFullYear() - 1, 0, 1), new Date(hoy.getFullYear(), 0, 1), false);
}

// ------------------------------------------------------------ correo

/** Resumen del período [desde, hasta) comparado con el período anterior de igual largo. */
function enviar(tipo, desde, hasta, prueba) {
  const libro = SpreadsheetApp.getActiveSpreadsheet();
  const tz = libro.getSpreadsheetTimeZone();
  const viajes = filas(libro.getSheetByName('Viajes'));
  const cargas = filas(libro.getSheetByName('Cargas'));
  const ingresos = filas(libro.getSheetByName('Ingresos'), true);
  const bencina = filas(libro.getSheetByName('Bencina equivalente'), true);

  // Período anterior: semana anterior, mes anterior o año anterior
  const ant = tipo === 'semana' ? [hace(desde, 7), desde]
    : tipo === 'mes' ? [new Date(desde.getFullYear(), desde.getMonth() - 1, 1), desde]
    : [new Date(desde.getFullYear() - 1, 0, 1), desde];

  const v = resumenViajes(viajes.filter(f => entre(f['Inicio'], desde, hasta)));
  const vAnt = resumenViajes(viajes.filter(f => entre(f['Inicio'], ant[0], ant[1])));
  const c = resumenCargas(cargas.filter(f => entre(f['Inicio'], desde, hasta)));
  const cAnt = resumenCargas(cargas.filter(f => entre(f['Inicio'], ant[0], ant[1])));

  const nombre = tipo === 'semana'
    ? 'semana del ' + Utilities.formatDate(desde, tz, 'd/M') + ' al ' + Utilities.formatDate(hace(hasta, 1 / 1440), tz, 'd/M')
    : tipo === 'mes' ? MESES[desde.getMonth()] + ' ' + desde.getFullYear()
    : 'año ' + desde.getFullYear();
  const columnas = { semana: ['esta semana', 'semana anterior'], mes: ['este mes', 'mes anterior'], 'año': ['este año', 'año anterior'] }[tipo];

  let html = `<div style="font-family:Arial,sans-serif;max-width:560px">` +
    `<h2 style="margin:0">🐱 The Cat – ${nombre}</h2>` +
    (prueba ? `<p style="color:#b26a00;margin:4px 0">Correo de prueba (datos hasta hoy)</p>` : '');
  html += tabla('🚗 Viajes', columnas,
    fila('Viajes', v.n, vAnt.n) +
    fila('Kilómetros', n1(v.km), n1(vAnt.km)) +
    fila('Tiempo manejando', horas(v.min), horas(vAnt.min)) +
    fila('Energía usada', n1(v.kwh) + ' kWh', n1(vAnt.kwh) + ' kWh') +
    fila('Consumo', whkm(v), whkm(vAnt)) +
    fila('Viaje más largo', v.largo ? n1(v.largo) + ' km' : '—', vAnt.largo ? n1(vAnt.largo) + ' km' : '—'));
  html += tabla('🔌 Cargas', columnas,
    fila('Cargas', c.n, cAnt.n) +
    fila('Energía cargada', n1(c.kwh) + ' kWh', n1(cAnt.kwh) + ' kWh') +
    fila('En casa', n1(c.casa) + ' kWh', n1(cAnt.casa) + ' kWh') +
    fila('Fuera', n1(c.fuera) + ' kWh', n1(cAnt.fuera) + ' kWh') +
    fila('Tiempo cargando', horas(c.horas * 60), horas(cAnt.horas * 60)));
  // Balance: lo que ganó el auto (Uber, DiDi) y lo que costó su energía, del período y desde el comienzo
  const b = balance(ingresos, cargas, desde, hasta, bencina), bAnt = balance(ingresos, cargas, ant[0], ant[1], bencina);
  const bTot = balance(ingresos, cargas, new Date(2000, 0, 1), hasta, bencina);
  html += tabla('💰 Balance', columnas,
    fila('Ganancias (Uber, DiDi)', pesos(b.ing), pesos(bAnt.ing)) +
    fila('Gasto en energía', pesos(b.gas), pesos(bAnt.gas)) +
    fila('<b>Neto</b>', signo(b.ing - b.gas), signo(bAnt.ing - bAnt.gas)) +
    fila('Bencina que habría gastado un Kia Morning', pesos(b.ben), pesos(bAnt.ben)) +
    fila('<b>Ahorro vs bencina</b>', signo(b.ben - b.gas), signo(bAnt.ben - bAnt.gas)));
  html += `<p style="font-size:14px;margin:8px 0 0">Total desde el comienzo: ganancias <b>${pesos(bTot.ing)}</b> · ` +
    `gasto en energía <b>${pesos(bTot.gas)}</b> · neto ${signo(bTot.ing - bTot.gas)} · ` +
    `ahorro vs bencina ${signo(bTot.ben - bTot.gas)} (un Kia Morning 1.0 habría gastado ${pesos(bTot.ben)} en bencina 93, en uso real: ficha + 20 %)</p>`;
  if (tipo === 'año') html += detallePorMes(viajes, cargas, desde.getFullYear(), hasta);
  html += `<p style="color:#888;font-size:12px;margin-top:18px">Los kWh de viajes sin % de salida y llegada son estimados (km × Wh/km). ` +
    `<a href="${libro.getUrl()}">Abrir la planilla</a></p></div>`;

  const para = Session.getEffectiveUser().getEmail();
  const asunto = `🐱 The Cat ${prueba ? '(prueba) ' : ''}– ${nombre}: ${v.n} viajes, ${n1(v.km)} km, neto ${pesos(b.ing - b.gas)}`;
  MailApp.sendEmail({ to: para, subject: asunto, htmlBody: html });
  console.log('Enviado a %s: %s (viajes %s, cargas %s). Cuota restante hoy: %s',
    para, asunto, v.n, c.n, MailApp.getRemainingDailyQuota());
}

/** Anual: una fila por mes con km, kWh usados y kWh cargados. */
function detallePorMes(viajes, cargas, anio, hasta) {
  let filasHtml = '';
  for (let m = 0; m < 12; m++) {
    const a = new Date(anio, m, 1), b = new Date(anio, m + 1, 1);
    if (a >= hasta) break;
    const v = resumenViajes(viajes.filter(f => entre(f['Inicio'], a, b)));
    const c = resumenCargas(cargas.filter(f => entre(f['Inicio'], a, b)));
    if (v.n === 0 && c.n === 0) continue;   // sin datos ese mes
    filasHtml += `<tr><td style="padding:3px 12px 3px 0">${MESES[m]}</td><td style="padding:3px 12px;text-align:right">${n1(v.km)} km</td>` +
      `<td style="padding:3px 12px;text-align:right">${n1(v.kwh)} kWh</td><td style="padding:3px 0;text-align:right">${n1(c.kwh)} kWh</td></tr>`;
  }
  return `<h3 style="margin:18px 0 6px">📅 Por mes</h3><table style="border-collapse:collapse;font-size:14px">` +
    `<tr style="color:#888;font-size:12px"><td></td><td style="padding:0 12px;text-align:right">recorrido</td>` +
    `<td style="padding:0 12px;text-align:right">usado</td><td style="text-align:right">cargado</td></tr>${filasHtml}</table>`;
}

function tabla(titulo, columnas, filasHtml) {
  return `<h3 style="margin:18px 0 6px">${titulo}</h3><table style="border-collapse:collapse;font-size:14px">` +
    `<tr style="color:#888;font-size:12px"><td></td><td style="padding:0 12px;text-align:right">${columnas[0]}</td>` +
    `<td style="text-align:right">${columnas[1]}</td></tr>${filasHtml}</table>`;
}

function fila(nombre, actual, anterior) {
  return `<tr><td style="padding:4px 12px 4px 0">${nombre}</td><td style="padding:4px 12px;text-align:right"><b>${actual}</b></td>` +
    `<td style="padding:4px 0;text-align:right;color:#888">${anterior}</td></tr>`;
}

// ------------------------------------------------------------ cálculos

/** Filas de una pestaña como objetos {encabezado: valor}. */
function filas(hoja, opcional) {
  if (!hoja) { if (!opcional) console.warn('Falta una pestaña (Viajes o Cargas)'); return []; }
  const datos = hoja.getDataRange().getValues();
  const enc = datos.shift() || [];
  return datos.map(r => Object.fromEntries(enc.map((h, i) => [h, r[i]])));
}

/** Fecha de la planilla (Date, o texto "AAAA-MM-DD HH:MM") dentro de [a, b). */
function entre(valor, a, b) {
  const d = valor instanceof Date ? valor : new Date(String(valor).replace(' ', 'T'));
  return !isNaN(d) && d >= a && d < b;
}

function hace(fecha, dias) { return new Date(fecha.getTime() - dias * 864e5); }
function num(x) { const n = typeof x === 'number' ? x : parseFloat(String(x).replace(',', '.')); return isNaN(n) ? 0 : n; }
function n1(x) { return (Math.round(x * 10) / 10).toLocaleString('es-CL'); }
function horas(min) { min = Math.round(min); return min >= 60 ? `${Math.floor(min / 60)} h ${min % 60} min` : `${min} min`; }
function whkm(v) { return v.km > 0 ? Math.round(v.kwh * 1000 / v.km) + ' Wh/km' : '—'; }

function resumenViajes(fs) {
  return {
    n: fs.length,
    km: fs.reduce((s, f) => s + num(f['Km']), 0),
    min: fs.reduce((s, f) => s + num(f['Minutos']), 0),
    kwh: fs.reduce((s, f) => s + num(f['kWh']), 0),
    largo: fs.reduce((m, f) => Math.max(m, num(f['Km'])), 0),
  };
}

/** Ganancias (pestaña Ingresos) y gasto en energía (columna Costo de Cargas) en [desde, hasta). */
function balance(ingresos, cargas, desde, hasta, bencina) {
  return {
    ben: (bencina || []).filter(f => entre(f['Fecha'], desde, hasta)).reduce((s, f) => s + num(f['Costo']), 0),
    ing: ingresos.filter(f => entre(f['Fecha'], desde, hasta)).reduce((s, f) => s + num(f['Monto']), 0),
    gas: cargas.filter(f => entre(f['Inicio'], desde, hasta)).reduce((s, f) => s + num(f['Costo']), 0),
  };
}
/** Monto en negrita: verde si es a favor (ahorro, ganancia), rojo si es en contra. */
function signo(x) { return `<b style="color:${x >= 0 ? '#1e8e3e' : '#d93025'}">${x > 0 ? '+' : ''}${pesos(x)}</b>`; }
function pesos(x) { return (x < 0 ? '−$' : '$') + Math.round(Math.abs(x)).toLocaleString('es-CL'); }

function resumenCargas(fs) {
  // "casa", "casa (estimada por boleta)", "fuera", "fuera (boleta): …"
  const kwh = l => fs.filter(f => !l || String(f['Lugar']).startsWith(l)).reduce((s, f) => s + num(f['kWh']), 0);
  return { n: fs.length, kwh: kwh(), casa: kwh('casa'), fuera: kwh('fuera'), horas: fs.reduce((s, f) => s + num(f['Horas']), 0) };
}
