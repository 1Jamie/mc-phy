package com.mcphy.physics;

import com.mcphy.block.PhysicsHelmBlock;
import com.mcphy.network.ModPayloads;
import net.minecraft.world.level.block.BasePressurePlateBlock;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.BaseTorchBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.CarpetBlock;
import net.minecraft.world.level.block.DiodeBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.EndRodBlock;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.IronBarsBlock;
import net.minecraft.world.level.block.LadderBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.LightningRodBlock;
import net.minecraft.world.level.block.SignBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Computes dry interior hull pockets (both 3D-enclosed cabins and open-top hulls
 * horizontally enclosed above a solid floor) split into contiguous vertical DrySpans
 * so multi-deck hulls mask each deck independently.
 */
public final class HullPocketHelper {
	private HullPocketHelper() {
	}

	public record DryColumn(int lx, int lz, int minDryY, int maxDryY) {
	}

	public record Result(Set<Long> dryCells, List<DryColumn> dryColumns) {
		public static final Result EMPTY = new Result(Set.of(), List.of());
	}

	public static Result compute(List<ModPayloads.VoxelEntry> voxels) {
		if (voxels.isEmpty()) {
			return Result.EMPTY;
		}
		int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
		int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
		int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
		Set<Long> solid = new HashSet<>();

		for (ModPayloads.VoxelEntry v : voxels) {
			if ((v.flags() & PhysicsHelmBlock.FLAG_SOLID) == 0) {
				continue;
			}
			BlockState bs = Block.stateById(v.blockStateId());
			if (isNonSealantFixture(bs)) {
				continue;
			}
			minX = Math.min(minX, v.lx());
			maxX = Math.max(maxX, v.lx());
			minY = Math.min(minY, v.ly());
			maxY = Math.max(maxY, v.ly());
			minZ = Math.min(minZ, v.lz());
			maxZ = Math.max(maxZ, v.lz());
			solid.add(packPos(v.lx(), v.ly(), v.lz()));
		}
		if (solid.isEmpty()) {
			return Result.EMPTY;
		}

		int pMinX = minX - 1, pMaxX = maxX + 1;
		int pMinZ = minZ - 1, pMaxZ = maxZ + 1;
		Set<Long> dryCells = new HashSet<>();
		Map<Long, List<Integer>> ysByCol = new HashMap<>();

		Set<Long> pocket = new HashSet<>();
		for (int y = minY; y <= maxY; y++) {
			Set<Long> exteriorXZ = new HashSet<>();
			ArrayDeque<long[]> q = new ArrayDeque<>();
			exteriorXZ.add(packXZ(pMinX, pMinZ));
			q.add(new long[]{pMinX, pMinZ});

			while (!q.isEmpty()) {
				long[] cur = q.poll();
				int cx = (int) cur[0];
				int cz = (int) cur[1];
				int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
				for (int[] d : dirs) {
					int nx = cx + d[0];
					int nz = cz + d[1];
					if (nx < pMinX || nx > pMaxX || nz < pMinZ || nz > pMaxZ) {
						continue;
					}
					long key = packXZ(nx, nz);
					if (exteriorXZ.contains(key) || solid.contains(packPos(nx, y, nz))) {
						continue;
					}
					exteriorXZ.add(key);
					q.add(new long[]{nx, nz});
				}
			}

			for (int x = minX; x <= maxX; x++) {
				for (int z = minZ; z <= maxZ; z++) {
					if (solid.contains(packPos(x, y, z)) || exteriorXZ.contains(packXZ(x, z))) {
						continue;
					}
					boolean hasFloor = false;
					for (int yy = minY; yy < y; yy++) {
						if (solid.contains(packPos(x, yy, z))) {
							hasFloor = true;
							break;
						}
					}
					if (hasFloor) {
						pocket.add(packPos(x, y, z));
					}
				}
			}
		}

		// Diving-bell 3D BFS from padded top/side exterior moving only DOWN (-Y) and HORIZONTALLY (+-X, +-Z).
		// Any non-solid cell not reached cannot leak air upward or sideways, so it stays dry (diving bell).
		int pMinY = minY - 1, pMaxY = maxY + 1;
		int bSx = pMaxX - pMinX + 1;
		int bSy = pMaxY - pMinY + 1;
		int bSz = pMaxZ - pMinZ + 1;
		boolean[] bellExt = new boolean[bSx * bSy * bSz];
		ArrayDeque<Integer> bq = new ArrayDeque<>();
		int topStartIdx = ((bSy - 1) * bSx + 0) * bSz + 0;
		bellExt[topStartIdx] = true;
		bq.add(topStartIdx);
		while (!bq.isEmpty()) {
			int cur = bq.poll();
			int cz = cur % bSz;
			int rem = cur / bSz;
			int cx = rem % bSx;
			int cy = rem / bSx;
			int[][] bDirs = {{-1, 0, 0}, {1, 0, 0}, {0, -1, 0}, {0, 0, -1}, {0, 0, 1}};
			for (int[] d : bDirs) {
				int nx = cx + d[0], ny = cy + d[1], nz = cz + d[2];
				if (nx < 0 || nx >= bSx || ny < 0 || ny >= bSy || nz < 0 || nz >= bSz) {
					continue;
				}
				int nIdx = (ny * bSx + nx) * bSz + nz;
				if (!bellExt[nIdx] && !solid.contains(packPos(pMinX + nx, pMinY + ny, pMinZ + nz))) {
					bellExt[nIdx] = true;
					bq.add(nIdx);
				}
			}
		}

		// Mirror Rust HullGrid: propagate pocket membership downward under intact upper
		// rims/decks so a side-wall breach keeps minDryY at the floor instead of snapping up,
		// AND upward under an intact ceiling so breaking an upper wall plank keeps the cabin
		// height, camera fog, waterfall breach sheet, and compartment capacity stable.
		for (int x = minX; x <= maxX; x++) {
			for (int z = minZ; z <= maxZ; z++) {
				boolean enclosedAbove = false;
				for (int y = maxY; y >= minY; y--) {
					long pos = packPos(x, y, z);
					if (solid.contains(pos)) {
						enclosedAbove = false;
					} else {
						int bIdx = ((y - pMinY) * bSx + (x - pMinX)) * bSz + (z - pMinZ);
						if (!bellExt[bIdx]) {
							pocket.add(pos);
						}
						if (pocket.contains(pos)) {
							enclosedAbove = true;
						} else if (enclosedAbove) {
							pocket.add(pos);
						}
					}
				}
				// Upward pass for roofed cabin columns: if a column has a pocket cell below and
				// a solid ceiling above, keep the upper breached slice in the cabin pocket.
				boolean hasCeiling = false;
				int ceilingY = minY - 1;
				for (int y = maxY; y >= minY; y--) {
					if (solid.contains(packPos(x, y, z))) {
						hasCeiling = true;
						ceilingY = y;
						break;
					}
				}
				if (hasCeiling) {
					boolean pocketBelow = false;
					for (int y = minY; y < ceilingY; y++) {
						long pos = packPos(x, y, z);
						if (solid.contains(pos)) {
							pocketBelow = false;
						} else if (pocket.contains(pos)) {
							pocketBelow = true;
						} else if (pocketBelow) {
							pocket.add(pos);
						}
					}
				}
			}
		}

		for (long pos : pocket) {
			dryCells.add(pos);
			int x = (int) ((pos >> 40) & 0xFFFFF);
			if ((x & 0x80000) != 0) x |= 0xFFF00000;
			int y = (int) ((pos >> 20) & 0xFFFFF);
			if ((y & 0x80000) != 0) y |= 0xFFF00000;
			int z = (int) (pos & 0xFFFFF);
			if ((z & 0x80000) != 0) z |= 0xFFF00000;
			ysByCol.computeIfAbsent(packXZ(x, z), k -> new ArrayList<>()).add(y);
		}

		if (ysByCol.isEmpty()) {
			return Result.EMPTY;
		}
		List<DryColumn> spans = new ArrayList<>();
		for (Map.Entry<Long, List<Integer>> e : ysByCol.entrySet()) {
			int x = (int) (e.getKey() >> 32);
			int z = (int) (long) e.getKey();
			List<Integer> ys = e.getValue();
			Collections.sort(ys);
			int runStart = ys.get(0);
			int runPrev = runStart;
			for (int i = 1; i < ys.size(); i++) {
				int y = ys.get(i);
				if (y == runPrev + 1) {
					runPrev = y;
				} else {
					spans.add(new DryColumn(x, z, runStart, runPrev));
					runStart = y;
					runPrev = y;
				}
			}
			spans.add(new DryColumn(x, z, runStart, runPrev));
		}
		return new Result(dryCells, spans);
	}

	private static boolean isNonSealantFixture(BlockState state) {
		Block b = state.getBlock();
		return b instanceof LadderBlock
			|| (b instanceof TrapDoorBlock && state.getValue(TrapDoorBlock.OPEN))
			|| (b instanceof DoorBlock && state.getValue(DoorBlock.OPEN))
			|| b instanceof FenceGateBlock
			|| b instanceof FenceBlock
			|| b instanceof BaseTorchBlock
			|| b instanceof LeverBlock
			|| b instanceof ButtonBlock
			|| b instanceof DiodeBlock
			|| b instanceof BasePressurePlateBlock
			|| b instanceof CarpetBlock
			|| b instanceof SignBlock
			|| b instanceof BaseRailBlock
			|| b instanceof IronBarsBlock
			|| b instanceof EndRodBlock
			|| b instanceof LightningRodBlock;
	}

	public static long packPos(int x, int y, int z) {
		return (((long) x & 0xFFFFF) << 40) | (((long) y & 0xFFFFF) << 20) | ((long) z & 0xFFFFF);
	}

	public static long packXZ(int x, int z) {
		return ((long) x << 32) | (z & 0xFFFFFFFFL);
	}
}
