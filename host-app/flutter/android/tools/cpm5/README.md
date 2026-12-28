# OPD2510 陪玩文本回放

Android 16，MT8775，CPU，llama.cpp 版本跟随 build-llama.sh。4 线程生成，6 线程处理提示，4096 上下文，批大小 256。权重均为 Q4_K_M，下载地址及 SHA-256 见 [LocalFiles.kt](../../../debug-verifier-overlay/LocalFiles.kt)。[逐条数据](opd2510.tsv)包含预热。

| 指标（中位数） | MiniCPM5-1B | Qwen3.5-0.8B Unsloth |
|---|---:|---:|
| 仅文本权重，十进制 MB | 688.1 | 532.5 |
| 短提示首 token，18 条 | 549 ms | 621 ms |
| 短提示生成速度 | 17.64 token/s | 17.18 token/s |
| 短提示整句耗时 | 1.05 s | 1.18 s |
| 完整状态首 token，6 条 | 3.20 s | 3.63 s |
| 完整状态生成速度 | 14.75 token/s | 16.41 token/s |
| 完整状态整条耗时 | 6.83 s | 5.34 s |
| 自由回复不超过 30 字符（含标点） | 10/24 | 16/24 |
| 自由回复达到 64 token 上限 | 6/24 | 0/24 |
| 决策严格匹配正确选项 | 6/16 | 9/16 |
| 决策严格遵守二选一格式 | 10/16 | 16/16 |

短提示包括掉命、开锁、通关、避险和指路。完整状态使用 ICE-X 的 danger、safe、loss。两轮依次为 Mini、Qwen、Qwen、Mini，每次重新加载并排除一道预热。每模型 12 道自由题各采样两次，种子 42 和 43。决策题为 8 道各交换选项顺序一次，最多 16 token，沿用应用的确定性解码和重复惩罚。两轮决策结果一致，只计一次。严格匹配要求去掉首尾空白后与正确选项完全相同。

首 token 从清理上下文前开始计时，含分词和提示处理。生成速度按首末 token 间隔计算。整条耗时包含结束判断，达到上限也计入。仅回放原生推理，未计入模型加载、界面、流式过滤、语音或游戏并行负载。两种分词器不同，比较用户等待时间时优先看毫秒数。样本小且未锁频。

## 采样与表现

- [MiniCPM5 官方 No Think 参数](https://huggingface.co/openbmb/MiniCPM5-1B)为温度 0.7、top-p 0.95，未额外设 top-k 或惩罚。按 GGUF 模板显式添加 BOS。
- [Qwen 官方非思考文本参数](https://huggingface.co/Qwen/Qwen3.5-0.8B)为温度 1、top-p 1、top-k 20、min-p 0、存在惩罚 2、重复惩罚 1。中性采样步骤省略，惩罚窗口覆盖全部 64 token。仅对 Unsloth 原生游戏自由回复启用此配置。
- 两边都在 assistant 开头预填空思考块。自由回复使用各自推荐值，比较的是两套配置。未测默认旧采样与新采样的差异。
- 把方向写进提示后，两款都能转述。自行判断时，Mini 在 shortSafe 中未明确向右，Qwen 则把被困的追兵说成已死。能量严格大于 5 的题中，Qwen 在 5 时仍允许释放，Mini 在 6 时也未稳定答对。建议由游戏规则先判断可行操作，再由模型转述。

## 复测

从 host-app/flutter/android 运行。先用 build-llama.sh 构建静态库，再用同一缓存执行以下命令。将校验过的权重放到真机 /data/local/tmp/mini5.gguf 和 /data/local/tmp/qw08.gguf，确保对应临时路径空闲。

```sh
bash tools/cpm5/build.sh
python3 tools/cpm5/cases.py > /tmp/cpm5.in
adb push "${PHUB_LLAMA_CACHE:-$PWD/.gradle/phub-llm}/replay" /data/local/tmp/cpm5-run
adb push /tmp/cpm5.in /data/local/tmp/
head -1 tools/cpm5/opd2510.tsv > /tmp/replay.tsv
adb shell 'cd /data/local/tmp && chmod +x cpm5-run
for pair in mini:42 qwen:42 qwen:43 mini:43; do
  m=${pair%:*}; seed=${pair#*:}; file=mini5
  if [ "$m" = qwen ]; then file=qw08; fi
  ./cpm5-run "$file.gguf" "$m" "$seed" <cpm5.in 2>"$m$seed.log" || exit 1
done' >> /tmp/replay.tsv
python3 tools/cpm5/summary.py < /tmp/replay.tsv
```
