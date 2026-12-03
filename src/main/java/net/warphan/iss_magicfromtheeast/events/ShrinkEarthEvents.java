package net.warphan.iss_magicfromtheeast.events;

import io.redspace.ironsspellbooks.api.events.SpellCooldownAddedEvent;
import io.redspace.ironsspellbooks.api.events.SpellOnCastEvent;
import io.redspace.ironsspellbooks.api.magic.MagicData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.living.LivingFallEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.tick.PlayerTickEvent;
import net.warphan.iss_magicfromtheeast.ISS_MagicFromTheEast;
import net.warphan.iss_magicfromtheeast.registries.MFTESpellRegistries;
import net.warphan.iss_magicfromtheeast.spells.symmetry.ShrinkEarthSpell;
import net.warphan.iss_magicfromtheeast.spells.symmetry.ShrinkEarthTravel;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Server side of Shrink the Earth: distance-scaled mana and cooldown, and the bookkeeping for a player's glide, which
 * the player's own client drives.
 */
@EventBusSubscriber(modid = ISS_MagicFromTheEast.MOD_ID)
public class ShrinkEarthEvents {
    // Ticks after the glide during which the landing is still protected and checked.
    private static final int SETTLE_TICKS = 8;
    private static final Map<UUID, Glide> GLIDES = new ConcurrentHashMap<>();

    private static class Glide {
        private final ServerLevel level;
        private final Vec3 dest;
        private final long startTick;
        private final int ticks;
        private Vec3 lastPosition;
        private boolean arrived;

        private Glide(ServerLevel level, Vec3 start, Vec3 dest, long startTick, int ticks) {
            this.level = level;
            this.dest = dest;
            this.startTick = startTick;
            this.ticks = ticks;
            this.lastPosition = start;
        }
    }

    public static void startGlide(ServerPlayer player, ShrinkEarthSpell.ShrinkEarthCastData data) {
        ServerLevel level = player.serverLevel();
        GLIDES.put(player.getUUID(), new Glide(level, player.position(), data.dest(), level.getGameTime(), data.ticks()));
        ShrinkEarthTravel.destinationRing(level, data.dest(), data.ticks() + SETTLE_TICKS);
        player.resetFallDistance();
    }

    public static boolean isGliding(ServerPlayer player) {
        return GLIDES.containsKey(player.getUUID());
    }

    private static boolean isShrinkEarth(String spellId) {
        return MFTESpellRegistries.SHRINK_EARTH_SPELL.get().getSpellId().equals(spellId);
    }

    @SubscribeEvent
    public static void onSpellCast(SpellOnCastEvent event) {
        if (!isShrinkEarth(event.getSpellId()) || !(event.getEntity() instanceof ServerPlayer player)) {
            return;
        }
        var spell = (ShrinkEarthSpell) MFTESpellRegistries.SHRINK_EARTH_SPELL.get();
        var data = spell.plan(player.level(), event.getSpellLevel(), player);
        MagicData.getPlayerMagicData(player).setAdditionalCastData(data);
        event.setManaCost(Math.round(event.getManaCost() * data.costFraction()));
    }

    @SubscribeEvent
    public static void onCooldownAdded(SpellCooldownAddedEvent.Pre event) {
        if (event.getSpell() != MFTESpellRegistries.SHRINK_EARTH_SPELL.get()) {
            return;
        }
        if (MagicData.getPlayerMagicData(event.getEntity()).getAdditionalCastData() instanceof ShrinkEarthSpell.ShrinkEarthCastData data && data.isPlanned()) {
            event.setEffectiveCooldown(Math.max(1, Math.round(event.getEffectiveCooldown() * data.costFraction())));
        }
    }

    @SubscribeEvent
    public static void onPlayerTick(PlayerTickEvent.Post event) {
        if (!(event.getEntity() instanceof ServerPlayer player)) {
            return;
        }
        Glide glide = GLIDES.get(player.getUUID());
        if (glide == null) {
            return;
        }
        if (player.level() != glide.level || !player.isAlive()) {
            GLIDES.remove(player.getUUID());
            return;
        }
        long age = glide.level.getGameTime() - glide.startTick;
        player.resetFallDistance();
        Vec3 position = player.position();
        if (age <= glide.ticks) {
            ShrinkEarthTravel.trail(glide.level, player, position.subtract(glide.lastPosition));
        }
        glide.lastPosition = position;
        if (position.distanceToSqr(glide.dest) <= 2.25) {
            glide.arrived = true;
        }
        if (age == glide.ticks) {
            ShrinkEarthTravel.arrivalEffects(glide.level, glide.dest);
        }
        if (age >= glide.ticks + SETTLE_TICKS) {
            GLIDES.remove(player.getUUID());
            // The client normally ends the glide on the spot; put the player there if it never got there.
            if (!glide.arrived) {
                player.teleportTo(glide.dest.x, glide.dest.y, glide.dest.z);
                player.resetFallDistance();
            }
        }
    }

    @SubscribeEvent
    public static void onFall(LivingFallEvent event) {
        if (event.getEntity() instanceof ServerPlayer player && isGliding(player)) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public static void onLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        GLIDES.remove(event.getEntity().getUUID());
    }

    @SubscribeEvent
    public static void onChangeDimension(PlayerEvent.PlayerChangedDimensionEvent event) {
        GLIDES.remove(event.getEntity().getUUID());
    }
}
