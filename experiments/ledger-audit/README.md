# 随行旅账的合成账本与汇率复验

## 0.2.23 复验

2026-12-29，使用 0.2.23 正式版源码，分别执行 `current` 与 `random`。两套检查均通过。沿用原有测试金额、汇率、舍入预期与历史参考文件，更新多币种手动分摊的拒绝文案，并让报告测试兼容分别处理全部币种、支出币种的汇率回调。

- [定向结果](history/v0.2.23/results.json)共 60 项通过。[6,000 组结算舍入](history/v0.2.23/rounding-grid.json)和 [1,000 组正负金额的报告换算](history/v0.2.23/report-view.txt)均无偏差。
- [33 本混币账本](history/v0.2.23/random.json)通过 149,074 项断言。[报告列及极值检查](history/v0.2.23/extra.txt)包含 7,200 次列比较和 300 次大额结算。
- [101 本随机账本](history/v0.2.23/random-101.txt)核对了 20,845 行 CSV 与 1,212 次换算。以上为桌面核算，独立于 [Android 的设备回归](../../docs/android-0.2.23/android-checks.json)。

## 0.2.20 历史对照

2026-12-20，使用 0.2.20 工作树和原始 0.2.17 源码分别编译并核对。输入来自固定种子与人工构造的账目，包含的甲、乙、A、B 等均为测试成员。历史模拟器实验与本次桌面核算分别记录。

## 先看结论

| 用例 | 0.2.17 发布版 | 0.2.20 本次复验 |
| --- | --- | --- |
| 60 项定向业务断言 | 53 项通过，7 项失败 | 60 项通过 |
| 6,000 次结算舍入 | 83 次偏差 | 0 次偏差 |
| 1,000 次报告正负值投影 | 166 次偏差 | 0 次偏差 |
| 33 个混币旅行的报告笔数 | 33 份都把一笔多币种支出重复计数 | 33 份一致 |
| 可见 CSV 支出 | 11,570 行核对一致 | 11,570 行核对一致 |
| 7,200 次报告金额列及 300 次最大整数双人结算 | 此项只在修复后运行 | 全部通过 |

一个可手算的例子是甲付 2.46 USD，两人均摊。乙欠 1.23 USD，按 1 EUR 兑 1.2 USD 应为 1.025 EUR。支付额保留两位小数，旧版显示 1.02 EUR，修复后显示 1.03 EUR。另一个例子是甲付 60 CNY、乙付 20 USD 的同一笔支出。旧报告计为两笔，当前版本只计一笔，两种原币金额仍分别保留。可对照[旧版日志](history/v0.2.17/shared-log.txt)、[新版日志](history/v0.2.20/shared-log.txt)和[新版 CSV](history/v0.2.20/shared.csv)。

## 原始记录与复验入口

- [0.2.14 独立核算](history/v0.2.14/独立核算说明.md)和[当时的生成器](history/v0.2.14/LedgerAudit.java)使用种子 `20261202`。本次在新版重跑了 101 本旅行、22,923 笔基础记录、2,592 次编辑、2,078 次删除，核对 1,212 次折算及 20,845 行 CSV。另测 72 个金额输入边界和汇总溢出。[本次计数](history/v0.2.20/random-101.txt)
- [0.2.17 发布版问题](history/v0.2.17/核账结果.md)和[当时的修复工作树](history/fixed-0.2.17/核账复验.md)分别保留同一批样例。旧版的额外诊断会单独核实错误笔数是否恰好等于各原币分项数。两版的正确性判定都以真实支出笔数为准。
- [0.2.20 定向算例](history/v0.2.20/results.json)、[舍入分布](history/v0.2.20/rounding-grid.json)、[报告投影](history/v0.2.20/report-view.txt)、[极值与报告列](history/v0.2.20/extra.txt)、[随机混币汇总](history/v0.2.20/random.json)来自本次运行。种子 `20261210` 生成 12,109 笔原始支出，其中 10,077 笔混币，另有 351 笔资金往来、722 次修订、539 次删除。33 本旅行共通过 149,074 项断言。
- [0.2.17 功能测试报告](history/v0.2.17/功能测试报告.md)和[近场同步实验](history/近场同步实验.md)涵盖历史单机、双机、五端蓝牙与断网补传。未在 0.2.20 上重跑这些设备用例。不要用早期的失败或通过记录推断现在的设备端状态。

## 在新电脑复现

在仓库根目录运行。准备 Python 3.9+、JDK 17、Android SDK Platform 36.1 和 Build Tools 36.1.0。`JAVA_HOME` 与 `ANDROID_HOME` 应分别指向 JDK 和 SDK 根目录。测试不使用 ADB，无需连接手机、模拟器或签名密钥。

将以下两份 Maven 依赖放到 `build/android-deps/`，也可以分别使用 `--json-jar` 和 `--zxing-jar` 指向已有文件。脚本离线运行，先核对校验值，不下载或执行其他依赖。

| 依赖与文件名 | SHA-256 |
| --- | --- |
| [android-json-0.0.20131108.vaadin1.jar](https://repo.maven.apache.org/maven2/com/vaadin/external/google/android-json/0.0.20131108.vaadin1/android-json-0.0.20131108.vaadin1.jar) | `dfb7bae2f404cfe0b72b4d23944698cb716b7665171812a0a4d0f5926c0fac79` |
| [zxing-core-3.5.4.jar](https://repo.maven.apache.org/maven2/com/google/zxing/core/3.5.4/core-3.5.4.jar) | `71de5d89341b5fcf5dd89da7f44e84d825d0e084cdf3ec77c9abe26b0f0ceb13` |

ZXing 下载后请将 `core-3.5.4.jar` 改名为 `zxing-core-3.5.4.jar`，或直接传入原文件路径。仓库已有的 `scripts/android-qr-core.ps1` 也可准备该依赖。

```powershell
python -B experiments/ledger-audit/run.py
python -B experiments/ledger-audit/run.py --suite random
```

第一条复跑定向、混币、极值和报告投影。第二条复跑 101 本独立交叉核算。程序在临时目录用 AAPT2 生成资源索引，直接编译业务 Java 源码，运行完成后清理编译中间产物。每次会显示独立的结果目录。需要长期保存时，追加 `--output` 并指定一个尚不存在的目录。

要复现 0.2.17 的已知错误，请另备一份原版源代码，例如从当前 Git 仓库创建独立工作树。在包含本指南的当前仓库运行以下命令。若旧版源码已在其他目录，直接把 `--project` 改到那个目录，省略第一行。

```powershell
git worktree add --detach ../ride-ledger-0217 v0.2.17
python -B experiments/ledger-audit/run.py --suite baseline --project ../ride-ledger-0217 --json-jar build/android-deps/android-json-0.0.20131108.vaadin1.jar --zxing-jar build/android-deps/zxing-core-3.5.4.jar
```

基线运行预期会出现 7 项失败、83 次舍入偏差及 166 次投影偏差。只有复现这些已知差异并与存档一致，脚本才会正常退出。当前版校验要求与修复后的断言、计数、样例、CSV 和文本导出一致。对照时忽略日志的生成时间。业务规则有意变更后应先确认预期，再更新对应样例。

## 测试方法与边界

- 原来 0.2.14 的折算输入表示一单位原币换多少目标币。新版输入表示一单位目标币换多少原币。[当前生成器](src/LedgerAudit.java)据此用六个整数报价的乘积构造公共分母，保留每个成员的原币净额和精度，独立计算两侧总额与余数分配顺序。手算示例用 `0.142857142857142857` USD 近似 1 CNY，预期付款仍为 22.00 CNY。
- [定向检查](src/LedgerAudit217.java)从命令行获取本次版本名，复用原核算方法。[报告探针](view-probe/ReportViewProbe.java)调用实际的汇率提交和金额投影，独立比较正负值。测试通过反射读取内部方法，重构这些方法后可能需要同步改探针。
- [桌面替身](platform/)提供主线程初始化和 Base64 功能。界面调度会直接报错，投影测试还会替换样式构造器。没有渲染手机窗口，没有验证实际 SQLite 写入、相机、蓝牙权限或系统调度。生成的密钥对只在测试进程内使用，样例不含真实成员、设备密钥或备份。
