package net.warphan.iss_magicfromtheeast.spells.symmetry;

import io.redspace.ironsspellbooks.api.config.DefaultConfig;
import io.redspace.ironsspellbooks.api.events.SpellTeleportEvent;
import io.redspace.ironsspellbooks.api.magic.MagicData;
import io.redspace.ironsspellbooks.api.spells.*;
import io.redspace.ironsspellbooks.api.util.Utils;
import io.redspace.ironsspellbooks.registries.SoundRegistry;
import net.minecraft.ChatFormatting;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.protocol.game.ClientboundSetActionBarTextPacket;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.NeoForge;
import net.warphan.iss_magicfromtheeast.ISS_MagicFromTheEast;
import net.warphan.iss_magicfromtheeast.events.ShrinkEarthClientEvents;
import net.warphan.iss_magicfromtheeast.events.ShrinkEarthEvents;
import net.warphan.iss_magicfromtheeast.registries.MFTESchoolRegistries;
import net.warphan.iss_magicfromtheeast.registries.MFTESoundRegistries;

import java.util.List;
import java.util.Optional;

public class ShrinkEarthSpell extends AbstractSpell {
    private final ResourceLocation spellId = new ResourceLocation(ISS_MagicFromTheEast.MOD_ID, "shrink_earth");

    @Override
    public List<MutableComponent> getUniqueInfo(int spellLevel, LivingEntity caster) {
        return List.of(
                Component.translatable("ui.irons_spellbooks.distance", Utils.stringTruncation(getDistance(spellLevel, caster), 1)),
                Component.translatable("ui.iss_magicfromtheeast.shrink_earth_scaling", Math.round(ShrinkEarthTravel.MIN_COST_FRACTION * 100))
        );
    }

    private final DefaultConfig defaultConfig = new DefaultConfig()
            .setMinRarity(SpellRarity.UNCOMMON)
            .setSchoolResource(MFTESchoolRegistries.SYMMETRY_RESOURCE)
            .setMaxLevel(5)
            .setCooldownSeconds(10)
            .build();

    public ShrinkEarthSpell() {
        this.baseSpellPower = 16;
        this.spellPowerPerLevel = 4;
        this.baseManaCost = 30;
        this.manaCostPerLevel = 5;
        this.castTime = 10;
    }

    @Override
    public CastType getCastType() {
        return CastType.LONG;
    }

    @Override
    public DefaultConfig getDefaultConfig() {
        return defaultConfig;
    }

    @Override
    public ResourceLocation getSpellResource() {
        return spellId;
    }

    @Override
    public Optional<SoundEvent> getCastStartSound() {
        return Optional.of(MFTESoundRegistries.SYMMETRY_CAST.get());
    }

    @Override
    public Optional<SoundEvent> getCastFinishSound() {
        return Optional.of(SoundRegistry.GUST_CAST.get());
    }

    @Override
    public ICastDataSerializable getEmptyCastData() {
        return new ShrinkEarthCastData();
    }

    @Override
    public boolean checkPreCastConditions(Level level, int spellLevel, LivingEntity entity, MagicData playerMagicData) {
        if (ShrinkEarthTravel.findLanding(level, entity, getDistance(spellLevel, entity)) != null) {
            return true;
        }
        if (entity instanceof ServerPlayer serverPlayer) {
            serverPlayer.connection.send(new ClientboundSetActionBarTextPacket(Component.translatable("ui.iss_magicfromtheeast.shrink_earth_no_landing").withStyle(ChatFormatting.RED)));
        }
        return false;
    }

    /**
     * Plans the step for the cast that is about to happen. Players get this from the cast event, before mana is spent,
     * so that the cost can follow the distance; other casters plan it in onCast.
     */
    public ShrinkEarthCastData plan(Level level, int spellLevel, LivingEntity entity) {
        return ShrinkEarthTravel.plan(level, entity, getDistance(spellLevel, entity));
    }

    @Override
    public void onCast(Level level, int spellLevel, LivingEntity entity, CastSource castSource, MagicData playerMagicData) {
        ShrinkEarthCastData data = playerMagicData.getAdditionalCastData() instanceof ShrinkEarthCastData planned && planned.isPlanned()
                ? planned
                : plan(level, spellLevel, entity);

        if (!data.hasLanding() || !(level instanceof ServerLevel serverLevel)) {
            level.playSound(null, entity.getX(), entity.getY(), entity.getZ(), SoundEvents.FIRE_EXTINGUISH, SoundSource.PLAYERS, 0.6f, 1.6f);
            playerMagicData.setAdditionalCastData(data.withoutGlide());
            return;
        }

        if (entity.isPassenger()) {
            entity.stopRiding();
        }

        Vec3 start = entity.position();
        Vec3 dest = data.dest();
        var teleportEvent = NeoForge.EVENT_BUS.post(new SpellTeleportEvent(this, entity, dest.x, dest.y, dest.z));
        if (teleportEvent.isCanceled()) {
            playerMagicData.setAdditionalCastData(data.withoutGlide());
            return;
        }
        Vec3 eventDest = new Vec3(teleportEvent.getTargetX(), teleportEvent.getTargetY(), teleportEvent.getTargetZ());
        if (eventDest.distanceToSqr(dest) > 1.0E-6) {
            // Another mod moved the target; the planned path no longer applies.
            data = data.retarget(eventDest);
            dest = eventDest;
        }

        ShrinkEarthTravel.departureEffects(serverLevel, entity, start, dest);
        if (entity instanceof ServerPlayer serverPlayer && data.glides()) {
            ShrinkEarthEvents.startGlide(serverPlayer, data);
        } else {
            entity.teleportTo(dest.x, dest.y, dest.z);
            entity.resetFallDistance();
            ShrinkEarthTravel.arrivalEffects(serverLevel, dest);
            data = data.withoutGlide();
        }
        // Sent to the caster's client with the cast, which drives the glide there.
        playerMagicData.setAdditionalCastData(data);

        super.onCast(level, spellLevel, entity, castSource, playerMagicData);
    }

    @Override
    public void onClientCast(Level level, int spellLevel, LivingEntity entity, ICastData castData) {
        if (castData instanceof ShrinkEarthCastData data && data.glides()) {
            ShrinkEarthClientEvents.startGlide(entity, data);
        }
        super.onClientCast(level, spellLevel, entity, castData);
    }

    public float getDistance(int spellLevel, LivingEntity caster) {
        return (float) (Utils.softCapFormula(getEntityPowerMultiplier(caster)) * getSpellPower(spellLevel, null));
    }

    public static class ShrinkEarthCastData implements ICastDataSerializable {
        private boolean planned;
        private boolean hasLanding;
        private Vec3 start = Vec3.ZERO;
        private Vec3 dest = Vec3.ZERO;
        private float arc;
        private int ticks;
        private boolean glide;
        private float costFraction = 1f;

        public ShrinkEarthCastData() {
        }

        public ShrinkEarthCastData(Vec3 start, Vec3 dest, float arc, int ticks, boolean glide, float costFraction) {
            this.planned = true;
            this.hasLanding = true;
            this.start = start;
            this.dest = dest;
            this.arc = arc;
            this.ticks = ticks;
            this.glide = glide;
            this.costFraction = costFraction;
        }

        public static ShrinkEarthCastData noLanding() {
            ShrinkEarthCastData data = new ShrinkEarthCastData();
            data.planned = true;
            data.costFraction = ShrinkEarthTravel.MIN_COST_FRACTION;
            return data;
        }

        public boolean isPlanned() {
            return planned;
        }

        public boolean hasLanding() {
            return hasLanding;
        }

        public boolean glides() {
            return hasLanding && glide;
        }

        public Vec3 start() {
            return start;
        }

        public Vec3 dest() {
            return dest;
        }

        public float arc() {
            return arc;
        }

        public int ticks() {
            return ticks;
        }

        public float costFraction() {
            return costFraction;
        }

        public ShrinkEarthCastData withoutGlide() {
            ShrinkEarthCastData copy = copy();
            copy.glide = false;
            return copy;
        }

        public ShrinkEarthCastData retarget(Vec3 newDest) {
            ShrinkEarthCastData copy = copy();
            copy.dest = newDest;
            copy.glide = false;
            return copy;
        }

        private ShrinkEarthCastData copy() {
            ShrinkEarthCastData copy = new ShrinkEarthCastData(start, dest, arc, ticks, glide, costFraction);
            copy.planned = planned;
            copy.hasLanding = hasLanding;
            return copy;
        }

        @Override
        public void reset() {
        }

        @Override
        public void writeToBuffer(FriendlyByteBuf buffer) {
            buffer.writeBoolean(hasLanding);
            buffer.writeBoolean(glide);
            buffer.writeDouble(start.x);
            buffer.writeDouble(start.y);
            buffer.writeDouble(start.z);
            buffer.writeDouble(dest.x);
            buffer.writeDouble(dest.y);
            buffer.writeDouble(dest.z);
            buffer.writeFloat(arc);
            buffer.writeVarInt(ticks);
            buffer.writeFloat(costFraction);
        }

        @Override
        public void readFromBuffer(FriendlyByteBuf buffer) {
            planned = true;
            hasLanding = buffer.readBoolean();
            glide = buffer.readBoolean();
            start = new Vec3(buffer.readDouble(), buffer.readDouble(), buffer.readDouble());
            dest = new Vec3(buffer.readDouble(), buffer.readDouble(), buffer.readDouble());
            arc = buffer.readFloat();
            ticks = buffer.readVarInt();
            costFraction = buffer.readFloat();
        }

        @Override
        public CompoundTag serializeNBT(HolderLookup.Provider provider) {
            CompoundTag tag = new CompoundTag();
            tag.putBoolean("landing", hasLanding);
            tag.putBoolean("glide", glide);
            tag.putDouble("sx", start.x);
            tag.putDouble("sy", start.y);
            tag.putDouble("sz", start.z);
            tag.putDouble("dx", dest.x);
            tag.putDouble("dy", dest.y);
            tag.putDouble("dz", dest.z);
            tag.putFloat("arc", arc);
            tag.putInt("ticks", ticks);
            tag.putFloat("cost", costFraction);
            return tag;
        }

        @Override
        public void deserializeNBT(HolderLookup.Provider provider, CompoundTag tag) {
            planned = true;
            hasLanding = tag.getBoolean("landing");
            glide = tag.getBoolean("glide");
            start = new Vec3(tag.getDouble("sx"), tag.getDouble("sy"), tag.getDouble("sz"));
            dest = new Vec3(tag.getDouble("dx"), tag.getDouble("dy"), tag.getDouble("dz"));
            arc = tag.getFloat("arc");
            ticks = tag.getInt("ticks");
            costFraction = tag.getFloat("cost");
        }
    }
}
