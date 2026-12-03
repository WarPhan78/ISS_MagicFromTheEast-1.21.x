package net.warphan.iss_magicfromtheeast.events;

import io.redspace.ironsspellbooks.api.events.SpellCooldownAddedEvent;
import io.redspace.ironsspellbooks.api.events.SpellOnCastEvent;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.tick.PlayerTickEvent;
import net.warphan.iss_magicfromtheeast.ISS_MagicFromTheEast;
import net.warphan.iss_magicfromtheeast.registries.MFTESpellRegistries;
import net.warphan.iss_magicfromtheeast.spells.symmetry.ShrinkEarthAim;

/**
 * Server side of Shrink the Earth: distance-scaled mana and cooldown for the step, and the aim sessions' upkeep.
 */
@EventBusSubscriber(modid = ISS_MagicFromTheEast.MOD_ID)
public class ShrinkEarthEvents {

    private static boolean isShrinkEarth(String spellId) {
        return MFTESpellRegistries.SHRINK_EARTH_SPELL.get().getSpellId().equals(spellId);
    }

    @SubscribeEvent
    public static void onSpellCast(SpellOnCastEvent event) {
        if (!isShrinkEarth(event.getSpellId()) || !(event.getEntity() instanceof ServerPlayer player)) {
            return;
        }
        ShrinkEarthAim.Session session = ShrinkEarthAim.get(player);
        // A step is already priced through getManaCost, so its cost is left as Iron and any host computed it; a cast
        // that ends without a step (it should not, but a lapsed aim must never charge) costs nothing.
        if (session == null || !session.isStepping()) {
            event.setManaCost(0);
        }
    }

    @SubscribeEvent
    public static void onCooldownAdded(SpellCooldownAddedEvent.Pre event) {
        if (event.getSpell() != MFTESpellRegistries.SHRINK_EARTH_SPELL.get() || !(event.getEntity() instanceof ServerPlayer player)) {
            return;
        }
        ShrinkEarthAim.Session session = ShrinkEarthAim.get(player);
        if (session != null && session.isStepping()) {
            event.setEffectiveCooldown(Math.max(1, Math.round(event.getEffectiveCooldown() * session.cooldownFactor())));
        } else {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public static void onPlayerTick(PlayerTickEvent.Post event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            ShrinkEarthAim.tick(player);
        }
    }

    @SubscribeEvent
    public static void onLogout(PlayerEvent.PlayerLoggedOutEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            ShrinkEarthAim.end(player);
        }
    }

    @SubscribeEvent
    public static void onChangeDimension(PlayerEvent.PlayerChangedDimensionEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            ShrinkEarthAim.end(player);
        }
    }
}
