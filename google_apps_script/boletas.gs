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
  ScriptApp.getProjectTriggers().filter(t => /^(actualizarBoletas|ingresosDelMes)$/.test(t.getHandlerFunction())).forEach(t => ScriptApp.deleteTrigger(t));
  ScriptApp.newTrigger('actualizarBoletas').timeBased().everyDays(1).atHour(6).create();
  ScriptApp.newTrigger('ingresosDelMes').timeBased().onMonthDay(1).atHour(7).create();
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
  if (ok) {
    // La dirección pública (/exec) solo se conoce desde la web app: queda en Config para la app
    const conf = SpreadsheetApp.getActiveSpreadsheet().getSheetByName('Config');
    if (conf) conf.getRange(2, 2).setValue(ScriptApp.getService().getUrl());
  }
  const accion = ok && e.parameter.accion;
  if (accion === 'instalarIngresos')
    return ContentService.createTextOutput(JSON.stringify({ disparadores: instalarIngresos() })).setMimeType(ContentService.MimeType.JSON);
  if (accion === 'correoSemana') {      // correo semanal de prueba (a tu propio correo), hasta hoy
    const hoy = new Date(); enviar('semana', hace(hoy, 7), hoy, true);
    return ContentService.createTextOutput(JSON.stringify({ ok: true })).setMimeType(ContentService.MimeType.JSON);
  }
  if (accion === 'peajes')                // llena la pestaña Peajes; devuelve solo cuántas filas y el total
    return ContentService.createTextOutput(JSON.stringify(actualizarPeajes())).setMimeType(ContentService.MimeType.JSON);
  if (accion === 'tabla' && ['Cargas', 'Viajes', 'Tips', 'Peajes'].includes(e.parameter.nombre)) {
    const sh = SpreadsheetApp.getActiveSpreadsheet().getSheetByName(e.parameter.nombre);
    return ContentService.createTextOutput(JSON.stringify({ filas: sh ? sh.getDataRange().getDisplayValues() : [] }))
      .setMimeType(ContentService.MimeType.JSON);
  }
  if (accion === 'sidekick' || accion === 'sidekickParte') {
    // Actualización del Sidekick (G100): solo estos archivos de "The Cat instaladores" (tools/publicar_sidekick.py)
    const it = DriveApp.getRootFolder().getFoldersByName('The Cat instaladores');
    const nombre = accion === 'sidekick' ? 'sidekick-version.json' : 'sidekick-apk.parte' + parseInt(e.parameter.n, 10);
    const v = it.hasNext() ? it.next().getFilesByName(nombre) : null;
    if (!v || !v.hasNext()) return ContentService.createTextOutput(JSON.stringify({ error: 'no está ' + nombre })).setMimeType(ContentService.MimeType.JSON);
    const f = v.next();
    const out = accion === 'sidekick' ? f.getBlob().getDataAsString() : JSON.stringify({ base64: Utilities.base64Encode(f.getBlob().getBytes()) });
    return ContentService.createTextOutput(out).setMimeType(ContentService.MimeType.JSON);
  }
  if (accion === 'consola' && /^[A-Za-z0-9_-]{4,40}$/.test(e.parameter.id || '')) {
    // Respuesta de la consola remota del Sidekick (tools/consola_g100.py): la sube el Sidekick o el Moto
    const v = DriveApp.getFilesByName('consola_' + e.parameter.id + '.txt');
    const out = v.hasNext() ? { texto: v.next().getBlob().getDataAsString() } : { pendiente: true };
    return ContentService.createTextOutput(JSON.stringify(out)).setMimeType(ContentService.MimeType.JSON);
  }
  if (accion === 'sidekickArchivo') {
    // Lo que subió el Sidekick (videos del tablero, fotos, informes): solo de sus carpetas, para revisarlo desde el PC
    const f = DriveApp.getFileById(e.parameter.id), p = f.getParents();
    const carpetas = ['Auto vigilancia', 'Sidekick consola', 'Sidekick informes'];
    if (!p.hasNext() || !carpetas.includes(p.next().getName())) return ContentService.createTextOutput('{"error":"no es del Sidekick"}');
    return ContentService.createTextOutput(JSON.stringify({ nombre: f.getName(), base64: Utilities.base64Encode(f.getBlob().getBytes()) }))
      .setMimeType(ContentService.MimeType.JSON);
  }
  if (accion === 'cartolas') {
    // Lista de cartolas guardadas (el computador baja las que le faltan y las abre con su clave)
    const out = [], it = carpeta('Cartolas', 'Banco').getFiles();
    while (it.hasNext()) { const f = it.next(); out.push({ id: f.getId(), nombre: f.getName() }); }
    return ContentService.createTextOutput(JSON.stringify({ cartolas: out })).setMimeType(ContentService.MimeType.JSON);
  }
  if (accion === 'cartola') {
    const f = DriveApp.getFileById(e.parameter.id);
    if (!/^Cartola /.test(f.getName())) return ContentService.createTextOutput('{"error":"no es una cartola"}');
    return ContentService.createTextOutput(JSON.stringify({ nombre: f.getName(), pdf: Utilities.base64Encode(f.getBlob().getBytes()) }))
      .setMimeType(ContentService.MimeType.JSON);
  }
  const r = ok ? actualizarBoletas() : { error: 'clave incorrecta' };
  return ContentService.createTextOutput(JSON.stringify(r)).setMimeType(ContentService.MimeType.JSON);
}

/**
 * Ingresos del auto (Uber, DiDi…) que se sacan de las cartolas del banco en el computador (los PDF vienen con clave):
 * POST {clave, ingresos: [[fecha "AAAA-MM-DD", app, monto, descripción, documento], …]} → reemplaza la pestaña Ingresos.
 */
function doPost(e) {
  let r;
  try {
    const d = JSON.parse(e.postData.contents);
    if (d.clave !== PropertiesService.getScriptProperties().getProperty('CLAVE')) r = { error: 'clave incorrecta' };
    else if (d.claveCartolas) {                     // la manda el computador una vez; queda cifrada en Drive
      guardarClaveCartolas(d.claveCartolas);
      r = Object.assign({ claveGuardada: true }, actualizarIngresos());
    } else if (d.config) {                          // valores de la pestaña Config (p. ej. carga_casa_desde)
      const conf = hoja(SpreadsheetApp.getActiveSpreadsheet(), 'Config', ['Clave', 'Valor']);
      const claves = conf.getLastRow() > 1 ? conf.getRange(2, 1, conf.getLastRow() - 1, 1).getValues().map(x => x[0]) : [];
      for (const [k, v] of Object.entries(d.config)) {
        const i = claves.indexOf(k);
        if (i >= 0) conf.getRange(i + 2, 2).setNumberFormat('@').setValue(v); else { conf.appendRow([k, v]); conf.getRange(conf.getLastRow(), 2).setNumberFormat('@').setValue(v); }
      }
      r = { config: d.config };
    } else if (d.peajesRecorridos) {              // peajes estimados por recorrido (tools/peajes_recorridos.py)
      r = cargarPeajesRecorridos(d.peajesRecorridos);
    } else if (d.carpetaNueva) {                  // {nombre, padreId}: subcarpeta (la existente si ya hay una con ese nombre)
      const c = d.carpetaNueva, padre = DriveApp.getFolderById(c.padreId), v = padre.getFoldersByName(c.nombre);
      const f = v.hasNext() ? v.next() : padre.createFolder(c.nombre);
      r = { id: f.getId(), url: f.getUrl() };
    } else if (d.mover) {                         // {id, carpetaId, nombre?}: ordenar lo que subieron el Sidekick y el Moto
      const m = d.mover, f = DriveApp.getFileById(m.id);
      f.moveTo(DriveApp.getFolderById(m.carpetaId));
      if (m.nombre) f.setName(m.nombre);
      r = { id: f.getId(), nombre: f.getName() };
    } else if (d.papelera) {                      // {id}: a la papelera (viajes falsos del Sidekick, pedido del usuario 7-dic)
      const f = DriveApp.getFileById(d.papelera.id); f.setTrashed(true);
      r = { id: f.getId(), nombre: f.getName(), papelera: true };
    } else if (d.raiz) {                          // carpeta de la planilla (Boletas, Banco…) y "The Cat análisis": para el espejo del PC
      const an = DriveApp.getRootFolder().getFoldersByName('The Cat análisis');
      r = { planilla: DriveApp.getFileById(SpreadsheetApp.getActiveSpreadsheet().getId()).getParents().next().getId(),
            analisis: an.hasNext() ? an.next().getId() : null };
    } else if (d.bajar) {                         // {id}: contenido en base64 (hasta ~35 MB); los de Google se exportan
      const f = DriveApp.getFileById(d.bajar.id), t = f.getMimeType();
      if (!dentroDeTheCat(f)) throw new Error('solo archivos de las carpetas de The Cat');
      const exp = { 'application/vnd.google-apps.spreadsheet': MimeType.MICROSOFT_EXCEL, 'application/vnd.google-apps.document': MimeType.PDF }[t];
      // Las planillas de Google no se convierten con getAs: se exportan por la API de Drive
      const b = t === 'application/vnd.google-apps.spreadsheet'
        ? UrlFetchApp.fetch(`https://www.googleapis.com/drive/v3/files/${f.getId()}/export?mimeType=${encodeURIComponent(exp)}`,
            { headers: { Authorization: 'Bearer ' + ScriptApp.getOAuthToken() } }).getBlob()
        : exp ? f.getAs(exp) : f.getBlob();
      r = { nombre: f.getName(), base64: Utilities.base64Encode(b.getBytes()), exportado: exp || null };
    } else if (d.movimientosAuto) {              // movimientos de las cartolas relacionados con el auto (tools/cartolas_bancos.py)
      r = cargarMovimientosAuto(d.movimientosAuto);
    } else if (d.listar) {                        // {carpetaId}: archivos y carpetas de una carpeta
      const c = DriveApp.getFolderById(d.listar.carpetaId), out = [];
      const fs = c.getFiles(); while (fs.hasNext()) { const f = fs.next(); out.push({ id: f.getId(), nombre: f.getName(), bytes: f.getSize(), tipo: f.getMimeType(), mod: f.getLastUpdated().getTime() }); }
      const ds = c.getFolders(); while (ds.hasNext()) { const f = ds.next(); out.push({ id: f.getId(), nombre: f.getName(), carpeta: true }); }
      r = { archivos: out };
    } else if (d.archivo) {                       // {nombre, carpeta, tipo, base64}: deja un archivo en Mi unidad/carpeta
      // Si ya existe uno con ese nombre se le cambia el contenido (mismo archivo: el enlace compartido sigue sirviendo)
      const a = d.archivo;
      // Con id: se actualiza ese archivo donde esté (y con su nombre nuevo), sin tocar carpetas
      if (a.id) {
        Drive.Files.update(a.nombre ? { name: a.nombre } : {}, a.id, Utilities.newBlob(Utilities.base64Decode(a.base64), a.tipo, a.nombre));
        const g = DriveApp.getFileById(a.id);
        if (g.isTrashed()) g.setTrashed(false);
        r = { id: g.getId(), url: g.getUrl(), nombre: g.getName(), bytes: g.getSize() };
        return ContentService.createTextOutput(JSON.stringify(r)).setMimeType(ContentService.MimeType.JSON);
      }
      // carpetaId (7-dic): directo en esa carpeta (subcarpetas de "The Cat análisis"); si no, Mi unidad/carpeta
      const it = a.carpetaId ? null : DriveApp.getRootFolder().getFoldersByName(a.carpeta);
      const carpeta = a.carpetaId ? DriveApp.getFolderById(a.carpetaId) : (it.hasNext() ? it.next() : DriveApp.getRootFolder().createFolder(a.carpeta));
      const blob = Utilities.newBlob(Utilities.base64Decode(a.base64), a.tipo, a.nombre);
      let f = a.id ? DriveApp.getFileById(a.id) : (() => { const v = carpeta.getFilesByName(a.nombre); return v.hasNext() ? v.next() : null; })();
      if (f) {
        if (f.isTrashed()) f.setTrashed(false);
        Drive.Files.update({}, f.getId(), blob);
        if (a.id) { const otros = carpeta.getFilesByName(a.nombre); while (otros.hasNext()) { const o = otros.next(); if (o.getId() !== f.getId()) o.setTrashed(true); } }
        f = DriveApp.getFileById(f.getId());
      } else f = carpeta.createFile(blob);
      // publico (3-dic, autorizado por el usuario): cualquiera con el enlace puede bajarlo. Solo para archivos cifrados
      // (la APK de Mini Cat cifrada con su clave), para que Mini Cat se actualice sin iniciar sesión
      if (a.publico) f.setSharing(DriveApp.Access.ANYONE_WITH_LINK, DriveApp.Permission.VIEW);
      r = { id: f.getId(), url: f.getUrl(), carpeta: carpeta.getUrl(), bytes: f.getSize() };
    } else if (d.precios || d.historia) {        // historia de bencina equivalente (tools/bencina_historia.py)
      r = cargarHistoriaBencina(d);
    } else {
      const sh = hoja(SpreadsheetApp.getActiveSpreadsheet(), 'Ingresos', ['Fecha', 'App', 'Monto', 'Descripción', 'Documento']);
      if (sh.getLastRow() > 1) sh.getRange(2, 1, sh.getLastRow() - 1, 5).clearContent();
      const filas = (d.ingresos || []).slice().sort((x, y) => String(x[0]).localeCompare(String(y[0])));
      if (filas.length) {
        sh.getRange(2, 1, filas.length, 5).setValues(filas);
        sh.getRange(2, 1, filas.length, 1).setNumberFormat('@');            // fecha como texto AAAA-MM-DD
        sh.getRange(2, 3, filas.length, 1).setNumberFormat('"$"#,##0');
      }
      r = { ingresos: filas.length };
    }
  } catch (err) { r = { error: String(err) }; }
  return ContentService.createTextOutput(JSON.stringify(r)).setMimeType(ContentService.MimeType.JSON);
}

/** Día 1 de cada mes: relee todas las cartolas de Drive (revisión completa de la pestaña Ingresos). */
function ingresosDelMes() {
  const lock = LockService.getScriptLock();
  if (!lock.tryLock(60000)) return;
  try { console.log(JSON.stringify(actualizarIngresos())); } finally { lock.releaseLock(); }
}

/** Instala solo la revisión mensual de ingresos (sin tocar los demás disparadores). */
function instalarIngresos() {
  hoja(SpreadsheetApp.getActiveSpreadsheet(), 'Odómetro', ['Fecha', 'Km']);
  ScriptApp.getProjectTriggers().filter(t => t.getHandlerFunction() === 'ingresosDelMes').forEach(t => ScriptApp.deleteTrigger(t));
  ScriptApp.newTrigger('ingresosDelMes').timeBased().onMonthDay(1).atHour(7).create();
  return ScriptApp.getProjectTriggers().map(t => t.getHandlerFunction());
}

/** Busca boletas nuevas (Gmail y carpeta de Chilquinta) y las agrega a la pestaña Boletas. */
function actualizarBoletas() {
  const lock = LockService.getScriptLock();
  if (!lock.tryLock(5000)) return { ocupado: 'ya se están procesando boletas; vuelve a intentar en un minuto' };
  try {
    const r = actualizarBoletasSinLock();
    // Con las boletas al día, los ingresos de las cartolas (Uber, DiDi) → pestaña Ingresos
    const props = PropertiesService.getScriptProperties();
    try { r.bencina = actualizarBencina(); } catch (e) { r.bencina = { error: String(e) }; }
    try { r.peajes = actualizarPeajes(); } catch (e) { r.peajes = { error: String(e) }; }
    try { r.estacionamientos = actualizarEstacionamientos(); } catch (e) { r.estacionamientos = { error: String(e) }; }
    if (!r.pendientes && props.getProperty('CARTOLA_NUEVA')) {
      try { r.ingresos = actualizarIngresos(); props.deleteProperty('CARTOLA_NUEVA'); } catch (e) { r.ingresos = { error: String(e) }; }
    }
    return r;
  } finally { lock.releaseLock(); }
}

function actualizarBoletasSinLock() {
  const t0 = Date.now();
  const libro = SpreadsheetApp.getActiveSpreadsheet();
  const sh = hoja(libro, 'Boletas', COLUMNAS);
  const vistos = new Set(sh.getLastRow() > 1 ? sh.getRange(2, 9, sh.getLastRow() - 1, 1).getValues().map(r => String(r[0])) : []);
  const props = PropertiesService.getScriptProperties();
  const hechos = new Set(JSON.parse(props.getProperty('MENSAJES') || '[]'));
  const nuevas = [], errores = [];
  let pendientes = 0;
  // Versión 2: se descartan los mensajes "hechos" de la versión anterior (que no podía leer Gmail)
  if (!props.getProperty('VERSION')) { props.deleteProperty('MENSAJES'); props.setProperty('VERSION', '2'); hechos.clear(); }
  if (props.getProperty('VERSION') === '2') {
    // Versión 3: las Copec guardadas sin PDF se vuelven a leer (ahora queda el comprobante del correo)
    const filas = sh.getLastRow() > 1 ? sh.getRange(2, 1, sh.getLastRow() - 1, COLUMNAS.length).getValues() : [];
    for (let k = filas.length - 1; k >= 0; k--) if (filas[k][0] === 'Copec' && !filas[k][7]) { sh.deleteRow(k + 2); vistos.delete(String(filas[k][8])); }
    gmailBuscar(`from:info@appcopec.com after:${DESDE_GMAIL}`).forEach(id => hechos.delete(id));
    props.setProperty('VERSION', '3');
  }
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
    } catch (err) { errores.push(`Drive ${a.getName()}: ${err}`); }
  }
  const fuentes = [
    // Búsquedas simples (las con exclusiones gastan más cuota de Gmail); lo demás se filtra aquí
    { q: `from:info@appcopec.com after:${DESDE_GMAIL}`, leer: m => /burger/i.test(m.asunto) ? [] : copecDeHtml(m.html), prov: 'Copec' },
    { q: `from:noreply@bills.enelx.com after:${DESDE_GMAIL}`, leer: m => enelX(textoPdf(m.pdf())), prov: 'Enel X' },
    { q: `from:cl_facturacion_distribucion@mail.gosocket.net after:${DESDE_GMAIL}`, leer: m => /enex/i.test(m.asunto) ? enex(textoPdf(m.pdf()), m.asunto) : [], prov: 'Enex' },
    // Cartolas de CuentaRUT del dueño (no las de familiares que llegan reenviadas): se guardan con su clave, sin abrir
    { q: `from:(bancoestado@correo.bancoestado.cl OR bancoestado@bancoestado.cl) subject:cartola`, leer: m => cartola(m), prov: 'Cartola' },
    // Cartolas y estados de cuenta de las demás entidades: se guardan tal como llegan (con clave) en Banco/Cartolas/<entidad>
    ...BANCOS.map(b => ({ q: `from:${b[1]}${b[2] ? ' subject:' + b[2] : ''} has:attachment after:${DESDE_GMAIL}`, leer: m => cartolaBanco(m, b[0]), prov: 'Cartola' })),
    { q: `from:boletaelectronica@chilquinta.cl after:${DESDE_GMAIL}`, leer: m => chilquinta(textoPdf(m.pdf())).filter(b => casa.has(b.direccion)), prov: 'Chilquinta' },
  ];
  for (const f of fuentes) {
    for (const id of gmailBuscar(f.q)) {
      if (hechos.has(id)) continue;
      if (!tiempo()) { pendientes++; continue; }
      try {
        const m = gmailMensaje(id);
        if (f.prov === 'Cartola') { f.leer(m); hechos.add(id); continue; }
        for (const b of f.leer(m) || []) {
          if (vistos.has(b.id)) continue;
          b.proveedor = f.prov;
          b.link = guardarPdf(f.prov === 'Chilquinta' ? 'Chilquinta casa' : f.prov, b, b.pdfUrl ? null : m.pdf(), m.html);
          nuevas.push(b); vistos.add(b.id);
        }
        hechos.add(id);
      } catch (err) { errores.push(`${f.prov} ${id}: ${err}`); }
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
  errores.forEach(e => console.warn(e));
  return { nuevas: nuevas.length, pendientes: pendientes, total: sh.getLastRow() - 1, errores: errores.slice(0, 8), avisos: AVISOS.slice(0, 5) };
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

/** Guarda el PDF de la cartola tal como llegó (con su clave) en Banco/Cartolas, si es del dueño de la cuenta. */
function cartola(m) {
  const sin = a => String(a).toLowerCase().replace(/.*</, '').replace(/>.*/, '').replace(/\.(?=[^@]*@gmail\.com)/g, '');
  if (sin(m.para) !== sin(Session.getEffectiveUser().getEmail())) return;     // reenviada de otra persona
  const pdf = m.pdf();
  if (!pdf) return;
  const dir = carpeta('Cartolas', 'Banco');
  const nombre = `Cartola CuentaRUT ${m.fecha}.pdf`;
  if (!dir.getFilesByName(nombre).hasNext()) {
    dir.createFile(pdf.copyBlob().setName(nombre));
    PropertiesService.getScriptProperties().setProperty('CARTOLA_NUEVA', '1');   // leer ingresos al terminar
  }
}

/** ¿Está el archivo dentro de la carpeta de la planilla o de "The Cat análisis"? (lo único que el PC puede bajar) */
function dentroDeTheCat(f) {
  const planilla = DriveApp.getFileById(SpreadsheetApp.getActiveSpreadsheet().getId()).getParents().next().getId();
  let ps = f.getParents();
  for (let i = 0; i < 8 && ps.hasNext(); i++) {
    const p = ps.next();
    if (p.getId() === planilla || p.getName() === 'The Cat análisis') return true;
    ps = p.getParents();
  }
  return false;
}

/** Entidades con cartola por correo (además de la CuentaRUT): [carpeta, remitente, asunto opcional]. */
const BANCOS = [
  ['Banco Falabella', 'cartoladigital@bancofalabella.cl'],
  ['Banco Internacional', 'bancointernacional@internacional.cl'],
  ['MACHBANK', 'contacto@mail.machbank.cl', 'cartola'],
  ['Copec Pay', 'cartola@copecpay.cl'],
  ['Tapp', 'operaciones@infotapp.cl'],
  ['Tarjeta Lider Bci', 'estadodecuenta@correo.tarjetaliderbci.cl'],
  ['Cencosud Scotiabank', 'notificaciones@cencosudscotiabank.cl', '"estado de cuenta"'],
];

/** Guarda los PDF de una cartola (con su clave, sin abrir) en Banco/Cartolas/<entidad>, si es del dueño de la cuenta. */
function cartolaBanco(m, entidad) {
  const sin = a => String(a).toLowerCase().replace(/.*</, '').replace(/>.*/, '').replace(/\.(?=[^@]*@gmail\.com)/g, '');
  if (sin(m.para) !== sin(Session.getEffectiveUser().getEmail())) return;     // de familiares: no
  const dir = carpeta(entidad, 'Banco/Cartolas');
  for (const a of m.pdfs()) {
    if (/inserto|seguro|publicidad/i.test(a.nombre)) continue;
    const nombre = `${entidad} ${m.fecha} ${a.nombre.replace(/\.pdf$/i, '')}.pdf`;
    if (!dir.getFilesByName(nombre).hasNext()) dir.createFile(a.blob.setName(nombre));
  }
}

/** Si Gmail dice que se excedió la cuota por minuto, espera y reintenta (hasta 3 veces). */
function conReintentos(f) {
  for (let i = 0; ; i++) {
    try { return f(); }
    catch (e) {
      if (i >= 3 || !/quota|rate/i.test(String(e))) throw e;
      Utilities.sleep(20000 * (i + 1));
    }
  }
}

/** Ids de los mensajes que cumplen la búsqueda (servicio avanzado Gmail, solo lectura). */
function gmailBuscar(q) {
  const ids = [];
  let token;
  do {
    const r = conReintentos(() => Gmail.Users.Messages.list('me', { q: q, maxResults: 100, pageToken: token }));
    (r.messages || []).forEach(m => ids.push(m.id));
    token = r.nextPageToken;
  } while (token && ids.length < 500);
  return ids.reverse();   // los más antiguos primero
}

/** Datos de Gmail a bytes: a veces vienen ya como bytes y a veces en base64 web sin el relleno final "=". */
function bytes(d) {
  if (Array.isArray(d)) return d;
  const s = String(d).replace(/-/g, '+').replace(/_/g, '/');
  return Utilities.base64Decode(s + '='.repeat((4 - s.length % 4) % 4));
}

/** Asunto, HTML y (a pedido) el PDF adjunto de un mensaje. */
function gmailMensaje(id) {
  const msg = conReintentos(() => Gmail.Users.Messages.get('me', id, { format: 'full' }));
  const partes = [];
  (function recorrer(p) { if (!p) return; partes.push(p); (p.parts || []).forEach(recorrer); })(msg.payload);
  const dec = d => Utilities.newBlob(bytes(d)).getDataAsString('UTF-8');
  const html = partes.filter(p => p.mimeType === 'text/html' && p.body && p.body.data).map(p => dec(p.body.data)).join('\n');
  const cab = n => ((msg.payload.headers || []).find(h => h.name.toLowerCase() === n) || {}).value || '';
  const asunto = cab('subject');
  const fecha = Utilities.formatDate(new Date(Number(msg.internalDate)), 'America/Santiago', 'yyyy-MM-dd HHmm');
  const adj = partes.find(p => p.filename && /\.pdf$/i.test(p.filename) && p.body && p.body.attachmentId);
  let pdfBlob;
  return {
    asunto: asunto, html: html, para: cab('to'), fecha: fecha,
    /** Todos los PDF adjuntos: [{nombre, blob}] (las cartolas de algunos bancos traen dos). */
    pdfs: () => partes.filter(p => p.filename && /\.pdf$/i.test(p.filename) && p.body && p.body.attachmentId).map(p => ({
      nombre: p.filename, blob: Utilities.newBlob(bytes(Gmail.Users.Messages.Attachments.get('me', id, p.body.attachmentId).data), 'application/pdf', p.filename) })),
    pdf: () => {
      if (!adj) return null;
      if (!pdfBlob) {
        const a = Gmail.Users.Messages.Attachments.get('me', id, adj.body.attachmentId);
        pdfBlob = Utilities.newBlob(bytes(a.data), 'application/pdf', adj.filename);
      }
      return pdfBlob;
    },
  };
}

/** Texto de un PDF: se convierte a Documento de Google, se lee y se borra (servicio avanzado Drive). */
function textoPdf(blob) {
  if (!blob) return '';
  const f = Drive.Files.create({ name: 'tmp-boleta', mimeType: MimeType.GOOGLE_DOCS }, blob);
  try { return DocumentApp.openById(f.id).getBody().getText(); }
  finally { DriveApp.getFileById(f.id).setTrashed(true); }
}

/** Guarda el PDF en Boletas/<proveedor> (si no está) y devuelve su link. */
const AVISOS = [];
function guardarPdf(prov, b, adjunto, html) {
  const dir = carpeta(prov);
  const nombre = `${prov} ${String(b.inicio).replace(':', '')} ${b.id.split(':')[1]}.pdf`;
  const ya = dir.getFilesByName(nombre);
  if (ya.hasNext()) return ya.next().getUrl();
  let blob = adjunto ? adjunto.copyBlob() : null;
  if (!blob && b.pdfUrl) {
    const r = UrlFetchApp.fetch(b.pdfUrl, { muteHttpExceptions: true, followRedirects: true });
    if (r.getResponseCode() === 200 && /pdf/i.test(r.getHeaders()['Content-Type'] || r.getBlob().getContentType() || '')) blob = r.getBlob();
    else AVISOS.push(`PDF ${b.id}: HTTP ${r.getResponseCode()} ${r.getHeaders()['Content-Type'] || ''}`);
  }
  // Copec no deja bajar la boleta desde los servidores de Google (403): queda el comprobante del correo en PDF
  if (!blob && html) blob = Utilities.newBlob(html, 'text/html', 'comprobante.html').getAs(MimeType.PDF);
  if (!blob) return '';
  return dir.createFile(blob.setName(nombre)).getUrl();
}

/** Carpeta <raiz>/<nombre> junto a la planilla (la crea si falta); nombre vacío = la raíz (por omisión Boletas). */
function carpeta(nombre, raiz) {
  const padre = DriveApp.getFileById(SpreadsheetApp.getActiveSpreadsheet().getId()).getParents().next();
  const sub = (p, n) => { const it = p.getFoldersByName(n); return it.hasNext() ? it.next() : p.createFolder(n); };
  const boletas = String(raiz || 'Boletas').split('/').reduce(sub, padre);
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
