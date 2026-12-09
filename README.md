# PageDesk

扫描件/PDF 逐页转图 + 自动扶正 + 可干净底色的命令行工具，目标是给 OCR 前端准备「正、清、不过火」的页面图。

这是旧项目 `Java-PDF-Scanner-Enhancer` 的重做版。旧版依赖 JDK 24 + 硬编码路径的 OpenCV dll，本机跑不起来，且纠斜算法把角度量化成 0/±90/180，实际完全没有纠斜效果。新版只用纯 Java 实现算子，单 jar 可跑。

## 为什么这么做（调研依据）

- **纠斜用投影法，不用 Hough。** Leptonica 官方文档只推荐一种方法：Postl 的 *variance of differential line sums*（行投影差分平方和最大化），OCRmyPDF 的 `--deskew` 用的就是它。历史文档测试集上标准 Hough 平均误差约 5.2°，投影法约 0.3°。
- **不预先二值化。** Tesseract 内部会用 Otsu/Sauvola 自行二值化，外部强行二值化在光照不均时反而更差；OCR 最佳输入是 300 DPI 以上的灰度。
- **不逐块"保护照片"再压平。** 试过，按亮度阈值分块会把灰纸文字块误标成照片，输出一片灰色阶梯方块。现在的策略是页级判断：整页像照片就整页跳过压平，宁可留灰度也不毁内容。
- **不用 OpenCV / javacv。** 旧项目的 `System.load` 硬编码 dll 路径就是崩在这里，而且 javacv 全家桶约 1GB 依赖只为几个算子。灰度管线手写即可，jar 4.2 MB。

## 用法

```bash
java -jar pagedesk.jar -i input.pdf -o out
java -jar pagedesk.jar -i scans/ -o out --dpi 300 -f png
java -jar pagedesk.jar -i page.jpg -o out --sharpen 0.8 --despeckle
```

输入可以是 PDF、单张图片，或一个目录（图片逐个处理，PDF 展开成页）。输出命名 `<原名>_p0001.png`，逐页处理写完即释放，不缓存历史页，长文档不会 OOM。

### 参数

| 参数 | 默认 | 说明 |
| --- | --- | --- |
| `-i, --input` | 必填 | PDF / 图片 / 目录 |
| `-o, --output` | `out` | 输出目录 |
| `--dpi` | 300 | PDF 渲染分辨率。OCR 首选 300，再高只是变慢 |
| `--max-angle` | 10 | 纠斜搜索范围（度） |
| `--no-deskew` | — | 关闭纠斜 |
| `--no-crop` | — | 关闭自动裁白边 |
| `--no-clean` | — | 关闭压平（保留原始灰度底） |
| `--despeckle` | 关 | 3×3 中值去孤立噪点，只对非照片页生效 |
| `--sharpen` | 0.5 | USM 强度，0 关闭 |
| `--preset` | auto | auto / text / photo |
| `-f, --format` | png | png / jpg |
| `-q, --quality` | 0.9 | JPEG 质量 |
| `--first-page` / `--last-page` | 全部 | 只处理部分页 |
| `--rotate` | 0 | 整册预旋转（0/90/180/270），处理横放扫描 |
| `--metrics` | 关 | 写 metrics.csv |
| `--quiet` | 关 | 只报错误 |

### 处理顺序

纠斜 → 统计 → 预设 → 裁边 → 压平 → （可选）中值 → USM。

和 OCRmyPDF 的顺序一致（先转正再清底），因为倾斜状态下算出来的行列投影边界是不准的。

## 纠斜判据

不是"算出角度就转"，每个角度都带可信度，只有三个条件同时满足才动手：

- `confidence = 峰值/粗扫均值 ≥ 3.0`（角度方向上有没有明显峰）
- `peakPerInk = 峰值/墨迹点数 ≥ 1.1`（峰是不是真由文字撑起来的，不是纹理噪声）
- 峰不落在搜索范围边缘

另有 `MIN_ROTATE_ANGLE=0.15°`，小于这个角度不值得重采样。整页插图的实测 `peakPerInk` 只有 0.69，会被判不可靠直接放弃——这比"硬转 3°"安全。

实现要点：4 倍降采样 → Otsu 二值化 → 去页边 → 对候选角度做**垂直小数权重剪切**（不是整页旋转）→ 行投影差分平方和取最大 → 粗扫后细化到 1/20 度。

**剪切必须用小数权重插值。** 最初用最近邻取整，会在 0° 制造假峰，纹理页的峰/均比反超文字页（实测 4.58 vs 3.62），整条判据失效。

## 已知限制

- 整页插图不纠斜（判据主动放弃，属设计选择）。
- 含照片的页不压平（`photoRatio > 3%` 即跳过），书页底色会保留原始灰度。想强行统一底色用 `--preset text` 并接受照片被洗的风险。
- 只处理灰度。彩色插图会被转成灰度，需要保色的场景不要用这个工具。
- 不做去装订线、不做镜头畸变校正、不做书页弯曲展平。
- 不内置 OCR。它的定位是 OCR 的前置工序，出图后交给 Folio-OCR 或 VineFolio。

## 自检

```bash
mvn -B test-compile package
java -cp "target/pagedesk.jar;target/test-classes" io.github.IronPlumeInk.pagedesk.SelfCheck
```

`SelfCheck` 生成 A4@300dpi 合成样张（中文文字行 + 可选渐变"照片"块 + 左暗右亮照明梯度 + 装订阴影 + 可控噪点），断言四件事：角度误差 <0.3°、可信度达标、纯照片页主动放弃、校正后残余倾斜 <0.2°。样张写到 `build/selfcheck/`。

当前实测：

| 用例 | 真值 | 估计 | 误差 | 峰/点 |
| --- | --- | --- | --- | --- |
| 常规文字页 | +3.70° | -3.75° | 0.05° | 3.77 |
| 强噪点（±26） | -2.00° | +2.00° | 0.00° | 3.83 |
| 稀疏（7 行） | +1.20° | -1.15° | 0.05° | 1.54 |
| 整页插图 | — | 放弃 | — | 0.69 |

`MakeTestPdf` 把样张包成 A4 PDF，用来验证 PDF 渲染链路。

## 构建

需要 JDK 21+ 和 Maven。依赖只有 PDFBox 3.0.4 和 picocli，shade 打成 fat jar。

```bash
mvn -B package
java -jar target/pagedesk.jar --help
```
