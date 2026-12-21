package com.mcphy.client.render;

import com.mcphy.PerfProfiler;
import com.mcphy.network.ModPayloads;
import com.mojang.blaze3d.vertex.PoseStack;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.block.MovingBlockRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix3f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Batched client renderer for storm-detached compound trees and weak building debris.
 * Smoothly interpolates poses between 20 Hz server snapshots and lerps into quantized
 * block-grid alignment during the final 8 ticks before world reintegration.
 */
public final class DebrisRenderer {
	private static final class ClientDebrisState {
		double prevX, prevY, prevZ;
		double currX, currY, currZ;
		final Quaternionf prevRot = new Quaternionf();
		final Quaternionf currRot = new Quaternionf();
		float prevReintT, currReintT;
		List<ModPayloads.DebrisVoxelInfo> voxels;
	}

	private static final Map<Long, ClientDebrisState> DEBRIS = new HashMap<>();
	private static volatile long lastUpdateNanos = 0L;

	private DebrisRenderer() {
	}

	public static void initialize() {
		LevelRenderEvents.COLLECT_SUBMITS.register(DebrisRenderer::onCollectSubmits);
	}

	public static void reset() {
		synchronized (DEBRIS) {
			DEBRIS.clear();
		}
		lastUpdateNanos = 0L;
	}

	public static void update(ModPayloads.DebrisSyncPayload payload) {
		if (payload == null) {
			return;
		}
		synchronized (DEBRIS) {
			Map<Long, ClientDebrisState> next = new HashMap<>(payload.debris().size());
			for (ModPayloads.DebrisPoseInfo p : payload.debris()) {
				ClientDebrisState st = DEBRIS.get(p.debrisId());
				if (st == null) {
					st = new ClientDebrisState();
					st.prevX = p.x();
					st.prevY = p.y();
					st.prevZ = p.z();
					st.prevRot.set(p.qx(), p.qy(), p.qz(), p.qw()).normalize();
					st.prevReintT = p.reintegrateT();
				} else {
					st.prevX = st.currX;
					st.prevY = st.currY;
					st.prevZ = st.currZ;
					st.prevRot.set(st.currRot);
					st.prevReintT = st.currReintT;
				}
				st.currX = p.x();
				st.currY = p.y();
				st.currZ = p.z();
				st.currRot.set(p.qx(), p.qy(), p.qz(), p.qw()).normalize();
				st.currReintT = p.reintegrateT();
				st.voxels = p.voxels();
				next.put(p.debrisId(), st);
			}
			DEBRIS.clear();
			DEBRIS.putAll(next);
		}
		lastUpdateNanos = System.nanoTime();
	}

	private static void onCollectSubmits(LevelRenderContext context) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.level == null || mc.player == null) {
			return;
		}
		long now = System.nanoTime();
		float alpha = lastUpdateNanos == 0L ? 1.0f : Math.max(0.0f, Math.min(1.0f, (now - lastUpdateNanos) / 50_000_000.0f));

		Vec3 cam = context.levelState().cameraRenderState.pos;
		PoseStack poseStack = context.poseStack();
		SubmitNodeCollector collector = context.submitNodeCollector();
		BlockPos.MutableBlockPos lightPos = new BlockPos.MutableBlockPos();
		Quaternionf interpRot = new Quaternionf();
		Quaternionf targetRot = new Quaternionf();
		MovingBlockRenderState mbs = new MovingBlockRenderState();

		synchronized (DEBRIS) {
			if (DEBRIS.isEmpty()) {
				return;
			}
			for (ClientDebrisState st : DEBRIS.values()) {
				if (st.voxels == null || st.voxels.isEmpty()) {
					continue;
				}
				double ix = st.prevX + (st.currX - st.prevX) * alpha;
				double iy = st.prevY + (st.currY - st.prevY) * alpha;
				double iz = st.prevZ + (st.currZ - st.prevZ) * alpha;
				st.prevRot.slerp(st.currRot, alpha, interpRot);

				float rt = st.prevReintT + (st.currReintT - st.prevReintT) * alpha;
				if (rt > 0.001f) {
					double qx = Math.round(ix) + 0.5;
					double qy = Math.round(iy) + 0.5;
					double qz = Math.round(iz) + 0.5;
					ix += (qx - ix) * rt;
					iy += (qy - iy) * rt;
					iz += (qz - iz) * rt;
					snapQuat90(interpRot, targetRot);
					interpRot.slerp(targetRot, rt, interpRot);
				}

				lightPos.set((int) Math.floor(ix), (int) Math.floor(iy + 0.5), (int) Math.floor(iz));
				int sky = mc.level.getBrightness(LightLayer.SKY, lightPos);
				int blk = mc.level.getBrightness(LightLayer.BLOCK, lightPos);
				int lightCoords = (sky << 20) | (blk << 4);

				poseStack.pushPose();
				poseStack.translate(ix - cam.x, iy - cam.y, iz - cam.z);
				poseStack.rotateAround(interpRot, 0.0f, 0.0f, 0.0f);
				poseStack.translate(-0.5, -0.5, -0.5);

				for (ModPayloads.DebrisVoxelInfo v : st.voxels) {
					BlockState bs = Block.stateById(v.blockStateId());
					if (bs.isAir()) {
						continue;
					}
					poseStack.pushPose();
					poseStack.translate(v.dx(), v.dy(), v.dz());
					MovingBlockRenderState blockMbs = new MovingBlockRenderState();
					blockMbs.randomSeedPos = lightPos;
					blockMbs.blockPos = lightPos;
					blockMbs.blockState = bs;
					blockMbs.biome = mc.level.getBiome(lightPos);
					blockMbs.lightEngine = mc.level.getLightEngine();
					collector.submitMovingBlock(poseStack, blockMbs, PerfProfiler.isDebugOutlineEnabled() ? 0xFFFF2828 : 0);
					poseStack.popPose();
				}

				poseStack.popPose();
			}
		}
		letUnused(mbs);
	}

	private static void letUnused(MovingBlockRenderState ignored) {
	}

	private static void snapQuat90(Quaternionf src, Quaternionf out) {
		Matrix3f m = new Matrix3f().set(src);
		Vector3f cx = snapAxis(new Vector3f(m.m00, m.m01, m.m02));
		Vector3f cy = snapAxis(new Vector3f(m.m10, m.m11, m.m12));
		if (cx.cross(cy, new Vector3f()).lengthSquared() < 0.5f) {
			cy = Math.abs(cx.x) < 0.5f ? new Vector3f(1, 0, 0) : new Vector3f(0, 1, 0);
		}
		Vector3f cz = cx.cross(cy, new Vector3f());
		Matrix3f snapped = new Matrix3f(cx.x, cx.y, cx.z, cy.x, cy.y, cy.z, cz.x, cz.y, cz.z);
		out.setFromNormalized(snapped).normalize();
	}

	private static Vector3f snapAxis(Vector3f v) {
		float ax = Math.abs(v.x), ay = Math.abs(v.y), az = Math.abs(v.z);
		if (ax >= ay && ax >= az) return new Vector3f(Math.signum(v.x), 0, 0);
		if (ay >= ax && ay >= az) return new Vector3f(0, Math.signum(v.y), 0);
		return new Vector3f(0, 0, Math.signum(v.z));
	}
}
