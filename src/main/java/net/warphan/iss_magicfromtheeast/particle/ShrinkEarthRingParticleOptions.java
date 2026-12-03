package net.warphan.iss_magicfromtheeast.particle;

import com.mojang.serialization.Codec;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import io.netty.buffer.ByteBuf;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.core.particles.ParticleType;
import net.minecraft.network.codec.StreamCodec;
import net.warphan.iss_magicfromtheeast.registries.MFTEParticleRegistries;

import javax.annotation.Nonnull;

public class ShrinkEarthRingParticleOptions implements ParticleOptions {
    public final float radius;
    public final int lifetime;

    public ShrinkEarthRingParticleOptions(float radius, int lifetime) {
        this.radius = radius;
        this.lifetime = lifetime;
    }

    public static StreamCodec<? super ByteBuf, ShrinkEarthRingParticleOptions> STREAM_CODEC = StreamCodec.of(
            (buf, option) -> {
                buf.writeFloat(option.radius);
                buf.writeInt(option.lifetime);
            },
            (buf) -> new ShrinkEarthRingParticleOptions(buf.readFloat(), buf.readInt())
    );

    public static MapCodec<ShrinkEarthRingParticleOptions> MAP_CODEC = RecordCodecBuilder.mapCodec(object ->
            object.group(
                    Codec.FLOAT.fieldOf("radius").forGetter(p -> p.radius),
                    Codec.INT.fieldOf("lifetime").forGetter(p -> p.lifetime)
            ).apply(object, ShrinkEarthRingParticleOptions::new
            ));

    public @Nonnull ParticleType<ShrinkEarthRingParticleOptions> getType() {
        return MFTEParticleRegistries.SHRINK_EARTH_RING_PARTICLE.get();
    }
}
