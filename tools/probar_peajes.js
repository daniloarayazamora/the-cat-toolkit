// Prueba el lector de montos de peajes (google_apps_script/peajes.gs) con boletas en PDF del computador.
// Uso: node tools/probar_peajes.js <carpeta con PDF>   (usa pdftotext para sacar el texto, como haría la conversión de Drive)
const fs = require('fs'), path = require('path'), { execFileSync } = require('child_process');
const m = { exports: {} };
new Function('module', 'require', fs.readFileSync(path.join(__dirname, '../google_apps_script/peajes.gs'), 'utf8'))(m, require);
const dir = process.argv[2];
let total = 0;
for (const f of fs.readdirSync(dir).filter(f => f.endsWith('.pdf'))) {
  const t = execFileSync('pdftotext', [...(process.env.LAYOUT ? ['-layout'] : []), path.join(dir, f), '-'], { encoding: 'utf8' });
  const r = m.exports.montosBoleta(t);
  if (r) total += r.peajes;
  console.log(f.slice(-14), r ? `peajes ${r.peajes} otros ${r.total - r.peajes} ${r.patentes}` : 'SIN MONTO');
}
console.log('total peajes', total);
