package net.warphan.iss_magicfromtheeast.network;

import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;
import net.warphan.iss_magicfromtheeast.ISS_MagicFromTheEast;
import net.warphan.iss_magicfromtheeast.events.ShrinkEarthClientEvents;
import net.warphan.iss_magicfromtheeast.spells.symmetry.ShrinkEarthAim;

/**
 * Packets for aiming Shrink the Earth: the caster's client reports its aim and asks to step or cancel; the server
 * answers with the target and how ready it is.
 */
@EventBusSubscriber(modid = ISS_MagicFromTheEast.MOD_ID)
public class ShrinkEarthPackets {
    public static final int AIM = 0;
    public static final int STEP = 1;
    public static final int CANCEL = 2;

    public record Aim(int action, float x, float y, float z) implements CustomPacketPayload {
        public static final Type<Aim> TYPE = new Type<>(ISS_MagicFromTheEast.id("shrink_earth_aim"));
        public static final StreamCodec<ByteBuf, Aim> STREAM_CODEC = StreamCodec.composite(
                ByteBufCodecs.VAR_INT, Aim::action,
                ByteBufCodecs.FLOAT, Aim::x,
                ByteBufCodecs.FLOAT, Aim::y,
                ByteBufCodecs.FLOAT, Aim::z,
                Aim::new);

        public Aim(int action, Vec3 dir) {
            this(action, (float) dir.x, (float) dir.y, (float) dir.z);
        }

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record Target(int state, Vec3 pos, boolean hasPos, float distance, float readiness, int cost, boolean affordable) implements CustomPacketPayload {
        public static final Type<Target> TYPE = new Type<>(ISS_MagicFromTheEast.id("shrink_earth_target"));
        public static final StreamCodec<ByteBuf, Target> STREAM_CODEC = new StreamCodec<>() {
            @Override
            public Target decode(ByteBuf buf) {
                int state = buf.readByte();
                Vec3 pos = new Vec3(buf.readDouble(), buf.readDouble(), buf.readDouble());
                boolean hasPos = buf.readBoolean();
                return new Target(state, pos, hasPos, buf.readFloat(), buf.readFloat(), buf.readInt(), buf.readBoolean());
            }

            @Override
            public void encode(ByteBuf buf, Target target) {
                buf.writeByte(target.state());
                buf.writeDouble(target.pos().x);
                buf.writeDouble(target.pos().y);
                buf.writeDouble(target.pos().z);
                buf.writeBoolean(target.hasPos());
                buf.writeFloat(target.distance());
                buf.writeFloat(target.readiness());
                buf.writeInt(target.cost());
                buf.writeBoolean(target.affordable());
            }
        };

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    @SubscribeEvent
    public static void register(RegisterPayloadHandlersEvent event) {
        PayloadRegistrar registrar = event.registrar("1");
        registrar.playToServer(Aim.TYPE, Aim.STREAM_CODEC, ShrinkEarthPackets::handleAim);
        registrar.playToClient(Target.TYPE, Target.STREAM_CODEC, ShrinkEarthPackets::handleTarget);
    }

    private static void handleAim(Aim packet, IPayloadContext context) {
        context.enqueueWork(() -> {
            if (!(context.player() instanceof ServerPlayer player)) {
                return;
            }
            Vec3 dir = new Vec3(packet.x(), packet.y(), packet.z());
            switch (packet.action()) {
                case STEP -> ShrinkEarthAim.onStep(player, dir);
                case CANCEL -> ShrinkEarthAim.onCancel(player);
                default -> ShrinkEarthAim.onAim(player, dir);
            }
        });
    }

    private static void handleTarget(Target packet, IPayloadContext context) {
        // The client class is only reached when this runs, which is on the client.
        context.enqueueWork(() -> ShrinkEarthClientEvents.onTarget(packet));
    }
}
