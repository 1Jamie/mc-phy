package com.mcphy.client.render;

import com.mcphy.block.PhysicsHelmBlock;
import com.mcphy.PerfProfiler;
import com.mcphy.client.weather.WeatherClientState;
import com.mcphy.entity.PhysicsVesselEntity;
import com.mcphy.network.ModPayloads;
import com.mcphy.physics.HullPocketHelper;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.block.MovingBlockRenderState;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.resources.model.ModelBakery;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.data.AtlasIds;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.AbstractBannerBlock;
import net.minecraft.world.level.block.BannerBlock;
import net.minecraft.world.level.block.BellBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ChainBlock;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.WallBannerBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.List;

public class PhysicsVesselRenderer extends EntityRenderer<PhysicsVesselEntity, PhysicsVesselRenderer.VesselRenderState> {

	private final Matrix4f scratchPoseMat = new Matrix4f();
	private final Quaternionf scratchInvRot = new Quaternionf();
	private final Vector3f scratchWorldUpLocal = new Vector3f();
	private final Quaternionf scratchAlignGravity = new Quaternionf();
	private final Vector3f scratchAppWindLocal = new Vector3f();
	private final int[] scratchAimedPos = new int[3];

	private static final Quaternionf SCRATCH_MASK_INV_ROT = new Quaternionf();
	private static final Vector3f SCRATCH_MASK_UP_LOCAL = new Vector3f();
	private static final Vector3f SCRATCH_MASK_CENTER_LOCAL = new Vector3f();

	private static final Quaternionf SCRATCH_FLOOD_INV_ROT = new Quaternionf();
	private static final Vector3f SCRATCH_FLOOD_UP_LOCAL = new Vector3f();
	private static final Vector3f SCRATCH_FLOOD_CENTER_LOCAL = new Vector3f();
	private static final Vector3f SCRATCH_FLOOD_SEA_CENTER_LOCAL = new Vector3f();
	private static final Vector3f SCRATCH_FLOOD_SEA_UP_LOCAL = new Vector3f();
	private static final LongOpenHashSet SCRATCH_FLOOD_DRY_COLS = new LongOpenHashSet();

	private static final LongOpenHashSet SCRATCH_EXT_DRY_COLS = new LongOpenHashSet();
	private static final Quaternionf SCRATCH_EXT_INV_ROT = new Quaternionf();
	private static final Vector3f SCRATCH_EXT_PROBE = new Vector3f();

	public PhysicsVesselRenderer(EntityRendererProvider.Context context) {
		super(context);
	}

	@Override
	protected boolean affectedByCulling(PhysicsVesselEntity entity) {
		return false;
	}

	@Override
	public VesselRenderState createRenderState() {
		return new VesselRenderState();
	}

	@Override
	public void extractRenderState(PhysicsVesselEntity entity, VesselRenderState state, float partialTick) {
		super.extractRenderState(entity, state, partialTick);
		state.outlineColor = EntityRenderState.NO_OUTLINE;
		state.hasAimedVoxel = false;
		Minecraft mc = Minecraft.getInstance();
		if (mc.hitResult instanceof net.minecraft.world.phys.EntityHitResult ehr
			&& ehr.getEntity() == entity
			&& mc.player != null
			&& !mc.gui.hud.isHidden()
			&& !mc.player.isSpectator()) {
			double reach = mc.player.blockInteractionRange();
			if (entity.raycastClientVoxel(
				mc.player.getEyePosition(partialTick),
				mc.player.getViewVector(partialTick),
				reach,
				partialTick,
				scratchAimedPos
			) >= 0.0f) {
				state.hasAimedVoxel = true;
				state.aimedLx = scratchAimedPos[0];
				state.aimedLy = scratchAimedPos[1];
				state.aimedLz = scratchAimedPos[2];
			}
		}
		entity.getInterpolatedRotation(partialTick, state.rotation);
		state.comLocal.set(entity.getComLocal());
		state.entityRef = entity;
		state.voxels = entity.getExposedVoxels();
		state.solidSet = entity.getSolidVoxelSet();
		state.breakPosKey = entity.getBreakPosKey();
		state.breakStage = entity.getBreakStage();
		state.hfOriginX = entity.getHfOriginX();
		state.hfOriginZ = entity.getHfOriginZ();
		state.hfSizeX = entity.getHfSizeX();
		state.hfSizeZ = entity.getHfSizeZ();
		state.heightfield = entity.getHeightfield();
		state.entityX = entity.getInterpolatedX(partialTick);
		state.entityY = entity.getInterpolatedY(partialTick);
		state.entityZ = entity.getInterpolatedZ(partialTick);
		state.x = state.entityX;
		state.y = state.entityY;
		state.z = state.entityZ;
		state.seaLevel = entity.getSeaLevel();
		// Sample lighting & biome above the waterline so wave bobbing across y = seaLevel
		// doesn't dip the probe into a submerged water block and flicker brightness.
		state.basePos = BlockPos.containing(
			state.entityX,
			Math.max(state.entityY + 0.75, state.seaLevel + 1.0),
			state.entityZ
		);
		Level level = entity.level();
		int blockLight = level.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, state.basePos);
		int skyLight = level.getBrightness(net.minecraft.world.level.LightLayer.SKY, state.basePos);
		state.baseBlockLight = blockLight;
		state.baseSkyLight = skyLight;
		state.lightCoords = (skyLight << 20) | (blockLight << 4);
		state.localBlockLights = entity.getLocalBlockLights();
		state.localSkyLights = entity.getLocalSkyLights();
		state.dryColumns = entity.getDryPockets().dryColumns();
		state.floodFraction = entity.getFloodFraction();
		state.interiorWaterY = entity.getInteriorWaterY();
		state.compartmentVisuals = entity.getInterpolatedCompartmentVisuals();
		state.portalSpills = entity.getPortalSpills();
		state.isWreck = entity.isWreck();
		state.linVel.set(entity.getLinVel());
		state.angVel.set(entity.getAngVel());
		state.gameTime = level.getGameTime() + partialTick;
	}

	@Override
	public void submit(
		VesselRenderState state,
		PoseStack poseStack,
		SubmitNodeCollector collector,
		CameraRenderState cameraRenderState
	) {
		super.submit(state, poseStack, collector, cameraRenderState);

		Level level = Minecraft.getInstance().level;
		if (level == null || state.voxels.isEmpty()) {
			return;
		}
		long profT0 = PerfProfiler.isEnabled() ? System.nanoTime() : 0L;

		// 1. Render rotated vessel voxel grid
		poseStack.pushPose();
		poseStack.mulPose(scratchPoseMat.rotation(state.rotation));
		poseStack.translate(-state.comLocal.x - 0.5f, -state.comLocal.y - 0.5f, -state.comLocal.z - 0.5f);

		Quaternionf invRot = scratchInvRot.set(state.rotation).invert();
		Vector3f worldUpLocal = scratchWorldUpLocal.set(0.0f, 1.0f, 0.0f).rotate(invRot);
		Quaternionf alignGravity = scratchAlignGravity.rotationTo(0.0f, 1.0f, 0.0f, worldUpLocal.x, worldUpLocal.y, worldUpLocal.z);

		Vector3f appWindLocal = null;
		float appWindHoriz = 0.0f;
		if (WeatherClientState.hasData()) {
			appWindLocal = scratchAppWindLocal.set(
				WeatherClientState.getWindX() - state.linVel.x,
				WeatherClientState.getWindY() - state.linVel.y,
				WeatherClientState.getWindZ() - state.linVel.z
			).rotate(invRot);
			appWindHoriz = (float) Math.hypot(appWindLocal.x, appWindLocal.z);
		}

		LongOpenHashSet solidSet = state.solidSet;
		it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap localBlockLights = state.localBlockLights != null
			? state.localBlockLights
			: new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
		it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap localSkyLights = state.localSkyLights != null
			? state.localSkyLights
			: new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
		boolean hasLocalLights = !localBlockLights.isEmpty();
		boolean hasLocalSky = !localSkyLights.isEmpty();
		it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<BlockState> voxelStateMap =
			new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>(state.voxels.size() * 2);
		for (ModPayloads.VoxelEntry ve : state.voxels) {
			BlockState vbs = Block.stateById(ve.blockStateId());
			if (!vbs.isAir()) {
				voxelStateMap.put(HullPocketHelper.packPos(ve.lx(), ve.ly(), ve.lz()), vbs);
			}
		}
		net.minecraft.world.level.lighting.LevelLightEngine vesselLightEngine =
			new VesselLightEngine(level, state.baseBlockLight, state.baseSkyLight, localBlockLights, localSkyLights);

		BlockState aimedBlockState = null;
		for (ModPayloads.VoxelEntry v : state.voxels) {
			BlockState blockState = Block.stateById(v.blockStateId());
			if (blockState.isAir()) {
				continue;
			}
			if (state.hasAimedVoxel && v.lx() == state.aimedLx && v.ly() == state.aimedLy && v.lz() == state.aimedLz) {
				aimedBlockState = blockState;
			}
			Block blk = blockState.getBlock();
			if (blk instanceof AbstractBannerBlock bannerBlk) {
				renderBannerSock(poseStack, collector, state, v, bannerBlk, blockState, alignGravity, worldUpLocal, appWindLocal, appWindHoriz);
				continue;
			}
			poseStack.pushPose();
			poseStack.translate(v.lx(), v.ly(), v.lz());
			if (blockState.is(net.minecraft.world.level.block.Blocks.REDSTONE_WIRE)) {
				int attach = (v.flags() >> PhysicsHelmBlock.WIRE_ATTACH_SHIFT) & 0x7;
				switch (attach) {
					case 1 -> poseStack.rotateAround(Axis.XP.rotationDegrees(180.0f), 0.5f, 0.5f, 0.5f);
					case 2 -> poseStack.rotateAround(Axis.XP.rotationDegrees(-90.0f), 0.5f, 0.5f, 0.5f);
					case 3 -> poseStack.rotateAround(Axis.XP.rotationDegrees(90.0f), 0.5f, 0.5f, 0.5f);
					case 4 -> poseStack.rotateAround(Axis.ZP.rotationDegrees(90.0f), 0.5f, 0.5f, 0.5f);
					case 5 -> poseStack.rotateAround(Axis.ZP.rotationDegrees(-90.0f), 0.5f, 0.5f, 0.5f);
					default -> {}
				}
			} else if ((blk instanceof LanternBlock && blockState.getValue(LanternBlock.HANGING))
				|| blk instanceof ChainBlock
				|| blk instanceof BellBlock) {
				// Always hang plumb with world gravity (-Y); add wind shear when exposed outside dry cabins,
				// plus subtle angular-velocity lag, and arrest swing against any adjacent solid block.
				Quaternionf plumbRot = new Quaternionf(alignGravity);
				boolean sheltered = isVoxelInDryCabin(state.dryColumns, v.lx(), v.ly(), v.lz());
				if (!sheltered && appWindLocal != null && appWindHoriz > 0.35f) {
					Vector3f tiltAxis = new Vector3f(appWindLocal).cross(worldUpLocal);
					if (tiltAxis.lengthSquared() > 1e-5f) {
						tiltAxis.normalize();
						// Heavier plumb-bob weight with quadratic wind drag (v^2 / g) so light breezes
						// only gently sway heavy iron lanterns/bells while gales swing them hard.
						float windForce = 0.032f * appWindHoriz * appWindHoriz;
						float baseSwing = (float) Math.toDegrees(Math.atan2(windForce, 9.81f));
						float osc = (float) Math.sin(state.gameTime * 0.24f + v.lx() * 0.8f + v.lz() * 1.1f)
							* Math.min(6.0f, baseSwing * 0.22f);
						float swingRad = (float) Math.toRadians(Math.min(45.0f, baseSwing + osc));
						plumbRot = new Quaternionf().fromAxisAngleRad(tiltAxis.x, tiltAxis.y, tiltAxis.z, swingRad).mul(alignGravity);
					}
				}
				plumbRot = arrestSwingAgainstWalls(solidSet, v.lx(), v.ly(), v.lz(), plumbRot);
				poseStack.rotateAround(plumbRot, 0.5f, 1.0f, 0.5f);
			}

			MovingBlockRenderState mbs = new VesselBlockRenderState(
				state.baseBlockLight, state.baseSkyLight, localBlockLights, localSkyLights, voxelStateMap
			);
			mbs.randomSeedPos = state.basePos;
			mbs.blockPos = new BlockPos(v.lx(), v.ly(), v.lz());
			mbs.blockState = blockState;
			mbs.biome = level.getBiome(state.basePos);
			if (level instanceof net.minecraft.client.multiplayer.ClientLevel cl) {
				mbs.cardinalLighting = cl.cardinalLighting();
			}
			mbs.lightEngine = vesselLightEngine;

			long vKey = HullPocketHelper.packPos(v.lx(), v.ly(), v.lz());
			int localBlk = hasLocalLights ? localBlockLights.getOrDefault(vKey, 0) : 0;
			int localSky = hasLocalSky ? localSkyLights.getOrDefault(vKey, 15) : 15;
			int effBlockLight = Math.max(state.baseBlockLight, localBlk);
			int effSkyLight = Math.min(state.baseSkyLight, localSky);
			int voxelLightCoords = (effSkyLight << 20) | (effBlockLight << 4);

			if (blk instanceof net.minecraft.world.level.block.ChestBlock
				|| blk instanceof net.minecraft.world.level.block.EnderChestBlock) {
				var crs = new net.minecraft.client.renderer.blockentity.state.ChestRenderState();
				crs.blockPos = mbs.blockPos;
				crs.lightCoords = voxelLightCoords;
				crs.open = 0.0f;
				if (blk instanceof net.minecraft.world.level.block.EnderChestBlock) {
					crs.blockEntityType = net.minecraft.world.level.block.entity.BlockEntityTypes.ENDER_CHEST;
					crs.type = net.minecraft.world.level.block.state.properties.ChestType.SINGLE;
					crs.facing = blockState.hasProperty(net.minecraft.world.level.block.EnderChestBlock.FACING)
						? blockState.getValue(net.minecraft.world.level.block.EnderChestBlock.FACING)
						: net.minecraft.core.Direction.NORTH;
					crs.material = net.minecraft.client.renderer.blockentity.state.ChestRenderState.ChestMaterialType.ENDER_CHEST;
				} else {
					crs.blockEntityType = ((net.minecraft.world.level.block.ChestBlock) blk).blockEntityType();
					crs.type = blockState.hasProperty(net.minecraft.world.level.block.ChestBlock.TYPE)
						? blockState.getValue(net.minecraft.world.level.block.ChestBlock.TYPE)
						: net.minecraft.world.level.block.state.properties.ChestType.SINGLE;
					crs.facing = blockState.hasProperty(net.minecraft.world.level.block.ChestBlock.FACING)
						? blockState.getValue(net.minecraft.world.level.block.ChestBlock.FACING)
						: net.minecraft.core.Direction.NORTH;
					if (blk instanceof net.minecraft.world.level.block.TrappedChestBlock) {
						crs.material = net.minecraft.client.renderer.blockentity.state.ChestRenderState.ChestMaterialType.TRAPPED;
					} else if (net.minecraft.client.renderer.blockentity.ChestRenderer.xmasTextures()) {
						crs.material = net.minecraft.client.renderer.blockentity.state.ChestRenderState.ChestMaterialType.CHRISTMAS;
					} else {
						crs.material = net.minecraft.client.renderer.blockentity.state.ChestRenderState.ChestMaterialType.REGULAR;
					}
				}
				Minecraft.getInstance().getBlockEntityRenderDispatcher().submit(crs, poseStack, collector, cameraRenderState);
			} else if (blk instanceof net.minecraft.world.level.block.ShulkerBoxBlock shulker) {
				var srs = new net.minecraft.client.renderer.blockentity.state.ShulkerBoxRenderState();
				srs.blockPos = mbs.blockPos;
				srs.blockEntityType = net.minecraft.world.level.block.entity.BlockEntityTypes.SHULKER_BOX;
				srs.lightCoords = voxelLightCoords;
				srs.direction = blockState.hasProperty(net.minecraft.world.level.block.ShulkerBoxBlock.FACING)
					? blockState.getValue(net.minecraft.world.level.block.ShulkerBoxBlock.FACING)
					: net.minecraft.core.Direction.UP;
				srs.color = shulker.getColor();
				srs.progress = 0.0f;
				Minecraft.getInstance().getBlockEntityRenderDispatcher().submit(srs, poseStack, collector, cameraRenderState);
			} else if (blk == net.minecraft.world.level.block.Blocks.WATER) {
				int waterRgb = level.getBiome(state.basePos).value().getWaterColor();
				int wr = (waterRgb >> 16) & 0xFF;
				int wg = (waterRgb >> 8) & 0xFF;
				int wb = waterRgb & 0xFF;
				var sprite = Minecraft.getInstance().getAtlasManager()
					.getAtlasOrThrow(net.minecraft.data.AtlasIds.BLOCKS)
					.getSprite(net.minecraft.resources.Identifier.withDefaultNamespace("block/water_still"));
				float u0 = sprite.getU0(), u1 = sprite.getU1();
				float v0 = sprite.getV0(), v1 = sprite.getV1();
				collector.submitCustomGeometry(
					poseStack,
					net.minecraft.client.renderer.rendertype.RenderTypes.entityTranslucent(net.minecraft.client.renderer.texture.TextureAtlas.LOCATION_BLOCKS),
					(pose, vc) -> {
						var mat = pose.pose();
						float yTop = 0.3889f;
						vc.addVertex(mat, -0.5f, yTop, -0.5f).setColor(wr, wg, wb, 200).setUv(u0, v0).setOverlay(net.minecraft.client.renderer.texture.OverlayTexture.NO_OVERLAY).setLight(voxelLightCoords).setNormal(pose, 0, 1, 0);
						vc.addVertex(mat, -0.5f, yTop, 0.5f).setColor(wr, wg, wb, 200).setUv(u0, v1).setOverlay(net.minecraft.client.renderer.texture.OverlayTexture.NO_OVERLAY).setLight(voxelLightCoords).setNormal(pose, 0, 1, 0);
						vc.addVertex(mat, 0.5f, yTop, 0.5f).setColor(wr, wg, wb, 200).setUv(u1, v1).setOverlay(net.minecraft.client.renderer.texture.OverlayTexture.NO_OVERLAY).setLight(voxelLightCoords).setNormal(pose, 0, 1, 0);
						vc.addVertex(mat, 0.5f, yTop, -0.5f).setColor(wr, wg, wb, 200).setUv(u1, v0).setOverlay(net.minecraft.client.renderer.texture.OverlayTexture.NO_OVERLAY).setLight(voxelLightCoords).setNormal(pose, 0, 1, 0);
					}
				);
			} else {
				collector.submitMovingBlock(poseStack, mbs, PerfProfiler.isDebugOutlineEnabled() ? 0xFFFF2828 : EntityRenderState.NO_OUTLINE);
			}
			if (blk instanceof net.minecraft.world.level.block.SignBlock && state.entityRef != null) {
				String[] lines = state.entityRef.getSignText(HullPocketHelper.packPos(v.lx(), v.ly(), v.lz()));
				if (lines != null) {
					renderSignText(poseStack, collector, blockState, lines, voxelLightCoords);
				}
			}
			if (state.breakStage >= 0 && state.breakStage < ModelBakery.DESTROY_TYPES.size()
				&& HullPocketHelper.packPos(v.lx(), v.ly(), v.lz()) == state.breakPosKey) {
				net.minecraft.world.phys.shapes.VoxelShape breakShape = blockState.getShape(level, state.basePos);
				if (breakShape.isEmpty()) {
					breakShape = net.minecraft.world.phys.shapes.Shapes.block();
				}
				final net.minecraft.world.phys.shapes.VoxelShape finalBreakShape = breakShape;
				collector.submitCustomGeometry(
					poseStack,
					ModelBakery.DESTROY_TYPES.get(state.breakStage),
					(pose, vc) -> emitBreakShape(pose, vc, voxelLightCoords, finalBreakShape)
				);
			}
			poseStack.popPose();
		}

		if (state.hasAimedVoxel) {
			net.minecraft.world.phys.shapes.VoxelShape aimedShape = aimedBlockState != null
				? aimedBlockState.getShape(level, state.basePos)
				: net.minecraft.world.phys.shapes.Shapes.block();
			if (aimedShape.isEmpty()) {
				aimedShape = net.minecraft.world.phys.shapes.Shapes.block();
			}
			final net.minecraft.world.phys.shapes.VoxelShape finalAimedShape = aimedShape;
			poseStack.pushPose();
			poseStack.translate(state.aimedLx, state.aimedLy, state.aimedLz);
			collector.order(1).submitCustomGeometry(
				poseStack,
				RenderTypes.lines(),
				(pose, vc) -> emitAimedWireframe(pose, vc, finalAimedShape)
			);
			poseStack.popPose();
		}

		// 1b. Render interior flood water BEFORE waterMask (order 0 vs order 1) so the
		// depth-only waterMask doesn't cull our own rising interior water surface, while
		// still occluding vanilla chunk water behind/above it.
		if (!state.isWreck && !state.dryColumns.isEmpty()) {
			if (state.floodFraction > 0.01f) {
				collector.order(0).submitCustomGeometry(
					poseStack,
					RenderTypes.entityTranslucent(TextureAtlas.LOCATION_BLOCKS),
					(pose, vc) -> renderInteriorFloodWater(pose, vc, state)
				);
			}
			// Only emit vanilla waterMask when outside RegionalWaveRenderer's claimed ocean/lake grid,
			// so waterMask depth writes never occlude cutout blocks (e.g. redstone wire) below seaLevel.
			if (!RegionalWaveRenderer.isColumnClaimed((int) Math.floor(state.entityX), (int) Math.floor(state.entityZ))) {
				collector.order(1).submitCustomGeometry(poseStack, RenderTypes.waterMask(), (pose, vc) ->
					renderWaterMask(pose, vc, state)
				);
			}
		}
		poseStack.popPose();
		if (profT0 != 0L) {
			PerfProfiler.recordVessel(System.nanoTime() - profT0);
		}
	}

	private static Quaternionf arrestSwingAgainstWalls(
		LongOpenHashSet solidSet,
		int lx,
		int ly,
		int lz,
		Quaternionf plumbRot
	) {
		Vector3f downDir = new Vector3f(0.0f, -1.0f, 0.0f).rotate(plumbRot);
		boolean clamped = false;
		final float clearance = 0.12f;
		if (downDir.x > clearance && solidSet.contains(HullPocketHelper.packPos(lx + 1, ly, lz))) {
			downDir.x = clearance;
			clamped = true;
		}
		if (downDir.x < -clearance && solidSet.contains(HullPocketHelper.packPos(lx - 1, ly, lz))) {
			downDir.x = -clearance;
			clamped = true;
		}
		if (downDir.z > clearance && solidSet.contains(HullPocketHelper.packPos(lx, ly, lz + 1))) {
			downDir.z = clearance;
			clamped = true;
		}
		if (downDir.z < -clearance && solidSet.contains(HullPocketHelper.packPos(lx, ly, lz - 1))) {
			downDir.z = -clearance;
			clamped = true;
		}
		if (!clamped || downDir.lengthSquared() < 1e-5f) {
			return plumbRot;
		}
		downDir.normalize();
		return new Quaternionf().rotationTo(new Vector3f(0.0f, -1.0f, 0.0f), downDir);
	}

	private static boolean isVoxelInDryCabin(List<HullPocketHelper.DryColumn> dryColumns, int lx, int ly, int lz) {
		for (HullPocketHelper.DryColumn col : dryColumns) {
			if (col.lx() == lx && col.lz() == lz && ly >= col.minDryY() && ly <= col.maxDryY()) {
				return true;
			}
		}
		return false;
	}

	private static void renderBannerSock(
		PoseStack poseStack,
		SubmitNodeCollector collector,
		VesselRenderState state,
		ModPayloads.VoxelEntry v,
		AbstractBannerBlock bannerBlk,
		BlockState blockState,
		Quaternionf alignGravity,
		Vector3f worldUpLocal,
		Vector3f appWindLocal,
		float appWindHoriz
	) {
		int argb = bannerBlk.getColor().getTextureDiffuseColor();
		int cr = (argb >> 16) & 0xFF;
		int cg = (argb >> 8) & 0xFF;
		int cb = argb & 0xFF;

		boolean isWall = blockState.getBlock() instanceof WallBannerBlock;
		float pivotY = isWall ? 0.92f : 1.45f;

		poseStack.pushPose();
		poseStack.translate(v.lx(), v.ly(), v.lz());

		// Draw wooden post (standing) or crossbar
		collector.submitCustomGeometry(
			poseStack,
			RenderTypes.entitySolid(TextureAtlas.LOCATION_BLOCKS),
			(pose, vc) -> {
				TextureAtlasSprite wood = Minecraft.getInstance().getAtlasManager()
					.getAtlasOrThrow(AtlasIds.BLOCKS)
					.getSprite(Identifier.withDefaultNamespace("block/oak_planks"));
				if (!isWall) {
					emitBox(vc, pose.pose(), pose, 0.44f, 0.0f, 0.44f, 0.56f, 1.50f, 0.56f, wood, 255, 255, 255, state.lightCoords);
				}
				emitBox(vc, pose.pose(), pose, 0.22f, pivotY - 0.04f, 0.44f, 0.78f, pivotY + 0.04f, 0.56f, wood, 255, 255, 255, state.lightCoords);
			}
		);

		// Rotate cloth from top pivot: world gravity (-Y) + downwind pitch + flutter
		Quaternionf clothRot = new Quaternionf(alignGravity);
		if (appWindLocal != null && appWindHoriz > 0.35f) {
			Vector3f tiltAxis = new Vector3f(appWindLocal).cross(worldUpLocal);
			if (tiltAxis.lengthSquared() > 1e-5f) {
				tiltAxis.normalize();
				float flutter = (float) Math.sin(state.gameTime * 0.42f + v.lx() * 1.3f + v.lz() * 0.9f)
					* Math.min(8.0f, appWindHoriz * 0.65f);
				float swingRad = (float) Math.toRadians(Math.min(78.0f, appWindHoriz * 4.2f) + flutter);
				clothRot = new Quaternionf().fromAxisAngleRad(tiltAxis.x, tiltAxis.y, tiltAxis.z, swingRad).mul(alignGravity);
			}
		}
		poseStack.rotateAround(clothRot, 0.5f, pivotY, 0.5f);
		collector.submitCustomGeometry(
			poseStack,
			RenderTypes.entitySolid(TextureAtlas.LOCATION_BLOCKS),
			(pose, vc) -> {
				TextureAtlasSprite wool = Minecraft.getInstance().getAtlasManager()
					.getAtlasOrThrow(AtlasIds.BLOCKS)
					.getSprite(Identifier.withDefaultNamespace("block/white_wool"));
				emitBox(vc, pose.pose(), pose, 0.24f, pivotY - 1.25f, 0.47f, 0.76f, pivotY - 0.02f, 0.53f, wool, cr, cg, cb, state.lightCoords);
			}
		);
		poseStack.popPose();
	}

	private static void emitBox(
		VertexConsumer vc,
		Matrix4f mat,
		PoseStack.Pose pose,
		float x0, float y0, float z0,
		float x1, float y1, float z1,
		TextureAtlasSprite sprite,
		int r, int g, int b, int light
	) {
		float u0 = sprite.getU0();
		float u1 = sprite.getU1();
		float v0 = sprite.getV0();
		float v1 = sprite.getV1();
		// +Z
		vc.addVertex(mat, x0, y0, z1).setColor(r, g, b, 255).setUv(u0, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 0, 1);
		vc.addVertex(mat, x1, y0, z1).setColor(r, g, b, 255).setUv(u1, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 0, 1);
		vc.addVertex(mat, x1, y1, z1).setColor(r, g, b, 255).setUv(u1, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 0, 1);
		vc.addVertex(mat, x0, y1, z1).setColor(r, g, b, 255).setUv(u0, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 0, 1);
		// -Z
		vc.addVertex(mat, x1, y0, z0).setColor(r, g, b, 255).setUv(u0, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 0, -1);
		vc.addVertex(mat, x0, y0, z0).setColor(r, g, b, 255).setUv(u1, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 0, -1);
		vc.addVertex(mat, x0, y1, z0).setColor(r, g, b, 255).setUv(u1, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 0, -1);
		vc.addVertex(mat, x1, y1, z0).setColor(r, g, b, 255).setUv(u0, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 0, -1);
		// +X
		vc.addVertex(mat, x1, y0, z1).setColor(r, g, b, 255).setUv(u0, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 1, 0, 0);
		vc.addVertex(mat, x1, y0, z0).setColor(r, g, b, 255).setUv(u1, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 1, 0, 0);
		vc.addVertex(mat, x1, y1, z0).setColor(r, g, b, 255).setUv(u1, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 1, 0, 0);
		vc.addVertex(mat, x1, y1, z1).setColor(r, g, b, 255).setUv(u0, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 1, 0, 0);
		// -X
		vc.addVertex(mat, x0, y0, z0).setColor(r, g, b, 255).setUv(u0, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, -1, 0, 0);
		vc.addVertex(mat, x0, y0, z1).setColor(r, g, b, 255).setUv(u1, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, -1, 0, 0);
		vc.addVertex(mat, x0, y1, z1).setColor(r, g, b, 255).setUv(u1, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, -1, 0, 0);
		vc.addVertex(mat, x0, y1, z0).setColor(r, g, b, 255).setUv(u0, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, -1, 0, 0);
		// +Y
		vc.addVertex(mat, x0, y1, z1).setColor(r, g, b, 255).setUv(u0, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 1, 0);
		vc.addVertex(mat, x1, y1, z1).setColor(r, g, b, 255).setUv(u1, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 1, 0);
		vc.addVertex(mat, x1, y1, z0).setColor(r, g, b, 255).setUv(u1, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 1, 0);
		vc.addVertex(mat, x0, y1, z0).setColor(r, g, b, 255).setUv(u0, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, 1, 0);
		// -Y
		vc.addVertex(mat, x0, y0, z0).setColor(r, g, b, 255).setUv(u0, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, -1, 0);
		vc.addVertex(mat, x1, y0, z0).setColor(r, g, b, 255).setUv(u1, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, -1, 0);
		vc.addVertex(mat, x1, y0, z1).setColor(r, g, b, 255).setUv(u1, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, -1, 0);
		vc.addVertex(mat, x0, y0, z1).setColor(r, g, b, 255).setUv(u0, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, 0, -1, 0);
	}

	private static void renderWaterMask(
		PoseStack.Pose pose,
		VertexConsumer vc,
		VesselRenderState state
	) {
		LongOpenHashSet solid = state.solidSet;

		// Place the horizontal waterMask plane just 2cm above world seaLevel so rays
		// looking down into the dry floor occlude vanilla water, while rays looking
		// outward through an open wall hole above seaLevel pass cleanly over it.
		Quaternionf invRot = SCRATCH_MASK_INV_ROT.set(state.rotation).invert();
		Vector3f upLocal = SCRATCH_MASK_UP_LOCAL.set(0.0f, 1.0f, 0.0f).rotate(invRot);
		float maskRelY = (float) ((state.seaLevel + 0.002f) - state.entityY);
		Vector3f centerLocal = SCRATCH_MASK_CENTER_LOCAL.set(0.0f, maskRelY, 0.0f)
			.rotate(invRot)
			.add(state.comLocal.x + 0.5f, state.comLocal.y + 0.5f, state.comLocal.z + 0.5f);
		float invUpY = Math.abs(upLocal.y) > 0.15f ? (1.0f / upLocal.y) : (1.0f / 0.15f);

		Matrix4f mat = pose.pose();
		final float eps = 0.01f;
		for (HullPocketHelper.DryColumn col : state.dryColumns) {
			// Only overlap into solid wall blocks; keep 0.0 flush at open holes/windows
			int midY = col.minDryY();
			boolean solidMx = solid.contains(HullPocketHelper.packPos(col.lx() - 1, midY, col.lz()));
			boolean solidPx = solid.contains(HullPocketHelper.packPos(col.lx() + 1, midY, col.lz()));
			boolean solidMz = solid.contains(HullPocketHelper.packPos(col.lx(), midY, col.lz() - 1));
			boolean solidPz = solid.contains(HullPocketHelper.packPos(col.lx(), midY, col.lz() + 1));

			float x0 = col.lx() - (solidMx ? eps : 0.0f);
			float x1 = col.lx() + 1.0f + (solidPx ? eps : 0.0f);
			float z0 = col.lz() - (solidMz ? eps : 0.0f);
			float z1 = col.lz() + 1.0f + (solidPz ? eps : 0.0f);

			float y00 = clampColumnY(centerLocal, upLocal, invUpY, x0, z0, col);
			float y01 = clampColumnY(centerLocal, upLocal, invUpY, x0, z1, col);
			float y11 = clampColumnY(centerLocal, upLocal, invUpY, x1, z1, col);
			float y10 = clampColumnY(centerLocal, upLocal, invUpY, x1, z0, col);

			addDoubleSidedQuad(vc, mat, x0, y00, z0, x0, y01, z1, x1, y11, z1, x1, y10, z0);

			// Side skirts ONLY against solid wall blocks; only overlap downward into solid floor/blocks,
			// never down into an open hole below a wall block.
			for (int y = col.minDryY(); y <= col.maxDryY(); y++) {
				float sy0 = y;
				float sy1 = (y == col.maxDryY()) ? (y + 0.98f) : (y + 1.0f);
				if (solid.contains(HullPocketHelper.packPos(col.lx(), y, col.lz() - 1))) {
					float d = (y == col.minDryY() || solid.contains(HullPocketHelper.packPos(col.lx(), y - 1, col.lz() - 1))) ? eps : 0.0f;
					addDoubleSidedQuad(vc, mat, x0, sy0 - d, z0, x0, sy1, z0, x1, sy1, z0, x1, sy0 - d, z0);
				}
				if (solid.contains(HullPocketHelper.packPos(col.lx(), y, col.lz() + 1))) {
					float d = (y == col.minDryY() || solid.contains(HullPocketHelper.packPos(col.lx(), y - 1, col.lz() + 1))) ? eps : 0.0f;
					addDoubleSidedQuad(vc, mat, x1, sy0 - d, z1, x1, sy1, z1, x0, sy1, z1, x0, sy0 - d, z1);
				}
				if (solid.contains(HullPocketHelper.packPos(col.lx() - 1, y, col.lz()))) {
					float d = (y == col.minDryY() || solid.contains(HullPocketHelper.packPos(col.lx() - 1, y - 1, col.lz()))) ? eps : 0.0f;
					addDoubleSidedQuad(vc, mat, x0, sy0 - d, z1, x0, sy1, z1, x0, sy1, z0, x0, sy0 - d, z0);
				}
				if (solid.contains(HullPocketHelper.packPos(col.lx() + 1, y, col.lz()))) {
					float d = (y == col.minDryY() || solid.contains(HullPocketHelper.packPos(col.lx() + 1, y - 1, col.lz()))) ? eps : 0.0f;
					addDoubleSidedQuad(vc, mat, x1, sy0 - d, z0, x1, sy1, z0, x1, sy1, z1, x1, sy0 - d, z1);
				}
			}
		}
	}

	private static final Identifier WATER_STILL_ID = Identifier.withDefaultNamespace("block/water_still");
	private static final Identifier WATER_FLOW_ID = Identifier.withDefaultNamespace("block/water_flow");

	private static void renderInteriorFloodWater(
		PoseStack.Pose pose,
		VertexConsumer vc,
		VesselRenderState state
	) {
		TextureAtlasSprite sprite = Minecraft.getInstance()
			.getAtlasManager()
			.getAtlasOrThrow(AtlasIds.BLOCKS)
			.getSprite(WATER_STILL_ID);
		float u0 = sprite.getU0();
		float u1 = sprite.getU1();
		float v0 = sprite.getV0();
		float v1 = sprite.getV1();

		// Project the world-horizontal interior water plane (plus subtle slosh tilt from angular velocity)
		// into the vessel's local block frame so it stays level with the horizon and aligns with outside water.
		Quaternionf invRot = SCRATCH_FLOOD_INV_ROT.set(state.rotation).invert();
		float sloshX = Math.max(-0.22f, Math.min(0.22f, -state.angVel.z * 0.04f));
		float sloshZ = Math.max(-0.22f, Math.min(0.22f, state.angVel.x * 0.04f));
		Vector3f upLocal = SCRATCH_FLOOD_UP_LOCAL.set(sloshX, 1.0f, sloshZ).normalize().rotate(invRot);

		float waterRelY = (float) (state.interiorWaterY - state.entityY);
		Vector3f centerLocal = SCRATCH_FLOOD_CENTER_LOCAL.set(0.0f, waterRelY, 0.0f)
			.rotate(invRot)
			.add(state.comLocal.x + 0.5f, state.comLocal.y + 0.5f, state.comLocal.z + 0.5f);

		LongOpenHashSet solid = state.solidSet;
		LongOpenHashSet dryColSet = SCRATCH_FLOOD_DRY_COLS;
		dryColSet.clear();
		for (HullPocketHelper.DryColumn c : state.dryColumns) {
			dryColSet.add(HullPocketHelper.packXZ(c.lx(), c.lz()));
		}

		float seaRelY = (float) (state.seaLevel - state.entityY);
		Vector3f seaCenterLocal = SCRATCH_FLOOD_SEA_CENTER_LOCAL.set(0.0f, seaRelY, 0.0f)
			.rotate(invRot)
			.add(state.comLocal.x + 0.5f, state.comLocal.y + 0.5f, state.comLocal.z + 0.5f);
		Vector3f seaUpLocal = SCRATCH_FLOOD_SEA_UP_LOCAL.set(0.0f, 1.0f, 0.0f).rotate(invRot);
		float invSeaUpY = Math.abs(seaUpLocal.y) > 0.15f ? (1.0f / seaUpLocal.y) : (1.0f / 0.15f);

		float invUpY = Math.abs(upLocal.y) > 0.15f ? (1.0f / upLocal.y) : (1.0f / 0.15f);
		Matrix4f mat = pose.pose();
		boolean useCompVisuals = !state.compartmentVisuals.isEmpty();
		for (HullPocketHelper.DryColumn col : state.dryColumns) {
			float x0 = col.lx();
			float x1 = col.lx() + 1.0f;
			float z0 = col.lz();
			float z1 = col.lz() + 1.0f;

			float y00, y01, y11, y10;
			float nx = upLocal.x, ny = upLocal.y, nz = upLocal.z;
			int wr = 63, wg = 118, wb = 228, wa = 195;

			if (useCompVisuals) {
				ModPayloads.CompartmentVisual matched = null;
				for (int ci = 0; ci < state.compartmentVisuals.size(); ci++) {
					ModPayloads.CompartmentVisual cv = state.compartmentVisuals.get(ci);
					if (col.lx() >= cv.minX() && col.lx() <= cv.maxX()
						&& col.lz() >= cv.minZ() && col.lz() <= cv.maxZ()
						&& col.maxDryY() >= cv.minY() && col.minDryY() <= cv.maxY()) {
						matched = cv;
						break;
					}
				}
				if (matched == null || matched.fillFrac() <= 0.005f) {
					continue;
				}
				float cx = (matched.minX() + matched.maxX() + 1) * 0.5f;
				float cz = (matched.minZ() + matched.maxZ() + 1) * 0.5f;
				float baseLocalY = matched.planeYLocal() + 0.5f;
				float sx = matched.sloshX();
				float sz = matched.sloshZ();
				float maxY = col.maxDryY() + 1.0f;
				float r00 = baseLocalY + sx * (x0 - cx) + sz * (z0 - cz);
				float r01 = baseLocalY + sx * (x0 - cx) + sz * (z1 - cz);
				float r11 = baseLocalY + sx * (x1 - cx) + sz * (z1 - cz);
				float r10 = baseLocalY + sx * (x1 - cx) + sz * (z0 - cz);
				// Skip columns whose floor/obstacle sits completely above the water plane (prevents floating quads over beds/chests)
				if (r00 <= col.minDryY() + 0.005f && r01 <= col.minDryY() + 0.005f
					&& r11 <= col.minDryY() + 0.005f && r10 <= col.minDryY() + 0.005f) {
					continue;
				}
				y00 = Math.max(col.minDryY(), Math.min(maxY, r00));
				y01 = Math.max(col.minDryY(), Math.min(maxY, r01));
				y11 = Math.max(col.minDryY(), Math.min(maxY, r11));
				y10 = Math.max(col.minDryY(), Math.min(maxY, r10));
				float nLen = (float) Math.sqrt(sx * sx + 1.0f + sz * sz);
				nx = -sx / nLen;
				ny = 1.0f / nLen;
				nz = -sz / nLen;
				// Subtle depth shading: shallow puddle is clearer/lighter, deep flooded hold is darker/richer.
				float df = Math.max(0.0f, Math.min(1.0f, matched.fillFrac()));
				wr = Math.round(72 - 16 * df);
				wg = Math.round(138 - 22 * df);
				wb = Math.round(238 - 14 * df);
				wa = Math.round(115 + 55 * df);
			} else {
				y00 = clampColumnY(centerLocal, upLocal, invUpY, x0, z0, col);
				y01 = clampColumnY(centerLocal, upLocal, invUpY, x0, z1, col);
				y11 = clampColumnY(centerLocal, upLocal, invUpY, x1, z1, col);
				y10 = clampColumnY(centerLocal, upLocal, invUpY, x1, z0, col);
			}

			if (y00 < col.minDryY() && y01 < col.minDryY() && y11 < col.minDryY() && y10 < col.minDryY()) {
				continue;
			}

			vc.addVertex(mat, x0, y00, z0).setColor(wr, wg, wb, wa).setUv(u0, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(state.lightCoords).setNormal(pose, nx, ny, nz);
			vc.addVertex(mat, x0, y01, z1).setColor(wr, wg, wb, wa).setUv(u0, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(state.lightCoords).setNormal(pose, nx, ny, nz);
			vc.addVertex(mat, x1, y11, z1).setColor(wr, wg, wb, wa).setUv(u1, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(state.lightCoords).setNormal(pose, nx, ny, nz);
			vc.addVertex(mat, x1, y10, z0).setColor(wr, wg, wb, wa).setUv(u1, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(state.lightCoords).setNormal(pose, nx, ny, nz);
		}

		// Render authoritative breach/portal inflow streams as smooth curved pouring sheets
		// using Minecraft's animated water_flow sprite (no atlas-bleeding UV scroll, no crossed-X panes).
		if (!state.portalSpills.isEmpty()) {
			TextureAtlasSprite flowSprite = Minecraft.getInstance()
				.getAtlasManager()
				.getAtlasOrThrow(AtlasIds.BLOCKS)
				.getSprite(WATER_FLOW_ID);
			float fu0 = flowSprite.getU0();
			float fu1 = flowSprite.getU1();
			float fv0 = flowSprite.getV0();
			float fv1 = flowSprite.getV1();
			float fSpanV = fv1 - fv0;
			int[][] cardinals = { {1, 0}, {-1, 0}, {0, 1}, {0, -1} };
			for (int si = 0; si < state.portalSpills.size(); si++) {
				ModPayloads.PortalSpill ps = state.portalSpills.get(si);
				int bx = Math.round(ps.localX());
				int by = Math.round(ps.localY());
				int bz = Math.round(ps.localZ());
				float flow = Math.abs(ps.flowRate());
				float cx = bx + 0.5f;
				float cz = bz + 0.5f;

				// Find the best interior dryColumn neighbor to determine inward pour direction & landing height.
				int inX = 0, inZ = 0;
				HullPocketHelper.DryColumn inCol = null;
				for (int[] d : cardinals) {
					int nx = bx + d[0];
					int nz = bz + d[1];
					for (int ci = 0; ci < state.dryColumns.size(); ci++) {
						HullPocketHelper.DryColumn col = state.dryColumns.get(ci);
						if (col.lx() == nx && col.lz() == nz && col.minDryY() <= by && col.maxDryY() >= by) {
							if (inCol == null || col.minDryY() < inCol.minDryY()) {
								inCol = col;
								inX = d[0];
								inZ = d[1];
							}
							break;
						}
					}
				}

				float targetY = by - 0.95f;
				if (inCol != null) {
					targetY = inCol.minDryY() + 0.02f;
					for (int ci = 0; ci < state.compartmentVisuals.size(); ci++) {
						ModPayloads.CompartmentVisual cv = state.compartmentVisuals.get(ci);
						if (inCol.lx() >= cv.minX() && inCol.lx() <= cv.maxX()
							&& inCol.lz() >= cv.minZ() && inCol.lz() <= cv.maxZ()
							&& inCol.maxDryY() >= cv.minY() && inCol.minDryY() <= cv.maxY()) {
							targetY = Math.max(targetY, Math.min(inCol.maxDryY() + 0.95f, cv.planeYLocal() + 0.5f));
							break;
						}
					}
				}

				int aBody = Math.min(185, Math.round(135 + flow * 20.0f));
				int aLip = Math.min(205, aBody + 28);
				int aFoot = Math.min(145, Math.round(92 + flow * 18.0f));

				if (inCol != null) {
					float sideX = -inZ;
					float sideZ = inX;
					float hwBase = Math.min(0.47f, 0.34f + flow * 0.08f);
					float holeH = Math.min(0.72f, 0.24f + flow * 0.22f);
					float sillY = by + 0.01f;
					float endY = Math.min(sillY - 0.04f, targetY);
					float shelfLipOff = 0.50f;
					float dropReach = 0.42f + Math.min(0.32f, flow * 0.14f);

					// Build a continuous 9-point volumetric stream spline:
					// 0..3: weir drawdown through the hole and across the shelf
					// 4..8: parabolic cascade off the shelf lip down to targetY
					int nPts = 9;
					int lipIdx = 3;
					float[] off = new float[nPts];
					float[] yTop = new float[nPts];
					float[] yBot = new float[nPts];
					float[] hw = new float[nPts];
					float[] arcV = new float[nPts];
					float lipTopY = sillY + holeH * 0.40f;
					for (int i = 0; i < nPts; i++) {
						if (i <= lipIdx) {
							float u = i / (float) lipIdx;
							off[i] = -0.48f + (shelfLipOff + 0.48f) * u;
							yBot[i] = sillY;
							yTop[i] = sillY + holeH * (1.0f - 0.60f * u * u);
							hw[i] = hwBase;
						} else {
							float t = (i - lipIdx) / (float) (nPts - 1 - lipIdx);
							off[i] = shelfLipOff + dropReach * t;
							yTop[i] = lipTopY - (lipTopY - endY) * (t * t);
							float rawBot = sillY - (sillY - endY) * (t * t);
							yBot[i] = Math.min(yTop[i] - 0.03f, rawBot);
							hw[i] = hwBase * (1.0f - 0.14f * t);
						}
						if (i == 0) {
							arcV[i] = 0.0f;
						} else {
							float dOff = off[i] - off[i - 1];
							float dY = yTop[i] - yTop[i - 1];
							arcV[i] = arcV[i - 1] + (float) Math.sqrt(dOff * dOff + dY * dY);
						}
					}
					float totalArc = Math.max(0.001f, arcV[nPts - 1]);

					// Outer exterior water face across the full breach opening up to real local sea level
					// (so the breach reads as the outside ocean pressing in instead of clear air).
					{
						float faceOff = -0.48f;
						float fx0 = cx + inX * faceOff - sideX * 0.50f;
						float fz0 = cz + inZ * faceOff - sideZ * 0.50f;
						float fx1 = cx + inX * faceOff + sideX * 0.50f;
						float fz1 = cz + inZ * faceOff + sideZ * 0.50f;
						float seaY0 = seaCenterLocal.y - ((fx0 - seaCenterLocal.x) * seaUpLocal.x + (fz0 - seaCenterLocal.z) * seaUpLocal.z) * invSeaUpY;
						float seaY1 = seaCenterLocal.y - ((fx1 - seaCenterLocal.x) * seaUpLocal.x + (fz1 - seaCenterLocal.z) * seaUpLocal.z) * invSeaUpY;
						float faceTop0 = Math.max(yTop[0], Math.min(by + 1.0f, seaY0));
						float faceTop1 = Math.max(yTop[0], Math.min(by + 1.0f, seaY1));
						float faceBot = by;
						addDoubleSidedWaterQuad(vc, mat, pose, state.lightCoords,
							fx0, faceTop0, fz0, fx0, faceBot, fz0, fx1, faceBot, fz1, fx1, faceTop1, fz1,
							u0, v0, u1, v1,
							56, 114, 224, 178, 44, 96, 206, 192,
							inX, 0.0f, inZ);
					}

					// Continuous top surface, underside (airborne arc), and left/right side cheeks
					for (int i = 0; i < nPts - 1; i++) {
						float u0t = arcV[i] / totalArc;
						float u1t = arcV[i + 1] / totalArc;
						float sv0 = fv0 + fSpanV * u0t;
						float sv1 = fv0 + fSpanV * u1t;

						// Color profile: ocean blue through hole -> bright foamy crest at shelf lip -> deeper blue at foot
						int r0, g0, b0, a0, r1, g1, b1, a1;
						if (i < lipIdx) {
							float k0 = i / (float) lipIdx;
							float k1 = (i + 1) / (float) lipIdx;
							r0 = Math.round(74 + 92 * k0 * k0);
							g0 = Math.round(138 + 78 * k0 * k0);
							b0 = Math.round(238 + 17 * k0 * k0);
							a0 = Math.round(aBody + (aLip - aBody) * k0);
							r1 = Math.round(74 + 92 * k1 * k1);
							g1 = Math.round(138 + 78 * k1 * k1);
							b1 = Math.round(238 + 17 * k1 * k1);
							a1 = Math.round(aBody + (aLip - aBody) * k1);
						} else {
							float k0 = (i - lipIdx) / (float) (nPts - 1 - lipIdx);
							float k1 = (i + 1 - lipIdx) / (float) (nPts - 1 - lipIdx);
							r0 = Math.round(166 - 108 * k0);
							g0 = Math.round(216 - 94 * k0);
							b0 = Math.round(255 - 24 * k0);
							a0 = Math.round(aLip + (aFoot - aLip) * k0);
							r1 = Math.round(166 - 108 * k1);
							g1 = Math.round(216 - 94 * k1);
							b1 = Math.round(255 - 24 * k1);
							a1 = Math.round(aLip + (aFoot - aLip) * k1);
						}

						float x0L = cx + inX * off[i] - sideX * hw[i];
						float z0L = cz + inZ * off[i] - sideZ * hw[i];
						float x0R = cx + inX * off[i] + sideX * hw[i];
						float z0R = cz + inZ * off[i] + sideZ * hw[i];
						float x1L = cx + inX * off[i + 1] - sideX * hw[i + 1];
						float z1L = cz + inZ * off[i + 1] - sideZ * hw[i + 1];
						float x1R = cx + inX * off[i + 1] + sideX * hw[i + 1];
						float z1R = cz + inZ * off[i + 1] + sideZ * hw[i + 1];

						// Top surface
						addDoubleSidedWaterQuad(vc, mat, pose, state.lightCoords,
							x0L, yTop[i], z0L, x1L, yTop[i + 1], z1L, x1R, yTop[i + 1], z1R, x0R, yTop[i], z0R,
							fu0, sv0, fu1, sv1,
							r0, g0, b0, a0, r1, g1, b1, a1,
							inX * 0.45f, 0.89f, inZ * 0.45f);

						// Underside surface for airborne cascade (gives genuine depth from below)
						if (i >= lipIdx) {
							addDoubleSidedWaterQuad(vc, mat, pose, state.lightCoords,
								x0L, yBot[i], z0L, x1L, yBot[i + 1], z1L, x1R, yBot[i + 1], z1R, x0R, yBot[i], z0R,
								fu0, sv0, fu1, sv1,
								Math.max(45, r0 - 22), Math.max(95, g0 - 26), Math.max(200, b0 - 12), Math.max(70, a0 - 22),
								Math.max(45, r1 - 22), Math.max(95, g1 - 26), Math.max(200, b1 - 12), Math.max(70, a1 - 22),
								-inX * 0.45f, -0.89f, -inZ * 0.45f);
						}

						// Left side cheek (solid volume)
						addDoubleSidedWaterQuad(vc, mat, pose, state.lightCoords,
							x0L, yTop[i], z0L, x1L, yTop[i + 1], z1L, x1L, yBot[i + 1], z1L, x0L, yBot[i], z0L,
							fu0, sv0, fu0 + (fu1 - fu0) * 0.35f, sv1,
							Math.max(50, r0 - 12), Math.max(106, g0 - 14), b0, Math.max(75, a0 - 18),
							Math.max(50, r1 - 12), Math.max(106, g1 - 14), b1, Math.max(75, a1 - 18),
							-sideX, 0.0f, -sideZ);

						// Right side cheek (solid volume)
						addDoubleSidedWaterQuad(vc, mat, pose, state.lightCoords,
							x0R, yTop[i], z0R, x1R, yTop[i + 1], z1R, x1R, yBot[i + 1], z1R, x0R, yBot[i], z0R,
							fu0, sv0, fu0 + (fu1 - fu0) * 0.35f, sv1,
							Math.max(50, r0 - 12), Math.max(106, g0 - 14), b0, Math.max(75, a0 - 18),
							Math.max(50, r1 - 12), Math.max(106, g1 - 14), b1, Math.max(75, a1 - 18),
							sideX, 0.0f, sideZ);
					}

					// Soft splash foam collar where the waterfall hits the cabin water/floor
					float impOff = off[nPts - 1];
					float impX = cx + inX * impOff;
					float impZ = cz + inZ * impOff;
					float splashR = hwBase * 1.32f;
					float splashY = endY + 0.018f;
					addDoubleSidedWaterQuad(vc, mat, pose, state.lightCoords,
						impX - sideX * splashR - inX * (splashR * 0.55f), splashY, impZ - sideZ * splashR - inZ * (splashR * 0.55f),
						impX - sideX * splashR + inX * (splashR * 0.55f), splashY, impZ - sideZ * splashR + inZ * (splashR * 0.55f),
						impX + sideX * splashR + inX * (splashR * 0.55f), splashY, impZ + sideZ * splashR + inZ * (splashR * 0.55f),
						impX + sideX * splashR - inX * (splashR * 0.55f), splashY, impZ + sideZ * splashR - inZ * (splashR * 0.55f),
						u0, v0, u1, v1,
						172, 218, 255, Math.min(165, aFoot + 30),
						130, 192, 250, Math.max(55, aFoot - 35),
						0.0f, 1.0f, 0.0f);
				} else {
					// Fallback for vertical floor/trapdoor spills with no horizontal dryColumn neighbor
					float hww = 0.24f;
					float pyTop = by + 0.95f;
					float pyBot = by - 0.95f;
					addDoubleSidedWaterQuad(vc, mat, pose, state.lightCoords,
						cx - hww, pyTop, cz, cx - hww, pyBot, cz, cx + hww, pyBot, cz, cx + hww, pyTop, cz,
						fu0, fv0, fu1, fv1,
						128, 186, 250, aBody, 82, 145, 238, aFoot,
						0.0f, 0.0f, 1.0f);
					addDoubleSidedWaterQuad(vc, mat, pose, state.lightCoords,
						cx, pyTop, cz - hww, cx, pyBot, cz - hww, cx, pyBot, cz + hww, cx, pyTop, cz + hww,
						fu0, fv0, fu1, fv1,
						128, 186, 250, aBody, 82, 145, 238, aFoot,
						1.0f, 0.0f, 0.0f);
				}
			}
		}
	}

	private static void addDoubleSidedWaterQuad(
		VertexConsumer vc,
		Matrix4f mat,
		PoseStack.Pose pose,
		int lightCoords,
		float x0, float y0, float z0,
		float x1, float y1, float z1,
		float x2, float y2, float z2,
		float x3, float y3, float z3,
		float u0, float v0, float u1, float v1,
		int rTop, int gTop, int bTop, int aTop,
		int rBot, int gBot, int bBot, int aBot,
		float nx, float ny, float nz
	) {
		vc.addVertex(mat, x0, y0, z0).setColor(rTop, gTop, bTop, aTop).setUv(u0, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(lightCoords).setNormal(pose, nx, ny, nz);
		vc.addVertex(mat, x1, y1, z1).setColor(rBot, gBot, bBot, aBot).setUv(u0, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(lightCoords).setNormal(pose, nx, ny, nz);
		vc.addVertex(mat, x2, y2, z2).setColor(rBot, gBot, bBot, aBot).setUv(u1, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(lightCoords).setNormal(pose, nx, ny, nz);
		vc.addVertex(mat, x3, y3, z3).setColor(rTop, gTop, bTop, aTop).setUv(u1, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(lightCoords).setNormal(pose, nx, ny, nz);

		vc.addVertex(mat, x3, y3, z3).setColor(rTop, gTop, bTop, aTop).setUv(u1, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(lightCoords).setNormal(pose, -nx, -ny, -nz);
		vc.addVertex(mat, x2, y2, z2).setColor(rBot, gBot, bBot, aBot).setUv(u1, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(lightCoords).setNormal(pose, -nx, -ny, -nz);
		vc.addVertex(mat, x1, y1, z1).setColor(rBot, gBot, bBot, aBot).setUv(u0, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(lightCoords).setNormal(pose, -nx, -ny, -nz);
		vc.addVertex(mat, x0, y0, z0).setColor(rTop, gTop, bTop, aTop).setUv(u0, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(lightCoords).setNormal(pose, -nx, -ny, -nz);
	}

	private static void addWaterEdgeQuad(
		VertexConsumer vc,
		Matrix4f mat,
		PoseStack.Pose pose,
		float x0, float y0, float z0,
		float x1, float y1, float z1,
		float x2, float y2, float z2,
		float x3, float y3, float z3,
		float offX, float offZ,
		float u0, float u1, float v0, float v1,
		int lightCoords
	) {
		if (Math.abs(y1 - y0) < 0.005f && Math.abs(y2 - y3) < 0.005f) {
			return;
		}
		// Inward-facing quad (shifted 3mm inward) + outward-facing quad (at 0mm) to avoid coplanar Z-fighting
		vc.addVertex(mat, x0 + offX, y0, z0 + offZ).setColor(63, 118, 228, 195).setUv(u0, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(lightCoords).setNormal(pose, 0.0f, 1.0f, 0.0f);
		vc.addVertex(mat, x1 + offX, y1, z1 + offZ).setColor(63, 118, 228, 195).setUv(u0, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(lightCoords).setNormal(pose, 0.0f, 1.0f, 0.0f);
		vc.addVertex(mat, x2 + offX, y2, z2 + offZ).setColor(63, 118, 228, 195).setUv(u1, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(lightCoords).setNormal(pose, 0.0f, 1.0f, 0.0f);
		vc.addVertex(mat, x3 + offX, y3, z3 + offZ).setColor(63, 118, 228, 195).setUv(u1, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(lightCoords).setNormal(pose, 0.0f, 1.0f, 0.0f);

		vc.addVertex(mat, x3, y3, z3).setColor(63, 118, 228, 195).setUv(u1, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(lightCoords).setNormal(pose, 0.0f, 1.0f, 0.0f);
		vc.addVertex(mat, x2, y2, z2).setColor(63, 118, 228, 195).setUv(u1, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(lightCoords).setNormal(pose, 0.0f, 1.0f, 0.0f);
		vc.addVertex(mat, x1, y1, z1).setColor(63, 118, 228, 195).setUv(u0, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(lightCoords).setNormal(pose, 0.0f, 1.0f, 0.0f);
		vc.addVertex(mat, x0, y0, z0).setColor(63, 118, 228, 195).setUv(u0, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(lightCoords).setNormal(pose, 0.0f, 1.0f, 0.0f);
	}

	private static float clampColumnY(
		Vector3f center,
		Vector3f normal,
		float invNormalY,
		float x,
		float z,
		HullPocketHelper.DryColumn col
	) {
		float y = center.y - ((x - center.x) * normal.x + (z - center.z) * normal.z) * invNormalY;
		return Math.max(col.minDryY(), Math.min(y, col.maxDryY() + 0.98f));
	}

	private static void addDoubleSidedQuad(
		VertexConsumer vc,
		Matrix4f mat,
		float x0, float y0, float z0,
		float x1, float y1, float z1,
		float x2, float y2, float z2,
		float x3, float y3, float z3
	) {
		vc.addVertex(mat, x0, y0, z0).setColor(0, 0, 0, 0);
		vc.addVertex(mat, x1, y1, z1).setColor(0, 0, 0, 0);
		vc.addVertex(mat, x2, y2, z2).setColor(0, 0, 0, 0);
		vc.addVertex(mat, x3, y3, z3).setColor(0, 0, 0, 0);

		vc.addVertex(mat, x3, y3, z3).setColor(0, 0, 0, 0);
		vc.addVertex(mat, x2, y2, z2).setColor(0, 0, 0, 0);
		vc.addVertex(mat, x1, y1, z1).setColor(0, 0, 0, 0);
		vc.addVertex(mat, x0, y0, z0).setColor(0, 0, 0, 0);
	}

	private static void renderWaterMesh(
		PoseStack.Pose pose,
		VertexConsumer vc,
		VesselRenderState state
	) {
		TextureAtlasSprite sprite = Minecraft.getInstance()
			.getAtlasManager()
			.getAtlasOrThrow(AtlasIds.BLOCKS)
			.getSprite(WATER_STILL_ID);
		float u0 = sprite.getU0();
		float u1 = sprite.getU1();
		float v0 = sprite.getV0();
		float v1 = sprite.getV1();

		Matrix4f mat = pose.pose();
		int sx = state.hfSizeX;
		int sz = state.hfSizeZ;
		float[] hf = state.heightfield;
		float sea = state.seaLevel;

		LongOpenHashSet dryLocalCols = SCRATCH_EXT_DRY_COLS;
		dryLocalCols.clear();
		for (HullPocketHelper.DryColumn col : state.dryColumns) {
			dryLocalCols.add(HullPocketHelper.packXZ(col.lx(), col.lz()));
		}

		Quaternionf invRot = SCRATCH_EXT_INV_ROT.set(state.rotation).invert();
		Vector3f probe = SCRATCH_EXT_PROBE;

		for (int x = 0; x < sx - 1; x++) {
			for (int z = 0; z < sz - 1; z++) {
				int worldX = state.hfOriginX + x;
				int worldZ = state.hfOriginZ + z;

				// Transform cell center into vessel's rotated local frame so dry pockets
				// are clipped cleanly regardless of ship yaw/pitch/roll.
				probe.set(
					(float) (worldX + 0.5 - state.entityX),
					0.0f,
					(float) (worldZ + 0.5 - state.entityZ)
				).rotate(invRot).add(state.comLocal.x + 0.5f, 0.0f, state.comLocal.z + 0.5f);
				int lx = (int) Math.floor(probe.x);
				int lz = (int) Math.floor(probe.z);
				if (dryLocalCols.contains(HullPocketHelper.packXZ(lx, lz))) {
					continue;
				}

				float d00 = hf[x * sz + z] - sea;
				float d10 = hf[(x + 1) * sz + z] - sea;
				float d11 = hf[(x + 1) * sz + (z + 1)] - sea;
				float d01 = hf[x * sz + (z + 1)] - sea;

				float maxAbsDisp = Math.max(
					Math.max(Math.abs(d00), Math.abs(d10)),
					Math.max(Math.abs(d11), Math.abs(d01))
				);
				if (maxAbsDisp < 0.015f) {
					continue;
				}

				int alpha = Math.min(165, (int) ((maxAbsDisp - 0.015f) * 700.0f));
				if (alpha <= 6) {
					continue;
				}

				float wx0 = (float) (worldX - state.entityX);
				float wx1 = wx0 + 1.0f;
				float wz0 = (float) (worldZ - state.entityZ);
				float wz1 = wz0 + 1.0f;
				float wy00 = (float) (sea + d00 - state.entityY) + 0.01f;
				float wy10 = (float) (sea + d10 - state.entityY) + 0.01f;
				float wy11 = (float) (sea + d11 - state.entityY) + 0.01f;
				float wy01 = (float) (sea + d01 - state.entityY) + 0.01f;

				vc.addVertex(mat, wx0, wy00, wz0).setColor(72, 136, 238, alpha).setUv(u0, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(state.lightCoords).setNormal(pose, 0.0f, 1.0f, 0.0f);
				vc.addVertex(mat, wx0, wy01, wz1).setColor(72, 136, 238, alpha).setUv(u0, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(state.lightCoords).setNormal(pose, 0.0f, 1.0f, 0.0f);
				vc.addVertex(mat, wx1, wy11, wz1).setColor(72, 136, 238, alpha).setUv(u1, v1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(state.lightCoords).setNormal(pose, 0.0f, 1.0f, 0.0f);
				vc.addVertex(mat, wx1, wy10, wz0).setColor(72, 136, 238, alpha).setUv(u1, v0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(state.lightCoords).setNormal(pose, 0.0f, 1.0f, 0.0f);
			}
		}
	}

	private static void renderSignText(
		PoseStack poseStack,
		SubmitNodeCollector collector,
		BlockState blockState,
		String[] lines,
		int lightCoords
	) {
		var font = net.minecraft.client.Minecraft.getInstance().font;
		poseStack.pushPose();
		if (blockState.getBlock() instanceof net.minecraft.world.level.block.WallSignBlock) {
			net.minecraft.core.Direction f = blockState.getValue(net.minecraft.world.level.block.WallSignBlock.FACING);
			float yawDeg = switch (f) {
				case NORTH -> 180.0f;
				case WEST -> 90.0f;
				case EAST -> -90.0f;
				default -> 0.0f;
			};
			poseStack.rotateAround(Axis.YP.rotationDegrees(yawDeg), 0.5f, 0.5f, 0.5f);
			poseStack.translate(0.5f, 0.53f, 0.09f);
		} else if (blockState.hasProperty(net.minecraft.world.level.block.StandingSignBlock.ROTATION)) {
			int rot = blockState.getValue(net.minecraft.world.level.block.StandingSignBlock.ROTATION);
			poseStack.rotateAround(Axis.YP.rotationDegrees(-rot * 22.5f), 0.5f, 0.5f, 0.5f);
			poseStack.translate(0.5f, 0.94f, 0.545f);
		} else {
			poseStack.popPose();
			return;
		}
		float s = 0.010416667f;
		poseStack.scale(s, -s, s);
		for (int i = 0; i < 4; i++) {
			String text = lines[i];
			if (text == null || text.isEmpty()) {
				continue;
			}
			var seq = net.minecraft.network.chat.Component.literal(text).getVisualOrderText();
			float x = -font.width(seq) * 0.5f;
			float y = (i - 1.5f) * 10.0f;
			collector.submitText(poseStack, x, y, seq, false, net.minecraft.client.gui.Font.DisplayMode.POLYGON_OFFSET, lightCoords, 0xFF000000, 0, 0);
		}
		poseStack.popPose();
	}

	private static void emitBreakShape(
		PoseStack.Pose pose,
		VertexConsumer vc,
		int light,
		net.minecraft.world.phys.shapes.VoxelShape shape
	) {
		for (net.minecraft.world.phys.AABB box : shape.toAabbs()) {
			emitBreakBox(pose, vc, light, box);
		}
	}

	private static void emitBreakBox(
		PoseStack.Pose pose,
		VertexConsumer vc,
		int light,
		net.minecraft.world.phys.AABB box
	) {
		Matrix4f mat = pose.pose();
		float x0 = (float) box.minX - 0.002f;
		float y0 = (float) box.minY - 0.002f;
		float z0 = (float) box.minZ - 0.002f;
		float x1 = (float) box.maxX + 0.002f;
		float y1 = (float) box.maxY + 0.002f;
		float z1 = (float) box.maxZ + 0.002f;
		float uX0 = (float) box.minX;
		float uX1 = (float) box.maxX;
		float uZ0 = (float) box.minZ;
		float uZ1 = (float) box.maxZ;
		float vY0 = 1.0f - (float) box.maxY;
		float vY1 = 1.0f - (float) box.minY;
		int ov = OverlayTexture.NO_OVERLAY;
		// Top (+Y)
		vc.addVertex(mat, x0, y1, z0).setColor(255, 255, 255, 255).setUv(uX0, uZ0).setOverlay(ov).setLight(light).setNormal(pose, 0, 1, 0);
		vc.addVertex(mat, x0, y1, z1).setColor(255, 255, 255, 255).setUv(uX0, uZ1).setOverlay(ov).setLight(light).setNormal(pose, 0, 1, 0);
		vc.addVertex(mat, x1, y1, z1).setColor(255, 255, 255, 255).setUv(uX1, uZ1).setOverlay(ov).setLight(light).setNormal(pose, 0, 1, 0);
		vc.addVertex(mat, x1, y1, z0).setColor(255, 255, 255, 255).setUv(uX1, uZ0).setOverlay(ov).setLight(light).setNormal(pose, 0, 1, 0);
		// Bottom (-Y)
		vc.addVertex(mat, x0, y0, z1).setColor(255, 255, 255, 255).setUv(uX0, uZ1).setOverlay(ov).setLight(light).setNormal(pose, 0, -1, 0);
		vc.addVertex(mat, x0, y0, z0).setColor(255, 255, 255, 255).setUv(uX0, uZ0).setOverlay(ov).setLight(light).setNormal(pose, 0, -1, 0);
		vc.addVertex(mat, x1, y0, z0).setColor(255, 255, 255, 255).setUv(uX1, uZ0).setOverlay(ov).setLight(light).setNormal(pose, 0, -1, 0);
		vc.addVertex(mat, x1, y0, z1).setColor(255, 255, 255, 255).setUv(uX1, uZ1).setOverlay(ov).setLight(light).setNormal(pose, 0, -1, 0);
		// North (-Z)
		vc.addVertex(mat, x1, y1, z0).setColor(255, 255, 255, 255).setUv(uX0, vY0).setOverlay(ov).setLight(light).setNormal(pose, 0, 0, -1);
		vc.addVertex(mat, x1, y0, z0).setColor(255, 255, 255, 255).setUv(uX0, vY1).setOverlay(ov).setLight(light).setNormal(pose, 0, 0, -1);
		vc.addVertex(mat, x0, y0, z0).setColor(255, 255, 255, 255).setUv(uX1, vY1).setOverlay(ov).setLight(light).setNormal(pose, 0, 0, -1);
		vc.addVertex(mat, x0, y1, z0).setColor(255, 255, 255, 255).setUv(uX1, vY0).setOverlay(ov).setLight(light).setNormal(pose, 0, 0, -1);
		// South (+Z)
		vc.addVertex(mat, x0, y1, z1).setColor(255, 255, 255, 255).setUv(uX0, vY0).setOverlay(ov).setLight(light).setNormal(pose, 0, 0, 1);
		vc.addVertex(mat, x0, y0, z1).setColor(255, 255, 255, 255).setUv(uX0, vY1).setOverlay(ov).setLight(light).setNormal(pose, 0, 0, 1);
		vc.addVertex(mat, x1, y0, z1).setColor(255, 255, 255, 255).setUv(uX1, vY1).setOverlay(ov).setLight(light).setNormal(pose, 0, 0, 1);
		vc.addVertex(mat, x1, y1, z1).setColor(255, 255, 255, 255).setUv(uX1, vY0).setOverlay(ov).setLight(light).setNormal(pose, 0, 0, 1);
		// West (-X)
		vc.addVertex(mat, x0, y1, z0).setColor(255, 255, 255, 255).setUv(uZ0, vY0).setOverlay(ov).setLight(light).setNormal(pose, -1, 0, 0);
		vc.addVertex(mat, x0, y0, z0).setColor(255, 255, 255, 255).setUv(uZ0, vY1).setOverlay(ov).setLight(light).setNormal(pose, -1, 0, 0);
		vc.addVertex(mat, x0, y0, z1).setColor(255, 255, 255, 255).setUv(uZ1, vY1).setOverlay(ov).setLight(light).setNormal(pose, -1, 0, 0);
		vc.addVertex(mat, x0, y1, z1).setColor(255, 255, 255, 255).setUv(uZ1, vY0).setOverlay(ov).setLight(light).setNormal(pose, -1, 0, 0);
		// East (+X)
		vc.addVertex(mat, x1, y1, z1).setColor(255, 255, 255, 255).setUv(uZ0, vY0).setOverlay(ov).setLight(light).setNormal(pose, 1, 0, 0);
		vc.addVertex(mat, x1, y0, z1).setColor(255, 255, 255, 255).setUv(uZ0, vY1).setOverlay(ov).setLight(light).setNormal(pose, 1, 0, 0);
		vc.addVertex(mat, x1, y0, z0).setColor(255, 255, 255, 255).setUv(uZ1, vY1).setOverlay(ov).setLight(light).setNormal(pose, 1, 0, 0);
		vc.addVertex(mat, x1, y1, z0).setColor(255, 255, 255, 255).setUv(uZ1, vY0).setOverlay(ov).setLight(light).setNormal(pose, 1, 0, 0);
	}

	public static class VesselRenderState extends EntityRenderState {
		public final Quaternionf rotation = new Quaternionf();
		public final Vector3f comLocal = new Vector3f();
		public PhysicsVesselEntity entityRef;
		public List<ModPayloads.VoxelEntry> voxels = List.of();
		public LongOpenHashSet solidSet = LongOpenHashSet.of();
		public long breakPosKey;
		public int breakStage = -1;
		public int hfOriginX;
		public int hfOriginZ;
		public int hfSizeX;
		public int hfSizeZ;
		public float[] heightfield = new float[0];
		public double entityX;
		public double entityY;
		public double entityZ;
		public BlockPos basePos = BlockPos.ZERO;
		public int baseBlockLight;
		public int baseSkyLight;
		public it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap localBlockLights;
		public it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap localSkyLights;
		public List<HullPocketHelper.DryColumn> dryColumns = List.of();
		public float floodFraction;
		public float interiorWaterY;
		public List<ModPayloads.CompartmentVisual> compartmentVisuals = List.of();
		public List<ModPayloads.PortalSpill> portalSpills = List.of();
		public float seaLevel = 62.8889f;
		public boolean isWreck;
		public final Vector3f linVel = new Vector3f();
		public final Vector3f angVel = new Vector3f();
		public float gameTime;
		public boolean hasAimedVoxel;
		public int aimedLx;
		public int aimedLy;
		public int aimedLz;
	}

	private static void emitAimedWireframe(
		PoseStack.Pose pose,
		VertexConsumer vc,
		net.minecraft.world.phys.shapes.VoxelShape shape
	) {
		var bounds = shape.bounds();
		float cx = (float) ((bounds.minX + bounds.maxX) * 0.5);
		float cy = (float) ((bounds.minY + bounds.maxY) * 0.5);
		float cz = (float) ((bounds.minZ + bounds.maxZ) * 0.5);
		shape.forAllEdges((x0, y0, z0, x1, y1, z1) -> {
			float dx = (float) (x1 - x0);
			float dy = (float) (y1 - y0);
			float dz = (float) (z1 - z0);
			float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
			float nx = len > 1e-5f ? dx / len : 0.0f;
			float ny = len > 1e-5f ? dy / len : 1.0f;
			float nz = len > 1e-5f ? dz / len : 0.0f;
			emitWireEdge(
				pose, vc,
				(float) x0 + Math.signum((float) x0 - cx) * 0.002f,
				(float) y0 + Math.signum((float) y0 - cy) * 0.002f,
				(float) z0 + Math.signum((float) z0 - cz) * 0.002f,
				(float) x1 + Math.signum((float) x1 - cx) * 0.002f,
				(float) y1 + Math.signum((float) y1 - cy) * 0.002f,
				(float) z1 + Math.signum((float) z1 - cz) * 0.002f,
				nx, ny, nz
			);
		});
	}

	private static void emitWireEdge(
		PoseStack.Pose pose,
		VertexConsumer vc,
		float x0, float y0, float z0,
		float x1, float y1, float z1,
		float nx, float ny, float nz
	) {
		vc.addVertex(pose, x0, y0, z0).setColor(0, 0, 0, 102).setNormal(pose, nx, ny, nz).setLineWidth(2.0f);
		vc.addVertex(pose, x1, y1, z1).setColor(0, 0, 0, 102).setNormal(pose, nx, ny, nz).setLineWidth(2.0f);
	}

	private static final class VesselBlockRenderState extends MovingBlockRenderState {
		private final int baseBlockLight;
		private final int baseSkyLight;
		private final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap localBlockLights;
		private final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap localSkyLights;
		private final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<BlockState> voxelStateMap;

		VesselBlockRenderState(
			int baseBlockLight,
			int baseSkyLight,
			it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap localBlockLights,
			it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap localSkyLights,
			it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<BlockState> voxelStateMap
		) {
			this.baseBlockLight = baseBlockLight;
			this.baseSkyLight = baseSkyLight;
			this.localBlockLights = localBlockLights;
			this.localSkyLights = localSkyLights;
			this.voxelStateMap = voxelStateMap;
		}

		@Override
		public BlockState getBlockState(BlockPos pos) {
			return voxelStateMap.getOrDefault(
				HullPocketHelper.packPos(pos.getX(), pos.getY(), pos.getZ()),
				net.minecraft.world.level.block.Blocks.AIR.defaultBlockState()
			);
		}

		@Override
		public int getMinY() {
			return -64;
		}

		@Override
		public int getHeight() {
			return 320;
		}

		@Override
		public int getBrightness(net.minecraft.world.level.LightLayer layer, BlockPos pos) {
			long key = HullPocketHelper.packPos(pos.getX(), pos.getY(), pos.getZ());
			if (layer == net.minecraft.world.level.LightLayer.BLOCK) {
				int local = localBlockLights.getOrDefault(key, 0);
				return Math.max(baseBlockLight, local);
			}
			int localSky = localSkyLights.isEmpty() ? 15 : localSkyLights.getOrDefault(key, 15);
			return Math.min(baseSkyLight, localSky);
		}

		@Override
		public int getRawBrightness(BlockPos pos, int amount) {
			int sky = Math.max(0, getBrightness(net.minecraft.world.level.LightLayer.SKY, pos) - amount);
			int blk = getBrightness(net.minecraft.world.level.LightLayer.BLOCK, pos);
			return Math.max(sky, blk);
		}
	}

	private static final class VesselLightEngine extends net.minecraft.world.level.lighting.LevelLightEngine {
		private final int baseSkyLight;
		private final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap localSkyLights;
		private final net.minecraft.world.level.lighting.LayerLightEventListener blockListener;
		private final net.minecraft.world.level.lighting.LayerLightEventListener skyListener;

		VesselLightEngine(
			Level level,
			int baseBlockLight,
			int baseSkyLight,
			it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap localBlockLights,
			it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap localSkyLights
		) {
			super(new net.minecraft.world.level.chunk.LightChunkGetter() {
				@Override
				public net.minecraft.world.level.chunk.LightChunk getChunkForLighting(int x, int z) {
					return null;
				}

				@Override
				public net.minecraft.world.level.BlockGetter getLevel() {
					return level;
				}
			}, false, false);
			this.baseSkyLight = baseSkyLight;
			this.localSkyLights = localSkyLights;
			this.blockListener = new VesselLayerListener(true, baseBlockLight, baseSkyLight, localBlockLights, localSkyLights);
			this.skyListener = new VesselLayerListener(false, baseBlockLight, baseSkyLight, localBlockLights, localSkyLights);
		}

		@Override
		public net.minecraft.world.level.lighting.LayerLightEventListener getLayerListener(net.minecraft.world.level.LightLayer layer) {
			return layer == net.minecraft.world.level.LightLayer.BLOCK ? blockListener : skyListener;
		}

		@Override
		public int getRawBrightness(BlockPos pos, int amount) {
			int sky = Math.max(0, skyListener.getLightValue(pos) - amount);
			int blk = blockListener.getLightValue(pos);
			return Math.max(sky, blk);
		}
	}

	private static final class VesselLayerListener implements net.minecraft.world.level.lighting.LayerLightEventListener {
		private final boolean isBlock;
		private final int baseBlockLight;
		private final int baseSkyLight;
		private final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap localBlockLights;
		private final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap localSkyLights;

		VesselLayerListener(
			boolean isBlock,
			int baseBlockLight,
			int baseSkyLight,
			it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap localBlockLights,
			it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap localSkyLights
		) {
			this.isBlock = isBlock;
			this.baseBlockLight = baseBlockLight;
			this.baseSkyLight = baseSkyLight;
			this.localBlockLights = localBlockLights;
			this.localSkyLights = localSkyLights;
		}

		@Override
		public int getLightValue(BlockPos pos) {
			long key = HullPocketHelper.packPos(pos.getX(), pos.getY(), pos.getZ());
			if (!isBlock) {
				int localSky = localSkyLights.isEmpty() ? 15 : localSkyLights.getOrDefault(key, 15);
				return Math.min(baseSkyLight, localSky);
			}
			int local = localBlockLights.getOrDefault(key, 0);
			return Math.max(baseBlockLight, local);
		}

		@Override
		public net.minecraft.world.level.chunk.DataLayer getDataLayerData(net.minecraft.core.SectionPos pos) {
			return null;
		}

		@Override
		public void checkBlock(BlockPos pos) {}

		@Override
		public boolean hasLightWork() {
			return false;
		}

		@Override
		public int runLightUpdates() {
			return 0;
		}

		@Override
		public void updateSectionStatus(net.minecraft.core.SectionPos pos, boolean isEmpty) {}

		@Override
		public void setLightEnabled(net.minecraft.world.level.ChunkPos pos, boolean enabled) {}

		@Override
		public void propagateLightSources(net.minecraft.world.level.ChunkPos pos) {}
	}
}
