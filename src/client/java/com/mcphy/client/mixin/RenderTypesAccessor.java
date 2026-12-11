package com.mcphy.client.mixin;

import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(RenderTypes.class)
public interface RenderTypesAccessor {
	@Invoker("createMovingBlockSetup")
	static RenderSetup mcphy$createMovingBlockSetup(RenderPipeline pipeline, boolean sortOnUpload) {
		throw new AssertionError();
	}
}
