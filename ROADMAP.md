# Biocomputer Maid Bridge v2.1 更新计划 / Update Plan

[中文](#中文版) | [English](#english)

---

<a id="中文版"></a>
## 中文版

适用于 Minecraft 1.21.1 · NeoForge 21.1+
保持零 Mixin；可选附属全部软兼容，未安装时自动跳过。

## 1. 许愿终端直连女仆休息站
- 潜行右键即可把女仆休息站加为联系人，点一下立即派单，无需经过能工智人。
- 联系人分两类：
  - **休息站直连**：建造、砍树、整地、挖矿、快递等即时任务；
  - **能工智人**：定时、条件、多步自动化编排。
- 界面改为「工程 / 制造 / 后勤 / 战术」四大分类 + 3~4 个常用快捷位；拖入蓝图、矿石、食材等会自动推荐对应任务。

## 2. 女仆工作区
- 像 Create 强力胶一样，框选多个长方体叠加出工作区。
- 工作区内工作台、熔炉、切石机等功能方块默认可直接使用。
- 未绑定隙间的纯存储容器（箱子、木桶、精妙存储、保险库等）默认可公用；绑定了标签隙间的容器只供对应标签任务使用，大箱子两半一起隔离。
- 熔炉、漏斗、搅拌盆、打包机等机器不会被当成公用箱。
- 卸货优先堆到已有同类物品的箱子；带标签取货不会碰公用仓。
- 单站最多 16 个盒子、总并集 ≤ 65,536 格、距休息站 ≤ 64 格；跨维度施工同样连接老家工作区。

## 3. 高频即时杂活
- **功能方块**：工作台手搓、智能烧炼（按物品自动选炉子）、批量切石、自动酿造、砂轮祛魔、铁砧修装、堆肥桶产骨粉。
- **基地杂活**：区域插火把、清扫掉落物、旧仓库搬家、一键开荒耕地播种；可选联动「手摇曲柄」重启泵组。

## 4. 缺料自动合成（策略可切换）
- 可选 `关闭 / 工厂优先 / 手搓优先`。
- **工厂优先**：接入 Create 6.0 物流网络，自动向动力合成器/工厂仪表下单；也规划多方块机器标记（输入口 + 输出口 + 配方）。
- **手搓优先**：女仆走到附近工作台，按原版配方合成，支持 1~2 层递归（如原木 → 木板 → 木棍/火把）。
- 可为能工智人提供「休息站缺料」相关积木，便于自行编排。

## 5. 区块螺旋自主挖矿
- 框选任意地块自动映射到区块，最多 2×2 区块，逐块串行施工。
- 沿区块边界内缩 1 格螺旋下行，保留可通行的真实矿道；每 8~10 格顺手插火把。
- 发现矿脉时掘进 1×2 支道并触发 3D 连锁采矿；普通矿与深板岩矿视为同种矿，支持标签扩展模组矿物。
- 挖矿享受时运、精准采集、效率与自动熔炼。
- **安全机制**：遇水/岩浆用圆石封堵，遇悬崖/溶洞用 1×1 方块垫脚搭桥，头顶沙砾提前清理，抵达基岩层完工返航。
- **遇怪**：默认火把防刷 + 受击/残血紧急撤退并告警；可选健康时切武器反击。

## 6. 《女仆餐厅》联动
- 接入《女仆餐厅》（可选《下单了》），补齐森罗厨房厨师/侍者任务与点餐经营循环。
- 复用现有任务注册与软联动方式，不装也不影响本体。

## 7. 隙间跃迁升级与女仆支援
- 休息站新增升级槽，插入「隙间跃迁升级」后解锁跨维度/远距离传送施工；同维度 80 格内仍步行出勤。
- 跨维后仍可访问老家休息站的工作区与隙间仓；老家区块未加载时短暂加载完成接单/返航。
- 解锁「女仆支援」开关：从军械库隙间自动配装并空降到玩家身边助战，撤回时自动归还装备；可设人数、战斗模式与装备预设，残血自动撤退。

## 8. AI 愿望助手
- 客户端本地配置 OpenAI 兼容接口（DeepSeek / OpenAI / Ollama 等），Key 仅存本地，不上传服务器、不写日志。
- 输入框新增 AI 模式：自然语言生成能工智人积木，自动校验并纠错，确认后写入；写入前自动备份，可一键回滚。
- 对休息站直连则用 Function Calling 直接派发即时任务。

## 实施顺序
1. **底座**：直连休息站 + 新界面 + 女仆工作区
2. **厨房与跨维**：女仆餐厅 + 隙间跃迁 + 女仆支援
3. **工坊与合成**：缺料自动合成 + 各类功能方块/杂活
4. **终极内容**：螺旋挖矿 + AI 愿望助手

---

<a id="english"></a>
## English

For Minecraft 1.21.1 · NeoForge 21.1+
Zero Mixin; all optional add-ons are soft dependencies and are skipped automatically when absent.

## 1. Direct Wish Terminal Connection to Maid Rest Stations
- Sneak-right-click a Maid Rest Station to add it as a contact. Click once to dispatch instant jobs without going through the Biocomputer.
- Two contact types:
  - **Rest Station Direct**: instant jobs such as building, tree chopping, terraforming, mining, and deliveries.
  - **Biocomputer**: scheduled, conditional, and multi-step automation programs.
- The UI is reorganized into four drawers — Engineering / Manufacturing / Logistics / Tactics — plus 3–4 pinned shortcuts. Dragging in blueprints, ores, ingredients, etc. automatically recommends relevant jobs.

## 2. Maid Workspace
- Select multiple stacked cuboids, similar to Create's Super Glue, to define a workspace.
- Functional blocks inside the workspace (crafting tables, furnaces, stonecutters, etc.) can be used directly by default.
- Pure storage containers not bound to any rift (chests, barrels, Sophisticated Storage containers, vaults, etc.) are shared by default; containers bound to a tagged rift are reserved for tasks using that tag, and both halves of a double chest are isolated together.
- Machines such as furnaces, hoppers, basins, and packagers are never treated as shared storage.
- Unloading prefers chests that already contain matching items; tagged withdrawals never touch shared storage.
- Limits per station: up to 16 boxes, total union ≤ 65,536 blocks, and each box within 64 blocks of the station. Cross-dimension construction still connects to the workspace at home.

## 3. High-Frequency Instant Chores
- **Functional blocks**: crafting table hand-crafting, smart smelting (auto-selects the fastest furnace), batch stonecutting, auto brewing, grindstone disenchanting, anvil repair, and composter bone meal.
- **Base chores**: area torch placement, item sweep, old-chest relocation, and one-click farmland tilling + sowing. Optional integration with Hand Crank to restart pump systems.

## 4. Auto-Crafting on Missing Materials (Switchable Policy)
- Options: `Off / Factory First / Handcraft First`.
- **Factory First**: connects to the Create 6.0 logistics network and submits orders to Mechanical Crafters / Factory Panels; multi-block machine marking (input + output + recipe) is also planned.
- **Handcraft First**: the maid walks to a nearby crafting table and crafts using vanilla recipes, with 1–2 levels of recursion (e.g. logs → planks → sticks/torches).
- Exposes "rest station out of materials" blocks to the Biocomputer for custom automation.

## 5. Chunk Spiral Autonomous Mining
- Select any area to map it to chunks; up to 2×2 chunks, processed one chunk at a time.
- Spirals downward one block inside the chunk border, keeping real walkable tunnels; places torches every 8–10 blocks along the way.
- When ore veins are detected, digs a 1×2 branch tunnel and triggers 3D vein mining; stone and deepslate variants count as the same ore, with tag support for modded ores.
- Mining benefits from Fortune, Silk Touch, Efficiency, and auto-smelting.
- **Safety**: seals water/lava with cobblestone, bridges gaps and caves with 1×1 blocks, clears sand/gravel overhead in advance, and returns home upon reaching bedrock.
- **Hostiles**: default torch lighting + emergency retreat and alert when hurt or low on health; optional weapon counterattack while healthy.

## 6. Maid Restaurant Integration
- Adds Maid Restaurant (optionally Order to Cook) to provide Kaleidoscope Cookery chef/waiter tasks and the order-management loop.
- Reuses the existing task registration and soft-integration approach; the base mod works fine without it.

## 7. Rift Warp Upgrade & Maid Support
- The rest station gains an upgrade slot. Installing the Rift Warp Upgrade unlocks cross-dimension / long-distance teleport deployment; within 80 blocks in the same dimension, maids still walk to work.
- After crossing dimensions, maids can still access the home station's workspace and rift storage; unloaded home chunks are briefly loaded to finish accepting orders or returning.
- Unlocks the "Maid Support" toggle: maids auto-equip from the Armory rift and drop in beside the player to fight, returning borrowed gear when withdrawn. Count, combat mode, and gear presets are configurable; low-health maids auto-retreat.

## 8. AI Wish Assistant
- Configure an OpenAI-compatible endpoint locally on the client (DeepSeek / OpenAI / Ollama, etc.). The API key stays local and is never sent to the server or written to logs.
- A new AI mode in the input box: natural language generates Biocomputer programs, validates and auto-corrects them, and writes them after confirmation. Automatic backup before writing allows one-click rollback.
- For Rest Station Direct contacts, Function Calling dispatches instant tasks directly.

## Implementation Order
1. **Foundation**: direct rest station connection + new UI + Maid Workspace
2. **Kitchen & Cross-Dimension**: Maid Restaurant + Rift Warp + Maid Support
3. **Workshop & Crafting**: auto-crafting on missing materials + functional blocks/chores
4. **Endgame**: spiral mining + AI Wish Assistant
