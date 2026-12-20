---
name: build-ppt-for-reports
description: 生成汇报类 PPT（年度总结、技术汇报、项目复盘、方案评审）。用户说"帮我生成一个PPT""做个汇报材料""生成演示文稿"时使用。
---

# Build PPTs for Reports — Skill Guide

内容规范：6～10 页；每页 3～5 条要点；每条 15～25 字的完整短句；不编造用户没有提供的数据，需要数字时留占位符并说明。

## Overview
This skill teaches AI coding agents how to produce clear, presentation-ready PowerPoint decks for reports by defining content architecture first, applying consistent visual design principles, and automating deck generation where practical.

## Step-by-Step Instructions

1. **Clarify requirements**: Interview the user for report type (annual review, technical summary, pitch), target audience, length constraints, and any required data sources or compliance requirements.
2. **Structure content**: Apply a standard slide hierarchy — *Executive Summary → Background/Methodology → Key Findings (with charts) → Recommendations → Conclusion & Next Steps*. This ensures logical narrative flow.
3. **Define design system**: Choose consistent fonts, color palette, and slide size (default 16:9 widescreen) before generating slides; maintain visual consistency across the whole deck.
4. **Generate the deck**: 按上述大纲把内容整理成 slides 结构，用 python-pptx 生成 .pptx 文件。
5. **Validate & finalize**: Check text fit, readability, data accuracy, and chart fidelity; add speaker notes summarizing key takeaways for presenter use.

## Practical Examples

**Example 1 — Initialize deck with themed slides via python-pptx:**
```python
from pptx import Presentation
prs = Presentation()  # default 16:9 widescreen
slide = prs.slides.add_slide(prs.slide_layouts[5])  # blank layout
slide.shapes.title.text = "Executive Summary — Q3 Performance"
slide.placeholders[0].text_frame.paragraphs[0].font.size = 28
```

**Example 2 — Insert a data-driven chart into a report slide:**
```python
from pptx.chart.data import CategoryChartData
chart_data = CategoryChartData([["Jan","Feb","Mar"], [14,31,27]])
slide.shapes.add_chart(
    chart_type=XL_CHART_TYPE.COLUMN_CLUSTERED,
    chart_data=chart_data,
    "Insert metrics chart in this slot."
).series[0].categories = ["January","February","March"]
```
*(Requires importing `XL_CHART_TYPE` from `pptx.chart`)*

**Example 3 — Add speaker notes for presenter context:**
```python
slide.notes_slide.notes_text_frame.text = (
    "Key takeaway: revenue grew 24% YoY driven by pricing changes; "
    "recommend phased rollout of the new SKU."
)
```

## Best Practices & Common Pitfalls

- **One idea per slide** — avoid overcrowded layouts; split dense content into additional slides rather than cramming it.
- **Never fabricate data** — insert real metrics with source citations and timestamps to maintain credibility.
- **Enforce readability**: minimum 12pt body text, high contrast for accessibility across all slides.
- **Leverage templates**: reuse established report templates to preserve brand consistency across future reports.
- **Automation guardrails**: validate generated files open cleanly and lint code before delivering the final deck.
