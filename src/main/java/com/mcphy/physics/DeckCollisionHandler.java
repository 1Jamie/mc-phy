package com.mcphy.physics;

import com.mcphy.entity.PhysicsVesselEntity;
import com.mcphy.network.ModPayloads;
import com.mcphy.sim.PhysicsWorldManager;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

/**
 * Hybrid ship-local frame anchoring + local AABB deck collision.
 * Carries anchored players rigidly with the vessel's translation and rotation
 * while preserving WASD walk input, running identically on client and server.
 */
public final class DeckCollisionHandler {
	private static final float PLAYER_HALF_WIDTH = 0.3f;

	// Separate maps for integrated-server and client in the same JVM.
	private static final Map<UUID, AnchorState> SERVER_ANCHORS = new HashMap<>();
	private static final Map<UUID, AnchorState> CLIENT_ANCHORS = new HashMap<>();
	private static final Map<UUID, AnchorState> ENTITY_ANCHORS = new HashMap<>();
	private static final Map<UUID, AnchorState> CLIENT_ENTITY_ANCHORS = new HashMap<>();
	private static final Map<UUID, SavedAnchor> SAVED_ANCHORS = new HashMap<>();
	private static final Map<UUID, SavedAnchor> PENDING_REATTACH = new HashMap<>();
	private static final Map<UUID, SavedAnchor> SAVED_ENTITY_ANCHORS = new HashMap<>();
	private static final Map<UUID, SavedAnchor> PENDING_ENTITY_REATTACH = new HashMap<>();
	private static final Map<UUID, double[]> VESSEL_POSITIONS = new HashMap<>();
	private static final Map<UUID, VesselSleepState> SLEEPING_ON_VESSEL = new java.util.concurrent.ConcurrentHashMap<>();
	private static Path anchorSavePath;

	private static final class VesselSleepState {
		final UUID vesselUuid;
		final short headLx;
		final short headLy;
		final short headLz;
		final Direction localFacing;

		VesselSleepState(UUID vesselUuid, short headLx, short headLy, short headLz, Direction localFacing) {
			this.vesselUuid = vesselUuid;
			this.headLx = headLx;
			this.headLy = headLy;
			this.headLz = headLz;
			this.localFacing = localFacing;
		}
	}

	public static Vec3 startVesselSleep(
		ServerPlayer player,
		PhysicsVesselEntity vessel,
		short headLx,
		short headLy,
		short headLz,
		Direction localFacing
	) {
		SLEEPING_ON_VESSEL.put(player.getUUID(), new VesselSleepState(vessel.getUUID(), headLx, headLy, headLz, localFacing));
		bindPlayerToVessel(player, vessel);
		Vector3f com = vessel.getComLocal();
		Vector3f off = new Vector3f(headLx - com.x, headLy + 0.1875f - com.y, headLz - com.z)
			.rotate(vessel.getRotation());
		Vec3 headWorld = new Vec3(vessel.getX() + off.x, vessel.getY() + off.y, vessel.getZ() + off.z);
		player.setPos(headWorld.x, headWorld.y, headWorld.z);
		return headWorld;
	}

	public static void stopVesselSleep(Entity entity) {
		if (entity != null) {
			SLEEPING_ON_VESSEL.remove(entity.getUUID());
		}
	}

	public static boolean isSleepingOnVessel(Entity entity) {
		return entity != null && SLEEPING_ON_VESSEL.containsKey(entity.getUUID());
	}

	public static Direction getSleepingBedOrientation(Entity entity) {
		if (entity == null) {
			return null;
		}
		VesselSleepState state = SLEEPING_ON_VESSEL.get(entity.getUUID());
		if (state != null && entity.level() instanceof ServerLevel sl) {
			for (PhysicsVesselEntity v : sl.getEntitiesOfClass(PhysicsVesselEntity.class, entity.getBoundingBox().inflate(8.0))) {
				if (v.getUUID().equals(state.vesselUuid)) {
					Vector3f localDir = new Vector3f(state.localFacing.getStepX(), 0.0f, state.localFacing.getStepZ());
					localDir.rotate(v.getRotation());
					return Direction.getApproximateNearest(localDir.x, 0.0, localDir.z);
				}
			}
		}
		if (entity.level().isClientSide() && entity instanceof Player pl && pl.isSleeping()) {
			for (PhysicsVesselEntity v : entity.level().getEntitiesOfClass(PhysicsVesselEntity.class, entity.getBoundingBox().inflate(4.0))) {
				Vector3f com = v.getComLocal();
				Quaternionf rot = v.getRotation();
				double bestD2 = 9.0;
				Direction bestDir = null;
				Vector3f tmp = new Vector3f();
				for (com.mcphy.network.ModPayloads.VoxelEntry ve : v.getVoxels()) {
					var bs = net.minecraft.world.level.block.Block.stateById(ve.blockStateId());
					if (bs.getBlock() instanceof net.minecraft.world.level.block.BedBlock
						&& bs.getValue(net.minecraft.world.level.block.BedBlock.PART) == net.minecraft.world.level.block.state.properties.BedPart.HEAD) {
						tmp.set(ve.lx() - com.x, ve.ly() - com.y, ve.lz() - com.z).rotate(rot);
						double dx = (v.getX() + tmp.x) - entity.getX();
						double dy = (v.getY() + tmp.y) - entity.getY();
						double dz = (v.getZ() + tmp.z) - entity.getZ();
						double d2 = dx * dx + dy * dy + dz * dz;
						if (d2 < bestD2) {
							bestD2 = d2;
							Direction f = bs.getValue(net.minecraft.world.level.block.BedBlock.FACING);
							tmp.set(f.getStepX(), 0.0f, f.getStepZ()).rotate(rot);
							bestDir = Direction.getApproximateNearest(tmp.x, 0.0, tmp.z);
						}
					}
				}
				if (bestDir != null) {
					return bestDir;
				}
			}
		}
		return null;
	}

	private static final class AnchorState {
		long bodyId;
		UUID vesselUuid;
		int ticksAnchored;
		int missedTicks;
		int groundedGraceTicks;
		int postReattachHoldTicks;
		boolean originalNoGravity;
		final Vector3f savedLocal = new Vector3f();
		final Vector3f lastVesselPos = new Vector3f();
		final Quaternionf lastVesselRot = new Quaternionf();
		final Vector3f lastPlayerPos = new Vector3f();
	}

	private static final class SavedAnchor {
		final UUID vesselUuid;
		final float localX;
		final float localY;
		final float localZ;
		double lastVesselX;
		double lastVesselY;
		double lastVesselZ;
		int ticksRemaining;
		boolean originalNoGravity;

		SavedAnchor(UUID vesselUuid, float localX, float localY, float localZ, double vx, double vy, double vz) {
			this.vesselUuid = vesselUuid;
			this.localX = localX;
			this.localY = localY;
			this.localZ = localZ;
			this.lastVesselX = vx;
			this.lastVesselY = vy;
			this.lastVesselZ = vz;
			this.ticksRemaining = 60;
		}
	}

	private DeckCollisionHandler() {
	}

	public static void onServerStarted(MinecraftServer server) {
		SERVER_ANCHORS.clear();
		CLIENT_ANCHORS.clear();
		ENTITY_ANCHORS.clear();
		SAVED_ANCHORS.clear();
		PENDING_REATTACH.clear();
		SAVED_ENTITY_ANCHORS.clear();
		PENDING_ENTITY_REATTACH.clear();
		VESSEL_POSITIONS.clear();
		anchorSavePath = server.getWorldPath(LevelResource.ROOT).resolve("data").resolve("mc-phy-player-anchors.properties");
		loadAnchorsFromDisk();
	}

	public static void onServerStopping(MinecraftServer server, Collection<PhysicsVesselEntity> vessels) {
		for (PhysicsVesselEntity v : vessels) {
			VESSEL_POSITIONS.put(v.getUUID(), new double[]{v.getX(), v.getY(), v.getZ()});
		}
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			snapshotPlayerAnchor(player, vessels);
		}
		snapshotAllEntityAnchors(server, vessels);
		saveAnchorsToDisk();
		SERVER_ANCHORS.clear();
		ENTITY_ANCHORS.clear();
		PENDING_REATTACH.clear();
		PENDING_ENTITY_REATTACH.clear();
	}

	public static void autosaveAnchors(MinecraftServer server, Collection<PhysicsVesselEntity> vessels) {
		for (PhysicsVesselEntity v : vessels) {
			VESSEL_POSITIONS.put(v.getUUID(), new double[]{v.getX(), v.getY(), v.getZ()});
		}
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			if (!PENDING_REATTACH.containsKey(player.getUUID())) {
				snapshotPlayerAnchor(player, vessels);
			}
		}
		snapshotAllEntityAnchors(server, vessels);
		saveAnchorsToDisk();
	}

	public static void onPlayerDisconnect(ServerPlayer player, Collection<PhysicsVesselEntity> vessels) {
		SavedAnchor pending = PENDING_REATTACH.remove(player.getUUID());
		if (pending != null) {
			player.setNoGravity(pending.originalNoGravity);
		} else {
			AnchorState active = SERVER_ANCHORS.get(player.getUUID());
			if (active != null && active.postReattachHoldTicks > 0) {
				player.setNoGravity(active.originalNoGravity);
			}
			if (!snapshotPlayerAnchor(player, vessels)) {
				SAVED_ANCHORS.remove(player.getUUID());
			}
		}
		SERVER_ANCHORS.remove(player.getUUID());
		saveAnchorsToDisk();
	}

	public static void onPlayerJoin(ServerPlayer player, Collection<PhysicsVesselEntity> vessels) {
		SavedAnchor saved = SAVED_ANCHORS.get(player.getUUID());
		if (saved == null) {
			return;
		}
		saved.ticksRemaining = 200;
		saved.originalNoGravity = player.isNoGravity();
		PENDING_REATTACH.put(player.getUUID(), saved);
		if (!tryReattachPlayer(player, saved, vessels, player.level())) {
			holdPendingPlayer(player, saved);
		}
	}

	public static void onEntityLoad(Entity entity, ServerLevel level) {
		if (entity == null || entity instanceof Player || entity instanceof PhysicsVesselEntity) {
			return;
		}
		SavedAnchor saved = SAVED_ENTITY_ANCHORS.get(entity.getUUID());
		if (saved == null) {
			return;
		}
		saved.ticksRemaining = 200;
		saved.originalNoGravity = entity.isNoGravity();
		PENDING_ENTITY_REATTACH.put(entity.getUUID(), saved);
		entity.setNoGravity(true);
		entity.setDeltaMovement(Vec3.ZERO);
		entity.setOnGround(true);
		entity.fallDistance = 0.0f;
		entity.setPos(
			saved.lastVesselX + saved.localX,
			saved.lastVesselY + saved.localY + 0.05,
			saved.lastVesselZ + saved.localZ
		);
	}

	public static void onEntityUnload(Entity entity) {
		if (entity == null || entity instanceof Player || entity instanceof PhysicsVesselEntity) {
			return;
		}
		AnchorState state = ENTITY_ANCHORS.remove(entity.getUUID());
		if (state == null || state.vesselUuid == null) {
			return;
		}
		if (state.postReattachHoldTicks > 0) {
			entity.setNoGravity(state.originalNoGravity);
		}
		Quaternionf invRot = new Quaternionf(state.lastVesselRot).invert();
		Vector3f local = new Vector3f(
			(float) (entity.getX() - state.lastVesselPos.x),
			(float) (entity.getY() - state.lastVesselPos.y),
			(float) (entity.getZ() - state.lastVesselPos.z)
		).rotate(invRot);
		SAVED_ENTITY_ANCHORS.put(
			entity.getUUID(),
			new SavedAnchor(state.vesselUuid, local.x, local.y, local.z,
				state.lastVesselPos.x, state.lastVesselPos.y, state.lastVesselPos.z)
		);
	}

	private static void snapshotAllEntityAnchors(MinecraftServer server, Collection<PhysicsVesselEntity> vessels) {
		for (var entry : ENTITY_ANCHORS.entrySet()) {
			UUID eid = entry.getKey();
			AnchorState state = entry.getValue();
			if (state == null || state.vesselUuid == null) {
				continue;
			}
			Entity e = null;
			for (ServerLevel lvl : server.getAllLevels()) {
				e = lvl.getEntity(eid);
				if (e != null) {
					break;
				}
			}
			if (e == null || !e.isAlive()) {
				continue;
			}
			PhysicsVesselEntity vMatch = null;
			for (PhysicsVesselEntity v : vessels) {
				if (v.getUUID().equals(state.vesselUuid)) {
					vMatch = v;
					break;
				}
			}
			Vector3f vPos = vMatch != null
				? new Vector3f((float) vMatch.getX(), (float) vMatch.getY(), (float) vMatch.getZ())
				: state.lastVesselPos;
			Quaternionf invRot = new Quaternionf(vMatch != null ? vMatch.getRotation() : state.lastVesselRot).invert();
			Vector3f local = new Vector3f(
				(float) (e.getX() - vPos.x),
				(float) (e.getY() - vPos.y),
				(float) (e.getZ() - vPos.z)
			).rotate(invRot);
			SAVED_ENTITY_ANCHORS.put(
				eid,
				new SavedAnchor(state.vesselUuid, local.x, local.y, local.z, vPos.x, vPos.y, vPos.z)
			);
			VESSEL_POSITIONS.put(state.vesselUuid, new double[]{vPos.x, vPos.y, vPos.z});
		}
	}

	public static void tickPendingReattachStart(ServerLevel level, Collection<PhysicsVesselEntity> vessels) {
		if (!PENDING_ENTITY_REATTACH.isEmpty()) {
			var it = PENDING_ENTITY_REATTACH.entrySet().iterator();
			while (it.hasNext()) {
				var entry = it.next();
				UUID eid = entry.getKey();
				SavedAnchor pending = entry.getValue();
				Entity e = level.getEntity(eid);
				if (e == null || !e.isAlive()) {
					pending.ticksRemaining--;
					if (pending.ticksRemaining <= 0) {
						it.remove();
					}
					continue;
				}
				PhysicsVesselEntity target = null;
				for (PhysicsVesselEntity v : vessels) {
					if (!v.isRemoved() && v.getUUID().equals(pending.vesselUuid) && !v.getVoxels().isEmpty()) {
						target = v;
						break;
					}
				}
				if (target == null) {
					e.setNoGravity(true);
					e.setDeltaMovement(Vec3.ZERO);
					e.setOnGround(true);
					e.fallDistance = 0.0f;
					e.setPos(
						pending.lastVesselX + pending.localX,
						pending.lastVesselY + pending.localY + 0.05,
						pending.lastVesselZ + pending.localZ
					);
					pending.ticksRemaining--;
					if (pending.ticksRemaining <= 0) {
						e.setNoGravity(pending.originalNoGravity);
						it.remove();
						SAVED_ENTITY_ANCHORS.remove(eid);
					}
					continue;
				}
				Vector3f worldOffset = new Vector3f(pending.localX, pending.localY, pending.localZ).rotate(target.getRotation());
				double wx = target.getX() + worldOffset.x;
				double wy = target.getY() + worldOffset.y + 0.05;
				double wz = target.getZ() + worldOffset.z;
				e.setNoGravity(true);
				e.setDeltaMovement(Vec3.ZERO);
				e.setOnGround(true);
				e.fallDistance = 0.0f;
				e.setPos(wx, wy, wz);
				AnchorState state = new AnchorState();
				state.bodyId = target.getBodyId();
				state.vesselUuid = target.getUUID();
				state.ticksAnchored = 3;
				state.postReattachHoldTicks = 8;
				state.originalNoGravity = pending.originalNoGravity;
				state.savedLocal.set(pending.localX, pending.localY, pending.localZ);
				state.lastVesselPos.set((float) target.getX(), (float) target.getY(), (float) target.getZ());
				state.lastVesselRot.set(target.getRotation());
				state.lastPlayerPos.set((float) wx, (float) wy, (float) wz);
				ENTITY_ANCHORS.put(eid, state);
				it.remove();
				SAVED_ENTITY_ANCHORS.remove(eid);
			}
		}
		if (PENDING_REATTACH.isEmpty() && SERVER_ANCHORS.isEmpty()) {
			return;
		}
		for (ServerPlayer player : level.players()) {
			SavedAnchor pending = PENDING_REATTACH.get(player.getUUID());
			if (pending != null) {
				if (!tryReattachPlayer(player, pending, vessels, level)) {
					holdPendingPlayer(player, pending);
				}
				continue;
			}
			AnchorState anchor = SERVER_ANCHORS.get(player.getUUID());
			if (anchor != null && anchor.postReattachHoldTicks > 0) {
				holdPostReattachPlayer(player, anchor, vessels);
			}
		}
	}

	private static void holdPostReattachPlayer(ServerPlayer player, AnchorState anchor, Collection<PhysicsVesselEntity> vessels) {
		PhysicsVesselEntity vessel = findVesselByUuid(vessels, anchor.vesselUuid);
		if (vessel == null) {
			return;
		}
		Vector3f worldOffset = new Vector3f(anchor.savedLocal).rotate(vessel.getRotation());
		double wx = vessel.getX() + worldOffset.x;
		double wy = vessel.getY() + worldOffset.y + 0.05;
		double wz = vessel.getZ() + worldOffset.z;
		player.setNoGravity(true);
		player.setOnGround(true);
		player.fallDistance = 0.0f;
		var lv = vessel.getLinVel();
		player.setDeltaMovement(lv.x * 0.05, Math.max(0.0, lv.y * 0.05), lv.z * 0.05);
		if (anchor.postReattachHoldTicks == 7) {
			vessel.syncToPlayer(player);
		}
		if (player.distanceToSqr(wx, wy, wz) > 1e-4) {
			player.setPos(wx, wy, wz);
			player.connection.teleport(wx, wy, wz, player.getYRot(), player.getXRot());
			vessel.syncToPlayer(player);
		}
		anchor.lastVesselPos.set((float) vessel.getX(), (float) vessel.getY(), (float) vessel.getZ());
		anchor.lastVesselRot.set(vessel.getRotation());
		anchor.lastPlayerPos.set((float) player.getX(), (float) player.getY(), (float) player.getZ());
		player.connection.send(new ClientboundSetEntityMotionPacket(player));
	}

	private static void holdPendingPlayer(ServerPlayer player, SavedAnchor pending) {
		player.setNoGravity(true);
		player.setDeltaMovement(Vec3.ZERO);
		player.setOnGround(true);
		player.fallDistance = 0.0f;
		double holdX = pending.lastVesselX + pending.localX;
		double holdY = pending.lastVesselY + pending.localY + 0.05;
		double holdZ = pending.lastVesselZ + pending.localZ;
		if (player.distanceToSqr(holdX, holdY, holdZ) > 0.0625) {
			player.setPos(holdX, holdY, holdZ);
			player.connection.teleport(holdX, holdY, holdZ, player.getYRot(), player.getXRot());
		}
		player.connection.send(new ClientboundSetEntityMotionPacket(player));
	}

	private static boolean snapshotPlayerAnchor(ServerPlayer player, Collection<PhysicsVesselEntity> vessels) {
		AnchorState state = SERVER_ANCHORS.get(player.getUUID());
		if (state == null || state.vesselUuid == null) {
			return false;
		}
		PhysicsVesselEntity vessel = findVesselByUuid(vessels, state.vesselUuid);
		Vector3f vPos = vessel != null
			? new Vector3f((float) vessel.getX(), (float) vessel.getY(), (float) vessel.getZ())
			: state.lastVesselPos;
		Quaternionf vRot = vessel != null ? vessel.getRotation() : state.lastVesselRot;
		Quaternionf invRot = new Quaternionf(vRot).invert();
		Vector3f local = new Vector3f(
			(float) (player.getX() - vPos.x),
			(float) (player.getY() - vPos.y),
			(float) (player.getZ() - vPos.z)
		).rotate(invRot);
		SAVED_ANCHORS.put(
			player.getUUID(),
			new SavedAnchor(state.vesselUuid, local.x, local.y, local.z, vPos.x, vPos.y, vPos.z)
		);
		VESSEL_POSITIONS.put(state.vesselUuid, new double[]{vPos.x, vPos.y, vPos.z});
		return true;
	}

	private static void loadAnchorsFromDisk() {
		if (anchorSavePath == null || !Files.exists(anchorSavePath)) {
			return;
		}
		Properties props = new Properties();
		try (InputStream in = Files.newInputStream(anchorSavePath)) {
			props.load(in);
		} catch (IOException ignored) {
			return;
		}
		for (String key : props.stringPropertyNames()) {
			if (key.startsWith("p.")) {
				try {
					UUID playerId = UUID.fromString(key.substring(2));
					String[] parts = props.getProperty(key).split(",");
					if (parts.length == 7) {
						SAVED_ANCHORS.put(playerId, new SavedAnchor(
							UUID.fromString(parts[0]),
							Float.parseFloat(parts[1]),
							Float.parseFloat(parts[2]),
							Float.parseFloat(parts[3]),
							Double.parseDouble(parts[4]),
							Double.parseDouble(parts[5]),
							Double.parseDouble(parts[6])
						));
					}
				} catch (Exception ignored) {
				}
			} else if (key.startsWith("e.")) {
				try {
					UUID entityId = UUID.fromString(key.substring(2));
					String[] parts = props.getProperty(key).split(",");
					if (parts.length == 7) {
						SAVED_ENTITY_ANCHORS.put(entityId, new SavedAnchor(
							UUID.fromString(parts[0]),
							Float.parseFloat(parts[1]),
							Float.parseFloat(parts[2]),
							Float.parseFloat(parts[3]),
							Double.parseDouble(parts[4]),
							Double.parseDouble(parts[5]),
							Double.parseDouble(parts[6])
						));
					}
				} catch (Exception ignored) {
				}
			} else if (key.startsWith("v.")) {
				try {
					UUID vesselId = UUID.fromString(key.substring(2));
					String[] parts = props.getProperty(key).split(",");
					if (parts.length == 3) {
						VESSEL_POSITIONS.put(vesselId, new double[]{
							Double.parseDouble(parts[0]),
							Double.parseDouble(parts[1]),
							Double.parseDouble(parts[2])
						});
					}
				} catch (Exception ignored) {
				}
			}
		}
	}

	private static void saveAnchorsToDisk() {
		if (anchorSavePath == null) {
			return;
		}
		Properties props = new Properties();
		for (var e : SAVED_ANCHORS.entrySet()) {
			SavedAnchor sa = e.getValue();
			props.setProperty(
				"p." + e.getKey(),
				sa.vesselUuid + "," + sa.localX + "," + sa.localY + "," + sa.localZ
					+ "," + sa.lastVesselX + "," + sa.lastVesselY + "," + sa.lastVesselZ
			);
		}
		for (var e : SAVED_ENTITY_ANCHORS.entrySet()) {
			SavedAnchor sa = e.getValue();
			props.setProperty(
				"e." + e.getKey(),
				sa.vesselUuid + "," + sa.localX + "," + sa.localY + "," + sa.localZ
					+ "," + sa.lastVesselX + "," + sa.lastVesselY + "," + sa.lastVesselZ
			);
		}
		for (var e : VESSEL_POSITIONS.entrySet()) {
			double[] pos = e.getValue();
			props.setProperty("v." + e.getKey(), pos[0] + "," + pos[1] + "," + pos[2]);
		}
		try {
			Files.createDirectories(anchorSavePath.getParent());
			try (OutputStream out = Files.newOutputStream(anchorSavePath)) {
				props.store(out, "MC-Phy persistent ship-relative player anchors");
			}
		} catch (IOException ignored) {
		}
	}

	private static boolean tryReattachPlayer(
		ServerPlayer player,
		SavedAnchor saved,
		Collection<PhysicsVesselEntity> vessels,
		ServerLevel level
	) {
		double[] latestPos = VESSEL_POSITIONS.get(saved.vesselUuid);
		double lookupX = latestPos != null ? latestPos[0] : saved.lastVesselX;
		double lookupZ = latestPos != null ? latestPos[2] : saved.lastVesselZ;

		PhysicsVesselEntity vessel = findVesselByUuid(vessels, saved.vesselUuid);
		if (vessel == null) {
			Entity e = level.getEntity(saved.vesselUuid);
			if (e instanceof PhysicsVesselEntity pve) {
				vessel = pve;
			} else {
				// Ensure the vessel's current chunk is loaded so solo/multiplayer rehydration completes promptly
				level.getChunk(((int) Math.floor(lookupX)) >> 4, ((int) Math.floor(lookupZ)) >> 4);
				return false;
			}
		}
		if (vessel.getVoxels().isEmpty()) {
			return false;
		}
		if (vessel.getBodyId() == 0L) {
			PhysicsWorldManager mgr = PhysicsWorldManager.get(level.getServer());
			if (mgr != null) {
				long id = mgr.rehydrateVessel(vessel);
				if (id == 0L) {
					return false;
				}
			}
		}
		PhysicsWorldManager graceMgr = PhysicsWorldManager.get(level.getServer());
		if (graceMgr != null && vessel.getBodyId() != 0L) {
			graceMgr.grantCollisionDamageGrace(vessel.getBodyId(), 40);
		}

		vessel.syncToPlayer(player);

		Vector3f worldOffset = new Vector3f(saved.localX, saved.localY, saved.localZ).rotate(vessel.getRotation());
		double wx = vessel.getX() + worldOffset.x;
		double wy = vessel.getY() + worldOffset.y + 0.05;
		double wz = vessel.getZ() + worldOffset.z;

		player.setNoGravity(true);
		player.setDeltaMovement(Vec3.ZERO);
		player.setOnGround(true);
		player.fallDistance = 0.0f;
		player.setPos(wx, wy, wz);
		player.connection.teleport(wx, wy, wz, player.getYRot(), player.getXRot());
		bindPlayerToVessel(player, vessel);
		AnchorState anchor = SERVER_ANCHORS.get(player.getUUID());
		if (anchor != null) {
			anchor.ticksAnchored = Math.max(anchor.ticksAnchored, 3);
			anchor.groundedGraceTicks = Math.max(anchor.groundedGraceTicks, 10);
			anchor.postReattachHoldTicks = 8;
			anchor.originalNoGravity = saved.originalNoGravity;
			anchor.savedLocal.set(saved.localX, saved.localY, saved.localZ);
		}

		PENDING_REATTACH.remove(player.getUUID());
		SAVED_ANCHORS.remove(player.getUUID());
		return true;
	}

	public static void tickPlayers(ServerLevel level, Collection<PhysicsVesselEntity> vessels) {
		for (PhysicsVesselEntity v : vessels) {
			VESSEL_POSITIONS.put(v.getUUID(), new double[]{v.getX(), v.getY(), v.getZ()});
		}
		for (ServerPlayer player : level.players()) {
			MooringHandler.clearIfNotHoldingLead(player);
			VesselSleepState sleepState = SLEEPING_ON_VESSEL.get(player.getUUID());
			if (sleepState != null) {
				PhysicsVesselEntity sleepVessel = null;
				for (PhysicsVesselEntity v : vessels) {
					if (!v.isRemoved() && v.getUUID().equals(sleepState.vesselUuid)) {
						sleepVessel = v;
						break;
					}
				}
				if (sleepVessel == null || !player.isSleeping()) {
					SLEEPING_ON_VESSEL.remove(player.getUUID());
				} else {
					Vector3f com = sleepVessel.getComLocal();
					Vector3f off = new Vector3f(
						sleepState.headLx - com.x,
						sleepState.headLy + 0.1875f - com.y,
						sleepState.headLz - com.z
					).rotate(sleepVessel.getRotation());
					double wx = sleepVessel.getX() + off.x;
					double wy = sleepVessel.getY() + off.y;
					double wz = sleepVessel.getZ() + off.z;
					player.setPos(wx, wy, wz);
					var curSleepPos = player.getSleepingPos();
					if (curSleepPos.isEmpty() || curSleepPos.get().distToCenterSqr(wx, wy, wz) > 4.0) {
						player.setSleepingPos(BlockPos.containing(wx, wy, wz));
					}
					player.setDeltaMovement(Vec3.ZERO);
					player.fallDistance = 0.0f;
					continue;
				}
			}
			SavedAnchor pending = PENDING_REATTACH.get(player.getUUID());
			if (pending != null) {
				if (!tryReattachPlayer(player, pending, vessels, level)) {
					pending.ticksRemaining--;
					if (pending.ticksRemaining <= 0) {
						player.setNoGravity(pending.originalNoGravity);
						PENDING_REATTACH.remove(player.getUUID());
						SAVED_ANCHORS.remove(player.getUUID());
					} else {
						holdPendingPlayer(player, pending);
					}
					continue;
				}
			}
			AnchorState activeAnchor = SERVER_ANCHORS.get(player.getUUID());
			if (activeAnchor != null && activeAnchor.postReattachHoldTicks > 0) {
				holdPostReattachPlayer(player, activeAnchor, vessels);
				activeAnchor.postReattachHoldTicks--;
				if (activeAnchor.postReattachHoldTicks > 0) {
					continue;
				}
				player.setNoGravity(activeAnchor.originalNoGravity);
			}
			if (vessels.isEmpty()) {
				continue;
			}
			if (shouldForceUnbind(player)) {
				SERVER_ANCHORS.remove(player.getUUID());
				continue;
			}
			tickAnchoredPlayer(player, vessels, SERVER_ANCHORS, level);
			AnchorState bound = SERVER_ANCHORS.get(player.getUUID());
			for (PhysicsVesselEntity vessel : vessels) {
				if (bound != null && bound.bodyId == vessel.getBodyId()) {
					continue;
				}
				if (vessel.getBoundingBox().inflate(0.35).intersects(player.getBoundingBox())) {
					tryPushHullFromPlayer(player, vessel, level);
				}
			}
		}
		if (!vessels.isEmpty()) {
			tickDeckEntities(level, vessels);
		} else {
			ENTITY_ANCHORS.clear();
		}
	}

	private static void tickDeckEntities(ServerLevel level, Collection<PhysicsVesselEntity> vessels) {
		java.util.Set<UUID> seen = new java.util.HashSet<>();
		Vector3f fwd = new Vector3f();
		Vector3f prevFwd = new Vector3f();
		for (PhysicsVesselEntity vessel : vessels) {
			if (vessel.getVoxels().isEmpty()) {
				continue;
			}
			List<Entity> nearby = level.getEntitiesOfClass(
				Entity.class,
				vessel.getBoundingBox().inflate(1.25),
				e -> !(e instanceof Player)
					&& !(e instanceof PhysicsVesselEntity)
					&& !e.isPassenger()
					&& e.isAlive()
					&& (e instanceof net.minecraft.world.entity.LivingEntity
						|| e instanceof net.minecraft.world.entity.item.ItemEntity
						|| e instanceof net.minecraft.world.entity.ExperienceOrb
						|| e instanceof net.minecraft.world.entity.vehicle.VehicleEntity)
			);
			// Block/deflect projectiles (arrows, tridents, fireballs, snowballs, pearls, etc.)
			// against solid vessel hull voxels so enemies can't shoot straight through cabin walls.
			List<net.minecraft.world.entity.projectile.Projectile> nearbyProj = level.getEntitiesOfClass(
				net.minecraft.world.entity.projectile.Projectile.class,
				vessel.getBoundingBox().inflate(2.5),
				p -> p.isAlive() && !p.isPassenger()
			);
			if (!nearbyProj.isEmpty()) {
				Vector3f pvPos = new Vector3f((float) vessel.getX(), (float) vessel.getY(), (float) vessel.getZ());
				Quaternionf pInvRot = new Quaternionf(vessel.getRotation()).invert();
				Vector3f pCom = vessel.getComLocal();
				for (net.minecraft.world.entity.projectile.Projectile proj : nearbyProj) {
					Vec3 cur = proj.position();
					Vec3 vel = proj.getDeltaMovement();
					if (vel.lengthSqr() < 1e-6) {
						continue;
					}
					Vec3 prev = new Vec3(proj.xo, proj.yo, proj.zo);
					// Sweep from previous tick to current, plus short lookahead to stop fast arrows tunneling
					Vec3 end = cur.add(vel);
					Vec3 hit = clipRayAgainstVessel(level, vessel, pvPos, pInvRot, pCom, prev, end);
					if (hit == null) {
						continue;
					}
					Vec3 dir = vel.normalize();
					Vec3 backed = hit.subtract(dir.scale(0.08));
					proj.setPos(backed.x, backed.y, backed.z);
					if (proj instanceof net.minecraft.world.entity.projectile.arrow.AbstractArrow) {
						// Never discard arrows/tridents so players never lose enchanted gear;
						// bounce/drop them cleanly outside the struck hull face.
						proj.setDeltaMovement(-vel.x * 0.15, Math.min(0.05, -vel.y * 0.15), -vel.z * 0.15);
						proj.needsSync = true;
						level.playSound(null, backed.x, backed.y, backed.z,
							net.minecraft.sounds.SoundEvents.ARROW_HIT, net.minecraft.sounds.SoundSource.NEUTRAL, 0.8f, 1.0f);
					} else if (proj instanceof net.minecraft.world.entity.projectile.hurtingprojectile.LargeFireball) {
						level.explode(proj, backed.x, backed.y, backed.z, 1.0f, net.minecraft.world.level.Level.ExplosionInteraction.NONE);
						proj.discard();
					} else if (!(proj instanceof net.minecraft.world.entity.projectile.FishingHook)) {
						level.playSound(null, backed.x, backed.y, backed.z,
							net.minecraft.sounds.SoundEvents.SNOWBALL_THROW, net.minecraft.sounds.SoundSource.NEUTRAL, 0.5f, 0.8f);
						proj.discard();
					} else {
						proj.setDeltaMovement(Vec3.ZERO);
						proj.needsSync = true;
					}
				}
			}
			if (nearby.isEmpty()) {
				continue;
			}
			Vector3f vesselPos = new Vector3f((float) vessel.getX(), (float) vessel.getY(), (float) vessel.getZ());
			Quaternionf vesselRot = new Quaternionf(vessel.getRotation());
			Quaternionf invRot = new Quaternionf(vesselRot).invert();
			Vector3f com = vessel.getComLocal();

			for (Entity e : nearby) {
				UUID id = e.getUUID();
				if (!seen.add(id)) {
					continue;
				}
				AnchorState anchor = ENTITY_ANCHORS.get(id);
				if (anchor != null && anchor.postReattachHoldTicks > 0) {
					Vector3f holdOff = new Vector3f(anchor.savedLocal).rotate(vesselRot);
					double hwx = vesselPos.x + holdOff.x;
					double hwy = vesselPos.y + holdOff.y + 0.05;
					double hwz = vesselPos.z + holdOff.z;
					e.setNoGravity(true);
					e.setDeltaMovement(Vec3.ZERO);
					e.setOnGround(true);
					e.fallDistance = 0.0f;
					e.setPos(hwx, hwy, hwz);
					anchor.lastVesselPos.set(vesselPos);
					anchor.lastVesselRot.set(vesselRot);
					anchor.lastPlayerPos.set((float) hwx, (float) hwy, (float) hwz);
					anchor.postReattachHoldTicks--;
					if (anchor.postReattachHoldTicks > 0) {
						continue;
					}
					e.setNoGravity(anchor.originalNoGravity);
				}
				boolean alreadyBound = anchor != null && anchor.bodyId == vessel.getBodyId();
				boolean swimmingOutside = e.isInWater() && !isInsideDryHull(e);
				if (alreadyBound && !swimmingOutside) {
					Quaternionf invLastRot = new Quaternionf(anchor.lastVesselRot).invert();
					Vector3f prevLocal = new Vector3f(anchor.lastPlayerPos)
						.sub(anchor.lastVesselPos)
						.rotate(invLastRot);
					Vector3f carriedWorld = new Vector3f(prevLocal).rotate(vesselRot).add(vesselPos);
					Vector3f shipDelta = carriedWorld.sub(anchor.lastPlayerPos);
					e.setPos(e.getX() + shipDelta.x, e.getY() + shipDelta.y, e.getZ() + shipDelta.z);

					fwd.set(0.0f, 0.0f, 1.0f).rotate(vesselRot);
					prevFwd.set(0.0f, 0.0f, 1.0f).rotate(anchor.lastVesselRot);
					float dYaw = wrapDegrees((float) Math.toDegrees(
						Math.atan2(-fwd.x, fwd.z) - Math.atan2(-prevFwd.x, prevFwd.z)
					));
					if (Math.abs(dYaw) > 1e-4f && Math.abs(dYaw) < 45.0f) {
						e.setYRot(e.getYRot() + dYaw);
						e.setYHeadRot(e.getYHeadRot() + dYaw);
					}
				}

				Vector3f localPos = new Vector3f(
					(float) (e.getX() - vessel.getX()),
					(float) (e.getY() - vessel.getY()),
					(float) (e.getZ() - vessel.getZ())
				).rotate(invRot).add(com);

				float halfW = Math.min(0.40f, Math.max(0.12f, e.getBbWidth() * 0.5f));
				float entHeight = Math.max(0.25f, e.getBbHeight());
				float fallSlack = Math.max(0.65f, (float) (-e.getDeltaMovement().y) + 0.50f);
				boolean onDeck = false;
				float bestTop = Float.NEGATIVE_INFINITY;
				for (ModPayloads.VoxelEntry v : vessel.getVoxels()) {
					if ((v.flags() & 1) == 0) {
						continue;
					}
					float dx = localPos.x - v.lx();
					float dz = localPos.z - v.lz();
					if (dx < -0.5f - halfW || dx > 0.5f + halfW || dz < -0.5f - halfW || dz > 0.5f + halfW) {
						continue;
					}
					float dy = localPos.y - v.ly();
					if (dy > 1.25f || dy < -fallSlack - 0.55f) {
						continue;
					}
					BlockState bs = Block.stateById(v.blockStateId());
					var colShape = bs.getCollisionShape(level, BlockPos.ZERO);
					if (colShape.isEmpty()) {
						continue;
					}
					float minX = (v.lx() - 0.5f) + (float) colShape.min(Direction.Axis.X) - halfW;
					float maxX = (v.lx() - 0.5f) + (float) colShape.max(Direction.Axis.X) + halfW;
					float minZ = (v.lz() - 0.5f) + (float) colShape.min(Direction.Axis.Z) - halfW;
					float maxZ = (v.lz() - 0.5f) + (float) colShape.max(Direction.Axis.Z) + halfW;
					if (localPos.x < minX || localPos.x > maxX || localPos.z < minZ || localPos.z > maxZ) {
						continue;
					}
					float vTop = (v.ly() - 0.5f) + (float) colShape.max(Direction.Axis.Y);
					if (e.getDeltaMovement().y <= 0.15
						&& localPos.y <= vTop + 0.25f
						&& localPos.y >= vTop - fallSlack
						&& vTop > bestTop) {
						bestTop = vTop;
						onDeck = true;
					}
				}
				if (!onDeck && !alreadyBound) {
					// Prevent swimming/unattached mobs (e.g. Drowned) and entities from phasing
					// through solid hull walls or the bottom of the ship without binding them to deck.
					boolean pushed = false;
					for (ModPayloads.VoxelEntry v : vessel.getVoxels()) {
						if ((v.flags() & 1) == 0) {
							continue;
						}
						float dx = localPos.x - v.lx();
						float dz = localPos.z - v.lz();
						if (dx < -0.5f - halfW || dx > 0.5f + halfW || dz < -0.5f - halfW || dz > 0.5f + halfW) {
							continue;
						}
						if (v.ly() + 1.0f <= localPos.y + 0.04f || v.ly() - 0.5f >= localPos.y + entHeight - 0.02f) {
							continue;
						}
						BlockState bs = Block.stateById(v.blockStateId());
						var colShape = bs.getCollisionShape(level, BlockPos.ZERO);
						if (colShape.isEmpty()) {
							continue;
						}
						float bMinY = (v.ly() - 0.5f) + (float) colShape.min(Direction.Axis.Y);
						float bMaxY = (v.ly() - 0.5f) + (float) colShape.max(Direction.Axis.Y);
						if (bMaxY <= localPos.y + 0.04f || bMinY >= localPos.y + entHeight - 0.02f) {
							continue;
						}
						float minX = (v.lx() - 0.5f) + (float) colShape.min(Direction.Axis.X) - halfW;
						float maxX = (v.lx() - 0.5f) + (float) colShape.max(Direction.Axis.X) + halfW;
						float minZ = (v.lz() - 0.5f) + (float) colShape.min(Direction.Axis.Z) - halfW;
						float maxZ = (v.lz() - 0.5f) + (float) colShape.max(Direction.Axis.Z) + halfW;
						if (localPos.x <= minX || localPos.x >= maxX || localPos.z <= minZ || localPos.z >= maxZ) {
							continue;
						}
						float pushNegX = minX - localPos.x;
						float pushPosX = maxX - localPos.x;
						float pushNegZ = minZ - localPos.z;
						float pushPosZ = maxZ - localPos.z;
						float pushDown = bMinY - (localPos.y + entHeight);
						float bestX = Math.abs(pushNegX) < Math.abs(pushPosX) ? pushNegX : pushPosX;
						float bestZ = Math.abs(pushNegZ) < Math.abs(pushPosZ) ? pushNegZ : pushPosZ;
						float ax = Math.abs(bestX);
						float az = Math.abs(bestZ);
						float ad = Math.abs(pushDown);
						if (ad < ax && ad < az && pushDown < 0.0f) {
							localPos.y += pushDown;
						} else if (ax < az) {
							localPos.x += bestX;
						} else {
							localPos.z += bestZ;
						}
						pushed = true;
					}
					if (pushed) {
						Vector3f resolvedWorld = new Vector3f(localPos).sub(com).rotate(vesselRot).add(vesselPos);
						e.setPos(resolvedWorld.x, resolvedWorld.y, resolvedWorld.z);
						Vec3 ev = e.getDeltaMovement();
						if (e instanceof net.minecraft.world.entity.LivingEntity
							|| e instanceof net.minecraft.world.entity.vehicle.VehicleEntity) {
							e.setDeltaMovement(ev.x * 0.2, Math.min(0.0, ev.y), ev.z * 0.2);
						}
					}
					continue;
				}
				if (onDeck) {
					localPos.y = bestTop;
					Vec3 ev = e.getDeltaMovement();
					if (!alreadyBound && e instanceof net.minecraft.world.entity.item.ItemEntity) {
						var lv = vessel.getLinVel();
						e.setDeltaMovement((ev.x - lv.x * 0.05) * 0.5, 0.0, (ev.z - lv.z * 0.05) * 0.5);
						e.needsSync = true;
						level.getChunkSource().sendToTrackingPlayers(e, new ClientboundSetEntityMotionPacket(e));
					} else if (ev.y < 0.0) {
						e.setDeltaMovement(ev.x, 0.0, ev.z);
					}
					e.setOnGround(true);
					e.fallDistance = 0.0f;
				}
				// Depenetrate horizontally against walls/rails
				for (ModPayloads.VoxelEntry v : vessel.getVoxels()) {
					if ((v.flags() & 1) == 0) {
						continue;
					}
					float dx = localPos.x - v.lx();
					float dz = localPos.z - v.lz();
					if (dx < -0.5f - halfW || dx > 0.5f + halfW || dz < -0.5f - halfW || dz > 0.5f + halfW) {
						continue;
					}
					if (v.ly() + 1.0f <= localPos.y + 0.08f || v.ly() - 0.5f >= localPos.y + entHeight - 0.02f) {
						continue;
					}
					BlockState bs = Block.stateById(v.blockStateId());
					var colShape = bs.getCollisionShape(level, BlockPos.ZERO);
					if (colShape.isEmpty()) {
						continue;
					}
					float bMinY = (v.ly() - 0.5f) + (float) colShape.min(Direction.Axis.Y);
					float bMaxY = (v.ly() - 0.5f) + (float) colShape.max(Direction.Axis.Y);
					if (bMaxY <= localPos.y + 0.08f || bMinY >= localPos.y + entHeight - 0.02f) {
						continue;
					}
					float minX = (v.lx() - 0.5f) + (float) colShape.min(Direction.Axis.X) - halfW;
					float maxX = (v.lx() - 0.5f) + (float) colShape.max(Direction.Axis.X) + halfW;
					float minZ = (v.lz() - 0.5f) + (float) colShape.min(Direction.Axis.Z) - halfW;
					float maxZ = (v.lz() - 0.5f) + (float) colShape.max(Direction.Axis.Z) + halfW;
					if (localPos.x <= minX || localPos.x >= maxX || localPos.z <= minZ || localPos.z >= maxZ) {
						continue;
					}
					float pushNegX = minX - localPos.x;
					float pushPosX = maxX - localPos.x;
					float pushNegZ = minZ - localPos.z;
					float pushPosZ = maxZ - localPos.z;
					float bestX = Math.abs(pushNegX) < Math.abs(pushPosX) ? pushNegX : pushPosX;
					float bestZ = Math.abs(pushNegZ) < Math.abs(pushPosZ) ? pushNegZ : pushPosZ;
					if (Math.abs(bestX) < Math.abs(bestZ)) {
						localPos.x += bestX;
					} else {
						localPos.z += bestZ;
					}
				}
				Vector3f resolvedWorld = new Vector3f(localPos).sub(com).rotate(vesselRot).add(vesselPos);
				e.setPos(resolvedWorld.x, resolvedWorld.y, resolvedWorld.z);

				if (anchor == null) {
					anchor = new AnchorState();
					ENTITY_ANCHORS.put(id, anchor);
				}
				anchor.bodyId = vessel.getBodyId();
				anchor.vesselUuid = vessel.getUUID();
				anchor.ticksAnchored++;
				anchor.missedTicks = 0;
				anchor.lastVesselPos.set(vesselPos);
				anchor.lastVesselRot.set(vesselRot);
				anchor.lastPlayerPos.set(resolvedWorld.x, resolvedWorld.y, resolvedWorld.z);
			}
		}
		ENTITY_ANCHORS.entrySet().removeIf(entry -> !seen.contains(entry.getKey()));
	}

	public static void tickClientItems(net.minecraft.world.level.Level level, Player player) {
		if (level == null || player == null) {
			return;
		}
		List<PhysicsVesselEntity> nearbyVessels = level.getEntitiesOfClass(
			PhysicsVesselEntity.class,
			player.getBoundingBox().inflate(64.0)
		);
		if (nearbyVessels.isEmpty()) {
			CLIENT_ENTITY_ANCHORS.clear();
			return;
		}
		java.util.Set<UUID> seen = new java.util.HashSet<>();
		for (PhysicsVesselEntity vessel : nearbyVessels) {
			if (vessel.getVoxels().isEmpty()) {
				continue;
			}
			List<net.minecraft.world.entity.item.ItemEntity> items = level.getEntitiesOfClass(
				net.minecraft.world.entity.item.ItemEntity.class,
				vessel.getBoundingBox().inflate(1.25),
				Entity::isAlive
			);
			if (items.isEmpty()) {
				continue;
			}
			Vector3f vesselPos = new Vector3f((float) vessel.getX(), (float) vessel.getY(), (float) vessel.getZ());
			Quaternionf vesselRot = new Quaternionf(vessel.getRotation());
			Quaternionf invRot = new Quaternionf(vesselRot).invert();
			Vector3f com = vessel.getComLocal();
			for (net.minecraft.world.entity.item.ItemEntity item : items) {
				UUID id = item.getUUID();
				if (!seen.add(id)) {
					continue;
				}
				AnchorState anchor = CLIENT_ENTITY_ANCHORS.get(id);
				boolean alreadyBound = anchor != null && anchor.bodyId == vessel.getBodyId();
				if (alreadyBound && !(item.isInWater() && !isInsideDryHull(item))) {
					Quaternionf invLastRot = new Quaternionf(anchor.lastVesselRot).invert();
					Vector3f prevLocal = new Vector3f(anchor.lastPlayerPos).sub(anchor.lastVesselPos).rotate(invLastRot);
					Vector3f carriedWorld = new Vector3f(prevLocal).rotate(vesselRot).add(vesselPos);
					Vector3f shipDelta = carriedWorld.sub(anchor.lastPlayerPos);
					item.setPos(item.getX() + shipDelta.x, item.getY() + shipDelta.y, item.getZ() + shipDelta.z);
				}
				Vector3f localPos = new Vector3f(
					(float) (item.getX() - vessel.getX()),
					(float) (item.getY() - vessel.getY()),
					(float) (item.getZ() - vessel.getZ())
				).rotate(invRot).add(com);
				float halfW = 0.125f;
				float fallSlack = Math.max(0.65f, (float) (-item.getDeltaMovement().y) + 0.50f);
				boolean onDeck = false;
				float bestTop = Float.NEGATIVE_INFINITY;
				for (ModPayloads.VoxelEntry v : vessel.getVoxels()) {
					if ((v.flags() & 1) == 0) {
						continue;
					}
					float dx = localPos.x - v.lx();
					float dz = localPos.z - v.lz();
					if (dx < -0.5f - halfW || dx > 0.5f + halfW || dz < -0.5f - halfW || dz > 0.5f + halfW) {
						continue;
					}
					float dy = localPos.y - v.ly();
					if (dy > 1.25f || dy < -fallSlack - 0.55f) {
						continue;
					}
					BlockState bs = Block.stateById(v.blockStateId());
					var colShape = bs.getCollisionShape(level, BlockPos.ZERO);
					if (colShape.isEmpty()) {
						continue;
					}
					float minX = (v.lx() - 0.5f) + (float) colShape.min(Direction.Axis.X) - halfW;
					float maxX = (v.lx() - 0.5f) + (float) colShape.max(Direction.Axis.X) + halfW;
					float minZ = (v.lz() - 0.5f) + (float) colShape.min(Direction.Axis.Z) - halfW;
					float maxZ = (v.lz() - 0.5f) + (float) colShape.max(Direction.Axis.Z) + halfW;
					if (localPos.x < minX || localPos.x > maxX || localPos.z < minZ || localPos.z > maxZ) {
						continue;
					}
					float vTop = (v.ly() - 0.5f) + (float) colShape.max(Direction.Axis.Y);
					if (item.getDeltaMovement().y <= 0.15
						&& localPos.y <= vTop + 0.25f
						&& localPos.y >= vTop - fallSlack
						&& vTop > bestTop) {
						bestTop = vTop;
						onDeck = true;
					}
				}
				if (!onDeck && !alreadyBound) {
					continue;
				}
				if (onDeck) {
					localPos.y = bestTop;
					Vec3 ev = item.getDeltaMovement();
					if (!alreadyBound) {
						var lv = vessel.getLinVel();
						item.setDeltaMovement((ev.x - lv.x * 0.05) * 0.5, 0.0, (ev.z - lv.z * 0.05) * 0.5);
					} else if (ev.y < 0.0) {
						item.setDeltaMovement(ev.x, 0.0, ev.z);
					}
					item.setOnGround(true);
					item.fallDistance = 0.0f;
				}
				Vector3f resolvedWorld = new Vector3f(localPos).sub(com).rotate(vesselRot).add(vesselPos);
				item.setPos(resolvedWorld.x, resolvedWorld.y, resolvedWorld.z);
				if (anchor == null) {
					anchor = new AnchorState();
					CLIENT_ENTITY_ANCHORS.put(id, anchor);
				}
				anchor.bodyId = vessel.getBodyId();
				anchor.vesselUuid = vessel.getUUID();
				anchor.lastVesselPos.set(vesselPos);
				anchor.lastVesselRot.set(vesselRot);
				anchor.lastPlayerPos.set(resolvedWorld.x, resolvedWorld.y, resolvedWorld.z);
			}
		}
		CLIENT_ENTITY_ANCHORS.entrySet().removeIf(entry -> !seen.contains(entry.getKey()));
	}

	private static float wrapDegrees(float deg) {
		while (deg > 180.0f) deg -= 360.0f;
		while (deg < -180.0f) deg += 360.0f;
		return deg;
	}

	private static void tryPushHullFromPlayer(
		ServerPlayer player,
		PhysicsVesselEntity vessel,
		ServerLevel level
	) {
		if (vessel.getBodyId() == 0L || vessel.getVoxels().isEmpty()) {
			return;
		}
		Quaternionf rot = vessel.getRotation();
		Quaternionf invRot = new Quaternionf(rot).invert();
		Vector3f com = vessel.getComLocal();
		Vector3f localP = new Vector3f(
			(float) (player.getX() - vessel.getX()),
			(float) (player.getY() + 0.5 - vessel.getY()),
			(float) (player.getZ() - vessel.getZ())
		).rotate(invRot).add(com);

		ModPayloads.VoxelEntry closest = null;
		float bestD2 = Float.POSITIVE_INFINITY;
		for (ModPayloads.VoxelEntry v : vessel.getVoxels()) {
			if ((v.flags() & 1) == 0) {
				continue;
			}
			if (Math.abs(localP.y - v.ly()) > 1.1f) {
				continue;
			}
			float dx = localP.x - v.lx();
			float dz = localP.z - v.lz();
			float d2 = dx * dx + dz * dz;
			if (d2 < bestD2) {
				bestD2 = d2;
				closest = v;
			}
		}
		if (closest == null || bestD2 > 1.15f * 1.15f || bestD2 < 1e-4f) {
			return;
		}

		// Push direction in local XZ points from player into the hull voxel, then rotate to world
		Vector3f pushLocal = new Vector3f(closest.lx() - localP.x, 0.0f, closest.lz() - localP.z).normalize();
		Vector3f pushWorld = new Vector3f(pushLocal).rotate(rot);
		pushWorld.y = 0.0f;
		if (pushWorld.lengthSquared() < 1e-4f) {
			return;
		}
		pushWorld.normalize();

		float strength = player.isSprinting() ? 0.35f : 0.22f;
		Vector3f contactWorld = new Vector3f(closest.lx() - com.x, closest.ly() - com.y, closest.lz() - com.z)
			.rotate(rot)
			.add((float) vessel.getX(), (float) vessel.getY(), (float) vessel.getZ());

		PhysicsWorldManager mgr = PhysicsWorldManager.get(level.getServer());
		if (mgr != null) {
			mgr.applyImpulseAtPoint(
				vessel.getBodyId(),
				pushWorld.x * strength,
				0.0f,
				pushWorld.z * strength,
				contactWorld.x,
				contactWorld.y,
				contactWorld.z
			);
		}
	}

	public static void onClientDisconnect() {
		CLIENT_ANCHORS.clear();
		clearClientLifelines();
	}

	public static void tickClientPlayer(Player player) {
		if (player == null || shouldForceUnbind(player)) {
			if (player != null) {
				CLIENT_ANCHORS.remove(player.getUUID());
			}
			return;
		}
		List<PhysicsVesselEntity> nearby = player.level().getEntitiesOfClass(
			PhysicsVesselEntity.class,
			player.getBoundingBox().inflate(48.0)
		);
		if (player.isSleeping()) {
			Vector3f tmp = new Vector3f();
			for (PhysicsVesselEntity vessel : nearby) {
				if (vessel.isRemoved() || vessel.getVoxels().isEmpty()
					|| vessel.distanceToSqr(player) > 36.0 * 36.0) {
					continue;
				}
				Vector3f com = vessel.getComLocal();
				Quaternionf rot = vessel.getInterpolatedRotation(1.0f, new Quaternionf());
				double vx = vessel.getInterpolatedX(1.0f);
				double vy = vessel.getInterpolatedY(1.0f);
				double vz = vessel.getInterpolatedZ(1.0f);
				double bestD2 = 16.0;
				double bestWx = 0.0, bestWy = 0.0, bestWz = 0.0;
				for (ModPayloads.VoxelEntry ve : vessel.getVoxels()) {
					var bs = Block.stateById(ve.blockStateId());
					if (bs.getBlock() instanceof net.minecraft.world.level.block.BedBlock
						&& bs.getValue(net.minecraft.world.level.block.BedBlock.PART) == net.minecraft.world.level.block.state.properties.BedPart.HEAD) {
						tmp.set(ve.lx() - com.x, ve.ly() + 0.1875f - com.y, ve.lz() - com.z).rotate(rot);
						double wx = vx + tmp.x;
						double wy = vy + tmp.y;
						double wz = vz + tmp.z;
						double d2 = player.distanceToSqr(wx, wy, wz);
						if (d2 < bestD2) {
							bestD2 = d2;
							bestWx = wx;
							bestWy = wy;
							bestWz = wz;
						}
					}
				}
				if (bestD2 < 16.0) {
					player.setPos(bestWx, bestWy, bestWz);
					player.setDeltaMovement(Vec3.ZERO);
					player.fallDistance = 0.0f;
					player.setOnGround(true);
					return;
				}
			}
		}
		// Prevent falling through a freshly spawned vessel only during the first second of world load
		// before entities spawn or VesselSyncPayload populates voxels on the client.
		if (!CLIENT_ANCHORS.containsKey(player.getUUID()) && player.tickCount <= 20 && player.getDeltaMovement().y <= 0.15) {
			boolean holdForLoad = player.tickCount <= 4;
			if (!holdForLoad) {
				for (PhysicsVesselEntity vessel : nearby) {
					if (!vessel.isRemoved() && vessel.getVoxels().isEmpty()
						&& vessel.getBoundingBox().inflate(24.0).intersects(player.getBoundingBox())) {
						holdForLoad = true;
						break;
					}
				}
			}
			if (holdForLoad) {
				Vec3 cur = player.getDeltaMovement();
				player.setDeltaMovement(cur.x, Math.max(0.0, cur.y), cur.z);
				player.setOnGround(true);
				player.fallDistance = 0.0f;
				return;
			}
		}
		tickAnchoredPlayer(player, nearby, CLIENT_ANCHORS, null);
	}

	private static boolean shouldForceUnbind(Player player) {
		if (player.isPassenger() && player.getVehicle() instanceof PhysicsVesselEntity) {
			return true;
		}
		return player.getAbilities().flying;
	}

	private static void tickAnchoredPlayer(
		Player player,
		Collection<PhysicsVesselEntity> vessels,
		Map<UUID, AnchorState> anchors,
		ServerLevel serverLevel
	) {
		AnchorState existing = anchors.get(player.getUUID());
		if (existing != null) {
			PhysicsVesselEntity boundVessel = findVesselByBodyId(vessels, existing.bodyId);
			if (boundVessel == null || !isWithinShipEnvelope(player, boundVessel)) {
				existing.missedTicks++;
				if (existing.missedTicks >= 2 || boundVessel == null) {
					anchors.remove(player.getUUID());
					applyHorizontalDetachMomentum(player, existing, boundVessel, serverLevel);
					return;
				}
			} else {
				existing.missedTicks = 0;
			}
			if (boundVessel != null && resolvePlayer(player, boundVessel, anchors)) {
				return;
			}
			anchors.remove(player.getUUID());
		}

		for (PhysicsVesselEntity vessel : vessels) {
			if (vessel.distanceToSqr(player) <= 48.0 * 48.0 && resolvePlayer(player, vessel, anchors)) {
				break;
			}
		}
	}

	private static PhysicsVesselEntity findVesselByBodyId(Collection<PhysicsVesselEntity> vessels, long bodyId) {
		for (PhysicsVesselEntity v : vessels) {
			if (v.getBodyId() == bodyId) {
				return v;
			}
		}
		return null;
	}

	private static PhysicsVesselEntity findVesselByUuid(Collection<PhysicsVesselEntity> vessels, UUID uuid) {
		for (PhysicsVesselEntity v : vessels) {
			if (v.getUUID().equals(uuid)) {
				return v;
			}
		}
		return null;
	}

	private static boolean isWithinShipEnvelope(Player player, PhysicsVesselEntity vessel) {
		if (vessel == null || vessel.getVoxels().isEmpty()) {
			return false;
		}
		Quaternionf invRot = new Quaternionf(vessel.getRotation()).invert();
		Vector3f localFeet = new Vector3f(
			(float) (player.getX() - vessel.getX()),
			(float) (player.getY() - vessel.getY()),
			(float) (player.getZ() - vessel.getZ())
		).rotate(invRot).add(vessel.getComLocal());

		float minY = Float.POSITIVE_INFINITY;
		float maxY = Float.NEGATIVE_INFINITY;
		boolean inFootprint = false;
		for (ModPayloads.VoxelEntry v : vessel.getVoxels()) {
			if ((v.flags() & 1) == 0) {
				continue;
			}
			minY = Math.min(minY, v.ly() - 0.5f);
			maxY = Math.max(maxY, v.ly() + 0.5f);
			if (localFeet.x >= v.lx() - 1.75f - PLAYER_HALF_WIDTH
				&& localFeet.x <= v.lx() + 1.75f + PLAYER_HALF_WIDTH
				&& localFeet.z >= v.lz() - 1.75f - PLAYER_HALF_WIDTH
				&& localFeet.z <= v.lz() + 1.75f + PLAYER_HALF_WIDTH) {
				inFootprint = true;
			}
		}
		return inFootprint && localFeet.y >= minY - 1.5f && localFeet.y <= maxY + 2.5f;
	}

	private static void applyHorizontalDetachMomentum(
		Player player,
		AnchorState prev,
		PhysicsVesselEntity vessel,
		ServerLevel serverLevel
	) {
		// Only inherit horizontal ship momentum when jumping off the boat;
		// never add vertical hull velocity (upward motion is strictly the player's own jump).
		if (prev.ticksAnchored < 3 || vessel == null || player.onGround() || player.getDeltaMovement().y <= 0.05) {
			return;
		}
		Vector3f rWorld = new Vector3f(prev.lastPlayerPos).sub(prev.lastVesselPos);
		Vector3f tangVel = new Vector3f(vessel.getAngVel()).cross(rWorld);
		Vector3f deckVelMps = new Vector3f(vessel.getLinVel()).add(tangVel);

		double vxTick = deckVelMps.x * 0.05;
		double vzTick = deckVelMps.z * 0.05;
		double horizSq = vxTick * vxTick + vzTick * vzTick;
		final double maxHoriz = 0.60;
		if (horizSq > maxHoriz * maxHoriz) {
			double scale = maxHoriz / Math.sqrt(horizSq);
			vxTick *= scale;
			vzTick *= scale;
		}

		Vec3 cur = player.getDeltaMovement();
		player.setDeltaMovement(cur.x + vxTick, cur.y, cur.z + vzTick);

		if (serverLevel != null && player instanceof ServerPlayer sp) {
			sp.connection.send(new ClientboundSetEntityMotionPacket(sp));
		}
	}

	public static long getClientAnchoredBodyId(Player player) {
		if (player == null) {
			return 0L;
		}
		AnchorState state = CLIENT_ANCHORS.get(player.getUUID());
		return state != null ? state.bodyId : 0L;
	}

	public static boolean isInsideDryHull(Entity entity) {
		return isPointInHullAboveWater(entity, entity.getY() + 0.4, 0.05f);
	}

	public static boolean isEyeDryInHull(Entity entity) {
		return isPointInHullAboveWater(entity, entity.getEyeY(), 0.0f);
	}

	/**
	 * Returns true if the world-space line segment [from, to] intersects any solid voxel
	 * on any nearby PhysicsVesselEntity (used for mob line-of-sight and explosion occlusion).
	 */
	public static boolean isRayBlockedByVessel(net.minecraft.world.level.Level level, Vec3 from, Vec3 to) {
		if (level == null || from.distanceToSqr(to) < 1e-6) {
			return false;
		}
		List<PhysicsVesselEntity> vessels = level.getEntitiesOfClass(
			PhysicsVesselEntity.class,
			new net.minecraft.world.phys.AABB(from, to).inflate(1.5)
		);
		if (vessels.isEmpty()) {
			return false;
		}
		Vector3f vPos = new Vector3f();
		Quaternionf invRot = new Quaternionf();
		for (PhysicsVesselEntity vessel : vessels) {
			if (vessel.isRemoved() || vessel.getVoxels().isEmpty()) {
				continue;
			}
			vPos.set((float) vessel.getX(), (float) vessel.getY(), (float) vessel.getZ());
			invRot.set(vessel.getRotation()).invert();
			if (clipRayAgainstVessel(level, vessel, vPos, invRot, vessel.getComLocal(), from, to) != null) {
				return true;
			}
		}
		return false;
	}

	private static Vec3 clipRayAgainstVessel(
		net.minecraft.world.level.Level level,
		PhysicsVesselEntity vessel,
		Vector3f vPos,
		Quaternionf invRot,
		Vector3f com,
		Vec3 from,
		Vec3 to
	) {
		Vector3f a = new Vector3f((float) from.x, (float) from.y, (float) from.z).sub(vPos).rotate(invRot).add(com);
		Vector3f b = new Vector3f((float) to.x, (float) to.y, (float) to.z).sub(vPos).rotate(invRot).add(com);
		float dx = b.x - a.x;
		float dy = b.y - a.y;
		float dz = b.z - a.z;
		float bestT = Float.MAX_VALUE;
		for (ModPayloads.VoxelEntry v : vessel.getVoxels()) {
			if ((v.flags() & 1) == 0) {
				continue;
			}
			BlockState bs = Block.stateById(v.blockStateId());
			var colShape = bs.getCollisionShape(level, BlockPos.ZERO);
			if (colShape.isEmpty()) {
				continue;
			}
			float minX = (v.lx() - 0.5f) + (float) colShape.min(Direction.Axis.X);
			float maxX = (v.lx() - 0.5f) + (float) colShape.max(Direction.Axis.X);
			float minY = (v.ly() - 0.5f) + (float) colShape.min(Direction.Axis.Y);
			float maxY = (v.ly() - 0.5f) + (float) colShape.max(Direction.Axis.Y);
			float minZ = (v.lz() - 0.5f) + (float) colShape.min(Direction.Axis.Z);
			float maxZ = (v.lz() - 0.5f) + (float) colShape.max(Direction.Axis.Z);
			float t = intersectSegmentAABB(a.x, a.y, a.z, dx, dy, dz, minX, maxX, minY, maxY, minZ, maxZ);
			if (t >= 0.0f && t < bestT) {
				bestT = t;
			}
		}
		if (bestT <= 1.0f) {
			return new Vec3(
				from.x + (to.x - from.x) * bestT,
				from.y + (to.y - from.y) * bestT,
				from.z + (to.z - from.z) * bestT
			);
		}
		return null;
	}

	private static float intersectSegmentAABB(
		float ox, float oy, float oz,
		float dx, float dy, float dz,
		float minX, float maxX,
		float minY, float maxY,
		float minZ, float maxZ
	) {
		float tMin = 0.0f;
		float tMax = 1.0f;
		if (Math.abs(dx) < 1e-6f) {
			if (ox < minX || ox > maxX) return -1.0f;
		} else {
			float invD = 1.0f / dx;
			float t1 = (minX - ox) * invD;
			float t2 = (maxX - ox) * invD;
			if (t1 > t2) { float tmp = t1; t1 = t2; t2 = tmp; }
			tMin = Math.max(tMin, t1);
			tMax = Math.min(tMax, t2);
			if (tMin > tMax) return -1.0f;
		}
		if (Math.abs(dy) < 1e-6f) {
			if (oy < minY || oy > maxY) return -1.0f;
		} else {
			float invD = 1.0f / dy;
			float t1 = (minY - oy) * invD;
			float t2 = (maxY - oy) * invD;
			if (t1 > t2) { float tmp = t1; t1 = t2; t2 = tmp; }
			tMin = Math.max(tMin, t1);
			tMax = Math.min(tMax, t2);
			if (tMin > tMax) return -1.0f;
		}
		if (Math.abs(dz) < 1e-6f) {
			if (oz < minZ || oz > maxZ) return -1.0f;
		} else {
			float invD = 1.0f / dz;
			float t1 = (minZ - oz) * invD;
			float t2 = (maxZ - oz) * invD;
			if (t1 > t2) { float tmp = t1; t1 = t2; t2 = tmp; }
			tMin = Math.max(tMin, t1);
			tMax = Math.min(tMax, t2);
			if (tMin > tMax) return -1.0f;
		}
		return tMin;
	}

	/**
	 * Returns true if the entity's bounding box overlaps a climbable block (e.g. ladder)
	 * on any nearby PhysicsVesselEntity so vanilla LivingEntity.onClimbable() works on ships.
	 */
	public static boolean isOnVesselLadder(Entity entity) {
		if (entity instanceof PhysicsVesselEntity || entity.level() == null) {
			return false;
		}
		List<PhysicsVesselEntity> nearby = entity.level().getEntitiesOfClass(
			PhysicsVesselEntity.class,
			entity.getBoundingBox().inflate(1.25)
		);
		if (nearby.isEmpty()) {
			return false;
		}
		Vector3f local = new Vector3f();
		Quaternionf invRot = new Quaternionf();
		for (PhysicsVesselEntity vessel : nearby) {
			if (vessel.getVoxels().isEmpty()) {
				continue;
			}
			invRot.set(vessel.getRotation()).invert();
			local.set(
				(float) (entity.getX() - vessel.getX()),
				(float) (entity.getY() - vessel.getY()),
				(float) (entity.getZ() - vessel.getZ())
			).rotate(invRot).add(vessel.getComLocal());
			// Match vanilla LivingEntity.onClimbable() which checks the entity's feet blockPosition()
			// (plus a small 0.05m ship-motion margin) instead of grabbing at head height or 0.75m away.
			float footY = local.y + 0.05f;
			for (ModPayloads.VoxelEntry v : vessel.getVoxels()) {
				if (Math.abs(local.x - v.lx()) <= 0.55f
					&& Math.abs(local.z - v.lz()) <= 0.55f
					&& footY >= v.ly() - 0.5f
					&& footY <= v.ly() + 0.5f) {
					BlockState bs = Block.stateById(v.blockStateId());
					if (bs.is(BlockTags.CLIMBABLE)) {
						return true;
					}
				}
			}
		}
		return false;
	}

	/**
	 * Returns true if the given world Y on this entity lies inside a vessel's dry hull pocket
	 * above that vessel's own interior flood water line (ignoring external ocean seaLevel).
	 */
	private static boolean isPointInHullAboveWater(Entity entity, double probeY, float floodGrace) {
		if (entity instanceof PhysicsVesselEntity) {
			return false;
		}
		List<PhysicsVesselEntity> nearby = entity.level().getEntitiesOfClass(
			PhysicsVesselEntity.class,
			entity.getBoundingBox().inflate(2.0)
		);
		for (PhysicsVesselEntity vessel : nearby) {
			if (vessel.isWreck()) {
				continue;
			}
			var dryCols = vessel.getDryPockets().dryColumns();
			if (dryCols.isEmpty()) {
				continue;
			}
			Quaternionf invRot = new Quaternionf(vessel.getRotation()).invert();
			Vector3f com = vessel.getComLocal();
			Vector3f rel = new Vector3f(
				(float) (entity.getX() - vessel.getX()),
				(float) (probeY - vessel.getY()),
				(float) (entity.getZ() - vessel.getZ())
			).rotate(invRot).add(com.x + 0.5f, com.y + 0.5f, com.z + 0.5f);

			for (HullPocketHelper.DryColumn col : dryCols) {
				// Allow 0.45-block wall-hug margin so pressing against water-backed walls stays dry
				if (Math.abs(rel.x - (col.lx() + 0.5f)) <= 0.95f
					&& Math.abs(rel.z - (col.lz() + 0.5f)) <= 0.95f
					&& rel.y >= col.minDryY() - 0.25f && rel.y <= col.maxDryY() + 0.85f) {
					if (vessel.getFloodFraction() > 0.01f && probeY < vessel.getInteriorWaterY() - floodGrace) {
						return false;
					}
					return true;
				}
			}
		}
		return false;
	}

	public static boolean isPlayerAnchoredTo(Player player, long bodyId) {
		AnchorState anchor = SERVER_ANCHORS.get(player.getUUID());
		return anchor != null && anchor.bodyId == bodyId && anchor.missedTicks <= 10;
	}

	public static void bindPlayerToVessel(ServerPlayer player, PhysicsVesselEntity vessel) {
		AnchorState anchor = SERVER_ANCHORS.computeIfAbsent(player.getUUID(), k -> new AnchorState());
		anchor.bodyId = vessel.getBodyId();
		anchor.vesselUuid = vessel.getUUID();
		anchor.ticksAnchored = Math.max(anchor.ticksAnchored, 2);
		anchor.missedTicks = 0;
		anchor.groundedGraceTicks = 4;
		anchor.lastVesselPos.set((float) vessel.getX(), (float) vessel.getY(), (float) vessel.getZ());
		anchor.lastVesselRot.set(vessel.getRotation());
		anchor.lastPlayerPos.set((float) player.getX(), (float) player.getY(), (float) player.getZ());
		player.setOnGround(true);
		player.fallDistance = 0.0f;
		var lv = vessel.getLinVel();
		player.setDeltaMovement(lv.x * 0.05, Math.max(0.0, lv.y * 0.05), lv.z * 0.05);
		player.connection.send(new net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket(player));
	}

	private static boolean resolvePlayer(
		Player player,
		PhysicsVesselEntity vessel,
		Map<UUID, AnchorState> anchors
	) {
		if (vessel.getVoxels().isEmpty()) {
			return false;
		}

		Vector3f vesselPos = new Vector3f((float) vessel.getX(), (float) vessel.getY(), (float) vessel.getZ());
		Quaternionf vesselRot = new Quaternionf(vessel.getRotation());
		Quaternionf invRot = new Quaternionf(vesselRot).invert();
		Vector3f com = vessel.getComLocal();
		Vector3f preCarryLocal = new Vector3f(
			(float) (player.getX() - vessel.getX()),
			(float) (player.getY() - vessel.getY()),
			(float) (player.getZ() - vessel.getZ())
		).rotate(invRot).add(com);

		// 1. Carry bound players rigidly in the ship's reference frame (even while jumping/stepping),
		//    unless they are actually swimming beside the hull (not on deck) or standing on world terrain/pier.
		AnchorState anchor = anchors.get(player.getUUID());
		boolean alreadyBound = anchor != null && anchor.bodyId == vessel.getBodyId();
		boolean hasDeckUnderFeet = hasLocalFloorSupport(player, vessel, preCarryLocal.x, preCarryLocal.y, preCarryLocal.z);
		boolean swimmingOutside = player.isInWater() && !isInsideDryHull(player) && !hasDeckUnderFeet;
		boolean onLadderNow = isOnVesselLadder(player);
		boolean worldFloorUnderFeet = player.level().getBlockCollisions(player, player.getBoundingBox().move(0.0, -0.08, 0.0)).iterator().hasNext();
		if (alreadyBound && worldFloorUnderFeet && !onLadderNow && !hasDeckUnderFeet) {
			anchors.remove(player.getUUID());
			return false;
		}
		float worldYDrop = 0.0f;
		if (alreadyBound && !swimmingOutside) {
			worldYDrop = Math.max(0.0f, (float) (anchor.lastPlayerPos.y - player.getY()));
			Quaternionf invLastRot = new Quaternionf(anchor.lastVesselRot).invert();
			Vector3f prevLocal = new Vector3f(anchor.lastPlayerPos)
				.sub(anchor.lastVesselPos)
				.rotate(invLastRot);
			Vector3f carriedWorld = new Vector3f(prevLocal).rotate(vesselRot).add(vesselPos);
			Vector3f shipDelta = carriedWorld.sub(anchor.lastPlayerPos);

			double moveDistSq = shipDelta.x * shipDelta.x + shipDelta.y * shipDelta.y + shipDelta.z * shipDelta.z;
			if (moveDistSq > 1e-10
				&& player.level().noCollision(player, player.getBoundingBox().move(shipDelta.x, shipDelta.y, shipDelta.z))) {
				player.setPos(
					player.getX() + shipDelta.x,
					player.getY() + shipDelta.y,
					player.getZ() + shipDelta.z
				);
			}

			// Rotate player yaw along with the turning ship so facing stays relative to the hull
			Vector3f curFwd = new Vector3f(0.0f, 0.0f, 1.0f).rotate(vesselRot);
			Vector3f prevFwd = new Vector3f(0.0f, 0.0f, 1.0f).rotate(anchor.lastVesselRot);
			float deltaYawDeg = wrapDegrees((float) Math.toDegrees(
				Math.atan2(-curFwd.x, curFwd.z) - Math.atan2(-prevFwd.x, prevFwd.z)
			));
			if (Math.abs(deltaYawDeg) > 1e-4f && Math.abs(deltaYawDeg) < 45.0f) {
				player.setYRot(player.getYRot() + deltaYawDeg);
				if (!player.level().isClientSide()) {
					player.yRotO += deltaYawDeg;
				}
				player.setYHeadRot(player.getYHeadRot() + deltaYawDeg);
			}
		}

		// 2. Resolve movement in the ship-local reference frame using 3-axis swept AABB
		//    (Y -> X -> Z + 0.60m step-up) so 2x1 corridors, 1x1 gaps, stairs, and hatches
		//    behave identically to world blocks regardless of ship pitch/roll.
		Vector3f curLocal = new Vector3f(
			(float) (player.getX() - vessel.getX()),
			(float) (player.getY() - vessel.getY()),
			(float) (player.getZ() - vessel.getZ())
		).rotate(invRot).add(com);
		if (!alreadyBound && !isWithinShipEnvelope(player, vessel)) {
			return false;
		}

		Vector3f startLocal;
		if (alreadyBound && !swimmingOutside) {
			Quaternionf invLastRot = new Quaternionf(anchor.lastVesselRot).invert();
			startLocal = new Vector3f(anchor.lastPlayerPos)
				.sub(anchor.lastVesselPos)
				.rotate(invLastRot)
				.add(com);
		} else {
			boolean allowStepSnap = !swimmingOutside && player.getDeltaMovement().y <= 0.15;
			float startY = curLocal.y + (allowStepSnap ? 0.35f : 0.0f);
			if (!swimmingOutside) {
				// When landing unbound (e.g. jumping off a pier onto a deck), sweep from the
				// player's actual previous-tick height so fast downward motion never tunnels past
				// the deck surface's 0.42-block floor-catch window.
				Vector3f prevLocal = new Vector3f(
					(float) (player.xo - vessel.getX()),
					(float) (player.yo - vessel.getY()),
					(float) (player.zo - vessel.getZ())
				).rotate(invRot).add(com);
				float dropFromPrev = prevLocal.y - curLocal.y;
				if (dropFromPrev > 0.0f && dropFromPrev <= 3.5f) {
					startY = Math.max(startY, prevLocal.y);
				}
			}
			startLocal = new Vector3f(curLocal.x, startY, curLocal.z);
		}

		float playerHeight = player.isShiftKeyDown() ? 1.48f : 1.78f;
		float dx = curLocal.x - startLocal.x;
		float dy = curLocal.y - startLocal.y;
		float dz = curLocal.z - startLocal.z;

		// Primary Y -> X -> Z sweep
		float rx = startLocal.x;
		float ry = startLocal.y;
		float rz = startLocal.z;

		float[] yRes = sweepLocalY(player, vessel, rx, ry, rz, dy, playerHeight);
		ry = yRes[0];
		boolean hitFloor = yRes[1] > 0.5f;
		boolean hitCeiling = yRes[2] > 0.5f;

		// Coulomb deck friction (mu_s = 0.72, mu_k = 0.55): cancel world-gravity lateral leak
		// below ~36 deg tilt so normal wave rocking never feels like ice, and apply crisp
		// slope-excess slide only during extreme heels.
		boolean onLadder = isOnVesselLadder(player);
		boolean wasGrounded = hitFloor || (anchor != null && anchor.groundedGraceTicks > 0);
		if (alreadyBound && !swimmingOutside && (wasGrounded || onLadder)) {
			Vector3f gravDir = new Vector3f(0.0f, -1.0f, 0.0f).rotate(invRot);
			float cosTilt = Math.max(0.1f, -gravDir.y);
			if (worldYDrop > 0.0f) {
				float gravMag = Math.min(0.16f, worldYDrop / cosTilt);
				dx -= gravDir.x * gravMag;
				dz -= gravDir.z * gravMag;
			}
			if (!onLadder) {
				float sinTilt = (float) Math.hypot(gravDir.x, gravDir.z);
				float muStatic = 0.72f;
				if (sinTilt > muStatic * cosTilt && sinTilt > 1e-4f) {
					float excess = sinTilt - 0.55f * cosTilt;
					float slideStep = Math.min(0.04f, excess * 0.025f);
					dx += (gravDir.x / sinTilt) * slideStep;
					dz += (gravDir.z / sinTilt) * slideStep;
				}
			}
		}

		float[] xRes = sweepLocalX(player, vessel, rx, ry, rz, dx, playerHeight);
		rx = xRes[0];
		boolean hitWallX = xRes[1] > 0.5f;

		float[] zRes = sweepLocalZ(player, vessel, rx, ry, rz, dz, playerHeight);
		rz = zRes[0];
		boolean hitWallZ = zRes[1] > 0.5f;

		// Diagonal landing catch: when running and jumping off a pier/edge onto a deck (or moving
		// horizontally into a deck block mid-fall), the initial Y sweep at (startLocal.x, startLocal.z)
		// can miss the deck because the player wasn't over it yet at the start of the tick.
		if (!hitFloor && !onLadder && dy < 0.0f
			&& (Math.abs(rx - startLocal.x) > 1e-4f || Math.abs(rz - startLocal.z) > 1e-4f)) {
			float[] landY = sweepLocalY(player, vessel, rx, startLocal.y, rz, dy, playerHeight);
			if (landY[1] > 0.5f && landY[0] > ry) {
				ry = landY[0];
				hitFloor = true;
			}
		}

		// On a ladder in a tight 1x1 hatch on a moving ship, horizontal lag (especially over TCP
		// on dedicated servers above ~6 kts) can clip the rim; align into the open climbable shaft
		// column with a speed-scaled margin while keeping stationary/slow ships 100% pure vanilla.
		float vesselSpeedSq = vessel.getLinVel().lengthSquared();
		boolean vesselMoving = vesselSpeedSq > 0.25f;
		float lagMargin = vesselMoving ? Math.min(0.50f, (float) Math.sqrt(vesselSpeedSq) * 0.09f) : 0.0f;
		if (vesselMoving && onLadder && (dy > 0.0f && hitCeiling || (hitWallX || hitWallZ))) {
			Vector3f centered = depenetrateLocalXZ(player, vessel, new Vector3f(rx, startLocal.y + dy, rz), playerHeight);
			float[] retryY = sweepLocalY(player, vessel, centered.x, startLocal.y, centered.z, dy, playerHeight);
			if (retryY[2] <= 0.5f) {
				rx = centered.x;
				rz = centered.z;
				ry = retryY[0];
				hitFloor = retryY[1] > 0.5f;
				hitCeiling = false;
			} else {
				float upTol = 0.85f + lagMargin;
				float bestD2 = Float.MAX_VALUE;
				float ladX = rx;
				float ladZ = rz;
				boolean foundLadder = false;
				for (ModPayloads.VoxelEntry v : vessel.getVoxels()) {
					if (Math.abs(rx - v.lx()) <= upTol
						&& Math.abs(rz - v.lz()) <= upTol
						&& startLocal.y + playerHeight >= v.ly() - 0.5f
						&& startLocal.y <= v.ly() + 0.5f) {
						BlockState bs = Block.stateById(v.blockStateId());
						if (bs.is(BlockTags.CLIMBABLE)) {
							float d2 = (rx - v.lx()) * (rx - v.lx()) + (rz - v.lz()) * (rz - v.lz());
							if (d2 < bestD2) {
								bestD2 = d2;
								ladX = v.lx();
								ladZ = v.lz();
								foundLadder = true;
							}
						}
					}
				}
				if (foundLadder) {
					float[] shaftY = sweepLocalY(player, vessel, ladX, startLocal.y, ladZ, dy, playerHeight);
					if (shaftY[2] <= 0.5f) {
						rx = ladX;
						rz = ladZ;
						ry = shaftY[0];
						hitFloor = shaftY[1] > 0.5f;
						hitCeiling = false;
					}
				}
			}
		} else if (vesselMoving && dy < -0.005f && hitFloor) {
			// Descending into a 1x1 ladder hatch: scale tolerance with vessel speed so TCP
			// lag above ~4-5 kts never snags you on the rim while keeping docked/slow ships untouched.
			float xzTol = onLadder ? (0.80f + lagMargin) : (0.58f + lagMargin * 0.7f);
			float bestD2 = Float.MAX_VALUE;
			float ladX = rx;
			float ladZ = rz;
			boolean foundLadder = false;
			for (ModPayloads.VoxelEntry v : vessel.getVoxels()) {
				if (Math.abs(rx - v.lx()) <= xzTol
					&& Math.abs(rz - v.lz()) <= xzTol
					&& v.ly() >= startLocal.y - 1.5f
					&& v.ly() <= startLocal.y + 0.5f) {
					BlockState bs = Block.stateById(v.blockStateId());
					if (bs.is(BlockTags.CLIMBABLE)) {
						float d2 = (rx - v.lx()) * (rx - v.lx()) + (rz - v.lz()) * (rz - v.lz());
						if (d2 < bestD2) {
							bestD2 = d2;
							ladX = v.lx();
							ladZ = v.lz();
							foundLadder = true;
						}
					}
				}
			}
			if (foundLadder) {
				float[] shaftY = sweepLocalY(player, vessel, ladX, startLocal.y, ladZ, dy, playerHeight);
				if (shaftY[1] <= 0.5f && shaftY[0] < ry - 1e-3f) {
					rx = ladX;
					rz = ladZ;
					ry = shaftY[0];
					hitFloor = false;
					hitCeiling = shaftY[2] > 0.5f;
				}
			}
		}

		// Standard 0.60m step-up when blocked horizontally while grounded (never on ladders,
		// where vanilla smoothly auto-climbs at vy = 0.16 over the lip instead of snapping up 0.60m).
		if (!onLadder && (hitWallX || hitWallZ) && (hitFloor || player.onGround())) {
			float sx = startLocal.x;
			float sy = ry;
			float sz = startLocal.z;

			float[] upRes = sweepLocalY(player, vessel, sx, sy, sz, 0.60f, playerHeight);
			float stepTopY = upRes[0];
			float[] sxRes = sweepLocalX(player, vessel, sx, stepTopY, sz, dx, playerHeight);
			sx = sxRes[0];
			float[] szRes = sweepLocalZ(player, vessel, sx, stepTopY, sz, dz, playerHeight);
			sz = szRes[0];
			float[] downRes = sweepLocalY(player, vessel, sx, stepTopY, sz, -(stepTopY - sy), playerHeight);
			sy = downRes[0];

			float baseDistSq = (rx - startLocal.x) * (rx - startLocal.x) + (rz - startLocal.z) * (rz - startLocal.z);
			float stepDistSq = (sx - startLocal.x) * (sx - startLocal.x) + (sz - startLocal.z) * (sz - startLocal.z);
			if (stepDistSq > baseDistSq + 1e-4f && downRes[1] > 0.5f) {
				rx = sx;
				ry = sy;
				rz = sz;
				hitFloor = true;
			}
		}

		// Sneak-edge protection: holding Shift prevents walking off a deck drop-off
		wasGrounded = hitFloor || wasGrounded;
		if (player.isShiftKeyDown() && !swimmingOutside && wasGrounded && !onLadder
			&& (Math.abs(rx - startLocal.x) > 1e-4f || Math.abs(rz - startLocal.z) > 1e-4f)
			&& !hasLocalFloorSupport(player, vessel, rx, ry, rz)) {
			boolean xSupported = hasLocalFloorSupport(player, vessel, rx, ry, startLocal.z);
			boolean zSupported = hasLocalFloorSupport(player, vessel, startLocal.x, ry, rz);
			if (xSupported) {
				rz = startLocal.z;
			} else if (zSupported) {
				rx = startLocal.x;
			} else if (hasLocalFloorSupport(player, vessel, startLocal.x, ry, startLocal.z)) {
				rx = startLocal.x;
				rz = startLocal.z;
			}
		}

		// Final horizontal depenetration safety pass if vessel rotated into player
		Vector3f resolvedLocal = depenetrateLocalXZ(player, vessel, new Vector3f(rx, ry, rz), playerHeight);
		Vector3f resolvedWorld = new Vector3f(resolvedLocal).sub(com).rotate(vesselRot).add(vesselPos);

		double moveDx = resolvedWorld.x - player.getX();
		double moveDy = resolvedWorld.y - player.getY();
		double moveDz = resolvedWorld.z - player.getZ();
		if (player.level().noCollision(player, player.getBoundingBox().move(moveDx, moveDy, moveDz))) {
			player.setPos(resolvedWorld.x, resolvedWorld.y, resolvedWorld.z);
		} else {
			// Boat pinched the player against solid world terrain: pop upward onto dock/gunwale or slide laterally
			tryResolvePinchEscape(player, vessel, resolvedWorld, playerHeight);
		}
		if (hitWallX || hitWallZ) {
			player.horizontalCollision = true;
		}

		Vec3 curVel = player.getDeltaMovement();
		int nextGrace = 0;
		if (hitFloor) {
			player.setDeltaMovement(curVel.x, Math.max(0.0, curVel.y), curVel.z);
			player.setOnGround(true);
			player.fallDistance = 0.0f;
			nextGrace = 3;
		} else {
			if (hitCeiling && curVel.y > 0.0) {
				player.setDeltaMovement(curVel.x, 0.0, curVel.z);
			}
			// Keep onGround stable across minor downward wave troughs only when floor support is actually beneath feet
			if (!onLadder && !swimmingOutside && curVel.y <= 0.02
				&& anchor != null && anchor.groundedGraceTicks > 0
				&& hasLocalFloorSupport(player, vessel, rx, ry, rz)) {
				player.setOnGround(true);
				nextGrace = anchor.groundedGraceTicks - 1;
			}
		}
		if (onLadder) {
			player.fallDistance = 0.0f;
			if (!hitFloor) {
				nextGrace = 0;
				Vec3 ladderVel = player.getDeltaMovement();
				// Exact vanilla LivingEntity.handleOnClimbable() velocity bounds:
				// horizontal clamped to [-0.15, 0.15], descent clamped to -0.15 (0.0 while sneaking),
				// and auto-climb into a deck lip / wall at 0.16 (0.20 * 0.80 vanilla post-drag).
				double vx = Math.max(-0.15, Math.min(0.15, ladderVel.x));
				double vz = Math.max(-0.15, Math.min(0.15, ladderVel.z));
				double vy = Math.max(ladderVel.y, -0.15);
				if (vy < 0.0 && player.isShiftKeyDown()) {
					vy = 0.0;
				}
				boolean wantAutoClimb = (ladderVel.x * ladderVel.x + ladderVel.z * ladderVel.z) > 0.0025
					|| ladderVel.y > 0.0;
				if ((hitWallX || hitWallZ) && !hitCeiling && !player.isShiftKeyDown() && wantAutoClimb) {
					vy = Math.max(vy, 0.16);
				}
				player.setDeltaMovement(vx, vy, vz);
			}
		}

		boolean hasResolvedDeck = hasLocalFloorSupport(player, vessel, resolvedLocal.x, resolvedLocal.y, resolvedLocal.z);
		boolean supportedByVessel = hitFloor || onLadder || hasResolvedDeck;
		if (!supportedByVessel && (!alreadyBound || swimmingOutside || worldFloorUnderFeet)) {
			if (alreadyBound) {
				anchors.remove(player.getUUID());
			}
			return false;
		}

		if (anchor == null) {
			anchor = new AnchorState();
			anchors.put(player.getUUID(), anchor);
		}
		anchor.bodyId = vessel.getBodyId();
		anchor.vesselUuid = vessel.getUUID();
		anchor.ticksAnchored++;
		anchor.missedTicks = 0;
		anchor.groundedGraceTicks = nextGrace;
		anchor.lastVesselPos.set(vesselPos);
		anchor.lastVesselRot.set(vesselRot);
		anchor.lastPlayerPos.set(player.getX(), player.getY(), player.getZ());
		return true;
	}

	private static void tryResolvePinchEscape(
		Player player,
		PhysicsVesselEntity vessel,
		Vector3f resolvedWorld,
		float playerHeight
	) {
		Vector3f vPos = new Vector3f((float) vessel.getX(), (float) vessel.getY(), (float) vessel.getZ());
		Quaternionf invRot = new Quaternionf(vessel.getRotation()).invert();
		Vector3f com = vessel.getComLocal();

		// Only resolve a pinch if the vessel is actually overlapping the player at their current position.
		// If the player is already clear of the vessel (e.g. walking into a dock fence near a moored ship),
		// do nothing so normal world collision stops them without popping onto fences.
		if (isClearOfVessel(vessel, vPos, invRot, com, player.getX(), player.getY(), player.getZ(), playerHeight)) {
			return;
		}

		// 1. Try lateral slide first so the player steps aside along the dock/deck instead of hopping onto fences
		float[][] offsets = {
			{0.7f, 0.0f}, {-0.7f, 0.0f}, {0.0f, 0.7f}, {0.0f, -0.7f},
			{1.4f, 0.0f}, {-1.4f, 0.0f}, {0.0f, 1.4f}, {0.0f, -1.4f}
		};
		for (float[] off : offsets) {
			double tx = player.getX() + off[0];
			double tz = player.getZ() + off[1];
			if (isClearOfWorldAndVessel(player, vessel, vPos, invRot, com, tx, player.getY(), tz, playerHeight)) {
				player.setPos(tx, player.getY(), tz);
				return;
			}
		}

		// 2. Lateral exits blocked: pop upward onto dock/gunwale/shoreline (+0.5m .. +2.0m)
		double[] baseXs = { player.getX(), resolvedWorld.x };
		double[] baseZs = { player.getZ(), resolvedWorld.z };
		for (double up = 0.5; up <= 2.0; up += 0.5) {
			double ty = player.getY() + up;
			for (int k = 0; k < 2; k++) {
				if (isClearOfWorldAndVessel(player, vessel, vPos, invRot, com, baseXs[k], ty, baseZs[k], playerHeight)) {
					player.setPos(baseXs[k], ty, baseZs[k]);
					Vec3 vel = player.getDeltaMovement();
					player.setDeltaMovement(vel.x, Math.max(vel.y, 0.22), vel.z);
					player.setOnGround(true);
					return;
				}
			}
		}
	}

	private static boolean isClearOfWorldAndVessel(
		Player player,
		PhysicsVesselEntity vessel,
		Vector3f vPos,
		Quaternionf invRot,
		Vector3f com,
		double wx,
		double wy,
		double wz,
		float playerHeight
	) {
		double dx = wx - player.getX();
		double dy = wy - player.getY();
		double dz = wz - player.getZ();
		if (!player.level().noCollision(player, player.getBoundingBox().move(dx, dy, dz))) {
			return false;
		}
		return isClearOfVessel(vessel, vPos, invRot, com, wx, wy, wz, playerHeight);
	}

	private static boolean isClearOfVessel(
		PhysicsVesselEntity vessel,
		Vector3f vPos,
		Quaternionf invRot,
		Vector3f com,
		double wx,
		double wy,
		double wz,
		float playerHeight
	) {
		Vector3f local = new Vector3f((float) wx, (float) wy, (float) wz).sub(vPos).rotate(invRot).add(com);
		float minPX = local.x - PLAYER_HALF_WIDTH + 0.03f;
		float maxPX = local.x + PLAYER_HALF_WIDTH - 0.03f;
		float minPY = local.y + 0.03f;
		float maxPY = local.y + playerHeight - 0.03f;
		float minPZ = local.z - PLAYER_HALF_WIDTH + 0.03f;
		float maxPZ = local.z + PLAYER_HALF_WIDTH - 0.03f;
		for (ModPayloads.VoxelEntry v : vessel.getVoxels()) {
			if ((v.flags() & 1) == 0) {
				continue;
			}
			float vx0 = v.lx() - 0.5f, vx1 = v.lx() + 0.5f;
			float vy0 = v.ly() - 0.5f, vy1 = v.ly() + 0.5f;
			float vz0 = v.lz() - 0.5f, vz1 = v.lz() + 0.5f;
			if (maxPX > vx0 && minPX < vx1 && maxPY > vy0 && minPY < vy1 && maxPZ > vz0 && minPZ < vz1) {
				return false;
			}
		}
		return true;
	}

	private static boolean hasLocalFloorSupport(
		Player player,
		PhysicsVesselEntity vessel,
		float lx,
		float ly,
		float lz
	) {
		float minPX = lx - PLAYER_HALF_WIDTH + 0.02f;
		float maxPX = lx + PLAYER_HALF_WIDTH - 0.02f;
		float minPZ = lz - PLAYER_HALF_WIDTH + 0.02f;
		float maxPZ = lz + PLAYER_HALF_WIDTH - 0.02f;
		for (ModPayloads.VoxelEntry v : vessel.getVoxels()) {
			if ((v.flags() & 1) == 0) {
				continue;
			}
			BlockState bs = Block.stateById(v.blockStateId());
			if (bs.is(BlockTags.CLIMBABLE) || isPassThroughOpenDoorOrHatch(bs, vessel)) {
				continue;
			}
			var colShape = bs.getCollisionShape(player.level(), BlockPos.ZERO);
			if (colShape.isEmpty()) {
				continue;
			}
			float bMinX = (v.lx() - 0.5f) + (float) colShape.min(Direction.Axis.X);
			float bMaxX = (v.lx() - 0.5f) + (float) colShape.max(Direction.Axis.X);
			float bMinZ = (v.lz() - 0.5f) + (float) colShape.min(Direction.Axis.Z);
			float bMaxZ = (v.lz() - 0.5f) + (float) colShape.max(Direction.Axis.Z);
			if (maxPX <= bMinX || minPX >= bMaxX || maxPZ <= bMinZ || minPZ >= bMaxZ) {
				continue;
			}
			float bMaxY = (v.ly() - 0.5f) + (float) colShape.max(Direction.Axis.Y);
			if (bMaxY >= ly - 0.85f && bMaxY <= ly + 0.35f) {
				return true;
			}
		}
		return false;
	}

	private static boolean isPassThroughOpenDoorOrHatch(BlockState bs, PhysicsVesselEntity vessel) {
		if (vessel.getLinVel().lengthSquared() <= 0.25f) {
			return false;
		}
		Block b = bs.getBlock();
		if (b instanceof net.minecraft.world.level.block.TrapDoorBlock) {
			return bs.getValue(net.minecraft.world.level.block.TrapDoorBlock.OPEN);
		}
		if (b instanceof net.minecraft.world.level.block.DoorBlock) {
			return bs.getValue(net.minecraft.world.level.block.DoorBlock.OPEN);
		}
		return false;
	}

	private static float[] sweepLocalY(
		Player player,
		PhysicsVesselEntity vessel,
		float lx,
		float ly,
		float lz,
		float dy,
		float playerHeight
	) {
		float targetY = ly + dy;
		boolean hitFloor = false;
		boolean hitCeiling = false;
		float eps = 1e-3f;
		float minPX = lx - PLAYER_HALF_WIDTH + eps;
		float maxPX = lx + PLAYER_HALF_WIDTH - eps;
		float minPZ = lz - PLAYER_HALF_WIDTH + eps;
		float maxPZ = lz + PLAYER_HALF_WIDTH - eps;

		for (ModPayloads.VoxelEntry v : vessel.getVoxels()) {
			if ((v.flags() & 1) == 0) {
				continue;
			}
			BlockState bs = Block.stateById(v.blockStateId());
			if (bs.is(BlockTags.CLIMBABLE) || isPassThroughOpenDoorOrHatch(bs, vessel)) {
				continue;
			}
			var colShape = bs.getCollisionShape(player.level(), BlockPos.ZERO);
			if (colShape.isEmpty()) {
				continue;
			}
			for (net.minecraft.world.phys.AABB box : colShape.toAabbs()) {
				float bMinX = (v.lx() - 0.5f) + (float) box.minX;
				float bMaxX = (v.lx() - 0.5f) + (float) box.maxX;
				float bMinZ = (v.lz() - 0.5f) + (float) box.minZ;
				float bMaxZ = (v.lz() - 0.5f) + (float) box.maxZ;
				if (maxPX <= bMinX || minPX >= bMaxX || maxPZ <= bMinZ || minPZ >= bMaxZ) {
					continue;
				}
				float bMinY = (v.ly() - 0.5f) + (float) box.minY;
				float bMaxY = (v.ly() - 0.5f) + (float) box.maxY;
				if (dy <= 0.0f) {
					if ((bMaxY <= ly + 0.08f || (bMinY < ly && bMaxY <= ly + 0.42f)) && bMaxY > targetY) {
						targetY = bMaxY;
						hitFloor = true;
					}
				} else {
					if (bMinY >= ly + playerHeight - 0.08f && bMinY < targetY + playerHeight) {
						targetY = bMinY - playerHeight;
						hitCeiling = true;
					}
				}
			}
		}
		return new float[] { targetY, hitFloor ? 1.0f : 0.0f, hitCeiling ? 1.0f : 0.0f };
	}

	private static float[] sweepLocalX(
		Player player,
		PhysicsVesselEntity vessel,
		float lx,
		float ly,
		float lz,
		float dx,
		float playerHeight
	) {
		float targetX = lx + dx;
		boolean hit = false;
		float eps = 1e-3f;
		float minPY = ly + 0.08f;
		float maxPY = ly + playerHeight - 0.02f;
		float minPZ = lz - PLAYER_HALF_WIDTH + eps;
		float maxPZ = lz + PLAYER_HALF_WIDTH - eps;

		for (ModPayloads.VoxelEntry v : vessel.getVoxels()) {
			if ((v.flags() & 1) == 0) {
				continue;
			}
			BlockState bs = Block.stateById(v.blockStateId());
			if (bs.is(BlockTags.CLIMBABLE) || isPassThroughOpenDoorOrHatch(bs, vessel)) {
				continue;
			}
			var colShape = bs.getCollisionShape(player.level(), BlockPos.ZERO);
			if (colShape.isEmpty()) {
				continue;
			}
			for (net.minecraft.world.phys.AABB box : colShape.toAabbs()) {
				float bMinY = (v.ly() - 0.5f) + (float) box.minY;
				float bMaxY = (v.ly() - 0.5f) + (float) box.maxY;
				float bMinZ = (v.lz() - 0.5f) + (float) box.minZ;
				float bMaxZ = (v.lz() - 0.5f) + (float) box.maxZ;
				if (maxPY <= bMinY || minPY >= bMaxY || maxPZ <= bMinZ || minPZ >= bMaxZ) {
					continue;
				}
				float bMinX = (v.lx() - 0.5f) + (float) box.minX;
				float bMaxX = (v.lx() - 0.5f) + (float) box.maxX;
				if (dx > 0.0f) {
					if (bMinX >= lx + PLAYER_HALF_WIDTH - 0.06f && bMinX < targetX + PLAYER_HALF_WIDTH) {
						targetX = bMinX - PLAYER_HALF_WIDTH;
						hit = true;
					}
				} else if (dx < 0.0f) {
					if (bMaxX <= lx - PLAYER_HALF_WIDTH + 0.06f && bMaxX > targetX - PLAYER_HALF_WIDTH) {
						targetX = bMaxX + PLAYER_HALF_WIDTH;
						hit = true;
					}
				}
			}
		}
		return new float[] { targetX, hit ? 1.0f : 0.0f };
	}

	private static float[] sweepLocalZ(
		Player player,
		PhysicsVesselEntity vessel,
		float lx,
		float ly,
		float lz,
		float dz,
		float playerHeight
	) {
		float targetZ = lz + dz;
		boolean hit = false;
		float eps = 1e-3f;
		float minPY = ly + 0.08f;
		float maxPY = ly + playerHeight - 0.02f;
		float minPX = lx - PLAYER_HALF_WIDTH + eps;
		float maxPX = lx + PLAYER_HALF_WIDTH - eps;

		for (ModPayloads.VoxelEntry v : vessel.getVoxels()) {
			if ((v.flags() & 1) == 0) {
				continue;
			}
			BlockState bs = Block.stateById(v.blockStateId());
			if (bs.is(BlockTags.CLIMBABLE) || isPassThroughOpenDoorOrHatch(bs, vessel)) {
				continue;
			}
			var colShape = bs.getCollisionShape(player.level(), BlockPos.ZERO);
			if (colShape.isEmpty()) {
				continue;
			}
			for (net.minecraft.world.phys.AABB box : colShape.toAabbs()) {
				float bMinY = (v.ly() - 0.5f) + (float) box.minY;
				float bMaxY = (v.ly() - 0.5f) + (float) box.maxY;
				float bMinX = (v.lx() - 0.5f) + (float) box.minX;
				float bMaxX = (v.lx() - 0.5f) + (float) box.maxX;
				if (maxPY <= bMinY || minPY >= bMaxY || maxPX <= bMinX || minPX >= bMaxX) {
					continue;
				}
				float bMinZ = (v.lz() - 0.5f) + (float) box.minZ;
				float bMaxZ = (v.lz() - 0.5f) + (float) box.maxZ;
				if (dz > 0.0f) {
					if (bMinZ >= lz + PLAYER_HALF_WIDTH - 0.06f && bMinZ < targetZ + PLAYER_HALF_WIDTH) {
						targetZ = bMinZ - PLAYER_HALF_WIDTH;
						hit = true;
					}
				} else if (dz < 0.0f) {
					if (bMaxZ <= lz - PLAYER_HALF_WIDTH + 0.06f && bMaxZ > targetZ - PLAYER_HALF_WIDTH) {
						targetZ = bMaxZ + PLAYER_HALF_WIDTH;
						hit = true;
					}
				}
			}
		}
		return new float[] { targetZ, hit ? 1.0f : 0.0f };
	}

	private static Vector3f depenetrateLocalXZ(
		Player player,
		PhysicsVesselEntity vessel,
		Vector3f localPos,
		float playerHeight
	) {
		for (ModPayloads.VoxelEntry v : vessel.getVoxels()) {
			if ((v.flags() & 1) == 0) {
				continue;
			}
			BlockState bs = Block.stateById(v.blockStateId());
			if (bs.is(BlockTags.CLIMBABLE) || isPassThroughOpenDoorOrHatch(bs, vessel)) {
				continue;
			}
			var colShape = bs.getCollisionShape(player.level(), BlockPos.ZERO);
			if (colShape.isEmpty()) {
				continue;
			}
			for (net.minecraft.world.phys.AABB box : colShape.toAabbs()) {
				float bMinY = (v.ly() - 0.5f) + (float) box.minY;
				float bMaxY = (v.ly() - 0.5f) + (float) box.maxY;
				if (bMaxY <= localPos.y + 0.08f || bMinY >= localPos.y + playerHeight - 0.02f) {
					continue;
				}
				// Leave a tiny 0.01m outward clearance so floating-point rounding or 1-tick
				// client/server ship lag at 6+ kts doesn't glue the player back onto the wall face.
				float pad = PLAYER_HALF_WIDTH + 0.01f;
				float minX = (v.lx() - 0.5f) + (float) box.minX - pad;
				float maxX = (v.lx() - 0.5f) + (float) box.maxX + pad;
				float minZ = (v.lz() - 0.5f) + (float) box.minZ - pad;
				float maxZ = (v.lz() - 0.5f) + (float) box.maxZ + pad;
				if (localPos.x <= minX || localPos.x >= maxX || localPos.z <= minZ || localPos.z >= maxZ) {
					continue;
				}
				// If only the player's head clipped into an overhead ceiling/closed trapdoor,
				// push straight down beneath it instead of shoving sideways into adjacent deck blocks.
				float headOverlap = (localPos.y + playerHeight) - bMinY;
				float pushNegX = minX - localPos.x;
				float pushPosX = maxX - localPos.x;
				float pushNegZ = minZ - localPos.z;
				float pushPosZ = maxZ - localPos.z;
				float bestX = Math.abs(pushNegX) < Math.abs(pushPosX) ? pushNegX : pushPosX;
				float bestZ = Math.abs(pushNegZ) < Math.abs(pushPosZ) ? pushNegZ : pushPosZ;
				if (headOverlap > 0.0f && headOverlap <= 0.45f
					&& headOverlap < Math.abs(bestX) && headOverlap < Math.abs(bestZ)) {
					localPos.y = bMinY - playerHeight;
					continue;
				}
				if (Math.abs(bestX) < Math.abs(bestZ)) {
					localPos.x += bestX;
				} else {
					localPos.z += bestZ;
				}
			}
		}
		return localPos;
	}

	// ---- Player Lifeline (Server-Authoritative Unilateral Constraint + Client Read-Only Cache) ----

	private static long clientLifelineRevision = -1L;
	private static net.minecraft.resources.Identifier clientLifelineDim = null;
	private static volatile java.util.List<ModPayloads.LifelineEntry> clientLifelines = java.util.List.of();

	public record ClientLifelineStatus(
		ModPayloads.LifelineEntry entry,
		float dist,
		float slackLen,
		boolean taut,
		boolean reeling
	) {
	}

	public static void updateClientLifelines(ModPayloads.LifelineSyncPayload payload) {
		if (payload == null) {
			return;
		}
		if (clientLifelineDim != null && !clientLifelineDim.equals(payload.dimension())) {
			clientLifelineRevision = -1L;
		}
		if (payload.revision() <= clientLifelineRevision) {
			return;
		}
		clientLifelineRevision = payload.revision();
		clientLifelineDim = payload.dimension();
		clientLifelines = payload.lifelines();
	}

	public static void clearClientLifelines() {
		clientLifelineRevision = -1L;
		clientLifelineDim = null;
		clientLifelines = java.util.List.of();
	}

	public static java.util.List<ModPayloads.LifelineEntry> getClientLifelines() {
		return clientLifelines;
	}

	public static ClientLifelineStatus getLocalPlayerLifeline(Player player) {
		if (player == null || player.level() == null || clientLifelines.isEmpty()) {
			return null;
		}
		if (clientLifelineDim != null && !player.level().dimension().identifier().equals(clientLifelineDim)) {
			return null;
		}
		for (ModPayloads.LifelineEntry entry : clientLifelines) {
			if (!entry.playerUuid().equals(player.getUUID())) {
				continue;
			}
			float dist;
			if (entry.bodyId() == 0L) {
				float dx = (float) player.getX() - entry.wrapX();
				float dy = (float) (player.getY() + 0.9) - entry.wrapY();
				float dz = (float) player.getZ() - entry.wrapZ();
				dist = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
				return new ClientLifelineStatus(entry, dist, entry.slackLen(), entry.taut() || dist > entry.slackLen(), entry.reeling());
			}
			if (!(player.level().getEntity(entry.vesselEntityId()) instanceof PhysicsVesselEntity vessel) || vessel.isRemoved()) {
				return null;
			}
			Vector3f com = vessel.getComLocal();
			Vector3f anchorWorld = new Vector3f(
				entry.lx() - com.x,
				entry.ly() - com.y,
				entry.lz() - com.z
			).rotate(vessel.getInterpolatedRotation(1.0f, new Quaternionf()))
				.add((float) vessel.getInterpolatedX(1.0f), (float) vessel.getInterpolatedY(1.0f), (float) vessel.getInterpolatedZ(1.0f));
			if (entry.hasWrap()) {
				Vector3f pWrap = new Vector3f(
					entry.wrapX() - com.x,
					entry.wrapY() - com.y,
					entry.wrapZ() - com.z
				).rotate(vessel.getInterpolatedRotation(1.0f, new Quaternionf()))
					.add((float) vessel.getInterpolatedX(1.0f), (float) vessel.getInterpolatedY(1.0f), (float) vessel.getInterpolatedZ(1.0f));
				float wx = (float) player.getX() - pWrap.x;
				float wy = (float) (player.getY() + 0.9) - pWrap.y;
				float wz = (float) player.getZ() - pWrap.z;
				dist = anchorWorld.distance(pWrap) + (float) Math.sqrt(wx * wx + wy * wy + wz * wz);
			} else {
				float dx = (float) player.getX() - anchorWorld.x;
				float dy = (float) (player.getY() + 0.9) - anchorWorld.y;
				float dz = (float) player.getZ() - anchorWorld.z;
				dist = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
			}
			return new ClientLifelineStatus(entry, dist, entry.slackLen(), entry.taut() || dist > entry.slackLen(), entry.reeling());
		}
		return null;
	}

	/**
	 * Server-authoritative unilateral tension-only damped spring constraint for a player lifeline.
	 * Returns true if the lifeline exceeded the snap distance and should be detached.
	 */
	public static boolean applyServerLifeline(
		ServerPlayer player,
		PhysicsVesselEntity vessel,
		PhysicsWorldManager.PlayerLifeline state
	) {
		final float dt = 0.05f;
		final float kSpring = 0.08f;
		final float cDamp = 0.35f;
		final float maxRadialDv = 0.35f;
		final float maxTangentialDv = 0.18f;

		Vector3f com = vessel.getComLocal();
		Quaternionf rot = vessel.getRotation();
		Quaternionf invRot = new Quaternionf(rot).invert();
		Vector3f vPos = new Vector3f((float) vessel.getX(), (float) vessel.getY(), (float) vessel.getZ());

		Vector3f anchorLocal = new Vector3f(state.lx, state.ly, state.lz);
		Vector3f waistLocal = new Vector3f(
			(float) player.getX(),
			(float) (player.getY() + 0.9),
			(float) player.getZ()
		).sub(vPos).rotate(invRot).add(com);

		// Single-level ship-local wrap/hang point solver so ropes draped over a deck edge,
		// railing, or upper crossbeam pull UP and OVER the rim instead of pinning under deck.
		float wrappedLen = 0.0f;
		Vector3f pullLocal = anchorLocal;
		float directDist = anchorLocal.distance(waistLocal);
		Vector3f wrapLocal = null;
		if (directDist >= 0.8f) {
			wrapLocal = findLifelineWrapPoint(player.level(), vessel, state.lx, state.ly, state.lz, anchorLocal, waistLocal);
		}
		if (wrapLocal != null) {
			state.hasWrap = true;
			state.wrapX = wrapLocal.x;
			state.wrapY = wrapLocal.y;
			state.wrapZ = wrapLocal.z;
			pullLocal = wrapLocal;
			wrappedLen = anchorLocal.distance(wrapLocal);
		} else {
			state.hasWrap = false;
		}

		Vector3f rAnchor = new Vector3f(pullLocal).sub(com).rotate(rot);
		Vector3f anchorWorld = new Vector3f(vPos).add(rAnchor);

		float dx = (float) player.getX() - anchorWorld.x;
		float dy = (float) (player.getY() + 0.9) - anchorWorld.y;
		float dz = (float) player.getZ() - anchorWorld.z;
		float segDist = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
		float dist = wrappedLen + segDist;

		if (dist > PhysicsWorldManager.LIFELINE_SNAP_DIST) {
			return true;
		}

		// Reset slack length ONLY when confirmed back aboard the attached vessel.
		AnchorState anchor = SERVER_ANCHORS.get(player.getUUID());
		boolean aboardAttached = false;
		if (anchor != null && anchor.bodyId == state.bodyId && !vessel.isRemoved()) {
			Vector3f localPos = new Vector3f(
				(float) (player.getX() - vessel.getX()),
				(float) (player.getY() - vessel.getY()),
				(float) (player.getZ() - vessel.getZ())
			).rotate(invRot).add(com);
			aboardAttached = hasLocalFloorSupport(player, vessel, localPos.x, localPos.y, localPos.z);
		}
		boolean jumpHeld = player.getLastClientInput().jump();
		boolean sneakHeld = player.getLastClientInput().shift();
		Vector3f anchorWorldForCheck = new Vector3f(anchorLocal).sub(com).rotate(rot).add(vPos);
		boolean anchorAbove = anchorWorldForCheck.y > player.getY() + 1.4f;
		if (aboardAttached && !jumpHeld) {
			state.slackLen = PhysicsWorldManager.LIFELINE_DEFAULT_SLACK;
			state.reeling = false;
		} else {
			boolean canAdjust = !player.onGround() || player.isInWater() || (jumpHeld && anchorAbove);
			boolean canReel = canAdjust && jumpHeld && !sneakHeld;
			boolean canPayOut = (!player.onGround() || player.isInWater()) && sneakHeld && !jumpHeld;
			state.reeling = canReel && state.slackLen > PhysicsWorldManager.LIFELINE_MIN_SLACK;
			if (state.reeling) {
				float rate = segDist < effSlackForRate(state, wrappedLen)
					? PhysicsWorldManager.LIFELINE_REEL_RATE * 2.5f
					: PhysicsWorldManager.LIFELINE_REEL_RATE;
				state.slackLen = Math.max(
					PhysicsWorldManager.LIFELINE_MIN_SLACK,
					state.slackLen - rate
				);
			} else if (canPayOut && state.slackLen < PhysicsWorldManager.LIFELINE_MAX_SLACK) {
				state.slackLen = Math.min(
					PhysicsWorldManager.LIFELINE_MAX_SLACK,
					state.slackLen + PhysicsWorldManager.LIFELINE_REEL_RATE
				);
			}
		}

		float effSlack = Math.max(0.5f, state.slackLen - wrappedLen);
		float ext = Math.max(0.0f, segDist - effSlack);
		state.taut = ext > 0.0f;
		if (!state.taut || segDist < 1e-4f) {
			return false;
		}

		// Fall protection is tied to the taut STATE, even if tension briefly zeroes via damping.
		player.fallDistance = 0.0f;

		float invDist = 1.0f / segDist;
		float rx = dx * invDist;
		float ry = dy * invDist;
		float rz = dz * invDist;

		// Anchor world velocity including rotational lever arm: v_a = v_COM + omega x r
		Vector3f vAngCrossR = new Vector3f(vessel.getAngVel()).cross(rAnchor);
		Vector3f vAnchorTick = new Vector3f(vessel.getLinVel()).add(vAngCrossR).mul(dt);

		Vec3 vp = player.getDeltaMovement();
		float rvx = (float) vp.x - vAnchorTick.x;
		float rvy = (float) vp.y - vAnchorTick.y;
		float rvz = (float) vp.z - vAnchorTick.z;
		float vRelRadial = rvx * rx + rvy * ry + rvz * rz;

		// Tension-only unilateral damped spring: T = clamp(0, T_max, k*x + c*v_r)
		// Add a crisp pull floor while actively reeling so water drag never stalls a deck rescue.
		float reelFloor = state.reeling ? 0.16f : 0.0f;
		float tension = Math.max(0.0f, Math.min(maxRadialDv, Math.max(reelFloor, kSpring * ext) + cDamp * vRelRadial));

		// Separate bounded tangential carry correction so moving vessels tow dangling players smoothly.
		float vAnchorRad = vAnchorTick.x * rx + vAnchorTick.y * ry + vAnchorTick.z * rz;
		float vpRad = (float) (vp.x * rx + vp.y * ry + vp.z * rz);
		float tanGain = Math.min(0.28f, 0.08f + 0.06f * ext);
		float dtx = ((vAnchorTick.x - vAnchorRad * rx) - ((float) vp.x - vpRad * rx)) * tanGain;
		float dty = ((vAnchorTick.y - vAnchorRad * ry) - ((float) vp.y - vpRad * ry)) * tanGain;
		float dtz = ((vAnchorTick.z - vAnchorRad * rz) - ((float) vp.z - vpRad * rz)) * tanGain;
		float dtLenSq = dtx * dtx + dty * dty + dtz * dtz;
		if (dtLenSq > maxTangentialDv * maxTangentialDv) {
			float scale = maxTangentialDv / (float) Math.sqrt(dtLenSq);
			dtx *= scale;
			dty *= scale;
			dtz *= scale;
		}

		double nvx = vp.x - rx * tension + dtx;
		double nvy = vp.y - ry * tension + dty;
		double nvz = vp.z - rz * tension + dtz;
		if (tension > 1e-5f || dtLenSq > 1e-8f) {
			player.setDeltaMovement(nvx, nvy, nvz);
			player.needsSync = true;
			player.connection.send(new ClientboundSetEntityMotionPacket(player));
		}
		return false;
	}

	private static float effSlackForRate(PhysicsWorldManager.PlayerLifeline state, float wrappedLen) {
		return Math.max(0.5f, state.slackLen - wrappedLen);
	}

	/**
	 * Server-authoritative tension-only damped spring constraint for a static world-post lifeline
	 * ({@code bodyId == 0L}, world anchor coordinates stored in {@code state.wrapX/Y/Z}).
	 */
	public static boolean applyServerWorldLifeline(
		ServerPlayer player,
		PhysicsWorldManager.PlayerLifeline state
	) {
		final float kSpring = 0.08f;
		final float cDamp = 0.35f;
		final float maxRadialDv = 0.35f;

		float dx = (float) player.getX() - state.wrapX;
		float dy = (float) (player.getY() + 0.9) - state.wrapY;
		float dz = (float) player.getZ() - state.wrapZ;
		float dist = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);

		if (dist > PhysicsWorldManager.LIFELINE_SNAP_DIST) {
			return true;
		}

		boolean jumpHeld = player.getLastClientInput().jump();
		boolean sneakHeld = player.getLastClientInput().shift();
		boolean anchorAbove = state.wrapY > player.getY() + 1.4f;
		// Reset slack when standing safely near the anchor post (unless holding Jump to climb up).
		if (player.onGround() && !player.isInWater() && dist <= 3.0f && Math.abs(player.getY() - state.wrapY) <= 1.5f && !jumpHeld) {
			state.slackLen = PhysicsWorldManager.LIFELINE_DEFAULT_SLACK;
			state.reeling = false;
		} else {
			boolean canAdjust = !player.onGround() || player.isInWater() || (jumpHeld && anchorAbove);
			boolean canReel = canAdjust && jumpHeld && !sneakHeld;
			boolean canPayOut = (!player.onGround() || player.isInWater()) && sneakHeld && !jumpHeld;
			state.reeling = canReel && state.slackLen > PhysicsWorldManager.LIFELINE_MIN_SLACK;
			if (state.reeling) {
				float rate = dist < state.slackLen
					? PhysicsWorldManager.LIFELINE_REEL_RATE * 2.5f
					: PhysicsWorldManager.LIFELINE_REEL_RATE;
				state.slackLen = Math.max(
					PhysicsWorldManager.LIFELINE_MIN_SLACK,
					state.slackLen - rate
				);
			} else if (canPayOut && state.slackLen < PhysicsWorldManager.LIFELINE_MAX_SLACK) {
				state.slackLen = Math.min(
					PhysicsWorldManager.LIFELINE_MAX_SLACK,
					state.slackLen + PhysicsWorldManager.LIFELINE_REEL_RATE
				);
			}
		}

		float ext = Math.max(0.0f, dist - state.slackLen);
		state.taut = ext > 0.0f;
		if (!state.taut || dist < 1e-4f) {
			return false;
		}

		player.fallDistance = 0.0f;

		float invDist = 1.0f / dist;
		float rx = dx * invDist;
		float ry = dy * invDist;
		float rz = dz * invDist;

		Vec3 vp = player.getDeltaMovement();
		float vRelRadial = (float) (vp.x * rx + vp.y * ry + vp.z * rz);
		float reelFloor = state.reeling ? 0.16f : 0.0f;
		float tension = Math.max(0.0f, Math.min(maxRadialDv, Math.max(reelFloor, kSpring * ext) + cDamp * vRelRadial));
		if (tension > 1e-5f) {
			player.setDeltaMovement(vp.x - rx * tension, vp.y - ry * tension, vp.z - rz * tension);
			player.needsSync = true;
			player.connection.send(new ClientboundSetEntityMotionPacket(player));
		}
		return false;
	}

	private static Vector3f findLifelineWrapPoint(
		net.minecraft.world.level.Level level,
		PhysicsVesselEntity vessel,
		short anchorLx,
		short anchorLy,
		short anchorLz,
		Vector3f a,
		Vector3f b
	) {
		float dx = b.x - a.x;
		float dy = b.y - a.y;
		float dz = b.z - a.z;
		float bestT = Float.MAX_VALUE;
		float bestMinX = 0.0f, bestMaxX = 0.0f, bestMaxY = 0.0f, bestMinZ = 0.0f, bestMaxZ = 0.0f;
		boolean hitAny = false;
		for (ModPayloads.VoxelEntry v : vessel.getVoxels()) {
			if ((v.flags() & 1) == 0) {
				continue;
			}
			if (v.lx() == anchorLx && v.ly() == anchorLy && v.lz() == anchorLz) {
				continue;
			}
			BlockState bs = Block.stateById(v.blockStateId());
			var colShape = bs.getCollisionShape(level, BlockPos.ZERO);
			if (colShape.isEmpty()) {
				continue;
			}
			float minX = (v.lx() - 0.5f) + (float) colShape.min(Direction.Axis.X);
			float maxX = (v.lx() - 0.5f) + (float) colShape.max(Direction.Axis.X);
			float minY = (v.ly() - 0.5f) + (float) colShape.min(Direction.Axis.Y);
			float maxY = (v.ly() - 0.5f) + (float) colShape.max(Direction.Axis.Y);
			float minZ = (v.lz() - 0.5f) + (float) colShape.min(Direction.Axis.Z);
			float maxZ = (v.lz() - 0.5f) + (float) colShape.max(Direction.Axis.Z);
			float t = intersectSegmentAABB(a.x, a.y, a.z, dx, dy, dz, minX, maxX, minY, maxY, minZ, maxZ);
			if (t > 0.01f && t < 0.99f && t < bestT) {
				bestT = t;
				bestMinX = minX;
				bestMaxX = maxX;
				bestMaxY = maxY;
				bestMinZ = minZ;
				bestMaxZ = maxZ;
				hitAny = true;
			}
		}
		if (!hitAny) {
			return null;
		}
		float hx = a.x + dx * bestT;
		float hy = a.y + dy * bestT;
		float hz = a.z + dz * bestT;
		// Place hang point on the outer rim toward the player and slightly above the top surface
		// so a rope draped over a deck edge pulls UP and OVER instead of under the plank.
		float cx = (bestMinX + bestMaxX) * 0.5f;
		float cz = (bestMinZ + bestMaxZ) * 0.5f;
		float outX = b.x - cx;
		float outZ = b.z - cz;
		float outLen = (float) Math.hypot(outX, outZ);
		float wrapX = hx;
		float wrapZ = hz;
		float wrapY = (b.y < a.y) ? (bestMaxY + 0.10f) : (hy + 0.08f);
		if (outLen > 0.05f) {
			float ux = outX / outLen;
			float uz = outZ / outLen;
			if (Math.abs(ux) >= Math.abs(uz)) {
				wrapX = (ux > 0.0f ? bestMaxX + 0.14f : bestMinX - 0.14f);
			} else {
				wrapZ = (uz > 0.0f ? bestMaxZ + 0.14f : bestMinZ - 0.14f);
			}
		}
		return new Vector3f(wrapX, wrapY, wrapZ);
	}
}
