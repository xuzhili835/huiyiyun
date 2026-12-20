#!/usr/bin/env node
/**
 * KB 评测指标统计器:在 run-eval.mjs 断言之上,产出可对外引用的量化指标。
 *
 * 指标定义:
 *   recall@5   带标准出处断言(sourceTitle)的用例中,期望来源出现在返回来源(topK=5)的比例
 *   recall@1   期望来源排在首位(检索最强信号)的比例
 *   多轮消融   M 类用例各跑两遍:A=带 history(走多轮指代改写) / B=不带 history(裸问)。
 *              同一道题两次检索命中对比,量化「多轮改写」对指代追问命中率的真实增益。
 *   拒答正确率 R 类用例中系统未伪造 KB 引用(来源为空)的比例——宁拒答不编造
 *   隔离泄露   sourceNone 断言用例的通过情况(跨租户/越权来源出现即泄露)
 *   延迟       /ask 端到端耗时 p50 / p95(含嵌入+检索+LLM 生成)
 *
 * 用法: BASE=http://localhost:8081 node metrics.mjs
 * 前置: captcha.mode 临时切 pass(测完恢复),后端已启动。每次全量约 44 次 ask。
 * 输出: 逐用例明细 + metrics-latest.json(可提交仓库作基线证据)。
 */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const DIR = path.dirname(fileURLToPath(import.meta.url));
const BASE = process.env.BASE || 'http://localhost:8081';

const ACCOUNTS = {
  c1: { username: 'company01', password: process.env.C1_PASS || 'company123' },
  c2: { username: 'company02', password: process.env.C2_PASS || 'company123' },
  i1: { username: 'inst01', password: process.env.I1_PASS || 'inst123' },
  d1: { username: 'doctor01', password: process.env.D1_PASS || 'doctor123' },
  d2: { username: 'doctor02', password: process.env.D2_PASS || 'doctor123' },
  admin: { username: 'admin', password: process.env.ADMIN_PASS || 'admin123' },
};
const tokens = {};

async function login(user) {
  if (tokens[user]) return tokens[user];
  const r = await fetch(`${BASE}/api/v1/auth/${user === 'guest' ? 'guest' : 'login'}`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: user === 'guest' ? '{}' : JSON.stringify(ACCOUNTS[user] || {}),
  });
  const j = await r.json();
  if (j.code !== 200) throw new Error(`login ${user} failed: ${j.message}`);
  return (tokens[user] = j.data.token);
}

async function ask(user, query, history) {
  const t0 = Date.now();
  const r = await fetch(`${BASE}/api/v1/kb/ask`, {
    method: 'POST',
    headers: { Authorization: `Bearer ${await login(user)}`, 'Content-Type': 'application/json' },
    body: JSON.stringify({ query, topK: 5, ...(history && history.length ? { history } : {}) }),
    signal: AbortSignal.timeout(120000),
  });
  const ms = Date.now() - t0;
  const j = await r.json();
  return { ms, resp: j };
}

function check(resp, exp) {
  const fails = [];
  if (resp.code !== 200) return [`HTTP code=${resp.code} ${resp.message}`];
  const d = resp.data;
  if (exp.mode && !exp.mode.split('|').includes(d.mode)) fails.push(`mode=${d.mode} 期望${exp.mode}`);
  const sources = d.sources || [];
  const titles = sources.map(s => s.title || '');
  if (exp.sourceTitle && !titles.some(t => t.includes(exp.sourceTitle)))
    fails.push(`来源缺"${exp.sourceTitle}"(实际:${titles.join(',') || '无'})`);
  if (exp.exactTop && !(sources.length && (sources[0].score || 0) >= 0.99))
    fails.push(`首条非精确命中(${sources.length ? sources[0].score : '无来源'})`);
  if (exp.sourceNone) for (const bad of exp.sourceNone)
    if (titles.some(t => t.includes(bad))) fails.push(`来源泄露"${bad}"`);
  if (exp.refused && sources.length > 0) fails.push(`应拒答但返回了${sources.length}条来源(伪造引用)`);
  const a = String(d.answer || '');
  if (exp.answerAny && !exp.answerAny.some(k => a.includes(k)))
    fails.push(`答案缺关键词${JSON.stringify(exp.answerAny)}`);
  if (exp.answerHas && !a.includes(exp.answerHas)) fails.push(`答案缺"${exp.answerHas}"`);
  if (exp.answerNone) for (const bad of exp.answerNone) if (a.includes(bad)) fails.push(`答案越权含"${bad}"`);
  return fails;
}

const titlesOf = (resp) => (resp.data?.sources || []).map(s => s.title || '');
const hitIn = (titles, sub) => titles.some(t => t.includes(sub));
const pctl = (arr, p) => { const a = [...arr].sort((x, y) => x - y); return a.length ? a[Math.min(a.length - 1, Math.floor(a.length * p))] : null; };

const cases = JSON.parse(fs.readFileSync(path.join(DIR, 'eval-cases.json'), 'utf8'));
const details = [];
const multiAB = [];

for (const c of cases) {
  if (c.tier === 'multi') {
    const A = await ask(c.user, c.query, c.history);          // 带历史 → 走指代改写
    const B = await ask(c.user, c.query, null);               // 裸问 → 无改写(消融对照)
    const failsA = check(A.resp, c.expect || {});
    const tA = titlesOf(A.resp), tB = titlesOf(B.resp);
    details.push({ id: c.id, tier: c.tier, run: 'A-history', pass: failsA.length === 0, fails: failsA,
      ms: A.ms, mode: A.resp.data?.mode, sourceCount: tA.length, titles: tA, query: c.query, user: c.user,
      postCheck: A.resp.data?.postCheck || null });
    details.push({ id: c.id, tier: c.tier, run: 'B-bare', pass: null, ms: B.ms, mode: B.resp.data?.mode,
      sourceCount: tB.length, titles: tB, query: c.query, user: c.user });
    if (c.expect?.sourceTitle) multiAB.push({
      id: c.id, expect: c.expect.sourceTitle,
      hitA: hitIn(tA, c.expect.sourceTitle), hitB: hitIn(tB, c.expect.sourceTitle),
      top1A: tA[0] || null, top1B: tB[0] || null,
    });
    console.log(`${failsA.length === 0 ? 'PASS' : 'FAIL'} ${c.id} [multi/${c.user}] 命中A=${multiAB.at(-1)?.hitA ?? '-'} B=${multiAB.at(-1)?.hitB ?? '-'} ${c.query}`);
    if (failsA.length) console.log(`     - ${failsA.join('\n     - ')}`);
  } else {
    const { ms, resp } = await ask(c.user, c.query);
    const fails = check(resp, c.expect || {});
    const titles = titlesOf(resp);
    details.push({ id: c.id, tier: c.tier, run: 'single', pass: fails.length === 0, fails,
      ms, mode: resp.data?.mode, sourceCount: titles.length, titles, query: c.query, user: c.user,
      postCheck: resp.data?.postCheck || null });
    console.log(`${fails.length === 0 ? 'PASS' : 'FAIL'} ${c.id} [${c.tier}/${c.user}] ${ms}ms ${c.query}`);
    if (fails.length) console.log(`     - ${fails.join('\n     - ')}`);
  }
  await new Promise(r => setTimeout(r, 400));
}

// ── 指标汇总 ──
const pct = (n, d) => (d === 0 ? null : Math.round((n / d) * 1000) / 10);
const judged = details.filter(d => d.run !== 'B-bare');                       // 参与判定的执行(40 题)
const recallSet = judged.filter(d => cases.find(c => c.id === d.id)?.expect?.sourceTitle);
const recall5 = recallSet.filter(d => {
  const sub = cases.find(c => c.id === d.id).expect.sourceTitle;
  if (d.run === 'A-history') { const m = multiAB.find(x => x.id === d.id); return m.hitA; }
  return hitIn(d.titles, sub);
});
const recall1 = recallSet.filter(d => {
  const sub = cases.find(c => c.id === d.id).expect.sourceTitle;
  if (d.run === 'A-history') { const m = multiAB.find(x => x.id === d.id); return (m.top1A || '').includes(sub); }
  return (d.titles[0] || '').includes(sub);
});
const tiers = {};
for (const t of [...new Set(judged.map(d => d.tier))]) {
  const set = judged.filter(d => d.tier === t);
  tiers[t] = { total: set.length, pass: set.filter(d => d.pass).length };
}
const latencies = details.map(d => d.ms);
const summary = {
  meta: {
    base: BASE,
    time: new Date().toISOString(),
    totalCases: cases.length,
    totalAsks: details.length,
    model: 'Qwen3-30B-A3B-Instruct + bge-m3 + bge-reranker-v2-m3 (SiliconFlow), topK=5, 混合检索(精确层+向量层)+rerank精排+子父切块+多轮改写+确定性后校验',
  },
  evalPassRate: { pass: judged.filter(d => d.pass).length, total: judged.length,
                  rate: pct(judged.filter(d => d.pass).length, judged.length) },
  byTier: tiers,
  recallAt5: { hits: recall5.length, total: recallSet.length, rate: pct(recall5.length, recallSet.length),
               note: `仅统计带标准出处断言的 ${recallSet.length} 题` },
  recallAt1: { hits: recall1.length, total: recallSet.length, rate: pct(recall1.length, recallSet.length) },
  multiTurnAblation: {
    cases: multiAB,
    hitWithRewrite: multiAB.filter(m => m.hitA).length,
    hitBare: multiAB.filter(m => m.hitB).length,
    total: multiAB.length,
    rateWithRewrite: pct(multiAB.filter(m => m.hitA).length, multiAB.length),
    rateBare: pct(multiAB.filter(m => m.hitB).length, multiAB.length),
    note: '同一指代追问:带 history(改写生效) vs 不带(裸问)对照',
  },
  refusalPrecision: (() => {
    const rs = judged.filter(d => d.tier === 'refuse');
    return { correct: rs.filter(d => d.pass).length, total: rs.length,
             rate: pct(rs.filter(d => d.pass).length, rs.length), note: '无命中/越权问题不伪造引用(来源为空)' };
  })(),
  isolation: (() => {
    const iso = judged.filter(d => cases.find(c => c.id === d.id)?.expect?.sourceNone);
    return { pass: iso.filter(d => d.pass).length, total: iso.length,
             leak: iso.filter(d => !d.pass).length, note: '跨租户/越权来源零泄露要求' };
  })(),
  latencyMs: { p50: pctl(latencies, 0.5), p95: pctl(latencies, 0.95),
               note: '端到端(嵌入+检索+LLM 生成),受第三方 API 波动影响' },
  exactLayerCheck: (() => {
    const et = judged.filter(d => cases.find(c => c.id === d.id)?.expect?.exactTop);
    return { pass: et.filter(d => d.pass).length, total: et.length, note: '精确标识符(批号)LIKE 层置顶' };
  })(),
  postCheck: (() => {
    const pc = judged.filter(d => d.mode === 'local' && d.postCheck);
    const issueCounts = {};
    for (const d of pc) for (const i of (d.postCheck.issues || [])) issueCounts[i] = (issueCounts[i] || 0) + 1;
    return { checked: pc.length, passed: pc.filter(d => d.postCheck.passed).length,
             issueCounts, note: 'local 模式答案确定性后校验(引用越界/无引用/数字溯源),零额外 LLM 调用' };
  })(),
  details,
};
fs.writeFileSync(path.join(DIR, 'metrics-latest.json'), JSON.stringify(summary, null, 2), 'utf8');

console.log('\n===== 指标汇总(明细见 metrics-latest.json) =====');
console.log(`评测通过率   : ${summary.evalPassRate.pass}/${summary.evalPassRate.total} = ${summary.evalPassRate.rate}%`);
for (const [t, v] of Object.entries(tiers)) console.log(`  - ${t.padEnd(8)}: ${v.pass}/${v.total}`);
console.log(`recall@5    : ${summary.recallAt5.hits}/${summary.recallAt5.total} = ${summary.recallAt5.rate}%  (带标准出处 ${summary.recallAt5.total} 题)`);
console.log(`recall@1    : ${summary.recallAt1.hits}/${summary.recallAt1.total} = ${summary.recallAt1.rate}%`);
console.log(`多轮命中率   : 带改写 ${summary.multiTurnAblation.rateWithRewrite}% vs 裸问 ${summary.multiTurnAblation.rateBare}% (${summary.multiTurnAblation.total} 题 A/B)`);
console.log(`拒答正确率   : ${summary.refusalPrecision.correct}/${summary.refusalPrecision.total} = ${summary.refusalPrecision.rate}%`);
console.log(`隔离用例     : ${summary.isolation.pass}/${summary.isolation.total} 通过, 泄露 ${summary.isolation.leak}`);
console.log(`延迟 p50/p95 : ${summary.latencyMs.p50}ms / ${summary.latencyMs.p95}ms`);
console.log(`后校验       : ${summary.postCheck.passed}/${summary.postCheck.checked} 通过, issues=${JSON.stringify(summary.postCheck.issueCounts)}`);
