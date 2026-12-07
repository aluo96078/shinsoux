# scripts/stress-epub：極端 EPUB 壓力測試檔生成器

對應 `docs/architecture/0012-extreme-epub-stress-test-plan.md` 的 §3（Python 這一半）、§8.3、§8.4。
只放程式碼；**產出一律寫到 `/tmp/shinsou-stress/out/`，不進 repo**。2 GiB、5 GiB 與 heap 門檻測試由 Kotlin 的 `ExtremeEpubSource` 負責，這裡不產生。

## 環境（不動系統 Python）

```sh
mkdir -p /tmp/shinsou-stress/{tools,out}
python3 -m venv /tmp/shinsou-stress/venv
/tmp/shinsou-stress/venv/bin/pip install pillow            # 開發時用 13.0.0
# EPUBCheck 5.1.0（需要本機 java）
cd /tmp/shinsou-stress/tools && mkdir -p epubcheck-dl && cd epubcheck-dl \
  && curl -sL -o epubcheck.zip https://github.com/w3c/epubcheck/releases/download/v5.1.0/epubcheck-5.1.0.zip \
  && unzip -q epubcheck.zip -d ..                           # 得到 /tmp/shinsou-stress/tools/epubcheck-5.1.0/epubcheck.jar
```

## 執行

一律用隔離模式（`-I`）；入口自己把腳本目錄加進 `sys.path`。

```sh
PY=/tmp/shinsou-stress/venv/bin/python
cd <repo>

# 產生全部（約 3 GB、數分鐘；Mac 磁碟吃緊時請分批）
$PY -I scripts/stress-epub/stress_epub.py gen --check

# 只產生部分；--check 在產生後立刻跑 EPUBCheck（malformed 不檢查）
$PY -I scripts/stress-epub/stress_epub.py gen --only image-webtoon,table-complex --check

# 之後單獨跑 EPUBCheck（大檔給足 heap）
$PY -I scripts/stress-epub/stress_epub.py check --only image-heavy --xmx 6g

# 檢查封存檔限制（entry 數、中央目錄、壓縮比、XML 4 MiB、單文件 32 MiB）與圖片尺寸抽樣
$PY -I scripts/stress-epub/inspect_epub.py /tmp/shinsou-stress/out/image-webtoon.epub
```

常用選項：

| 選項 | 說明 |
|---|---|
| `--out DIR` | 輸出目錄，預設 `/tmp/shinsou-stress/out` |
| `--only a,b` | `image-webtoon`、`image-resolution`、`table-complex`、`table-heavy`、`image-heavy`、`mixed-1gb`、`malformed` |
| `--scale F` | 縮放 `image-heavy` 的 PERF-01 小圖與 IMG-01 最少張數（1.0 = 規格） |
| `--target-mb k=v,...` | 覆寫目標大小，例如 `image-heavy=200,mixed-1gb=100`（容量不足時用） |
| `--check` / `--xmx` / `--timeout` | EPUBCheck 與其 heap、逾時 |

## 檔案

| 檔案 | 內容 |
|---|---|
| `stress_epub.py` | CLI 入口；寫 `manifest.json`、`SHA256SUMS`；呼叫 EPUBCheck |
| `common.py` | 串流 `Book` 寫入器（逐 entry 寫 ZIP；`mimetype` 第一個且 STORED；圖片 STORED、XHTML/CSS/XML DEFLATE）、合成散文 `Synth`、案例登錄 |
| `imgs.py` | 帶標籤（案例 ID、解析度、格式、方向、座標刻度）的幾何圖樣加顆粒；JPEG/PNG/GIF/WebP/SVG、EXIF 1–8、CMYK、16-bit、手寫 Adam7 交錯 PNG、像素炸彈 |
| `tables.py` | TBL-01～24 的表格產生器（合併儲存格用佔用矩陣，保證不重疊） |
| `books_img.py` | `image-webtoon`、`image-heavy`、`image-resolution` |
| `books_tbl.py` | `table-complex`、`table-heavy` |
| `books_mixed.py` | `mixed-1gb` |
| `malformed.py` | `malformed/ERR-01…ERR-20`，每份只有一種異常 |
| `inspect_epub.py` | 封存檔限制與圖片抽樣檢查 |

## 設計重點

- **決定性**：沒有全域亂數。每張圖、每段文字的 seed 由字串 ID 的 SHA-256 取得（`imgs.seed_of`），同一版生成器與 Pillow 重跑得到位元組相同的檔案（`SHA256SUMS` 可核對）。`ZipInfo` 時間固定為 2026-01-01。
- **記憶體不隨檔案大小成長**：圖片逐張產生、`writestr` 寫入後丟棄；只保留 manifest、spine、TOC 的中繼資料。最大的暫時記憶體是單張超大圖（1440x60000 約 260 MB、16K 約 400 MB RGB 緩衝）。像素炸彈 PNG 用 `zlib.compressobj` 逐列串流，不配置像素緩衝。
- **內容**：文字是合成散文（拉丁偽單字、繁中、簡中、日文假名＋漢字、韓文音節、阿拉伯字母隨機組合），不含任何真實書籍內容。圖片是漸層底圖＋隨機幾何形狀＋標籤文字（ID、`WxH`、格式、方向、座標刻度）＋顆粒；每張的形狀、色相、顆粒都不同（重複引用案例例外）。顆粒讓 JPEG 體積接近真實照片，單張 JPEG 另外控制在 32 MiB 以下（除了刻意超過的 `IMG-03 …-oversize`），以便把「像素上限」與「位元組上限」分開判斷。
- **目標大小**：`image-webtoon`、`image-heavy`、`image-resolution`、`table-heavy`、`mixed-1gb` 會持續加入有效內容（條漫切片、IMG-01 圖庫章、高解析圖、縮圖表格、卷）直到接近目標；`table-complex` 以結構複雜度為主，不灌水。
- **每個案例都在 TOC**：`nav.xhtml` 與 `toc.ncx` 都有；案例集合章（如 IMG-01 的 50 章）以第一章為第 1 層、其餘為第 2 層；`mixed-1gb` 是 卷 > 章 > 節 三層。
- **`manifest.json`**：`files[<檔名>]` 有 `bytes`、`sha256`、`entries`、`seconds`、`epubcheck`，與 `cases[]`。每個 case 有 `id`（GPT 版項目 ID 或 0012 的 A–G 編號）、`xhtml`（EPUB 內路徑）、`spec`、`defect_risk`，以及兩種模式各自的預期 `expected.rich` 與 `expected.layout`（`result` 為 `success`、`degrade`、`reject`、`success_or_degrade`、`success_or_reject`，`detail` 為依據，富文字依 0010 的子集與 0012 §2、§8.2 的上限）。
- **WebP**：EPUB 3.3 核心媒體類型包含 WebP，EPUBCheck 5.1.0 直接通過；`IMG-06` 仍以 `<picture>` 提供 PNG fallback，另有一個直接 `<img>` 引用 WebP 的對照。

## 正常檔與異常檔

- 正常檔（`image-*`、`table-*`、`mixed-1gb`）以 EPUB 3.3 通過 EPUBCheck 5.1.0，結果記在 `manifest.json` 的 `epubcheck`。
- `malformed/` 每份只引入一種異常，**不要求通過**；預期結果寫在各 case 的 `expected`。ERR-14 是把合法 EPUB 截斷到 60%（中央目錄遺失）；ERR-15 用 bzip2（method 12）；ERR-17 宣告 UTF-8 實為 cp932。

## 已知限制

- 沒有產生 >4 GiB（ZIP64）檔，也沒有 2 GiB 以上檔；那是 Kotlin 端的 `ExtremeEpubSource`。
- 其餘相容性檔（`text-layout`、`css-layout`、`font-heavy`、`fixed-layout`、`mixed-layout`、`large-spine`、`large-dom`、`baseline`、`image-formats`）尚未實作（§8.4 第 10 項）。
- 「預期渲染參考結果」（截圖）不在此生成器範圍；`manifest.json` 只提供判定預期。
