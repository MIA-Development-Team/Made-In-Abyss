package com.altnoir.mementoinabyss.network;

import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodCachePayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodControlPayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodDebugPayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodReceiptPayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodViewPayload;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;

/** Registers all common network payload codecs in one place. */
public final class MiaNetwork {
    private static final String PROTOCOL_VERSION = "20";

    public static void register(RegisterPayloadHandlersEvent event) {
        var registrar = event.registrar(PROTOCOL_VERSION);
        registrar.playToClient(LodCachePayload.TYPE, LodCachePayload.STREAM_CODEC);
        registrar.playToServer(
                LodCachePayload.Reply.TYPE,
                LodCachePayload.Reply.STREAM_CODEC,
                LodCachePayload.Reply::handle);
        registrar.playToClient(CompassTargetPayload.TYPE, CompassTargetPayload.STREAM_CODEC);
        registrar.playToClient(LodBatchPayload.TYPE, LodBatchPayload.STREAM_CODEC);
        registrar.playToClient(LodDebugPayload.TYPE, LodDebugPayload.STREAM_CODEC);
        registrar.playToClient(RopeSnapshotPayload.TYPE, RopeSnapshotPayload.STREAM_CODEC);
        registrar.playToServer(
                LodViewPayload.TYPE, LodViewPayload.STREAM_CODEC, LodViewPayload::handle);
        registrar.playToServer(
                LodReceiptPayload.TYPE, LodReceiptPayload.STREAM_CODEC, LodReceiptPayload::handle);
        registrar.playToServer(
                LodControlPayload.TYPE, LodControlPayload.STREAM_CODEC, LodControlPayload::handle);
        registrar.playToServer(
                AdjustRopeLengthPayload.TYPE,
                AdjustRopeLengthPayload.STREAM_CODEC,
                AdjustRopeLengthPayload::handle);
        registrar.playToServer(
                RopeNodeGrabPayload.TYPE,
                RopeNodeGrabPayload.STREAM_CODEC,
                RopeNodeGrabPayload::handle);
        registrar.playToServer(
                ActivateWhistleSkillPayload.TYPE,
                ActivateWhistleSkillPayload.STREAM_CODEC,
                ActivateWhistleSkillPayload::handle);
    }

    private MiaNetwork() {}
}
