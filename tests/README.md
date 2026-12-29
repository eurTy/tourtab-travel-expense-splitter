# 安卓回归测试

0.2.23 的 [Android 回归结果](../docs/android-0.2.23/android-checks.json) 包含 149 项检查。[界面检查](android/DisplayChecks.java)与[页面交互](android/PeerUiChecks.java)覆盖币种胶囊对齐、文字输入方向、旅行卡片手势、分类和多币种合计。[报告检查](android/LedgerReportChecks.java)核对预付消费时间、付款时间回退、时区与 CSV 排序。安装、截图和升级复核见[版本说明](../docs/android-0.2.23/README.md)。

0.2.22 旅伴与预支付补丁增加了[本人名称](android/SelfNameChecks.java)、[旅伴档案](android/CompanionProfileChecks.java)和[消费时间分摊](android/PrepaymentChecks.java)的回归检查。验证覆盖升级时，先用上一版成功加入旅行，再安装同签名新包。检查本人名称自动填入，勾选旅伴不替换本人，清空提交后输入框获得焦点，填写有效姓名后提示消失。

0.2.22 的 [三台模拟器实测与验算](../docs/android-0.2.22/README.md) 包括离线记账、仅蓝牙互传、换机接管和逐笔分摊。回归时重点核对离队前后各笔 CSV、还款后的成员净额，以及新机收到照片前旧机的小票回执是否已失效。

运行 `node tests/run-android-sync.mjs`，在指定 Android 模拟器中安装隔离测试包。覆盖组队登记、账目规则、双向 TCP 补传、断线与去重、删除传播、混合货币付款、备份恢复和界面流程。见 [0.2.19 发布验证](../docs/android-0.2.19/README.md#版本验证)。

- 用 `ANDROID_TEST_SERIAL` 指定设备序列号。
- 安装独立测试包后，可用 `adb shell am instrument -w -e keyboard true com.rideledger.synctest/com.rideledger.SyncTestInstrumentation` 单独检查金额实时计算、跨运算符退格、输入法切换和直接保存。检查结束会移除本次创建的测试旅行。
- 整套测试在一次 instrumentation 调用中运行，包含 10,051 次操作的长账本。该调用最多等待 9 分钟，其他 ADB 调用仍为 3 分钟。执行报告位于 `build/android-sync-tests/report.json`。
- 模拟器无法通过虚拟网卡访问电脑时，设置 `ANDROID_TEST_ADB_REVERSE=1`，通过 ADB 转发测试端口。
- 在具备 BLE 扫描和广播能力的隔离设备上启用蓝牙，用 `adb install -g` 安装测试包后，运行 `adb shell am instrument -w -e bleRecovery true com.rideledger.synctest/com.rideledger.SyncTestInstrumentation`。此项专项测试模拟系统停止扫描后刷新，以及重复启动失败后的退避重试。
- Wi-Fi、热点和蓝牙射频场景的双机验证见 [连接说明](../docs/android-peer-sync.md)。
