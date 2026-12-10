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
  const estac = filas(libro.getSheetByName('Estacionamientos'), true);
  // 10-dic (confirmado por el usuario): crédito del auto (Santander Consumer), seguro, pagos a EAuto y accesorios, de la
  // pestaña Movimientos auto (cartolas + comprobantes por correo)
  const movs = filas(libro.getSheetByName('Movimientos auto'), true);
  const tips = tipo === 'semana' ? seccionTips(filas(libro.getSheetByName('Tips'), true), cargas, desde, hasta, tz) : null;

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
  const b = balance(ingresos, cargas, desde, hasta, bencina, estac, movs), bAnt = balance(ingresos, cargas, ant[0], ant[1], bencina, estac, movs);
  const bTot = balance(ingresos, cargas, new Date(2000, 0, 1), hasta, bencina, estac, movs);
  html += tabla('💰 Balance', columnas,
    fila('Ganancias (Uber, DiDi)', pesos(b.ing), pesos(bAnt.ing)) +
    fila('Gasto en energía', pesos(b.gas), pesos(bAnt.gas)) +
    (b.est || bAnt.est ? fila('Estacionamientos', pesos(b.est), pesos(bAnt.est)) : '') +
    (b.cre || bAnt.cre ? fila('Crédito del auto', pesos(b.cre), pesos(bAnt.cre)) : '') +
    (b.otr || bAnt.otr ? fila('Seguro, mantención y otros', pesos(b.otr), pesos(bAnt.otr)) : '') +
    fila('<b>Neto</b>', signo(neto(b)), signo(neto(bAnt))) +
    fila('Bencina que habría gastado un Kia Morning', pesos(b.ben), pesos(bAnt.ben)) +
    fila('<b>Ahorro vs bencina</b>', signo(b.ben - b.gas), signo(bAnt.ben - bAnt.gas)));
  html += `<p style="font-size:14px;margin:8px 0 0">Total desde el comienzo: ganancias <b>${pesos(bTot.ing)}</b> · ` +
    `gasto en energía <b>${pesos(bTot.gas)}</b>` + (bTot.est ? ` · estacionamientos <b>${pesos(bTot.est)}</b>` : '') +
    (bTot.cre ? ` · crédito <b>${pesos(bTot.cre)}</b>` : '') + (bTot.otr ? ` · seguro y otros <b>${pesos(bTot.otr)}</b>` : '') +
    ` · neto ${signo(neto(bTot))} · ` +
    `ahorro vs bencina ${signo(bTot.ben - bTot.gas)} (un Kia Morning 1.0 habría gastado ${pesos(bTot.ben)} en bencina 93, en uso real: ficha + 20 %)</p>`;
  if (tips) html += tips.html;
  if (tipo === 'año') html += detallePorMes(viajes, cargas, desde.getFullYear(), hasta);
  html += `<p style="color:#888;font-size:12px;margin-top:18px">Los kWh de viajes sin % de salida y llegada son estimados (km × Wh/km). ` +
    `<a href="${libro.getUrl()}">Abrir la planilla</a></p></div>`;

  const para = Session.getEffectiveUser().getEmail();
  const asunto = `🐱 The Cat ${prueba ? '(prueba) ' : ''}– ${nombre}: ${v.n} viajes, ${n1(v.km)} km, neto ${pesos(neto(b))}` +
    (tips && tips.nota !== null ? ` · nota ${tips.nota > 0 ? '+' : ''}${tips.nota}` : '');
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

/** Ganancias (pestaña Ingresos), gasto en energía (columna Costo de Cargas) y estacionamientos en [desde, hasta).
 *  Los estacionamientos no entran en el ahorro vs bencina: un auto a bencina paga lo mismo. */
function balance(ingresos, cargas, desde, hasta, bencina, estac, movs) {
  const mv = cats => (movs || []).filter(f => cats.includes(String(f['Categoría'])) && entre(f['Fecha'], desde, hasta)).reduce((s, f) => s + num(f['Monto']), 0);
  return {
    cre: mv(['Crédito']),
    otr: mv(['Seguro', 'Mantención', 'Auto (EAuto)', 'Accesorios/insumos']),
    est: (estac || []).filter(f => entre(f['Fecha'], desde, hasta)).reduce((s, f) => s + num(f['Monto']), 0),
    ben: (bencina || []).filter(f => entre(f['Fecha'], desde, hasta)).reduce((s, f) => s + num(f['Costo']), 0),
    ing: ingresos.filter(f => entre(f['Fecha'], desde, hasta)).reduce((s, f) => s + num(f['Monto']), 0),
    gas: cargas.filter(f => entre(f['Inicio'], desde, hasta)).reduce((s, f) => s + num(f['Costo']), 0),
  };
}
/** Lo que deja el auto: ganancias menos energía, estacionamientos, crédito, seguro y otros. */
function neto(b) { return b.ing - b.gas - b.est - (b.cre || 0) - (b.otr || 0); }
/** Monto en negrita: verde si es a favor (ahorro, ganancia), rojo si es en contra. */
function signo(x) { return `<b style="color:${x >= 0 ? '#1e8e3e' : '#d93025'}">${x > 0 ? '+' : ''}${pesos(x)}</b>`; }
function pesos(x) { return (x < 0 ? '−$' : '$') + Math.round(Math.abs(x)).toLocaleString('es-CL'); }

function resumenCargas(fs) {
  // "casa", "casa (estimada por boleta)", "fuera", "fuera (boleta): …"
  const kwh = l => fs.filter(f => !l || String(f['Lugar']).startsWith(l)).reduce((s, f) => s + num(f['kWh']), 0);
  return { n: fs.length, kwh: kwh(), casa: kwh('casa'), fuera: kwh('fuera'), horas: fs.reduce((s, f) => s + num(f['Horas']), 0) };
}

// ------------------------------------------------------------ tips de manejo (correo semanal)

/** Nota de −10 a 10 → [ícono, título]. */
const NOTAS = [[10, '🏆', '¡Leyenda del ahorro!'], [7, '🥇', 'Gran ahorrador'], [4, '👍', 'Ahorrador'], [1, '🙂', 'Vas bien'],
  [0, '😐', 'Empate'], [-3, '😬', 'Se te fue el pie'], [-6, '👎', 'Pata pesada'], [-9, '😤', 'Deshonor'], [-10, '🤦', 'Deshonor total']];
const TIPS_POR_DIA = 6;

/**
 * Pestaña Tips (la escribe la app): en cada tramo largo de ruta, la energía que ahorraste (+) o gastaste de más (−)
 * por la velocidad que elegiste, comparada con la de referencia (subida: la sugerida; bajada: la que toma el auto
 * solo, con tope el máximo; plano: el máximo de la calle). Devuelve {html, nota} o null si no hubo tramos.
 */
function seccionTips(tips, cargas, desde, hasta, tz) {
  // Solo los que calzan con la velocidad (más lento → ahorro, más rápido → gasto); al revés es por el tráfico
  const fs = tips.filter(f => entre(fechaDe(f['Inicio']), desde, hasta) && num(f['Wh']) !== 0 &&
      !(num(f['Vel. media']) < num(f['Vel. referencia']) && num(f['Wh']) < 0) && !(num(f['Vel. media']) > num(f['Vel. referencia']) && num(f['Wh']) > 0))
    .sort((a, b) => fechaDe(a['Inicio']) - fechaDe(b['Inicio']));
  const ahorro = fs.filter(f => num(f['Wh']) > 0).reduce((s, f) => s + num(f['Wh']), 0) / 1000;
  const extra = -fs.filter(f => num(f['Wh']) < 0).reduce((s, f) => s + num(f['Wh']), 0) / 1000;
  let html = `<h3 style="margin:18px 0 6px">💡 Tips de manejo</h3>`;
  if (ahorro + extra < 0.05) return { html: html + `<p style="font-size:14px;margin:0">Esta semana no hubo tramos largos de ruta para comentar.</p>`, nota: null };
  const nota = Math.round(10 * (ahorro - extra) / (ahorro + extra));
  const [, icono, titulo] = NOTAS.find(n => nota >= n[0]) || NOTAS[NOTAS.length - 1];
  const precio = precioKwh(cargas, hasta);
  const color = nota > 0 ? '#1e8e3e' : nota < 0 ? '#d93025' : '#555';
  html += `<table style="border-collapse:collapse;margin:0 0 8px"><tr><td style="font-size:52px;padding-right:12px">${icono}</td>` +
    `<td style="font-size:14px"><div style="font-size:20px;color:${color}"><b>Nota ${nota > 0 ? '+' : ''}${nota} / 10</b> · ${titulo}</div>` +
    `Por la velocidad que elegiste: ahorraste <b style="color:#1e8e3e">${n2(ahorro)} kWh</b> y gastaste de más ` +
    `<b style="color:#d93025">${n2(extra)} kWh</b>` + (precio ? ` (neto ${signo((ahorro - extra) * precio)})` : '') + `.</td></tr></table>`;

  // Por día: los tramos que más pesaron
  const dias = {};
  fs.forEach(f => { const k = Utilities.formatDate(fechaDe(f['Inicio']), tz, 'yyyy-MM-dd'); (dias[k] = dias[k] || []).push(f); });
  for (const k of Object.keys(dias).sort()) {
    const todos = dias[k], top = todos.slice().sort((a, b) => Math.abs(num(b['Wh'])) - Math.abs(num(a['Wh']))).slice(0, TIPS_POR_DIA)
      .sort((a, b) => fechaDe(a['Inicio']) - fechaDe(b['Inicio']));
    const neto = todos.reduce((s, f) => s + num(f['Wh']), 0) / 1000;
    html += `<p style="margin:12px 0 4px;font-size:14px"><b>${diaTexto(fechaDe(todos[0]['Inicio']), tz)}</b> ` +
      `<span style="color:${neto >= 0 ? '#1e8e3e' : '#d93025'}">(${neto > 0 ? '+' : neto < 0 ? '−' : ''}${n2(Math.abs(neto))} kWh)</span></p>` +
      `<ul style="margin:0;padding-left:20px;font-size:14px">` + top.map(f => `<li style="margin:3px 0">${fraseTip(f, tz)}</li>`).join('') + `</ul>`;
    if (todos.length > top.length) html += `<p style="margin:2px 0 0 20px;font-size:12px;color:#888">y ${todos.length - top.length} tramos más con diferencias chicas</p>`;
  }
  html += `<p style="color:#888;font-size:12px;margin-top:8px">Estimación con la física del auto (peso, aire, rodadura, pendiente del terreno y ` +
    `regeneración ~63 %) sobre la misma distancia. Referencia: en subida, la velocidad sugerida por la app; en bajada, la que el auto toma solo ` +
    `(con tope el máximo); en plano, el máximo de la calle. Nota = (ahorro − gasto extra) ÷ (ahorro + gasto extra) × 10.</p>`;
  return { html: html, nota: nota };
}

/** Una línea redactada para un tramo. */
function fraseTip(f, tz) {
  const wh = num(f['Wh']), km = num(f['Km']), grados = Math.abs(num(f['Pendiente °']));
  const v = Math.round(num(f['Vel. media'])), ref = Math.round(num(f['Vel. referencia']));
  const maximo = f['Referencia'] === 'máximo';
  const hora = Utilities.formatDate(fechaDe(f['Inicio']), tz, 'HH:mm');
  const lugar = lugarTip(f);
  // Tiempo: cuánto más lento (o más rápido) que a la velocidad de referencia
  const seg = Math.round(km * 3600 * (1 / Math.max(v, 1) - 1 / Math.max(ref, 1)));
  const tiempo = Math.abs(seg) < 5 ? '' : seg > 0 ? `, a cambio de ${dur(seg)} más de viaje` : `, para llegar ${dur(-seg)} antes`;
  const kwh = `<b style="color:${wh >= 0 ? '#1e8e3e' : '#d93025'}">${n2(Math.abs(wh) / 1000)} kWh${wh >= 0 ? '' : ' extra'}</b>`;
  const g = `${n1(grados)}°`;
  let txt;
  if (f['Tipo'] === 'subida') {
    txt = `Subida de ${n1(km)} km a ${g}${lugar}: subiste a <b>${v} km/h</b> (sugerida ${ref})` +
      (wh >= 0 ? ` y ahorraste ${kwh}${tiempo}.` : ` y gastaste ${kwh}${tiempo}. Subir algo más lento rinde: el aire cuesta el cuadrado de la velocidad.`);
  } else if (f['Tipo'] === 'bajada') {
    txt = `Bajada de ${n1(km)} km a ${g}${lugar}: bajaste a <b>${v} km/h</b> (${maximo ? 'máximo' : 'el auto solo iría a'} ${ref})` +
      (wh >= 0 ? ` y la regeneración te devolvió ${kwh}${tiempo}.` : ` acelerando en bajada: gastaste ${kwh}${tiempo}. Ahí conviene soltar el acelerador.`);
  } else {
    txt = `${n1(km)} km de ruta${lugar} a <b>${v} km/h</b> (máximo ${ref}): ` +
      (wh >= 0 ? `ahorraste ${kwh}${tiempo}.` : `gastaste ${kwh}${tiempo}.`);
  }
  return `${wh >= 0 ? '✅' : '⚠️'} <span style="color:#888">${hora}</span> ${txt}`;
}

/** " en Ruta 68 (Casablanca)" con enlace al mapa; la comuna sale de Google Maps (guardada 6 h). */
function lugarTip(f) {
  const lat = num(f['Lat']), lon = num(f['Lon']), calle = String(f['Calle'] || '').trim();
  let comuna = '';
  if (lat && lon) {
    const clave = 'comuna_' + lat.toFixed(3) + '_' + lon.toFixed(3), cache = CacheService.getScriptCache();
    comuna = cache.get(clave);
    if (comuna === null) {
      try {
        const r = Maps.newGeocoder().setLanguage('es').reverseGeocode(lat, lon).results || [];
        const c = (r[0] && r[0].address_components || []).find(a => a.types.includes('locality') || a.types.includes('administrative_area_level_3'));
        comuna = c ? c.long_name : '';
      } catch (e) { comuna = ''; }
      cache.put(clave, comuna, 21600);
    }
  }
  const nombre = calle ? calle + (comuna ? ` (${comuna})` : '') : comuna;
  if (!nombre) return '';
  return lat && lon ? ` en <a href="https://maps.google.com/?q=${lat},${lon}" style="color:#1a73e8;text-decoration:none">${nombre}</a>` : ` en ${nombre}`;
}

/** $/kWh medio de las cargas con costo de los últimos 90 días (o null). */
function precioKwh(cargas, hasta) {
  const fs = cargas.filter(f => entre(f['Inicio'], hace(hasta, 90), hasta) && num(f['Costo']) > 0 && num(f['kWh']) > 0);
  const kwh = fs.reduce((s, f) => s + num(f['kWh']), 0);
  return kwh > 0 ? fs.reduce((s, f) => s + num(f['Costo']), 0) / kwh : null;
}

/** Date de la planilla, o del texto de la app "dom 29-11-2026 17:13" / "2026-11-29 17:13". */
function fechaDe(v) {
  if (v instanceof Date) return v;
  const s = String(v), m = /(\d{2})-(\d{2})-(\d{4})(?:\s+(\d{1,2}):(\d{2}))?/.exec(s);
  if (m) return new Date(+m[3], +m[2] - 1, +m[1], +(m[4] || 0), +(m[5] || 0));
  return new Date(s.replace(' ', 'T'));
}

const DIAS = ['domingo', 'lunes', 'martes', 'miércoles', 'jueves', 'viernes', 'sábado'];
function diaTexto(d, tz) {
  const dia = +Utilities.formatDate(d, tz, 'u') % 7;
  return DIAS[dia].charAt(0).toUpperCase() + DIAS[dia].slice(1) + ' ' + Utilities.formatDate(d, tz, 'd') + ' de ' + MESES[+Utilities.formatDate(d, tz, 'M') - 1];
}
function n2(x) { return (Math.round(x * 100) / 100).toLocaleString('es-CL', { minimumFractionDigits: 2, maximumFractionDigits: 2 }); }
function dur(s) { return s >= 90 ? `${Math.round(s / 60)} min` : `${s} s`; }
