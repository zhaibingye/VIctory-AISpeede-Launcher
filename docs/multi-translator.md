# 多转译器适配说明

[新手指南](getting-started.md) · [按键教程](controls/README.md) · [开发与验收](translator-adapters.md)

## 启动入口

VIctory v3.0.0 可以管理两个转译器。选好游戏目录和档案后，只需安装其中一个。启动器沿用原来的游戏文件、下载位置和备份。上一次使用 LarpCity 的玩家保留原选择，其余玩家默认看到 VODKA。

| 操作 | [VODKA](https://git.gtahub.st/skuza/vodka) | [LarpCity](https://git.larpcity.xyz/larpcity/larp) |
| --- | --- | --- |
| 下载 | 选择正式版 `vodka-win64.zip`，优先使用内置副本 | 按显卡自动推荐 NVIDIA、AMD 或 Intel Arc 的 Windows FULL 包，可手选其他版本 |
| 导入 | 完整解压，选择含两个 EXE 的目录或其中一个 EXE | 完整解压，选择 `Larp` 或 `bin/larp.exe` |
| 启动 | 点「打开 VODKA」，按需设置，在官方界面点 Play | 选 XSS 或 XSX 入口，点「启动游戏」 |
| 设置 | 官方默认跟随 Windows，可在官方界面更改语言。游戏中按 F10 | XSS 固定 Series S，XSX 优先使用菜单已保存的选择。游戏中按 F10 |
| 退出 | 先正常结束游戏，再关官方窗口 | 先退出游戏，如果脚本在等待按键，按提示结束 |

VIctory 确认 VODKA 主窗口或 LarpCity 游戏窗口就绪后自行退出。后台进程继续持有存档锁，直到整组子进程都退出。需要边玩边查教程，可以事先点「浏览器阅读」。

## 版本与组件

- 完整包内置 VODKA v0.9.2 和 LarpCity v1.4-rc.3（测试版）。后者仍在 VIctory 选择 XSS 或 XSX 入口，首次启动需要重新编译着色器。想用 LarpCity 正式版时，点「检查更新」后手动选择。
- [VODKA v0.7.0](https://git.gtahub.st/skuza/vodka/releases/tag/v0.7.0) 是本次适配基线。没有实机验证版时请手选版本。「待验证」表示尚未完成游戏读写和退出测试。若新版本的格式不受支持，换回之前的版本或使用 LarpCity。
- 外部导入会建立程序副本，原件留在原处。程序、配置和缓存按版本隔离。首次启动空缓存副本时，同一转译器可从最近的低版本独立复制着色器和管线缓存。LarpCity 只在相同显卡包间继承。清理后不会自动补回。优先在 VIctory 并排安装新版。如果官方原位更新导致文件变化，选择更新后的完整目录重新导入。
- VODKA 缺少 D3D12 时自动补齐。缺少 WebView2 时先询问，得到同意后安装微软共享组件。手柄、超分和帧生成等组件可在[运行库](getting-started.md#vodka-运行库)勾选安装，具体功能需在官方界面开启。

## 存档与旧版本

在「数据管理 → 当前档案」切换已有档案。两个转译器只共享当前档案中的 `saves` 和 `storage`。已经接入统一库的进度直接沿用，独立存档按[带入旧存档](getting-started.md#带入旧存档)手动导入。升级不清理旧目录。

更换游戏目录请回 VIctory 操作。打开 VODKA 后如果再手动修改数据目录，当次游戏可能写到不同的地方。下次打开会恢复 VIctory 选定的路径，原路径里的进度需单独导入。删除便携目录或回退前先导出每份需要的存档。
