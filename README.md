# PageDesk

扫描件/PDF 逐页转图 + 自动扶正，目标是给 OCR 准备一张**版面可还原、字不吃掉**的灰度页图。

这是旧项目 `Java-PDF-Scanner-Enhancer` 的重做版。旧版依赖 JDK 24 + 硬编码路径的 OpenCV dll，本机跑不起来，且纠斜算法把角度量化成 0/±90/180，实际完全没有纠斜效果。新版只用纯 Java 实现算子，单 jar 可跑。

## 两档：layout 与 scan

默认 `--profile layout`，服务 OCR；`--profile scan` 是老式"出干净图"的做法。

| | layout（默认） | scan |
| --- | --- | --- |
| 自动裁白边 | **关**（保留页眉页脚/页码/页边距） | 开 |
| USM 锐化 | **关** | 0.5 |
| 旋转填充色 | 页边纸色 | 页边纸色 |
| transform.jsonl | 写 | 不写 |

为什么 layout 要这么定：

- **裁边会丢版面。** 页眉、页脚、页码、脚注、页边批注都在白边之外，裁掉之后 OCR 拿到的页已经不是原页；而且裁边会把坐标整体平移，任何"还原到原页位置"的后处理都失准。
- **锐化对 OCR 往往是负收益。** USM 在笔画两侧生成亮暗晕，细笔画（中文的撇捺、小数点、引号）会和相邻笔画粘连，Tesseract 的行分割和二值化都会因此变差。要提识别率宁可开 `--sharpen 0.3`，不要更高。
- **中值去斑默认关。** 3×3 中值会直接抹掉标点、小数点、以及 CJK 的独立点画。
- **不用纯白填充旋转边。** 灰度纸面上出现一圈高亮白框，对版面分析是干扰；用页边一圈的中位亮度填充，边界自然。

## 用法

```bash
# 给 OCR 用（默认档）
java -jar pagedesk.jar -i book.pdf -o out --dpi 300

# 要干净的成品图给人工看
java -jar pagedesk.jar -i book.pdf -o out --profile scan -f jpg -q 0.92

# 小字/密集表格，提分辨率
java -jar pagedesk.jar -i book.pdf -o out --dpi 400

# 明确要裁边（接受版面损失）
java -jar pagedesk.jar -i book.pdf -o out --crop

# 长文档多线程（4 页样例：串行 2.7s，4 线程 1.4s）
java -jar pagedesk.jar -i book.pdf -o out --threads 8
```

输入可以是 PDF、单张图片，或一个目录（图片逐个处理，PDF 展开成页）。输出命名 `<原名>_p0001.png`，逐页处理写完即释放，不缓存历史页，长文档不会 OOM。

内存峰值约等于"单页 3~4 份灰度图"。压平去背景原本要额外一份整页背景图，现在改成按行流式插值（只留一条横向查找表 + 稀疏的粗网格），600dpi A4 每页省约 70MB。

### 参数

| 参数 | 默认 | 说明 |
| --- | --- | --- |
| `-i, --input` | 必填 | PDF / 图片 / 目录 |
| `-o, --output` | `out` | 输出目录 |
| `--profile` | `layout` | `layout` 保版面供 OCR；`scan` 出干净图 |
| `--dpi` | 300 | PDF 渲染分辨率。OCR 首选 300，小字用 400 |
| `--max-angle` | 10 | 纠斜搜索范围（度） |
| `--no-deskew` | — | 关闭纠斜 |
| `--crop` / `--no-crop` | 随 profile | 自动裁白边，layout 档默认 `--no-crop` |
| `--no-clean` | — | 关闭底色压平（保留原始灰度底） |
| `--despeckle` | 关 | 3×3 中值去斑点，会吃标点，慎用 |
| `--sharpen` | 随 profile | USM 强度，layout 档 0，scan 档 0.5 |
| `--transform` / `--no-transform` | 随 profile | 写 `transform.jsonl` |
| `--preset` | auto | auto / text / photo |
| `-f, --format` | png | png / jpg |
| `-q, --quality` | 0.9 | JPEG 质量 |
| `--first-page` / `--last-page` | 全部 | 只处理部分页 |
| `--rotate` | 0 | 整册预旋转（0/90/180/270），处理横放扫描 |
| `--threads` | 1 | 并行处理页数，多核可设 4~8，顺序与记账保持按页序 |
| `--password` | — | 加密 PDF 的密码 |
| `--skip-existing` | 关 | 输出已存在则跳过，断点续跑 |
| `--skip-blank` | 关 | 不输出空白页（墨迹 < 0.4%） |
| `--no-exif` | 关 | 不按 EXIF Orientation 纠正照片方向 |
| `--metrics` | 关 | 写 metrics.csv |
| `--quiet` | 关 | 只报错误 |

退出码：`0` 全部成功，`1` 有页失败，`2` 参数或输入有致命问题（文件不存在、PDF 加锁、密码错等）。

### 处理顺序

纠斜 → 统计 → 裁边（默认不做）→ 压平 → （可选）中值 → （可选）USM。

和 OCRmyPDF 的顺序一致（先转正再清底），因为倾斜状态下算出来的行列边界是不准的。

## 把 OCR 框映射回原页

layout 档每页写一行 `transform.jsonl`，所有坐标都是"哪一级画布"的尺寸，缺一个都对不上：

```json
{"page":2,"file":"book","out":"book_p0002.png",
 "raw_w":2479,"raw_h":3508,"pre_rotate":0.00,"pre_w":2479,"pre_h":3508,
 "angle_deg":-4.00,"rotated":true,"desk_w":2718,"desk_h":3673,
 "dst_w":2718,"dst_h":3673,"fill":255,"dpi":300,
 "crop_x":-1,"crop_y":-1,"crop_w":-1,"crop_h":-1,
 "content_x":167,"content_y":115,"content_w":2109,"content_h":3448}
```

| 字段 | 含义 |
| --- | --- |
| `raw_w/h` | 原页像素尺寸（PDF 按 `--dpi` 渲染后的尺寸） |
| `pre_rotate`, `pre_w/h` | `--rotate` 预旋转角度与其画布尺寸 |
| `angle_deg`, `rotated` | 实际施加的纠斜角（未旋转时为 0） |
| `desk_w/h` | 纠斜后画布尺寸 |
| `crop_*` | 裁切框（layout 档不裁，为 -1） |
| `dst_w/h` | 输出图尺寸 |
| `content_*` | 输出图上的版心（内容区），判断页边距、栏位用 |
| `fill`, `dpi` | 旋转填充灰度、渲染 DPI |

整个管线**只有刚性变换**（旋转 + 平移），没有缩放。输出图上任意点 `(x, y)` 换回原页，分三步：

\[
\begin{aligned}
p_{desk} &= p_{out} + o_{crop} \\
p_{pre}  &= R(-a)\,(p_{desk} - c_{desk}) + c_{pre} \\
p_{raw}  &= R(-a_{pre})\,(p_{pre} - c_{pre}) + c_{raw}
\end{aligned}
\]

其中 \(R(\theta)=\begin{bmatrix}\cos\theta & -\sin\theta\\ \sin\theta & \cos\theta\end{bmatrix}\)，屏幕坐标顺时针为正；\(c_{desk}, c_{pre}, c_{raw}\) 是三张画布的中心，\(o_{crop}\) 是裁切偏移（未裁为 0）。

实际用工具，不用自己推：

```bash
# boxes.csv 就是 OCR 给的框：page,x,y,w,h（表头可留可去）
java -jar pagedesk.jar map --transform out/transform.jsonl --boxes boxes.csv
java -jar pagedesk.jar map --transform out/transform.jsonl --boxes - --points   # 从 stdin 读，并输出 PDF 点坐标
```

`--points` 会把像素按 `px * 72 / dpi` 换成 PDF 点，方便直接塞进 PDF 上的坐标标注。

映射数学有硬校验：自检里放一个已知位置的黑方块，倾斜 → 过管线 → 在输出图里找回来 → 映射回原页，两条路径（不裁 / 裁边）偏差都是 **0.85 px**。

## 纠斜判据

不是"算出角度就转"，每个角度都带可信度，只有三个条件同时满足才动手：

- `confidence = 峰值/粗扫均值 ≥ 3.0`（角度方向上有没有明显峰）
- `peakPerInk = 峰值/墨迹点数 ≥ 1.1`（峰是不是真由文字撑起来的，不是纹理噪声）
- 峰不落在搜索范围边缘

另有 `MIN_ROTATE_ANGLE=0.15°`，小于这个角度不值得重采样——**不重采样就不模糊**，这对版面还原是净收益。整页插图的实测 `peakPerInk` 只有 0.69，会被判不可靠直接放弃。

实现要点：4 倍降采样 → Otsu 二值化（仅估计用）→ 去页边 → 对候选角度做**垂直小数权重剪切**（不是整页旋转）→ 行投影差分平方和取最大 → 粗扫后细化到 1/20 度。

**剪切必须用小数权重插值。** 最初用最近邻取整，会在 0° 制造假峰，纹理页的峰/均比反超文字页（实测 4.58 vs 3.62），整条判据失效。

## 输入形态与坑

真实扫描件不会只有"干净的 PDF"。这些情况都单独处理过：

| 输入 | 行为 |
| --- | --- |
| 普通 PDF | PDFBox 按 `--dpi` 灰度渲染，遵守页内 `/Rotate` |
| 加密 PDF | 不给密码时明确提示并退出 2；`--password` 后可正常处理 |
| 手机拍的 JPEG/TIFF | 读 EXIF Orientation（2~8）自动摆正。ImageIO 读像素时**不会**应用它，不处理就是躺倒的页 |
| 16 位灰度 TIFF/PNG | 取高字节，不走 `getRGB`——否则线性灰被转成 sRGB，中间调会被抬亮 |
| 彩色扫描 | 按亮度权重转灰。彩色图表会丢颜色，OCR 场景可接受 |
| 损坏/不支持的文件 | 该页记失败、其余页继续；结尾列出失败页 |
| 空白页 | 默认照常输出；`--skip-blank` 直接跳过，省 OCR 时间 |
| 长文档中断 | 重跑加 `--skip-existing`，已产出的页不再重复计算 |

跑完会在结尾打印两份清单：

```
需要复核的页（2）：
  1_page_p0001 — 含照片(6%),跳过压平
  2_skewed_p0002 — 含照片(10%),跳过压平
```

只收录"结果被降级"的页（纠斜判不准、含照片未压平）。"角度可忽略"属正常情况，不进清单——否则整本书每页都被标一遍，等于没有清单。

## 已知限制

- 整页插图不纠斜（判据主动放弃，属设计选择）。
- 含照片的页不压平（`photoRatio > 3%` 即跳过），书页底色保留原始灰度。强行统一底色用 `--preset text`，代价是照片被洗掉。
- 只处理灰度，彩色插图会转灰。要保色不要用这个工具。
- 不做去装订线、不做镜头畸变校正、不做书页弯曲展平。
- 旋转是刚性变换，插值会让字迹轻微软化；角度 <0.15° 不做旋转正是为了避开这一点。
- 不内置 OCR。它的定位是 OCR 的前置工序，出图后交给 Folio-OCR 或 VineFolio。

## 自检

```bash
mvn -B test-compile package
java -cp "target/pagedesk.jar;target/test-classes" io.github.IronPlumeInk.pagedesk.SelfCheck
```

`SelfCheck` 生成 A4@300dpi 合成样张（中文文字行 + 可选渐变"照片"块 + 左暗右亮照明梯度 + 装订阴影 + 可控噪点），断言六件事：角度误差 <0.3°、可信度达标、纯照片页主动放弃、校正后残余倾斜 <0.2°、坐标往返偏差 <3px、版心落在页内且不等于整页。样张写到 `build/selfcheck/`。

当前实测：

| 用例 | 真值 | 估计 | 误差 | 峰/点 |
| --- | --- | --- | --- | --- |
| 常规文字页 | +3.70° | -3.75° | 0.05° | 3.77 |
| 强噪点（±26） | -2.00° | +2.00° | 0.00° | 3.83 |
| 稀疏（7 行） | +1.20° | -1.15° | 0.05° | 1.54 |
| 整页插图 | — | 放弃 | — | 0.69 |
| 坐标往返（不裁 / 裁边） | — | 偏差 0.85 px | — | — |
| 版心检测 | — | 1035×3503 / 2480×3508 | — | — |
| EXIF 方向 2~8 | — | 四角标记落点全对 | — | — |
| EXIF APP1 解析 | 6 | 6 | — | — |

`MakeTestPdf` 把样张包成 A4 PDF，用来验证 PDF 渲染链路。

## 构建

需要 JDK 21+ 和 Maven。依赖只有 PDFBox 3.0.4 和 picocli，shade 打成 fat jar。

```bash
mvn -B package
java -jar target/pagedesk.jar --help
```
