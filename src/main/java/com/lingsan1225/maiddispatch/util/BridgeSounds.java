package com.lingsan1225.maiddispatch.util;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;

/**
 * 模组统一交互提示音工具（端侧安全，不引用客户端专用类）：
 * - 成功提示音：原版音符盒「竖琴（Harp）」最高纯正 G（音阶 13 / G4，pitch = 2^(1/12) ≈ 1.059463）
 * - 拒绝/失败提示音：原版音符盒「贝斯（Bass）」最低 G（音阶 1 / G3，pitch = 2^(-11/12) ≈ 0.529732）
 * - 个人单播提示音：仅向指定 ServerPlayer 发送 ClientboundSoundPacket，联机时不干扰周围玩家。
 */
public final class BridgeSounds {
    /** 音符盒贝斯最低 G（note = 1, G3） */
    public static final float PITCH_BASS_LOW_G = 0.529732F;
    /** 音符盒竖琴最高纯正 G（note = 13, G4；原版音符盒上限为 F#5=24） */
    public static final float PITCH_HARP_HIGH_G = 1.059463F;

    private BridgeSounds() {}

    public static void playPersonal(ServerPlayer player, Holder<SoundEvent> sound, SoundSource source, float volume, float pitch) {
        if (player == null || player.connection == null || sound == null) return;
        player.connection.send(new ClientboundSoundPacket(
            sound,
            source,
            player.getX(),
            player.getY(),
            player.getZ(),
            volume,
            pitch,
            player.getRandom().nextLong()
        ));
    }

    public static void playPersonal(ServerPlayer player, SoundEvent sound, SoundSource source, float volume, float pitch) {
        if (player == null || sound == null) return;
        playPersonal(player, BuiltInRegistries.SOUND_EVENT.wrapAsHolder(sound), source, volume, pitch);
    }

    public static void playSuccess(ServerPlayer player) {
        playPersonal(player, SoundEvents.NOTE_BLOCK_HARP, SoundSource.PLAYERS, 0.9F, PITCH_HARP_HIGH_G);
    }

    public static void playFail(ServerPlayer player) {
        playPersonal(player, SoundEvents.NOTE_BLOCK_BASS, SoundSource.PLAYERS, 0.9F, PITCH_BASS_LOW_G);
    }

    public static void playSuccess(Level level, BlockPos pos) {
        level.playSound(null, pos, SoundEvents.NOTE_BLOCK_HARP.value(), SoundSource.PLAYERS, 0.9F, PITCH_HARP_HIGH_G);
    }

    public static void playFail(Level level, BlockPos pos) {
        level.playSound(null, pos, SoundEvents.NOTE_BLOCK_BASS.value(), SoundSource.PLAYERS, 0.9F, PITCH_BASS_LOW_G);
    }

    public static void playClientNotify(Player player, boolean isError) {
        if (player == null) return;
        player.playNotifySound(
            isError ? SoundEvents.NOTE_BLOCK_BASS.value() : SoundEvents.NOTE_BLOCK_HARP.value(),
            SoundSource.PLAYERS,
            0.9F,
            isError ? PITCH_BASS_LOW_G : PITCH_HARP_HIGH_G
        );
    }
}
