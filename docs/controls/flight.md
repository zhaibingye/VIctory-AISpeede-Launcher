# 飞机和直升机怎么开

[按键速查](README.md) · [VODKA 键鼠](vodka.md) · [LarpCity 键鼠](larpcity.md) · [手柄教程](gamepad.md)

**先确认坐在飞行员位置。** 以下按游戏版本 1.0.2.1、VODKA 默认绑定和 LarpCity 的 Classic PC 方案说明。

- **LarpCity** 新配置默认使用 Classic PC。按 `F10` 到 Controls（控制）里查看 Controls profile（按键方案）。
- **VODKA** 在官方界面进 Settings → Controls 查看绑定，游戏中可按 `F10`。默认用 `Q` 和 `E` 转机头，`Ctrl` 抬头，`Shift` 低头。
- **没有数字小键盘也能开**。直接用字母键 `I J K L`。下表的 `Num` 表示键盘最右侧的数字小键盘，使用前请打开 `Num Lock`。

## 先记住三个动作

**转机头**是让飞机朝左或朝右。**抬头、低头**是让机头向上或向下。**侧倾**是让左翼或右翼向下。

| 操作 | VODKA | LarpCity 主键区或小键盘 | Xbox | PlayStation |
| --- | --- | --- | --- | --- |
| 飞机加速 / 直升机上升 | `W` | `W` 或 `Num +` | RT | R2 |
| 飞机减速 / 直升机下降 | `S` | `S` 或 `Num -` | LT | L2 |
| 机头向左 / 向右转 | `Q` / `E` | `A` / `D` 或 `Num 7` / `Num 9` | X / B | □ / ○ |
| 抬起机头 | `Ctrl` | `K` 或 `Num 5` | 左摇杆向后拉 | 左摇杆向后拉 |
| 压低机头 | `Shift` | `I` 或 `Num 8` | 左摇杆向前推 | 左摇杆向前推 |
| 向左 / 向右侧倾 | `A` / `D` | `J` / `L` 或 `Num 4` / `Num 6` | 左摇杆向左 / 向右 | 左摇杆向左 / 向右 |
| 收放起落架（支持时） | `G` | — | 按下左摇杆 | L3 |

## 第一次让飞机离地

1. **先加速。** 按住 `W` 或右扳机，沿跑道前进。轻点上表的转向键修正方向。
2. **再抬头。** 保持加速，VODKA 按 `Ctrl`，LarpCity 按 `K` 或 `Num 5`。用手柄时把左摇杆轻轻往后拉。
3. **离地后松开抬头键。** 如果机翼歪了，按上表的侧倾键向另一侧轻调。
4. 有可收放起落架的机型，离地后按一次 `G` 收起，准备降落前再按一次放下。

## 第一次让直升机移动

按住 `W` 或右扳机先垂直上升。离地后轻点低头键或轻推左摇杆向前，观察前进速度。轻点转向键转机头。想下降时轻按 `S` 或左扳机。

## 为什么按了没有反应？

- **只有加速，拉不起来。** 保持加速再按对应的抬头键。使用小键盘时确认 Num Lock 亮着。
- **按键仍然在控制视角。** 核对所在座位、游戏版本和 Controls profile。查找 Controls 中以 Aircraft 开头的动作，确认有对应的绑定。
- **按键和地面驾驶不同。** 飞行员位置会使用飞行键。支持收放起落架的机型可按 `G`。

参考 [VODKA 飞行绑定](https://github.com/skuza-oss/vodka/blob/v0.7.0/launcher/src-tauri/src/bindings.rs#L142-L146)、[LarpCity 飞行键与手柄动作](https://github.com/larpcity/larp/blob/v1.3.1/crates/larp-hle/src/modules/gameinput/mouse.rs#L442-L512) 和 [LarpCity 起飞说明](https://github.com/larpcity/larp/blob/v1.3.1/docs/controls-and-input.md#L51-L60)。
