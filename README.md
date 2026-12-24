<p align="center">
  <img src="src/main/resources/logo.png" alt="Biocomputer Maid Bridge" width="180" />
</p>

# Biocomputer Maid Bridge v2.0（能工智人 × 女仆调度桥）

> A zero-Mixin **Minecraft 1.21.1 NeoForge** bridge mod connecting **Create: Biotech** Biocomputers, **Create 6.0**, and **Touhou Little Maid** — make wishes on your **Progravity OS** brass tablet, and let Biocomputers & Maids handle building, forestry, terraforming, factory upkeep, and cross-dimensional courier logistics!

![Minecraft](https://img.shields.io/badge/Minecraft-1.21.1-brightgreen)
![Loader](https://img.shields.io/badge/Loader-NeoForge%2021.1+-orange)
![Version](https://img.shields.io/badge/Version-2.0.0-blue)
[![License](https://img.shields.io/badge/License-MIT-blue)](LICENSE)

---

## 核心特色 / Key Features

### 1. 许愿终端「Progravity OS」与能工智人程序预设库
- **4:3 大屏黄铜平板 (`biocomputer_maid_bridge:progravity_phone`)**：原生复用 `Create: Biotech` 黄铜九宫格界面，内置联系人列表、实时聊天记录、未读角标、快捷愿望按钮栏、蓝图/物品幽灵附件槽与真实 36 格玩家物品栏。
- **实时三态监控与关机锁定**：零 Mixin 直读能工智人真实运行态，在终端实时显示 **「运行中 / 出错了 / 已关机」** 三态；当能工智人处于关机或报错停机状态时自动锁定右侧主操作区并居中提示关机状态与原因；任务缺料/缺工具/报错通知自动切换为**「村民：拒绝」**提示音与暖红气泡高亮。
- **仿 Create 蓝图与笔的选区交互**：支持 `Ctrl` 选中空气定点、`Ctrl + 滚轮` 推拉选区面，并在命中容器/机器/休息站/能工智人/床等**贵重方块**时自动弹出二次确认防误拆警告。
- **Create 剪贴板补给单 & 套组管理器**：自由保存自定义套组，支持「套组+单件 / 多套组 / 多单件」任意组合下单与长列表滚动指示；软兼容 **JEI** 直接拖拽任意物品（完整保留 DataComponents，含 TACZ 各口径子弹等）。
- **能工智人程序预设库**：在能工智人编程界面标题栏内嵌「程序预设」按钮，支持玩家保存/跨台复用自定义拼图，并开箱自带 3 套全核心库官方预设（`新手全能管家`、`农林自动化总管`、`随身工坊快递总管`）。

### 2. 三层架构调度与 2×1×2 女仆休息站
- **Frogport 风格按站名寻址**：支持多对多调度与同名休息站集群负载均衡；底层四向水平连通机械动力原版 16 色坐垫自动 BFS 扩容至最多 **8 座**；任务完工返座遇阻卡死时自动保底传送回坐垫待命。
- **5 标签页黄铜管理界面**：小队总览（含整地「剪草叶」开关）、非阻塞 FIFO 任务队列、6 槽蛙港标签隙间（兼容精妙存储箱子/木桶、机械动力保险库等一切 `IItemHandler` 容器）、38 格可视化防误存矩阵 + 9 格过滤、独立站长黑白名单。
- **机械动力告警联动**：满包无箱或 25 秒路径受阻时触发布谷鸟提示音、LED 跑屏红警、比较器信号（`0 / 8 / 15`）及显示链接器输出。

### 3. 内置 4+1 隐藏女仆工程工种（仅能工智人调度，不污染原版任务面板）
- **拟真原版挖掘/放置与附魔体系**：挖掘耗时严格遵循 Minecraft 原版玩家公式并带实时方块裂纹与挥手动作，放置节奏贴近玩家手感；严格校验**工具类型与挖掘等级（Tier）**，绝不空手挖石头或拿低级镐挖废矿石，完整支持**效率、时运、精准采集、耐久**及自动熔炼类附魔/GLM 战利品修改器，工具耐久 ≤ 2 自动换新。
1. **蓝图建造工 (`build_schematic`)**：蓝图解析与立项独立于能工智人单刻预算（杜绝单刻超时停机），征召半数空闲女仆协建 Create 蓝图；自动清场 + 逐层建造 + 门/床双格原子摆放 + 水平 5.5 格无限垂向伸手 + 防窒息与完工自动撤出室外 + 缺料/缺工具聚合清单与补齐自动续建。
2. **伐木造林工 (`lumberjack`)**：按独立树木聚类逐棵砍伐（有斧切斧、无斧空手），树根砍断触发整树 3D 连锁采集 → 清扫掉落物 → 原地补种树苗。
3. **整地挖填工 (`terraform_clear` / `terraform_fill`)**：推平按方块类型与挖掘等级严格切工具；填坑支持女仆占位自动避让重试、满包临时卸货与休息站取货隙间自动补料。
4. **方块交互工 (`block_interact` / `block_sneak_interact`)**：模拟玩家右键或潜行右键执行工业运维交互。
5. **通用配货 / 分拣工 (`courier_sort`)**：支持整包清空与多物品组合清单自动多趟往返搬运、防误存槽避让与单条精准汇总回执。

### 4. 精妙背包软联动「快递升级（Courier Upgrade）」与跨维度快递
- 当安装了 **Sophisticated Backpacks** 时自动注册 **`biocomputer_maid_bridge:courier_upgrade`**（未安装时完全静默跳过，零硬依赖）。
- 升级侧边页支持放入车万女仆「隙间」一键绑定当前精妙背包的全局 UUID；女仆在主世界或随身工坊中均可跨维度直达玩家背包/Curios 背部槽/地上背包完成空投补货与战利品回库，同时严格保护精妙背包的**记忆锁定槽（MemorySettingsCategory）**。

---

## 前置依赖 / Requirements

| Mod | Version | Required |
| --- | --- | --- |
| Minecraft | `1.21.1` | Required |
| NeoForge | `21.1+` | Required |
| [Create](https://www.curseforge.com/minecraft/mc-mods/create) | `6.0.0+` | Required |
| [Create: Biotech](https://www.curseforge.com/minecraft/mc-mods/create-biotech) | `2.2.0+` | Required |
| [Touhou Little Maid](https://www.curseforge.com/minecraft/mc-mods/touhou-little-maid) | `1.5.0+` | Required |
| Sophisticated Backpacks | `3.26+` | Optional (soft compat) |
| JEI | `19.x` | Optional (soft compat) |

---

## 从源码构建 / Building from Source

1. 安装 **JDK 21**。
2. 按 [`libs/README.md`](libs/README.md) 说明，将编译依赖 JAR 放入 `libs/` 目录。
3. 在项目根目录执行：
   ```bash
   ./gradlew build
   ```
   （Windows 可执行 `gradlew.bat build`）
4. 编译产物位于 `build/libs/biocomputer_maid_bridge-2.0.0.jar`。

---

## 更新计划 / Roadmap

- **`v2.1` 规划中（尚未实装）**：许愿终端直连休息站、女仆工作区、高频即时杂活、缺料自动合成、区块螺旋自主挖矿、《女仆餐厅》联动、隙间跃迁升级与女仆支援、本地 AI 愿望助手。完整中英双语计划见 [`ROADMAP.md`](ROADMAP.md)。

---

## 开源协议 / License

本项目基于 [MIT License](LICENSE) 开源。
