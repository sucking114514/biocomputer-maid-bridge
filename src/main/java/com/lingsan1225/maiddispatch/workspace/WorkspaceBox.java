package com.lingsan1225.maiddispatch.workspace;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.ChunkPos;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * 强力胶式「女仆工作区」单个规范化不可变长方体（闭区间 [min, max]）。
 * 支持 NBT 序列化、点包含判定、体积/距站距离校验、覆盖区块枚举，以及多盒精确 3D 并集体积计算。
 */
public record WorkspaceBox(BlockPos min, BlockPos max) {
    public static final int MAX_BOXES_PER_STATION = 16;
    public static final long MAX_TOTAL_UNION_VOLUME = 65_536L;
    public static final int MAX_DISTANCE_FROM_STATION = 64;

    public WorkspaceBox {
        int minX = Math.min(min.getX(), max.getX());
        int minY = Math.min(min.getY(), max.getY());
        int minZ = Math.min(min.getZ(), max.getZ());
        int maxX = Math.max(min.getX(), max.getX());
        int maxY = Math.max(min.getY(), max.getY());
        int maxZ = Math.max(min.getZ(), max.getZ());
        min = new BlockPos(minX, minY, minZ);
        max = new BlockPos(maxX, maxY, maxZ);
    }

    public static WorkspaceBox of(BlockPos posA, BlockPos posB) {
        return new WorkspaceBox(posA, posB);
    }

    public int sizeX() {
        return max.getX() - min.getX() + 1;
    }

    public int sizeY() {
        return max.getY() - min.getY() + 1;
    }

    public int sizeZ() {
        return max.getZ() - min.getZ() + 1;
    }

    public long volume() {
        return (long) sizeX() * sizeY() * sizeZ();
    }

    public boolean contains(BlockPos pos) {
        return contains(pos.getX(), pos.getY(), pos.getZ());
    }

    public boolean contains(int x, int y, int z) {
        return x >= min.getX() && x <= max.getX()
            && y >= min.getY() && y <= max.getY()
            && z >= min.getZ() && z <= max.getZ();
    }

    public boolean intersects(WorkspaceBox other) {
        return this.min.getX() <= other.max.getX() && this.max.getX() >= other.min.getX()
            && this.min.getY() <= other.max.getY() && this.max.getY() >= other.min.getY()
            && this.min.getZ() <= other.max.getZ() && this.max.getZ() >= other.min.getZ();
    }

    /**
     * 计算长方体到给定坐标的最近点欧氏距离平方。
     */
    public double minDistanceSqTo(BlockPos origin) {
        long dx = axisGap(origin.getX(), min.getX(), max.getX());
        long dy = axisGap(origin.getY(), min.getY(), max.getY());
        long dz = axisGap(origin.getZ(), min.getZ(), max.getZ());
        return (double) (dx * dx + dy * dy + dz * dz);
    }

    /**
     * 计算长方体最远角点到给定坐标的欧氏距离平方。
     */
    public double maxCornerDistanceSqTo(BlockPos origin) {
        long dx = Math.max(Math.abs((long) min.getX() - origin.getX()), Math.abs((long) max.getX() - origin.getX()));
        long dy = Math.max(Math.abs((long) min.getY() - origin.getY()), Math.abs((long) max.getY() - origin.getY()));
        long dz = Math.max(Math.abs((long) min.getZ() - origin.getZ()), Math.abs((long) max.getZ() - origin.getZ()));
        return (double) (dx * dx + dy * dy + dz * dz);
    }

    /**
     * 校验整个长方体的所有角点均位于休息站 maxDistance 格半径以内，杜绝远距离拉长越权。
     */
    public boolean isWithinDistanceOf(BlockPos stationPos, int maxDistance) {
        if (maxDistance < 0) return false;
        long limitSq = (long) maxDistance * maxDistance;
        return maxCornerDistanceSqTo(stationPos) <= (double) limitSq;
    }

    public Set<ChunkPos> coveredChunks() {
        Set<ChunkPos> chunks = new LinkedHashSet<>();
        int minCx = min.getX() >> 4;
        int maxCx = max.getX() >> 4;
        int minCz = min.getZ() >> 4;
        int maxCz = max.getZ() >> 4;
        for (int cx = minCx; cx <= maxCx; cx++) {
            for (int cz = minCz; cz <= maxCz; cz++) {
                chunks.add(new ChunkPos(cx, cz));
            }
        }
        return chunks;
    }

    public CompoundTag toTag() {
        CompoundTag tag = new CompoundTag();
        tag.putLong("Min", min.asLong());
        tag.putLong("Max", max.asLong());
        return tag;
    }

    @Nullable
    public static WorkspaceBox fromTag(@Nullable CompoundTag tag) {
        if (tag == null || !tag.contains("Min") || !tag.contains("Max")) return null;
        return new WorkspaceBox(BlockPos.of(tag.getLong("Min")), BlockPos.of(tag.getLong("Max")));
    }

    public static boolean containsAny(Collection<WorkspaceBox> boxes, BlockPos pos) {
        return containsAny(boxes, pos.getX(), pos.getY(), pos.getZ());
    }

    public static boolean containsAny(Collection<WorkspaceBox> boxes, int x, int y, int z) {
        for (WorkspaceBox box : boxes) {
            if (box.contains(x, y, z)) return true;
        }
        return false;
    }

    public static Set<ChunkPos> collectCoveredChunks(Collection<WorkspaceBox> boxes) {
        Set<ChunkPos> chunks = new LinkedHashSet<>();
        for (WorkspaceBox box : boxes) {
            int minCx = box.min.getX() >> 4;
            int maxCx = box.max.getX() >> 4;
            int minCz = box.min.getZ() >> 4;
            int maxCz = box.max.getZ() >> 4;
            for (int cx = minCx; cx <= maxCx; cx++) {
                for (int cz = minCz; cz <= maxCz; cz++) {
                    chunks.add(new ChunkPos(cx, cz));
                }
            }
        }
        return chunks;
    }

    /**
     * 通过 3D 坐标离散化精确计算多个（可重叠）长方体的总并集体积（格数）。
     * 单站上限 16 个盒子时，三轴离散网格最多 31^3 ≈ 29,791 个单元，微秒级即可得出精确解。
     */
    public static long computeUnionVolume(List<WorkspaceBox> boxes) {
        if (boxes == null || boxes.isEmpty()) return 0L;
        if (boxes.size() == 1) return boxes.getFirst().volume();

        TreeSet<Integer> xSet = new TreeSet<>();
        TreeSet<Integer> ySet = new TreeSet<>();
        TreeSet<Integer> zSet = new TreeSet<>();
        for (WorkspaceBox b : boxes) {
            xSet.add(b.min.getX());
            xSet.add(b.max.getX() + 1);
            ySet.add(b.min.getY());
            ySet.add(b.max.getY() + 1);
            zSet.add(b.min.getZ());
            zSet.add(b.max.getZ() + 1);
        }

        int[] xs = toIntArray(xSet);
        int[] ys = toIntArray(ySet);
        int[] zs = toIntArray(zSet);
        List<WorkspaceBox> list = new ArrayList<>(boxes);

        long total = 0L;
        for (int ix = 0; ix < xs.length - 1; ix++) {
            int x0 = xs[ix];
            long dx = (long) xs[ix + 1] - x0;
            for (int iy = 0; iy < ys.length - 1; iy++) {
                int y0 = ys[iy];
                long dxdy = dx * ((long) ys[iy + 1] - y0);
                for (int iz = 0; iz < zs.length - 1; iz++) {
                    int z0 = zs[iz];
                    if (containsAny(list, x0, y0, z0)) {
                        total += dxdy * ((long) zs[iz + 1] - z0);
                    }
                }
            }
        }
        return total;
    }

    private static long axisGap(int p, int lo, int hi) {
        if (p < lo) return (long) lo - p;
        if (p > hi) return (long) p - hi;
        return 0L;
    }

    private static int[] toIntArray(TreeSet<Integer> set) {
        int[] arr = new int[set.size()];
        int i = 0;
        for (Integer v : set) {
            arr[i++] = v;
        }
        return arr;
    }
}
