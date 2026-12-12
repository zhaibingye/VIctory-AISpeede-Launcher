# Darner 键盘和鼠标教程

[启动器新手指南](../getting-started.md) · [按键速查与改键](README.md) · [手柄教程](gamepad.md) · [飞行教程](flight.md)

适用 **Darner v2026.12.12.02**，按键方案选 **Darner**，游戏内手柄方案选 **Default**。以前改过键的玩家，先按 `F1` 查看 Controls（控制）里的当前方案。

## 第一次用鼠标玩

1. 初次启动先等编译到 100%。如果停在开始画面，按 `Enter` 继续。
2. 在游戏窗口按 `F1` 或 `F10`，切到 **Controls（控制）**。可以用 `Page Up` 和 `Page Down` 翻页。
3. 找到 **Mouse & keyboard（鼠标和键盘）**。全新配置下这项默认关闭。选中后按 `Enter`，用方向键选 `On`，确认。如果已经开启，保持原样。
4. 检查 Controls profile（按键方案）显示的是 **Darner**。已经用别的方案改过键时，先记录原绑定，切换预设会替换它们。
5. 按 `F1` 关掉设置。进入能走动的场景后，左键点一下游戏画面。鼠标指针隐藏，移动鼠标能看四周，就说明游戏已经接管了鼠标。

**先试三个动作。** 按住 `W` 前进，移动鼠标转向，再松开 `W`。按 `F9` 放出鼠标，试试能否移到窗口外，再按一次回到游戏。打开设置时也会放出鼠标。

[官方键鼠说明](https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/docs/controls-and-input.md#L5-L34) · [首次启用说明](https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/docs/faq.md#L66-L68)

## 步行和互动

**在这套布局下，按住 `Ctrl` 配合移动键奔跑，按 `Shift` 跳跃。** 如果游戏内换过手柄方案，请按下表最后一栏对照画面提示。

| 想做什么 | 怎么按 | 对应 Xbox 提示 |
| --- | --- | --- |
| 前后左右移动 | `W` 前、`S` 后、`A` 左、`D` 右，斜向可同时按两个方向 | 左摇杆 |
| 看四周 / 回头看 | 移动鼠标 / 按下滚轮 | 右摇杆 / 按下 RS |
| 奔跑 | 移动时按 `Ctrl` | 按下 LS |
| 跳跃、攀爬或确认 | `Shift` 或 `Enter` | A |
| 蹲下或返回 | `R` 或 `Backspace`（退格） | B |
| 上下车、按提示互动 | `F`，需要长按时保持到提示完成 | Y |
| 执行画面上的 X 动作 | `空格` | X |
| 打开物品轮盘 / 切换面板 | 按住 `Tab` / 保持 `Tab` 再点 `Q` | LB / LB + RB |
| 使用右肩键动作 | `Q` | RB |
| 执行左右扳机提示 | 鼠标右键对应 LT，左键对应 RT | LT / RT |
| 打开手机、操作方向提示 | 手机用 `↑`，其余按对应方向键 | 十字键 |
| 查看 / 暂停 | `V` / `Esc` | View / Menu |

**同样是互动，也要看图标。** 提示 `Y` 就按 `F`。提示十字键向右时按 `→`。游戏里提示手柄 `X` 时，这套布局对应的是空格。

[Darner 默认按键](https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/crates/darner-hle/src/modules/gameinput/mouse/darner.rs#L7-L17) · [游戏默认动作说明](https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/crates/darner-hle/src/modules/gameinput/mouse.rs#L383-L465)

## 菜单、地图和轮盘

- **游戏菜单**。把鼠标移到选项上，左键确认，右键返回，滚轮上下选择。键盘可以用方向键、`Enter` 和退格键。
- **世界地图**。按 `V` 调用查看功能。打开地图后，把指针移到目标附近，滚动滚轮缩放。按住左键或中键拖动地图，松开后再单击左键设路点或选择图标，右键返回。
- **物品轮盘**。按住 `Tab` 让轮盘保持打开，朝目标扇区移动鼠标。一个扇区有多个项目时滚动滚轮，看到要选的项目高亮后再松开 `Tab`。切另一页面用 `Tab + Q`。

地图鼠标操作需要游戏版本 1.0.2.1 并启用键鼠。参见 [地图操作说明](https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/crates/darner-hle/src/mapmouse.rs#L1-L25)。

## 驾驶和下车

以下按游戏版本 1.0.2.1、坐在驾驶位且 Keyboard driving（键盘驾驶）已开启说明。

| 操作 | 按键 |
| --- | --- |
| 上车或下车 | 靠近车门按 `F`，停车后再按 `F` 下车 |
| 加速 / 刹车或倒车 | 按住 `W` / 按住 `S` |
| 左转 / 右转 | `A` / `D`，轻点微调方向 |
| 手刹 | `空格`，松开即可释放 |
| 在支持的载具上前倾 / 后仰 | `Shift` / `Ctrl` |
| 调整车辆视角 | 移动鼠标。支持自动回正时，按 `F8` 切换 |
| 驾驶时画面提示 LB / RB | 轮盘关闭时也可以用鼠标右键 / 左键 |

如果想用专门的喇叭、车灯和飞行键，先了解 **Classic PC** 方案。该方案在键盘驾驶开启时用 `G` 鸣笛、`Q` 打开电台或车辆菜单、`H` 切换车灯。飞行时请看 [飞机和直升机](flight.md)。切换方案前请记录你改过的按键。

[驾驶映射](https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/crates/darner-hle/src/modules/gameinput/mouse/darner.rs#L103-L150) · [Classic PC 的驾驶与飞行](https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/docs/controls-and-input.md#L39-L48)

## 解谜与摇杆操作

先分清图标。**按下右摇杆**用鼠标中键。**右摇杆旁有箭头或圆弧**时要模拟摇杆移动。Darner 默认布局里的字母 `R` 已经对应手柄 B，直接按它可能会退出当前画面。

1. 按 `F1`，进入 Controls → Key bindings（按键绑定），找到含有 Puzzle drag 的动作。右摇杆找 right stick，左摇杆找 left stick。
2. 该项没有绑定时，按 `Enter` 后松手，给它选一个未占用的键。可以用鼠标侧键，也可以给左右摇杆各选一个不同的闲置键。按 `Esc` 可取消这次改键。
3. 关闭菜单，点回游戏。按住刚绑定的键，向箭头方向移动鼠标。需要保持角度时停住鼠标，继续按着键。需要旋转时按提示画圈。完成后松开，摇杆回中。
4. 已经在用 **Classic PC** 时，右摇杆拖动默认用 `R` 或鼠标前进侧键，左摇杆拖动用鼠标后退侧键。没有侧键时也可按上面的方法改。

[解谜键说明](https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/crates/darner-hle/src/modules/gameinput/mouse.rs#L550-L563) · [Darner 布局可绑定的动作](https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/crates/darner-hle/src/modules/gameinput/mouse.rs#L2168-L2171)

## 快捷键和排查

| 情况 | 怎么处理 |
| --- | --- |
| 键盘能动，鼠标转不了视角 | 先关掉菜单和地图，核对 Mouse & keyboard、Mouse capture（鼠标捕获）已开启，点回游戏，试一次 `F6` 或 Darner 布局的 `F9` |
| 鼠标移动太快或太慢 | 游戏接管鼠标后，用 `[` 降低灵敏度，`]` 提高。也可在 Controls 里找 Mouse sensitivity |
| 想看帧率 | 按 `F3` 显示或隐藏详细性能面板。在 Darner 键鼠布局下，`F9` 留给鼠标捕获 |
| 想切换第一人称 | 游戏版本 1.0.2.1 下按 `F7`，再按一次切回 |
| 键鼠选项被锁定 | 在 Controls 中核对 Input mode（输入模式），选择 Auto 或 Keyboard & Mouse，按提示重启游戏 |
| 手柄拔掉后图标仍没变 | Darner 自动图标通常在游戏启动时决定。先接好要用的设备再启动，或在 Controls 核对提示图标设置 |

[鼠标快捷键](https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/crates/darner-hle/src/modules/gameinput/mouse.rs#L3240-L3296) · [性能面板](https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/crates/darner-hle/src/modules/gameinput.rs#L558-L560) · [输入模式与图标](https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/docs/environment-variables.md#L33-L55)
