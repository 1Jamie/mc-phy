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
 * In-world written guidebook ("The Mariner's Handbook") obtainable from
 * shipwreck/treasure loot and Fisherman/Cartographer villager trades.
 */
public final class MarinerHandbook {
	private static final List<String> PAGE_TEXTS = List.of(
		"THE MARINER'S HANDBOOK\n\nSet down by a man who has lost more boats than he cares to count, so that you needn't.",
		"THE HELM\n\nBuild your hull, set a helm on it, and right-click. She'll wake. Four thousand blocks, and twenty-four out from the helm, is all she'll carry. Touch bedrock and she won't wake at all.",
		"TAKING HER APART\n\nCrouch and right-click the helm with an axe or pick. Do it twice inside three seconds and she comes apart into barrels, cargo and all. Mind where you do it.",
		"THE HULL\n\nPlanks float well enough. Pontoons float better and ride high. Ballast sinks like a stone, which is the point. Bolt it low for a keel and she won't roll you out of bed.",
		"SHAPE\n\nLong and narrow runs straight. Boxy skids sideways in a gust. A flat bow plows and shoves water ahead of it. Give her a point and she slices. Light hulls skim if you get the speed up.",
		"PROPS\n\nA grindstone shoves the way it faces. A lightning rod shoves out the back, like a jet. Both want to be in the water. Lift one clear and it does nothing but spin.",
		"THE AERO ROD\n\nRod, feather, redstone. It pushes on air, so it works wherever the prop itself is clear of the water. Aye, on a boat too. Hang one off the stern and you've a fanboat. It keeps pushing when the foils lift you.",
		"POWER\n\nA lever gives full. A button gives one second. A lit furnace gives ten. A lectern is your engine telegraph, nought to fifteen. The stronger the signal, the harder she pushes.",
		"STEERING\n\nA fence gate is your rudder. Click it to swing port, starboard or centre, or wire it. A rudder wants speed to bite. To turn when you're dead in the water, run port and starboard engines apart, a repeater on each.",
		"SAILS\n\nWool counts once it's two blocks up, or sat on a fence. Carpet and banners count anywhere. Run with the wind. Point straight into it and she'll barely move, and you'll sit there cursing.",
		"ANCHORS\n\nClick one to drop it, again to weigh. Redstone to the helm drops the lot at once. One anchor lets her swing downwind. Two or more spread apart hold her steady and take the roll out of a storm.",
		"LINES\n\nA lead ties a ship to a post or to another ship. Crouch and click with a bare hand or shears to cast off every line you've made fast.",
		"THE WINCH\n\nLever, lead, redstone. Set a winch switch beside a dock post or near your deck lines. Click it to cycle slack, lock and reel. Feed it redstone to slow the pull; park a lit furnace beside it when you need brute force.",
		"LIFELINES\n\nCrouch and click a post or the helm with a lead to clip one to your belt, ashore too. Fall and it catches you. Hold jump to haul in, crouch to pay out. It gives twenty blocks and parts past twenty-four.",
		"WATER BELOW\n\nA holed hull takes water, and a heavy ship lists and goes down. Click with an empty bucket to bail, or use a dry sponge. A water bucket pours it back in—aim over the side to dump it overboard.",
		"READING THE SKY\n\nStand aboard or hold a compass for wind, glass and storm warnings. A glass dropping fast turns red. Believe it. Storms feed on open sea and tire over land.",
		"SHELTER\n\nTuck in behind an island or a headland and the swell can't reach you. Low shores flood in a surge, then drain. Moor there and the sea may leave you sat on the sand.",
		"AGROUND\n\nIf the water leaves you, take a shovel and dig. Cut a channel to deep water and she'll float off when it comes. Learned that one the hard way. Fair winds."
	);

	public static final WrittenBookContent BOOK_CONTENT = new WrittenBookContent(
		Filterable.passThrough("The Mariner's Handbook"),
		"An Old Salt",
		0,
		PAGE_TEXTS.stream().map(text -> Filterable.passThrough((Component) Component.literal(text))).toList(),
		true
	);

	private MarinerHandbook() {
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
			if (key.equals(BuiltInLootTables.SHIPWRECK_MAP) || key.equals(BuiltInLootTables.BURIED_TREASURE)) {
				chance = 0.45f;
			} else if (key.equals(BuiltInLootTables.SHIPWRECK_SUPPLY)) {
				chance = 0.30f;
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
				if (prof.is(VillagerProfession.FISHERMAN) || prof.is(VillagerProfession.CARTOGRAPHER)) {
					MerchantOffers offers = villager.getOffers();
					boolean hasHandbook = offers.stream().anyMatch(o ->
						o.getResult().is(Items.WRITTEN_BOOK)
							&& BOOK_CONTENT.equals(o.getResult().get(DataComponents.WRITTEN_BOOK_CONTENT)));
					if (!hasHandbook) {
						offers.add(new MerchantOffer(
							new ItemCost(Items.EMERALD, 2),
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
