# TourTab · 随行旅账 · 加密原件恢复

2026-12-20。此分支只用于恢复原始项目文件。密钥清单中的项目标识沿用 `ride-ledger`。日常开发请切回 `main` 并阅读 `process/RESUME.md`。本分支可公开访问，原件由 GnuPG 加密。解密材料单独保存，不在 Git 中。**切勿提交恢复密钥、展开后的原件或解密后的 ZIP。**

此分支的大文件使用 Git LFS。克隆前安装 Git LFS，克隆后在本目录执行 `git lfs pull`，若某个分卷只有一百多字节则数据尚未取回。 整套分卷共 3 个。`volumes.json` 保存顺序、大小和 SHA-256，解密后另验 1927 个文件。

## 在空目录中恢复

准备 Git、Python 3.10+ 和 GnuPG 2.2+。选择没有同名文件的新目录，预留加密分卷体积四倍以上的磁盘空间。确认恢复脚本与独立保存的摘要一致，优先从线下备份运行脚本。克隆后，在新建目录的上级放置 `RECOVERY-KEYS.txt`。

```powershell
git clone --single-branch --branch migration/encrypted-20261220 https://github.com/eurTy/tourtab-travel-expense-splitter.git tourtab-travel-expense-splitter-vault
Set-Location tourtab-travel-expense-splitter-vault
git lfs pull
python restore.py ../RECOVERY-KEYS.txt ../tourtab-travel-expense-splitter-private.zip
```

程序逐卷核对、解密后校验 ZIP 和全部文件，再将结果写到仓库外。恢复包会保留原始的历史文件。请在独立目录解压，核对日期和相对路径后选择需要的内容。不要覆盖新工作区，也不要直接执行其中的配置、脚本和镜像。旧版测试不能替代新设备验证。

密钥遗失后，公开仓库中的文件无法自行恢复。不要把密钥发到 Issue、PR、终端命令行参数或日志中。
