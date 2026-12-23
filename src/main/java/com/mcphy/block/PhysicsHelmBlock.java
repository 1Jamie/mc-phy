package com.mcphy.block;

import com.mcphy.entity.PhysicsVesselEntity;
import com.mcphy.ffi.PhysicsNative;
import com.mcphy.network.ModPayloads;
import com.mcphy.physics.HullPocketHelper;
import com.mcphy.sim.PhysicsWorldManager;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.BasePressurePlateBlock;
import net.minecraft.world.level.block.BaseTorchBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.ComparatorBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.LecternBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.LightningRodBlock;
import net.minecraft.world.level.block.PressurePlateBlock;
import net.minecraft.world.level.block.RedstoneLampBlock;
import net.minecraft.world.level.block.RedstoneTorchBlock;
import net.minecraft.world.level.block.RepeaterBlock;
import net.minecraft.world.level.block.TorchBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.WeightedPressurePlateBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.RedstoneSide;
import net.minecraft.world.phys.BlockHitResult;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class PhysicsHelmBlock extends Block {
	public static final int MAX_VOXELS = 4096;
	public static final int MAX_RADIUS = 24;

	public static final int FLAG_SOLID = 1;
	public static final int FLAG_HELM = 1 << 1;
	public static final int FLAG_ANCHOR = 1 << 2;
	public static final int FLAG_SAIL = 1 << 3;
	public static final int FLAG_BALLAST = 1 << 4;
	public static final int FLAG_POWER_ACTIVE = 1 << 5;
	public static final int FLAG_PROP = 1 << 6;
	public static final int FLAG_RUDDER = 1 << 7;
	public static final int FLAG_EXHAUST_OPPOSITE = 1 << 13;
	public static final int FLAG_AIR_PROP = 1 << 14;
	public static final int FLAG_BALLOON = 1 << 15;
	public static final int FLAG_TRIM_BALLAST = 1 << 20;
	public static final int FLAG_ANCHOR_DEPLOYED = 1 << 25;
	public static final int FLAG_SHIP_ANCHOR = 1 << 26;
	public static final int WIRE_ATTACH_SHIFT = 27;
	public static final int FLAG_REDSTONE_TRIGGER = 1 << 30;
	/** Doorways and trapdoors always carry FLAG_PORTAL whether open or closed (bits 27..29 are WIRE_ATTACH_SHIFT). */
	public static final int FLAG_PORTAL = 1 << 31;
	/** Non-sealant fixtures (only interpreted when FLAG_TRIM_BALLAST is unset). */
	public static final int FLAG_NON_SEALANT = 1 << 24;

	public static final byte TIER_TIMBER = 0;
	public static final byte TIER_SOFT = 1;
	public static final byte TIER_MASONRY = 2;
	public static final byte TIER_ARMOR = 3;
	public static final int FLAG_BUMPER = 1 << 23;

	public static byte classifyMaterialTier(BlockState state) {
		if (state.is(ModBlocks.PHYSICS_HELM) || state.is(ModBlocks.BALLAST_BLOCK)
			|| state.is(Blocks.OBSIDIAN) || state.is(Blocks.CRYING_OBSIDIAN)
			|| state.is(Blocks.IRON_BLOCK) || state.is(Blocks.NETHERITE_BLOCK)
			|| state.is(Blocks.ANCIENT_DEBRIS) || state.is(Blocks.REINFORCED_DEEPSLATE)
			|| state.getBlock() instanceof net.minecraft.world.level.block.AnvilBlock) {
			return TIER_ARMOR;
		}
		if (state.is(ModBlocks.TRIM_BALLAST)
			|| state.is(BlockTags.BASE_STONE_OVERWORLD) || state.is(BlockTags.BASE_STONE_NETHER)
			|| state.is(BlockTags.STONE_BRICKS) || state.is(BlockTags.TERRACOTTA)
			|| state.is(Blocks.COBBLESTONE) || state.is(Blocks.MOSSY_COBBLESTONE)
			|| state.is(Blocks.BLACKSTONE) || state.is(Blocks.BASALT) || state.is(Blocks.SMOOTH_STONE)
			|| state.is(Blocks.SANDSTONE) || state.is(Blocks.RED_SANDSTONE) || state.is(Blocks.BRICKS)
			|| state.is(Blocks.PRISMARINE) || state.is(Blocks.END_STONE) || state.is(Blocks.END_STONE_BRICKS)
			|| state.is(Blocks.PACKED_ICE) || state.is(Blocks.BLUE_ICE)) {
			return TIER_MASONRY;
		}
		if (state.is(BlockTags.SAND) || state.is(BlockTags.DIRT) || state.is(BlockTags.SNOW)
			|| state.is(BlockTags.LEAVES) || state.is(Blocks.GRAVEL) || state.is(Blocks.CLAY)
			|| state.is(Blocks.MUD) || state.is(Blocks.SOUL_SAND) || state.is(Blocks.SOUL_SOIL)
			|| state.is(Blocks.MOSS_BLOCK)) {
			return TIER_SOFT;
		}
		return TIER_TIMBER;
	}

	public static boolean isBumperBlock(BlockState state) {
		return state.is(Blocks.DRIED_KELP_BLOCK)
			|| state.is(Blocks.HAY_BLOCK)
			|| state.is(Blocks.SLIME_BLOCK)
			|| state.is(Blocks.HONEY_BLOCK);
	}

	public PhysicsHelmBlock(Properties properties) {
		super(properties);
	}

	@Override
	protected InteractionResult useWithoutItem(
		BlockState state,
		Level level,
		BlockPos pos,
		Player player,
		BlockHitResult hit
	) {
		if (!(level instanceof ServerLevel serverLevel)) {
			return InteractionResult.SUCCESS;
		}

		assembleAt(serverLevel, pos, player);
		return InteractionResult.CONSUME;
	}

	private static void assembleAt(ServerLevel level, BlockPos origin, Player player) {
		List<CapturedVoxel> captured = new ArrayList<>();
		Set<BlockPos> visited = new HashSet<>();
		ArrayDeque<BlockPos> queue = new ArrayDeque<>();

		visited.add(origin);
		queue.add(origin);

		while (!queue.isEmpty()) {
			if (captured.size() >= MAX_VOXELS) {
				BlockPos frontier = queue.peek();
				highlightAbort(level, frontier);
				player.sendOverlayMessage(
					Component.literal("Assembly aborted: exceeded " + MAX_VOXELS + " blocks at " + frontier.toShortString())
				);
				return;
			}

			BlockPos current = queue.poll();
			BlockState bs = level.getBlockState(current);
			if (isIgnoredForConnectivity(level, current, bs)) {
				continue;
			}

			if (bs.is(Blocks.BEDROCK) || bs.is(ModBlocks.WORLD_ANCHOR_TAG)) {
				highlightAbort(level, current);
				player.sendOverlayMessage(
					Component.literal("Assembly aborted: hit world anchor at " + current.toShortString())
				);
				return;
			}

			int dx = current.getX() - origin.getX();
			int dy = current.getY() - origin.getY();
			int dz = current.getZ() - origin.getZ();
			if (Math.abs(dx) > MAX_RADIUS || Math.abs(dy) > MAX_RADIUS || Math.abs(dz) > MAX_RADIUS) {
				highlightAbort(level, current);
				player.sendOverlayMessage(
					Component.literal("Assembly aborted: exceeded radius " + MAX_RADIUS + " at " + current.toShortString())
				);
				return;
			}

			BlockState belowState = level.getBlockState(current.below());
			int flags = flagsFor(bs, dy, belowState);
			captured.add(new CapturedVoxel(
				(short) dx,
				(short) dy,
				(short) dz,
				Block.getId(bs),
				densityFor(bs),
				flags,
				current.immutable(),
				bs
			));

			for (Direction dir : Direction.values()) {
				BlockPos next = current.relative(dir);
				if (!visited.contains(next)) {
					visited.add(next);
					BlockState nextState = level.getBlockState(next);
					if (!isIgnoredForConnectivity(level, next, nextState)) {
						queue.add(next);
					}
				}
			}
		}

		if (captured.isEmpty()) {
			return;
		}

		// Propagate canonical redstone signal from Levers / Redstone / Lit Furnaces to connected Props & Rudders
		List<ModPayloads.VoxelEntry> signalEntries = new ArrayList<>(captured.size());
		for (CapturedVoxel v : captured) {
			signalEntries.add(new ModPayloads.VoxelEntry(v.lx, v.ly, v.lz, v.blockStateId, v.flags));
		}
		propagateRedstone(signalEntries);
		for (int i = 0; i < captured.size(); i++) {
			CapturedVoxel orig = captured.get(i);
			ModPayloads.VoxelEntry upd = signalEntries.get(i);
			if (orig.blockStateId != upd.blockStateId() || orig.flags != upd.flags()) {
				captured.set(i, new CapturedVoxel(
					orig.lx, orig.ly, orig.lz,
					upd.blockStateId(), orig.density, upd.flags(),
					orig.worldPos, Block.stateById(upd.blockStateId())
				));
			}
		}

		PhysicsWorldManager manager = PhysicsWorldManager.get(level.getServer());
		if (manager == null) {
			return;
		}

		try (Arena tempArena = Arena.ofConfined()) {
			MemorySegment originSeg = tempArena.allocate(ValueLayout.JAVA_INT, 3);
			originSeg.setAtIndex(ValueLayout.JAVA_INT, 0, origin.getX());
			originSeg.setAtIndex(ValueLayout.JAVA_INT, 1, origin.getY());
			originSeg.setAtIndex(ValueLayout.JAVA_INT, 2, origin.getZ());

			long stride = PhysicsNative.VOXEL_INPUT_LAYOUT.byteSize();
			MemorySegment voxelsSeg = tempArena.allocate(stride * captured.size(), 4);
			for (int i = 0; i < captured.size(); i++) {
				CapturedVoxel v = captured.get(i);
				long base = i * stride;
				voxelsSeg.set(ValueLayout.JAVA_SHORT, base, v.lx);
				voxelsSeg.set(ValueLayout.JAVA_SHORT, base + 2, v.ly);
				voxelsSeg.set(ValueLayout.JAVA_SHORT, base + 4, v.lz);
				voxelsSeg.set(ValueLayout.JAVA_SHORT, base + 6, (short) v.blockStateId);
				voxelsSeg.set(ValueLayout.JAVA_FLOAT, base + 8, v.density);
				voxelsSeg.set(ValueLayout.JAVA_INT, base + 12, v.flags);
			}

			MemorySegment outId = tempArena.allocate(ValueLayout.JAVA_LONG);
			MemorySegment outAbort = tempArena.allocate(ValueLayout.JAVA_INT, 3);
			int rc = PhysicsNative.simAssembleBody(
				manager.simWorldPtr(),
				originSeg,
				voxelsSeg,
				captured.size(),
				outId,
				outAbort
			);

			if (rc != 0) {
				BlockPos abortPos = new BlockPos(
					outAbort.getAtIndex(ValueLayout.JAVA_INT, 0),
					outAbort.getAtIndex(ValueLayout.JAVA_INT, 1),
					outAbort.getAtIndex(ValueLayout.JAVA_INT, 2)
				);
				highlightAbort(level, abortPos);
				player.sendOverlayMessage(
					Component.literal("Assembly aborted (code " + rc + ") at " + abortPos.toShortString())
				);
				return;
			}

			long bodyId = outId.get(ValueLayout.JAVA_LONG, 0);
			PhysicsVesselEntity vessel = PhysicsVesselEntity.create(level, bodyId, origin, captured);

			// Import any container/furnace/brewing/jukebox/campfire/sign data and clear world block entities before removing blocks
			for (CapturedVoxel v : captured) {
				var be = level.getBlockEntity(v.worldPos);
				if (be instanceof net.minecraft.world.level.block.entity.JukeboxBlockEntity jbe) {
					vessel.importJukeboxOnAssemble(v.lx, v.ly, v.lz, jbe.getTheItem());
					jbe.setTheItem(net.minecraft.world.item.ItemStack.EMPTY);
				} else if (be instanceof net.minecraft.world.level.block.entity.CampfireBlockEntity cbe) {
					vessel.importCampfireOnAssemble(v.lx, v.ly, v.lz, cbe.getItems());
					cbe.getItems().clear();
				} else if (be instanceof net.minecraft.world.Container worldContainer) {
					vessel.importContainerOnAssemble(v.lx, v.ly, v.lz, Block.stateById(v.blockStateId), worldContainer);
					worldContainer.clearContent();
				} else if (be instanceof net.minecraft.world.level.block.entity.SignBlockEntity sbe) {
					vessel.importSignOnAssemble(v.lx, v.ly, v.lz, sbe);
				}
			}

			// Clear captured blocks without triggering item drops
			for (CapturedVoxel v : captured) {
				level.setBlock(v.worldPos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
			}
			for (CapturedVoxel v : captured) {
				level.updateNeighborsAt(v.worldPos, Blocks.AIR);
			}

			level.addFreshEntity(vessel);
			manager.registerVessel(bodyId, vessel);
			com.mcphy.McPhyMod.awardAdvancement(player, "assemble_vessel", "assembled_vessel");

			player.sendOverlayMessage(
				Component.literal("Assembled physics vessel #" + bodyId + " (" + captured.size() + " blocks)")
			);
		}
	}

	public static int flagsFor(BlockState state, int ly, BlockState belowState) {
		boolean isPortalBlock = state.getBlock() instanceof TrapDoorBlock
			|| state.getBlock() instanceof net.minecraft.world.level.block.DoorBlock;
		boolean openPortal = (state.getBlock() instanceof TrapDoorBlock && state.getValue(TrapDoorBlock.OPEN))
			|| (state.getBlock() instanceof net.minecraft.world.level.block.DoorBlock && state.getValue(net.minecraft.world.level.block.DoorBlock.OPEN));
		boolean noCollision = state.getCollisionShape(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty();
		int flags = (openPortal || noCollision) ? 0 : FLAG_SOLID;
		if (isPortalBlock) {
			flags |= FLAG_PORTAL;
		}
		if (state.is(ModBlocks.PHYSICS_HELM)) {
			flags |= FLAG_HELM;
		}
		if (state.is(ModBlocks.BALLAST_BLOCK)) {
			flags |= FLAG_BALLAST;
		}
		if (state.is(ModBlocks.ANCHOR_BLOCK)) {
			flags |= FLAG_SHIP_ANCHOR;
		}
		if (state.is(ModBlocks.TRIM_BALLAST)) {
			flags |= FLAG_TRIM_BALLAST | (4 << 21);
		} else {
			flags |= (classifyMaterialTier(state) & 0x3) << 21;
			if (isBumperBlock(state)) {
				flags |= FLAG_BUMPER;
			}
		}
		if (state.is(BlockTags.BANNERS) || state.is(BlockTags.WOOL_CARPETS)) {
			flags |= FLAG_SAIL;
		} else if (state.is(BlockTags.WOOL)
			&& (ly >= 2 || (belowState != null && belowState.is(BlockTags.FENCES)))) {
			flags |= FLAG_SAIL;
		}
		if (state.getBlock() instanceof LeverBlock && state.getValue(LeverBlock.POWERED)) {
			flags |= FLAG_POWER_ACTIVE;
		} else if (state.getBlock() instanceof AbstractFurnaceBlock && state.getValue(AbstractFurnaceBlock.LIT)) {
			flags |= FLAG_POWER_ACTIVE;
		} else if (state.is(Blocks.REDSTONE_BLOCK)) {
			flags |= FLAG_POWER_ACTIVE;
		}
		if (state.is(ModBlocks.AERO_ROD) || state.is(Blocks.END_ROD)) {
			flags |= FLAG_AIR_PROP | FLAG_EXHAUST_OPPOSITE;
		} else if (state.is(Blocks.GRINDSTONE) || state.getBlock() instanceof LightningRodBlock) {
			flags |= FLAG_PROP;
			if (state.getBlock() instanceof LightningRodBlock) {
				flags |= FLAG_EXHAUST_OPPOSITE;
			}
		}
		if (state.is(ModBlocks.LIFT_BALLOON)) {
			flags |= FLAG_BALLOON;
		}
		if (state.getBlock() instanceof FenceGateBlock) {
			flags |= FLAG_RUDDER;
		}

		Direction facing = Direction.SOUTH;
		if (state.hasProperty(BlockStateProperties.FACING)) {
			facing = state.getValue(BlockStateProperties.FACING);
		} else if (state.hasProperty(BlockStateProperties.HORIZONTAL_FACING)) {
			facing = state.getValue(BlockStateProperties.HORIZONTAL_FACING);
		}
		int dirBits = switch (facing) {
			case WEST -> 1;
			case NORTH -> 2;
			case EAST -> 3;
			case UP -> 4;
			case DOWN -> 5;
			default -> 0;
		};
		flags |= (dirBits & 0x7) << 10;
		return flags;
	}

	/**
	 * Canonical Minecraft redstone propagation across vessel voxels:
	 * Levers / Redstone Blocks / Lit Furnaces energize adjacent blocks and Redstone Dust lines,
	 * activating only the Propellers and Rudders wired to that specific circuit.
	 */
	private static int sampleComparatorInput(
		List<ModPayloads.VoxelEntry> voxels,
		Map<Long, Integer> indexByPos,
		Map<Long, Integer> powerLevel,
		Map<Long, Integer> compOutputs,
		Map<Long, Integer> analogOutputs,
		int cx, int cy, int cz,
		Direction dir,
		boolean isSide
	) {
		int nx = cx + dir.getStepX();
		int ny = cy + dir.getStepY();
		int nz = cz + dir.getStepZ();
		long nKey = HullPocketHelper.packPos(nx, ny, nz);
		Integer nIdx = indexByPos.get(nKey);
		if (nIdx == null) {
			return 0;
		}
		BlockState ns = Block.stateById(voxels.get(nIdx).blockStateId());
		boolean isWire = ns.is(Blocks.REDSTONE_WIRE);
		boolean isRepeater = ns.getBlock() instanceof RepeaterBlock;
		boolean isComparator = ns.getBlock() instanceof ComparatorBlock;
		boolean isRedstoneBlock = ns.is(Blocks.REDSTONE_BLOCK);
		if (isSide && !isWire && !isRepeater && !isComparator && !isRedstoneBlock) {
			// Vanilla comparator side inputs only accept dust, repeaters, comparators, or redstone blocks
			return 0;
		}
		if (isRepeater) {
			if (ns.getValue(RepeaterBlock.FACING) != dir) {
				return 0;
			}
			return powerLevel.getOrDefault(nKey, 0) > 0 ? 15 : 0;
		}
		if (isComparator) {
			if (ns.getValue(ComparatorBlock.FACING) != dir) {
				return 0;
			}
			return compOutputs.getOrDefault(nKey, 0);
		}
		int p = powerLevel.getOrDefault(nKey, 0);
		int signal = isWire ? Math.max(0, p - 1) : p;
		if (!isSide) {
			int analog = analogOutputs.getOrDefault(nKey, 0);
			if (analog == 0) {
				if (ns.getBlock() instanceof net.minecraft.world.level.block.ComposterBlock) {
					analog = ns.getValue(net.minecraft.world.level.block.ComposterBlock.LEVEL);
				} else if (ns.getBlock() instanceof net.minecraft.world.level.block.LayeredCauldronBlock) {
					analog = ns.getValue(net.minecraft.world.level.block.LayeredCauldronBlock.LEVEL);
				} else if (ns.getBlock() instanceof net.minecraft.world.level.block.CakeBlock) {
					analog = (7 - ns.getValue(net.minecraft.world.level.block.CakeBlock.BITES)) * 2;
				} else if (ns.getBlock() instanceof net.minecraft.world.level.block.JukeboxBlock
					&& ns.getValue(net.minecraft.world.level.block.JukeboxBlock.HAS_RECORD)) {
					analog = 15;
				}
			}
			signal = Math.max(signal, analog);
		}
		return signal;
	}

	private static void propagateQueue(
		List<ModPayloads.VoxelEntry> voxels,
		Map<Long, Integer> indexByPos,
		Map<Long, Integer> powerLevel,
		ArrayDeque<long[]> queue,
		int[][] dirs
	) {
		while (!queue.isEmpty()) {
			long[] cur = queue.poll();
			int cx = (int) cur[0];
			int cy = (int) cur[1];
			int cz = (int) cur[2];
			long cKey = HullPocketHelper.packPos(cx, cy, cz);
			Integer cIdx = indexByPos.get(cKey);
			if (cIdx == null) {
				continue;
			}
			int cPower = powerLevel.getOrDefault(cKey, 0);
			if (cPower <= 0) {
				continue;
			}
			BlockState cState = Block.stateById(voxels.get(cIdx).blockStateId());
			if (cState.getBlock() instanceof ComparatorBlock) {
				// Comparators are evaluated via fixed-point COMPARE/SUBTRACT pass
				continue;
			}
			boolean isWire = cState.is(Blocks.REDSTONE_WIRE);
			boolean isBalloon = cState.is(ModBlocks.LIFT_BALLOON);
			boolean isRepeater = cState.getBlock() instanceof RepeaterBlock;
			boolean isObserver = cState.getBlock() instanceof net.minecraft.world.level.block.ObserverBlock
				&& cState.getValue(net.minecraft.world.level.block.ObserverBlock.POWERED);
			boolean conducts = (cState.getBlock() instanceof LeverBlock && cState.getValue(LeverBlock.POWERED))
				|| (cState.getBlock() instanceof ButtonBlock && cState.getValue(ButtonBlock.POWERED))
				|| (cState.getBlock() instanceof RedstoneTorchBlock && cState.getValue(RedstoneTorchBlock.LIT))
				|| (cState.getBlock() instanceof BasePressurePlateBlock && cPower > 0)
				|| (cState.getBlock() instanceof net.minecraft.world.level.block.DaylightDetectorBlock && cPower > 0)
				|| cState.is(Blocks.REDSTONE_BLOCK)
				|| isWire
				|| isBalloon
				|| isRepeater
				|| isObserver
				|| (cState.getBlock() instanceof LecternBlock)
				|| (cState.getBlock() instanceof AbstractFurnaceBlock && cState.getValue(AbstractFurnaceBlock.LIT))
				|| (cState.getBlock() instanceof LightningRodBlock && cState.getValue(LightningRodBlock.POWERED));
			if (!conducts) {
				continue;
			}

			int outPower = isWire ? (cPower - 1) : (isRepeater ? 15 : cPower);
			if (outPower <= 0) {
				continue;
			}

			if (isRepeater || isObserver) {
				Direction outDir = cState.getValue(net.minecraft.world.level.block.DirectionalBlock.FACING).getOpposite();
				int nx = cx + outDir.getStepX();
				int ny = cy + outDir.getStepY();
				int nz = cz + outDir.getStepZ();
				long nKey = HullPocketHelper.packPos(nx, ny, nz);
				Integer nIdx = indexByPos.get(nKey);
				if (nIdx != null && outPower > powerLevel.getOrDefault(nKey, 0)) {
					BlockState nState = Block.stateById(voxels.get(nIdx).blockStateId());
					if ((!(nState.getBlock() instanceof RepeaterBlock) && !(nState.getBlock() instanceof ComparatorBlock))
						|| nState.getValue(RepeaterBlock.FACING) == outDir.getOpposite()) {
						powerLevel.put(nKey, outPower);
						queue.add(new long[]{nx, ny, nz});
					}
				}
				continue;
			}

			for (int[] d : dirs) {
				int nx = cx + d[0];
				int ny = cy + d[1];
				int nz = cz + d[2];
				long nKey = HullPocketHelper.packPos(nx, ny, nz);
				Integer nIdx = indexByPos.get(nKey);
				if (nIdx == null) {
					continue;
				}
				// Balloons only conduct to other balloons (so wiring a balloon doesn't back-feed nearby props)
				if (isBalloon && (voxels.get(nIdx).flags() & FLAG_BALLOON) == 0) {
					continue;
				}
				BlockState nState = Block.stateById(voxels.get(nIdx).blockStateId());
				// Repeaters and Comparators only accept power from their input (FACING) side
				if (nState.getBlock() instanceof RepeaterBlock || nState.getBlock() instanceof ComparatorBlock) {
					Direction inDir = nState.getValue(RepeaterBlock.FACING);
					if (cx != nx + inDir.getStepX() || cy != ny + inDir.getStepY() || cz != nz + inDir.getStepZ()) {
						continue;
					}
				}
				if (outPower > powerLevel.getOrDefault(nKey, 0)) {
					powerLevel.put(nKey, outPower);
					queue.add(new long[]{nx, ny, nz});
				}
			}

			// Canonical MC redstone dust 1-block diagonal step up/down
			if (isWire) {
				final int[][] hDirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
				for (int[] hd : hDirs) {
					int nx = cx + hd[0];
					int nz = cz + hd[1];
					for (int dy : new int[]{-1, 1}) {
						long nKey = HullPocketHelper.packPos(nx, cy + dy, nz);
						Integer nIdx = indexByPos.get(nKey);
						if (nIdx != null) {
							BlockState ns = Block.stateById(voxels.get(nIdx).blockStateId());
							int nFlags = voxels.get(nIdx).flags();
							if ((ns.is(Blocks.REDSTONE_WIRE) || (dy == -1 && (ns.getBlock() instanceof AbstractFurnaceBlock
								|| (nFlags & (FLAG_PROP | FLAG_AIR_PROP | FLAG_BALLOON | FLAG_RUDDER)) != 0)))
								&& outPower > powerLevel.getOrDefault(nKey, 0)) {
								powerLevel.put(nKey, outPower);
								queue.add(new long[]{nx, cy + dy, nz});
							}
						}
					}
				}
			}
		}
	}

	public static void propagateRedstone(List<ModPayloads.VoxelEntry> voxels) {
		propagateRedstone(voxels, Map.of());
	}

	public static void propagateRedstone(List<ModPayloads.VoxelEntry> voxels, Map<Long, Integer> analogOutputs) {
		Map<Long, Integer> indexByPos = new HashMap<>(voxels.size());
		for (int i = 0; i < voxels.size(); i++) {
			ModPayloads.VoxelEntry v = voxels.get(i);
			indexByPos.put(HullPocketHelper.packPos(v.lx(), v.ly(), v.lz()), i);
		}

		Map<Long, Integer> powerLevel = new HashMap<>();
		ArrayDeque<long[]> queue = new ArrayDeque<>();

		for (ModPayloads.VoxelEntry v : voxels) {
			BlockState bs = Block.stateById(v.blockStateId());
			int srcPower = 0;
			if (bs.getBlock() instanceof LeverBlock && bs.getValue(LeverBlock.POWERED)) {
				srcPower = 15;
			} else if (bs.getBlock() instanceof ButtonBlock && bs.getValue(ButtonBlock.POWERED)) {
				srcPower = 15;
			} else if (bs.is(Blocks.REDSTONE_BLOCK)) {
				srcPower = 15;
			} else if (bs.getBlock() instanceof AbstractFurnaceBlock && bs.getValue(AbstractFurnaceBlock.LIT)) {
				srcPower = 10;
			} else if (bs.getBlock() instanceof RedstoneTorchBlock && bs.getValue(RedstoneTorchBlock.LIT)) {
				srcPower = 15;
			} else if (bs.getBlock() instanceof BasePressurePlateBlock) {
				if (bs.hasProperty(PressurePlateBlock.POWERED) && bs.getValue(PressurePlateBlock.POWERED)) {
					srcPower = 15;
				} else if (bs.hasProperty(WeightedPressurePlateBlock.POWER)) {
					srcPower = bs.getValue(WeightedPressurePlateBlock.POWER);
				}
			} else if (bs.getBlock() instanceof net.minecraft.world.level.block.DaylightDetectorBlock) {
				srcPower = bs.getValue(net.minecraft.world.level.block.DaylightDetectorBlock.POWER);
			} else if (bs.getBlock() instanceof LecternBlock) {
				int dial = (v.flags() >> 16) & 0xF;
				if (dial == 0 && bs.getValue(LecternBlock.POWERED)) {
					dial = 15;
				}
				srcPower = dial;
			} else if (bs.getBlock() instanceof net.minecraft.world.level.block.ObserverBlock && bs.getValue(net.minecraft.world.level.block.ObserverBlock.POWERED)) {
				srcPower = 15;
			} else if (bs.getBlock() instanceof LightningRodBlock && bs.getValue(LightningRodBlock.POWERED)) {
				srcPower = 15;
			}
			if (srcPower > 0) {
				long key = HullPocketHelper.packPos(v.lx(), v.ly(), v.lz());
				powerLevel.put(key, srcPower);
				queue.add(new long[]{v.lx(), v.ly(), v.lz()});
			}
		}

		// Collect comparators for 1:1 vanilla COMPARE/SUBTRACT evaluation after primary propagation
		List<Integer> comparatorIndices = new ArrayList<>();
		for (int i = 0; i < voxels.size(); i++) {
			BlockState bs = Block.stateById(voxels.get(i).blockStateId());
			if (bs.getBlock() instanceof ComparatorBlock) {
				comparatorIndices.add(i);
			}
		}

		// Conduct signal from sources to adjacent blocks, Redstone Wire (1/block decay), and Balloon envelopes
		final int[][] dirs = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
		propagateQueue(voxels, indexByPos, powerLevel, queue, dirs);

		// Fixed-point pass for ComparatorBlock (COMPARE / SUBTRACT with exact rear & side inputs)
		if (!comparatorIndices.isEmpty()) {
			Map<Long, Integer> compOutputs = new HashMap<>();
			for (int pass = 0; pass < 16; pass++) {
				boolean anyCompChanged = false;
				ArrayDeque<long[]> compQueue = new ArrayDeque<>();
				for (int idx : comparatorIndices) {
					ModPayloads.VoxelEntry v = voxels.get(idx);
					int cx = v.lx();
					int cy = v.ly();
					int cz = v.lz();
					long cKey = HullPocketHelper.packPos(cx, cy, cz);
					BlockState cState = Block.stateById(v.blockStateId());
					Direction backDir = cState.getValue(ComparatorBlock.FACING);
					Direction outDir = backDir.getOpposite();

					int rearPower = sampleComparatorInput(voxels, indexByPos, powerLevel, compOutputs, analogOutputs, cx, cy, cz, backDir, false);
					int leftPower = sampleComparatorInput(voxels, indexByPos, powerLevel, compOutputs, analogOutputs, cx, cy, cz, backDir.getClockWise(), true);
					int rightPower = sampleComparatorInput(voxels, indexByPos, powerLevel, compOutputs, analogOutputs, cx, cy, cz, backDir.getCounterClockWise(), true);
					int sideMax = Math.max(leftPower, rightPower);

					var mode = cState.getValue(ComparatorBlock.MODE);
					int compOut = (mode == net.minecraft.world.level.block.state.properties.ComparatorMode.SUBTRACT)
						? Math.max(0, rearPower - sideMax)
						: ((rearPower >= sideMax) ? rearPower : 0);

					int prevOut = compOutputs.getOrDefault(cKey, 0);
					if (compOut != prevOut) {
						compOutputs.put(cKey, compOut);
						anyCompChanged = true;
						if (compOut > 0) {
							int nx = cx + outDir.getStepX();
							int ny = cy + outDir.getStepY();
							int nz = cz + outDir.getStepZ();
							long nKey = HullPocketHelper.packPos(nx, ny, nz);
							Integer nIdx = indexByPos.get(nKey);
							if (nIdx != null && compOut > powerLevel.getOrDefault(nKey, 0)) {
								BlockState nState = Block.stateById(voxels.get(nIdx).blockStateId());
								if ((!(nState.getBlock() instanceof RepeaterBlock) && !(nState.getBlock() instanceof ComparatorBlock))
									|| nState.getValue(RepeaterBlock.FACING) == outDir.getOpposite()) {
									powerLevel.put(nKey, compOut);
									compQueue.add(new long[]{nx, ny, nz});
								}
							}
						}
					}
					// Mirror comparator output into powerLevel so its POWERED visual state updates accurately
					powerLevel.put(cKey, compOut);
				}
				if (!compQueue.isEmpty()) {
					propagateQueue(voxels, indexByPos, powerLevel, compQueue, dirs);
				}
				if (!anyCompChanged) {
					break;
				}
			}
		}

		boolean helmMasterActive = false;
		boolean helmMasterJustReleased = false;
		for (int i = 0; i < voxels.size(); i++) {
			ModPayloads.VoxelEntry v = voxels.get(i);
			if ((v.flags() & FLAG_HELM) != 0) {
				long hKey = HullPocketHelper.packPos(v.lx(), v.ly(), v.lz());
				int hPwr = powerLevel.getOrDefault(hKey, 0);
				boolean wasDriven = (v.flags() & (1 << 12)) != 0;
				if (hPwr > 0) {
					helmMasterActive = true;
					voxels.set(i, new ModPayloads.VoxelEntry(v.lx(), v.ly(), v.lz(), v.blockStateId(), v.flags() | (1 << 12)));
				} else if (wasDriven) {
					helmMasterJustReleased = true;
					voxels.set(i, new ModPayloads.VoxelEntry(v.lx(), v.ly(), v.lz(), v.blockStateId(), v.flags() & ~(1 << 12)));
				}
				break;
			}
		}

		for (int i = 0; i < voxels.size(); i++) {
			ModPayloads.VoxelEntry v = voxels.get(i);
			BlockState bs = Block.stateById(v.blockStateId());
			long key = HullPocketHelper.packPos(v.lx(), v.ly(), v.lz());
			int flags = v.flags();
			int pwrLevel = powerLevel.getOrDefault(key, 0);

			if (bs.is(Blocks.REDSTONE_WIRE)) {
				int attach = (flags >> WIRE_ATTACH_SHIFT) & 0x7;
				bs = bs.setValue(BlockStateProperties.POWER, pwrLevel)
					.setValue(BlockStateProperties.NORTH_REDSTONE, wireSide(v, attach, 0, -1, indexByPos, voxels))
					.setValue(BlockStateProperties.SOUTH_REDSTONE, wireSide(v, attach, 0, 1, indexByPos, voxels))
					.setValue(BlockStateProperties.WEST_REDSTONE, wireSide(v, attach, -1, 0, indexByPos, voxels))
					.setValue(BlockStateProperties.EAST_REDSTONE, wireSide(v, attach, 1, 0, indexByPos, voxels));
			} else if (bs.getBlock() instanceof RepeaterBlock) {
				bs = bs.setValue(RepeaterBlock.POWERED, pwrLevel > 0);
			} else if (bs.getBlock() instanceof ComparatorBlock) {
				bs = bs.setValue(ComparatorBlock.POWERED, pwrLevel > 0);
			} else if (bs.is(Blocks.REDSTONE_LAMP)) {
				bs = bs.setValue(RedstoneLampBlock.LIT, pwrLevel > 0);
			} else if (bs.getBlock() instanceof net.minecraft.world.level.block.DispenserBlock) {
				boolean wasTrig = bs.getValue(net.minecraft.world.level.block.DispenserBlock.TRIGGERED);
				if (pwrLevel > 0 && !wasTrig) {
					bs = bs.setValue(net.minecraft.world.level.block.DispenserBlock.TRIGGERED, true);
					flags |= FLAG_REDSTONE_TRIGGER;
				} else if (pwrLevel == 0 && wasTrig) {
					bs = bs.setValue(net.minecraft.world.level.block.DispenserBlock.TRIGGERED, false);
				}
			} else if (bs.getBlock() instanceof net.minecraft.world.level.block.TntBlock && pwrLevel > 0) {
				flags |= FLAG_REDSTONE_TRIGGER;
			} else if (bs.getBlock() instanceof net.minecraft.world.level.block.piston.PistonBaseBlock) {
				boolean ext = bs.getValue(net.minecraft.world.level.block.piston.PistonBaseBlock.EXTENDED);
				if ((pwrLevel > 0 && !ext) || (pwrLevel == 0 && ext)) {
					flags |= FLAG_REDSTONE_TRIGGER;
				}
			} else if (bs.getBlock() instanceof DoorBlock) {
				flags |= FLAG_PORTAL;
				if (pwrLevel > 0) {
					bs = bs.setValue(DoorBlock.OPEN, true);
					flags = (flags & ~FLAG_SOLID) | (1 << 12);
				} else if ((flags & (1 << 12)) != 0) {
					bs = bs.setValue(DoorBlock.OPEN, false);
					flags = (flags | FLAG_SOLID) & ~(1 << 12);
				}
			} else if (bs.getBlock() instanceof TrapDoorBlock) {
				flags |= FLAG_PORTAL;
				if (pwrLevel > 0) {
					bs = bs.setValue(TrapDoorBlock.OPEN, true);
					flags = (flags & ~FLAG_SOLID) | (1 << 12);
				} else if ((flags & (1 << 12)) != 0) {
					bs = bs.setValue(TrapDoorBlock.OPEN, false);
					flags = (flags | FLAG_SOLID) & ~(1 << 12);
				}
			} else if ((flags & FLAG_TRIM_BALLAST) != 0) {
				if (pwrLevel > 0) {
					int trimLevel = Math.round((pwrLevel - 1) * 8.0f / 14.0f);
					flags = (flags & ~(0xF << 21)) | ((trimLevel & 0xF) << 21) | (1 << 12);
				} else if ((flags & (1 << 12)) != 0) {
					flags = (flags & ~(0xF << 21)) | (4 << 21);
					flags &= ~(1 << 12);
				}
			} else if ((flags & (FLAG_PROP | FLAG_AIR_PROP)) != 0) {
				if (bs.is(ModBlocks.AERO_ROD) || bs.is(Blocks.END_ROD) || bs.getBlock() instanceof LightningRodBlock) {
					flags |= FLAG_EXHAUST_OPPOSITE;
				}
				if (pwrLevel > 0) {
					flags = (flags & ~(0xF << 16)) | ((pwrLevel & 0xF) << 16) | FLAG_POWER_ACTIVE;
				} else {
					flags = (flags & ~(0xF << 16)) & ~FLAG_POWER_ACTIVE;
				}
			} else if ((flags & FLAG_BALLOON) != 0) {
				flags = (flags & ~(0xF << 16)) | ((pwrLevel & 0xF) << 16);
			} else if ((flags & FLAG_RUDDER) != 0) {
				// Port (-X / -Z) vs Starboard (+X / +Z) redstone input drives rudder direction
				boolean portSig = powerLevel.getOrDefault(HullPocketHelper.packPos(v.lx() - 1, v.ly(), v.lz()), 0) > 0
					|| powerLevel.getOrDefault(HullPocketHelper.packPos(v.lx(), v.ly() + 1, v.lz()), 0) > 0
					|| powerLevel.getOrDefault(HullPocketHelper.packPos(v.lx(), v.ly(), v.lz() - 1), 0) > 0;
				boolean stbdSig = powerLevel.getOrDefault(HullPocketHelper.packPos(v.lx() + 1, v.ly(), v.lz()), 0) > 0
					|| powerLevel.getOrDefault(HullPocketHelper.packPos(v.lx(), v.ly(), v.lz() + 1), 0) > 0;

				if (portSig && !stbdSig) {
					flags = (flags & ~(0x3 << 8)) | (1 << 8);
					if (bs.hasProperty(FenceGateBlock.OPEN)) bs = bs.setValue(FenceGateBlock.OPEN, true);
				} else if (stbdSig && !portSig) {
					flags = (flags & ~(0x3 << 8)) | (2 << 8);
					if (bs.hasProperty(FenceGateBlock.OPEN)) bs = bs.setValue(FenceGateBlock.OPEN, true);
				} else if (!portSig && !stbdSig && ((flags >> 8) & 0x3) != 0 && (flags & (1 << 12)) != 0) {
					flags &= ~(0x3 << 8);
					if (bs.hasProperty(FenceGateBlock.OPEN)) bs = bs.setValue(FenceGateBlock.OPEN, false);
				}
				if (portSig ^ stbdSig) {
					flags |= (1 << 12); // Mark as redstone-driven so turning the lever off centers it
				} else if (!portSig && !stbdSig) {
					flags &= ~(1 << 12);
				}
			} else if ((flags & FLAG_SHIP_ANCHOR) != 0) {
				if (helmMasterActive || pwrLevel > 0) {
					flags |= FLAG_ANCHOR_DEPLOYED | (1 << 12);
				} else if (helmMasterJustReleased || (flags & (1 << 12)) != 0) {
					flags &= ~(FLAG_ANCHOR_DEPLOYED | (1 << 12));
				}
			}

			voxels.set(i, new ModPayloads.VoxelEntry(v.lx(), v.ly(), v.lz(), Block.getId(bs), flags));
		}
	}

	private static RedstoneSide wireSide(
		ModPayloads.VoxelEntry v,
		int attach,
		int armDx,
		int armDz,
		Map<Long, Integer> indexByPos,
		List<ModPayloads.VoxelEntry> voxels
	) {
		if (attach == 0) {
			if (indexByPos.containsKey(HullPocketHelper.packPos(v.lx() + armDx, v.ly() + 1, v.lz() + armDz))) {
				Integer upIdx = indexByPos.get(HullPocketHelper.packPos(v.lx() + armDx, v.ly() + 1, v.lz() + armDz));
				if (upIdx != null && Block.stateById(voxels.get(upIdx).blockStateId()).is(Blocks.REDSTONE_WIRE)) {
					return RedstoneSide.UP;
				}
			}
			if (indexByPos.containsKey(HullPocketHelper.packPos(v.lx() + armDx, v.ly(), v.lz() + armDz))
				|| indexByPos.containsKey(HullPocketHelper.packPos(v.lx() + armDx, v.ly() - 1, v.lz() + armDz))) {
				return RedstoneSide.SIDE;
			}
			return RedstoneSide.NONE;
		}

		// Map the rotated local arm (armDx, 0, armDz) into 3D vessel space matching PhysicsVesselRenderer
		int wx, wy, wz;
		switch (attach) {
			case 1 -> { wx = armDx; wy = 0; wz = -armDz; }         // Ceiling: 180 deg around X
			case 2 -> { wx = armDx; wy = armDz; wz = 0; }          // Wall +Z: -90 deg around X
			case 3 -> { wx = armDx; wy = -armDz; wz = 0; }         // Wall -Z: +90 deg around X
			case 4 -> { wx = 0; wy = armDx; wz = armDz; }          // Wall +X: +90 deg around Z
			case 5 -> { wx = 0; wy = -armDx; wz = armDz; }         // Wall -X: -90 deg around Z
			default -> { wx = armDx; wy = 0; wz = armDz; }
		}
		if (indexByPos.containsKey(HullPocketHelper.packPos(v.lx() + wx, v.ly() + wy, v.lz() + wz))) {
			return RedstoneSide.SIDE;
		}
		return RedstoneSide.NONE;
	}

	private static boolean isMechanismOrSail(BlockState state) {
		return state.is(BlockTags.BANNERS)
			|| state.is(BlockTags.WOOL_CARPETS)
			|| state.getBlock() instanceof LeverBlock
			|| state.getBlock() instanceof ButtonBlock
			|| state.getBlock() instanceof RepeaterBlock
			|| state.getBlock() instanceof ComparatorBlock
			|| state.getBlock() instanceof LecternBlock
			|| state.getBlock() instanceof TrapDoorBlock
			|| state.getBlock() instanceof DoorBlock
			|| state.getBlock() instanceof net.minecraft.world.level.block.SignBlock
			|| state.getBlock() instanceof FenceGateBlock
			|| state.is(Blocks.REDSTONE_WIRE)
			|| state.is(Blocks.REDSTONE_BLOCK)
			|| state.is(Blocks.GRINDSTONE)
			|| state.getBlock() instanceof LightningRodBlock
			|| state.getBlock() instanceof BaseTorchBlock
			|| state.getBlock() instanceof BasePressurePlateBlock
			|| state.getBlock() instanceof net.minecraft.world.level.block.DaylightDetectorBlock
			|| state.is(Blocks.REDSTONE_LAMP)
			|| state.getBlock() instanceof net.minecraft.world.level.block.CropBlock
			|| state.is(Blocks.SUGAR_CANE);
	}

	private static boolean isIgnoredForConnectivity(ServerLevel level, BlockPos pos, BlockState state) {
		if (state.isAir()) {
			return true;
		}
		if (!state.getFluidState().isEmpty()) {
			// Only capture a water source block if it is strictly enclosed on all 4 sides + bottom (farm-barge basin)
			if (state.is(Blocks.WATER) && state.getFluidState().isSource()) {
				for (Direction d : new Direction[] { Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST }) {
					BlockPos nbr = pos.relative(d);
					if (level.getBlockState(nbr).getCollisionShape(level, nbr).isEmpty()) {
						return true;
					}
				}
				return false;
			}
			return true;
		}
		if (isMechanismOrSail(state)) {
			return false;
		}
		if (state.is(BlockTags.LEAVES) || state.is(Blocks.SNOW) || state.canBeReplaced()) {
			return state.getCollisionShape(level, pos).isEmpty();
		}
		return state.getCollisionShape(level, pos).isEmpty();
	}

	public static float densityFor(BlockState state) {
		if (state.is(Blocks.WATER)) {
			return 1.0f;
		}
		if (state.getBlock() instanceof net.minecraft.world.level.block.CropBlock || state.is(Blocks.SUGAR_CANE)) {
			return 0.05f;
		}
		if (state.is(ModBlocks.BALLAST_BLOCK) || state.is(ModBlocks.ANCHOR_BLOCK)) {
			return 4.0f;
		}
		if (state.is(ModBlocks.TRIM_BALLAST)) {
			return 1.5f;
		}
		if (state.is(ModBlocks.PONTOON_BLOCK) || state.is(ModBlocks.LIFT_BALLOON)) {
			return 0.15f;
		}
		if (state.is(Blocks.END_ROD) || state.is(ModBlocks.AERO_ROD)) {
			return 0.45f;
		}
		if (state.is(Blocks.REDSTONE_WIRE) || state.getBlock() instanceof BaseTorchBlock) {
			return 0.02f;
		}
		if (state.getBlock() instanceof LeverBlock
			|| state.getBlock() instanceof RepeaterBlock
			|| state.getBlock() instanceof ComparatorBlock
			|| state.is(BlockTags.BUTTONS)
			|| state.is(BlockTags.PRESSURE_PLATES)
			|| state.getBlock() instanceof net.minecraft.world.level.block.SignBlock
			|| state.is(BlockTags.BANNERS)
			|| state.is(BlockTags.WOOL_CARPETS)) {
			return 0.05f;
		}
		if (state.is(BlockTags.TRAPDOORS)
			|| state.is(BlockTags.FENCE_GATES)
			|| state.is(BlockTags.FENCES)
			|| state.is(BlockTags.SLABS)
			|| state.getBlock() instanceof LecternBlock) {
			return 0.25f;
		}
		if (state.is(Blocks.GRINDSTONE) || state.getBlock() instanceof LightningRodBlock) {
			return 0.5f;
		}
		if (state.getBlock() instanceof AbstractFurnaceBlock) {
			return 2.0f;
		}
		if (state.is(BlockTags.WOOL) || state.is(Blocks.SPONGE)) {
			return 0.2f;
		}
		if (state.is(BlockTags.PLANKS) || state.is(BlockTags.LOGS) || state.is(ModBlocks.PHYSICS_HELM)) {
			return 0.6f;
		}
		if (state.is(BlockTags.STONE_ORE_REPLACEABLES)
			|| state.is(Blocks.COBBLESTONE)
			|| state.is(Blocks.STONE)
			|| state.is(Blocks.IRON_BLOCK)) {
			return 2.5f;
		}
		return 1.0f;
	}

	private static void highlightAbort(ServerLevel level, BlockPos pos) {
		level.sendParticles(
			ParticleTypes.FLAME,
			pos.getX() + 0.5,
			pos.getY() + 1.1,
			pos.getZ() + 0.5,
			25,
			0.35,
			0.35,
			0.35,
			0.02
		);
	}

	public record CapturedVoxel(
		short lx,
		short ly,
		short lz,
		int blockStateId,
		float density,
		int flags,
		BlockPos worldPos,
		BlockState state
	) {
	}
}
