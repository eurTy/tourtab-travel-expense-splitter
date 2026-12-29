# TourTab · 随行旅账与多人分摊 · 换机接续

[项目首页](../README.md) · [项目交接](PROJECT_HANDOVER.md) · [加密原件恢复](https://github.com/eurTy/tourtab-travel-expense-splitter/tree/migration/encrypted-20261220)

从 `main` 的 0.2.23（版本号 41）继续。当前功能、安装与验证见[版本说明](../docs/android-0.2.23/README.md)。[交接记录](PROJECT_HANDOVER.md)保留 0.2.20 的开发背景，旧的 0.2.14、0.2.17 与 0.2.19 目录留作核算和签名对照。

## 第一次打开

准备 JDK 17、Android SDK Platform 36.1 和 Build Tools 36.1.0，将 `JAVA_HOME` 和 `ANDROID_HOME` 分别指向 JDK、SDK。Android Studio 打开仓库根目录，使用 Gradle Wrapper 8.13。第一次运行需联网获取依赖。在 PowerShell 中执行以下命令。

```powershell
git clone --single-branch --branch main https://github.com/eurTy/tourtab-travel-expense-splitter.git
Set-Location tourtab-travel-expense-splitter
.\gradlew.bat --no-daemon :app:assembleDebug :app:assembleRelease
Get-FileHash downloads/0.2.23.apk -Algorithm SHA256
Get-Content downloads/0.2.23.apk.sha256
```

调试包位于 `app/build/outputs/apk/debug/`。发行构建默认生成未签名包，日常试用可核对[已归档的安装包](../downloads/0.2.23.apk)。不要用新创建的调试签名直接覆盖旧设备，也不要靠卸载解决签名不一致。先从应用导出旅行，另存小票与备份，使用隔离设备验证导入。

## 选择下一项工作

| 目标 | 入口 | 第一项检查 |
| --- | --- | --- |
| 改金额、换汇或报表 | [账本核算脚本及两项依赖](../experiments/ledger-audit/README.md) | 两套脚本均通过后，再测实际金额键盘 |
| 改同步与冲突处理 | [近场连接](../docs/android-peer-sync.md)及[设备回归](../tests/README.md) | 指定空白模拟器，重跑 10,051 次操作的长账本。热点与 BLE 需隔离真机 |
| 改界面 | [设计规范](../DESIGN.md)和[当前双主题截图](../docs/android-0.2.23/README.md) | 覆盖小屏、大字号、软键盘展开、浅色和深色 |
| 做覆盖安装 | 对照下面的签名证书 | 先核对原安装来源，再选择对应密钥 |

```powershell
python -B experiments/ledger-audit/run.py
python -B experiments/ledger-audit/run.py --suite random
```

## 签名与安装

在仓库外恢复原件后，按原设备安装的版本选择调试签名。需要兼容 0.2.20 时，把恢复目录的 `signing/debug.keystore` 放入工程同名位置。`app/build.gradle.kts` 会在构建调试版时使用它。`signing/` 已被 Git 忽略。若这里已有文件，先核对并单独备份。此前签名保存在恢复目录的 `previous-signing/`，不能与当前签名互换。不要把调试签名用于新产品的正式分发。

| 对照包 | 证书 SHA-256 |
| --- | --- |
| 0.2.20 至 0.2.23 | `742774f769586c797f7ff007014c511312b2b85b0596addcba04c00bf0022a91` |
| 0.2.19 | `d436c22e2346a3bca03f64e9296317c4f4e468c0ab46b8dd0799c7746ab28ac4` |

```powershell
& "$env:ANDROID_HOME\build-tools\36.1.0\apksigner.bat" verify --print-certs downloads/0.2.23.apk
& "$env:ANDROID_HOME\build-tools\36.1.0\apksigner.bat" verify --print-certs app/build/outputs/apk/debug/app-debug.apk
```

## 验证范围

0.2.23 的原生测试见 [149 项 Android 回归结果](../docs/android-0.2.23/android-checks.json)。签名和包名以归档 APK 为准。精修预览包使用独立应用 ID，不会自动迁移到正式版。

历史版本 0.2.20 通过 33 本混币账本的 149,074 项断言，另有 101 本随机账本的独立复核。旧版 0.2.17 的 7 项定向失败、83 次舍入偏差和 166 次投影偏差均能复现。结果保留在[实验目录](../experiments/ledger-audit/)。本轮未重新验证手机射频、后台保活或真实用户数据迁移。

## 原件恢复

使用新目录单独克隆加密分支。按该分支的 `README.md` 和线下保存的恢复工具操作。解压目标应在 Git 仓库外，密钥单独保管。日常构建不需要恢复全部原件。
