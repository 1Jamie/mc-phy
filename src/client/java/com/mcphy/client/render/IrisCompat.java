package com.mcphy.client.render;

import com.mcphy.client.mixin.RenderTypeAccessor;
import com.mcphy.client.mixin.RenderTypesAccessor;
import com.mojang.blaze3d.vertex.VertexConsumer;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.fabricmc.loader.api.FabricLoader;
import net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings;
import net.irisshaders.iris.vertices.BlockSensitiveBufferBuilder;
import net.irisshaders.iris.vertices.ExtendedDataHelper;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Optional Iris shader compatibility: tags MC-Phy's custom wave surface vertices
 * with minecraft:water's block ID and fluid render type so shader packs recognize
 * the ocean mesh as water rather than generic translucent blocks.
 */
public final class IrisCompat {
	private static final boolean IRIS_LOADED = FabricLoader.getInstance().isModLoaded("iris");
	private static RenderType irisWaterRenderType;

	private IrisCompat() {
	}

	public static RenderType getWaterRenderType() {
		if (!IRIS_LOADED) {
			return RenderTypes.translucentMovingBlock();
		}
		if (irisWaterRenderType == null) {
			irisWaterRenderType = RenderTypeAccessor.mcphy$create(
				"mcphy_ocean_water",
				RenderTypesAccessor.mcphy$createMovingBlockSetup(RenderPipelines.TRANSLUCENT_TERRAIN, true)
			);
		}
		return irisWaterRenderType;
	}

	public static void beginWaterBlock(VertexConsumer vc, int x, int y, int z) {
		if (IRIS_LOADED) {
			Impl.beginWaterBlock(vc, x, y, z);
		}
	}

	public static void endWaterBlock(VertexConsumer vc) {
		if (IRIS_LOADED) {
			Impl.endWaterBlock(vc);
		}
	}

	private static final class Impl {
		static void beginWaterBlock(VertexConsumer vc, int x, int y, int z) {
			if (!(vc instanceof BlockSensitiveBufferBuilder bsbb)) {
				return;
			}
			int waterId = -1;
			Object2IntMap<BlockState> blockIds = WorldRenderingSettings.INSTANCE.getBlockStateIds();
			if (blockIds != null) {
				waterId = blockIds.getOrDefault(Blocks.WATER.defaultBlockState(), -1);
			}
			bsbb.beginBlock(waterId, (byte) ExtendedDataHelper.FLUID_RENDER_TYPE, (byte) 0, x, y, z);
		}

		static void endWaterBlock(VertexConsumer vc) {
			if (vc instanceof BlockSensitiveBufferBuilder bsbb) {
				bsbb.endBlock();
			}
		}
	}
}
