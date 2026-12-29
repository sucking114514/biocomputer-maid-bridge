package com.lingsan1225.maiddispatch.maid;

import com.lingsan1225.maiddispatch.block.CreativeWorkboxBlockEntity;
import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.data.MaidTerminalData;
import com.github.tartaricacid.touhoulittlemaid.compat.gun.common.GunCommonUtil;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.Containers;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.Attributes;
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
import net.neoforged.neoforge.common.Tags;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemHandlerHelper;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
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

    public record SlotValidationResult(boolean valid, String rejectReason) {
        public static final SlotValidationResult OK = new SlotValidationResult(true, "");

        public static SlotValidationResult fail(String reason) {
            return new SlotValidationResult(false, reason);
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
                yield SlotValidationResult.fail("「" + slotDisplayName(slotIdx) + "」槽仅可放置对应部位的防具/穿戴物");
            }
            case SLOT_MAINHAND -> validateMainHandForMode(mode, stack);
            case SLOT_OFFHAND -> {
                if (isArmorPiece(stack)) {
                    yield SlotValidationResult.fail("「副手」槽不能放置穿戴型护甲");
                }
                yield SlotValidationResult.OK;
            }
            case SLOT_AMMO -> validateAmmoForMode(mode, stack);
            default -> SlotValidationResult.fail("无效的配装槽位");
        };
    }

    private static SlotValidationResult validateMainHandForMode(String mode, ItemStack st) {
        if (isArmorPiece(st)) {
            return SlotValidationResult.fail("「主手」槽不能放置穿戴型护甲");
        }
        return switch (mode) {
            case "ranged_attack" -> isBowWeapon(st)
                ? SlotValidationResult.OK
                : SlotValidationResult.fail("弓箭模式主手槽仅可放置弓类武器");
            case "crossbow_attack" -> isCrossbowWeapon(st)
                ? SlotValidationResult.OK
                : SlotValidationResult.fail("弩箭模式主手槽仅可放置弩类武器");
            case "gun_attack" -> isGunItem(st)
                ? SlotValidationResult.OK
                : SlotValidationResult.fail("枪械模式主手槽仅可放置兼容枪械");
            case "danmaku_attack" -> isDanmakuWeapon(st)
                ? SlotValidationResult.OK
                : SlotValidationResult.fail("弹幕模式主手槽仅可放置御币或弹幕法器");
            default -> isMeleeWeapon(st)
                ? SlotValidationResult.OK
                : SlotValidationResult.fail("近战模式主手槽仅可放置近战武器（剑/斧/矛等）");
        };
    }

    private static SlotValidationResult validateAmmoForMode(String mode, ItemStack st) {
        return switch (mode) {
            case "ranged_attack" -> isArrowAmmo(st)
                ? SlotValidationResult.OK
                : SlotValidationResult.fail("弓箭模式弹药槽仅可放置箭矢");
            case "crossbow_attack" -> (isArrowAmmo(st) || st.is(Items.FIREWORK_ROCKET))
                ? SlotValidationResult.OK
                : SlotValidationResult.fail("弩箭模式弹药槽仅可放置箭矢或烟花火箭");
            case "gun_attack" -> isGenericGunAmmo(st)
                ? SlotValidationResult.OK
                : SlotValidationResult.fail("枪械模式弹药槽仅可放置枪械弹药");
            default -> SlotValidationResult.fail("当前攻击模式无需配置弹药");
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

    public static String slotDisplayName(int idx) {
        return switch (idx) {
            case SLOT_HEAD -> "头盔";
            case SLOT_CHEST -> "胸甲";
            case SLOT_LEGS -> "护腿";
            case SLOT_FEET -> "靴子";
            case SLOT_MAINHAND -> "主手";
            case SLOT_OFFHAND -> "副手";
            case SLOT_AMMO -> "弹药";
            default -> "装备";
        };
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
     * 为即将空降的支援女仆从休息站军械库穿戴装备，并记录借出清单与暂存原装备。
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
        // 防覆盖旧账本：若女仆身上已有未结算的借出装备或暂存原装备，先尝试结算，仍未结清则拒绝再次借装覆盖
        if (data.hasLoanedArmoryGear() || data.hasStashedOriginalGear()) {
            returnGearAndRestore(stationLevel, station, maid, data);
            if (data.hasLoanedArmoryGear() || data.hasStashedOriginalGear()) {
                return 0;
            }
        }

        List<IItemHandler> armoryHandlers = WirelessIORouter.resolveArmoryHandlers(stationLevel, station, station.getArmoryIoTag());
        if (armoryHandlers.isEmpty()) {
            return 0;
        }
        boolean creativeAvailable = hasCreativeWorkbox(armoryHandlers);

        HolderLookup.Provider reg = stationLevel.registryAccess();
        String combatMode = station.getSupportCombatMode();
        ListTag loaned = new ListTag();
        ListTag stashed = new ListTag();
        int equippedParts = 0;

        // 0..5：护甲 4 格 + 主手 + 副手（按当前战斗模式独立配装模板）
        for (int i = 0; i < 6; i++) {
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
        boolean shouldEquipAmmo = wantAmmo > 0 && (modeNeedsAmmo(combatMode)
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
        return equippedParts;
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
     * - 回收非弹药借出装备时会同时检查装备槽与女仆背包（兼容玩家手动替女仆脱装的场景）。
     * @return 成功归还回军械库的物品件数
     */
    public static int returnGearAndRestore(
        @Nullable ServerLevel stationLevel,
        @Nullable MaidRestStationBlockEntity station,
        EntityMaid maid,
        MaidTerminalData data
    ) {
        if (!data.hasLoanedArmoryGear() && !data.hasStashedOriginalGear()) {
            data.setInCombatSupport(false);
            maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
            return 0;
        }

        HolderLookup.Provider reg = stationLevel != null ? stationLevel.registryAccess() : maid.level().registryAccess();
        List<IItemHandler> armoryHandlers = (stationLevel != null && station != null)
            ? WirelessIORouter.resolveArmoryHandlers(stationLevel, station, station.getArmoryIoTag())
            : List.of();
        IItemHandler bp = maid.getAvailableBackpackInv();

        int returnedItems = 0;
        int missingLoaned = 0;
        ListTag unreturnedLoans = new ListTag();

        // 1. 回收所有借出的军械库装备与剩余弹药（严格按完整组件匹配防洗装，仅当军械库可用时抽回入库）
        ListTag loaned = data.getLoanedArmoryGear();
        if (!armoryHandlers.isEmpty()) {
            for (int i = 0; i < loaned.size(); i++) {
                CompoundTag entry = loaned.getCompound(i);
                String slotKey = entry.getString("Slot");
                ItemStack refItem = ItemStack.parseOptional(reg, entry.getCompound("Item"));
                if (refItem.isEmpty()) continue;

                if (SLOT_KEYS[SLOT_AMMO].equals(slotKey)) {
                    // 支持超过单组上限的借出总量记录（Count 字段优先，兼容旧存档的 refItem.getCount()）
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
                } else {
                    EquipmentSlot eqSlot = parseEquipmentSlot(slotKey);
                    if (eqSlot == null) continue;
                    ItemStack recovered = ItemStack.EMPTY;
                    ItemStack worn = maid.getItemBySlot(eqSlot);
                    if (!worn.isEmpty() && matchesLoanedGear(worn, refItem)) {
                        recovered = worn.copy();
                        maid.setItemSlot(eqSlot, ItemStack.EMPTY);
                    } else {
                        // 兼容玩家手动帮女仆脱下放入背包的情况：再扫描背包按精确组件回收对应借出装备
                        for (int s = 0; s < bp.getSlots(); s++) {
                            ItemStack cur = bp.getStackInSlot(s);
                            if (cur.isEmpty()) continue;
                            if (matchesLoanedGear(cur, refItem)) {
                                recovered = bp.extractItem(s, 1, false);
                                break;
                            }
                        }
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
                            unreturnedLoans.add(entry.copy());
                        }
                    } else {
                        missingLoaned++;
                        unreturnedLoans.add(entry.copy());
                    }
                }
            }
        } else if (station != null) {
            // 休息站存在但军械库暂不可用时，保留未还账本记录（绝不静默免债）
            for (int i = 0; i < loaned.size(); i++) {
                unreturnedLoans.add(loaned.getCompound(i).copy());
            }
        }

        if (missingLoaned > 0) {
            com.lingsan1225.maiddispatch.BiocomputerMaidBridge.LOGGER.warn(
                "[MaidDispatchHub] CombatSupport returnGearAndRestore: {} loaned gear item(s) not found on maid {} (kept in ledger).",
                missingLoaned, maid.getDisplayName().getString()
            );
        }

        // 2. 还原女仆出发前暂存的原有工程工具/装备（无论军械库是否可达，原装备必须完整归还）
        ListTag stashed = data.getStashedOriginalGear();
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
        return returnedItems;
    }

    /**
     * 女仆战死兜底回收：在实体移除前先尽量归还军械库借装，并 100% 把暂存的原工程工具还原到女仆装备槽/背包或死亡点掉落，
     * 绝不让原工程工具随任务 NBT 永久蒸发；随后清空账本防止二次结算。
     */
    public static void onMaidDeathRecoverGear(ServerLevel deathLevel, EntityMaid maid, MaidTerminalData data) {
        if (!data.hasLoanedArmoryGear() && !data.hasStashedOriginalGear()) return;
        ServerLevel stationLevel = StationWarpHelper.resolveLevel(deathLevel.getServer(), data.getStationDimension());
        MaidRestStationBlockEntity station = StationWarpHelper.resolveStation(
            deathLevel.getServer(), data.getStationDimension(), data.getStationPos(), true
        );
        returnGearAndRestore(station != null ? stationLevel : deathLevel, station, maid, data);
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
