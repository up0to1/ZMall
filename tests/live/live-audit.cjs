// Read-only live visual audit for the three ZMall entries.
// Usage: node tests/live/live-audit.cjs [tag]
const fs = require('node:fs');
const path = require('node:path');
const { chromium } = require('playwright');

const OUT = path.resolve(__dirname, '../../artifacts/ui-review');
const TAG = process.argv[2] || 'live';
const entries = [
  ['portal-home', 'http://127.0.0.1:18080/index.html'],
  ['portal-search', 'http://127.0.0.1:18080/search.html?key=衬衫'],
  ['portal-item', 'http://127.0.0.1:18080/item-detail.html?id=1'],
  ['portal-login', 'http://127.0.0.1:18080/login.html'],
  ['portal-register', 'http://127.0.0.1:18080/register.html'],
  ['portal-merchant-apply', 'http://127.0.0.1:18080/merchant-application.html'],
  ['platform-login', 'http://127.0.0.1:18081/login.html'],
  ['merchant-login', 'http://127.0.0.1:18082/login.html'],
];

function gray(rgb) {
  const m = /rgba?\(([^)]+)\)/.exec(rgb || '');
  if (!m) return true;
  const p = m[1].split(',').map(Number);
  if (p.length < 3) return true;
  if (p[3] === 0) return true;
  return Math.abs(p[0] - p[1]) <= 2 && Math.abs(p[1] - p[2]) <= 2;
}

(async () => {
  fs.mkdirSync(OUT, { recursive: true });
  const browser = await chromium.launch({ channel: process.env.PLAYWRIGHT_CHANNEL || 'msedge', headless: true });
  const report = { tag: TAG, checkedAt: new Date().toISOString(), pages: [] };
  try {
    for (const [name, url] of entries) {
      for (const viewport of [{ width: 1440, height: 900, label: '1440' }, { width: 390, height: 844, label: '390' }]) {
        const context = await browser.newContext({ viewport: { width: viewport.width, height: viewport.height } });
        const page = await context.newPage();
        const errors = [];
        const consoleErrors = [];
        const failures = [];
        page.on('pageerror', e => errors.push(e.message));
        page.on('console', m => { if (m.type() === 'error') consoleErrors.push(m.text()); });
        page.on('response', r => { if (r.status() >= 400 && new URL(r.url()).pathname.startsWith('/api/')) failures.push(`${r.status()} ${r.request().method()} ${new URL(r.url()).pathname}`); });
        await page.goto(url, { waitUntil: 'domcontentloaded' });
        await page.waitForLoadState('networkidle').catch(() => {});
        await page.waitForTimeout(600);
        const audit = await page.evaluate(() => {
          const out = { nonGray: [], lowContrast: [], overflow: null, textSamples: [] };
          out.overflow = { scrollWidth: document.documentElement.scrollWidth, innerWidth: window.innerWidth };
          const parse = value => {
            const m = /rgba?\(([^)]+)\)/.exec(value || '');
            if (!m) return null;
            const p = m[1].split(',').map(Number);
            return p.length >= 3 ? p : null;
          };
          const lum = ([r, g, b]) => {
            const f = v => { v /= 255; return v <= 0.03928 ? v / 12.92 : Math.pow((v + 0.055) / 1.055, 2.4); };
            return 0.2126 * f(r) + 0.7152 * f(g) + 0.0722 * f(b);
          };
          const ratio = (a, b) => { const l1 = lum(a), l2 = lum(b); return (Math.max(l1, l2) + 0.05) / (Math.min(l1, l2) + 0.05); };
          const bgOf = el => {
            let e = el;
            while (e && e !== document.documentElement) {
              const cs = getComputedStyle(e);
              if (cs.backgroundImage !== 'none') return null;
              const p = parse(cs.backgroundColor);
              if (p && (p.length < 4 || p[3] > 0.99)) return p;
              e = e.parentElement;
            }
            return [255, 255, 255];
          };
          const skip = new Set(['IMG', 'VIDEO', 'CANVAS', 'PICTURE', 'svg', 'path', 'rect', 'circle', 'line', 'polyline', 'polygon']);
          const els = document.querySelectorAll('body *');
          for (const el of els) {
            const tag = el.tagName.toLowerCase();
            if (skip.has(tag) || skip.has(el.tagName)) continue;
            const cs = getComputedStyle(el);
            if (cs.display === 'none' || cs.visibility === 'hidden' || Number(cs.opacity) === 0) continue;
            const rect = el.getBoundingClientRect();
            if (!rect.width || !rect.height) continue;
            if (el.closest('img,video,canvas,picture')) continue;
            const props = ['color', 'backgroundColor', 'borderTopColor', 'borderRightColor', 'borderBottomColor', 'borderLeftColor', 'outlineColor'];
            for (const prop of props) {
              const v = cs[prop];
              if (!v || v === 'transparent' || v === 'rgba(0, 0, 0, 0)') continue;
              if (!/rgba?\(/.test(v)) continue;
              const m = /rgba?\(([^)]+)\)/.exec(v);
              const p = m[1].split(',').map(Number);
              if (p.length >= 4 && p[3] === 0) continue;
              if (Math.abs(p[0] - p[1]) > 2 || Math.abs(p[1] - p[2]) > 2) {
                out.nonGray.push({ tag, cls: (el.className && el.className.baseVal !== undefined ? el.className.baseVal : el.className || '').toString().slice(0, 80), prop, value: v, text: (el.textContent || '').trim().slice(0, 30) });
                if (out.nonGray.length > 30) break;
              }
            }
            if (out.nonGray.length > 30) break;
            if (el.children.length === 0 && el.textContent.trim()) {
              const color = cs.color;
              const bg = cs.backgroundColor;
              const fg = parse(color);
              const bgc = bgOf(el);
              if (fg && bgc && (fg.length < 4 || fg[3] > 0.99)) {
                const size = parseFloat(cs.fontSize);
                const bold = Number(cs.fontWeight) >= 700;
                const large = size >= 24 || (size >= 18.66 && bold);
                const r = ratio(fg, bgc);
                if (r < (large ? 3 : 4.5) && out.lowContrast.length < 30) {
                  out.lowContrast.push({ text: el.textContent.trim().slice(0, 28), color, bg: `rgb(${bgc.slice(0, 3).join(', ')})`, ratio: Math.round(r * 100) / 100, size, bold, tag: tag + '.' + ((el.className || '').toString().slice(0, 40)) });
                }
              }
              out.textSamples.push({ text: el.textContent.trim().slice(0, 24), color, bg });
            }
          }
          return out;
        });
        const file = `${TAG}-${name}-${viewport.label}.png`;
        await page.screenshot({ path: path.join(OUT, file), fullPage: true });
        report.pages.push({ name, url, viewport: viewport.label, file, errors, consoleErrors, failures, ...audit });
        await context.close();
      }
    }
  } finally {
    await browser.close();
  }
  fs.writeFileSync(path.join(OUT, `${TAG}-report.json`), JSON.stringify(report, null, 2));
  const bad = report.pages.filter(p => p.nonGray.length || p.lowContrast.length || p.errors.length || p.overflow.scrollWidth > p.overflow.innerWidth + 1);
  console.log(`audited ${report.pages.length} page views; issues on ${bad.length}`);
  for (const p of bad) {
    console.log(`- ${p.name} @${p.viewport}: nonGray=${p.nonGray.length} lowContrast=${p.lowContrast.length} errors=${p.errors.length} overflow=${p.overflow.scrollWidth > p.overflow.innerWidth + 1}`);
    for (const c of p.nonGray.slice(0, 5)) console.log(`    ${c.prop}=${c.value} <${c.tag}.${c.cls}> ${c.text}`);
    for (const c of p.lowContrast.slice(0, 8)) console.log(`    contrast ${c.ratio} ${c.color} on ${c.bg} (${c.size}px${c.bold ? ' bold' : ''}) "${c.text}"`);
  }
})();
