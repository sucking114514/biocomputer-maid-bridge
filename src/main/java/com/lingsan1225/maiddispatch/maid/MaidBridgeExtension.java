package com.lingsan1225.maiddispatch.maid;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.data.MaidTerminalData;
import com.github.tartaricacid.touhoulittlemaid.api.ILittleMaid;
import com.github.tartaricacid.touhoulittlemaid.api.LittleMaidExtension;
import com.github.tartaricacid.touhoulittlemaid.api.entity.data.TaskDataKey;
import com.github.tartaricacid.touhoulittlemaid.entity.data.TaskDataRegister;
import com.github.tartaricacid.touhoulittlemaid.entity.task.TaskManager;
import net.minecraft.resources.ResourceLocation;

/**
 * 车万女仆官方扩展插件入口：
 * 注册「能工智人终端」独立任务模式，以及每只女仆持久化的终端绑定/派单 TaskDataKey。
 */
@LittleMaidExtension
public class MaidBridgeExtension implements ILittleMaid {
    public static final ResourceLocation TERMINAL_TASK_UID =
        ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "biocomputer_terminal");
    public static final ResourceLocation TERMINAL_DATA_ID =
        ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "terminal_data");

    public static TaskDataKey<MaidTerminalData> TERMINAL_DATA_KEY;

    @Override
    public void addMaidTask(TaskManager manager) {
        manager.add(new BiocomputerTerminalTask());
    }

    @Override
    public void registerTaskData(TaskDataRegister register) {
        TERMINAL_DATA_KEY = register.register(TERMINAL_DATA_ID, MaidTerminalData.CODEC);
    }
}
