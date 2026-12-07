# 0013 真實小說匯入與章節切分結果報告

日期：2026-11-27　分支：`feat/local-chapter-split`（工作樹含大量未提交變更，本次只新增測試與 gradle 環境變數轉發，**未改任何產品程式碼**）

## 1. 方法

- 新增 gated 桌面測試 `feature-reader/src/desktopTest/kotlin/dev/shinsou/kmp/local/RealBookBatchImportTest.kt`；環境變數 `SHINSOU_REAL_BOOKS_DIR` 未設定時為 no-op（一般 `desktopTest` 不受影響）。
  - 可選：`SHINSOU_REAL_BOOKS_OUT`（預設 `<dir>/../results`）、`SHINSOU_REAL_BOOKS_TAG`、`SHINSOU_REAL_BOOKS_LARGEST=n`、`SHINSOU_REAL_BOOKS_EXTENSIONS=zip,7z`。
  - `feature-reader/build.gradle.kts` 以 `providers.environmentVariablesPrefixedBy("SHINSOU_REAL_BOOKS_")` 加入 `inputs.property`（同 `SHINSOU_STRESS_*` 做法），避免 Gradle 快取。
- TXT：以真實 `LocalContentManager.importLocalDocuments` 匯入（`StressFileSource` 以檔案隨機讀取，與 app 相同），`chooseTextSplit` 取得 `LocalTextSplitQuestion`（偵測到的章節、起點、suspicions）並以預設計畫（`TextSplitEditor(question).view().plan()`）提交，再開啟首／末與 10 個隨機章節（`loadReaderChapter`）。
- EPUB：沿用 `ExtremeStressHarness.run`，各以「rich text」與「EPUB layout」匯入，抽樣開章，記錄堆積峰值。
- DOCX／ZIP／7z：以真實 import 路徑嘗試（ZIP 使用 `DesktopAppFileSystem` 真實檔案系統，與 `LocalZipImportTest` 相同）。
- 獨立啟發式：另以正規式（`第N章/話/回/集/節/卷/部/幕`、`Chapter N`、序章/終章/番外/外傳/後記/楔子…）計算標題行數，並比對「啟發式行但未被偵測成章節標題」的行，歸類原因（句號結尾、零寬空白、`Chapter N話`、前綴/包裝等）。
- 堆積：全部以 `SHINSOU_PERF_HEAP=512m`（raw 與 ext 各一輪）；另對最大的 TXT/ZIP/EPUB 以 `-Xmx128m` 抽測。
- 版權：書籍內容、章節標題樣本一律只在 `/tmp/shinsou-drive/results/`（`*-titles/`），本報告只含檔名、數字、規則名與錯誤原因。

## 2. 總覽

| 範圍 | 檔案數 | 結果 |
|---|---|---|
| raw TXT | 68 | 68 全部匯入成功（0 失敗、0 OOM、開章 0 失敗）；但至少 30 本（HUGE 旗標）的自動切分有問題（見第 4 節） |
| ext TXT（解壓內容） | 70 | 70 成功；其中 37 本與 raw 同名同大小、章數完全相同（決定性一致），33 本為 raw 沒有的版本（機翻／潤色／韓文原文） |
| EPUB | 10（raw）＋1（ext） | 9 本成功（rich 與 layout 兩種模式皆可開章、無例外）；1 本被拒（缺 `dc:identifier`，見 4.10），在 raw 與 ext 各出現一次 |
| DOCX | 1 | 拒絕：`Unsupported local file type` → 使用者看到「不支援的檔案類型：…」 |
| ZIP | 17 | 全部拒絕：內容是 TXT，匯入路徑只收 CBZ 圖片（見 4.11） |
| 7z | 3 | 全部拒絕：`Unsupported local file type` |

- 編碼：raw TXT 實測 64 本 UTF-8（其中 20 本 CRLF）與 4 本 UTF-16LE with BOM（其中 2 本 CRLF）；ext 另有 2 本 UTF-8 BOM；**未發現 Big5／GBK**。app 一律未觸發「編碼選擇」提問（`KeepImportedTextEncoding` 路徑未被呼叫）；全部正確解碼，無亂碼檢出（嚴格 UTF-8／UTF-16 解碼皆通過）。
- 效能：TXT 匯入 27 ms～6.7 s（512m；最大 19 MiB 檔 4.9 s，128m 為 8.2 s）；rich EPUB 0.15～2.2 s，取樣堆積峰值 ≤ 111 MB；layout EPUB 0.05～0.65 s。
- 128m 抽測：最大 5 個檔案（4 本 TXT＋1 個 ZIP）與最大 3 本 EPUB（2 本成功＋1 本既有的拒絕）全部與 512m 結果一致，無 OOM。
- 未能測試／限制：(a) 只在桌面 JVM 測，Android/iOS 的檔案選擇器、`ContentResolver` 讀取與真機記憶體未測；(b) 「提問後使用者互動編輯計畫」未模擬，一律採預設計畫；(c) TXT 的堆積峰值沒有取樣（僅 EPUB 有），TXT 只以 128m 通過與否判斷；(d) 啟發式「應有章數」為正規式估計，含誤報（如內文以「第一回合」「第一幕」開頭的句子），表中「旗標」以人工抽樣核對為準；(e) 未逐本人工核對全部 101 本不同內容的標題，下列「受影響檔案」中標明「已核對」者才是逐一看過原文結構者。

## 3. 全部檔案結果

旗標對照見第 4 節。章數為匯入後 app 內的章節列數；耗時為匯入＋開章抽樣的牆鐘時間。「自動規則」：`標題偵測` = 以標題行切分（＋前言＝首個標題前有文字）；`僅依大小切分` = 未偵測到任何標題，退回約 15,000 字一段；EPUB 欄為 app 採用的章節來源（DETECTOR＝文字偵測器、NAVIGATION＝EPUB 目錄）。

### 3.1 raw/（含 raw/備份/ 內的壓縮檔）

| 檔案 | 型別 | KiB | 編碼 | 結果 | 章數 | 自動規則 | 耗時 ms | 旗標 |
|---|---|---|---|---|---|---|---|---|
| (新)惡役只有死亡結局-人工(含外傳).txt | txt | 2,677 | UTF-8 | 成功 | 65 | 僅依大小切分（未偵測到標題） | 2651 | CHAPTER_UNIT,SIZE_ONLY |
| EPUB/千面-人工.epub | epub(rich) | 1,125 | - | 成功 | 200 | DETECTOR | 1624 | - |
| EPUB/千面-人工.epub | epub(layout) | 1,125 | - | 成功 | 18 | DETECTOR | 542 | - |
| EPUB/南宮世家的孫女歸來-人工.epub | epub(rich) | 1,198 | - | 成功 | 59 | DETECTOR | 397 | - |
| EPUB/南宮世家的孫女歸來-人工.epub | epub(layout) | 1,198 | - | 成功 | 16 | DETECTOR | 248 | - |
| EPUB/把頹廢文變成治癒文的辦法-人工_含外傳_.epub | epub(rich) | 671 | - | 成功 | 188 | DETECTOR | 864 | - |
| EPUB/把頹廢文變成治癒文的辦法-人工_含外傳_.epub | epub(layout) | 671 | - | 成功 | 11 | DETECTOR | 229 | - |
| EPUB/為了捧我推出道，我卻先出道了-人工_含外傳_.epub | epub(rich) | 2,444 | - | 成功 | 476 | DETECTOR | 2226 | - |
| EPUB/為了捧我推出道，我卻先出道了-人工_含外傳_.epub | epub(layout) | 2,444 | - | 成功 | 32 | DETECTOR | 646 | - |
| EPUB/順從的受孕-人工精潤_含外傳_.epub | epub(rich) | 175 | - | 成功 | 44 | DETECTOR | 194 | - |
| EPUB/順從的受孕-人工精潤_含外傳_.epub | epub(layout) | 175 | - | 成功 | 1 | DETECTOR | 48 | - |
| F 反派少女羞於被愛 人工 惡役少女覺得被愛很羞恥.txt | txt | 2,295 | UTF-8 | 成功 | 56 | 僅依大小切分（未偵測到標題） | 545 | PREFIXED,SIZE_ONLY |
| F 附身後竟為怪談 人工.txt | txt | 2,591 | UTF-8 | 成功 | 61 | 僅依大小切分（未偵測到標題） | 457 | SIZE_ONLY |
| Lv.99 黑焰公主 人工.docx | docx | 3,479 | - | 拒絕 | - | - | 912 | DOCX_UNSUPPORTED |
| Lv.99 黑焰公主 人工.txt | txt | 3,475 | UTF-8 | 成功 | 613 | 標題偵測＋前言 | 1766 | TINY_RUN_TOC,SEQ_SUSPICION |
| S級公務員獵人的辭職日誌_人工 公務員獵人S級的辭職日誌_公務員獵人S級的離職紀錄.txt | txt | 2,835 | UTF-8 | 成功 | 4 | 標題偵測＋前言 | 434 | CHAPTER_UNIT,HUGE |
| W 我和男主們被困在荒島上 人工.txt | txt | 2,037 | UTF-8 | 成功 | 291 | 標題偵測＋前言 | 751 | TINY_RUN_TOC,SEQ_SUSPICION |
| Z 詛咒性轉物語 人工.txt | txt | 3,802 | UTF-8+CRLF | 成功 | 348 | 標題偵測 | 1268 | - |
| s級獵人不想成為反派公女-人工(完結).txt | txt | 1,364 | UTF-8 | 成功 | 14 | 標題偵測＋前言 | 348 | PERIOD,HUGE |
| 世上最好的青梅竹馬/世上最好的青梅竹馬- 人工1329-1446 .txt | txt | 19,003 | UTF-8+CRLF | 成功 | 623 | 標題偵測 | 4904 | PERIOD,HUGE |
| 世上最好的青梅竹馬/參考用-潤色/青梅竹馬  ~1023.txt | txt | 1,632 | UTF-8 | 成功 | 2 | 標題偵測＋前言 | 83 | HUGE |
| 世上最好的青梅竹馬/參考用-潤色/青梅竹馬1-874潤色.txt | txt | 11,398 | UTF-8 | 成功 | 77 | 標題偵測＋前言 | 470 | PERIOD,PREFIXED,HUGE,LONG_TITLES |
| 伯爵家的神秘侍女-人工精潤(含外傳).txt | txt | 2,123 | UTF-8 | 成功 | 209 | 標題偵測＋前言 | 683 | - |
| 備份/EPUB/把頹廢文變成治癒文的辦法-人工_含外傳_.epub | epub(rich) | 671 | - | 成功 | 188 | DETECTOR | 813 | - |
| 備份/EPUB/把頹廢文變成治癒文的辦法-人工_含外傳_.epub | epub(layout) | 671 | - | 成功 | 11 | DETECTOR | 222 | - |
| 備份/EPUB/隨心而動-人工.epub | epub(rich) | 559 | - | 成功 | 2 | NAVIGATION | 154 | NAV_FEW_CHAPTERS |
| 備份/EPUB/隨心而動-人工.epub | epub(layout) | 559 | - | 成功 | 2 | NAVIGATION | 185 | - |
| 備份/EPUB/順從的受孕-人工精潤_含外傳_.epub | epub(rich) | 175 | - | 成功 | 44 | DETECTOR | 185 | - |
| 備份/EPUB/順從的受孕-人工精潤_含外傳_.epub | epub(layout) | 175 | - | 成功 | 1 | DETECTOR | 52 | - |
| 備份/S級獵人不想成為反派公主-20260523T114849Z-3-001.zip | zip | 1,675 | - | 拒絕 | - | - | 48 | ARCHIVE_UNSUPPORTED |
| 備份/txt/順從的受孕-人工精潤(含外傳).txt | txt | 381 | UTF-8+CRLF | 成功 | 44 | 標題偵測 | 156 | - |
| 備份/世上最好的青梅竹馬-20260523T114628Z-3-001.zip | zip | 12,566 | - | 拒絕 | - | - | 36 | ARCHIVE_UNSUPPORTED |
| 備份/伯爵家秘密的侍女-20260523T114851Z-3-001.zip | zip | 6,547 | - | 拒絕 | - | - | 29 | ARCHIVE_UNSUPPORTED |
| 備份/傳奇英雄是學院優等生-20260523T114057Z-3-001.zip | zip | 11,191 | - | 拒絕 | - | - | 34 | ARCHIVE_UNSUPPORTED |
| 備份/冬城的小囚犯-20260523T114620Z-3-001.zip | zip | 3,238 | - | 拒絕 | - | - | 24 | ARCHIVE_UNSUPPORTED |
| 備份/她是絕症皇帝的主治醫師-20260523T114408Z-3-001.zip | zip | 1,044 | - | 拒絕 | - | - | 20 | ARCHIVE_UNSUPPORTED |
| 備份/如何踏上主角的花路-20260523T113537Z-3-001.zip | zip | 3,194 | - | 拒絕 | - | - | 25 | ARCHIVE_UNSUPPORTED |
| 備份/小精靈是惡棍.7z | 7z | 1,237 | - | 拒絕 | - | - | 16 | ARCHIVE_UNSUPPORTED |
| 備份/我不喜歡鵲橋-20260523T114845Z-3-001.zip | zip | 1,601 | - | 拒絕 | - | - | 21 | ARCHIVE_UNSUPPORTED |
| 備份/我只是在享受最後時限-20260523T114616Z-3-001.zip | zip | 1,462 | - | 拒絕 | - | - | 20 | ARCHIVE_UNSUPPORTED |
| 備份/我和男主們被困在荒島上.7z | 7z | 1,321 | - | 拒絕 | - | - | 16 | ARCHIVE_UNSUPPORTED |
| 備份/我看了一場戲-20260523T114618Z-3-001.zip | zip | 2,990 | - | 拒絕 | - | - | 21 | ARCHIVE_UNSUPPORTED |
| 備份/暴君想要善良地生活-20260523T114614Z-3-001.zip | zip | 1,268 | - | 拒絕 | - | - | 19 | ARCHIVE_UNSUPPORTED |
| 備份/比起成為公主，侍女才是我的天職.7z | 7z | 862 | - | 拒絕 | - | - | 15 | ARCHIVE_UNSUPPORTED |
| 備份/獨佔小公女的寵愛-20260523T114635Z-3-001.zip | zip | 2,003 | - | 拒絕 | - | - | 24 | ARCHIVE_UNSUPPORTED |
| 備份/算命公女-20260526T145751Z-3-001.zip | zip | 3,436 | - | 拒絕 | - | - | 23 | ARCHIVE_UNSUPPORTED |
| 備份/請協助執行S級公務-20260523T114401Z-3-001.zip | zip | 2,163 | - | 拒絕 | - | - | 21 | ARCHIVE_UNSUPPORTED |
| 備份/還沒結婚離什麼婚啊，陛下-20260523T114859Z-3-001.zip | zip | 3,637 | - | 拒絕 | - | - | 27 | ARCHIVE_UNSUPPORTED |
| 備份/那個惡女執劍的理由-20260526T144811Z-3-001.zip | zip | 818 | - | 拒絕 | - | - | 19 | ARCHIVE_UNSUPPORTED |
| 備份/雖然不信鬼但靠驅魔為生-20260526T145337Z-3-001.zip | zip | 1,006 | - | 拒絕 | - | - | 18 | ARCHIVE_UNSUPPORTED |
| 傳奇英雄是學院優等生/傳奇學院是優等生-人工1-1162.txt | txt | 14,298 | UTF-8+CRLF | 成功 | 2203 | 標題偵測 | 6704 | BARE_AFTER_HEADING |
| 傳奇英雄是學院優等生/機翻+韓文/(新版).傳奇英雄是學院優等生1-429.txt | txt | 5,120 | UTF-8 | 成功 | 429 | 標題偵測 | 1676 | BARE_NUMBER_SCENES |
| 傳奇英雄是學院優等生/機翻+韓文/傳奇英雄是學院優等生..1-429.txt | txt | 4,686 | UTF-8 | 成功 | 430 | 標題偵測 | 1704 | BARE_NUMBER_SCENES |
| 傳奇英雄是學院優等生/機翻+韓文/韓文-傳奇英雄是學院優等生 전설급 영웅은 아카데미 우등생.txt | txt | 6,425 | UTF-8+CRLF | 成功 | 429 | 標題偵測 | 1790 | BARE_NUMBER_SCENES |
| 冬城小囚犯-人工第二版(含外傳)c.txt | txt | 1,879 | UTF-8 | 成功 | 6 | 標題偵測＋前言 | 423 | PREFIXED,HUGE |
| 占卜的公主-人工(含外傳) 1-350.txt | txt | 2,483 | UTF-8 | 成功 | 10 | 標題偵測＋前言 | 539 | HUGE |
| 執劍之花/執劍之花-人工(含外傳).txt | txt | 2,312 | UTF-8 | 成功 | 38 | 標題偵測＋前言 | 321 | HUGE,SEQ_SUSPICION |
| 執劍之花/執劍之花-人工第三版(含外傳).txt | txt | 2,255 | UTF-8 | 成功 | 18 | 標題偵測＋前言 | 313 | - |
| 執劍之花/執劍之花-人工第二版(含外傳).txt | txt | 2,167 | UTF-8 | 成功 | 451 | 標題偵測＋前言 | 1113 | TINY_RUN_TOC,SEQ_SUSPICION |
| 執劍之花/機翻+韓文/執劍之花-機翻.txt | txt | 2,103 | UTF-8 | 成功 | 3 | 標題偵測＋前言 | 262 | HUGE |
| 執劍之花/機翻+韓文/韓文-執劍之花 검을 든 꽃.txt | txt | 2,868 | UTF-8 | 成功 | 81 | 僅依大小切分（未偵測到標題） | 434 | SIZE_ONLY |
| 執劍之花/請先看我，小說多版本選擇.txt | txt | 0 | UTF-8+CRLF | 成功 | 1 | 未出切分問題（單章） | 27 | NO_QUESTION |
| 奇怪卻有效的惡女生活-人工精潤(含外傳).txt | txt | 1,688 | UTF-8+CRLF | 成功 | 3 | 標題偵測＋前言 | 290 | CHAPTER_UNIT,HUGE |
| 她是絕症皇帝的主治醫師-人工(含外傳).txt | txt | 1,273 | UTF-8+CRLF | 成功 | 153 | 標題偵測＋前言 | 512 | - |
| 如何登上女主角的花路-人工精潤(含外傳).txt | txt | 1,376 | UTF-16LE(BOM) | 成功 | 210 | 標題偵測＋前言 | 815 | PERIOD,PREFIXED,SEQ_SUSPICION |
| 完食/路人甲的生命倒數計時-潤色.txt | txt | 1,524 | UTF-8 | 成功 | 10 | 標題偵測＋前言 | 108 | PREFIXED,HUGE |
| 完食/隨心而動-人工.epub | epub(rich) | 559 | - | 成功 | 2 | NAVIGATION | 127 | NAV_FEW_CHAPTERS |
| 完食/隨心而動-人工.epub | epub(layout) | 559 | - | 成功 | 2 | NAVIGATION | 185 | - |
| 小精靈是惡棍/S 小妖精是惡棍  人工外傳6話.txt | txt | 48 | UTF-8+CRLF | 成功 | 2 | 標題偵測＋前言 | 48 | - |
| 小精靈是惡棍/S 小妖精是惡棍 人工.txt | txt | 1,502 | UTF-8 | 成功 | 2695 | 標題偵測＋前言 | 5614 | PREFIXED,TITLE_REPEATED |
| 小精靈是惡棍/S 小妖精是惡棍 人工3版+外傳.txt | txt | 1,570 | UTF-8+CRLF | 成功 | 27 | 標題偵測＋前言 | 280 | - |
| 小精靈是惡棍/S 小精靈是惡棍 人工2版.txt | txt | 1,092 | UTF-16LE(BOM) | 成功 | 400 | 標題偵測 | 1041 | TITLE_REPEATED |
| 惡棍想要活下去-人工精潤.txt | txt | 5,497 | UTF-8 | 成功 | 374 | 標題偵測 | 1668 | PREFIXED,SEQ_SUSPICION |
| 我只是在享受最後期限-人工.txt | txt | 1,813 | UTF-8 | 成功 | 4 | 標題偵測＋前言 | 428 | CHAPTER_UNIT,HUGE |
| 我是宅女，卻附身到了頹廢監禁小說裡-人工.txt | txt | 1,367 | UTF-8 | 成功 | 166 | 標題偵測 | 570 | - |
| 我是男二的騎士團長-人工.txt | txt | 2,111 | UTF-8+CRLF | 成功 | 252 | 標題偵測＋前言 | 903 | PREFIXED |
| 我會禮貌的拒絕男主角-人工(含外傳).txt | txt | 1,361 | UTF-8+CRLF | 成功 | 21 | 標題偵測 | 281 | - |
| 我看了一場戲-人工e(含外傳).txt | txt | 1,476 | UTF-8 | 成功 | 64 | 標題偵測＋前言 | 335 | TINY_RUN_TOC,SEQ_SUSPICION |
| 我被誤認為是一個可怕的天才演員-人工第三版.txt | txt | 7,091 | UTF-8 | 成功 | 480 | 標題偵測 | 1731 | PREFIXED |
| 暴君想要善良地生活/暴君想活得善良-人工(含外傳).txt | txt | 1,626 | UTF-8 | 成功 | 3 | 標題偵測＋前言 | 339 | PREFIXED,HUGE |
| 暴君想要善良地生活/暴君想要善良的活著-潤色.txt | txt | 1,530 | UTF-8 | 成功 | 175 | 標題偵測＋前言 | 400 | - |
| 暴君想要善良地生活/請先看我,感謝!.txt | txt | 0 | UTF-8+CRLF | 成功 | 1 | 未出切分問題（單章） | 28 | NO_QUESTION |
| 武林歸來的遊戲主播-人工.txt | txt | 7,047 | UTF-8 | 成功 | 235 | 標題偵測＋前言 | 1045 | PERIOD,PREFIXED,TITLE_REPEATED,HUGE |
| 殘命天才-人工(完結).txt | txt | 10,538 | UTF-8+CRLF | 成功 | 798 | 標題偵測 | 2897 | PERIOD |
| 比起成為公主，侍女才是我的天職/B 比起公主，侍女才是我的天職 人工2版.txt | txt | 1,866 | UTF-8+CRLF | 成功 | 29 | 標題偵測＋前言 | 391 | HUGE |
| 比起成為公主，侍女才是我的天職/B 比起成為公主，侍女才是我的天職 人工.txt | txt | 1,704 | UTF-8 | 成功 | 16 | 標題偵測 | 361 | - |
| 獨佔小公女的寵愛/獨佔小公女的寵愛-if外傳.txt | txt | 34 | UTF-8 | 成功 | 1 | 未出切分問題（單章） | 33 | NO_QUESTION |
| 獨佔小公女的寵愛/獨佔小公女的寵愛-人工c.txt | txt | 2,448 | UTF-8 | 成功 | 247 | 標題偵測＋前言 | 829 | - |
| 獨佔小公女的寵愛/韓文-獨佔小公女的寵愛막내 공녀의 총애를 독차지했더니, 모두 내게 집착한다.txt | txt | 2,863 | UTF-8 | 成功 | 247 | 標題偵測 | 874 | - |
| 用無線連接的飛機杯自瀆-人工.txt | txt | 5,711 | UTF-8 | 成功 | 656 | 標題偵測 | 1439 | PREFIXED,TITLE_REPEATED |
| 穿越到了不認識的漫畫裡-人工.txt | txt | 4,232 | UTF-8 | 成功 | 573 | 標題偵測 | 1663 | PREFIXED,TITLE_REPEATED |
| 絕對回歸/絕對迴歸-人工(完) 1-896.txt | txt | 12,234 | UTF-8+CRLF | 成功 | 456 | 標題偵測＋前言 | 2628 | PERIOD |
| 絕對回歸/韓文-絕對回歸절대회귀 1-775.txt | txt | 12,808 | UTF-8+CRLF | 成功 | 357 | 僅依大小切分（未偵測到標題） | 2139 | SIZE_ONLY |
| 請協助執行S級公務/請協助執行S級公務-人工.txt | txt | 2,280 | UTF-8+CRLF | 成功 | 2 | 標題偵測＋前言 | 351 | ZWSP,HUGE |
| 請協助執行S級公務/韓文-請協助執行S級公務S급 공무수행에 협조 부탁드립니다.epub | epub(rich) | 1,301 | - | 拒絕 | - | - | 15 | EPUB_NO_DC_IDENTIFIER |
| 請協助執行S級公務/韓文-請協助執行S級公務S급 공무수행에 협조 부탁드립니다.epub | epub(layout) | 1,301 | - | 拒絕 | - | - | 7 | EPUB_NO_DC_IDENTIFIER |
| 謝絕當鵲橋-人工第二版(含外傳).txt | txt | 2,257 | UTF-8 | 成功 | 49 | 標題偵測＋前言 | 381 | SEQ_SUSPICION |
| 過分稱職的扮演了養女角色 -人工.txt | txt | 2,009 | UTF-8 | 成功 | 5 | 標題偵測＋前言 | 466 | PREFIXED,HUGE |
| 還沒結婚離什麼婚啊，陛下/機翻+韓文/還沒結婚離什麼婚啊，陛下-機翻.txt | txt | 1,552 | UTF-8 | 成功 | 172 | 標題偵測＋前言 | 597 | - |
| 還沒結婚離什麼婚啊，陛下/機翻+韓文/還沒結婚離什麼婚啊，陛下.txt | txt | 1,794 | UTF-8 | 成功 | 174 | 標題偵測 | 637 | - |
| 還沒結婚離什麼婚啊，陛下/機翻+韓文/韓文-還沒結婚離什麼婚啊，陛下.txt | txt | 1,838 | UTF-16LE(BOM)+CRLF | 成功 | 175 | 標題偵測＋前言 | 624 | - |
| 還沒結婚離什麼婚啊，陛下/還沒結婚離什麼婚啊，陛下-人工.txt | txt | 1,745 | UTF-8 | 成功 | 165 | 標題偵測＋前言 | 597 | - |
| 還沒結婚離什麼婚啊，陛下/還沒結婚離什麼婚啊，陛下-人工第二版_.txt | txt | 1,672 | UTF-8 | 成功 | 72 | 標題偵測＋前言 | 438 | - |
| 那個惡女執劍的理由 -人工(含外傳).txt | txt | 984 | UTF-8 | 成功 | 48 | 標題偵測＋前言 | 304 | SEQ_SUSPICION |
| 配角在學院生存-人工(含外傳).txt | txt | 5,252 | UTF-8 | 成功 | 289 | 標題偵測 | 1205 | PERIOD |
| 重生唐門養蠱/機翻+韓文/重生唐門養蠱.txt | txt | 4,963 | UTF-8 | 成功 | 158 | 標題偵測＋前言 | 1137 | PREFIXED,HUGE |
| 重生唐門養蠱/機翻+韓文/韓文-重生唐門養蠱 파브르 in 사천당가 1-525.txt | txt | 7,013 | UTF-16LE(BOM)+CRLF | 成功 | 197 | 標題偵測＋前言 | 1476 | HUGE |
| 重生唐門養蠱/重生唐門養蠱-人工1-446.txt | txt | 6,840 | UTF-8+CRLF | 成功 | 438 | 標題偵測 | 1621 | - |
| 雖然不信鬼但靠驅魔為生-人工第二版.txt | txt | 1,363 | UTF-8+CRLF | 成功 | 5 | 標題偵測＋前言 | 298 | ZWSP,HUGE |

### 3.2 ext/（壓縮檔解壓內容）

ext 中的 37 本 TXT 與 raw 同名同大小者，章數與 raw 完全一致，不重列；EPUB（缺 identifier 的同一本）同樣被拒。其餘 33 本如下：

| 檔案（ext，僅列 raw 中沒有同名同大小者） | KiB | 編碼 | 章數 | 自動規則 | 耗時 ms | 旗標 |
|---|---|---|---|---|---|---|
| S級獵人不想成為反派公女-潤色.txt | 174 | UTF-8 | 5 | 僅依大小切分 | 143 | SIZE_ONLY |
| S級獵人不想成為反派公主-第二版.txt | 1,292 | UTF-8+CRLF | 30 | 僅依大小切分 | 205 | PERIOD,SIZE_ONLY |
| 韓文-S級獵人不想成為反派公主 S급 헌터는 악역 공녀가 되기 싫습니다.txt | 1,830 | UTF-8(BOM)+CRLF | 132 | 標題偵測 | 761 | - |
| 伯爵家的神秘侍女-潤色第一版.txt | 2,100 | UTF-8 | 1 | 未出切分問題（單章） | 301 | NO_QUESTION |
| 伯爵家的神秘侍女-潤色第三版o.txt | 2,058 | UTF-8(BOM)+CRLF | 164 | 標題偵測 | 420 | BARE_NUMBER_SCENES,HUGE |
| 伯爵家的神秘侍女-潤色第二版.txt | 2,080 | UTF-8 | 5 | 標題偵測＋前言 | 88 | HUGE |
| 伯爵家的神秘侍女-第二版.txt | 2,071 | UTF-8 | 164 | 標題偵測 | 671 | BARE_NUMBER_SCENES,HUGE |
| 伯爵家秘密的侍女.txt | 1,977 | UTF-8 | 47 | 僅依大小切分 | 374 | SIZE_ONLY |
| 伯爵的秘密侍백작가의 비밀스런 시녀님.txt | 2,025 | UTF-8 | 3 | 標題偵測＋前言 | 321 | HUGE |
| 韓文-伯爵家的神秘侍女 백작가의 비밀스런 시녀님.txt | 2,671 | UTF-8+CRLF | 163 | 標題偵測 | 942 | BARE_NUMBER_SCENES,HUGE |
| 冬城小囚犯-人工(含外傳)c.txt | 2,079 | UTF-8 | 10 | 標題偵測＋前言 | 402 | PREFIXED,HUGE |
| 冬城的小囚犯.txt | 1,883 | UTF-8+CRLF | 44 | 僅依大小切分 | 439 | PREFIXED,SIZE_ONLY |
| 韓文-冬城小囚犯 겨울성의아기 죄수님본.txt | 2,754 | UTF-8 | 202 | 標題偵測＋前言 | 836 | HUGE |
| 請先看我,感謝!.txt | 0 | UTF-8+CRLF | 1 | 未出切分問題（單章） | 28 | NO_QUESTION |
| 韓文-她是絕症皇帝的主治醫師시한부 황제의 주치의입니다 -153완외.txt | 1,385 | UTF-16LE(BOM) | 154 | 標題偵測＋前言 | 541 | - |
| 如何登上女主角的花路-人工精潤第三版(含外傳).txt | 2,030 | UTF-8 | 197 | 標題偵測＋前言 | 826 | SEQ_SUSPICION |
| 請先看我,感謝!.txt | 0 | UTF-8+CRLF | 1 | 未出切分問題（單章） | 30 | NO_QUESTION |
| 如何登上女主角的花路-人工第二版.txt | 1,943 | UTF-8 | 195 | 標題偵測 | 785 | SEQ_SUSPICION |
| 韓文-如何走上主角的花路주인공의-꽃길에-올라타는-방법-199-完.txt | 2,265 | UTF-8 | 66 | 僅依大小切分 | 553 | SIZE_ONLY |
| 我不喜歡鵲橋-人工第一版.txt | 1,714 | UTF-8 | 103 | 標題偵測＋前言 | 316 | PERIOD |
| 請先看我,感謝!.txt | 1 | UTF-8+CRLF | 1 | 未出切分問題（單章） | 29 | NO_QUESTION |
| 韓文-我只是在享受最後時限 다나-시한부를 즐겼을 뿐이었는데.txt | 2,343 | UTF-8+CRLF | 66 | 僅依大小切分 | 558 | SIZE_ONLY |
| W 我與男主角們被困在了孤島上 人工2版.txt | 3,007 | UTF-8+CRLF | 32 | 標題偵測＋前言 | 451 | HUGE |
| 我看了一場戲-人工第二版(含外傳).txt | 1,515 | UTF-8 | 5 | 標題偵測＋前言 | 235 | HUGE |
| 我看了一場戲 -機翻.txt | 1,445 | UTF-8 | 4 | 標題偵測＋前言 | 231 | HUGE |
| 我看了一場戲 -潤色(含外傳).txt | 1,492 | UTF-8 | 54 | 標題偵測＋前言 | 317 | TINY_RUN_TOC,SEQ_SUSPICION |
| 韓文-我看了一場戲 나는 한 편의 극을 보았다 .txt | 2,038 | UTF-8 | 60 | 僅依大小切分 | 391 | SIZE_ONLY |
| 請先看我.txt | 0 | UTF-8+CRLF | 1 | 未出切分問題（單章） | 26 | NO_QUESTION |
| 占卦的公女-第二版.txt | 1,924 | UTF-8 | 206 | 標題偵測＋前言 | 781 | - |
| 算命公女-潤色 (含番外).txt | 2,468 | UTF-8 | 186 | 標題偵測＋前言 | 803 | - |
| 算命公女.txt | 1,924 | UTF-8 | 206 | 標題偵測＋前言 | 787 | - |
| 韓文-那個惡女執劍的理由 그악녀가검을든이유.txt | 1,352 | UTF-8+CRLF | 38 | 僅依大小切分 | 284 | SIZE_ONLY |
| 雖然不信鬼但靠驅魔為生-人工.txt | 1,216 | UTF-8+CRLF | 95 | 標題偵測 | 279 | - |

## 4. 問題分組（依嚴重度）

偵測器位置：`data-content/src/commonMain/kotlin/dev/shinsou/kmp/content/acquisition/`（以下簡稱 `TextOutlinePatterns.kt`、`TextOutline.kt`、`RichOutlinePlanner.kt`）。標題在本節只以「型態」描述（N＝數字），不引述書中文字。

### 4.1【高】標題行以「。」結尾被整行拒絕 → 整本書章節大量遺失

- 症狀：`第N章。`、`第N章 標題。` 這類標題被當成句子；啟發式 136 行只偵測到 14 章。
- 受影響（已核對）：`s級獵人不想成為反派公女-人工(完結).txt`（14 章 vs 約 136，最大章 20 萬字）、`世上最好的青梅竹馬- 人工1329-1446 .txt`（623 章 vs 約 1,448；17 個章節 > 10 萬字，最大 38.9 萬字）、`絕對迴歸-人工(完) 1-896.txt`（456 章 vs 約 894；436 個標題行被丟）、`青梅竹馬1-874潤色.txt`（77 章，最大章 341 萬字≈全書 90%）、ext 的 `S級獵人不想成為反派公主-第二版.txt`（僅依大小切 30 段）。共 5 本（另 `我不喜歡鵲橋-人工第一版` 有 17 行同型，未核對）。
- 根因：`TextOutlinePatterns.kt:303`（`tailAfter` 分隔符後的內容含 `hardProse` 即回傳 null）搭配 `:402`（`SEPARATED_PROSE = "。；"`）；無分隔符的 `第N章。` 則在 `:305` 之後 `bare` 含 `。`（`DIRECT_PROSE`，`:404`）而被拒。評分側另有 `TextOutlineScorer.kt` 的 `SENTENCE_PUNCTUATION = -3.0`，即使通過解析也幾乎必定落選。
- 建議：標題尾端的單一 `。`（以及全形 `．.`）視為裝飾去除後再判斷；`。` 只在「標題中間或有多個句子標點」時才算散文（例如：去掉結尾一個 `。` 後再檢 `hardProse`，並只在結尾句號時不套 -3.0 懲罰）；已有同型叢集（`clusterRegular`）時給予加分抵銷。

### 4.2【高】有前綴／括號包裝的標題完全不被辨識

- 症狀：`<第N話>`、`< 第N章 > 001. 標題`、`<第N集>`、`《書名》第N章`、`書名 第N話`、`書名第N集`、`-第N話`、`＃第N集`、`♪Chapter. 標題`、Korean 的 `절대회귀 N화` 皆整行被丟。
- 受影響（已抽樣核對）：`F 反派少女羞於被愛 …`（僅依大小切 56 段，標題為 `<第N話>`）、`武林歸來的遊戲主播-人工.txt`（`<第N章 …>`）、`用無線連接的飛機杯自瀆-人工.txt`、`路人甲的生命倒數計時-潤色.txt`（`<第N 集>`，章數 10、最大章 51.5 萬字）、`占卜的公主-人工(含外傳) 1-350.txt`（`♪Chapter.`；n=10、3 章 > 10 萬字）、`暴君想活得善良-人工(含外傳).txt`（`書名第N集`；n=3、最大 50.9 萬字）、`過分稱職的扮演了養女角色 -人工.txt`（n=5）、`冬城小囚犯-人工第二版(含外傳)c.txt` 與 ext 同書機翻（`《書名》第N話`）、`青梅竹馬1-874潤色.txt`、`重生唐門養蠱.txt`（機翻，`＃第N集`）、`我是男二的騎士團長-人工.txt`、`小精靈是惡棍` 三版（`書名-第N話`）。約 13 本（正規式上界 17，含誤報）。
- 根因：`TextOutlinePatterns.kt:39`（`mayStartHeading` 只允許以 `第／제／#／數字／拉丁字母／特殊詞首字` 開頭）與 `:48-57`（`parse` 依第一個字元分派）；`<`、`《`、`＃`、`♪`、`-`、書名等前綴一律 return null。`TextOutline.kt:223`（`headingAt`）呼叫它。
- 建議：在 `parse` 前先剝除一組「包裝」：成對 `<>＜＞《》〈〉【】[]（）()` 包住的整行、行首 `#＃♪★☆■□●◆-—–*`、以及「≤30 字且不含句讀的書名前綴」後接 `第N單位` 者（僅在全書有 ≥ N 行同型叢集時啟用，避免內文誤判）。

### 4.3【高】只要有任一標題被接受就不再做大小切分 → 巨大章節（>10 萬字）

- 症狀：30 本含 >10 萬字的章節（>100k chars），常見是「幾個零星標題吞掉全書」；最大一章 341 萬字。
- 受影響：HUGE 旗標 30 本（見表）；最嚴重：`青梅竹馬1-874潤色.txt`（341 萬字單章）、`青梅竹馬  ~1023.txt`（n=2：單章 53 萬字）、`重生唐門養蠱.txt`（機翻 84 萬字）、`韓文-重生唐門養蠱 …`（125 萬字）、`S級公務員獵人的辭職日誌_人工 …`（97 萬字）、`我只是在享受最後期限-人工.txt`（4 章各約 20 萬字）、`請協助執行S級公務-人工.txt`（75 萬字單章）、ext `伯爵家的神秘侍女-潤色第二版.txt`（4 章，中位數 13 萬字）。
- 另有一類更糟：偵測器只產生 1 個條目 → **不提問、整本 77.9 萬字成一章**：ext `伯爵家的神秘侍女-潤色第一版.txt`（2.1 MB，n=1，且沒有切分預覽）。原因同上，見 `LocalTextSplitStaging.kt:36,75`（`takeIf { it.chapters.size >= 2 }`）與 `LocalTypedContentController.kt:944`。
- 根因：`TextOutline.kt:116`（`if (accepted.isEmpty()) sizeFallbackEntries …`）— 只有「零個標題」才走 15,000 字大小切分；有一兩個標題就接受 `headingEntries`（`TextOutline.kt:472`）而不檢查章節長度分佈。`sizeSuspicions`（`:465`）只標 `VERY_LONG` 不處理。
- 建議：在 `headingEntries` 後處理：對 body > max(10 萬字, 20×中位數) 的章節，於 `cutAtParagraphBoundary` 以大小再切（沿用 `fallbackSectionChars`，標題沿用並加 PART 編號）；若接受的標題數 < 全文長度／（例如 100 萬字≈5 章）的合理下限，視為「偵測失敗」改走大小切分並提示使用者。

### 4.4【高】`Chapter N話／N화`、零寬空白造成整書標題遺失

- 症狀 A：`Chapter N話`、`Chapter N화`（Latin 關鍵字後直接接 CJK 單位）整行被拒。受影響（已核對）：`(新)惡役只有死亡結局-人工(含外傳).txt`（231 行→僅依大小切 65 段）、`S級公務員獵人的辭職日誌_…txt`（268 行→n=4、最大章 97 萬字）、`奇怪卻有效的惡女生活-人工精潤(含外傳).txt`（160 行→n=3）、`我只是在享受最後期限-人工.txt`（200 行→n=4）。共 4 本。根因：`TextOutlinePatterns.kt:254-270`（`parseLatin`）在數字後呼叫 `tailAfter(…, denyDirect = null, …)`，`:305` 在 `denyDirect == null` 時對「無分隔符直接接字」回傳 null。
- 症狀 B：行尾有 U+200B（零寬空白），`Chapter 001<U+200B>` 這類只有編號的標題被拒（行含標題文字者因被當成尾巴而僥倖通過）。受影響（已核對）：`請協助執行S級公務-人工.txt`（223 行遺失→n=2）、`雖然不信鬼但靠驅魔為生-人工第二版.txt`（150 行遺失→n=5，最大 47 萬字）；另 `世上最好的青梅竹馬…`（110 行）、`絕對迴歸…`（53 行）、`我會禮貌的拒絕男主角…` 亦含 U+200B 行。根因：`TextOutline.kt:210-221`（`firstNonBlank`／`lastNonBlankEnd` 用 `Char.isWhitespace`，U+200B、U+FEFF、U+2060 不算空白）與 `TextOutlinePatterns.kt:340`（`isSeparator`）。
- 建議：A) `parseLatin` 在數字後允許緊接 `話话화章回節` 等單位字元（一個），再套 `tailAfter`。B) 在 `collectCandidates` 讀行前把 `​ ‌ ‍ ⁠ ﻿` 視為空白（`firstNonBlank`／`lastNonBlankEnd`／`isSeparator` 共用同一個 `isBlankLike`）。

### 4.5【高】標題「重複行／純數字行」導致章數加倍或變成場景編號

- 症狀 A（`第N章` 後緊接 `N.`）：`傳奇學院是優等生-人工1-1162.txt` 切成 2,203 章（實為約 1,158），一半是 8 字元的空殼章，另一半被標 `DUPLICATE/OUT_OF_ORDER`（約 1,040 個）。
- 症狀 B（同一標題連續兩行）：`穿越到了不認識的漫畫裡-人工.txt`（約 200 個 6～9 字元空殼章）、`小精靈是惡棍` 人工2版（UTF-16LE，199）、`用無線連接的飛機杯自瀆-人工.txt`（30）、`武林歸來的遊戲主播-人工.txt`（10）。
- 症狀 C（場景編號被當章節）：`S 小妖精是惡棍 人工.txt` 含 2,572 個獨立數字行（條漫格號），被接受成 2,694 章（中位數 224 字元；真正的 `第N話` 只有 126 個）。
- 根因：`TextOutline.kt:393`（`standsAsBareHeading`：只要「同形數字叢集規律 ≥ 5 且前後空行」就接受）沒有與其他標題家族比較；`acceptHeadings`（`:328`）沒有「相鄰兩個標題之間 body < N 字元就合併」的處理；`pruneShortLowConfidence`（`:416`）只丟「低信心且短」者，兩個高信心的相鄰標題全留。
- 建議：1) 相鄰標題間 body 低於約 30 字元（只有空白／另一標題）時，保留較完整（含標題文字者）的那個、其餘併入，並避免 `DUPLICATE` 噪音；2) 當存在 CJK/Latin 具名標題叢集（`第N話`）且其數量遠少於 bare-number 叢集（例如 < 20%）時，bare-number 叢集一律捨棄；3) bare-number 章節需檢查中位數 body ≥ 約 500 字元。

### 4.6【中高】Korean 原文本標題未支援 → 僅依大小切分

- 症狀：`N장`（無「제」）、`N막.`、`제N회`、`<標題> N화`（書名前綴）。受影響：`韓文-絕對回歸절대회귀 1-775.txt`（357 段）、`韓文-執劍之花 …`（81 段）、ext 的 `韓文-那個惡女執劍的理由`、`韓文-如何走上主角的花路…`、`韓文-我只是在享受最後時限…`、`韓文-我看了一場戲 …`（韓文 5 本；另 ext 機翻 `伯爵家秘密的侍女.txt`、`冬城的小囚犯.txt` 為 4.2）。
- 根因：`TextOutlinePatterns.kt:170-175`（`parseKoreanEpisode` 只認 `N화`）與 `:162`（`parseKorean` 需 `제` 前綴；單位限 `장화권부`）。
- 建議：`N장`、`N회`、`제N회`、`N막` 納入；前綴包裝同 4.2。

### 4.7【中】前面的目錄被當章節（目錄＋正文各一份，章數翻倍、DUPLICATE）

- 受影響：`Lv.99 黑焰公主 人工.txt`（已核對：前 5 字起連續 306 個 8～16 字元標題 = 目錄，613 章，中位數 35 字元）、`執劍之花-人工第二版(含外傳).txt`（231 個短章）、`W 我和男主們被困在荒島上 人工.txt`（104 短、76 DUPLICATE）、`我看了一場戲-人工e(含外傳).txt`、ext `我看了一場戲 -潤色(含外傳).txt`。共 5 本（除第一本外屬型態推測）。
- 根因：`TextOutline.kt:446-460`（`SequenceState`）只標 `NUMBER_OUT_OF_ORDER/DUPLICATE_NUMBER`，不會丟棄；`pruneShortLowConfidence`（`:416`）因目錄行有連續編號＋叢集規律而高信心，不被丟。
- 建議：偵測「連續 ≥ 10 個 body < 50 字元的標題，其後出現重新從小號開始的同形叢集」→ 前者視為目錄，併入前言；至少在 suspicion 上標 `TOC_LIKE` 預設不勾選。

### 4.8【中】連續性懲罰造成後段標題全數落選（級聯）

- 症狀：`路人甲的生命倒數計時-潤色.txt`（已核對）：`<第N集>` 包裝（4.2）漏掉幾個後，`第16 集`、`第18 集`… 與上一個已接受號碼（12）差 > 3 → `RecentNumbers.continuity` 回 -1.0 ×`CONTINUITY_BREAK`(2.0) 的懲罰，且之後永遠無法恢復，結果最後一章 51.5 萬字。
- 根因：`TextOutline.kt:314-324`（`continuity`）與 `TextOutlineScorer.kt` 的 `CONTINUITY_BREAK`；`acceptHeadings`（`:328`）每個標題只相對「最近兩個已接受號碼」判斷。
- 建議：以整個同形叢集（`clusterStats`）作為資格，若被連續性拒絕的候選自己構成遞增序列（≥ 3 個），重置 `RecentNumbers` 並回補接受。

### 4.9【低】多段章節（`(1)(2)…`）觸發大量 DUPLICATE/OUT_OF_ORDER 噪音

- `如何登上女主角的花路-人工精潤(含外傳).txt`（185）、ext 第二／三版（174／175）、`謝絕當鵲橋…`（23）、`那個惡女執劍的理由…`（18）等：同一章號分多段（`第1章 標題(1)`～`(10)`）是合理的，但每段都被標可疑；預覽畫面全是警示。建議在 `SequenceState.check`（`TextOutline.kt:456`）對標題尾端為 `(N)`／`（N）` 的連續段不標 DUPLICATE。
- 這類檔案章數本身合理，不影響匯入。

### 4.10【中】EPUB：缺少 `dc:identifier` 的書被整本拒絕

- 受影響：`請協助執行S級公務/韓文-請協助執行S級公務S급 공무수행에 협조 부탁드립니다.epub`（raw 與 ext 各一次，rich 與 layout 皆拒）。OPF 宣告 `unique-identifier="uuid_id"` 但 metadata 內沒有任何 `dc:identifier`。
- 根因：`EpubAcquisitionService.kt:1876`（`unique-identifier` 指不到唯一的 `dc:identifier` → `InvalidPackage`），經 `importFailure` 轉成 `LocalImportFailureReason.INVALID_FORMAT`，使用者看到「這個檔案不是可匯入的有效書籍，可能已損毀…」（訊息不誤導，但書其實可讀）。
- 建議：此情況降級為警告：以檔案內容雜湊（匯入本來就會算 digest）當作 identifier 繼續匯入；`unique-identifier` 指向不存在時回退到第一個 `dc:identifier`，兩者皆無時用雜湊。
- 另：EPUB「rich」模式優先採用目錄（`RichOutlinePlanner.kt:141-163`）而不與文字偵測器比較品質：`隨心而動-人工.epub`（57 萬字）目錄只有 1 個有效點 → 2 章、每章約 28 萬字；而文字偵測器約可找到 16 個 `Chapter N`。建議在 `navigationCandidate`（`:159`）加條件：任一章 > 10 萬字或章數低於偵測器計畫的 1/4 時放棄 NAVIGATION（回退 headings／detector）。layout 模式章數較少（例如 200→18、44→1）屬於設計（以 spine/目錄為準），僅列為資訊。

### 4.11【中】ZIP／7z／DOCX

- DOCX：`Lv.99 黑焰公主 人工.docx` → `Unsupported local file type`（`LocalContentManager.kt:392`），UI 翻成「不支援的檔案類型：Lv.99 黑焰公主 人工.docx」（`TraditionalChineseStrings.kt:1474`）。**合理**：訊息清楚指出檔名與原因。可再補一句「請轉成 TXT 或 EPUB」。
- 7z：同上，3 個（合理）。
- ZIP（17 個，來源是 Google Drive 打包，內含 TXT／EPUB）：路徑只把 zip 當 CBZ 圖片集（`LocalArchive.kt:16` 的 `LOCAL_ARCHIVE_EXTENSIONS`、`LocalArchivePages.kt:23-60`）。結果 `<檔名> does not contain supported image pages.`，原因代碼 `INVALID_FORMAT` → 使用者看到「這個檔案不是可匯入的有效書籍，可能已損毀或使用了不支援的格式」。**不合理／易誤導**（檔案沒壞，只是裡面是文字書）。
  - 另：`LocalArchivePages.kt:26,31` 以 `document.contents` 把整個壓縮檔讀進記憶體（最大 12.3 MiB，128m 通過；但更大的壓縮檔會依賴 `ImportedDocument.contents` 的 `Int.MAX_VALUE` 檢查）。
  - 注意：若在沒有真實檔案系統（`AppFileSystem.absolutePath == null`）的環境，訊息為 `ZIP/CBZ import is unavailable on this platform.`（`LocalArchivePages.kt:35`），本測試的 gated 版本改用 `DesktopAppFileSystem` 取得上述真實行為。
- 建議：(1) 壓縮檔內若無圖片而有 `.txt/.epub`，回傳專用原因（如 `ARCHIVE_CONTAINS_TEXT_BOOKS`）並提示「請先解壓縮」；或 (2) 直接支援「zip 內 TXT/EPUB 逐一匯入」（有 `BoundedEpubArchiveExtractor` 可借鏡）。

#### ZIP 修正後（2026-11-27，採用建議 (2)）

設計與規則見 `docs/architecture/0011-unbounded-local-import.md` §8。摘要：ZIP 內任何深度的 `.txt`／`.epub` 各自成為一本書（TXT 走原本的編碼偵測與切章，EPUB 走原本的 EPUB 路徑；雜訊如 `desktop.ini`、`__MACOSX`、`.DS_Store` 忽略；巢狀 ZIP、`.docx`、`.7z` 等列為「略過」）；只有圖片的 ZIP 仍是一個 CBZ；一個 ZIP 內什麼都沒有時改說「壓縮檔中沒有可匯入的書籍或圖片」，不再說「可能已損毀」。同時支援一次選多個檔案、整批為一個工作（「第 i/N 本：名稱」）、結束時摘要（成功／失敗／略過）。

重跑結果（`RealBookBatchImportTest` 的 ZIP 路徑改為走 `importLocalBatch`，`SHINSOU_PERF_HEAP=128m`，17 個壓縮檔）：

- **17 個壓縮檔全部可匯入，共 63 本書：62 本成功、1 本失敗、0 本略過**；每本匯入後首章與末章皆能開啟（124／124）。
- 唯一的失敗是 `請協助執行S級公務` 內的韓文 EPUB（缺 `dc:identifier`，即 4.10，與 ZIP 無關；其餘一本照常匯入，摘要會列出這一本與原因）。
- 每個 ZIP 的書數：S級獵人不想成為反派公主 4、世上最好的青梅竹馬 3、伯爵家秘密的侍女 8、傳奇英雄是學院優等生 4、冬城的小囚犯 5、她是絕症皇帝的主治醫師 2、如何踏上主角的花路 5、我不喜歡鵲橋 3、我只是在享受最後時限 2、我看了一場戲 6、暴君想要善良地生活 3、獨佔小公女的寵愛 3、算命公女 4、請協助執行S級公務 1（另 1 本失敗）、還沒結婚離什麼婚啊陛下 5、那個惡女執劍的理由 2、雖然不信鬼但靠驅魔為生 2。
- 128m 全部通過，最大的 12.3 MiB 壓縮檔（3 本）約 8 秒；每次只有一本書解開在暫存檔，整個壓縮檔不進記憶體（先前 `document.contents` 整份讀入的問題也一併消除）。
- 7z 維持不支援（單檔選取仍是「不支援的檔案類型」）。

### 4.12【低】其他觀察

- 「請先看我…」類說明 TXT（173～1,028 bytes；raw 2 個、ext 6 個）→ 不出切分問題、單章匯入，行為正確。
- `獨佔小公女的寵愛-if外傳.txt`（34 KiB）無標題且 < 1.5 段 → 單章，正確。
- `F 附身後竟為怪談 人工.txt`：全文確實沒有標題行 → 依大小切 61 段，行為符合設計。

## 5. 沒有問題的部分

- 68＋70 個 TXT（含 UTF-16LE）全部匯入成功、無 OOM；首／末與 10 個隨機章節皆能開啟（0 例外）。
- 約 45 本章節切分與啟發式一致或僅有可接受差異（例如 `Z 詛咒性轉物語`、`伯爵家的神秘侍女-人工精潤`、`我是宅女…`、`重生唐門養蠱-人工1-446`、`還沒結婚離什麼婚啊，陛下`系列、`殘命天才`、`配角在學院生存`、`武林歸來`除 4.2 外…）。
- 純數字章節書（`傳奇英雄是學院優等生` 機翻/韓文版 429 章、ext `伯爵家的神秘侍女` 第二／三版約 164 章）章數吻合。
- 編碼偵測：UTF-8、UTF-8 BOM、UTF-16LE BOM、CRLF 全部正確；未觸發不必要的「選編碼」提問。
- 內文以「第一回合」「第一幕」「第一節課」開頭的句子（約 100 多行）全部**正確地未被誤認為標題**（無「句首第…」誤報章節）。
- EPUB：9 本 rich／layout 皆成功、20 章左右隨機開啟無例外，堆積峰值 ≤ 111 MB（128m 亦通過）；缺 identifier 者是受控拒絕（資料庫無殘留）。
- 128m：最大的 4 本 TXT（含 19 MiB）與 ZIP 皆通過，章數與 512m 相同；大 TXT 約 5～8 s。
- DOCX/7z 拒絕訊息為在地化（繁中）且指名檔案。

## 6. 修復優先順序建議

1. 4.1＋4.4（`。`結尾、`Chapter N話`、零寬空白）：改動小（`TextOutlinePatterns.kt`／`TextOutline.kt` 的少數判斷），一次救回約 11 本。
2. 4.3（無標題退回大小切分＋巨章再切）：影響面最大（30 本），且是所有偵測失敗的安全網。
3. 4.2（包裝／前綴標題）：約 13 本。
4. 4.5（相鄰重複標題合併／bare-number 與具名叢集互斥）：約 8 本。
5. 4.11 ZIP 訊息；4.10 EPUB identifier 回退與 NAVIGATION 品質檢查；4.6 Korean 單位；4.7、4.8、4.9。

## 7. 重現

```
export ANDROID_HOME=~/Library/Android/sdk
SHINSOU_REAL_BOOKS_DIR=/tmp/shinsou-drive/raw SHINSOU_REAL_BOOKS_TAG=raw512 SHINSOU_PERF_HEAP=512m \
  ./gradlew :feature-reader:desktopTest --tests '*RealBookBatchImportTest*' -i
# 128m 抽測：加 SHINSOU_REAL_BOOKS_LARGEST=5 SHINSOU_PERF_HEAP=128m
```

原始結果：`/tmp/shinsou-drive/results/{raw512,ext512,raw512arch,raw128*}-summary.tsv`、`*-titles/`（章節標題與起點，含書中文字，僅限本機）、`txt-analysis.json`、`txt-tags.json`、`ext-tags.json`、`mism.json`。

## 8. 修正後結果

日期：2026-11-27。第 4 節各項已全部處理（4.11 ZIP／7z／DOCX 由另一條工作線處理，不在本節；ZIP 在 `rawafter512` 已為 `BOOKS_OK` 17 個）。以下數字取自同一批檔案、同樣 `SHINSOU_PERF_HEAP=512m`，標籤 `rawafter512`／`extafter512`（原始 TSV 與 `*-titles/` 在 `/tmp/shinsou-drive/results/`，僅限本機，內含書中文字，未入庫）。本節與測試皆不含書中文字：測試用的文字全是自編的合成文字。

### 8.1 做了什麼（依發現項目）

| 項目 | 修法 | 檔案（`data-content/src/commonMain/kotlin/dev/shinsou/kmp/content/acquisition/`） |
|---|---|---|
| 4.1 結尾 `。` | 標題行只有一個結尾 `。`（可在尾註前，如 `標題。(2)`）時去掉後再判斷；必須有「同形且號碼遞增的叢集」才成立（`ParsedHeading.needsCluster`），且標題與單位之間不得直接黏字（`第1章他說了這句話。` 仍是句子）、號碼必須接得上前一個接受的標題 | `TextOutlineDecorations.kt`（新）、`TextOutline.kt` |
| 4.2 前綴／包裝 | 成對括號 `<>＜＞《》〈〉【】[]（）()“”「」『』` 包住的整行、行首記號（`♪★＃-` 等）、≤30 字不含句讀的前綴（`《書名》第N章`、`書名第N集`、`標題-第N話`、`절대회귀 N화`、`Chapter 標題 N화`）、無號碼的 `♪Chapter. 標題`。一律是 `needsCluster`：只在同「家族」（同 kind＋level，不分單位與數字寫法，因為機翻會把 `第N話／章／節` 混用）的號碼規律成立時才算標題；括號對的引號對話（`「第三章。」`）先檢查括號內是否像標題開頭，避免對每個對話行解析 | `TextOutlineDecorations.kt`、`TextOutlinePatterns.kt`（`parseWorn`）、`TextOutline.kt`（`clusterStats`／`clusterOf`） |
| 4.3 巨章 | 標題接受後，對長度 > 100,000 字（或 > 20×中位數且 ≥ 60,000 字）的章節依大小再切（目標約 `max(15,000, 一般章中位數≤50,000)`，段落邊界、行首，與整本無標題時的大小切分同一個 `cutAtParagraphBoundary`）；後續片段沿用既有命名 `標題 (2)`、`標題 (3)`（與大文字 `ChapterCutter` 相同的 `continuationTitle`），首個標題之前的文字則為 LEADING＋無標題 PART；總條目數仍受 `maximumEntries` 限制（片段變長）。因此「只有 1 個標題的大書」現在是 ≥2 章，一定出切分預覽 | `TextOutlineRefinement.kt`（新）、`LargeTextPlan.kt`（`continuationTitle` 改 internal） |
| 4.4 | A) `Chapter N話／N화／N장／N章…`：Latin 關鍵字＋數字後可緊接一個 CJK／韓文單位；B) U+200B–U+200D、U+2060、U+FEFF 視為空白（行首尾修剪）並從行內移除後再解析 | `TextOutlinePatterns.kt`、`TextOutlineDecorations.kt`（`isBlankLike`）、`TextOutline.kt` |
| 4.5 | A) 相鄰兩個標題之間幾乎沒有字（≤40 個非空白字元）且「同號碼／其中一個是純數字行／其中一個是 worn 標題／標題相同」時合併，章節從第一行起、標題取較完整者；B) 純數字叢集：本書有 ≥20 個規律的具名章標題且純數字行 ≥5 倍，或純數字行之間的中位數字數 < 250，視為場景編號而丟棄 | `TextOutlineRefinement.kt`、`TextOutline.kt` |
| 4.6 | 韓文單位：`N장／N회／N막`（純數字開頭）、`제N회／제N막` | `TextOutlinePatterns.kt` |
| 4.7 | 目錄：(a) 前 4 個標題內起算、≥8 個「後面幾乎沒有字」的標題，之後出現同種標題從頭重新起算 → 視為前言；(b) 章與章之間（分卷書每卷前列出該卷章節）：≥3 個號碼遞增、後面幾乎沒有字的標題，其後出現與起首同號碼的同種標題 → 併入前一章文字 | `TextOutlineRefinement.kt` |
| 4.8 | 連續性被破壞的候選若自己接著 ≥2 個同形遞增號碼（`runsAhead`），不給懲罰並重設 `RecentNumbers`；`worn` 標題仍須接得上號碼 | `TextOutline.kt` |
| 4.9 | 標題結尾為 `(N)`／`（N）`／`(上中下)` 且號碼與前一章相同者不標 `DUPLICATE`／`OUT_OF_ORDER`；叢集規律性計算忽略連續重複號碼 | `TextOutline.kt`、`TextOutlineRefinement.kt`（`endsWithPartMarker`） |
| 4.10 EPUB identifier | `unique-identifier` 指不到 `dc:identifier` 時不再 `InvalidPackage`：改取第一個非空的 `dc:identifier`，都沒有則為 null（identifier 只是顯示用，書的身分來自檔案摘要與匯入目標） | `EpubAcquisitionService.kt`（`parsePackage`） |
| EPUB 目錄品質 | `RichOutlinePlanner.plans()`：NAVIGATION／HEADINGS 計畫若有章 > 100,000 可見字，或章數 ≤ 偵測器找到章數的 1/4（偵測器的大小切分片段 `標題 (n)` 不算「找到」），排到偵測器計畫之後（仍可選，不刪除）；同時 `Chapter N장. 標題` 這種 Latin＋韓文單位現在可被偵測器辨識，`隨心而動` 因此得到 16 章 | `RichOutlinePlanner.kt` |
| 4.12 | 沒有需要修的產品問題（說明檔單章、無標題 <1.5 段單章、全文無標題依大小切分皆為預期行為） | — |

### 8.2 修正前後（TXT）

聚合（`raw`＝68 個 TXT 中有切分資料的 65 個；`ext`＝70 個中的 63 個；「說明檔」不出切分問題者不計）：

| 指標 | raw 前 → 後 | ext 前 → 後 |
|---|---|---|
| 含 >100k 字章節的書 | 20 → **0** | 21 → **0** |
| >100k 字的章節數 | 48 → **0** | 49 → **0** |
| 最大章（字） | 3,415,186 → 95,064 | 3,415,186 → 90,099 |
| 最大章 >60k 字的書 | 26 → 10 | 24 → 9 |
| 僅依大小切分（有 ≥2 段但零標題） | 5 → 1（`F 附身後竟為怪談`，全文確實沒有標題） | 8 → 3（見 8.4） |
| <200 字的空殼章 | 2,874 → 217 | 2,069 → 80 |
| 可疑旗標（亂序／重複／過短／過長／低信心）總數 | 7,375 → 644 | 6,289 → 273 |

重點書籍（章數＝app 內章節列數；最大章單位為字元；HUGE＝>100k 字的章節數）：

| 檔案 | 項目 | 章數 前 | 章數 後 | 最大章 前 → 後 | HUGE | 空殼 <200 |
|---|---|---|---|---|---|---|
| `s級獵人不想成為反派公女-人工(完結)` | 4.1 | 14 | 137（啟發式約 136） | 200,490 → 5,017 | 1 → 0 | 0 → 0 |
| `世上最好的青梅竹馬- 人工1329-1446` | 4.1 | 623 | 1,443（約 1,448） | 389,123 → 22,726 | 17 → 0 | 2 → 2 |
| `絕對迴歸-人工(完) 1-896` | 4.1 | 456 | 893（約 894） | 88,408 → 11,355 | 0 → 0 | 0 → 0 |
| `青梅竹馬1-874潤色` | 4.1/4.2/4.3 | 77 | 393 | 3,415,186 → 27,907 | 2 → 0 | 0 → 0 |
| `F 反派少女羞於被愛…` | 4.2 | 56（僅依大小） | 115 | 15,052 → 70,403 | 0 → 0 | 0 → 0 |
| `武林歸來的遊戲主播-人工` | 4.2/4.5 | 235 | 231 | 109,520 → 57,753 | 1 → 0 | 10 → 0 |
| `路人甲的生命倒數計時-潤色` | 4.2/4.8 | 10 | 142 | 515,460 → 19,993 | 1 → 0 | 0 → 0 |
| `暴君想活得善良-人工(含外傳)` | 4.2 | 3 | 131 | 509,133 → 41,977 | 1 → 0 | 0 → 0 |
| `冬城小囚犯-人工第二版(含外傳)c` | 4.2 | 6 | 202 | 345,351 → 30,786 | 2 → 0 | 0 → 0 |
| `占卜的公主-人工(含外傳) 1-350` | 4.2 | 10 | 48 | 249,865 → 60,785 | 3 → 0 | 0 → 0 |
| `(新)惡役只有死亡結局-人工(含外傳)` | 4.4 | 65（僅依大小） | 242（約 231＋42 純數字） | 17,421 → 15,029 | 0 → 0 | 0 → 0 |
| `請協助執行S級公務-人工` | 4.4 | 2 | 224（約 223） | 753,328 → 5,268 | 1 → 0 | 0 → 2 |
| `雖然不信鬼但靠驅魔為生-人工第二版` | 4.4 | 5 | 154（約 150＋4） | 472,836 → 4,293 | 1 → 0 | 0 → 0 |
| `我只是在享受最後期限-人工` | 4.4 | 4 | 199（約 200） | 273,249 → 7,700 | 4 → 0 | 0 → 0 |
| `傳奇學院是優等生-人工1-1162` | 4.5 | 2,203 | 1,164（約 1,158） | 10,058 → 8,619 | 0 → 0 | 1,040 → 0 |
| `S 小妖精是惡棍 人工` | 4.5 | 2,695 | 200 | 491 → 6,138 | 0 → 0 | 605 → 0 |
| `穿越到了不認識的漫畫裡-人工` | 4.5 | 573 | 479 | 16,285 → 8,169 | 0 → 0 | 201 → 85 |
| `Lv.99 黑焰公主 人工` | 4.7 | 613 | 307 | 10,196 → 10,196 | 0 → 0 | 306 → 0 |
| `W 我和男主們被困在荒島上 人工` | 4.7 | 291 | 187 | 36,884 → 36,884 | 0 → 0 | 104 → 1 |
| `韓文-絕對回歸절대회귀 1-775` | 4.6 | 357（僅依大小） | 775 | 16,890 → 8,360 | 0 → 0 | 0 → 0 |
| `韓文-執劍之花 검을 든 꽃` | 4.6 | 81（僅依大小） | 39 | 20,400 → 95,064 | 0 → 0 | 0 → 8 |
| `如何登上女主角的花路-人工精潤(含外傳)` | 4.9 | 210 | 211 | 5,889 → 5,889 | 0 → 0 | 0 → 0（可疑旗標 370 → 0） |
| `重生唐門養蠱`（機翻） | 4.2/4.3 | 158 | 293 | 842,761 → 33,770 | 2 → 0 | 1 → 2 |

抽查標題（只看型態）：`s級獵人…` 標題為 `第N章`，無結尾句號；`青梅竹馬…` 的 `第N章 標題(N)` 分段不再有 `DUPLICATE`；`小妖精是惡棍` 為 `書名-第N 話` 與 `第N 話` 兩型的混合序列（共 200 章，原 2,695 章是 2,572 個純數字場景編號）；`傳奇學院` 無 `N.` 空殼章；`Lv.99` 的 306 行目錄成為前言文字。

EPUB：九本既有成功的書（rich 與 layout）章數完全不變（200／59／188／476／44 等）；`隨心而動-人工.epub`（rich）2 → 16 章（`Chapter N장. 標題` 被偵測器辨識，且 NAVIGATION 只有 2 個各約 28 萬字的章而被排到偵測器之後；layout 仍是 2 章，為設計：以目錄為準）；缺 `dc:identifier` 的韓文 EPUB 在 raw 與 ext 都由「拒絕」變為成功（rich 與 layout 各 223 章，皆可開章）。

### 8.3 黃金檔與相容性

- **`TextOutlineGoldenTest` 沒有任何改動**（`EXPECTED` 與 `assertEquals(1, TEXT_OUTLINE_DETECTOR_VERSION)` 皆維持），既有的 `TextOutlineTest`、`TextSplitPlanTest`、`LargeText*`、`RichOutlinePlannerTest`、feature-reader 的全部相容性測試都沒有為了通過而改預期。僅有 `TextOutlineTest` 兩個測試的 **輸入**（不是黃金）因為 4.3 的刻意行為而調整：`fenceChecksStayWithinTheirLine`（120,000 字元的圍欄行本來就是一個過長的章，現在會被切成 `二 (2)`…，測試改為過濾續段標題後比對 `一`、`二`）。
- **未提升 `TEXT_OUTLINE_DETECTOR_VERSION`（仍為 1），是刻意的**：`LocalTextMigration.needsConversion` 對「偵測器版本 < 目前版本、非使用者調整、來源為 DETECTOR」的書會用新偵測器重切，重切會改變章節 unit id；使用者要求「已匯入的書不得變動」，因此不升版，已匯入的書保留儲存時的切分計畫（計畫內含明確的起點，不依賴重新偵測），只有新匯入與使用者主動重切才用新規則。副作用：同一個大檔案升級後重新匯入會得到不同的計畫摘要，即另一個 publication（任何偵測器改進都有的情形，與升不升版無關）。若之後決定要讓舊書也自動套用，只需把版本升為 2 並更新黃金檔註記。大文字規則版本 `LARGE_TEXT_RULES_VERSION` 同理不動。
- 儲存格式不變：`TextSplitPlan` JSON、`splitImportId`、`ParsedHeading`（內部）以外沒有新欄位；`TextOutlineSuspicion`／`TextOutlineEntrySource`／`TextOutlineEntry` 公開型別未變（續段標題用既有的 HEADING＋`標題 (n)`）。
- 新增測試：`TextOutlineWornHeadingsTest`（33 個，含負例：`第一回合他就輸了。`、`第二章的內容很簡單。`、`「第三章。」`、`我讀完第3章 重新開始`、`3장의 카드는`、`Chapter 12話標題`、沒有叢集的 `<第12話>`／`書名第1集`、號碼跳到 99 的句號行、無換行的超長段、沒有重新起算的短章列表…）與 `EpubRealWorldPackagesTest`（缺 identifier、別的 identifier 補位、被指名的 identifier 優先、NAVIGATION 排到偵測器之後的四種情況）。

### 8.4 仍存在的問題（未修與原因）

- **`N.標題（N）` 型標題**（無「第」字、數字加句點加標題，如 `18.標題（8）`）：ext 的 `伯爵家秘密的侍女`（機翻，47 段）仍是「僅依大小切分」；原報告未列此型態，樣本只有 1–2 本，不為其新增家族，避免誤判（`1.` `2.` 類編號清單）。已由 4.3 保證不會出現巨章。
- 另 2 本 ext 仍是大小切分：`S級獵人不想成為反派公女-潤色`（174 KiB，5 段，全文無標題）與 `韓文-如何走上主角的花路…`（66 段，韓文標題型態與樣本不同，未能辨識）。
- 資料本身的瑕疵無法由偵測器修：`穿越到了不認識的漫畫裡` 有約 85 對「`第七十三話` 後面緊接 `第七十二話`」（號碼差 1 的錯位標題）、`W 我和男主們…` 與 `我看了一場戲-人工e` 的中段多餘目錄（後者已合併部分）、`執劍之花-人工第二版` 仍有 18 個空殼章。
- 最大章仍可能達 6～9.5 萬字（低於 10 萬字門檻，且沒有超過 20×中位數）：如 `韓文-執劍之花` 的 `N막` 本來就長；`F 反派少女…` 的 7 萬字章未再追查（該書單位 `話／章／節`、數字 `N／一` 混用，且部分標題行不在 `<…>` 內）。
- 規律性門檻採用整個家族（同 kind＋level，不分單位）判斷 worn 標題，雖然混用 `話／章／節` 的機翻可救，但同時意味著書中若混有大量同家族的 plain 標題，worn 標題的資格會被那些 plain 標題的規律性決定。
- 4.11（ZIP／7z／DOCX）不在本節範圍。

### 8.5 驗證

```
export ANDROID_HOME=~/Library/Android/sdk
./gradlew :data-content:desktopTest :feature-reader:desktopTest        # 全部通過
./gradlew :ui-reader:desktopTest --tests '*ReaderToc*' --tests '*SplitEpubToc*'   # 通過
./gradlew :data-content:compileKotlinIosSimulatorArm64                 # 通過
./gradlew :data-content:detektProduct :feature-reader:detektProduct    # 本次修改的檔案無任何新發現（輸出中僅剩另一條工作線 ZIP 匯入檔案的發現）
bash scripts/ci/check_baselines_shrink.sh HEAD                         # 基準只減不增
SHINSOU_REAL_BOOKS_DIR=/tmp/shinsou-drive/{raw,ext} SHINSOU_REAL_BOOKS_TAG={rawafter512,extafter512} SHINSOU_PERF_HEAP=512m \
  ./gradlew :feature-reader:desktopTest --tests '*RealBookBatchImportTest*' -i
```
真實批次：raw、ext 皆 0 失敗、0 OOM、開章 0 失敗；TXT 匯入時間：最大的 19 MiB 檔由 4.9 s 增為 7.6 s（章數 623 → 1,443，開章與建立的單位數也增加一倍多；測量時機器還在跑另一條工作線的 Gradle，未重測）；其餘書的時間差異在雜訊內。

## 9. 審查修正（第一輪）

日期：2026-11-27。針對 GPT 6.2-Sol 第一輪審查（`/tmp/shinsou-drive/review-round1.md`，僅本機）的修正。本節各小節由各工作線自行追加；測試文字皆為合成，無書中文字。

### 9.A 分章：發現 1、2、7、8、13、14

| 發現 | 修法 | 檔案 |
|---|---|---|
| 1 重匯身分 | 匯入 TXT 時（預設切分與「每次詢問」兩條路徑，記憶體與大文字兩條路徑）先依「來源摘要＋編碼」查書庫已有的出版品：標題仍在書庫（含「僅中繼資料備份還原、缺本文」者），就沿用它**儲存的切分計畫**（`TextSplitPlan` JSON）去（重）填本文，不再用現在的偵測器重新偵測；因此與舊版偵測器切出不同章界的檔案重匯，仍是同一個 publication（章節 URL／進度／書籤／同步識別不變、不多出一本）。比對沿用既有機制：publication key＝`importId + 計畫摘要`，同時比對「檔案本身的 id」與「轉換後書的正文 id」；多個符合時取庫內者，再取 key 最小者（不依賴儲存列舉順序）。計畫須通過 `validateAgainst(text)`，否則退回偵測。詢問路徑：不跳過提問，但預設值改為已儲存的計畫。標題已離開書庫者、使用者明確指定計畫者（`splitPlan`）、全新檔案：行為與以前相同 | `LocalTextResolver.kt`（`storedSplitPlan`）、`LocalTextSplitStaging.kt`（`storedPlanFor`、`stageBySplitDefault`、`takeIfFits`）、`LocalLargeText.kt`（`storedLargePlan`、`largePlan`） |
| 1 偵測器版本與自動搬移條件拆開 | 新增 `TEXT_AUTO_MIGRATION_VERSION`（目前 1，`LocalTextMigration.kt`），`needsConversion` 與「NOT_NEEDED 已結算」改用它；`TEXT_OUTLINE_DETECTOR_VERSION` 只負責「記錄是哪一版偵測器做的計畫」。已匯入的書永不因偵測器改進而被背景重切；日後要讓舊計畫自動重切，必須有意提高 `TEXT_AUTO_MIGRATION_VERSION` | `LocalTextMigration.kt` |
| 2 短目錄＋重新起算 | 有「穿著」的標題（括號／句號／前綴）原本只要號碼低於最近一個就淘汰，使「9 行 `<第N章 目錄N>` 之後正文從 1 重列」的正文標題全被擋。現在：落後的號碼若本身是往上數的新一輪（後面同形、遞增 ≥2 個，`runsAhead`）視為重新起算而接受，之後既有的前置目錄折疊（≥8 個空殼標題後從頭重來）就能找到重啟點。同步修好真實檔案的「外傳 N／番外 N／에필로그 N／외전 N」從 1 重新起算（見下） | `TextOutline.kt`（`followsTheNumbers`、`RecentNumbers.isLower`） |
| 7 過寬的前綴 | 前綴要「看得出是書名／有明確分隔」才算：整段是成對括號（`《書名》`、`【書名】`）、以分隔符或空白結尾（`書名-`、`書名：`、`書名/`、`書名 第N章 標題`），或標題行只有「前綴＋第N單位」（`書名第12集`），或單位與標題間有分隔符（`小妖精第 87 話-惡棍篇`）。「我讀完第N章 才去吃飯。」這類字直接黏著數字又接標題的句子不再成立；未閉合的引號／圓括號（`「我讀完第N章…」`）不是前綴。結尾 `。`、整行引號各自保留原條件（需同形叢集＋號碼接續） | `TextOutlineDecorations.kt`（`isPlausiblePrefix`、`hasUnclosedOpener`、`hasSeparatedTitle`） |
| 8 合併重複標題 | 合併條件改為：中間 ≤40 個非空白字元，且 (a) 兩者的分段標記不得不同（`(1)` 與 `(2)` 保留章界；無標記與 `(1)` 視為同一標題）——但兩行之間「完全沒有字」時仍合併（空的第一段沒有章界價值，也是目錄裡 `(1)`／`(2)` 相鄰列的情形）；(b) 號碼相同且標題相符（標題字去掉分段標記與符號後相同，或其中一個沒有標題字）；兩行之間「完全沒有字」時，號碼相同不論標題用字，或「單位標題＋其一為純數字／穿著標題且號碼差 ≤1」（純數字則不限號碼，`第783章`／`873.` 這類手誤）仍合併。兩個穿著標題相鄰、或兩個純數字相鄰（目錄／場景編號）一律不合併。`<第1章>` + 一句 + `<第2章>` 兩者保留 | `TextOutlineRefinement.kt`（`isSameHeadingAgain`、`sayTheSame`、`isNamedCopyBeside`、`partsDiffer`、`partMarker`） |
| 13 超長章再切 | 依「實際切點」檢查：切點之前的片段與切點之後的剩餘都必須 ≥ 半個片段（`isUsableCut`），否則不切；沒有合適行界（一行 12.5 萬字之後只剩幾個字）時保留原章並標 `VERY_LONG`（切出的片段若仍 >100,000 字也標記），不再多出 9 個字元的續段 | `TextOutlineRefinement.kt`（`cutsOf`、`pieces`、`flaggedLong`） |
| 14 測試 | `TextOutlineWornHeadingsTest` 由 33 增為 46 個：`outlineOfBoth` 以**真正的 `PagedText`**（`withPagedText`）與 String 比對整個 outline；`theCutIsTheSameForAStringAndForPagedText` 原本比較 `StringBuilder`，改為真 `PagedText`；新增審查的合成交互案例：短目錄＋重新起算（`<第N章 目錄N>`／`第N章 目錄N。`／`【…】`，以及目錄與正文用不同穿著）、句子負例（段落首行 1..5、夾在真章 1 與 3 之間、整行引號、無句號）、前綴正負例、`<第1章>`＋一句＋`<第2章>`、`(1)`/`(2)` 短段、相鄰同號異標題與首段、`外傳` 單字、手誤純數字、超長行無尾端小片段與保留旗標。（`RealBookBatchImportTest` 的斷言由另一條工作線處理） | `TextOutlineWornHeadingsTest.kt` |

新增測試（重匯身分）：`LocalReimportIdentityTest`（8 個）——舊計畫的書以僅中繼資料還原後重匯同一檔（現行偵測器會切成另一種）：同一 publication、章節 URL 完全相同、本文補回且可讀取、書庫只有一個 publication；本文俱在時重匯同一本；使用者自己調整過的切法被沿用；全新匯入照偵測器（不變）；標題已離開書庫者用現行切法（另一個 publication）；詢問路徑以已儲存計畫為預設值；大文字（降低大小限制走大文字路徑）：以降階計畫匯入、僅中繼資料還原、重匯補回本文且 URL 不變；全新大文字匯入不變。以暫時停用 `storedPlanFor` 驗證過：記憶體路徑 6 個中有 4 個會失敗。

#### 偵測器版本的決定

`TEXT_OUTLINE_DETECTOR_VERSION` **維持 1，不升為 2**。理由：這個版本寫在每一份計畫裡，而計畫的摘要（`TextSplitPlan.digest()`）是書的身分（`splitImportId`）的一部分；升版會讓「相同文字、相同章界」從此得到另一個身分，舊版裝置與新版裝置對同一檔案會是兩本書，這比「無法記錄偵測器版本」的代價大得多。記錄「是哪一版偵測器做的」若要做，必須另開不進摘要的欄位（本輪不做）。拆開的是「自動搬移條件」：`TEXT_AUTO_MIGRATION_VERSION = 1` 獨立於偵測器版本，v1 計畫不會被觸發自動重切，也不影響 `LocalTextMigrationEntry` 的已結算紀錄。檢查過的路徑：備份還原（`PortableContentBackupV2/V3` 協調器）不重新偵測、只還原 publication 圖與權限，缺本文由匯入時 `commitStaged → restoreBody` 補回（本修正讓這條路徑現在一定找到同一個 publication）；同步身分來自 publication key，沒有改動；重切（`LocalTextResplitter`）使用傳入的計畫與已儲存的 base id，不經過偵測，沒有改動。已知取捨：使用者想要用新規則重切已匯入的書，要走詳情頁的「重新切分」（重匯同一檔不會改變切法，這是刻意的）。

#### 真實批次（標籤 `r2raw`／`r2ext`，`SHINSOU_PERF_HEAP=512m`）

與修正前的 `rawafter512`／`extafter512`（本輪開始時偵測器的結果）逐本比對章數：raw 109 列中 96 列不變、13 列改變；ext 72 列中 65 不變、7 列改變（其中 3 列是與 raw 相同的檔案）。raw、ext 皆 0 失敗、0 OOM。EPUB 只有 `把頹廢文變成治癒文的辦法`（含外傳）因為文字偵測器多找到外傳而 188 → 201。

| 書（raw／ext） | 前 → 後 | 原因（抽查標題） |
|---|---|---|
| `(新)惡役只有死亡結局-人工(含外傳)` | 242 → 279 | 書尾原本 12 個 15,000 字的大小切分段；現在辨識到 `Chapter 外傳 1..40화`、`Chapter 特別外傳 1..8화` 兩輪重新起算的標題（修正 2） |
| `S級公務員獵人的辭職日誌…` | 272 → 290 | 書尾 `Chapter 에필로그 1..5화`、`Chapter 외전 1..15화` 被辨識（修正 2）；原本以大塊呈現的 `番外篇 1. 平靜`／`外傳 2. 孤獨` 併入各集（韓文標題在其前一行、相鄰，依「相鄰穿著標題」規則） |
| `冬城小囚犯-人工(含外傳)c`（兩版）、`冬城的小囚犯` 機翻 | 188→192、202→210、144→154 | `《冬堡的嬰兒囚徒》外傳 第三話`、`冬城的小囚徒外傳第一集` 等外傳（書名括號前綴／空白或結尾單位）；`番外篇1. 軟軟(2)` 等 1 段續片段由重新切分減少 |
| `完食／路人甲的生命倒數計時-潤色` | 142 → 159 | `限時臨時演員的時間特別外傳第一集`…共 18 個外傳（前綴＋單位結尾）；`第144 集 (7)…(10)` 4 個大小切分續段不再出現（內容併回） |
| `執劍之花-人工(含外傳)` | 33 → 41 | 原本整段 73,103 字不切；新增 `特別外傳 第2話…`；`第十一章：…(3)` 的大小續段；其餘與前一輪相同 |
| `執劍之花-機翻` | 56 → 58 | 前面的簡短目錄（2 個空殼標題）與正文 `第一幕` 的重新起算：正文改以 `第一幕 (n)` 呈現，原本誤以 `第三幕：…(n)` 為名 |
| `獨佔小公女的寵愛` 韓文 | 247 → 251 | `IF 외전 1..4화` 新增（前綴＋單位結尾、重新起算） |
| `還沒結婚離什麼婚啊，陛下` 機翻 | 174 → 187 | `支線故事第1集`…等外傳與 `第八集`、`第九集`、`第十集`、`第11集`（重新起算、混用單位與數字寫法） |
| `重生唐門養蠱` 韓文 | 458 → 459 | `파브르 in 사천당가 426화` 一個被重新辨識 |
| `算命公女`（ext 兩檔、含 raw 備份 zip 內） | 272 → 277 | `開場白第一集`、`外傳第一集…第4集` |
| `絕對回歸-人工(完) 1-896` | 893 → 892 | 損失 1 章：`漢第876章 即使成為教主，成為盟主也好`（誤植的 `漢` 字黏在 `第` 前，修正 7 之後不再當前綴），其內容併入前一章 |
| `過分稱職的扮演了養女角色` | 128 → 127 | 損失 1 章：`完美扮演養女角色的第180章 維奧拉啞然失笑`（長前綴＋`的` 黏在 `第` 前，與「我讀完第3章 才去吃飯」同形，無法區分），內容併入前一章 |
| `EPUB/把頹廢文變成治癒文的辦法-人工_含外傳_`（rich、同檔在 `備份/EPUB/`） | 188 → 201 | 文字偵測器多找到約 13 個 `外傳 第N話／章` 標題（直接用 EPUB 內容核對過）；EPUB 版面模式章數不變（11） |
| `備份/*.zip` 內的書本 | 378,803 → 378,805 等 | 同上述書本的章數差加總，與另一條工作線的 ZIP 變更無關 |

被刻意放棄的（修正 7 的代價，各 1 章）：上表最後兩個損失；先前報告 §8.4 的「資料本身的瑕疵」（如 `第七十三話` 後緊接 `第七十二話`）維持原狀。另，需要前置目錄折疊的短目錄（<8 項，例如 `執劍之花-機翻` 的 2 項）仍會留下 2 個很短的章（標 `TOO_SHORT`）；`CONTENTS_MIN_ENTRIES=8` 沒有放寬，因為「兩個空標題後面接同號碼」在一般書中也成立（`twoEmptyHeadingsBeforeTheSameNumberAreNotATableOfContents` 的負例）。

#### 驗證

```
export ANDROID_HOME=~/Library/Android/sdk
./gradlew :data-content:desktopTest :feature-reader:desktopTest :data-content:compileKotlinIosSimulatorArm64   # 全部通過（data-content 632、feature-reader 446 個測試，0 失敗）
./gradlew :data-content:detektProduct :feature-reader:detektProduct                                           # 通過
bash scripts/ci/check_baselines_shrink.sh HEAD                                                                # 基準只減不增（android 1067 -> 1048、iosMain 35 -> 33）
SHINSOU_REAL_BOOKS_DIR=/tmp/shinsou-drive/{raw,ext} SHINSOU_REAL_BOOKS_TAG={r2raw,r2ext} SHINSOU_PERF_HEAP=512m \
  ./gradlew :feature-reader:desktopTest --tests '*RealBookBatchImportTest*' -i                                # 0 失敗
```
黃金檔（`TextOutlineGoldenTest`）與既有相容性測試沒有為了通過而改預期；沒有動到備份還原程式碼，故未跑 `:composeApp:desktopTest`。並行工作線同時在跑 Gradle，期間數次出現測試結果目錄被覆寫／類別檔暫時消失（`NoSuchFileException`、`initializationError`、`LocalLargeTextImportTest` 逾時），皆在重跑後通過。

### 9.B 審查修正（第一輪）— ZIP／批次：發現 3、4、5、6、9、10、11、12、14（RealBookBatchImportTest）

設計與規則見 `docs/architecture/0011-unbounded-local-import.md` §8（已更新）與 §8.6（#9 根因）。這裡只記每項改了什麼、怎麼驗證。

| # | 改了什麼 | 測試 |
|---|---|---|
| 3 | 解開完成與交接之間取消：`unpackedOffCaller`（沿用 `preparedOffCaller` 模式）；`ImportScratchDirectory.sweepStale` 先關掉開超過 24 小時的漏網 session | `cancellingBetweenTheEndOfTheUnpackAndTheHandoffLeavesNeitherFileNorOpenSession`、`aSessionNobodyClosedIsClosedBySweeping...` |
| 4 | 挑檔逐檔回報：`PickedDocument.Read／Rejected`、`readEachPicked`，Android／iOS／桌面三端實作；被拒檔案進同一份批次摘要 | `DesktopFileSelectionTest`（超限、不存在、總量） |
| 5 | 漫畫（CBZ／圖片 ZIP）以共用索引逐頁串流（`ArchivePages`、`LocalImagePageSource.streamed`），旁檔同書分支規則；移除 `extractArchivePages` 與舊的整檔驗證 | `aComicZipTakesItsPictures...`、`aComicArchiveLargerThanTheHeapImportsPageByPageAtASmallHeap`（192 MiB，`-Xmx128m`） |
| 6 | 全封存檔索引：本地標頭與中央目錄（名稱、旗標、方法、CRC、大小）、資料重疊、Unix 符號連結、重複路徑，只標記有問題的項目 | `ZipBookArchiveTest` 各項、`aSymbolicLinkAndAPathTheArchiveHasTwice...`、`anEntryWhoseLocalHeaderDisagrees...` |
| 9 | 根因兩個：已完成匯入的閉包持有整本文字（`PreparedTypedImport.abandon` 現在放掉）；記憶體內 UTF-8 解碼的 builder 以位元組數開（尖峰 4 倍） | `severalLargeTextsPickedTogetherImportAtASmallHeap` 加常駐堆積斷言 |
| 10 | 批次先找已有的富文字／純文字版 EPUB 並沿用（`reuseHeld`）；TXT 由並行工作線的 `storedPlanFor` 涵蓋 | `aBookInABatchThatWasImportedAsRichTextBeforeIsReused...`、`aTxtImportedAloneWithAPlanOfTheUsersOwnIs...` |
| 11 | ZIP 專用路徑規則（`%` 等合法）、Unicode Path 欄位 0x7075、CP437／GBK／Big5 以「像不像中文」判斷（`über.txt`） | `ZipBookArchiveTest`（路徑、Unicode 欄位、CP437） |
| 12 | 混合 ZIP 的說明 TXT 列為略過（`NOTE_TEXT`）、漫畫分支也列巢狀／不支援項目、以實際出版品計數（`DUPLICATE`）、未知例外顯示本地化通用訊息；7 個新字串 × 9 語系 | `aFewPicturesWithAShortText...`、`twoInputsThatAreTheSameBook...`、`LocalImportSummaryTextTest` |
| 14（Real 批次） | `RealBookBatchImportTest` 量測後對預期成功的匯入與讀章斷言，失敗則 Gradle 失敗；已知會失敗的以 `SHINSOU_REAL_BOOKS_EXPECTED_FAILURES` 列出；沒有 `SHINSOU_REAL_BOOKS_DIR` 時仍是 no-op | 見下 |

**#9 驗證**：`SHINSOU_PERF_HEAP=128m`，`--tests '*LocalZ*' --tests '*LocalLargeText*' --tests '*LargeTextImport*'`（57 個測試，與其他類別同一 JVM）。修正前 3 次中 3 次失敗（2 個測試，OOM 在第 1～3 本）；修正後在隔離工作樹副本連續 4 次通過（唯一的失敗是一次 `LocalLargeTextImportTest` 的 `runTest` 1 分鐘逾時，屬已知負載下的 flaky，重跑通過）。

**17 個真實 ZIP**（`SHINSOU_REAL_BOOKS_EXTENSIONS=zip`、`SHINSOU_PERF_HEAP=128m`，與 `zipbooks128-summary.tsv` 比較）：17／17 `BOOKS_OK`、63 本全部匯入（先前 62 成功＋1 失敗）、每本首末章皆可開啟；先前唯一失敗的韓文 EPUB（缺 `dc:identifier`，4.10）已由並行的 EPUB 修正涵蓋而成功，該包現為 2 本。各包章數與先前相同或差幾章（並行工作線的分章修正；例如「世上最好的青梅竹馬」378,754 → 378,803）。最大的 12.3 MiB 包約 11 秒（先前約 10 秒）。`RealBookBatchImportTest` 的新斷言在這次跑中通過。

**驗證指令**：`:domain／:data-content／:feature-reader／:ui-core／:ui／:composeApp:desktopTest` 全過；`detektProduct`（上述六個模組）通過；`check_baselines_shrink.sh HEAD`（android 1067→1048、iosMainSourceSet 35→33，沒有增加）；`:composeApp:compileDebugKotlinAndroid` 與六個模組的 `compileKotlinIosSimulatorArm64` 通過。並行工作線同時跑 Gradle 會覆寫共用的測試結果目錄，故多類別與全模組測試在 `/tmp` 的隔離工作樹副本中執行。

**沒做／限制**：走大型文字串流路徑（> 64 MiB）的 TXT 在批次中不重用使用者先前選的計畫；檔名編碼沒有使用者覆寫；iOS／Android 實機沒測（只編譯）。

### 9.C 審查修正（第二輪）— 重匯身分與分章：H1、H2、H3、M5，與第一輪遺留 #1、#2、#7、#10

審查原文在 `/tmp/shinsou-drive/review-round2.md`（僅本機）。測試文字皆為合成，無書中文字。

| 項目 | 問題 | 改了什麼 | 檔案 |
|---|---|---|---|
| H1 | 重匯預覽照原樣確認，會從列重建計畫：`userAdjusted` 變 false → 計畫摘要不同 → 另一個 publication、章節 URL 全變（一本變兩本） | 問題帶上書庫儲存的計畫（`LocalTextSplitQuestion.storedPlanJson`，記憶體路徑與大文字路徑都帶）；`TextSplitView.plan()` 在「Detected 模式且沒有任何編輯」時原樣回傳該計畫（旗標、標題、摘要不變），有編輯才從列重建 | `ContentContracts.kt`、`TextSplitEditor.kt`、`LocalTextSplitQuestions.kt`、`LocalTextSplitStaging.kt`、`LocalLargeText.kt` |
| H2／#1 | 以正規化文字找書排在原始檔案（摘要＋編碼）之前；CRLF／LF 雙胞胎互相撞書；同一檔多個版本依 key 順序選；`baseImportIdFor` 接受已離開書庫的正規化出版品；選定的 key 之後又重新解析 | `storedSplitPlan` 改為：先「檔案自己的 id」、才「正規化文字 id」；同一個 id 下多個計畫時，**缺本文的在庫書優先**，其次 key 最小（與儲存列舉順序無關）；回傳 `StoredTextPlan(plan, baseImportId, key)`，`stage`／`stageLargeText` 直接用該 `baseImportId`，不再重新解析；`baseImportIdFor` 也改為檔案自己的書優先，且只接受在書庫內的書（大文字用 `largeImportId` 的鍵查，過去查的是 `splitImportId` 的鍵，等於永遠查不到）。**多個在庫候選仍並存時**（同一檔以兩種計畫各匯入一次）：決定性地選上述那一本，另一本不動；**沒有做選擇 UI**（需要新的問題型別與三端畫面，不算便宜）——要改選哪一本，仍走使用者自己在預覽改計畫（計畫摘要決定落在哪本）或詳情頁「重新切分」 | `LocalTextResolver.kt`、`LocalTextSplitStaging.kt`、`LocalLargeText.kt`、`LocalTypedContentController.kt`（`stage`） |
| H3／#10 | `reusablePublication` 排除缺本文的版本，批次落到「保留版面」另開一本；單檔則以預設計畫重建（可能另一個 key） | 富文字：`heldTexts` 決定性選擇（缺本文者優先、key 最小）；批次（`reuseHeld`）對缺本文的富文字改走富文字重填；富文字階段（單檔與批次）以**儲存的計畫**（無計畫＝單章）補回該書，不再詢問、不開新書；權限照原本流程（`stagingGrant` 暫時授權＋`commitStaged → restoreBody` 的 `requireOfflineStoreUnderRestoredGrant`）。版面 EPUB：`heldLayoutIsSplit`——庫內缺本文的是「未切」或「依導覽切章」就照那個形態補，不因本次預設不同另開一本。**沒做**：舊版「EPUB 純文字」（`epub-text-v1:`）缺本文者：現在已沒有任何匯入器能產生那種書，批次遇到它仍走原本的路（升級流程只在有本文時適用） | `EpubStagingInput.kt`、`LocalEpubReadingProbe.kt`、`LocalTypedContentController.kt`（`stageEpub`） |
| M5／#2／#7 | 重新起算規則會收下正文裡遞減的同形行；多一個空白就讓散文前綴過關；短目錄加 2 個正文章時兩個正文標題都沒了 | (1) **重新起算需要理由**：號碼「遠低於最近接受的號碼」（同形狀、同單位兩個記憶都要，各記最近 8 個不同的數字；接續其中任何一個的 0..3 步內不算）時，只有 (a) 前面是「目錄式空殼」（連續 ≥2 個後面幾乎沒有字的標題，最後一個之後允許 600 字的尾巴，正文從目錄開頭的號碼 ±1 重來；此時不必等後面的連號），(b) 該行或其前 300 字內的短行有外傳／番外／特別／後記／支線／卷／部／외전／번외／에필로그 等詞，或 (c) 標題帶「卷」的新卷，才接受；否則整行丟棄。接受後的遠離不影響記憶（手誤的 `第362362章` 不會把後面的連號變成「重新起算」）。(2) **前綴**：以括號成對（含 `《書名》外傳 第3話`）或分隔符結尾者照舊；只靠空白（或直接黏著、後面只有單位）者為「鬆前綴」，須「同名重複 ≥4（名稱中的數字遮罩，`1.txt`、`2.txt` 視為同名）」或「鬆前綴行總數 ≥8（書名每章寫法略異的書）」；鬆前綴行又以 `。` 收尾者須「這種行 ≥8 行」——「我讀完 第N章 才去吃飯。」×5 不成立。(3) 前置目錄折疊的門檻由「≥16 個標題」改為「>8 個」（9 個目錄項＋2 個正文章可折疊） | `TextOutline.kt`、`TextOutlineDecorations.kt`、`TextOutlinePatterns.kt`、`TextOutlineRefinement.kt` |

**偵測器版本**：`TEXT_OUTLINE_DETECTOR_VERSION` 仍為 1（理由同 9.A：版本在計畫摘要裡，升版會讓同檔同章界得到另一個身分）。已匯入的書不受影響（重匯走儲存的計畫）。

#### 沒能安全回復的兩個損失（第一輪 9.A 末段）

- **單字手誤前綴**（單字手誤黏在 `第N章` 前）：「唯一缺號、夾在真章中間、前綴 1 字」這個條件，與第一輪的負例（夾在真章 1 與 3 之間的一句 `讀第2章 …`）在字面上沒有可靠區別——兩者都是 1 個字＋`第N章`、號碼剛好填補缺口、標題是一般文字。要分辨只能靠「前後空行」「行尾標點」這類弱特徵，審查原本擔心的正是這種弱特徵會重開散文誤判，所以**沒有做**。該書仍是 892 章（損失 1 章，內容併入前一章）。
- **書名黏著前綴**（長前綴加「的」黏在 `第N章` 前）：要判斷「前綴是不是書名」需要檔名／偵測到的書名，但偵測器沒有這個輸入（`detectTextOutline(text, options)`），而且那個前綴與檔名（`過分稱職的扮演了養女角色`）並不相同，只是相近；加入檔名還會讓同一份文字因檔名不同得到不同計畫。**沒有做**。該書的鬆前綴行因「寫法略異但很多」（規則 2）而大多保留，這一行因黏著而仍不成立。

#### 新增測試

- `LocalReimportIdentityTest`（8 → 16）：H1 記憶體與大文字（使用者調整過的計畫，不編輯直接確認 → 答案與儲存的計畫逐位元組相同、仍 1 個 publication、章節 URL 不變）、有編輯時仍重建；CRLF／LF 雙胞胎各留自己的書（含背景轉換過的書）；自己的書不在時退回正規化文字的書；同一檔兩個計畫、其中一本缺本文（兩種 key 順序）重匯補回缺本文者；標題已離開書庫者不是使用者確認的計畫的基底；大文字的雙胞胎與雙計畫。
- `LocalReimportEpubTest`（新，5 個）：富文字（使用者調整過的計畫）還原成僅中繼資料後，單檔與批次重匯都補回同一本、不另開、可讀；版面 EPUB 單檔與批次；版面 EPUB 以「未切」或「依導覽切」形態存下、本次預設相反時仍補回同一本；有本文的富文字在批次中照舊沿用。（以暫時拿掉修正驗證過：富文字兩個測試失敗。）
- `TextOutlineRestartAndPrefixTest`（新，11 個）：正文中遞減的 4–6 不是章（三種穿著）、9 個目錄項＋2 個正文章保留兩章、外傳／`외전` 重新起算照舊成立、沒有理由的重新起算不成立、空白前綴的散文 ×5（含引號、夾在真章中間）不是標題、鬆前綴需重複、黏著前綴需重複、有分隔的前綴不需重複、寫法略異但很多的書名、`N.txt` 視為同名、`外傳` 單字行在前 300 字內、並行的第二組號碼（`第二幕` 在 `第14章` 之間）不算倒退、單一手誤號碼不會讓後面變成重新起算。
- 黃金檔（`TextOutlineGoldenTest`）與 `TextOutlineTest`／`TextOutlineWornHeadingsTest` 沒有改預期。

#### 真實批次（標籤 `r3raw`／`r3ext`，`SHINSOU_PERF_HEAP=512m`，與 `r2raw`／`r2ext` 比較）

raw：99 列中 91 列不變、8 列改變；ext：71 列中 64 列不變、7 列改變；皆 0 失敗、0 OOM；EPUB 沒有任何變化。（調整過程中曾有 Lv.99 黑焰公主 307→202、過分稱職 127→66 等大幅損失，來自第一版規則太嚴：目錄後還有非標題的尾巴行、`外傳 NN` 目錄項、書名寫法每章略異；已由上表規則 (1)(2) 修掉，最終 Lv.99 為 307→308。）

| 書 | 前 → 後 | 原因 |
|---|---|---|
| `W 我和男主們被困在荒島上`（raw、ext） | 187 → 184 | 正文裡 3 個「在已進到第 3x 章之後又出現較小號碼」的標題行（重複／錯置段落，如重複出現的較小章號）沒有理由，不再算章 |
| `青梅竹馬1-874潤色`（raw、ext、備份 zip 內 378803 → 378800） | 393 → 390 | 3 個「`Ch. N 標題 第 N 章 日期 內文…`」標題與內文同一行、又以句號結尾的行，屬以句號結尾的鬆前綴，不到 8 行同類 |
| `傳奇學院是優等生-人工1-1162`（raw、ext） | 1164 → 1163 | 1 個單字手誤前綴的行（單字前綴＋第N章）不再當章（誤判消除）；另 `873.` 一個純數字行變為章（同一手誤頁） |
| `殘命天才-人工(完結)` | 821 → 820 | 1 個散文句（句中提到章號的句子）不再當章（誤判消除） |
| `穿越到了不認識的漫畫裡-人工` | 479 → 476 | 散文句（句中提到章號）不再當章（誤判消除）；`第七十二話`、`第七十七話` 兩個「緊接在較大號碼後的重複／倒數」標題不再當章（§8.4「資料本身的瑕疵」，現在視為無理由的倒退） |
| `用無線連接的飛機杯自瀆-人工` | 627 → 622 | `第601章`、`第640章`、`第762章` 等 5 個散在文中的錯置號碼不再當章（誤判消除）；其後的 364、365 章經修正（最近 8 個號碼的記憶）仍保留 |
| `冬城小囚犯-人工(含外傳)c`（ext） | 192 → 188 | 4 個書名寫法各異、各只出現 1–2 次、又以句號收尾的前綴行（「書名變體＋第N話」）不到 8 行同類 |
| `算命公女`（ext 三個檔案） | 277 → 276、257 → 255 | 開頭兩個「序言詞黏著第N集」只出現 2 次，不再當章；另一個疊字手誤的行 |

被保住的（相對於第一版嚴規則）：`Lv.99` 的目錄（296 項＋12 個外傳／特別外傳目錄行）＋正文重來；`執劍之花` 的 `第二幕`、`第三章` 等穿插於 `第N章` 之間的另一組號碼；`我看了一場戲` 的 `外傳` 之後重新從第一幕起算；`小精靈是惡棍` 的 `N.txt 外傳 第N話`；`過分稱職` 的各章書名寫法不一。

#### 驗證

```
export ANDROID_HOME=~/Library/Android/sdk
./gradlew :data-content:desktopTest :feature-reader:desktopTest :composeApp:desktopTest \
          :data-content:compileKotlinIosSimulatorArm64 :feature-reader:compileKotlinIosSimulatorArm64   # 全部通過
./gradlew :domain:detektProduct :data-content:detektProduct :feature-reader:detektProduct :ui:detektProduct   # 通過
bash scripts/ci/check_baselines_shrink.sh HEAD                                                           # 只減不增（android 1067 -> 1048、iosMainSourceSet 35 -> 33）
SHINSOU_REAL_BOOKS_DIR=/tmp/shinsou-drive/{raw,ext} SHINSOU_REAL_BOOKS_TAG={r3raw,r3ext} SHINSOU_PERF_HEAP=512m \
  ./gradlew :feature-reader:desktopTest --tests '*RealBookBatchImportTest*' -i                          # 0 失敗
```

**限制**：H1 只涵蓋文字（TXT）預覽；富文字 EPUB 的缺本文補回改為「不詢問」，所以沒有對應的「照原樣確認」路徑。重新起算的判斷是啟發式（需要理由），沒有理由的真實重新起算（例如第二部沒有任何「卷／部／外傳」字樣、前面也沒有目錄）會不再成立；這是審查指定的取捨。同名重複門檻（4）與「很多」門檻（8）是依本機 109 個真實檔案調的，沒有更大的樣本。

### 9.D 審查修正（第二輪）— ZIP／批次／暫存：M1、M2、M3、M4、L1、L2、L3，與第一輪遺留 #5、#6、#11、#12、#14

審查檔：`/tmp/shinsou-drive/review-round2.md`。規則與設計見 `docs/architecture/0011-unbounded-local-import.md` §8（已更新）與新增的 §8.7。這裡只記每項改了什麼、怎麼驗證。（分章與重匯識別的 H1–H3、M5 由並行工作線處理，見 9.C。）

| # | 改了什麼 | 測試 |
|---|---|---|
| M1／#5 | `.cbz` 與 `.zip` 一樣在三個挑檔器是隨機存取（`LOCAL_IMPORTED_DOCUMENT_LIMITS` 加 `cbz`，上限仍 512 MiB，不計入批次記憶體）；舊名稱識別：`ArchivePages.legacyPages()` 以 Okio 解碼與自然排序算出舊版會給的頁名與順序，`prepareImageSequence` 先查新 key、再查舊 key，找到就沿用（`ImageSequenceIdentity` 抽出識別計算，頁面雜湊只算一次，既有 key 不變） | `LocalZipBooksRound2Test`（UTF-8 封存檔無舊識別；CP437 封存檔的舊名稱含 U+FFFD；以真正的 Okio `openZip` 列出的頁面先匯入、再匯入同一份 CBZ，書庫仍是同一本）；`DesktopComicArchivePickerTest`（`SHINSOU_PERF_HEAP=128m` 下挑 192 MiB 的 `.cbz`/`.zip` 不整份讀入、512 MiB 上限）；`aCbzLargerThanTheHeapImportsPageByPageThroughTheSingleFileAndTheBatchImport`（`-Xmx128m`，單檔與批次） |
| M2／#6 | 實體區段與可匯入性分開（`ZipEntryRegions.kt`）：所有本地標頭找得到的紀錄（含目錄、連結、重複、不安全、標頭不符）都算區段，重疊檢查涵蓋全部；資料描述子（有／無簽章、4／8 位元組，**8 位元組只在大小為 ZIP64 時**）與中央目錄比對 CRC／大小，不符 → `DESCRIPTOR_MISMATCH`（只拒該項） | `ZipEntryRegionsTest`：經典描述子有／無簽章、ZIP64 大小的 8 位元組描述子（含簽章與否、本地 ZIP64 extra）、只有位移是 ZIP64 仍是 4 位元組、寬度錯、CRC／大小不符、描述子缺漏、描述子計入區段、與連結／重複／不安全／目錄共用區段時正常檔案也被標記 |
| M3 | iOS 挑檔器在 dispatcher 區塊內逐檔登記讀到的文件（App 私有快照），取消或交接失敗時全部 `close`（刪快照）；Android／桌面對應收尾（`closeReadDocuments`） | `PickedDocumentCloseTest`（`closeReadDocuments`、`readEachPicked` 取消時關閉已讀者）；iOS／Android 實機沒測 |
| M4 | 以擁有者活著判斷，取代 24 小時：程序內登記簿（以目錄為鍵）記錄活著的 session，`sweepStale` 只刪沒有活著 session 擁有的；開啟／發出路徑／關閉／清理共用一把鎖；`sweepStale` 回傳刪除數（不再有「session 開著就不清」） | `ImportScratchDirectoryTest`（長壽 session 不被掃、同目錄第二個實例也不掃、前一個程序的殘檔被掃）、`ImportScratchDirectoryConcurrencyTest`（4 條執行緒 × 300 次 open／newFile／close 與連續 sweep 競爭：沒人的活檔被刪、關閉後無殘檔、`inUse` 歸零） |
| L1／#11 | CP437 與 GBK／Big5 計分（西文字判斷、表意文字貼拉丁字母、罕用字但 CP437 不像西文時仍採中文）；`ZipNameEncoding` 覆寫（自動／UTF-8／GBK／Big5／Shift_JIS／CP437）＋摘要對話框的「以其他編碼重新讀取檔名」＋ 9 語系 8 個新字串；符號連結不再看建立端主機；文件列出支援的 ZIP 工具 | `ZipBookArchiveTest`（`ñana.jpg`、`ñoño.txt`、`über.txt`、`龘.jpg`、常用簡繁中文名、覆寫各編碼、`legacyNames`）、`LocalImportSummaryTextTest`（提供覆寫的條件、9 語系各編碼有各自標籤、點選後關閉並要求重開挑檔器）、`LocalZipBooksRound2Test`（Shift_JIS ZIP 以自動讀成亂碼、覆寫後書名 `第一巻`） |
| L2／#12 | 只有「說明檔名稱」（`isReadmeName`）且 ≤ 2 KiB 才安靜略過，其他 TXT 一律列入略過；後面的書取代前面的書（編碼更正）時，`LocalBatchImportLog.retainImported` 讓摘要以書庫現況為準 | `LocalZipBooksRound2Test`（短篇列出、readme 名稱安靜、長 readme 仍列出、名稱清單正反例、同位元組 UTF-8 → GB18030 更正後書庫 1 本、摘要 1 本） |
| L3／#14 | `RealBookBatchImportTest`：`SHINSOU_REAL_BOOKS_EXPECTATIONS`（TSV：檔案／`book`／`skip`／`fail`）逐檔期望書單、略過與失敗，設定後沒有期望行的 ZIP 失敗；每本成功的書至少一章讀出**有內容**（文字非空、EPUB 文件數或頁數 > 0）；TXT `opened 0/0` 失敗；EPUB 沒讀任何章也失敗；仍在沒有 `SHINSOU_REAL_BOOKS_DIR` 時是 no-op；ZIP 的實際結果另寫 `<tag>-titles/*.zipbooks.tsv`（期望檔格式，書名是書本文，留在 repo 外） | 17 個真實 ZIP（見下）；缺一本的期望檔會使測試失敗（已驗證）|

**17 個真實 ZIP**（`SHINSOU_REAL_BOOKS_EXTENSIONS=zip`、`SHINSOU_PERF_HEAP=128m`）：17／17 `BOOKS_OK`、63 本全部匯入、0 失敗、0 略過，每本至少一章讀出有內容（`opened` 與前次一致）；以 Python 對 zip 目錄的獨立盤點（各包 txt／epub 數合計 63、沒有其他類型）核對書數，再以實際結果寫成期望檔（`/tmp/shinsou-drive/expect/zips.tsv`，63 行 `book`）重跑：通過；刪掉一行期望再跑：失敗（確認閘門有效）。章數與前次相同。

**驗證指令與結果**（並行工作線同時跑 Gradle 會互相覆寫共用的建置與測試結果目錄，所以以下在 `/tmp/shinsou-d2` 的工作樹副本中執行；iOS 因 OpenCV／ONNX 原生建置的 CMake 快取綁定絕對路徑，無法在副本重用，改在原目錄執行）：
- `:domain／:data-content／:ui-core／:ui／:composeApp:desktopTest`：53／658／101／251／221 個測試全過；`:feature-reader:desktopTest` 467 個：全過（唯一失敗是 `theLocalLimitsPickATextWithRandomAccessAndRaiseOnlyItsCap` 仍斷言 `.cbz` 不是隨機存取，已更新為新行為並重跑通過）。
- `SHINSOU_PERF_HEAP=128m`：`--tests '*LocalZ*' '*LocalLargeText*' '*LargeTextImport*' '*LocalRandomAccessTextImportTest'` 通過（含新的 CBZ 192 MiB 測試）；`:composeApp:desktopTest --tests '*DesktopComicArchivePickerTest'` 通過。
- `detektProduct`（六個模組）：本輪改動的檔案沒有新發現；仍會失敗的 `:data-content`／`:feature-reader` 是並行工作線尚未收斂的檔案（`TextOutline.kt`、`EpubStagingInput.kt`、`LocalLargeText.kt`、`stageNewEpub`）；`check_baselines_shrink.sh HEAD`：unique 1218→1197、android 1067→1048、iosMainSourceSet 35→33（沒有增加）。
- `:composeApp:compileDebugKotlinAndroid` 通過；`:domain／:data-content／:feature-reader／:ui-core／:ui／:composeApp:compileKotlinIosSimulatorArm64` 通過。

**沒做／限制**：M3 的取消視窗沒有可在 JVM 重現的測試（iOS 專屬程式碼只編譯）；Android／iOS 實機沒測；自動模式不猜日文／韓文碼表；`IMPORT_SKIP_NOTE_TEXT` 的措辭（「短文字視為說明檔」）沒有為「非說明檔名稱的短文字」另外改寫；檔名編碼覆寫只影響之後選取的 ZIP，不改已匯入書的書名。

### 9.E 審查修正（第三輪）— 身分與分章：#1、#2、#3、#7，與 H2／H3 的部分缺口

審查原文在 `/tmp/shinsou-drive/review-round3.md`（僅本機）。測試文字皆為合成，無書中文字。

| 項目 | 問題 | 改了什麼 | 檔案 |
|---|---|---|---|
| 1 EPUB 補回會移除另一個版本 | 同一個 EPUB 在書庫裡有富文字與版面兩本；僅中繼資料還原後批次重匯，`stageRichBook` 找到缺本文的富文字計畫，卻仍丟出 `LocalEpubRichConversionRequired`，把版面那本轉換並 `removeFromLibrary`（書庫 2→1） | 補回缺本文的富文字（`heldRichPlan != null`）時跳過「書庫有同檔 EPUB → 轉換」這一步：直接以該 publication 的儲存計畫暫存，走原本的 `commitStaged → restoreBody`（原授權檢查 `requireOfflineStoreUnderRestoredGrant` 不變）；兩個版本都留著，版面那本不被碰（本文仍缺，等它自己的重匯） | `EpubStagingInput.kt` |
| 2 CBZ 舊鍵可能撞到別本、缺本文的舊書補不回 | 舊版（Okio 把每個名稱當 UTF-8）的身分是「名稱含 U+FFFD」；真的含 U+FFFD 的 UTF-8 CBZ 與 CP437 的 `über.jpg` CBZ（頁面位元組相同）得到同一個舊鍵 → 兩個檔案變一本；反過來，缺本文的舊版書被 `reusablePublication` 排除，重匯又多一本 | 見下「CBZ 身分」。新增 `Acquisition.sourceEvidence`（可空、為空不寫入）與 `ImageSequenceIdentity.rawSourceId`；`prepareImageSequence` 改為「現行鍵 → 同來源證據 → 舊鍵（須通過證據檢查）→ 缺本文者補回」；舊版建立的書（沒有證據）缺本文時以**它自己的舊名稱與順序**重新暫存（`LocalImagePageSource.withLogicalName`），manifest／resource id 與原本相同，所以 `restoreBody` 補回同一個 publication | `domain/.../PublicationModels.kt`、`ContentTransactions.kt`、`ImageSequenceAcquisitionService.kt`、`ImageSequenceIdentity.kt`、新檔 `LocalImageSequences.kt`、`ArchivePages.kt`（`rawNames()`）、`LocalContentManager.kt` |
| 3 未切版遮住缺本文的切分版 | `isUnsplitTitleKept` 在列舉切分候選之前就決定，同一來源的可讀未切版因此蓋過缺本文的切分版（沒有補回） | `heldTextChoice`：同一來源的未切版與切分版（檔案本身的 id，不含正規化文字的雙胞胎）一起排序：缺本文者優先；兩者都缺 → key 較小者（穩定，與儲存列舉順序無關）；兩者都可讀 → 與以前一樣保留未切版。大檔路徑同一規則（`splitOutranksUnsplit`）。文件更正：`largeImportId` 與 `splitImportId` 只在**單章計畫**不同（兩章以上逐字相同）；0011、0012 內「id 改為 largeImportId 所以變了」的敘述改為真正的原因：計畫帶大檔規則版本，計畫摘要因此不同 | `LocalTextSplitStaging.kt`、`LocalTextResolver.kt`（`HeldTextChoice`）、`LocalLargeText.kt`、`docs/architecture/0011`、`docs/reports/0012` |
| 7 偵測門檻既漏又濫 | 與書名黏著的三個真標題全漏；八個提到章號的散文句全變章；正文句中的「部」讓 37 章後的 4–6 清單重新起算為章 | 見下「分章」 | `TextOutline.kt`、`TextOutlineOptions.titleHint`、`LargeTextPlan.kt`、`LocalTypedContentController.kt`（`StagingInput.title`）、`LocalTextSplitStaging.kt`、`LocalLargeText.kt`、`LocalTextLibrary.kt`、`LocalTextMigration.kt`、`ReaderToc.kt` |

#### CBZ 身分（#2）

- **證據** `ImageSequenceIdentity.rawSourceId(rawNames)` ＝ `local-archive-source:sha256:<hex>`：封存類型，加上依**原始名稱位元組**排序後每頁的（名稱位元組的 hex、頁面 SHA-256、大小）。與檔名編碼無關：同一個封存以任何碼表讀出的名稱都得到同一個值；名稱不同（真的 U+FFFD ≠ CP437 的 `ü`）或頁面不同則不同。
- **何時寫入** 只在「名稱不是 UTF-8（`legacyPages() != null`）」或「頁面名稱含 U+FFFD」時，寫進 `Acquisition.sourceEvidence`（新的可空欄位，`EncodeDefault.NEVER`：其他書的 JSON 與以前逐位元組相同；降版代價只及這種少見的書，與 `splitPlanJson` 同型）。UTF-8 名稱的封存（幾乎全部）沒有任何變化。`ContentTransactions` 的「同 acquisition 的後續提交」比對加入此欄位。
- **查找順序**（`resolveImageTitle`）：(1) 現行名稱的鍵，可讀 → 沿用；(2) 書庫中 `sourceEvidence` 與本封存相同的書（改選檔名編碼重試、先 AUTO 後 SHIFT_JIS 都落在這裡，不論鍵為何）；(3) 舊版名稱的鍵，**只有在該書沒有證據（舊版建立）或證據與本封存相同時才接受**；證據不同 → 不合併，另建一本（兩個 CBZ 的真 U+FFFD／CP437 情境得 2 本）。缺本文時：現行鍵缺本文 → 照原流程補回；否則舊鍵的書缺本文 → 用它的舊名稱與順序暫存後補回。
- **無法驗證的舊版書**：舊版沒有存任何來源證據（只有頁面 blob 摘要與頁面邏輯名稱），所以「沒有證據」的舊鍵書無法確認是 CP437 還是真的 U+FFFD。決定：**接受**（視為舊版建立的書）。理由：舊版對這兩種封存本來就給同一個身分（同一本）；不接受等於讓每一本舊版匯入的非 UTF-8 CBZ 在重匯時多出一本，正是 `legacyPages` 要避免的；新版建立的同類書一律有證據，不會被誤合併。沒有做「請使用者確認」的 UI（需要新的問題型別與三端畫面）。
- **限制**：缺本文且以另一種檔名編碼重選時（書在別的鍵下、名稱與現行不同），不補回該書（無法重現它當時的名稱）：會另建一本；有本文則照上面第 (2) 步沿用。
- **給編碼覆寫流程的 API**：`ArchivePages.rawNames()`（與 `pages`／`sources` 同序）→ `LocalTypedContentController.prepareImageSequence(..., legacyPages, rawNames)`（`LocalContentManager.prepareImageWork` 已傳入；覆寫編碼只要照常用該編碼開封存並建立 `ArchivePages` 即可，重匯身分自動依證據解析）。

#### 分章（#7）

- **書名／檔名當前綴證據**：`TextOutlineOptions.titleHint`（匯入檔名去副檔名，或儲存的出版品標題）。「只靠空白或直接黏著」的鬆前綴，若與書名相符（去標點／空白後，任一方包含另一方，或兩者有 ≥4 字的共同連續字串）就成立，不再需要重複 ≥4 或 ≥8 行；句號收尾的鬆前綴行，須整本有 ≥3 行帶書名的此類行才成立（此時同一本書其他寫法的書名變體也成立）。**這是偵測的輸入**：同一份文字不同書名可得到不同計畫，所以每個呼叫端都傳「該書儲存的書名」——匯入（記憶體與大檔）、詢問預覽、詳情頁重新切分（`source.title`）、背景搬移（`source.title`）、閱讀器目錄（unsplit 書，用顯示標題）。計畫摘要不含書名，已匯入的書重匯一律走已儲存的計畫（9.A），所以改檔名不會讓同一本書換章界；只有「書庫沒有該書、以另一個檔名匯入」才可能得到另一種切法。偵測器版本維持 1（理由同 9.C）。EPUB 富文字的偵測（`richOutlinePlans`）沒有傳書名（書名來自 metadata，且有儲存計畫為準），行為不變。
- **移除「≥8 句」放行**：原本「句號收尾的鬆前綴行 ≥8」就成立，八句「我讀完 第N章 才去吃飯。」因此全部變章。現在句號收尾的行只在上述書名證據成立、或同名字首已在 ≥4 行非句號行出現過（標題後面黏著第一句話，名稱是同一個）時成立。
- **數字回聲**：前綴本身含與標題相同的章號（`Ch. 721 … 第 721 章 …`）就成立：標題重複寫了自己的號碼，句子不會這樣。
- **重新起算的線索只認「部分名稱」行**：`namesARestart` 不再以「該行含 `卷`／`部`」判斷；只認 (a) 以外傳／番外／特別／後記／支線／續篇／尾聲／終章／외전／번외／에필로그 等詞開頭（可在《書名》之後）、或整行無句子標點含該詞；(b) 寫成卷的形式：`第N卷`、`第N部`、`卷N`、`上／中／下卷（部）`。「這部作品一直很受歡迎。」「她是公司的部長」都不是。目錄結構（`followsContents`）與卷號（`volumeChanged`）的路徑不變。

**真實批次**（標籤 `r4raw`／`r4ext`，`SHINSOU_PERF_HEAP=512m`，與 `r3`、`r2` 比較）：raw 109 列、ext 72 列，皆 0 失敗、0 OOM。EPUB 無變化。

| 書 | r2 → r3 → r4 | 原因（逐筆對過 `/tmp/shinsou-drive/raw` 的原檔） |
|---|---|---|
| `W 我和男主們被困在荒島上`（raw、ext） | 187 → 184 → 184 | 三行 `第十二章 連活著都覺得費勁的集體生活`（夾在第 49、50 章之間）、`第 13 章 不信任與爭執`（夾在 56、57 章）、`第 21 章 毒氣`（夾在 115、116）：章號與位置完全不符，且 12、13、21 在正文裡已各出現過一次（重複／錯置的標題）；沒有目錄、卷或外傳的理由，仍不算章。**沒有回復**（要回復就必須接受任何「較小的重複號碼」，正是審查指出的「4–6 清單重新起算」） |
| `青梅竹馬1-874潤色`（raw、ext） | 393 → 390 → **392** | `Ch. 721／738／794 … 第 N 章 日期 內文。` 三行因「前綴含相同章號」回復；剩下一行 `第 7 章 天下第一的青梅竹馬/第 7 章 5 月 8 日 …`（位置在第 798、800 章之間，**章號原稿手誤，應為 799**）仍不算章（損失 1 章，內容併入前一章） |
| `冬城小囚犯-人工(含外傳)c`（ext） | 192 → 188 → **191** | 四行「書名變體＋第N話」（書名被機翻成 `冬堡的嬰兒囚犯大人`／`殿下` 等，與檔名無共同字串，但同名字首在其他 ≥4 行出現）回復三行；`冬堡的嬰兒囚犯大人外傳第3話`（名稱＋外傳黏著、只出現一次）仍不算 |
| `過分稱職的扮演了養女角色`（raw） | 127 → 127 → 127 | 第一版新規則曾使它掉到 104（書名每章寫法略異、各行句號收尾，原靠「≥8 句」成立）；改為書名共同字串（`養女角色`，≥4 字）後恢復 127 |
| `算命公女-潤色（含番外）`（ext） | 257 → 255 → **256** | 回復一個因書名證據成立的標題 |
| `傳奇學院是優等生-人工1-1162` | 1164 → 1163 → 1163 | 同 9.C（單字手誤前綴的誤判消除；`873.` 純數字行為章） |
| `殘命天才-人工(完結)` | 821 → 820 → 820 | 同 9.C（句中提到章號的散文句，`知道還有第821章`） |
| `用無線連接的飛機杯自瀆-人工` | 627 → 622 → **621** | `第601／640／656／762章` 等是「公告時間」之後的一串錯置號碼（`第21章`、`第259章`、`第656章`…），都不是章；`第656章` 在 r3 因其前 300 字內有含「部／卷」的短行而被誤收（舊的重新起算線索），現在拿掉 |
| `穿越到了不認識的漫畫裡-人工` | 479 → 476 → **475** | `第三十一章`（夾在 `第309章` 與 `第312章` 之間，原稿手誤，應為 310／311）：r3 因其前 300 字內有含 `卷`／`部` 的短行而誤收（舊的重新起算線索），現在不收；其餘同 9.C。**這是真章被丟掉**（章號手誤，無從區分於提到章號的獨立一行） |
| `重生唐門養蠱-人工1-446` | 442 → 442 → **441** | `　第四十一章`（夾在 `第四百一十章` 之後，應為四百十一，原稿手誤漏「百」）：同上，r3 的誤收被拿掉，**真章被丟掉** |
| 備份 zip 內的青梅竹馬 | 378803 → 378800 → 378802 | 同上（字元數） |

**回復不了的真章共 4 個**（`第 7 章`、`第三十一章`、`第四十一章`，與 `冬堡…大人外傳第3話`）：都是原稿章號手誤或名稱只出現一次的真標題，與「正文中提到章號的獨立一行」在字面上沒有可靠區別；這是審查指定的取捨（寧可併入前一章，也不讓散文或引用清單變章）。

#### H2／H3 的部分缺口：舊版 `epub-text-v1`（EPUB 純文字）缺本文

`epub-text-v1:` 的「EPUB 當純文字」匯入（`EpubPlainText.kt`，docs/architecture/0009 §3.10）在 HEAD 與 master 都沒有（檔案是這條分支的未提交內容），所以**沒有任何已發行版本能產生這種書**；目前也沒有任何匯入器產生。只有從本分支的開發版備份還原的書才可能有。批次遇到缺本文的這種書仍走原路（不在 `heldEpubText` 補回範圍，也不誤為富文字）；單檔互動匯入走既有的「升級為富文字」詢問（`offerUpgrade`，需要使用者的話）。**不處理，只記錄**：要補回它需要重現舊的純文字抽取（已凍結的範圍外）。

#### detekt 的「analysis errors」（domain 9、feature-reader 15、data-content 165）

用 detekt 的 debug 模式（init script 對 `Detekt` 任務設 `debug = true`）看實際訊息：都是型別解析工具的限制，不是程式碼的問題，且**沒有一個在本輪改動的檔案**。(1) `unresolved reference 'serializer'`、`cannot infer type for type parameter`：kotlinx.serialization 編譯器外掛沒有套用在 detekt 的分析（`RichTextLayoutCodec.kt`、`ExternalEpubSpineMetadata.kt`、SQLDelight 產生的 `content/table/*.kt` 等）；(2) `expect and corresponding actual are declared in the same module`、`has no corresponding expected declaration`：`jvmCommonMain` 與 `commonMain` 被合併分析（`RightsLock`、`RawInflater.jvm.kt`、`EpubBrowserView`、`JmBitmapTransform`、`ScratchFileLock` 等）；(3) 少數 `needs opt-in`。後果：這些**檔案本身**的、需要型別解析的規則可能漏報；本輪改動的檔案（`TextOutline.kt`、`LocalImageSequences.kt`、`LocalTextSplitStaging.kt`、`LocalTextResolver.kt`、`EpubStagingInput.kt`、`PublicationModels.kt`、`ContentTransactions.kt`、`ImageSequenceAcquisitionService.kt`、`LocalLargeText.kt`、`ReaderToc.kt`）沒有任何分析錯誤，所以它們的檢查是完整的。沒有為此改動建置設定（不在本輪範圍）。data-content 的數目由 165 增為 175 來自並行工作線新增的 expect/actual 檔案。

#### 新增與更新的測試

- `LocalReimportEpubTest`：富文字缺本文、版面同在書庫 → 單檔與批次重匯都補回富文字、書庫仍 2 本、兩個 publication 都在、版面那本不動（仍缺本文）；補回富文字時仍受還原授權檢查（禁止離線儲存 → 失敗、2 本不變）。（以暫時拿掉修正驗證：失敗。）
- `LocalCbzIdentityTest`（新，7 個）：真 U+FFFD 的 UTF-8 CBZ 與 CP437 `über.jpg` CBZ（頁面相同）→ 2 本（兩種匯入順序）；同一封存以 AUTO、再以 AUTO、再以 SHIFT_JIS → 1 本；證據只寫給名稱不是 UTF-8 或含 U+FFFD 的封存；舊版建立（沒有證據）的書缺本文 → CP437 CBZ 重匯補回同一個 publication、舊證據不變；舊版建立的可讀書 → 不多出一本；新版建立、含真 U+FFFD 的書缺本文 → CP437 封存另建一本；同一組原始名稱的另一種讀法 → 同一本，原始名稱不同 → 另一本。
- `LocalReimportIdentityTest`：同一來源的未切版與切分版——只有切分版缺本文（補回切分版）、只有未切版缺本文（補回未切版）、兩者皆缺（key 小的先補回，下一次補回另一個）、兩者皆可讀（保留未切版）。
- `TextOutlineRestartAndPrefixTest`：三個黏著書名的真標題（有書名成立、無書名不成立、他書名不成立）；八個散文句仍不是章（有／無書名）；書名寫法略異加句號；句中含「部／卷」的三種散文不讓 4–6 重新起算；部分名稱行（外傳、【番外篇】、《書名》外傳、第二部、卷二、下卷、外傳 一、특별）讓號碼重新起算；章號回聲；句號行借同名字首。
- 黃金檔（`TextOutlineGoldenTest`）、`TextOutlineTest`、`TextOutlineWornHeadingsTest` 沒有改預期。既有測試只改了簽名（`defaultSplitPlanner`／`migrationPlanner` 多一個 `title` 參數）。

#### 驗證

```
export ANDROID_HOME=~/Library/Android/sdk
./gradlew :domain:desktopTest :data-content:desktopTest :feature-reader:desktopTest :composeApp:desktopTest :ui-reader:desktopTest :feature-library:desktopTest
./gradlew :domain:compileKotlinIosSimulatorArm64 :data-content:compileKotlinIosSimulatorArm64 :feature-reader:compileKotlinIosSimulatorArm64 :ui-reader:compileKotlinIosSimulatorArm64   # 通過
./gradlew :domain:detektProduct :data-content:detektProduct :feature-reader:detektProduct :ui-reader:detektProduct :composeApp:detektProduct  # 通過
bash scripts/ci/check_baselines_shrink.sh HEAD     # unique 1218 -> 1197，desktop 1134 -> 1115，android 1067 -> 1048（沒有增加）
SHINSOU_REAL_BOOKS_DIR=/tmp/shinsou-drive/{raw,ext} SHINSOU_REAL_BOOKS_TAG={r4raw,r4ext} SHINSOU_PERF_HEAP=512m \
  ./gradlew :feature-reader:desktopTest --tests '*RealBookBatchImportTest*' -i
```

**限制**：書名證據是啟發式（≥4 字共同字串、句號行要 ≥3 行、同名字首 ≥4 行），依本機 109 個真實檔案調整；缺本文且換檔名編碼重選的 CBZ 會另建一本；沒有做「無證據舊書的使用者確認」；EPUB 富文字偵測沒有書名輸入；章號手誤的真章（見上）仍會併入前一章。

### 9.F 審查修正（第三輪）— ZIP／暫存／編碼覆寫：#4、#5、#6、#8、#9

| 發現 | 修正 | 測試／驗證 |
|---|---|---|
| 4 資料描述子缺漏連累下一本 | `ZipEntryRegions.kt`：找不到符合的描述子時，該項目的區段止於資料尾（不再把猜的描述子長度算進區段），只有它是 `DESCRIPTOR_MISMATCH`；真正的重疊仍標記 | `ZipEntryRegionsTest`：新增「描述子被切掉、資料緊接下一個本地標頭」（只拒第一本）與「資料宣告過大、伸進下一個標頭」（仍拒下一本為 `OVERLAPPING_DATA`）；原本零填滿的測試保留並改為涵蓋相鄰情形 |
| 5 跨程序清理刪到活的暫存 | `ImportScratchDirectory`＋expect/actual `ScratchFileLock`（JVM／Android：`FileChannel.tryLock`；iOS：`flock(LOCK_EX\|LOCK_NB)`）：session 第一個檔案前先建立並鎖住 `<session>.lock`；`sweepStale` 對非本程序活著的 session 試取鎖，取不到 → 活著，整組不動；取得 → 擁有者已死，連檔案與鎖檔一起掃；上鎖後確認鎖檔還在，否則換名重來（避免與別程序的清理競態）；程序內登記簿與鎖保留 | `ImportScratchTwoProcessTest`（兩個 JVM：一個活、一個被 `destroyForcibly`；第三方清理後活的還在、死的被掃、活的結束後目錄為空）；`LocalZipBooksImportTest` 的取消測試改為只算 `.tmp`（旁邊多了鎖檔） |
| 6 檔名編碼覆寫不一致 | 單一 `.cbz` 也走批次；`legacyName` 改為「非 ASCII 且無 UTF-8 旗標、無 Unicode Path」（合法 UTF-8 位元組也算）；摘要在「一本成功」但名稱是真的猜了碼表（`ZipBookArchive.guessedNames`、`LocalBatchImportLog.guessedNames`）時取代直接開書；重選沿用原匯入的同步／TXT 編碼選項（`LocalImportActivity.importOptions`）；覆寫編碼本來就由批次規劃傳給 `ZipBookArchive.open`（單檔 `.cbz` 現在也經過它） | `ZipBookArchiveTest`（無旗標的合法 UTF-8 名稱仍標記；`guessedNames`）、`LocalImportSummaryTextTest`（`.cbz` 是批次、`soleBookToOpen`、重選保留選項）、`LocalZipBooksRound3Test`（單一 CBZ 批次的 `legacyNames`／`guessedNames`、同一 Shift_JIS CBZ／ZIP 先自動再覆寫＝同一本書）。「同一本書」依賴另一條線的 CBZ 原始封存位元組識別（發現 2）；本輪結束時這兩個測試在目前工作樹通過 |
| 8 `contains("說明")` 靜默略過書名 | `isReadmeName` 只認整個檔名（去副檔名、大小寫、空白標點、結尾數字）剛好是說明檔名稱；`愛的說明書.txt` 等一律列出；`IMPORT_SKIP_NOTE_TEXT` 的 9 語系措辭改為「漫畫頁面旁的文字檔」（不再說是說明檔） | `LocalZipBooksRound3Test`（`愛的說明書.txt` 被列為 `NOTE_TEXT`、一批說明檔名與非說明檔名）、`LocalZipBooksRound2Test` 更新 |
| 9 沒有期望檔也「通過」 | `RealBookBatchImportTest`：`SHINSOU_REAL_BOOKS_MODE=accept`（有期望檔時預設）要求每個 ZIP 有期望行、書名／略過／失敗以**完整名稱與數量**比對、期望檔指到不存在的檔案也失敗、通過印 `ACCEPTANCE PASS`；`discover`（無期望檔）只盤點：列 `BOOKS_INVENTORY`、寫 `*.zipbooks.tsv`、印 `ACCEPTANCE NOT RUN`；`accept` 沒有期望檔直接失敗 | 見下 |

**17 個真實 ZIP**（`SHINSOU_REAL_BOOKS_EXTENSIONS=zip`、`SHINSOU_PERF_HEAP=128m`）：discover 盤點得 63 本、0 略過、0 失敗，與既有期望檔 `/tmp/shinsou-drive/expect/zips.tsv`（63 行 `book`，格式不變、無須改）逐行相同；以它跑 `accept`：17／17 `BOOKS_OK`、`ACCEPTANCE PASS`；刪掉一行（`世上最好的青梅竹馬- 人工1329-1446`）再跑：失敗（`the books are not the expected ones: got […](3), expected […](2)`）。

**驗證**：`:data-content／:ui／:ui-core／:composeApp:desktopTest` 通過；`:feature-reader:desktopTest` 本輪相關的類別（`LocalZipBooks*`、`*Batch*`）通過，全跑時僅有並行工作線（發現 1、3：`LocalReimportEpubTest`、`LocalReimportIdentityTest`）的新測試尚未收斂而失敗；`:domain／:data-content／:ui／:ui-core:detektProduct` 無發現（`:feature-reader` 只剩並行工作線的 `LocalTypedContentController`／`LocalTextSplitStaging`）；`check_baselines_shrink.sh HEAD`：desktop 1134→1115、android 1067→1048、iosMainSourceSet 35→33（沒有增加）；`:composeApp:compileDebugKotlinAndroid` 與 `:domain／:data-content／:feature-reader／:ui-core／:ui／:composeApp:compileKotlinIosSimulatorArm64` 通過。

**沒做／限制**：iOS 的 `flock` 實作只編譯、沒有實機或模擬器跑；Android 的檔案鎖沒有實機測；單一 UTF-8 無旗標名稱的單本 ZIP／CBZ 仍直接開書（摘要的覆寫入口只在多本、失敗、略過或名稱真的被猜時出現）；摘要重選仍需再選一次檔案。

### 9.G 審查修正（第四輪）— 身分、分章、索引：#1、#3、#4、#6、#7、#8

審查原文在 `/tmp/shinsou-drive/review-round4.md`（僅本機）。測試文字皆為合成，無書中文字。#2、#5、#9、#10、#11 由另一條線處理（見 9.H）。

| 項目 | 問題 | 改了什麼 | 檔案 |
|---|---|---|---|
| 1 CBZ 現行鍵繞過證據 | CP437 的 `über.jpg` CBZ 先匯入，再匯入頁面相同、名稱以 UTF-8 存的 CBZ：現行鍵相同就直接沿用，沒比對原始名稱位元組 → 兩個封存變一本；沒有證據的舊版書（真的 `�`）也吞掉 CP437 版 | 現行鍵、證據索引命中、舊鍵**都先過來源證據**才算同一本（`verdictOf`）：有證據 → 必須與本封存相同；沒有證據的現行鍵書只在本封存的名稱與舊版讀法相同（`legacyPages == null`）時才算；舊鍵書沒有證據 → `UNVERIFIED`。證據衝突（現行鍵被另一個封存占用）→ 改用只由來源推導的穩定鍵（`ImageSequenceIdentity.importIdBySource`：與檔名編碼無關），並寫入證據，所以兩個封存永不合併、各自再匯入都找得到自己那本。無證據的舊版書（`UNVERIFIED`）：可讀 → **不靜默合併**，另建新書並記錄（`PreparedTypedImport.possibleDuplicateOf`＝可能是複本的那本；新書寫入證據）；缺本文 → 補回（補的頁面與它原本的位元組、名稱逐一相同，不會丟東西）。沒有做確認 UI（可選項） | `LocalImageSequences.kt`、`ImageSequenceIdentity.kt`、`LocalTypedContentController.kt`（`possibleDuplicateOf`） |
| 3 跨編碼重選缺本文的 CBZ | AUTO 匯入 Shift_JIS 漫畫、僅中繼資料還原、再以 Shift_JIS 重選：證據相同但只在「可讀」分支生效 → 1→2 本 | 證據命中缺本文的書時，把原始條目對映回該書儲存的 manifest：對每一種讀法（現行、舊版、使用者可選的每個檔名編碼，`ArchivePages.alternativeNamings`／`ZipBookEntry.pathReadAs`）與每個可能的匯入 id，驗證**每一頁的 resource id（由名稱推導）、頁面摘要與大小**都與儲存的 manifest 一致（`refillPlan`／`reproduces`），通過才用該命名重新暫存並 `restoreBody` 補回原 publication；沒有任何讀法能重現就不補（另建一本）。舊版書的補回也走同一個驗證 | `LocalImageSequences.kt`、`ArchivePages.kt`、`ZipBookArchive.kt`（`pathReadAs`）、`LocalContentManager.kt` |
| 4 格式與備份 | `sourceEvidence` 寫進 publication／acquisition JSON 與備份 JSON，舊版解碼器 `ignoreUnknownKeys=false` 會在欄位上失敗；同步 v3 未帶 | 使用者決定舊版不必讀新資料：舊版要乾淨地拒絕。資料庫：格式 **7**（`SOURCE_EVIDENCE_VERSION`，與格式 6 同一種「用到才標記」：第一個帶證據的 acquisition 寫入的交易升級；舊版 `SchemaTooNewException`「format 7, up to 6」）。備份：含證據的書庫一律以格式 **3**（分段，container version 2）寫出，只讀格式 2 的舊版以 container 版本拒絕；沒有證據的書庫仍是格式 2、逐位元組不變。同步 v3 由另一條線處理（9.H） | `ContentTransactionSchema.kt`、`ContentPublicationTables.kt`、`PortableContentBackupV3.kt`（`hasSourceEvidence`）、`PortableContentBackupV2.kt` |
| 8 匯入掃描整個書庫 | 匯入新漫畫在交易鎖內 `allOutlines()` 解碼每本書的 JSON | 新的索引表 `content_source_evidence`（見 0011 §8.9）：寫 publication 的交易維護、隨 publication 刪除（外鍵 cascade＋明確刪除）、舊資料庫開啟時補建；`PublicationStore.findBySourceEvidence` 只讀命中的書。量測見下 | `ContentTransactionSchema.kt`、`ContentPublicationTables.kt`、`ContentTables.kt`、`SqlDriverContentTransactionStore.kt`、`ContentFoundationRuntime.kt` |
| 6 EPUB 版本排名 | 富文字與版面兩個版本都缺本文：第一次批次補回富文字，第二次批次又回傳富文字、版面永遠缺（`heldEpubText` 在 `heldLayoutIsSplit` 之前就回傳）；可讀的未切版版面也遮住缺本文的切分版 | `heldEpubText` 把同一檔案的所有版本（富文字、版面的未切與切分、舊版純文字不可補）放在一起排名：缺本文者優先，同為缺本文取 key 最小者（穩定，與儲存順序無關），每次匯入補回一個、下一次補另一個；選到版面版本時交給 `stageEpub`（`heldLayoutIsSplit` 也改為同一個 key 順序；可讀的未切版不再遮住缺本文的另一個版面版本）。都可讀 → 與以前一樣保留富文字／純文字 | `EpubStagingInput.kt`、`LocalEpubReadingProbe.kt`（`HeldTexts.layouts`）、`LocalTypedContentController.kt`（`stageEpub`） |
| 7 偵測 | 三個真標題以 `。` 收尾 → `titledSentenceLike` 全域成立 → 五個無關的散文句變章；以「番外篇」開頭的正文句（`「番外篇還沒有寫完，請讀者耐心等候。」`）讓 37 章後的 4–6 清單重新起算 | 句號收尾的鬆前綴行改為**逐行**判斷：整本要有 ≥3 行帶書名的此類行（證據），而且該行自己的名稱要與書名相符（≥4 字共同字串），或是書名的另一種寫法（`resemblesTheBook`：名稱含書名的字元，至少 2 個〔兩個字的名稱 1 個〕且占名稱的三分之一以上；`我讀完` 對 `玻璃之城` 一個也沒有），其他散文句不再因為全域旗標放行；以部分名稱開頭的行（`番外篇`、`外傳`、`第二部`…）現在要做完整的句子形狀檢查（`readsAsSentence`：含 `。；，、…` 等就是句子）才算重新起算的線索。`TextOutlineOptions.titleHint` 的語意與簽名**不變** | `TextOutline.kt` |

#### 身分判定（#1、#3）

| 已存在的書 | 本封存（原始名稱位元組 R、舊版讀法 L） | 結果 |
|---|---|---|
| 現行鍵、有證據 e | e ＝ R | 同一本（可讀 → 沿用；缺本文 → 驗證後補回） |
| 現行鍵、有證據 e | e ≠ R | **另一個封存**：現行鍵被占 → 新書改用 `importIdBySource(R)` 的鍵並寫入證據 |
| 現行鍵、沒有證據 | L 為空（名稱以舊版讀法相同：UTF-8 名稱） | 同一本 |
| 現行鍵、沒有證據 | L 非空（本封存是別的碼表） | 另一個封存（UTF-8 的 `über` 與 CP437 的 `über` 頁面相同、位元組不同，先後匯入皆 2 本） |
| 證據索引命中（任何鍵） | — | 同一本（改選檔名編碼重試、先 AUTO 後 SHIFT_JIS 都落在這裡） |
| 舊鍵、有證據 | 與 R 相同／不同 | 同一本／另一個封存 |
| 舊鍵、沒有證據（舊版建立） | — | `UNVERIFIED`：可讀 → **新建一本並記錄**（`possibleDuplicateOf`，另有一行 `Log.info`），舊書不動；缺本文 → 補回（見上） |

- 缺本文補回的驗證（`refillPlan`）：命名 × 匯入 id 的每個組合，要求儲存的 manifest 每一頁的 resource id（以該命名與匯入 id 重新推導）、頁面 SHA-256 與大小都相同；`ArchivePages.alternativeNamings()` 提供使用者可選的每個檔名編碼（UTF-8、GBK、Big5、Shift_JIS、CP437）下的名稱與排序。找不到能重現的命名就不補回，另建一本。
- 為什麼「缺本文的無證據舊書」仍補回：補回用的頁面與它原本的位元組與名稱逐一相同（驗證通過才補），不會丟任何東西；不補回則舊書永遠缺本文。可讀的才有「靜默吞掉另一個封存」的問題。
- 沒有做確認 UI（使用者標明可選）；沿用既有 `possibleDuplicateOf` 作為日後介面的資料來源。

#### 量測（#8）

`SourceEvidenceIndexTest.theLookupDoesNotGrowWithTheLibrary`（合成書庫 5,000 本：每本一個 unit，每 50 本是 200 章的切分小說，每 100 本有證據；JVM／SQLite JDBC，本機；三次平均）：**舊作法**（`allOutlines()` 後過濾）約 **100 ms**；**索引**查詢加讀命中那一本約 **4–10 ms**（與書庫大小無關，是索引搜尋；負載高時約 10 ms）。舊作法在交易鎖內解碼整個書庫的 outline，每匯入一本漫畫付一次；現在每次匯入只付一次索引查詢（連 ASCII 名稱的 CBZ 也一樣，書庫再大也是毫秒級），不再掃整個書庫。

#### 真實書籍批次

標籤 `r5raw`／`r5ext`（`SHINSOU_PERF_HEAP=512m`，與 `r4raw`／`r4ext` 比較）：raw 99 列、ext 71 列，結果（SUCCESS／失敗）與章數**逐列相同，0 列差異**，沒有 OOM。過程：第一版（只留「與書名有 ≥4 字共同字串」的逐行判斷）讓 `過分稱職的扮演了養女角色 -人工.txt` 由 127 掉到 117（十行書名每章寫法不同、只共用 `養女`、`角色` 等零散字元的真標題，原本靠全域旗標成立）；加入「書名的另一種寫法」（`resemblesTheBook`）後恢復 127，其餘所有書不變。因此對這 170 個檔案而言，「逐行」與「全域」沒有差別；差別只在審查指出的人工合成情境（無關散文句不再變章）。批次的 `*.zipbooks.tsv` 內容格式不同是另一條線（9.H）改了盤點格式，與本輪無關。

#### 版本與相容性

- 資料庫：`content_transaction_schema` 格式 5 → 帶證據時 **7**（用到才標記；`readsUpTo` 7；舊版「format 7, up to 6」拒絕）。新增資料表 `content_source_evidence`（舊版不讀、不需要）。
- 備份：含證據的書庫 → **格式 3**（分段，container version 2）；其餘不變（格式 2）。
- 同步 v3：本輪沒有改（9.H）。
- `TextOutlineOptions.titleHint`：語意與簽名都沒有改，書名持久化與各重算路徑由 9.H 負責。

#### 新增與更新的測試

- `LocalCbzIdentityTest`（12 個，新增 5）：現行鍵不繞過證據（CP437／UTF-8 兩種順序、各再匯入一次仍 2 本）；無證據舊書可讀 → 另建一本並且舊書不動（再匯入不產生第三本）；`possibleDuplicateOf` 記錄；另一來源缺本文兩本各自補回；缺本文的 Shift_JIS 漫畫以 AUTO、SHIFT_JIS 任一方式重選都補回原 publication。
- `LocalZipBooksRound2Test`：「舊版以 Okio 名稱建立的書」由「同一本」改為「不靜默合併」（有意的行為變更）。
- `LocalReimportEpubTest`：富文字＋版面都缺本文 → 兩次批次各補回一個、書庫 2 本、都可讀；三次批次仍保留富文字。
- `SourceEvidenceIndexTest`（data-content，5 個）：無證據的資料庫維持 5、有證據標 7 且舊版拒絕；索引只找出該證據的書；以 REPLACE 圖譜替換後索引跟著走；舊資料庫開啟時補建並標記；5,000 本書庫的量測與正確性。`SchemaMigratorTest`：新版本讀到 7、更新的版本仍拒絕。
- `PortableContentBackupV2Test`：含證據 → 格式 3，沒有 → 格式 2。
- `TextOutlineRestartAndPrefixTest`（新增 3）：三個以 `。` 收尾的真標題＋五個散文句只留三個（有書名／無書名／另一種寫法）；以部分名稱開頭的句子（`「番外篇還沒有寫完，請讀者耐心等候。」` 等四種）不讓 4–6 重新起算；`番外篇 一`、`番外篇：初遇`、`【番外篇】 日常`、`外傳 1` 仍讓號碼重新起算。既有的黃金檔與正反測試沒有改預期；`aBookWhoseTitleIsWrittenADifferentWayInEveryHeadingStillHasItsHeadings` 維持原樣通過。

#### 驗證

```
export ANDROID_HOME=~/Library/Android/sdk
./gradlew :domain:desktopTest :data-content:desktopTest :feature-reader:desktopTest :feature-library:desktopTest :composeApp:desktopTest   # 通過
./gradlew :data-content:compileKotlinIosSimulatorArm64 :feature-reader:compileKotlinIosSimulatorArm64 :feature-library:compileKotlinIosSimulatorArm64 :composeApp:compileDebugKotlinAndroid   # 通過
./gradlew :data-content:detektProduct :feature-reader:detektProduct :feature-library:detektProduct   # 本輪改動的檔案無發現（見限制）
bash scripts/ci/check_baselines_shrink.sh HEAD     # unique 1218 -> 1197，desktop 1134 -> 1115，android 1067 -> 1048，iosMainSourceSet 35 -> 33（沒有增加）
```

**限制**：無證據的舊版書可讀時，再匯入同一個 CP437 封存會多一本（有意，使用者決定；沒有確認 UI）；沒有任何命名能重現的缺本文書不補回；`detektProduct` 在 `:feature-reader` 還報 `LocalContentManager` 的 `LargeClass` 與另一條線檔案（`LocalSyncedSources`、`SyncedLocalSource`、`sameSplitPlanJson`）的發現，非本輪檔案；`resemblesTheBook` 是啟發式（名稱至少共用書名 2 個字元），章號手誤與書名完全不相關的變體仍會併入前一章。

### 9.H 審查修正（第四輪）— 暫存、同步、介面：發現 2、5、9、10、11

審查檔：`/tmp/shinsou-drive/review-round4.md`。設計與規則見 `docs/architecture/0011-unbounded-local-import.md` §8.10。（CBZ 身分／證據索引／備份格式 3／EPUB 版本排序／偵測是另一條線的 9.G。）

| # | 改了什麼 | 測試 |
|---|---|---|
| 2 暫存別名刪到活的暫存（macOS JVM 可重現） | `ImportScratchDirectory` 的登記簿以真實路徑為鍵；JVM `ScratchFileLock` 有程序內已持鎖集合（真實路徑＋檔案鍵），不對已持有的檔案重開 channel（JVM 的鎖是每程序每檔案的，重開再關會放掉擁有者的鎖）；iOS `flock` 是每個開啟描述的，第二次 `open` 的 `flock` 失敗且不影響擁有者，只加註解（只編譯） | `ImportScratchTwoProcessTest.aSweepThroughASymlinkAliasInTheSameJvm…`：同 JVM 經符號連結別名掃描回傳 0、檔案仍在；第二個 JVM（`ScratchOwnerProcessMain … sweep`）掃描也回傳 0；結束後清乾淨 |
| 5 檔名線索讓各裝置的首次匯入 id 不同（保留檔名線索） | `TextSplitPlan.titleHint`（可空、空則不寫入、**不計入摘要**）；每條重新找章節的路徑用存起來的線索（重切預覽、背景轉換、重匯預覽、閱讀器目錄〔`tocTitleHint`〕、使用者編輯過的計畫〔`LocalTextSplitQuestion.titleHint`〕、大文字）；沒有線索的舊計畫 JSON 與摘要不變（既有黃金測試未改）。同步 v3：`local:` 書庫記錄加欄位 `source`（`{"v":1,…}`：沒切分，或計畫摘要＋線索＋小於 6,000 字元時的完整計畫）；收方 `waitingLocalSources()` → 匯入端 `syncedSources`：同一個檔案不論檔名都得到同一個出版品鍵與章節 id，停著的 `local_content_missing` 之後套上 | `LocalTitleHintSyncTest`（兩個資料庫、同樣位元組、不同檔名：沒有同步時是兩本；有來源時同一出版品、同樣章節 URL，計畫整份送來與只送摘要＋線索兩種；沒切分的書在會切分它的檔名下仍不切；摘要不符的來源不採用；大文字路徑）、`SyncV3LocalSourceTest`（送方欄位、收方讀取、版本不符或讀不懂就忽略、書匯入後停著的書庫與歷史被套上、位置落在同一章） |
| 9 覆寫入口不全、請求只在 More 頁處理 | 單本且名稱為無旗標非 ASCII（含位元組剛好是 UTF-8）時開書後多一則快訊＋按鈕「以其他編碼重新讀取檔名」（顯示摘要）；請求改由全域層 `LocalImportNameEncodingRetry`（`ShinsouApp`）處理，選擇器真的開啟時才放掉；有別的長工作時保留並告知；3 則新字串 × 9 語系 | `LocalImportNameEncodingRetryTest`（步驟判斷、請求直到選擇器開啟才放掉、9 語系皆有翻譯） |
| 10 CBZ 略過清單缺 TXT／EPUB／壞圖片 | `cbzSkipped`（`LocalZipBooks.kt`），`planCbz` 改用它（說明檔規則同 ZIP 漫畫分支） | `LocalZipBooksRound3Test.aCbzTellsTheTxtAndTheEpubItLeavesOut…` |
| 11 `accept` 的假通過 | 期望檔未知的種類在讀檔時報錯；書以壓縮檔內完整路徑比對（`LocalBatchImportLog.importedFrom`）並比數量；`accept` 模式的豁免只來自期望檔（`waive` 行），設了 `SHINSOU_REAL_BOOKS_EXPECTED_FAILURES` 直接報錯 | `RealBookBatchImportTest.anExpectationsFileWithAnUnknownKind…`；真實 ZIP 見下 |

**同步線上格式與版本**：沿用 v1 API、不動伺服器：`source` 只是 `local:` 書庫記錄的一個欄位（欄位名稱／大小在伺服器規格內，見 `shinsou_sync_service/docs/spec/records.md`；該規格檔尚未列出這個欄位，之後可補一列）。值內的 `v`=1 是版本；不認得的版本或讀不懂的值被忽略；舊版 App 不讀、不動這個欄位。**資料格式**：含線索的計畫與來源證據同一種「用到才標記」：內容資料庫格式 7、備份格式 3（疊在 9.G 的 7／3 上，沒有新的版本號），舊版以 `SchemaTooNewException`／container 版本乾淨拒絕。

**17 個真實 ZIP**（`SHINSOU_REAL_BOOKS_EXTENSIONS=zip`、`SHINSOU_PERF_HEAP=128m`、`/tmp/shinsou-drive/zipdir`）：discover 盤點 63 本、0 略過、0 失敗；期望檔 `/tmp/shinsou-drive/expect/zips.tsv` 改寫為新格式（63 行 `book`，值為壓縮檔內完整路徑，63 個互不相同；舊的以書名為值的檔留在 `zips-old-titles.tsv`）；`accept`：17／17、`ACCEPTANCE PASS`。反向檢查：加一行未知種類 `boots` → 讀檔即報錯；刪掉一行 `book` → `ACCEPTANCE FAIL`（「the books are not the expected ones」）；多一行不存在的路徑 → `ACCEPTANCE FAIL`；`accept` 加 `SHINSOU_REAL_BOOKS_EXPECTED_FAILURES=zip` → 報錯「is not a waiver in an acceptance」。

**限制**：兩台裝置各自先匯入同一個檔案（沒有經過同步）得到兩本書，不會被合併；使用者調整過且太大的計畫（> 6,000 字元）與偵測器版本不同的計畫無法由線索重算，此時照沒有同步的方式匯入；`local:` 記錄在這個版本之前已推上去的，要等下次該書庫記錄被標髒才帶 `source`；CBZ／EPUB 不帶來源；iOS 的 `flock` 只編譯；沒有實機測。

**驗證（9.H）**：`./gradlew --continue detektProduct`（全部模組）無發現（detekt 的 ReturnCount／LargeClass／LongParameterList／CyclomaticComplexMethod／MatchingDeclarationName 以重構處理：`LocalContentManager` 把無共享資料庫的圖片作品讀取與儲存拆到 `LocalImageWorks`、`startLocalImport` 拆出 `importPicked`／`importOne`、`nameEncodingRetryStep` 改收 `NameEncodingRetryInputs`；`ReaderScreen.UnifiedReaderSlot` 沿用倉庫既有的 `@Suppress("LongParameterList")` 慣例）；`:data-content／:feature-reader／:feature-sync／:feature-library／:ui／:ui-reader／:composeApp:desktopTest` 全部通過（含新增的 `TitleHintFormatTest`、`PortableContentBackupV2Test` 的備份格式 3 案例）；`check_baselines_shrink.sh HEAD`：android 1067→1048、iosMainSourceSet 35→33、其餘不變（沒有增加）；`:composeApp:compileDebugKotlinAndroid`、`:composeApp:compileKotlinIosSimulatorArm64` 通過。**跨模組同步 E2E 沒做**：`FakeSyncServer`／`TestDevice` 在 `:feature-sync` 的測試原始碼，匯入端在 `:feature-reader`，兩者沒有共用的測試模組；改以兩半各自驗證（`SyncV3LocalSourceTest`：送方欄位→收方讀到來源→匯入後停著的記錄被套上；`LocalTitleHintSyncTest`：兩個資料庫、同位元組、不同檔名、帶該來源匯入→同一出版品、同樣章節 URL）。

### 9.I 最終審查（第五輪）— 3 個嚴重發現已修；中／低項目記為已知限制

審查者：GPT 6.2-Sol（第五輪、最終審查；審查原文未存成檔案）。使用者決定：**只修嚴重項目**，其餘記錄為已知限制。測試文字／壓縮檔皆為合成，無書中文字。

**第四輪項目的判定**：2、3、4、6、7、8、9、10 已修；1、5、11 為部分修正（其缺口即本輪發現 1 與下列限制）。

#### 本輪修正的 3 個嚴重發現

| # | 問題 | 改了什麼 | 檔案 |
|---|---|---|---|
| 1 CBZ 出版品鍵取決於匯入順序 | 同樣頁面、同樣解碼後名稱的 CP437 與 UTF-8 CBZ，在兩個書庫以相反順序匯入：共用鍵 `0331cc72…` 在 A 是 CP437、在 B 是 UTF-8，備用鍵也取決於誰先占用現行鍵；同步 v3 以出版品鍵套用書庫分類／移除狀態，同鍵的單元會拿到對方的書籤與進度。另：兩個都帶有效 Info-ZIP Unicode Path（0x7075）欄位、有效頁名不同但原始後備名稱與頁面相同的封存，因來源索引只看原始名稱而在本機被合併 | **名稱無法說明自己是什麼的封存**（舊版會讀成別的樣子：`legacyPages != null`，或名稱含 `U+FFFD`）從**第一次匯入**起就一律用只由來源推導的鍵（`ImageSequenceIdentity.importIdBySource`），不再看書庫裡有什麼、誰先匯入（`needsSourceKey`）；UTF-8／ASCII 名稱的 CBZ 維持名稱鍵（既有書的 id 不變）。現行鍵被別的封存占用時仍退回來源鍵（安全網）。來源證據（`rawSourceId` 的輸入 `ArchivePages.rawNames`）現在包含封存**宣告**的 Unicode Path 名稱（原始位元組＋`0x00`＋UTF-8 宣告名；其他頁面維持原樣，所以既有證據不變），所以只有後備名稱相同的兩個封存是兩本書、各自再匯入找得到自己那本。「重用舊鍵前先驗證相容性」由既有的 `verdictOf`（有證據必須相同；無證據的舊鍵 `UNVERIFIED` → 不靜默合併，缺本文才驗證補回）保證，未改 | `LocalImageSequences.kt`、`ArchivePages.kt`、`ZipArchiveReader.kt`／`ZipBookArchive.kt`（`declaresUnicodePath`） |
| 2 合法的中文計畫使整筆書庫同步記錄被拒 | 22 個合法中文章名的計畫 = 5,720 UTF-16 單位（< 6,000 的限制），但序列化後 `fields` 為 16,511 位元組 > 伺服器上限 16,384 → `invalid_record`，客戶端不縮小也不重送，另一台永遠收不到書庫記錄 | 以伺服器實際計算的**編碼位元組**（`SyncFieldsBudget`：UTF-8、`"` `\` 與控制字元跳脫、`< > &` U+2028/9 為六位元組跳脫，與 `internal/lww/lww.go` 的 `json.Marshal` 一致）計：完整計畫只在其編碼 ≤ 6,000 位元組時隨記錄送出（`MAX_PLAN_BYTES`，取代字元數）；推送前若整筆記錄的 `fields`（伺服器合併後會有的全部欄位，含分類）超過 16,384−256 位元組，改送**不含完整計畫**的 `source`（保留 digest／hint，新時脈）；伺服器仍回 `invalid_record` 時同樣縮小後留待重送（不再停放）；先前版本已停放為 `invalid_record` 的書庫記錄，在每次推送開頭（`reviveRecordsOverTheServerLimit`）縮小並重送。測試用的 `LwwMerge` 也加上同一個 16 KiB 檢查，與伺服器一致。**伺服器未改** | `SyncLocalSource.kt`（`SyncFieldsBudget`、`withoutPlan`）、`SyncPusher.kt`、`SyncV3Store.kt`（`rejectedRecords`）、`LwwMerge.kt`、`SyncV3Service.kt` |
| 3 遠端大文字計畫的章節上限在配置之後才檢查 | 通過摘要／鍵／切點檢查的收到計畫交給大文字發佈器，後者先把整章 `substring` 成 CharArray／String 才檢查 8 MiB 上限 → 對方計畫把巨大文字的大部分放進一章可使接收端 OOM | 收到的**大文字**計畫先逐章以串流計 UTF-8 位元組（`utf8BytesOf`，每次一個區塊，不讀入章節）才採用，任何一章超過 8 MiB → 忽略遠端計畫、照沒有同步的方式用本機偵測（`SyncedLocalSource.plannedBy(…, largeText = true)`）；發佈器 `measureChapters` 也先以串流計大小再 `substring` | `SyncedLocalSource.kt`、`LocalSyncedSources.kt`、`LargeTextAcquisition.kt` |

測試：

- 發現 1：`LocalCbzIdentityTest` 新增 2 個：`theKeysOfTheArchivesDoNotDependOnTheOrderTheyWereImportedIn`（兩個書庫以相反順序匯入 CP437／UTF-8（`über`）／含真 `�`／ASCII 四個封存：同一封存同鍵、四個封存四個鍵、ASCII 的鍵仍是名稱鍵）、`twoArchivesWithTheSameFallbackNamesAndOtherDeclaredNamesAreTwoBooks`（Unicode Path：兩本、各自再匯入仍兩本、兩種順序鍵相同）。既有 12 個測試不變、全數通過。
- 發現 2：`SyncV3LocalSourceTest` 新增 3 個：25 個 190 字元中文章名（< 6,000 字元、整筆記錄 > 16 KiB）→ 記錄被接受、來源只有 digest／hint、另一台讀得到 digest；380 個分類＋小計畫 → 送出時省略計畫、分類完整；先前版本停放為 `invalid_record` 的記錄 → 重送被接受、不再停放。（`FakeSyncServer` 經由 `LwwMerge` 強制 16 KiB。）
- 發現 3：`LargeTextHostilePlanTest`（`SHINSOU_PERF_HEAP=128m`；4,800 萬字元的合成文字寫入暫存檔，從不成為字串）：整篇一章的敵意計畫 → `plannedBy` 回傳 null、24 章誠實計畫 → 採用；發佈器 `acquireLargeSplit` 對敵意計畫丟 `IllegalArgumentException`。**反向驗證**：拿掉發佈器的事前檢查 → 128 MB 堆積 `OutOfMemoryError`。

#### 另外處理的項目

- 來源證據索引在建表後被中斷、不會補填（`ContentTransactionSchema.kt:71`）：**已修**。建表、補填與格式標記現在是**同一個交易**（`TransacterImpl.transaction`）：中途被中斷時全部回滾，下次開啟重新建表與補填，不會留下空表。（只能防止之後的中斷；先前開發版本留下的「已建表但為空」資料庫不會被偵測——判斷需要在每次開啟時掃描所有 acquisition JSON，不值得；該狀態只存在於未發行的開發版本。）
- `RealBookBatchImportTest` 的 `waive` 以子字串跨檔案比對（`RealBookBatchImportTest.kt:75`）：**已修**。`accept` 模式的豁免現在只對該行所屬的檔案生效（`waivedByFile`，以 `subject` 的檔案部分對應）；`discover` 模式的環境變數行為不變。
- `NovelReaderOffsetRequestTest` 在初次大文字分頁期間以目錄跳轉逾時（`ComposeTimeoutException`，20 秒）：**調查（約 15 分鐘）後記為不穩定測試，非本分支的迴歸**。該測試檔與其測試的偏移請求功能都是本分支新增（檔案為未追蹤），沒有「之前會通過」的基準；在父層單獨執行 **7 次全部通過**（5 秒內），含 12 核心 CPU 全滿、`SHINSOU_PERF_HEAP=128m`／`64m`；無法重現審查者的逾時。判斷為整個模組同時跑（大量 Compose 測試共用 CPU 與執行緒）時的時序敏感：等待條件是「第一批分頁出現」，20 秒內在負載下偶爾不夠。未改測試與產品碼；之後若在乾淨環境重現，需看 `NovelPagination` 的初次分頁是否被前景工作餓死。

#### 已知限制（不修，只記錄）

| 嚴重度 | 限制 | 位置 |
|---|---|---|
| 中 | 互動式預覽在重新切分之後確認**同一份計畫**，可能在另一台裝置上換成不同的鍵（批次路徑會自行恢復） | `LocalTextSplitStaging.kt:82`、`LocalTypedContentController.kt:423` |
| 中 | TXT 匯入時，與該書無關的待處理同步記錄也會觸發整份文字的重新偵測；同步的 `source` 欄位沒有原始檔案摘要／編碼索引，只能靠重新偵測再比對摘要 | `SyncLocalSource.kt`（`planSource`）、`LocalSyncedSources.kt:55` |
| 低／工具 | detekt 型別解析分析錯誤（data-content 176、feature-reader 15、domain 9）：先前分析結論為工具限制（分析時未套用序列化外掛、`jvmCommonMain`／`commonMain` 合併），已修改的檔案沒有發現；並非本輪新增 | detekt |
| 其他 | 同步 `source` 的完整計畫現在以編碼位元組（≤ 6,000）而非字元數決定是否隨記錄送出：長中文章名的計畫較早改為只送 digest／hint，此時接收端靠本機偵測重算（與 9.H「計畫太大」的既有限制相同）；`local:` 書庫記錄裡的 `categoryIds` 極多（數百個）時，完整計畫會被省略 | `SyncLocalSource.kt`、`SyncPusher.kt` |

**驗證（9.I）**（`export ANDROID_HOME=~/Library/Android/sdk`；Gradle 加 `--no-watch-fs`，檔案監看在本機偶爾沒偵測到 `sed` 的修改而沿用舊的編譯結果）：

```
./gradlew --continue detektProduct                       # 全部模組無發現
./gradlew --continue :data-content:desktopTest :feature-reader:desktopTest :feature-sync:desktopTest :feature-library:desktopTest :ui:desktopTest :ui-reader:desktopTest :composeApp:desktopTest   # 通過（含 NovelReaderOffsetRequestTest）
bash scripts/ci/check_baselines_shrink.sh HEAD           # unique 1218 -> 1197，desktop 1134 -> 1115，android 1067 -> 1048，iosMainSourceSet 35 -> 33（沒有增加）
./gradlew :composeApp:compileDebugKotlinAndroid :data-content:compileKotlinIosSimulatorArm64 :feature-reader:compileKotlinIosSimulatorArm64 :feature-sync:compileKotlinIosSimulatorArm64 :feature-library:compileKotlinIosSimulatorArm64 :composeApp:compileKotlinIosSimulatorArm64   # 通過
SHINSOU_REAL_BOOKS_DIR=… SHINSOU_REAL_BOOKS_EXTENSIONS=zip SHINSOU_PERF_HEAP=128m SHINSOU_REAL_BOOKS_EXPECTATIONS=…/zips.tsv ./gradlew :feature-reader:desktopTest --tests '*RealBookBatchImportTest*'   # 17 個真實 ZIP：ACCEPTANCE PASS
```

期望檔以壓縮檔內完整路徑為值、不含出版品鍵，所以 CBZ／ZIP 的鍵變更不需要重新產生。

### 9.J 批次匯入的分章預覽（iPhone 驗收回報）

回報：一次選多個檔案或 ZIP 時，TXT 沒有分章預覽，EPUB 也沒有被問、沒有轉成標準閱讀器格式。原因：批次用 `chooseSplit = null`；非互動的 EPUB 以版面暫存。修正（細節見 `docs/architecture/0011` §8.11）：批次逐本顯示與單檔相同的預覽，EPUB 預設富文字；預覽多「其餘都用自動分章」，按了之後其餘各本不問、EPUB 仍為富文字（必須保留版面者除外）；批次中取消預覽只略過該本（`USER_SKIPPED`）；書庫已有的書不問、沿用既有身分（§9.G 不變，不會重複）。測試：`LocalBatchSplitQuestionsTest`（3 本依序詢問、套用到其餘、取消只略過一本、ZIP 內的書也問、無詢問者維持原行為、已有的書不問且不重複、單檔取消不變）與 `LocalImportSplitPreviewTest` 的按鈕測試。皆為合成內容。

### 9.K 批次分章預覽的審查修正（4 項）

審查 §9.J 的實作找到 4 個問題，使用者核准全部修正（細節見 `docs/architecture/0011` §8.11 的「審查修正」）：
1. **「其餘都用自動分章」的預設計畫超過儲存上限**（中）：批次旗標原本在作答時就設了，之後 `TextSplitTooLargeException` 清掉本書的計畫，下一輪不再詢問，書退回單章而使用者沒機會合併章節。修正：預覽在預設計畫估算超過上限時停用該按鈕（`ChapterSplitPreview` 的 `defaultTooLarge`）；旗標改為**該本匯入成功後**才生效（`LocalTextImportQuestions.Round.applyToRest`）；真正的儲存檢查失敗時，該本重新詢問（`previousPlanTooLarge`，與單檔相同），旗標被清掉、其餘各本仍會被問。
2. **舊版純文字的正文遺失**（中）：書庫對同一個 EPUB 只有「舊版純文字且正文遺失」（僅還原中繼資料）時，原本落入新書流程：互動批次問升級（升級需要遺失的舊正文）、套用到其餘後可能再建立第二本富文字而殘留無正文的舊版。修正：新增 `LocalImportFailureReason.HELD_BODY_MISSING`（zh-TW「這本書的舊版正文已遺失，無法補回，未匯入。請先把書庫中這本舊版的書移除，再匯入一次。」，9 個語系都有）；批次中該本記為失敗並繼續其餘，**不自動升級也不建立第二本**（`EpubStagingInput.heldEpubText` 在沒有富文字版、沒有版面版、舊版純文字正文遺失時拒絕，無詢問者的批次亦然）。**單檔匯入的決定**：互動的單檔匯入在要問升級之前（`stageRichBook`）以同一則訊息拒絕，而不是讓使用者按下升級才失敗。沒有詢問者的單檔匯入仍沿用 §8.3 的「非批次不重用」行為（以版面建立新書），這是既有行為、不在此次範圍。已知限制：同一檔案若同時有「正文遺失」與「正文完好」的兩個舊版純文字（不同計畫），以遺失者優先而被拒絕。
3. **等待使用者作答時持有匯入鎖**（中）：`importLock` 在等待預覽答案期間被持有，背景轉換（`LocalTextMigration`）與其他匯入都被卡住。修正：`LocalTextImportQuestions.run` 新增 `ImportLockGap`；問題（編碼與分章）以 `MutexLockGap` 在**沒有鎖**的情況下等待，回答（或取消）後重新取得鎖（不可取消地，讓呼叫端自己的 `withLock` 收尾保持平衡）再以答案重試，身分在重試時自然重新檢查。問題一定在任何寫入之前提出，且只有在該匯入尚未寫任何東西（`library.changes.isEmpty()`）時才放鎖；暫存寫入、提交與回復全都仍在鎖內。**單檔匯入**走同一個 `importTypedDocument`，所以同樣受益（單檔多個文件且前面的已寫入時不放鎖，維持原樣）。測試：問題等待期間另一個匯入可以完成（批次與單檔各一；拿掉修正會逾時失敗）。
4. **必須保留版面的 EPUB 提示沒有批次按鈕**（低）：`LayoutRequiredNotice` 在 `offersApplyToRest` 時也顯示「其餘都用自動分章」，回答 `keepEpubLayout = true` 加 `applyToRest = true`（本書以 EPUB 匯入，其後各本用預設方式）。測試：第一本為必須保留版面的 EPUB、下一本為可轉換的 EPUB，只問一次，後者成為富文字。

**測試（9.K）**：`LocalBatchSplitQuestionsTest` 新增 6 項（預設計畫放不進儲存時的重問與旗標、版面必要的 EPUB 套用到其餘、批次與單檔問題等待時鎖是空的、正文遺失的舊版純文字在批次中被拒絕且其餘照常、無詢問者的批次與單檔同樣拒絕）；`LocalImportSplitPreviewTest` 新增 2 項（預設計畫過大時按鈕停用、版面必要提示的批次按鈕）。皆為合成內容。

### 9.L 批次分章預覽的再審查修正（5 項）

再審查 §9.K 的實作找到 5 個問題，使用者核准全部修正（細節見 `docs/architecture/0011` §8.11 的「再審查修正」）：
1. **放鎖等待後，過期的預覽答案會產生重複書名**（中）：等待期間另一個匯入、背景轉換、還原或同步改變了同一檔案的書，作答後帶著計畫的重試略過「書庫已有的版本」查詢而另建新鍵（一般與大型 TXT、書庫中無正文的富文字 EPUB 皆然），小型 TXT 的解碼快取還留著過期的 `supersededChapterUrls`。修正：(a) 提問時記下書庫對該檔案的持有狀態（`LocalTextSplitChoiceRequired.heldState`：TXT 為 `heldTextState`、EPUB 為 `heldEpubState`），作答的那次嘗試以 `LocalTextSplitRequest.answeredAgainst` 帶回，重新取得鎖後再算一次，不同就丟出 `LocalTextSplitAnswerStale`，`LocalTextImportQuestions` 丟棄答案（計畫、版面、升級）從最新狀態重走；(b) **批次**：書庫現在已有該書就沿用既有身分、不再問（`reuseHeld`）；(c) **互動單檔**（簡單且正確的選擇）：以最新狀態重走，有既有計畫的書會再問一次（預覽以既有計畫為預設）、已有富文字或單一單元的書直接沿用、無正文的富文字用它自己的計畫補回；重走次數有上限（4 次，與詢問次數相同）；(d) **快取只存檔案資料**：`LocalResolvedTextCache` 改為只存解碼結果（`TextDecodeMemo`），`ResolvedText`（匯入身分與要取代的讀法）每次嘗試重算。
2. **單檔多文件匯入中，轉換失敗會連前面已寫的 TXT 一起回復**（中）：前面的 TXT 已寫入，後面的舊版 EPUB 轉成富文字時計畫超過上限，轉換器的 `finally` 對共用的 `LibraryWrites` 全部 `undo`，之後重問成功，但前面 TXT 的紀錄已被回復卻可能被報成功。修正：轉換器、升級器、重新分章、還原為 EPUB 的各個 `finally` 只回復**本次嘗試**寫的變更（`LibraryWrites.undoSince(mark)`：先 `refreshed`，只 `undo` 自 `mark` 起的紀錄並從清單移除）；整個匯入失敗或取消時，外層 `undo` 仍回復全部。
3. **各 EPUB 分支的「正文遺失」規則不一致**（中）：(a) 現行判定為版面必要時，互動單檔先顯示版面提示、之後才查舊版純文字，可建出另一本 EPUB；(b) 同時有無正文的舊版純文字與無正文的可補回富文字時，批次選到富文字，但 `stageRichBook` 卻被純文字擋下。修正：版本的解析提前到版面判斷與探測之前（`stageEpubAsRich` 開頭，`heldTexts` 含版面版），規則統一為**只有「無正文的舊版純文字」是唯一持有版本時才拒絕**（`refuseWhenOnlyBodilessPlainText`）；被選中的可補回版本走自己的計畫路徑、不問也不升級（批次的 `refillRequest`；`offerUpgrade` 不對無正文的純文字提出）。
4. **「其餘」旗標在失敗的書之後仍然生效**（中）：另一編碼的 TXT 成功寫入新書、之後移除舊編碼書的寫入失敗，批次回復並記為失敗，但旗標在 `questions.run` 回傳時已生效，下一本不再預覽。修正：`run` 改回傳 `LocalTextImportAnswer(result, applyToRest)`，`LocalBatchImport.importBook` 在 supersede 收尾成功之後才呼叫 `questions.applyToRestFrom(answer)`。
5. **預設計畫估算前，「其餘都用自動分章」可被按下**（低）：`produceState(false, editor)` 把「尚未估算」當成「放得下」。修正：改為 `produceState<Boolean?>(null, editor)`，只有估算結果明確放得下（`defaultFits == true`）才啟用。

**測試（9.L）**：`LocalBatchSplitQuestionsTest` 新增 10 項（等待期間另一個匯入做了同一份 TXT：單檔再問一次且不重複、批次沿用且不再問、大型 TXT 同樣；等待期間還原出無正文的富文字 EPUB 被補回而非另建；轉換計畫放不進儲存時前面的 TXT 保留，以及整體失敗時全部回復；版面必要的 EPUB 在僅有無正文純文字時於提示前被拒絕，含對照組；無正文純文字與無正文富文字並存時批次與單檔皆補回富文字；失敗的書不決定其餘）；`LocalImportSplitPreviewTest` 新增 1 項（估算未完成時按鈕停用，完成後可按）並調整既有按鈕測試等待估算。皆為合成內容。

### 9.M 批次分章預覽的第三輪審查修正（7 項）

第三輪審查 §9.L 的實作找到 7 個問題，全部修正。每項都有能重現該情境的回歸測試，且已確認修正前會失敗（用修正前的程式碼跑過，失敗原因如下）。
1. **整體回復後，原書的註記仍留在已撤下的版本**（高）：多文件匯入中先成功轉換一本有註記的既有 EPUB，再取消下一本的預覽，外層 `undo` 撤下富文字版並恢復 EPUB，但註記搬移沒有紀錄。修正：`LibraryWrites` 多一份 `movedAnnotations`（共用回復紀錄的一部分），轉換器、升級器與兩個重新分章流程在**成功**時把該次映射搬移的註記登記進去；外層 `LocalContentManager.undo` 先依逆序回復書庫列，再依逆序把註記搬回（`MovedAnnotations.restore` 本來就以版本比對保留之後的修改）。測試：`theNotesOfABookConvertedEarlierInAnImportGoBackToItsEpubWhenALaterBookIsCancelled`（修正前註記仍在富文字版的範圍）。
2. **TXT 接受分章答案後，舊編碼的分章版本被漏掉**（中）：(a) 替代版本的查找開關 `probeSplits` 在帶計畫重試時被關掉，重算的 `supersededChapterUrls` 漏掉舊編碼的分章版，兩種編碼都留在書庫；一般與大型 TXT 共用此開關。修正：`LibraryLookup.probeSplits` 改為只看 `splitByDefault`（帶答案重試與提問前的查找範圍相同；`prepare` 內走詢問路徑的判斷仍用 `splitByDefault && splitPlan == null`）。(b) 比對值原本只有「入選版本的鍵與是否保留未分章版」。新比對值（`heldTextState`）是下列內容的 SHA-256：入選版本的鍵、基底 ID 與完整計畫摘要；本次採用的讀法 ID；將被取代的其他編碼版本；檔案各個基底 ID 下**所有**版本（鍵內含計畫）以及各自的書庫成員資格與正文狀態（`LocalTextResolver.describeHeld`）；帳號其他裝置的同步來源清單（不論是否被本機版本遮住）。EPUB 的 `heldEpubState` 同樣改為涵蓋富文字、純文字與版面版的全部版本（`LocalEpubReadingProbes.describeHeld`），不再只取排名第一的。測試：`confirmingTheSplitOfAnotherEncodingStillReplacesTheSplitTitleOfTheFirstOne`（小型）、`theSameHoldsForALargeText`（大型，`legacyTextLimitBytes = 2_000`）、`aHeldTextWhoseBodyWasLostWhileTheQuestionWaitsIsAskedAgainAndRefilledNotMadeAgain`（同鍵正文狀態變更）；測試資料 `mixedBook` 前兩章為 GB18030、後兩章為 Big5，兩種讀法都能切出章節並通過解碼器驗證。
3. **過期的「保留 EPUB 版面」污染下一輪探測**（中）：`prepare` 在驗證答案前先 `releaseReading()`，把快取分析改成 `LayoutRequired(LARGE_BOOK)`，答案過期後重試仍拿到這份快取而誤顯示必須保留版面。修正：`EpubReadingProbe.released` 記下「讀物已釋放」，`LocalEpubReadingCache.probe` 不把已釋放的探測交給需要讀物的下一次嘗試（重新探測），區分了「已釋放」與真正的「必須保留版面」；保留版面的匯入仍沿用 `preparedLarge`。測試：`aLayoutAnswerThatWentStaleDoesNotMakeTheNextAttemptThinkTheBookNeedsItsLayout`（修正前第二題變成版面必要提示，並在既有富文字旁新增版面版）。
4. **回復失敗會丟掉可供外層再處理的紀錄**（中）：`LocalLibraryRollback.undo` 現在回傳是否「已結清」（已撤回，或條件檢查發現該列已不是本次匯入留下的）；寫入失敗則為未結清。`LocalContentManager.undo` 只把已結清的紀錄移出 `changes`；`undoSince` 先取出尾段、回復後把**剩下的**放回，外層結束時再試一次。`refreshed()` 不再依 ID 讀整列：四個映射（含還原為 EPUB）把 `carryTitleFields` 實際寫下的列記進 `TitleRowWrites`，紀錄只更新到該列，使用者在間隙修改的欄位因而不會被一起撤回（該列已不符，回復跳過並保留使用者的修改）。測試：`aConversionWhoseRollbackWriteFailedOnceIsTakenBackByTheImportThatEndsAfterIt`（修正前書庫剩兩本）、`aRowTheUserEditedWhileAConversionFailedIsNotTakenBackWithIt`（修正前連使用者編輯過的書也被移出書庫）。
5. **EPUB 提前找到持有版本，仍走另一版本的匯入路徑**（中）：(a) 批次選中無正文的富文字版卻只能保留版面時（暫存空間不足），`heldEpubText` 現在失敗該本（`LocalImportFailureReason.INSUFFICIENT_STORAGE`，匯入摘要沿用既有文案），不再另建版面版；(b) `stageRichBook` 先算 `heldRichPlan`，有要補回的富文字版時不再提出舊純文字的升級；(c) 版面版補回改用被選中版本自己儲存的計畫（`heldLayoutChoice` 把版本與計畫直接傳給 `prepareSplit`），不再只查未分章鍵與目前導覽鍵。測試：`aBatchThatCannotReadTheBodilessRichTextNowFailsTheBookInsteadOfMakingALayoutTitle`（修正前失敗原因不是 INSUFFICIENT_STORAGE）、`aRichTextWithoutItsBodyIsRefilledWithoutOfferingTheUpgradeOfThePlainTextBesideIt`、`aLayoutHeldWithoutItsBodyIsRefilledByThePlanItIsStoredWith`（以 `EpubSplitBudget` 讓儲存計畫被縮減；用修正前行為驗證會另建一本）。已知限制：互動單檔遇到同樣的「只能保留版面」時仍顯示版面必要提示讓使用者決定，沒有改為拒絕。
6. **「其餘」沿用已作廢的作答**（中）：`dropStaleAnswer()` 一併清 `applyToRest`，`takeSplitAnswer()` 每次作答都以本次選擇重新賦值（`answer.applyToRest && inBatch`）。測試：`aRestAnswerThatWentStaleWhileItWasGivenDoesNotSkipTheNextBook`（修正前第二本沒被問）。
7. **換題可沿用舊估算，估算例外逸出**（低）：`ChapterSplitPreview` 的兩個估算改為以編輯器為鍵的狀態（`remember(editor)` + `LaunchedEffect`），新題起始為「未完成」（按鈕停用）；估算丟出非取消例外時視為失敗：匯入與「其餘都用自動分章」按鈕停用，並顯示新字串 `SPLIT_ESTIMATE_FAILED`（9 個語系都有，zh-TW：「無法估算這個分法的大小，所以暫時不能匯入。請調整章節或重設後再試一次。」）。測試（`LocalImportSplitPreviewTest`）：`aQuestionThatReplacesAnotherDoesNotInheritItsEstimate`（第一題估算成功後換到估算被暫停的第二題；修正前按鈕仍可用）、`anEstimateThatFailsDisablesTheButtonsAndSaysSo`（修正前例外直接逸出）。

**測試（9.M）**：`LocalBatchSplitQuestionsTest` 新增 8 項、`LocalEpubRichTextTest`／`LocalLargeEpubRichTextTest`（同一組情境各跑一次）各新增 3 項、`LocalImportSplitPreviewTest` 新增 2 項；皆為合成內容。
**刻意留下**：第 2 項的比對值對同步來源採「整份清單」而非只取相關來源（相關來源需先算出計畫，成本高），無關的同步變動會讓答案多問一次（重走次數有上限）；EPUB 的各版本組合沒有逐一的單元測試，只有上述情境與既有 R6／R7 測試；第 4 項最後仍有未結清的紀錄時（外層結束時寫入又失敗），匯入以最後的錯誤結束，該列會留在書庫（沒有額外的重試機制），與既有的盡力回復相同。

### 9.N 第四輪審查：5 項修正與已知限制

**修正（5 項）**，每項都有回歸測試，並已確認修正前會失敗：
- **A．上一輪 5(a) 的回歸**：已入庫的富文字缺正文、手機空間只夠讀版面時，上一輪一律回報「空間不足」，連同檔另有正文完好的版面版也一起失敗。現在先重用或補回同檔已持有的版面版（正文完好的直接沿用，缺正文的補回，`EpubStagingInput.heldLayoutInstead`），只有「會產生新身分」（庫中沒有任何版面版）才失敗。測試：`aBodilessRichTextThatCannotBeReadNowDoesNotFailAFileTheLibraryAlsoHoldsAsAnIntactLayout`、`aBodilessRichTextThatCannotBeReadNowLeavesABodilessLayoutOfTheFileToBeRefilled`（修正前整本失敗）。原本固定失敗結果的 `aBatchThatCannotReadTheBodilessRichTextNowFailsTheBookInsteadOfMakingALayoutTitle` 情境是「庫中只有該富文字」，仍應失敗，所以保留。互動單檔沿用既有的「必須保留版面」提示，由使用者明確選擇。
- **B．一般「匯入」按鈕可在估算完成前送出**：估算結果綁定它所估算的計畫（`SizeEstimates`，記下 view 身分，不符視為估算中）；只有「已估算且放得下」才開放匯入；選保留版面可獨立啟用；`onClick` 以 `runCatching` 保護，做不出計畫就不送出（「其餘」按鈕同）。測試：`theImportButtonIsOffUntilTheQuestionThatReplacedAnotherHasBeenEstimated`、`theImportButtonIsOffWhileAnEditAwaitsItsEstimate`、`keepingTheEpubLayoutIsAvailableWhileThePlanIsStillBeingEstimated`；既有按鈕測試改為等按鈕啟用後再按。
- **C．TXT 更正編碼仍可能留下舊版**：`LocalTextResolver.importedReadings` 現在列出每種讀法的**所有**書庫內版本（不只第一個），並把「該讀法的正規化正文 ID」也當作基底 ID 查找（詳情頁重新分章的新版本掛在這個 ID 下，未分章或分章皆是）；替代清單與過期比對共用同一組基底 ID（`ResolvedText.relatedBaseImportIds`）。為此庫內有本機文字時，每次匯入多解碼一次其他讀法（同一次匯入內有快取）。測試：`aTitleCutAgainOnTheDetailPageIsStillReplacedWhenTheFileIsReadInAnotherEncoding`、`everyCutOfTheOldReadingIsReplacedNotOnlyTheFirst`（修正前新舊兩個編碼的書都留在書庫）。大型 TXT 的正規化正文摘要要整份解碼才知道，所以大型路徑只涵蓋檔案本身的 ID（見下方限制）。
- **D．調整過切法的版面版沒被當成轉換目標**：確認富文字時，轉換目標改用已辨識出的 `held.layouts`（任何儲存計畫），不再只查未分章鍵與原始導覽鍵；補回正文時核對 `prepareSplit` 最後產生的鍵，與持有版本不同就以 `FILE_TOO_LARGE` 失敗，不另建新書。測試：`aHeldLayoutCutByAnAdjustedPlanIsConvertedWhenTheRichTextIsConfirmed`、`aRefillThatWouldMakeAnotherTitleFailsTheBookInsteadOfMakingIt`（修正前原書沒被轉換、沒搬註記進度；補回時失敗的行為不存在）。
- **E．無關同步耗盡重問次數**：比對值只納入與本書真正相關的同步來源（來源的發佈鍵等於本書任一基底 ID 的未分章鍵，或等於「基底 ID＋該來源的計畫摘要」），並納入計畫內容雜湊、`titleHint`；EPUB 側沒有同步比對，不需收斂。測試：`syncNewsAboutOtherBooksDoesNotMakeThePreviewAnswerStale`（修正前連續 4 次後失敗）、`aChangeInWhatSyncSaysAboutThisBookMakesTheAnswerStale`（同鍵只改 titleHint，修正前不會判過期）。

**已知限制（不修）**，用白話說明：
- 回復進行到一半被取消，剛好落在「寫入已完成」與「協程恢復」之間，而且接著把原書放回書庫的寫入又失敗時，可能兩個版本都不在書庫，註記也留在已撤下的版本。要同時碰到取消的時間點和儲存失敗，很少見；影響是使用者要從「已移除」的書重新加回。
- 註記儲存失敗時，`MovedAnnotations.restore()` 仍會清掉紀錄，之後不會再重試。影響是該筆註記留在新版本。
- 無關的同步只改了快照計數（沒動這兩本書）時，條件式回復把它當成「已不是本次匯入的」而視為結清，不再重試。影響與上一條類似，只有在回復同時遇到寫入失敗才會發生。
- 替代版寫入之後、`carryTitleFields()` 之前，使用者若剛好編輯了那一列，失敗回復時可能把這個編輯一併撤回（回復只比對整列是否相同）。時間窗很小。
- 大型 TXT 的 C 項只涵蓋「檔案本身 ID」下的舊版；詳情頁重新分章過的大型舊編碼版本，要知道其正規化正文摘要得整份解碼，沒有納入。影響是大型 TXT 改編碼後，舊編碼的重新分章版可能仍留在書庫，使用者需要手動移除。
- 大書／大書庫每次嘗試多一次全庫掃描（本輪的 C 另外為其他讀法各多一次解碼），可能多一次 blob 讀取，未量測；這輪沒有讓各次嘗試共用一次候選查詢。

### 9.O 第五輪（最後一輪）審查：3 項修正、1 個失敗說明與已知限制

**修正**，每項都有回歸測試，並已確認修正前（以還原該修正的方式驗證）會失敗：
1. **備選解碼可讓另一本 TXT 被移出書庫**（中）：§9.N 的 C 項用「該讀法的正文摘要」找舊版，兩個不同的檔案若正文碰巧相同，就會被當成同一本。現在只自動取代「來源可核對」的版本：以檔案本身（原始檔案摘要加讀法）為鍵的版本照舊；只靠正文摘要找到的版本，必須是分章版，且其計畫（`TextSplitPlan.fileOrigin`，新增、不計入計畫摘要、與 `titleHint` 同一套格式標記與備份閘門，`data-content`）寫明它來自這份檔案的這個讀法，才會被取代。匯入與詳情頁重新分章都會把這個來源寫進新版本的計畫（重新分章沿用原版本的來源）。測試：`aBookWhoseTextIsTheSameByChanceButWhichIsAnotherFileIsNotReplacedByAnotherReading`（修正前獨立的書被移出書庫）、`TitleHintFormatTest.theFileOriginIsNoPartOfTheDigestAndMarksTheFormat`（data-content）；C 項兩個測試仍通過，但重新分章改用「換章名、章數不變」的計畫（`renamedPlan`），因為重新分章成單章（沒有計畫可記來源）的版本現在不再自動取代，見下。
2. **備選解碼吞掉取消例外**（低）：只把「讀不出這個讀法」當成沒有，取消例外重新拋出（`LocalTextResolver.unlessItFails`）。測試：`LocalTextResolverCancellationTest.aCancellationWhileTheOtherReadingsAreDecodedGoesOn`（修正前取消被吞掉，匯入繼續）。
3. **同步指紋把缺省與字面值 "null" 混為一談**（低）：指紋改為結構化序列化（缺省有專用標記、每個欄位前有長度、清單有數量，`Fingerprint`）。測試：`aTitleHintThatGoesFromNoneToTheTextNullMakesTheAnswerStale`（修正前不會判過期）。
4. **補回時分章鍵對不上的失敗說明**：改用專用失敗原因 `LocalImportFailureReason.HELD_PLAN_CHANGED` 與文案 `IMPORT_ERROR_HELD_PLAN_CHANGED`（9 個語系，zh-TW：「書庫裡這本書原本的分章無法照原樣補回，為避免多出一本重複的書，這本沒有匯入。請先把書庫中這本書移除，再匯入一次。」）。測試：`aRefillThatWouldMakeAnotherTitleFailsTheBookInsteadOfMakingIt` 加驗失敗原因、`LocalWorkFailureTextTest.everyReasonCodeHasAMessageInTheUsersLanguageNotTheEnglishOne` 加驗顯示文字（修正前原因是 `FILE_TOO_LARGE`，顯示的是通用上限訊息）。

**這一輪新增的行為（安全優先）**：沒有來源資訊可核對的舊版，改編碼時不會被自動取代。包含：(a) 這個版本之前匯入的書（計畫裡沒有 `fileOrigin`），(b) 在詳情頁重新分章成單章的書（單章沒有計畫，無處記來源），(c) 大型 TXT 以正文摘要找到的版本（見 §9.N）。影響：使用者以另一種編碼重匯時，這些舊版會留在書庫，需要手動移除；不會有書被誤移出書庫。

**已知限制（不修）**：
- 只能保留版面時，原版面版若採調整過的切法：單檔匯入沒有提示就另建一本；批次沿用原版本。三個版本並存時，批次可能先去補另一個缺正文的版本而失敗，即使另有可讀的版面版。觸發條件少見（中繼資料預算調整過的版面版加其他缺正文版本）；影響是多出一本或某本匯入失敗，需手動處理。
- 從只還原中繼資料的備份、使用外部中繼資料 blob 的調整版版面版，單檔確認富文字時，轉換器載入不到缺失的 blob，整本失敗。失敗說明由既有原因顯示。
- 預覽對話框中，若編輯與確認在畫面重組之前連續發生，可能送出上一版的計畫。在實機上能否觸發尚未確認；已有估算綁定的保護只涵蓋按鈕狀態。
