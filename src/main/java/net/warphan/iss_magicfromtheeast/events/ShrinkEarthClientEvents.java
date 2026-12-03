package net.warphan.iss_magicfromtheeast.events;

import io.redspace.ironsspellbooks.player.ClientMagicData;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.ComputeFovModifierEvent;
import net.neoforged.neoforge.event.tick.PlayerTickEvent;
import net.warphan.iss_magicfromtheeast.ISS_MagicFromTheEast;
import net.warphan.iss_magicfromtheeast.particle.ShrinkEarthRingParticle;
import net.warphan.iss_magicfromtheeast.particle.ShrinkEarthRingParticleOptions;
import net.warphan.iss_magicfromtheeast.registries.MFTESpellRegistries;
import net.warphan.iss_magicfromtheeast.spells.symmetry.ShrinkEarthSpell;
import net.warphan.iss_magicfromtheeast.spells.symmetry.ShrinkEarthTravel;

/**
 * Client side of Shrink the Earth: the caster's own client glides its player along the planned path, so the ground
 * visibly rushes in rather than the view jumping, and shows where the step will land while the spell is charged.
 */
@EventBusSubscriber(modid = ISS_MagicFromTheEast.MOD_ID, value = Dist.CLIENT)
public class ShrinkEarthClientEvents {
    private static final float FOV_BOOST = 0.12f;
    private static Glide glide;
    private static ShrinkEarthRingParticle previewRing;

    private static class Glide {
        private final LocalPlayer player;
        private final Vec3 start;
        private final Vec3 dest;
        private final Vec3 offset;
        private final double arc;
        private final int ticks;
        private int age;

        private Glide(LocalPlayer player, ShrinkEarthSpell.ShrinkEarthCastData data) {
            this.player = player;
            this.start = data.start();
            this.dest = data.dest();
            this.arc = data.arc();
            this.ticks = Math.max(1, data.ticks());
            // The server planned from where it last saw the player; fold the small difference out along the way.
            Vec3 offset = player.position().subtract(data.start());
            this.offset = offset.lengthSqr() < 9 ? offset : Vec3.ZERO;
        }

        private double progress(float partialTick) {
            return Mth.clamp((age + partialTick) / ticks, 0, 1);
        }
    }

    public static void startGlide(LivingEntity entity, ShrinkEarthSpell.ShrinkEarthCastData data) {
        if (entity instanceof LocalPlayer player) {
            if (player.isPassenger()) {
                player.stopRiding();
            }
            glide = new Glide(player, data);
            // The server's ring takes over at the final spot.
            if (previewRing != null) {
                previewRing.remove();
                previewRing = null;
            }
        }
    }

    @SubscribeEvent
    public static void onPlayerTick(PlayerTickEvent.Post event) {
        Glide current = glide;
        if (current == null || event.getEntity() != current.player) {
            return;
        }
        LocalPlayer player = current.player;
        if (!player.isAlive() || player.isSpectator()) {
            glide = null;
            return;
        }
        current.age++;
        double eased = ShrinkEarthTravel.ease(current.progress(0));
        Vec3 point = ShrinkEarthTravel.pathPoint(current.start, current.dest, current.arc, eased).add(current.offset.scale(1 - eased));
        // Set after the vanilla move, so this tick's movement packet carries the glide position.
        player.setPos(point.x, point.y, point.z);
        player.setDeltaMovement(Vec3.ZERO);
        player.resetFallDistance();
        if (current.age >= current.ticks) {
            glide = null;
        }
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        Minecraft minecraft = Minecraft.getInstance();
        LocalPlayer player = minecraft.player;
        if (player == null || minecraft.level == null || glide != null) {
            releasePreview();
            return;
        }
        var spell = (ShrinkEarthSpell) MFTESpellRegistries.SHRINK_EARTH_SPELL.get();
        if (!ClientMagicData.isCasting() || !spell.getSpellId().equals(ClientMagicData.getCastingSpellId())) {
            releasePreview();
            return;
        }
        Vec3 landing = ShrinkEarthTravel.findLanding(minecraft.level, player, spell.getDistance(ClientMagicData.getCastingSpellLevel(), player));
        if (landing == null) {
            releasePreview();
            return;
        }
        if (previewRing == null || !previewRing.isAlive()) {
            var particle = minecraft.particleEngine.createParticle(new ShrinkEarthRingParticleOptions(ShrinkEarthTravel.RING_RADIUS, 20), landing.x, landing.y, landing.z, 0, 0, 0);
            previewRing = particle instanceof ShrinkEarthRingParticle ring ? ring : null;
        }
        if (previewRing != null) {
            previewRing.holdAt(landing);
        }
    }

    @SubscribeEvent
    public static void onComputeFov(ComputeFovModifierEvent event) {
        Glide current = glide;
        if (current == null || event.getPlayer() != current.player) {
            return;
        }
        float boost = (float) Math.sin(Math.PI * current.progress(0)) * FOV_BOOST;
        float scale = Minecraft.getInstance().options.fovEffectScale().get().floatValue();
        event.setNewFovModifier(event.getNewFovModifier() * (1 + boost * scale));
    }

    @SubscribeEvent
    public static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        glide = null;
        previewRing = null;
    }

    private static void releasePreview() {
        if (previewRing != null) {
            previewRing.release();
            previewRing = null;
        }
    }
}
