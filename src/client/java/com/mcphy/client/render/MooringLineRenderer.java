package com.mcphy.client.render;

import com.mcphy.entity.PhysicsVesselEntity;
import com.mcphy.network.ModPayloads;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.List;

/**
 * Renders dock mooring lines and vessel-to-vessel tow lines using Minecraft's
 * vanilla leash render type and catenary sag.
 */
public final class MooringLineRenderer {
	private static volatile List<ModPayloads.TetherEntry> activeTethers = List.of();

	private MooringLineRenderer() {
	}

	public static void update(ModPayloads.TetherSyncPayload payload) {
		activeTethers = payload != null ? payload.tethers() : List.of();
	}

	public static void initialize() {
		LevelRenderEvents.COLLECT_SUBMITS.register(MooringLineRenderer::onCollectSubmits);
	}

	private static void onCollectSubmits(LevelRenderContext context) {
		List<ModPayloads.TetherEntry> list = activeTethers;
		if (list.isEmpty()) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc.level == null || mc.player == null) {
			return;
		}

		Vec3 cam = context.levelState().cameraRenderState.pos;
		PoseStack poseStack = context.poseStack();
		poseStack.pushPose();
		poseStack.translate(-cam.x, -cam.y, -cam.z);

		context.submitNodeCollector().order(0).submitCustomGeometry(
			poseStack,
			RenderTypes.leash(),
			(pose, vc) -> renderAllTethers(pose, vc, mc, list)
		);

		poseStack.popPose();
	}

	private static void renderAllTethers(
		PoseStack.Pose pose,
		VertexConsumer vc,
		Minecraft mc,
		List<ModPayloads.TetherEntry> list
	) {
		Matrix4f mat = pose.pose();
		Vector3f pA = new Vector3f();
		Vector3f pB = new Vector3f();
		Quaternionf rot = new Quaternionf();
		BlockPos.MutableBlockPos lightPos = new BlockPos.MutableBlockPos();

		for (ModPayloads.TetherEntry t : list) {
			if (!(mc.level.getEntity(t.entityIdA()) instanceof PhysicsVesselEntity vA)) {
				continue;
			}
			vA.getInterpolatedRotation(1.0f, rot);
			pA.set(
				t.lxA() - vA.getComLocal().x,
				t.lyA() - vA.getComLocal().y,
				t.lzA() - vA.getComLocal().z
			).rotate(rot).add(
				(float) vA.getInterpolatedX(1.0f),
				(float) vA.getInterpolatedY(1.0f),
				(float) vA.getInterpolatedZ(1.0f)
			);

			if (t.entityIdB() >= 0) {
				if (!(mc.level.getEntity(t.entityIdB()) instanceof PhysicsVesselEntity vB)) {
					continue;
				}
				vB.getInterpolatedRotation(1.0f, rot);
				pB.set(
					t.lxB() - vB.getComLocal().x,
					t.lyB() - vB.getComLocal().y,
					t.lzB() - vB.getComLocal().z
				).rotate(rot).add(
					(float) vB.getInterpolatedX(1.0f),
					(float) vB.getInterpolatedY(1.0f),
					(float) vB.getInterpolatedZ(1.0f)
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

			emitLeashStrip(vc, mat, pA, pB, t.restLen(), light);
		}
	}

	private static void emitLeashStrip(
		VertexConsumer vc,
		Matrix4f mat,
		Vector3f pA,
		Vector3f pB,
		float restLen,
		int light
	) {
		float dx = pB.x - pA.x;
		float dy = pB.y - pA.y;
		float dz = pB.z - pA.z;
		float dist = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
		float slack = Math.max(0.0f, restLen - dist);
		float sag = Math.min(2.8f, 0.14f + slack * 0.35f);

		float hLen = (float) Math.hypot(dx, dz);
		float px = hLen > 1e-4f ? (-dz / hLen) * 0.032f : 0.032f;
		float pz = hLen > 1e-4f ? (dx / hLen) * 0.032f : 0.0f;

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

			boolean dark = (i & 1) == 0;
			int r = dark ? 76 : 104;
			int g = dark ? 52 : 76;
			int b = dark ? 28 : 44;

			// Crossed horizontal + vertical ribbon planes so rope is visible from any angle
			vc.addVertex(mat, x0 - px, y0, z0 - pz).setColor(r, g, b, 255).setLight(light);
			vc.addVertex(mat, x0 + px, y0, z0 + pz).setColor(r, g, b, 255).setLight(light);
			vc.addVertex(mat, x1 + px, y1, z1 + pz).setColor(r, g, b, 255).setLight(light);
			vc.addVertex(mat, x1 - px, y1, z1 - pz).setColor(r, g, b, 255).setLight(light);

			vc.addVertex(mat, x0, y0 - 0.032f, z0).setColor(r, g, b, 255).setLight(light);
			vc.addVertex(mat, x0, y0 + 0.032f, z0).setColor(r, g, b, 255).setLight(light);
			vc.addVertex(mat, x1, y1 + 0.032f, z1).setColor(r, g, b, 255).setLight(light);
			vc.addVertex(mat, x1, y1 - 0.032f, z1).setColor(r, g, b, 255).setLight(light);
		}
	}
}
