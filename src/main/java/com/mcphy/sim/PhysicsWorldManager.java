package com.mcphy.sim;

import com.mcphy.block.PhysicsHelmBlock;
import com.mcphy.entity.PhysicsVesselEntity;
import com.mcphy.ffi.PhysicsNative;
import com.mcphy.network.ModPayloads;
import com.mcphy.physics.DeckCollisionHandler;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BiomeTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.storage.LevelResource;

import java.io.InputStream;
import java.io.OutputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

public final class PhysicsWorldManager {
	private static final int MAX_BODIES = 64;
	private static final int MAX_WEATHER_CELLS = 16;
	private static final int MAX_HF_FLOATS = 64 * 64 * 64;
	private static final int MAX_TERRAIN_BLOCKS = 4096;
	private static final int REGIONAL_SIZE = 96;
	private static final int REGIONAL_LEN = REGIONAL_SIZE * REGIONAL_SIZE;
	private static final int COARSE_SIZE = 64;
	private static final int COARSE_STEP = 4;
	private static final int COARSE_LEN = COARSE_SIZE * COARSE_SIZE;
	private static final int MACRO_SIZE = 64;
	private static final int MACRO_STEP = 16;
	private static final int MACRO_LEN = MACRO_SIZE * MACRO_SIZE;
	private static final int MAX_CLUSTERS = 16;
	private static final int MAX_ANCHORS = 128;
	private static final int WAVE_BROADCAST_INTERVAL_TICKS = 1; // 1 = 20 Hz (50ms), 2 = 10 Hz (100ms)
	private static final Map<MinecraftServer, PhysicsWorldManager> INSTANCES = new HashMap<>();

	private final Arena arena;
	private final MemorySegment simWorld;
	private final MemorySegment outBodiesSeg;
	private final MemorySegment outHfPoolSeg;
	private final MemorySegment boundaryHeightSeg;
	private final MemorySegment controlInputSeg;
	private final MemorySegment terrainBlocksSeg;
	private final MemorySegment floodFracSeg;
	private final MemorySegment floodYSeg;
	private final MemorySegment isWreckSeg;
	private final MemorySegment regionalBedSeg;
	private final MemorySegment regionalBaseSurfaceSeg;
	private final MemorySegment regionalCellRoleSeg;
	private final MemorySegment regionalWaterPresentSeg;
	private final MemorySegment regionalCoarseBedSeg;
	private final MemorySegment regionalCoarseBaseSurfaceSeg;
	private final MemorySegment regionalCoarseWaterSeg;
	private final MemorySegment regionalMacroBedSeg;
	private final MemorySegment regionalMacroWaterSeg;
	private final MemorySegment regionalOutHSeg;
	private final MemorySegment regionalOutBedSeg;
	private final MemorySegment regionalOutRoleSeg;
	private final MemorySegment regionalOutCoarseHSeg;
	private final MemorySegment regionalOutCoarseBedSeg;
	private final MemorySegment regionalOutMacroHSeg;
	private final MemorySegment regionalOutMacroBedSeg;
	private final MemorySegment regMetaSeg;
	private final MemorySegment regMacroMetaSeg;
	private final MemorySegment regAnchorsSeg;
	private final MemorySegment regCentersSeg;
	private final MemorySegment weatherCellsSeg;
	private final MemorySegment weatherSampleSeg;
	private final MemorySegment weatherMetaTimeSeg;
	private final MemorySegment weatherMetaAngleSeg;
	private final MemorySegment tetherIdsSeg;
	private final Map<Integer, ModPayloads.TetherEntry> activeTethers = new HashMap<>();
	private final Map<Integer, Long> tetherBodyA = new HashMap<>();
	private final Map<Integer, Long> tetherBodyB = new HashMap<>();
	private final Map<UUID, Float> playerPressureEma = new HashMap<>();
	private Path weatherSavePath;
	private int tickCounter;
	private int waveBroadcastAccum = 0;
	private int activeClusterCount = 0;
	private final int[] lastClusterOx = new int[MAX_CLUSTERS];
	private final int[] lastClusterOz = new int[MAX_CLUSTERS];
	private final int[] clusterCentersX = new int[MAX_CLUSTERS];
	private final int[] clusterCentersZ = new int[MAX_CLUSTERS];
	private final float[] regFineBed = new float[REGIONAL_LEN];
	private final float[] regFineSurf = new float[REGIONAL_LEN];
	private final byte[] regFineTag = new byte[REGIONAL_LEN];
	private final byte[] regFineRole = new byte[REGIONAL_LEN];
	private final boolean[] regVisited = new boolean[REGIONAL_LEN];
	private final int[] regQueue = new int[REGIONAL_LEN];
	private final boolean[] regHasVessel = new boolean[REGIONAL_LEN];
	private final Map<Long, float[][]> hfRing = new HashMap<>();
	private int hfRingParity = 0;
	private int chunkScanBudget = 0;
	private boolean pendingBedResync = false;

	private final Map<Long, PhysicsVesselEntity> vessels = new HashMap<>();
	private final Map<Long, CachedChunk> terrainCache = new HashMap<>();

	private static final class CachedChunk {
		final float[] bedY = new float[256];
		final float[] surfaceY = new float[256];
		final byte[] waterTag = new byte[256];
		int minY;
		int maxY;
		int lastRefreshTick;
	}

	private PhysicsWorldManager(long seed) {
		this.arena = Arena.ofShared();
		this.simWorld = PhysicsNative.simCreate(seed);
		this.outBodiesSeg = arena.allocate(PhysicsNative.BODY_TRANSFORM_OUT_LAYOUT.byteSize() * MAX_BODIES, 8);
		this.outHfPoolSeg = arena.allocate(ValueLayout.JAVA_FLOAT, MAX_HF_FLOATS);
		this.boundaryHeightSeg = arena.allocate(ValueLayout.JAVA_FLOAT, 1);
		this.boundaryHeightSeg.set(ValueLayout.JAVA_FLOAT, 0, 62.8889f);
		this.controlInputSeg = arena.allocate(PhysicsNative.CONTROL_INPUT_LAYOUT);
		this.terrainBlocksSeg = arena.allocate(ValueLayout.JAVA_INT, MAX_TERRAIN_BLOCKS * 3L);
		this.floodFracSeg = arena.allocate(ValueLayout.JAVA_FLOAT);
		this.floodYSeg = arena.allocate(ValueLayout.JAVA_FLOAT);
		this.isWreckSeg = arena.allocate(ValueLayout.JAVA_BYTE);
		this.regionalBedSeg = arena.allocate(ValueLayout.JAVA_FLOAT, REGIONAL_LEN);
		this.regionalBaseSurfaceSeg = arena.allocate(ValueLayout.JAVA_FLOAT, REGIONAL_LEN);
		this.regionalCellRoleSeg = arena.allocate(ValueLayout.JAVA_BYTE, REGIONAL_LEN);
		this.regionalWaterPresentSeg = arena.allocate(ValueLayout.JAVA_BYTE, REGIONAL_LEN);
		this.regionalCoarseBedSeg = arena.allocate(ValueLayout.JAVA_FLOAT, COARSE_LEN);
		this.regionalCoarseBaseSurfaceSeg = arena.allocate(ValueLayout.JAVA_FLOAT, COARSE_LEN);
		this.regionalCoarseWaterSeg = arena.allocate(ValueLayout.JAVA_BYTE, COARSE_LEN);
		this.regionalMacroBedSeg = arena.allocate(ValueLayout.JAVA_FLOAT, MACRO_LEN);
		this.regionalMacroWaterSeg = arena.allocate(ValueLayout.JAVA_BYTE, MACRO_LEN);
		this.regionalOutHSeg = arena.allocate(ValueLayout.JAVA_FLOAT, REGIONAL_LEN);
		this.regionalOutBedSeg = arena.allocate(ValueLayout.JAVA_FLOAT, REGIONAL_LEN);
		this.regionalOutRoleSeg = arena.allocate(ValueLayout.JAVA_BYTE, REGIONAL_LEN);
		this.regionalOutCoarseHSeg = arena.allocate(ValueLayout.JAVA_FLOAT, COARSE_LEN);
		this.regionalOutCoarseBedSeg = arena.allocate(ValueLayout.JAVA_FLOAT, COARSE_LEN);
		this.regionalOutMacroHSeg = arena.allocate(ValueLayout.JAVA_FLOAT, MACRO_LEN);
		this.regionalOutMacroBedSeg = arena.allocate(ValueLayout.JAVA_FLOAT, MACRO_LEN);
		this.regMetaSeg = arena.allocate(ValueLayout.JAVA_INT, 6);
		this.regMacroMetaSeg = arena.allocate(ValueLayout.JAVA_INT, 3);
		this.regAnchorsSeg = arena.allocate(ValueLayout.JAVA_INT, MAX_ANCHORS * 2L);
		this.regCentersSeg = arena.allocate(ValueLayout.JAVA_INT, MAX_CLUSTERS * 2L);
		this.weatherCellsSeg = arena.allocate(PhysicsNative.WEATHER_CELL_LAYOUT.byteSize() * MAX_WEATHER_CELLS, 8);
		this.weatherSampleSeg = arena.allocate(PhysicsNative.WEATHER_SAMPLE_LAYOUT);
		this.weatherMetaTimeSeg = arena.allocate(ValueLayout.JAVA_FLOAT);
		this.weatherMetaAngleSeg = arena.allocate(ValueLayout.JAVA_FLOAT);
		this.tetherIdsSeg = arena.allocate(ValueLayout.JAVA_INT, 128);
		java.util.Arrays.fill(lastClusterOx, Integer.MAX_VALUE);
		java.util.Arrays.fill(lastClusterOz, Integer.MAX_VALUE);
	}

	public static void initialize() {
		ServerLifecycleEvents.SERVER_STARTED.register(server -> {
			PhysicsWorldManager mgr = new PhysicsWorldManager(server.overworld().getSeed());
			mgr.weatherSavePath = server.getWorldPath(LevelResource.ROOT).resolve("data").resolve("mc-phy-weather.properties");
			mgr.loadWeather();
			INSTANCES.put(server, mgr);
			DeckCollisionHandler.onServerStarted(server);
		});
		ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
			PhysicsWorldManager mgr = INSTANCES.remove(server);
			if (mgr != null) {
				mgr.saveWeather();
				DeckCollisionHandler.onServerStopping(server, mgr.vessels.values());
				mgr.close();
			}
		});
		ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
			PhysicsWorldManager mgr = INSTANCES.get(server);
			DeckCollisionHandler.onPlayerJoin(
				handler.getPlayer(),
				mgr != null ? mgr.vessels.values() : java.util.List.of()
			);
			if (mgr != null) {
				mgr.broadcastWeather(server.overworld());
				if (!mgr.activeTethers.isEmpty()) {
					ServerPlayNetworking.send(handler.getPlayer(), new ModPayloads.TetherSyncPayload(new ArrayList<>(mgr.activeTethers.values())));
				}
			}
		});
		ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
			PhysicsWorldManager mgr = INSTANCES.get(server);
			DeckCollisionHandler.onPlayerDisconnect(
				handler.getPlayer(),
				mgr != null ? mgr.vessels.values() : java.util.List.of()
			);
		});
		ServerTickEvents.END_SERVER_TICK.register(server -> {
			PhysicsWorldManager mgr = INSTANCES.get(server);
			if (mgr != null) {
				mgr.tick(server);
			}
		});
		PlayerBlockBreakEvents.AFTER.register((world, player, pos, state, blockEntity) -> {
			if (world instanceof ServerLevel sl) {
				PhysicsWorldManager mgr = get(sl.getServer());
				if (mgr != null) {
					mgr.invalidateChunkAt(pos.getX(), pos.getZ());
				}
			}
		});
		UseBlockCallback.EVENT.register((player, world, hand, hitResult) -> {
			if (world instanceof ServerLevel sl) {
				PhysicsWorldManager mgr = get(sl.getServer());
				if (mgr != null) {
					BlockPos pos = hitResult.getBlockPos();
					mgr.invalidateChunkAt(pos.getX(), pos.getZ());
				}
			}
			return InteractionResult.PASS;
		});
	}

	public void invalidateChunkAt(int wx, int wz) {
		long key = ((long) (wx >> 4) << 32) | ((wz >> 4) & 0xFFFFFFFFL);
		terrainCache.remove(key);
		java.util.Arrays.fill(lastClusterOx, Integer.MAX_VALUE);
	}

	public static PhysicsWorldManager get(MinecraftServer server) {
		return INSTANCES.get(server);
	}

	public MemorySegment simWorldPtr() {
		return simWorld;
	}

	public void registerVessel(long bodyId, PhysicsVesselEntity entity) {
		vessels.put(bodyId, entity);
	}

	public void removeVessel(long bodyId) {
		vessels.remove(bodyId);
		hfRing.remove(bodyId);
		PhysicsNative.simDisassembleBody(simWorld, bodyId);
		boolean removedAny = activeTethers.entrySet().removeIf(e -> {
			long ba = tetherBodyA.getOrDefault(e.getKey(), 0L);
			long bb = tetherBodyB.getOrDefault(e.getKey(), 0L);
			if (ba == bodyId || bb == bodyId) {
				tetherBodyA.remove(e.getKey());
				tetherBodyB.remove(e.getKey());
				return true;
			}
			return false;
		});
		if (removedAny) {
			broadcastTethersToAll();
		}
	}

	public int addDockMooring(
		ServerLevel level,
		PhysicsVesselEntity vessel,
		short lx,
		short ly,
		short lz,
		float postX,
		float postY,
		float postZ,
		float restLen
	) {
		int id = PhysicsNative.simAddTether(
			simWorld, vessel.getBodyId(), lx, ly, lz,
			0L, (short) 0, (short) 0, (short) 0,
			postX, postY, postZ, restLen
		);
		if (id != 0) {
			activeTethers.put(id, new ModPayloads.TetherEntry(
				id, vessel.getId(), lx, ly, lz,
				-1, (short) 0, (short) 0, (short) 0,
				postX, postY, postZ, restLen
			));
			tetherBodyA.put(id, vessel.getBodyId());
			tetherBodyB.put(id, 0L);
			broadcastTethers(level);
		}
		return id;
	}

	public int addTowLine(
		ServerLevel level,
		PhysicsVesselEntity vesselA,
		short lxA,
		short lyA,
		short lzA,
		PhysicsVesselEntity vesselB,
		short lxB,
		short lyB,
		short lzB,
		float restLen
	) {
		int id = PhysicsNative.simAddTether(
			simWorld, vesselA.getBodyId(), lxA, lyA, lzA,
			vesselB.getBodyId(), lxB, lyB, lzB,
			0.0f, 0.0f, 0.0f, restLen
		);
		if (id != 0) {
			activeTethers.put(id, new ModPayloads.TetherEntry(
				id, vesselA.getId(), lxA, lyA, lzA,
				vesselB.getId(), lxB, lyB, lzB,
				0.0f, 0.0f, 0.0f, restLen
			));
			tetherBodyA.put(id, vesselA.getBodyId());
			tetherBodyB.put(id, vesselB.getBodyId());
			broadcastTethers(level);
		}
		return id;
	}

	public int removeMooringsNearPost(ServerLevel level, float postX, float postY, float postZ) {
		List<Integer> toRemove = new ArrayList<>();
		for (ModPayloads.TetherEntry t : activeTethers.values()) {
			if (t.entityIdB() < 0) {
				float dx = t.worldBX() - postX;
				float dy = t.worldBY() - postY;
				float dz = t.worldBZ() - postZ;
				if (dx * dx + dy * dy + dz * dz < 0.75f) {
					toRemove.add(t.id());
				}
			}
		}
		for (int id : toRemove) {
			PhysicsNative.simRemoveTether(simWorld, id);
			activeTethers.remove(id);
			tetherBodyA.remove(id);
			tetherBodyB.remove(id);
		}
		if (!toRemove.isEmpty()) {
			broadcastTethers(level);
		}
		return toRemove.size();
	}

	public int removeTethersForVessel(ServerLevel level, long bodyId) {
		PhysicsNative.simRemoveTethersForBody(simWorld, bodyId);
		int before = activeTethers.size();
		activeTethers.entrySet().removeIf(e -> {
			long ba = tetherBodyA.getOrDefault(e.getKey(), 0L);
			long bb = tetherBodyB.getOrDefault(e.getKey(), 0L);
			if (ba == bodyId || bb == bodyId) {
				tetherBodyA.remove(e.getKey());
				tetherBodyB.remove(e.getKey());
				return true;
			}
			return false;
		});
		int removed = before - activeTethers.size();
		if (removed > 0) {
			broadcastTethers(level);
		}
		return removed;
	}

	private void broadcastTethers(ServerLevel level) {
		ModPayloads.TetherSyncPayload payload = new ModPayloads.TetherSyncPayload(new ArrayList<>(activeTethers.values()));
		for (ServerPlayer player : level.players()) {
			ServerPlayNetworking.send(player, payload);
		}
	}

	private void broadcastTethersToAll() {
		ModPayloads.TetherSyncPayload payload = new ModPayloads.TetherSyncPayload(new ArrayList<>(activeTethers.values()));
		for (PhysicsVesselEntity v : vessels.values()) {
			if (v.level() instanceof ServerLevel sl) {
				for (ServerPlayer player : sl.players()) {
					ServerPlayNetworking.send(player, payload);
				}
				break;
			}
		}
	}

	public boolean updateVesselVoxels(long bodyId, List<ModPayloads.VoxelEntry> voxels) {
		if (voxels.isEmpty()) {
			return false;
		}
		try (Arena tempArena = Arena.ofConfined()) {
			long stride = PhysicsNative.VOXEL_INPUT_LAYOUT.byteSize();
			MemorySegment voxelsSeg = tempArena.allocate(stride * voxels.size(), 4);
			for (int i = 0; i < voxels.size(); i++) {
				ModPayloads.VoxelEntry v = voxels.get(i);
				BlockState bs = Block.stateById(v.blockStateId());
				long base = i * stride;
				voxelsSeg.set(ValueLayout.JAVA_SHORT, base, v.lx());
				voxelsSeg.set(ValueLayout.JAVA_SHORT, base + 2, v.ly());
				voxelsSeg.set(ValueLayout.JAVA_SHORT, base + 4, v.lz());
				voxelsSeg.set(ValueLayout.JAVA_SHORT, base + 6, (short) v.blockStateId());
				voxelsSeg.set(ValueLayout.JAVA_FLOAT, base + 8, PhysicsHelmBlock.densityFor(bs));
				voxelsSeg.set(ValueLayout.JAVA_INT, base + 12, v.flags());
			}
			return PhysicsNative.simUpdateVoxels(simWorld, bodyId, voxelsSeg, voxels.size()) == 0;
		}
	}

	public long rehydrateVessel(PhysicsVesselEntity vessel) {
		List<ModPayloads.VoxelEntry> voxels = vessel.getVoxels();
		if (voxels.isEmpty()) {
			return 0L;
		}
		try (Arena tempArena = Arena.ofConfined()) {
			MemorySegment originSeg = tempArena.allocate(ValueLayout.JAVA_INT, 3);
			originSeg.setAtIndex(ValueLayout.JAVA_INT, 0, (int) Math.floor(vessel.getX()));
			originSeg.setAtIndex(ValueLayout.JAVA_INT, 1, (int) Math.floor(vessel.getY()));
			originSeg.setAtIndex(ValueLayout.JAVA_INT, 2, (int) Math.floor(vessel.getZ()));

			long stride = PhysicsNative.VOXEL_INPUT_LAYOUT.byteSize();
			MemorySegment voxelsSeg = tempArena.allocate(stride * voxels.size(), 4);
			for (int i = 0; i < voxels.size(); i++) {
				ModPayloads.VoxelEntry v = voxels.get(i);
				BlockState bs = Block.stateById(v.blockStateId());
				long base = i * stride;
				voxelsSeg.set(ValueLayout.JAVA_SHORT, base, v.lx());
				voxelsSeg.set(ValueLayout.JAVA_SHORT, base + 2, v.ly());
				voxelsSeg.set(ValueLayout.JAVA_SHORT, base + 4, v.lz());
				voxelsSeg.set(ValueLayout.JAVA_SHORT, base + 6, (short) v.blockStateId());
				voxelsSeg.set(ValueLayout.JAVA_FLOAT, base + 8, PhysicsHelmBlock.densityFor(bs));
				voxelsSeg.set(ValueLayout.JAVA_INT, base + 12, v.flags());
			}

			MemorySegment outId = tempArena.allocate(ValueLayout.JAVA_LONG);
			MemorySegment outAbort = tempArena.allocate(ValueLayout.JAVA_INT, 3);
			int rc = PhysicsNative.simAssembleBody(simWorld, originSeg, voxelsSeg, voxels.size(), outId, outAbort);
			if (rc != 0) {
				return 0L;
			}
			long bodyId = outId.get(ValueLayout.JAVA_LONG, 0);

			MemorySegment posSeg = tempArena.allocate(ValueLayout.JAVA_DOUBLE, 3);
			posSeg.setAtIndex(ValueLayout.JAVA_DOUBLE, 0, vessel.getX());
			posSeg.setAtIndex(ValueLayout.JAVA_DOUBLE, 1, vessel.getY());
			posSeg.setAtIndex(ValueLayout.JAVA_DOUBLE, 2, vessel.getZ());

			MemorySegment rotSeg = tempArena.allocate(ValueLayout.JAVA_FLOAT, 4);
			rotSeg.setAtIndex(ValueLayout.JAVA_FLOAT, 0, vessel.getRotation().x);
			rotSeg.setAtIndex(ValueLayout.JAVA_FLOAT, 1, vessel.getRotation().y);
			rotSeg.setAtIndex(ValueLayout.JAVA_FLOAT, 2, vessel.getRotation().z);
			rotSeg.setAtIndex(ValueLayout.JAVA_FLOAT, 3, vessel.getRotation().w);

			MemorySegment lvSeg = tempArena.allocate(ValueLayout.JAVA_FLOAT, 3);
			lvSeg.setAtIndex(ValueLayout.JAVA_FLOAT, 0, vessel.getLinVel().x);
			lvSeg.setAtIndex(ValueLayout.JAVA_FLOAT, 1, vessel.getLinVel().y);
			lvSeg.setAtIndex(ValueLayout.JAVA_FLOAT, 2, vessel.getLinVel().z);

			MemorySegment avSeg = tempArena.allocate(ValueLayout.JAVA_FLOAT, 3);
			avSeg.setAtIndex(ValueLayout.JAVA_FLOAT, 0, vessel.getAngVel().x);
			avSeg.setAtIndex(ValueLayout.JAVA_FLOAT, 1, vessel.getAngVel().y);
			avSeg.setAtIndex(ValueLayout.JAVA_FLOAT, 2, vessel.getAngVel().z);

			PhysicsNative.simSetBodyState(simWorld, bodyId, posSeg, rotSeg, lvSeg, avSeg);
			registerVessel(bodyId, vessel);
			return bodyId;
		}
	}

	public void applyControl(long bodyId, float throttle, float rudder, float verticalLift) {
		controlInputSeg.set(ValueLayout.JAVA_LONG, 0, bodyId);
		controlInputSeg.set(ValueLayout.JAVA_FLOAT, 8, throttle);
		controlInputSeg.set(ValueLayout.JAVA_FLOAT, 12, rudder);
		controlInputSeg.set(ValueLayout.JAVA_FLOAT, 16, verticalLift);
		PhysicsNative.simApplyControl(simWorld, controlInputSeg);
	}

	public void applyImpulseAtPoint(
		long bodyId,
		float ix,
		float iy,
		float iz,
		float px,
		float py,
		float pz
	) {
		PhysicsNative.simApplyImpulseAtPoint(simWorld, bodyId, ix, iy, iz, px, py, pz);
	}

	public float bailVessel(long bodyId, float amount) {
		return PhysicsNative.simBailWater(simWorld, bodyId, amount);
	}

	public float pourVessel(long bodyId, float amount) {
		return PhysicsNative.simPourWater(simWorld, bodyId, amount);
	}

	public float modifyRegionalWater(double worldX, double worldZ, float deltaVolume) {
		return PhysicsNative.simModifyRegionalWater(simWorld, (float) worldX, (float) worldZ, deltaVolume);
	}

	public float sampleWaveHeight(double worldX, double worldZ, float fallback) {
		return PhysicsNative.simSampleRegionalWaveHeight(simWorld, (float) worldX, (float) worldZ, fallback);
	}

	public float getSeaLevel() {
		return boundaryHeightSeg.get(ValueLayout.JAVA_FLOAT, 0);
	}

	private void tick(MinecraftServer server) {
		tickCounter++;
		ServerLevel overworld = server.overworld();
		if (overworld.players().isEmpty() && vessels.isEmpty()) {
			return;
		}

		syncRegionalBed(overworld);
		if (!vessels.isEmpty()) {
			syncTerrainColliders();
			sampleAmbientWaterLevel();
		}

		float rain = overworld.getRainLevel(1.0f);
		float thunder = overworld.getThunderLevel(1.0f);
		PhysicsNative.simStepWeather(simWorld, 0.05f, boundaryHeightSeg, rain, thunder);

		if (!overworld.players().isEmpty()) {
			waveBroadcastAccum++;
			if (waveBroadcastAccum >= WAVE_BROADCAST_INTERVAL_TICKS) {
				waveBroadcastAccum = 0;
				broadcastRegionalWaves(overworld);
			}
		}
		if ((tickCounter % 10) == 0 && !overworld.players().isEmpty()) {
			broadcastWeather(overworld);
			syncSnappedTethers(overworld);
		}
		if ((tickCounter % 600) == 0) {
			saveWeather();
		}

		if (vessels.isEmpty()) {
			for (ServerLevel level : server.getAllLevels()) {
				DeckCollisionHandler.tickPlayers(level, vessels.values());
			}
			return;
		}

		int count = PhysicsNative.simReadOutputs(simWorld, outBodiesSeg, MAX_BODIES, outHfPoolSeg);
		long stride = PhysicsNative.BODY_TRANSFORM_OUT_LAYOUT.byteSize();
		int hfSlot = hfRingParity++ & 3;

		for (int i = 0; i < count; i++) {
			long base = i * stride;
			long bodyId = outBodiesSeg.get(ValueLayout.JAVA_LONG, base);
			PhysicsVesselEntity vessel = vessels.get(bodyId);
			if (vessel == null || vessel.isRemoved()) {
				continue;
			}

			double px = outBodiesSeg.get(ValueLayout.JAVA_DOUBLE, base + 8);
			double py = outBodiesSeg.get(ValueLayout.JAVA_DOUBLE, base + 16);
			double pz = outBodiesSeg.get(ValueLayout.JAVA_DOUBLE, base + 24);
			float qx = outBodiesSeg.get(ValueLayout.JAVA_FLOAT, base + 32);
			float qy = outBodiesSeg.get(ValueLayout.JAVA_FLOAT, base + 36);
			float qz = outBodiesSeg.get(ValueLayout.JAVA_FLOAT, base + 40);
			float qw = outBodiesSeg.get(ValueLayout.JAVA_FLOAT, base + 44);
			float vx = outBodiesSeg.get(ValueLayout.JAVA_FLOAT, base + 48);
			float vy = outBodiesSeg.get(ValueLayout.JAVA_FLOAT, base + 52);
			float vz = outBodiesSeg.get(ValueLayout.JAVA_FLOAT, base + 56);
			float wx = outBodiesSeg.get(ValueLayout.JAVA_FLOAT, base + 60);
			float wy = outBodiesSeg.get(ValueLayout.JAVA_FLOAT, base + 64);
			float wz = outBodiesSeg.get(ValueLayout.JAVA_FLOAT, base + 68);
			int hfOriginX = outBodiesSeg.get(ValueLayout.JAVA_INT, base + 72);
			int hfOriginZ = outBodiesSeg.get(ValueLayout.JAVA_INT, base + 76);
			int hfSizeX = Short.toUnsignedInt(outBodiesSeg.get(ValueLayout.JAVA_SHORT, base + 80));
			int hfSizeZ = Short.toUnsignedInt(outBodiesSeg.get(ValueLayout.JAVA_SHORT, base + 82));
			int hfByteOffset = outBodiesSeg.get(ValueLayout.JAVA_INT, base + 84);

			int hfLen = hfSizeX * hfSizeZ;
			float[][] ring = hfRing.computeIfAbsent(bodyId, k -> new float[4][]);
			float[] hf = ring[hfSlot];
			if (hf == null || hf.length != hfLen) {
				hf = new float[hfLen];
				ring[hfSlot] = hf;
			}
			MemorySegment.copy(outHfPoolSeg, ValueLayout.JAVA_FLOAT, hfByteOffset, hf, 0, hfLen);

			float floodFrac = 0.0f;
			float floodWaterY = 53.0f;
			boolean isWreck = false;
			if (PhysicsNative.simReadFloodState(simWorld, bodyId, floodFracSeg, floodYSeg, isWreckSeg) != 0) {
				floodFrac = floodFracSeg.get(ValueLayout.JAVA_FLOAT, 0);
				floodWaterY = floodYSeg.get(ValueLayout.JAVA_FLOAT, 0);
				isWreck = isWreckSeg.get(ValueLayout.JAVA_BYTE, 0) != 0;
			}

			float seaLevel = boundaryHeightSeg.get(ValueLayout.JAVA_FLOAT, 0);
			vessel.applySimState(
				px, py, pz,
				qx, qy, qz, qw,
				vx, vy, vz,
				wx, wy, wz,
				hfOriginX, hfOriginZ, hfSizeX, hfSizeZ, hf,
				floodFrac, floodWaterY, seaLevel, isWreck
			);
			vessel.broadcastSync(false);
		}

		for (ServerLevel level : server.getAllLevels()) {
			DeckCollisionHandler.tickPlayers(level, vessels.values());
		}
	}

	private void syncRegionalBed(ServerLevel level) {
		int anchorCount = 0;
		for (ServerPlayer player : level.players()) {
			if (anchorCount >= MAX_ANCHORS) {
				break;
			}
			regAnchorsSeg.setAtIndex(ValueLayout.JAVA_INT, anchorCount * 2L, (int) Math.floor(player.getX()));
			regAnchorsSeg.setAtIndex(ValueLayout.JAVA_INT, anchorCount * 2L + 1, (int) Math.floor(player.getZ()));
			anchorCount++;
		}
		for (PhysicsVesselEntity vessel : vessels.values()) {
			if (vessel.isRemoved() || anchorCount >= MAX_ANCHORS) {
				break;
			}
			regAnchorsSeg.setAtIndex(ValueLayout.JAVA_INT, anchorCount * 2L, (int) Math.floor(vessel.getX()));
			regAnchorsSeg.setAtIndex(ValueLayout.JAVA_INT, anchorCount * 2L + 1, (int) Math.floor(vessel.getZ()));
			anchorCount++;
		}
		if (anchorCount == 0) {
			activeClusterCount = 0;
			return;
		}

		activeClusterCount = PhysicsNative.simSyncRegionalClusters(
			simWorld, regAnchorsSeg, anchorCount, regCentersSeg, MAX_CLUSTERS
		);
		float seaLevel = boundaryHeightSeg.get(ValueLayout.JAVA_FLOAT, 0);
		int minAnchorY = (int) Math.floor(seaLevel);
		int maxAnchorY = (int) Math.floor(seaLevel);
		for (ServerPlayer player : level.players()) {
			int py = (int) Math.floor(player.getY());
			minAnchorY = Math.min(minAnchorY, py);
			maxAnchorY = Math.max(maxAnchorY, py);
		}
		int deepMinY = ((minAnchorY - 8) >> 3) << 3;
		int maxY = (((maxAnchorY + 10) + 7) >> 3) << 3;
		int half = REGIONAL_SIZE / 2;
		int coarseHalfSpan = (COARSE_SIZE * COARSE_STEP) / 2;
		BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
		chunkScanBudget = terrainCache.isEmpty() ? 6 : 2;
		boolean wasPendingResync = pendingBedResync;
		pendingBedResync = false;

		float[] fineBed = this.regFineBed;
		float[] fineSurf = this.regFineSurf;
		byte[] fineTag = this.regFineTag;
		byte[] fineRole = this.regFineRole;
		boolean[] visited = this.regVisited;
		int[] queue = this.regQueue;
		boolean[] hasVessel = this.regHasVessel;

		for (int c = 0; c < activeClusterCount; c++) {
			int cx = regCentersSeg.getAtIndex(ValueLayout.JAVA_INT, c * 2L);
			int cz = regCentersSeg.getAtIndex(ValueLayout.JAVA_INT, c * 2L + 1);
			clusterCentersX[c] = cx;
			clusterCentersZ[c] = cz;

			int ox = Math.floorDiv(cx - half, 16) * 16;
			int oz = Math.floorDiv(cz - half, 16) * 16;
			boolean moved = ox != lastClusterOx[c] || oz != lastClusterOz[c];
			if (!moved && !wasPendingResync && ((tickCounter + c * 3) % 20) != 1) {
				continue;
			}
			lastClusterOx[c] = ox;
			lastClusterOz[c] = oz;

			for (int x = 0; x < REGIONAL_SIZE; x++) {
				int wx = ox + x;
				for (int z = 0; z < REGIONAL_SIZE; z++) {
					int wz = oz + z;
					int chunkX = wx >> 4;
					int chunkZ = wz >> 4;
					CachedChunk chunk = level.hasChunk(chunkX, chunkZ)
						? getOrScanChunk(level, chunkX, chunkZ, deepMinY, maxY, cursor, false)
						: null;
					int idx = x * REGIONAL_SIZE + z;
					if (chunk != null) {
						int localIdx = ((wx & 15) << 4) | (wz & 15);
						fineBed[idx] = chunk.bedY[localIdx];
						fineSurf[idx] = chunk.surfaceY[localIdx];
						fineTag[idx] = chunk.waterTag[localIdx];
					} else {
						cursor.set(wx, (int) Math.floor(seaLevel), wz);
						boolean isOcean = level.getBiome(cursor).is(BiomeTags.IS_OCEAN);
						fineBed[idx] = isOcean ? (seaLevel - 6.0f) : (seaLevel + 4.0f);
						fineSurf[idx] = seaLevel;
						fineTag[idx] = (byte) (isOcean ? 3 : 0);
					}
					fineRole[idx] = 0;
					visited[idx] = false;
				}
			}

			// Mark cells containing active vessels so even small pools with a craft promote cleanly
			java.util.Arrays.fill(hasVessel, false);
			for (PhysicsVesselEntity v : vessels.values()) {
				if (v.isRemoved()) {
					continue;
				}
				int vx = (int) Math.floor(v.getX()) - ox;
				int vz = (int) Math.floor(v.getZ()) - oz;
				if (vx >= 0 && vz >= 0 && vx < REGIONAL_SIZE && vz < REGIONAL_SIZE) {
					hasVessel[vx * REGIONAL_SIZE + vz] = true;
				}
			}

			// Bounded 4-neighbor BFS over resting source water (tag >= 2).
			// Strictly stops at flowing/non-source water (tag <= 1), |surfaceY step| > 0.5m,
			// and river-vs-ocean boundaries (tag == 4 vs tag == 3) so rivers, lakes, ponds,
			// and oceans each keep their own physical behavior.
			for (int start = 0; start < REGIONAL_LEN; start++) {
				if (visited[start] || fineTag[start] < 2) {
					continue;
				}
				boolean isRiverSeed = fineTag[start] == 4;
				visited[start] = true;
				int head = 0;
				int tail = 0;
				queue[tail++] = start;
				int oceanCells = 0;
				boolean vesselInside = false;

				while (head < tail) {
					int u = queue[head++];
					if (fineTag[u] == 3) {
						oceanCells++;
					}
					if (hasVessel[u]) {
						vesselInside = true;
					}
					int ux = u / REGIONAL_SIZE;
					int uz = u % REGIONAL_SIZE;
					float su = fineSurf[u];
					int[] nbrs = {
						ux > 0 ? (ux - 1) * REGIONAL_SIZE + uz : -1,
						ux + 1 < REGIONAL_SIZE ? (ux + 1) * REGIONAL_SIZE + uz : -1,
						uz > 0 ? ux * REGIONAL_SIZE + (uz - 1) : -1,
						uz + 1 < REGIONAL_SIZE ? ux * REGIONAL_SIZE + (uz + 1) : -1
					};
					for (int v : nbrs) {
						if (v < 0 || visited[v] || fineTag[v] < 2) {
							continue;
						}
						// Keep rivers (tag == 4) distinct from oceans/lakes
						if ((fineTag[v] == 4) != isRiverSeed) {
							continue;
						}
						if (Math.abs(fineSurf[v] - su) <= 0.5f) {
							visited[v] = true;
							queue[tail++] = v;
						}
					}
				}

				if (isRiverSeed) {
					if (tail < 16 && !vesselInside) {
						continue;
					}
					for (int i = 0; i < tail; i++) {
						fineRole[queue[i]] = 4; // River: gentle current ripples, zero storm surge
					}
				} else if (oceanCells > 0) {
					boolean promoteAll = oceanCells >= 16 && (oceanCells * 100) >= (tail * 50);
					for (int i = 0; i < tail; i++) {
						int qIdx = queue[i];
						if (promoteAll || fineTag[qIdx] == 3) {
							fineRole[qIdx] = 3; // Open ocean: full directional swells & storm surge
						} else if (tail >= 32 || vesselInside) {
							fineRole[qIdx] = 2; // Connected inland lake/basin: let PDE choke surge naturally
						}
					}
				} else if (tail >= 32 || vesselInside) {
					for (int i = 0; i < tail; i++) {
						fineRole[queue[i]] = 2; // Enclosed lake / pond: gentle wind ripples, zero surge
					}
				}
			}

			// Expand shore_mask (role = 1) onto low coastal beaches up to 8 blocks inland
			// strictly from open-ocean shores (role == 3), never from enclosed ponds/lakes.
			int shoreHead = 0;
			int shoreTail = 0;
			int[] shoreDist = new int[REGIONAL_LEN];
			for (int i = 0; i < REGIONAL_LEN; i++) {
				if (fineRole[i] == 3) {
					queue[shoreTail] = i;
					shoreDist[i] = 0;
					shoreTail++;
				}
			}
			while (shoreHead < shoreTail) {
				int u = queue[shoreHead++];
				int d = shoreDist[u];
				if (d >= 8) {
					continue;
				}
				int ux = u / REGIONAL_SIZE;
				int uz = u % REGIONAL_SIZE;
				float base = fineSurf[u];
				int[] nbrs = {
					ux > 0 ? (ux - 1) * REGIONAL_SIZE + uz : -1,
					ux + 1 < REGIONAL_SIZE ? (ux + 1) * REGIONAL_SIZE + uz : -1,
					uz > 0 ? ux * REGIONAL_SIZE + (uz - 1) : -1,
					uz + 1 < REGIONAL_SIZE ? ux * REGIONAL_SIZE + (uz + 1) : -1
				};
				for (int v : nbrs) {
					if (v >= 0 && fineRole[v] == 0 && fineTag[v] == 0 && fineBed[v] <= base + 1.5f) {
						fineRole[v] = 1;
						fineSurf[v] = base;
						shoreDist[v] = d + 1;
						queue[shoreTail++] = v;
					}
				}
			}

			for (int i = 0; i < REGIONAL_LEN; i++) {
				regionalBedSeg.setAtIndex(ValueLayout.JAVA_FLOAT, i, fineBed[i]);
				regionalBaseSurfaceSeg.setAtIndex(ValueLayout.JAVA_FLOAT, i, fineSurf[i]);
				regionalCellRoleSeg.setAtIndex(ValueLayout.JAVA_BYTE, i, fineRole[i]);
				regionalWaterPresentSeg.setAtIndex(ValueLayout.JAVA_BYTE, i, (byte) (fineTag[i] == 3 ? 2 : (fineTag[i] >= 2 ? 1 : 0)));
			}

			int cox = Math.floorDiv(cx - coarseHalfSpan, 16) * 16;
			int coz = Math.floorDiv(cz - coarseHalfSpan, 16) * 16;
			int halfStep = COARSE_STEP / 2;
			for (int x = 0; x < COARSE_SIZE; x++) {
				int wx = cox + x * COARSE_STEP + halfStep;
				for (int z = 0; z < COARSE_SIZE; z++) {
					int wz = coz + z * COARSE_STEP + halfStep;
					int chunkX = wx >> 4;
					int chunkZ = wz >> 4;
					long cidx = (long) x * COARSE_SIZE + z;
					if (level.hasChunk(chunkX, chunkZ)) {
						CachedChunk chunk = getOrScanChunk(level, chunkX, chunkZ, deepMinY, maxY, cursor, false);
						if (chunk != null) {
							int localIdx = ((wx & 15) << 4) | (wz & 15);
							regionalCoarseBedSeg.setAtIndex(ValueLayout.JAVA_FLOAT, cidx, chunk.bedY[localIdx]);
							byte ct = chunk.waterTag[localIdx];
							float csurf = ct >= 2 ? chunk.surfaceY[localIdx] : seaLevel;
							regionalCoarseBaseSurfaceSeg.setAtIndex(ValueLayout.JAVA_FLOAT, cidx, csurf);
							regionalCoarseWaterSeg.setAtIndex(ValueLayout.JAVA_BYTE, cidx, (byte) (ct == 3 ? 2 : (ct >= 2 ? 1 : 0)));
						} else {
							cursor.set(wx, (int) Math.floor(seaLevel), wz);
							boolean isOcean = level.getBiome(cursor).is(BiomeTags.IS_OCEAN);
							regionalCoarseBedSeg.setAtIndex(ValueLayout.JAVA_FLOAT, cidx, isOcean ? (seaLevel - 6.0f) : (seaLevel + 4.0f));
							regionalCoarseBaseSurfaceSeg.setAtIndex(ValueLayout.JAVA_FLOAT, cidx, seaLevel);
							regionalCoarseWaterSeg.setAtIndex(ValueLayout.JAVA_BYTE, cidx, (byte) (isOcean ? 2 : 0));
						}
					} else {
						cursor.set(wx, (int) Math.floor(seaLevel), wz);
						boolean isOcean = level.getBiome(cursor).is(BiomeTags.IS_OCEAN);
						regionalCoarseBedSeg.setAtIndex(ValueLayout.JAVA_FLOAT, cidx, isOcean ? (seaLevel - 6.0f) : (seaLevel + 4.0f));
						regionalCoarseBaseSurfaceSeg.setAtIndex(ValueLayout.JAVA_FLOAT, cidx, seaLevel);
						regionalCoarseWaterSeg.setAtIndex(ValueLayout.JAVA_BYTE, cidx, (byte) (isOcean ? 2 : 0));
					}
				}
			}

			// Tier-0 map-scale macro ocean map (64x64 chunks = 1024x1024 blocks, 1 cell per chunk,
			// sampled purely via biome for unloaded chunks so it reaches far past visual range).
			int macroHalfSpan = (MACRO_SIZE * MACRO_STEP) / 2;
			int mox = Math.floorDiv(cx - macroHalfSpan, 16) * 16;
			int moz = Math.floorDiv(cz - macroHalfSpan, 16) * 16;
			for (int x = 0; x < MACRO_SIZE; x++) {
				int wx = mox + x * MACRO_STEP + 8;
				for (int z = 0; z < MACRO_SIZE; z++) {
					int wz = moz + z * MACRO_STEP + 8;
					long midx = (long) x * MACRO_SIZE + z;
					boolean isOcean = false;
					int chunkX = wx >> 4;
					int chunkZ = wz >> 4;
					if (level.hasChunk(chunkX, chunkZ)) {
						CachedChunk chunk = getOrScanChunk(level, chunkX, chunkZ, deepMinY, maxY, cursor, false);
						if (chunk != null) {
							// Check 4 quadrant samples so coastal chunks don't pop at the Mid/Macro border
							isOcean = chunk.waterTag[(4 << 4) | 4] >= 2
								|| chunk.waterTag[(4 << 4) | 12] >= 2
								|| chunk.waterTag[(12 << 4) | 4] >= 2
								|| chunk.waterTag[(12 << 4) | 12] >= 2;
						} else {
							cursor.set(wx, (int) Math.floor(seaLevel), wz);
							isOcean = level.getBiome(cursor).is(BiomeTags.IS_OCEAN);
						}
					} else {
						cursor.set(wx, (int) Math.floor(seaLevel), wz);
						isOcean = level.getBiome(cursor).is(BiomeTags.IS_OCEAN);
					}
					regionalMacroBedSeg.setAtIndex(ValueLayout.JAVA_FLOAT, midx, isOcean ? (seaLevel - 6.0f) : (seaLevel + 4.0f));
					regionalMacroWaterSeg.setAtIndex(ValueLayout.JAVA_BYTE, midx, (byte) (isOcean ? 2 : 0));
				}
			}

			PhysicsNative.simUpdateRegionalClusterMacro(
				simWorld, c, mox, moz,
				regionalMacroBedSeg, regionalMacroWaterSeg, MACRO_LEN, seaLevel
			);
			PhysicsNative.simUpdateRegionalClusterBed(
				simWorld, c, ox, oz,
				regionalBedSeg, regionalBaseSurfaceSeg, regionalCellRoleSeg, regionalWaterPresentSeg, REGIONAL_LEN,
				cox, coz, regionalCoarseBedSeg, regionalCoarseBaseSurfaceSeg, regionalCoarseWaterSeg, COARSE_LEN,
				seaLevel
			);
		}
	}

	private CachedChunk getOrScanChunk(
		ServerLevel level,
		int chunkX,
		int chunkZ,
		int minY,
		int maxY,
		BlockPos.MutableBlockPos cursor,
		boolean required
	) {
		long key = ((long) chunkX << 32) | (chunkZ & 0xFFFFFFFFL);
		CachedChunk cached = terrainCache.get(key);
		if (cached != null && (tickCounter - cached.lastRefreshTick) < 100
			&& cached.minY <= minY && cached.maxY >= maxY) {
			return cached;
		}
		if (!required && chunkScanBudget <= 0) {
			pendingBedResync = true;
			return cached; // returns stale cached if expired, or null if never scanned yet
		}
		if (cached != null && !required && chunkScanBudget <= 0) {
			pendingBedResync = true;
			return cached;
		}
		chunkScanBudget--;
		boolean isNew = false;
		if (cached == null) {
			isNew = true;
			if (terrainCache.size() > 1500) {
				int cutoff = tickCounter - 400;
				terrainCache.entrySet().removeIf(e -> e.getValue().lastRefreshTick < cutoff);
				if (terrainCache.size() > 1800) {
					terrainCache.clear();
				}
			}
			cached = new CachedChunk();
			terrainCache.put(key, cached);
		}
		cached.minY = minY;
		cached.maxY = maxY;
		// Stagger initial refresh ticks so chunks don't all expire on the exact same tick every 5s
		cached.lastRefreshTick = isNew
			? tickCounter - (int) (((chunkX * 73856093L) ^ (chunkZ * 19349663L)) & 63)
			: tickCounter;

		int baseX = chunkX << 4;
		int baseZ = chunkZ << 4;
		for (int lx = 0; lx < 16; lx++) {
			int wx = baseX + lx;
			for (int lz = 0; lz < 16; lz++) {
				int wz = baseZ + lz;
				float bed = minY;
				float surf = 0.0f;
				boolean hasWater = false;
				boolean isSource = false;
				int surfYBlock = maxY;
				for (int y = maxY; y >= minY; y--) {
					cursor.set(wx, y, wz);
					BlockState bs = level.getBlockState(cursor);
					FluidState fs = bs.getFluidState();
					boolean waterlogged = bs.hasProperty(BlockStateProperties.WATERLOGGED)
						&& bs.getValue(BlockStateProperties.WATERLOGGED);
					if (!hasWater && (fs.is(FluidTags.WATER) || waterlogged)) {
						hasWater = true;
						isSource = fs.isSource() || waterlogged;
						surf = y + (waterlogged ? 0.8889f : fs.getHeight(level, cursor));
						surfYBlock = y;
					}
					// Skip replaceable underwater plants/kelp/seagrass (empty collision shape);
					// treat waterlogged slabs/fences as water-bearing columns above solid bed.
					if (!bs.getCollisionShape(level, cursor).isEmpty() && !waterlogged) {
						bed = y + 1.0f;
						break;
					}
				}
				byte tag = 0;
				if (hasWater) {
					if (!isSource) {
						tag = 1; // Flowing waterfall / stream: stop basin BFS here
					} else {
						cursor.set(wx, surfYBlock, wz);
						var biome = level.getBiome(cursor);
						if (biome.is(BiomeTags.IS_OCEAN)) {
							tag = 3;
						} else if (biome.is(BiomeTags.IS_RIVER)) {
							tag = 4;
						} else {
							tag = 2;
						}
					}
				}
				int localIdx = (lx << 4) | lz;
				cached.bedY[localIdx] = bed;
				cached.surfaceY[localIdx] = surf;
				cached.waterTag[localIdx] = tag;
			}
		}
		return cached;
	}

	private void broadcastRegionalWaves(ServerLevel level) {
		if (activeClusterCount <= 0 || level.players().isEmpty()) {
			return;
		}
		float seaLevel = boundaryHeightSeg.get(ValueLayout.JAVA_FLOAT, 0);

		for (int c = 0; c < activeClusterCount; c++) {
			int count = PhysicsNative.simReadRegionalClusterWaves(
				simWorld, c,
				regionalOutHSeg, regionalOutBedSeg, regionalOutRoleSeg, REGIONAL_LEN,
				regionalOutCoarseHSeg, regionalOutCoarseBedSeg, COARSE_LEN,
				regMetaSeg
			);
			if (count <= 0) {
				continue;
			}
			int ox = regMetaSeg.getAtIndex(ValueLayout.JAVA_INT, 0);
			int oz = regMetaSeg.getAtIndex(ValueLayout.JAVA_INT, 1);
			int sx = regMetaSeg.getAtIndex(ValueLayout.JAVA_INT, 2);
			int cox = regMetaSeg.getAtIndex(ValueLayout.JAVA_INT, 3);
			int coz = regMetaSeg.getAtIndex(ValueLayout.JAVA_INT, 4);
			int cs = regMetaSeg.getAtIndex(ValueLayout.JAVA_INT, 5);
			int clen = cs * cs;

			float[] h = new float[count];
			byte[] wetMask = new byte[(count + 7) / 8];
			byte[] claimedMask = new byte[(count + 7) / 8];
			for (int i = 0; i < count; i++) {
				float hi = regionalOutHSeg.getAtIndex(ValueLayout.JAVA_FLOAT, i);
				float bi = regionalOutBedSeg.getAtIndex(ValueLayout.JAVA_FLOAT, i);
				byte role = regionalOutRoleSeg.getAtIndex(ValueLayout.JAVA_BYTE, i);
				h[i] = hi;
				if (hi > bi + 0.015f) {
					wetMask[i >> 3] |= (byte) (1 << (i & 7));
				}
				if (role >= 2) {
					claimedMask[i >> 3] |= (byte) (1 << (i & 7));
				}
			}

			float[] ch = new float[clen];
			byte[] coarseWetMask = new byte[(clen + 7) / 8];
			for (int i = 0; i < clen; i++) {
				float hi = regionalOutCoarseHSeg.getAtIndex(ValueLayout.JAVA_FLOAT, i);
				float bi = regionalOutCoarseBedSeg.getAtIndex(ValueLayout.JAVA_FLOAT, i);
				ch[i] = hi;
				if (hi > bi + 0.015f) {
					coarseWetMask[i >> 3] |= (byte) (1 << (i & 7));
				}
			}

			int mcount = PhysicsNative.simReadRegionalClusterMacro(
				simWorld, c, regionalOutMacroHSeg, regionalOutMacroBedSeg, MACRO_LEN, regMacroMetaSeg
			);
			int mox = regMacroMetaSeg.getAtIndex(ValueLayout.JAVA_INT, 0);
			int moz = regMacroMetaSeg.getAtIndex(ValueLayout.JAVA_INT, 1);
			int ms = regMacroMetaSeg.getAtIndex(ValueLayout.JAVA_INT, 2);
			int mlen = Math.max(0, mcount);
			float[] mh = new float[mlen];
			byte[] macroWetMask = new byte[(mlen + 7) / 8];
			for (int i = 0; i < mlen; i++) {
				float hi = regionalOutMacroHSeg.getAtIndex(ValueLayout.JAVA_FLOAT, i);
				float bi = regionalOutMacroBedSeg.getAtIndex(ValueLayout.JAVA_FLOAT, i);
				mh[i] = hi;
				if (hi > bi + 0.015f) {
					macroWetMask[i >> 3] |= (byte) (1 << (i & 7));
				}
			}

			ModPayloads.RegionalWavePayload payload = new ModPayloads.RegionalWavePayload(
				ox, oz, sx, sx,
				cox, coz, cs,
				mox, moz, ms,
				seaLevel, h, wetMask, claimedMask,
				ch, coarseWetMask,
				mh, macroWetMask
			);
			int centerX = clusterCentersX[c];
			int centerZ = clusterCentersZ[c];
			for (ServerPlayer player : level.players()) {
				int dx = (int) Math.floor(player.getX()) - centerX;
				int dz = (int) Math.floor(player.getZ()) - centerZ;
				// Only send this cluster to players within its horizon (or nearest cluster)
				if (activeClusterCount == 1 || (dx * dx + dz * dz) <= (140 * 140)) {
					ServerPlayNetworking.send(player, payload);
				}
			}
		}
	}

	private void syncSnappedTethers(ServerLevel overworld) {
		if (activeTethers.isEmpty()) {
			return;
		}
		int count = PhysicsNative.simGetTethers(simWorld, tetherIdsSeg, 128);
		java.util.Set<Integer> live = new java.util.HashSet<>(count);
		for (int i = 0; i < count; i++) {
			live.add(tetherIdsSeg.getAtIndex(ValueLayout.JAVA_INT, i));
		}
		boolean anySnapped = activeTethers.entrySet().removeIf(e -> {
			if (!live.contains(e.getKey())) {
				long ba = tetherBodyA.getOrDefault(e.getKey(), 0L);
				PhysicsVesselEntity va = vessels.get(ba);
				if (va != null) {
					overworld.playSound(
						null, va.getX(), va.getY(), va.getZ(),
						net.minecraft.sounds.SoundEvents.LEAD_BREAK,
						net.minecraft.sounds.SoundSource.BLOCKS,
						1.0f, 1.0f
					);
				}
				tetherBodyA.remove(e.getKey());
				tetherBodyB.remove(e.getKey());
				return true;
			}
			return false;
		});
		if (anySnapped) {
			broadcastTethers(overworld);
		}
	}

	private void broadcastWeather(ServerLevel overworld) {
		int cellCount = PhysicsNative.simGetWeatherCells(simWorld, weatherCellsSeg, MAX_WEATHER_CELLS);
		long stride = PhysicsNative.WEATHER_CELL_LAYOUT.byteSize();
		List<ModPayloads.StormCellInfo> cells = new ArrayList<>(cellCount);
		for (int i = 0; i < cellCount; i++) {
			long base = i * stride;
			int id = weatherCellsSeg.get(ValueLayout.JAVA_INT, base);
			byte kind = weatherCellsSeg.get(ValueLayout.JAVA_BYTE, base + 4);
			float cx = weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 8);
			float cz = weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 12);
			float vx = weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 16);
			float vz = weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 20);
			float radius = weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 24);
			float halfLength = weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 28);
			float intensity = weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 32);
			cells.add(new ModPayloads.StormCellInfo(id, kind, cx, cz, vx, vz, radius, halfLength, intensity));
		}

		float seaLevel = boundaryHeightSeg.get(ValueLayout.JAVA_FLOAT, 0);
		for (ServerPlayer player : overworld.players()) {
			PhysicsNative.simSampleWeather(
				simWorld,
				(float) player.getX(),
				(float) player.getY(),
				(float) player.getZ(),
				seaLevel,
				weatherSampleSeg
			);
			float wx = weatherSampleSeg.get(ValueLayout.JAVA_FLOAT, 0);
			float wy = weatherSampleSeg.get(ValueLayout.JAVA_FLOAT, 4);
			float wz = weatherSampleSeg.get(ValueLayout.JAVA_FLOAT, 8);
			float rain = weatherSampleSeg.get(ValueLayout.JAVA_FLOAT, 12);
			float thunder = weatherSampleSeg.get(ValueLayout.JAVA_FLOAT, 16);
			float pressure = weatherSampleSeg.get(ValueLayout.JAVA_FLOAT, 20);

			float prevEma = playerPressureEma.getOrDefault(player.getUUID(), pressure);
			float trend = pressure - prevEma;
			float nextEma = prevEma + (pressure - prevEma) * 0.05f;
			playerPressureEma.put(player.getUUID(), nextEma);

			ServerPlayNetworking.send(
				player,
				new ModPayloads.WeatherSyncPayload(wx, wy, wz, rain, thunder, pressure, trend, cells)
			);
		}
	}

	public int spawnWeatherCell(
		ServerLevel overworld,
		byte kind,
		float centerX,
		float centerZ,
		float velX,
		float velZ,
		float radius,
		float halfLength,
		float intensity
	) {
		int id = PhysicsNative.simSpawnWeatherCell(
			simWorld, kind, centerX, centerZ, velX, velZ, radius, halfLength, intensity
		);
		broadcastWeather(overworld);
		return id;
	}

	public void clearWeatherCells(ServerLevel overworld) {
		PhysicsNative.simClearWeatherCells(simWorld);
		broadcastWeather(overworld);
	}

	public void setBaseWind(ServerLevel overworld, float angleRad, float breeze) {
		PhysicsNative.simSetBaseWind(simWorld, angleRad, breeze);
		broadcastWeather(overworld);
	}

	public String formatWeatherStatus(double x, double y, double z) {
		float seaLevel = boundaryHeightSeg.get(ValueLayout.JAVA_FLOAT, 0);
		PhysicsNative.simSampleWeather(simWorld, (float) x, (float) y, (float) z, seaLevel, weatherSampleSeg);
		float wx = weatherSampleSeg.get(ValueLayout.JAVA_FLOAT, 0);
		float wy = weatherSampleSeg.get(ValueLayout.JAVA_FLOAT, 4);
		float wz = weatherSampleSeg.get(ValueLayout.JAVA_FLOAT, 8);
		float rain = weatherSampleSeg.get(ValueLayout.JAVA_FLOAT, 12);
		float thunder = weatherSampleSeg.get(ValueLayout.JAVA_FLOAT, 16);
		float pressure = weatherSampleSeg.get(ValueLayout.JAVA_FLOAT, 20);
		float speed = (float) Math.hypot(wx, wz);

		int cellCount = PhysicsNative.simGetWeatherCells(simWorld, weatherCellsSeg, MAX_WEATHER_CELLS);
		long stride = PhysicsNative.WEATHER_CELL_LAYOUT.byteSize();
		StringBuilder sb = new StringBuilder();
		sb.append(String.format(java.util.Locale.ROOT,
			"Local Weather: wind=(%.1f, %.1f, %.1f) [%.1f m/s], rain=%.2f, thunder=%.2f, baro=%.1f hPa\nActive Storm Cells (%d):",
			wx, wy, wz, speed, rain, thunder, pressure, cellCount));
		for (int i = 0; i < cellCount; i++) {
			long base = i * stride;
			int id = weatherCellsSeg.get(ValueLayout.JAVA_INT, base);
			byte kind = weatherCellsSeg.get(ValueLayout.JAVA_BYTE, base + 4);
			float cx = weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 8);
			float cz = weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 12);
			float r = weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 24);
			float hl = weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 28);
			float inten = weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 32);
			String kindName = kind == 2 ? "Cyclone" : (kind == 1 ? "SquallLine" : "Doldrums");
			double dist = Math.hypot(cx - x, cz - z);
			sb.append(String.format(java.util.Locale.ROOT,
				"\n  #%d %s @ (%.0f, %.0f) dist=%.0fm r=%.0f%s int=%.2f",
				id, kindName, cx, cz, dist, r, hl > 1.0f ? String.format(java.util.Locale.ROOT, " hl=%.0f", hl) : "", inten));
		}
		return sb.toString();
	}

	private void saveWeather() {
		if (weatherSavePath == null) {
			return;
		}
		try {
			PhysicsNative.simGetWeatherMeta(simWorld, weatherMetaTimeSeg, weatherMetaAngleSeg);
			float simTime = weatherMetaTimeSeg.get(ValueLayout.JAVA_FLOAT, 0);
			float baseAngle = weatherMetaAngleSeg.get(ValueLayout.JAVA_FLOAT, 0);
			int count = PhysicsNative.simGetWeatherCells(simWorld, weatherCellsSeg, MAX_WEATHER_CELLS);
			long stride = PhysicsNative.WEATHER_CELL_LAYOUT.byteSize();

			Properties props = new Properties();
			props.setProperty("simTime", Float.toString(simTime));
			props.setProperty("baseWindAngle", Float.toString(baseAngle));
			props.setProperty("cellCount", Integer.toString(count));
			for (int i = 0; i < count; i++) {
				long base = i * stride;
				props.setProperty("cell." + i,
					weatherCellsSeg.get(ValueLayout.JAVA_INT, base) + ","
						+ weatherCellsSeg.get(ValueLayout.JAVA_BYTE, base + 4) + ","
						+ weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 8) + ","
						+ weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 12) + ","
						+ weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 16) + ","
						+ weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 20) + ","
						+ weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 24) + ","
						+ weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 28) + ","
						+ weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 32) + ","
						+ weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 36) + ","
						+ weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 40) + ","
						+ weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 44) + ","
						+ weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 48)
				);
			}
			Files.createDirectories(weatherSavePath.getParent());
			try (OutputStream out = Files.newOutputStream(weatherSavePath)) {
				props.store(out, "MC-Phy persistent spatial weather state");
			}
		} catch (Exception ignored) {
		}
	}

	private void loadWeather() {
		if (weatherSavePath == null || !Files.exists(weatherSavePath)) {
			return;
		}
		try (InputStream in = Files.newInputStream(weatherSavePath)) {
			Properties props = new Properties();
			props.load(in);
			float simTime = Float.parseFloat(props.getProperty("simTime", "0"));
			float baseAngle = Float.parseFloat(props.getProperty("baseWindAngle", "0"));
			int count = Math.min(MAX_WEATHER_CELLS, Integer.parseInt(props.getProperty("cellCount", "0")));
			long stride = PhysicsNative.WEATHER_CELL_LAYOUT.byteSize();
			int loaded = 0;
			for (int i = 0; i < count; i++) {
				String raw = props.getProperty("cell." + i);
				if (raw == null) {
					continue;
				}
				String[] p = raw.split(",");
				if (p.length < 13) {
					continue;
				}
				long base = loaded * stride;
				weatherCellsSeg.set(ValueLayout.JAVA_INT, base, Integer.parseInt(p[0]));
				weatherCellsSeg.set(ValueLayout.JAVA_BYTE, base + 4, Byte.parseByte(p[1]));
				weatherCellsSeg.set(ValueLayout.JAVA_FLOAT, base + 8, Float.parseFloat(p[2]));
				weatherCellsSeg.set(ValueLayout.JAVA_FLOAT, base + 12, Float.parseFloat(p[3]));
				weatherCellsSeg.set(ValueLayout.JAVA_FLOAT, base + 16, Float.parseFloat(p[4]));
				weatherCellsSeg.set(ValueLayout.JAVA_FLOAT, base + 20, Float.parseFloat(p[5]));
				weatherCellsSeg.set(ValueLayout.JAVA_FLOAT, base + 24, Float.parseFloat(p[6]));
				weatherCellsSeg.set(ValueLayout.JAVA_FLOAT, base + 28, Float.parseFloat(p[7]));
				weatherCellsSeg.set(ValueLayout.JAVA_FLOAT, base + 32, Float.parseFloat(p[8]));
				weatherCellsSeg.set(ValueLayout.JAVA_FLOAT, base + 36, Float.parseFloat(p[9]));
				weatherCellsSeg.set(ValueLayout.JAVA_FLOAT, base + 40, Float.parseFloat(p[10]));
				weatherCellsSeg.set(ValueLayout.JAVA_FLOAT, base + 44, Float.parseFloat(p[11]));
				weatherCellsSeg.set(ValueLayout.JAVA_FLOAT, base + 48, Float.parseFloat(p[12]));
				loaded++;
			}
			PhysicsNative.simImportWeather(simWorld, simTime, baseAngle, weatherCellsSeg, loaded);
		} catch (Exception ignored) {
		}
	}

	private void sampleAmbientWaterLevel() {
		double sumY = 0.0;
		int samples = 0;
		BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
		chunkScanBudget = terrainCache.isEmpty() ? 6 : 2;
		boolean wasPendingResync = pendingBedResync;
		pendingBedResync = false;
		BlockPos.MutableBlockPos above = new BlockPos.MutableBlockPos();

		for (PhysicsVesselEntity vessel : vessels.values()) {
			if (vessel.isRemoved() || !(vessel.level() instanceof ServerLevel level)) {
				continue;
			}
			int cx = (int) Math.floor(vessel.getX());
			int cy = (int) Math.floor(vessel.getY());
			int cz = (int) Math.floor(vessel.getZ());

			for (int dx = -6; dx <= 6; dx += 3) {
				for (int dz = -6; dz <= 6; dz += 3) {
					for (int y = cy + 4; y >= cy - 4; y--) {
						cursor.set(cx + dx, y, cz + dz);
						FluidState fs = level.getFluidState(cursor);
						if (!fs.is(FluidTags.WATER)) {
							continue;
						}
						above.set(cx + dx, y + 1, cz + dz);
						if (level.getFluidState(above).is(FluidTags.WATER)) {
							continue;
						}
						sumY += y + fs.getHeight(level, cursor);
						samples++;
						break;
					}
				}
			}
		}

		if (samples > 0) {
			boundaryHeightSeg.set(ValueLayout.JAVA_FLOAT, 0, (float) (sumY / samples));
		}
	}

	private void syncTerrainColliders() {
		int count = 0;
		BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
		chunkScanBudget = terrainCache.isEmpty() ? 6 : 2;
		boolean wasPendingResync = pendingBedResync;
		pendingBedResync = false;
		BlockPos.MutableBlockPos neighbor = new BlockPos.MutableBlockPos();

		for (PhysicsVesselEntity vessel : vessels.values()) {
			if (vessel.isRemoved() || !(vessel.level() instanceof ServerLevel level)) {
				continue;
			}
			int cx = (int) Math.floor(vessel.getX());
			int cy = (int) Math.floor(vessel.getY());
			int cz = (int) Math.floor(vessel.getZ());

			for (int x = cx - 8; x <= cx + 8 && count < MAX_TERRAIN_BLOCKS; x++) {
				for (int y = cy - 6; y <= cy + 4 && count < MAX_TERRAIN_BLOCKS; y++) {
					for (int z = cz - 8; z <= cz + 8 && count < MAX_TERRAIN_BLOCKS; z++) {
						cursor.set(x, y, z);
						BlockState state = level.getBlockState(cursor);
						if (state.getCollisionShape(level, cursor).isEmpty()) {
							continue;
						}
						boolean exposed = false;
						for (Direction dir : Direction.values()) {
							neighbor.setWithOffset(cursor, dir);
							if (level.getBlockState(neighbor).getCollisionShape(level, neighbor).isEmpty()) {
								exposed = true;
								break;
							}
						}
						if (exposed) {
							long idx = count * 3L;
							terrainBlocksSeg.setAtIndex(ValueLayout.JAVA_INT, idx, x);
							terrainBlocksSeg.setAtIndex(ValueLayout.JAVA_INT, idx + 1, y);
							terrainBlocksSeg.setAtIndex(ValueLayout.JAVA_INT, idx + 2, z);
							count++;
						}
					}
				}
			}
		}

		PhysicsNative.simUpdateTerrain(simWorld, terrainBlocksSeg, count);
	}

	private void close() {
		vessels.clear();
		PhysicsNative.simDestroy(simWorld);
		arena.close();
	}
}
