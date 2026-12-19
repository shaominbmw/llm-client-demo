# 4.3 回归测试

## 为什么做

4.1 和 4.2 建了指标，但都是**手动跑**的。改一句 prompt、调一个阈值之后，
只能靠「感觉好像还行」——**这次要实现的是：改完自动跑，掉出容忍度就失败。**

## 组成

| 文件 | 作用 |
|---|---|
| `doc/eval/baseline.json` | 基线：4.1 实测 + 4.2 两轮均值 + 各项**容忍度** |
| `scripts/regression.ps1` | 跑 4.1 + 4.2 → 读 JSON → 对比基线 → 输出 PASS/FAIL，FAIL 时退出码 1 |
| `GoldenEvalDemo` | 新增结构化输出 `target/golden-eval.json`（原来只有打印） |
| `AnswerEvalDemo` | 4.2 已有的 `target/answer-eval-v1.json` |

**没有新依赖**——脚本调用现成的两个 Demo（`mvn exec:java`），解析它们输出的 JSON。

## 用法

```powershell
# 改完代码/prompt 后（会跑 4.1 + 4.2，约 10-15 分钟）
powershell -NoProfile -ExecutionPolicy Bypass -File scripts/regression.ps1

# 只跑检索（约 5 分钟）
... -SkipAnswer

# 不重跑，只拿 target/ 里已有的结果和基线比（1 秒）
... -UseExisting

# 确认这次结果就是新基线（比如升级了模型）
... -UpdateBaseline
```

**退出码**：0=PASS，1=有指标掉出容忍度，2=环境/服务/文件缺失。

## 判定逻辑

```
当前值 < 基线 - 容忍度  →  REGRESSION（失败）
```

容忍度不是随便定的——是照 **4.2 两轮实测的波动** 设的
（faith 0.997→1.000、rel 0.972→0.967、prec 0.480→0.490），
所以不会因为模型措辞的小波动就误报。

## 本次验证

| 场景 | 结果 |
|---|---|
| 只对比已有结果 | **PASS**（4 项检索指标全 OK） |
| 脚本自己跑 GoldenEvalDemo 再比 | **PASS** |
| 临时把基线 `hit1` 改成 0.95，看能不能抓到 | **`REGRESSION` / exit 1** ✅ |
| 基线还原 | ✅ |

## 现在的基线值

| 指标 | 基线 | 容忍度 |
|---|---|---|
| Hit@1 | 0.711 | 0.06 |
| Hit@3 | 0.947 | 0.04 |
| Hit@5 | 1.000 | 0.02 |
| MRR | 0.832 | 0.04 |
| faithfulness | 0.9985 | 0.03 |
| answerRelevance | 0.9695 | 0.04 |
| contextPrecision | 0.485 | 0.05 |
| markerHit | 0.8875 | 0.08 |
| refusalCorrect | 0.75 | 0.25 |

## 局限（必须知道）

1. **还是手动触发**——没接 CI / pre-commit（GitHub Actions 跑不了：需要本地 pgvector +
   bge-m3 + reranker + DeepSeek key）。
2. **跑一次慢**（检索 ~5 分钟、答案 ~8 分钟），不能每改一行都跑。
3. **4.2 的容忍度偏宽**——因为裁判波动和生成波动叠在一起，窄了会误报。
4. **基线和评测集是绑定的**——换语料/换题集必须重跑 `-UpdateBaseline`，否则全是误报。

## 下一步

- 把 `-UseExisting` 那一档做“快查”（1 秒），`-SkipAnswer` 做“提交前跑”，全量做“发版前跑”
- 真正的 CI 化要解决服务依赖（容器化 + 密钥注入）
