# PageDesk

扫描件/PDF/CBZ 逐页转图 + 自动扶正，目标是给 OCR 准备一张**版面可还原、字不吃掉**的灰度页图。

输入不挑格式：PDF、单图、多页 TIFF、CBZ/ZIP 漫画包、整个图片目录，都走同一条管线；PDF 自带文字层的页会顺手把文字和逐行外框导出来（`text.jsonl`），不必再 OCR 一遍。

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

# 摊开扫描的书：自动拆成单页，日漫从右往左
java -jar pagedesk.jar -i scan.pdf -o out --split-spread rl

# 处理完回写成一个 PDF（页尺寸与原页一致），直接喂 OCRmyPDF/PaddleOCR
java -jar pagedesk.jar -i book.pdf -o out --to-pdf

# 双页拆分 + 回写 PDF：一本书的完整链路
java -jar pagedesk.jar -i scan.pdf -o out --split-spread auto --to-pdf --dpi 400

# 漫画/CBZ：包内图片按自然序展开成页（p2 排在 p10 前面）
java -jar pagedesk.jar -i vol01.cbz -o out

# CBR（RAR 包）与 CB7（7z 包）一样能直接吃
java -jar pagedesk.jar -i vol02.cbr -o out
java -jar pagedesk.jar -i vol03.cb7 -o out

# 多页 TIFF（扫描仪常给这种）：一个文件里几帧就是几页
java -jar pagedesk.jar -i scan_multi.tif -o out

# 一整个素材目录（可含子目录），顺带把里面的 PDF 也展开
java -jar pagedesk.jar -i D:\scans\book1 -o out -r
```

输入可以是 PDF、单张图片、多页 TIFF/GIF、CBZ/ZIP，或一个目录（里面混着图片和 PDF 也行）。输出命名 `<原名>_p0001.png`（双页拆开后是 `_p0001_1.png` / `_p0001_2.png`），逐页处理写完即释放，不缓存历史页，长文档不会 OOM。

内存峰值约等于"单页 3~4 份灰度图"。压平去背景原本要额外一份整页背景图，现在改成按行流式插值（只留一条横向查找表 + 稀疏的粗网格），600dpi A4 每页省约 70MB。

### 参数

| 参数 | 默认 | 说明 |
| --- | --- | --- |
| `-i, --input` | 必填 | PDF / 图片 / 多页 TIFF / CBZ / ZIP / 目录 |
| `-o, --output` | `out` | 输出目录 |
| `-r, --recursive` | 关 | 输入是目录时连子目录一起扫 |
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
| `--no-text-layer` | 关 | 不导出 PDF 自带文字层（默认写 `text.jsonl`） |
| `--split-spread` | `auto` | 双页摊开自动拆分：`auto` / `off` / `lr`（左先）/ `rl`（右先，日漫） |
| `--to-pdf` | 关 | 把页图打包回 PDF（`--to-pdf` 即自动命名，也可跟路径） |
| `--pdf-lossless` | 关 | PDF 内嵌无损 Flate，默认 JPEG |
| `--metrics` | 关 | 写 metrics.csv |
| `--quiet` | 关 | 只报错误 |

退出码：`0` 全部成功，`1` 有页失败，`2` 参数或输入有致命问题（文件不存在、PDF 加锁、密码错等）。

## 输入：五种来源，一条管线

`Sources` 把各种输入统一拆成"一页 + 它的来源信息"，后面的纠斜/压平/拆分不关心它从哪来。

| 来源 | 怎么展开 | 页号与命名 |
| --- | --- | --- |
| PDF | PDFBox 按 `--dpi` 灰度渲染，遵守页内 `/Rotate`；`--first-page`/`--last-page` 限范围 | 真实页号，`<原名>_p0001.png` |
| 单图 | 按帧数展开（多帧 GIF 也一样） | 单帧：`<原名>_p0001.png` |
| 多页 TIFF | 一个文件 N 帧 = N 页，**逐帧流出**，不把整本攒进内存 | 帧号 1..N |
| CBZ / ZIP | 包内图片按文件名**自然序**展开，跳过非图片条目 | 顺序号 1..N，原名取包名 |
| CBR / RAR | junrar 解包（RAR4/RAR5 均可读，多卷与加密不支持） | 同上 |
| CB7 / 7z | commons-compress 顺序读条目（7z 自身按名字存放，顺序即自然序） | 同上 |
| 目录 | 目录内文件按**自然序**排列，可含图片与 PDF，`-r` 递归 | 单帧图片用目录内序号 |

解码器不再只有 JDK 自带的那几个：`imageio-jpeg`/`imageio-tiff`/`imageio-webp`（TwelveMonkeys）补上了 **CMYK JPEG、12 位 JPEG、WebP**，所以"印刷品扫描件"这类以前直接报 `Unsupported Image Type` 的图现在能读。找解码器时是**依次试所有注册的 reader**，不是拿第一个就用——CMYK 图恰好是 JDK 的 reader 先被选中、然后抛异常，不逐个重试就永远读不到。

两条排序规则都是**自然序**而非字典序：`page2` 必须排在 `page10` 前面，否则扫描件（page1..page300）的页序会整体错乱，OCR 拼出来的书就是乱的。

目录里混进不认识的格式不会中断整批：记一条警告、继续下一个文件，结尾列进"失败的页"。单张坏图（CMYK JPEG、截断的文件）同理。

## PDF 已有文字层的页

一本书常常是"前半本原生排版、后半本扫描"。原生页面的字是矢量的，纠斜对它没有意义（倾斜恒为 0），但它的文字可以直接拿来用。

- 页里非空白字符 ≥ 20 即认为有文字层，按行导出到 `text.jsonl`，一页每行一条，坐标是 **PDF 页面空间的点**（左上原点，y 向下），与输出图无关——所以裁边、纠斜都不会让它错位。
- 这类页**不参与空白页判断**：矢量文字渲染出来"墨迹"只有 0.1%，按 0.4% 阈值会被误判成空白页扔掉。
- 也不进复核清单（"纠斜跳过(置信度不足)"对它是噪音），备注写成 `已有文字层`。

```json
{"page":"6_native_p0001","page_no":1,"line":1,"x0":72.00,"y0":114.95,"x1":180.05,"y1":121.89,"text":"Hello layout line one"}
```

注意这层文字**可能来自这本书上一次的 OCR**（扫描件常带旧文字层）。所以这里只做"有什么就导出什么"，是否可信由下游决定；图像侧的纠斜照常执行，不影响文字层坐标。

## 处理顺序

纠斜 → 统计 → 裁边（默认不做）→ 压平 → （可选）中值 → （可选）USM。

和 OCRmyPDF 的顺序一致（先转正再清底），因为倾斜状态下算出来的行列边界是不准的。

## 把 OCR 框映射回原页

layout 档每页写一行 `transform.jsonl`，所有坐标都是"哪一级画布"的尺寸，缺一个都对不上：

```json
{"page":2,"sub":1,"file":"book","out":"book_p0002.png",
 "raw_w":2479,"raw_h":3508,"pre_rotate":0.00,"pre_w":2479,"pre_h":3508,
 "angle_deg":-4.00,"rotated":true,"desk_w":2718,"desk_h":3673,
 "dst_w":2718,"dst_h":3673,"fill":255,"dpi":300,"blur":412.6,
 "crop_x":-1,"crop_y":-1,"crop_w":-1,"crop_h":-1,
 "content_x":167,"content_y":115,"content_w":2109,"content_h":3448}
```

| 字段 | 含义 |
| --- | --- |
| `page`, `sub` | 页号；双页拆开时 `sub` 为 1/2，否则恒为 1 |
| `raw_w/h` | 原页像素尺寸（PDF 按 `--dpi` 渲染后的尺寸） |
| `pre_rotate`, `pre_w/h` | `--rotate` 预旋转角度与其画布尺寸 |
| `angle_deg`, `rotated` | 实际施加的纠斜角（未旋转时为 0） |
| `desk_w/h` | 纠斜后画布尺寸 |
| `crop_*` | 该片在纠斜画布上的取图框（不裁、不拆时为 -1） |
| `dst_w/h` | 输出图尺寸 |
| `content_*` | 输出图上的版心（内容区），判断页边距、栏位用 |
| `fill`, `dpi` | 旋转填充灰度、渲染 DPI（图片输入按 300 折算） |
| `blur` | 拉普拉斯方差，<20 提示可能失焦 |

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
# boxes.csv：page,x,y,w,h；双页拆开的页用 6 列 page,sub,x,y,w,h（表头可留可去）
java -jar pagedesk.jar map --transform out/transform.jsonl --boxes boxes.csv
java -jar pagedesk.jar map --transform out/transform.jsonl --boxes - --points   # 从 stdin 读，并输出 PDF 点坐标
```

`--points` 会把像素按 `px * 72 / dpi` 换成 PDF 点，方便直接塞进 PDF 上的坐标标注。

映射数学有硬校验：自检里放一个已知位置的黑方块，倾斜 → 过管线 → 在输出图里找回来 → 映射回原页，两条路径（不裁 / 裁边）偏差都是 **0.85 px**。

## 双页摊开：拆还是不拆

摊开扫的书，一页图里有左右两页。不拆就交给 OCR，它会当成"两栏正文"，左右两页的行被交错着读出来。默认 `--split-spread auto` 会自动判断。

判断同时看两个信号，因为装订处的样子不止一种：

- **白缝**：书被压平，缝里是白纸 → 该列墨迹量远低于两侧文字列。
- **阴影缝**：书页翘起，缝里是一条暗带 → 该列的纸面亮度（列内 95 分位）远低于两侧。

单看任何一个都会误判（只看墨迹，阴影缝被当成"有内容"；只看亮度，跨页整幅插图被当成缝），所以叠了几道硬约束：

| 约束 | 挡住的误判 |
| --- | --- |
| 页面宽高比 ≥ 1.15 | 竖版单页根本不用判断 |
| 缝必须在页宽 32%~68% | 页边空白不当下刀处 |
| 缝左右各 6% 必须是纸 | 跨页整幅插图 |
| 缝的宽度 ≤ 页宽 18% | "文字没排到页边"留下的大片空白（在里面下刀会切掉半页字） |
| 两半各自墨迹 ≥ 2%，且都有 ≥20% 的"整行全白" | 插图、纯色页（文字页才有行距） |

输出命名 `<原名>_p0001_1.png` / `_2.png`，`--split-spread rl` 时 `_1` 是右半（日漫、竖排古籍的阅读顺序）。两半各自有独立的 `transform.jsonl` 记录（`sub=1/2`），坐标仍能映射回整页原图。

阴影缝那条暗带会整段从两半边缘削掉——它是横跨全高的均匀暗列，留着会被 OCR 读成噪点内容。白缝只是白，不削，保留页边距。

判不准就不切，并把原因写进控制台（`疑似双页未切(...)`）。**错切比不切更毁版面**，所以阈值一律偏保守。

## 回写 PDF

`--to-pdf` 把处理后的页图重新装成 PDF：一页一张图，图铺满整页。

- 输入是 PDF 且没裁边：页尺寸沿用**原页 MediaBox 的物理尺寸**（点），所以页码位置、页边距和原书一致。
- 裁过边（`--profile scan`）或输入是图片：页尺寸 = 图像像素 × 72/dpi，即"看到多少就是多少"。
- 双页拆开后：两页按各自宽度比例分配原页宽度，合起来仍等于原页宽（实测 A4 摊开 841.9pt 拆成 386.4 + 455.5）。

默认内嵌 JPEG（`-q` 控制质量，OCR 足够，体积小一个数量级）；`--pdf-lossless` 走 Flate 无损。

一个真实的限制：PDFBox 会把已编码的图像流留在内存里直到 `save()`，页数特别多（几百页 600dpi）时内存会跟着涨。真要跑超长文档，先出图、需要时再单独打包。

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
| 多页 TIFF | 逐帧展开为多页；EXIF 只读一次、应用到每一帧 |
| 16 位灰度 TIFF/PNG | 取高字节，不走 `getRGB`——否则线性灰被转成 sRGB，中间调会被抬亮 |
| 彩色扫描 | 按亮度权重转灰。彩色图表会丢颜色，OCR 场景可接受 |
| CBZ/ZIP | 直接当页流处理，不用先解压到磁盘 |
| CBR/RAR、CB7/7z | 同样直接读包；加密包给明确提示 |
| CMYK / 12 位 JPEG | 走 TwelveMonkeys 解码器（JDK 自带的会抛 `Unsupported Image Type`） |
| WebP | TwelveMonkeys 解码器，单帧 |
| 损坏/不支持的文件 | 该页记失败、其余页继续；结尾列出失败页 |
| 空白页 | 默认照常输出；`--skip-blank` 直接跳过，省 OCR 时间 |
| 长文档中断 | 重跑加 `--skip-existing`，已产出的页不再重复计算 |

明确**不支持**的格式不会静默失败，而是给下一步动作：

| 格式 | 提示 |
| --- | --- |
| HEIC / AVIF | 需要 libheif 系解码器，请先用工具转 JPG/PNG（iPhone 原图常见） |
| JPEG2000（jp2/jpx） | 未内置解码器，转 TIFF/PNG |
| DjVu | 用 ddjvu 或在线工具导出 PDF/TIFF |
| EPUB | 文字型容器，不是扫描页；图册版解包后按图片目录处理 |
| docx/pptx/xlsx | 先导出成 PDF 再处理 |

跑完会在结尾打印两份清单：

```
需要复核的页（2）：
  1_page_p0001 — 含照片(6%),跳过压平
  2_skewed_p0002 — 可能失焦(清晰度 7)
```

只收录"结果被降级"的页：纠斜判不准、含照片未压平、可能失焦。"角度可忽略""疑似双页未切"属正常判断，不进清单——否则整本书每页都被标一遍，等于没有清单。

## 已知限制

- 整页插图不纠斜（判据主动放弃，属设计选择）。
- 含照片的页不压平（`photoRatio > 3%` 即跳过），书页底色保留原始灰度。强行统一底色用 `--preset text`，代价是照片被洗掉。
- 只处理灰度，彩色插图会转灰。要保色不要用这个工具。
- 双页拆分是启发式的：书页弯曲严重、两页文字都压进缝里、缝被手写批注盖住时会判不出来（此时不切并提示原因）。真要做投影/弯曲展平，需要逐行拟合的 dewarp，不在本工具范围。
- 回写 PDF 时图像流常驻内存，几百页 600dpi 的文档要留意堆大小。
- 旋转是刚性变换，插值会让字迹轻微软化；角度 <0.15° 不做旋转正是为了避开这一点。
- 不内置 OCR。它的定位是 OCR 的前置工序，出图后交给 Folio-OCR 或 VineFolio，或直接把 `--to-pdf` 的结果喂 OCRmyPDF。
- `text.jsonl` 只导出现有文字层，不做可信度判断，也不重建阅读顺序（按 PDF 里的内容流/位置排序给出行序，跨栏双栏仍可能交叠）。
- CBR/RAR、CB7/7z 已能直接读；但 RAR 加密包、多卷 RAR、7z 加密包会被拒绝并提示先解压。
- HEIC/AVIF、JPEG2000、DjVu 仍需要外部解码器，本工具只给提示不给转换；批量转格式请在上游做一次。
- CMYK/12 位 JPEG 的解码链路已接上 TwelveMonkeys，但本机没有 CMYK 样张，**未做像素级验收**；第一次遇到这类文件建议抽查一张。

## 自检

```bash
mvn -B test-compile package
java -cp "target/pagedesk.jar;target/test-classes" io.github.IronPlumeInk.pagedesk.SelfCheck
```

`SelfCheck` 生成 A4@300dpi 合成样张（中文文字行 + 可选渐变"照片"块 + 左暗右亮照明梯度 + 装订阴影 + 可控噪点），断言：角度误差 <0.3°、可信度达标、纯照片页主动放弃、校正后残余倾斜 <0.2°、坐标往返偏差 <3px、版心落在页内且不等于整页、EXIF 2~8 落点、双页拆分的四种版面、清晰度判据、PDF 打包页尺寸、拆分坐标偏移。样张写到 `build/selfcheck/`。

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
| 双页拆分（白缝 / 阴影缝 / 单栏 / 插图） | — | 切/切/不切/不切，切线在 0.40~0.60 | — | — |
| 拆分坐标映射 | — | 右半偏移换算偏差 0.00 px | — | — |
| 目录自然序 | page1/page2/page10 | 顺序 page1,page2,page10，1 条警告 | — | — |
| 多页 TIFF | 3 帧 | p1/p2/p3 | — | — |
| CBZ | — | 包内 p10/p1/p2 排成 p1/p2/p3 | — | — |
| CB7/7z | — | 2 页 p1/p2 | — | — |
| 已有文字层 | 2 行 | 首行 x0=72.0，y=115~122 | — | — |
| 清晰度判据 | — | 清晰 1263 / 失焦 1.1，阈值 20 | — | — |
| PDF 打包 | — | 3 页，横版页 842×595 pt | — | — |

共 19 项断言，全 PASS 才打印 `SELF-CHECK PASS`。

`MakeTestPdf` 把样张包成 A4 PDF，用来验证 PDF 渲染链路；`MakeSamples` 生成边界样张（EXIF=6 的 JPEG、16 位灰度 PNG、加密 PDF、含白缝/阴影缝/竖版的三页摊开 PDF）；`MakeInputs` 生成多格式样张（3 帧多页 TIFF、条目乱序的 CBZ、page1/page2/page10 目录 + 一个假 `.webp`）；`PdfProbe` 读回 PDF 打印每页物理尺寸，用来核对回写结果。

## 构建

需要 JDK 21+ 和 Maven。依赖：

| 依赖 | 用途 |
| --- | --- |
| PDFBox 3.0.4 | PDF 读取与渲染、文字层、回写 PDF |
| picocli 4.7.6 | 命令行 |
| TwelveMonkeys ImageIO 3.12（jpeg / tiff / webp） | CMYK/12bit JPEG、TIFF 变体、WebP 解码 |
| commons-compress 1.27 + xz 1.10 | 7z / CB7 |
| junrar 7.5.5 | CBR / RAR |

shade 打成 fat jar（约 7.5MB）。**必须带 `ServicesResourceTransformer`**：ImageIO 解码器靠 `META-INF/services` 注册，不合并服务描述符，打出来的 jar 里解码器会全部消失，CMYK/WebP 又回到读不了。

```bash
mvn -B package
java -jar target/pagedesk.jar --help
```
