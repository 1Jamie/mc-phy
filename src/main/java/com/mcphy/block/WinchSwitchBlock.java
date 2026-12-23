package com.mcphy.block;

import com.mcphy.physics.MooringHandler;
import com.mcphy.sim.PhysicsWorldManager;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.StringRepresentable;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.EnumProperty;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * Dedicated 3-state winch control switch (SLACK / LOCK / REEL).
 * Avoids mutating vanilla LeverBlock while keeping full analog redstone compatibility
 * and optional inline lit-furnace overdrive.
 */
public class WinchSwitchBlock extends Block {
	public enum WinchMode implements StringRepresentable {
		SLACK("slack", "SLACK", 0.45f),
		LOCK("lock", "LOCKED", 0.65f),
		REEL("reel", "REELING", 0.85f);

		private final String serialized;
		private final String label;
		private final float pitch;

		WinchMode(String serialized, String label, float pitch) {
			this.serialized = serialized;
			this.label = label;
			this.pitch = pitch;
		}

		@Override
		public String getSerializedName() {
			return serialized;
		}

		public String label() {
			return label;
		}

		public float pitch() {
			return pitch;
		}

		public WinchMode next() {
			return switch (this) {
				case SLACK -> LOCK;
				case LOCK -> REEL;
				case REEL -> SLACK;
			};
		}
	}

	public static final EnumProperty<WinchMode> MODE = EnumProperty.create("mode", WinchMode.class);
	private static final VoxelShape SHAPE = Block.box(4.0, 0.0, 4.0, 12.0, 10.0, 12.0);

	public WinchSwitchBlock(BlockBehaviour.Properties properties) {
		super(properties);
		this.registerDefaultState(this.stateDefinition.any().setValue(MODE, WinchMode.SLACK));
	}

	@Override
	protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> builder) {
		builder.add(MODE);
	}

	@Override
	public VoxelShape getShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext context) {
		return SHAPE;
	}

	@Override
	protected InteractionResult useWithoutItem(BlockState state, Level level, BlockPos pos, Player player, BlockHitResult hitResult) {
		WinchMode next = state.getValue(MODE).next();
		if (level.isClientSide()) {
			return InteractionResult.SUCCESS;
		}
		if (level instanceof ServerLevel serverLevel) {
			serverLevel.setBlock(pos, state.setValue(MODE, next), Block.UPDATE_ALL);
			serverLevel.playSound(null, pos, SoundEvents.LEVER_CLICK, SoundSource.BLOCKS, 0.8f, next.pitch());

			PhysicsWorldManager mgr = PhysicsWorldManager.get(serverLevel.getServer());
			int updated = 0;
			if (mgr != null) {
				int signal = serverLevel.getBestNeighborSignal(pos);
				boolean overdrive = hasAdjacentLitFurnace(serverLevel, pos);
				for (Direction d : Direction.values()) {
					BlockPos adj = pos.relative(d);
					if (MooringHandler.isMooringPost(serverLevel.getBlockState(adj))) {
						int adjSig = Math.max(signal, serverLevel.getBestNeighborSignal(adj));
						boolean adjOverdrive = overdrive || hasAdjacentLitFurnace(serverLevel, adj);
						updated += mgr.setPostWinchControl(
							adj.getX() + 0.5f, adj.getY() + 0.5f, adj.getZ() + 0.5f,
							next, adjSig, adjOverdrive
						);
					}
				}
			}
			String suffix = updated > 0 ? " (" + updated + " line(s))" : "";
			player.sendOverlayMessage(Component.literal("Winch: " + next.label() + suffix));
		}
		return InteractionResult.SUCCESS;
	}

	public static boolean hasAdjacentLitFurnace(ServerLevel level, BlockPos pos) {
		for (Direction d : Direction.values()) {
			BlockState adj = level.getBlockState(pos.relative(d));
			if (adj.getBlock() instanceof AbstractFurnaceBlock && adj.getValue(AbstractFurnaceBlock.LIT)) {
				return true;
			}
		}
		return false;
	}
}
