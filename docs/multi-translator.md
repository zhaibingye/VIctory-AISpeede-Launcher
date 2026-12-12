# 多转译器适配说明

[返回启动器说明](../README.md) · [首版设计与验收](translator-adapters.md)

**新版只支持 Darner 和 LarpCity。** v2.1.1 已接入下列功能，实际游戏读档和上游窗口行为仍需实机验证。旧版 v1.3.0 只支持 VIctory-AISpeede。

## 已确定的范围

| 决策 | 新版行为 |
| --- | --- |
| 模块化架构（1B） | 两个内置适配器共用现有 Windows x64 界面、游戏入口、下载中心和启动交接流程。 |
| 官方入口（2A） | LarpCity 原样调用「XSS 入口」或「XSX 入口（优先沿用菜单）」。Darner 只用默认入口，主机模式由玩家在 Darner 菜单里改。 |
| 配置与界面（3A、6） | 删除画面设置页。画面选项由玩家在转译器菜单管理，启动器不读写画面偏好，不追加图形参数。 |
| 统一存档（4） | 仅为同一游戏和选定玩家档案的 `saves`、`storage` 建立目录联接，配合自动备份。两端配置、缓存、临时文件独立。 |
| 多版本安装（5C） | 按转译器、版本、平台变体隔离安装，允许切回旧版。新增版本接入已选存档，保留原安装。 |
| 独立缓存（方案 A） | 每个转译器版本和显卡包独立生成缓存。导入或升级时不复制旧缓存，切回原版可继续使用其缓存。数据管理页按版本显示占用并提供单独清理。 |
| 便携数据 | 启动器配置、日志、缓存、临时文件、专用 qBit 状态、转译器运行数据、统一存档和自动备份集中在启动器安装目录内。游戏本体、未完成的游戏文件和保留的原始 ZIP 跟随玩家指定的下载目录。 |
| 外部导入 | LarpCity 在启动器内建立程序副本，只运行副本，保留原包。手动导入的 Darner 程序留在原位置。两者均不复制游戏本体，不改动原有存档。 |
| 移除旧支持（7A） | 删除 VIctory-AISpeede 转译器专属的启动、下载、检测和设置代码。保留玩家已有文件、存档与旧配置。 |
| 启动器品牌 | 保留原名称、图标、窗口标题、侧栏品牌及现有视觉风格。启动器仓库和自更新来源不变。 |
| 关于 | 首栏链接到作者的 B 站主页，下方使用 GitHub 图标和说明介绍 [zhaibingye/VIctory-AISpeede-Launcher](https://github.com/zhaibingye/VIctory-AISpeede-Launcher)、[tyr0nsur/Darner](https://github.com/tyr0nsur/Darner)、[larpcity/larp](https://github.com/larpcity/larp) 三个项目。 |
| 打赏与交流 | 左侧「打赏」独立展示两张可放大的收款码。底部「加 QQ 群」打开邀请页并显示二维码和可复制的群号。 |

**清理前请先另存进度。** 存档和自动备份也在启动器目录里，整目录删除会同时删掉这两份。需要保留进度时，先将存档导出到其他位置。外部游戏目录、原有转译器安装和旧版用户数据不随新版清理。详见[目录布局与清理范围](translator-adapters.md#便携目录与清理范围)。

## 官方入口需要区分的情况

- [LarpCity v1.3.1](https://github.com/larpcity/larp/releases/tag/v1.3.1) 的 Windows FULL 包含 `series-s.cmd` 和 `series-x.cmd`。S 入口显式选 Series S，X 入口会优先沿用菜单里的主机设置，详见[运行逻辑](https://github.com/larpcity/larp/blob/v1.3.1/apps/larp/src/run.rs#L91-L100)。
- [Darner v2026.12.12.02](https://github.com/tyr0nsur/Darner/releases/tag/v2026.12.12.02) 的发布附件只有 `darner.exe`。选用[无参数启动](https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/apps/darner/src/bare_start.rs#L19-L37)，不向玩家提供额外的主机模式选项。
- 两个仓库另有键鼠、Xbox 手柄、PlayStation 手柄脚本示例。它们与核对过的发布附件不同，首版不增设输入设备、跳过片头等选项。

## 验证范围

已用离线测试验证安装与版本隔离、真实 NTFS 联接下的文件读写、备份恢复和缓存清理。测试使用模拟档案，未验证游戏自身的存档兼容性。详见[验收清单](translator-adapters.md#6-分步验收)。
