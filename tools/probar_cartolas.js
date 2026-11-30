// Prueba el lector de cartolas del script (google_apps_script/cartolas.gs) con las cartolas con clave del computador.
// Uso: node tools/probar_cartolas.js   (clave en ~/.config/thecat/cartola.pass, cartolas en ~/Documentos/Banco/cifradas)
const fs = require('fs'), os = require('os'), path = require('path');
const m = { exports: {} };
new Function('module', 'require', fs.readFileSync(path.join(__dirname, '../google_apps_script/cartolas.gs'), 'utf8'))(m, require);
const { pagosDeCartola, aesCbc, md5, pkcs7, texto8 } = m.exports;
const clave = fs.readFileSync(path.join(os.homedir(), '.config/thecat/cartola.pass'), 'utf8').trim();
const dir = path.join(os.homedir(), 'Documentos/Banco/cifradas');
const pagos = {};
let malas = 0;
for (const f of fs.readdirSync(dir).filter(f => f.endsWith('.pdf'))) {
  try { for (const p of pagosDeCartola(new Uint8Array(fs.readFileSync(path.join(dir, f))), clave)) pagos[p.join('|')] = p; }
  catch (e) { malas++; console.log('ERROR', f, String(e.stack || e).slice(0, 300)); }
}
const filas = Object.values(pagos).sort((a, b) => a[0].localeCompare(b[0]));
// Lo mismo que encontró pdftotext (CSV: fecha dd/mm/aaaa, app, monto, …)
const csv = fs.readFileSync(path.join(os.homedir(), 'Documentos/Banco/ingresos_uber_didi.csv'), 'utf8').trim().split('\n').slice(1);
const esperado = csv.map(l => l.split(',')).map(c => { const [d, mm, y] = c[0].split('/'); return `${y}-${mm}-${d}|${c[1]}|${c[2]}`; }).sort();
const obtenido = filas.map(p => `${p[0].slice(0, 10)}|${p[1]}|${p[2]}`).sort();
console.log(`cartolas con error: ${malas} · pagos: ${filas.length} · total $${filas.reduce((s, p) => s + p[2], 0)}`);
console.log('faltan:', esperado.filter(x => !obtenido.includes(x)), 'sobran:', obtenido.filter(x => !esperado.includes(x)));
// Cifrado de la clave (ida y vuelta) con el AES propio
const k = md5(texto8('llave')), iv = md5(texto8('iv'));
const c = aesCbc(k, iv, pkcs7(texto8('prueba ñ')), true), p = aesCbc(k, iv, c, false);
console.log('aes ida y vuelta:', Buffer.from(p.slice(0, p.length - p[p.length - 1])).toString() === 'prueba ñ');
const ref = require('crypto').createCipheriv('aes-128-cbc', Buffer.from(k), Buffer.from(iv)).update(Buffer.from(pkcs7(texto8('prueba ñ'))));
console.log('aes igual a openssl:', Buffer.from(c).equals(ref.subarray(0, c.length)));
