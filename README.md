<p align="center">
  <img src="src/main/resources/logo.png" alt="Maid Dispatch Hub" width="180" />
</p>

# 车万女仆：调度中枢 / Maid Dispatch Hub v2.1.3

> A **Zero-Mixin** Minecraft **1.21.1 NeoForge** addon for **Touhou Little Maid** — build a **2×1×2 Maid Rest Station**, command your squad remotely with the **Progravity OS Wish Terminal**, automate base building, dual-track workshop/factory crafting, 2×2 chunk spiral mining, cross-dimensional armed combat support, and natural-language AI dispatching!
>
> *(Internal `mod_id` remains `biocomputer_maid_bridge` for 100% backward compatibility with existing worlds and configs.)*

![Minecraft](https://img.shields.io/badge/Minecraft-1.21.1-brightgreen)
![Loader](https://img.shields.io/badge/Loader-NeoForge%2021.1+-orange)
![Version](https://img.shields.io/badge/Version-2.1.3-blue)
[![License](https://img.shields.io/badge/License-MIT-blue)](LICENSE)

---

## 核心特色 / Key Features

### 1. 极简硬依赖与条件双配方 / Minimal Required Dependency
- **仅硬依赖 `Touhou Little Maid (1.5.0+)`**！无需强制安装机械动力或生物科技即可独立畅玩全部核心功能。
- **策略 A 条件双配方**：安装 `Create` 后自动启用机械动力系列配方；未安装 `Create` 时自动切换为原版 + 车万女仆独立配方，无冲突无重复。
- **双坐垫兼容引擎**：女仆休息站同时兼容**机械动力 16 色坐垫**与**车万女仆原版坐垫（`EntityChair`）**，支持自由混铺且自动防路过误吸。

### 2. 2×1×2 女仆休息站与 8 页签管理中枢 / Maid Rest Station
- **动态世界时间座钟 & 绿屏状态栏**：左上角 3D 机械座钟随游戏世界时间实时走针；顶部绿屏实时显示待命人数、坐垫数（最多 8 座）、队列与告警（涵盖满包、无法到达与**缺料停工 `missing_supply`**，支持 Create 显示链接器与比较器输出），告警每 5 秒敲响钟声提示并在排障后自动解除。
- **两行 8 页签黄铜管理界面**：`小队 / 队列 / 食物 / 隙间` + `防误存 / 工厂 / 支援 / 权限`，多人同开同一休息站时修改即时广播同步。
  - **小队 & 食物页签**：切换派单策略（`轮询 / 按序 / 随机`）、远程打开女仆背包（按 `ESC` 自动返回小队页）、独立食堂食物槽每 2 秒自动均分食物至各女仆专属食物格（支持漏斗/机械手补粮）。
  - **单隙间双向存/取 & 标准标签准入路由**：1 张隙间同时支持存货与取货，悬停命名框**滚轮快速切换**标准预设并自动适配中英文双语显示与归一匹配：
    - `工具箱 / Toolbox`：仅准入非战斗工具（镐/斧/锹/锄/剪刀/打火石/桶类），火把、垫脚石与杂物自动路由至无标签通用隙间或工作区公用箱；
    - `军械库 / Armory`：仅准入护甲、盾牌、近战/远程武器与弹药（斧头归工具箱）；
    - 同标签多容器按槽位顺序满箱顺延，全部满/未配置时自动回退无标签通用隙间与工作区公用箱。
  - **38 格防误存保护 & 自动卸货**：可视化 38 格防误存矩阵（左键红叉禁卸、右键设食物专槽）+ 9 格 JEI 幽灵过滤槽，食堂配额计入背包、主副手与隐藏格已有食物，进食剩余自动并回食物专槽，非食物回插与掉落拾取严格避让食物专槽；任意任务完工、紧急召回或遇险撤退均先安全卸货并直传回座。

### 3. 许愿终端「Progravity OS」、多盒工作区与创造工作箱 / Wish Terminal, Workspaces & Creative Workbox
- **双轨联系人 & 站名实时同步**：可直接潜行右键绑定**女仆休息站**发单，也可选装 `Create: Biotech` 绑定**能工智人**玩可视化积木与预设库；休息站改名后**自动同步至所有在线/离线已绑定手机**（统一 32 字符上限，手机端锁定站名防止误改），能工智人仍可自由自定义别名；个人框选、派单与反馈音效实行单播隔离，多人联机互不干扰。
- **强力胶式多盒工作区**：两点框选仓库与工坊加入工作区（最多叠加 16 盒），世界内实时翡翠绿高亮预览，**手持终端左键绿色框即可直接移除该盒**，增删改实时同步给在线协作者；纯存储容器自动汇聚为公用仓，工坊设备自动索引，带标签专用隙间箱严格隔离不串仓。
- **创造工作箱（Creative Workbox）**：创造物品栏专属工作区后端无限取/存容器，放入工作区或绑定隙间后可供女仆无限按需取料/配装与兜底收货，方便整合包作者与玩家快速测试调度链路。
- **5 大分类抽屉 & 补给单套组**：包含 `工程 / 制造 / 后勤 / 战术 / 工作区` 抽屉与顶部智能置顶高频位；左下角蓝图/物品幽灵槽支持 JEI 拖拽；双栏剪贴板「补给单/套组」支持自定义常备套组与多单混搭。

### 4. 全能基建、自动合成闭环、工坊加工与工厂标记卡 / Construction, Auto-Crafting & Workshop
- **全任务缺料自动合成闭环**：休息站默认启用 `手搓优先（HANDCRAFT_FIRST）` 策略（可随时切换关闭或工厂优先），支持 2×2 免工作台及工作台 3 层递归自动合成工具与材料；必需物资合成失败时安全中止并触发统一缺料告警，砍树缺斧头等可选工具则温和提示并继续作业。
- **基地工程**：
  - **蓝图安全站桩建造**：单女仆就位安全锚点后无限触及距离按序清障与建造，受领地/世界边界拒绝放置的方块自动跳过、足额退料并在完工回执中准确汇报；模组内置开局安全屋蓝图 `first_night_shelter.nbt`（安装 `Create` 时自动释放）。
  - **整地、伐木、照明与开荒**：整地推平（含贵重方块防误拆警告）、平铺填坑、伐木造林、区域插火把（光照 ≥ 7 舒适排布）、一键开荒播种（默认自动灌溉、无水桶温和提示继续耕种、支持种子被女仆偷吃回执提醒）、掉落物清扫与旧仓库搬家。
- **7 大工坊技能 & 烧炼数量守卫**：工作台多级递归手搓、**智能烧炼**（按补给单建立持久化本单账本，跳过预存原料炉并严格按目标数量投料/结算，重载存档不超烧）、批量切石、多批自动酿造、砂轮祛魔、铁砧修补、种子堆肥。
- **工艺单剪贴板「工厂标记卡」**：右键容器绑原料口（A/B/C…）、潜行右键绑产物口（Z/Y/X…），手持卡片彩色高亮框 + 准星代号提示 + 左键取消绑定；右键空气打开弹簧夹工艺单 GUI，支持 **JEI 配方 `+` 一键导入**、滚轮调数与「可复用」模具标记；亦兼容 Create 6.0 工厂仪表与蛙港收货。

### 5. 两阶段 2×2 区块螺旋挖矿 / 2×2 Chunk Spiral Mining
- **回字螺旋阶梯 + 横向支道无定形连锁**：支持最多 `2×2` 区块串行掘进至维度底限 +6（主世界 `Y = -58`）；沿内缩 1 格回字环道开凿 1×3 阶梯；一次性分片扫描全区块矿脉（含外墙 0/15），到达矿层即掘 1×2 支道以无定形 3D 连锁采空同种矿脉（合并石头与深板岩版本）。
- **智能续挖与低等级矿绕行**：
  - **维度级区块锚点持久化**：重复对同一区块下达挖矿任务时自动复用原始入口基准高度，避免多次挖矿导致螺旋阶梯逐次下沉；支持中途卸载区块/重进存档断点续挖。
  - **低等级矿自动绕行**：当前镐挖掘等级不足且无法自动合成高阶镐时，自动跳过该矿并温和提示，继续开采同层与下层可采矿脉（仅阶梯物理必经断面不可绕行或完全无镐时安全中止报警）。
  - **火把可选 & 全方位安全守护**：火把耗尽且无法合成时温和提示并继续挖矿；严禁挖掘脚下正下方方块、路基塌沙自动补圆石、六面封堵水/岩浆、满包卸货自动保留 1 组圆石垫脚石；地下遇敌怪索敌或受击时立即安全卸货撤回并向手机推送坐标告警。

### 6. 隙间跃迁升级与分模式「⚔ 女仆支援」武装空降 / Warp & Combat Support
- **隙间跃迁升级**：支持跨维度 / 超 80 格远程出勤，以及作业**中途满包时记录原位坐标 → 瞬间回站卸货 → 精准传回原位续作**。
- **开关式武装空降**：支持 1~4 人出动、残血自动撤回与 **5 大独立战斗模式**（`近战 / 弓箭 / 弩箭 / 弹幕 / 枪械`，装有 TaCZ 等枪械模组时自动解锁枪械模式，跨维跃迁与重载后自动完成远程武器重初始化并支持大视野远程索敌）；每种模式独立保存 7 格幽灵配装且严格按槽位标签校验，弹药槽支持滚轮调携带数（`Shift ±64`）与库存不足均分提示；撤回时先归还军械装备再自动卸货清战利品，并附带军械遗失审计提示且不阻塞后续配装。

### 7. Progravity AI 助手 & 内置双语帕秋莉手册 / AI Assistant & Guidebook
- **本机零泄露 AI 助手**：支持接入 DeepSeek / OpenAI / 本地 Ollama 等兼容接口，API Key 独立保存在操作系统用户级私有目录（Windows：`%LOCALAPPDATA%\biocomputer_maid_bridge\ai_secret.json`；Linux/macOS：`${XDG_CONFIG_HOME:-~/.config}/biocomputer_maid_bridge/ai_secret.json`，并支持只读环境变量 `PROGRAVITY_AI_API_KEY`），启动自动迁移清空旧版 `client.toml` 残留密钥——打包分享整合包 `config/` 绝不泄露密钥，且永不传服务端、不入存档、不写日志。测试连通同步校验 Model 列表，支持多行大窗、顶部 `?` 示例词、多步骤默认串行调度、**「✎ 修改方案」**迭代与左键气泡**「↺ 撤回并编辑」**；在能工智人模式下支持自动生成、离线校验、自修复与一键回滚。
- **全量中英双语本地化**：完整覆盖全部客户端界面、服务端任务与工作区通知、默认站名/别名/套组名、帕秋莉双语图文手册，以及休息站英文长文案自适应排版与跑屏滚动；AI 助手回复自动跟随客户端游戏语言。
- **双语图文手册**：安装 `Patchouli` 时首次入世自动发放 **9 章 22 篇 91 页**中英双语图文指导书《车万女仆：调度中枢 手册》。
- **内置版本更新检测提醒**：复用 NeoForge 原生 `VersionChecker` 异步检测新版本，主菜单 Mods 列表展示更新角标，首次进档于聊天栏按客户端语言单次提醒新版本号并附可点击下载链接；断网或异常全静默，整合包作者亦可在客户端配置 `biocomputer_maid_bridge-client.toml` 中将 `enableUpdateNotification` 设为 `false` 关闭进档提醒。

### 8. 可选模组软兼容 / Optional Soft Integrations
- **Sophisticated Backpacks / Storage**：为精妙背包提供「快递升级」，单张隙间双向跨维度补货/卸货，支持**原版/精妙潜影盒等不可嵌套物品直转基地非潜影盒仓库**，严格保护记忆锁定槽，多背包可在后勤抽屉按「目标隙间」切换；同时为精妙存储限类桶（`Limited Barrel`）提供零硬依赖软兼容，支持锁定空槽正常存入与自动槽位记忆。
- **Create: Biotech**：提供能工智人女仆调度积木分类（含 `missing_supply` 缺料停工告警检测）与 2 套官方精选程序预设（`农林自动化总管`、`女仆餐厅智能排班`）。
- **TaCZ (Timeless and Classics Zero)**：武装支援自动解锁枪械模式，支持跨维空降自动初始化抽枪与大范围远程索敌。
- **Maid Restaurant**：提供基础软兼容（大厨/侍者派单与待处理订单查询积木；更深度适配将在后续版本完善）。

---

## 前置依赖 / Requirements

| Mod | Version | Required |
| --- | --- | --- |
| Minecraft | `1.21.1` | **Required** |
| NeoForge | `21.1+` | **Required** |
| [Touhou Little Maid](https://www.curseforge.com/minecraft/mc-mods/touhou-little-maid) | `1.5.0+` | **Required** |
| [Create](https://www.curseforge.com/minecraft/mc-mods/create) | `6.0.0+` | Optional (soft compat) |
| [Create: Biotech](https://www.curseforge.com/minecraft/mc-mods/create-biotech) | `2.2.0+` | Optional (soft compat) |
| [Sophisticated Backpacks](https://www.curseforge.com/minecraft/mc-mods/sophisticated-backpacks) | `3.26.27+` (with `Sophisticated Core 1.5.47+`) | Optional (soft compat) |
| [Patchouli](https://www.curseforge.com/minecraft/mc-mods/patchouli) | `1.21-87+` | Optional (in-game manual) |
| [JEI](https://www.curseforge.com/minecraft/mc-mods/jei) | `19.x` | Optional (drag & recipe import) |

---

## 从源码构建 / Building from Source

1. 安装 **JDK 21**。
2. 按 [`libs/README.md`](libs/README.md) 说明，将第三方 `compileOnly` 依赖 JAR 放入 `libs/` 目录。
3. 在项目根目录执行：
   ```bash
   ./gradlew build
   ```
   （Windows 可执行 `gradlew.bat build`）
4. 编译产物位于 `build/libs/biocomputer_maid_bridge-2.1.3.jar`。

---

## 作者与致谢 / Authors & Credits

- **Author**: LingSan1225
- **Credits**: Co-developed with Antigravity (Gemini)

---

## 开源协议 / License

本项目基于 [MIT License](LICENSE) 开源。
