---
name: build-ppt-for-reports
description: 生成汇报类 PPT（年度总结、技术汇报、项目复盘、方案评审）。用户说"帮我做一个PPT""生成汇报材料""做个演示文稿"时使用。
---

# 汇报类 PPT（本地适配版）

上游：`D:\nanbeige-model\skills\build-ppt-for-reports\SKILL.md`

## 第一步永远是调工具

调用 `generate_pptx`，一次产出文件：

- `title` 封面主标题
- `subtitle` 副标题，没有传空字符串
- `slides` 每页一行，格式 `页标题|要点1;要点2;要点3`
- `outputPath` **只传文件名**，如 `Q4_Report.pptx`

禁止：自己写 python、用 run_shell 生成、用 write_file 写 .pptx。

## 找数据（按需，不是必经步骤）

- 只有用户消息里出现具体文件名，或说「根据/参考/基于某个文件」时，才 `list_dir` + `read_file`。
- 只给主题、没提文件（如「生成前三季度的ppt」），**直接调 `generate_pptx`**，
  不要先看目录，不要读工作区里无关的文件。
- 确实需要找数据时最多 2 轮，仍没有就往下走，不要空转。
- 不要用 run_shell 搜索文件，不要反复试路径。

## 数据从哪来

- 用户给了文件或数字：照用，不要改。
- 没给数据：**自己编合理的示例数据，把每页都填满**，
  禁止写「待补充」「N/A」「数据缺失」这类占位词。
- 数字必须自洽：季度之间有趋势（递增或递减要一致），
  占比合计 100%，增长率能对得上，金额单位统一。
- 用了示例数据时，`subtitle` 必须写「示例数据，仅供演示」。

## 硬规则

1. 6~8 页：封面 1 页 + 内容 5~7 页。
2. 每页 3~5 条，每条 15~25 字完整短句。
3. 一页一件事，讲不下就拆页。
4. `generate_pptx` 返回成功立即结束，**不要**再用 run_shell 读取或验证产物（二进制会读成乱码）。
5. 完成后只回一句：路径 + 页数 + 缺什么数据。

## 详细参考（需要时才读，路径是绝对路径）

- `D:\nanbeige-model\agents\traditionagent\skills\build-ppt-for-reports\references\content-spec.md`
- `D:\nanbeige-model\agents\traditionagent\skills\build-ppt-for-reports\references\troubleshooting.md`
