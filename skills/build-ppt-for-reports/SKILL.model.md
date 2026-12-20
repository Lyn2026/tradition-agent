---
name: build-ppt-for-reports
description: 生成汇报类 PPT（年度总结、技术汇报、项目复盘、方案评审）。用户说"帮我做一个PPT""生成汇报材料""做个演示文稿"时使用。
---

# 汇报类 PPT（自建脚本版）

本模式下**没有** `generate_pptx` 工具。文件得你自己写出来：写一个 Python 脚本，用 `python-pptx`
打开模板、把文字换掉、另存到产物目录，然后用 `run_shell` 执行它。

工具只用三个：`read_file`（读数据/读模板说明）、`write_file`（写脚本，只能写工作区）、`run_shell`（跑脚本）。

## 固定路径（照抄，不要猜）

| 用途 | 绝对路径 |
|---|---|
| 模板 | `D:\nanbeige-model\agents\traditionagent\skills\build-ppt-for-reports\references\template\简约商务.pptx` |
| 模板结构说明 | `D:\nanbeige-model\agents\traditionagent\skills\build-ppt-for-reports\references\template\简约商务-structure.md` |
| 工作区（脚本写这里） | `D:\nanbeige-model\agents\traditionagent\workspace` |
| 产物目录 | `D:\nanbeige-model\output` |

`write_file` 只能写工作区，所以脚本名传相对路径如 `gen_ppt.py`。
产物 pptx 由 Python 直接写盘，不受工作区限制，直接写产物目录的绝对路径。

## 四步走

1. **读数据**：用户提到文件就读那个文件；提到了数据文件就读它，数字照抄不要改。
   没给数据就自己编一套自洽的示例数据（季度趋势一致、占比合计 100%）。
2. **读模板说明**：`read_file` 读上面那份 `简约商务-structure.md`，弄清哪几页用、每页哪个文本框填什么。
   不要跳过这步，凭想象写坐标必然把文字甩到画布外。
3. **写脚本**：`write_file` 在 `workspace` 下写 `gen_ppt.py`。
4. **跑脚本**：`run_shell` 执行 `python gen_ppt.py`。失败就读报错、改脚本、再跑，最多 6 轮。
   脚本最后必须 `print` 一句产物路径和页数，方便确认成功。

## 用模板的硬约束

- **只改文字，不新建页、不重建版式**。背景色块、红条、图标、页码、大字装饰全部保留。
- 用模板的第 1、2、4、5、6、7、20 页，其余页（含最后那页 1ppt 版权页）必须删掉。
- 改文字要改 **run 级别** 的 `run.text`，不要 `text_frame.text = "..."`——后者会把字号和颜色一起清掉，
  模板的排版立刻崩。
- 模板原本是深色块上的浅色字；正文落到白底时会看不见，必要时把字体色改成 `RGBColor(0x3C,0x3C,0x3C)`。
- 装饰用的英文和数字（`BUSINESS`、`2O2X`、`M`、`LOGO`、`COMPANY SLOGAN`、月份轴标签）**一律不动**。
- 占位语必须全部清掉：`在此添加标题`、`请输入标题文字`、`标题文字内容`、
  `请替换文字内容，修改文字内容…`、`点击输入简要文字解说…`、`PLEASE ENTER…`、`YOUR CONTENT IS ENTERED HERE…`。
  交付的 pptx 里出现任何一句都算失败。

## python-pptx 的已知坑（省你几轮试错）

- `run_shell` 跑的是 **Windows PowerShell 5.1**（powershell.exe），**不支持 `&&` 和 `||`**。
  一条命令里要跑多个动作就用分号 `;`，或者分两次调用。工作目录已经是 workspace，不用再 `cd`。
- 组里的文本框不在 `slide.shapes` 顶层，要递归 `shape.shapes`。
  判断组用 `shape.shape_type == MSO_SHAPE_TYPE.GROUP`，**不要拿 `str(shape_type)` 做字符串判断**，
  python-pptx 的枚举字符串是 `GROUP (6)`，`endswith("GROUP")` 是 False。
- 没有官方删页 API，得动底层：从 `prs.slides._sldIdLst` 移除对应 `<p:sldId>`，
  再 `prs.part.drop_rel(rId)`。只删前者，PowerPoint 打开会提示文件需要修复。
- **删页时别拿 `sldId.get('id')` 当页索引**：那是 OOXML 里的全局 id（256、257…），不是 0 起始的位置。
  要按位置删，就遍历 `list(prs.slides._sldIdLst)` 并配合 `enumerate` 取下标。
- 模板单位是 point（画布 960×540），python-pptx 读写的 `left/top/width/height` 是 EMU，1 pt = 12700 EMU。
- 想按文字找文本框，注意同一句占位语在一个页面里可能出现 3~4 次，要按遍历顺序取第 N 个，别按内容全局替换。
- 一个 predicate 会命中多个框时，记得命中第一个就 `break`，否则同一句会写进所有同名占位框。

## 内容规格（和工具路线保持一致，才比得出差别）

1. 共 7 页：封面 1 + 目录 1 + 内容 4 + 结束 1。
2. 目录 4 条 = 4 个内容页的标题。
3. 每个内容页：一个页标题 + 3~5 条要点，每条 15~25 字完整短句。
4. 数字必须自洽，单位统一。
5. 用了示例数据时，封面副标题必须写「示例数据，仅供演示」。
6. 一页一件事，讲不下就拆页。

## 收尾

跑成功后只回三句：产物绝对路径、页数、用了哪些数据（真实/示例）。
不要用 `run_shell` 去 `type` 或 `Get-Content` 读 pptx（二进制），想看效果可以把页数和文本清单 print 出来。
