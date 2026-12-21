package com.mcphy.client.mixin;

import com.mcphy.entity.PhysicsVesselEntity;
import com.mcphy.network.ModPayloads;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MapRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.state.MapRenderState;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import net.minecraft.world.phys.AABB;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

@Mixin(MapRenderer.class)
public class MapRendererMixin {

    @Unique
    private record MapMeta(int centerX, int centerZ, byte scale, ResourceKey<Level> dimension) {}

    @Unique
    private static final Map<MapRenderState, MapMeta> MCPHY_MAP_META =
            Collections.synchronizedMap(new WeakHashMap<>());

    @Unique
    private static final Set<Integer> MCPHY_REQUESTED_MAPS = Collections.synchronizedSet(new HashSet<>());

    @Unique
    private static Level mcphy$lastClientLevel;

    @Unique
    private static final Identifier MCPHY_WHITE_TEX =
            Identifier.withDefaultNamespace("textures/block/white_concrete.png");

    @Inject(method = "extractRenderState", at = @At("TAIL"))
    private void mcphy$captureMapMeta(MapId mapId, MapItemSavedData data, MapRenderState state, CallbackInfo ci) {
        if (data == null || state == null) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level != mcphy$lastClientLevel) {
            mcphy$lastClientLevel = mc.level;
            com.mcphy.client.McPhyClientMod.clearMapCenters();
            MCPHY_REQUESTED_MAPS.clear();
        }
        int cx = data.centerX;
        int cz = data.centerZ;
        if (mapId != null) {
            int[] synced = com.mcphy.client.McPhyClientMod.getMapCenter(mapId.id());
            if (synced != null) {
                cx = synced[0];
                cz = synced[1];
            } else if (MCPHY_REQUESTED_MAPS.add(mapId.id()) && mc.getConnection() != null) {
                ClientPlayNetworking.send(new ModPayloads.MapCenterRequestPayload(mapId.id()));
            }
        }
        MCPHY_MAP_META.put(state, new MapMeta(cx, cz, data.scale, data.dimension));
    }

    @Inject(method = "render", at = @At("TAIL"))
    private void mcphy$renderShipsOnMap(
            MapRenderState state,
            PoseStack poseStack,
            SubmitNodeCollector submitNodeCollector,
            boolean isOnFrame,
            int light,
            CallbackInfo ci
    ) {
        MapMeta meta = MCPHY_MAP_META.get(state);
        if (meta == null) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || !mc.level.dimension().equals(meta.dimension())) {
            return;
        }

        float blocksPerPixel = 1 << meta.scale();
        double halfWorld = 64.0 * blocksPerPixel;
        double margin = 64.0;
        AABB searchBox = new AABB(
                meta.centerX() - halfWorld - margin, -512.0, meta.centerZ() - halfWorld - margin,
                meta.centerX() + halfWorld + margin, 512.0, meta.centerZ() + halfWorld + margin
        );
        List<PhysicsVesselEntity> vessels = mc.level.getEntitiesOfClass(PhysicsVesselEntity.class, searchBox);
        if (vessels.isEmpty()) {
            return;
        }

        final Level level = mc.level;
        submitNodeCollector.submitCustomGeometry(poseStack, RenderTypes.text(MCPHY_WHITE_TEX), (pose, consumer) -> {
            float z = -0.015f;
            Quaternionf rot = new Quaternionf();
            Vector3f right = new Vector3f();
            Vector3f fwd = new Vector3f();

            for (PhysicsVesselEntity vessel : vessels) {
                List<PhysicsVesselEntity.MapSpan> spans = vessel.getMapFootprint(level);
                if (spans.isEmpty()) {
                    continue;
                }

                double wx = vessel.getInterpolatedX(1.0f);
                double wz = vessel.getInterpolatedZ(1.0f);
                vessel.getInterpolatedRotation(1.0f, rot);

                right.set(1.0f, 0.0f, 0.0f).rotate(rot);
                fwd.set(0.0f, 0.0f, 1.0f).rotate(rot);
                float rx = right.x;
                float rz = right.z;
                float fx = fwd.x;
                float fz = fwd.z;

                float cx = (float) ((wx - meta.centerX()) / blocksPerPixel + 64.0);
                float cz = (float) ((wz - meta.centerZ()) / blocksPerPixel + 64.0);
                if (cx < -16.0f || cx > 144.0f || cz < -16.0f || cz > 144.0f) {
                    continue;
                }

                float minX = Float.POSITIVE_INFINITY;
                float maxX = Float.NEGATIVE_INFINITY;
                float minZ = Float.POSITIVE_INFINITY;
                float maxZ = Float.NEGATIVE_INFINITY;
                for (int i = 0; i < spans.size(); i++) {
                    PhysicsVesselEntity.MapSpan s = spans.get(i);
                    if (s.x0() < minX) minX = s.x0();
                    if (s.x1() > maxX) maxX = s.x1();
                    if (s.z0() < minZ) minZ = s.z0();
                    if (s.z1() > maxZ) maxZ = s.z1();
                }

                float spanW = (maxX - minX) / blocksPerPixel;
                float spanH = (maxZ - minZ) / blocksPerPixel;
                if (spanW < 1.5f && spanH < 1.5f) {
                    if (cx < 0.0f || cx > 128.0f || cz < 0.0f || cz > 128.0f) {
                        continue;
                    }
                    int argb = spans.get(spans.size() / 2).argb();
                    float halfPx = 1.0f;
                    float x0 = Math.max(0.0f, cx - halfPx);
                    float x1 = Math.min(128.0f, cx + halfPx);
                    float y0 = Math.max(0.0f, cz - halfPx);
                    float y1 = Math.min(128.0f, cz + halfPx);
                    mcphy$emitQuad(consumer, pose, x0, y1, x1, y1, x1, y0, x0, y0, z, argb, light);
                    continue;
                }

                for (int i = 0; i < spans.size(); i++) {
                    PhysicsVesselEntity.MapSpan s = spans.get(i);
                    float x00 = cx + (s.x0() * rx + s.z1() * fx) / blocksPerPixel;
                    float y00 = cz + (s.x0() * rz + s.z1() * fz) / blocksPerPixel;
                    float x10 = cx + (s.x1() * rx + s.z1() * fx) / blocksPerPixel;
                    float y10 = cz + (s.x1() * rz + s.z1() * fz) / blocksPerPixel;
                    float x11 = cx + (s.x1() * rx + s.z0() * fx) / blocksPerPixel;
                    float y11 = cz + (s.x1() * rz + s.z0() * fz) / blocksPerPixel;
                    float x01 = cx + (s.x0() * rx + s.z0() * fx) / blocksPerPixel;
                    float y01 = cz + (s.x0() * rz + s.z0() * fz) / blocksPerPixel;

                    if (Math.max(Math.max(x00, x10), Math.max(x11, x01)) < 0.0f
                            || Math.min(Math.min(x00, x10), Math.min(x11, x01)) > 128.0f
                            || Math.max(Math.max(y00, y10), Math.max(y11, y01)) < 0.0f
                            || Math.min(Math.min(y00, y10), Math.min(y11, y01)) > 128.0f) {
                        continue;
                    }

                    x00 = clampMap(x00);
                    y00 = clampMap(y00);
                    x10 = clampMap(x10);
                    y10 = clampMap(y10);
                    x11 = clampMap(x11);
                    y11 = clampMap(y11);
                    x01 = clampMap(x01);
                    y01 = clampMap(y01);

                    mcphy$emitQuad(consumer, pose, x00, y00, x10, y10, x11, y11, x01, y01, z, s.argb(), light);
                }
            }
        });
    }

    @Unique
    private static float clampMap(float v) {
        return Math.max(0.0f, Math.min(128.0f, v));
    }

    @Unique
    private static void mcphy$emitQuad(
            VertexConsumer consumer,
            PoseStack.Pose pose,
            float x0, float y0,
            float x1, float y1,
            float x2, float y2,
            float x3, float y3,
            float z,
            int argb,
            int light
    ) {
        consumer.addVertex(pose, x0, y0, z).setColor(argb).setUv(0.5f, 0.5f).setLight(light);
        consumer.addVertex(pose, x1, y1, z).setColor(argb).setUv(0.5f, 0.5f).setLight(light);
        consumer.addVertex(pose, x2, y2, z).setColor(argb).setUv(0.5f, 0.5f).setLight(light);
        consumer.addVertex(pose, x3, y3, z).setColor(argb).setUv(0.5f, 0.5f).setLight(light);
    }
}
