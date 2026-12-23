package com.mcphy.item;

import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.fabric.api.loot.v3.LootTableEvents;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.network.Filterable;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.WrittenBookContent;
import net.minecraft.world.item.trading.ItemCost;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.item.trading.MerchantOffers;
import net.minecraft.world.level.storage.loot.BuiltInLootTables;
import net.minecraft.world.level.storage.loot.LootPool;
import net.minecraft.world.level.storage.loot.entries.LootItem;
import net.minecraft.world.level.storage.loot.functions.SetComponentsFunction;
import net.minecraft.world.level.storage.loot.predicates.LootItemRandomChanceCondition;

import java.util.List;

/**
 * Companion in-world written guidebook ("The Skywright's Field Manual")
 * covering airship lift, trim, aero-rods, high-altitude wind, and sky mooring.
 */
public final class SkywrightManual {
	private static final List<String> PAGE_TEXTS = List.of(
		"THE SKYWRIGHT'S FIELD MANUAL\n\nWritten with one good eyebrow left. Keep your ballast low and your fire off the wool.",
		"BALLOONS\n\nCold balloons don't hold you up. They just let you down slow. Give them redstone and they pull. A lit furnace gives enough heat to cruise. Full power climbs fast, and eats the sky if you let it.",
		"KEEPING WIRES CLEAN\n\nBalloons pass signal to other balloons, and nowhere else. That is on purpose. Wire your envelope to a furnace or lectern and it won't light your props by mistake. Keep the two circuits apart.",
		"TRIMMING HER\n\nAn airship tips easy because nothing holds her flat. Bolt heavy ballast under the basket. Use trim ballast to tune the nose up or down. Click it, or wire a lectern to it. Unwire it and it goes back to neutral.",
		"THE AERO ROD\n\nRod, feather, redstone. It shoves away from the tip, so point the tip where you don't want to go. Works up, down, sideways, any of the six. It fades out as it goes under, and quits flat if you dunk it.",
		"TURNING IN THIN AIR\n\nA fence gate catches air once you're moving, not before. When you're dead still, a rudder does nothing. Put an aero rod on each side with a repeater behind it and spin on the spot.",
		"WIND UP HIGH\n\nThere's nothing up here to block a gust. Big flat sides get shoved sideways. Wool and banners catch wind too, good if it's behind you, miserable if you're fighting home against a gale.",
		"THIN AIR & DRAFTS\n\nWatch the glass on your HUD. Low pressure thins the air and steals lift and prop bite, and climbing high saps lift too. If you see up or down arrows by the wind, a storm draft is throwing you. Climb over it or get down.",
		"COMING DOWN\n\nDon't jump off while she's still climbing. Tie a lead to a sky-dock fence post before you step onto the planks. An anchor won't catch past twenty-two blocks above ground or water; low over land she drops a short five-block line.",
		"WINCHES & LIFELINES\n\nA winch switch—lever, lead, redstone—cycles slack, lock and reel. Four balanced lines hoist a boat clean; one line swings her. Lit furnace beside it for heavy lifts. Crouch-click any post or helm with a lead for a safety rope: jump reels in, sneak pays out.",
		"DITCHING\n\nIf the hull's light and built for it, she'll sit on water fine. If she's stone and iron, cut power gently before you kiss the dirt. Don't drop a hundred blocks onto oak planks and blame the book."
	);

	public static final WrittenBookContent BOOK_CONTENT = new WrittenBookContent(
		Filterable.passThrough("The Skywright's Field Manual"),
		"A Singed Aeronaut",
		0,
		PAGE_TEXTS.stream().map(text -> Filterable.passThrough((Component) Component.literal(text))).toList(),
		true
	);

	private SkywrightManual() {
	}

	public static ItemStack createStack() {
		ItemStack stack = new ItemStack(Items.WRITTEN_BOOK);
		stack.set(DataComponents.WRITTEN_BOOK_CONTENT, BOOK_CONTENT);
		return stack;
	}

	public static void initialize() {
		LootTableEvents.MODIFY.register((key, tableBuilder, source, registries) -> {
			if (!source.isBuiltin()) {
				return;
			}
			float chance = 0.0f;
			if (key.equals(BuiltInLootTables.PILLAGER_OUTPOST)) {
				chance = 0.40f;
			} else if (key.equals(BuiltInLootTables.VILLAGE_CARTOGRAPHER)) {
				chance = 0.35f;
			} else if (key.equals(BuiltInLootTables.SIMPLE_DUNGEON)) {
				chance = 0.20f;
			}
			if (chance > 0.0f) {
				tableBuilder.withPool(
					LootPool.lootPool()
						.when(LootItemRandomChanceCondition.randomChance(chance))
						.add(LootItem.lootTableItem(Items.WRITTEN_BOOK)
							.apply(SetComponentsFunction.setComponent(DataComponents.WRITTEN_BOOK_CONTENT, BOOK_CONTENT)))
				);
			}
		});

		UseEntityCallback.EVENT.register((player, world, hand, entity, hitResult) -> {
			if (!world.isClientSide() && entity instanceof Villager villager) {
				var prof = villager.getVillagerData().profession();
				if (prof.is(VillagerProfession.CARTOGRAPHER) || prof.is(VillagerProfession.LIBRARIAN)) {
					MerchantOffers offers = villager.getOffers();
					boolean hasManual = offers.stream().anyMatch(o ->
						o.getResult().is(Items.WRITTEN_BOOK)
							&& BOOK_CONTENT.equals(o.getResult().get(DataComponents.WRITTEN_BOOK_CONTENT)));
					if (!hasManual) {
						offers.add(new MerchantOffer(
							new ItemCost(Items.EMERALD, 3),
							createStack(),
							3,
							2,
							0.05f
						));
					}
				}
			}
			return InteractionResult.PASS;
		});
	}
}
