#!/usr/bin/env node
/**
 * 把失败上报聚合成本地规则包（rules.json），交给 app 自动应用。
 *
 * 用法：
 *   node tools/build-rules.mjs --reports ./reports --out ./rules.json [--min-hits 2]
 *
 * 规则来源（全部来自上报里的无障碍树，不需要人工标注）：
 *   1. 失败报告里出现过的「跳过 / Skip / 关闭广告」文案 → 可信文案；
 *   2. 广告页里 可点 且 id 含 skip / jump / splash_ad / ad_skip / countdown 的控件 → 可信 id；
 *   3. 同一个包出现 ≥ min-hits 次才收录，单次偶发不进规则。
 *
 * app 端（RuleBook）拿到后命中即按语义证据处理，但仍受「点完 1.2s 复查」约束，
 * 误规则会被复查挡掉。
 */

import fs from 'node:fs';
import path from 'node:path';

const args = process.argv.slice(2);
const arg = (name, def) => {
  const i = args.indexOf(`--${name}`);
  return i >= 0 && args[i + 1] ? args[i + 1] : def;
};

const REPORTS = path.resolve(arg('reports', './reports'));
const OUT = path.resolve(arg('out', './rules.json'));
const MIN = Number(arg('min-hits', 2));

const RE_LABEL = /^(跳过|跳過|skip|close|关闭|跳过广告|关闭广告|跳过\s*\d+\s*[sS秒]?|\d+\s*[sS秒]?\s*跳过|skip\s*ads?)$/i;
const RE_ID = /(skip|jump|splash[_a-z]*ad|ad[_a-z]*skip|count[_]?down)/i;

const bump = (map, key) => map.set(key, (map.get(key) || 0) + 1);

const files = fs.existsSync(REPORTS)
  ? fs.readdirSync(REPORTS).filter((f) => f.endsWith('.json')).sort()
  : [];

const ids = new Map();
const labels = new Map();

for (const f of files) {
  let rep;
  try {
    rep = JSON.parse(fs.readFileSync(path.join(REPORTS, f), 'utf-8'));
  } catch {
    continue;
  }
  const pkg = rep?.target?.pkg;
  if (!pkg) continue;
  if (!ids.has(pkg)) ids.set(pkg, new Map());
  if (!labels.has(pkg)) labels.set(pkg, new Map());

  for (const line of String(rep.tree || '').split('\n')) {
    const clickable = line.includes('可点');
    const idMatch = line.match(/id=([A-Za-z0-9_]+)/);
    if (clickable && idMatch && RE_ID.test(idMatch[1])) bump(ids.get(pkg), idMatch[1]);

    for (const m of line.matchAll(/(?:text|desc)="([^"]*)"/g)) {
      const t = m[1].trim();
      if (t && RE_LABEL.test(t) && t.length <= 24) bump(labels.get(pkg), t);
    }
  }
}

const packages = {};
for (const pkg of new Set([...ids.keys(), ...labels.keys()])) {
  const pick = (m) =>
    [...(m || new Map())].filter(([, v]) => v >= MIN).map(([k]) => k).sort();
  const idList = pick(ids.get(pkg));
  const labelList = pick(labels.get(pkg));
  if (!idList.length && !labelList.length) continue;
  packages[pkg] = { ids: idList, labels: labelList };
}

const rules = { version: Date.now(), packages };
fs.writeFileSync(OUT, JSON.stringify(rules, null, 1), 'utf-8');

console.log(`扫描 ${files.length} 份报告，生成 ${Object.keys(packages).length} 个应用的规则 → ${OUT}`);
for (const [pkg, r] of Object.entries(packages)) {
  console.log(`  ${pkg}: ids=${JSON.stringify(r.ids)} labels=${JSON.stringify(r.labels)}`);
}
