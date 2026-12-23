package com.mcphy.entity;

import com.mcphy.block.ModBlocks;
import com.mcphy.block.PhysicsHelmBlock;
import com.mcphy.network.ModPayloads;
import com.mcphy.physics.HullPocketHelper;
import com.mcphy.physics.MooringHandler;
import com.mcphy.sim.PhysicsWorldManager;
import net.fabricmc.fabric.api.networking.v1.PlayerLookup;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.Containers;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ContainerData;
import net.minecraft.world.inventory.ContainerLevelAccess;
import net.minecraft.world.inventory.BlastFurnaceMenu;
import net.minecraft.world.inventory.SmokerMenu;
import net.minecraft.world.inventory.FurnaceMenu;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemUtils;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.AnvilBlock;
import net.minecraft.world.level.block.CartographyTableBlock;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.EnchantingTableBlock;
import net.minecraft.world.level.block.LoomBlock;
import net.minecraft.world.level.block.StonecutterBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.FaceAttachedHorizontalDirectionalBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.LecternBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.TorchBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.WallTorchBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.AttachFace;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class PhysicsVesselEntity extends Entity {
	private static final EntityDataAccessor<Long> DATA_BREAK_POS =
		SynchedEntityData.defineId(PhysicsVesselEntity.class, EntityDataSerializers.LONG);
	private static final EntityDataAccessor<Integer> DATA_BREAK_STAGE =
		SynchedEntityData.defineId(PhysicsVesselEntity.class, EntityDataSerializers.INT);
	private int lastBreakSyncTick = -100;

	private long bodyId;
	private final List<ModPayloads.VoxelEntry> voxels = new ArrayList<>();
	private final LongOpenHashSet solidVoxelSet = new LongOpenHashSet();
	private boolean solidVoxelSetDirty = true;
	private boolean functionalVoxelIndexDirty = true;
	private int cachedFunctionalVoxelCount = -1;
	private int[] cachedFurnaceIndices = new int[0];
	private int[] cachedBrewingIndices = new int[0];
	private int[] cachedCampfireIndices = new int[0];
	private int[] cachedHopperIndices = new int[0];
	private int[] cachedCropIndices = new int[0];
	private int[] cachedPlateIndices = new int[0];
	private int[] cachedDaylightIndices = new int[0];
	private final LongOpenHashSet cachedWaterVoxelSet = new LongOpenHashSet();
	private volatile List<ModPayloads.VoxelEntry> exposedVoxels = List.of();
	private boolean exposedVoxelsDirty = true;
	private volatile Long2IntOpenHashMap localBlockLights = new Long2IntOpenHashMap();
	private volatile Long2IntOpenHashMap localSkyLights = new Long2IntOpenHashMap();
	private boolean localBlockLightsDirty = true;

	private final Quaternionf rotation = new Quaternionf();
	private final Quaternionf prevRotation = new Quaternionf();
	private final Quaternionf targetRotation = new Quaternionf();
	private final Vector3f renderPos = new Vector3f();
	private final Vector3f prevRenderPos = new Vector3f();
	private final Vector3f targetPos = new Vector3f();
	private boolean hasClientSync = false;
	private final Vector3f linVel = new Vector3f();
	private final Vector3f angVel = new Vector3f();
	private Vector3f comLocal = new Vector3f();

	private int hfOriginX;
	private int hfOriginZ;
	private int hfSizeX;
	private int hfSizeZ;
	private float[] heightfield = new float[0];
	private int prevHfOriginX;
	private int prevHfOriginZ;
	private int prevHfSizeX;
	private int prevHfSizeZ;
	private float[] prevHeightfield = new float[0];
	private long lastHfSyncNanos = 0L;
	private float floodFraction;
	private float interiorWaterY = 53.0f;
	private float seaLevel = 62.8889f;
	private List<ModPayloads.CompartmentVisual> compartmentVisuals = List.of();
	private List<ModPayloads.CompartmentVisual> prevCompartmentVisuals = List.of();
	private final List<ModPayloads.CompartmentVisual> interpCompartmentVisuals = new ArrayList<>();
	private long lastFloodSyncNanos = 0L;
	private List<ModPayloads.PortalSpill> portalSpills = List.of();

	public void setFloodVisuals(List<ModPayloads.CompartmentVisual> compartments, List<ModPayloads.PortalSpill> spills) {
		this.prevCompartmentVisuals = this.compartmentVisuals;
		this.compartmentVisuals = compartments != null ? compartments : List.of();
		this.lastFloodSyncNanos = System.nanoTime();
		this.portalSpills = spills != null ? spills : List.of();
	}

	public List<ModPayloads.CompartmentVisual> getCompartmentVisuals() {
		return compartmentVisuals;
	}

	public List<ModPayloads.CompartmentVisual> getInterpolatedCompartmentVisuals() {
		List<ModPayloads.CompartmentVisual> cur = this.compartmentVisuals;
		if (cur.isEmpty()) {
			return List.of();
		}
		List<ModPayloads.CompartmentVisual> prev = this.prevCompartmentVisuals;
		if (prev.isEmpty()) {
			return cur;
		}
		float alpha = (System.nanoTime() - this.lastFloodSyncNanos) / 50_000_000.0f;
		if (alpha >= 1.0f) {
			return cur;
		}
		if (alpha < 0.0f) {
			alpha = 0.0f;
		}
		interpCompartmentVisuals.clear();
		for (int i = 0; i < cur.size(); i++) {
			ModPayloads.CompartmentVisual c = cur.get(i);
			ModPayloads.CompartmentVisual p = null;
			for (int j = 0; j < prev.size(); j++) {
				ModPayloads.CompartmentVisual cand = prev.get(j);
				if (cand.minX() == c.minX() && cand.minY() == c.minY() && cand.minZ() == c.minZ()
					&& cand.maxX() == c.maxX() && cand.maxY() == c.maxY() && cand.maxZ() == c.maxZ()) {
					p = cand;
					break;
				}
			}
			if (p == null) {
				interpCompartmentVisuals.add(c);
			} else {
				interpCompartmentVisuals.add(new ModPayloads.CompartmentVisual(
					c.minX(), c.minY(), c.minZ(), c.maxX(), c.maxY(), c.maxZ(),
					p.fillFrac() + (c.fillFrac() - p.fillFrac()) * alpha,
					p.planeYLocal() + (c.planeYLocal() - p.planeYLocal()) * alpha,
					p.sloshX() + (c.sloshX() - p.sloshX()) * alpha,
					p.sloshZ() + (c.sloshZ() - p.sloshZ()) * alpha
				));
			}
		}
		return interpCompartmentVisuals;
	}

	public List<ModPayloads.PortalSpill> getPortalSpills() {
		return portalSpills;
	}
	private boolean isWreck;
	private long clientSplashUntilNanos = 0L;
	private boolean dirtyPalette = true;
	private HullPocketHelper.Result dryPockets = HullPocketHelper.Result.EMPTY;
	private List<ModPayloads.VoxelEntry> wakeEmitters = List.of();
	private final Map<UUID, Integer> dismantleConfirmTicks = new HashMap<>();
	private final Map<UUID, MiningProgress> miningProgress = new HashMap<>();
	private final Map<UUID, ClientRay> clientRays = new HashMap<>();

	private static final class ClientRay {
		final Vector3f origin = new Vector3f();
		final Vector3f dir = new Vector3f();
		int tick;
	}

	private static final class MiningProgress {
		long posKey;
		float progress;
		int lastTick;
	}
	private final Map<Long, VesselFurnaceState> furnaceStates = new HashMap<>();
	private final Map<Long, VesselBrewingState> brewingStates = new HashMap<>();
	private final Map<Long, SimpleContainer> campfireContainers = new HashMap<>();
	private final Map<Long, int[]> campfireTimers = new HashMap<>();
	private final Map<Long, SimpleContainer> storageContainers = new HashMap<>();
	private final Map<Long, ItemStack> jukeboxRecords = new HashMap<>();
	private final Map<Long, String[]> signTexts = new HashMap<>();
	private final Map<Long, Integer> buttonTimers = new HashMap<>();
	private boolean warnedSizeLimit = false;

	private static final class VesselFurnaceState {
		final SimpleContainer container = new SimpleContainer(3);
		int litTime;
		int litDuration;
		int cookingProgress;
		int cookingTotalTime = 200;
		final ContainerData data = new ContainerData() {
			@Override
			public int get(int index) {
				return switch (index) {
					case 0 -> litTime;
					case 1 -> litDuration;
					case 2 -> cookingProgress;
					case 3 -> cookingTotalTime;
					default -> 0;
				};
			}

			@Override
			public void set(int index, int value) {
				if (index == 0) litTime = value;
				else if (index == 1) litDuration = value;
				else if (index == 2) cookingProgress = value;
				else if (index == 3) cookingTotalTime = value;
			}

			@Override
			public int getCount() {
				return 4;
			}
		};
	}

	private static final class VesselBrewingState {
		final SimpleContainer container = new SimpleContainer(5);
		int brewTime;
		int fuel;
		final ContainerData data = new ContainerData() {
			@Override
			public int get(int index) {
				return switch (index) {
					case 0 -> brewTime;
					case 1 -> fuel;
					default -> 0;
				};
			}

			@Override
			public void set(int index, int value) {
				if (index == 0) brewTime = value;
				else if (index == 1) fuel = value;
			}

			@Override
			public int getCount() {
				return 2;
			}
		};
	}

	private static int getFuelBurnTicks(ItemStack stack) {
		if (stack.isEmpty()) return 0;
		if (stack.is(Items.LAVA_BUCKET)) return 20000;
		if (stack.is(Items.COAL_BLOCK)) return 16000;
		if (stack.is(Items.BLAZE_ROD)) return 2400;
		if (stack.is(Items.COAL) || stack.is(Items.CHARCOAL)) return 1600;
		if (stack.is(Items.DRIED_KELP_BLOCK)) return 4000;
		if (stack.is(ItemTags.LOGS) || stack.is(ItemTags.PLANKS) || stack.is(ItemTags.WOODEN_SLABS)
			|| stack.is(ItemTags.WOODEN_FENCES) || stack.is(ItemTags.WOODEN_STAIRS)) return 300;
		if (stack.is(Items.STICK) || stack.is(ItemTags.SAPLINGS) || stack.is(Items.BAMBOO)) return 100;
		return 0;
	}

	public PhysicsVesselEntity(EntityType<?> type, Level level) {
		super(type, level);
		this.noPhysics = true;
	}

	public static PhysicsVesselEntity create(
		ServerLevel level,
		long bodyId,
		BlockPos origin,
		List<PhysicsHelmBlock.CapturedVoxel> captured
	) {
		PhysicsVesselEntity entity = new PhysicsVesselEntity(ModEntities.PHYSICS_VESSEL, level);
		entity.bodyId = bodyId;

		for (PhysicsHelmBlock.CapturedVoxel v : captured) {
			entity.voxels.add(new ModPayloads.VoxelEntry(v.lx(), v.ly(), v.lz(), v.blockStateId(), v.flags()));
		}
		entity.recomputeComLocal();
		entity.setPos(
			origin.getX() + 0.5 + entity.comLocal.x,
			origin.getY() + 0.5 + entity.comLocal.y,
			origin.getZ() + 0.5 + entity.comLocal.z
		);
		entity.updateWorldBoundingBox();
		entity.dirtyPalette = true;
		entity.solidVoxelSetDirty = true;
		entity.functionalVoxelIndexDirty = true;
		entity.exposedVoxelsDirty = true;
		entity.localBlockLightsDirty = true;
		return entity;
	}

	private void recomputeComLocal() {
		float totalMass = 0.0f;
		Vector3f weighted = new Vector3f();
		for (ModPayloads.VoxelEntry v : voxels) {
			if ((v.flags() & PhysicsHelmBlock.FLAG_SOLID) == 0) {
				continue;
			}
			float m = Math.max(0.05f, PhysicsHelmBlock.densityFor(Block.stateById(v.blockStateId())));
			totalMass += m;
			weighted.add(v.lx() * m, v.ly() * m, v.lz() * m);
		}
		if (totalMass > 0.0f) {
			this.comLocal = weighted.div(totalMass);
		}
		this.dryPockets = HullPocketHelper.compute(voxels);
	}

	private float halfExtentX = 1.5f;
	private float halfExtentY = 1.5f;
	private float halfExtentZ = 1.5f;

	private void updateWorldBoundingBox() {
		if (voxels.isEmpty()) {
			return;
		}
		double minX = Double.POSITIVE_INFINITY;
		double minY = Double.POSITIVE_INFINITY;
		double minZ = Double.POSITIVE_INFINITY;
		double maxX = Double.NEGATIVE_INFINITY;
		double maxY = Double.NEGATIVE_INFINITY;
		double maxZ = Double.NEGATIVE_INFINITY;

		Vector3f rel = new Vector3f();
		for (ModPayloads.VoxelEntry v : voxels) {
			rel.set(v.lx() - comLocal.x, v.ly() - comLocal.y, v.lz() - comLocal.z).rotate(rotation);
			double rx = rel.x;
			double ry = rel.y;
			double rz = rel.z;
			minX = Math.min(minX, rx - 0.75);
			minY = Math.min(minY, ry - 0.75);
			minZ = Math.min(minZ, rz - 0.75);
			maxX = Math.max(maxX, rx + 0.75);
			maxY = Math.max(maxY, ry + 0.75);
			maxZ = Math.max(maxZ, rz + 0.75);
		}
		this.halfExtentX = (float) Math.max(1.0, Math.max(-minX, maxX));
		this.halfExtentY = (float) Math.max(1.0, Math.max(-minY, maxY));
		this.halfExtentZ = (float) Math.max(1.0, Math.max(-minZ, maxZ));
		setBoundingBox(new AABB(
			getX() + minX, getY() + minY, getZ() + minZ,
			getX() + maxX, getY() + maxY, getZ() + maxZ
		));
	}

	@Override
	protected AABB makeBoundingBox(net.minecraft.world.phys.Vec3 pos) {
		return new AABB(
			pos.x - halfExtentX, pos.y - halfExtentY, pos.z - halfExtentZ,
			pos.x + halfExtentX, pos.y + halfExtentY, pos.z + halfExtentZ
		);
	}

	public void applySimState(
		double x, double y, double z,
		float qx, float qy, float qz, float qw,
		float vx, float vy, float vz,
		float wx, float wy, float wz,
		int hfOriginX, int hfOriginZ, int hfSizeX, int hfSizeZ, float[] hf,
		float floodFraction, float interiorWaterY, float seaLevel, boolean isWreck
	) {
		this.setPos(x, y, z);
		this.prevRotation.set(this.rotation);
		this.rotation.set(qx, qy, qz, qw).normalize();
		this.linVel.set(vx, vy, vz);
		this.angVel.set(wx, wy, wz);
		this.hfOriginX = hfOriginX;
		this.hfOriginZ = hfOriginZ;
		this.hfSizeX = hfSizeX;
		this.hfSizeZ = hfSizeZ;
		this.heightfield = hf;
		this.floodFraction = floodFraction;
		this.interiorWaterY = interiorWaterY;
		this.seaLevel = seaLevel;
		this.isWreck = isWreck;
		updateWorldBoundingBox();
	}

	public void applyClientSync(ModPayloads.VesselSyncPayload payload) {
		this.bodyId = payload.bodyId();
		this.targetPos.set((float) payload.x(), (float) payload.y(), (float) payload.z());
		this.targetRotation.set(payload.qx(), payload.qy(), payload.qz(), payload.qw()).normalize();
		if (!this.hasClientSync) {
			this.hasClientSync = true;
			this.renderPos.set(this.targetPos);
			this.prevRenderPos.set(this.targetPos);
			this.rotation.set(this.targetRotation);
			this.prevRotation.set(this.targetRotation);
			this.setPos(payload.x(), payload.y(), payload.z());
		}
		this.linVel.set(payload.vx(), payload.vy(), payload.vz());
		this.angVel.set(payload.wx(), payload.wy(), payload.wz());
		this.comLocal.set(payload.comX(), payload.comY(), payload.comZ());
		this.prevHfOriginX = this.hfOriginX;
		this.prevHfOriginZ = this.hfOriginZ;
		this.prevHfSizeX = this.hfSizeX;
		this.prevHfSizeZ = this.hfSizeZ;
		this.prevHeightfield = this.heightfield;
		this.lastHfSyncNanos = System.nanoTime();
		this.hfOriginX = payload.hfOriginX();
		this.hfOriginZ = payload.hfOriginZ();
		this.hfSizeX = payload.hfSizeX();
		this.hfSizeZ = payload.hfSizeZ();
		this.heightfield = payload.heightfield();
		this.floodFraction = payload.floodFraction();
		this.interiorWaterY = payload.interiorWaterY();
		this.seaLevel = payload.seaLevel();
		this.isWreck = payload.isWreck();
		this.prevCompartmentVisuals = this.compartmentVisuals;
		this.compartmentVisuals = payload.compartments();
		this.lastFloodSyncNanos = System.nanoTime();
		this.portalSpills = payload.portalSpills();
		if (!payload.voxels().isEmpty()) {
			this.voxels.clear();
		this.cachedMapFootprint = null;
			this.voxels.addAll(payload.voxels());
			this.dryPockets = HullPocketHelper.compute(this.voxels);
			this.solidVoxelSetDirty = true;
		this.functionalVoxelIndexDirty = true;
		exposedVoxelsDirty = true;
		localBlockLightsDirty = true;
		this.cachedMapFootprint = null;
			rebuildWakeEmitters();
		}
		updateWorldBoundingBox();
	}

	@Override
	public void startSeenByPlayer(ServerPlayer player) {
		super.startSeenByPlayer(player);
		if (level() instanceof ServerLevel serverLevel) {
			PhysicsWorldManager manager = PhysicsWorldManager.get(serverLevel.getServer());
			if (manager != null) {
				if (this.bodyId == 0 && !voxels.isEmpty()) {
					long newId = manager.rehydrateVessel(this);
					if (newId != 0L) {
						this.bodyId = newId;
					}
				}
				manager.syncTethersToPlayer(player);
			}
		}
		ServerPlayNetworking.send(player, buildSyncPayload(true));
		if (!signTexts.isEmpty()) {
			ServerPlayNetworking.send(player, buildSignSyncPayload());
		}
	}

	private ModPayloads.VesselSignSyncPayload buildSignSyncPayload() {
		List<ModPayloads.VesselSignEntry> list = new ArrayList<>(signTexts.size());
		for (Map.Entry<Long, String[]> e : signTexts.entrySet()) {
			list.add(new ModPayloads.VesselSignEntry(e.getKey(), e.getValue()));
		}
		return new ModPayloads.VesselSignSyncPayload(getId(), list);
	}

	public void setSignText(long posKey, String[] lines) {
		String[] clean = new String[4];
		for (int i = 0; i < 4; i++) {
			clean[i] = (lines != null && i < lines.length && lines[i] != null) ? lines[i] : "";
		}
		signTexts.put(posKey, clean);
		if (level() instanceof ServerLevel) {
			ModPayloads.VesselSignSyncPayload payload = buildSignSyncPayload();
			for (ServerPlayer player : PlayerLookup.tracking(this)) {
				ServerPlayNetworking.send(player, payload);
			}
		}
	}

	public void setClientSignTexts(List<ModPayloads.VesselSignEntry> entries) {
		signTexts.clear();
		for (ModPayloads.VesselSignEntry e : entries) {
			signTexts.put(e.posKey(), e.lines());
		}
	}

	public String[] getSignText(long posKey) {
		return signTexts.get(posKey);
	}

	private ModPayloads.VesselSyncPayload buildSyncPayload(boolean includePalette) {
		return new ModPayloads.VesselSyncPayload(
			getId(),
			bodyId,
			getX(), getY(), getZ(),
			rotation.x, rotation.y, rotation.z, rotation.w,
			linVel.x, linVel.y, linVel.z,
			angVel.x, angVel.y, angVel.z,
			comLocal.x, comLocal.y, comLocal.z,
			hfOriginX, hfOriginZ, hfSizeX, hfSizeZ,
			heightfield,
			floodFraction,
			interiorWaterY,
			seaLevel,
			isWreck,
			includePalette ? voxels : List.of(),
			compartmentVisuals,
			portalSpills
		);
	}

	public void syncToPlayer(ServerPlayer player) {
		ServerPlayNetworking.send(player, buildSyncPayload(true));
		if (!signTexts.isEmpty()) {
			ServerPlayNetworking.send(player, buildSignSyncPayload());
		}
	}

	public void broadcastSync(boolean includePalette) {
		if (!(level() instanceof ServerLevel)) {
			return;
		}
		var trackers = PlayerLookup.tracking(this);
		if (trackers.isEmpty()) {
			return;
		}
		boolean sendPalette = includePalette || dirtyPalette;
		dirtyPalette = false;
		ModPayloads.VesselSyncPayload payload = buildSyncPayload(sendPalette);
		for (ServerPlayer player : trackers) {
			ServerPlayNetworking.send(player, payload);
		}
	}

	@Override
	public InteractionResult interact(Player player, InteractionHand hand, Vec3 location) {
		if (!(level() instanceof ServerLevel serverLevel)) {
			ItemStack clientHeld = player.getItemInHand(hand);
			if (clientHeld.getItem() instanceof BlockItem
				|| clientHeld.is(Items.LEAD)
				|| clientHeld.is(Items.WATER_BUCKET)
				|| clientHeld.is(Items.BUCKET)
				|| (player.isShiftKeyDown() && (clientHeld.is(ItemTags.AXES) || clientHeld.is(ItemTags.PICKAXES) || clientHeld.isEmpty() || clientHeld.is(Items.SHEARS) || isClientAimingMooringPost(player)))
				|| isClientAimingToolTarget(player, clientHeld)
				|| isClientAimingInteractive(player)) {
				return InteractionResult.SUCCESS;
			}
			return InteractionResult.PASS;
		}

		double reach = player.getAbilities().instabuild ? 5.0 : 4.5;
		ItemStack held = player.getItemInHand(hand);
		if (player.isShiftKeyDown() && (held.is(ItemTags.AXES) || held.is(ItemTags.PICKAXES))) {
			VoxelHit hit = raycastLocalVoxel(player, reach, true);
			if (hit != null && (hit.voxel.flags() & PhysicsHelmBlock.FLAG_HELM) != 0) {
				Integer prevTick = dismantleConfirmTicks.get(player.getUUID());
				if (prevTick != null && (this.tickCount - prevTick) <= 60) {
					dismantleConfirmTicks.remove(player.getUUID());
					dismantleToBarrels(serverLevel, player);
				} else {
					dismantleConfirmTicks.put(player.getUUID(), this.tickCount);
					player.sendOverlayMessage(Component.literal("Click again within 3s to dismantle vessel into barrels"));
				}
				return InteractionResult.CONSUME;
			}
		}

		if (held.is(Items.LEAD)) {
			VoxelHit hit = raycastLocalVoxel(player, reach, true);
			if (hit == null) {
				hit = raycastLocalVoxel(player, reach + 1.5, false);
			}
			if (hit != null) {
				if (player.isShiftKeyDown()
					&& player instanceof ServerPlayer sp
					&& MooringHandler.isLifelineAnchor(Block.stateById(hit.voxel.blockStateId()), hit.voxel.flags())) {
					if (MooringHandler.handleVesselLifelineAttach(
						serverLevel, sp, held, this,
						hit.voxel.lx(), hit.voxel.ly(), hit.voxel.lz()
					)) {
						return InteractionResult.CONSUME;
					}
				}
				if (MooringHandler.handleVesselLeadInteract(
					serverLevel, player, held, this,
					hit.voxel.lx(), hit.voxel.ly(), hit.voxel.lz()
				)) {
					return InteractionResult.CONSUME;
				}
			}
		}

		if (player.isShiftKeyDown() && !held.is(Items.LEAD)) {
			boolean aimingAnchor = false;
			VoxelHit postHit = raycastLocalVoxel(player, reach, true);
			if (postHit == null) {
				postHit = raycastLocalVoxel(player, reach + 1.5, false);
			}
			if (postHit != null && MooringHandler.isLifelineAnchor(Block.stateById(postHit.voxel.blockStateId()), postHit.voxel.flags())) {
				aimingAnchor = true;
			}
			boolean allowUntie = held.isEmpty() || held.is(Items.SHEARS) || aimingAnchor;
			if (allowUntie) {
				PhysicsWorldManager mgr = PhysicsWorldManager.get(serverLevel.getServer());
				if (mgr != null) {
					// Priority 2: detach player's own lifeline first so unclipping never casts off dock moorings.
					// Guard against accidental unclip while holding Sneak to rappel/hang taut.
					if (player instanceof ServerPlayer sp && mgr.isLifelineHangingTaut(sp)) {
						sp.sendOverlayMessage(Component.literal(
							sp.isInWater() ? "Climb out first to unclip lifeline" : "Land first to unclip lifeline"
						));
						return InteractionResult.CONSUME;
					}
					if (mgr.detachLifeline(serverLevel, player.getUUID(), true, "Lifeline unclipped")) {
						serverLevel.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.LEAD_UNTIED, SoundSource.PLAYERS, 0.9f, 1.2f);
						return InteractionResult.CONSUME;
					}
					int removed = mgr.removeTethersForVessel(serverLevel, bodyId);
					if (removed > 0) {
						serverLevel.playSound(null, getX(), getY(), getZ(), SoundEvents.LEAD_UNTIED, SoundSource.PLAYERS, 1.0f, 1.0f);
						if (!player.getAbilities().instabuild) {
							serverLevel.addFreshEntity(new net.minecraft.world.entity.item.ItemEntity(
								serverLevel, player.getX(), player.getY() + 0.5, player.getZ(), new ItemStack(Items.LEAD, removed)
							));
						}
						player.sendOverlayMessage(Component.literal("Untied " + removed + " line(s)"));
						return InteractionResult.CONSUME;
					}
				}
			}
		}

		if (held.is(Items.WATER_BUCKET) || held.is(Items.BUCKET)) {
			VoxelHit cHit = raycastLocalVoxel(player, reach, true);
			if (cHit != null) {
				BlockState cBs = Block.stateById(cHit.voxel.blockStateId());
				if (held.is(Items.WATER_BUCKET) && (cBs.is(Blocks.CAULDRON) || (cBs.is(Blocks.WATER_CAULDRON) && cBs.getValue(net.minecraft.world.level.block.LayeredCauldronBlock.LEVEL) < 3))) {
					BlockState nextBs = Blocks.WATER_CAULDRON.defaultBlockState().setValue(net.minecraft.world.level.block.LayeredCauldronBlock.LEVEL, 3);
					voxels.set(cHit.index, new ModPayloads.VoxelEntry(cHit.voxel.lx(), cHit.voxel.ly(), cHit.voxel.lz(), Block.getId(nextBs), cHit.voxel.flags()));
					serverLevel.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.BUCKET_EMPTY, SoundSource.PLAYERS, 1.0f, 1.0f);
					if (!player.getAbilities().instabuild) {
						player.setItemInHand(hand, ItemUtils.createFilledResult(held, player, new ItemStack(Items.BUCKET)));
					}
					syncRebuildAfterEdit(serverLevel);
					return InteractionResult.CONSUME;
				} else if (held.is(Items.BUCKET) && cBs.is(Blocks.WATER_CAULDRON) && cBs.getValue(net.minecraft.world.level.block.LayeredCauldronBlock.LEVEL) == 3) {
					BlockState nextBs = Blocks.CAULDRON.defaultBlockState();
					voxels.set(cHit.index, new ModPayloads.VoxelEntry(cHit.voxel.lx(), cHit.voxel.ly(), cHit.voxel.lz(), Block.getId(nextBs), cHit.voxel.flags()));
					serverLevel.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.BUCKET_FILL, SoundSource.PLAYERS, 1.0f, 1.0f);
					if (!player.getAbilities().instabuild) {
						player.setItemInHand(hand, ItemUtils.createFilledResult(held, player, new ItemStack(Items.WATER_BUCKET)));
					}
					syncRebuildAfterEdit(serverLevel);
					return InteractionResult.CONSUME;
				}
			}
		}

		if (held.is(Items.BUCKET)) {
			VoxelHit wHit = raycastLocalVoxel(player, reach, false);
			if (wHit != null && Block.stateById(wHit.voxel.blockStateId()).is(Blocks.WATER)) {
				voxels.remove(wHit.index);
				serverLevel.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.BUCKET_FILL, SoundSource.BLOCKS, 1.0f, 1.0f);
				if (!player.getAbilities().instabuild) {
					player.setItemInHand(hand, ItemUtils.createFilledResult(held, player, new ItemStack(Items.WATER_BUCKET)));
				}
				syncRebuildAfterEdit(serverLevel);
				return InteractionResult.CONSUME;
			}
		}
		if (held.is(Items.BUCKET) && floodFraction > 0.01f) {
			PhysicsWorldManager manager = PhysicsWorldManager.get(serverLevel.getServer());
			if (manager != null && manager.bailVessel(bodyId, 1.0f) > 0.01f) {
				serverLevel.playSound(
					null,
					player.getX(), player.getY(), player.getZ(),
					SoundEvents.BUCKET_FILL,
					SoundSource.PLAYERS,
					1.0f,
					1.0f
				);
				if (!player.getAbilities().instabuild) {
					player.setItemInHand(hand, ItemUtils.createFilledResult(held, player, new ItemStack(Items.WATER_BUCKET)));
				}
				player.sendOverlayMessage(Component.literal("Bailed 1 bucket of water"));
				return InteractionResult.CONSUME;
			}
		}

		if (held.is(Items.WATER_BUCKET)) {
			VoxelHit hit = raycastLocalVoxel(player, reach, true);
			if (hit == null) {
				Vec3 eye = player.getEyePosition(1.0f);
				Vec3 dir = player.getViewVector(1.0f);
				Vec3 end = eye.add(dir.scale(reach));
				var waterHit = serverLevel.clip(new net.minecraft.world.level.ClipContext(
					eye, end,
					net.minecraft.world.level.ClipContext.Block.OUTLINE,
					net.minecraft.world.level.ClipContext.Fluid.ANY,
					player
				));
				boolean hitWater = waterHit.getType() == net.minecraft.world.phys.HitResult.Type.BLOCK
					&& serverLevel.getFluidState(waterHit.getBlockPos()).is(net.minecraft.tags.FluidTags.WATER);
				if (!hitWater) {
					PhysicsWorldManager mgr = PhysicsWorldManager.get(serverLevel.getServer());
					if (mgr != null) {
						for (double t = 0.5; t <= reach; t += 0.5) {
							Vec3 p = eye.add(dir.scale(t));
							float waveY = mgr.sampleWaveHeight(p.x, p.z, -999.0f);
							if (waveY > -900.0f && p.y <= waveY + 0.15) {
								hitWater = true;
								break;
							}
						}
					}
				}
				if (hitWater) {
					serverLevel.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.BUCKET_EMPTY, SoundSource.PLAYERS, 1.0f, 1.0f);
					if (!player.getAbilities().instabuild) {
						player.setItemInHand(hand, new ItemStack(Items.BUCKET));
					}
					player.sendOverlayMessage(Component.literal("Emptied bucket overboard"));
					return InteractionResult.CONSUME;
				}
				return InteractionResult.PASS;
			}
			int tnx = hit.voxel.lx() + hit.faceX;
			int tny = hit.voxel.ly() + hit.faceY;
			int tnz = hit.voxel.lz() + hit.faceZ;
			BlockState hitBs = Block.stateById(hit.voxel.blockStateId());
			if (hitBs.hasProperty(BlockStateProperties.WATERLOGGED) && !hitBs.getValue(BlockStateProperties.WATERLOGGED)) {
				BlockState logged = hitBs.setValue(BlockStateProperties.WATERLOGGED, true);
				voxels.set(hit.index, new ModPayloads.VoxelEntry(
					hit.voxel.lx(), hit.voxel.ly(), hit.voxel.lz(),
					Block.getId(logged), PhysicsHelmBlock.flagsFor(logged, hit.voxel.ly(), null)
				));
				serverLevel.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.BUCKET_EMPTY, SoundSource.BLOCKS, 1.0f, 1.0f);
				if (!player.getAbilities().instabuild) {
					player.setItemInHand(hand, ItemUtils.createFilledResult(held, player, new ItemStack(Items.BUCKET)));
				}
				syncRebuildAfterEdit(serverLevel);
				return InteractionResult.CONSUME;
			}
			if (Math.abs(tnx) <= PhysicsHelmBlock.MAX_RADIUS && Math.abs(tny) <= PhysicsHelmBlock.MAX_RADIUS
				&& Math.abs(tnz) <= PhysicsHelmBlock.MAX_RADIUS && voxels.size() < PhysicsHelmBlock.MAX_VOXELS
				&& findVoxelIndex(tnx, tny, tnz) < 0 && isSealedBasinCell(tnx, tny, tnz)) {
				BlockState waterBs = Blocks.WATER.defaultBlockState();
				voxels.add(new ModPayloads.VoxelEntry(
					(short) tnx, (short) tny, (short) tnz,
					Block.getId(waterBs), PhysicsHelmBlock.flagsFor(waterBs, tny, hitBs)
				));
				serverLevel.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.BUCKET_EMPTY, SoundSource.BLOCKS, 1.0f, 1.0f);
				if (!player.getAbilities().instabuild) {
					player.setItemInHand(hand, ItemUtils.createFilledResult(held, player, new ItemStack(Items.BUCKET)));
				}
				syncRebuildAfterEdit(serverLevel);
				return InteractionResult.CONSUME;
			}
			long adjKey = HullPocketHelper.packPos(tnx, tny, tnz);
			if (!dryPockets.dryCells().contains(adjKey)) {
				// Aiming at an exterior face / gunwale: dump the bucket overboard cleanly
				serverLevel.playSound(
					null,
					player.getX(), player.getY(), player.getZ(),
					SoundEvents.BUCKET_EMPTY,
					SoundSource.PLAYERS,
					1.0f,
					1.0f
				);
				if (!player.getAbilities().instabuild) {
					player.setItemInHand(hand, new ItemStack(Items.BUCKET));
				}
				player.sendOverlayMessage(Component.literal("Emptied bucket overboard"));
				return InteractionResult.CONSUME;
			}
			PhysicsWorldManager manager = PhysicsWorldManager.get(serverLevel.getServer());
			if (manager != null && manager.pourVessel(bodyId, 1.0f) > 0.01f) {
				serverLevel.playSound(
					null,
					player.getX(), player.getY(), player.getZ(),
					SoundEvents.BUCKET_EMPTY,
					SoundSource.PLAYERS,
					1.0f,
					1.0f
				);
				if (!player.getAbilities().instabuild) {
					player.setItemInHand(hand, ItemUtils.createFilledResult(held, player, new ItemStack(Items.BUCKET)));
				}
				player.sendOverlayMessage(Component.literal("Poured 1 bucket of water"));
				return InteractionResult.CONSUME;
			}
		}

		boolean allowInteractiveWhileSneaking = !(held.getItem() instanceof BlockItem)
			|| com.mcphy.physics.DeckCollisionHandler.isOnVesselLadder(player);
		if ((!player.isShiftKeyDown() || allowInteractiveWhileSneaking)
			&& !held.is(Items.BUCKET) && !held.is(Items.WATER_BUCKET)) {
			if (held.is(ItemTags.HOES)) {
				VoxelHit hoeHit = raycastLocalVoxel(player, reach, true);
				if (hoeHit != null) {
					BlockState hBs = Block.stateById(hoeHit.voxel.blockStateId());
					BlockState tilled = null;
					if ((hBs.is(Blocks.DIRT) || hBs.is(Blocks.GRASS_BLOCK) || hBs.is(Blocks.DIRT_PATH))
						&& findVoxelIndex(hoeHit.voxel.lx(), hoeHit.voxel.ly() + 1, hoeHit.voxel.lz()) < 0) {
						tilled = Blocks.FARMLAND.defaultBlockState();
					} else if (hBs.is(Blocks.COARSE_DIRT) || hBs.is(Blocks.ROOTED_DIRT)) {
						tilled = Blocks.DIRT.defaultBlockState();
					}
					if (tilled != null) {
						voxels.set(hoeHit.index, new ModPayloads.VoxelEntry(
							hoeHit.voxel.lx(), hoeHit.voxel.ly(), hoeHit.voxel.lz(),
							Block.getId(tilled), PhysicsHelmBlock.flagsFor(tilled, hoeHit.voxel.ly(), null)
						));
						serverLevel.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.HOE_TILL, SoundSource.BLOCKS, 1.0f, 1.0f);
						if (!player.getAbilities().instabuild) {
							held.hurtAndBreak(1, player, hand == InteractionHand.MAIN_HAND ? net.minecraft.world.entity.EquipmentSlot.MAINHAND : net.minecraft.world.entity.EquipmentSlot.OFFHAND);
						}
						syncRebuildAfterEdit(serverLevel);
						return InteractionResult.CONSUME;
					}
				}
			}
			VoxelHit hit = raycastLocalVoxel(player, reach, true);
			if (hit != null) {
				Block hitBlock = Block.stateById(hit.voxel.blockStateId()).getBlock();
				if (hitBlock instanceof AbstractFurnaceBlock) {
					long fKey = HullPocketHelper.packPos(hit.voxel.lx(), hit.voxel.ly(), hit.voxel.lz());
					VesselFurnaceState fState = furnaceStates.computeIfAbsent(fKey, k -> new VesselFurnaceState());
					if (hitBlock instanceof net.minecraft.world.level.block.BlastFurnaceBlock) {
						player.openMenu(new SimpleMenuProvider(
							(id, inv, p) -> new BlastFurnaceMenu(id, inv, fState.container, fState.data),
							Component.translatable("container.blast_furnace")));
					} else if (hitBlock instanceof net.minecraft.world.level.block.SmokerBlock) {
						player.openMenu(new SimpleMenuProvider(
							(id, inv, p) -> new SmokerMenu(id, inv, fState.container, fState.data),
							Component.translatable("container.smoker")));
					} else {
						player.openMenu(new SimpleMenuProvider(
							(id, inv, p) -> new FurnaceMenu(id, inv, fState.container, fState.data),
							Component.translatable("container.furnace")));
					}
					return InteractionResult.CONSUME;
				}
				if (hitBlock instanceof net.minecraft.world.level.block.BrewingStandBlock) {
					long bKey = HullPocketHelper.packPos(hit.voxel.lx(), hit.voxel.ly(), hit.voxel.lz());
					VesselBrewingState bState = brewingStates.computeIfAbsent(bKey, k -> new VesselBrewingState());
					player.openMenu(new SimpleMenuProvider(
						(id, inv, p) -> new net.minecraft.world.inventory.BrewingStandMenu(id, inv, bState.container, bState.data),
						Component.translatable("container.brewing")
					));
					return InteractionResult.CONSUME;
				}
				if (hitBlock instanceof net.minecraft.world.level.block.ChestBlock
					|| hitBlock instanceof net.minecraft.world.level.block.BarrelBlock
					|| hitBlock instanceof net.minecraft.world.level.block.ShulkerBoxBlock) {
					long cKey = HullPocketHelper.packPos(hit.voxel.lx(), hit.voxel.ly(), hit.voxel.lz());
					SimpleContainer container = storageContainers.computeIfAbsent(cKey, k -> new SimpleContainer(27));
					if (hitBlock instanceof net.minecraft.world.level.block.ShulkerBoxBlock) {
						serverLevel.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.SHULKER_BOX_OPEN, SoundSource.BLOCKS, 0.7f, 1.0f);
						player.openMenu(new SimpleMenuProvider(
							(id, inv, p) -> new net.minecraft.world.inventory.ShulkerBoxMenu(id, inv, container),
							Component.translatable("container.shulkerBox")
						));
					} else if (hitBlock instanceof net.minecraft.world.level.block.ChestBlock) {
						BlockState chestState = Block.stateById(hit.voxel.blockStateId());
						if (chestState.hasProperty(net.minecraft.world.level.block.ChestBlock.TYPE)
							&& chestState.getValue(net.minecraft.world.level.block.ChestBlock.TYPE) != net.minecraft.world.level.block.state.properties.ChestType.SINGLE) {
							var cType = chestState.getValue(net.minecraft.world.level.block.ChestBlock.TYPE);
							Direction conn = net.minecraft.world.level.block.ChestBlock.getConnectedDirection(chestState);
							int px = hit.voxel.lx() + conn.getStepX();
							int pz = hit.voxel.lz() + conn.getStepZ();
							int pIdx = findVoxelIndex(px, hit.voxel.ly(), pz);
							if (pIdx >= 0 && Block.stateById(voxels.get(pIdx).blockStateId()).getBlock() == hitBlock) {
								long pKey = HullPocketHelper.packPos(px, hit.voxel.ly(), pz);
								SimpleContainer partner = storageContainers.computeIfAbsent(pKey, k -> new SimpleContainer(27));
								net.minecraft.world.Container doubleInv = (cType == net.minecraft.world.level.block.state.properties.ChestType.RIGHT)
									? new net.minecraft.world.CompoundContainer(container, partner)
									: new net.minecraft.world.CompoundContainer(partner, container);
								serverLevel.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.CHEST_OPEN, SoundSource.BLOCKS, 0.6f, 1.0f);
								player.openMenu(new SimpleMenuProvider(
									(id, inv, p) -> net.minecraft.world.inventory.ChestMenu.sixRows(id, inv, doubleInv),
									Component.translatable("container.chestDouble")
								));
								return InteractionResult.CONSUME;
							}
						}
						serverLevel.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.CHEST_OPEN, SoundSource.BLOCKS, 0.6f, 1.0f);
						player.openMenu(new SimpleMenuProvider(
							(id, inv, p) -> net.minecraft.world.inventory.ChestMenu.threeRows(id, inv, container),
							Component.translatable("container.chest")
						));
					} else {
						boolean isBarrel = hitBlock instanceof net.minecraft.world.level.block.BarrelBlock;
						serverLevel.playSound(
							null, player.getX(), player.getY(), player.getZ(),
							isBarrel ? SoundEvents.BARREL_OPEN : SoundEvents.CHEST_OPEN,
							SoundSource.BLOCKS, 0.6f, 1.0f
						);
						player.openMenu(new SimpleMenuProvider(
							(id, inv, p) -> net.minecraft.world.inventory.ChestMenu.threeRows(id, inv, container),
							Component.translatable(isBarrel ? "container.barrel" : "container.chest")
						));
					}
					return InteractionResult.CONSUME;
				}
				if (hitBlock instanceof CraftingTableBlock) {
					player.openMenu(new SimpleMenuProvider(
						(id, inv, p) -> new CraftingMenu(id, inv, ContainerLevelAccess.create(serverLevel, blockPosition())) {
						@Override
							public boolean stillValid(Player pl) {
								return !PhysicsVesselEntity.this.isRemoved() && pl.distanceToSqr(PhysicsVesselEntity.this) <= 64.0;
							}
						}, Component.translatable("container.crafting")));
					return InteractionResult.CONSUME;
				}
				if (hitBlock instanceof net.minecraft.world.level.block.AnvilBlock) {
					player.openMenu(new SimpleMenuProvider(
						(id, inv, p) -> new net.minecraft.world.inventory.AnvilMenu(id, inv, ContainerLevelAccess.create(serverLevel, blockPosition())) {
						@Override
							public boolean stillValid(Player pl) {
								return !PhysicsVesselEntity.this.isRemoved() && pl.distanceToSqr(PhysicsVesselEntity.this) <= 64.0;
							}
						}, Component.translatable("container.repair")));
					return InteractionResult.CONSUME;
				}
				if (hitBlock instanceof net.minecraft.world.level.block.StonecutterBlock) {
					player.openMenu(new SimpleMenuProvider(
						(id, inv, p) -> new net.minecraft.world.inventory.StonecutterMenu(id, inv, ContainerLevelAccess.create(serverLevel, blockPosition())) {
						@Override
							public boolean stillValid(Player pl) {
								return !PhysicsVesselEntity.this.isRemoved() && pl.distanceToSqr(PhysicsVesselEntity.this) <= 64.0;
							}
						}, Component.translatable("container.stonecutter")));
					return InteractionResult.CONSUME;
				}
				if (hitBlock instanceof net.minecraft.world.level.block.LoomBlock) {
					player.openMenu(new SimpleMenuProvider(
						(id, inv, p) -> new net.minecraft.world.inventory.LoomMenu(id, inv, ContainerLevelAccess.create(serverLevel, blockPosition())) {
						@Override
							public boolean stillValid(Player pl) {
								return !PhysicsVesselEntity.this.isRemoved() && pl.distanceToSqr(PhysicsVesselEntity.this) <= 64.0;
							}
						}, Component.translatable("container.loom")));
					return InteractionResult.CONSUME;
				}
				if (hitBlock instanceof net.minecraft.world.level.block.CartographyTableBlock) {
					player.openMenu(new SimpleMenuProvider(
						(id, inv, p) -> new net.minecraft.world.inventory.CartographyTableMenu(id, inv, ContainerLevelAccess.create(serverLevel, blockPosition())) {
						@Override
							public boolean stillValid(Player pl) {
								return !PhysicsVesselEntity.this.isRemoved() && pl.distanceToSqr(PhysicsVesselEntity.this) <= 64.0;
							}
						}, Component.translatable("container.cartography_table")));
					return InteractionResult.CONSUME;
				}
				if (hitBlock instanceof net.minecraft.world.level.block.EnderChestBlock) {
					serverLevel.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.ENDER_CHEST_OPEN, SoundSource.BLOCKS, 0.6f, 1.0f);
					player.openMenu(new SimpleMenuProvider(
						(id, inv, p) -> net.minecraft.world.inventory.ChestMenu.threeRows(id, inv, player.getEnderChestInventory()),
						Component.translatable("container.enderchest")
					));
					return InteractionResult.CONSUME;
				}
				if (hitBlock instanceof net.minecraft.world.level.block.HopperBlock) {
					long cKey = HullPocketHelper.packPos(hit.voxel.lx(), hit.voxel.ly(), hit.voxel.lz());
					SimpleContainer container = storageContainers.computeIfAbsent(cKey, k -> new SimpleContainer(5));
					player.openMenu(new SimpleMenuProvider(
						(id, inv, p) -> new net.minecraft.world.inventory.HopperMenu(id, inv, container),
						Component.translatable("container.hopper")
					));
					return InteractionResult.CONSUME;
				}
				if (hitBlock instanceof net.minecraft.world.level.block.DispenserBlock) {
					long cKey = HullPocketHelper.packPos(hit.voxel.lx(), hit.voxel.ly(), hit.voxel.lz());
					SimpleContainer container = storageContainers.computeIfAbsent(cKey, k -> new SimpleContainer(9));
					boolean isDropper = hitBlock instanceof net.minecraft.world.level.block.DropperBlock;
					player.openMenu(new SimpleMenuProvider(
						(id, inv, p) -> new net.minecraft.world.inventory.DispenserMenu(id, inv, container),
						Component.translatable(isDropper ? "container.dropper" : "container.dispenser")
					));
					return InteractionResult.CONSUME;
				}
				if (hitBlock instanceof net.minecraft.world.level.block.GrindstoneBlock) {
					player.openMenu(new SimpleMenuProvider(
						(id, inv, p) -> new net.minecraft.world.inventory.GrindstoneMenu(id, inv, ContainerLevelAccess.create(serverLevel, blockPosition())) {
						@Override
							public boolean stillValid(Player pl) {
								return !PhysicsVesselEntity.this.isRemoved() && pl.distanceToSqr(PhysicsVesselEntity.this) <= 64.0;
							}
						}, Component.translatable("container.grindstone_title")));
					return InteractionResult.CONSUME;
				}
				if (hitBlock instanceof net.minecraft.world.level.block.SmithingTableBlock) {
					player.openMenu(new SimpleMenuProvider(
						(id, inv, p) -> new net.minecraft.world.inventory.SmithingMenu(id, inv, ContainerLevelAccess.create(serverLevel, blockPosition())) {
						@Override
							public boolean stillValid(Player pl) {
								return !PhysicsVesselEntity.this.isRemoved() && pl.distanceToSqr(PhysicsVesselEntity.this) <= 64.0;
							}
						}, Component.translatable("container.upgrade")));
					return InteractionResult.CONSUME;
				}
				if (hitBlock instanceof net.minecraft.world.level.block.EnchantingTableBlock) {
					player.openMenu(new SimpleMenuProvider(
						(id, inv, p) -> new net.minecraft.world.inventory.EnchantmentMenu(id, inv, ContainerLevelAccess.create(serverLevel, blockPosition())) {
						@Override
							public boolean stillValid(Player pl) {
								return !PhysicsVesselEntity.this.isRemoved() && pl.distanceToSqr(PhysicsVesselEntity.this) <= 64.0;
							}
						}, Component.translatable("container.enchant")));
					return InteractionResult.CONSUME;
				}
				if (toggleInteractiveVoxel(serverLevel, player, hit)) {
					return InteractionResult.CONSUME;
				}
			}
		}

		if (held.getItem() instanceof BlockItem blockItem) {
			boolean allowHitClimbable = blockItem.getBlock().defaultBlockState().is(net.minecraft.tags.BlockTags.CLIMBABLE)
				|| blockItem.getBlock() instanceof TrapDoorBlock;
			VoxelHit hit = raycastLocalVoxel(player, reach, !allowHitClimbable);
			if (hit == null) {
				return InteractionResult.PASS;
			}
			int nx = hit.voxel.lx() + hit.faceX;
			int ny = hit.voxel.ly() + hit.faceY;
			int nz = hit.voxel.lz() + hit.faceZ;

			if (Math.abs(nx) > PhysicsHelmBlock.MAX_RADIUS
				|| Math.abs(ny) > PhysicsHelmBlock.MAX_RADIUS
				|| Math.abs(nz) > PhysicsHelmBlock.MAX_RADIUS
				|| voxels.size() >= PhysicsHelmBlock.MAX_VOXELS) {
				player.sendOverlayMessage(Component.literal("Vessel size limit reached"));
				return InteractionResult.FAIL;
			}

			BlockState hitState = Block.stateById(hit.voxel.blockStateId());
			if (blockItem.getBlock() instanceof net.minecraft.world.level.block.SlabBlock slabBlk
				&& hitState.getBlock() == slabBlk
				&& hitState.hasProperty(net.minecraft.world.level.block.SlabBlock.TYPE)) {
				var curType = hitState.getValue(net.minecraft.world.level.block.SlabBlock.TYPE);
				if ((curType == net.minecraft.world.level.block.state.properties.SlabType.BOTTOM && hit.faceY > 0)
					|| (curType == net.minecraft.world.level.block.state.properties.SlabType.TOP && hit.faceY < 0)) {
					BlockState dbl = hitState.setValue(
						net.minecraft.world.level.block.SlabBlock.TYPE,
						net.minecraft.world.level.block.state.properties.SlabType.DOUBLE
					);
					voxels.set(hit.index, new ModPayloads.VoxelEntry(
						hit.voxel.lx(), hit.voxel.ly(), hit.voxel.lz(),
						Block.getId(dbl), hit.voxel.flags()
					));
					if (!player.getAbilities().instabuild) {
						held.shrink(1);
					}
					syncRebuildAfterEdit(serverLevel);
					return InteractionResult.CONSUME;
				}
			}

			int replaceWaterIdx = -1;
			for (int vi = 0; vi < voxels.size(); vi++) {
				ModPayloads.VoxelEntry v = voxels.get(vi);
				if (v.lx() == nx && v.ly() == ny && v.lz() == nz) {
					if (Block.stateById(v.blockStateId()).is(Blocks.WATER)) {
						replaceWaterIdx = vi;
						break;
					}
					return InteractionResult.FAIL;
				}
			}

			int belowIdx = -1;
			BlockState belowState = null;
			for (int vi = 0; vi < voxels.size(); vi++) {
				ModPayloads.VoxelEntry v = voxels.get(vi);
				if (v.lx() == nx && v.ly() == ny - 1 && v.lz() == nz) {
					belowIdx = vi;
					belowState = Block.stateById(v.blockStateId());
					break;
				}
			}

			BlockState newState = blockItem.getBlock().defaultBlockState();
			if (newState.getBlock() instanceof net.minecraft.world.level.block.CropBlock
				|| newState.getBlock() instanceof net.minecraft.world.level.block.StemBlock
				|| newState.getBlock() instanceof net.minecraft.world.level.block.PitcherCropBlock) {
				if (belowState == null || !belowState.is(Blocks.FARMLAND)) {
					return InteractionResult.FAIL;
				}
			} else if (newState.is(Blocks.SUGAR_CANE)) {
				if (belowState == null) {
					return InteractionResult.FAIL;
				}
				if (!belowState.is(Blocks.SUGAR_CANE)) {
					boolean validSoil = belowState.is(net.minecraft.tags.BlockTags.DIRT) || belowState.is(net.minecraft.tags.BlockTags.SAND);
					if (!validSoil || !hasAdjacentWaterVoxel(nx, ny - 1, nz)) {
						return InteractionResult.FAIL;
					}
				}
			}
			if (replaceWaterIdx >= 0) {
				voxels.remove(replaceWaterIdx);
				if (belowIdx > replaceWaterIdx) {
					belowIdx--;
				}
			}
			if (belowIdx >= 0 && belowState != null && belowState.is(Blocks.FARMLAND)
				&& !(newState.getBlock() instanceof net.minecraft.world.level.block.CropBlock)
				&& !(newState.getBlock() instanceof net.minecraft.world.level.block.StemBlock)
				&& !(newState.getBlock() instanceof net.minecraft.world.level.block.PitcherCropBlock)
				&& !newState.is(Blocks.SUGAR_CANE)
				&& (PhysicsHelmBlock.flagsFor(newState, ny, belowState) & PhysicsHelmBlock.FLAG_SOLID) != 0) {
				ModPayloads.VoxelEntry bv = voxels.get(belowIdx);
				BlockState dirt = Blocks.DIRT.defaultBlockState();
				voxels.set(belowIdx, new ModPayloads.VoxelEntry(bv.lx(), bv.ly(), bv.lz(), Block.getId(dirt), PhysicsHelmBlock.flagsFor(dirt, bv.ly(), null)));
			}
			Direction hitDir = hitFaceDirection(hit.faceX, hit.faceY, hit.faceZ);
			Direction localHoriz = localPlayerFacing(player);
			float hitFracY = hit.hitY - (hit.voxel.ly() - 0.5f);
			boolean topHalf = hit.faceY < 0 || (hit.faceY == 0 && hitFracY > 0.5f);

			if (newState.getBlock() instanceof net.minecraft.world.level.block.StandingSignBlock standing) {
				if (hit.faceY == 0) {
					var wt = standing.type();
					for (Block b : net.minecraft.core.registries.BuiltInRegistries.BLOCK) {
						if (b instanceof net.minecraft.world.level.block.WallSignBlock ws && ws.type() == wt) {
							newState = ws.defaultBlockState().setValue(
								net.minecraft.world.level.block.WallSignBlock.FACING,
								hitDir.getAxis().isHorizontal() ? hitDir : localHoriz.getOpposite()
							);
							break;
						}
					}
				} else if (newState.hasProperty(net.minecraft.world.level.block.StandingSignBlock.ROTATION)) {
					float localYaw = localPlayerYawDeg(player);
					int rot16 = net.minecraft.util.Mth.floor((double) ((180.0f + localYaw) * 16.0f / 360.0f) + 0.5) & 15;
					newState = newState.setValue(net.minecraft.world.level.block.StandingSignBlock.ROTATION, rot16);
				}
			} else if (held.getItem() instanceof net.minecraft.world.item.BannerItem bannerItem) {
				if (hit.faceY == 0) {
					for (Block b : net.minecraft.core.registries.BuiltInRegistries.BLOCK) {
						if (b instanceof net.minecraft.world.level.block.WallBannerBlock wb && wb.getColor() == bannerItem.getColor()) {
							newState = wb.defaultBlockState();
							if (newState.hasProperty(BlockStateProperties.HORIZONTAL_FACING)) {
								newState = newState.setValue(BlockStateProperties.HORIZONTAL_FACING, hitDir.getAxis().isHorizontal() ? hitDir : localHoriz.getOpposite());
							}
							break;
						}
					}
				} else if (newState.hasProperty(net.minecraft.world.level.block.BannerBlock.ROTATION)) {
					float localYaw = localPlayerYawDeg(player);
					int rot16 = net.minecraft.util.Mth.floor((double) ((180.0f + localYaw) * 16.0f / 360.0f) + 0.5) & 15;
					newState = newState.setValue(net.minecraft.world.level.block.BannerBlock.ROTATION, rot16);
				}
			} else if (newState.getBlock() instanceof net.minecraft.world.level.block.StairBlock) {
				newState = newState
					.setValue(net.minecraft.world.level.block.StairBlock.FACING, localHoriz)
					.setValue(net.minecraft.world.level.block.StairBlock.HALF, topHalf ? net.minecraft.world.level.block.state.properties.Half.TOP : net.minecraft.world.level.block.state.properties.Half.BOTTOM);
			} else if (newState.getBlock() instanceof net.minecraft.world.level.block.SlabBlock) {
				newState = newState.setValue(
					net.minecraft.world.level.block.SlabBlock.TYPE,
					topHalf ? net.minecraft.world.level.block.state.properties.SlabType.TOP : net.minecraft.world.level.block.state.properties.SlabType.BOTTOM
				);
			} else if (newState.getBlock() instanceof TrapDoorBlock) {
				newState = newState
					.setValue(TrapDoorBlock.FACING, localHoriz.getOpposite())
					.setValue(TrapDoorBlock.HALF, topHalf ? net.minecraft.world.level.block.state.properties.Half.TOP : net.minecraft.world.level.block.state.properties.Half.BOTTOM);
			} else if (newState.getBlock() instanceof net.minecraft.world.level.block.RotatedPillarBlock) {
				newState = newState.setValue(net.minecraft.world.level.block.RotatedPillarBlock.AXIS, hitDir.getAxis());
			} else if (newState.getBlock() instanceof net.minecraft.world.level.block.LanternBlock
				&& (hit.faceY < 0 || (hit.faceY == 0 && belowState == null))) {
				newState = newState.setValue(net.minecraft.world.level.block.LanternBlock.HANGING, true);
			} else if (hit.faceY == 0 && newState.getBlock() instanceof net.minecraft.world.level.block.BaseTorchBlock) {
				BlockState wallTorchState = newState;
				if (newState.is(Blocks.TORCH)) {
					wallTorchState = Blocks.WALL_TORCH.defaultBlockState();
				} else if (newState.is(Blocks.REDSTONE_TORCH)) {
					wallTorchState = Blocks.REDSTONE_WALL_TORCH.defaultBlockState();
				} else if (newState.is(Blocks.SOUL_TORCH)) {
					wallTorchState = Blocks.SOUL_WALL_TORCH.defaultBlockState();
				}
				if (wallTorchState.hasProperty(WallTorchBlock.FACING)) {
					wallTorchState = wallTorchState.setValue(WallTorchBlock.FACING, hitDir.getAxis().isHorizontal() ? hitDir : localHoriz.getOpposite());
				}
				newState = wallTorchState;
			} else if (newState.getBlock() instanceof FaceAttachedHorizontalDirectionalBlock) {
				AttachFace attachFace = hit.faceY > 0
					? AttachFace.FLOOR
					: (hit.faceY < 0 ? AttachFace.CEILING : AttachFace.WALL);
				Direction horiz = hitDir.getAxis().isHorizontal() ? hitDir : localHoriz;
				if (newState.hasProperty(BlockStateProperties.ATTACH_FACE)) {
					newState = newState.setValue(BlockStateProperties.ATTACH_FACE, attachFace);
				}
				if (newState.hasProperty(BlockStateProperties.HORIZONTAL_FACING)) {
					newState = newState.setValue(BlockStateProperties.HORIZONTAL_FACING, horiz);
				}
			} else if (newState.getBlock() instanceof net.minecraft.world.level.block.DoorBlock) {
				if (Math.abs(ny + 1) > PhysicsHelmBlock.MAX_RADIUS
					|| voxels.size() + 1 >= PhysicsHelmBlock.MAX_VOXELS
					|| findVoxelIndex(nx, ny + 1, nz) >= 0) {
					player.sendOverlayMessage(Component.literal("Not enough space for door"));
					return InteractionResult.FAIL;
				}
				newState = newState
					.setValue(net.minecraft.world.level.block.DoorBlock.FACING, localHoriz)
					.setValue(net.minecraft.world.level.block.DoorBlock.HALF, net.minecraft.world.level.block.state.properties.DoubleBlockHalf.LOWER)
					.setValue(net.minecraft.world.level.block.DoorBlock.OPEN, false);
			} else if (newState.getBlock() instanceof net.minecraft.world.level.block.BedBlock) {
				int hx = nx + localHoriz.getStepX();
				int hz = nz + localHoriz.getStepZ();
				if (Math.abs(hx) > PhysicsHelmBlock.MAX_RADIUS
					|| Math.abs(hz) > PhysicsHelmBlock.MAX_RADIUS
					|| voxels.size() + 1 >= PhysicsHelmBlock.MAX_VOXELS
					|| findVoxelIndex(hx, ny, hz) >= 0) {
					player.sendOverlayMessage(Component.literal("Not enough space for bed"));
					return InteractionResult.FAIL;
				}
				newState = newState
					.setValue(net.minecraft.world.level.block.BedBlock.FACING, localHoriz)
					.setValue(net.minecraft.world.level.block.BedBlock.PART, net.minecraft.world.level.block.state.properties.BedPart.FOOT)
					.setValue(net.minecraft.world.level.block.BedBlock.OCCUPIED, false);
			} else if (newState.getBlock() instanceof net.minecraft.world.level.block.LadderBlock) {
				Direction horiz = hitDir.getAxis().isHorizontal() ? hitDir : localHoriz.getOpposite();
				newState = newState.setValue(BlockStateProperties.HORIZONTAL_FACING, horiz);
			} else if (newState.hasProperty(BlockStateProperties.FACING)) {
				newState = newState.setValue(BlockStateProperties.FACING, hitDir);
			} else if (newState.getBlock() instanceof net.minecraft.world.level.block.ChestBlock chestBlk) {
				Direction cFacing = localHoriz.getOpposite();
				var cType = net.minecraft.world.level.block.state.properties.ChestType.SINGLE;
				if (!player.isShiftKeyDown()) {
					BlockState clickedState = Block.stateById(hit.voxel.blockStateId());
					if (clickedState.getBlock() == chestBlk
						&& hitDir.getAxis().isHorizontal()
						&& clickedState.getValue(net.minecraft.world.level.block.ChestBlock.TYPE) == net.minecraft.world.level.block.state.properties.ChestType.SINGLE) {
						Direction hitFacing = clickedState.getValue(net.minecraft.world.level.block.ChestBlock.FACING);
						if (hitDir.getAxis() != hitFacing.getAxis()) {
							cFacing = hitFacing;
						}
					}
					Direction cwDir = cFacing.getClockWise();
					Direction ccwDir = cFacing.getCounterClockWise();
					int cwIdx = findVoxelIndex(nx + cwDir.getStepX(), ny, nz + cwDir.getStepZ());
					int ccwIdx = findVoxelIndex(nx + ccwDir.getStepX(), ny, nz + ccwDir.getStepZ());
					if (cwIdx >= 0) {
						ModPayloads.VoxelEntry nV = voxels.get(cwIdx);
						BlockState nBs = Block.stateById(nV.blockStateId());
						if (nBs.getBlock() == chestBlk
							&& nBs.getValue(net.minecraft.world.level.block.ChestBlock.FACING) == cFacing
							&& nBs.getValue(net.minecraft.world.level.block.ChestBlock.TYPE) == net.minecraft.world.level.block.state.properties.ChestType.SINGLE) {
							cType = net.minecraft.world.level.block.state.properties.ChestType.LEFT;
							BlockState paired = nBs.setValue(net.minecraft.world.level.block.ChestBlock.TYPE, net.minecraft.world.level.block.state.properties.ChestType.RIGHT);
							voxels.set(cwIdx, new ModPayloads.VoxelEntry(nV.lx(), nV.ly(), nV.lz(), Block.getId(paired), nV.flags()));
						}
					}
					if (cType == net.minecraft.world.level.block.state.properties.ChestType.SINGLE && ccwIdx >= 0) {
						ModPayloads.VoxelEntry nV = voxels.get(ccwIdx);
						BlockState nBs = Block.stateById(nV.blockStateId());
						if (nBs.getBlock() == chestBlk
							&& nBs.getValue(net.minecraft.world.level.block.ChestBlock.FACING) == cFacing
							&& nBs.getValue(net.minecraft.world.level.block.ChestBlock.TYPE) == net.minecraft.world.level.block.state.properties.ChestType.SINGLE) {
							cType = net.minecraft.world.level.block.state.properties.ChestType.RIGHT;
							BlockState paired = nBs.setValue(net.minecraft.world.level.block.ChestBlock.TYPE, net.minecraft.world.level.block.state.properties.ChestType.LEFT);
							voxels.set(ccwIdx, new ModPayloads.VoxelEntry(nV.lx(), nV.ly(), nV.lz(), Block.getId(paired), nV.flags()));
						}
					}
				}
				newState = newState
					.setValue(net.minecraft.world.level.block.ChestBlock.FACING, cFacing)
					.setValue(net.minecraft.world.level.block.ChestBlock.TYPE, cType);
			} else if (newState.hasProperty(BlockStateProperties.HORIZONTAL_FACING)) {
				newState = newState.setValue(BlockStateProperties.HORIZONTAL_FACING, localHoriz.getOpposite());
			}
			int flags = PhysicsHelmBlock.flagsFor(newState, ny, belowState);
			if (newState.is(net.minecraft.world.level.block.Blocks.REDSTONE_WIRE)) {
				int attach = 0;
				if (hit.faceY < 0) attach = 1;
				else if (hit.faceZ < 0) attach = 2;
				else if (hit.faceZ > 0) attach = 3;
				else if (hit.faceX < 0) attach = 4;
				else if (hit.faceX > 0) attach = 5;
				flags |= (attach & 0x7) << PhysicsHelmBlock.WIRE_ATTACH_SHIFT;
			}
			if (newState.is(Blocks.SPONGE) && floodFraction > 0.01f && dryPockets.dryCells().contains(HullPocketHelper.packPos(nx, ny, nz))) {
				PhysicsWorldManager manager = PhysicsWorldManager.get(serverLevel.getServer());
				if (manager != null && manager.bailVessel(bodyId, 16.0f) > 0.01f) {
					newState = Blocks.WET_SPONGE.defaultBlockState();
					serverLevel.playSound(
						null,
						player.getX(), player.getY(), player.getZ(),
						SoundEvents.SPONGE_ABSORB,
						SoundSource.BLOCKS,
						1.0f,
						1.0f
					);
				}
			}

			voxels.add(new ModPayloads.VoxelEntry(
				(short) nx,
				(short) ny,
				(short) nz,
				Block.getId(newState),
				flags
			));
			if (!warnedSizeLimit && (voxels.size() >= (PhysicsHelmBlock.MAX_VOXELS * 9) / 10
				|| Math.abs(nx) >= PhysicsHelmBlock.MAX_RADIUS - 2
				|| Math.abs(ny) >= PhysicsHelmBlock.MAX_RADIUS - 2
				|| Math.abs(nz) >= PhysicsHelmBlock.MAX_RADIUS - 2)) {
				warnedSizeLimit = true;
				player.sendOverlayMessage(Component.literal(
					"Approaching vessel size limit (" + voxels.size() + "/" + PhysicsHelmBlock.MAX_VOXELS + " blocks)"
				));
			}

			if (newState.getBlock() instanceof net.minecraft.world.level.block.DoorBlock) {
				BlockState upper = newState.setValue(
					net.minecraft.world.level.block.DoorBlock.HALF,
					net.minecraft.world.level.block.state.properties.DoubleBlockHalf.UPPER
				);
				voxels.add(new ModPayloads.VoxelEntry(
					(short) nx,
					(short) (ny + 1),
					(short) nz,
					Block.getId(upper),
					PhysicsHelmBlock.flagsFor(upper, ny + 1, newState)
				));
			} else if (newState.getBlock() instanceof net.minecraft.world.level.block.BedBlock) {
				Direction bedFacing = newState.getValue(net.minecraft.world.level.block.BedBlock.FACING);
				BlockState head = newState.setValue(
					net.minecraft.world.level.block.BedBlock.PART,
					net.minecraft.world.level.block.state.properties.BedPart.HEAD
				);
				voxels.add(new ModPayloads.VoxelEntry(
					(short) (nx + bedFacing.getStepX()),
					(short) ny,
					(short) (nz + bedFacing.getStepZ()),
					Block.getId(head),
					PhysicsHelmBlock.flagsFor(head, ny, belowState)
				));
			}

			if (!player.getAbilities().instabuild) {
				held.shrink(1);
			}

			syncRebuildAfterEdit(serverLevel);
			if (newState.getBlock() instanceof net.minecraft.world.level.block.SignBlock && player instanceof ServerPlayer sp) {
				long sKey = HullPocketHelper.packPos(nx, ny, nz);
				String[] cur = signTexts.getOrDefault(sKey, new String[]{"", "", "", ""});
				ServerPlayNetworking.send(sp, new ModPayloads.VesselSignOpenPayload(getId(), sKey, cur));
			}
			return InteractionResult.CONSUME;
		}

		return InteractionResult.PASS;
	}

	private boolean toggleInteractiveVoxel(ServerLevel level, Player player, VoxelHit hit) {
		ModPayloads.VoxelEntry entry = hit.voxel;
		BlockState bs = Block.stateById(entry.blockStateId());
		int flags = entry.flags();
		boolean changed = false;

		if (bs.getBlock() instanceof com.mcphy.block.WinchSwitchBlock) {
			com.mcphy.block.WinchSwitchBlock.WinchMode next = bs.getValue(com.mcphy.block.WinchSwitchBlock.MODE).next();
			bs = bs.setValue(com.mcphy.block.WinchSwitchBlock.MODE, next);
			flags = (next == com.mcphy.block.WinchSwitchBlock.WinchMode.REEL)
				? (flags | PhysicsHelmBlock.FLAG_POWER_ACTIVE)
				: (flags & ~PhysicsHelmBlock.FLAG_POWER_ACTIVE);
			level.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.LEVER_CLICK, SoundSource.BLOCKS, 0.8f, next.pitch());
			boolean hasLitFurnace = hasAdjacentVesselLitFurnace(entry.lx(), entry.ly(), entry.lz());
			PhysicsWorldManager winchMgr = PhysicsWorldManager.get(level.getServer());
			int winched = winchMgr != null
				? winchMgr.setVesselBlockWinchControl(bodyId, entry.lx(), entry.ly(), entry.lz(), next, 0, hasLitFurnace)
				: 0;
			String suffix = winched > 0 ? " (" + winched + " line(s)" + (hasLitFurnace ? ", OVERDRIVE" : "") + ")" : "";
			player.sendOverlayMessage(Component.literal("Winch: " + next.label() + suffix));
			changed = true;
		} else if (bs.getBlock() instanceof LeverBlock) {
			boolean next = !bs.getValue(LeverBlock.POWERED);
			bs = bs.setValue(LeverBlock.POWERED, next);
			flags = next ? (flags | PhysicsHelmBlock.FLAG_POWER_ACTIVE) : (flags & ~PhysicsHelmBlock.FLAG_POWER_ACTIVE);
			level.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.LEVER_CLICK, SoundSource.BLOCKS, 0.8f, next ? 0.6f : 0.5f);
			PhysicsWorldManager winchMgr = PhysicsWorldManager.get(level.getServer());
			int winched = winchMgr != null ? winchMgr.setVesselBlockWinchState(bodyId, entry.lx(), entry.ly(), entry.lz(), next) : 0;
			if (winched > 0) {
				player.sendOverlayMessage(Component.literal(
					(next ? "Winch ON — reeling " : "Winch OFF — releasing ") + winched + " line(s)"
				));
			} else {
				player.sendOverlayMessage(Component.literal("Thruster Circuit: " + (next ? "ON" : "OFF")));
			}
			changed = true;
		} else if (bs.getBlock() instanceof ButtonBlock) {
			bs = bs.setValue(ButtonBlock.POWERED, true);
			flags |= PhysicsHelmBlock.FLAG_POWER_ACTIVE;
			long bKey = HullPocketHelper.packPos(entry.lx(), entry.ly(), entry.lz());
			buttonTimers.put(bKey, 20);
			level.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.STONE_BUTTON_CLICK_ON, SoundSource.BLOCKS, 0.8f, 1.0f);
			player.sendOverlayMessage(Component.literal("Pulse Thruster Fired"));
			changed = true;
		} else if (bs.getBlock() instanceof LecternBlock) {
			int curDial = (flags >> 16) & 0xF;
			int nextDial = (curDial + 1) % 16;
			flags = (flags & ~(0xF << 16)) | ((nextDial & 0xF) << 16);
			if (bs.hasProperty(LecternBlock.POWERED)) {
				bs = bs.setValue(LecternBlock.POWERED, nextDial > 0);
			}
			level.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.BOOK_PAGE_TURN, SoundSource.BLOCKS, 0.8f, 0.9f + nextDial * 0.02f);
			player.sendOverlayMessage(Component.literal("Telegraph Power: " + nextDial + " / 15"));
			changed = true;
		} else if (bs.getBlock() instanceof TrapDoorBlock) {
			boolean nextOpen = !bs.getValue(TrapDoorBlock.OPEN);
			bs = bs.setValue(TrapDoorBlock.OPEN, nextOpen);
			flags |= PhysicsHelmBlock.FLAG_PORTAL;
			if (nextOpen) {
				flags &= ~PhysicsHelmBlock.FLAG_SOLID;
			} else {
				flags |= PhysicsHelmBlock.FLAG_SOLID;
			}
			level.playSound(
				null, player.getX(), player.getY(), player.getZ(),
				nextOpen ? SoundEvents.WOODEN_TRAPDOOR_OPEN : SoundEvents.WOODEN_TRAPDOOR_CLOSE,
				SoundSource.BLOCKS, 0.8f, 1.0f
			);
			changed = true;
		} else if (bs.getBlock() instanceof net.minecraft.world.level.block.DoorBlock) {
			boolean nextOpen = !bs.getValue(net.minecraft.world.level.block.DoorBlock.OPEN);
			bs = bs.setValue(net.minecraft.world.level.block.DoorBlock.OPEN, nextOpen);
			flags |= PhysicsHelmBlock.FLAG_PORTAL;
			if (nextOpen) {
				flags &= ~PhysicsHelmBlock.FLAG_SOLID;
			} else {
				flags |= PhysicsHelmBlock.FLAG_SOLID;
			}
			int otherY = entry.ly() + (bs.getValue(net.minecraft.world.level.block.DoorBlock.HALF) == net.minecraft.world.level.block.state.properties.DoubleBlockHalf.LOWER ? 1 : -1);
			int otherIdx = findVoxelIndex(entry.lx(), otherY, entry.lz());
			if (otherIdx >= 0) {
				ModPayloads.VoxelEntry other = voxels.get(otherIdx);
				BlockState otherBs = Block.stateById(other.blockStateId());
				if (otherBs.getBlock() instanceof net.minecraft.world.level.block.DoorBlock) {
					otherBs = otherBs.setValue(net.minecraft.world.level.block.DoorBlock.OPEN, nextOpen);
					int otherFlags = (nextOpen ? (other.flags() & ~PhysicsHelmBlock.FLAG_SOLID) : (other.flags() | PhysicsHelmBlock.FLAG_SOLID)) | PhysicsHelmBlock.FLAG_PORTAL;
					voxels.set(otherIdx, new ModPayloads.VoxelEntry(other.lx(), other.ly(), other.lz(), Block.getId(otherBs), otherFlags));
				}
			}
			level.playSound(
				null, player.getX(), player.getY(), player.getZ(),
				nextOpen ? SoundEvents.WOODEN_DOOR_OPEN : SoundEvents.WOODEN_DOOR_CLOSE,
				SoundSource.BLOCKS, 0.8f, 1.0f
			);
			changed = true;
		} else if (bs.getBlock() instanceof net.minecraft.world.level.block.BedBlock) {
			Direction bedFacing = bs.getValue(net.minecraft.world.level.block.BedBlock.FACING);
			var bedPart = bs.getValue(net.minecraft.world.level.block.BedBlock.PART);
			short headLx = entry.lx();
			short headLy = entry.ly();
			short headLz = entry.lz();
			if (bedPart == net.minecraft.world.level.block.state.properties.BedPart.FOOT) {
				headLx = (short) (headLx + bedFacing.getStepX());
				headLy = (short) (headLy + bedFacing.getStepY());
				headLz = (short) (headLz + bedFacing.getStepZ());
			}
			PhysicsWorldManager mgr = PhysicsWorldManager.get(level.getServer());
			boolean respawnChanged = false;
			if (mgr != null && player instanceof ServerPlayer sp) {
				boolean hadVanillaRespawn = sp.getRespawnConfig() != null;
				if (hadVanillaRespawn) {
					sp.setRespawnPosition(null, false);
				}
				respawnChanged = mgr.setVesselRespawn(sp.getUUID(), this, headLx, headLy, headLz) || hadVanillaRespawn;
				if (respawnChanged) {
					sp.sendSystemMessage(Component.translatable("block.minecraft.set_spawn"));
				}
			}
			if (!level.isDarkOutside() && !level.isThundering()) {
				if (!respawnChanged) {
					player.sendOverlayMessage(Component.translatable("block.minecraft.bed.no_sleep"));
				}
			} else if (player instanceof ServerPlayer sp && level instanceof ServerLevel sl) {
				if (!sp.isSleeping()) {
					Vec3 headWorld = com.mcphy.physics.DeckCollisionHandler.startVesselSleep(
						sp, this, headLx, headLy, headLz, bedFacing
					);
					sp.startSleeping(BlockPos.containing(headWorld));
					sl.updateSleepingPlayerList();
				}
			}
			return true;
		} else if (bs.getBlock() instanceof FenceGateBlock) {
			int curRudder = (flags >> 8) & 0x3;
			int nextRudder = (curRudder + 1) % 3;
			flags = (flags & ~(0x3 << 8)) | (nextRudder << 8);
			if (bs.hasProperty(FenceGateBlock.OPEN)) {
				bs = bs.setValue(FenceGateBlock.OPEN, nextRudder != 0);
			}
			level.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.FENCE_GATE_OPEN, SoundSource.BLOCKS, 0.8f, 1.0f);
			String rudderLabel = nextRudder == 1 ? "Port" : (nextRudder == 2 ? "Starboard" : "Center");
			player.sendOverlayMessage(Component.literal("Rudder: " + rudderLabel));
			changed = true;
		} else if (bs.getBlock() instanceof net.minecraft.world.level.block.NoteBlock) {
			int cur = bs.getValue(net.minecraft.world.level.block.NoteBlock.NOTE);
			int nextNote = (cur + 1) % 25;
			bs = bs.setValue(net.minecraft.world.level.block.NoteBlock.NOTE, nextNote);
			level.playSound(null, player.getX(), player.getY(), player.getZ(),
				bs.getValue(net.minecraft.world.level.block.NoteBlock.INSTRUMENT).getSoundEvent().value(), SoundSource.BLOCKS,
				0.8f, (float) Math.pow(2.0, (nextNote - 12) / 12.0));
			changed = true;
		} else if (bs.getBlock() instanceof net.minecraft.world.level.block.CampfireBlock) {
			ItemStack held = player.getMainHandItem();
			boolean lit = bs.getValue(net.minecraft.world.level.block.CampfireBlock.LIT);
			if (lit && held.is(ItemTags.SHOVELS)) {
				bs = bs.setValue(net.minecraft.world.level.block.CampfireBlock.LIT, false);
				level.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.GENERIC_EXTINGUISH_FIRE, SoundSource.BLOCKS, 0.8f, 1.0f);
				changed = true;
			} else if (!lit && (held.is(Items.FLINT_AND_STEEL) || held.is(Items.FIRE_CHARGE))) {
				bs = bs.setValue(net.minecraft.world.level.block.CampfireBlock.LIT, true);
				level.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.FLINTANDSTEEL_USE, SoundSource.BLOCKS, 0.8f, 1.0f);
				changed = true;
			} else if (lit && !held.isEmpty()) {
				var cInput = new net.minecraft.world.item.crafting.SingleRecipeInput(held);
				var cMatch = level.recipeAccess().getRecipeFor(net.minecraft.world.item.crafting.RecipeType.CAMPFIRE_COOKING, cInput, level);
				if (cMatch.isPresent()) {
					long cKey = HullPocketHelper.packPos(entry.lx(), entry.ly(), entry.lz());
					SimpleContainer cc = campfireContainers.computeIfAbsent(cKey, k -> new SimpleContainer(4));
					int[] times = campfireTimers.computeIfAbsent(cKey, k -> new int[8]); // 0..3 progress, 4..7 total
					for (int s = 0; s < 4; s++) {
						if (cc.getItem(s).isEmpty()) {
							cc.setItem(s, held.copyWithCount(1));
							times[s] = 0;
							times[s + 4] = cMatch.get().value().cookingTime();
							if (!player.getAbilities().instabuild) {
								held.shrink(1);
							}
							level.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.CAMPFIRE_CRACKLE, SoundSource.BLOCKS, 0.8f, 1.0f);
							return true;
						}
					}
				}
			}
		} else if (bs.getBlock() instanceof net.minecraft.world.level.block.RepeaterBlock) {
			bs = bs.cycle(net.minecraft.world.level.block.RepeaterBlock.DELAY);
			level.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.COMPARATOR_CLICK, SoundSource.BLOCKS, 0.5f, 0.55f);
			changed = true;
		} else if (bs.getBlock() instanceof net.minecraft.world.level.block.ComparatorBlock) {
			bs = bs.cycle(net.minecraft.world.level.block.ComparatorBlock.MODE);
			boolean sub = bs.getValue(net.minecraft.world.level.block.ComparatorBlock.MODE) == net.minecraft.world.level.block.state.properties.ComparatorMode.SUBTRACT;
			level.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.COMPARATOR_CLICK, SoundSource.BLOCKS, 0.5f, sub ? 0.55f : 0.5f);
			changed = true;
		} else if (bs.getBlock() instanceof net.minecraft.world.level.block.BellBlock) {
			level.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.BELL_BLOCK, SoundSource.BLOCKS, 2.0f, 1.0f);
			return true;
		} else if (bs.getBlock() instanceof net.minecraft.world.level.block.ComposterBlock) {
			int lvl = bs.getValue(net.minecraft.world.level.block.ComposterBlock.LEVEL);
			if (lvl == 8) {
				level.addFreshEntity(new net.minecraft.world.entity.item.ItemEntity(
					level, player.getX(), player.getY() + 0.5, player.getZ(), new ItemStack(Items.BONE_MEAL)));
				bs = bs.setValue(net.minecraft.world.level.block.ComposterBlock.LEVEL, 0);
				level.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.COMPOSTER_EMPTY, SoundSource.BLOCKS, 0.8f, 1.0f);
				changed = true;
			} else {
				ItemStack held = player.getMainHandItem();
				float chance = held.has(net.minecraft.core.component.DataComponents.COMPOSTABLE) ? 0.65f : 0.0f;
				if (chance > 0.0f && lvl < 7) {
					if (!player.getAbilities().instabuild) {
						held.shrink(1);
					}
					boolean success = level.getRandom().nextFloat() < chance;
					if (success) {
						int nextLvl = lvl + 1;
						bs = bs.setValue(net.minecraft.world.level.block.ComposterBlock.LEVEL, nextLvl == 7 ? 8 : nextLvl);
						changed = true;
					}
					level.playSound(null, player.getX(), player.getY(), player.getZ(),
						success ? SoundEvents.COMPOSTER_FILL_SUCCESS : SoundEvents.COMPOSTER_FILL, SoundSource.BLOCKS, 0.8f, 1.0f);
					if (!changed) return true;
				}
			}
		} else if (bs.getBlock() instanceof net.minecraft.world.level.block.CakeBlock) {
			if (player.canEat(false)) {
				player.getFoodData().eat(2, 0.1f);
				level.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.GENERIC_EAT, SoundSource.PLAYERS, 0.8f, 1.0f);
				int bites = bs.getValue(net.minecraft.world.level.block.CakeBlock.BITES);
				if (bites < 6) {
					bs = bs.setValue(net.minecraft.world.level.block.CakeBlock.BITES, bites + 1);
					changed = true;
				} else {
					if (bs.getBlock() instanceof com.mcphy.block.WinchSwitchBlock) {
				PhysicsWorldManager wm = PhysicsWorldManager.get(level.getServer());
				if (wm != null) {
					wm.setVesselBlockWinchControl(bodyId, entry.lx(), entry.ly(), entry.lz(), com.mcphy.block.WinchSwitchBlock.WinchMode.LOCK, 0, false);
				}
			} else if (bs.getBlock() instanceof LeverBlock && bs.getValue(LeverBlock.POWERED)) {
				PhysicsWorldManager wm = PhysicsWorldManager.get(level.getServer());
				if (wm != null) {
					wm.setVesselBlockWinchState(bodyId, entry.lx(), entry.ly(), entry.lz(), false);
				}
			}
			voxels.remove(hit.index);
					this.solidVoxelSetDirty = true;
					this.exposedVoxelsDirty = true;
					syncRebuildAfterEdit(level);
					return true;
				}
			}
		} else if (bs.getBlock() instanceof net.minecraft.world.level.block.AbstractCandleBlock
			&& bs.hasProperty(net.minecraft.world.level.block.AbstractCandleBlock.LIT)) {
			boolean lit = bs.getValue(net.minecraft.world.level.block.AbstractCandleBlock.LIT);
			ItemStack held = player.getMainHandItem();
			if (!lit && (held.is(Items.FLINT_AND_STEEL) || held.is(Items.FIRE_CHARGE))) {
				bs = bs.setValue(net.minecraft.world.level.block.AbstractCandleBlock.LIT, true);
				if (!player.getAbilities().instabuild && held.is(Items.FIRE_CHARGE)) {
					held.shrink(1);
				}
				level.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.FLINTANDSTEEL_USE, SoundSource.BLOCKS, 0.8f, 1.0f);
				changed = true;
			} else if (lit && held.isEmpty()) {
				bs = bs.setValue(net.minecraft.world.level.block.AbstractCandleBlock.LIT, false);
				level.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.CANDLE_EXTINGUISH, SoundSource.BLOCKS, 0.8f, 1.0f);
				changed = true;
			}
		} else if (bs.getBlock() instanceof net.minecraft.world.level.block.TntBlock) {
			ItemStack held = player.getMainHandItem();
			if (held.is(Items.FLINT_AND_STEEL) || held.is(Items.FIRE_CHARGE)) {
				if (!player.getAbilities().instabuild && held.is(Items.FIRE_CHARGE)) {
					held.shrink(1);
				}
				Vector3f wp = new Vector3f(entry.lx() - comLocal.x, entry.ly() - comLocal.y, entry.lz() - comLocal.z)
					.rotate(getRotation()).add((float) getX(), (float) getY(), (float) getZ());
				voxels.remove(hit.index);
				this.solidVoxelSetDirty = true;
				this.exposedVoxelsDirty = true;
				syncRebuildAfterEdit(level);
				net.minecraft.world.entity.item.PrimedTnt tnt = new net.minecraft.world.entity.item.PrimedTnt(level, wp.x, wp.y, wp.z, player);
				level.addFreshEntity(tnt);
				level.playSound(null, wp.x, wp.y, wp.z, SoundEvents.TNT_PRIMED, SoundSource.BLOCKS, 1.0f, 1.0f);
				return true;
			}
		} else if (bs.getBlock() instanceof net.minecraft.world.level.block.FlowerPotBlock pot) {
			Block potted = pot.getPotted();
			if (potted != Blocks.AIR) {
				ItemStack drop = new ItemStack(potted.asItem());
				if (!drop.isEmpty() && !player.getInventory().add(drop)) {
					level.addFreshEntity(new net.minecraft.world.entity.item.ItemEntity(
						level, player.getX(), player.getY() + 0.5, player.getZ(), drop));
				}
				bs = Blocks.FLOWER_POT.defaultBlockState();
				changed = true;
			} else if (player.getMainHandItem().getItem() instanceof BlockItem bi) {
				Block potBlock = getPottedBlockForContent(bi.getBlock());
				if (potBlock != null) {
					bs = potBlock.defaultBlockState();
					if (!player.getAbilities().instabuild) {
						player.getMainHandItem().shrink(1);
					}
					changed = true;
				}
			}
		} else if (bs.getBlock() instanceof net.minecraft.world.level.block.DaylightDetectorBlock) {
			boolean inv = !bs.getValue(net.minecraft.world.level.block.DaylightDetectorBlock.INVERTED);
			bs = bs.setValue(net.minecraft.world.level.block.DaylightDetectorBlock.INVERTED, inv);
			level.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.COMPARATOR_CLICK, SoundSource.BLOCKS, 0.8f, 1.0f);
			changed = true;
		} else if (bs.getBlock() instanceof net.minecraft.world.level.block.SignBlock) {
			if (player instanceof ServerPlayer sp) {
				long sKey = HullPocketHelper.packPos(entry.lx(), entry.ly(), entry.lz());
				String[] cur = signTexts.getOrDefault(sKey, new String[]{"", "", "", ""});
				ServerPlayNetworking.send(sp, new ModPayloads.VesselSignOpenPayload(getId(), sKey, cur));
			}
			return true;
		} else if (bs.getBlock() instanceof net.minecraft.world.level.block.JukeboxBlock) {
			long jKey = HullPocketHelper.packPos(entry.lx(), entry.ly(), entry.lz());
			if (bs.getValue(net.minecraft.world.level.block.JukeboxBlock.HAS_RECORD)) {
				ItemStack rec = jukeboxRecords.remove(jKey);
				if (rec != null && !rec.isEmpty()) {
					level.addFreshEntity(new net.minecraft.world.entity.item.ItemEntity(
						level, player.getX(), player.getY() + 0.5, player.getZ(), rec));
				}
				bs = bs.setValue(net.minecraft.world.level.block.JukeboxBlock.HAS_RECORD, false);
				changed = true;
			} else if (player.getMainHandItem().has(net.minecraft.core.component.DataComponents.JUKEBOX_PLAYABLE)) {
				ItemStack rec = player.getMainHandItem().copyWithCount(1);
				jukeboxRecords.put(jKey, rec);
				if (!player.getAbilities().instabuild) {
					player.getMainHandItem().shrink(1);
				}
				bs = bs.setValue(net.minecraft.world.level.block.JukeboxBlock.HAS_RECORD, true);
				changed = true;
			}
		} else if ((flags & PhysicsHelmBlock.FLAG_SHIP_ANCHOR) != 0) {
			boolean deployed = (flags & PhysicsHelmBlock.FLAG_ANCHOR_DEPLOYED) != 0;
			boolean nextDeployed = !deployed;
			if (nextDeployed) {
				Vector3f wp = new Vector3f(entry.lx() - comLocal.x, entry.ly() - comLocal.y - 0.5f, entry.lz() - comLocal.z)
					.rotate(getRotation()).add((float) getX(), (float) getY(), (float) getZ());
				boolean withinReach = wp.y <= seaLevel + 22.0f;
				if (!withinReach) {
					BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos();
					int px = (int) Math.floor(wp.x);
					int pz = (int) Math.floor(wp.z);
					int startY = (int) Math.floor(wp.y);
					for (int y = startY; y >= startY - 22 && y >= level.getMinY(); y--) {
						probe.set(px, y, pz);
						BlockState pbs = level.getBlockState(probe);
						if (!pbs.getCollisionShape(level, probe).isEmpty() || pbs.getFluidState().is(net.minecraft.tags.FluidTags.WATER)) {
							withinReach = true;
							break;
						}
					}
				}
				if (!withinReach) {
					level.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.CHAIN_HIT, SoundSource.BLOCKS, 0.55f, 0.7f);
					player.sendOverlayMessage(Component.literal("Anchor out of reach (max 22 blocks above ground/water)"));
					return true;
				}
				flags |= PhysicsHelmBlock.FLAG_ANCHOR_DEPLOYED;
			} else {
				flags &= ~PhysicsHelmBlock.FLAG_ANCHOR_DEPLOYED;
			}
			flags &= ~(1 << 12); // Manual toggle clears redstone-driven latch
			level.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.ANVIL_PLACE, SoundSource.BLOCKS, 0.55f, nextDeployed ? 0.85f : 1.25f);
			player.sendOverlayMessage(Component.literal("Anchor: " + (nextDeployed ? "DROPPED" : "RAISED")));
			changed = true;
		} else if ((flags & PhysicsHelmBlock.FLAG_TRIM_BALLAST) != 0) {
			int curTrim = (flags >> 21) & 0xF;
			int nextTrim = (curTrim + 1) % 9;
			flags = (flags & ~(0xF << 21)) | ((nextTrim & 0xF) << 21);
			float pitch = 1.4f - nextTrim * 0.08f;
			level.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.COMPARATOR_CLICK, SoundSource.BLOCKS, 0.8f, pitch);
			int delta = nextTrim - 4;
			String trimLabel = delta == 0 ? "Neutral" : (delta > 0 ? "+" + delta + " (Heavy)" : delta + " (Light)");
			player.sendOverlayMessage(Component.literal("Trim Ballast: " + trimLabel));
			changed = true;
		}

		if (changed) {
			voxels.set(hit.index, new ModPayloads.VoxelEntry(entry.lx(), entry.ly(), entry.lz(), Block.getId(bs), flags));
			triggerAdjacentObservers(entry.lx(), entry.ly(), entry.lz());
			syncRebuildAfterEdit(level);
		}
		return changed;
	}

	@Override
	public boolean hurtServer(ServerLevel level, DamageSource source, float amount) {
		if (!(source.getEntity() instanceof Player player)) {
			return false;
		}
		double reach = player.getAbilities().instabuild ? 5.0 : 4.5;
		VoxelHit hit = raycastLocalVoxel(player, reach);
		if (hit == null) {
			return false;
		}
		if (voxels.size() <= 1 || (hit.voxel.flags() & PhysicsHelmBlock.FLAG_HELM) != 0) {
			player.sendOverlayMessage(Component.literal("Shift + Right-click Helm with an Axe or Pickaxe to dismantle vessel"));
			return false;
		}
		BlockState bs = Block.stateById(hit.voxel.blockStateId());
		float hardness = bs.getDestroySpeed(level, BlockPos.ZERO);
		if (hardness < 0.0f) {
			return false;
		}

		if (!player.getAbilities().instabuild && hardness > 0.0f) {
			long key = HullPocketHelper.packPos(hit.voxel.lx(), hit.voxel.ly(), hit.voxel.lz());
			MiningProgress mp = miningProgress.computeIfAbsent(player.getUUID(), k -> new MiningProgress());
			int dtTicks = 1;
			if (mp.posKey != key || (this.tickCount - mp.lastTick) > 10) {
				mp.posKey = key;
				mp.progress = 0.0f;
			} else {
				dtTicks = Math.max(1, Math.min(4, this.tickCount - mp.lastTick));
			}
			mp.lastTick = this.tickCount;
			float speed = player.getDestroySpeed(bs);
			boolean canHarvest = !bs.requiresCorrectToolForDrops() || player.hasCorrectToolForDrops(bs);
			float divisor = canHarvest ? 30.0f : 100.0f;
			mp.progress += (speed / Math.max(0.05f, hardness) / divisor) * dtTicks;
			if (mp.progress < 1.0f) {
				int stage = Math.max(0, Math.min(9, (int) (mp.progress * 10.0f)));
				this.entityData.set(DATA_BREAK_POS, key);
				this.entityData.set(DATA_BREAK_STAGE, stage);
				this.lastBreakSyncTick = this.tickCount;
				var st = bs.getSoundType();
				level.playSound(
					null, hit.hitX + getX() - comLocal.x, hit.hitY + getY() - comLocal.y, hit.hitZ + getZ() - comLocal.z,
					st.getHitSound(), SoundSource.BLOCKS, (st.getVolume() + 1.0f) / 8.0f, st.getPitch() * 0.5f
				);
				return true;
			}
			miningProgress.remove(player.getUUID());
			this.entityData.set(DATA_BREAK_STAGE, -1);
		}

		var st = bs.getSoundType();
		level.playSound(
			null, player.getX(), player.getY(), player.getZ(),
			st.getBreakSound(), SoundSource.BLOCKS, (st.getVolume() + 1.0f) / 2.0f, st.getPitch() * 0.8f
		);
		long brokenKey = HullPocketHelper.packPos(hit.voxel.lx(), hit.voxel.ly(), hit.voxel.lz());
		Vector3f dropWorld = new Vector3f(hit.voxel.lx() - comLocal.x, hit.voxel.ly() - comLocal.y, hit.voxel.lz() - comLocal.z)
			.rotate(rotation)
			.add((float) getX(), (float) getY(), (float) getZ());
		SimpleContainer brokenStorage = storageContainers.remove(brokenKey);
		if (brokenStorage != null) {
			for (int s = 0; s < brokenStorage.getContainerSize(); s++) {
				ItemStack dropStack = brokenStorage.getItem(s);
				if (!dropStack.isEmpty()) {
					level.addFreshEntity(new net.minecraft.world.entity.item.ItemEntity(level, dropWorld.x, dropWorld.y + 0.25, dropWorld.z, dropStack.copy()));
				}
			}
		}
		VesselFurnaceState brokenFurnace = furnaceStates.remove(brokenKey);
		if (brokenFurnace != null) {
			for (int s = 0; s < brokenFurnace.container.getContainerSize(); s++) {
				ItemStack dropStack = brokenFurnace.container.getItem(s);
				if (!dropStack.isEmpty()) {
					level.addFreshEntity(new net.minecraft.world.entity.item.ItemEntity(level, dropWorld.x, dropWorld.y + 0.25, dropWorld.z, dropStack.copy()));
				}
			}
		}
		VesselBrewingState brokenBrewing = brewingStates.remove(brokenKey);
		if (brokenBrewing != null) {
			for (int s = 0; s < brokenBrewing.container.getContainerSize(); s++) {
				ItemStack dropStack = brokenBrewing.container.getItem(s);
				if (!dropStack.isEmpty()) {
					level.addFreshEntity(new net.minecraft.world.entity.item.ItemEntity(level, dropWorld.x, dropWorld.y + 0.25, dropWorld.z, dropStack.copy()));
				}
			}
		}
		signTexts.remove(brokenKey);
		SimpleContainer brokenCampfire = campfireContainers.remove(brokenKey);
		campfireTimers.remove(brokenKey);
		if (brokenCampfire != null) {
			for (int s = 0; s < brokenCampfire.getContainerSize(); s++) {
				ItemStack dropStack = brokenCampfire.getItem(s);
				if (!dropStack.isEmpty()) {
					level.addFreshEntity(new net.minecraft.world.entity.item.ItemEntity(level, dropWorld.x, dropWorld.y + 0.25, dropWorld.z, dropStack.copy()));
				}
			}
		}

		if (!player.getAbilities().instabuild) {
			boolean canHarvest = !bs.requiresCorrectToolForDrops() || player.hasCorrectToolForDrops(bs);
			if (canHarvest) {
				BlockPos dropPos = BlockPos.containing(dropWorld.x, dropWorld.y, dropWorld.z);
				ItemStack toolUsed = player.getMainHandItem();
				List<ItemStack> drops = Block.getDrops(bs, level, dropPos, null, player, toolUsed);
				if (drops.isEmpty() && !(bs.getBlock() instanceof net.minecraft.world.level.block.CropBlock)
					&& !(bs.getBlock() instanceof net.minecraft.world.level.block.StemBlock)
					&& !(bs.getBlock() instanceof net.minecraft.world.level.block.PitcherCropBlock)) {
					net.minecraft.world.item.Item fallbackItem = bs.is(Blocks.FARMLAND) ? Items.DIRT : bs.getBlock().asItem();
					if (fallbackItem != Items.AIR) {
						drops = List.of(new ItemStack(fallbackItem));
					}
				}
				for (ItemStack ds : drops) {
					if (!ds.isEmpty()) {
						level.addFreshEntity(new net.minecraft.world.entity.item.ItemEntity(
							level, dropWorld.x, dropWorld.y + 0.25, dropWorld.z, ds
						));
					}
				}
			}
			ItemStack tool = player.getMainHandItem();
			if (!tool.isEmpty() && hardness > 0.0f) {
				tool.hurtAndBreak(1, player, net.minecraft.world.entity.EquipmentSlot.MAINHAND);
			}
		}

		int bx = hit.voxel.lx();
		int by = hit.voxel.ly();
		int bz = hit.voxel.lz();
		voxels.remove(hit.index);
		// Break unsupported crop / stem / pitcher crop / sugar cane sitting directly above the broken block
		int aboveIdx = findVoxelIndex(bx, by + 1, bz);
		if (aboveIdx >= 0) {
			BlockState aboveBs = Block.stateById(voxels.get(aboveIdx).blockStateId());
			if (aboveBs.getBlock() instanceof net.minecraft.world.level.block.CropBlock
				|| aboveBs.getBlock() instanceof net.minecraft.world.level.block.StemBlock
				|| aboveBs.getBlock() instanceof net.minecraft.world.level.block.PitcherCropBlock
				|| aboveBs.is(Blocks.SUGAR_CANE)) {
				voxels.remove(aboveIdx);
				if (!player.getAbilities().instabuild) {
					BlockPos abovePos = BlockPos.containing(dropWorld.x, dropWorld.y + 1.0, dropWorld.z);
					for (ItemStack ds : Block.getDrops(aboveBs, level, abovePos, null, player, ItemStack.EMPTY)) {
						if (!ds.isEmpty()) {
							level.addFreshEntity(new net.minecraft.world.entity.item.ItemEntity(
								level, dropWorld.x, dropWorld.y + 1.0, dropWorld.z, ds
							));
						}
					}
				}
			}
		}
		if (bs.getBlock() instanceof net.minecraft.world.level.block.DoorBlock) {
			int otherY = by + (bs.getValue(net.minecraft.world.level.block.DoorBlock.HALF) == net.minecraft.world.level.block.state.properties.DoubleBlockHalf.LOWER ? 1 : -1);
			int otherIdx = findVoxelIndex(bx, otherY, bz);
			if (otherIdx >= 0 && Block.stateById(voxels.get(otherIdx).blockStateId()).getBlock() instanceof net.minecraft.world.level.block.DoorBlock) {
				voxels.remove(otherIdx);
			}
		} else if (bs.getBlock() instanceof net.minecraft.world.level.block.BedBlock) {
			Direction f = bs.getValue(net.minecraft.world.level.block.BedBlock.FACING);
			int dirSign = bs.getValue(net.minecraft.world.level.block.BedBlock.PART) == net.minecraft.world.level.block.state.properties.BedPart.FOOT ? 1 : -1;
			int otherIdx = findVoxelIndex(bx + f.getStepX() * dirSign, by, bz + f.getStepZ() * dirSign);
			if (otherIdx >= 0 && Block.stateById(voxels.get(otherIdx).blockStateId()).getBlock() instanceof net.minecraft.world.level.block.BedBlock) {
				voxels.remove(otherIdx);
			}
		} else {
			unpairChestIfDouble(bx, by, bz, bs);
		}
		syncRebuildAfterEdit(level);
		return true;
	}

	public Vector3f findBedSafeLocalPos(int bx, int by, int bz) {
		int idx = findVoxelIndex(bx, by, bz);
		if (idx < 0 || !(Block.stateById(voxels.get(idx).blockStateId()).getBlock() instanceof net.minecraft.world.level.block.BedBlock)) {
			return null;
		}
		final int[][] offsets = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
		for (int[] off : offsets) {
			int sx = bx + off[0];
			int sz = bz + off[1];
			int floorIdx = findVoxelIndex(sx, by - 1, sz);
			if (floorIdx >= 0
				&& (voxels.get(floorIdx).flags() & PhysicsHelmBlock.FLAG_SOLID) != 0
				&& findVoxelIndex(sx, by, sz) < 0
				&& findVoxelIndex(sx, by + 1, sz) < 0) {
				return new Vector3f(sx, by - 0.5f, sz);
			}
		}
		if (findVoxelIndex(bx, by + 1, bz) < 0 && findVoxelIndex(bx, by + 2, bz) < 0) {
			return new Vector3f(bx, by + 0.0625f, bz);
		}
		return null;
	}

	public int findVoxelIndex(int lx, int ly, int lz) {
		for (int i = 0; i < voxels.size(); i++) {
			ModPayloads.VoxelEntry v = voxels.get(i);
			if (v.lx() == lx && v.ly() == ly && v.lz() == lz) {
				return i;
			}
		}
		return -1;
	}

	private void updateBlockConnections(ServerLevel level) {
		if (voxels.isEmpty()) {
			return;
		}
		java.util.Map<Long, BlockState> stateByPos = new java.util.HashMap<>(voxels.size() * 2);
		for (ModPayloads.VoxelEntry v : voxels) {
			stateByPos.put(HullPocketHelper.packPos(v.lx(), v.ly(), v.lz()), Block.stateById(v.blockStateId()));
		}
		for (int i = 0; i < voxels.size(); i++) {
			ModPayloads.VoxelEntry v = voxels.get(i);
			BlockState bs = Block.stateById(v.blockStateId());
			Block b = bs.getBlock();
			if (b instanceof net.minecraft.world.level.block.FenceBlock fence) {
				BlockState updated = bs
					.setValue(net.minecraft.world.level.block.FenceBlock.NORTH, fenceConnects(level, stateByPos, fence, v.lx(), v.ly(), v.lz() - 1, Direction.SOUTH))
					.setValue(net.minecraft.world.level.block.FenceBlock.SOUTH, fenceConnects(level, stateByPos, fence, v.lx(), v.ly(), v.lz() + 1, Direction.NORTH))
					.setValue(net.minecraft.world.level.block.FenceBlock.WEST, fenceConnects(level, stateByPos, fence, v.lx() - 1, v.ly(), v.lz(), Direction.EAST))
					.setValue(net.minecraft.world.level.block.FenceBlock.EAST, fenceConnects(level, stateByPos, fence, v.lx() + 1, v.ly(), v.lz(), Direction.WEST));
				if (updated != bs) {
					voxels.set(i, new ModPayloads.VoxelEntry(v.lx(), v.ly(), v.lz(), Block.getId(updated), v.flags()));
				}
			} else if (b instanceof net.minecraft.world.level.block.IronBarsBlock) {
				BlockState updated = bs
					.setValue(net.minecraft.world.level.block.IronBarsBlock.NORTH, paneConnects(level, stateByPos, v.lx(), v.ly(), v.lz() - 1, Direction.SOUTH))
					.setValue(net.minecraft.world.level.block.IronBarsBlock.SOUTH, paneConnects(level, stateByPos, v.lx(), v.ly(), v.lz() + 1, Direction.NORTH))
					.setValue(net.minecraft.world.level.block.IronBarsBlock.WEST, paneConnects(level, stateByPos, v.lx() - 1, v.ly(), v.lz(), Direction.EAST))
					.setValue(net.minecraft.world.level.block.IronBarsBlock.EAST, paneConnects(level, stateByPos, v.lx() + 1, v.ly(), v.lz(), Direction.WEST));
				if (updated != bs) {
					voxels.set(i, new ModPayloads.VoxelEntry(v.lx(), v.ly(), v.lz(), Block.getId(updated), v.flags()));
				}
			}
		}
	}

	private static boolean fenceConnects(
		ServerLevel level,
		java.util.Map<Long, BlockState> stateByPos,
		net.minecraft.world.level.block.FenceBlock fence,
		int nx,
		int ny,
		int nz,
		Direction dirToSelf
	) {
		BlockState neighbor = stateByPos.get(HullPocketHelper.packPos(nx, ny, nz));
		if (neighbor == null) {
			return false;
		}
		boolean sturdy = neighbor.isFaceSturdy(level, BlockPos.ZERO, dirToSelf) && !neighbor.is(net.minecraft.tags.BlockTags.LEAVES);
		return fence.connectsTo(neighbor, sturdy, dirToSelf);
	}

	private static boolean paneConnects(
		ServerLevel level,
		java.util.Map<Long, BlockState> stateByPos,
		int nx,
		int ny,
		int nz,
		Direction dirToSelf
	) {
		BlockState neighbor = stateByPos.get(HullPocketHelper.packPos(nx, ny, nz));
		if (neighbor == null) {
			return false;
		}
		return neighbor.getBlock() instanceof net.minecraft.world.level.block.IronBarsBlock
			|| neighbor.isFaceSturdy(level, BlockPos.ZERO, dirToSelf);
	}

	private void triggerAdjacentObservers(int lx, int ly, int lz) {
		for (int i = 0; i < voxels.size(); i++) {
			ModPayloads.VoxelEntry v = voxels.get(i);
			int dist = Math.abs(v.lx() - lx) + Math.abs(v.ly() - ly) + Math.abs(v.lz() - lz);
			if (dist != 1) {
				continue;
			}
			BlockState bs = Block.stateById(v.blockStateId());
			if (bs.getBlock() instanceof net.minecraft.world.level.block.ObserverBlock) {
				Direction facing = bs.getValue(net.minecraft.world.level.block.ObserverBlock.FACING);
				if (v.lx() + facing.getStepX() == lx
					&& v.ly() + facing.getStepY() == ly
					&& v.lz() + facing.getStepZ() == lz) {
					bs = bs.setValue(net.minecraft.world.level.block.ObserverBlock.POWERED, true);
					voxels.set(i, new ModPayloads.VoxelEntry(v.lx(), v.ly(), v.lz(), Block.getId(bs), v.flags()));
					buttonTimers.put(HullPocketHelper.packPos(v.lx(), v.ly(), v.lz()), 2);
				}
			}
		}
	}

	private void recomputeVesselRedstone(ServerLevel level) {
		Map<Long, Integer> analogOutputs = new HashMap<>();
		for (Map.Entry<Long, SimpleContainer> e : storageContainers.entrySet()) {
			int sig = net.minecraft.world.inventory.AbstractContainerMenu.getRedstoneSignalFromContainer(e.getValue());
			if (sig > 0) {
				analogOutputs.put(e.getKey(), sig);
			}
		}
		for (Map.Entry<Long, VesselFurnaceState> e : furnaceStates.entrySet()) {
			int sig = net.minecraft.world.inventory.AbstractContainerMenu.getRedstoneSignalFromContainer(e.getValue().container);
			if (sig > 0) {
				analogOutputs.put(e.getKey(), sig);
			}
		}
		for (Map.Entry<Long, VesselBrewingState> e : brewingStates.entrySet()) {
			int sig = net.minecraft.world.inventory.AbstractContainerMenu.getRedstoneSignalFromContainer(e.getValue().container);
			if (sig > 0) {
				analogOutputs.put(e.getKey(), sig);
			}
		}
		PhysicsHelmBlock.propagateRedstone(voxels, analogOutputs);
		boolean removedAny = false;
		for (int i = voxels.size() - 1; i >= 0; i--) {
			ModPayloads.VoxelEntry v = voxels.get(i);
			if ((v.flags() & PhysicsHelmBlock.FLAG_REDSTONE_TRIGGER) == 0) {
				continue;
			}
			int cleanFlags = v.flags() & ~PhysicsHelmBlock.FLAG_REDSTONE_TRIGGER;
			BlockState bs = Block.stateById(v.blockStateId());
			if (bs.getBlock() instanceof net.minecraft.world.level.block.TntBlock) {
				Vector3f wp = new Vector3f(v.lx() - comLocal.x, v.ly() - comLocal.y, v.lz() - comLocal.z)
					.rotate(getRotation()).add((float) getX(), (float) getY(), (float) getZ());
				voxels.remove(i);
				removedAny = true;
				net.minecraft.world.entity.item.PrimedTnt tnt = new net.minecraft.world.entity.item.PrimedTnt(level, wp.x, wp.y, wp.z, null);
				level.addFreshEntity(tnt);
				level.playSound(null, wp.x, wp.y, wp.z, SoundEvents.TNT_PRIMED, SoundSource.BLOCKS, 1.0f, 1.0f);
			} else if (bs.getBlock() instanceof net.minecraft.world.level.block.DispenserBlock) {
				voxels.set(i, new ModPayloads.VoxelEntry(v.lx(), v.ly(), v.lz(), v.blockStateId(), cleanFlags));
				dispenseFromVoxel(level, v, bs);
			} else if (bs.getBlock() instanceof net.minecraft.world.level.block.piston.PistonBaseBlock) {
				voxels.set(i, new ModPayloads.VoxelEntry(v.lx(), v.ly(), v.lz(), v.blockStateId(), cleanFlags));
				if (handleVesselPiston(level, i, v, bs)) {
					pruneDisconnectedIslands(level);
					removedAny = true;
				}
			} else {
				voxels.set(i, new ModPayloads.VoxelEntry(v.lx(), v.ly(), v.lz(), v.blockStateId(), cleanFlags));
			}
		}
		if (removedAny) {
			this.solidVoxelSetDirty = true;
			this.exposedVoxelsDirty = true;
		}
	}

	private void dispenseFromVoxel(ServerLevel level, ModPayloads.VoxelEntry v, BlockState bs) {
		long cKey = HullPocketHelper.packPos(v.lx(), v.ly(), v.lz());
		SimpleContainer inv = storageContainers.get(cKey);
		if (inv == null) {
			return;
		}
		int chosenSlot = -1;
		int count = 0;
		for (int s = 0; s < inv.getContainerSize(); s++) {
			if (!inv.getItem(s).isEmpty()) {
				count++;
				if (level.getRandom().nextInt(count) == 0) {
					chosenSlot = s;
				}
			}
		}
		if (chosenSlot < 0) {
			level.playSound(null, getX(), getY(), getZ(), SoundEvents.DISPENSER_FAIL, SoundSource.BLOCKS, 0.8f, 1.2f);
			return;
		}
		ItemStack taken = inv.removeItem(chosenSlot, 1);
		if (taken.isEmpty()) {
			return;
		}
		Direction dir = bs.getValue(net.minecraft.world.level.block.DispenserBlock.FACING);
		if (bs.getBlock() instanceof net.minecraft.world.level.block.DropperBlock) {
			long targetKey = HullPocketHelper.packPos(v.lx() + dir.getStepX(), v.ly() + dir.getStepY(), v.lz() + dir.getStepZ());
			SimpleContainer target = storageContainers.get(targetKey);
			if (target != null) {
				ItemStack rem = insertIntoContainer(target, taken);
				if (rem.isEmpty()) {
					return;
				}
				taken = rem;
			}
		}
		Vector3f localOut = new Vector3f(
			v.lx() + dir.getStepX() * 0.7f - comLocal.x,
			v.ly() + dir.getStepY() * 0.7f - comLocal.y,
			v.lz() + dir.getStepZ() * 0.7f - comLocal.z
		).rotate(getRotation()).add((float) getX(), (float) getY(), (float) getZ());
		Vector3f worldDir = new Vector3f(dir.getStepX(), dir.getStepY(), dir.getStepZ()).rotate(getRotation());
		var itemEnt = new net.minecraft.world.entity.item.ItemEntity(level, localOut.x, localOut.y, localOut.z, taken);
		itemEnt.setDeltaMovement(
			worldDir.x * 0.25 + linVel.x * 0.05,
			worldDir.y * 0.25 + Math.max(0.0, linVel.y * 0.05),
			worldDir.z * 0.25 + linVel.z * 0.05
		);
		level.addFreshEntity(itemEnt);
		level.playSound(null, localOut.x, localOut.y, localOut.z, SoundEvents.DISPENSER_DISPENSE, SoundSource.BLOCKS, 0.8f, 1.0f);
	}

	private static ItemStack insertIntoContainer(SimpleContainer target, ItemStack stack) {
		ItemStack rem = stack.copy();
		for (int s = 0; s < target.getContainerSize() && !rem.isEmpty(); s++) {
			ItemStack cur = target.getItem(s);
			if (!cur.isEmpty() && ItemStack.isSameItemSameComponents(cur, rem) && cur.getCount() < cur.getMaxStackSize()) {
				int move = Math.min(rem.getCount(), cur.getMaxStackSize() - cur.getCount());
				cur.grow(move);
				rem.shrink(move);
			}
		}
		for (int s = 0; s < target.getContainerSize() && !rem.isEmpty(); s++) {
			if (target.getItem(s).isEmpty()) {
				target.setItem(s, rem.split(Math.min(rem.getCount(), target.getMaxStackSize())));
			}
		}
		return rem;
	}

	private void syncRebuildAfterEdit(ServerLevel level) {
		updateBlockConnections(level);
		recomputeVesselRedstone(level);
		Vector3f oldCom = new Vector3f(comLocal);
		recomputeComLocal();
		Vector3f comShiftWorld = new Vector3f(comLocal).sub(oldCom).rotate(rotation);
		setPos(getX() + comShiftWorld.x, getY() + comShiftWorld.y, getZ() + comShiftWorld.z);
		updateWorldBoundingBox();

		PhysicsWorldManager manager = PhysicsWorldManager.get(level.getServer());
		if (manager != null) {
			manager.updateVesselVoxels(bodyId, voxels);
		}
		this.dirtyPalette = true;
		this.solidVoxelSetDirty = true;
		this.functionalVoxelIndexDirty = true;
		exposedVoxelsDirty = true;
		localBlockLightsDirty = true;
		this.cachedMapFootprint = null;
		broadcastSync(true);
	}

	private VoxelHit raycastLocalVoxel(Player player, double maxDist) {
		return raycastLocalVoxel(player, maxDist, false);
	}

	public void recordClientRay(UUID playerId, float ox, float oy, float oz, float dx, float dy, float dz) {
		if (!Float.isFinite(ox) || !Float.isFinite(oy) || !Float.isFinite(oz)
			|| !Float.isFinite(dx) || !Float.isFinite(dy) || !Float.isFinite(dz)) {
			return;
		}
		float lenSq = dx * dx + dy * dy + dz * dz;
		if (lenSq < 1e-6f) {
			return;
		}
		ClientRay ray = clientRays.computeIfAbsent(playerId, k -> new ClientRay());
		ray.origin.set(ox, oy, oz);
		ray.dir.set(dx, dy, dz).normalize();
		ray.tick = this.tickCount;
	}

	public float raycastClientVoxelDistance(Vec3 eye, Vec3 look, double maxDist, float partialTick) {
		return raycastClientVoxel(eye, look, maxDist, partialTick, null);
	}

	public float raycastClientVoxel(Vec3 eye, Vec3 look, double maxDist, float partialTick, int[] outLocalPos) {
		if (voxels.isEmpty()) {
			return -1.0f;
		}
		Quaternionf rot = getInterpolatedRotation(partialTick, new Quaternionf());
		Quaternionf invRot = new Quaternionf(rot).invert();
		Vector3f rayOrigin = new Vector3f(
			(float) (eye.x - getInterpolatedX(partialTick)),
			(float) (eye.y - getInterpolatedY(partialTick)),
			(float) (eye.z - getInterpolatedZ(partialTick))
		).rotate(invRot).add(comLocal);
		Vector3f rayDir = new Vector3f((float) look.x, (float) look.y, (float) look.z)
			.rotate(invRot)
			.normalize();

		float bestT = (float) maxDist;
		boolean hitAny = false;
		int hitLx = 0, hitLy = 0, hitLz = 0;
		for (int i = 0; i < voxels.size(); i++) {
			ModPayloads.VoxelEntry v = voxels.get(i);
			BlockState bs = Block.stateById(v.blockStateId());
			if (bs.isAir()) {
				continue;
			}
			float minX = v.lx() - 0.5f, maxX = v.lx() + 0.5f;
			float minY = v.ly() - 0.5f, maxY = v.ly() + 0.5f;
			float minZ = v.lz() - 0.5f, maxZ = v.lz() + 0.5f;
			if (bs.is(Blocks.REDSTONE_WIRE)) {
				int attach = (v.flags() >> PhysicsHelmBlock.WIRE_ATTACH_SHIFT) & 0x7;
				float bMinX = 0.0f, bMaxX = 1.0f;
				float bMinY = 0.0f, bMaxY = 1.0f;
				float bMinZ = 0.0f, bMaxZ = 1.0f;
				switch (attach) {
					case 1 -> bMinY = 0.75f;
					case 2 -> bMinZ = 0.75f;
					case 3 -> bMaxZ = 0.25f;
					case 4 -> bMinX = 0.75f;
					case 5 -> bMaxX = 0.25f;
					default -> bMaxY = 0.25f;
				}
				minX = (v.lx() - 0.5f) + bMinX;
				maxX = (v.lx() - 0.5f) + bMaxX;
				minY = (v.ly() - 0.5f) + bMinY;
				maxY = (v.ly() - 0.5f) + bMaxY;
				minZ = (v.lz() - 0.5f) + bMinZ;
				maxZ = (v.lz() - 0.5f) + bMaxZ;
			} else {
				try {
					var shape = bs.getShape(level(), BlockPos.ZERO);
					if (!shape.isEmpty()) {
						var b = shape.bounds();
						minX = (v.lx() - 0.5f) + (float) b.minX;
						maxX = (v.lx() - 0.5f) + (float) b.maxX;
						minY = (v.ly() - 0.5f) + (float) b.minY;
						maxY = (v.ly() - 0.5f) + (float) b.maxY;
						minZ = (v.lz() - 0.5f) + (float) b.minZ;
						maxZ = (v.lz() - 0.5f) + (float) b.maxZ;
					}
				} catch (Exception ignored) {
				}
			}
			float tmin = 0.0f;
			float tmax = bestT;
			if (Math.abs(rayDir.x) < 1e-6f) {
				if (rayOrigin.x < minX || rayOrigin.x > maxX) continue;
			} else {
				float invD = 1.0f / rayDir.x;
				float t1 = (minX - rayOrigin.x) * invD;
				float t2 = (maxX - rayOrigin.x) * invD;
				if (t1 > t2) { float tmp = t1; t1 = t2; t2 = tmp; }
				tmin = Math.max(tmin, t1);
				tmax = Math.min(tmax, t2);
				if (tmin > tmax) continue;
			}
			if (Math.abs(rayDir.y) < 1e-6f) {
				if (rayOrigin.y < minY || rayOrigin.y > maxY) continue;
			} else {
				float invD = 1.0f / rayDir.y;
				float t1 = (minY - rayOrigin.y) * invD;
				float t2 = (maxY - rayOrigin.y) * invD;
				if (t1 > t2) { float tmp = t1; t1 = t2; t2 = tmp; }
				tmin = Math.max(tmin, t1);
				tmax = Math.min(tmax, t2);
				if (tmin > tmax) continue;
			}
			if (Math.abs(rayDir.z) < 1e-6f) {
				if (rayOrigin.z < minZ || rayOrigin.z > maxZ) continue;
			} else {
				float invD = 1.0f / rayDir.z;
				float t1 = (minZ - rayOrigin.z) * invD;
				float t2 = (maxZ - rayOrigin.z) * invD;
				if (t1 > t2) { float tmp = t1; t1 = t2; t2 = tmp; }
				tmin = Math.max(tmin, t1);
				tmax = Math.min(tmax, t2);
				if (tmin > tmax) continue;
			}
			if (tmin < bestT) {
				bestT = tmin;
				hitAny = true;
				hitLx = v.lx();
				hitLy = v.ly();
				hitLz = v.lz();
			}
		}
		if (hitAny && outLocalPos != null && outLocalPos.length >= 3) {
			outLocalPos[0] = hitLx;
			outLocalPos[1] = hitLy;
			outLocalPos[2] = hitLz;
		}
		return hitAny ? bestT : -1.0f;
	}

	private boolean isClientAimingToolTarget(Player player, ItemStack held) {
		if (!held.is(ItemTags.HOES)
			&& !held.is(ItemTags.SHOVELS)
			&& !held.is(Items.FLINT_AND_STEEL)
			&& !held.is(Items.FIRE_CHARGE)) {
			return false;
		}
		double reach = player.getAbilities().instabuild ? 5.0 : 4.5;
		int[] pos = new int[3];
		if (raycastClientVoxel(player.getEyePosition(1.0f), player.getLookAngle(), reach, 1.0f, pos) < 0.0f) {
			return false;
		}
		int idx = findVoxelIndex(pos[0], pos[1], pos[2]);
		if (idx < 0) {
			return false;
		}
		BlockState bs = Block.stateById(voxels.get(idx).blockStateId());
		if (held.is(ItemTags.HOES)) {
			if (bs.is(Blocks.COARSE_DIRT) || bs.is(Blocks.ROOTED_DIRT)) {
				return true;
			}
			return (bs.is(Blocks.DIRT) || bs.is(Blocks.GRASS_BLOCK) || bs.is(Blocks.DIRT_PATH))
				&& findVoxelIndex(pos[0], pos[1] + 1, pos[2]) < 0;
		}
		if (held.is(ItemTags.SHOVELS)) {
			return bs.getBlock() instanceof CampfireBlock && bs.getValue(CampfireBlock.LIT);
		}
		return bs.getBlock() instanceof net.minecraft.world.level.block.TntBlock
			|| bs.getBlock() instanceof net.minecraft.world.level.block.CandleBlock
			|| (bs.getBlock() instanceof CampfireBlock && !bs.getValue(CampfireBlock.LIT));
	}

	private boolean isClientAimingMooringPost(Player player) {
		double reach = player.getAbilities().instabuild ? 5.0 : 4.5;
		int[] pos = new int[3];
		if (raycastClientVoxel(player.getEyePosition(1.0f), player.getLookAngle(), reach, 1.0f, pos) < 0.0f) {
			return false;
		}
		int idx = findVoxelIndex(pos[0], pos[1], pos[2]);
		if (idx < 0) {
			return false;
		}
		ModPayloads.VoxelEntry ve = voxels.get(idx);
		return MooringHandler.isLifelineAnchor(Block.stateById(ve.blockStateId()), ve.flags());
	}

	private boolean isClientAimingInteractive(Player player) {
		double reach = player.getAbilities().instabuild ? 5.0 : 4.5;
		int[] pos = new int[3];
		if (raycastClientVoxel(player.getEyePosition(1.0f), player.getLookAngle(), reach, 1.0f, pos) < 0.0f) {
			return false;
		}
		int idx = findVoxelIndex(pos[0], pos[1], pos[2]);
		if (idx < 0) {
			return false;
		}
		ModPayloads.VoxelEntry entry = voxels.get(idx);
		if ((entry.flags() & (PhysicsHelmBlock.FLAG_HELM | PhysicsHelmBlock.FLAG_SHIP_ANCHOR | PhysicsHelmBlock.FLAG_TRIM_BALLAST)) != 0) {
			return true;
		}
		Block b = Block.stateById(entry.blockStateId()).getBlock();
		return b instanceof AbstractFurnaceBlock
			|| b instanceof net.minecraft.world.level.block.BrewingStandBlock
			|| b instanceof net.minecraft.world.level.block.ChestBlock
			|| b instanceof net.minecraft.world.level.block.BarrelBlock
			|| b instanceof net.minecraft.world.level.block.ShulkerBoxBlock
			|| b instanceof net.minecraft.world.level.block.EnderChestBlock
			|| b instanceof net.minecraft.world.level.block.HopperBlock
			|| b instanceof net.minecraft.world.level.block.DispenserBlock
			|| b instanceof CraftingTableBlock
			|| b instanceof net.minecraft.world.level.block.AnvilBlock
			|| b instanceof net.minecraft.world.level.block.StonecutterBlock
			|| b instanceof net.minecraft.world.level.block.LoomBlock
			|| b instanceof net.minecraft.world.level.block.CartographyTableBlock
			|| b instanceof net.minecraft.world.level.block.GrindstoneBlock
			|| b instanceof net.minecraft.world.level.block.SmithingTableBlock
			|| b instanceof net.minecraft.world.level.block.EnchantingTableBlock
			|| b instanceof LeverBlock
			|| b instanceof ButtonBlock
			|| b instanceof LecternBlock
			|| b instanceof TrapDoorBlock
			|| b instanceof net.minecraft.world.level.block.DoorBlock
			|| b instanceof net.minecraft.world.level.block.BedBlock
			|| b instanceof FenceGateBlock
			|| b instanceof net.minecraft.world.level.block.NoteBlock
			|| b instanceof net.minecraft.world.level.block.CampfireBlock
			|| b instanceof net.minecraft.world.level.block.DaylightDetectorBlock
			|| b instanceof net.minecraft.world.level.block.SignBlock
			|| b instanceof net.minecraft.world.level.block.JukeboxBlock
			|| b instanceof net.minecraft.world.level.block.RepeaterBlock
			|| b instanceof net.minecraft.world.level.block.ComparatorBlock
			|| b instanceof net.minecraft.world.level.block.BellBlock
			|| b instanceof net.minecraft.world.level.block.ComposterBlock
			|| b instanceof net.minecraft.world.level.block.CakeBlock
			|| b instanceof net.minecraft.world.level.block.AbstractCandleBlock
			|| b instanceof net.minecraft.world.level.block.TntBlock
			|| b instanceof net.minecraft.world.level.block.FlowerPotBlock;
	}

	private static Map<Block, Block> POTTED_BY_CONTENT;

	private static Block getPottedBlockForContent(Block content) {
		if (POTTED_BY_CONTENT == null) {
			Map<Block, Block> map = new HashMap<>();
			for (Block blk : net.minecraft.core.registries.BuiltInRegistries.BLOCK) {
				if (blk instanceof net.minecraft.world.level.block.FlowerPotBlock fp && fp.getPotted() != Blocks.AIR) {
					map.put(fp.getPotted(), fp);
				}
			}
			POTTED_BY_CONTENT = map;
		}
		return POTTED_BY_CONTENT.get(content);
	}

	private boolean isVoxelMovable(ModPayloads.VoxelEntry v) {
		if ((v.flags() & PhysicsHelmBlock.FLAG_HELM) != 0) {
			return false;
		}
		BlockState bs = Block.stateById(v.blockStateId());
		if (bs.is(Blocks.OBSIDIAN) || bs.is(Blocks.CRYING_OBSIDIAN) || bs.is(Blocks.BEDROCK)
			|| bs.is(Blocks.PISTON_HEAD)
			|| bs.getBlock() instanceof net.minecraft.world.level.block.DoorBlock
			|| bs.getBlock() instanceof net.minecraft.world.level.block.BedBlock
			|| (bs.getBlock() instanceof net.minecraft.world.level.block.piston.PistonBaseBlock
				&& bs.getValue(net.minecraft.world.level.block.piston.PistonBaseBlock.EXTENDED))) {
			return false;
		}
		long key = HullPocketHelper.packPos(v.lx(), v.ly(), v.lz());
		return !storageContainers.containsKey(key)
			&& !furnaceStates.containsKey(key)
			&& !brewingStates.containsKey(key)
			&& !campfireContainers.containsKey(key)
			&& !jukeboxRecords.containsKey(key)
			&& !signTexts.containsKey(key);
	}

	private boolean handleVesselPiston(ServerLevel level, int pistonIdx, ModPayloads.VoxelEntry piston, BlockState bs) {
		Direction dir = bs.getValue(net.minecraft.world.level.block.piston.PistonBaseBlock.FACING);
		boolean isSticky = bs.is(Blocks.STICKY_PISTON);
		boolean extended = bs.getValue(net.minecraft.world.level.block.piston.PistonBaseBlock.EXTENDED);
		int dx = dir.getStepX(), dy = dir.getStepY(), dz = dir.getStepZ();

		if (!extended) {
			int pushCount = 0;
			for (int k = 1; k <= 12; k++) {
				int nx = piston.lx() + dx * k;
				int ny = piston.ly() + dy * k;
				int nz = piston.lz() + dz * k;
				if (Math.abs(nx) > PhysicsHelmBlock.MAX_RADIUS
					|| Math.abs(ny) > PhysicsHelmBlock.MAX_RADIUS
					|| Math.abs(nz) > PhysicsHelmBlock.MAX_RADIUS) {
					return false;
				}
				int idx = findVoxelIndex(nx, ny, nz);
				if (idx < 0) {
					break;
				}
				if (k == 12 || !isVoxelMovable(voxels.get(idx))) {
					return false;
				}
				pushCount++;
			}
			if (voxels.size() + 1 > PhysicsHelmBlock.MAX_VOXELS) {
				return false;
			}
			for (int k = pushCount; k >= 1; k--) {
				int nx = piston.lx() + dx * k;
				int ny = piston.ly() + dy * k;
				int nz = piston.lz() + dz * k;
				int idx = findVoxelIndex(nx, ny, nz);
				if (idx >= 0) {
					ModPayloads.VoxelEntry mv = voxels.get(idx);
					voxels.set(idx, new ModPayloads.VoxelEntry(
						(short) (nx + dx), (short) (ny + dy), (short) (nz + dz),
						mv.blockStateId(), mv.flags()));
				}
			}
			BlockState head = Blocks.PISTON_HEAD.defaultBlockState()
				.setValue(net.minecraft.world.level.block.piston.PistonHeadBlock.FACING, dir)
				.setValue(net.minecraft.world.level.block.piston.PistonHeadBlock.TYPE,
					isSticky ? net.minecraft.world.level.block.state.properties.PistonType.STICKY
						: net.minecraft.world.level.block.state.properties.PistonType.DEFAULT);
			voxels.add(new ModPayloads.VoxelEntry(
				(short) (piston.lx() + dx), (short) (piston.ly() + dy), (short) (piston.lz() + dz),
				Block.getId(head), PhysicsHelmBlock.flagsFor(head, piston.ly() + dy, head)));
			BlockState nextPiston = bs.setValue(net.minecraft.world.level.block.piston.PistonBaseBlock.EXTENDED, true);
			voxels.set(pistonIdx, new ModPayloads.VoxelEntry(piston.lx(), piston.ly(), piston.lz(), Block.getId(nextPiston), piston.flags()));
			level.playSound(null, getX(), getY(), getZ(), SoundEvents.PISTON_EXTEND, SoundSource.BLOCKS, 0.7f, 1.0f);
			return true;
		} else {
			int hx = piston.lx() + dx, hy = piston.ly() + dy, hz = piston.lz() + dz;
			int headIdx = findVoxelIndex(hx, hy, hz);
			if (headIdx >= 0 && Block.stateById(voxels.get(headIdx).blockStateId()).is(Blocks.PISTON_HEAD)) {
				voxels.remove(headIdx);
				if (headIdx < pistonIdx) {
					pistonIdx--;
				}
			}
			if (isSticky) {
				int px = piston.lx() + dx * 2, py = piston.ly() + dy * 2, pz = piston.lz() + dz * 2;
				int pullIdx = findVoxelIndex(px, py, pz);
				if (pullIdx >= 0 && isVoxelMovable(voxels.get(pullIdx))) {
					ModPayloads.VoxelEntry mv = voxels.get(pullIdx);
					voxels.set(pullIdx, new ModPayloads.VoxelEntry(
						(short) hx, (short) hy, (short) hz, mv.blockStateId(), mv.flags()));
				}
			}
			BlockState nextPiston = bs.setValue(net.minecraft.world.level.block.piston.PistonBaseBlock.EXTENDED, false);
			voxels.set(pistonIdx, new ModPayloads.VoxelEntry(piston.lx(), piston.ly(), piston.lz(), Block.getId(nextPiston), piston.flags()));
			level.playSound(null, getX(), getY(), getZ(), SoundEvents.PISTON_CONTRACT, SoundSource.BLOCKS, 0.7f, 1.0f);
			return true;
		}
	}

	/**
	 * Applies collision-induced hull breaks emitted by the Rust physics solver,
	 * dropping raw items/container contents, pruning disconnected islands, and resyncing native colliders.
	 */
	public void applyCollisionBreaks(ServerLevel level, List<int[]> localCoords) {
		if (localCoords.isEmpty() || voxels.isEmpty()) {
			return;
		}
		boolean removedAny = false;
		Quaternionf rot = getRotation();
		for (int[] c : localCoords) {
			int lx = c[0], ly = c[1], lz = c[2];
			for (int i = voxels.size() - 1; i >= 0; i--) {
				ModPayloads.VoxelEntry v = voxels.get(i);
				if (v.lx() != lx || v.ly() != ly || v.lz() != lz) {
					continue;
				}
				if ((v.flags() & PhysicsHelmBlock.FLAG_HELM) != 0) {
					break;
				}
				voxels.remove(i);
				removedAny = true;
				BlockState bs = Block.stateById(v.blockStateId());
				Vector3f wp = new Vector3f(v.lx() - comLocal.x, v.ly() - comLocal.y, v.lz() - comLocal.z)
					.rotate(rot).add((float) getX(), (float) getY(), (float) getZ());
				long posKey = HullPocketHelper.packPos(lx, ly, lz);
				SimpleContainer inv = storageContainers.remove(posKey);
				if (inv != null) {
					net.minecraft.world.Containers.dropContents(level, BlockPos.containing(wp.x, wp.y, wp.z), inv);
				}
				if (bs.getBlock().asItem() != Items.AIR) {
					var drop = new net.minecraft.world.entity.item.ItemEntity(
						level, wp.x, wp.y, wp.z, new ItemStack(bs.getBlock().asItem())
					);
					drop.setDeltaMovement(linVel.x * 0.08, Math.max(0.08, linVel.y * 0.08), linVel.z * 0.08);
					level.addFreshEntity(drop);
				}
				unpairChestIfDouble(lx, ly, lz, bs);
				int aboveIdx = findVoxelIndex(lx, ly + 1, lz);
				if (aboveIdx >= 0) {
					BlockState aboveBs = Block.stateById(voxels.get(aboveIdx).blockStateId());
					if (aboveBs.getBlock() instanceof net.minecraft.world.level.block.CropBlock || aboveBs.is(Blocks.SUGAR_CANE)) {
						voxels.remove(aboveIdx);
						if (aboveBs.getBlock().asItem() != Items.AIR) {
							level.addFreshEntity(new net.minecraft.world.entity.item.ItemEntity(
								level, wp.x, wp.y + 1.0, wp.z, new ItemStack(aboveBs.getBlock().asItem())
							));
						}
					}
				}
				level.playSound(null, wp.x, wp.y, wp.z, bs.getSoundType().getBreakSound(), SoundSource.BLOCKS, 0.9f, 0.95f);
				level.sendParticles(
					new net.minecraft.core.particles.BlockParticleOption(net.minecraft.core.particles.ParticleTypes.BLOCK, bs),
					wp.x, wp.y, wp.z, 8, 0.25, 0.25, 0.25, 0.08
				);
				break;
			}
		}
		if (removedAny) {
			pruneDisconnectedIslands(level);
			this.solidVoxelSetDirty = true;
			this.exposedVoxelsDirty = true;
			this.localBlockLightsDirty = true;
			PhysicsWorldManager mgr = PhysicsWorldManager.get(level.getServer());
			if (mgr != null) {
				mgr.updateVesselVoxels(bodyId, voxels);
			}
			broadcastSync(true);
		}
	}

	private void unpairChestIfDouble(int bx, int by, int bz, BlockState bs) {
		if (!(bs.getBlock() instanceof net.minecraft.world.level.block.ChestBlock)
			|| !bs.hasProperty(net.minecraft.world.level.block.ChestBlock.TYPE)) {
			return;
		}
		var type = bs.getValue(net.minecraft.world.level.block.ChestBlock.TYPE);
		if (type == net.minecraft.world.level.block.state.properties.ChestType.SINGLE) {
			return;
		}
		Direction conn = net.minecraft.world.level.block.ChestBlock.getConnectedDirection(bs);
		int px = bx + conn.getStepX();
		int pz = bz + conn.getStepZ();
		int pIdx = findVoxelIndex(px, by, pz);
		if (pIdx >= 0) {
			ModPayloads.VoxelEntry pV = voxels.get(pIdx);
			BlockState pBs = Block.stateById(pV.blockStateId());
			if (pBs.getBlock() == bs.getBlock()
				&& pBs.getValue(net.minecraft.world.level.block.ChestBlock.TYPE) == type.getOpposite()) {
				BlockState single = pBs.setValue(
					net.minecraft.world.level.block.ChestBlock.TYPE,
					net.minecraft.world.level.block.state.properties.ChestType.SINGLE
				);
				voxels.set(pIdx, new ModPayloads.VoxelEntry(pV.lx(), pV.ly(), pV.lz(), Block.getId(single), pV.flags()));
			}
		}
	}

	private void pruneDisconnectedIslands(ServerLevel level) {
		unsealOrphanedWaterVoxels(level);
		int helmIdx = -1;
		Map<Long, Integer> idxByPos = new HashMap<>(voxels.size() * 2);
		for (int i = 0; i < voxels.size(); i++) {
			ModPayloads.VoxelEntry v = voxels.get(i);
			idxByPos.put(HullPocketHelper.packPos(v.lx(), v.ly(), v.lz()), i);
			if ((v.flags() & PhysicsHelmBlock.FLAG_HELM) != 0) {
				helmIdx = i;
			}
		}
		if (helmIdx < 0) {
			return;
		}
		boolean[] visited = new boolean[voxels.size()];
		java.util.ArrayDeque<Integer> q = new java.util.ArrayDeque<>();
		visited[helmIdx] = true;
		q.add(helmIdx);
		final int[][] dirs = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
		while (!q.isEmpty()) {
			ModPayloads.VoxelEntry cur = voxels.get(q.poll());
			for (int[] d : dirs) {
				Integer ni = idxByPos.get(HullPocketHelper.packPos(cur.lx() + d[0], cur.ly() + d[1], cur.lz() + d[2]));
				if (ni != null && !visited[ni]) {
					visited[ni] = true;
					q.add(ni);
				}
			}
		}
		List<ModPayloads.VoxelEntry> detached = new java.util.ArrayList<>();
		for (int i = voxels.size() - 1; i >= 0; i--) {
			if (visited[i]) {
				continue;
			}
			ModPayloads.VoxelEntry v = voxels.remove(i);
			BlockState bs = Block.stateById(v.blockStateId());
			if (!bs.is(Blocks.PISTON_HEAD)) {
				detached.add(v);
			}
		}
		if (detached.isEmpty()) {
			return;
		}
		if (tryPistonWorldTransfer(level, detached)) {
			return;
		}
		for (ModPayloads.VoxelEntry v : detached) {
			BlockState bs = Block.stateById(v.blockStateId());
			if (bs.getBlock().asItem() != Items.AIR) {
				Vector3f wp = new Vector3f(v.lx() - comLocal.x, v.ly() - comLocal.y, v.lz() - comLocal.z)
					.rotate(rotation).add((float) getX(), (float) getY(), (float) getZ());
				var drop = new net.minecraft.world.entity.item.ItemEntity(level, wp.x, wp.y, wp.z, new ItemStack(bs.getBlock().asItem()));
				drop.setDeltaMovement(linVel.x * 0.05, Math.max(0.0, linVel.y * 0.05), linVel.z * 0.05);
				level.addFreshEntity(drop);
			}
		}
	}

	private static boolean isTransferDropOnly(BlockState bs) {
		return bs.is(Blocks.SPONGE) || bs.is(Blocks.WET_SPONGE);
	}

	private boolean tryPistonWorldTransfer(ServerLevel level, List<ModPayloads.VoxelEntry> detached) {
		if (angVel.lengthSquared() > 0.35f * 0.35f) {
			return false;
		}
		Vector3f up = new Vector3f(0.0f, 1.0f, 0.0f).rotate(rotation);
		if (up.y < 0.965f) {
			return false;
		}
		Vector3f fwd = new Vector3f(0.0f, 0.0f, 1.0f).rotate(rotation);
		if (Math.abs(up.dot(fwd)) > 0.05f) {
			return false;
		}
		net.minecraft.world.level.block.Rotation gridRot;
		if (fwd.z >= 0.965f) {
			gridRot = net.minecraft.world.level.block.Rotation.NONE;
		} else if (fwd.x <= -0.965f) {
			gridRot = net.minecraft.world.level.block.Rotation.CLOCKWISE_90;
		} else if (fwd.z <= -0.965f) {
			gridRot = net.minecraft.world.level.block.Rotation.CLOCKWISE_180;
		} else if (fwd.x >= 0.965f) {
			gridRot = net.minecraft.world.level.block.Rotation.COUNTERCLOCKWISE_90;
		} else {
			return false;
		}

		ModPayloads.VoxelEntry root = detached.get(0);
		Vector3f rootWorld = new Vector3f(root.lx() - comLocal.x, root.ly() - comLocal.y, root.lz() - comLocal.z)
			.rotate(rotation).add((float) getX(), (float) getY(), (float) getZ());
		BlockPos rootPos = BlockPos.containing(rootWorld.x, rootWorld.y, rootWorld.z);

		List<BlockPos> targetPositions = new java.util.ArrayList<>(detached.size());
		List<BlockState> targetStates = new java.util.ArrayList<>(detached.size());
		java.util.Set<BlockPos> uniqueTargets = new java.util.HashSet<>(detached.size() * 2);
		Vector3f rWorld = new Vector3f();
		Vector3f vPoint = new Vector3f();

		Quaternionf invRot = new Quaternionf(rotation).invert();
		Vector3f localProbe = new Vector3f();
		for (ModPayloads.VoxelEntry v : detached) {
			BlockState bs = Block.stateById(v.blockStateId());
			long key = HullPocketHelper.packPos(v.lx(), v.ly(), v.lz());
			if (bs.hasBlockEntity()
				|| isTransferDropOnly(bs)
				|| bs.getBlock() instanceof net.minecraft.world.level.block.DoorBlock
				|| bs.getBlock() instanceof net.minecraft.world.level.block.BedBlock
				|| storageContainers.containsKey(key)
				|| furnaceStates.containsKey(key)
				|| brewingStates.containsKey(key)
				|| campfireContainers.containsKey(key)
				|| jukeboxRecords.containsKey(key)
				|| signTexts.containsKey(key)) {
				return false;
			}
			rWorld.set(v.lx() - comLocal.x, v.ly() - comLocal.y, v.lz() - comLocal.z).rotate(rotation);
			angVel.cross(rWorld, vPoint).add(linVel);
			if (vPoint.lengthSquared() > 0.75f * 0.75f) {
				return false;
			}
			int dlx = v.lx() - root.lx();
			int dly = v.ly() - root.ly();
			int dlz = v.lz() - root.lz();
			int rx, rz;
			switch (gridRot) {
				case CLOCKWISE_90 -> { rx = -dlz; rz = dlx; }
				case CLOCKWISE_180 -> { rx = -dlx; rz = -dlz; }
				case COUNTERCLOCKWISE_90 -> { rx = dlz; rz = -dlx; }
				default -> { rx = dlx; rz = dlz; }
			}
			BlockPos targetPos = rootPos.offset(rx, dly, rz);
			if (!uniqueTargets.add(targetPos)
				|| level.isOutsideBuildHeight(targetPos)
				|| !level.isLoaded(targetPos)
				|| !level.getBlockState(targetPos).canBeReplaced()) {
				return false;
			}
			net.minecraft.world.phys.AABB cellBox = new net.minecraft.world.phys.AABB(targetPos);
			if (!level.getEntitiesOfClass(net.minecraft.world.entity.LivingEntity.class, cellBox).isEmpty()) {
				return false;
			}
			localProbe.set(
				(float) (targetPos.getX() + 0.5 - getX()),
				(float) (targetPos.getY() + 0.5 - getY()),
				(float) (targetPos.getZ() + 0.5 - getZ())
			).rotate(invRot).add(comLocal);
			if (findVoxelIndex(Math.round(localProbe.x), Math.round(localProbe.y), Math.round(localProbe.z)) >= 0) {
				return false;
			}
			targetPositions.add(targetPos);
			targetStates.add(bs.rotate(gridRot));
		}

		PhysicsWorldManager mgr = PhysicsWorldManager.get(level.getServer());
		for (int i = 0; i < targetPositions.size(); i++) {
			level.setBlock(targetPositions.get(i), targetStates.get(i), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
		}
		for (int i = 0; i < targetPositions.size(); i++) {
			BlockPos pos = targetPositions.get(i);
			level.updateNeighborsAt(pos, targetStates.get(i).getBlock());
			if (mgr != null) {
				mgr.invalidateChunkAt(pos.getX(), pos.getZ());
			}
		}
		BlockState firstState = targetStates.get(0);
		var st = firstState.getSoundType();
		BlockPos firstPos = targetPositions.get(0);
		level.playSound(null, firstPos.getX() + 0.5, firstPos.getY() + 0.5, firstPos.getZ() + 0.5,
			st.getPlaceSound(), SoundSource.BLOCKS, (st.getVolume() + 1.0f) / 2.0f, st.getPitch() * 0.8f);
		return true;
	}

	public VoxelHit raycastLocalVoxel(Player player, double maxDist, boolean skipClimbable) {
		Vector3f rayOrigin;
		Vector3f rayDir;
		ClientRay cr = clientRays.get(player.getUUID());
		if (cr != null && Math.abs(this.tickCount - cr.tick) <= 3) {
			rayOrigin = new Vector3f(cr.origin);
			rayDir = new Vector3f(cr.dir);
		} else {
			Quaternionf invRot = new Quaternionf(rotation).invert();
			Vec3 eye = player.getEyePosition();
			Vec3 look = player.getLookAngle();

			rayOrigin = new Vector3f(
				(float) (eye.x - getX()),
				(float) (eye.y - getY()),
				(float) (eye.z - getZ())
			).rotate(invRot).add(comLocal);

			rayDir = new Vector3f((float) look.x, (float) look.y, (float) look.z)
				.rotate(invRot)
				.normalize();
		}

		float bestT = (float) maxDist;
		VoxelHit bestHit = null;

		for (int i = 0; i < voxels.size(); i++) {
			ModPayloads.VoxelEntry v = voxels.get(i);
			BlockState bs = Block.stateById(v.blockStateId());
			boolean isInteractive = isInteractiveVoxel(bs, v.flags());
			if (skipClimbable && !isInteractive && isNonBlockingPassThrough(bs)) {
				continue;
			}
			float minX = v.lx() - 0.5f;
			float maxX = v.lx() + 0.5f;
			float minY = v.ly() - 0.5f;
			float maxY = v.ly() + 0.5f;
			float minZ = v.lz() - 0.5f;
			float maxZ = v.lz() + 0.5f;
			if (bs.is(Blocks.REDSTONE_WIRE)) {
				int attach = (v.flags() >> PhysicsHelmBlock.WIRE_ATTACH_SHIFT) & 0x7;
				float bMinX = 0.0f, bMaxX = 1.0f;
				float bMinY = 0.0f, bMaxY = 1.0f;
				float bMinZ = 0.0f, bMaxZ = 1.0f;
				switch (attach) {
					case 1 -> bMinY = 0.75f;
					case 2 -> bMinZ = 0.75f;
					case 3 -> bMaxZ = 0.25f;
					case 4 -> bMinX = 0.75f;
					case 5 -> bMaxX = 0.25f;
					default -> bMaxY = 0.25f;
				}
				minX = (v.lx() - 0.5f) + bMinX;
				maxX = (v.lx() - 0.5f) + bMaxX;
				minY = (v.ly() - 0.5f) + bMinY;
				maxY = (v.ly() - 0.5f) + bMaxY;
				minZ = (v.lz() - 0.5f) + bMinZ;
				maxZ = (v.lz() - 0.5f) + bMaxZ;
			} else {
				try {
					var shape = bs.getShape(level(), BlockPos.ZERO);
					if (!shape.isEmpty()) {
						var b = shape.bounds();
						minX = (v.lx() - 0.5f) + (float) b.minX;
						maxX = (v.lx() - 0.5f) + (float) b.maxX;
						minY = (v.ly() - 0.5f) + (float) b.minY;
						maxY = (v.ly() - 0.5f) + (float) b.maxY;
						minZ = (v.lz() - 0.5f) + (float) b.minZ;
						maxZ = (v.lz() - 0.5f) + (float) b.maxZ;
					}
				} catch (Exception ignored) {
				}
			}

			float tmin = 0.0f;
			float tmax = bestT;
			int hitFaceX = 0;
			int hitFaceY = 0;
			int hitFaceZ = 0;

			// X slab
			if (Math.abs(rayDir.x) < 1e-6f) {
				if (rayOrigin.x < minX || rayOrigin.x > maxX) continue;
			} else {
				float invD = 1.0f / rayDir.x;
				float t1 = (minX - rayOrigin.x) * invD;
				float t2 = (maxX - rayOrigin.x) * invD;
				int nx = -1;
				if (t1 > t2) {
					float tmp = t1; t1 = t2; t2 = tmp;
					nx = 1;
				}
				if (t1 > tmin) {
					tmin = t1;
					hitFaceX = nx; hitFaceY = 0; hitFaceZ = 0;
				}
				tmax = Math.min(tmax, t2);
				if (tmin > tmax) continue;
			}

			// Y slab
			if (Math.abs(rayDir.y) < 1e-6f) {
				if (rayOrigin.y < minY || rayOrigin.y > maxY) continue;
			} else {
				float invD = 1.0f / rayDir.y;
				float t1 = (minY - rayOrigin.y) * invD;
				float t2 = (maxY - rayOrigin.y) * invD;
				int ny = -1;
				if (t1 > t2) {
					float tmp = t1; t1 = t2; t2 = tmp;
					ny = 1;
				}
				if (t1 > tmin) {
					tmin = t1;
					hitFaceX = 0; hitFaceY = ny; hitFaceZ = 0;
				}
				tmax = Math.min(tmax, t2);
				if (tmin > tmax) continue;
			}

			// Z slab
			if (Math.abs(rayDir.z) < 1e-6f) {
				if (rayOrigin.z < minZ || rayOrigin.z > maxZ) continue;
			} else {
				float invD = 1.0f / rayDir.z;
				float t1 = (minZ - rayOrigin.z) * invD;
				float t2 = (maxZ - rayOrigin.z) * invD;
				int nz = -1;
				if (t1 > t2) {
					float tmp = t1; t1 = t2; t2 = tmp;
					nz = 1;
				}
				if (t1 > tmin) {
					tmin = t1;
					hitFaceX = 0; hitFaceY = 0; hitFaceZ = nz;
				}
				tmax = Math.min(tmax, t2);
				if (tmin > tmax) continue;
			}

			if (tmin > 1e-4f && tmin < bestT) {
				bestT = tmin;
				bestHit = new VoxelHit(
					i, v, hitFaceX, hitFaceY, hitFaceZ,
					rayOrigin.x + rayDir.x * tmin,
					rayOrigin.y + rayDir.y * tmin,
					rayOrigin.z + rayDir.z * tmin
				);
			}
		}

		return bestHit;
	}

	private boolean hasAdjacentVesselLitFurnace(int lx, int ly, int lz) {
		for (Direction d : Direction.values()) {
			int idx = findVoxelIndex(lx + d.getStepX(), ly + d.getStepY(), lz + d.getStepZ());
			if (idx < 0) {
				continue;
			}
			BlockState adj = Block.stateById(voxels.get(idx).blockStateId());
			if (adj.getBlock() instanceof AbstractFurnaceBlock && adj.getValue(AbstractFurnaceBlock.LIT)) {
				return true;
			}
		}
		return false;
	}

	private static boolean isInteractiveVoxel(BlockState bs, int flags) {
		if ((flags & (PhysicsHelmBlock.FLAG_HELM | PhysicsHelmBlock.FLAG_SHIP_ANCHOR | PhysicsHelmBlock.FLAG_TRIM_BALLAST)) != 0) {
			return true;
		}
		Block b = bs.getBlock();
		return b instanceof com.mcphy.block.WinchSwitchBlock
			|| b instanceof LeverBlock
			|| b instanceof ButtonBlock
			|| b instanceof LecternBlock
			|| b instanceof TrapDoorBlock
			|| b instanceof FenceGateBlock
			|| b instanceof AbstractFurnaceBlock
			|| b instanceof CraftingTableBlock;
	}

	private boolean isSealedBasinCell(int lx, int ly, int lz) {
		int[][] dirs = {{0, -1, 0}, {1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}};
		for (int[] d : dirs) {
			int idx = findVoxelIndex(lx + d[0], ly + d[1], lz + d[2]);
			if (idx < 0 || (voxels.get(idx).flags() & PhysicsHelmBlock.FLAG_SOLID) == 0) {
				return false;
			}
		}
		return true;
	}

	private boolean hasAdjacentWaterVoxel(int lx, int ly, int lz) {
		int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
		Quaternionf rot = getRotation();
		PhysicsWorldManager mgr = (level() instanceof ServerLevel sl) ? PhysicsWorldManager.get(sl.getServer()) : null;
		for (int[] d : dirs) {
			int nx = lx + d[0];
			int nz = lz + d[1];
			int idx = findVoxelIndex(nx, ly, nz);
			if (idx >= 0) {
				BlockState bs = Block.stateById(voxels.get(idx).blockStateId());
				if (bs.is(Blocks.WATER) || (bs.hasProperty(BlockStateProperties.WATERLOGGED) && bs.getValue(BlockStateProperties.WATERLOGGED))) {
					return true;
				}
			} else if (level() instanceof ServerLevel sl) {
				Vector3f wp = new Vector3f(nx - comLocal.x, ly - comLocal.y, nz - comLocal.z)
					.rotate(rot).add((float) getX(), (float) getY(), (float) getZ());
				if (sl.getFluidState(BlockPos.containing(wp.x, wp.y, wp.z)).is(net.minecraft.tags.FluidTags.WATER)
					|| (mgr != null && mgr.sampleWetWaveHeight(wp.x, wp.z, -999.0f) >= wp.y - 0.25f)) {
					return true;
				}
			}
		}
		return false;
	}

	private void unsealOrphanedWaterVoxels(ServerLevel level) {
		boolean changed = false;
		for (int i = voxels.size() - 1; i >= 0; i--) {
			ModPayloads.VoxelEntry v = voxels.get(i);
			if (!Block.stateById(v.blockStateId()).is(Blocks.WATER)) {
				continue;
			}
			if (!isSealedBasinCell(v.lx(), v.ly(), v.lz())) {
				voxels.remove(i);
				changed = true;
				if (dryPockets.dryCells().contains(HullPocketHelper.packPos(v.lx(), v.ly(), v.lz()))) {
					PhysicsWorldManager mgr = PhysicsWorldManager.get(level.getServer());
					if (mgr != null) {
						mgr.pourVessel(bodyId, 1.0f);
					}
				}
			}
		}
		if (changed) {
			this.solidVoxelSetDirty = true;
			this.exposedVoxelsDirty = true;
		}
	}

	private static boolean isNonBlockingPassThrough(BlockState bs) {
		if (bs.is(net.minecraft.tags.BlockTags.CLIMBABLE) || bs.is(Blocks.REDSTONE_WIRE) || bs.is(Blocks.WATER)) {
			return true;
		}
		Block b = bs.getBlock();
		return b instanceof net.minecraft.world.level.block.BaseTorchBlock
			|| b instanceof net.minecraft.world.level.block.CarpetBlock
			|| b instanceof net.minecraft.world.level.block.SignBlock
			|| b instanceof net.minecraft.world.level.block.BannerBlock
			|| b instanceof net.minecraft.world.level.block.BaseRailBlock
			|| b instanceof net.minecraft.world.level.block.BasePressurePlateBlock
			|| b instanceof net.minecraft.world.level.block.EndRodBlock
			|| b instanceof net.minecraft.world.level.block.LightningRodBlock;
	}

	private static Direction hitFaceDirection(int fx, int fy, int fz) {
		if (fx > 0) return Direction.EAST;
		if (fx < 0) return Direction.WEST;
		if (fz > 0) return Direction.SOUTH;
		if (fz < 0) return Direction.NORTH;
		if (fy > 0) return Direction.UP;
		return Direction.DOWN;
	}

	private Direction localPlayerFacing(Player player) {
		Quaternionf invRot = new Quaternionf(rotation).invert();
		Vec3 look = player.getLookAngle();
		Vector3f localLook = new Vector3f((float) look.x, (float) look.y, (float) look.z).rotate(invRot);
		if (Math.abs(localLook.x) + Math.abs(localLook.z) < 1e-4f) {
			return Direction.NORTH;
		}
		return Direction.getApproximateNearest(localLook.x, 0.0f, localLook.z);
	}

	private float localPlayerYawDeg(Player player) {
		Quaternionf invRot = new Quaternionf(rotation).invert();
		Vec3 look = player.getLookAngle();
		Vector3f localLook = new Vector3f((float) look.x, (float) look.y, (float) look.z).rotate(invRot);
		return (float) Math.toDegrees(Math.atan2(-localLook.x, localLook.z));
	}

	private record VoxelHit(
		int index,
		ModPayloads.VoxelEntry voxel,
		int faceX,
		int faceY,
		int faceZ,
		float hitX,
		float hitY,
		float hitZ
	) {
	}

	public void dismantleToBarrels(ServerLevel level, Player player) {
		PhysicsWorldManager dismantleMgr = PhysicsWorldManager.get(level.getServer());
		if (dismantleMgr != null) {
			dismantleMgr.detachLifelinesForVessel(level, bodyId, true);
		}
		List<ItemStack> merged = new ArrayList<>();
		for (ModPayloads.VoxelEntry v : voxels) {
			BlockState state = Block.stateById(v.blockStateId());
			if (!state.isAir() && state.getBlock().asItem() != Items.AIR) {
				addMergedStack(merged, new ItemStack(state.getBlock().asItem()));
			}
			long fKey = HullPocketHelper.packPos(v.lx(), v.ly(), v.lz());
			SimpleContainer sc = storageContainers.remove(fKey);
			if (sc != null) {
				for (int s = 0; s < sc.getContainerSize(); s++) {
					ItemStack st = sc.getItem(s);
					if (!st.isEmpty()) {
						addMergedStack(merged, st.copy());
					}
				}
			}
			VesselFurnaceState fState = furnaceStates.remove(fKey);
			if (fState != null) {
				for (int s = 0; s < fState.container.getContainerSize(); s++) {
					ItemStack st = fState.container.getItem(s);
					if (!st.isEmpty()) {
						addMergedStack(merged, st.copy());
					}
				}
			}
			VesselBrewingState bState = brewingStates.remove(fKey);
			if (bState != null) {
				for (int s = 0; s < bState.container.getContainerSize(); s++) {
					ItemStack st = bState.container.getItem(s);
					if (!st.isEmpty()) {
						addMergedStack(merged, st.copy());
					}
				}
			}
			SimpleContainer cf = campfireContainers.remove(fKey);
			campfireTimers.remove(fKey);
			if (cf != null) {
				for (int s = 0; s < cf.getContainerSize(); s++) {
					ItemStack st = cf.getItem(s);
					if (!st.isEmpty()) {
						addMergedStack(merged, st.copy());
					}
				}
			}
		}

		int barrelCount = Math.max(1, (merged.size() + 26) / 27);
		int barrelCols = Math.max(1, (int) Math.ceil(Math.sqrt(barrelCount)));
		int platSize = Math.max(3, barrelCols + 1);
		int half = platSize / 2;

		int cx = (int) Math.floor(getX());
		int cy = Math.max((int) Math.floor(getY()), (int) Math.ceil(seaLevel) + 1);
		cy = Math.max(level.getMinY() + 2, Math.min(level.getMaxY() - 3, cy));
		int cz = (int) Math.floor(getZ());

		BlockState plank = Blocks.OAK_PLANKS.defaultBlockState();
		for (int dx = -half; dx <= half; dx++) {
			for (int dz = -half; dz <= half; dz++) {
				BlockPos floorPos = new BlockPos(cx + dx, cy - 1, cz + dz);
				level.setBlock(floorPos, plank, Block.UPDATE_ALL);
				BlockPos above1 = floorPos.above();
				if (!level.getBlockState(above1).isAir()) {
					level.setBlock(above1, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
				}
			}
		}

		int stackIdx = 0;
		for (int b = 0; b < barrelCount; b++) {
			int bx = -half + (b % barrelCols);
			int bz = -half + (b / barrelCols);
			BlockPos barrelPos = new BlockPos(cx + bx, cy, cz + bz);
			level.setBlock(barrelPos, Blocks.BARREL.defaultBlockState(), Block.UPDATE_ALL);
			if (level.getBlockEntity(barrelPos) instanceof BarrelBlockEntity barrel) {
				for (int slot = 0; slot < 27 && stackIdx < merged.size(); slot++) {
					barrel.setItem(slot, merged.get(stackIdx++));
				}
				barrel.setComponents(net.minecraft.core.component.DataComponentMap.builder()
					.addAll(barrel.components())
					.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME,
						Component.literal("Vessel #" + bodyId + " (" + (b + 1) + "/" + barrelCount + ")"))
					.build());
				barrel.setChanged();
			}
		}

		PhysicsWorldManager manager = PhysicsWorldManager.get(level.getServer());
		if (manager != null) {
			manager.removeVessel(bodyId);
		}
		level.playSound(null, cx, cy, cz, SoundEvents.WOOD_BREAK, SoundSource.BLOCKS, 1.0f, 0.9f);
		player.sendOverlayMessage(Component.literal("Dismantled vessel into " + barrelCount + " barrel(s)"));
		discard();
	}

	private static void addMergedStack(List<ItemStack> out, ItemStack incoming) {
		if (incoming.isEmpty()) {
			return;
		}
		for (ItemStack existing : out) {
			if (ItemStack.isSameItemSameComponents(existing, incoming) && existing.getCount() < existing.getMaxStackSize()) {
				int space = existing.getMaxStackSize() - existing.getCount();
				int move = Math.min(space, incoming.getCount());
				existing.grow(move);
				incoming.shrink(move);
				if (incoming.isEmpty()) {
					return;
				}
			}
		}
		if (!incoming.isEmpty()) {
			out.add(incoming);
		}
	}

	@Override
	public void remove(Entity.RemovalReason reason) {
		if (level() instanceof ServerLevel serverLevel && this.bodyId != 0L) {
			PhysicsWorldManager manager = PhysicsWorldManager.get(serverLevel.getServer());
			if (manager != null) {
				long id = this.bodyId;
				this.bodyId = 0L;
				if (reason == Entity.RemovalReason.UNLOADED_TO_CHUNK || reason == Entity.RemovalReason.UNLOADED_WITH_PLAYER) {
					manager.detachVesselForUnload(id);
				} else {
					manager.removeVessel(id);
				}
			}
		}
		super.remove(reason);
	}

	@Override
	public void tick() {
		super.tick();
		if (level().isClientSide() && hasClientSync) {
			this.prevRenderPos.set(this.renderPos);
			this.prevRotation.set(this.rotation);
			this.renderPos.set(this.targetPos);
			this.rotation.set(this.targetRotation).normalize();
			this.setPos(this.renderPos.x, this.renderPos.y, this.renderPos.z);
			updateWorldBoundingBox();
		} else if (level() instanceof ServerLevel serverLevel) {
			if (this.bodyId == 0 && !voxels.isEmpty()) {
				PhysicsWorldManager manager = PhysicsWorldManager.get(serverLevel.getServer());
				if (manager != null) {
					long newId = manager.rehydrateVessel(this);
					if (newId != 0L) {
						this.bodyId = newId;
						this.dirtyPalette = true;
		this.solidVoxelSetDirty = true;
		this.functionalVoxelIndexDirty = true;
		exposedVoxelsDirty = true;
		localBlockLightsDirty = true;
		this.cachedMapFootprint = null;
					}
				}
			}
			if (com.mcphy.PerfProfiler.isEnabled()) {
				long t0 = System.nanoTime();
				tickVesselFurnaces(serverLevel);
				long t1 = System.nanoTime();
				tickVesselBrewing(serverLevel);
				long t2 = System.nanoTime();
				tickVesselCampfires(serverLevel);
				long t3 = System.nanoTime();
				tickVesselLogistics(serverLevel);
				long t4 = System.nanoTime();
				tickVesselCrops(serverLevel);
				long t5 = System.nanoTime();
				tickVesselButtons(serverLevel);
				long t6 = System.nanoTime();
				if ((this.tickCount & 1) == 0) {
					tickVesselPressurePlates(serverLevel);
				}
				long t7 = System.nanoTime();
				if ((this.tickCount % 20) == 0) {
					tickVesselDaylightDetectors(serverLevel);
				}
				long t8 = System.nanoTime();
				tickVesselParticles(serverLevel);
				long t9 = System.nanoTime();
				clearIntersectingSeaweed(serverLevel);
				long t10 = System.nanoTime();
				com.mcphy.PerfProfiler.recordVesselTick(
					t1 - t0, t2 - t1, t3 - t2, t4 - t3, t5 - t4,
					t6 - t5, t7 - t6, t8 - t7, t9 - t8, t10 - t9
				);
			} else {
				tickVesselFurnaces(serverLevel);
				tickVesselBrewing(serverLevel);
				tickVesselCampfires(serverLevel);
				tickVesselLogistics(serverLevel);
				tickVesselCrops(serverLevel);
				tickVesselButtons(serverLevel);
				if ((this.tickCount & 1) == 0) {
					tickVesselPressurePlates(serverLevel);
				}
				if ((this.tickCount % 20) == 0) {
					tickVesselDaylightDetectors(serverLevel);
				}
				tickVesselParticles(serverLevel);
				clearIntersectingSeaweed(serverLevel);
			}
		}
	}

	private void ensureFunctionalVoxelIndex() {
		int size = voxels.size();
		if (!functionalVoxelIndexDirty && cachedFunctionalVoxelCount == size) {
			return;
		}
		List<Integer> furnaces = null;
		List<Integer> brewing = null;
		List<Integer> campfires = null;
		List<Integer> hoppers = null;
		List<Integer> crops = null;
		List<Integer> plates = null;
		List<Integer> daylight = null;
		cachedWaterVoxelSet.clear();
		for (int i = 0; i < size; i++) {
			ModPayloads.VoxelEntry v = voxels.get(i);
			BlockState bs = Block.stateById(v.blockStateId());
			net.minecraft.world.level.block.Block blk = bs.getBlock();
			if (bs.is(Blocks.WATER) || (bs.hasProperty(BlockStateProperties.WATERLOGGED) && bs.getValue(BlockStateProperties.WATERLOGGED))) {
				cachedWaterVoxelSet.add(HullPocketHelper.packPos(v.lx(), v.ly(), v.lz()));
			}
			if (blk instanceof AbstractFurnaceBlock) {
				if (furnaces == null) furnaces = new ArrayList<>();
				furnaces.add(i);
			} else if (blk instanceof net.minecraft.world.level.block.BrewingStandBlock) {
				if (brewing == null) brewing = new ArrayList<>();
				brewing.add(i);
			} else if (blk instanceof net.minecraft.world.level.block.CampfireBlock) {
				if (campfires == null) campfires = new ArrayList<>();
				campfires.add(i);
			} else if (blk instanceof net.minecraft.world.level.block.HopperBlock) {
				if (hoppers == null) hoppers = new ArrayList<>();
				hoppers.add(i);
			} else if (blk instanceof net.minecraft.world.level.block.BasePressurePlateBlock) {
				if (plates == null) plates = new ArrayList<>();
				plates.add(i);
			} else if (blk instanceof net.minecraft.world.level.block.DaylightDetectorBlock) {
				if (daylight == null) daylight = new ArrayList<>();
				daylight.add(i);
			}
			if (bs.is(Blocks.FARMLAND)
				|| blk instanceof net.minecraft.world.level.block.CropBlock
				|| blk instanceof net.minecraft.world.level.block.StemBlock
				|| blk instanceof net.minecraft.world.level.block.PitcherCropBlock
				|| bs.is(Blocks.SUGAR_CANE)) {
				if (crops == null) crops = new ArrayList<>();
				crops.add(i);
			}
		}
		cachedFurnaceIndices = toIntArray(furnaces);
		cachedBrewingIndices = toIntArray(brewing);
		cachedCampfireIndices = toIntArray(campfires);
		cachedHopperIndices = toIntArray(hoppers);
		cachedCropIndices = toIntArray(crops);
		cachedPlateIndices = toIntArray(plates);
		cachedDaylightIndices = toIntArray(daylight);
		cachedFunctionalVoxelCount = size;
		functionalVoxelIndexDirty = false;
	}

	private static int[] toIntArray(List<Integer> list) {
		if (list == null || list.isEmpty()) {
			return new int[0];
		}
		int[] out = new int[list.size()];
		for (int i = 0; i < out.length; i++) {
			out[i] = list.get(i);
		}
		return out;
	}

	private void tickVesselDaylightDetectors(ServerLevel serverLevel) {
		ensureFunctionalVoxelIndex();
		int[] indices = cachedDaylightIndices;
		if (indices.length == 0) {
			return;
		}
		boolean changed = false;
		boolean bright = serverLevel.isBrightOutside();
		for (int i : indices) {
			ModPayloads.VoxelEntry v = voxels.get(i);
			BlockState bs = Block.stateById(v.blockStateId());
			if (!(bs.getBlock() instanceof net.minecraft.world.level.block.DaylightDetectorBlock)) {
				continue;
			}
			boolean inverted = bs.getValue(net.minecraft.world.level.block.DaylightDetectorBlock.INVERTED);
			int targetPower = (bright ^ inverted) ? 15 : 0;
			int curPower = bs.getValue(net.minecraft.world.level.block.DaylightDetectorBlock.POWER);
			if (curPower != targetPower) {
				bs = bs.setValue(net.minecraft.world.level.block.DaylightDetectorBlock.POWER, targetPower);
				voxels.set(i, new ModPayloads.VoxelEntry(v.lx(), v.ly(), v.lz(), Block.getId(bs), v.flags()));
				changed = true;
			}
		}
		if (changed) {
			syncRebuildAfterEdit(serverLevel);
		}
	}

	private void tickVesselPressurePlates(ServerLevel serverLevel) {
		ensureFunctionalVoxelIndex();
		int[] indices = cachedPlateIndices;
		if (indices.length == 0) {
			return;
		}
		List<Entity> nearby = serverLevel.getEntities(this, getBoundingBox().inflate(0.5));
		Quaternionf invRot = new Quaternionf(rotation).invert();
		Vector3f probe = new Vector3f();
		boolean changed = false;
		for (int i : indices) {
			ModPayloads.VoxelEntry v = voxels.get(i);
			BlockState bs = Block.stateById(v.blockStateId());
			if (!(bs.getBlock() instanceof net.minecraft.world.level.block.BasePressurePlateBlock)) {
				continue;
			}
			int weight = 0;
			for (int ei = 0; ei < nearby.size(); ei++) {
				Entity e = nearby.get(ei);
				if (e.isSpectator() || !e.isAlive()) {
					continue;
				}
				probe.set((float) (e.getX() - getX()), (float) (e.getY() - getY()), (float) (e.getZ() - getZ()))
					.rotate(invRot)
					.add(comLocal.x, comLocal.y, comLocal.z);
				if (Math.abs(probe.x - v.lx()) <= 0.55f
					&& Math.abs(probe.z - v.lz()) <= 0.55f
					&& probe.y >= v.ly() - 0.6f && probe.y <= v.ly() + 0.35f) {
					weight++;
				}
			}
			if (bs.hasProperty(net.minecraft.world.level.block.PressurePlateBlock.POWERED)) {
				boolean was = bs.getValue(net.minecraft.world.level.block.PressurePlateBlock.POWERED);
				boolean now = weight > 0;
				if (was != now) {
					bs = bs.setValue(net.minecraft.world.level.block.PressurePlateBlock.POWERED, now);
					voxels.set(i, new ModPayloads.VoxelEntry(v.lx(), v.ly(), v.lz(), Block.getId(bs), v.flags()));
					serverLevel.playSound(null, getX(), getY(), getZ(),
						now ? SoundEvents.WOODEN_PRESSURE_PLATE_CLICK_ON : SoundEvents.WOODEN_PRESSURE_PLATE_CLICK_OFF,
						SoundSource.BLOCKS, 0.5f, 1.0f);
					changed = true;
				}
			} else if (bs.hasProperty(net.minecraft.world.level.block.WeightedPressurePlateBlock.POWER)) {
				int was = bs.getValue(net.minecraft.world.level.block.WeightedPressurePlateBlock.POWER);
				int now = Math.min(15, weight);
				if (was != now) {
					bs = bs.setValue(net.minecraft.world.level.block.WeightedPressurePlateBlock.POWER, now);
					voxels.set(i, new ModPayloads.VoxelEntry(v.lx(), v.ly(), v.lz(), Block.getId(bs), v.flags()));
					changed = true;
				}
			}
		}
		if (changed) {
			syncRebuildAfterEdit(serverLevel);
		}
	}

	private void tickVesselButtons(ServerLevel serverLevel) {
		if (this.entityData.get(DATA_BREAK_STAGE) >= 0 && (this.tickCount - this.lastBreakSyncTick) > 6) {
			this.entityData.set(DATA_BREAK_STAGE, -1);
		}
		if (buttonTimers.isEmpty()) {
			return;
		}
		boolean anyExpired = false;
		boolean anyButtonSound = false;
		Iterator<Map.Entry<Long, Integer>> it = buttonTimers.entrySet().iterator();
		while (it.hasNext()) {
			Map.Entry<Long, Integer> entry = it.next();
			int rem = entry.getValue() - 1;
			if (rem > 0) {
				entry.setValue(rem);
				continue;
			}
			it.remove();
			long key = entry.getKey();
			for (int i = 0; i < voxels.size(); i++) {
				ModPayloads.VoxelEntry v = voxels.get(i);
				if (HullPocketHelper.packPos(v.lx(), v.ly(), v.lz()) == key) {
					BlockState bs = Block.stateById(v.blockStateId());
					if (bs.getBlock() instanceof ButtonBlock && bs.getValue(ButtonBlock.POWERED)) {
						bs = bs.setValue(ButtonBlock.POWERED, false);
						int flags = v.flags() & ~PhysicsHelmBlock.FLAG_POWER_ACTIVE;
						voxels.set(i, new ModPayloads.VoxelEntry(v.lx(), v.ly(), v.lz(), Block.getId(bs), flags));
						anyExpired = true;
						anyButtonSound = true;
					} else if (bs.getBlock() instanceof net.minecraft.world.level.block.ObserverBlock
						&& bs.getValue(net.minecraft.world.level.block.ObserverBlock.POWERED)) {
						bs = bs.setValue(net.minecraft.world.level.block.ObserverBlock.POWERED, false);
						voxels.set(i, new ModPayloads.VoxelEntry(v.lx(), v.ly(), v.lz(), Block.getId(bs), v.flags()));
						anyExpired = true;
					} else if (bs.getBlock() instanceof net.minecraft.world.level.block.LightningRodBlock
						&& bs.getValue(net.minecraft.world.level.block.LightningRodBlock.POWERED)) {
						bs = bs.setValue(net.minecraft.world.level.block.LightningRodBlock.POWERED, false);
						int flags = v.flags() & ~PhysicsHelmBlock.FLAG_POWER_ACTIVE;
						voxels.set(i, new ModPayloads.VoxelEntry(v.lx(), v.ly(), v.lz(), Block.getId(bs), flags));
						anyExpired = true;
					}
					break;
				}
			}
		}
		if (anyExpired) {
			if (anyButtonSound) {
				serverLevel.playSound(null, getX(), getY(), getZ(), SoundEvents.STONE_BUTTON_CLICK_OFF, SoundSource.BLOCKS, 0.6f, 0.9f);
			}
			syncRebuildAfterEdit(serverLevel);
		}
	}

	/**
	 * Powers an upward-facing, non-submerged shipboard LightningRodBlock for 8 ticks (vanilla parity)
	 * and propagates the redstone pulse through the vessel's circuit.
	 */
	public void strikeLightningRod(ServerLevel level, short lx, short ly, short lz) {
		int idx = findVoxelIndex(lx, ly, lz);
		if (idx < 0) {
			return;
		}
		ModPayloads.VoxelEntry v = voxels.get(idx);
		BlockState bs = Block.stateById(v.blockStateId());
		if (!(bs.getBlock() instanceof net.minecraft.world.level.block.LightningRodBlock)
			|| bs.is(ModBlocks.AERO_ROD)
			|| bs.getValue(net.minecraft.world.level.block.LightningRodBlock.FACING) != Direction.UP
			|| bs.getValue(net.minecraft.world.level.block.LightningRodBlock.WATERLOGGED)) {
			return;
		}
		bs = bs.setValue(net.minecraft.world.level.block.LightningRodBlock.POWERED, true);
		int flags = v.flags() | PhysicsHelmBlock.FLAG_POWER_ACTIVE;
		voxels.set(idx, new ModPayloads.VoxelEntry(v.lx(), v.ly(), v.lz(), Block.getId(bs), flags));
		buttonTimers.put(HullPocketHelper.packPos(lx, ly, lz), 8);
		triggerAdjacentObservers(lx, ly, lz);
		syncRebuildAfterEdit(level);
	}

	private boolean isVoxelExposedToRain(ServerLevel serverLevel, ModPayloads.VoxelEntry v) {
		for (int j = 0; j < voxels.size(); j++) {
			ModPayloads.VoxelEntry other = voxels.get(j);
			if (other.lx() == v.lx() && other.lz() == v.lz() && other.ly() > v.ly()
				&& (other.flags() & PhysicsHelmBlock.FLAG_SOLID) != 0) {
				return false;
			}
		}
		Vector3f wp = new Vector3f(
			v.lx() - comLocal.x,
			v.ly() + 1.0f - comLocal.y,
			v.lz() - comLocal.z
		).rotate(getRotation()).add((float) getX(), (float) getY(), (float) getZ());
		return serverLevel.isRainingAt(BlockPos.containing(wp.x, wp.y, wp.z));
	}

	private void tickVesselCrops(ServerLevel serverLevel) {
		if ((this.tickCount % 20) != 0 || voxels.isEmpty()) {
			return;
		}
		ensureFunctionalVoxelIndex();
		int[] indices = cachedCropIndices;
		if (indices.length == 0) {
			return;
		}
		boolean anyChanged = false;
		var rng = serverLevel.getRandom();
		int worldLight = serverLevel.getMaxLocalRawBrightness(blockPosition());
		for (int i : indices) {
			ModPayloads.VoxelEntry v = voxels.get(i);
			BlockState bs = Block.stateById(v.blockStateId());
			if (bs.is(Blocks.FARMLAND)) {
				boolean hydrated = isVoxelExposedToRain(serverLevel, v);
				if (!hydrated && !cachedWaterVoxelSet.isEmpty()) {
					for (int dx = -4; dx <= 4 && !hydrated; dx++) {
						for (int dz = -4; dz <= 4 && !hydrated; dz++) {
							if (cachedWaterVoxelSet.contains(HullPocketHelper.packPos(v.lx() + dx, v.ly(), v.lz() + dz))
								|| cachedWaterVoxelSet.contains(HullPocketHelper.packPos(v.lx() + dx, v.ly() + 1, v.lz() + dz))) {
								hydrated = true;
							}
						}
					}
				}
				// Also hydrate from open moon-pool holes / hull cutouts sitting in ocean or wave water
				if (!hydrated) {
					PhysicsWorldManager mgr = PhysicsWorldManager.get(serverLevel.getServer());
					Quaternionf rot = getRotation();
					Vector3f wp = new Vector3f();
					for (int dx = -4; dx <= 4 && !hydrated; dx++) {
						for (int dz = -4; dz <= 4 && !hydrated; dz++) {
							if (dx == 0 && dz == 0) {
								continue;
							}
							if (findVoxelIndex(v.lx() + dx, v.ly(), v.lz() + dz) >= 0) {
								continue;
							}
							wp.set(v.lx() + dx - comLocal.x, v.ly() - comLocal.y, v.lz() + dz - comLocal.z)
								.rotate(rot).add((float) getX(), (float) getY(), (float) getZ());
							if (serverLevel.getFluidState(BlockPos.containing(wp.x, wp.y, wp.z)).is(net.minecraft.tags.FluidTags.WATER)
								|| (mgr != null && mgr.sampleWetWaveHeight(wp.x, wp.z, -999.0f) >= wp.y - 0.25f)) {
								hydrated = true;
							}
						}
					}
				}
				int curMoist = bs.getValue(BlockStateProperties.MOISTURE);
				if (hydrated && curMoist < 7) {
					BlockState next = bs.setValue(BlockStateProperties.MOISTURE, 7);
					voxels.set(i, new ModPayloads.VoxelEntry(v.lx(), v.ly(), v.lz(), Block.getId(next), v.flags()));
					anyChanged = true;
				} else if (!hydrated && curMoist > 0 && rng.nextInt(4) == 0) {
					BlockState next = bs.setValue(BlockStateProperties.MOISTURE, curMoist - 1);
					voxels.set(i, new ModPayloads.VoxelEntry(v.lx(), v.ly(), v.lz(), Block.getId(next), v.flags()));
					anyChanged = true;
				}
			} else if (bs.getBlock() instanceof net.minecraft.world.level.block.CropBlock crop) {
				int localBlk = getLocalBlockLights().getOrDefault(HullPocketHelper.packPos(v.lx(), v.ly(), v.lz()), 0);
				if (!crop.isMaxAge(bs) && Math.max(worldLight, localBlk) >= 9) {
					int bIdx = findVoxelIndex(v.lx(), v.ly() - 1, v.lz());
					boolean moist = bIdx >= 0
						&& Block.stateById(voxels.get(bIdx).blockStateId()).is(Blocks.FARMLAND)
						&& Block.stateById(voxels.get(bIdx).blockStateId()).getValue(BlockStateProperties.MOISTURE) > 0;
					if (rng.nextInt(moist ? 12 : 28) == 0) {
						BlockState next = crop.getStateForAge(crop.getAge(bs) + 1);
						voxels.set(i, new ModPayloads.VoxelEntry(v.lx(), v.ly(), v.lz(), Block.getId(next), v.flags()));
						anyChanged = true;
					}
				}
			} else if (bs.getBlock() instanceof net.minecraft.world.level.block.StemBlock) {
				int localBlk = getLocalBlockLights().getOrDefault(HullPocketHelper.packPos(v.lx(), v.ly(), v.lz()), 0);
				int age = bs.getValue(net.minecraft.world.level.block.StemBlock.AGE);
				if (age < net.minecraft.world.level.block.StemBlock.MAX_AGE && Math.max(worldLight, localBlk) >= 9) {
					int bIdx = findVoxelIndex(v.lx(), v.ly() - 1, v.lz());
					boolean moist = bIdx >= 0
						&& Block.stateById(voxels.get(bIdx).blockStateId()).is(Blocks.FARMLAND)
						&& Block.stateById(voxels.get(bIdx).blockStateId()).getValue(BlockStateProperties.MOISTURE) > 0;
					if (rng.nextInt(moist ? 12 : 28) == 0) {
						BlockState next = bs.setValue(net.minecraft.world.level.block.StemBlock.AGE, age + 1);
						voxels.set(i, new ModPayloads.VoxelEntry(v.lx(), v.ly(), v.lz(), Block.getId(next), v.flags()));
						anyChanged = true;
					}
				}
			} else if (bs.getBlock() instanceof net.minecraft.world.level.block.PitcherCropBlock) {
				int localBlk = getLocalBlockLights().getOrDefault(HullPocketHelper.packPos(v.lx(), v.ly(), v.lz()), 0);
				int age = bs.getValue(net.minecraft.world.level.block.PitcherCropBlock.AGE);
				if (age < net.minecraft.world.level.block.PitcherCropBlock.MAX_AGE && Math.max(worldLight, localBlk) >= 9) {
					int bIdx = findVoxelIndex(v.lx(), v.ly() - 1, v.lz());
					boolean moist = bIdx >= 0
						&& Block.stateById(voxels.get(bIdx).blockStateId()).is(Blocks.FARMLAND)
						&& Block.stateById(voxels.get(bIdx).blockStateId()).getValue(BlockStateProperties.MOISTURE) > 0;
					if (rng.nextInt(moist ? 12 : 28) == 0) {
						BlockState next = bs.setValue(net.minecraft.world.level.block.PitcherCropBlock.AGE, age + 1);
						voxels.set(i, new ModPayloads.VoxelEntry(v.lx(), v.ly(), v.lz(), Block.getId(next), v.flags()));
						anyChanged = true;
					}
				}
			} else if (bs.is(Blocks.SUGAR_CANE) && findVoxelIndex(v.lx(), v.ly() + 1, v.lz()) < 0) {
				int height = 1;
				while (height < 3 && findVoxelIndex(v.lx(), v.ly() - height, v.lz()) >= 0
					&& Block.stateById(voxels.get(findVoxelIndex(v.lx(), v.ly() - height, v.lz())).blockStateId()).is(Blocks.SUGAR_CANE)) {
					height++;
				}
				if (height < 3 && rng.nextInt(16) == 0 && voxels.size() < PhysicsHelmBlock.MAX_VOXELS) {
					BlockState cane = Blocks.SUGAR_CANE.defaultBlockState();
					voxels.add(new ModPayloads.VoxelEntry(v.lx(), (short) (v.ly() + 1), v.lz(), Block.getId(cane), PhysicsHelmBlock.flagsFor(cane, v.ly() + 1, bs)));
					anyChanged = true;
				}
			}
		}
		if (anyChanged) {
			dirtyPalette = true;
			broadcastSync(false);
		}
	}

	private void tickVesselLogistics(ServerLevel serverLevel) {
		if ((this.tickCount & 7) != 0) {
			return;
		}
		ensureFunctionalVoxelIndex();
		int[] indices = cachedHopperIndices;
		if (indices.length == 0) {
			return;
		}
		for (int i : indices) {
			ModPayloads.VoxelEntry v = voxels.get(i);
			BlockState bs = Block.stateById(v.blockStateId());
			if (!(bs.getBlock() instanceof net.minecraft.world.level.block.HopperBlock)
				|| !bs.getValue(net.minecraft.world.level.block.HopperBlock.ENABLED)) {
				continue;
			}
			long hKey = HullPocketHelper.packPos(v.lx(), v.ly(), v.lz());
			SimpleContainer hopperInv = storageContainers.computeIfAbsent(hKey, k -> new SimpleContainer(5));
			// Pull 1 item from container above
			SimpleContainer above = storageContainers.get(HullPocketHelper.packPos(v.lx(), v.ly() + 1, v.lz()));
			if (above != null) {
				for (int s = 0; s < above.getContainerSize(); s++) {
					ItemStack cur = above.getItem(s);
					if (!cur.isEmpty()) {
						ItemStack one = cur.copyWithCount(1);
						if (insertIntoContainer(hopperInv, one).isEmpty()) {
							cur.shrink(1);
							break;
						}
					}
				}
			}
			// Push 1 item into facing container
			Direction dir = bs.getValue(net.minecraft.world.level.block.HopperBlock.FACING);
			SimpleContainer target = storageContainers.get(HullPocketHelper.packPos(v.lx() + dir.getStepX(), v.ly() + dir.getStepY(), v.lz() + dir.getStepZ()));
			if (target != null) {
				for (int s = 0; s < hopperInv.getContainerSize(); s++) {
					ItemStack cur = hopperInv.getItem(s);
					if (!cur.isEmpty()) {
						ItemStack one = cur.copyWithCount(1);
						if (insertIntoContainer(target, one).isEmpty()) {
							cur.shrink(1);
							break;
						}
					}
				}
			}
		}
	}

	private void clearIntersectingSeaweed(ServerLevel serverLevel) {
		if ((this.tickCount & 3) != 0 || isWreck || dryPockets.dryColumns().isEmpty()) {
			return;
		}
		Vector3f wp = new Vector3f();
		BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
		BlockState water = Blocks.WATER.defaultBlockState();
		for (HullPocketHelper.DryColumn col : dryPockets.dryColumns()) {
			for (int ly = col.minDryY() - 1; ly <= col.maxDryY(); ly++) {
				wp.set(col.lx(), ly, col.lz()).sub(comLocal).rotate(rotation).add((float) getX(), (float) getY(), (float) getZ());
				cursor.set(Math.floor(wp.x), Math.floor(wp.y), Math.floor(wp.z));
				BlockState bs = serverLevel.getBlockState(cursor);
				if (isSeaweedBlock(bs)) {
					serverLevel.setBlock(cursor, water, Block.UPDATE_CLIENTS);
					if (bs.is(Blocks.TALL_SEAGRASS)) {
						BlockPos above = cursor.above();
						if (serverLevel.getBlockState(above).is(Blocks.TALL_SEAGRASS)) {
							serverLevel.setBlock(above, water, Block.UPDATE_CLIENTS);
						}
						BlockPos below = cursor.below();
						if (serverLevel.getBlockState(below).is(Blocks.TALL_SEAGRASS)) {
							serverLevel.setBlock(below, water, Block.UPDATE_CLIENTS);
						}
					} else if (bs.is(Blocks.KELP) || bs.is(Blocks.KELP_PLANT)) {
						// Clear detached upper kelp stalk silently (no drops, no neighbor-update pops).
						BlockPos up = cursor.above();
						for (int k = 0; k < 6; k++) {
							BlockState upState = serverLevel.getBlockState(up);
							if (!upState.is(Blocks.KELP) && !upState.is(Blocks.KELP_PLANT)) {
								break;
							}
							serverLevel.setBlock(up, water, Block.UPDATE_CLIENTS);
							up = up.above();
						}
					}
				}
			}
		}
	}

	private static boolean isSeaweedBlock(BlockState bs) {
		return bs.is(Blocks.KELP)
			|| bs.is(Blocks.KELP_PLANT)
			|| bs.is(Blocks.SEAGRASS)
			|| bs.is(Blocks.TALL_SEAGRASS);
	}

	private void tickVesselParticles(ServerLevel serverLevel) {
		if ((this.tickCount & 3) != 0 || voxels.isEmpty()) {
			return;
		}
		Vector3f wp = new Vector3f();
		Vector3f exhaust = new Vector3f();
		for (ModPayloads.VoxelEntry v : voxels) {
			int flags = v.flags();
			boolean isAirProp = (flags & (PhysicsHelmBlock.FLAG_AIR_PROP | PhysicsHelmBlock.FLAG_POWER_ACTIVE))
				== (PhysicsHelmBlock.FLAG_AIR_PROP | PhysicsHelmBlock.FLAG_POWER_ACTIVE);
			boolean isWaterProp = (flags & (PhysicsHelmBlock.FLAG_PROP | PhysicsHelmBlock.FLAG_POWER_ACTIVE))
				== (PhysicsHelmBlock.FLAG_PROP | PhysicsHelmBlock.FLAG_POWER_ACTIVE);
			boolean isHeatedBalloon = (flags & PhysicsHelmBlock.FLAG_BALLOON) != 0 && ((flags >> 16) & 0xF) >= 8;
			if (!isAirProp && !isWaterProp && !isHeatedBalloon) {
				continue;
			}

			wp.set(v.lx(), v.ly(), v.lz()).sub(comLocal).rotate(rotation).add((float) getX(), (float) getY(), (float) getZ());
			int pwr = (flags >> 16) & 0xF;
			float frac = pwr > 0 ? (pwr / 15.0f) : 1.0f;

			if (isAirProp) {
				decodeExhaustVector(flags, exhaust);
				exhaust.rotate(rotation).mul(0.25f + 0.45f * frac);
				serverLevel.sendParticles(
					ParticleTypes.CLOUD,
					wp.x, wp.y, wp.z,
					1,
					exhaust.x * 0.25, exhaust.y * 0.25, exhaust.z * 0.25,
					0.04 * frac
				);
			} else if (isWaterProp && wp.y <= seaLevel + 0.5f) {
				serverLevel.sendParticles(
					ParticleTypes.BUBBLE,
					wp.x, wp.y, wp.z,
					1 + (int) (frac * 2.0f),
					0.15, 0.1, 0.15,
					0.03
				);
			} else if (isHeatedBalloon && (this.tickCount & 15) == 0) {
				serverLevel.sendParticles(
					ParticleTypes.CAMPFIRE_COSY_SMOKE,
					wp.x, wp.y + 0.55, wp.z,
					1,
					0.12, 0.05, 0.12,
					0.01
				);
			}
		}
	}

	private static void decodeExhaustVector(int flags, Vector3f out) {
		int dirBits = (flags >> 10) & 0x7;
		switch (dirBits) {
			case 1 -> out.set(-1, 0, 0);
			case 2 -> out.set(0, 0, -1);
			case 3 -> out.set(1, 0, 0);
			case 4 -> out.set(0, 1, 0);
			case 5 -> out.set(0, -1, 0);
			default -> out.set(0, 0, 1);
		}
		// Exhaust is opposite to thrust direction; if FLAG_EXHAUST_OPPOSITE is set, thrust is -facing, so exhaust is +facing
		if ((flags & PhysicsHelmBlock.FLAG_EXHAUST_OPPOSITE) == 0) {
			out.negate();
		}
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	private void tickVesselFurnaces(ServerLevel serverLevel) {
		if (furnaceStates.isEmpty()) {
			return;
		}
		ensureFunctionalVoxelIndex();
		int[] indices = cachedFurnaceIndices;
		if (indices.length == 0) {
			return;
		}
		boolean anyLitChanged = false;
		for (int i : indices) {
			ModPayloads.VoxelEntry v = voxels.get(i);
			BlockState bs = Block.stateById(v.blockStateId());
			if (!(bs.getBlock() instanceof AbstractFurnaceBlock)) {
				continue;
			}
			long fKey = HullPocketHelper.packPos(v.lx(), v.ly(), v.lz());
			VesselFurnaceState fs = furnaceStates.get(fKey);
			if (fs == null) {
				continue;
			}
			ItemStack input = fs.container.getItem(0);
			ItemStack output = fs.container.getItem(2);
			net.minecraft.world.item.crafting.RecipeType rType = bs.getBlock() instanceof net.minecraft.world.level.block.BlastFurnaceBlock
				? net.minecraft.world.item.crafting.RecipeType.BLASTING
				: (bs.getBlock() instanceof net.minecraft.world.level.block.SmokerBlock
					? net.minecraft.world.item.crafting.RecipeType.SMOKING
					: net.minecraft.world.item.crafting.RecipeType.SMELTING);
			ItemStack result = ItemStack.EMPTY;
			int cookTotal = 200;
			boolean canSmelt = false;
			if (!input.isEmpty()) {
				var rInput = new net.minecraft.world.item.crafting.SingleRecipeInput(input);
				java.util.Optional<net.minecraft.world.item.crafting.RecipeHolder<net.minecraft.world.item.crafting.AbstractCookingRecipe>> match =
					serverLevel.recipeAccess().getRecipeFor(rType, rInput, serverLevel);
				if (match.isPresent()) {
					var cooking = match.get().value();
					result = cooking.assemble(rInput);
					cookTotal = cooking.cookingTime();
					if (!result.isEmpty()) {
						if (output.isEmpty()) {
							canSmelt = true;
						} else if (ItemStack.isSameItemSameComponents(output, result)
							&& output.getCount() + result.getCount() <= output.getMaxStackSize()) {
							canSmelt = true;
						}
					}
				}
			}

			if (fs.litTime > 0) {
				fs.litTime--;
			}
			if (fs.litTime == 0 && canSmelt) {
				ItemStack fuel = fs.container.getItem(1);
				int burn = getFuelBurnTicks(fuel);
				if (burn > 0) {
					fs.litTime = burn;
					fs.litDuration = burn;
					if (fuel.is(Items.LAVA_BUCKET)) {
						fs.container.setItem(1, new ItemStack(Items.BUCKET));
					} else {
						fuel.shrink(1);
					}
				}
			}
			if (fs.litTime > 0 && canSmelt) {
				fs.cookingTotalTime = cookTotal;
				fs.cookingProgress++;
				if (fs.cookingProgress >= fs.cookingTotalTime) {
					fs.cookingProgress = 0;
					input.shrink(1);
					if (output.isEmpty()) {
						fs.container.setItem(2, result.copy());
					} else {
						output.grow(result.getCount());
					}
				}
			} else {
				fs.cookingProgress = 0;
			}
			boolean shouldBeLit = fs.litTime > 0;
			boolean wasLit = bs.getValue(AbstractFurnaceBlock.LIT);
			if (shouldBeLit != wasLit) {
				bs = bs.setValue(AbstractFurnaceBlock.LIT, shouldBeLit);
				int flags = shouldBeLit
					? (v.flags() | PhysicsHelmBlock.FLAG_POWER_ACTIVE)
					: (v.flags() & ~PhysicsHelmBlock.FLAG_POWER_ACTIVE);
				voxels.set(i, new ModPayloads.VoxelEntry(v.lx(), v.ly(), v.lz(), Block.getId(bs), flags));
				anyLitChanged = true;
			}
		}
		if (anyLitChanged) {
			syncRebuildAfterEdit(serverLevel);
		}
	}

	private void tickVesselBrewing(ServerLevel serverLevel) {
		if (brewingStates.isEmpty()) {
			return;
		}
		ensureFunctionalVoxelIndex();
		int[] indices = cachedBrewingIndices;
		if (indices.length == 0) {
			return;
		}
		for (int i : indices) {
			ModPayloads.VoxelEntry v = voxels.get(i);
			BlockState bs = Block.stateById(v.blockStateId());
			if (!(bs.getBlock() instanceof net.minecraft.world.level.block.BrewingStandBlock)) {
				continue;
			}
			long bKey = HullPocketHelper.packPos(v.lx(), v.ly(), v.lz());
			VesselBrewingState bState = brewingStates.get(bKey);
			if (bState == null) {
				continue;
			}
			ItemStack blaze = bState.container.getItem(4);
			if (bState.fuel <= 0 && blaze.is(Items.BLAZE_POWDER)) {
				bState.fuel = 20;
				blaze.shrink(1);
			}
			ItemStack reagent = bState.container.getItem(3);
			boolean brewable = false;
			if (bState.fuel > 0 && !reagent.isEmpty()) {
				for (int s = 0; s < 3; s++) {
					ItemStack bottle = bState.container.getItem(s);
					if (!bottle.isEmpty()) {
						var bIn = new net.minecraft.world.item.crafting.BrewingInput(bottle, reagent);
						if (serverLevel.recipeAccess().getRecipeFor(net.minecraft.world.item.crafting.RecipeType.BREWING, bIn, serverLevel).isPresent()) {
							brewable = true;
							break;
						}
					}
				}
			}
			if (brewable) {
				if (bState.brewTime <= 0) {
					bState.brewTime = 400;
				} else {
					bState.brewTime--;
					if (bState.brewTime == 0) {
						for (int s = 0; s < 3; s++) {
							ItemStack bottle = bState.container.getItem(s);
							if (!bottle.isEmpty()) {
								var bIn = new net.minecraft.world.item.crafting.BrewingInput(bottle, reagent);
								var match = serverLevel.recipeAccess().getRecipeFor(net.minecraft.world.item.crafting.RecipeType.BREWING, bIn, serverLevel);
								if (match.isPresent()) {
									bState.container.setItem(s, match.get().value().assemble(bIn));
								}
							}
						}
						reagent.shrink(1);
						bState.fuel--;
						serverLevel.playSound(null, getX(), getY(), getZ(), SoundEvents.BREWING_STAND_BREW, SoundSource.BLOCKS, 0.8f, 1.0f);
					}
				}
			} else {
				bState.brewTime = 0;
			}
		}
	}

	private void tickVesselCampfires(ServerLevel serverLevel) {
		if (campfireContainers.isEmpty()) {
			return;
		}
		ensureFunctionalVoxelIndex();
		int[] indices = cachedCampfireIndices;
		if (indices.length == 0) {
			return;
		}
		Vector3f dropWorld = new Vector3f();
		for (int i : indices) {
			ModPayloads.VoxelEntry v = voxels.get(i);
			BlockState bs = Block.stateById(v.blockStateId());
			if (!(bs.getBlock() instanceof net.minecraft.world.level.block.CampfireBlock)
				|| !bs.getValue(net.minecraft.world.level.block.CampfireBlock.LIT)) {
				continue;
			}
			long cKey = HullPocketHelper.packPos(v.lx(), v.ly(), v.lz());
			SimpleContainer cc = campfireContainers.get(cKey);
			int[] times = campfireTimers.get(cKey);
			if (cc == null || times == null) {
				continue;
			}
			for (int s = 0; s < 4; s++) {
				ItemStack item = cc.getItem(s);
				if (item.isEmpty()) {
					continue;
				}
				times[s]++;
				if (times[s] >= Math.max(1, times[s + 4])) {
					var cIn = new net.minecraft.world.item.crafting.SingleRecipeInput(item);
					var match = serverLevel.recipeAccess().getRecipeFor(net.minecraft.world.item.crafting.RecipeType.CAMPFIRE_COOKING, cIn, serverLevel);
					ItemStack out = match.isPresent() ? match.get().value().assemble(cIn) : item.copy();
					cc.setItem(s, ItemStack.EMPTY);
					times[s] = 0;
					dropWorld.set(v.lx() - comLocal.x, v.ly() - comLocal.y, v.lz() - comLocal.z)
						.rotate(rotation)
						.add((float) getX(), (float) getY() + 0.5f, (float) getZ());
					serverLevel.addFreshEntity(new net.minecraft.world.entity.item.ItemEntity(serverLevel, dropWorld.x, dropWorld.y, dropWorld.z, out));
				}
			}
		}
	}

	@Override
	public boolean isPickable() {
		return true;
	}

	@Override
	protected void defineSynchedData(SynchedEntityData.Builder builder) {
		builder.define(DATA_BREAK_POS, 0L);
		builder.define(DATA_BREAK_STAGE, -1);
	}

	public long getBreakPosKey() {
		return this.entityData.get(DATA_BREAK_POS);
	}

	public int getBreakStage() {
		return this.entityData.get(DATA_BREAK_STAGE);
	}

	@Override
	protected void readAdditionalSaveData(ValueInput input) {
		this.bodyId = 0L; // Rehydrate a fresh SimWorld body on load
		this.rotation.set(
			input.getFloatOr("RotX", 0.0f),
			input.getFloatOr("RotY", 0.0f),
			input.getFloatOr("RotZ", 0.0f),
			input.getFloatOr("RotW", 1.0f)
		).normalize();
		this.linVel.set(
			input.getFloatOr("VelX", 0.0f),
			input.getFloatOr("VelY", 0.0f),
			input.getFloatOr("VelZ", 0.0f)
		);
		this.angVel.set(
			input.getFloatOr("AngX", 0.0f),
			input.getFloatOr("AngY", 0.0f),
			input.getFloatOr("AngZ", 0.0f)
		);

		this.voxels.clear();
		this.cachedMapFootprint = null;
		int[] packed = input.getIntArray("Voxels").orElse(new int[0]);
		for (int i = 0; i + 4 < packed.length; i += 5) {
			this.voxels.add(new ModPayloads.VoxelEntry(
				(short) packed[i],
				(short) packed[i + 1],
				(short) packed[i + 2],
				packed[i + 3],
				packed[i + 4]
			));
		}
		recomputeComLocal();
		updateWorldBoundingBox();
		this.dirtyPalette = true;
		this.solidVoxelSetDirty = true;
		this.functionalVoxelIndexDirty = true;
		exposedVoxelsDirty = true;
		localBlockLightsDirty = true;
		this.cachedMapFootprint = null;

		this.storageContainers.clear();
		for (ValueInput child : input.childrenListOrEmpty("VesselStorages")) {
			long posKey = child.getLongOr("Pos", 0L);
			SimpleContainer sc = new SimpleContainer(27);
			net.minecraft.world.ContainerHelper.loadAllItems(child, sc.getItems());
			this.storageContainers.put(posKey, sc);
		}
		this.furnaceStates.clear();
		for (ValueInput child : input.childrenListOrEmpty("VesselFurnaces")) {
			long posKey = child.getLongOr("Pos", 0L);
			VesselFurnaceState fs = new VesselFurnaceState();
			fs.litTime = child.getIntOr("LitTime", 0);
			fs.litDuration = child.getIntOr("LitDuration", 0);
			fs.cookingProgress = child.getIntOr("CookingProgress", 0);
			fs.cookingTotalTime = child.getIntOr("CookingTotalTime", 200);
			net.minecraft.world.ContainerHelper.loadAllItems(child, fs.container.getItems());
			this.furnaceStates.put(posKey, fs);
		}
		this.brewingStates.clear();
		for (ValueInput child : input.childrenListOrEmpty("VesselBrewings")) {
			long posKey = child.getLongOr("Pos", 0L);
			VesselBrewingState bs = new VesselBrewingState();
			bs.brewTime = child.getIntOr("BrewTime", 0);
			bs.fuel = child.getIntOr("Fuel", 0);
			net.minecraft.world.ContainerHelper.loadAllItems(child, bs.container.getItems());
			this.brewingStates.put(posKey, bs);
		}
		this.signTexts.clear();
		for (ValueInput child : input.childrenListOrEmpty("VesselSigns")) {
			long posKey = child.getLongOr("Pos", 0L);
			String[] lines = new String[]{
				child.getStringOr("L0", ""),
				child.getStringOr("L1", ""),
				child.getStringOr("L2", ""),
				child.getStringOr("L3", "")
			};
			this.signTexts.put(posKey, lines);
		}
		this.jukeboxRecords.clear();
		for (ValueInput child : input.childrenListOrEmpty("VesselJukeboxes")) {
			long posKey = child.getLongOr("Pos", 0L);
			child.read("Record", ItemStack.CODEC).ifPresent(rec -> {
				if (!rec.isEmpty()) {
					this.jukeboxRecords.put(posKey, rec);
				}
			});
		}
		this.campfireContainers.clear();
		this.campfireTimers.clear();
		for (ValueInput child : input.childrenListOrEmpty("VesselCampfires")) {
			long posKey = child.getLongOr("Pos", 0L);
			SimpleContainer cc = new SimpleContainer(4);
			net.minecraft.world.ContainerHelper.loadAllItems(child, cc.getItems());
			this.campfireContainers.put(posKey, cc);
			int[] times = child.getIntArray("Times").orElse(new int[8]);
			if (times.length < 8) {
				times = java.util.Arrays.copyOf(times, 8);
			}
			this.campfireTimers.put(posKey, times);
		}
	}

	@Override
	protected void addAdditionalSaveData(ValueOutput output) {
		output.putFloat("RotX", rotation.x);
		output.putFloat("RotY", rotation.y);
		output.putFloat("RotZ", rotation.z);
		output.putFloat("RotW", rotation.w);
		output.putFloat("VelX", linVel.x);
		output.putFloat("VelY", linVel.y);
		output.putFloat("VelZ", linVel.z);
		output.putFloat("AngX", angVel.x);
		output.putFloat("AngY", angVel.y);
		output.putFloat("AngZ", angVel.z);

		int[] packed = new int[voxels.size() * 5];
		for (int i = 0; i < voxels.size(); i++) {
			ModPayloads.VoxelEntry v = voxels.get(i);
			int base = i * 5;
			packed[base] = v.lx();
			packed[base + 1] = v.ly();
			packed[base + 2] = v.lz();
			packed[base + 3] = v.blockStateId();
			packed[base + 4] = v.flags();
		}
		output.putIntArray("Voxels", packed);

		if (!storageContainers.isEmpty()) {
			ValueOutput.ValueOutputList storageList = output.childrenList("VesselStorages");
			for (Map.Entry<Long, SimpleContainer> e : storageContainers.entrySet()) {
				ValueOutput child = storageList.addChild();
				child.putLong("Pos", e.getKey());
				net.minecraft.world.ContainerHelper.saveAllItems(child, e.getValue().getItems());
			}
		}
		if (!furnaceStates.isEmpty()) {
			ValueOutput.ValueOutputList furnaceList = output.childrenList("VesselFurnaces");
			for (Map.Entry<Long, VesselFurnaceState> e : furnaceStates.entrySet()) {
				ValueOutput child = furnaceList.addChild();
				child.putLong("Pos", e.getKey());
				VesselFurnaceState fs = e.getValue();
				child.putInt("LitTime", fs.litTime);
				child.putInt("LitDuration", fs.litDuration);
				child.putInt("CookingProgress", fs.cookingProgress);
				child.putInt("CookingTotalTime", fs.cookingTotalTime);
				net.minecraft.world.ContainerHelper.saveAllItems(child, fs.container.getItems());
			}
		}
		if (!brewingStates.isEmpty()) {
			ValueOutput.ValueOutputList brewList = output.childrenList("VesselBrewings");
			for (Map.Entry<Long, VesselBrewingState> e : brewingStates.entrySet()) {
				ValueOutput child = brewList.addChild();
				child.putLong("Pos", e.getKey());
				VesselBrewingState bs = e.getValue();
				child.putInt("BrewTime", bs.brewTime);
				child.putInt("Fuel", bs.fuel);
				net.minecraft.world.ContainerHelper.saveAllItems(child, bs.container.getItems());
			}
		}
		if (!signTexts.isEmpty()) {
			ValueOutput.ValueOutputList signList = output.childrenList("VesselSigns");
			for (Map.Entry<Long, String[]> e : signTexts.entrySet()) {
				ValueOutput child = signList.addChild();
				child.putLong("Pos", e.getKey());
				String[] lines = e.getValue();
				child.putString("L0", lines[0] != null ? lines[0] : "");
				child.putString("L1", lines[1] != null ? lines[1] : "");
				child.putString("L2", lines[2] != null ? lines[2] : "");
				child.putString("L3", lines[3] != null ? lines[3] : "");
			}
		}
		if (!jukeboxRecords.isEmpty()) {
			ValueOutput.ValueOutputList jukeList = output.childrenList("VesselJukeboxes");
			for (Map.Entry<Long, ItemStack> e : jukeboxRecords.entrySet()) {
				if (e.getValue() != null && !e.getValue().isEmpty()) {
					ValueOutput child = jukeList.addChild();
					child.putLong("Pos", e.getKey());
					child.store("Record", ItemStack.CODEC, e.getValue());
				}
			}
		}
		if (!campfireContainers.isEmpty()) {
			ValueOutput.ValueOutputList cfList = output.childrenList("VesselCampfires");
			for (Map.Entry<Long, SimpleContainer> e : campfireContainers.entrySet()) {
				ValueOutput child = cfList.addChild();
				child.putLong("Pos", e.getKey());
				net.minecraft.world.ContainerHelper.saveAllItems(child, e.getValue().getItems());
				int[] times = campfireTimers.get(e.getKey());
				if (times != null) {
					child.putIntArray("Times", times);
				}
			}
		}
	}

	public void importSignOnAssemble(int lx, int ly, int lz, net.minecraft.world.level.block.entity.SignBlockEntity sbe) {
		long key = HullPocketHelper.packPos(lx, ly, lz);
		var front = sbe.getText(net.minecraft.world.level.block.entity.SignTextSlot.FRONT);
		var msgs = front.getMessages(false);
		String[] lines = new String[4];
		boolean any = false;
		for (int i = 0; i < 4 && i < msgs.size(); i++) {
			String s = msgs.get(i).getString();
			lines[i] = s != null ? s : "";
			if (!lines[i].isEmpty()) {
				any = true;
			}
		}
		if (any) {
			signTexts.put(key, lines);
		}
	}

	public void importContainerOnAssemble(int lx, int ly, int lz, BlockState bs, net.minecraft.world.Container worldContainer) {
		long key = HullPocketHelper.packPos(lx, ly, lz);
		if (bs.getBlock() instanceof AbstractFurnaceBlock) {
			VesselFurnaceState fs = furnaceStates.computeIfAbsent(key, k -> new VesselFurnaceState());
			int n = Math.min(fs.container.getContainerSize(), worldContainer.getContainerSize());
			for (int i = 0; i < n; i++) {
				fs.container.setItem(i, worldContainer.getItem(i).copy());
			}
		} else if (bs.getBlock() instanceof net.minecraft.world.level.block.BrewingStandBlock) {
			VesselBrewingState bState = brewingStates.computeIfAbsent(key, k -> new VesselBrewingState());
			int n = Math.min(bState.container.getContainerSize(), worldContainer.getContainerSize());
			for (int i = 0; i < n; i++) {
				bState.container.setItem(i, worldContainer.getItem(i).copy());
			}
		} else if (bs.getBlock() instanceof net.minecraft.world.level.block.ChestBlock
			|| bs.getBlock() instanceof net.minecraft.world.level.block.BarrelBlock
			|| bs.getBlock() instanceof net.minecraft.world.level.block.ShulkerBoxBlock) {
			SimpleContainer sc = storageContainers.computeIfAbsent(key, k -> new SimpleContainer(27));
			int n = Math.min(sc.getContainerSize(), worldContainer.getContainerSize());
			for (int i = 0; i < n; i++) {
				sc.setItem(i, worldContainer.getItem(i).copy());
			}
		}
	}

	public void importJukeboxOnAssemble(int lx, int ly, int lz, ItemStack record) {
		if (record != null && !record.isEmpty()) {
			jukeboxRecords.put(HullPocketHelper.packPos(lx, ly, lz), record.copyWithCount(1));
		}
	}

	public void importCampfireOnAssemble(int lx, int ly, int lz, List<ItemStack> items) {
		long key = HullPocketHelper.packPos(lx, ly, lz);
		SimpleContainer cc = campfireContainers.computeIfAbsent(key, k -> new SimpleContainer(4));
		int[] times = campfireTimers.computeIfAbsent(key, k -> new int[8]);
		for (int i = 0; i < 4 && i < items.size(); i++) {
			ItemStack st = items.get(i);
			if (st != null && !st.isEmpty()) {
				cc.setItem(i, st.copy());
				times[i] = 0;
				times[i + 4] = 600;
			}
		}
	}

	public long getBodyId() {
		return bodyId;
	}

	public List<ModPayloads.VoxelEntry> getVoxels() {
		return voxels;
	}

	public LongOpenHashSet getSolidVoxelSet() {
		if (solidVoxelSetDirty) {
			solidVoxelSet.clear();
			for (ModPayloads.VoxelEntry v : voxels) {
				if ((v.flags() & PhysicsHelmBlock.FLAG_SOLID) != 0) {
					solidVoxelSet.add(HullPocketHelper.packPos(v.lx(), v.ly(), v.lz()));
				}
			}
			solidVoxelSetDirty = false;
		}
		return solidVoxelSet;
	}

	/**
	 * Returns an immutable snapshot of surface-exposed or non-opaque voxels for rendering,
	 * skipping interior full-cube opaque blocks surrounded on all 6 faces by opaque occluders.
	 */
	public List<ModPayloads.VoxelEntry> getExposedVoxels() {
		if (!exposedVoxelsDirty) {
			return exposedVoxels;
		}
		if (voxels.isEmpty()) {
			exposedVoxels = List.of();
			exposedVoxelsDirty = false;
			return exposedVoxels;
		}
		LongOpenHashSet opaqueOccluders = new LongOpenHashSet(voxels.size());
		for (ModPayloads.VoxelEntry v : voxels) {
			var bs = Block.stateById(v.blockStateId());
			if (!bs.isAir() && bs.canOcclude() && bs.isSolidRender() && Block.isShapeFullBlock(bs.getOcclusionShape())) {
				opaqueOccluders.add(HullPocketHelper.packPos(v.lx(), v.ly(), v.lz()));
			}
		}
		List<ModPayloads.VoxelEntry> exposed = new ArrayList<>(voxels.size());
		for (ModPayloads.VoxelEntry v : voxels) {
			int lx = v.lx(), ly = v.ly(), lz = v.lz();
			if (!opaqueOccluders.contains(HullPocketHelper.packPos(lx, ly, lz))) {
				exposed.add(v);
				continue;
			}
			if (!opaqueOccluders.contains(HullPocketHelper.packPos(lx + 1, ly, lz))
				|| !opaqueOccluders.contains(HullPocketHelper.packPos(lx - 1, ly, lz))
				|| !opaqueOccluders.contains(HullPocketHelper.packPos(lx, ly + 1, lz))
				|| !opaqueOccluders.contains(HullPocketHelper.packPos(lx, ly - 1, lz))
				|| !opaqueOccluders.contains(HullPocketHelper.packPos(lx, ly, lz + 1))
				|| !opaqueOccluders.contains(HullPocketHelper.packPos(lx, ly, lz - 1))) {
				exposed.add(v);
			}
		}
		List<ModPayloads.VoxelEntry> immutable = List.copyOf(exposed);
		this.exposedVoxels = immutable;
		this.exposedVoxelsDirty = false;
		return immutable;
	}

	/**
	 * Returns a cached per-voxel block light map (0..15) propagated via 6-neighbor BFS
	 * from any light-emitting blocks on the vessel (torches, lanterns, glowstone, etc.).
	 * Opaque full-cube hull blocks receive surface light from adjacent air but block propagation through walls.
	 */
	public Long2IntOpenHashMap getLocalBlockLights() {
		if (!localBlockLightsDirty) {
			return localBlockLights;
		}
		Long2IntOpenHashMap map = new Long2IntOpenHashMap();
		if (voxels.isEmpty()) {
			this.localBlockLights = map;
			this.localSkyLights = new Long2IntOpenHashMap();
			this.localBlockLightsDirty = false;
			return map;
		}
		int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
		int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
		LongOpenHashSet opaqueOccluders = new LongOpenHashSet(voxels.size());
		it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<BlockState> stateByKey =
			new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>(voxels.size() * 2);
		LongArrayFIFOQueue queue = new LongArrayFIFOQueue();

		for (ModPayloads.VoxelEntry v : voxels) {
			int lx = v.lx(), ly = v.ly(), lz = v.lz();
			if (lx < minX) minX = lx;
			if (ly < minY) minY = ly;
			if (lz < minZ) minZ = lz;
			if (lx > maxX) maxX = lx;
			if (ly > maxY) maxY = ly;
			if (lz > maxZ) maxZ = lz;

			var bs = Block.stateById(v.blockStateId());
			if (bs.isAir()) {
				continue;
			}
			long key = HullPocketHelper.packPos(lx, ly, lz);
			stateByKey.put(key, bs);
			if (bs.canOcclude() && bs.isSolidRender() && Block.isShapeFullBlock(bs.getOcclusionShape())) {
				opaqueOccluders.add(key);
			}
			int emission = bs.getLightEmission();
			if (emission > 0) {
				int prev = map.getOrDefault(key, 0);
				if (emission > prev) {
					map.put(key, emission);
					queue.enqueue(key);
				}
			}
		}

		final int bMinX = minX - 14, bMaxX = maxX + 14;
		final int bMinY = minY - 14, bMaxY = maxY + 14;
		final int bMinZ = minZ - 14, bMaxZ = maxZ + 14;
		final Direction[] dirs = Direction.values();

		if (!queue.isEmpty()) {
			while (!queue.isEmpty()) {
				long key = queue.dequeueLong();
				int level = map.getOrDefault(key, 0);
				if (level <= 1) {
					continue;
				}
				int x = ((int) (key >> 40) << 12) >> 12;
				int y = ((int) (key >> 20) << 12) >> 12;
				int z = ((int) key << 12) >> 12;
				BlockState fromState = stateByKey.get(key);

				for (Direction dir : dirs) {
					int nx = x + dir.getStepX();
					int ny = y + dir.getStepY();
					int nz = z + dir.getStepZ();
					if (nx < bMinX || nx > bMaxX || ny < bMinY || ny > bMaxY || nz < bMinZ || nz > bMaxZ) {
						continue;
					}
					long nKey = HullPocketHelper.packPos(nx, ny, nz);
					BlockState toState = stateByKey.get(nKey);
					if (opaqueOccluders.contains(nKey)) {
						int prev = map.getOrDefault(nKey, 0);
						if (level - 1 > prev) {
							map.put(nKey, level - 1);
						}
						continue;
					}
					var fromFace = (fromState != null && fromState.canOcclude())
						? fromState.getFaceOcclusionShape(dir)
						: net.minecraft.world.phys.shapes.Shapes.empty();
					var toFace = (toState != null && toState.canOcclude())
						? toState.getFaceOcclusionShape(dir.getOpposite())
						: net.minecraft.world.phys.shapes.Shapes.empty();
					if (net.minecraft.world.phys.shapes.Shapes.faceShapeOccludes(fromFace, toFace)) {
						continue;
					}
					int targetLevel = level - 1;
					if (targetLevel <= 0) {
						continue;
					}
					int prev = map.getOrDefault(nKey, 0);
					if (targetLevel > prev) {
						map.put(nKey, targetLevel);
						queue.enqueue(nKey);
					}
				}
			}
		}

		// Local sky-light propagation: scan columns downward from open sky, then diffuse
		// horizontally/downward into cabins, doorways, and hatches using face occlusion.
		final int sMinX = minX - 2, sMaxX = maxX + 2;
		final int sMinY = minY - 2, sMaxY = maxY + 2;
		final int sMinZ = minZ - 2, sMaxZ = maxZ + 2;
		Long2IntOpenHashMap skyMap = new Long2IntOpenHashMap((sMaxX - sMinX + 1) * (sMaxZ - sMinZ + 1) * 4);
		skyMap.defaultReturnValue(0);
		LongArrayFIFOQueue skyQueue = new LongArrayFIFOQueue();

		for (int x = sMinX; x <= sMaxX; x++) {
			for (int z = sMinZ; z <= sMaxZ; z++) {
				boolean skyOpen = true;
				BlockState aboveState = null;
				for (int y = sMaxY; y >= sMinY; y--) {
					long key = HullPocketHelper.packPos(x, y, z);
					BlockState bs = stateByKey.get(key);
					if (skyOpen) {
						var fromFace = (aboveState != null && aboveState.canOcclude())
							? aboveState.getFaceOcclusionShape(Direction.DOWN)
							: net.minecraft.world.phys.shapes.Shapes.empty();
						var toFace = (bs != null && bs.canOcclude())
							? bs.getFaceOcclusionShape(Direction.UP)
							: net.minecraft.world.phys.shapes.Shapes.empty();
						if (opaqueOccluders.contains(key) || net.minecraft.world.phys.shapes.Shapes.faceShapeOccludes(fromFace, toFace)) {
							skyOpen = false;
						} else {
							skyMap.put(key, 15);
							skyQueue.enqueue(key);
						}
					}
					aboveState = bs;
				}
			}
		}

		while (!skyQueue.isEmpty()) {
			long key = skyQueue.dequeueLong();
			int level = skyMap.get(key);
			if (level <= 1) {
				continue;
			}
			int x = ((int) (key >> 40) << 12) >> 12;
			int y = ((int) (key >> 20) << 12) >> 12;
			int z = ((int) key << 12) >> 12;
			BlockState fromState = stateByKey.get(key);

			for (Direction dir : dirs) {
				int nx = x + dir.getStepX();
				int ny = y + dir.getStepY();
				int nz = z + dir.getStepZ();
				if (nx < sMinX || nx > sMaxX || ny < sMinY || ny > sMaxY || nz < sMinZ || nz > sMaxZ) {
					continue;
				}
				long nKey = HullPocketHelper.packPos(nx, ny, nz);
				if (opaqueOccluders.contains(nKey)) {
					int prev = skyMap.get(nKey);
					if (level - 1 > prev) {
						skyMap.put(nKey, level - 1);
					}
					continue;
				}
				BlockState toState = stateByKey.get(nKey);
				var fromFace = (fromState != null && fromState.canOcclude())
					? fromState.getFaceOcclusionShape(dir)
					: net.minecraft.world.phys.shapes.Shapes.empty();
				var toFace = (toState != null && toState.canOcclude())
					? toState.getFaceOcclusionShape(dir.getOpposite())
					: net.minecraft.world.phys.shapes.Shapes.empty();
				if (net.minecraft.world.phys.shapes.Shapes.faceShapeOccludes(fromFace, toFace)) {
					continue;
				}
				int targetLevel = (dir == Direction.DOWN && level == 15) ? 15 : (level - 1);
				if (targetLevel > skyMap.get(nKey)) {
					skyMap.put(nKey, targetLevel);
					skyQueue.enqueue(nKey);
				}
			}
		}

		this.localBlockLights = map;
		this.localSkyLights = skyMap;
		this.localBlockLightsDirty = false;
		return map;
	}

	public Long2IntOpenHashMap getLocalSkyLights() {
		if (localBlockLightsDirty) {
			getLocalBlockLights();
		}
		return localSkyLights;
	}

	public Quaternionf getRotation() {
		return rotation;
	}

	public Quaternionf getInterpolatedRotation(float partialTick, Quaternionf dest) {
		return dest.set(prevRotation).slerp(rotation, partialTick).normalize();
	}

	public double getInterpolatedX(float partialTick) {
		return hasClientSync ? net.minecraft.util.Mth.lerp(partialTick, prevRenderPos.x, renderPos.x) : getX();
	}

	public double getInterpolatedY(float partialTick) {
		return hasClientSync ? net.minecraft.util.Mth.lerp(partialTick, prevRenderPos.y, renderPos.y) : getY();
	}

	public double getInterpolatedZ(float partialTick) {
		return hasClientSync ? net.minecraft.util.Mth.lerp(partialTick, prevRenderPos.z, renderPos.z) : getZ();
	}

	public void setBodyId(long bodyId) {
		this.bodyId = bodyId;
	}

	public Vector3f getLinVel() {
		return linVel;
	}

	public Vector3f getAngVel() {
		return angVel;
	}

	public Vector3f getComLocal() {
		return comLocal;
	}

	public int getHfOriginX() {
		return hfOriginX;
	}

	public int getHfOriginZ() {
		return hfOriginZ;
	}

	public int getHfSizeX() {
		return hfSizeX;
	}

	public int getHfSizeZ() {
		return hfSizeZ;
	}

	public float[] getHeightfield() {
		return heightfield;
	}

	public List<ModPayloads.VoxelEntry> getWakeEmitters() {
		return wakeEmitters;
	}

	private void rebuildWakeEmitters() {
		if (voxels.isEmpty()) {
			wakeEmitters = List.of();
			return;
		}
		java.util.Set<Long> solid = new java.util.HashSet<>(voxels.size() * 2);
		for (ModPayloads.VoxelEntry ve : voxels) {
			if ((ve.flags() & 1) != 0) {
				solid.add(HullPocketHelper.packPos(ve.lx(), ve.ly(), ve.lz()));
			}
		}
		List<ModPayloads.VoxelEntry> out = new ArrayList<>();
		for (ModPayloads.VoxelEntry ve : voxels) {
			if ((ve.flags() & 1) == 0) {
				continue;
			}
			boolean isProp = (ve.flags() & PhysicsHelmBlock.FLAG_PROP) != 0;
			if (isProp) {
				out.add(ve);
				continue;
			}
			// Keep only outer horizontal hull shell voxels (skip interior deck/bulkhead blocks)
			if (!solid.contains(HullPocketHelper.packPos(ve.lx() + 1, ve.ly(), ve.lz()))
				|| !solid.contains(HullPocketHelper.packPos(ve.lx() - 1, ve.ly(), ve.lz()))
				|| !solid.contains(HullPocketHelper.packPos(ve.lx(), ve.ly(), ve.lz() + 1))
				|| !solid.contains(HullPocketHelper.packPos(ve.lx(), ve.ly(), ve.lz() - 1))) {
				out.add(ve);
			}
		}
		wakeEmitters = out;
	}

	/**
	 * Samples the vessel's LocalFluid heightfield at (worldX, worldZ) with smooth
	 * 20 Hz -> 60+ FPS temporal interpolation between the previous and latest syncs.
	 */
	public float sampleInterpolatedHeightfield(int worldX, int worldZ, float fallback, long nowNanos) {
		int lx = worldX - hfOriginX;
		int lz = worldZ - hfOriginZ;
		if (lx < 0 || lz < 0 || lx >= hfSizeX || lz >= hfSizeZ || heightfield.length < hfSizeX * hfSizeZ) {
			return fallback;
		}
		float cur = heightfield[lz * hfSizeX + lx];
		if (prevHeightfield.length < prevHfSizeX * prevHfSizeZ || prevHfSizeX <= 0 || prevHfSizeZ <= 0 || lastHfSyncNanos == 0L) {
			return cur;
		}
		int plx = worldX - prevHfOriginX;
		int plz = worldZ - prevHfOriginZ;
		if (plx < 0 || plz < 0 || plx >= prevHfSizeX || plz >= prevHfSizeZ) {
			return cur;
		}
		float prev = prevHeightfield[plz * prevHfSizeX + plx];
		float alpha = Math.max(0.0f, Math.min(1.0f, (nowNanos - lastHfSyncNanos) / 50_000_000.0f));
		return prev + (cur - prev) * alpha;
	}

	public HullPocketHelper.Result getDryPockets() {
		return dryPockets;
	}

	public float getFloodFraction() {
		return floodFraction;
	}

	public float getInteriorWaterY() {
		return interiorWaterY;
	}

	public float getSeaLevel() {
		return seaLevel;
	}

	public float getClientSplashWeight(long nowNanos) {
		if (this.linVel.y < -2.4f) {
			this.clientSplashUntilNanos = nowNanos + 2_000_000_000L;
		}
		long rem = this.clientSplashUntilNanos - nowNanos;
		if (rem <= 0L) {
			return 0.0f;
		}
		return Math.min(1.0f, rem / 2_000_000_000.0f);
	}

	public record MapSpan(float x0, float x1, float z0, float z1, int argb) {
	}

	private volatile List<MapSpan> cachedMapFootprint;

	public List<MapSpan> getMapFootprint(Level level) {
		List<MapSpan> cached = this.cachedMapFootprint;
		if (cached != null) {
			return cached;
		}
		if (this.voxels.isEmpty()) {
			return List.of();
		}
		int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
		int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
		int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
		for (ModPayloads.VoxelEntry ve : this.voxels) {
			if (ve.lx() < minX) minX = ve.lx();
			if (ve.lx() > maxX) maxX = ve.lx();
			if (ve.ly() < minY) minY = ve.ly();
			if (ve.ly() > maxY) maxY = ve.ly();
			if (ve.lz() < minZ) minZ = ve.lz();
			if (ve.lz() > maxZ) maxZ = ve.lz();
		}
		int w = maxX - minX + 1;
		int d = maxZ - minZ + 1;
		int[] topY = new int[w * d];
		int[] topColor = new int[w * d];
		java.util.Arrays.fill(topY, Integer.MIN_VALUE);
		float ySpan = Math.max(1.0f, (float) (maxY - minY));
		for (ModPayloads.VoxelEntry ve : this.voxels) {
			int col = (ve.lz() - minZ) * w + (ve.lx() - minX);
			if (ve.ly() >= topY[col]) {
				BlockState bs = Block.stateById(ve.blockStateId());
				int rgb = bs.getMapColor(level, BlockPos.ZERO).col;
				if (rgb == 0 && (ve.flags() & 1) == 0) {
					continue;
				}
				topY[col] = ve.ly();
				float shade = 0.80f + 0.20f * ((ve.ly() - minY) / ySpan);
				int r = Math.min(255, (int) (((rgb >> 16) & 0xFF) * shade));
				int g = Math.min(255, (int) (((rgb >> 8) & 0xFF) * shade));
				int b = Math.min(255, (int) ((rgb & 0xFF) * shade));
				topColor[col] = (0xFF << 24) | (r << 16) | (g << 8) | b;
			}
		}
		List<MapSpan> spans = new ArrayList<>();
		float cx = this.comLocal.x;
		float cz = this.comLocal.z;
		for (int iz = 0; iz < d; iz++) {
			float z0 = (minZ + iz) - 0.5f - cz;
			float z1 = z0 + 1.0f;
			int ix = 0;
			while (ix < w) {
				int c = topColor[iz * w + ix];
				if (c == 0) {
					ix++;
					continue;
				}
				int start = ix;
				while (ix < w && topColor[iz * w + ix] == c) {
					ix++;
				}
				float x0 = (minX + start) - 0.5f - cx;
				float x1 = (minX + ix) - 0.5f - cx;
				spans.add(new MapSpan(x0, x1, z0, z1, c));
			}
		}
		List<MapSpan> result = List.copyOf(spans);
		this.cachedMapFootprint = result;
		return result;
	}

	public boolean isWreck() {
		return isWreck;
	}
}
