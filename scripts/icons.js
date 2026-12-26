// Gera installer/lume.ico e as imagens do pacote da Store a partir da marca. Uso: node scripts/icons.js (precisa do Playwright).
const { chromium } = require('playwright'), fs = require('fs'), path = require('path');
(async () => {
  const root = path.join(__dirname, '..'), b = await chromium.launch(), pg = await b.newPage(), pngs = [];
  for (const n of [16, 24, 32, 48, 64, 128, 256]) {
    const svg = fs.readFileSync(path.join(root, 'brand', n < 32 ? 'icone-16.svg' : 'icone-app.svg'), 'utf8');
    await pg.setViewportSize({ width: n, height: n });
    await pg.setContent(`<style>*{margin:0}svg{display:block;width:${n}px;height:${n}px}</style>${svg}`);
    pngs.push([n, await pg.screenshot({ omitBackground: true })]);
  }
  const tiles = { StoreLogo: 50, Square44x44Logo: 44, Square150x150Logo: 150 };
  const list = Object.entries(tiles).flatMap(([k, n]) => [[`${k}.scale-100`, n], [`${k}.scale-200`, n * 2]])
    .concat([16, 24, 32, 48, 256].flatMap(n => [`Square44x44Logo.targetsize-${n}`, `Square44x44Logo.targetsize-${n}_altform-unplated`].map(k => [k, n])));
  for (const [name, n] of list) {
    const svg = fs.readFileSync(path.join(root, 'brand', n < 32 ? 'icone-16.svg' : 'icone-app.svg'), 'utf8');
    await pg.setViewportSize({ width: n, height: n });
    await pg.setContent(`<style>*{margin:0}svg{display:block;width:${n}px;height:${n}px}</style>${svg}`);
    await pg.screenshot({ omitBackground: true, path: path.join(root, 'installer', 'msix', 'img', name + '.png') });
  }
  await b.close();
  const head = Buffer.alloc(6 + 16 * pngs.length); head.writeUInt16LE(1, 2); head.writeUInt16LE(pngs.length, 4);
  let at = head.length;
  pngs.forEach(([n, d], i) => { const o = 6 + 16 * i; head[o] = head[o + 1] = n & 255; head.writeUInt16LE(1, o + 4); head.writeUInt16LE(32, o + 6); head.writeUInt32LE(d.length, o + 8); head.writeUInt32LE(at, o + 12); at += d.length; });
  fs.writeFileSync(path.join(root, 'installer', 'lume.ico'), Buffer.concat([head, ...pngs.map(p => p[1])]));
})();
