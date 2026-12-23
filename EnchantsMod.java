package com.example.enchants;

import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.DamageTypeTags;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Lifesteal I-III     (swords)      heals 15/20/30% of damage dealt
 * Timber I-IV         (axes)        crouch + break a log to fell the tree; extra logs cost 100/80/60/50% durability
 * Divine Protection I (helmets)     any single hit is capped at 9.5 hearts
 * Lightning I         (swords)      every 4th melee hit: visual lightning + 1 heart of true damage
 * Featherweight I-III (boots)       data-only: +10/20/30% speed
 * Vitality I-III      (chestplates) data-only: +1/2/3 hearts
 * Executioner I-V     (swords)      instakills mobs AND players left under 1/1.5/2/2.5/3 hearts
 * Auto Smelt I        (pickaxes)    raw iron/gold/copper and ancient debris drop smelted
 * Magnet I            (mining tools) block drops go straight to your inventory
 * Soulbound I         (anything with durability) kept on death, remaining durability halved
 */
public class EnchantsMod implements ModInitializer {
    private static final String LIFESTEAL = "enchants:lifesteal";
    private static final String TIMBER = "enchants:timber";
    private static final String DIVINE = "enchants:divine_protection";
    private static final String LIGHTNING = "enchants:lightning";
    private static final String EXECUTIONER = "enchants:executioner";
    private static final String AUTO_SMELT = "enchants:auto_smelt";
    private static final String MAGNET = "enchants:magnet";
    private static final String SOULBOUND = "enchants:soulbound";

    private static final float[] LIFESTEAL_PERCENT = { 0.15f, 0.20f, 0.30f };
    private static final float[] TIMBER_DURABILITY = { 1.00f, 0.80f, 0.60f, 0.50f };
    private static final int MAX_LOGS = 256;
    private static final float DAMAGE_CAP = 19.0f;      // 9.5 hearts
    private static final int LIGHTNING_EVERY = 4;
    private static final float LIGHTNING_DAMAGE = 2.0f; // 1 heart of true damage

    private static boolean felling = false;      // re-entry guard for block breaking
    private static boolean damageBusy = false;   // re-entry guard for our extra damage

    private static final Map<UUID, Integer> LIGHTNING_HITS = new HashMap<>();
    private record Kept(int slot, ItemStack stack) {}
    private static final Map<UUID, List<Kept>> KEPT = new HashMap<>();

    @Override
    public void onInitialize() {
        registerDivineProtection();
        registerWeaponEnchants();
        registerBlockEnchants();
        registerSoulbound();
    }

    // ------------------------------------------------------------------ Divine Protection
    private static void registerDivineProtection() {
        ServerLivingEntityEvents.ALLOW_DAMAGE.register((entity, source, amount) -> {
            if (amount <= DAMAGE_CAP) return true;
            if (!(entity instanceof ServerPlayer player)) return true;
            if (source.is(DamageTypeTags.BYPASSES_INVULNERABILITY)) return true; // /kill, void
            if (level(player.getItemBySlot(EquipmentSlot.HEAD), DIVINE) <= 0) return true;
            if (!(player.level() instanceof ServerLevel serverLevel)) return true;

            player.hurtServer(serverLevel, source, DAMAGE_CAP); // capped replacement hit
            return false;
        });
    }

    // ------------------------------------------------------------------ Lifesteal / Lightning / Executioner
    private static void registerWeaponEnchants() {
        ServerLivingEntityEvents.AFTER_DAMAGE.register((entity, source, baseDamage, damageTaken, blocked) -> {
            if (damageBusy || blocked || damageTaken <= 0) return;
            if (!(source.getEntity() instanceof ServerPlayer player)) return;
            if (source.getDirectEntity() != player || entity == player) return; // melee only
            if (!(player.level() instanceof ServerLevel level)) return;

            ItemStack weapon = player.getMainHandItem();

            // Lifesteal
            int lifesteal = Math.min(level(weapon, LIFESTEAL), LIFESTEAL_PERCENT.length);
            if (lifesteal > 0) {
                player.heal(damageTaken * LIFESTEAL_PERCENT[lifesteal - 1]);
            }

            if (!entity.isAlive()) return;

            // Lightning: every 4th hit
            if (level(weapon, LIGHTNING) > 0) {
                int hits = LIGHTNING_HITS.merge(player.getUUID(), 1, Integer::sum);
                if (hits >= LIGHTNING_EVERY) {
                    LIGHTNING_HITS.put(player.getUUID(), 0);
                    strike(level, player, entity);
                }
            }

            if (!entity.isAlive()) return;

            // Executioner: instakill anything (mobs and players) left under the threshold
            int executioner = Math.min(level(weapon, EXECUTIONER), 5);
            if (executioner > 0) {
                if (entity instanceof Player p && p.getAbilities().invulnerable) return; // creative/spectator
                float threshold = 1.0f + executioner; // 2,3,4,5,6 health = 1,1.5,2,2.5,3 hearts
                if (entity.getHealth() < threshold) {
                    killAs(level, player, entity);
                }
            }
        });
    }

    private static void strike(ServerLevel level, ServerPlayer attacker, net.minecraft.world.entity.LivingEntity target) {
        // Harmless visual bolt
        LightningBolt bolt = new LightningBolt(EntityType.LIGHTNING_BOLT, level);
        bolt.setPos(target.getX(), target.getY(), target.getZ());
        bolt.setVisualOnly(true);
        level.addFreshEntity(bolt);

        if (target instanceof Player p && p.getAbilities().invulnerable) return;

        float newHealth = target.getHealth() - LIGHTNING_DAMAGE;
        if (newHealth <= 0.0f) {
            killAs(level, attacker, target);
        } else {
            target.setHealth(newHealth); // true damage: ignores armor and enchantments
        }
    }

    private static void killAs(ServerLevel level, ServerPlayer attacker, net.minecraft.world.entity.LivingEntity target) {
        damageBusy = true;
        try {
            target.hurtServer(level, level.damageSources().playerAttack(attacker), target.getMaxHealth() + 1000.0f);
        } finally {
            damageBusy = false;
        }
    }

    // ------------------------------------------------------------------ Timber / Auto Smelt / Magnet
    private static void registerBlockEnchants() {
        PlayerBlockBreakEvents.BEFORE.register((world, player, pos, state, blockEntity) -> {
            if (felling) return true;
            if (!(world instanceof ServerLevel level) || !(player instanceof ServerPlayer sp)) return true;
            ItemStack tool = sp.getMainHandItem();
            if (tool.isEmpty()) return true;

            int timber = (state.is(BlockTags.LOGS) && sp.isShiftKeyDown())
                ? Math.min(level(tool, TIMBER), TIMBER_DURABILITY.length) : 0;
            boolean magnet = level(tool, MAGNET) > 0;
            boolean smelt = level(tool, AUTO_SMELT) > 0;
            if (timber <= 0 && !magnet && !smelt) return true;

            if (sp.isCreative()) {
                if (timber > 0) {
                    felling = true;
                    try {
                        for (BlockPos p : findConnectedLogs(level, pos)) {
                            level.destroyBlock(p, false, sp);
                        }
                    } finally {
                        felling = false;
                    }
                }
                return true; // vanilla breaks the first block
            }
            if (blockEntity != null) return true; // leave chests, furnaces, etc. to vanilla

            felling = true;
            try {
                List<BlockPos> extra = timber > 0 ? findConnectedLogs(level, pos) : List.of();
                boolean costsDurability = state.getDestroySpeed(level, pos) != 0.0f;

                harvest(level, sp, tool, pos, state, magnet, smelt);
                for (BlockPos p : extra) {
                    harvest(level, sp, tool, p, level.getBlockState(p), magnet, smelt);
                }

                float cost = costsDurability ? 1.0f : 0.0f;
                if (timber > 0) cost += extra.size() * TIMBER_DURABILITY[timber - 1];
                int whole = (int) cost;
                if (level.getRandom().nextFloat() < cost - whole) whole++;
                if (whole > 0) {
                    tool.hurtAndBreak(whole, sp, EquipmentSlot.MAINHAND);
                }
                sp.causeFoodExhaustion(0.005f);
            } finally {
                felling = false;
            }
            return false; // we handled the break ourselves
        });
    }

    private static void harvest(ServerLevel level, ServerPlayer player, ItemStack tool, BlockPos pos,
                                BlockState state, boolean magnet, boolean smelt) {
        List<ItemStack> drops = Block.getDrops(state, level, pos, null, player, tool);
        level.destroyBlock(pos, false, player);
        state.spawnAfterBreak(level, pos, tool, true); // experience, etc.
        for (ItemStack drop : drops) {
            ItemStack out = smelt ? smelted(drop) : drop;
            if (magnet) {
                giveOrDrop(level, player, pos, out);
            } else {
                Block.popResource(level, pos, out);
            }
        }
    }

    private static ItemStack smelted(ItemStack drop) {
        Item result = null;
        if (drop.is(Items.RAW_IRON)) result = Items.IRON_INGOT;
        else if (drop.is(Items.RAW_GOLD)) result = Items.GOLD_INGOT;
        else if (drop.is(Items.RAW_COPPER)) result = Items.COPPER_INGOT;
        else if (drop.is(Items.ANCIENT_DEBRIS)) result = Items.NETHERITE_SCRAP;
        if (result == null) return drop;
        return new ItemStack(result, drop.getCount());
    }

    private static void giveOrDrop(ServerLevel level, ServerPlayer player, BlockPos pos, ItemStack stack) {
        int before = count(player, stack);
        player.getInventory().add(stack.copy());
        int arrived = count(player, stack) - before;
        int remainder = stack.getCount() - arrived;
        if (remainder > 0) {
            ItemStack left = stack.copy();
            left.setCount(remainder);
            Block.popResource(level, pos, left);
        }
    }

    private static int count(ServerPlayer player, ItemStack target) {
        int total = 0;
        Inventory inv = player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (!s.isEmpty() && ItemStack.isSameItemSameComponents(s, target)) {
                total += s.getCount();
            }
        }
        return total;
    }

    /** Logs connected to the start block (including diagonals), up to MAX_LOGS. Excludes the start block. */
    private static List<BlockPos> findConnectedLogs(ServerLevel level, BlockPos start) {
        List<BlockPos> result = new ArrayList<>();
        Set<BlockPos> seen = new HashSet<>();
        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        seen.add(start);
        queue.add(start);
        while (!queue.isEmpty() && result.size() < MAX_LOGS) {
            BlockPos current = queue.poll();
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dy == 0 && dz == 0) continue;
                        BlockPos next = current.offset(dx, dy, dz);
                        if (!seen.add(next)) continue;
                        if (level.getBlockState(next).is(BlockTags.LOGS)) {
                            result.add(next);
                            queue.add(next);
                            if (result.size() >= MAX_LOGS) return result;
                        }
                    }
                }
            }
        }
        return result;
    }

    // ------------------------------------------------------------------ Soulbound
    private static void registerSoulbound() {
        // Pull soulbound items out before the death drops happen.
        ServerLivingEntityEvents.ALLOW_DEATH.register((entity, source, amount) -> {
            if (entity instanceof ServerPlayer player) {
                Inventory inv = player.getInventory();
                List<Kept> kept = new ArrayList<>();
                for (int i = 0; i < inv.getContainerSize(); i++) {
                    ItemStack s = inv.getItem(i);
                    if (!s.isEmpty() && level(s, SOULBOUND) > 0) {
                        kept.add(new Kept(i, s.copy()));
                        inv.setItem(i, ItemStack.EMPTY);
                    }
                }
                if (!kept.isEmpty()) {
                    KEPT.put(player.getUUID(), kept);
                }
            }
            return true;
        });

        // Give them back on respawn, with half the remaining durability.
        ServerPlayerEvents.COPY_FROM.register((oldPlayer, newPlayer, alive) -> {
            List<Kept> kept = KEPT.remove(oldPlayer.getUUID());
            if (kept == null) return;
            Inventory inv = newPlayer.getInventory();
            for (Kept k : kept) {
                ItemStack s = k.stack();
                halveDurability(s);
                if (inv.getItem(k.slot()).isEmpty()) {
                    inv.setItem(k.slot(), s);
                } else {
                    inv.add(s);
                }
            }
        });
    }

    private static void halveDurability(ItemStack s) {
        if (!s.isDamageableItem()) return;
        int max = s.getMaxDamage();
        int remaining = max - s.getDamageValue();
        int newRemaining = Math.max(1, remaining / 2);
        s.setDamageValue(max - newRemaining);
    }

    // ------------------------------------------------------------------ helper
    /** Level of the enchantment with the given id (e.g. "enchants:timber") on a stack, 0 if absent. */
    private static int level(ItemStack stack, String id) {
        if (stack.isEmpty()) return 0;
        for (Object2IntMap.Entry<?> entry : stack.getEnchantments().entrySet()) {
            Object holder = entry.getKey();
            if (holder instanceof Holder<?> h && h.getRegisteredName().equals(id)) {
                return entry.getIntValue();
            }
        }
        return 0;
    }
}
