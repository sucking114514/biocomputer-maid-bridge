package com.lingsan1225.maiddispatch.maid;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.block.CreativeWorkboxBlockEntity;
import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.data.MaidTerminalData;
import com.lingsan1225.maiddispatch.data.StationTaskOrder;
import com.github.tartaricacid.touhoulittlemaid.compat.gun.common.GunCommonUtil;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.Containers;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.ArrowItem;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.BowItem;
import net.minecraft.world.item.CrossbowItem;
import net.minecraft.world.item.Equipable;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.ShieldItem;
import net.minecraft.world.item.SwordItem;
import net.minecraft.world.item.TridentItem;
import net.minecraft.world.item.component.ItemAttributeModifiers;
import net.minecraft.world.phys.AABB;
import net.neoforged.neoforge.common.Tags;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemHandlerHelper;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * 「女仆支援（武装空降）」军械库借还引擎（分攻击模式独立配装 + 严格 Tag 槽位校验 + 弹药均分）：
 * - 7 格装备位：0=头盔, 1=胸甲, 2=护腿, 3=靴子, 4=主手, 5=副手, 6=弹药；
 * - 每种战斗模式（attack / ranged_attack / crossbow_attack / danmaku_attack / gun_attack）独立维护一套配装方案与弹药携带数；
 * - 方案 2 优先：幽灵模板槽非空时，从军械库隙间按模板精准取货；
 * - 方案 1 兜底：幽灵模板槽留空时，按当前战斗模式与通用物品标签（ItemTags / Tags.Items）自动挑最优装备；
 * - 暂存原有工程工具与装备：撤回或残血回站时先归还军械库装备并还原原工具，再由调用方自动卸货清理战利品。
 */
public final class CombatSupportService {
    public static final int SLOT_HEAD = 0;
    public static final int SLOT_CHEST = 1;
    public static final int SLOT_LEGS = 2;
    public static final int SLOT_FEET = 3;
    public static final int SLOT_MAINHAND = 4;
    public static final int SLOT_OFFHAND = 5;
    public static final int SLOT_AMMO = 6;
    public static final int TEMPLATE_SLOT_COUNT = 7;

    public static final int MIN_AMMO_COUNT = 16;
    public static final int MAX_AMMO_COUNT = 512;
    public static final double DROP_RECOVER_RADIUS = 6.0;
    public static final String LOSS_REASON_MISSING_ON_MAID = "missing_on_maid";
    public static final String LOSS_REASON_UNBIND = "missing_on_unbind";
    public static final String LOSS_REASON_MAID_DEATH = "missing_on_death";

    private static final Map<UUID, Long> LAST_RETURN_ATTEMPT_TICK = new ConcurrentHashMap<>();

    public record LostGearReleaseResult(
        int releasedCount,
        List<String> lostDetails,
        List<Component> lostDetailComponents
    ) {
        public static final LostGearReleaseResult EMPTY = new LostGearReleaseResult(0, List.of(), List.of());
    }

    public record ReturnGearResult(
        int returnedItems,
        int missingCount,
        int keptOnMaidCount,
        boolean armoryUnavailable,
        List<String> missingDetails
    ) {
        public static final ReturnGearResult EMPTY = new ReturnGearResult(0, 0, 0, false, List.of());
    }

    public record SelfHealResult(
        int reconciledCount,
        int returnedItems,
        int lostReleasedCount,
        int remainingOnMaidCount,
        boolean armoryUnavailable,
        List<String> lostDetails,
        List<String> remainingOnMaidDetails,
        List<Component> lostDetailComponents,
        List<Component> remainingOnMaidDetailComponents
    ) {
        public static final SelfHealResult EMPTY = new SelfHealResult(
            0, 0, 0, 0, false, List.of(), List.of(), List.of(), List.of()
        );
    }

    public record EquipArmoryResult(
        int equippedParts,
        int recoveredCount,
        int lostReleasedCount,
        int remainingUnreturnedCount,
        String blockReason,
        List<String> lostDetails,
        List<String> unreturnedDetails,
        List<Component> lostDetailComponents,
        List<Component> unreturnedDetailComponents
    ) {
        public EquipArmoryResult(int equippedParts, int recoveredCount, int lostReleasedCount, String blockReason) {
            this(equippedParts, recoveredCount, lostReleasedCount, 0, blockReason, List.of(), List.of(), List.of(), List.of());
        }
    }

    public static final List<String> ALL_COMBAT_MODES = List.of(
        "attack", "ranged_attack", "crossbow_attack", "danmaku_attack", "gun_attack"
    );

    private static final TagKey<Item> TAG_COMMON_AMMO = TagKey.create(
        Registries.ITEM, ResourceLocation.fromNamespaceAndPath("c", "ammo")
    );
    private static final TagKey<Item> TAG_COMMON_BULLETS = TagKey.create(
        Registries.ITEM, ResourceLocation.fromNamespaceAndPath("c", "bullets")
    );
    private static final TagKey<Item> TAG_COMMON_GUNS = TagKey.create(
        Registries.ITEM, ResourceLocation.fromNamespaceAndPath("c", "guns")
    );

    private static final EquipmentSlot[] EQUIP_SLOTS = {
        EquipmentSlot.HEAD,
        EquipmentSlot.CHEST,
        EquipmentSlot.LEGS,
        EquipmentSlot.FEET,
        EquipmentSlot.MAINHAND,
        EquipmentSlot.OFFHAND
    };

    private static final String[] SLOT_KEYS = {
        "head", "chest", "legs", "feet", "mainhand", "offhand", "ammo"
    };

    public record SlotValidationResult(boolean valid, String rejectReason, Component rejectComponent) {
        public static final SlotValidationResult OK = new SlotValidationResult(true, "", Component.empty());

        public static SlotValidationResult fail(Component reason) {
            Component safe = reason == null ? Component.empty() : reason;
            return new SlotValidationResult(false, safe.getString(), safe);
        }

        public static SlotValidationResult fail(String reason) {
            String safe = reason == null ? "" : reason;
            return new SlotValidationResult(false, safe, Component.literal(safe));
        }
    }

    private CombatSupportService() {}

    public static boolean modeNeedsAmmo(@Nullable String combatMode) {
        return "ranged_attack".equals(combatMode)
            || "crossbow_attack".equals(combatMode)
            || "gun_attack".equals(combatMode);
    }

    public static int defaultAmmoCountForMode(@Nullable String combatMode) {
        if ("gun_attack".equals(combatMode)) return 180;
        if ("ranged_attack".equals(combatMode) || "crossbow_attack".equals(combatMode)) return 64;
        return 0;
    }

    public static int clampAmmoCount(@Nullable String combatMode, int raw) {
        if (!modeNeedsAmmo(combatMode)) return 0;
        return Math.max(MIN_AMMO_COUNT, Math.min(MAX_AMMO_COUNT, raw));
    }

    public static int clampOrDefaultAmmoCount(@Nullable String combatMode, int raw) {
        if (!modeNeedsAmmo(combatMode)) return 0;
        if (raw <= 0) return defaultAmmoCountForMode(combatMode);
        return Math.max(MIN_AMMO_COUNT, Math.min(MAX_AMMO_COUNT, raw));
    }

    /**
     * 检测车万女仆是否已启用枪械兼容（如 TaCZ、Superb Warfare 等）。
     */
    public static boolean isGunModeAvailable() {
        try {
            return GunCommonUtil.isInstalled();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isGunItem(ItemStack st) {
        if (st == null || st.isEmpty()) return false;
        if (st.is(TAG_COMMON_GUNS)) return true;
        if (isGunModeAvailable()) {
            try {
                if (GunCommonUtil.isGun(st)) return true;
            } catch (Throwable ignored) {}
        }
        return false;
    }

    /**
     * 严格校验某物品是否允许放入指定攻击模式的对应配装幽灵槽（优先依据原版/NeoForge 标准标签，兼容第三方模组武器装备）。
     */
    public static SlotValidationResult validateTemplateSlot(int slotIdx, @Nullable String combatMode, @Nullable ItemStack stack) {
        if (stack == null || stack.isEmpty()) return SlotValidationResult.OK;
        String mode = (combatMode == null || combatMode.isBlank()) ? "attack" : combatMode;

        return switch (slotIdx) {
            case SLOT_HEAD, SLOT_CHEST, SLOT_LEGS, SLOT_FEET -> {
                EquipmentSlot want = EQUIP_SLOTS[slotIdx];
                Equipable eq = Equipable.get(stack);
                if (eq != null && eq.getEquipmentSlot() == want) {
                    yield SlotValidationResult.OK;
                }
                yield SlotValidationResult.fail(Component.translatable(
                    "message.biocomputer_maid_bridge.armory.reject.armor_slot_mismatch",
                    slotDisplayComponent(slotIdx)
                ));
            }
            case SLOT_MAINHAND -> validateMainHandForMode(mode, stack);
            case SLOT_OFFHAND -> {
                if (isArmorPiece(stack)) {
                    yield SlotValidationResult.fail(Component.translatable(
                        "message.biocomputer_maid_bridge.armory.reject.offhand_no_armor"
                    ));
                }
                yield SlotValidationResult.OK;
            }
            case SLOT_AMMO -> validateAmmoForMode(mode, stack);
            default -> SlotValidationResult.fail(Component.translatable(
                "message.biocomputer_maid_bridge.armory.reject.invalid_slot"
            ));
        };
    }

    private static SlotValidationResult validateMainHandForMode(String mode, ItemStack st) {
        if (isArmorPiece(st)) {
            return SlotValidationResult.fail(Component.translatable(
                "message.biocomputer_maid_bridge.armory.reject.mainhand_no_armor"
            ));
        }
        return switch (mode) {
            case "ranged_attack" -> isBowWeapon(st)
                ? SlotValidationResult.OK
                : SlotValidationResult.fail(Component.translatable("message.biocomputer_maid_bridge.armory.reject.mainhand_bow"));
            case "crossbow_attack" -> isCrossbowWeapon(st)
                ? SlotValidationResult.OK
                : SlotValidationResult.fail(Component.translatable("message.biocomputer_maid_bridge.armory.reject.mainhand_crossbow"));
            case "gun_attack" -> isGunItem(st)
                ? SlotValidationResult.OK
                : SlotValidationResult.fail(Component.translatable("message.biocomputer_maid_bridge.armory.reject.mainhand_gun"));
            case "danmaku_attack" -> isDanmakuWeapon(st)
                ? SlotValidationResult.OK
                : SlotValidationResult.fail(Component.translatable("message.biocomputer_maid_bridge.armory.reject.mainhand_danmaku"));
            default -> isMeleeWeapon(st)
                ? SlotValidationResult.OK
                : SlotValidationResult.fail(Component.translatable("message.biocomputer_maid_bridge.armory.reject.mainhand_melee"));
        };
    }

    private static SlotValidationResult validateAmmoForMode(String mode, ItemStack st) {
        return switch (mode) {
            case "ranged_attack" -> isArrowAmmo(st)
                ? SlotValidationResult.OK
                : SlotValidationResult.fail(Component.translatable("message.biocomputer_maid_bridge.armory.reject.ammo_bow"));
            case "crossbow_attack" -> (isArrowAmmo(st) || st.is(Items.FIREWORK_ROCKET))
                ? SlotValidationResult.OK
                : SlotValidationResult.fail(Component.translatable("message.biocomputer_maid_bridge.armory.reject.ammo_crossbow"));
            case "gun_attack" -> isGenericGunAmmo(st)
                ? SlotValidationResult.OK
                : SlotValidationResult.fail(Component.translatable("message.biocomputer_maid_bridge.armory.reject.ammo_gun"));
            default -> SlotValidationResult.fail(Component.translatable("message.biocomputer_maid_bridge.armory.reject.ammo_unused"));
        };
    }

    public static boolean isArmorPiece(ItemStack st) {
        Equipable eq = Equipable.get(st);
        if (eq == null) return false;
        EquipmentSlot s = eq.getEquipmentSlot();
        return s == EquipmentSlot.HEAD || s == EquipmentSlot.CHEST || s == EquipmentSlot.LEGS || s == EquipmentSlot.FEET;
    }

    public static boolean isBowWeapon(ItemStack st) {
        return st.is(Tags.Items.TOOLS_BOW)
            || st.is(ItemTags.BOW_ENCHANTABLE)
            || st.getItem() instanceof BowItem;
    }

    public static boolean isCrossbowWeapon(ItemStack st) {
        return st.is(Tags.Items.TOOLS_CROSSBOW)
            || st.is(ItemTags.CROSSBOW_ENCHANTABLE)
            || st.getItem() instanceof CrossbowItem;
    }

    public static boolean isArrowAmmo(ItemStack st) {
        return st.is(ItemTags.ARROWS) || st.getItem() instanceof ArrowItem;
    }

    public static boolean isDanmakuWeapon(ItemStack st) {
        if (isGohei(st)) return true;
        ResourceLocation id = BuiltInRegistries.ITEM.getKey(st.getItem());
        if (id == null) return false;
        String path = id.getPath().toLowerCase(Locale.ROOT);
        return path.contains("gohei") || path.contains("danmaku") || path.contains("hakurei");
    }

    private static boolean matchesEquipTemplate(ItemStack candidate, ItemStack template) {
        if (isGunItem(template)) {
            if (!isGunItem(candidate)) return false;
            try {
                ResourceLocation tid = GunCommonUtil.getGunId(template);
                ResourceLocation cid = GunCommonUtil.getGunId(candidate);
                return tid != null ? Objects.equals(tid, cid) : ItemStack.isSameItem(candidate, template);
            } catch (Throwable ignored) {
                return ItemStack.isSameItem(candidate, template);
            }
        }
        return ItemStack.isSameItem(candidate, template);
    }

    /**
     * 精确匹配从军械库借出的装备（防止用白板同物品替换附魔/命名借装洗装）：
     * - 校验同物品及全部数据组件（含附魔、自定义名、枪械型号等），仅放宽实战产生的耐久损耗（DataComponents.DAMAGE）。
     */
    private static boolean matchesLoanedGear(ItemStack candidate, ItemStack loanedRef) {
        if (candidate.isEmpty() || loanedRef.isEmpty()) return false;
        if (!ItemStack.isSameItem(candidate, loanedRef)) return false;
        if (ItemStack.isSameItemSameComponents(candidate, loanedRef)) return true;
        ItemStack candNorm = candidate.copyWithCount(1);
        ItemStack refNorm = loanedRef.copyWithCount(1);
        candNorm.remove(net.minecraft.core.component.DataComponents.DAMAGE);
        refNorm.remove(net.minecraft.core.component.DataComponents.DAMAGE);
        candNorm.remove(net.minecraft.core.component.DataComponents.CHARGED_PROJECTILES);
        refNorm.remove(net.minecraft.core.component.DataComponents.CHARGED_PROJECTILES);
        candNorm.remove(net.minecraft.core.component.DataComponents.INTANGIBLE_PROJECTILE);
        refNorm.remove(net.minecraft.core.component.DataComponents.INTANGIBLE_PROJECTILE);
        if (ItemStack.isSameItemSameComponents(candNorm, refNorm)) return true;
        // 兼容部分枪械模组射击时修改弹匣余量组件：枪械额外校验 GunId + 附魔完全一致
        if (isGunItem(loanedRef) && isGunItem(candidate)) {
            if (!matchesEquipTemplate(candidate, loanedRef)) return false;
            return Objects.equals(candidate.getTagEnchantments(), loanedRef.getTagEnchantments());
        }
        return false;
    }

    public static boolean isGenericGunAmmo(ItemStack st) {
        if (st == null || st.isEmpty()) return false;
        if (st.is(TAG_COMMON_AMMO) || st.is(TAG_COMMON_BULLETS)) return true;
        ResourceLocation id = BuiltInRegistries.ITEM.getKey(st.getItem());
        if (id == null) return false;
        String path = id.getPath().toLowerCase(Locale.ROOT);
        return path.contains("ammo") || path.contains("bullet") || path.contains("magazine")
            || path.contains("shell") || path.contains("cartridge") || path.contains("rocket");
    }

    public static Component slotDisplayComponent(int idx) {
        return switch (idx) {
            case SLOT_HEAD -> Component.translatable("gui.biocomputer_maid_bridge.armory_slot.head");
            case SLOT_CHEST -> Component.translatable("gui.biocomputer_maid_bridge.armory_slot.chest");
            case SLOT_LEGS -> Component.translatable("gui.biocomputer_maid_bridge.armory_slot.legs");
            case SLOT_FEET -> Component.translatable("gui.biocomputer_maid_bridge.armory_slot.feet");
            case SLOT_MAINHAND -> Component.translatable("message.biocomputer_maid_bridge.armory.slot.mainhand");
            case SLOT_OFFHAND -> Component.translatable("message.biocomputer_maid_bridge.armory.slot.offhand");
            case SLOT_AMMO -> Component.translatable("gui.biocomputer_maid_bridge.armory_slot.ammo");
            default -> Component.translatable("gui.biocomputer_maid_bridge.armory_slot.fallback");
        };
    }

    public static Component slotKeyDisplayComponent(@Nullable String slotKey) {
        if (slotKey == null || slotKey.isBlank()) {
            return Component.translatable("gui.biocomputer_maid_bridge.armory_slot.fallback");
        }
        return switch (slotKey) {
            case "head" -> Component.translatable("gui.biocomputer_maid_bridge.armory_slot.head");
            case "chest" -> Component.translatable("gui.biocomputer_maid_bridge.armory_slot.chest");
            case "legs" -> Component.translatable("gui.biocomputer_maid_bridge.armory_slot.legs");
            case "feet" -> Component.translatable("gui.biocomputer_maid_bridge.armory_slot.feet");
            case "mainhand" -> Component.translatable("message.biocomputer_maid_bridge.armory.slot.mainhand");
            case "offhand" -> Component.translatable("message.biocomputer_maid_bridge.armory.slot.offhand");
            case "ammo" -> Component.translatable("gui.biocomputer_maid_bridge.armory_slot.ammo");
            default -> Component.literal(slotKey);
        };
    }

    public static Component combatModeDisplayComponent(@Nullable String combatMode) {
        if (combatMode == null || combatMode.isBlank()) {
            return Component.translatable("message.biocomputer_maid_bridge.support.mode_name.attack");
        }
        return switch (combatMode) {
            case "ranged_attack" -> Component.translatable("message.biocomputer_maid_bridge.support.mode_name.ranged_attack");
            case "crossbow_attack" -> Component.translatable("message.biocomputer_maid_bridge.support.mode_name.crossbow_attack");
            case "danmaku_attack" -> Component.translatable("message.biocomputer_maid_bridge.support.mode_name.danmaku_attack");
            case "gun_attack" -> Component.translatable("message.biocomputer_maid_bridge.support.mode_name.gun_attack");
            default -> Component.translatable("message.biocomputer_maid_bridge.support.mode_name.attack");
        };
    }

    public static Component describeLedgerEntryComponent(HolderLookup.Provider reg, CompoundTag entry) {
        if (entry == null || entry.isEmpty()) {
            return Component.translatable("message.biocomputer_maid_bridge.armory.ledger_unknown_gear");
        }
        Component slotDisplay = slotKeyDisplayComponent(entry.getString("Slot"));
        ItemStack refItem = ItemStack.parseOptional(reg, entry.getCompound("Item"));
        if (refItem.isEmpty()) {
            return Component.translatable("message.biocomputer_maid_bridge.armory.ledger_entry_unknown", slotDisplay);
        }
        Component name = refItem.getHoverName();
        int count = entry.contains("Count") ? entry.getInt("Count") : refItem.getCount();
        return count > 1
            ? Component.translatable("message.biocomputer_maid_bridge.armory.ledger_entry_count", slotDisplay, name, count)
            : Component.translatable("message.biocomputer_maid_bridge.armory.ledger_entry", slotDisplay, name);
    }

    public static String slotDisplayName(int idx) {
        return slotDisplayComponent(idx).getString();
    }

    public static String slotKeyDisplayName(@Nullable String slotKey) {
        return slotKeyDisplayComponent(slotKey).getString();
    }

    public static String combatModeDisplayName(@Nullable String combatMode) {
        return combatModeDisplayComponent(combatMode).getString();
    }

    public static String describeLedgerEntry(HolderLookup.Provider reg, CompoundTag entry) {
        return describeLedgerEntryComponent(reg, entry).getString();
    }

    private static boolean hasCreativeWorkbox(List<IItemHandler> handlers) {
        if (handlers == null || handlers.isEmpty()) return false;
        for (IItemHandler h : handlers) {
            if (CreativeWorkboxBlockEntity.isCreativeHandler(h)) {
                return true;
            }
        }
        return false;
    }

    private static ItemStack createCreativeDefaultForSlot(int slotIdx, String combatMode) {
        return switch (slotIdx) {
            case SLOT_HEAD -> new ItemStack(Items.NETHERITE_HELMET);
            case SLOT_CHEST -> new ItemStack(Items.NETHERITE_CHESTPLATE);
            case SLOT_LEGS -> new ItemStack(Items.NETHERITE_LEGGINGS);
            case SLOT_FEET -> new ItemStack(Items.NETHERITE_BOOTS);
            case SLOT_MAINHAND -> switch (combatMode) {
                case "ranged_attack" -> new ItemStack(Items.BOW);
                case "crossbow_attack" -> new ItemStack(Items.CROSSBOW);
                case "danmaku_attack" -> {
                    Item gohei = BuiltInRegistries.ITEM.getOptional(
                        ResourceLocation.fromNamespaceAndPath("touhou_little_maid", "hakurei_gohei")
                    ).orElse(Items.NETHERITE_SWORD);
                    yield new ItemStack(gohei);
                }
                case "gun_attack" -> ItemStack.EMPTY; // 枪械依赖模组配置具体型号，留空由模板或真实军械箱指定
                default -> new ItemStack(Items.NETHERITE_SWORD);
            };
            case SLOT_OFFHAND -> new ItemStack(Items.SHIELD);
            default -> ItemStack.EMPTY;
        };
    }

    /**
     * 统计军械库中满足当前模式弹药模板（或自动匹配）的总弹药数量，用于多名支援女仆召唤前的均分核算。
     * 注意：未指定模板时，与实际抽取保持完全同口径——按单一同组件弹药种类汇总，取库存最充足的那一种，避免混口径高估。
     */
    public static int countAvailableAmmoForMode(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        String combatMode
    ) {
        if (!modeNeedsAmmo(combatMode)) return 0;
        List<IItemHandler> armoryHandlers = WirelessIORouter.resolveArmoryHandlers(stationLevel, station, station.getArmoryIoTag());
        if (armoryHandlers.isEmpty()) return 0;
        boolean creativeAvailable = hasCreativeWorkbox(armoryHandlers);

        ItemStack ammoTemplate = station.getArmoryTemplate(combatMode, SLOT_AMMO);
        if (!ammoTemplate.isEmpty()) {
            int exact = countMatchingInHandlers(armoryHandlers, st -> ItemStack.isSameItemSameComponents(st, ammoTemplate));
            int realCount = exact > 0 ? exact : countMatchingInHandlers(armoryHandlers, st -> ItemStack.isSameItem(st, ammoTemplate));
            return creativeAvailable ? Math.max(realCount, WirelessIORouter.CREATIVE_VIRTUAL_STOCK) : realCount;
        }
        ItemStack bestKind = pickMostAbundantAmmoKind(armoryHandlers, combatMode, ItemStack.EMPTY);
        if (!bestKind.isEmpty()) {
            int realCount = countMatchingInHandlers(armoryHandlers, st -> ItemStack.isSameItemSameComponents(st, bestKind));
            return creativeAvailable ? Math.max(realCount, WirelessIORouter.CREATIVE_VIRTUAL_STOCK) : realCount;
        }
        if (creativeAvailable && ("ranged_attack".equals(combatMode) || "crossbow_attack".equals(combatMode))) {
            return WirelessIORouter.CREATIVE_VIRTUAL_STOCK;
        }
        return 0;
    }

    /**
     * 在未指定弹药模板时，从军械库中挑出符合当前模式且总库存最多的单一弹药种类（同物品同组件），
     * 确保盘点均分口径与实际抽取锁定种类 100% 一致。
     */
    private static ItemStack pickMostAbundantAmmoKind(
        List<IItemHandler> handlers,
        String combatMode,
        ItemStack mainHand
    ) {
        Predicate<ItemStack> pred;
        if ("gun_attack".equals(combatMode) || isGunItem(mainHand)) {
            pred = CombatSupportService::isGenericGunAmmo;
        } else if ("crossbow_attack".equals(combatMode) || isCrossbowWeapon(mainHand)) {
            boolean hasArrows = countMatchingInHandlers(handlers, CombatSupportService::isArrowAmmo) > 0;
            pred = hasArrows ? CombatSupportService::isArrowAmmo : (st -> st.is(Items.FIREWORK_ROCKET));
        } else {
            pred = CombatSupportService::isArrowAmmo;
        }

        List<ItemStack> uniqueKinds = new java.util.ArrayList<>();
        List<Integer> totals = new java.util.ArrayList<>();
        for (IItemHandler h : handlers) {
            for (int i = 0; i < h.getSlots(); i++) {
                ItemStack st = h.getStackInSlot(i);
                if (st.isEmpty() || !pred.test(st)) continue;
                int found = -1;
                for (int k = 0; k < uniqueKinds.size(); k++) {
                    if (ItemStack.isSameItemSameComponents(uniqueKinds.get(k), st)) {
                        found = k;
                        break;
                    }
                }
                if (found >= 0) {
                    totals.set(found, totals.get(found) + st.getCount());
                } else {
                    uniqueKinds.add(st.copyWithCount(1));
                    totals.add(st.getCount());
                }
            }
        }
        ItemStack best = ItemStack.EMPTY;
        int bestTotal = 0;
        for (int k = 0; k < uniqueKinds.size(); k++) {
            if (totals.get(k) > bestTotal) {
                bestTotal = totals.get(k);
                best = uniqueKinds.get(k);
            }
        }
        return best;
    }

    private static int countMatchingInHandlers(List<IItemHandler> handlers, Predicate<ItemStack> pred) {
        int total = 0;
        for (IItemHandler h : handlers) {
            for (int i = 0; i < h.getSlots(); i++) {
                ItemStack st = h.getStackInSlot(i);
                if (!st.isEmpty() && pred.test(st)) {
                    total += st.getCount();
                }
            }
        }
        return total;
    }

    public static int equipFromArmory(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        MaidTerminalData data
    ) {
        String mode = station.getSupportCombatMode();
        return equipFromArmory(stationLevel, station, maid, data, station.getSupportAmmoCount(mode));
    }

    /**
     * 为即将空降的支援女仆从休息站军械库穿戴装备，并记录借出清单与暂存原装备（保留旧 int 返回签名兼容既有调用点）。
     * @param ammoQuota 本名女仆可领取的弹药上限（支持由外部按总库存均分后传入，支持超过 64 发的多组抽取）
     * @return 成功从军械库借出的槽位件数（弹药按 1 项计）
     */
    public static int equipFromArmory(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        MaidTerminalData data,
        int ammoQuota
    ) {
        return equipFromArmoryDetailed(stationLevel, station, maid, data, ammoQuota).equippedParts();
    }

    /**
     * 武装支援借装完整入口（含旧账对账归还、确认遗失账本审计释放与详细结果回报）：
     * 1. 若女仆已有未结清借出装备或暂存原装备，先触发统一自愈（对账归位 → 归还军械库 → 确认遗失条目转入 {@code LostArmoryGear}）；
     * 2. 绝不清空 {@code StashedOriginalGear}，保障原工程工具始终安全还原；
     * 3. 若个别借出件因军械库已满仍留在女仆身上，保留其账本、将其重新穿回对应槽位并仅跳过该槽位重复借装，绝不阻塞其余槽位正常配装。
     */
    public static EquipArmoryResult equipFromArmoryDetailed(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        MaidTerminalData data,
        int ammoQuota
    ) {
        int recoveredCount = 0;
        int lostReleasedCount = 0;
        List<String> lostDetails = new ArrayList<>();
        List<String> unreturnedDetails = new ArrayList<>();
        List<Component> lostDetailComponents = new ArrayList<>();
        List<Component> unreturnedDetailComponents = new ArrayList<>();

        if (data.hasLoanedArmoryGear() || data.hasStashedOriginalGear()) {
            SelfHealResult heal = selfHealResidualArmoryLedger(
                stationLevel, station, maid, data, LOSS_REASON_MISSING_ON_MAID
            );
            recoveredCount += heal.returnedItems();
            lostReleasedCount += heal.lostReleasedCount();
            lostDetails.addAll(heal.lostDetails());
            unreturnedDetails.addAll(heal.remainingOnMaidDetails());
            lostDetailComponents.addAll(heal.lostDetailComponents());
            unreturnedDetailComponents.addAll(heal.remainingOnMaidDetailComponents());
        }

        List<IItemHandler> armoryHandlers = WirelessIORouter.resolveArmoryHandlers(stationLevel, station, station.getArmoryIoTag());
        if (armoryHandlers.isEmpty()) {
            return new EquipArmoryResult(
                0,
                recoveredCount,
                lostReleasedCount,
                unreturnedDetails.size(),
                "armory_unavailable",
                List.copyOf(lostDetails),
                List.copyOf(unreturnedDetails),
                List.copyOf(lostDetailComponents),
                List.copyOf(unreturnedDetailComponents)
            );
        }
        boolean creativeAvailable = hasCreativeWorkbox(armoryHandlers);

        HolderLookup.Provider reg = stationLevel.registryAccess();
        String combatMode = station.getSupportCombatMode();
        // 保留尚未结清但仍物理存在于女仆身上的借出记录及暂存原装备，绝不因新借装覆盖丢失
        ListTag loaned = data.getLoanedArmoryGear().copy();
        ListTag stashed = data.getStashedOriginalGear().copy();
        Set<String> alreadyLoanedSlots = new HashSet<>();
        for (int i = 0; i < loaned.size(); i++) {
            CompoundTag existingEntry = loaned.getCompound(i);
            String existingSlot = existingEntry.getString("Slot");
            if (!existingSlot.isBlank()) {
                alreadyLoanedSlots.add(existingSlot);
            }
        }
        if (!alreadyLoanedSlots.isEmpty()) {
            // 若旧借装因军械库已满被退回背包，立即将其穿回原装备槽，避免空降时盾牌/武器滞留背包
            reconcileLoanedGearOnMaid(stationLevel, station, maid, data, false);
        }
        int equippedParts = 0;

        // 0..5：护甲 4 格 + 主手 + 副手（按当前战斗模式独立配装模板）
        for (int i = 0; i < 6; i++) {
            if (alreadyLoanedSlots.contains(SLOT_KEYS[i])) continue;
            EquipmentSlot eqSlot = EQUIP_SLOTS[i];
            ItemStack template = station.getArmoryTemplate(combatMode, i);
            ItemStack borrowed = ItemStack.EMPTY;

            if (!template.isEmpty()) {
                // 方案 2：按幽灵槽模板精准取货（TaCZ 等枪械自动按 GunId 区分型号）
                borrowed = extractBestMatch(armoryHandlers, st -> matchesEquipTemplate(st, template), 1, CombatSupportService::scoreGeneric);
                if (borrowed.isEmpty() && creativeAvailable) {
                    borrowed = template.copyWithCount(1);
                }
            } else {
                // 方案 1：留空槽位自动智能挑选
                borrowed = extractAutoForSlot(armoryHandlers, i, combatMode);
                if (borrowed.isEmpty() && creativeAvailable) {
                    borrowed = createCreativeDefaultForSlot(i, combatMode);
                }
            }

            if (borrowed.isEmpty()) continue;

            // 暂存该槽位女仆原有的装备/工程工具
            ItemStack prev = maid.getItemBySlot(eqSlot);
            if (!prev.isEmpty()) {
                CompoundTag stashEntry = new CompoundTag();
                stashEntry.putString("Slot", SLOT_KEYS[i]);
                var savedPrev = prev.saveOptional(reg);
                if (savedPrev instanceof CompoundTag ct && !ct.isEmpty()) {
                    stashEntry.put("Item", ct);
                    stashed.add(stashEntry);
                }
            }

            maid.setItemSlot(eqSlot, borrowed.copy());

            CompoundTag loanEntry = new CompoundTag();
            loanEntry.putString("Slot", SLOT_KEYS[i]);
            var savedLoan = borrowed.saveOptional(reg);
            if (savedLoan instanceof CompoundTag ct && !ct.isEmpty()) {
                loanEntry.put("Item", ct);
                loaned.add(loanEntry);
            }
            equippedParts++;
        }

        // 6：弹药槽（支持多组领取直到满足 ammoQuota 或军械库耗尽；记录每组借出数量，撤回时完整归还剩余弹药）
        int wantAmmo = Math.max(0, ammoQuota);
        boolean shouldEquipAmmo = !alreadyLoanedSlots.contains(SLOT_KEYS[SLOT_AMMO])
            && wantAmmo > 0 && (modeNeedsAmmo(combatMode)
            || isGunItem(maid.getMainHandItem())
            || isBowWeapon(maid.getMainHandItem())
            || isCrossbowWeapon(maid.getMainHandItem()));

        if (shouldEquipAmmo) {
            ItemStack ammoTemplate = station.getArmoryTemplate(combatMode, SLOT_AMMO);
            Predicate<ItemStack> ammoMatcher = resolveAmmoMatcher(armoryHandlers, combatMode, maid.getMainHandItem(), ammoTemplate);
            int remainingNeed = wantAmmo;
            int totalTakenAmmo = 0;
            ItemStack sampleAmmo = ItemStack.EMPTY;

            while (remainingNeed > 0) {
                ItemStack pulled = extractBestMatch(armoryHandlers, ammoMatcher, Math.min(64, remainingNeed), ItemStack::getCount);
                if (pulled.isEmpty() && creativeAvailable) {
                    ItemStack creativeAmmoBase = !sampleAmmo.isEmpty()
                        ? sampleAmmo
                        : (!ammoTemplate.isEmpty()
                            ? ammoTemplate.copyWithCount(1)
                            : (("ranged_attack".equals(combatMode) || "crossbow_attack".equals(combatMode)
                                || isBowWeapon(maid.getMainHandItem()) || isCrossbowWeapon(maid.getMainHandItem()))
                                ? new ItemStack(Items.ARROW, 1)
                                : ItemStack.EMPTY));
                    if (!creativeAmmoBase.isEmpty()) {
                        int cap = Math.min(remainingNeed, Math.max(1, creativeAmmoBase.getMaxStackSize()));
                        pulled = creativeAmmoBase.copyWithCount(cap);
                    }
                }
                if (pulled.isEmpty()) break;

                // 第一组确定具体弹药种类，后续同批多组优先拿同款同组件弹药（防止混口径）
                if (sampleAmmo.isEmpty()) {
                    sampleAmmo = pulled.copyWithCount(1);
                    final ItemStack lockedSample = sampleAmmo;
                    ammoMatcher = st -> ItemStack.isSameItemSameComponents(st, lockedSample);
                }

                ItemStack leftover = WirelessIORouter.insertIntoMaidBackpackRespectingLocks(
                    maid.getAvailableBackpackInv(), pulled.copy(), null, station
                );
                int actualTaken = pulled.getCount() - leftover.getCount();
                if (!leftover.isEmpty()) {
                    putBackToHandlers(armoryHandlers, leftover);
                }
                if (actualTaken <= 0) break;
                totalTakenAmmo += actualTaken;
                remainingNeed -= actualTaken;
            }

            if (totalTakenAmmo > 0 && !sampleAmmo.isEmpty()) {
                CompoundTag loanEntry = new CompoundTag();
                loanEntry.putString("Slot", SLOT_KEYS[SLOT_AMMO]);
                loanEntry.putInt("Count", totalTakenAmmo);
                var savedLoan = sampleAmmo.saveOptional(reg);
                if (savedLoan instanceof CompoundTag ct && !ct.isEmpty()) {
                    loanEntry.put("Item", ct);
                    loaned.add(loanEntry);
                }
                equippedParts++;
            }
        }

        data.setLoanedArmoryGear(loaned);
        data.setStashedOriginalGear(stashed);
        maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);

        String blockReason = equippedParts > 0
            ? ""
            : (!alreadyLoanedSlots.isEmpty() ? "unreturned_loan_on_maid" : "armory_empty_or_no_match");
        return new EquipArmoryResult(
            equippedParts,
            recoveredCount,
            lostReleasedCount,
            unreturnedDetails.size(),
            blockReason,
            List.copyOf(lostDetails),
            List.copyOf(unreturnedDetails),
            List.copyOf(lostDetailComponents),
            List.copyOf(unreturnedDetailComponents)
        );
    }

    /**
     * 快速判定女仆当前是否存在借出军械库装备或暂存原装备（供卸货/缓存逻辑 O(1) 判定）。
     */
    public static boolean hasArmoryProtectedState(@Nullable EntityMaid maid) {
        if (maid == null || MaidBridgeExtension.TERMINAL_DATA_KEY == null) return false;
        MaidTerminalData data = maid.getData(MaidBridgeExtension.TERMINAL_DATA_KEY);
        return data != null && (data.hasLoanedArmoryGear() || data.hasStashedOriginalGear());
    }

    /**
     * 检查物品是否属于当前女仆的借出军械库装备（含借出弹药 refItem）或暂存原装备，使用组件精确匹配防误卸货。
     */
    public static boolean isArmoryProtectedStack(@Nullable EntityMaid maid, @Nullable ItemStack stack) {
        if (maid == null || stack == null || stack.isEmpty()) return false;
        if (MaidBridgeExtension.TERMINAL_DATA_KEY == null) return false;
        MaidTerminalData data = maid.getData(MaidBridgeExtension.TERMINAL_DATA_KEY);
        if (data == null || (!data.hasLoanedArmoryGear() && !data.hasStashedOriginalGear())) return false;

        HolderLookup.Provider reg = maid.level().registryAccess();
        ListTag loaned = data.getLoanedArmoryGear();
        for (int i = 0; i < loaned.size(); i++) {
            CompoundTag entry = loaned.getCompound(i);
            String slotKey = entry.getString("Slot");
            ItemStack refItem = ItemStack.parseOptional(reg, entry.getCompound("Item"));
            if (refItem.isEmpty()) continue;
            if (SLOT_KEYS[SLOT_AMMO].equals(slotKey)) {
                if (ItemStack.isSameItemSameComponents(stack, refItem)) {
                    return true;
                }
            } else if (matchesLoanedGear(stack, refItem)) {
                return true;
            }
        }
        ListTag stashed = data.getStashedOriginalGear();
        for (int i = 0; i < stashed.size(); i++) {
            CompoundTag entry = stashed.getCompound(i);
            ItemStack refItem = ItemStack.parseOptional(reg, entry.getCompound("Item"));
            if (!refItem.isEmpty() && matchesLoanedGear(stack, refItem)) {
                return true;
            }
        }
        return false;
    }

    public static boolean wasReturnAttemptedRecently(@Nullable UUID maidUuid, long nowGameTime, long windowTicks) {
        if (maidUuid == null) return false;
        Long prev = LAST_RETURN_ATTEMPT_TICK.get(maidUuid);
        if (prev == null) return false;
        long delta = nowGameTime - prev;
        return delta >= 0L && delta < windowTicks;
    }

    public static void clearReturnAttemptRecord(@Nullable UUID maidUuid) {
        if (maidUuid != null) {
            LAST_RETURN_ATTEMPT_TICK.remove(maidUuid);
        }
    }

    private static void recordReturnAttempt(EntityMaid maid) {
        long now = maid.level().getGameTime();
        if (LAST_RETURN_ATTEMPT_TICK.size() > 256) {
            LAST_RETURN_ATTEMPT_TICK.entrySet().removeIf(e -> Math.abs(now - e.getValue()) > 1200L);
        }
        LAST_RETURN_ATTEMPT_TICK.put(maid.getUUID(), now);
    }

    private static boolean isCombatSupportOrder(MaidTerminalData data) {
        StationTaskOrder ord = data.getActiveOrder();
        return ord != null && ord.kind() == StationTaskOrder.OrderKind.COMBAT_SUPPORT;
    }

    /**
     * 对账并恢复女仆身上错位的借出军械库装备（非弹药槽位）：
     * 依次扫描 {@code getHideInv()}、{@code getAvailableBackpackInv()}、主副手、{@code getMaidBauble()}、{@code getTaskInv()}，
     * 武装支援或归还场景下亦扫描女仆周围 6 格内匹配的 {@link ItemEntity}；找到后以无损/可回滚方式戴回原记录装备槽。
     *
     * @return 本次成功归位的装备件数
     */
    public static int reconcileLoanedGearOnMaid(
        @Nullable ServerLevel stationLevel,
        @Nullable MaidRestStationBlockEntity station,
        EntityMaid maid,
        MaidTerminalData data
    ) {
        return reconcileLoanedGearOnMaid(stationLevel, station, maid, data, false);
    }

    public static int reconcileLoanedGearOnMaid(
        @Nullable ServerLevel stationLevel,
        @Nullable MaidRestStationBlockEntity station,
        EntityMaid maid,
        MaidTerminalData data,
        boolean forReturn
    ) {
        if (maid == null || !maid.isAlive() || maid.level().isClientSide()) return 0;
        if (!data.hasLoanedArmoryGear()) return 0;

        HolderLookup.Provider reg = stationLevel != null ? stationLevel.registryAccess() : maid.level().registryAccess();
        ListTag loaned = data.getLoanedArmoryGear();
        EnumSet<EquipmentSlot> satisfiedLoanSlots = EnumSet.noneOf(EquipmentSlot.class);

        // 先标记所有已经稳妥穿戴在目标槽位上的借出装备，防止扫描另一只手时误拆其他已就位借装
        for (int i = 0; i < loaned.size(); i++) {
            CompoundTag entry = loaned.getCompound(i);
            String slotKey = entry.getString("Slot");
            if (SLOT_KEYS[SLOT_AMMO].equals(slotKey)) continue;
            EquipmentSlot eqSlot = parseEquipmentSlot(slotKey);
            if (eqSlot == null) continue;
            ItemStack refItem = ItemStack.parseOptional(reg, entry.getCompound("Item"));
            if (refItem.isEmpty()) continue;
            ItemStack worn = maid.getItemBySlot(eqSlot);
            if (!worn.isEmpty() && matchesLoanedGear(worn, refItem)) {
                satisfiedLoanSlots.add(eqSlot);
            }
        }

        boolean allowDropPickup = forReturn || data.isInCombatSupport() || isCombatSupportOrder(data);
        int reconciledCount = 0;

        for (int i = 0; i < loaned.size(); i++) {
            CompoundTag entry = loaned.getCompound(i);
            String slotKey = entry.getString("Slot");
            if (SLOT_KEYS[SLOT_AMMO].equals(slotKey)) continue;
            EquipmentSlot eqSlot = parseEquipmentSlot(slotKey);
            if (eqSlot == null || satisfiedLoanSlots.contains(eqSlot)) continue;
            ItemStack refItem = ItemStack.parseOptional(reg, entry.getCompound("Item"));
            if (refItem.isEmpty()) continue;

            // 日常巡检不打断正在进行的进食/举盾/拉弓动作；进食期间亦暂不写副手以避开 TLM completeUsingItem 回手竞争
            if (!forReturn && maid.isUsingItem()) {
                InteractionHand usedHand = maid.getUsedItemHand();
                if (eqSlot == EquipmentSlot.MAINHAND && usedHand == InteractionHand.MAIN_HAND) {
                    continue;
                }
                if (eqSlot == EquipmentSlot.OFFHAND
                    && (usedHand == InteractionHand.OFF_HAND || MaidRestStationBlockEntity.isEdibleFood(maid.getUseItem()))) {
                    continue;
                }
            }

            boolean restored = tryRecoverFromHandler(maid, station, eqSlot, slotKey, refItem, maid.getHideInv(), "hideInv")
                || tryRecoverFromHandler(maid, station, eqSlot, slotKey, refItem, maid.getAvailableBackpackInv(), "backpack")
                || tryRecoverFromOtherHand(maid, station, eqSlot, slotKey, refItem, satisfiedLoanSlots, forReturn)
                || tryRecoverFromHandler(maid, station, eqSlot, slotKey, refItem, maid.getMaidBauble(), "bauble")
                || tryRecoverFromHandler(maid, station, eqSlot, slotKey, refItem, maid.getTaskInv(), "taskInv")
                || (allowDropPickup && tryRecoverFromNearbyDrops(maid, station, eqSlot, slotKey, refItem));

            if (restored) {
                satisfiedLoanSlots.add(eqSlot);
                reconciledCount++;
            }
        }
        return reconciledCount;
    }

    /**
     * 统一释放女仆身上已确认彻底遗失的借出装备旧账（兼容 int 返回签名）。
     */
    public static int releaseUnrecoverableLoanLedger(
        @Nullable ServerLevel stationLevel,
        @Nullable MaidRestStationBlockEntity station,
        EntityMaid maid,
        MaidTerminalData data,
        @Nullable String reason
    ) {
        return releaseUnrecoverableLoanLedgerDetailed(stationLevel, station, maid, data, reason).releasedCount();
    }

    /**
     * 统一释放女仆身上已确认彻底遗失的借出装备旧账并返回中文明细列表：
     * - 仅当军械库可达（或休息站已不存在）且该件借出装备在女仆全部容器与周围 6 格掉落物中均找不到时，才移出 {@code LoanedArmoryGear} 并记入 {@code LostArmoryGear} 审计列表；
     * - 若装备仍物理留在女仆身上（例如军械库已满导致退回），绝不误判遗失；
     * - 绝不清空 {@code StashedOriginalGear}，保障暂存原工程工具始终安全保留待还原。
     */
    public static LostGearReleaseResult releaseUnrecoverableLoanLedgerDetailed(
        @Nullable ServerLevel stationLevel,
        @Nullable MaidRestStationBlockEntity station,
        EntityMaid maid,
        MaidTerminalData data,
        @Nullable String reason
    ) {
        if (maid == null || maid.level().isClientSide() || !data.hasLoanedArmoryGear()) {
            return LostGearReleaseResult.EMPTY;
        }

        // 休息站仍在但军械库暂不可用/未配置时，不把可能仍在身上的借装错判为遗失
        if (station != null && stationLevel != null) {
            List<IItemHandler> armoryHandlers = WirelessIORouter.resolveArmoryHandlers(stationLevel, station, station.getArmoryIoTag());
            if (armoryHandlers.isEmpty()) {
                return LostGearReleaseResult.EMPTY;
            }
        }

        // 释放前再做一次全容器与附近掉落物对账，尽量抢救可找回的装备
        reconcileLoanedGearOnMaid(stationLevel, station, maid, data, true);

        HolderLookup.Provider reg = stationLevel != null ? stationLevel.registryAccess() : maid.level().registryAccess();
        long nowTick = stationLevel != null ? stationLevel.getGameTime() : maid.level().getGameTime();
        String effectiveReason = (reason == null || reason.isBlank()) ? LOSS_REASON_MISSING_ON_MAID : reason;

        ListTag loaned = data.getLoanedArmoryGear();
        ListTag remainingLoans = new ListTag();
        List<String> logDetails = new ArrayList<>();
        List<String> displayDetails = new ArrayList<>();
        List<Component> displayDetailComponents = new ArrayList<>();
        int releasedCount = 0;

        for (int i = 0; i < loaned.size(); i++) {
            CompoundTag entry = loaned.getCompound(i);
            String slotKey = entry.getString("Slot");
            ItemStack refItem = ItemStack.parseOptional(reg, entry.getCompound("Item"));
            if (refItem.isEmpty()) {
                releasedCount++;
                logDetails.add(slotKey + "=<empty>");
                Component emptyComp = Component.translatable(
                    "message.biocomputer_maid_bridge.armory.ledger_entry_unknown",
                    slotKeyDisplayComponent(slotKey)
                );
                displayDetails.add(emptyComp.getString());
                displayDetailComponents.add(emptyComp);
                continue;
            }

            if (isLoanedEntryPresentOnMaidOrNearby(maid, slotKey, refItem, true)) {
                remainingLoans.add(entry.copy());
                continue;
            }

            CompoundTag lostEntry = new CompoundTag();
            lostEntry.putString("Slot", slotKey);
            lostEntry.put("Item", entry.getCompound("Item").copy());
            if (entry.contains("Count")) {
                lostEntry.putInt("Count", entry.getInt("Count"));
            }
            lostEntry.putString("Reason", effectiveReason);
            lostEntry.putLong("Tick", nowTick);
            data.appendLostArmoryGear(lostEntry);

            releasedCount++;
            logDetails.add(slotKey + "=" + refItem.getHoverName().getString());
            Component entryComp = describeLedgerEntryComponent(reg, entry);
            displayDetails.add(entryComp.getString());
            displayDetailComponents.add(entryComp);
        }

        if (releasedCount > 0) {
            data.setLoanedArmoryGear(remainingLoans);
            if (remainingLoans.isEmpty() && !isCombatSupportOrder(data)) {
                data.setInCombatSupport(false);
            }
            maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
            BiocomputerMaidBridge.LOGGER.warn(
                "[MaidDispatchHub] CombatSupport releaseUnrecoverableLoanLedger: moved {} missing loaned gear item(s) to LostArmoryGear on maid {} [{}] (reason={}).",
                releasedCount, maid.getDisplayName().getString(), String.join(", ", logDetails), effectiveReason
            );
        }
        return new LostGearReleaseResult(releasedCount, List.copyOf(displayDetails), List.copyOf(displayDetailComponents));
    }

    /**
     * 存量坏档 / 残留借还账本一站式首刻自愈入口：
     * 1. 先全容器与附近 6 格掉落物对账，尽量找回错位借出装备并归还军械库、完整还原暂存原装备；
     * 2. 若军械库可达且仍有装备在女仆全身与周围 6 格均已彻底缺失，当场一次性转入 {@code LostArmoryGear} 并清空阻塞借出账本，
     *    日志仅输出一条明确摘要，杜绝跨 tick 重复刷屏 {@code not found (kept in ledger)}；
     * 3. 若装备仍物理留在女仆身上（如军械库满）或军械库暂不可用，则安全保留账本与物品，绝不误判遗失。
     */
    public static SelfHealResult selfHealResidualArmoryLedger(
        @Nullable ServerLevel stationLevel,
        @Nullable MaidRestStationBlockEntity station,
        EntityMaid maid,
        MaidTerminalData data,
        @Nullable String reason
    ) {
        if (maid == null || maid.level().isClientSide()) return SelfHealResult.EMPTY;
        if (!data.hasLoanedArmoryGear() && !data.hasStashedOriginalGear()) {
            if (data.isInCombatSupport() && !isCombatSupportOrder(data)) {
                data.setInCombatSupport(false);
                maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
            }
            return SelfHealResult.EMPTY;
        }

        if (maid.isUsingItem()) {
            maid.stopUsingItem();
        }

        int reconciled = reconcileLoanedGearOnMaid(stationLevel, station, maid, data, true);
        ReturnGearResult ret = returnGearAndRestoreDetailed(stationLevel, station, maid, data, true);
        int returnedItems = ret.returnedItems();

        if (data.hasLoanedArmoryGear() && !ret.armoryUnavailable()) {
            int reconciledAgain = reconcileLoanedGearOnMaid(stationLevel, station, maid, data, true);
            reconciled += reconciledAgain;
            if (reconciledAgain > 0) {
                ret = returnGearAndRestoreDetailed(stationLevel, station, maid, data, true);
                returnedItems += ret.returnedItems();
            }
        }

        LostGearReleaseResult lost = LostGearReleaseResult.EMPTY;
        if (data.hasLoanedArmoryGear() && !ret.armoryUnavailable() && ret.missingCount() > 0) {
            lost = releaseUnrecoverableLoanLedgerDetailed(stationLevel, station, maid, data, reason);
        }

        HolderLookup.Provider reg = stationLevel != null ? stationLevel.registryAccess() : maid.level().registryAccess();
        List<String> remainingOnMaidDetails = new ArrayList<>();
        List<Component> remainingOnMaidDetailComponents = new ArrayList<>();
        if (data.hasLoanedArmoryGear()) {
            ListTag remLoans = data.getLoanedArmoryGear();
            for (int i = 0; i < remLoans.size(); i++) {
                Component entryComp = describeLedgerEntryComponent(reg, remLoans.getCompound(i));
                remainingOnMaidDetails.add(entryComp.getString());
                remainingOnMaidDetailComponents.add(entryComp);
            }
        }

        if (returnedItems > 0 && lost.releasedCount() == 0) {
            BiocomputerMaidBridge.LOGGER.info(
                "[MaidDispatchHub] CombatSupport selfHealResidualArmoryLedger: auto-recovered and returned {} residual loaned gear item(s) on maid {}.",
                returnedItems, maid.getDisplayName().getString()
            );
        }

        return new SelfHealResult(
            reconciled,
            returnedItems,
            lost.releasedCount(),
            remainingOnMaidDetails.size(),
            ret.armoryUnavailable(),
            lost.lostDetails(),
            List.copyOf(remainingOnMaidDetails),
            lost.lostDetailComponents(),
            List.copyOf(remainingOnMaidDetailComponents)
        );
    }

    /**
     * 女仆解绑前统一安全结算军械借还账本与暂存原装备：
     * - 尽量找回并归还所有借出装备、100% 还原暂存原工程工具；
     * - 确认已遗失的条目写入遗失审计并打一次明确日志；
     * - 若仍有因军械库已满/不可达留在女仆身上的借出件，输出一条 INFO 提示以免静默脱账。
     */
    public static SelfHealResult settleArmoryOnUnbind(
        @Nullable ServerLevel stationLevel,
        @Nullable MaidRestStationBlockEntity station,
        EntityMaid maid,
        MaidTerminalData data,
        @Nullable String reason
    ) {
        if (maid == null || maid.level().isClientSide()) return SelfHealResult.EMPTY;
        if (!data.hasLoanedArmoryGear() && !data.hasStashedOriginalGear() && !data.isInCombatSupport()) {
            return SelfHealResult.EMPTY;
        }
        String effectiveReason = (reason == null || reason.isBlank()) ? LOSS_REASON_UNBIND : reason;
        SelfHealResult res = selfHealResidualArmoryLedger(stationLevel, station, maid, data, effectiveReason);
        if (res.remainingOnMaidCount() > 0) {
            BiocomputerMaidBridge.LOGGER.info(
                "[MaidDispatchHub] CombatSupport settleArmoryOnUnbind: {} loaned gear item(s) stayed with maid {} on unbind [{}] (armoryUnavailable={}).",
                res.remainingOnMaidCount(),
                maid.getDisplayName().getString(),
                String.join(", ", res.remainingOnMaidDetails()),
                res.armoryUnavailable()
            );
        }
        clearReturnAttemptRecord(maid.getUUID());
        return res;
    }

    private static boolean tryRecoverFromHandler(
        EntityMaid maid,
        @Nullable MaidRestStationBlockEntity station,
        EquipmentSlot eqSlot,
        String slotKey,
        ItemStack refItem,
        @Nullable IItemHandler sourceHandler,
        String sourceName
    ) {
        if (sourceHandler == null || sourceHandler.getSlots() <= 0) return false;
        IItemHandler bp = maid.getAvailableBackpackInv();

        for (int s = 0; s < sourceHandler.getSlots(); s++) {
            ItemStack cur = sourceHandler.getStackInSlot(s);
            if (cur.isEmpty() || !matchesLoanedGear(cur, refItem)) continue;

            ItemStack sim = sourceHandler.extractItem(s, 1, true);
            if (sim.isEmpty() || !matchesLoanedGear(sim, refItem)) continue;

            ItemStack displaced = maid.getItemBySlot(eqSlot);
            ItemStack recovered = sourceHandler.extractItem(s, 1, false);
            if (recovered.isEmpty()) continue;

            if (!displaced.isEmpty()) {
                ItemStack simRem = ItemHandlerHelper.insertItemStacked(bp, displaced.copy(), true);
                if (!simRem.isEmpty() && sourceHandler != bp) {
                    simRem = sourceHandler.insertItem(s, simRem, true);
                }
                if (!simRem.isEmpty()) {
                    rollbackRecoveredToHandler(maid, bp, sourceHandler, s, recovered);
                    return false;
                }

                ItemStack actualRem = insertIntoBackpackPreferFoodSlot(station, bp, displaced.copy());
                if (!actualRem.isEmpty() && sourceHandler != bp) {
                    actualRem = sourceHandler.insertItem(s, actualRem, false);
                }
                if (!actualRem.isEmpty()) {
                    if (actualRem.getCount() == displaced.getCount()) {
                        rollbackRecoveredToHandler(maid, bp, sourceHandler, s, recovered);
                        return false;
                    }
                    ItemStack fallbackRem = ItemHandlerHelper.insertItemStacked(bp, actualRem, false);
                    if (!fallbackRem.isEmpty()) {
                        Containers.dropItemStack(maid.level(), maid.getX(), maid.getY() + 0.5, maid.getZ(), fallbackRem);
                    }
                }
            }

            maid.setItemSlot(eqSlot, recovered);
            BiocomputerMaidBridge.LOGGER.info(
                "[MaidDispatchHub] CombatSupport reconcileLoanedGearOnMaid: restored {} to slot {} on maid {} from {}[{}].",
                recovered.getHoverName().getString(), slotKey, maid.getDisplayName().getString(), sourceName, s
            );
            return true;
        }
        return false;
    }

    private static void rollbackRecoveredToHandler(
        EntityMaid maid,
        IItemHandler bp,
        IItemHandler sourceHandler,
        int sourceSlot,
        ItemStack recovered
    ) {
        ItemStack rem = sourceHandler.insertItem(sourceSlot, recovered, false);
        if (!rem.isEmpty()) {
            rem = ItemHandlerHelper.insertItemStacked(bp, rem, false);
        }
        if (!rem.isEmpty()) {
            Containers.dropItemStack(maid.level(), maid.getX(), maid.getY() + 0.5, maid.getZ(), rem);
        }
    }

    private static boolean tryRecoverFromOtherHand(
        EntityMaid maid,
        @Nullable MaidRestStationBlockEntity station,
        EquipmentSlot eqSlot,
        String slotKey,
        ItemStack refItem,
        Set<EquipmentSlot> satisfiedLoanSlots,
        boolean forReturn
    ) {
        IItemHandler bp = maid.getAvailableBackpackInv();
        EquipmentSlot[] hands = {EquipmentSlot.MAINHAND, EquipmentSlot.OFFHAND};
        for (EquipmentSlot otherHand : hands) {
            if (otherHand == eqSlot || satisfiedLoanSlots.contains(otherHand)) continue;
            if (!forReturn && maid.isUsingItem()) {
                InteractionHand usedHand = maid.getUsedItemHand();
                if ((otherHand == EquipmentSlot.MAINHAND && usedHand == InteractionHand.MAIN_HAND)
                    || (otherHand == EquipmentSlot.OFFHAND && usedHand == InteractionHand.OFF_HAND)) {
                    continue;
                }
            }
            ItemStack otherStack = maid.getItemBySlot(otherHand);
            if (otherStack.isEmpty() || !matchesLoanedGear(otherStack, refItem)) continue;

            ItemStack displaced = maid.getItemBySlot(eqSlot);
            if (otherStack.getCount() == 1) {
                ItemStack recovered = otherStack.copy();
                if (displaced.isEmpty()) {
                    maid.setItemSlot(otherHand, ItemStack.EMPTY);
                } else if (ItemHandlerHelper.insertItemStacked(bp, displaced.copy(), true).isEmpty()) {
                    maid.setItemSlot(otherHand, ItemStack.EMPTY);
                    ItemStack rem = insertIntoBackpackPreferFoodSlot(station, bp, displaced.copy());
                    if (!rem.isEmpty()) {
                        maid.setItemSlot(otherHand, rem);
                    }
                } else {
                    // 背包满时直接在两槽位之间无损对调
                    maid.setItemSlot(otherHand, displaced.copy());
                }
                maid.setItemSlot(eqSlot, recovered);
                BiocomputerMaidBridge.LOGGER.info(
                    "[MaidDispatchHub] CombatSupport reconcileLoanedGearOnMaid: restored {} to slot {} on maid {} from {}.",
                    recovered.getHoverName().getString(), slotKey, maid.getDisplayName().getString(), otherHand.getName()
                );
                return true;
            } else {
                if (!displaced.isEmpty() && !ItemHandlerHelper.insertItemStacked(bp, displaced.copy(), true).isEmpty()) {
                    return false;
                }
                ItemStack remainOther = otherStack.copy();
                ItemStack recovered = remainOther.split(1);
                if (!displaced.isEmpty()) {
                    ItemStack rem = insertIntoBackpackPreferFoodSlot(station, bp, displaced.copy());
                    if (!rem.isEmpty()) {
                        if (rem.getCount() == displaced.getCount()) {
                            return false;
                        }
                        Containers.dropItemStack(maid.level(), maid.getX(), maid.getY() + 0.5, maid.getZ(), rem);
                    }
                }
                maid.setItemSlot(otherHand, remainOther);
                maid.setItemSlot(eqSlot, recovered);
                BiocomputerMaidBridge.LOGGER.info(
                    "[MaidDispatchHub] CombatSupport reconcileLoanedGearOnMaid: restored {} to slot {} on maid {} from {}.",
                    recovered.getHoverName().getString(), slotKey, maid.getDisplayName().getString(), otherHand.getName()
                );
                return true;
            }
        }
        return false;
    }

    private static boolean tryRecoverFromNearbyDrops(
        EntityMaid maid,
        @Nullable MaidRestStationBlockEntity station,
        EquipmentSlot eqSlot,
        String slotKey,
        ItemStack refItem
    ) {
        ItemEntity bestDrop = findNearestMatchingDrop(maid, refItem);
        if (bestDrop == null) return false;

        IItemHandler bp = maid.getAvailableBackpackInv();
        ItemStack displaced = maid.getItemBySlot(eqSlot);
        if (!displaced.isEmpty() && !ItemHandlerHelper.insertItemStacked(bp, displaced.copy(), true).isEmpty()) {
            return false;
        }

        ItemStack dropStack = bestDrop.getItem();
        if (dropStack.isEmpty() || !matchesLoanedGear(dropStack, refItem)) return false;

        ItemStack recovered;
        if (dropStack.getCount() <= 1) {
            recovered = dropStack.copy();
            bestDrop.discard();
        } else {
            recovered = dropStack.split(1);
            bestDrop.setItem(dropStack);
        }

        if (!displaced.isEmpty()) {
            ItemStack rem = insertIntoBackpackPreferFoodSlot(station, bp, displaced.copy());
            if (!rem.isEmpty()) {
                Containers.dropItemStack(maid.level(), maid.getX(), maid.getY() + 0.5, maid.getZ(), rem);
            }
        }

        maid.setItemSlot(eqSlot, recovered);
        BiocomputerMaidBridge.LOGGER.info(
            "[MaidDispatchHub] CombatSupport reconcileLoanedGearOnMaid: restored {} to slot {} on maid {} from nearby_drop.",
            recovered.getHoverName().getString(), slotKey, maid.getDisplayName().getString()
        );
        return true;
    }

    @Nullable
    private static ItemEntity findNearestMatchingDrop(EntityMaid maid, ItemStack refItem) {
        if (!(maid.level() instanceof ServerLevel maidLevel)) return null;
        AABB box = maid.getBoundingBox().inflate(DROP_RECOVER_RADIUS);
        double maxDistSqr = DROP_RECOVER_RADIUS * DROP_RECOVER_RADIUS;
        List<ItemEntity> drops = maidLevel.getEntitiesOfClass(ItemEntity.class, box, e ->
            e.isAlive() && !e.isRemoved() && !e.getItem().isEmpty() && matchesLoanedGear(e.getItem(), refItem)
        );
        ItemEntity best = null;
        double bestDist = Double.MAX_VALUE;
        for (ItemEntity e : drops) {
            double d = e.distanceToSqr(maid);
            if (d <= maxDistSqr && d < bestDist) {
                bestDist = d;
                best = e;
            }
        }
        return best;
    }

    private static ItemStack insertIntoBackpackPreferFoodSlot(
        @Nullable MaidRestStationBlockEntity station,
        IItemHandler bp,
        ItemStack stack
    ) {
        ItemStack rem = stack;
        if (station != null && !rem.isEmpty() && MaidRestStationBlockEntity.isEdibleFood(rem)) {
            int foodSlot = station.getFoodSlotIndex();
            if (foodSlot >= 0 && foodSlot < bp.getSlots()) {
                ItemStack existing = bp.getStackInSlot(foodSlot);
                if (existing.isEmpty() || ItemStack.isSameItemSameComponents(existing, rem)) {
                    rem = bp.insertItem(foodSlot, rem, false);
                }
            }
        }
        if (!rem.isEmpty()) {
            rem = ItemHandlerHelper.insertItemStacked(bp, rem, false);
        }
        return rem;
    }

    private static boolean isLoanedEntryPresentOnMaidOrNearby(
        EntityMaid maid,
        String slotKey,
        ItemStack refItem,
        boolean checkNearbyDrops
    ) {
        if (SLOT_KEYS[SLOT_AMMO].equals(slotKey)) {
            return handlerContainsExact(maid.getAvailableBackpackInv(), refItem)
                || handlerContainsExact(maid.getHideInv(), refItem)
                || ItemStack.isSameItemSameComponents(maid.getMainHandItem(), refItem)
                || ItemStack.isSameItemSameComponents(maid.getOffhandItem(), refItem);
        }
        EquipmentSlot eqSlot = parseEquipmentSlot(slotKey);
        if (eqSlot != null && matchesLoanedGear(maid.getItemBySlot(eqSlot), refItem)) {
            return true;
        }
        if (handlerContainsLoaned(maid.getHideInv(), refItem)
            || handlerContainsLoaned(maid.getAvailableBackpackInv(), refItem)
            || matchesLoanedGear(maid.getMainHandItem(), refItem)
            || matchesLoanedGear(maid.getOffhandItem(), refItem)
            || handlerContainsLoaned(maid.getMaidBauble(), refItem)
            || handlerContainsLoaned(maid.getTaskInv(), refItem)) {
            return true;
        }
        return checkNearbyDrops && findNearestMatchingDrop(maid, refItem) != null;
    }

    private static boolean handlerContainsLoaned(@Nullable IItemHandler handler, ItemStack refItem) {
        if (handler == null) return false;
        for (int s = 0; s < handler.getSlots(); s++) {
            ItemStack cur = handler.getStackInSlot(s);
            if (!cur.isEmpty() && matchesLoanedGear(cur, refItem)) {
                return true;
            }
        }
        return false;
    }

    private static boolean handlerContainsExact(@Nullable IItemHandler handler, ItemStack refItem) {
        if (handler == null) return false;
        for (int s = 0; s < handler.getSlots(); s++) {
            ItemStack cur = handler.getStackInSlot(s);
            if (!cur.isEmpty() && ItemStack.isSameItemSameComponents(cur, refItem)) {
                return true;
            }
        }
        return false;
    }

    private static ItemStack extractMatchingFromHandler(@Nullable IItemHandler handler, ItemStack refItem) {
        if (handler == null) return ItemStack.EMPTY;
        for (int s = 0; s < handler.getSlots(); s++) {
            ItemStack cur = handler.getStackInSlot(s);
            if (!cur.isEmpty() && matchesLoanedGear(cur, refItem)) {
                ItemStack pulled = handler.extractItem(s, 1, false);
                if (!pulled.isEmpty()) {
                    return pulled;
                }
            }
        }
        return ItemStack.EMPTY;
    }

    private static ItemStack extractMatchingFromHands(EntityMaid maid, ItemStack refItem) {
        EquipmentSlot[] hands = {EquipmentSlot.MAINHAND, EquipmentSlot.OFFHAND};
        for (EquipmentSlot handSlot : hands) {
            ItemStack cur = maid.getItemBySlot(handSlot);
            if (cur.isEmpty() || !matchesLoanedGear(cur, refItem)) continue;
            if (cur.getCount() <= 1) {
                ItemStack pulled = cur.copy();
                maid.setItemSlot(handSlot, ItemStack.EMPTY);
                return pulled;
            }
            ItemStack remain = cur.copy();
            ItemStack pulled = remain.split(1);
            maid.setItemSlot(handSlot, remain);
            return pulled;
        }
        return ItemStack.EMPTY;
    }

    private static ItemStack extractMatchingFromNearbyDrops(EntityMaid maid, ItemStack refItem) {
        ItemEntity bestDrop = findNearestMatchingDrop(maid, refItem);
        if (bestDrop == null) return ItemStack.EMPTY;
        ItemStack dropStack = bestDrop.getItem();
        if (dropStack.isEmpty() || !matchesLoanedGear(dropStack, refItem)) return ItemStack.EMPTY;
        if (dropStack.getCount() <= 1) {
            ItemStack pulled = dropStack.copy();
            bestDrop.discard();
            return pulled;
        }
        ItemStack pulled = dropStack.split(1);
        bestDrop.setItem(dropStack);
        return pulled;
    }

    private static boolean matchesAnyStashedGear(HolderLookup.Provider reg, ListTag stashed, ItemStack stack) {
        if (stashed == null || stashed.isEmpty() || stack.isEmpty()) return false;
        for (int i = 0; i < stashed.size(); i++) {
            ItemStack orig = ItemStack.parseOptional(reg, stashed.getCompound(i).getCompound("Item"));
            if (!orig.isEmpty() && matchesLoanedGear(stack, orig)) {
                return true;
            }
        }
        return false;
    }

    private static Predicate<ItemStack> resolveAmmoMatcher(
        List<IItemHandler> armoryHandlers,
        String combatMode,
        ItemStack mainHand,
        ItemStack ammoTemplate
    ) {
        if (!ammoTemplate.isEmpty()) {
            boolean hasExact = countMatchingInHandlers(armoryHandlers, st -> ItemStack.isSameItemSameComponents(st, ammoTemplate)) > 0;
            return hasExact
                ? (st -> ItemStack.isSameItemSameComponents(st, ammoTemplate))
                : (st -> ItemStack.isSameItem(st, ammoTemplate));
        }
        ItemStack bestKind = pickMostAbundantAmmoKind(armoryHandlers, combatMode, mainHand);
        if (!bestKind.isEmpty()) {
            return st -> ItemStack.isSameItemSameComponents(st, bestKind);
        }
        if ("gun_attack".equals(combatMode) || isGunItem(mainHand)) {
            return CombatSupportService::isGenericGunAmmo;
        }
        if ("crossbow_attack".equals(combatMode) || isCrossbowWeapon(mainHand)) {
            return CombatSupportService::isArrowAmmo;
        }
        return CombatSupportService::isArrowAmmo;
    }

    /**
     * 撤回/取消支援时归还从军械库借出的装备与剩余弹药，并还原女仆原本暂存的工程工具/护甲。
     * - 即使 stationLevel / station 为空（如休息站已被破坏或维度不可达），也保证把 stashedOriginalGear 完整还原给女仆，绝不销毁物品；
     * - 回收非弹药借出装备时覆盖装备槽、隐藏背包、女仆背包、主副手、饰品/任务栏及女仆周围 6 格内掉落物。
     * @return 成功归还回军械库的物品件数
     */
    public static int returnGearAndRestore(
        @Nullable ServerLevel stationLevel,
        @Nullable MaidRestStationBlockEntity station,
        EntityMaid maid,
        MaidTerminalData data
    ) {
        return returnGearAndRestoreDetailed(stationLevel, station, maid, data, false).returnedItems();
    }

    public static ReturnGearResult returnGearAndRestoreDetailed(
        @Nullable ServerLevel stationLevel,
        @Nullable MaidRestStationBlockEntity station,
        EntityMaid maid,
        MaidTerminalData data,
        boolean suppressMissingWarn
    ) {
        recordReturnAttempt(maid);
        if (!data.hasLoanedArmoryGear() && !data.hasStashedOriginalGear()) {
            if (data.isInCombatSupport()) {
                data.setInCombatSupport(false);
                maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
            }
            return ReturnGearResult.EMPTY;
        }

        // 停止正在进行的使用动作（如进食），防止归还/还原后 TLM completeUsingItem 回手逻辑覆盖刚还原的副手原装备
        if (maid.isUsingItem()) {
            maid.stopUsingItem();
        }

        HolderLookup.Provider reg = stationLevel != null ? stationLevel.registryAccess() : maid.level().registryAccess();
        List<IItemHandler> armoryHandlers = (stationLevel != null && station != null)
            ? WirelessIORouter.resolveArmoryHandlers(stationLevel, station, station.getArmoryIoTag())
            : List.of();
        IItemHandler bp = maid.getAvailableBackpackInv();
        ListTag stashed = data.getStashedOriginalGear();

        int returnedItems = 0;
        int missingLoaned = 0;
        int keptOnMaidCount = 0;
        boolean armoryUnavailable = (station != null && armoryHandlers.isEmpty());
        List<String> missingDetails = new ArrayList<>();
        ListTag unreturnedLoans = new ListTag();

        // 1. 回收所有借出的军械库装备与剩余弹药（严格按完整组件匹配防洗装，仅当军械库可用时抽回入库）
        ListTag loaned = data.getLoanedArmoryGear();
        if (!armoryHandlers.isEmpty()) {
            int n = loaned.size();
            ItemStack[] recoveredNonAmmo = new ItemStack[n];
            boolean[] isAmmoEntry = new boolean[n];
            ItemStack[] parsedRefs = new ItemStack[n];
            String[] parsedSlotKeys = new String[n];

            // Pass 1：先按账本原装备槽直接认领，避免后续全容器扫描误拆其他已就位的借出装备
            for (int i = 0; i < n; i++) {
                CompoundTag entry = loaned.getCompound(i);
                String slotKey = entry.getString("Slot");
                ItemStack refItem = ItemStack.parseOptional(reg, entry.getCompound("Item"));
                parsedSlotKeys[i] = slotKey;
                parsedRefs[i] = refItem;
                recoveredNonAmmo[i] = ItemStack.EMPTY;
                if (refItem.isEmpty()) continue;

                if (SLOT_KEYS[SLOT_AMMO].equals(slotKey)) {
                    isAmmoEntry[i] = true;
                    continue;
                }
                EquipmentSlot eqSlot = parseEquipmentSlot(slotKey);
                if (eqSlot == null) continue;
                ItemStack worn = maid.getItemBySlot(eqSlot);
                if (!worn.isEmpty() && matchesLoanedGear(worn, refItem)) {
                    recoveredNonAmmo[i] = worn.copy();
                    maid.setItemSlot(eqSlot, ItemStack.EMPTY);
                }
            }

            // Pass 2：未在原槽位命中的非弹药借出装备，按 隐藏背包 → 背包 → 主副手 → 饰品/任务栏 → 周围 6 格掉落物 顺序兜底回收
            for (int i = 0; i < n; i++) {
                if (isAmmoEntry[i]) continue;
                ItemStack refItem = parsedRefs[i];
                if (refItem.isEmpty()) continue;
                EquipmentSlot eqSlot = parseEquipmentSlot(parsedSlotKeys[i]);
                if (eqSlot == null) continue;

                ItemStack recovered = recoveredNonAmmo[i];
                if (recovered.isEmpty()) {
                    recovered = extractMatchingFromHandler(maid.getHideInv(), refItem);
                }
                if (recovered.isEmpty()) {
                    recovered = extractMatchingFromHandler(bp, refItem);
                }
                if (recovered.isEmpty()) {
                    recovered = extractMatchingFromHands(maid, refItem);
                }
                if (recovered.isEmpty()) {
                    recovered = extractMatchingFromHandler(maid.getMaidBauble(), refItem);
                }
                if (recovered.isEmpty()) {
                    recovered = extractMatchingFromHandler(maid.getTaskInv(), refItem);
                }
                if (recovered.isEmpty() && station != null) {
                    recovered = extractMatchingFromNearbyDrops(maid, refItem);
                }

                if (!recovered.isEmpty()) {
                    ItemStack rem = putBackToHandlers(armoryHandlers, recovered);
                    returnedItems += (recovered.getCount() - rem.getCount());
                    if (!rem.isEmpty()) {
                        // 军械库已满放不下：退回女仆背包并保留账本记录，避免被静默清零
                        ItemStack drop = ItemHandlerHelper.insertItemStacked(bp, rem, false);
                        if (!drop.isEmpty()) {
                            Containers.dropItemStack(maid.level(), maid.getX(), maid.getY() + 0.5, maid.getZ(), drop);
                        }
                        unreturnedLoans.add(loaned.getCompound(i).copy());
                        keptOnMaidCount++;
                    }
                } else {
                    missingLoaned++;
                    missingDetails.add(parsedSlotKeys[i] + "=" + refItem.getHoverName().getString());
                    unreturnedLoans.add(loaned.getCompound(i).copy());
                }
            }

            // Pass 3：回收剩余弹药（先扫背包精确/同类，再兜底隐藏格与主副手，绝不误抽暂存原装备）
            for (int i = 0; i < n; i++) {
                if (!isAmmoEntry[i]) continue;
                CompoundTag entry = loaned.getCompound(i);
                ItemStack refItem = parsedRefs[i];
                if (refItem.isEmpty()) continue;

                int toReturn = entry.contains("Count") ? Math.max(1, entry.getInt("Count")) : refItem.getCount();
                for (int pass = 0; pass < 2 && toReturn > 0; pass++) {
                    boolean exact = (pass == 0);
                    for (int s = 0; s < bp.getSlots() && toReturn > 0; s++) {
                        ItemStack cur = bp.getStackInSlot(s);
                        boolean matched = exact
                            ? ItemStack.isSameItemSameComponents(cur, refItem)
                            : ItemStack.isSameItem(cur, refItem);
                        if (!cur.isEmpty() && matched) {
                            ItemStack pulled = bp.extractItem(s, Math.min(toReturn, cur.getCount()), false);
                            if (!pulled.isEmpty()) {
                                toReturn -= pulled.getCount();
                                ItemStack rem = putBackToHandlers(armoryHandlers, pulled);
                                returnedItems += (pulled.getCount() - rem.getCount());
                                if (!rem.isEmpty()) {
                                    // 军械库满时放回女仆背包防止丢物品
                                    ItemStack drop = ItemHandlerHelper.insertItemStacked(bp, rem, false);
                                    if (!drop.isEmpty()) {
                                        Containers.dropItemStack(maid.level(), maid.getX(), maid.getY() + 0.5, maid.getZ(), drop);
                                    }
                                }
                            }
                        }
                    }
                }
                if (toReturn > 0 && maid.getHideInv() != null) {
                    IItemHandler hideInv = maid.getHideInv();
                    for (int s = 0; s < hideInv.getSlots() && toReturn > 0; s++) {
                        ItemStack cur = hideInv.getStackInSlot(s);
                        if (!cur.isEmpty() && ItemStack.isSameItemSameComponents(cur, refItem)) {
                            ItemStack pulled = hideInv.extractItem(s, Math.min(toReturn, cur.getCount()), false);
                            if (!pulled.isEmpty()) {
                                toReturn -= pulled.getCount();
                                ItemStack rem = putBackToHandlers(armoryHandlers, pulled);
                                returnedItems += (pulled.getCount() - rem.getCount());
                                if (!rem.isEmpty()) {
                                    ItemStack drop = ItemHandlerHelper.insertItemStacked(bp, rem, false);
                                    if (!drop.isEmpty()) {
                                        Containers.dropItemStack(maid.level(), maid.getX(), maid.getY() + 0.5, maid.getZ(), drop);
                                    }
                                }
                            }
                        }
                    }
                }
                if (toReturn > 0) {
                    EquipmentSlot[] hands = {EquipmentSlot.MAINHAND, EquipmentSlot.OFFHAND};
                    for (EquipmentSlot handSlot : hands) {
                        if (toReturn <= 0) break;
                        ItemStack cur = maid.getItemBySlot(handSlot);
                        if (cur.isEmpty() || !ItemStack.isSameItemSameComponents(cur, refItem)) continue;
                        if (matchesAnyStashedGear(reg, stashed, cur)) continue;
                        int take = Math.min(toReturn, cur.getCount());
                        ItemStack remain = cur.copy();
                        ItemStack pulled = remain.split(take);
                        maid.setItemSlot(handSlot, remain.isEmpty() ? ItemStack.EMPTY : remain);
                        toReturn -= pulled.getCount();
                        ItemStack rem = putBackToHandlers(armoryHandlers, pulled);
                        returnedItems += (pulled.getCount() - rem.getCount());
                        if (!rem.isEmpty()) {
                            ItemStack drop = ItemHandlerHelper.insertItemStacked(bp, rem, false);
                            if (!drop.isEmpty()) {
                                Containers.dropItemStack(maid.level(), maid.getX(), maid.getY() + 0.5, maid.getZ(), drop);
                            }
                        }
                    }
                }
            }
        } else if (station != null) {
            // 休息站存在但军械库暂不可用时，保留未还账本记录（绝不静默免债）
            for (int i = 0; i < loaned.size(); i++) {
                unreturnedLoans.add(loaned.getCompound(i).copy());
                keptOnMaidCount++;
            }
        }

        if (missingLoaned > 0 && !suppressMissingWarn) {
            BiocomputerMaidBridge.LOGGER.warn(
                "[MaidDispatchHub] CombatSupport returnGearAndRestore: {} loaned gear item(s) not found on maid {} [{}] (kept in ledger).",
                missingLoaned, maid.getDisplayName().getString(), String.join(", ", missingDetails)
            );
        }

        // 2. 还原女仆出发前暂存的原有工程工具/装备（无论军械库是否可达，原装备必须完整归还）
        for (int i = 0; i < stashed.size(); i++) {
            CompoundTag entry = stashed.getCompound(i);
            EquipmentSlot eqSlot = parseEquipmentSlot(entry.getString("Slot"));
            ItemStack orig = ItemStack.parseOptional(reg, entry.getCompound("Item"));
            if (eqSlot == null || orig.isEmpty()) continue;

            ItemStack current = maid.getItemBySlot(eqSlot);
            if (current.isEmpty()) {
                maid.setItemSlot(eqSlot, orig);
            } else if (armoryHandlers.isEmpty()) {
                // 休息站不可达时，把占槽的借装挪到背包/脚下，优先把原工程工具放回原槽位
                maid.setItemSlot(eqSlot, orig);
                ItemStack drop = ItemHandlerHelper.insertItemStacked(bp, current, false);
                if (!drop.isEmpty()) {
                    Containers.dropItemStack(maid.level(), maid.getX(), maid.getY() + 0.5, maid.getZ(), drop);
                }
            } else if (MaidRestStationBlockEntity.isEdibleFood(current)
                && ItemHandlerHelper.insertItemStacked(bp, current.copy(), true).isEmpty()) {
                // 占槽物只是可安全收进背包的食物时，先收纳食物再把原工程工具放回原槽位
                ItemStack remFood = insertIntoBackpackPreferFoodSlot(station, bp, current.copy());
                maid.setItemSlot(eqSlot, orig);
                if (!remFood.isEmpty()) {
                    Containers.dropItemStack(maid.level(), maid.getX(), maid.getY() + 0.5, maid.getZ(), remFood);
                }
            } else {
                ItemStack drop = ItemHandlerHelper.insertItemStacked(bp, orig, false);
                if (!drop.isEmpty()) {
                    Containers.dropItemStack(maid.level(), maid.getX(), maid.getY() + 0.5, maid.getZ(), drop);
                }
            }
        }

        data.setLoanedArmoryGear(unreturnedLoans);
        data.setStashedOriginalGear(new ListTag());
        data.setInCombatSupport(false);
        maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
        return new ReturnGearResult(
            returnedItems,
            missingLoaned,
            keptOnMaidCount,
            armoryUnavailable,
            List.copyOf(missingDetails)
        );
    }

    /**
     * 女仆战死兜底回收：在实体移除前先尽量对账并归还军械库借装，100% 把暂存的原工程工具还原到女仆装备槽/背包或死亡点掉落，
     * 绝不让原工程工具随任务 NBT 永久蒸发；确认遗失条目记入审计日志后清空残留借出账本防止二次结算。
     */
    public static void onMaidDeathRecoverGear(ServerLevel deathLevel, EntityMaid maid, MaidTerminalData data) {
        if (!data.hasLoanedArmoryGear() && !data.hasStashedOriginalGear()) return;
        ServerLevel stationLevel = StationWarpHelper.resolveLevel(deathLevel.getServer(), data.getStationDimension());
        MaidRestStationBlockEntity station = StationWarpHelper.resolveStation(
            deathLevel.getServer(), data.getStationDimension(), data.getStationPos(), true
        );
        ServerLevel effectiveLevel = (station != null && stationLevel != null) ? stationLevel : deathLevel;
        SelfHealResult heal = selfHealResidualArmoryLedger(effectiveLevel, station, maid, data, LOSS_REASON_MAID_DEATH);
        if (station != null && (heal.returnedItems() > 0 || heal.lostReleasedCount() > 0)) {
            station.recordAutoHealedArmoryNotice(
                maid.getUUID(),
                maid.getDisplayName().getString(),
                heal.returnedItems(),
                heal.lostDetails()
            );
        }
        // 死亡结算后清空残留账本，避免后续 rescanSeats 或复活时二次触发
        if (data.hasLoanedArmoryGear() || data.hasStashedOriginalGear()) {
            data.setLoanedArmoryGear(new ListTag());
            data.setStashedOriginalGear(new ListTag());
            data.setInCombatSupport(false);
            maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
        }
    }

    private static ItemStack extractAutoForSlot(List<IItemHandler> handlers, int slotIdx, String combatMode) {
        return switch (slotIdx) {
            case SLOT_HEAD, SLOT_CHEST, SLOT_LEGS, SLOT_FEET -> {
                EquipmentSlot targetSlot = EQUIP_SLOTS[slotIdx];
                yield extractBestMatch(handlers, st -> {
                    Equipable eq = Equipable.get(st);
                    return eq != null && eq.getEquipmentSlot() == targetSlot;
                }, 1, CombatSupportService::scoreArmor);
            }
            case SLOT_MAINHAND -> switch (combatMode) {
                case "ranged_attack" -> extractBestMatch(handlers, CombatSupportService::isBowWeapon, 1, CombatSupportService::scoreGeneric);
                case "crossbow_attack" -> extractBestMatch(handlers, CombatSupportService::isCrossbowWeapon, 1, CombatSupportService::scoreGeneric);
                case "gun_attack" -> extractBestMatch(handlers, CombatSupportService::isGunItem, 1, CombatSupportService::scoreGeneric);
                case "danmaku_attack" -> {
                    ItemStack gohei = extractBestMatch(handlers, CombatSupportService::isDanmakuWeapon, 1, CombatSupportService::scoreGeneric);
                    yield !gohei.isEmpty() ? gohei : extractBestMatch(handlers, CombatSupportService::isMeleeWeapon, 1, CombatSupportService::scoreWeapon);
                }
                default -> extractBestMatch(handlers, CombatSupportService::isMeleeWeapon, 1, CombatSupportService::scoreWeapon);
            };
            case SLOT_OFFHAND -> extractBestMatch(handlers,
                st -> st.is(Tags.Items.TOOLS_SHIELD) || st.getItem() instanceof ShieldItem || st.is(Items.TOTEM_OF_UNDYING),
                1,
                st -> st.is(Items.TOTEM_OF_UNDYING) ? 100 : 50 + scoreGeneric(st)
            );
            default -> ItemStack.EMPTY;
        };
    }

    private static boolean isGohei(ItemStack st) {
        ResourceLocation id = BuiltInRegistries.ITEM.getKey(st.getItem());
        return id != null && "touhou_little_maid".equals(id.getNamespace()) && id.getPath().contains("gohei");
    }

    public static boolean isMeleeWeapon(ItemStack st) {
        if (st.isEmpty() || isArmorPiece(st) || isGunItem(st) || isBowWeapon(st) || isCrossbowWeapon(st)) {
            return false;
        }
        if (st.is(Tags.Items.MELEE_WEAPON_TOOLS)
            || st.is(ItemTags.SWORDS)
            || st.is(ItemTags.AXES)
            || st.is(ItemTags.SHARP_WEAPON_ENCHANTABLE)
            || st.is(ItemTags.TRIDENT_ENCHANTABLE)
            || st.getItem() instanceof SwordItem
            || st.getItem() instanceof AxeItem
            || st.getItem() instanceof TridentItem) {
            return true;
        }
        // 兜底兼容第三方模组武器：检查主手是否附带正向攻击伤害属性修饰符
        ItemAttributeModifiers attrs = st.getOrDefault(DataComponents.ATTRIBUTE_MODIFIERS, ItemAttributeModifiers.EMPTY);
        for (ItemAttributeModifiers.Entry entry : attrs.modifiers()) {
            if (entry.attribute().equals(Attributes.ATTACK_DAMAGE) && entry.modifier().amount() > 0.0) {
                return true;
            }
        }
        return false;
    }

    private static int scoreArmor(ItemStack st) {
        int score = scoreGeneric(st);
        if (st.getItem() instanceof ArmorItem armor) {
            score += armor.getDefense() * 20 + (int) (armor.getToughness() * 15);
        }
        return score;
    }

    private static int scoreWeapon(ItemStack st) {
        int score = scoreGeneric(st);
        if (st.is(ItemTags.SWORDS) || st.getItem() instanceof SwordItem) score += 40;
        else if (st.getItem() instanceof TridentItem) score += 35;
        else if (st.is(Tags.Items.MELEE_WEAPON_TOOLS)) score += 32;
        else if (st.is(ItemTags.AXES) || st.getItem() instanceof AxeItem) score += 25;
        return score;
    }

    private static int scoreGeneric(ItemStack st) {
        int score = st.isEnchanted() ? 30 : 0;
        if (st.isDamageableItem()) {
            score += Math.max(0, (st.getMaxDamage() - st.getDamageValue()) / 50);
        }
        return score;
    }

    private static ItemStack extractBestMatch(
        List<IItemHandler> handlers,
        Predicate<ItemStack> predicate,
        int maxCount,
        java.util.function.ToIntFunction<ItemStack> scorer
    ) {
        IItemHandler bestHandler = null;
        int bestSlot = -1;
        int bestScore = Integer.MIN_VALUE;

        for (IItemHandler handler : handlers) {
            for (int i = 0; i < handler.getSlots(); i++) {
                ItemStack st = handler.getStackInSlot(i);
                if (st.isEmpty() || !predicate.test(st)) continue;
                ItemStack sim = handler.extractItem(i, Math.min(maxCount, st.getCount()), true);
                if (sim.isEmpty()) continue;
                int sc = scorer.applyAsInt(st);
                if (sc > bestScore) {
                    bestScore = sc;
                    bestHandler = handler;
                    bestSlot = i;
                }
            }
        }

        if (bestHandler != null && bestSlot >= 0) {
            ItemStack cur = bestHandler.getStackInSlot(bestSlot);
            return bestHandler.extractItem(bestSlot, Math.min(maxCount, cur.getCount()), false);
        }
        return ItemStack.EMPTY;
    }

    private static ItemStack putBackToHandlers(List<IItemHandler> handlers, ItemStack stack) {
        ItemStack rem = stack.copy();
        // 第一轮优先归还至普通军械容器，避免创造工作箱抢先吞掉实物装备
        for (IItemHandler h : handlers) {
            if (rem.isEmpty()) break;
            if (CreativeWorkboxBlockEntity.isCreativeHandler(h)) continue;
            rem = ItemHandlerHelper.insertItemStacked(h, rem, false);
        }
        // 第二轮由创造工作箱兜底吸收
        for (IItemHandler h : handlers) {
            if (rem.isEmpty()) break;
            if (!CreativeWorkboxBlockEntity.isCreativeHandler(h)) continue;
            rem = ItemHandlerHelper.insertItemStacked(h, rem, false);
        }
        return rem;
    }

    @Nullable
    private static EquipmentSlot parseEquipmentSlot(String key) {
        return switch (key) {
            case "head" -> EquipmentSlot.HEAD;
            case "chest" -> EquipmentSlot.CHEST;
            case "legs" -> EquipmentSlot.LEGS;
            case "feet" -> EquipmentSlot.FEET;
            case "mainhand" -> EquipmentSlot.MAINHAND;
            case "offhand" -> EquipmentSlot.OFFHAND;
            default -> null;
        };
    }
}
