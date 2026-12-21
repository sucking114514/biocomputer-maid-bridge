# Biocomputer Maid Bridge（能工智人 × 女仆调度桥）

> A zero-Mixin **Minecraft 1.21.1 NeoForge** bridge mod connecting **Create: Biotech** Biocomputers, **Create 6.0**, and **Touhou Little Maid** — dispatch maids via Scratch-style Biocomputer programs through a **2×1×2 Maid Rest Station**!

![Minecraft](https://img.shields.io/badge/Minecraft-1.21.1-brightgreen)
![Loader](https://img.shields.io/badge/Loader-NeoForge%2021.1+-orange)
[![License](https://img.shields.io/badge/License-MIT-blue)](LICENSE)

---

## 核心特色 / Key Features

- **三层架构调度（能工智人 → 女仆休息站 → 终端女仆小队）**
  - **Frogport 风格按站名寻址**：给休息站命名后，在能工智人积木里填入站名即可下发任务；支持**多对多**（多台能工智人共享同一休息站，同名休息站自动成集群负载均衡）。
  - **2×1×2 樱花木×黄铜多方块休息站**：左上带 45° 斜屋顶布谷鸟钟与御币纸垂，右上为轻薄黄铜 LED 屏（带紫晶隙间天线与实时待命/队列/告警文字渲染），下方为双抽屉单门樱花木柜。
  - **机械动力原版坐垫扩容**：在休息站底层同一高度水平四向铺设机械动力原版 16 色坐垫（`create:*_seat`），自动 BFS 识别扩容，单站上限 **8 座**。
- **「能工智人终端」女仆模式（零 Mixin，严格守规矩）**
  - 需先开启 **小家（Home）模式** 才可切入；处于终端模式期间锁定小家模式。
  - 严格遵守车万女仆日程表：仅工作时间（`Activity.WORK`）在坐垫待命并接受派单，下班时间完全自由游玩/睡觉。
  - 绑定的坐垫被敲掉时自动切回休闲模式（保持 Home）并解绑注销。
- **5 标签页黄铜风管理界面**（100% 复用 `Create: Biotech` 原生黄铜九宫格贴图）
  1. **小队总览**：实时头像、状态、当前任务简称、背包占用、派单策略（轮询/按序/随机）、小队调序、单人/全队召回、远程打开女仆背包（每秒实时刷新）。
  2. **任务队列**：非阻塞 FIFO 队列可视化面板，查看每条排队任务的坐标、半径、实时等待原因（等待空闲女仆/缺少对应工具/非工作时间等），支持单条取消与一键清空队列。
  3. **隙间配置**：6 个隙间饰品槽，每槽配独立蛙港式标签框（有标签精确匹配优先，留空作为通用兜底）；支持途中满包自动插队卸货与完工自动顺路卸货。
  4. **防误存过滤**：复刻车万女仆 38 格可视化红叉矩阵（6×6 背包 + 主副手）+ 9 格全局过滤槽（兼容机械动力列表/属性过滤器），饰品栏与 Curios 栏永不自动卸货。
  5. **访问权限**：单站独立站长管理员 + 在线玩家一键勾选白/黑名单，联机友好。
- **机械动力深度联动告警**
  - 满包无卸货点或连续 25 秒路径受阻时：女仆冒气泡回座（不作弊瞬移），休息站周期响起机械动力同款布谷鸟提示音，输出红石比较器信号（正常 `0` / 满包 `8` / 无法到达 `15`），并原生对接**显示链接器 + 翻牌显示器**。
- **14 个能工智人积木（并入 `create_biotech:core` 核心库，开局可用）**
  - 支持单点坐标（`x,y,z` / `~x,~y,~z`）与**对角线两点矩形区**（`x1,y1,z1;x2,y2,z2` / `->` / `to`）。
  - 包含 22 种内置女仆任务模式（农田、瓜果、甘蔗、剪羊毛、挤奶、繁殖、采蜜、插火把、灭火、厨房炒菜、手摇曲柄、钓鱼、各系警戒等）及 7 个状态/作物/容器传感积木。
- **第三方车万女仆附属扩展接口**
  - 动态 `TaskManager` 兜底（直接在「派遣执行外部任务」积木填 `modid:task_id`）。
  - 数据包扩展：`data/<namespace>/biocomputer_maid_bridge/tasks/*.json`。
  - Java API：`MaidBridgeTaskRegistry.registerTask(...)`。

---

## 前置依赖 / Requirements

| Mod | Version |
| --- | --- |
| Minecraft | `1.21.1` |
| NeoForge | `21.1+` |
| [Create](https://www.curseforge.com/minecraft/mc-mods/create) | `6.0.0+` |
| [Create: Biotech](https://www.curseforge.com/minecraft/mc-mods/create-biotech) | `2.0.0+` |
| [Touhou Little Maid](https://www.curseforge.com/minecraft/mc-mods/touhou-little-maid) | `1.5.0+` |

可选兼容附属（内置模式支持，无需硬前置）：
- `Maid Use Hand Crank` (`maidusehandcrank:hand_crank_task`)
- `Maid's Soul Kitchen` (`maidsoulkitchen:cook`, `berries_farm`, `fruit_farm`)

---

## 合成配方 / Crafting Recipe

**女仆休息站 (`biocomputer_maid_bridge:maid_rest_station`)**：

```text
[ 布谷鸟钟 ]  [ 翻牌显示器 ]  [ 黄铜板   ]
[ 黄铜机壳 ]  [   红石粉   ]  [ 黄铜机壳 ]
[ 樱花木板 ]  [  樱花木板  ]  [ 樱花木板 ]
```

---

## 能工智人积木一览 / Biocomputing Blocks

| 类型 | 积木 | 说明 |
| --- | --- | --- |
| 指令 | `派遣 [站名] 到 [坐标/矩形] 执行 [模式]` | 派遣女仆执行 22 种内置车万女仆模式 |
| 指令 | `派遣 [站名] 到 [坐标/矩形] 做 [任务ID]` | 派遣执行第三方车万女仆附属任务 |
| 指令 | `设派单半径 [R] 持续 [S] 秒` | 设定本机后续派单的工作半径与持续时长（0=按空闲自动完工） |
| 指令 | `设派单隙间标签 [标签]` | 指定后续派单优先使用的休息站隙间标签 |
| 指令 | `让 [站名] 执行 [卸货/取货] 使用隙间 [标签]` | 主动触发按隙间标签存取货 |
| 指令 | `派遣 [站名] 移动到 [坐标] 停留 [S] 秒` | 派遣女仆定点巡逻/停留 |
| 指令 | `召回 [站名] 的女仆（筛选模式 [模式]）` | 召回全队或指定模式女仆并清理对应排队任务 |
| 传感 | `区域 [坐标/矩形] 半径 [R] 的作物全部成熟` | 布尔值，检测区域内作物是否全部达到最大成熟度 |
| 传感 | `区域 [坐标/矩形] 半径 [R] 的成熟作物数` | 数值，返回已成熟作物格数 |
| 传感 | `休息站 [站名] 的空闲女仆数` | 数值，同名集群汇总空闲上班女仆数 |
| 传感 | `休息站 [站名] 的排队任务数` | 数值，同名集群汇总队列任务数 |
| 传感 | `休息站 [站名] 处于 [任意/满包/无法到达] 告警` | 布尔值，检测站点告警状态 |
| 传感 | `容器 [坐标] 中 [物品] 的数量` | 数值，统计指定坐标方块容器内的物品总数 |
| 传感 | `容器 [坐标] 的剩余空槽位` | 数值，统计指定坐标方块容器的空槽位数 |

---

## 从源码构建 / Building from Source

1. 安装 **JDK 21**。
2. 按 [`libs/README.md`](libs/README.md) 说明，将 Create 6.0、Create: Biotech 2.x、Touhou Little Maid 1.5.x 以及 Create 内嵌的 Flywheel / Ponder / Registrate JAR 放入 `libs/` 目录。
3. 在项目根目录执行：
   ```bash
   ./gradlew build
   ```
   （Windows 可执行 `gradlew.bat build`）
4. 编译产物位于 `build/libs/biocomputer_maid_bridge-1.0.1.jar`。

---

## 开源协议 / License

本项目基于 [MIT License](LICENSE) 开源。
