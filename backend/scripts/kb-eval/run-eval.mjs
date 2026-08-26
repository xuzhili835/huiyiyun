#!/usr/bin/env node
/**
 * KB 评估集执行器:按 eval-cases.json 逐条登录身份→提问→断言,输出 PASS/FAIL 与汇总。
 *
 * 用法(在本目录):
 *   node run-eval.mjs                      # 全量跑
 *   node run-eval.mjs N01 N06              # 只跑指定用例
 *   BASE=http://localhost:8081 node run-eval.mjs
 *
 * 账号密码经环境变量覆盖(默认为本机开发种子账号):
 *   C1_PASS / C2_PASS / I1_PASS / D1_PASS / D2_PASS / ADMIN_PASS
 * 注意:跑之前需把 system_config 的 captcha.mode 临时切到 pass(测完恢复 enabled 并清 Redis 键
 * huiyi:sys:config:captcha.mode)。每次全量运行约 25 次 embedding + LLM 调用。
 *
 * 断言字段(expect):
 *   mode         期望模式,可多值 "local|general"(缺省=不断言)
 *   sourceTitle  来源标题需包含的子串(任一来源命中即过)
 *   exactTop     首条来源必须是精确层命中(score>=0.99)
 *   sourceNone   所有来源标题都不得包含的子串(隔离类断言)
 *   answerAny    答案需包含其中任一子串
 *   answerHas    答案必须包含的子串
 *   answerNone   答案不得包含的子串(如 N09 医生不得见库存明细)
 */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const DIR = path.dirname(fileURLToPath(import.meta.url));
const BASE = process.env.BASE || 'http://localhost:8081';
const only = process.argv.slice(2);

const ACCOUNTS = {
  c1: { username: 'company01', password: process.env.C1_PASS || 'company123' },
  c2: { username: 'company02', password: process.env.C2_PASS || 'company123' },
  i1: { username: 'inst01', password: process.env.I1_PASS || 'inst123' },
  d1: { username: 'doctor01', password: process.env.D1_PASS || 'doctor123' },
  d2: { username: 'doctor02', password: process.env.D2_PASS || 'doctor123' },
  admin: { username: 'admin', password: process.env.ADMIN_PASS || 'admin123' },
};

const tokens = {};   // user -> token 缓存

async function login(user) {
  if (tokens[user]) return tokens[user];
  const r = await fetch(`${BASE}/api/v1/auth/${user === 'guest' ? 'guest' : 'login'}`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: user === 'guest' ? '{}' : JSON.stringify(ACCOUNTS[user] || {}),
  });
  const j = await r.json();
  if (j.code !== 200) throw new Error(`login ${user} failed: ${j.message}`);
  tokens[user] = j.data.token;
  return tokens[user];
}

async function ask(user, query) {
  const r = await fetch(`${BASE}/api/v1/kb/ask`, {
    method: 'POST',
    headers: { 'Authorization': `Bearer ${await login(user)}`, 'Content-Type': 'application/json' },
    body: JSON.stringify({ query, topK: 5 }),
  });
  return r.json();
}

function check(caseId, resp, exp) {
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
  const a = String(d.answer || '');
  if (exp.answerAny && !exp.answerAny.some(k => a.includes(k)))
    fails.push(`答案缺关键词${JSON.stringify(exp.answerAny)}`);
  if (exp.answerHas && !a.includes(exp.answerHas)) fails.push(`答案缺"${exp.answerHas}"`);
  if (exp.answerNone) for (const bad of exp.answerNone) if (a.includes(bad)) fails.push(`答案越权含"${bad}"`);
  return fails;
}

const cases = JSON.parse(fs.readFileSync(path.join(DIR, 'eval-cases.json'), 'utf8'))
  .filter(c => only.length === 0 || only.includes(c.id));

let pass = 0, fail = 0;
const t0 = Date.now();
for (const c of cases) {
  let resp, err = null;
  try { resp = await ask(c.user, c.query); } catch (e) { err = e.message; }
  const fails = err ? [`请求失败: ${err}`] : check(c.id, resp, c.expect || {});
  if (fails.length === 0) { pass++; console.log(`PASS ${c.id} [${c.tier}/${c.user}] ${c.query}`); }
  else { fail++; console.log(`FAIL ${c.id} [${c.tier}/${c.user}] ${c.query}\n     - ${fails.join('\n     - ')}`); }
  await new Promise(r => setTimeout(r, 400));
}
console.log(`\n===== ${pass} PASS / ${fail} FAIL / ${cases.length} total, ${(Date.now() - t0) / 1000}s =====`);
process.exit(fail > 0 ? 1 : 0);
