package com.mcphy.client.render;

import com.mcphy.block.PhysicsHelmBlock;
import com.mcphy.entity.PhysicsVesselEntity;
import com.mcphy.network.ModPayloads;
import com.mcphy.physics.HullPocketHelper;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.data.AtlasIds;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Renders dock mooring lines, vessel-to-vessel tow lines, and deployed ship anchor
 * chains (reflecting chain scope and multi-anchor opposition slack) using Minecraft's
 * vanilla leash render type.
 */
public final class MooringLineRenderer {
	private static final class ClientAnchorDrop {
		float worldX, worldY, worldZ;
		float scope;
	}

	private static final Identifier WHITE_TEX_ID = Identifier.withDefaultNamespace("block/white_concrete");
	private static volatile List<ModPayloads.TetherEntry> activeTethers = List.of();
	private static volatile List<ModPayloads.LifelineEntry> activeLifelines = List.of();
	private static long lastLifelineRevision = -1L;
	private static Identifier lastLifelineDim = null;
	private static final Map<Long, ClientAnchorDrop> CLIENT_ANCHOR_DROPS = new HashMap<>();

	private MooringLineRenderer() {
	}

	public static void update(ModPayloads.TetherSyncPayload payload) {
		activeTethers = payload != null ? payload.tethers() : List.of();
	}

	public static void updateLifelines(ModPayloads.LifelineSyncPayload payload) {
		if (payload == null) {
			return;
		}
		if (lastLifelineDim != null && !lastLifelineDim.equals(payload.dimension())) {
			lastLifelineRevision = -1L;
		}
		if (payload.revision() <= lastLifelineRevision) {
			return;
		}
		lastLifelineRevision = payload.revision();
		lastLifelineDim = payload.dimension();
		activeLifelines = payload.lifelines();
	}

	public static void clearLifelines() {
		lastLifelineRevision = -1L;
		lastLifelineDim = null;
		activeLifelines = List.of();
	}

	public static void initialize() {
		LevelRenderEvents.COLLECT_SUBMITS.register(MooringLineRenderer::onCollectSubmits);
	}

	private static void onCollectSubmits(LevelRenderContext context) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.level == null || mc.player == null) {
			return;
		}
		List<ModPayloads.TetherEntry> list = activeTethers;
		List<ModPayloads.LifelineEntry> lifelines = (lastLifelineDim != null && mc.level.dimension().identifier().equals(lastLifelineDim))
			? activeLifelines : List.of();
		List<PhysicsVesselEntity> nearbyVessels = mc.level.getEntitiesOfClass(
			PhysicsVesselEntity.class,
			mc.player.getBoundingBox().inflate(96.0)
		);
		boolean hasAnyAnchor = false;
		for (PhysicsVesselEntity v : nearbyVessels) {
			for (ModPayloads.VoxelEntry ve : v.getVoxels()) {
				if ((ve.flags() & (PhysicsHelmBlock.FLAG_SHIP_ANCHOR | PhysicsHelmBlock.FLAG_ANCHOR_DEPLOYED))
					== (PhysicsHelmBlock.FLAG_SHIP_ANCHOR | PhysicsHelmBlock.FLAG_ANCHOR_DEPLOYED)) {
					hasAnyAnchor = true;
					break;
				}
			}
			if (hasAnyAnchor) break;
		}
		if (list.isEmpty() && lifelines.isEmpty() && !hasAnyAnchor) {
			CLIENT_ANCHOR_DROPS.clear();
			return;
		}

		Vec3 cam = context.levelState().cameraRenderState.pos;
		PoseStack poseStack = context.poseStack();
		poseStack.pushPose();
		poseStack.translate(-cam.x, -cam.y, -cam.z);

		TextureAtlasSprite sprite = mc.getAtlasManager()
			.getAtlasOrThrow(AtlasIds.BLOCKS)
			.getSprite(WHITE_TEX_ID);
		float u = (sprite.getU0() + sprite.getU1()) * 0.5f;
		float v = (sprite.getV0() + sprite.getV1()) * 0.5f;

		boolean drawAnchors = hasAnyAnchor;
		context.submitNodeCollector().order(0).submitCustomGeometry(
			poseStack,
			RenderTypes.entityTranslucent(TextureAtlas.LOCATION_BLOCKS, false),
			(pose, vc) -> {
				if (!list.isEmpty()) {
					renderAllTethers(pose, vc, mc, list, u, v);
				}
				if (!lifelines.isEmpty()) {
					renderAllLifelines(pose, vc, mc, lifelines, u, v);
				}
				if (drawAnchors) {
					renderAllShipAnchors(pose, vc, mc, nearbyVessels, u, v);
				} else {
					CLIENT_ANCHOR_DROPS.clear();
				}
			}
		);

		poseStack.popPose();
	}

	private static void renderAllTethers(
		PoseStack.Pose pose,
		VertexConsumer vc,
		Minecraft mc,
		List<ModPayloads.TetherEntry> list,
		float u,
		float v
	) {
		Matrix4f mat = pose.pose();
		Vector3f pA = new Vector3f();
		Vector3f pB = new Vector3f();
		Quaternionf rot = new Quaternionf();
		BlockPos.MutableBlockPos lightPos = new BlockPos.MutableBlockPos();
		float pt = mc.getDeltaTracker().getGameTimeDeltaPartialTick(true);

		for (ModPayloads.TetherEntry t : list) {
			if (!(mc.level.getEntity(t.entityIdA()) instanceof PhysicsVesselEntity vA)) {
				continue;
			}
			vA.getInterpolatedRotation(pt, rot);
			pA.set(
				t.lxA() - vA.getComLocal().x,
				t.lyA() - vA.getComLocal().y,
				t.lzA() - vA.getComLocal().z
			).rotate(rot).add(
				(float) vA.getInterpolatedX(pt),
				(float) vA.getInterpolatedY(pt),
				(float) vA.getInterpolatedZ(pt)
			);

			if (t.entityIdB() >= 0) {
				if (!(mc.level.getEntity(t.entityIdB()) instanceof PhysicsVesselEntity vB)) {
					continue;
				}
				vB.getInterpolatedRotation(pt, rot);
				pB.set(
					t.lxB() - vB.getComLocal().x,
					t.lyB() - vB.getComLocal().y,
					t.lzB() - vB.getComLocal().z
				).rotate(rot).add(
					(float) vB.getInterpolatedX(pt),
					(float) vB.getInterpolatedY(pt),
					(float) vB.getInterpolatedZ(pt)
				);
			} else {
				pB.set(t.worldBX(), t.worldBY(), t.worldBZ());
			}

			lightPos.set(
				(pA.x + pB.x) * 0.5f,
				(pA.y + pB.y) * 0.5f,
				(pA.z + pB.z) * 0.5f
			);
			int sky = mc.level.getBrightness(LightLayer.SKY, lightPos);
			int blk = mc.level.getBrightness(LightLayer.BLOCK, lightPos);
			int light = (sky << 20) | (blk << 4);

			float dist = pA.distance(pB);
			float minSag = dist >= t.restLen() ? 0.0f : 0.06f;
			emitLeashStrip(pose, vc, mat, pA, pB, t.restLen(), light, false, minSag, u, v);
		}
	}

	private static void renderAllLifelines(
		PoseStack.Pose pose,
		VertexConsumer vc,
		Minecraft mc,
		List<ModPayloads.LifelineEntry> lifelines,
		float u,
		float v
	) {
		Matrix4f mat = pose.pose();
		Vector3f pA = new Vector3f();
		Vector3f pB = new Vector3f();
		Quaternionf rot = new Quaternionf();
		BlockPos.MutableBlockPos lightPos = new BlockPos.MutableBlockPos();
		float pt = mc.getDeltaTracker().getGameTimeDeltaPartialTick(true);

		for (ModPayloads.LifelineEntry l : lifelines) {
			if (!(mc.level.getEntity(l.playerEntityId()) instanceof net.minecraft.world.entity.player.Player player) || player.isRemoved()) {
				continue;
			}
			Vec3 playerPos = player.getPosition(pt);
			boolean localFirstPerson = (player == mc.player && mc.options.getCameraType().isFirstPerson());
			float waistY = localFirstPerson ? 0.55f : 0.90f;
			pB.set((float) playerPos.x, (float) playerPos.y + waistY, (float) playerPos.z);

			if (l.bodyId() == 0L) {
				pA.set(l.wrapX(), l.wrapY(), l.wrapZ());
				lightPos.set((pA.x + pB.x) * 0.5f, (pA.y + pB.y) * 0.5f, (pA.z + pB.z) * 0.5f);
				int sky = mc.level.getBrightness(LightLayer.SKY, lightPos);
				int blk = mc.level.getBrightness(LightLayer.BLOCK, lightPos);
				int light = (sky << 20) | (blk << 4);
				float dist = pA.distance(pB);
				float minSag = (l.taut() || dist >= l.slackLen()) ? 0.0f : 0.14f;
				emitLeashStrip(pose, vc, mat, pA, pB, l.slackLen(), light, false, minSag, u, v);
				if (l.reeling()) {
					emitAnchorHead(pose, vc, mat, pA.x, pA.y - 0.08f, pA.z, light, u, v);
				}
				continue;
			}
			if (!(mc.level.getEntity(l.vesselEntityId()) instanceof PhysicsVesselEntity vessel) || vessel.isRemoved()) {
				continue;
			}
			vessel.getInterpolatedRotation(pt, rot);
			Vector3f com = vessel.getComLocal();
			pA.set(l.lx() - com.x, l.ly() - com.y, l.lz() - com.z)
				.rotate(rot)
				.add((float) vessel.getInterpolatedX(pt), (float) vessel.getInterpolatedY(pt), (float) vessel.getInterpolatedZ(pt));

			lightPos.set((pA.x + pB.x) * 0.5f, (pA.y + pB.y) * 0.5f, (pA.z + pB.z) * 0.5f);
			int sky = mc.level.getBrightness(LightLayer.SKY, lightPos);
			int blk = mc.level.getBrightness(LightLayer.BLOCK, lightPos);
			int light = (sky << 20) | (blk << 4);

			float dist;
			if (l.hasWrap()) {
				Vector3f pWrap = new Vector3f(l.wrapX() - com.x, l.wrapY() - com.y, l.wrapZ() - com.z)
					.rotate(rot)
					.add((float) vessel.getInterpolatedX(pt), (float) vessel.getInterpolatedY(pt), (float) vessel.getInterpolatedZ(pt));
				float seg1 = pA.distance(pWrap);
				float seg2 = pWrap.distance(pB);
				dist = seg1 + seg2;
				float remSlack = Math.max(0.5f, l.slackLen() - seg1);
				float minSag = (l.taut() || seg2 >= remSlack) ? 0.02f : 0.14f;
				emitLeashStrip(pose, vc, mat, pA, pWrap, seg1, light, false, 0.02f, u, v);
				emitLeashStrip(pose, vc, mat, pWrap, pB, remSlack, light, false, minSag, u, v);
			} else {
				dist = pA.distance(pB);
				float minSag = (l.taut() || dist >= l.slackLen()) ? 0.02f : 0.16f;
				emitLeashStrip(pose, vc, mat, pA, pB, l.slackLen(), light, false, minSag, u, v);
			}
			if (l.reeling()) {
				emitAnchorHead(pose, vc, mat, pA.x, pA.y - 0.08f, pA.z, light, u, v);
			}
		}
	}

	private static void renderAllShipAnchors(
		PoseStack.Pose pose,
		VertexConsumer vc,
		Minecraft mc,
		List<PhysicsVesselEntity> vessels,
		float u,
		float v
	) {
		Matrix4f mat = pose.pose();
		Quaternionf rot = new Quaternionf();
		Vector3f pA = new Vector3f();
		Vector3f pB = new Vector3f();
		BlockPos.MutableBlockPos probe = new BlockPos.MutableBlockPos();
		Set<Long> seen = new HashSet<>();
		List<ModPayloads.VoxelEntry> deployed = new ArrayList<>();

		for (PhysicsVesselEntity vessel : vessels) {
			deployed.clear();
			for (ModPayloads.VoxelEntry ve : vessel.getVoxels()) {
				if ((ve.flags() & (PhysicsHelmBlock.FLAG_SHIP_ANCHOR | PhysicsHelmBlock.FLAG_ANCHOR_DEPLOYED))
					== (PhysicsHelmBlock.FLAG_SHIP_ANCHOR | PhysicsHelmBlock.FLAG_ANCHOR_DEPLOYED)) {
					deployed.add(ve);
				}
			}
			if (deployed.isEmpty()) {
				continue;
			}
			Vector3f com = vessel.getComLocal();
			float sumDirX = 0.0f, sumDirZ = 0.0f, maxSpan = 0.0f;
			for (ModPayloads.VoxelEntry ve : deployed) {
				float rx = ve.lx() - com.x;
				float rz = ve.lz() - com.z;
				float len = (float) Math.hypot(rx, rz);
				maxSpan = Math.max(maxSpan, len);
				if (len > 0.25f) {
					sumDirX += rx / len;
					sumDirZ += rz / len;
				}
			}
			float opposition = (deployed.size() >= 2 && maxSpan >= 1.5f)
				? Math.max(0.0f, Math.min(1.0f, 1.0f - (float) Math.hypot(sumDirX, sumDirZ) / deployed.size()))
				: 0.0f;
			float slackFrac = 0.55f - 0.47f * opposition;

			vessel.getInterpolatedRotation(1.0f, rot);
			float vx = (float) vessel.getInterpolatedX(1.0f);
			float vy = (float) vessel.getInterpolatedY(1.0f);
			float vz = (float) vessel.getInterpolatedZ(1.0f);
			float seaLevel = vessel.getSeaLevel();

			for (ModPayloads.VoxelEntry ve : deployed) {
				pA.set(ve.lx() - com.x, ve.ly() - com.y - 0.45f, ve.lz() - com.z).rotate(rot).add(vx, vy, vz);
				long key = (((long) vessel.getId()) << 32) ^ (HullPocketHelper.packPos(ve.lx(), ve.ly(), ve.lz()) & 0xFFFFFFFFL);
				seen.add(key);

				ClientAnchorDrop drop = CLIENT_ANCHOR_DROPS.get(key);
				if (drop == null) {
					drop = new ClientAnchorDrop();
					float bedY = Math.max(pA.y - 22.0f, seaLevel - 8.0f);
					int startY = (int) Math.floor(pA.y - 0.25f);
					int px = (int) Math.floor(pA.x);
					int pz = (int) Math.floor(pA.z);
					for (int y = startY; y >= startY - 22 && y >= mc.level.getMinY(); y--) {
						probe.set(px, y, pz);
						BlockState bs = mc.level.getBlockState(probe);
						if (!bs.getCollisionShape(mc.level, probe).isEmpty()) {
							bedY = y + 1.0f;
							break;
						}
					}
					float depth = Math.max(0.0f, seaLevel - bedY);
					drop.scope = (pA.y > seaLevel + 3.5f && depth < 0.5f)
						? 5.0f
						: Math.max(4.0f, Math.min(22.0f, 3.5f + depth * 0.65f));
					drop.worldX = pA.x;
					drop.worldY = Math.min(pA.y - 0.4f, bedY + 0.08f);
					drop.worldZ = pA.z;
					CLIENT_ANCHOR_DROPS.put(key, drop);
				}

				float dx = drop.worldX - pA.x;
				float dz = drop.worldZ - pA.z;
				float horizDist = (float) Math.hypot(dx, dz);
				float slackRadius = drop.scope * slackFrac;
				if (horizDist > drop.scope * 1.15f && horizDist > 1e-4f) {
					float keep = slackRadius / horizDist;
					drop.worldX = pA.x + dx * keep;
					drop.worldZ = pA.z + dz * keep;
					dx = drop.worldX - pA.x;
					dz = drop.worldZ - pA.z;
					horizDist = slackRadius;
				}
				pB.set(drop.worldX, drop.worldY, drop.worldZ);
				float dist = pA.distance(pB);
				float excess = Math.max(0.0f, (slackRadius - horizDist) * 0.85f);
				float minSag = slackFrac > 0.25f ? 0.14f : 0.02f;

				probe.set((pA.x + pB.x) * 0.5f, (pA.y + pB.y) * 0.5f, (pA.z + pB.z) * 0.5f);
				int sky = mc.level.getBrightness(LightLayer.SKY, probe);
				int blk = mc.level.getBrightness(LightLayer.BLOCK, probe);
				int light = (sky << 20) | (blk << 4);

				emitLeashStrip(pose, vc, mat, pA, pB, dist + excess, light, true, minSag, u, v);
				emitAnchorHead(pose, vc, mat, pB.x, pB.y, pB.z, light, u, v);
			}
		}
		CLIENT_ANCHOR_DROPS.keySet().removeIf(k -> !seen.contains(k));
	}

	private static void emitAnchorHead(
		PoseStack.Pose pose,
		VertexConsumer vc,
		Matrix4f mat,
		float x,
		float y,
		float z,
		int light,
		float u,
		float v
	) {
		final float w = 0.18f;
		final float h = 0.16f;
		// Iron cross-fluke marker at seabed drop point
		emitQuadVtx(pose, vc, mat, x - w, y, z, 58, 62, 70, light, u, v);
		emitQuadVtx(pose, vc, mat, x + w, y, z, 58, 62, 70, light, u, v);
		emitQuadVtx(pose, vc, mat, x + w, y + h, z, 84, 88, 98, light, u, v);
		emitQuadVtx(pose, vc, mat, x - w, y + h, z, 84, 88, 98, light, u, v);

		emitQuadVtx(pose, vc, mat, x, y, z - w, 58, 62, 70, light, u, v);
		emitQuadVtx(pose, vc, mat, x, y, z + w, 58, 62, 70, light, u, v);
		emitQuadVtx(pose, vc, mat, x, y + h, z + w, 84, 88, 98, light, u, v);
		emitQuadVtx(pose, vc, mat, x, y + h, z - w, 84, 88, 98, light, u, v);
	}

	private static void emitQuadVtx(
		PoseStack.Pose pose,
		VertexConsumer vc,
		Matrix4f mat,
		float x,
		float y,
		float z,
		int r,
		int g,
		int b,
		int light,
		float u,
		float v
	) {
		vc.addVertex(mat, x, y, z)
			.setColor(r, g, b, 255)
			.setUv(u, v)
			.setOverlay(OverlayTexture.NO_OVERLAY)
			.setLight(light)
			.setNormal(pose, 0.0f, 1.0f, 0.0f);
	}

	private static void emitLeashStrip(
		PoseStack.Pose pose,
		VertexConsumer vc,
		Matrix4f mat,
		Vector3f pA,
		Vector3f pB,
		float restLen,
		int light,
		boolean isChain,
		float minSag,
		float u,
		float v
	) {
		float dx = pB.x - pA.x;
		float dy = pB.y - pA.y;
		float dz = pB.z - pA.z;
		float dist = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
		float slack = Math.max(0.0f, restLen - dist);
		float tension = dist > restLen
			? Math.min(1.0f, (dist - restLen) / Math.max(1.5f, restLen * 0.35f))
			: 0.0f;
		float sag = tension > 0.0f ? 0.0f : Math.min(2.8f, minSag + slack * 0.35f);
		float halfW = isChain ? 0.032f : (0.034f - 0.008f * tension);

		float hLen = (float) Math.hypot(dx, dz);
		float px = hLen > 1e-4f ? (-dz / hLen) * halfW : halfW;
		float pz = hLen > 1e-4f ? (dx / hLen) * halfW : 0.0f;

		final int segments = 16;
		for (int i = 0; i < segments; i++) {
			float t0 = (float) i / segments;
			float t1 = (float) (i + 1) / segments;
			float sag0 = 4.0f * sag * t0 * (1.0f - t0);
			float sag1 = 4.0f * sag * t1 * (1.0f - t1);

			float x0 = pA.x + dx * t0;
			float y0 = pA.y + dy * t0 - sag0;
			float z0 = pA.z + dz * t0;

			float x1 = pA.x + dx * t1;
			float y1 = pA.y + dy * t1 - sag1;
			float z1 = pA.z + dz * t1;
			if (isChain) {
				y0 = Math.max(pB.y, y0);
				y1 = Math.max(pB.y, y1);
			}

			boolean dark = (i & 1) == 0;
			int r, g, b;
			if (isChain) {
				r = dark ? 48 : 74;
				g = dark ? 52 : 78;
				b = dark ? 58 : 88;
			} else {
				// Subtle rope-strain tint: dark brown when slack, warmer taut tan under heavy load
				r = (int) ((dark ? 76 : 104) + tension * 58.0f);
				g = (int) ((dark ? 52 : 76) + tension * 22.0f);
				b = (int) ((dark ? 28 : 44) - tension * 6.0f);
			}

			// Crossed horizontal + vertical ribbon planes so rope/chain is visible from any angle
			emitQuadVtx(pose, vc, mat, x0 - px, y0, z0 - pz, r, g, b, light, u, v);
			emitQuadVtx(pose, vc, mat, x0 + px, y0, z0 + pz, r, g, b, light, u, v);
			emitQuadVtx(pose, vc, mat, x1 + px, y1, z1 + pz, r, g, b, light, u, v);
			emitQuadVtx(pose, vc, mat, x1 - px, y1, z1 - pz, r, g, b, light, u, v);

			emitQuadVtx(pose, vc, mat, x0, y0 - halfW, z0, r, g, b, light, u, v);
			emitQuadVtx(pose, vc, mat, x0, y0 + halfW, z0, r, g, b, light, u, v);
			emitQuadVtx(pose, vc, mat, x1, y1 + halfW, z1, r, g, b, light, u, v);
			emitQuadVtx(pose, vc, mat, x1, y1 - halfW, z1, r, g, b, light, u, v);
		}
	}
}
