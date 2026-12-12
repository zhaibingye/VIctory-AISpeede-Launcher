# 飞机和直升机怎么开

[按键速查](README.md) · [Darner 键鼠](darner.md) · [LarpCity 键鼠](larpcity.md) · [手柄教程](gamepad.md)

**先确认坐在飞行员位置。** 以下键鼠操作适用于游戏版本 **1.0.2.1** 的 **Classic PC** 方案。手柄按游戏默认飞行操作说明。

- **LarpCity** 新配置默认使用 Classic PC。按 `F10` 到 Controls（控制）里查看 Controls profile（按键方案）。
- **Darner** 新配置默认使用 Darner 布局。想用下表的专用键盘飞行键时，按 `F1` 到 Controls 中确认键鼠已开启，再选择 Classic PC。**切换预设会替换现有绑定**，已改过键的玩家请先记录原设置。用手柄飞行无需切换键鼠方案。
- **没有数字小键盘也能开**。直接用字母键 `I J K L`。下表的 `Num` 表示键盘最右侧的数字小键盘，使用前请打开 `Num Lock`。

## 先记住三个动作

**转机头**是让飞机朝左或朝右。**抬头、低头**是让机头向上或向下。**侧倾**是让左翼或右翼向下。只希望机头稍微朝左时，先轻点 `A`。想让左翼向下倾斜时再用 `J`。

| 操作 | 键盘 | 数字小键盘备选 | Xbox | PlayStation |
| --- | --- | --- | --- | --- |
| 飞机加速 / 直升机上升 | `W` | `Num +` | RT | R2 |
| 飞机减速 / 直升机下降 | `S` | `Num -` | LT | L2 |
| 机头向左 / 向右转 | `A` / `D` | `Num 7` / `Num 9` | X / B | □ / ○ |
| 抬起机头 | `K` | `Num 5` | 左摇杆向后拉 | 左摇杆向后拉 |
| 压低机头 | `I` | `Num 8` | 左摇杆向前推 | 左摇杆向前推 |
| 向左 / 向右侧倾 | `J` / `L` | `Num 4` / `Num 6` | 左摇杆向左 / 向右 | 左摇杆向左 / 向右 |
| 收放起落架（支持时） | `G` | — | 按下左摇杆 | L3 |

## 第一次让飞机离地

1. **先加速。** 按住 `W`，用 `A` 和 `D` 轻点修正方向，让飞机沿跑道前进。手柄按右扳机，用上表的左右转向键微调。
2. **再抬头。** 等飞机有了速度，保持 `W` 按下，再按 `K` 或 `Num 5`。用手柄时保持右扳机按下，把左摇杆轻轻往后拉。
3. **离地后松开抬头键。** 让机头保持合适角度。需要修正时轻点 `I` 或 `K`。机翼歪了，用 `J` 或 `L` 向另一侧轻调。
4. 有可收放起落架的机型，离地后按一次 `G` 收起，准备降落前再按一次放下。

## 第一次让直升机移动

按住 `W` 或右扳机先垂直上升。离地后轻点 `I` 或轻推左摇杆向前，让机头稍微向下，观察前进速度。用 `A` / `D` 转机头。想下降时轻按 `S` 或左扳机，注意高度变化。

## 为什么按了没有反应？

- **只有加速，拉不起来。** 先保持加速再按 `K`。使用小键盘时，确认 Num Lock 亮着，或改用字母 `K` 排除小键盘问题。
- **按键仍然在控制视角。** 核对所在座位、游戏版本和 Controls profile。查找 Controls 中以 Aircraft 开头的动作，确认有对应的绑定。
- **按键和地面驾驶不同。** 飞行员位置会临时使用飞行键。比如 `G` 在车里是喇叭，在飞机上可以收放起落架。

参考 [Darner 飞行键与手柄动作](https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/crates/darner-hle/src/modules/gameinput/mouse.rs#L564-L634)、[Darner Classic PC 预设](https://github.com/tyr0nsur/Darner/blob/v2026.12.12.02/crates/darner-hle/src/modules/gameinput/mouse.rs#L1917-L1933)、[LarpCity 飞行键与手柄动作](https://github.com/larpcity/larp/blob/v1.3.1/crates/larp-hle/src/modules/gameinput/mouse.rs#L442-L512) 和 [LarpCity 起飞说明](https://github.com/larpcity/larp/blob/v1.3.1/docs/controls-and-input.md#L51-L60)。
