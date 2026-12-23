package com.mcphy.sim;

import com.mcphy.PerfProfiler;
import com.mcphy.block.PhysicsHelmBlock;
import com.mcphy.entity.PhysicsVesselEntity;
import com.mcphy.ffi.PhysicsNative;
import com.mcphy.network.ModPayloads;
import com.mcphy.physics.DeckCollisionHandler;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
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
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.HorizontalDirectionalBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.Half;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.Vec3;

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
	private static final int REGIONAL_SIZE = 128;
	private static final int REGIONAL_LEN = REGIONAL_SIZE * REGIONAL_SIZE;
	private static final int COARSE_SIZE = 48;
	private static final int COARSE_STEP = 8;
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
	private final MemorySegment terrainTiersSeg;
	private final MemorySegment collisionBreaksSeg;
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
	private final MemorySegment tetherLensSeg;
	private final MemorySegment compVisualsSeg;
	private final MemorySegment portalSpillsSeg;
	private final Map<Integer, ModPayloads.TetherEntry> activeTethers = new HashMap<>();
	private final Map<Integer, Long> tetherBodyA = new HashMap<>();
	private final Map<Integer, Long> tetherBodyB = new HashMap<>();
	private final Map<Integer, UUID[]> activeTetherUuids = new HashMap<>();
	private final Map<UUID, Integer> playerNearestCluster = new HashMap<>();
	private final Map<Long, Integer> collisionDamageGraceTicks = new HashMap<>();

	public void grantCollisionDamageGrace(long bodyId, int ticks) {
		if (bodyId != 0L && ticks > 0) {
			collisionDamageGraceTicks.merge(bodyId, ticks, Math::max);
		}
	}

	public static final float LIFELINE_DEFAULT_SLACK = 6.5f;
	public static final float LIFELINE_MIN_SLACK = 1.5f;
	public static final float LIFELINE_MAX_SLACK = 20.0f;
	public static final float LIFELINE_SNAP_DIST = 24.0f;
	public static final float LIFELINE_REEL_RATE = 0.15f; // 3.0 blocks/s @ 20 TPS

	public static final class PlayerLifeline {
		public final UUID playerUuid;
		public final int playerEntityId;
		public final UUID vesselUuid;
		public final int vesselEntityId;
		public final long bodyId;
		public final net.minecraft.resources.Identifier dimension;
		public final short lx;
		public final short ly;
		public final short lz;
		public float slackLen = LIFELINE_DEFAULT_SLACK;
		public boolean taut;
		public boolean reeling;
		public boolean hasWrap;
		public float wrapX;
		public float wrapY;
		public float wrapZ;
		public long lastSyncTick = -100L;
		public boolean lastSyncedTaut;
		public boolean lastSyncedReeling;
		public boolean lastSyncedHasWrap;
		public float lastSyncedWrapX;
		public float lastSyncedWrapY;
		public float lastSyncedWrapZ;

		public PlayerLifeline(
			UUID playerUuid,
			int playerEntityId,
			UUID vesselUuid,
			int vesselEntityId,
			long bodyId,
			net.minecraft.resources.Identifier dimension,
			short lx,
			short ly,
			short lz
		) {
			this.playerUuid = playerUuid;
			this.playerEntityId = playerEntityId;
			this.vesselUuid = vesselUuid;
			this.vesselEntityId = vesselEntityId;
			this.bodyId = bodyId;
			this.dimension = dimension;
			this.lx = lx;
			this.ly = ly;
			this.lz = lz;
		}
	}

	private final Map<UUID, PlayerLifeline> activeLifelines = new HashMap<>();
	private long lifelineRevision = 0L;
	private long lifelineTickCounter = 0L;
	private record SavedTether(
		UUID uuidA, short lxA, short lyA, short lzA,
		UUID uuidB, short lxB, short lyB, short lzB,
		float worldBX, float worldBY, float worldBZ, float restLen
	) {}
	private final List<SavedTether> pendingTethers = new ArrayList<>();
	private static final class SavedVesselRespawn {
		final UUID vesselUuid;
		final short bx, by, bz;
		double lastX, lastY, lastZ;
		SavedVesselRespawn(UUID vesselUuid, short bx, short by, short bz, double lastX, double lastY, double lastZ) {
			this.vesselUuid = vesselUuid;
			this.bx = bx;
			this.by = by;
			this.bz = bz;
			this.lastX = lastX;
			this.lastY = lastY;
			this.lastZ = lastZ;
		}
	}
	private final Map<UUID, SavedVesselRespawn> vesselRespawns = new HashMap<>();
	private final Map<UUID, Float> playerPressureEma = new HashMap<>();
	private final Map<UUID, Long> playerNextLightningTick = new HashMap<>();
	private final Map<UUID, float[]> playerLookCache = new HashMap<>();
	private Path weatherSavePath;
	private Path tetherSavePath;
	private Path respawnSavePath;
	private Path basinSavePath;
	private long lastDayTime = Long.MIN_VALUE;
	private boolean anyPlayerSleeping = false;
	private final MemorySegment perfTimingsSeg;
	private final long[] perfTimingsArr = new long[7];
	private boolean lastPerfEnabled = false;
	private int tickCounter;
	private int waveBroadcastAccum = 0;
	private int activeClusterCount = 0;
	private final int[] lastClusterOx = new int[MAX_CLUSTERS];
	private final int[] lastClusterOz = new int[MAX_CLUSTERS];
	private final int[] lastMacroOx = new int[MAX_CLUSTERS];
	private final int[] lastMacroOz = new int[MAX_CLUSTERS];
	private final int[] lastMacroTick = new int[MAX_CLUSTERS];
	private final int[] clusterCentersX = new int[MAX_CLUSTERS];
	private final int[] clusterCentersZ = new int[MAX_CLUSTERS];
	private final float[] regFineBed = new float[REGIONAL_LEN];
	private final float[] regFineSurf = new float[REGIONAL_LEN];
	private final byte[] regFineTag = new byte[REGIONAL_LEN];
	private final byte[] regFineRole = new byte[REGIONAL_LEN];
	private final boolean[] regVisited = new boolean[REGIONAL_LEN];
	private final int[] regQueue = new int[REGIONAL_LEN];
	private final int[] regShoreDist = new int[REGIONAL_LEN];
	private final boolean[] regHasVessel = new boolean[REGIONAL_LEN];
	private final float[] regCoarseBed = new float[COARSE_LEN];
	private final float[] regCoarseSurf = new float[COARSE_LEN];
	private final boolean[] regCoarseWet = new boolean[COARSE_LEN];
	private final boolean[] regCoarseVisited = new boolean[COARSE_LEN];
	private final int[] regCoarseQueue = new int[COARSE_LEN];
	private final int[] scanCandX = new int[512];
	private final int[] scanCandZ = new int[512];
	private final int[] scanCandDistSq = new int[512];
	private final Map<Long, float[][]> hfRing = new HashMap<>();
	private int hfRingParity = 0;
	private int chunkScanBudget = 0;
	private boolean pendingBedResync = false;
	private boolean hasAmbientWaterSample = false;
	private int lastTerrainBlockCount = -1;
	private static final int FAR_GEO_SIZE = 32;
	private static final int FAR_GEO_STEP = 128;
	private int lastFarGeoCenterX = Integer.MIN_VALUE;
	private int lastFarGeoCenterZ = Integer.MIN_VALUE;
	private MemorySegment farGeoSeg;
	private final Map<Long, VesselTerrainCache> vesselTerrainCache = new HashMap<>();

	private static final class VesselTerrainCache {
		int cx = Integer.MIN_VALUE;
		int cy = Integer.MIN_VALUE;
		int cz = Integer.MIN_VALUE;
		int lastRefreshTick = -1000;
		int count = 0;
		int[] xyz = new int[0];
		byte[] tiers = new byte[0];
	}

	private static final int MAX_DEBRIS_CANDIDATES = 2048;
	private static final int MAX_DEBRIS_EVENTS = 32;
	private static final int MAX_DEBRIS_POSES = 128;

	private final Map<Long, PhysicsVesselEntity> vessels = new HashMap<>();
	private final Map<Long, CachedChunk> terrainCache = new HashMap<>();
	private final Map<Long, List<ModPayloads.DebrisVoxelInfo>> activeDebris = new HashMap<>();
	private final List<CachedChunk> pendingCandidateChunks = new ArrayList<>();
	private boolean topSolidDirty = false;
	private boolean lastBroadcastHadDebris = false;
	private final MemorySegment topSolidSeg;
	private final MemorySegment debrisCandSeg;
	private final MemorySegment debrisAnchorsSeg;
	private final MemorySegment debrisDetachOutSeg;
	private final MemorySegment debrisReintegrateOutSeg;
	private final MemorySegment debrisPosesOutSeg;
	private final MemorySegment debrisCountTmpSeg;

	private static final class CachedChunk {
		final float[] bedY = new float[256];
		final float[] topSolidY = new float[256];
		final float[] surfaceY = new float[256];
		final byte[] waterTag = new byte[256];
		final int[] candX = new int[16];
		final int[] candY = new int[16];
		final int[] candZ = new int[16];
		final byte[] candKind = new byte[16];
		int candCount = 0;
		boolean candidatesPushed = false;
		int minY;
		int maxY;
		int lastRefreshTick;
	}

	private PhysicsWorldManager(long seed) {
		this.arena = Arena.ofShared();
		this.simWorld = PhysicsNative.simCreate(seed);
		com.mcphy.config.McPhyServerConfig cfg = com.mcphy.config.McPhyServerConfig.load();
		PhysicsNative.simSetWeatherConfig(
			this.simWorld,
			cfg.weatherMaxCells,
			cfg.weatherSpawnCooldownScale,
			cfg.weatherCycloneCooldownSec,
			cfg.weatherStorminessBias,
			cfg.weatherIntensityScale,
			cfg.weatherWindScale
		);
		this.outBodiesSeg = arena.allocate(PhysicsNative.BODY_TRANSFORM_OUT_LAYOUT.byteSize() * MAX_BODIES, 8);
		this.outHfPoolSeg = arena.allocate(ValueLayout.JAVA_FLOAT, MAX_HF_FLOATS);
		this.boundaryHeightSeg = arena.allocate(ValueLayout.JAVA_FLOAT, 1);
		this.boundaryHeightSeg.set(ValueLayout.JAVA_FLOAT, 0, 62.8889f);
		this.controlInputSeg = arena.allocate(PhysicsNative.CONTROL_INPUT_LAYOUT);
		this.terrainBlocksSeg = arena.allocate(ValueLayout.JAVA_INT, MAX_TERRAIN_BLOCKS * 3L);
		this.terrainTiersSeg = arena.allocate(ValueLayout.JAVA_BYTE, MAX_TERRAIN_BLOCKS);
		this.collisionBreaksSeg = arena.allocate(PhysicsNative.COLLISION_BREAK_EVENT_LAYOUT.byteSize() * 64L, 8);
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
		this.topSolidSeg = arena.allocate(ValueLayout.JAVA_FLOAT, REGIONAL_LEN);
		this.debrisCandSeg = arena.allocate(16L * MAX_DEBRIS_CANDIDATES, 4);
		this.debrisAnchorsSeg = arena.allocate(12L * MAX_ANCHORS, 4);
		this.debrisDetachOutSeg = arena.allocate(28L * MAX_DEBRIS_EVENTS, 4);
		this.debrisReintegrateOutSeg = arena.allocate(40L * MAX_DEBRIS_EVENTS, 8);
		this.debrisPosesOutSeg = arena.allocate(56L * MAX_DEBRIS_POSES, 8);
		this.debrisCountTmpSeg = arena.allocate(ValueLayout.JAVA_INT, 2);
		PhysicsNative.simSetDebrisConfig(this.simWorld, 128, 128, MAX_DEBRIS_CANDIDATES);
		this.weatherMetaAngleSeg = arena.allocate(ValueLayout.JAVA_FLOAT);
		this.tetherIdsSeg = arena.allocate(ValueLayout.JAVA_INT, 128);
		this.tetherLensSeg = arena.allocate(ValueLayout.JAVA_FLOAT, 128);
		this.compVisualsSeg = arena.allocate(PhysicsNative.COMPARTMENT_VISUAL_LAYOUT, 16);
		this.portalSpillsSeg = arena.allocate(PhysicsNative.PORTAL_SPILL_LAYOUT, 16);
		this.perfTimingsSeg = arena.allocate(PhysicsNative.SIM_PERF_TIMINGS_LAYOUT);
		this.farGeoSeg = arena.allocate(ValueLayout.JAVA_BYTE, (long) FAR_GEO_SIZE * FAR_GEO_SIZE);
		java.util.Arrays.fill(lastClusterOx, Integer.MAX_VALUE);
		java.util.Arrays.fill(lastClusterOz, Integer.MAX_VALUE);
		java.util.Arrays.fill(lastMacroOx, Integer.MAX_VALUE);
		java.util.Arrays.fill(lastMacroOz, Integer.MAX_VALUE);
		java.util.Arrays.fill(lastMacroTick, -10000);
	}

	public static void initialize() {
		ServerLifecycleEvents.SERVER_STARTED.register(server -> {
			PhysicsWorldManager mgr = new PhysicsWorldManager(server.overworld().getSeed());
			mgr.weatherSavePath = server.getWorldPath(LevelResource.ROOT).resolve("data").resolve("mc-phy-weather.properties");
			mgr.tetherSavePath = server.getWorldPath(LevelResource.ROOT).resolve("data").resolve("mc-phy-tethers.properties");
			mgr.respawnSavePath = server.getWorldPath(LevelResource.ROOT).resolve("data").resolve("mc-phy-respawns.properties");
			mgr.basinSavePath = server.getWorldPath(LevelResource.ROOT).resolve("data").resolve("mc-phy-basins.properties");
			mgr.loadWeather();
			mgr.loadTethers();
			mgr.loadRespawns();
			mgr.loadBasins();
			INSTANCES.put(server, mgr);
			DeckCollisionHandler.onServerStarted(server);
		});
		ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
			PhysicsWorldManager mgr = INSTANCES.remove(server);
			if (mgr != null) {
				mgr.saveWeather();
				mgr.saveTethers();
				mgr.saveRespawns();
				mgr.saveBasins();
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
				mgr.syncLifelinesToPlayer(handler.getPlayer());
			}
		});
		ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
			PhysicsWorldManager mgr = INSTANCES.get(server);
			DeckCollisionHandler.onPlayerDisconnect(
				handler.getPlayer(),
				mgr != null ? mgr.vessels.values() : java.util.List.of()
			);
			if (mgr != null && handler.getPlayer().level() instanceof ServerLevel sl) {
				mgr.detachLifeline(sl, handler.getPlayer().getUUID(), true, null);
			}
		});
		ServerTickEvents.START_SERVER_TICK.register(server -> {
			PhysicsWorldManager mgr = INSTANCES.get(server);
			if (mgr != null) {
				for (ServerLevel level : server.getAllLevels()) {
					DeckCollisionHandler.tickPendingReattachStart(level, mgr.vessels.values());
				}
			}
		});
		ServerTickEvents.END_SERVER_TICK.register(server -> {
			PhysicsWorldManager mgr = INSTANCES.get(server);
			if (mgr != null) {
				mgr.tick(server);
			}
		});
		ServerPlayerEvents.AFTER_RESPAWN.register((oldPlayer, newPlayer, alive) -> {
			if (alive) {
				return;
			}
			PhysicsWorldManager mgr = INSTANCES.get(newPlayer.level().getServer());
			if (mgr != null) {
				if (newPlayer.level() instanceof ServerLevel sl) {
					mgr.detachLifeline(sl, newPlayer.getUUID(), true, null);
				}
				mgr.handlePlayerRespawn(newPlayer);
			}
		});
		ServerEntityEvents.ENTITY_LOAD.register((entity, world) -> {
			DeckCollisionHandler.onEntityLoad(entity, world);
			if (!(entity instanceof net.minecraft.world.entity.item.ItemEntity item)
				|| item.getAge() != 0 || item.tickCount != 0) {
				return;
			}
			PhysicsWorldManager mgr = INSTANCES.get(world.getServer());
			if (mgr == null || mgr.vessels.isEmpty()) {
				return;
			}
			net.minecraft.world.entity.Entity owner = item.getOwner();
			PhysicsVesselEntity bestVessel = null;
			double bestDistSq = Double.MAX_VALUE;
			for (PhysicsVesselEntity v : mgr.vessels.values()) {
				if (v.level() != world || v.isRemoved()) {
					continue;
				}
				if (owner instanceof net.minecraft.world.entity.player.Player ownerPlayer) {
					if (DeckCollisionHandler.isPlayerAnchoredTo(ownerPlayer, v.getBodyId())) {
						bestVessel = v;
						break;
					}
				} else if (v.getBoundingBox().contains(item.position())) {
					double dSq = v.distanceToSqr(item);
					if (dSq < bestDistSq) {
						bestDistSq = dSq;
						bestVessel = v;
					}
				}
			}
			if (bestVessel != null) {
				var lv = bestVessel.getLinVel();
				if (lv.lengthSquared() > 0.04f) {
					item.setDeltaMovement(item.getDeltaMovement().add(lv.x * 0.05, Math.max(0.0, lv.y * 0.05), lv.z * 0.05));
				}
			}
		});
		ServerEntityEvents.ENTITY_UNLOAD.register((entity, world) -> DeckCollisionHandler.onEntityUnload(entity));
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
		tryRestorePendingTethers(entity);
	}

	public void removeVessel(long bodyId) {
		vessels.remove(bodyId);
		hfRing.remove(bodyId);
		collisionDamageGraceTicks.remove(bodyId);
		PhysicsNative.simDisassembleBody(simWorld, bodyId);
		boolean removedAny = activeTethers.entrySet().removeIf(e -> {
			long ba = tetherBodyA.getOrDefault(e.getKey(), 0L);
			long bb = tetherBodyB.getOrDefault(e.getKey(), 0L);
			if (ba == bodyId || bb == bodyId) {
				tetherBodyA.remove(e.getKey());
				tetherBodyB.remove(e.getKey());
				activeTetherUuids.remove(e.getKey());
				return true;
			}
			return false;
		});
		if (removedAny) {
			broadcastTethersToAll();
			saveTethers();
		}
	}

	/**
	 * Removes a vessel's native rigid body when its chunk unloads, while preserving any
	 * active mooring/tow tethers in {@code pendingTethers} so they reattach cleanly on reload.
	 */
	public void detachVesselForUnload(long bodyId) {
		if (bodyId == 0L) {
			return;
		}
		vessels.remove(bodyId);
		hfRing.remove(bodyId);
		collisionDamageGraceTicks.remove(bodyId);
		PhysicsNative.simDisassembleBody(simWorld, bodyId);
		boolean detachedAny = false;
		var it = activeTethers.entrySet().iterator();
		while (it.hasNext()) {
			var entry = it.next();
			int tid = entry.getKey();
			long ba = tetherBodyA.getOrDefault(tid, 0L);
			long bb = tetherBodyB.getOrDefault(tid, 0L);
			if (ba == bodyId || bb == bodyId) {
				ModPayloads.TetherEntry te = entry.getValue();
				UUID[] uuids = activeTetherUuids.remove(tid);
				if (uuids != null && uuids[0] != null) {
					pendingTethers.add(new SavedTether(
						uuids[0], te.lxA(), te.lyA(), te.lzA(),
						uuids[1], te.lxB(), te.lyB(), te.lzB(),
						te.worldBX(), te.worldBY(), te.worldBZ(), te.restLen()
					));
				}
				tetherBodyA.remove(tid);
				tetherBodyB.remove(tid);
				PhysicsNative.simRemoveTether(simWorld, tid);
				it.remove();
				detachedAny = true;
			}
		}
		if (detachedAny) {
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
			activeTetherUuids.put(id, new UUID[]{vessel.getUUID(), null});
			broadcastTethers(level);
			saveTethers();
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
			activeTetherUuids.put(id, new UUID[]{vesselA.getUUID(), vesselB.getUUID()});
			broadcastTethers(level);
			saveTethers();
		}
		return id;
	}

	public static final float WINCH_REEL_RATE = 0.95f;

	public int setPostWinchState(float postX, float postY, float postZ, boolean reeling) {
		return setPostWinchPower(postX, postY, postZ, reeling ? 15 : 0);
	}

	/**
	 * Sets analog redstone winch power (0..15) on all static dock moorings attached to the given post.
	 * Power 0 stops reeling and restores {@code slack_rest_len}; 1..15 scales reel rate linearly.
	 */
	public int setPostWinchPower(float postX, float postY, float postZ, int power) {
		int p = Math.max(0, Math.min(15, power));
		float rate = p > 0 ? WINCH_REEL_RATE * (p / 15.0f) : 0.0f;
		boolean release = (p == 0);
		int updated = 0;
		for (ModPayloads.TetherEntry t : activeTethers.values()) {
			if (t.entityIdB() < 0) {
				float dx = t.worldBX() - postX;
				float dy = t.worldBY() - postY;
				float dz = t.worldBZ() - postZ;
				if (dx * dx + dy * dy + dz * dz < 0.75f) {
					PhysicsNative.simSetTetherReel(simWorld, t.id(), rate, release);
					updated++;
				}
			}
		}
		return updated;
	}

	private final Map<Integer, Integer> lastDockWinchPower = new HashMap<>();

	/**
	 * Samples a coarse 32x32 @ 128-block (4096x4096) ocean/land mask directly from the world's
	 * pure-math BiomeSource noise — zero chunk loading or generation. Only refreshes when the
	 * primary anchor moves >= 256 blocks.
	 */
	private void syncFarGeography(ServerLevel level) {
		int cx;
		int cz;
		if (!level.players().isEmpty()) {
			ServerPlayer p = level.players().get(0);
			cx = (int) Math.floor(p.getX());
			cz = (int) Math.floor(p.getZ());
		} else if (!vessels.isEmpty()) {
			PhysicsVesselEntity v = vessels.values().iterator().next();
			cx = (int) Math.floor(v.getX());
			cz = (int) Math.floor(v.getZ());
		} else {
			return;
		}
		if (lastFarGeoCenterX != Integer.MIN_VALUE) {
			int dx = cx - lastFarGeoCenterX;
			int dz = cz - lastFarGeoCenterZ;
			if (dx * dx + dz * dz < 256 * 256) {
				return;
			}
		}
		lastFarGeoCenterX = cx;
		lastFarGeoCenterZ = cz;
		int halfSpan = (FAR_GEO_SIZE * FAR_GEO_STEP) / 2;
		int originX = cx - halfSpan;
		int originZ = cz - halfSpan;
		var resolver = level.getChunkSource().getGenerator().getBiomeSource()
			.createUncachedResolver(level.getChunkSource().randomState());
		int qy = 64 >> 2;
		for (int gx = 0; gx < FAR_GEO_SIZE; gx++) {
			int qx = (originX + gx * FAR_GEO_STEP + (FAR_GEO_STEP / 2)) >> 2;
			int row = gx * FAR_GEO_SIZE;
			for (int gz = 0; gz < FAR_GEO_SIZE; gz++) {
				int qz = (originZ + gz * FAR_GEO_STEP + (FAR_GEO_STEP / 2)) >> 2;
				var biome = resolver.getNoiseBiome(qx, qy, qz);
				boolean isOcean = biome.is(BiomeTags.IS_OCEAN) || biome.is(BiomeTags.IS_DEEP_OCEAN);
				farGeoSeg.setAtIndex(ValueLayout.JAVA_BYTE, row + gz, (byte) (isOcean ? 1 : 0));
			}
		}
		PhysicsNative.simSetFarGeography(simWorld, originX, originZ, FAR_GEO_STEP, FAR_GEO_SIZE, farGeoSeg);
	}

	public static final float WINCH_OVERDRIVE_FORCE_MULT = 2.2f;
	private final Map<Integer, com.mcphy.block.WinchSwitchBlock.WinchMode> lastDockWinchMode = new HashMap<>();
	private final Map<Integer, Float> lastDockWinchForceMult = new HashMap<>();

	/**
	 * Applies explicit 3-state winch control (SLACK / LOCK / REEL), analog redstone speed scaling,
	 * and inline lit-furnace overdrive to all static dock moorings attached to the given post.
	 */
	public int setPostWinchControl(
		float postX, float postY, float postZ,
		com.mcphy.block.WinchSwitchBlock.WinchMode mode,
		int redstonePower,
		boolean hasLitFurnace
	) {
		float rate = switch (mode) {
			case REEL -> redstonePower > 0 ? WINCH_REEL_RATE * (Math.min(15, redstonePower) / 15.0f) : WINCH_REEL_RATE;
			case LOCK, SLACK -> 0.0f;
		};
		boolean release = (mode == com.mcphy.block.WinchSwitchBlock.WinchMode.SLACK);
		float forceMult = hasLitFurnace ? WINCH_OVERDRIVE_FORCE_MULT : 1.0f;
		int updated = 0;
		for (ModPayloads.TetherEntry t : activeTethers.values()) {
			if (t.entityIdB() < 0) {
				float dx = t.worldBX() - postX;
				float dy = t.worldBY() - postY;
				float dz = t.worldBZ() - postZ;
				if (dx * dx + dy * dy + dz * dz < 0.75f) {
					PhysicsNative.simSetTetherReel(simWorld, t.id(), rate, release);
					PhysicsNative.simSetTetherForceMult(simWorld, t.id(), forceMult);
					lastDockWinchMode.put(t.id(), mode);
					lastDockWinchPower.put(t.id(), redstonePower);
					lastDockWinchForceMult.put(t.id(), forceMult);
					updated++;
				}
			}
		}
		return updated;
	}

	private void pollDockWinchRedstone(ServerLevel level) {
		if (activeTethers.isEmpty() || (tickCounter & 3) != 0) {
			return;
		}
		for (ModPayloads.TetherEntry t : activeTethers.values()) {
			if (t.entityIdB() >= 0) {
				continue;
			}
			BlockPos postPos = BlockPos.containing(t.worldBX(), t.worldBY(), t.worldBZ());
			if (!level.hasChunk(postPos.getX() >> 4, postPos.getZ() >> 4)) {
				continue;
			}
			int signal = level.getBestNeighborSignal(postPos);
			com.mcphy.block.WinchSwitchBlock.WinchMode switchMode = null;
			boolean overdrive = com.mcphy.block.WinchSwitchBlock.hasAdjacentLitFurnace(level, postPos);
			for (Direction d : Direction.values()) {
				BlockPos adj = postPos.relative(d);
				BlockState adjState = level.getBlockState(adj);
				if (adjState.getBlock() instanceof com.mcphy.block.WinchSwitchBlock) {
					switchMode = adjState.getValue(com.mcphy.block.WinchSwitchBlock.MODE);
					signal = Math.max(signal, level.getBestNeighborSignal(adj));
					if (!overdrive) {
						overdrive = com.mcphy.block.WinchSwitchBlock.hasAdjacentLitFurnace(level, adj);
					}
					break;
				}
			}
			com.mcphy.block.WinchSwitchBlock.WinchMode effectiveMode = switchMode != null
				? switchMode
				: (signal > 0 ? com.mcphy.block.WinchSwitchBlock.WinchMode.REEL : com.mcphy.block.WinchSwitchBlock.WinchMode.SLACK);
			float forceMult = overdrive ? WINCH_OVERDRIVE_FORCE_MULT : 1.0f;

			Integer prevSig = lastDockWinchPower.get(t.id());
			com.mcphy.block.WinchSwitchBlock.WinchMode prevMode = lastDockWinchMode.get(t.id());
			Float prevFm = lastDockWinchForceMult.get(t.id());
			if (prevSig == null || prevSig != signal || prevMode != effectiveMode) {
				lastDockWinchPower.put(t.id(), signal);
				lastDockWinchMode.put(t.id(), effectiveMode);
				float rate = switch (effectiveMode) {
					case REEL -> (switchMode != null && signal == 0)
						? WINCH_REEL_RATE
						: (signal > 0 ? WINCH_REEL_RATE * (Math.min(15, signal) / 15.0f) : 0.0f);
					case LOCK, SLACK -> 0.0f;
				};
				PhysicsNative.simSetTetherReel(simWorld, t.id(), rate, effectiveMode == com.mcphy.block.WinchSwitchBlock.WinchMode.SLACK);
			}
			if (prevFm == null || Math.abs(prevFm - forceMult) > 1e-3f) {
				lastDockWinchForceMult.put(t.id(), forceMult);
				PhysicsNative.simSetTetherForceMult(simWorld, t.id(), forceMult);
			}
		}
		if (lastDockWinchPower.size() > activeTethers.size() + 8) {
			lastDockWinchPower.keySet().retainAll(activeTethers.keySet());
			lastDockWinchMode.keySet().retainAll(activeTethers.keySet());
			lastDockWinchForceMult.keySet().retainAll(activeTethers.keySet());
		}
	}

	/**
	 * Applies explicit 3-state winch control (SLACK / LOCK / REEL), analog redstone speed scaling,
	 * and inline lit-furnace overdrive to vessel-to-vessel tethers anchored near (lx, ly, lz) on bodyId.
	 */
	public int setVesselBlockWinchControl(
		long bodyId, int lx, int ly, int lz,
		com.mcphy.block.WinchSwitchBlock.WinchMode mode,
		int redstonePower,
		boolean hasLitFurnace
	) {
		float rate = switch (mode) {
			case REEL -> redstonePower > 0 ? WINCH_REEL_RATE * (Math.min(15, redstonePower) / 15.0f) : WINCH_REEL_RATE;
			case LOCK, SLACK -> 0.0f;
		};
		boolean release = (mode == com.mcphy.block.WinchSwitchBlock.WinchMode.SLACK);
		float forceMult = hasLitFurnace ? WINCH_OVERDRIVE_FORCE_MULT : 1.0f;
		int updated = 0;
		for (ModPayloads.TetherEntry t : activeTethers.values()) {
			long ba = tetherBodyA.getOrDefault(t.id(), 0L);
			long bb = tetherBodyB.getOrDefault(t.id(), 0L);
			boolean match = false;
			if (ba == bodyId && Math.abs(t.lxA() - lx) <= 2 && Math.abs(t.lyA() - ly) <= 1 && Math.abs(t.lzA() - lz) <= 2) {
				match = true;
			} else if (bb == bodyId && Math.abs(t.lxB() - lx) <= 2 && Math.abs(t.lyB() - ly) <= 1 && Math.abs(t.lzB() - lz) <= 2) {
				match = true;
			}
			if (match) {
				PhysicsNative.simSetTetherReel(simWorld, t.id(), rate, release);
				PhysicsNative.simSetTetherForceMult(simWorld, t.id(), forceMult);
				updated++;
			}
		}
		return updated;
	}

	public int setVesselBlockWinchState(long bodyId, int lx, int ly, int lz, boolean reeling) {
		return setVesselBlockWinchPower(bodyId, lx, ly, lz, reeling ? 15 : 0);
	}

	/**
	 * Sets analog redstone winch power (0..15) on all vessel-to-vessel tethers anchored near a lever on a vessel deck.
	 * Both coordinates are integer vessel-local block coordinates (rotation-invariant).
	 * Uses +-2 horizontal and +-1 vertical so levers on thin decks don't grab unrelated ropes on other levels.
	 * Power 0 stops reeling and restores {@code slack_rest_len}; 1..15 scales reel rate linearly.
	 */
	public int setVesselBlockWinchPower(long bodyId, int lx, int ly, int lz, int power) {
		int p = Math.max(0, Math.min(15, power));
		float rate = p > 0 ? WINCH_REEL_RATE * (p / 15.0f) : 0.0f;
		boolean release = (p == 0);
		int updated = 0;
		for (ModPayloads.TetherEntry t : activeTethers.values()) {
			long ba = tetherBodyA.getOrDefault(t.id(), 0L);
			long bb = tetherBodyB.getOrDefault(t.id(), 0L);
			boolean match = false;
			if (ba == bodyId && Math.abs(t.lxA() - lx) <= 2 && Math.abs(t.lyA() - ly) <= 1 && Math.abs(t.lzA() - lz) <= 2) {
				match = true;
			} else if (bb == bodyId && Math.abs(t.lxB() - lx) <= 2 && Math.abs(t.lyB() - ly) <= 1 && Math.abs(t.lzB() - lz) <= 2) {
				match = true;
			}
			if (match) {
				PhysicsNative.simSetTetherReel(simWorld, t.id(), rate, release);
				updated++;
			}
		}
		return updated;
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
			activeTetherUuids.remove(id);
		}
		if (!toRemove.isEmpty()) {
			broadcastTethers(level);
			saveTethers();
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
				activeTetherUuids.remove(e.getKey());
				return true;
			}
			return false;
		});
		int removed = before - activeTethers.size();
		if (removed > 0) {
			broadcastTethers(level);
			saveTethers();
		}
		return removed;
	}

	public void syncTethersToPlayer(ServerPlayer player) {
		if (!activeTethers.isEmpty()) {
			ServerPlayNetworking.send(player, new ModPayloads.TetherSyncPayload(new ArrayList<>(activeTethers.values())));
		}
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

	public boolean hasLifeline(UUID playerId) {
		return activeLifelines.containsKey(playerId);
	}

	public PlayerLifeline attachOrReanchorLifeline(
		ServerLevel level,
		ServerPlayer player,
		PhysicsVesselEntity vessel,
		short lx,
		short ly,
		short lz
	) {
		PlayerLifeline prev = activeLifelines.remove(player.getUUID());
		if (prev != null && !player.getAbilities().instabuild) {
			refundLead(level, player, vessel.getX(), vessel.getY(), vessel.getZ());
		}
		net.minecraft.resources.Identifier dim = level.dimension().identifier();
		PlayerLifeline next = new PlayerLifeline(
			player.getUUID(),
			player.getId(),
			vessel.getUUID(),
			vessel.getId(),
			vessel.getBodyId(),
			dim,
			lx,
			ly,
			lz
		);
		activeLifelines.put(player.getUUID(), next);
		broadcastLifelines(level);
		return next;
	}

	/**
	 * Attaches or re-anchors a personal lifeline to a static world fence/wall/chain post.
	 * Encoded with {@code bodyId == 0L}, {@code vesselEntityId == -1}, and world coords in {@code wrapX/Y/Z}
	 * so it reuses the existing {@link ModPayloads.LifelineEntry} wire format unchanged.
	 */
	public PlayerLifeline attachOrReanchorWorldLifeline(
		ServerLevel level,
		ServerPlayer player,
		float wx,
		float wy,
		float wz
	) {
		PlayerLifeline prev = activeLifelines.remove(player.getUUID());
		if (prev != null && !player.getAbilities().instabuild) {
			refundLead(level, player, wx, wy, wz);
		}
		net.minecraft.resources.Identifier dim = level.dimension().identifier();
		PlayerLifeline next = new PlayerLifeline(
			player.getUUID(),
			player.getId(),
			new UUID(0L, 0L),
			-1,
			0L,
			dim,
			(short) 0,
			(short) 0,
			(short) 0
		);
		next.hasWrap = true;
		next.wrapX = wx;
		next.wrapY = wy;
		next.wrapZ = wz;
		activeLifelines.put(player.getUUID(), next);
		broadcastLifelines(level);
		return next;
	}

	public int detachLifelinesNearWorldPost(ServerLevel level, float wx, float wy, float wz) {
		List<UUID> toRemove = new ArrayList<>();
		for (PlayerLifeline l : activeLifelines.values()) {
			if (l.bodyId == 0L && l.dimension.equals(level.dimension().identifier())) {
				float dx = l.wrapX - wx;
				float dy = l.wrapY - wy;
				float dz = l.wrapZ - wz;
				if (dx * dx + dy * dy + dz * dz < 0.75f) {
					toRemove.add(l.playerUuid);
				}
			}
		}
		int count = 0;
		for (UUID uid : toRemove) {
			if (detachLifeline(level, uid, true, "Lifeline detached — anchor broken")) {
				count++;
			}
		}
		return count;
	}

	public boolean isLifelineHangingTaut(ServerPlayer player) {
		PlayerLifeline l = activeLifelines.get(player.getUUID());
		return l != null && l.taut && (!player.onGround() || player.isInWater());
	}

	public boolean detachLifeline(ServerLevel level, UUID playerId, boolean refundLead, String reason) {
		PlayerLifeline removed = activeLifelines.remove(playerId);
		if (removed == null) {
			return false;
		}
		ServerPlayer player = level.getServer().getPlayerList().getPlayer(playerId);
		if (refundLead && player != null && !player.getAbilities().instabuild) {
			refundLead(level, player, player.getX(), player.getY() + 0.5, player.getZ());
		} else if (refundLead && player == null) {
			// Offline/disconnect: leave no orphan item on the ground for now.
		}
		if (reason != null && player != null) {
			player.sendOverlayMessage(net.minecraft.network.chat.Component.literal(reason));
		}
		ServerLevel targetLevel = level.getServer().getLevel(net.minecraft.resources.ResourceKey.create(
			net.minecraft.core.registries.Registries.DIMENSION, removed.dimension
		));
		if (targetLevel != null) {
			broadcastLifelines(targetLevel);
		} else {
			broadcastLifelines(level);
		}
		return true;
	}

	public int detachLifelinesForVessel(ServerLevel level, long bodyId, boolean refundLeads) {
		List<UUID> toRemove = new ArrayList<>();
		for (PlayerLifeline l : activeLifelines.values()) {
			if (l.bodyId == bodyId) {
				toRemove.add(l.playerUuid);
			}
		}
		int count = 0;
		for (UUID uid : toRemove) {
			if (detachLifeline(level, uid, refundLeads, "Lifeline detached — vessel removed")) {
				count++;
			}
		}
		return count;
	}

	private static void refundLead(ServerLevel level, ServerPlayer player, double x, double y, double z) {
		net.minecraft.world.item.ItemStack stack = new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.LEAD, 1);
		if (!player.getInventory().add(stack)) {
			level.addFreshEntity(new net.minecraft.world.entity.item.ItemEntity(level, x, y, z, stack));
		}
	}

	public void syncLifelinesToPlayer(ServerPlayer player) {
		if (!(player.level() instanceof ServerLevel sl)) {
			return;
		}
		net.minecraft.resources.Identifier dim = sl.dimension().identifier();
		List<ModPayloads.LifelineEntry> entries = collectLifelineEntries(dim);
		ServerPlayNetworking.send(player, new ModPayloads.LifelineSyncPayload(lifelineRevision, dim, entries));
	}

	public void broadcastLifelines(ServerLevel level) {
		long rev = ++lifelineRevision;
		net.minecraft.resources.Identifier dim = level.dimension().identifier();
		List<ModPayloads.LifelineEntry> entries = collectLifelineEntries(dim);
		ModPayloads.LifelineSyncPayload payload = new ModPayloads.LifelineSyncPayload(rev, dim, entries);
		for (ServerPlayer player : level.players()) {
			ServerPlayNetworking.send(player, payload);
		}
	}

	private List<ModPayloads.LifelineEntry> collectLifelineEntries(net.minecraft.resources.Identifier dim) {
		List<ModPayloads.LifelineEntry> list = new ArrayList<>();
		for (PlayerLifeline l : activeLifelines.values()) {
			if (l.dimension.equals(dim)) {
				list.add(new ModPayloads.LifelineEntry(
					l.playerUuid,
					l.playerEntityId,
					l.vesselEntityId,
					l.bodyId,
					l.lx,
					l.ly,
					l.lz,
					l.slackLen,
					l.taut,
					l.reeling,
					l.hasWrap,
					l.wrapX,
					l.wrapY,
					l.wrapZ
				));
			}
		}
		return list;
	}

	private void tickLifelines(ServerLevel level) {
		if (activeLifelines.isEmpty()) {
			return;
		}
		lifelineTickCounter++;
		net.minecraft.resources.Identifier dim = level.dimension().identifier();
		List<UUID> snapshot = new ArrayList<>(activeLifelines.keySet());
		boolean needsBroadcast = false;
		for (UUID uid : snapshot) {
			PlayerLifeline state = activeLifelines.get(uid);
			if (state == null || !state.dimension.equals(dim)) {
				continue;
			}
			ServerPlayer player = level.getServer().getPlayerList().getPlayer(uid);
			if (player == null || !player.isAlive() || player.isRemoved()) {
				detachLifeline(level, uid, true, null);
				continue;
			}
			if (!(player.level() instanceof ServerLevel playerLevel) || !playerLevel.dimension().identifier().equals(dim)) {
				detachLifeline(level, uid, true, "Lifeline detached — changed dimension");
				continue;
			}
			boolean snapped;
			if (state.bodyId == 0L) {
				BlockPos anchorPos = BlockPos.containing(state.wrapX, state.wrapY, state.wrapZ);
				if (level.isLoaded(anchorPos) && !com.mcphy.physics.MooringHandler.isMooringPost(level.getBlockState(anchorPos))) {
					detachLifeline(level, uid, true, "Lifeline detached — anchor broken");
					continue;
				}
				snapped = DeckCollisionHandler.applyServerWorldLifeline(player, state);
			} else {
				PhysicsVesselEntity vessel = null;
				for (PhysicsVesselEntity v : vessels.values()) {
					if (!v.isRemoved() && v.getBodyId() == state.bodyId && v.level() == level) {
						vessel = v;
						break;
					}
				}
				if (vessel == null) {
					detachLifeline(level, uid, true, "Lifeline detached — vessel gone");
					continue;
				}
				int anchorIdx = vessel.findVoxelIndex(state.lx, state.ly, state.lz);
				if (anchorIdx < 0) {
					detachLifeline(level, uid, true, "Lifeline detached — anchor broken");
					continue;
				}
				var anchorVoxel = vessel.getVoxels().get(anchorIdx);
				if (!com.mcphy.physics.MooringHandler.isLifelineAnchor(net.minecraft.world.level.block.Block.stateById(anchorVoxel.blockStateId()), anchorVoxel.flags())) {
					detachLifeline(level, uid, true, "Lifeline detached — anchor replaced");
					continue;
				}
				snapped = DeckCollisionHandler.applyServerLifeline(player, vessel, state);
			}
			if (snapped) {
				detachLifeline(level, uid, true, "Lifeline snapped!");
				continue;
			}
			boolean tautChanged = state.taut != state.lastSyncedTaut;
			boolean reelChanged = state.reeling != state.lastSyncedReeling;
			boolean wrapChanged = state.hasWrap != state.lastSyncedHasWrap;
			boolean wrapMoved = state.hasWrap
				&& (Math.abs(state.wrapX - state.lastSyncedWrapX) > 0.25f
					|| Math.abs(state.wrapY - state.lastSyncedWrapY) > 0.25f
					|| Math.abs(state.wrapZ - state.lastSyncedWrapZ) > 0.25f);
			boolean periodicReel = state.reeling && (lifelineTickCounter - state.lastSyncTick) >= 4L;
			if (tautChanged || reelChanged || wrapChanged || (wrapMoved && (lifelineTickCounter - state.lastSyncTick) >= 3L) || periodicReel) {
				state.lastSyncedTaut = state.taut;
				state.lastSyncedReeling = state.reeling;
				state.lastSyncedHasWrap = state.hasWrap;
				state.lastSyncedWrapX = state.wrapX;
				state.lastSyncedWrapY = state.wrapY;
				state.lastSyncedWrapZ = state.wrapZ;
				state.lastSyncTick = lifelineTickCounter;
				needsBroadcast = true;
			}
		}
		if (needsBroadcast) {
			broadcastLifelines(level);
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
		// Never allow two native bodies for the same vessel UUID (prevents overlapping self-destruct on chunk reload)
		UUID targetUuid = vessel.getUUID();
		List<Long> staleBodies = null;
		for (var entry : vessels.entrySet()) {
			PhysicsVesselEntity existing = entry.getValue();
			if (existing != null && targetUuid.equals(existing.getUUID())) {
				if (staleBodies == null) {
					staleBodies = new ArrayList<>();
				}
				staleBodies.add(entry.getKey());
			}
		}
		if (staleBodies != null) {
			for (long staleId : staleBodies) {
				com.mcphy.McPhyMod.LOGGER.warn("[mc-phy] Detaching duplicate/stale body {} for vessel UUID {} before rehydrate", staleId, targetUuid);
				detachVesselForUnload(staleId);
			}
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
			vessel.setBodyId(bodyId);
			grantCollisionDamageGrace(bodyId, 60);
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
		float delta = PhysicsNative.simModifyRegionalWater(simWorld, (float) worldX, (float) worldZ, deltaVolume);
		if (Math.abs(delta) > 0.01f) {
			saveBasins();
		}
		return delta;
	}

	public void invalidateRegionalChunk(int chunkX, int chunkZ) {
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				long key = ((long) (chunkX + dx) << 32) | ((chunkZ + dz) & 0xFFFFFFFFL);
				terrainCache.remove(key);
			}
		}
		pendingBedResync = true;
	}

	public float sampleWaveHeight(double worldX, double worldZ, float fallback) {
		return PhysicsNative.simSampleRegionalWaveHeight(simWorld, (float) worldX, (float) worldZ, fallback);
	}

	public float sampleWetWaveHeight(double worldX, double worldZ, float fallback) {
		return PhysicsNative.simSampleRegionalWetHeight(simWorld, (float) worldX, (float) worldZ, fallback);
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

		boolean prof = PerfProfiler.isEnabled();
		if (prof != lastPerfEnabled) {
			lastPerfEnabled = prof;
			PhysicsNative.simSetPerfEnabled(simWorld, prof);
		}
		long tickStartNs = prof ? System.nanoTime() : -1L;
		long tickStartCpuNs = prof ? PerfProfiler.currentThreadCpuNs() : -1L;
		long bedNs = 0L, terrainNs = 0L, simNs = 0L, simCpuNs = -1L, bcastNs = 0L, deckNs = 0L;

		syncRegionalBed(overworld);
		if (prof) {
			bedNs = System.nanoTime() - tickStartNs;
		}
		if (!vessels.isEmpty()) {
			long tStart = prof ? System.nanoTime() : -1L;
			syncTerrainColliders();
			sampleAmbientWaterLevel();
			if (prof) {
				terrainNs = System.nanoTime() - tStart;
			}
		}

		float rain = overworld.getRainLevel(1.0f);
		float thunder = overworld.getThunderLevel(1.0f);
		long curDayTime = overworld.getOverworldClockTime();
		long prevDayTime = lastDayTime;
		long skippedTicks = (prevDayTime != Long.MIN_VALUE) ? (curDayTime - prevDayTime - 1L) : 0L;
		lastDayTime = curDayTime;
		float curDayTimeNorm = ((curDayTime % 24000L + 24000L) % 24000L) / 24000.0f;
		float prevDayTimeNorm = (prevDayTime != Long.MIN_VALUE)
			? (((prevDayTime % 24000L + 24000L) % 24000L) / 24000.0f)
			: curDayTimeNorm;
		boolean sleepingNow = false;
		for (ServerPlayer sp : overworld.players()) {
			if (sp.isSleeping()) {
				sleepingNow = true;
				break;
			}
		}
		long simStartNs = prof ? System.nanoTime() : -1L;
		long simStartCpuNs = prof ? PerfProfiler.currentThreadCpuNs() : -1L;
		if (skippedTicks > 1L && anyPlayerSleeping) {
			PhysicsNative.simAdvanceWeather(
				simWorld,
				Math.min(skippedTicks * 0.05f, 1200.0f),
				rain,
				thunder,
				prevDayTimeNorm,
				curDayTimeNorm
			);
		}
		anyPlayerSleeping = sleepingNow;
		syncFarGeography(overworld);
		pollDockWinchRedstone(overworld);
		PhysicsNative.simStepWeather(simWorld, 0.05f, boundaryHeightSeg, rain, thunder, curDayTimeNorm);
		stepDebris(overworld);
		if (prof) {
			simNs = System.nanoTime() - simStartNs;
			if (simStartCpuNs >= 0L) {
				simCpuNs = PerfProfiler.currentThreadCpuNs() - simStartCpuNs;
			}
		}

		if (!overworld.players().isEmpty()) {
			waveBroadcastAccum++;
			if (waveBroadcastAccum >= WAVE_BROADCAST_INTERVAL_TICKS) {
				waveBroadcastAccum = 0;
				long bcStart = prof ? System.nanoTime() : -1L;
				broadcastRegionalWaves(overworld);
				if (prof) {
					bcastNs += System.nanoTime() - bcStart;
				}
			}
		}
		if ((tickCounter % 10 == 0 || skippedTicks > 1L) && !overworld.players().isEmpty()) {
			long bcStart = prof ? System.nanoTime() : -1L;
			broadcastWeather(overworld);
			syncSnappedTethers(overworld);
			if (prof) {
				bcastNs += System.nanoTime() - bcStart;
			}
		}
		if ((tickCounter % 600) == 0) {
			saveWeather();
			saveTethers();
			saveRespawns();
			DeckCollisionHandler.autosaveAnchors(server, vessels.values());
		}

		if (vessels.isEmpty()) {
			long dStart = prof ? System.nanoTime() : -1L;
			for (ServerLevel level : server.getAllLevels()) {
				DeckCollisionHandler.tickPlayers(level, vessels.values());
			}
			if (prof) {
				deckNs = System.nanoTime() - dStart;
				long mainCpuNs = tickStartCpuNs >= 0L ? (PerfProfiler.currentThreadCpuNs() - tickStartCpuNs) : -1L;
				long[] rustArr = null;
				if (PerfProfiler.shouldFlushServerNext() && PhysicsNative.simReadPerfTimings(simWorld, perfTimingsSeg)) {
					for (int k = 0; k < 7; k++) {
						perfTimingsArr[k] = perfTimingsSeg.get(ValueLayout.JAVA_LONG, k * 8L);
					}
					rustArr = perfTimingsArr;
				}
				PerfProfiler.recordServer(
					System.nanoTime() - tickStartNs, bedNs, terrainNs, simNs, bcastNs, deckNs,
					mainCpuNs, simCpuNs, vessels.size(), rustArr);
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

			float floodFrac = outBodiesSeg.get(ValueLayout.JAVA_FLOAT, base + 88);
			float floodWaterY = outBodiesSeg.get(ValueLayout.JAVA_FLOAT, base + 92);
			boolean isWreck = outBodiesSeg.get(ValueLayout.JAVA_BYTE, base + 96) != 0;

			float seaLevel = boundaryHeightSeg.get(ValueLayout.JAVA_FLOAT, 0);
			if (floodFrac > 0.005f || isWreck) {
				int cc = PhysicsNative.simReadCompartments(simWorld, bodyId, compVisualsSeg, 16);
				List<ModPayloads.CompartmentVisual> compList = cc > 0 ? new ArrayList<>(cc) : List.of();
				long cStride = PhysicsNative.COMPARTMENT_VISUAL_LAYOUT.byteSize();
				for (int ci = 0; ci < cc; ci++) {
					long cb = ci * cStride;
					compList.add(new ModPayloads.CompartmentVisual(
						compVisualsSeg.get(ValueLayout.JAVA_SHORT, cb),
						compVisualsSeg.get(ValueLayout.JAVA_SHORT, cb + 2),
						compVisualsSeg.get(ValueLayout.JAVA_SHORT, cb + 4),
						compVisualsSeg.get(ValueLayout.JAVA_SHORT, cb + 6),
						compVisualsSeg.get(ValueLayout.JAVA_SHORT, cb + 8),
						compVisualsSeg.get(ValueLayout.JAVA_SHORT, cb + 10),
						compVisualsSeg.get(ValueLayout.JAVA_FLOAT, cb + 12),
						compVisualsSeg.get(ValueLayout.JAVA_FLOAT, cb + 16),
						compVisualsSeg.get(ValueLayout.JAVA_FLOAT, cb + 20),
						compVisualsSeg.get(ValueLayout.JAVA_FLOAT, cb + 24)
					));
				}
				int sc = PhysicsNative.simReadPortalSpills(simWorld, bodyId, portalSpillsSeg, 16);
				List<ModPayloads.PortalSpill> spillList = sc > 0 ? new ArrayList<>(sc) : List.of();
				long sStride = PhysicsNative.PORTAL_SPILL_LAYOUT.byteSize();
				for (int si = 0; si < sc; si++) {
					long sb = si * sStride;
					spillList.add(new ModPayloads.PortalSpill(
						portalSpillsSeg.get(ValueLayout.JAVA_FLOAT, sb),
						portalSpillsSeg.get(ValueLayout.JAVA_FLOAT, sb + 4),
						portalSpillsSeg.get(ValueLayout.JAVA_FLOAT, sb + 8),
						portalSpillsSeg.get(ValueLayout.JAVA_FLOAT, sb + 12)
					));
				}
				vessel.setFloodVisuals(compList, spillList);
			} else if (!vessel.getCompartmentVisuals().isEmpty() || !vessel.getPortalSpills().isEmpty()) {
				vessel.setFloodVisuals(List.of(), List.of());
			}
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

		pollCollisionBreaks(overworld);

		long dStart = prof ? System.nanoTime() : -1L;
		for (ServerLevel level : server.getAllLevels()) {
			DeckCollisionHandler.tickPlayers(level, vessels.values());
			tickLifelines(level);
		}
		if (prof) {
			deckNs = System.nanoTime() - dStart;
			long mainCpuNs = tickStartCpuNs >= 0L ? (PerfProfiler.currentThreadCpuNs() - tickStartCpuNs) : -1L;
			long[] rustArr = null;
			if (PerfProfiler.shouldFlushServerNext() && PhysicsNative.simReadPerfTimings(simWorld, perfTimingsSeg)) {
				for (int k = 0; k < 7; k++) {
					perfTimingsArr[k] = perfTimingsSeg.get(ValueLayout.JAVA_LONG, k * 8L);
				}
				rustArr = perfTimingsArr;
			}
			PerfProfiler.recordServer(
				System.nanoTime() - tickStartNs, bedNs, terrainNs, simNs, bcastNs, deckNs,
				mainCpuNs, simCpuNs, vessels.size(), rustArr);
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

		// Track per-player horizontal look direction via ServerPlayer.getLookAngle()
		// entry = { lastLookX, lastLookZ, rotatedThisTick (1f if yaw changed > ~7.5 deg) }
		for (ServerPlayer player : level.players()) {
			Vec3 look = player.getLookAngle();
			double hLen = Math.hypot(look.x, look.z);
			if (hLen < 1e-4) {
				float[] prev = playerLookCache.get(player.getUUID());
				if (prev != null) {
					prev[2] = 0.0f;
				}
				continue;
			}
			float lx = (float) (look.x / hLen);
			float lz = (float) (look.z / hLen);
			UUID uuid = player.getUUID();
			float[] cached = playerLookCache.get(uuid);
			if (cached == null) {
				playerLookCache.put(uuid, new float[] { lx, lz, 1.0f });
			} else {
				float dot = cached[0] * lx + cached[1] * lz;
				if (dot < 0.991f) { // > ~7.68 degrees
					cached[0] = lx;
					cached[1] = lz;
					cached[2] = 1.0f;
				} else {
					cached[2] = 0.0f;
				}
			}
		}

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
		chunkScanBudget = terrainCache.size() < 64 ? 16 : 1;
		int panBoostRemaining = 1;
		boolean rebuiltOneCluster = false;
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

			int cox = Math.floorDiv(cx - coarseHalfSpan, 16) * 16;
			int coz = Math.floorDiv(cz - coarseHalfSpan, 16) * 16;
			int pCx = cx >> 4;
			int pCz = cz >> 4;
			int scanMinCx = cox >> 4;
			int scanMaxCx = (cox + COARSE_SIZE * COARSE_STEP - 1) >> 4;
			int scanMinCz = coz >> 4;
			int scanMaxCz = (coz + COARSE_SIZE * COARSE_STEP - 1) >> 4;

			// Reverse-frustum pan wakeup: if a nearby player rotated >7.5 deg this tick and has
			// unscanned/expired chunks in their view cone, trigger resync and cap pan boost at +2.
			boolean panWakeup = false;
			if (!moved && !wasPendingResync) {
				for (ServerPlayer player : level.players()) {
					double pdx = player.getX() - cx;
					double pdz = player.getZ() - cz;
					if (pdx * pdx + pdz * pdz > 140.0 * 140.0) {
						continue;
					}
					float[] lk = playerLookCache.get(player.getUUID());
					if (lk == null || lk[2] < 0.5f) {
						continue;
					}
					for (int scx = scanMinCx; scx <= scanMaxCx && !panWakeup; scx++) {
						for (int scz = scanMinCz; scz <= scanMaxCz; scz++) {
							if (!level.hasChunk(scx, scz)) {
								continue;
							}
							long sk = ((long) scx << 32) | (scz & 0xFFFFFFFFL);
							CachedChunk existing = terrainCache.get(sk);
							if (existing != null && (tickCounter - existing.lastRefreshTick) < 400
								&& existing.minY <= deepMinY && existing.maxY >= maxY) {
								continue;
							}
							if (isChunkInCone(scx, scz, player.getX(), player.getZ(), lk[0], lk[1])) {
								panWakeup = true;
								pendingBedResync = true;
								break;
							}
						}
					}
					if (panWakeup) {
						break;
					}
				}
			}

			// Only rebuild the 128x128 grid when the cluster actually moved, a block edit requested
			// resync, or on the lazy 60-tick (3s) cadence — never 3x/sec just from turning the camera.
			if (!moved && ((tickCounter + c * 17) % 60) != 1) {
				if (!wasPendingResync || (tickCounter % 20) != 0) {
					continue;
				}
			}
			if (moved) {
				// Amortize newly entered border chunks across ticks to avoid 100ms+ move spikes.
				chunkScanBudget = Math.max(chunkScanBudget, 2);
			} else if (panWakeup && panBoostRemaining > 0) {
				chunkScanBudget += 1;
				panBoostRemaining = 0;
			}
			lastClusterOx[c] = ox;
			lastClusterOz[c] = oz;

			// Scan pending/expired chunks with view-cone priority, closest-first within each group,
			// so visible shorelines wake up promptly without stalling behind off-screen chunks.
			int scanCandCount = 0;
			for (int scx = scanMinCx; scx <= scanMaxCx; scx++) {
				int dx = scx - pCx;
				for (int scz = scanMinCz; scz <= scanMaxCz; scz++) {
					if (!level.hasChunk(scx, scz)) {
						continue;
					}
					long sk = ((long) scx << 32) | (scz & 0xFFFFFFFFL);
					CachedChunk existing = terrainCache.get(sk);
					if (existing != null && (tickCounter - existing.lastRefreshTick) < 400
						&& existing.minY <= deepMinY && existing.maxY >= maxY) {
						continue;
					}
					if (scanCandCount < scanCandX.length) {
						int dz = scz - pCz;
						boolean inCone = isChunkInAnyPlayerCone(level, scx, scz, cx, cz);
						scanCandX[scanCandCount] = scx;
						scanCandZ[scanCandCount] = scz;
						scanCandDistSq[scanCandCount] = (dx * dx + dz * dz) + (inCone ? 0 : 1_000_000);
						scanCandCount++;
					}
				}
			}
			for (int i = 1; i < scanCandCount; i++) {
				int kx = scanCandX[i];
				int kz = scanCandZ[i];
				int kd = scanCandDistSq[i];
				int j = i - 1;
				while (j >= 0 && scanCandDistSq[j] > kd) {
					scanCandX[j + 1] = scanCandX[j];
					scanCandZ[j + 1] = scanCandZ[j];
					scanCandDistSq[j + 1] = scanCandDistSq[j];
					j--;
				}
				scanCandX[j + 1] = kx;
				scanCandZ[j + 1] = kz;
				scanCandDistSq[j + 1] = kd;
			}
			int scannedThisCluster = 0;
			long tBed0 = System.nanoTime();
			for (int i = 0; i < scanCandCount && chunkScanBudget > 0; i++) {
				getOrScanChunk(level, scanCandX[i], scanCandZ[i], deepMinY, maxY, cursor, false);
				scannedThisCluster++;
			}
			long tBedScan = System.nanoTime();

			// Fast-out: if cluster did not move, no resync/pan was requested, and no chunks were actually scanned,
			// skip the 128x128 grid rebuild, overhang probe, BFS, coarse biome lookup, and FFI upload completely.
			if (!moved && !wasPendingResync && !panWakeup && scannedThisCluster == 0) {
				continue;
			}
			// Never rebuild 2+ clusters in the same tick (prevents stacked 130ms+ pauses).
			if (rebuiltOneCluster) {
				pendingBedResync = true;
				continue;
			}
			rebuiltOneCluster = true;

			long tBedCopy0 = System.nanoTime();
			// Look up each 16x16 chunk once (8x8 = 64 lookups) instead of 16,384 per-column lookups.
			for (int bx = 0; bx < REGIONAL_SIZE; bx += 16) {
				int chunkX = (ox + bx) >> 4;
				for (int bz = 0; bz < REGIONAL_SIZE; bz += 16) {
					int chunkZ = (oz + bz) >> 4;
					CachedChunk chunk = level.hasChunk(chunkX, chunkZ)
						? getOrScanChunk(level, chunkX, chunkZ, deepMinY, maxY, cursor, false)
						: null;
					if (chunk != null) {
						for (int lx = 0; lx < 16; lx++) {
							int rowBase = (bx + lx) * REGIONAL_SIZE + bz;
							int localRow = lx << 4;
							for (int lz = 0; lz < 16; lz++) {
								int idx = rowBase + lz;
								int localIdx = localRow | lz;
								fineBed[idx] = chunk.bedY[localIdx];
								fineSurf[idx] = chunk.surfaceY[localIdx];
								fineTag[idx] = chunk.waterTag[localIdx];
								fineRole[idx] = 0;
								visited[idx] = false;
							}
						}
					} else {
						int qx = (ox + bx + 8) >> 2;
						int qy = ((int) Math.floor(seaLevel)) >> 2;
						int qz = (oz + bz + 8) >> 2;
						boolean isOcean = level.getChunkSource().getGenerator().getBiomeSource()
							.createUncachedResolver(level.getChunkSource().randomState())
							.getNoiseBiome(qx, qy, qz).is(BiomeTags.IS_OCEAN);
						float defBed = isOcean ? (seaLevel - 6.0f) : (seaLevel + 4.0f);
						byte defTag = (byte) (isOcean ? 3 : 0);
						for (int lx = 0; lx < 16; lx++) {
							int rowBase = (bx + lx) * REGIONAL_SIZE + bz;
							for (int lz = 0; lz < 16; lz++) {
								int idx = rowBase + lz;
								fineBed[idx] = defBed;
								fineSurf[idx] = seaLevel;
								fineTag[idx] = defTag;
								fineRole[idx] = 0;
								visited[idx] = false;
							}
						}
					}
				}
			}

			long tBedOver0 = System.nanoTime();
			// Constrained overhang scan: probe up to 3 blocks under thin bridge/pier decks
			// strictly adjacent (up to 3 blocks wide) to sky-exposed water at nbrSurf,
			// so bridges don't split ponds while dry terrain never probes underground caves.
			for (int pass = 0; pass < 3; pass++) {
				boolean anyBridgeWater = false;
				for (int x = 0; x < REGIONAL_SIZE; x++) {
					int wx = ox + x;
					for (int z = 0; z < REGIONAL_SIZE; z++) {
						int idx = x * REGIONAL_SIZE + z;
						if (fineTag[idx] != 0) {
							continue;
						}
						float nbrSurf = Float.NaN;
						if (x > 0 && fineTag[(x - 1) * REGIONAL_SIZE + z] >= 1) {
							nbrSurf = fineSurf[(x - 1) * REGIONAL_SIZE + z];
						} else if (x + 1 < REGIONAL_SIZE && fineTag[(x + 1) * REGIONAL_SIZE + z] >= 1) {
							nbrSurf = fineSurf[(x + 1) * REGIONAL_SIZE + z];
						} else if (z > 0 && fineTag[x * REGIONAL_SIZE + (z - 1)] >= 1) {
							nbrSurf = fineSurf[x * REGIONAL_SIZE + (z - 1)];
						} else if (z + 1 < REGIONAL_SIZE && fineTag[x * REGIONAL_SIZE + (z + 1)] >= 1) {
							nbrSurf = fineSurf[x * REGIONAL_SIZE + (z + 1)];
						}
						if (Float.isNaN(nbrSurf)) {
							continue;
						}
						// Gate to actual elevated bridge/pier decks (0.8..3.5 blocks above nbrSurf)
						// so flat beaches/shorelines don't trigger thousands of redundant block lookups.
						if (fineBed[idx] > nbrSurf + 3.5f || fineBed[idx] < nbrSurf + 0.8f) {
							continue;
						}
						int wz = oz + z;
						int chunkX = wx >> 4;
						int chunkZ = wz >> 4;
						if (!level.hasChunk(chunkX, chunkZ)) {
							continue;
						}
						int bandTop = Math.min(maxY, (int) Math.floor(nbrSurf) + 1);
						int bandBot = Math.max(deepMinY, (int) Math.floor(nbrSurf));
						boolean foundUnderWater = false;
						boolean underIsSource = false;
						float underSurf = 0.0f;
						int waterY = bandBot;
						for (int y = bandTop; y >= bandBot; y--) {
							cursor.set(wx, y, wz);
							BlockState bs = level.getBlockState(cursor);
							FluidState fs = bs.getFluidState();
							boolean waterlogged = bs.hasProperty(BlockStateProperties.WATERLOGGED)
								&& bs.getValue(BlockStateProperties.WATERLOGGED);
							if (fs.is(FluidTags.WATER) || waterlogged) {
								foundUnderWater = true;
								underIsSource = fs.isSource() || waterlogged;
								underSurf = y + (waterlogged ? (8.0f / 9.0f) : fs.getHeight(level, cursor));
								waterY = y;
								break;
							}
						}
						if (foundUnderWater) {
							float underBed = deepMinY;
							for (int y = waterY - 1; y >= deepMinY; y--) {
								cursor.set(wx, y, wz);
								BlockState bs = level.getBlockState(cursor);
								boolean waterlogged = bs.hasProperty(BlockStateProperties.WATERLOGGED)
									&& bs.getValue(BlockStateProperties.WATERLOGGED);
								if (!bs.getCollisionShape(level, cursor).isEmpty() && !waterlogged) {
									underBed = y + 1.0f;
									break;
								}
							}
							fineBed[idx] = underBed;
							fineSurf[idx] = underSurf;
							fineTag[idx] = (byte) (underIsSource ? 2 : 1);
							anyBridgeWater = true;
						}
					}
				}
				if (!anyBridgeWater) {
					break;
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

			long tBedBfs0 = System.nanoTime();
			// Pure 1x1 4-connected BFS over source/waterlogged columns (tag >= 2, |surfaceY step| <= 0.5m).
			// Flowing tails (tag == 1) are never merged into role == 2 so irrigation trenches stay 100% vanilla.
			for (int start = 0; start < REGIONAL_LEN; start++) {
				if (visited[start] || fineTag[start] < 2) {
					continue;
				}
				visited[start] = true;
				int head = 0;
				int tail = 0;
				queue[tail++] = start;
				int deepSeaCells = 0;
				int seaLevelCells = 0;
				int sourceCells = 0;
				int interiorCells = 0;
				boolean vesselInside = false;
				boolean touchesPerimeter = false;

				while (head < tail) {
					int u = queue[head++];
					float su = fineSurf[u];
					if (fineTag[u] == 2 || fineTag[u] == 4) {
						sourceCells++;
					}
					if (Math.abs(su - seaLevel) <= 0.6f) {
						seaLevelCells++;
						if (fineBed[u] <= seaLevel - 2.5f) {
							deepSeaCells++;
						}
					}
					if (hasVessel[u]) {
						vesselInside = true;
					}
					int ux = u / REGIONAL_SIZE;
					int uz = u % REGIONAL_SIZE;
					if (ux == 0 || ux == REGIONAL_SIZE - 1 || uz == 0 || uz == REGIONAL_SIZE - 1) {
						touchesPerimeter = true;
					}
					int wetNbrs = 0;
					if (ux > 0) {
						int v = (ux - 1) * REGIONAL_SIZE + uz;
						if (fineTag[v] >= 2 && Math.abs(fineSurf[v] - su) <= 0.5f) {
							wetNbrs++;
							if (!visited[v]) {
								visited[v] = true;
								queue[tail++] = v;
							}
						}
					}
					if (ux + 1 < REGIONAL_SIZE) {
						int v = (ux + 1) * REGIONAL_SIZE + uz;
						if (fineTag[v] >= 2 && Math.abs(fineSurf[v] - su) <= 0.5f) {
							wetNbrs++;
							if (!visited[v]) {
								visited[v] = true;
								queue[tail++] = v;
							}
						}
					}
					if (uz > 0) {
						int v = ux * REGIONAL_SIZE + (uz - 1);
						if (fineTag[v] >= 2 && Math.abs(fineSurf[v] - su) <= 0.5f) {
							wetNbrs++;
							if (!visited[v]) {
								visited[v] = true;
								queue[tail++] = v;
							}
						}
					}
					if (uz + 1 < REGIONAL_SIZE) {
						int v = ux * REGIONAL_SIZE + (uz + 1);
						if (fineTag[v] >= 2 && Math.abs(fineSurf[v] - su) <= 0.5f) {
							wetNbrs++;
							if (!visited[v]) {
								visited[v] = true;
								queue[tail++] = v;
							}
						}
					}
					if (wetNbrs == 4) {
						interiorCells++;
					}
				}

				boolean meetsStandard = sourceCells >= 32 && interiorCells >= 9;
				boolean meetsEdgeOrVessel = (vesselInside && sourceCells >= 9 && interiorCells >= 1)
					|| (touchesPerimeter && sourceCells >= 8 && interiorCells >= 2);
				if (meetsStandard || meetsEdgeOrVessel) {
					boolean isOcean = deepSeaCells >= 16
						|| (touchesPerimeter && deepSeaCells > 0 && seaLevelCells * 2 >= tail);
					byte role = (byte) (isOcean ? 3 : 2);
					for (int i = 0; i < tail; i++) {
						fineRole[queue[i]] = role;
					}
				}
			}

			long tBedCanal0 = System.nanoTime();
			// Fill dug-out, sky-exposed channels below sea level (bed <= seaLevel - 0.5)
			// that are 4-connected to open ocean (role == 3) with real water source blocks
			// (capped at 48 columns per pass for smooth, lag-free filling) so vanilla physics,
			// swimming, underwater fog, and Iris/BSL shaders work identically to natural sea.
			int canalHead = 0;
			int canalTail = 0;
			for (int i = 0; i < REGIONAL_LEN; i++) {
				if (fineRole[i] == 3) {
					queue[canalTail++] = i;
				}
			}
			int canalFilled = 0;
			final int maxCanalFilledPerPass = 48;
			final int seaBlockY = (int) Math.floor(seaLevel);
			final BlockState waterState = net.minecraft.world.level.block.Blocks.WATER.defaultBlockState();
			while (canalHead < canalTail && canalFilled < maxCanalFilledPerPass) {
				int u = queue[canalHead++];
				int ux = u / REGIONAL_SIZE;
				int uz = u % REGIONAL_SIZE;
				for (int dir = 0; dir < 4; dir++) {
					int v = switch (dir) {
						case 0 -> ux > 0 ? u - REGIONAL_SIZE : -1;
						case 1 -> ux + 1 < REGIONAL_SIZE ? u + REGIONAL_SIZE : -1;
						case 2 -> uz > 0 ? u - 1 : -1;
						default -> uz + 1 < REGIONAL_SIZE ? u + 1 : -1;
					};
					if (v >= 0 && fineRole[v] == 0 && fineTag[v] <= 1 && fineBed[v] <= seaLevel - 0.5f) {
						int vx = ox + (v / REGIONAL_SIZE);
						int vz = oz + (v % REGIONAL_SIZE);
						int vcx = vx >> 4;
						int vcz = vz >> 4;
						if (!level.hasChunk(vcx, vcz)) {
							continue;
						}
						int yStart = Math.max(deepMinY, (int) Math.floor(fineBed[v]));
						boolean placedAny = false;
						for (int wy = yStart; wy <= seaBlockY; wy++) {
							cursor.set(vx, wy, vz);
							BlockState cur = level.getBlockState(cursor);
							if (cur.isAir()
								|| (cur.is(net.minecraft.world.level.block.Blocks.WATER) && !cur.getFluidState().isSource())
								|| (cur.canBeReplaced(net.minecraft.world.level.material.Fluids.WATER) && !cur.is(net.minecraft.world.level.block.Blocks.WATER))) {
								level.setBlock(cursor, waterState, 2);
								placedAny = true;
							}
						}
						if (placedAny) {
							terrainCache.remove(((long) vcx << 32) | (vcz & 0xFFFFFFFFL));
							pendingBedResync = true;
						}
						fineTag[v] = 2;
						fineSurf[v] = seaLevel;
						fineRole[v] = 3;
						queue[canalTail++] = v;
						canalFilled++;
						if (canalFilled >= maxCanalFilledPerPass) {
							break;
						}
					}
				}
			}

			long tBedShore0 = System.nanoTime();
			// Expand shore_mask (role = 1) onto low coastal beaches up to 8 blocks inland
			// strictly from open-ocean shores (role == 3), never from enclosed ponds/lakes.
			int shoreHead = 0;
			int shoreTail = 0;
			int[] shoreDist = this.regShoreDist;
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
				int v;
				if (ux > 0) {
					v = u - REGIONAL_SIZE;
					if (fineRole[v] == 0 && fineTag[v] == 0 && fineBed[v] <= base + 1.5f) {
						fineRole[v] = 1; fineSurf[v] = base; shoreDist[v] = d + 1; queue[shoreTail++] = v;
					}
				}
				if (ux + 1 < REGIONAL_SIZE) {
					v = u + REGIONAL_SIZE;
					if (fineRole[v] == 0 && fineTag[v] == 0 && fineBed[v] <= base + 1.5f) {
						fineRole[v] = 1; fineSurf[v] = base; shoreDist[v] = d + 1; queue[shoreTail++] = v;
					}
				}
				if (uz > 0) {
					v = u - 1;
					if (fineRole[v] == 0 && fineTag[v] == 0 && fineBed[v] <= base + 1.5f) {
						fineRole[v] = 1; fineSurf[v] = base; shoreDist[v] = d + 1; queue[shoreTail++] = v;
					}
				}
				if (uz + 1 < REGIONAL_SIZE) {
					v = u + 1;
					if (fineRole[v] == 0 && fineTag[v] == 0 && fineBed[v] <= base + 1.5f) {
						fineRole[v] = 1; fineSurf[v] = base; shoreDist[v] = d + 1; queue[shoreTail++] = v;
					}
				}
			}

			// Expand basin spout/channel apron (role = 1) up to 4 blocks from role == 2
			// onto dry cells at or below the water surface (+0.02m), rejecting intact full-block banks
			// and never overwriting vanilla water (fineTag >= 1).
			final int basinSpoutRadius = 4;
			int spoutHead = 0;
			int spoutTail = 0;
			for (int i = 0; i < REGIONAL_LEN; i++) {
				if (fineRole[i] == 2) {
					queue[spoutTail] = i;
					shoreDist[i] = 0;
					spoutTail++;
				}
			}
			while (spoutHead < spoutTail) {
				int u = queue[spoutHead++];
				int d = shoreDist[u];
				if (d >= basinSpoutRadius) {
					continue;
				}
				int ux = u / REGIONAL_SIZE;
				int uz = u % REGIONAL_SIZE;
				float base = fineSurf[u];
				int v;
				if (ux > 0) {
					v = u - REGIONAL_SIZE;
					if (fineRole[v] == 0 && fineTag[v] == 0 && fineBed[v] <= base + 0.02f) {
						fineRole[v] = 1; fineSurf[v] = base; shoreDist[v] = d + 1; queue[spoutTail++] = v;
					}
				}
				if (ux + 1 < REGIONAL_SIZE) {
					v = u + REGIONAL_SIZE;
					if (fineRole[v] == 0 && fineTag[v] == 0 && fineBed[v] <= base + 0.02f) {
						fineRole[v] = 1; fineSurf[v] = base; shoreDist[v] = d + 1; queue[spoutTail++] = v;
					}
				}
				if (uz > 0) {
					v = u - 1;
					if (fineRole[v] == 0 && fineTag[v] == 0 && fineBed[v] <= base + 0.02f) {
						fineRole[v] = 1; fineSurf[v] = base; shoreDist[v] = d + 1; queue[spoutTail++] = v;
					}
				}
				if (uz + 1 < REGIONAL_SIZE) {
					v = u + 1;
					if (fineRole[v] == 0 && fineTag[v] == 0 && fineBed[v] <= base + 0.02f) {
						fineRole[v] = 1; fineSurf[v] = base; shoreDist[v] = d + 1; queue[spoutTail++] = v;
					}
				}
			}

			MemorySegment.copy(fineBed, 0, regionalBedSeg, ValueLayout.JAVA_FLOAT, 0, REGIONAL_LEN);
			MemorySegment.copy(fineSurf, 0, regionalBaseSurfaceSeg, ValueLayout.JAVA_FLOAT, 0, REGIONAL_LEN);
			MemorySegment.copy(fineRole, 0, regionalCellRoleSeg, ValueLayout.JAVA_BYTE, 0, REGIONAL_LEN);
			MemorySegment.copy(fineTag, 0, regionalWaterPresentSeg, ValueLayout.JAVA_BYTE, 0, REGIONAL_LEN);

			long tBedCoarse0 = System.nanoTime();
			int halfStep = COARSE_STEP / 2;
			float[] cBed = this.regCoarseBed;
			float[] cSurf = this.regCoarseSurf;
			boolean[] cWet = this.regCoarseWet;
			boolean[] cVis = this.regCoarseVisited;
			int[] cQueue = this.regCoarseQueue;
			// Lazy 12x12 coarse biome cache (4x4 cell stride, max 144 calls) so missing/unloaded
			// coarse cells never trigger 1,500+ slow level.getBiome() calls (was ~58ms per rebuild).
			byte[] coarseBiomeOcean = null;
			net.minecraft.world.level.biome.BiomeResolver coarseBiomeResolver = null;
			int coarseQy = ((int) Math.floor(seaLevel)) >> 2;
			for (int x = 0; x < COARSE_SIZE; x++) {
				int wx0 = cox + x * COARSE_STEP;
				int wx = wx0 + halfStep;
				for (int z = 0; z < COARSE_SIZE; z++) {
					int wz0 = coz + z * COARSE_STEP;
					int wz = wz0 + halfStep;
					int chunkX = wx >> 4;
					int chunkZ = wz >> 4;
					int cidx = x * COARSE_SIZE + z;
					cVis[cidx] = false;
					if (level.hasChunk(chunkX, chunkZ)) {
						CachedChunk chunk = getOrScanChunk(level, chunkX, chunkZ, deepMinY, maxY, cursor, false);
						if (chunk != null) {
							int wetCount = 0;
							float wetBedSum = 0.0f;
							float wetSurfSum = 0.0f;
							for (int dx = 0; dx < COARSE_STEP; dx++) {
								int lx = (wx0 + dx) & 15;
								for (int dz = 0; dz < COARSE_STEP; dz++) {
									int localIdx = (lx << 4) | ((wz0 + dz) & 15);
									byte ct = chunk.waterTag[localIdx];
									if (ct >= 1) {
										wetCount++;
										wetBedSum += chunk.bedY[localIdx];
										wetSurfSum += chunk.surfaceY[localIdx];
									}
								}
							}
							if (wetCount > 0) {
								cBed[cidx] = wetBedSum / wetCount;
								cSurf[cidx] = wetSurfSum / wetCount;
								cWet[cidx] = true;
							} else {
								int localIdx = ((wx & 15) << 4) | (wz & 15);
								cBed[cidx] = chunk.bedY[localIdx];
								cSurf[cidx] = seaLevel;
								cWet[cidx] = false;
							}
						} else {
							if (coarseBiomeOcean == null) {
								coarseBiomeOcean = new byte[12 * 12];
								coarseBiomeResolver = level.getChunkSource().getGenerator().getBiomeSource()
									.createUncachedResolver(level.getChunkSource().randomState());
							}
							int bi = (x >> 2) * 12 + (z >> 2);
							byte cached = coarseBiomeOcean[bi];
							if (cached == 0) {
								int bwx = cox + ((x >> 2) * 4 + 2) * COARSE_STEP;
								int bwz = coz + ((z >> 2) * 4 + 2) * COARSE_STEP;
								boolean oc = coarseBiomeResolver.getNoiseBiome(bwx >> 2, coarseQy, bwz >> 2).is(BiomeTags.IS_OCEAN);
								cached = (byte) (oc ? 2 : 1);
								coarseBiomeOcean[bi] = cached;
							}
							boolean isOcean = cached == 2;
							cBed[cidx] = isOcean ? (seaLevel - 6.0f) : (seaLevel + 4.0f);
							cSurf[cidx] = seaLevel;
							cWet[cidx] = isOcean;
						}
					} else {
						if (coarseBiomeOcean == null) {
							coarseBiomeOcean = new byte[12 * 12];
							coarseBiomeResolver = level.getChunkSource().getGenerator().getBiomeSource()
								.createUncachedResolver(level.getChunkSource().randomState());
						}
						int bi = (x >> 2) * 12 + (z >> 2);
						byte cached = coarseBiomeOcean[bi];
						if (cached == 0) {
							int bwx = cox + ((x >> 2) * 4 + 2) * COARSE_STEP;
							int bwz = coz + ((z >> 2) * 4 + 2) * COARSE_STEP;
							boolean oc = coarseBiomeResolver.getNoiseBiome(bwx >> 2, coarseQy, bwz >> 2).is(BiomeTags.IS_OCEAN);
							cached = (byte) (oc ? 2 : 1);
							coarseBiomeOcean[bi] = cached;
						}
						boolean isOcean = cached == 2;
						cBed[cidx] = isOcean ? (seaLevel - 6.0f) : (seaLevel + 4.0f);
						cSurf[cidx] = seaLevel;
						cWet[cidx] = isOcean;
					}
					regionalCoarseBedSeg.setAtIndex(ValueLayout.JAVA_FLOAT, cidx, cBed[cidx]);
					regionalCoarseBaseSurfaceSeg.setAtIndex(ValueLayout.JAVA_FLOAT, cidx, cSurf[cidx]);
					regionalCoarseWaterSeg.setAtIndex(ValueLayout.JAVA_BYTE, cidx, (byte) 0);
				}
			}
			long tBedCoarseBfs0 = System.nanoTime();
			// Geometric 4-connected BFS on Tier 2 coarse grid so coastal cliff cells connected
			// to open ocean stay active (2) instead of dropping to inland (1) or dry (0).
			for (int start = 0; start < COARSE_LEN; start++) {
				if (cVis[start] || !cWet[start]) {
					continue;
				}
				cVis[start] = true;
				int head = 0;
				int tail = 0;
				cQueue[tail++] = start;
				int deepSea = 0;
				int seaCells = 0;
				boolean touchesEdge = false;
				while (head < tail) {
					int u = cQueue[head++];
					float su = cSurf[u];
					if (Math.abs(su - seaLevel) <= 0.6f) {
						seaCells++;
						if (cBed[u] <= seaLevel - 2.5f) {
							deepSea++;
						}
					}
					int ux = u / COARSE_SIZE;
					int uz = u % COARSE_SIZE;
					if (ux == 0 || ux == COARSE_SIZE - 1 || uz == 0 || uz == COARSE_SIZE - 1) {
						touchesEdge = true;
					}
					if (ux > 0) {
						int v = (ux - 1) * COARSE_SIZE + uz;
						if (!cVis[v] && cWet[v] && Math.abs(cSurf[v] - su) <= 0.5f) {
							cVis[v] = true;
							cQueue[tail++] = v;
						}
					}
					if (ux + 1 < COARSE_SIZE) {
						int v = (ux + 1) * COARSE_SIZE + uz;
						if (!cVis[v] && cWet[v] && Math.abs(cSurf[v] - su) <= 0.5f) {
							cVis[v] = true;
							cQueue[tail++] = v;
						}
					}
					if (uz > 0) {
						int v = ux * COARSE_SIZE + (uz - 1);
						if (!cVis[v] && cWet[v] && Math.abs(cSurf[v] - su) <= 0.5f) {
							cVis[v] = true;
							cQueue[tail++] = v;
						}
					}
					if (uz + 1 < COARSE_SIZE) {
						int v = ux * COARSE_SIZE + (uz + 1);
						if (!cVis[v] && cWet[v] && Math.abs(cSurf[v] - su) <= 0.5f) {
							cVis[v] = true;
							cQueue[tail++] = v;
						}
					}
				}
				if (tail >= 2 || touchesEdge) {
					boolean isOcean = deepSea >= 4 || (touchesEdge && deepSea > 0 && seaCells * 2 >= tail);
					byte cw = (byte) (isOcean ? 2 : 1);
					for (int i = 0; i < tail; i++) {
						regionalCoarseWaterSeg.setAtIndex(ValueLayout.JAVA_BYTE, cQueue[i], cw);
					}
				}
			}

			long tBedMacro0 = System.nanoTime();
			// Tier-0 map-scale macro ocean map (64x64 chunks = 1024x1024 blocks, 1 cell per chunk).
			// Rebuild only when moving >= 128 blocks (8 chunks) or every 400 ticks, and sample
			// unloaded biome noise on a 4x4 chunk stride (256 calls instead of 4,096 — 16x cheaper).
			int macroHalfSpan = (MACRO_SIZE * MACRO_STEP) / 2;
			int mox = Math.floorDiv(cx - macroHalfSpan, 16) * 16;
			int moz = Math.floorDiv(cz - macroHalfSpan, 16) * 16;
			boolean macroMoved = Math.abs(mox - lastMacroOx[c]) >= 128 || Math.abs(moz - lastMacroOz[c]) >= 128;
			if (lastMacroTick[c] == 0 || macroMoved || (tickCounter - lastMacroTick[c]) >= 400) {
				lastMacroOx[c] = mox;
				lastMacroOz[c] = moz;
				lastMacroTick[c] = Math.max(1, tickCounter);
				var macroBiomeResolver = level.getChunkSource().getGenerator().getBiomeSource()
					.createUncachedResolver(level.getChunkSource().randomState());
				int macroQy = ((int) Math.floor(seaLevel)) >> 2;
				// Pre-sample unloaded biome wetness on a 16x16 coarse lattice (64m spacing)
				boolean[] coarseWet = new boolean[16 * 16];
				for (int bx = 0; bx < 16; bx++) {
					int bwx = mox + (bx * 4 + 2) * MACRO_STEP;
					for (int bz = 0; bz < 16; bz++) {
						int bwz = moz + (bz * 4 + 2) * MACRO_STEP;
						var b = macroBiomeResolver.getNoiseBiome(bwx >> 2, macroQy, bwz >> 2);
						coarseWet[bx * 16 + bz] = b.is(BiomeTags.IS_OCEAN) || b.is(BiomeTags.IS_DEEP_OCEAN);
					}
				}
				for (int x = 0; x < MACRO_SIZE; x++) {
					int wx = mox + x * MACRO_STEP + 8;
					int bx = x >> 2;
					for (int z = 0; z < MACRO_SIZE; z++) {
						int wz = moz + z * MACRO_STEP + 8;
						long midx = (long) x * MACRO_SIZE + z;
						boolean isWet = false;
						float macroBed = seaLevel + 4.0f;
						int chunkX = wx >> 4;
						int chunkZ = wz >> 4;
						if (level.hasChunk(chunkX, chunkZ)) {
							CachedChunk chunk = getOrScanChunk(level, chunkX, chunkZ, deepMinY, maxY, cursor, false);
							if (chunk != null) {
								int mWetCount = 0;
								float mBedSum = 0.0f;
								for (int i = 0; i < 256; i++) {
									if (chunk.waterTag[i] >= 1) {
										mWetCount++;
										mBedSum += chunk.bedY[i];
									}
								}
								if (mWetCount > 0) {
									isWet = true;
									macroBed = mBedSum / mWetCount;
								}
							} else {
								isWet = coarseWet[bx * 16 + (z >> 2)];
								macroBed = isWet ? (seaLevel - 6.0f) : (seaLevel + 4.0f);
							}
						} else {
							isWet = coarseWet[bx * 16 + (z >> 2)];
							macroBed = isWet ? (seaLevel - 6.0f) : (seaLevel + 4.0f);
						}
						regionalMacroBedSeg.setAtIndex(ValueLayout.JAVA_FLOAT, midx, macroBed);
						regionalMacroWaterSeg.setAtIndex(ValueLayout.JAVA_BYTE, midx, (byte) (isWet ? 2 : 0));
					}
				}
				PhysicsNative.simUpdateRegionalClusterMacro(
					simWorld, c, mox, moz,
					regionalMacroBedSeg, regionalMacroWaterSeg, MACRO_LEN, seaLevel
				);
			}
			long tBedFfi0 = System.nanoTime();
			PhysicsNative.simUpdateRegionalClusterBed(
				simWorld, c, ox, oz,
				regionalBedSeg, regionalBaseSurfaceSeg, regionalCellRoleSeg, regionalWaterPresentSeg, REGIONAL_LEN,
				cox, coz, regionalCoarseBedSeg, regionalCoarseBaseSurfaceSeg, regionalCoarseWaterSeg, COARSE_LEN,
				seaLevel
			);
			long tBedEnd = System.nanoTime();
			double bedTotalMs = (tBedEnd - tBed0) / 1_000_000.0;
			if (bedTotalMs >= 100.0 && PerfProfiler.isEnabled()) {
				com.mcphy.McPhyMod.LOGGER.info(String.format(
					"[mc-phy-bed-spike] c=%d moved=%s scanCnt=%d | tot=%.1f (sc=%.1f cp=%.1f ov=%.1f fbfs=%.1f can=%.1f sh=%.1f crs=%.1f cbfs=%.1f mac=%.1f ffi=%.1f)",
					c, moved, scanCandCount, bedTotalMs,
					(tBedScan - tBed0) / 1e6,
					(tBedOver0 - tBedCopy0) / 1e6,
					(tBedBfs0 - tBedOver0) / 1e6,
					(tBedCanal0 - tBedBfs0) / 1e6,
					(tBedShore0 - tBedCanal0) / 1e6,
					(tBedCoarse0 - tBedShore0) / 1e6,
					(tBedCoarseBfs0 - tBedCoarse0) / 1e6,
					(tBedMacro0 - tBedCoarseBfs0) / 1e6,
					(tBedFfi0 - tBedMacro0) / 1e6,
					(tBedEnd - tBedFfi0) / 1e6
				));
			}
		}
	}

	private boolean isChunkInAnyPlayerCone(ServerLevel level, int chunkX, int chunkZ, int clusterCx, int clusterCz) {
		for (ServerPlayer player : level.players()) {
			double pdx = player.getX() - clusterCx;
			double pdz = player.getZ() - clusterCz;
			if (pdx * pdx + pdz * pdz > 140.0 * 140.0) {
				continue;
			}
			float[] lk = playerLookCache.get(player.getUUID());
			if (lk == null) {
				continue;
			}
			if (isChunkInCone(chunkX, chunkZ, player.getX(), player.getZ(), lk[0], lk[1])) {
				return true;
			}
		}
		return false;
	}

	private static boolean isChunkInCone(int chunkX, int chunkZ, double playerX, double playerZ, float lookX, float lookZ) {
		double relX = (chunkX * 16.0 + 8.0) - playerX;
		double relZ = (chunkZ * 16.0 + 8.0) - playerZ;
		double fwdDot = relX * lookX + relZ * lookZ;
		if (fwdDot < -20.0) {
			return false;
		}
		if (fwdDot <= 16.0) {
			return true;
		}
		double sideDot = Math.abs(relX * (-lookZ) + relZ * lookX);
		return sideDot <= fwdDot * 1.65 + 24.0;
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
			if (cached == null) {
				pendingBedResync = true;
			}
			return cached; // returns stale cached if expired, or null if never scanned yet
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
		cached.candCount = 0;
		cached.candidatesPushed = false;
		topSolidDirty = true;
		pendingCandidateChunks.add(cached);
		for (int lx = 0; lx < 16; lx++) {
			int wx = baseX + lx;
			for (int lz = 0; lz < 16; lz++) {
				int wz = baseZ + lz;
				float bed = minY;
				float topSolid = minY;
				boolean foundTopSolid = false;
				float surf = 0.0f;
				boolean hasWater = false;
				boolean isSource = false;
				boolean isWaterlogged = false;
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
						isWaterlogged = waterlogged;
						surf = y + (waterlogged ? (8.0f / 9.0f) : fs.getHeight(level, cursor));
						surfYBlock = y;
					}
					boolean solid = !bs.getCollisionShape(level, cursor).isEmpty() && !waterlogged;
					if (solid && !foundTopSolid) {
						topSolid = y + 1.0f;
						foundTopSolid = true;
						if (cached.candCount < 16 && !bs.hasBlockEntity()) {
							byte cKind = 0;
							if (bs.is(BlockTags.LOGS)) {
								cKind = 1;
							} else if (bs.is(BlockTags.LEAVES) || bs.is(BlockTags.CROPS)) {
								cKind = 4; // foliage ~16 m/s
							} else if (bs.is(BlockTags.WOODEN_SLABS) || bs.is(BlockTags.WOODEN_STAIRS)
								|| bs.is(BlockTags.PLANKS) || bs.is(BlockTags.FENCES) || bs.is(BlockTags.DOORS)
								|| bs.is(Blocks.GLASS_PANE)) {
								int sky = level.getBrightness(LightLayer.SKY, cursor.above());
								if (sky > 0) {
									int solidNbrs = 0;
									for (Direction d : Direction.Plane.HORIZONTAL) {
										BlockPos np = cursor.relative(d);
										if (!level.getBlockState(np).getCollisionShape(level, np).isEmpty()) {
											solidNbrs++;
										}
									}
									if (solidNbrs < 2) {
										cKind = 2; // wood >= 34 m/s
									} else if (solidNbrs == 2) {
										cKind = 3; // supported wood, extra resistance
									}
								}
							} else if (bs.is(BlockTags.STONE_BRICKS) || bs.is(Blocks.COBBLESTONE) || bs.is(Blocks.BRICKS)
								|| bs.is(Blocks.SMOOTH_STONE)) {
								cKind = 5; // masonry >= 58 m/s
							}
							if (cKind != 0) {
								int ci = cached.candCount++;
								cached.candX[ci] = wx;
								cached.candY[ci] = y;
								cached.candZ[ci] = wz;
								cached.candKind[ci] = cKind;
							}
						}
					}
					// Skip replaceable underwater plants/kelp/seagrass (empty collision shape);
					// treat waterlogged slabs/fences as water-bearing columns above solid bed.
					if (solid) {
						bed = y + 1.0f;
						break;
					}
				}
				byte tag = 0;
				if (hasWater) {
					tag = (byte) (isWaterlogged ? 4 : (isSource ? 2 : 1));
				}
				int localIdx = (lx << 4) | lz;
				cached.bedY[localIdx] = bed;
				cached.topSolidY[localIdx] = topSolid;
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

		// Assign each player to exactly ONE wave cluster (nearest, with ~12% hysteresis)
		// so overlapping cluster radii never ping-pong the client's SNAPSHOT_QUEUE and Sodium chunks.
		Map<UUID, Integer> assignedCluster = new HashMap<>(level.players().size() * 2);
		boolean[] clusterHasPlayers = new boolean[activeClusterCount];
		for (ServerPlayer player : level.players()) {
			int px = (int) Math.floor(player.getX());
			int pz = (int) Math.floor(player.getZ());
			int bestC = 0;
			long bestDistSq = Long.MAX_VALUE;
			for (int c = 0; c < activeClusterCount; c++) {
				long dx = px - clusterCentersX[c];
				long dz = pz - clusterCentersZ[c];
				long d2 = dx * dx + dz * dz;
				if (d2 < bestDistSq) {
					bestDistSq = d2;
					bestC = c;
				}
			}
			Integer prevC = playerNearestCluster.get(player.getUUID());
			if (prevC != null && prevC >= 0 && prevC < activeClusterCount && prevC != bestC) {
				long pdx = px - clusterCentersX[prevC];
				long pdz = pz - clusterCentersZ[prevC];
				long prevDistSq = pdx * pdx + pdz * pdz;
				// Stay with previous cluster unless another cluster is clearly closer
				if (prevDistSq <= bestDistSq + (bestDistSq >> 2) + 256L) {
					bestC = prevC;
				}
			}
			playerNearestCluster.put(player.getUUID(), bestC);
			assignedCluster.put(player.getUUID(), bestC);
			clusterHasPlayers[bestC] = true;
		}

		for (int c = 0; c < activeClusterCount; c++) {
			if (!clusterHasPlayers[c]) {
				continue;
			}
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
				if (role >= 2 || hi > bi + 0.015f) {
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
			for (ServerPlayer player : level.players()) {
				Integer assigned = assignedCluster.get(player.getUUID());
				if (assigned != null && assigned == c) {
					ServerPlayNetworking.send(player, payload);
				}
			}
		}
	}

	private void syncSnappedTethers(ServerLevel overworld) {
		if (activeTethers.isEmpty()) {
			return;
		}
		int count = PhysicsNative.simGetTetherLengths(simWorld, tetherIdsSeg, tetherLensSeg, 128);
		java.util.Map<Integer, Float> liveLens = new java.util.HashMap<>(count);
		for (int i = 0; i < count; i++) {
			liveLens.put(
				tetherIdsSeg.getAtIndex(ValueLayout.JAVA_INT, i),
				tetherLensSeg.getAtIndex(ValueLayout.JAVA_FLOAT, i)
			);
		}
		boolean anyChanged = false;
		boolean anySnapped = activeTethers.entrySet().removeIf(e -> {
			if (!liveLens.containsKey(e.getKey())) {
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
				activeTetherUuids.remove(e.getKey());
				return true;
			}
			return false;
		});
		for (var e : activeTethers.entrySet()) {
			Float liveLen = liveLens.get(e.getKey());
			ModPayloads.TetherEntry old = e.getValue();
			if (liveLen != null && Math.abs(liveLen - old.restLen()) > 0.04f) {
				e.setValue(new ModPayloads.TetherEntry(
					old.id(),
					old.entityIdA(), old.lxA(), old.lyA(), old.lzA(),
					old.entityIdB(), old.lxB(), old.lyB(), old.lzB(),
					old.worldBX(), old.worldBY(), old.worldBZ(),
					liveLen
				));
				anyChanged = true;
			}
		}
		if (anySnapped || anyChanged) {
			broadcastTethers(overworld);
		}
		if (anySnapped) {
			saveTethers();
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
		long curClock = overworld.getOverworldClockTime();
		float dayTimeNorm = ((curClock % 24000L + 24000L) % 24000L) / 24000.0f;
		// Dawn/late-night window: peaks around sunrise (0.0 / 1.0)
		float dawnCos = (float) Math.cos(dayTimeNorm * Math.PI * 2.0);
		float dawnFactor = Math.max(0.0f, dawnCos);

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

			float altAboveSea = Math.max(0.0f, (float) player.getY() - seaLevel);
			float localTemp = 0.7f - altAboveSea * 0.0045f;
			float fogDensity = 0.0f;

			int px = Mth.floor(player.getX());
			int pz = Mth.floor(player.getZ());
			int pcx = px >> 4;
			int pcz = pz >> 4;
			if (overworld.hasChunk(pcx, pcz)) {
				// 5-tap +-12 block biome blend so ocean <-> desert/cold coastlines transition smoothly
				final int[] tapOx = { 0, -12, 12, 0, 0 };
				final int[] tapOz = { 0, 0, 0, -12, 12 };
				final float[] tapW = { 2.0f, 1.0f, 1.0f, 1.0f, 1.0f };
				float sumTemp = 0.0f;
				float sumArid = 0.0f;
				float sumW = 0.0f;
				BlockPos.MutableBlockPos bPos = new BlockPos.MutableBlockPos();
				int py = player.blockPosition().getY();
				for (int t = 0; t < 5; t++) {
					int tx = px + tapOx[t];
					int tz = pz + tapOz[t];
					if (!overworld.hasChunk(tx >> 4, tz >> 4)) {
						continue;
					}
					bPos.set(tx, py, tz);
					var bHolder = overworld.getBiome(bPos);
					var bVal = bHolder.value();
					float bTemp = bVal.getBaseTemperature();
					boolean sav = bHolder.is(BiomeTags.IS_SAVANNA);
					boolean arid = (!bVal.hasPrecipitation() || bTemp >= 1.5f) && !sav;
					float w = tapW[t];
					sumTemp += bTemp * w;
					sumArid += (arid ? 1.0f : 0.0f) * w;
					sumW += w;
				}
				float baseTemp = sumW > 0.0f ? (sumTemp / sumW) : overworld.getBiome(player.blockPosition()).value().getBaseTemperature();
				float aridFactor = sumW > 0.0f ? (sumArid / sumW) : 0.0f;
				localTemp = baseTemp - altAboveSea * 0.0045f;

				// Orographic windward lift / leeward rain shadow (strictly chunk-guarded)
				float windHoriz = (float) Math.hypot(wx, wz);
				if (windHoriz > 1.5f) {
					int upX = Mth.floor(player.getX() - (wx / windHoriz) * 24.0f);
					int upZ = Mth.floor(player.getZ() - (wz / windHoriz) * 24.0f);
					if (overworld.hasChunk(upX >> 4, upZ >> 4)) {
						int curSurf = overworld.getHeight(Heightmap.Types.MOTION_BLOCKING, px, pz);
						int upSurf = overworld.getHeight(Heightmap.Types.MOTION_BLOCKING, upX, upZ);
						float slope = (curSurf - upSurf) / 24.0f;
						if (slope > 0.10f) {
							rain = Math.min(1.5f, rain * (1.0f + Math.min(0.45f, slope * 0.40f)));
						} else if (slope < -0.10f) {
							rain *= Math.max(0.55f, 1.0f + slope * 0.35f);
						}
					}
				}

				// Smoothly suppress light showers across arid coastlines while preserving major cyclone storm rain
				if (aridFactor > 0.01f) {
					float aridMult = rain >= 0.45f ? 0.55f : 0.15f;
					rain *= (1.0f - aridFactor) + aridFactor * aridMult;
				}
				if (aridFactor < 0.75f && dawnFactor > 0.15f && windHoriz < 5.0f && altAboveSea < 35.0f) {
					float calm = 1.0f - Math.min(1.0f, windHoriz / 5.0f);
					fogDensity = Math.min(0.85f, dawnFactor * calm * (0.45f + rain * 0.40f) * (1.0f - aridFactor));
				}
			}

			float prevEma = playerPressureEma.getOrDefault(player.getUUID(), pressure);
			float trend = pressure - prevEma;
			float nextEma = prevEma + (pressure - prevEma) * 0.05f;
			playerPressureEma.put(player.getUUID(), nextEma);

			if (thunder > 0.72f) {
				maybeTriggerStormLightning(overworld, player);
			}

			ServerPlayNetworking.send(
				player,
				new ModPayloads.WeatherSyncPayload(wx, wy, wz, rain, thunder, pressure, trend, localTemp, fogDensity, cells)
			);
		}
	}

	private void maybeTriggerStormLightning(ServerLevel overworld, ServerPlayer player) {
		long gameTime = overworld.getGameTime();
		long nextAllowed = playerNextLightningTick.getOrDefault(player.getUUID(), 0L);
		if (gameTime < nextAllowed) {
			return;
		}
		var rng = overworld.getRandom();
		double angle = rng.nextDouble() * Math.PI * 2.0;
		double dist = 14.0 + rng.nextDouble() * 34.0;
		int tx = Mth.floor(player.getX() + Math.cos(angle) * dist);
		int tz = Mth.floor(player.getZ() + Math.sin(angle) * dist);
		if (!overworld.hasChunk(tx >> 4, tz >> 4)) {
			return;
		}
		int ty = overworld.getHeight(Heightmap.Types.MOTION_BLOCKING, tx, tz);
		BlockPos strikePos = new BlockPos(tx, ty, tz);
		double boltX = tx + 0.5;
		double boltY = ty;
		double boltZ = tz + 0.5;

		// Divert storm lightning only to sky-exposed, upward-facing, non-submerged vanilla
		// LightningRodBlocks (never Aero-Lightning Rods or horizontal/downward propulsion rods).
		double bestRodD2 = 48.0 * 48.0;
		PhysicsVesselEntity struckVessel = null;
		short struckLx = 0, struckLy = 0, struckLz = 0;
		for (PhysicsVesselEntity v : overworld.getEntitiesOfClass(
			PhysicsVesselEntity.class,
			new net.minecraft.world.phys.AABB(strikePos).inflate(48.0)
		)) {
			if (v.isRemoved() || v.getVoxels().isEmpty()) {
				continue;
			}
			var vRot = v.getRotation();
			var vCom = v.getComLocal();
			var vList = v.getVoxels();
			for (ModPayloads.VoxelEntry ve : vList) {
				BlockState vbs = net.minecraft.world.level.block.Block.stateById(ve.blockStateId());
				if (!(vbs.getBlock() instanceof net.minecraft.world.level.block.LightningRodBlock)
					|| vbs.is(com.mcphy.block.ModBlocks.AERO_ROD)) {
					continue;
				}
				if (vbs.getValue(net.minecraft.world.level.block.LightningRodBlock.FACING) != net.minecraft.core.Direction.UP
					|| vbs.getValue(net.minecraft.world.level.block.LightningRodBlock.WATERLOGGED)
					|| vbs.getValue(net.minecraft.world.level.block.LightningRodBlock.POWERED)) {
					continue;
				}
				boolean covered = false;
				for (ModPayloads.VoxelEntry above : vList) {
					if (above.lx() == ve.lx() && above.lz() == ve.lz() && above.ly() > ve.ly()
						&& (above.flags() & com.mcphy.block.PhysicsHelmBlock.FLAG_SOLID) != 0) {
						covered = true;
						break;
					}
				}
				if (covered) {
					continue;
				}
				org.joml.Vector3f rp = new org.joml.Vector3f(
					ve.lx() - vCom.x, ve.ly() + 0.5f - vCom.y, ve.lz() - vCom.z
				).rotate(vRot).add((float) v.getX(), (float) v.getY(), (float) v.getZ());
				double dx = rp.x - boltX;
				double dz = rp.z - boltZ;
				double d2 = dx * dx + dz * dz;
				if (d2 < bestRodD2) {
					bestRodD2 = d2;
					boltX = rp.x;
					boltY = rp.y;
					boltZ = rp.z;
					struckVessel = v;
					struckLx = ve.lx();
					struckLy = ve.ly();
					struckLz = ve.lz();
				}
			}
		}

		boolean nearVesselOrFlammable = (struckVessel != null) || !overworld.getEntitiesOfClass(
			PhysicsVesselEntity.class,
			new net.minecraft.world.phys.AABB(strikePos).inflate(3.5)
		).isEmpty();
		if (!nearVesselOrFlammable) {
			for (BlockPos probe : BlockPos.betweenClosed(tx - 3, ty - 2, tz - 3, tx + 3, ty + 2, tz + 3)) {
				if (!overworld.hasChunk(probe.getX() >> 4, probe.getZ() >> 4)) {
					continue;
				}
				BlockState st = overworld.getBlockState(probe);
				if (st.is(BlockTags.LOGS) || st.is(BlockTags.PLANKS) || st.is(BlockTags.LEAVES) || st.is(BlockTags.WOOL)) {
					nearVesselOrFlammable = true;
					break;
				}
			}
		}

		LightningBolt bolt = EntityTypes.LIGHTNING_BOLT.create(overworld, EntitySpawnReason.EVENT);
		if (bolt != null) {
			bolt.setPos(boltX, boltY, boltZ);
			bolt.setVisualOnly(nearVesselOrFlammable);
			overworld.addFreshEntity(bolt);
			if (struckVessel != null) {
				struckVessel.strikeLightningRod(overworld, struckLx, struckLy, struckLz);
			}
			playerNextLightningTick.put(player.getUUID(), gameTime + 260L + rng.nextInt(100));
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

	private static void clearVanillaWeather(ServerLevel overworld) {
		var wd = overworld.getWeatherData();
		wd.setClearWeatherTime(6000);
		wd.setRainTime(0);
		wd.setThunderTime(0);
		wd.setRaining(false);
		wd.setThundering(false);
		overworld.setRainLevel(0.0f);
		overworld.setThunderLevel(0.0f);
		// Notify clients explicitly: setting rainLevel/thunderLevel directly on ServerLevel
		// prevents advanceWeatherCycle from seeing a delta and sending STOP_RAINING / level changes.
		var playerList = overworld.getServer().getPlayerList();
		playerList.broadcastAll(new net.minecraft.network.protocol.game.ClientboundGameEventPacket(
			net.minecraft.network.protocol.game.ClientboundGameEventPacket.STOP_RAINING, 0.0f));
		playerList.broadcastAll(new net.minecraft.network.protocol.game.ClientboundGameEventPacket(
			net.minecraft.network.protocol.game.ClientboundGameEventPacket.RAIN_LEVEL_CHANGE, 0.0f));
		playerList.broadcastAll(new net.minecraft.network.protocol.game.ClientboundGameEventPacket(
			net.minecraft.network.protocol.game.ClientboundGameEventPacket.THUNDER_LEVEL_CHANGE, 0.0f));
	}

	public void clearWeatherCells(ServerLevel overworld) {
		PhysicsNative.simClearWeatherCells(simWorld);
		clearVanillaWeather(overworld);
		broadcastWeather(overworld);
	}

	public void setBaseWind(ServerLevel overworld, float angleRad, float breeze) {
		PhysicsNative.simSetBaseWind(simWorld, angleRad, breeze);
		broadcastWeather(overworld);
	}

	public boolean removeWeatherCell(ServerLevel overworld, int id) {
		boolean removed = PhysicsNative.simRemoveWeatherCell(simWorld, id);
		if (removed) {
			broadcastWeather(overworld);
		}
		return removed;
	}

	public boolean editWeatherCell(
		ServerLevel overworld,
		int id,
		float centerX,
		float centerZ,
		float velX,
		float velZ,
		float radius,
		float halfLength,
		float intensity
	) {
		boolean updated = PhysicsNative.simEditWeatherCell(
			simWorld, id, centerX, centerZ, velX, velZ, radius, halfLength, intensity
		);
		if (updated) {
			broadcastWeather(overworld);
		}
		return updated;
	}

	public void resetWeather(ServerLevel overworld) {
		playerPressureEma.clear();
		playerNextLightningTick.clear();
		PhysicsNative.simResetWeather(simWorld);
		clearVanillaWeather(overworld);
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
			float vx = weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 16);
			float vz = weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 20);
			float r = weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 24);
			float hl = weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 28);
			float inten = weatherCellsSeg.get(ValueLayout.JAVA_FLOAT, base + 32);
			String kindName = switch (kind) {
				case 0 -> "HighPressure";
				case 1 -> "SquallLine";
				case 2 -> "Cyclone";
				case 3 -> "FairCumulus";
				case 4 -> "ColdFront";
				case 5 -> "Supercell";
				case 6 -> "SuperCyclone";
				default -> "Storm";
			};
			double dist = Math.hypot(cx - x, cz - z);
			sb.append(String.format(java.util.Locale.ROOT,
				"\n  #%d %s @ (%.0f, %.0f) vel=(%.1f, %.1f) dist=%.0fm r=%.0f%s int=%.2f",
				id, kindName, cx, cz, vx, vz, dist, r, hl > 1.0f ? String.format(java.util.Locale.ROOT, " hl=%.0f", hl) : "", inten));
		}
		return sb.toString();
	}

	private void saveBasins() {
		if (basinSavePath == null) {
			return;
		}
		try {
			int maxBasins = 1024;
			MemorySegment xzSeg = arena.allocate(ValueLayout.JAVA_INT, maxBasins * 2L);
			MemorySegment dSeg = arena.allocate(ValueLayout.JAVA_FLOAT, maxBasins);
			int count = PhysicsNative.simReadBasinDeltas(simWorld, xzSeg, dSeg, maxBasins);
			Properties props = new Properties();
			for (int i = 0; i < count; i++) {
				float d = dSeg.getAtIndex(ValueLayout.JAVA_FLOAT, i);
				if (Math.abs(d) < 1e-3f) {
					continue;
				}
				int ax = xzSeg.getAtIndex(ValueLayout.JAVA_INT, i * 2L);
				int az = xzSeg.getAtIndex(ValueLayout.JAVA_INT, i * 2L + 1);
				props.setProperty("basin." + ax + "_" + az, Float.toString(d));
			}
			Files.createDirectories(basinSavePath.getParent());
			try (OutputStream out = Files.newOutputStream(basinSavePath)) {
				props.store(out, "MC-Phy persistent basin volume deltas (world anchor X_Z)");
			}
		} catch (Exception ignored) {
		}
	}

	private void loadBasins() {
		if (basinSavePath == null || !Files.exists(basinSavePath)) {
			return;
		}
		try (InputStream in = Files.newInputStream(basinSavePath)) {
			Properties props = new Properties();
			props.load(in);
			int maxBasins = props.size();
			if (maxBasins <= 0) {
				return;
			}
			MemorySegment xzSeg = arena.allocate(ValueLayout.JAVA_INT, maxBasins * 2L);
			MemorySegment dSeg = arena.allocate(ValueLayout.JAVA_FLOAT, maxBasins);
			int loaded = 0;
			for (String key : props.stringPropertyNames()) {
				if (!key.startsWith("basin.")) {
					continue;
				}
				String[] coords = key.substring("basin.".length()).split("_");
				if (coords.length != 2) {
					continue;
				}
				int ax = Integer.parseInt(coords[0]);
				int az = Integer.parseInt(coords[1]);
				float d = Float.parseFloat(props.getProperty(key, "0"));
				if (Math.abs(d) < 1e-3f) {
					continue;
				}
				xzSeg.setAtIndex(ValueLayout.JAVA_INT, loaded * 2L, ax);
				xzSeg.setAtIndex(ValueLayout.JAVA_INT, loaded * 2L + 1, az);
				dSeg.setAtIndex(ValueLayout.JAVA_FLOAT, loaded, d);
				loaded++;
			}
			if (loaded > 0) {
				PhysicsNative.simLoadBasinDeltas(simWorld, xzSeg, dSeg, loaded);
			}
		} catch (Exception ignored) {
		}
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

	private void tryRestorePendingTethers(PhysicsVesselEntity vessel) {
		if (pendingTethers.isEmpty() || !(vessel.level() instanceof ServerLevel level)) {
			return;
		}
		UUID vUuid = vessel.getUUID();
		var it = pendingTethers.iterator();
		while (it.hasNext()) {
			SavedTether st = it.next();
			if (st.uuidB() == null) {
				if (st.uuidA().equals(vUuid)) {
					it.remove();
					addDockMooring(level, vessel, st.lxA(), st.lyA(), st.lzA(), st.worldBX(), st.worldBY(), st.worldBZ(), st.restLen());
				}
			} else if (st.uuidA().equals(vUuid) || st.uuidB().equals(vUuid)) {
				PhysicsVesselEntity vA = null;
				PhysicsVesselEntity vB = null;
				for (PhysicsVesselEntity candidate : vessels.values()) {
					if (candidate.getUUID().equals(st.uuidA())) {
						vA = candidate;
					} else if (candidate.getUUID().equals(st.uuidB())) {
						vB = candidate;
					}
				}
				if (vA != null && vB != null) {
					it.remove();
					addTowLine(level, vA, st.lxA(), st.lyA(), st.lzA(), vB, st.lxB(), st.lyB(), st.lzB(), st.restLen());
				}
			}
		}
	}

	private void saveTethers() {
		if (tetherSavePath == null) {
			return;
		}
		try {
			Properties props = new Properties();
			int idx = 0;
			for (ModPayloads.TetherEntry t : activeTethers.values()) {
				UUID[] uuids = activeTetherUuids.get(t.id());
				if (uuids == null || uuids[0] == null) {
					continue;
				}
				String uuidBStr = uuids[1] != null ? uuids[1].toString() : "none";
				props.setProperty("tether." + idx,
					uuids[0] + "," + t.lxA() + "," + t.lyA() + "," + t.lzA() + ","
						+ uuidBStr + "," + t.lxB() + "," + t.lyB() + "," + t.lzB() + ","
						+ t.worldBX() + "," + t.worldBY() + "," + t.worldBZ() + "," + t.restLen()
				);
				idx++;
			}
			for (SavedTether st : pendingTethers) {
				String uuidBStr = st.uuidB() != null ? st.uuidB().toString() : "none";
				props.setProperty("tether." + idx,
					st.uuidA() + "," + st.lxA() + "," + st.lyA() + "," + st.lzA() + ","
						+ uuidBStr + "," + st.lxB() + "," + st.lyB() + "," + st.lzB() + ","
						+ st.worldBX() + "," + st.worldBY() + "," + st.worldBZ() + "," + st.restLen()
				);
				idx++;
			}
			props.setProperty("tetherCount", Integer.toString(idx));
			Files.createDirectories(tetherSavePath.getParent());
			try (OutputStream out = Files.newOutputStream(tetherSavePath)) {
				props.store(out, "MC-Phy persistent mooring & tow tethers");
			}
		} catch (Exception ignored) {
		}
	}

	private void loadTethers() {
		if (tetherSavePath == null || !Files.exists(tetherSavePath)) {
			return;
		}
		try (InputStream in = Files.newInputStream(tetherSavePath)) {
			Properties props = new Properties();
			props.load(in);
			int count = Integer.parseInt(props.getProperty("tetherCount", "0"));
			pendingTethers.clear();
			for (int i = 0; i < count; i++) {
				String raw = props.getProperty("tether." + i);
				if (raw == null) {
					continue;
				}
				String[] p = raw.split(",");
				if (p.length < 12) {
					continue;
				}
				UUID uuidA = UUID.fromString(p[0]);
				short lxA = Short.parseShort(p[1]);
				short lyA = Short.parseShort(p[2]);
				short lzA = Short.parseShort(p[3]);
				UUID uuidB = "none".equals(p[4]) ? null : UUID.fromString(p[4]);
				short lxB = Short.parseShort(p[5]);
				short lyB = Short.parseShort(p[6]);
				short lzB = Short.parseShort(p[7]);
				float worldBX = Float.parseFloat(p[8]);
				float worldBY = Float.parseFloat(p[9]);
				float worldBZ = Float.parseFloat(p[10]);
				float restLen = Float.parseFloat(p[11]);
				pendingTethers.add(new SavedTether(uuidA, lxA, lyA, lzA, uuidB, lxB, lyB, lzB, worldBX, worldBY, worldBZ, restLen));
			}
		} catch (Exception ignored) {
		}
	}

	public boolean setVesselRespawn(UUID playerUuid, PhysicsVesselEntity vessel, short bx, short by, short bz) {
		SavedVesselRespawn prev = vesselRespawns.get(playerUuid);
		boolean changed = prev == null
			|| !prev.vesselUuid.equals(vessel.getUUID())
			|| prev.bx != bx || prev.by != by || prev.bz != bz;
		vesselRespawns.put(playerUuid, new SavedVesselRespawn(
			vessel.getUUID(), bx, by, bz, vessel.getX(), vessel.getY(), vessel.getZ()
		));
		if (changed) {
			saveRespawns();
		}
		return changed;
	}

	private void handlePlayerRespawn(ServerPlayer player) {
		if (player.getRespawnConfig() != null) {
			if (vesselRespawns.remove(player.getUUID()) != null) {
				saveRespawns();
			}
			return;
		}
		SavedVesselRespawn vr = vesselRespawns.get(player.getUUID());
		if (vr == null) {
			return;
		}
		ServerLevel overworld = player.level().getServer().overworld();
		PhysicsVesselEntity target = null;
		for (PhysicsVesselEntity v : vessels.values()) {
			if (v.getUUID().equals(vr.vesselUuid)) {
				target = v;
				break;
			}
		}
		if (target == null) {
			// Force-load the chunk at the vessel's last known position so it can rehydrate
			overworld.getChunkAt(BlockPos.containing(vr.lastX, vr.lastY, vr.lastZ));
			for (var e : overworld.getEntitiesOfClass(
				PhysicsVesselEntity.class,
				new net.minecraft.world.phys.AABB(
					vr.lastX - 32.0, vr.lastY - 32.0, vr.lastZ - 32.0,
					vr.lastX + 32.0, vr.lastY + 32.0, vr.lastZ + 32.0
				)
			)) {
				if (e.getUUID().equals(vr.vesselUuid)) {
					target = e;
					break;
				}
			}
		}
		if (target == null || target.isRemoved()) {
			vesselRespawns.remove(player.getUUID());
			saveRespawns();
			player.sendSystemMessage(net.minecraft.network.chat.Component.literal("Your vessel bed was missing or destroyed"));
			return;
		}
		org.joml.Vector3f localSpawn = target.findBedSafeLocalPos(vr.bx, vr.by, vr.bz);
		if (localSpawn == null) {
			vesselRespawns.remove(player.getUUID());
			saveRespawns();
			player.sendSystemMessage(net.minecraft.network.chat.Component.literal("Your vessel bed was missing or obstructed"));
			return;
		}
		org.joml.Vector3f worldSpawn = new org.joml.Vector3f(localSpawn)
			.sub(target.getComLocal())
			.rotate(target.getRotation())
			.add((float) target.getX(), (float) target.getY(), (float) target.getZ());
		vr.lastX = target.getX();
		vr.lastY = target.getY();
		vr.lastZ = target.getZ();
		player.teleportTo(overworld, worldSpawn.x, worldSpawn.y, worldSpawn.z, java.util.Set.of(), player.getYRot(), player.getXRot(), false);
		target.syncToPlayer(player);
		DeckCollisionHandler.bindPlayerToVessel(player, target);
	}

	private void saveRespawns() {
		if (respawnSavePath == null) {
			return;
		}
		try {
			Properties props = new Properties();
			int idx = 0;
			for (Map.Entry<UUID, SavedVesselRespawn> e : vesselRespawns.entrySet()) {
				SavedVesselRespawn vr = e.getValue();
				for (PhysicsVesselEntity v : vessels.values()) {
					if (v.getUUID().equals(vr.vesselUuid)) {
						vr.lastX = v.getX();
						vr.lastY = v.getY();
						vr.lastZ = v.getZ();
						break;
					}
				}
				props.setProperty("respawn." + idx,
					e.getKey() + "," + vr.vesselUuid + ","
						+ vr.bx + "," + vr.by + "," + vr.bz + ","
						+ vr.lastX + "," + vr.lastY + "," + vr.lastZ
				);
				idx++;
			}
			props.setProperty("respawnCount", Integer.toString(idx));
			Files.createDirectories(respawnSavePath.getParent());
			try (OutputStream out = Files.newOutputStream(respawnSavePath)) {
				props.store(out, "MC-Phy persistent vessel bed respawns");
			}
		} catch (Exception ignored) {
		}
	}

	private void loadRespawns() {
		if (respawnSavePath == null || !Files.exists(respawnSavePath)) {
			return;
		}
		try (InputStream in = Files.newInputStream(respawnSavePath)) {
			Properties props = new Properties();
			props.load(in);
			int count = Integer.parseInt(props.getProperty("respawnCount", "0"));
			vesselRespawns.clear();
			for (int i = 0; i < count; i++) {
				String raw = props.getProperty("respawn." + i);
				if (raw == null) {
					continue;
				}
				String[] p = raw.split(",");
				if (p.length < 8) {
					continue;
				}
				UUID playerUuid = UUID.fromString(p[0]);
				UUID vesselUuid = UUID.fromString(p[1]);
				short bx = Short.parseShort(p[2]);
				short by = Short.parseShort(p[3]);
				short bz = Short.parseShort(p[4]);
				double lx = Double.parseDouble(p[5]);
				double ly = Double.parseDouble(p[6]);
				double lz = Double.parseDouble(p[7]);
				vesselRespawns.put(playerUuid, new SavedVesselRespawn(vesselUuid, bx, by, bz, lx, ly, lz));
			}
		} catch (Exception ignored) {
		}
	}

	private void sampleAmbientWaterLevel() {
		if (hasAmbientWaterSample && (tickCounter & 3) != 0) {
			return;
		}
		double sumY = 0.0;
		int samples = 0;
		BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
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
			hasAmbientWaterSample = true;
		}
	}

	private void syncTerrainColliders() {
		if (vesselTerrainCache.size() > vessels.size() + 8) {
			vesselTerrainCache.keySet().retainAll(vessels.keySet());
		}

		int count = 0;
		boolean anyChanged = false;
		BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
		BlockPos.MutableBlockPos neighbor = new BlockPos.MutableBlockPos();

		for (PhysicsVesselEntity vessel : vessels.values()) {
			if (vessel.isRemoved() || !(vessel.level() instanceof ServerLevel level)) {
				continue;
			}
			long bodyId = vessel.getBodyId();
			int cx = (int) Math.floor(vessel.getX());
			int cy = (int) Math.floor(vessel.getY());
			int cz = (int) Math.floor(vessel.getZ());

			VesselTerrainCache vc = vesselTerrainCache.computeIfAbsent(bodyId, k -> new VesselTerrainCache());
			int stagger = (int) (Math.abs(bodyId) % 15);
			boolean moved = cx != vc.cx || cy != vc.cy || cz != vc.cz;
			boolean due = (tickCounter - vc.lastRefreshTick) >= 15 && (tickCounter % 15) == stagger;
			if (moved || due || vc.lastRefreshTick < 0) {
				vc.cx = cx;
				vc.cy = cy;
				vc.cz = cz;
				vc.lastRefreshTick = tickCounter;
				int prevCount = vc.count;
				int found = 0;
				int maxForVessel = MAX_TERRAIN_BLOCKS - count;
				int[] xyz = vc.xyz;
				byte[] tiers = vc.tiers;

				for (int x = cx - 8; x <= cx + 8 && found < maxForVessel; x++) {
					for (int y = cy - 6; y <= cy + 4 && found < maxForVessel; y++) {
						for (int z = cz - 8; z <= cz + 8 && found < maxForVessel; z++) {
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
								if (found >= tiers.length) {
									int newCap = Math.max(64, tiers.length * 2);
									tiers = java.util.Arrays.copyOf(tiers, newCap);
									xyz = java.util.Arrays.copyOf(xyz, newCap * 3);
								}
								int base = found * 3;
								xyz[base] = x;
								xyz[base + 1] = y;
								xyz[base + 2] = z;
								tiers[found] = PhysicsHelmBlock.classifyMaterialTier(state);
								found++;
							}
						}
					}
				}
				vc.xyz = xyz;
				vc.tiers = tiers;
				vc.count = found;
				if (found > 0 || prevCount > 0) {
					anyChanged = true;
				}
			}

			int copyN = Math.min(vc.count, MAX_TERRAIN_BLOCKS - count);
			for (int i = 0; i < copyN; i++) {
				long dst = (count + i) * 3L;
				int src = i * 3;
				terrainBlocksSeg.setAtIndex(ValueLayout.JAVA_INT, dst, vc.xyz[src]);
				terrainBlocksSeg.setAtIndex(ValueLayout.JAVA_INT, dst + 1, vc.xyz[src + 1]);
				terrainBlocksSeg.setAtIndex(ValueLayout.JAVA_INT, dst + 2, vc.xyz[src + 2]);
				terrainTiersSeg.setAtIndex(ValueLayout.JAVA_BYTE, count + i, vc.tiers[i]);
			}
			count += copyN;
		}

		if (anyChanged || count != lastTerrainBlockCount) {
			lastTerrainBlockCount = count;
			PhysicsNative.simUpdateTerrainWithTiers(simWorld, terrainBlocksSeg, terrainTiersSeg, count);
		}
	}

	private void pollCollisionBreaks(ServerLevel level) {
		if (!collisionDamageGraceTicks.isEmpty()) {
			var it = collisionDamageGraceTicks.entrySet().iterator();
			while (it.hasNext()) {
				var e = it.next();
				int left = e.getValue() - 1;
				if (left <= 0) {
					it.remove();
				} else {
					e.setValue(left);
				}
			}
		}
		int n = PhysicsNative.simReadCollisionBreaks(simWorld, collisionBreaksSeg, 64);
		if (n <= 0) {
			return;
		}
		long stride = PhysicsNative.COLLISION_BREAK_EVENT_LAYOUT.byteSize();
		Map<Long, List<int[]>> byBody = new HashMap<>();
		for (int i = 0; i < n; i++) {
			long base = i * stride;
			long bodyId = collisionBreaksSeg.get(ValueLayout.JAVA_LONG, base);
			if (collisionDamageGraceTicks.containsKey(bodyId)) {
				continue;
			}
			int lx = collisionBreaksSeg.get(ValueLayout.JAVA_SHORT, base + 8);
			int ly = collisionBreaksSeg.get(ValueLayout.JAVA_SHORT, base + 10);
			int lz = collisionBreaksSeg.get(ValueLayout.JAVA_SHORT, base + 12);
			byBody.computeIfAbsent(bodyId, k -> new ArrayList<>()).add(new int[] { lx, ly, lz });
		}
		for (var entry : byBody.entrySet()) {
			PhysicsVesselEntity vessel = vessels.get(entry.getKey());
			if (vessel != null && !vessel.isRemoved() && vessel.level() instanceof ServerLevel vLevel) {
				vessel.applyCollisionBreaks(vLevel, entry.getValue());
			}
		}
	}

	private void stepDebris(ServerLevel level) {
		if (level.players().isEmpty()) {
			return;
		}
		float seaLevel = boundaryHeightSeg.get(ValueLayout.JAVA_FLOAT, 0);

		// 1. Sync topSolidY heightfield only when terrainCache changed or origin moved
		if (topSolidDirty && activeClusterCount > 0 && lastClusterOx[0] != Integer.MAX_VALUE) {
			topSolidDirty = false;
			int ox = lastClusterOx[0];
			int oz = lastClusterOz[0];
			int minCx = ox >> 4;
			int maxCx = (ox + REGIONAL_SIZE - 1) >> 4;
			int minCz = oz >> 4;
			int maxCz = (oz + REGIONAL_SIZE - 1) >> 4;
			for (int cx = minCx; cx <= maxCx; cx++) {
				int x0 = Math.max(0, (cx << 4) - ox);
				int x1 = Math.min(REGIONAL_SIZE, ((cx + 1) << 4) - ox);
				for (int cz = minCz; cz <= maxCz; cz++) {
					CachedChunk cc = terrainCache.get(((long) cx << 32) | (cz & 0xFFFFFFFFL));
					int z0 = Math.max(0, (cz << 4) - oz);
					int z1 = Math.min(REGIONAL_SIZE, ((cz + 1) << 4) - oz);
					for (int x = x0; x < x1; x++) {
						int lx = ((ox + x) & 15) << 4;
						long row = (long) x * REGIONAL_SIZE;
						for (int z = z0; z < z1; z++) {
							float ty = cc != null ? cc.topSolidY[lx | ((oz + z) & 15)] : -64.0f;
							topSolidSeg.setAtIndex(ValueLayout.JAVA_FLOAT, row + z, ty);
						}
					}
				}
			}
			PhysicsNative.simUpdateTopSolid(simWorld, ox, oz, REGIONAL_SIZE, topSolidSeg);
		}

		// 2. Push only newly scanned chunks' candidates (zero full-cache scan)
		int candPushCount = 0;
		if (!pendingCandidateChunks.isEmpty()) {
			for (int ci = 0; ci < pendingCandidateChunks.size(); ci++) {
				CachedChunk cc = pendingCandidateChunks.get(ci);
				if (cc.candidatesPushed || cc.candCount == 0) {
					continue;
				}
				cc.candidatesPushed = true;
				for (int i = 0; i < cc.candCount && candPushCount < MAX_DEBRIS_CANDIDATES; i++) {
					long off = candPushCount * 16L;
					debrisCandSeg.set(ValueLayout.JAVA_INT, off, cc.candX[i]);
					debrisCandSeg.set(ValueLayout.JAVA_INT, off + 4, cc.candY[i]);
					debrisCandSeg.set(ValueLayout.JAVA_INT, off + 8, cc.candZ[i]);
					debrisCandSeg.set(ValueLayout.JAVA_BYTE, off + 12, cc.candKind[i]);
					candPushCount++;
				}
				if (candPushCount >= MAX_DEBRIS_CANDIDATES) {
					break;
				}
			}
			pendingCandidateChunks.clear();
		}
		if (candPushCount > 0) {
			PhysicsNative.simPushDebrisCandidates(simWorld, debrisCandSeg, candPushCount);
		}

		// 3. Build multi-anchor slice & step Rust DebrisPool
		int aCount = Math.min(MAX_ANCHORS, level.players().size());
		for (int i = 0; i < aCount; i++) {
			ServerPlayer p = level.players().get(i);
			long off = i * 12L;
			debrisAnchorsSeg.set(ValueLayout.JAVA_FLOAT, off, (float) p.getX());
			debrisAnchorsSeg.set(ValueLayout.JAVA_FLOAT, off + 4, (float) p.getZ());
			debrisAnchorsSeg.set(ValueLayout.JAVA_FLOAT, off + 8, 1.0f);
		}
		PhysicsNative.simStepDebris(
			simWorld,
			0.05f,
			seaLevel,
			debrisAnchorsSeg,
			aCount,
			debrisCountTmpSeg,
			debrisCountTmpSeg.asSlice(4, 4)
		);

		// 4. Process DetachEvents
		int detachCount = Math.min(MAX_DEBRIS_EVENTS, debrisCountTmpSeg.getAtIndex(ValueLayout.JAVA_INT, 0));
		if (detachCount > 0) {
			int n = PhysicsNative.simReadDebrisDetachEvents(simWorld, debrisDetachOutSeg, detachCount);
			for (int i = 0; i < n; i++) {
				long off = i * 28L;
				int bx = debrisDetachOutSeg.get(ValueLayout.JAVA_INT, off);
				int by = debrisDetachOutSeg.get(ValueLayout.JAVA_INT, off + 4);
				int bz = debrisDetachOutSeg.get(ValueLayout.JAVA_INT, off + 8);
				byte kind = debrisDetachOutSeg.get(ValueLayout.JAVA_BYTE, off + 12);
				byte isFg = debrisDetachOutSeg.get(ValueLayout.JAVA_BYTE, off + 13);
				float ix = debrisDetachOutSeg.get(ValueLayout.JAVA_FLOAT, off + 16);
				float iy = debrisDetachOutSeg.get(ValueLayout.JAVA_FLOAT, off + 20);
				float iz = debrisDetachOutSeg.get(ValueLayout.JAVA_FLOAT, off + 24);
				handleDetachEvent(level, bx, by, bz, kind, isFg, ix, iy, iz);
			}
		}

		// 5. Process ReintegrateEvents
		int reintCount = Math.min(MAX_DEBRIS_EVENTS, debrisCountTmpSeg.getAtIndex(ValueLayout.JAVA_INT, 1));
		if (reintCount > 0) {
			int n = PhysicsNative.simReadDebrisReintegrateEvents(simWorld, debrisReintegrateOutSeg, reintCount);
			for (int i = 0; i < n; i++) {
				long off = i * 40L;
				long id = debrisReintegrateOutSeg.get(ValueLayout.JAVA_LONG, off);
				int tx = debrisReintegrateOutSeg.get(ValueLayout.JAVA_INT, off + 8);
				int ty = debrisReintegrateOutSeg.get(ValueLayout.JAVA_INT, off + 12);
				int tz = debrisReintegrateOutSeg.get(ValueLayout.JAVA_INT, off + 16);
				float qx = debrisReintegrateOutSeg.get(ValueLayout.JAVA_FLOAT, off + 20);
				float qy = debrisReintegrateOutSeg.get(ValueLayout.JAVA_FLOAT, off + 24);
				float qz = debrisReintegrateOutSeg.get(ValueLayout.JAVA_FLOAT, off + 28);
				float qw = debrisReintegrateOutSeg.get(ValueLayout.JAVA_FLOAT, off + 32);
				handleReintegrateEvent(level, id, tx, ty, tz, qx, qy, qz, qw, seaLevel);
			}
		}

		// 6. Broadcast foreground debris poses at 20 Hz (skip empty broadcasts)
		int poseCount = activeDebris.isEmpty() ? 0 : PhysicsNative.simReadDebrisPoses(simWorld, debrisPosesOutSeg, MAX_DEBRIS_POSES);
		if (poseCount > 0 || lastBroadcastHadDebris) {
			lastBroadcastHadDebris = poseCount > 0;
			List<ModPayloads.DebrisPoseInfo> poses = new ArrayList<>(poseCount);
			for (int i = 0; i < poseCount; i++) {
				long off = i * 56L;
				long id = debrisPosesOutSeg.get(ValueLayout.JAVA_LONG, off);
				List<ModPayloads.DebrisVoxelInfo> voxels = activeDebris.get(id);
				if (voxels == null) {
					continue;
				}
				double px = debrisPosesOutSeg.get(ValueLayout.JAVA_DOUBLE, off + 8);
				double py = debrisPosesOutSeg.get(ValueLayout.JAVA_DOUBLE, off + 16);
				double pz = debrisPosesOutSeg.get(ValueLayout.JAVA_DOUBLE, off + 24);
				float qx = debrisPosesOutSeg.get(ValueLayout.JAVA_FLOAT, off + 32);
				float qy = debrisPosesOutSeg.get(ValueLayout.JAVA_FLOAT, off + 36);
				float qz = debrisPosesOutSeg.get(ValueLayout.JAVA_FLOAT, off + 40);
				float qw = debrisPosesOutSeg.get(ValueLayout.JAVA_FLOAT, off + 44);
				float rt = debrisPosesOutSeg.get(ValueLayout.JAVA_FLOAT, off + 48);
				poses.add(new ModPayloads.DebrisPoseInfo(id, px, py, pz, qx, qy, qz, qw, rt, voxels));
			}
			ModPayloads.DebrisSyncPayload payload = new ModPayloads.DebrisSyncPayload(poses);
			for (ServerPlayer player : level.players()) {
				ServerPlayNetworking.send(player, payload);
			}
		}
	}

	private void handleDetachEvent(
		ServerLevel level,
		int bx,
		int by,
		int bz,
		byte kind,
		byte isFg,
		float ix,
		float iy,
		float iz
	) {
		BlockPos origin = new BlockPos(bx, by, bz);
		if (!level.isLoaded(origin)) {
			return;
		}
		BlockState rootState = level.getBlockState(origin);
		if (rootState.isAir() || rootState.hasBlockEntity()) {
			return;
		}

		List<BlockPos> extracted = new ArrayList<>();
		if (kind == 1 && rootState.is(BlockTags.LOGS)) {
			// Bounded 128-block BFS for natural tree trunk + non-persistent canopy
			java.util.ArrayDeque<BlockPos> q = new java.util.ArrayDeque<>();
			java.util.HashSet<BlockPos> vis = new java.util.HashSet<>();
			q.add(origin);
			vis.add(origin);
			boolean hasNaturalLeaves = false;
			while (!q.isEmpty() && extracted.size() < 128) {
				BlockPos cur = q.poll();
				BlockState cs = level.getBlockState(cur);
				boolean isLog = cs.is(BlockTags.LOGS);
				boolean isNatLeaf = cs.is(BlockTags.LEAVES)
					&& (!cs.hasProperty(LeavesBlock.PERSISTENT) || !cs.getValue(LeavesBlock.PERSISTENT));
				if (!isLog && !isNatLeaf) {
					continue;
				}
				if (isNatLeaf) {
					hasNaturalLeaves = true;
				}
				extracted.add(cur);
				for (Direction d : Direction.values()) {
					BlockPos nb = cur.relative(d);
					if (!vis.contains(nb) && Math.abs(nb.getX() - bx) <= 6 && Math.abs(nb.getZ() - bz) <= 6
						&& nb.getY() >= by && nb.getY() <= by + 18) {
						vis.add(nb);
						q.add(nb);
					}
				}
			}
			if (!hasNaturalLeaves) {
				return; // Exclude player-built log walls without natural canopy
			}
		} else {
			extracted.add(origin);
		}

		List<ModPayloads.DebrisVoxelInfo> voxels = new ArrayList<>(extracted.size());
		int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
		int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
		for (BlockPos p : extracted) {
			BlockState s = level.getBlockState(p);
			if (s.isAir()) {
				continue;
			}
			int dx = p.getX() - bx;
			int dy = p.getY() - by;
			int dz = p.getZ() - bz;
			voxels.add(new ModPayloads.DebrisVoxelInfo((byte) dx, (byte) dy, (byte) dz, Block.getId(s)));
			minX = Math.min(minX, dx); minY = Math.min(minY, dy); minZ = Math.min(minZ, dz);
			maxX = Math.max(maxX, dx); maxY = Math.max(maxY, dy); maxZ = Math.max(maxZ, dz);
		}
		if (voxels.isEmpty()) {
			return;
		}
		for (BlockPos p : extracted) {
			level.setBlock(p, Blocks.AIR.defaultBlockState(), 3);
		}
		float hx = Math.max(0.5f, (maxX - minX + 1) * 0.5f);
		float hy = Math.max(0.5f, (maxY - minY + 1) * 0.5f);
		float hz = Math.max(0.5f, (maxZ - minZ + 1) * 0.5f);
		float mass = Math.max(10.0f, voxels.size() * 25.0f);
		long id = PhysicsNative.simSpawnDebrisBody(
			simWorld,
			bx + 0.5f, by + 0.5f, bz + 0.5f,
			ix, iy, iz,
			hx, hy, hz,
			mass,
			kind,
			isFg
		);
		if (id != 0L) {
			activeDebris.put(id, voxels);
		}
	}

	private void handleReintegrateEvent(
		ServerLevel level,
		long id,
		int tx,
		int ty,
		int tz,
		float qx,
		float qy,
		float qz,
		float qw,
		float seaLevel
	) {
		List<ModPayloads.DebrisVoxelInfo> voxels = activeDebris.remove(id);
		if (voxels == null || voxels.isEmpty()) {
			return;
		}
		org.joml.Matrix3f rot = new org.joml.Matrix3f().set(new org.joml.Quaternionf(qx, qy, qz, qw));
		org.joml.Vector3f tmp = new org.joml.Vector3f();
		for (ModPayloads.DebrisVoxelInfo v : voxels) {
			tmp.set(v.dx(), v.dy(), v.dz()).mul(rot);
			int wx = tx + Math.round(tmp.x);
			int wy = ty + Math.round(tmp.y);
			int wz = tz + Math.round(tmp.z);
			BlockPos targetPos = new BlockPos(wx, wy, wz);
			if (!level.isLoaded(targetPos) || wy < level.getMinY() || wy > level.getMaxY()) {
				continue;
			}
			BlockState existing = level.getBlockState(targetPos);
			BlockState bs = Block.stateById(v.blockStateId());
			if (bs.isAir()) {
				continue;
			}
			// Skip buried LeavesBlock intersecting existing solid terrain
			if (bs.is(BlockTags.LEAVES) && !existing.canBeReplaced()) {
				continue;
			}
			if (!existing.canBeReplaced() && !existing.isAir()) {
				continue;
			}
			bs = remapBlockStateOrientation(bs, rot, existing, wy < seaLevel);
			level.setBlock(targetPos, bs, 3);
		}
	}

	private static BlockState remapBlockStateOrientation(
		BlockState bs,
		org.joml.Matrix3f rot,
		BlockState existing,
		boolean underwater
	) {
		if (bs.hasProperty(BlockStateProperties.AXIS)) {
			Direction.Axis ax = bs.getValue(BlockStateProperties.AXIS);
			org.joml.Vector3f v = switch (ax) {
				case X -> new org.joml.Vector3f(1, 0, 0);
				case Y -> new org.joml.Vector3f(0, 1, 0);
				case Z -> new org.joml.Vector3f(0, 0, 1);
			};
			v.mul(rot);
			Direction.Axis newAx = (Math.abs(v.x) >= Math.abs(v.y) && Math.abs(v.x) >= Math.abs(v.z)) ? Direction.Axis.X
				: (Math.abs(v.y) >= Math.abs(v.z) ? Direction.Axis.Y : Direction.Axis.Z);
			bs = bs.setValue(BlockStateProperties.AXIS, newAx);
		}
		if (bs.hasProperty(HorizontalDirectionalBlock.FACING)) {
			Direction f = bs.getValue(HorizontalDirectionalBlock.FACING);
			org.joml.Vector3f v = new org.joml.Vector3f(f.getStepX(), 0, f.getStepZ()).mul(rot);
			Direction newF = Direction.getApproximateNearest(v.x, 0, v.z);
			if (newF.getAxis().isHorizontal()) {
				bs = bs.setValue(HorizontalDirectionalBlock.FACING, newF);
			}
		}
		if (bs.hasProperty(BlockStateProperties.HALF)) {
			Half half = bs.getValue(BlockStateProperties.HALF);
			org.joml.Vector3f up = new org.joml.Vector3f(0, half == Half.TOP ? 1 : -1, 0).mul(rot);
			bs = bs.setValue(BlockStateProperties.HALF, up.y >= 0 ? Half.TOP : Half.BOTTOM);
		}
		if (bs.hasProperty(BlockStateProperties.SLAB_TYPE)) {
			SlabType st = bs.getValue(BlockStateProperties.SLAB_TYPE);
			if (st != SlabType.DOUBLE) {
				org.joml.Vector3f up = new org.joml.Vector3f(0, st == SlabType.TOP ? 1 : -1, 0).mul(rot);
				bs = bs.setValue(BlockStateProperties.SLAB_TYPE, up.y >= 0 ? SlabType.TOP : SlabType.BOTTOM);
			}
		}
		if (bs.hasProperty(BlockStateProperties.WATERLOGGED)) {
			boolean wl = underwater || existing.getFluidState().is(FluidTags.WATER);
			bs = bs.setValue(BlockStateProperties.WATERLOGGED, wl);
		}
		return bs;
	}

	private void close() {
		vessels.clear();
		PhysicsNative.simDestroy(simWorld);
		arena.close();
	}
}
