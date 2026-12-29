package com.lingsan1225.maiddispatch.compat;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.api.MaidBridgeTaskRegistry;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.fml.ModList;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Method;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 《女仆餐厅（Maid Restaurant）》零 Mixin 软兼容层。
 * 通过反射访问公开调度器与订单总线，未安装 maid_restaurant 时完全静默跳过且不触发类加载异常。
 */
public final class MaidRestaurantCompat {
    public static final String MOD_ID = "maid_restaurant";
    public static final ResourceLocation CHEF_TASK_UID = ResourceLocation.fromNamespaceAndPath(MOD_ID, "chef");
    public static final ResourceLocation WAITER_TASK_UID = ResourceLocation.fromNamespaceAndPath(MOD_ID, "waiter");

    private static volatile boolean reflectionInitialized = false;
    private static volatile boolean reflectionAvailable = false;

    private static Method chefGetRestaurantKey;
    private static Method waiterGetRestaurantKey;
    private static Method restaurantKeyIsEmpty;
    private static Method restaurantKeyUuid;

    private static Method cookingBusGetInstance;
    private static Method servingBusGetInstance;
    private static Method requestBusPool;
    private static Method requestBusGetClaimed;
    private static Method requestPoolIsEmpty;
    private static Method requestPoolGetEntries;

    private static Method registryGet;
    private static Method registryFindByName;
    private static Method registryList;
    private static Method registryEntryUuid;

    private MaidRestaurantCompat() {}

    public static boolean isLoaded() {
        return ModList.get().isLoaded(MOD_ID);
    }

    /**
     * 在 FMLCommonSetupEvent 调用：若已安装《女仆餐厅》，为厨师与侍者任务挂载精准订单检查。
     */
    public static void registerTasks() {
        if (!isLoaded()) return;
        ensureReflection();
        // 厨师与侍者在两道菜/两张单之间可能有短暂调度间隙，将空闲超时放宽至 160 tick（8 秒）
        MaidBridgeTaskRegistry.registerTask(new MaidBridgeTaskRegistry.TaskSpec(
            "restaurant_chef",
            CHEF_TASK_UID,
            MaidBridgeTaskRegistry.CompletionKind.WORK_UNTIL_IDLE,
            160,
            false,
            (maid, area) -> hasChefPendingWork(maid)
        ));
        MaidBridgeTaskRegistry.registerTask(new MaidBridgeTaskRegistry.TaskSpec(
            "restaurant_waiter",
            WAITER_TASK_UID,
            MaidBridgeTaskRegistry.CompletionKind.WORK_UNTIL_IDLE,
            160,
            false,
            (maid, area) -> hasWaiterPendingWork(maid)
        ));
        BiocomputerMaidBridge.LOGGER.info("Registered Maid Restaurant (maid_restaurant) soft-compat tasks: chef & waiter (reflectionReady={}).", reflectionAvailable);
    }

    private static void ensureReflection() {
        if (reflectionInitialized) return;
        synchronized (MaidRestaurantCompat.class) {
            if (reflectionInitialized) return;
            try {
                Class<?> chefSchedCls = Class.forName("com.mastermarisa.maid_restaurant.maid.ChefScheduler");
                Class<?> waiterSchedCls = Class.forName("com.mastermarisa.maid_restaurant.maid.WaiterScheduler");
                Class<?> keyCls = Class.forName("com.mastermarisa.maid_restaurant.data.restaurant.RestaurantKey");
                Class<?> cookingBusCls = Class.forName("com.mastermarisa.maid_restaurant.core.request.CookingRequestBus");
                Class<?> servingBusCls = Class.forName("com.mastermarisa.maid_restaurant.core.request.ServingRequestBus");
                Class<?> requestBusCls = Class.forName("com.mastermarisa.maid_restaurant.core.request.RequestBus");
                Class<?> requestPoolCls = Class.forName("com.mastermarisa.maid_restaurant.core.request.RequestPool");
                Class<?> registryCls = Class.forName("com.mastermarisa.maid_restaurant.data.restaurant.RestaurantRegistry");
                Class<?> entryCls = Class.forName("com.mastermarisa.maid_restaurant.data.restaurant.RestaurantRegistry$Entry");

                chefGetRestaurantKey = chefSchedCls.getMethod("getRestaurantKey", EntityMaid.class);
                waiterGetRestaurantKey = waiterSchedCls.getMethod("getRestaurantKey", EntityMaid.class);
                restaurantKeyIsEmpty = keyCls.getMethod("isEmpty");
                restaurantKeyUuid = keyCls.getMethod("uuid");

                cookingBusGetInstance = cookingBusCls.getMethod("getInstance", ServerLevel.class);
                servingBusGetInstance = servingBusCls.getMethod("getInstance", ServerLevel.class);
                requestBusPool = requestBusCls.getMethod("pool", UUID.class);
                requestBusGetClaimed = requestBusCls.getMethod("getClaimed", UUID.class, EntityMaid.class);
                requestPoolIsEmpty = requestPoolCls.getMethod("isEmpty");
                requestPoolGetEntries = requestPoolCls.getMethod("getEntries");

                registryGet = registryCls.getMethod("get", MinecraftServer.class);
                registryFindByName = registryCls.getMethod("findByName", UUID.class, String.class);
                registryList = registryCls.getMethod("list", UUID.class);
                registryEntryUuid = entryCls.getMethod("uuid");

                reflectionAvailable = true;
            } catch (Throwable ex) {
                reflectionAvailable = false;
                BiocomputerMaidBridge.LOGGER.warn("Maid Restaurant is installed, but optional reflection hooks failed (falling back to basic task dispatch): {}", ex.getMessage());
            } finally {
                reflectionInitialized = true;
            }
        }
    }

    private static boolean hasChefPendingWork(EntityMaid maid) {
        if (!(maid.level() instanceof ServerLevel sl)) return false;
        ensureReflection();
        if (!reflectionAvailable) return false;
        try {
            Object key = chefGetRestaurantKey.invoke(null, maid);
            if (key == null || Boolean.TRUE.equals(restaurantKeyIsEmpty.invoke(key))) return false;
            UUID restUuid = (UUID) restaurantKeyUuid.invoke(key);
            if (restUuid == null) return false;
            Object bus = cookingBusGetInstance.invoke(null, sl);
            if (bus == null) return false;
            if (requestBusGetClaimed.invoke(bus, restUuid, maid) != null) return true;
            Object pool = requestBusPool.invoke(bus, restUuid);
            return pool != null && !Boolean.TRUE.equals(requestPoolIsEmpty.invoke(pool));
        } catch (Throwable ex) {
            return false;
        }
    }

    private static boolean hasWaiterPendingWork(EntityMaid maid) {
        if (!(maid.level() instanceof ServerLevel sl)) return false;
        ensureReflection();
        if (!reflectionAvailable) return false;
        try {
            Object key = waiterGetRestaurantKey.invoke(null, maid);
            if (key == null || Boolean.TRUE.equals(restaurantKeyIsEmpty.invoke(key))) return false;
            UUID restUuid = (UUID) restaurantKeyUuid.invoke(key);
            if (restUuid == null) return false;
            Object bus = servingBusGetInstance.invoke(null, sl);
            if (bus == null) return false;
            if (requestBusGetClaimed.invoke(bus, restUuid, maid) != null) return true;
            Object pool = requestBusPool.invoke(bus, restUuid);
            return pool != null && !Boolean.TRUE.equals(requestPoolIsEmpty.invoke(pool));
        } catch (Throwable ex) {
            return false;
        }
    }

    /**
     * 查询女仆餐厅待处理订单数量（支持 all / cooking / serving）。
     * 未安装 maid_restaurant 或找不到餐厅时安全返回 0。
     */
    public static int countPendingOrders(ServerLevel level, @Nullable UUID operatorUuid, String restaurantName, String kind) {
        if (!isLoaded()) return 0;
        ensureReflection();
        if (!reflectionAvailable) return 0;
        try {
            Object registry = registryGet.invoke(null, level.getServer());
            if (registry == null) return 0;

            Set<UUID> targetRestaurants = new LinkedHashSet<>();
            String trimmedName = restaurantName == null ? "" : restaurantName.trim();

            if (operatorUuid != null) {
                if (!trimmedName.isEmpty()) {
                    Object entry = registryFindByName.invoke(registry, operatorUuid, trimmedName);
                    if (entry != null) {
                        UUID u = (UUID) registryEntryUuid.invoke(entry);
                        if (u != null) targetRestaurants.add(u);
                    }
                } else {
                    Object listObj = registryList.invoke(registry, operatorUuid);
                    if (listObj instanceof Collection<?> col) {
                        for (Object entry : col) {
                            if (entry == null) continue;
                            UUID u = (UUID) registryEntryUuid.invoke(entry);
                            if (u != null) targetRestaurants.add(u);
                        }
                    }
                }
            }

            // 若操作者未直接命中，遍历在线玩家名下餐厅按名字兜底查找
            if (targetRestaurants.isEmpty() && !trimmedName.isEmpty()) {
                for (var sp : level.getServer().getPlayerList().getPlayers()) {
                    Object entry = registryFindByName.invoke(registry, sp.getUUID(), trimmedName);
                    if (entry != null) {
                        UUID u = (UUID) registryEntryUuid.invoke(entry);
                        if (u != null) targetRestaurants.add(u);
                    }
                }
            }

            if (targetRestaurants.isEmpty()) return 0;

            boolean countCooking = !"serving".equalsIgnoreCase(kind);
            boolean countServing = !"cooking".equalsIgnoreCase(kind);
            int total = 0;

            Object cookingBus = countCooking ? cookingBusGetInstance.invoke(null, level) : null;
            Object servingBus = countServing ? servingBusGetInstance.invoke(null, level) : null;

            for (UUID restId : targetRestaurants) {
                if (cookingBus != null) {
                    total += poolSize(cookingBus, restId);
                }
                if (servingBus != null) {
                    total += poolSize(servingBus, restId);
                }
            }
            return total;
        } catch (Throwable ex) {
            return 0;
        }
    }

    private static int poolSize(Object bus, UUID restId) {
        try {
            Object pool = requestBusPool.invoke(bus, restId);
            if (pool == null) return 0;
            Object entries = requestPoolGetEntries.invoke(pool);
            if (entries instanceof List<?> list) {
                return list.size();
            }
            return Boolean.TRUE.equals(requestPoolIsEmpty.invoke(pool)) ? 0 : 1;
        } catch (Throwable ex) {
            return 0;
        }
    }
}
