package net.warphan.iss_magicfromtheeast.events;

import io.redspace.ironsspellbooks.player.ClientMagicData;
import io.redspace.ironsspellbooks.player.KeyMappings;
import net.minecraft.ChatFormatting;
import net.minecraft.Util;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.CalculatePlayerTurnEvent;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.ViewportEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import net.warphan.iss_magicfromtheeast.ISS_MagicFromTheEast;
import net.warphan.iss_magicfromtheeast.network.ShrinkEarthPackets;
import net.warphan.iss_magicfromtheeast.particle.ShrinkEarthRingParticle;
import net.warphan.iss_magicfromtheeast.particle.ShrinkEarthRingParticleOptions;
import net.warphan.iss_magicfromtheeast.registries.MFTESpellRegistries;
import net.warphan.iss_magicfromtheeast.spells.symmetry.ShrinkEarthAim;
import net.warphan.iss_magicfromtheeast.spells.symmetry.ShrinkEarthSpell;
import net.warphan.iss_magicfromtheeast.spells.symmetry.ShrinkEarthTravel;

/**
 * Client side of Shrink the Earth. Holding the cast draws the view in toward the block under the crosshair, as far as
 * the server has the landing ready; a forward press once it is fully drawn in takes the step; letting go cancels and
 * eases the view back. The zoom narrows the field of view only, so far terrain from LOD renderers stays in place.
 */
@EventBusSubscriber(modid = ISS_MagicFromTheEast.MOD_ID, value = Dist.CLIENT)
public class ShrinkEarthClientEvents {
    private static final double MIN_ZOOM = 1.35;
    private static final double MAX_ZOOM = 12;
    // Seconds for a full draw-in once the landing is ready, and the smoothing on top of it.
    private static final double DRAW_IN_SECONDS = 0.7;
    private static final double FOLLOW_SECONDS = 0.10;
    private static final double RETURN_SECONDS = 0.22;
    private static final double STEP_RETURN_SECONDS = 0.06;
    private static final double FLASH_SECONDS = 0.3;
    // How far the view may draw in before the server has answered.
    private static final float PROVISIONAL_READINESS = 0.25f;
    private static final double PROVISIONAL_DISTANCE = 160;

    private static boolean aiming;
    private static int aimTicks;
    private static double progress;
    private static float readiness;
    private static double targetLogZoom;
    private static double shownLogZoom;
    private static double returnSeconds = RETURN_SECONDS;
    private static long lastFrameNanos;
    private static double flash;
    private static int state = ShrinkEarthAim.State.RESOLVING.ordinal();
    private static boolean affordable = true;
    private static int cost;
    private static Vec3 markTarget;
    private static Vec3 markShown;
    private static float markRadius = ShrinkEarthTravel.RING_RADIUS;
    private static ShrinkEarthRingParticle marker;
    private static boolean castWasHeld;
    private static boolean forwardWasDown;
    private static boolean stepSent;
    private static int stepSentTicks;
    private static boolean cancelSent;
    private static Vec3 lastSentDir;
    private static int ticksSinceAim;

    private static ShrinkEarthSpell spell() {
        return (ShrinkEarthSpell) MFTESpellRegistries.SHRINK_EARTH_SPELL.get();
    }

    private static double logZoomFor(double distance) {
        return Math.log(Mth.clamp(distance / 16, MIN_ZOOM, MAX_ZOOM));
    }

    // ---- Server answers ---------------------------------------------------------------------------------------------

    public static void onTarget(ShrinkEarthPackets.Target packet) {
        if (!aiming) {
            return;
        }
        state = packet.state();
        affordable = packet.affordable();
        cost = packet.cost();
        if (packet.hasPos()) {
            boolean moved = markTarget == null || markTarget.distanceToSqr(packet.pos()) > 1.0E-4;
            markTarget = packet.pos();
            if (markShown == null) {
                markShown = markTarget;
            }
            targetLogZoom = logZoomFor(packet.distance());
            markRadius = (float) (ShrinkEarthTravel.RING_RADIUS * Math.max(1, Math.sqrt(packet.distance() / 24)));
            readiness = moved && packet.readiness() < readiness ? packet.readiness() : Math.max(readiness, packet.readiness());
        } else {
            markTarget = null;
            readiness = 0;
        }
        if (packet.state() == ShrinkEarthAim.State.NONE.ordinal()) {
            readiness = 0;
        }
    }

    /**
     * The server took the step: let the view out at once behind a short flash, as one stride across the distance.
     */
    public static void onStepped(LivingEntity entity, ShrinkEarthSpell.ShrinkEarthCastData data) {
        if (entity != Minecraft.getInstance().player) {
            return;
        }
        flash = 1;
        returnSeconds = STEP_RETURN_SECONDS;
        removeMarker(true);
    }

    // ---- Input and state ----------------------------------------------------------------------------------------

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Pre event) {
        Minecraft minecraft = Minecraft.getInstance();
        LocalPlayer player = minecraft.player;
        boolean castingThis = player != null && ClientMagicData.isCasting() && spell().getSpellId().equals(ClientMagicData.getCastingSpellId());
        if (!castingThis) {
            if (aiming) {
                endAim();
            }
            return;
        }
        if (!aiming) {
            beginAim(minecraft, player);
        }
        aimTicks++;
        // Iron's sends a cast for every click of the cast key; key repeat while it is held would cancel the aim.
        consumeClicks(KeyMappings.SPELLBOOK_CAST_ACTIVE_KEYMAP);
        for (KeyMapping mapping : KeyMappings.QUICK_CAST_MAPPINGS) {
            consumeClicks(mapping);
        }

        if (stepSent && ++stepSentTicks > 10) {
            // The server did not take the step (the aim moved, or the landing changed): let the caster try again.
            stepSent = false;
        }
        boolean held = castInputHeld(minecraft);
        castWasHeld |= held;
        if (!held && !cancelSent && !stepSent && (castWasHeld || aimTicks > 4)) {
            PacketDistributor.sendToServer(new ShrinkEarthPackets.Aim(ShrinkEarthPackets.CANCEL, Vec3.ZERO));
            cancelSent = true;
            return;
        }

        Vec3 dir = player.getLookAngle();
        ticksSinceAim++;
        if (lastSentDir == null || (ticksSinceAim >= 2 && dir.dot(lastSentDir) < Math.cos(Math.toRadians(0.05)))) {
            PacketDistributor.sendToServer(new ShrinkEarthPackets.Aim(ShrinkEarthPackets.AIM, dir));
            lastSentDir = dir;
            ticksSinceAim = 0;
        }

        boolean forward = minecraft.options.keyUp.isDown();
        // A press is either a new click on the forward key (also catches a press and release within one tick) or the
        // key going down; clicks from before the aim were drained when it began.
        boolean clicked = false;
        while (minecraft.options.keyUp.consumeClick()) {
            clicked = true;
        }
        if ((clicked || (forward && !forwardWasDown)) && !stepSent && !cancelSent) {
            if (isFullyDrawnIn()) {
                PacketDistributor.sendToServer(new ShrinkEarthPackets.Aim(ShrinkEarthPackets.STEP, dir));
                stepSent = true;
                stepSentTicks = 0;
            } else if (state == ShrinkEarthAim.State.FAILED.ordinal()) {
                player.displayClientMessage(Component.translatable("ui.iss_magicfromtheeast.shrink_earth_no_landing").withStyle(ChatFormatting.GOLD), true);
            } else if (state == ShrinkEarthAim.State.READY.ordinal() && !affordable) {
                player.displayClientMessage(Component.translatable("ui.iss_magicfromtheeast.shrink_earth_mana", cost).withStyle(ChatFormatting.AQUA), true);
            } else if (state == ShrinkEarthAim.State.NONE.ordinal()) {
                player.displayClientMessage(Component.translatable("ui.iss_magicfromtheeast.shrink_earth_no_ground").withStyle(ChatFormatting.GOLD), true);
            } else if (state == ShrinkEarthAim.State.RESOLVING.ordinal() || state == ShrinkEarthAim.State.LOADING.ordinal()) {
                player.displayClientMessage(Component.translatable("ui.iss_magicfromtheeast.shrink_earth_searching").withStyle(ChatFormatting.GRAY), true);
            }
        }
        forwardWasDown = forward;
        updateMarker(minecraft);
    }

    private static void beginAim(Minecraft minecraft, LocalPlayer player) {
        aiming = true;
        aimTicks = 0;
        progress = 0;
        readiness = PROVISIONAL_READINESS;
        state = ShrinkEarthAim.State.RESOLVING.ordinal();
        affordable = true;
        markTarget = null;
        markShown = null;
        castWasHeld = castInputHeld(minecraft);
        forwardWasDown = minecraft.options.keyUp.isDown();
        consumeClicks(minecraft.options.keyUp);
        stepSent = false;
        cancelSent = false;
        lastSentDir = null;
        returnSeconds = RETURN_SECONDS;
        // Start drawing in at once toward what the client can see; the server's answer refines it.
        Vec3 eye = player.getEyePosition();
        ShrinkEarthTravel.Sight sight = ShrinkEarthTravel.castSight(player.level(), player, eye, player.getLookAngle(), ShrinkEarthTravel.SEARCH_HORIZON);
        double distance = sight.hit() != null ? eye.distanceTo(sight.hit().getLocation()) : PROVISIONAL_DISTANCE;
        targetLogZoom = logZoomFor(distance);
    }

    private static void endAim() {
        aiming = false;
        removeMarker(false);
    }

    private static boolean isFullyDrawnIn() {
        return state == ShrinkEarthAim.State.READY.ordinal() && affordable && readiness >= 0.999f && progress >= 0.999
                && Math.abs(shownLogZoom - targetLogZoom) < 0.02;
    }

    private static boolean castInputHeld(Minecraft minecraft) {
        if (KeyMappings.SPELLBOOK_CAST_ACTIVE_KEYMAP.isDown()) {
            return true;
        }
        for (KeyMapping mapping : KeyMappings.QUICK_CAST_MAPPINGS) {
            if (mapping.isDown()) {
                return true;
            }
        }
        return minecraft.options.keyUse.isDown();
    }

    private static void consumeClicks(KeyMapping mapping) {
        while (mapping.consumeClick()) {
            // Swallowed while aiming.
        }
    }

    private static void updateMarker(Minecraft minecraft) {
        if (markTarget == null || minecraft.level == null) {
            removeMarker(false);
            return;
        }
        markShown = markShown == null ? markTarget : markShown.lerp(markTarget, 0.35);
        if (marker == null || !marker.isAlive()) {
            var particle = minecraft.particleEngine.createParticle(new ShrinkEarthRingParticleOptions(markRadius, 20), markShown.x, markShown.y, markShown.z, 0, 0, 0);
            marker = particle instanceof ShrinkEarthRingParticle ring ? ring : null;
        }
        if (marker != null) {
            marker.holdAt(markShown);
            marker.setRadius(markRadius);
            if (state == ShrinkEarthAim.State.FAILED.ordinal()) {
                marker.setColor(1f, 0.45f, 0.3f);
            } else if (state == ShrinkEarthAim.State.READY.ordinal()) {
                if (affordable) {
                    marker.setColor(1f, 1f, 1f);
                } else {
                    marker.setColor(0.55f, 0.65f, 1f);
                }
            } else {
                marker.setColor(0.72f, 1f, 0.86f);
            }
        }
    }

    private static void removeMarker(boolean immediately) {
        if (marker != null) {
            if (immediately) {
                marker.remove();
            } else {
                marker.release();
            }
            marker = null;
        }
    }

    // ---- View ---------------------------------------------------------------------------------------------------

    @SubscribeEvent
    public static void onComputeFov(ViewportEvent.ComputeFov event) {
        if (!event.usedConfiguredFov()) {
            return;
        }
        long now = Util.getNanos();
        double dt = lastFrameNanos == 0 ? 0 : Mth.clamp((now - lastFrameNanos) / 1.0E9, 0, 0.1);
        lastFrameNanos = now;
        if (aiming && !stepSent && !cancelSent) {
            if (progress < readiness) {
                progress = Math.min(readiness, progress + dt / DRAW_IN_SECONDS);
            } else if (progress > readiness) {
                // A new target that is not ready yet: ease back to what it allows rather than jumping.
                progress = Math.max(readiness, progress - dt / (DRAW_IN_SECONDS * 1.5));
            }
            double eased = progress * progress * (3 - 2 * progress);
            shownLogZoom += (targetLogZoom * eased - shownLogZoom) * (1 - Math.exp(-dt / FOLLOW_SECONDS));
        } else if (!aiming || cancelSent) {
            shownLogZoom += (0 - shownLogZoom) * (1 - Math.exp(-dt / returnSeconds));
        }
        if (flash > 0) {
            flash = Math.max(0, flash - dt / FLASH_SECONDS);
        }
        if (shownLogZoom > 1.0E-4) {
            event.setFOV(event.getFOV() / Math.exp(shownLogZoom));
        } else {
            shownLogZoom = 0;
        }
    }

    @SubscribeEvent
    public static void onPlayerTurn(CalculatePlayerTurnEvent event) {
        if (shownLogZoom <= 0.01) {
            return;
        }
        // Slower turning while drawn in, as with a spyglass, so the crosshair can pick a far block precisely.
        double base = event.getMouseSensitivity() * 0.6 + 0.2;
        double scaled = base / Math.cbrt(Math.exp(shownLogZoom));
        event.setMouseSensitivity((scaled - 0.2) / 0.6);
    }

    @SubscribeEvent
    public static void onRenderGui(RenderGuiEvent.Post event) {
        var graphics = event.getGuiGraphics();
        if (aiming && !stepSent && !cancelSent && Minecraft.getInstance().options.getCameraType().isFirstPerson()) {
            drawAimBrackets(graphics);
        }
        if (flash <= 0) {
            return;
        }
        int alpha = (int) (Mth.clamp(flash * flash, 0, 1) * 200);
        graphics.fill(0, 0, graphics.guiWidth(), graphics.guiHeight(), (alpha << 24) | 0xF4FFF8);
    }

    /**
     * Four small corners around the crosshair in the marker's colour. Far marks sit in the distance fog, so the state
     * (loading, ready, no landing, not enough mana) is also shown where the eye already is.
     */
    private static void drawAimBrackets(GuiGraphics graphics) {
        int rgb;
        if (state == ShrinkEarthAim.State.FAILED.ordinal()) {
            rgb = 0xFF7350;
        } else if (state == ShrinkEarthAim.State.READY.ordinal()) {
            rgb = affordable ? 0xFFFFFF : 0x8CA6FF;
        } else {
            rgb = 0xB8FFDB;
        }
        int alpha = (int) (Mth.clamp(0.35 + 0.55 * progress, 0, 1) * 255);
        int color = (alpha << 24) | rgb;
        int cx = graphics.guiWidth() / 2;
        int cy = graphics.guiHeight() / 2;
        int gap = 6;
        int arm = 3;
        for (int sx = -1; sx <= 1; sx += 2) {
            for (int sy = -1; sy <= 1; sy += 2) {
                int x = sx < 0 ? cx - gap - 1 : cx + gap;
                int y = sy < 0 ? cy - gap - 1 : cy + gap;
                int hx0 = sx < 0 ? x : x - arm + 1;
                int vy0 = sy < 0 ? y : y - arm + 1;
                graphics.fill(hx0, y, hx0 + arm, y + 1, color);
                graphics.fill(x, vy0, x + 1, vy0 + arm, color);
            }
        }
    }

    @SubscribeEvent
    public static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        aiming = false;
        marker = null;
        shownLogZoom = 0;
        flash = 0;
    }
}
