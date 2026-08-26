# KB 知识库评估集

防止"改 prompt / 调阈值 / 换模型"后悄悄退化——每次改动跑一遍,25 条用例约 1~2 分钟。

## 用例分两档(方法论上刻意区分)

- **natural(自然问法)**:模拟租户真实提问——**不看知识库内容出题**(租户不知道库里有什么)。
  如"你们平台是干嘛的""报销要带什么材料""信用代码 91321200YZJ01 是哪家"。
- **doc(照库问法)**:按已知文档内容出题,验证检索命中精度的上限。
  如"南站店的地址和电话"(文档标题形状的查询)。

> 教训:只测"照库出题"会系统性高估检索质量(查询与文档语义重合被人为抬高),
> natural 档才是租户真实体验的近似。两档都要过。

## 运行

```bash
# 1) 临时放开登录验证(测完恢复!)
mysql> update system_config set config_value='pass' where config_key='captcha.mode';
redis> DEL huiyi:sys:config:captcha.mode

# 2) 跑评估(默认 http://localhost:8081,本机种子账号密码)
node scripts/kb-eval/run-eval.mjs            # 全量
node scripts/kb-eval/run-eval.mjs N01 N06    # 指定用例
BASE=https://your-host node scripts/kb-eval/run-eval.mjs   # 打远端(需可达 + captcha 已放开)

# 3) 恢复
mysql> update system_config set config_value='enabled' where config_key='captcha.mode';
redis> DEL huiyi:sys:config:captcha.mode
```

前提:知识库已 rebuild(含平台文档/药品要点),嵌入与作答为 siliconflow 真实实现。

## 断言字段

见 `run-eval.mjs` 头注释:`mode` / `sourceTitle` / `exactTop` / `sourceNone` /
`answerAny` / `answerHas` / `answerNone`。隔离类用例(D03~D05、N09)是安全回归,优先保它们绿。

## 维护

- 新功能/新缺陷 → 补用例:先补 natural(用户会怎么问),再补 doc(该命中哪篇)。
- 修完 bug 把复现步骤固化成一条用例(本次 A8 多轮追问因 runner 暂不支持 history 未入集,手工回归)。
