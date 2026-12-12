# Xbox 和 PlayStation 手柄教程

[启动器新手指南](../getting-started.md) · [键盘与手柄对照](README.md) · [Darner 键鼠](darner.md) · [LarpCity 键鼠](larpcity.md) · [飞行教程](flight.md)

适用 Darner v2026.12.12.02 和 LarpCity v1.3.1。以下按游戏内手柄方案 **Default（默认）** 编写。使用 PlayStation 手柄时，按转译器直接识别手柄的默认设置说明。

## 连接后先试一次

- **Xbox 手柄**。先让手柄与电脑连接。初次使用建议只接一只手柄，打开游戏后等编译到 100%，在开始画面按 `A`。也可以按中间靠右的 `Menu`（三条横线）。
- **PlayStation 手柄**。DualSense、DualSense Edge、DualShock 4 可通过 USB 或蓝牙连接。想使用原生识别时，先退出 DS4Windows 和 Steam，接好手柄再启动游戏。在开始画面按 `×`（叉），也可以按 `Options`。
- **验证是否生效**。进入菜单后，轻按一次方向键，观察选中项是否只移动一格。按 `A` 或 `×` 进入，再按 `B` 或 `○` 退回。进入能控制人物的场景后，试试左摇杆移动、右摇杆看四周。

使用手柄无需打开 Darner 的 Mouse & keyboard。按键图标显示 Xbox 字母时，PlayStation 玩家可以直接参照下一张表。

## 先认准按钮的位置

| 手指放在哪里 | Xbox | PlayStation |
| --- | --- | --- |
| 右侧四个按钮的下方 | A | × 叉 |
| 右侧四个按钮的右边 | B | ○ 圈 |
| 右侧四个按钮的左边 | X | □ 方块 |
| 右侧四个按钮的上方 | Y | △ 三角 |
| 手柄顶部左、右两颗短按键 | LB、RB | L1、R1 |
| 肩键后面能逐渐压下的扳机 | LT、RT | L2、R2 |
| 左侧四个方向 | 十字键（D-pad） | 方向键 |
| 把左、右摇杆垂直按下 | 按下 LS、按下 RS | L3、R3 |
| 中间靠右的菜单键 | Menu | Options |
| 查看功能 | View（两个重叠方框） | 按下触摸板 |

**最容易按错的是 X。** Xbox 提示 `X` 对应左边的 `□`，PlayStation 手柄下方的 `×` 对应 Xbox 的 `A`。

**推和按是两种动作。** 图标带方向箭头时，拇指向对应方向推摇杆。看到 L3、R3 或向下按的标记时，把摇杆像按钮一样垂直按出轻响。想在移动时触发摇杆按键，可以先向前推住摇杆，再用同一根拇指把它往下按。

[Darner 手柄映射](https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/crates/darner-hle/src/modules/gameinput/playstation.rs#L781-L798) · [LarpCity 手柄映射](https://github.com/larpcity/larp/blob/v1.3.1/crates/larp-hle/src/modules/gameinput/playstation.rs#L782-L799)

## 步行、互动和物品轮盘

| 想做什么 | Xbox | PlayStation |
| --- | --- | --- |
| 移动 / 转动视角 | 推左摇杆 / 推右摇杆 | 推左摇杆 / 推右摇杆 |
| 奔跑 | 移动时按下左摇杆 | 移动时按 L3 |
| 回头看 | 按下右摇杆 | 按 R3 |
| 跳跃、攀爬 / 菜单确认 | A | × |
| 蹲下 / 菜单返回 | B | ○ |
| 上下车、执行 Y 提示 | Y | △ |
| 执行十字键向右的互动提示 | 十字键右 | 方向键右 |
| 打开手机 | 十字键上 | 方向键上 |
| 打开物品轮盘 | 按住 LB | 按住 L1 |
| 轮盘里切换面板 | 按住 LB 再点 RB | 按住 L1 再点 R1 |
| 同时按下两个摇杆 | 按下 LS + RS | L3 + R3 |
| 暂停游戏 | Menu | Options |

**试一次轮盘。** 按住左肩键，向想选的扇区推右摇杆。需要换面板时，左肩键保持按住，再点一下右肩键。看到目标高亮后松开左肩键。

**解谜时出现圆弧。** `L` 代表左摇杆，`R` 代表右摇杆。按箭头方向推到合适位置，沿着圆弧缓慢转动。要求定住时保持角度，直到游戏确认。两个摇杆各有目标时，用两只拇指分别控制。

## 开车与停车

| 想做什么 | Xbox | PlayStation |
| --- | --- | --- |
| 上下车 | Y | △ |
| 加速 / 刹车、倒车 | RT / LT | R2 / L2 |
| 转弯 / 看四周 | 左摇杆 / 右摇杆 | 左摇杆 / 右摇杆 |
| 手刹 | A | × |
| 鸣笛 | 按下左摇杆 | L3 |
| 车灯 | 点按 X | 点按 □ |
| 电台或车辆菜单 | 十字键左 | 方向键左 |

**试一次起步和停车。** 坐到驾驶位后，轻压右扳机起步，慢慢推左摇杆调整方向。松开右扳机，再压左扳机减速。停稳就松开，持续压着可能会倒车。驾驶飞机和直升机时请看 [飞行教程](flight.md)。

[游戏默认动作](https://github.com/larpcity/larp/blob/v1.3.1/crates/larp-hle/src/modules/gameinput/mouse.rs#L1641-L1689) · [驾驶动作说明](https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/crates/darner-hle/src/modules/gameinput/mouse.rs#L530-L549)

## 打开转译器设置

**单按 Menu 或 Options 是游戏暂停。** 要调转译器设置，请用下面的组合键。

| 操作 | Xbox | PlayStation |
| --- | --- | --- |
| 打开或关闭转译器菜单 | 按住 View 再点 Menu | 按住 Create 再点 Options。PS4 用 Share 代替 Create |
| 上一页 / 下一页 | LB / RB | L1 / R1 |
| 选择项目 | 十字键或左摇杆 | 方向键或左摇杆 |
| 进入选项和确认 | A | × |
| 返回 | B | ○ |

Xbox 也可以按 `LB + RB + View`。手柄组合键没反应时，可用键盘 `F10` 打开这两款转译器的设置。需要切换按键图标时，检查 Controls（控制）里的手柄和提示图标选项。

[Darner 菜单组合键](https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/crates/darner-hle/src/modules/gameinput.rs#L665-L704) · [LarpCity 菜单组合键](https://github.com/larpcity/larp/blob/v1.3.1/crates/larp-hle/src/modules/gameinput.rs#L570-L604)

## PlayStation 触摸板怎么用？

- **按下整块触摸板**会发送 View。Darner 默认把 Create 留作组合键，单按 Create 不代替 View。LarpCity 还可用单按 Create 或 Share 发送 View。
- **手指在表面滑动**时不用把触摸板按下。原生手柄模式下，游戏版本 1.0.2.1 的世界地图支持单指拖动和双指捏合缩放。普通场景中向上、下、左、右划动可以模拟方向键。
- **Darner 专用**。游戏版本 1.0.2.1 中，按住 Create（PS4 为 Share）再按下触摸板，可切换第一人称。两款转译器也都支持键盘 `F7`。

[Darner 的触摸板与组合键](https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/docs/controls-and-input.md#L67-L93) · [LarpCity 的触摸板](https://github.com/larpcity/larp/blob/v1.3.1/docs/controls-and-input.md#L81-L99)

## 手柄失灵或重复输入

1. 先等编译完成，关闭转译器设置菜单，让游戏窗口处于前台。确认手柄已连接，先只保留准备使用的那一只。
2. PlayStation 手柄若出现按一次跳两格，先退出游戏和第三方手柄映射工具，再重新连接手柄并启动。避免同一只手柄同时以原生和虚拟 Xbox 手柄出现。
3. **图标不对但能操作**时，Darner 在自动模式下通常于启动时决定提示图标，先接好手柄再重启。LarpCity 的输入和提示都选 Auto 时会跟随最近使用的设备，先松开鼠标，再按手柄方向键。
4. **想切回键鼠**时，放开摇杆和扳机，稍等片刻再点击游戏画面。Darner 另需确认已启用 [Mouse & keyboard](darner.md)。
