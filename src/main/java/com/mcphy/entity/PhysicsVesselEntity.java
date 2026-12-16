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
	private volatile List<ModPayloads.VoxelEntry> exposedVoxels = List.of();
	private boolean exposedVoxelsDirty = true;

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
		entity.exposedVoxelsDirty = true;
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
		if (!payload.voxels().isEmpty()) {
			this.voxels.clear();
			this.voxels.addAll(payload.voxels());
			this.dryPockets = HullPocketHelper.compute(this.voxels);
			this.solidVoxelSetDirty = true;
		exposedVoxelsDirty = true;
			rebuildWakeEmitters();
		}
		updateWorldBoundingBox();
	}

	@Override
	public void startSeenByPlayer(ServerPlayer player) {
		super.startSeenByPlayer(player);
		if (level() instanceof ServerLevel serverLevel && this.bodyId == 0 && !voxels.isEmpty()) {
			PhysicsWorldManager manager = PhysicsWorldManager.get(serverLevel.getServer());
			if (manager != null) {
				long newId = manager.rehydrateVessel(this);
				if (newId != 0L) {
					this.bodyId = newId;
				}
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
			includePalette ? voxels : List.of()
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
			return InteractionResult.SUCCESS;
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
			if (hit != null && MooringHandler.handleVesselLeadInteract(
				serverLevel, player, held, this,
				hit.voxel.lx(), hit.voxel.ly(), hit.voxel.lz()
			)) {
				return InteractionResult.CONSUME;
			}
		}

		if (player.isShiftKeyDown() && (held.isEmpty() || held.is(Items.SHEARS))) {
			PhysicsWorldManager mgr = PhysicsWorldManager.get(serverLevel.getServer());
			if (mgr != null) {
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
			long adjKey = HullPocketHelper.packPos(hit.voxel.lx() + hit.faceX, hit.voxel.ly() + hit.faceY, hit.voxel.lz() + hit.faceZ);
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
			boolean placingClimbable = blockItem.getBlock().defaultBlockState().is(net.minecraft.tags.BlockTags.CLIMBABLE);
			VoxelHit hit = raycastLocalVoxel(player, reach, !placingClimbable);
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

			for (ModPayloads.VoxelEntry v : voxels) {
				if (v.lx() == nx && v.ly() == ny && v.lz() == nz) {
					return InteractionResult.FAIL;
				}
			}

			BlockState belowState = null;
			for (ModPayloads.VoxelEntry v : voxels) {
				if (v.lx() == nx && v.ly() == ny - 1 && v.lz() == nz) {
					belowState = Block.stateById(v.blockStateId());
					break;
				}
			}

			BlockState newState = blockItem.getBlock().defaultBlockState();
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

		if (bs.getBlock() instanceof LeverBlock) {
			boolean next = !bs.getValue(LeverBlock.POWERED);
			bs = bs.setValue(LeverBlock.POWERED, next);
			flags = next ? (flags | PhysicsHelmBlock.FLAG_POWER_ACTIVE) : (flags & ~PhysicsHelmBlock.FLAG_POWER_ACTIVE);
			level.playSound(null, player.getX(), player.getY(), player.getZ(), SoundEvents.LEVER_CLICK, SoundSource.BLOCKS, 0.8f, next ? 0.6f : 0.5f);
			player.sendOverlayMessage(Component.literal("Thruster Circuit: " + (next ? "ON" : "OFF")));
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
					int otherFlags = nextOpen ? (other.flags() & ~PhysicsHelmBlock.FLAG_SOLID) : (other.flags() | PhysicsHelmBlock.FLAG_SOLID);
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
			PhysicsWorldManager mgr = PhysicsWorldManager.get(level.getServer());
			if (mgr != null && player instanceof ServerPlayer sp) {
				sp.setRespawnPosition(null, false);
				mgr.setVesselRespawn(sp.getUUID(), this, entry.lx(), entry.ly(), entry.lz());
			}
			if (!level.isDarkOutside() && !level.isThundering()) {
				player.sendOverlayMessage(Component.literal("Respawn point set on vessel"));
			} else {
				var overworldClock = level.registryAccess()
					.lookupOrThrow(net.minecraft.core.registries.Registries.WORLD_CLOCK)
					.getOrThrow(net.minecraft.world.clock.WorldClocks.OVERWORLD);
				level.clockManager().moveToTimeMarker(overworldClock, net.minecraft.world.clock.ClockTimeMarkers.WAKE_UP_FROM_SLEEP);
				if (level.isRaining() || level.isThundering()) {
					level.resetWeatherCycle();
				}
				player.resetStat(net.minecraft.stats.Stats.CUSTOM.get(net.minecraft.stats.Stats.TIME_SINCE_REST));
				if (player instanceof ServerPlayer sp) {
					com.mcphy.physics.DeckCollisionHandler.bindPlayerToVessel(sp, this);
				} else {
					player.setDeltaMovement(Vec3.ZERO);
					player.fallDistance = 0.0f;
					player.setOnGround(true);
				}
				player.sendOverlayMessage(Component.literal("Respawn point set & slept until morning"));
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
			PhysicsHelmBlock.propagateRedstone(voxels);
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
			if (mp.posKey != key || (this.tickCount - mp.lastTick) > 10) {
				mp.posKey = key;
				mp.progress = 0.0f;
			}
			mp.lastTick = this.tickCount;
			float speed = player.getDestroySpeed(bs);
			boolean canHarvest = !bs.requiresCorrectToolForDrops() || player.hasCorrectToolForDrops(bs);
			float divisor = canHarvest ? 30.0f : 100.0f;
			mp.progress += speed / Math.max(0.05f, hardness) / divisor;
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
			if (canHarvest && bs.getBlock().asItem() != Items.AIR) {
				level.addFreshEntity(new net.minecraft.world.entity.item.ItemEntity(
					level, dropWorld.x, dropWorld.y + 0.25, dropWorld.z, new ItemStack(bs.getBlock().asItem())
				));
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

	private int findVoxelIndex(int lx, int ly, int lz) {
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

	private void syncRebuildAfterEdit(ServerLevel level) {
		updateBlockConnections(level);
		PhysicsHelmBlock.propagateRedstone(voxels);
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
		exposedVoxelsDirty = true;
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
		for (int i = 0; i < voxels.size(); i++) {
			ModPayloads.VoxelEntry v = voxels.get(i);
			BlockState bs = Block.stateById(v.blockStateId());
			if (bs.isAir()) {
				continue;
			}
			float minX = v.lx() - 0.5f, maxX = v.lx() + 0.5f;
			float minY = v.ly() - 0.5f, maxY = v.ly() + 0.5f;
			float minZ = v.lz() - 0.5f, maxZ = v.lz() + 0.5f;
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
			}
		}
		return hitAny ? bestT : -1.0f;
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

	private static boolean isInteractiveVoxel(BlockState bs, int flags) {
		if ((flags & (PhysicsHelmBlock.FLAG_HELM | PhysicsHelmBlock.FLAG_SHIP_ANCHOR | PhysicsHelmBlock.FLAG_TRIM_BALLAST)) != 0) {
			return true;
		}
		Block b = bs.getBlock();
		return b instanceof LeverBlock
			|| b instanceof ButtonBlock
			|| b instanceof LecternBlock
			|| b instanceof TrapDoorBlock
			|| b instanceof FenceGateBlock
			|| b instanceof AbstractFurnaceBlock
			|| b instanceof CraftingTableBlock;
	}

	private static boolean isNonBlockingPassThrough(BlockState bs) {
		if (bs.is(net.minecraft.tags.BlockTags.CLIMBABLE) || bs.is(Blocks.REDSTONE_WIRE)) {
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
	public void tick() {
		super.tick();
		if (level().isClientSide() && hasClientSync) {
			this.prevRenderPos.set(this.renderPos);
			this.prevRotation.set(this.rotation);
			this.renderPos.lerp(this.targetPos, 0.7f);
			this.rotation.slerp(this.targetRotation, 0.7f).normalize();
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
		exposedVoxelsDirty = true;
					}
				}
			}
			tickVesselFurnaces(serverLevel);
			tickVesselBrewing(serverLevel);
			tickVesselCampfires(serverLevel);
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

	private void tickVesselDaylightDetectors(ServerLevel serverLevel) {
		boolean changed = false;
		boolean bright = serverLevel.isBrightOutside();
		for (int i = 0; i < voxels.size(); i++) {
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
		boolean hasPlate = false;
		for (int i = 0; i < voxels.size(); i++) {
			if (Block.stateById(voxels.get(i).blockStateId()).getBlock() instanceof net.minecraft.world.level.block.BasePressurePlateBlock) {
				hasPlate = true;
				break;
			}
		}
		if (!hasPlate) {
			return;
		}
		List<Entity> nearby = serverLevel.getEntities(this, getBoundingBox().inflate(0.5));
		Quaternionf invRot = new Quaternionf(rotation).invert();
		Vector3f probe = new Vector3f();
		boolean changed = false;
		for (int i = 0; i < voxels.size(); i++) {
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
					}
					break;
				}
			}
		}
		if (anyExpired) {
			serverLevel.playSound(null, getX(), getY(), getZ(), SoundEvents.STONE_BUTTON_CLICK_OFF, SoundSource.BLOCKS, 0.6f, 0.9f);
			PhysicsHelmBlock.propagateRedstone(voxels);
			syncRebuildAfterEdit(serverLevel);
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
		boolean anyLitChanged = false;
		for (int i = 0; i < voxels.size(); i++) {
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
			PhysicsHelmBlock.propagateRedstone(voxels);
			syncRebuildAfterEdit(serverLevel);
		}
	}

	private void tickVesselBrewing(ServerLevel serverLevel) {
		if (brewingStates.isEmpty()) {
			return;
		}
		for (int i = 0; i < voxels.size(); i++) {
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
		Vector3f dropWorld = new Vector3f();
		for (int i = 0; i < voxels.size(); i++) {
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
		exposedVoxelsDirty = true;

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
		float cur = heightfield[lx * hfSizeZ + lz];
		if (prevHeightfield.length < prevHfSizeX * prevHfSizeZ || prevHfSizeX <= 0 || prevHfSizeZ <= 0 || lastHfSyncNanos == 0L) {
			return cur;
		}
		int plx = worldX - prevHfOriginX;
		int plz = worldZ - prevHfOriginZ;
		if (plx < 0 || plz < 0 || plx >= prevHfSizeX || plz >= prevHfSizeZ) {
			return cur;
		}
		float prev = prevHeightfield[plx * prevHfSizeZ + plz];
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

	public boolean isWreck() {
		return isWreck;
	}
}
