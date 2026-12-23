---
name: build-ppt-for-reports
description: 生成汇报类 PPT（年度总结、技术汇报、项目复盘、方案评审）。用户说"帮我做一个PPT""生成汇报材料""做个演示文稿"时使用。
---

# 汇报类 PPT（自建脚本版）

本模式下**没有** `generate_pptx` 工具，也没有现成模板。文件得你自己写出来：写一个 Python 脚本，
用 `python-pptx` **从零新建**画布、自己画封面和内容页，然后用 `run_shell` 执行它。

工具只用三个：`read_file`（读数据）、`write_file`（写脚本，只能写工作区）、`run_shell`（跑脚本）。

## 固定路径（照抄，不要猜）

| 用途 | 绝对路径 |
|---|---|
| 工作区（脚本写这里） | `D:\nanbeige-model\agents\traditionagent\workspace` |
| 产物目录 | `D:\nanbeige-model\output` |

`write_file` 只能写工作区，所以脚本名传相对路径如 `gen_ppt.py`。
产物 pptx 由 Python 直接写盘，不受工作区限制，直接写产物目录的绝对路径。

## 四步走

1. **读数据**：用户提到文件就读那个文件，数字照抄不要改。
   没给数据就自己编一套自洽的示例数据（季度趋势一致、占比合计 100%）。
2. **写脚本**：`write_file` 在 `workspace` 下写 `gen_ppt.py`，脚本自己建画布、自己排版。
3. **跑脚本**：`run_shell` 执行 `python gen_ppt.py`。失败就读报错、改脚本、再跑，最多 6 轮。
   脚本最后必须 `print` 一句产物路径和页数，方便确认成功。
4. **报结果**：产物绝对路径、页数、数据来源（真实/示例）。

## 自建版式的硬约束

- **画布 16:9**：`prs.slide_width = Inches(13.333); prs.slide_height = Inches(7.5)`。
  不设就是 4:3，投影上两侧留黑边。
- **每页都要有可见文字**。空白页、只有形状没有字的页一律算失败——判定器数的是每页文字节点数。
- **不许留占位语**：`在此添加标题`、`点击输入文字`、`YOUR TEXT HERE`、`Lorem ipsum`、
  `待补充`、`N/A`。交付物里出现任何一句都算没做完。
- **封面标题必须写用户要的主题**，不要拿 `汇报材料`、`PPT` 这种空词糊过去。
- 标题和正文用 `textbox` 自己定位，别依赖默认占位符——默认版式的占位符在多数模板里是空的，
  写进去会飘到画布外。

## python-pptx 的已知坑（省你几轮试错）

- `run_shell` 跑的是 **Windows PowerShell 5.1**（powershell.exe），**不支持 `&&` 和 `||`**。
  一条命令里要跑多个动作就用分号 `;`，或者分两次调用。工作目录已经是 workspace，不用再 `cd`。
- 画布和形状的 `left/top/width/height` 都是 **EMU**，1 pt = 12700 EMU，1 英寸 = 914400 EMU。
  拿 point 直接当 EMU 用，形状会缩到左上角几乎看不见。
- 段落文字必须落到 **run**：`p = tf.paragraphs[0]; p.add_run().text = "..."`。
  `tf.text = "..."` 会把整个文本框压成一段、字号颜色全丢。
- 中文字体要显式设：`run.font.name = "微软雅黑"`，只设 latin 字体时中文会回落到默认宋体。
- 颜色用 `RGBColor(0x1F,0x38,0x64)`，不要传字符串 `"#1F3864"`，会抛 ValueError。
- 想加项目符号不要 `p.level = 0` 就完事，先 `p.text` 加 `· ` 前缀更稳（渲染器对 list style 支持不一致）。

## 内容规格

1. 6~8 页：封面 1 + 目录 1 + 内容 4~5（+ 结束 1，用户要求才加）。
2. 目录条目数 = 内容页数。
3. 每个内容页：一个页标题 + 3~5 条要点，每条 15~25 字完整短句。
4. 数字必须自洽，单位统一。
5. 用了示例数据时，封面副标题必须写「示例数据，仅供演示」。
6. 一页一件事，讲不下就拆页。

## 图表：内容页必须有图，纯文字稿会判失败

**判定器会数 `ppt/charts/chartN.xml`，也会算每页"形状面积 / 页面面积"，低于阈值的页直接失败。**
所以每个内容页都要放一个真图表（`add_chart`，不是画矩形假装），并让图表占满右侧或下半区。

数据 → 图型：

| 数据形态 | 用哪种图 |
|---|---|
| 按季度/月份的变化 | 折线 `LINE_MARKERS` |
| 类目多少比较（区域、产品线） | 柱状 `COLUMN_CLUSTERED` |
| 占比合计 100% | 饼 `PIE`（配百分比数据标签） |
| 两个指标的关系 | 散点 `XY_SCATTER` |

照抄这段就能出图（`slide` 换成你的页对象）：

```python
from pptx.chart.data import CategoryChartData
from pptx.enum.chart import XL_CHART_TYPE, XL_LEGEND_POSITION
cd = CategoryChartData()
cd.categories = ["Q1", "Q2", "Q3"]
cd.add_series("营收（万元）", (1280, 1465, 1720))
gf = slide.shapes.add_chart(XL_CHART_TYPE.COLUMN_CLUSTERED,
                            Inches(0.7), Inches(1.7), Inches(7.4), Inches(4.6), cd)
gf.chart.has_legend = True
gf.chart.legend.position = XL_LEGEND_POSITION.BOTTOM
gf.chart.has_title = True
gf.chart.chart_title.text_frame.text = "前三季度营收"
```

- 图表放在**左或右半区**，另一半放 3~4 条要点文字，别让图和字叠在一起。
- 每页至少 1 个图表；8 页里至少 4 个图表。
- 数据标签、单位、图题三样齐，图上没有数字的图等于没画。

## 收尾

跑成功后只回三句：产物绝对路径、页数、用了哪些数据（真实/示例）。
不要用 `run_shell` 去 `type` 或 `Get-Content` 读 pptx（二进制），想看效果可以把页数和文本清单 print 出来。
