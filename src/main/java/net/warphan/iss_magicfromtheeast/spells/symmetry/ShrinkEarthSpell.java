package net.warphan.iss_magicfromtheeast.spells.symmetry;

import io.redspace.ironsspellbooks.api.config.DefaultConfig;
import io.redspace.ironsspellbooks.api.events.SpellTeleportEvent;
import io.redspace.ironsspellbooks.api.magic.MagicData;
import io.redspace.ironsspellbooks.api.spells.*;
import io.redspace.ironsspellbooks.api.util.Utils;
import io.redspace.ironsspellbooks.registries.SoundRegistry;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.NeoForge;
import net.warphan.iss_magicfromtheeast.ISS_MagicFromTheEast;
import net.warphan.iss_magicfromtheeast.events.ShrinkEarthClientEvents;
import net.warphan.iss_magicfromtheeast.registries.MFTESchoolRegistries;
import net.warphan.iss_magicfromtheeast.registries.MFTESoundRegistries;

import javax.annotation.Nullable;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Shrink the Earth: hold the cast to draw the land under the crosshair toward you, then step forward to stand there.
 * Releasing the cast cancels it. The step has no range limit; its cost grows with the distance.
 */
public class ShrinkEarthSpell extends AbstractSpell {
    private final ResourceLocation spellId = new ResourceLocation(ISS_MagicFromTheEast.MOD_ID, "shrink_earth");
    // How long the cast can be held while aiming before it lapses.
    private static final int AIM_TICKS = 400;
    private static final double MOB_REACH = 48;
    // While a step is priced or paid, getManaCost answers with that step's cost, so Iron's own check and charge, and
    // anything that hooks them (a shared mana pool, cost multipliers), see one number. Only the server thread sets it.
    private static final ThreadLocal<Integer> PRICED_COST = new ThreadLocal<>();

    @Override
    public List<MutableComponent> getUniqueInfo(int spellLevel, LivingEntity caster) {
        return List.of(
                Component.translatable("ui.irons_spellbooks.distance", Utils.stringTruncation(getBaseRange(spellLevel, caster), 1)),
                Component.translatable("ui.iss_magicfromtheeast.shrink_earth_scaling", Math.round(ShrinkEarthTravel.NEAR_MIN_FRACTION * 100),
                        Math.round(ShrinkEarthTravel.NEAR_MAX_FRACTION * 100), Math.round(ShrinkEarthTravel.MIN_COOLDOWN_FRACTION * 100)),
                Component.translatable("ui.iss_magicfromtheeast.shrink_earth_far",
                        Utils.stringTruncation(getBaseRange(spellLevel, caster) * ShrinkEarthTravel.FAR_START_RANGES, 0)),
                Component.translatable("ui.iss_magicfromtheeast.shrink_earth_unbounded")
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
        this.castTime = AIM_TICKS;
    }

    @Override
    public int getManaCost(int spellLevel) {
        Integer priced = PRICED_COST.get();
        return priced != null ? priced : super.getManaCost(spellLevel);
    }

    /**
     * The listed cost before config or host scaling: Iron's base cost plus the per-level part.
     */
    public int rawListedCost(int spellLevel) {
        return baseManaCost + manaCostPerLevel * (spellLevel - 1);
    }

    /**
     * Mana for a step, scaled the way the config and any host scale the listed cost, so near and far parts of the
     * curve stay in the same units as every other spell.
     */
    public int stepCost(int spellLevel, double distance, double baseRange) {
        int raw = rawListedCost(spellLevel);
        int cost = ShrinkEarthTravel.manaCost(raw, distance, baseRange);
        double scale = raw <= 0 ? 1 : (double) super.getManaCost(spellLevel) / raw;
        return (int) Math.round(cost * scale);
    }

    /**
     * Runs {@code action} with {@link #getManaCost} answering {@code cost}: how a step is checked and paid through Iron's
     * own cast check and cast path.
     */
    public <T> T priced(int cost, Supplier<T> action) {
        Integer previous = PRICED_COST.get();
        PRICED_COST.set(cost);
        try {
            return action.get();
        } finally {
            if (previous == null) {
                PRICED_COST.remove();
            } else {
                PRICED_COST.set(previous);
            }
        }
    }

    /**
     * Whether the caster can pay {@code cost}, asked through Iron's cast check, so the same mana pool and units decide
     * as for the charge.
     */
    public boolean canPay(int spellLevel, int cost, Player player, MagicData magicData) {
        if (player.isCreative() || !magicData.getCastSource().consumesMana()) {
            return true;
        }
        return priced(cost, () -> canBeCastedBy(spellLevel, magicData.getCastSource(), magicData, player).isSuccess());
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
    public void onServerPreCast(Level level, int spellLevel, LivingEntity entity, @Nullable MagicData playerMagicData) {
        super.onServerPreCast(level, spellLevel, entity, playerMagicData);
        if (entity instanceof ServerPlayer player) {
            ShrinkEarthAim.start(player, spellLevel, getBaseRange(spellLevel, player));
        }
    }

    @Override
    public void onServerCastTick(Level level, int spellLevel, LivingEntity entity, @Nullable MagicData playerMagicData) {
        super.onServerCastTick(level, spellLevel, entity, playerMagicData);
        // Holding past the aim window lapses into a cancel rather than a step, with the reason in the log and the action bar.
        if (entity instanceof ServerPlayer player && playerMagicData != null && playerMagicData.getCastDurationRemaining() <= 1) {
            ShrinkEarthAim.lapse(player);
        }
    }

    @Override
    public void onServerCastComplete(Level level, int spellLevel, LivingEntity entity, MagicData playerMagicData, boolean cancelled) {
        super.onServerCastComplete(level, spellLevel, entity, playerMagicData, cancelled);
        if (entity instanceof ServerPlayer player) {
            ShrinkEarthAim.end(player);
        }
    }

    @Override
    public void onCast(Level level, int spellLevel, LivingEntity entity, CastSource castSource, MagicData playerMagicData) {
        if (!(level instanceof ServerLevel serverLevel)) {
            return;
        }
        Vec3 dest;
        if (entity instanceof ServerPlayer player) {
            ShrinkEarthAim.Session session = ShrinkEarthAim.get(player);
            if (session == null || !session.isStepping() || session.landing() == null) {
                // Only a step taken from the aim moves a player.
                return;
            }
            dest = session.landing();
        } else {
            dest = ShrinkEarthTravel.findLanding(level, entity, MOB_REACH);
            if (dest == null) {
                return;
            }
        }
        if (entity.isPassenger()) {
            entity.stopRiding();
        }
        Vec3 start = entity.position();
        var teleportEvent = NeoForge.EVENT_BUS.post(new SpellTeleportEvent(this, entity, dest.x, dest.y, dest.z));
        if (teleportEvent.isCanceled()) {
            return;
        }
        dest = new Vec3(teleportEvent.getTargetX(), teleportEvent.getTargetY(), teleportEvent.getTargetZ());

        ShrinkEarthTravel.departureEffects(serverLevel, entity, start, dest);
        if (entity instanceof ServerPlayer player) {
            player.teleportTo(serverLevel, dest.x, dest.y, dest.z, player.getYRot(), player.getXRot());
        } else {
            entity.teleportTo(dest.x, dest.y, dest.z);
        }
        entity.resetFallDistance();
        ShrinkEarthTravel.arrivalEffects(serverLevel, dest);
        // Sent to the caster's client with the cast, which plays the step there.
        playerMagicData.setAdditionalCastData(new ShrinkEarthCastData(start, dest));

        super.onCast(level, spellLevel, entity, castSource, playerMagicData);
    }

    @Override
    public void onClientCast(Level level, int spellLevel, LivingEntity entity, ICastData castData) {
        if (castData instanceof ShrinkEarthCastData data && data.stepped()) {
            ShrinkEarthClientEvents.onStepped(entity, data);
        }
        super.onClientCast(level, spellLevel, entity, castData);
    }

    /**
     * The comfortable range: steps up to it cost 40% to 100% of the listed mana, like the teleport spells. It scales
     * with spell power as Teleport does. Steps past it are allowed and grow logarithmically in cost.
     */
    public float getBaseRange(int spellLevel, @Nullable LivingEntity caster) {
        return (float) (Utils.softCapFormula(getEntityPowerMultiplier(caster)) * getSpellPower(spellLevel, null));
    }

    public static class ShrinkEarthCastData implements ICastDataSerializable {
        private boolean stepped;
        private Vec3 start = Vec3.ZERO;
        private Vec3 dest = Vec3.ZERO;

        public ShrinkEarthCastData() {
        }

        public ShrinkEarthCastData(Vec3 start, Vec3 dest) {
            this.stepped = true;
            this.start = start;
            this.dest = dest;
        }

        public boolean stepped() {
            return stepped;
        }

        public Vec3 start() {
            return start;
        }

        public Vec3 dest() {
            return dest;
        }

        @Override
        public void reset() {
        }

        @Override
        public void writeToBuffer(FriendlyByteBuf buffer) {
            buffer.writeBoolean(stepped);
            buffer.writeDouble(start.x);
            buffer.writeDouble(start.y);
            buffer.writeDouble(start.z);
            buffer.writeDouble(dest.x);
            buffer.writeDouble(dest.y);
            buffer.writeDouble(dest.z);
        }

        @Override
        public void readFromBuffer(FriendlyByteBuf buffer) {
            stepped = buffer.readBoolean();
            start = new Vec3(buffer.readDouble(), buffer.readDouble(), buffer.readDouble());
            dest = new Vec3(buffer.readDouble(), buffer.readDouble(), buffer.readDouble());
        }

        @Override
        public CompoundTag serializeNBT(HolderLookup.Provider provider) {
            CompoundTag tag = new CompoundTag();
            tag.putBoolean("stepped", stepped);
            tag.putDouble("sx", start.x);
            tag.putDouble("sy", start.y);
            tag.putDouble("sz", start.z);
            tag.putDouble("dx", dest.x);
            tag.putDouble("dy", dest.y);
            tag.putDouble("dz", dest.z);
            return tag;
        }

        @Override
        public void deserializeNBT(HolderLookup.Provider provider, CompoundTag tag) {
            stepped = tag.getBoolean("stepped");
            start = new Vec3(tag.getDouble("sx"), tag.getDouble("sy"), tag.getDouble("sz"));
            dest = new Vec3(tag.getDouble("dx"), tag.getDouble("dy"), tag.getDouble("dz"));
        }
    }
}
