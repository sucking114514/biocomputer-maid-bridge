package com.lingsan1225.maiddispatch.compat.sophisticated;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.neoforged.fml.ModList;
import net.neoforged.neoforge.items.IItemHandler;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 精妙存储（Sophisticated Storage）限类桶零硬依赖软兼容层。
 *
 * <p>精妙存储的 {@code LimitedBarrelBlockEntity} 在锁定状态下会禁止外部 {@code IItemHandler}
 * 向未记忆的空槽自动写入（{@code emptyInventorySlotsAcceptItems() == false}），而玩家前台右键存入
 * 走的是 {@code InventoryHandler.insertItemOnlyToSlot} 并在锁定状态下通过
 * {@code MemorySettingsCategory.selectSlot(slot)} 记忆当前槽位物品。
 *
 * <p>本类不引入任何 {@code net.p3pp3rf1y.*} 编译期依赖或客户端类；仅当目标方块实体为锁定状态的
 * {@code LimitedBarrelBlockEntity} 且常规 {@link IItemHandler#insertItem} 完全未接收时，
 * 才按玩家前台存入语义对空槽执行反射兜底并自动补记槽位记忆。
 */
public final class SophisticatedStorageCompat {
    public static final String MOD_ID = "sophisticatedstorage";

    private static final String LIMITED_BARREL_BE_CLASS =
        "net.p3pp3rf1y.sophisticatedstorage.block.LimitedBarrelBlockEntity";
    private static final String MEMORY_SETTINGS_CATEGORY_CLASS =
        "net.p3pp3rf1y.sophisticatedcore.settings.memory.MemorySettingsCategory";

    private static final Map<Class<?>, Boolean> LIMITED_BARREL_CLASS_CACHE = new ConcurrentHashMap<>();
    private static final Object REFLECTION_LOCK = new Object();
    private static volatile boolean reflectionResolved = false;
    @Nullable
    private static volatile ReflectionHandles cachedHandles = null;
    private static volatile boolean loggedRuntimeFallbackWarning = false;

    private SophisticatedStorageCompat() {}

    public static boolean isLoaded() {
        ModList modList = ModList.get();
        return modList != null && modList.isLoaded(MOD_ID);
    }

    /**
     * 若目标方块实体为精妙存储限类桶且反射句柄可用，则为其 {@link IItemHandler} 包装一层
     * 锁定空槽兼容兜底；否则原样返回 {@code handler}。
     */
    @Nullable
    public static IItemHandler wrapItemHandler(@Nullable BlockEntity be, @Nullable IItemHandler handler) {
        if (be == null || handler == null) {
            return handler;
        }
        if (handler instanceof LimitedBarrelItemHandlerWrapper) {
            return handler;
        }
        if (!isLoaded() || !isLimitedBarrelBlockEntity(be)) {
            return handler;
        }
        ReflectionHandles handles = getOrResolveHandles(be.getClass());
        if (handles == null) {
            return handler;
        }
        return new LimitedBarrelItemHandlerWrapper(be, handler, handles);
    }

    private static boolean isLimitedBarrelBlockEntity(BlockEntity be) {
        return LIMITED_BARREL_CLASS_CACHE.computeIfAbsent(
            be.getClass(),
            SophisticatedStorageCompat::matchesLimitedBarrelHierarchy
        );
    }

    private static boolean matchesLimitedBarrelHierarchy(Class<?> clazz) {
        for (Class<?> cur = clazz; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            if (LIMITED_BARREL_BE_CLASS.equals(cur.getName())) {
                return true;
            }
        }
        return false;
    }

    @Nullable
    private static ReflectionHandles getOrResolveHandles(Class<?> barrelClass) {
        if (reflectionResolved) {
            return cachedHandles;
        }
        synchronized (REFLECTION_LOCK) {
            if (reflectionResolved) {
                return cachedHandles;
            }
            try {
                ClassLoader loader = barrelClass.getClassLoader();
                if (loader == null) {
                    loader = SophisticatedStorageCompat.class.getClassLoader();
                }
                Method isLockedMethod = barrelClass.getMethod("isLocked");
                Method getStorageWrapperMethod = barrelClass.getMethod("getStorageWrapper");
                Class<?> storageWrapperType = getStorageWrapperMethod.getReturnType();
                Method getInventoryHandlerMethod = storageWrapperType.getMethod("getInventoryHandler");
                Method getSettingsHandlerMethod = storageWrapperType.getMethod("getSettingsHandler");
                Class<?> inventoryHandlerType = getInventoryHandlerMethod.getReturnType();
                Method isItemValidMethod = inventoryHandlerType.getMethod("isItemValid", int.class, ItemStack.class);
                Method insertItemOnlyToSlotMethod = inventoryHandlerType.getMethod(
                    "insertItemOnlyToSlot",
                    int.class,
                    ItemStack.class,
                    boolean.class
                );
                Class<?> settingsHandlerType = getSettingsHandlerMethod.getReturnType();
                Method getTypeCategoryMethod = settingsHandlerType.getMethod("getTypeCategory", Class.class);
                Class<?> memorySettingsCategoryClass = Class.forName(MEMORY_SETTINGS_CATEGORY_CLASS, false, loader);
                Method selectSlotMethod = memorySettingsCategoryClass.getMethod("selectSlot", int.class);

                cachedHandles = new ReflectionHandles(
                    isLockedMethod,
                    getStorageWrapperMethod,
                    getInventoryHandlerMethod,
                    getSettingsHandlerMethod,
                    isItemValidMethod,
                    insertItemOnlyToSlotMethod,
                    getTypeCategoryMethod,
                    memorySettingsCategoryClass,
                    selectSlotMethod
                );
            } catch (Throwable t) {
                cachedHandles = null;
                BiocomputerMaidBridge.LOGGER.warn(
                    "Failed to initialize Sophisticated Storage limited barrel compatibility reflection; falling back to default IItemHandler: {}",
                    t.toString()
                );
            } finally {
                reflectionResolved = true;
            }
            return cachedHandles;
        }
    }

    private record ReflectionHandles(
        Method isLocked,
        Method getStorageWrapper,
        Method getInventoryHandler,
        Method getSettingsHandler,
        Method isItemValid,
        Method insertItemOnlyToSlot,
        Method getTypeCategory,
        Class<?> memorySettingsCategoryClass,
        Method selectSlot
    ) {}

    private static final class LimitedBarrelItemHandlerWrapper implements IItemHandler {
        private final BlockEntity blockEntity;
        private final IItemHandler delegate;
        private final ReflectionHandles handles;

        private LimitedBarrelItemHandlerWrapper(
            BlockEntity blockEntity,
            IItemHandler delegate,
            ReflectionHandles handles
        ) {
            this.blockEntity = blockEntity;
            this.delegate = delegate;
            this.handles = handles;
        }

        @Override
        public int getSlots() {
            return delegate.getSlots();
        }

        @Override
        public ItemStack getStackInSlot(int slot) {
            return delegate.getStackInSlot(slot);
        }

        @Override
        public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
            ItemStack remainder = delegate.insertItem(slot, stack, simulate);
            if (stack.isEmpty() || remainder.getCount() != stack.getCount()) {
                return remainder;
            }
            return tryInsertIntoLockedEmptySlot(slot, stack, simulate, remainder);
        }

        @Override
        public ItemStack extractItem(int slot, int amount, boolean simulate) {
            return delegate.extractItem(slot, amount, simulate);
        }

        @Override
        public int getSlotLimit(int slot) {
            return delegate.getSlotLimit(slot);
        }

        @Override
        public boolean isItemValid(int slot, ItemStack stack) {
            return delegate.isItemValid(slot, stack);
        }

        private ItemStack tryInsertIntoLockedEmptySlot(
            int slot,
            ItemStack stack,
            boolean simulate,
            ItemStack originalRemainder
        ) {
            if (blockEntity.isRemoved() || slot < 0 || slot >= delegate.getSlots()) {
                return originalRemainder;
            }
            if (!delegate.getStackInSlot(slot).isEmpty()) {
                return originalRemainder;
            }
            // 保留外部过滤升级与既有槽位记忆限制，避免绕过输入过滤或破坏限类隔离
            if (!delegate.isItemValid(slot, stack)) {
                return originalRemainder;
            }

            Object storageWrapper;
            ItemStack fallbackRemainder;
            try {
                Object lockedObj = handles.isLocked().invoke(blockEntity);
                if (!(lockedObj instanceof Boolean locked) || !locked) {
                    return originalRemainder;
                }
                storageWrapper = handles.getStorageWrapper().invoke(blockEntity);
                if (storageWrapper == null) {
                    return originalRemainder;
                }
                Object inventoryHandler = handles.getInventoryHandler().invoke(storageWrapper);
                if (inventoryHandler == null) {
                    return originalRemainder;
                }
                Object validObj = handles.isItemValid().invoke(inventoryHandler, slot, stack);
                if (!(validObj instanceof Boolean valid) || !valid) {
                    return originalRemainder;
                }
                Object resultObj = handles.insertItemOnlyToSlot().invoke(inventoryHandler, slot, stack, simulate);
                if (!(resultObj instanceof ItemStack resultStack)) {
                    return originalRemainder;
                }
                fallbackRemainder = resultStack;
            } catch (Throwable t) {
                logRuntimeWarningOnce(t);
                return originalRemainder;
            }

            if (!simulate && fallbackRemainder.getCount() < stack.getCount()) {
                memorizeSlotSafely(storageWrapper, slot);
            }
            return fallbackRemainder;
        }

        private void memorizeSlotSafely(Object storageWrapper, int slot) {
            try {
                Object settingsHandler = handles.getSettingsHandler().invoke(storageWrapper);
                if (settingsHandler == null) {
                    return;
                }
                Object memoryCategory = handles.getTypeCategory().invoke(
                    settingsHandler,
                    handles.memorySettingsCategoryClass()
                );
                if (memoryCategory != null) {
                    handles.selectSlot().invoke(memoryCategory, slot);
                }
            } catch (Throwable t) {
                logRuntimeWarningOnce(t);
            }
        }

        private static void logRuntimeWarningOnce(Throwable t) {
            if (!loggedRuntimeFallbackWarning) {
                loggedRuntimeFallbackWarning = true;
                BiocomputerMaidBridge.LOGGER.warn(
                    "Sophisticated Storage limited barrel compatibility fallback failed; reverting to default handler behavior: {}",
                    t.toString()
                );
            }
        }
    }
}
