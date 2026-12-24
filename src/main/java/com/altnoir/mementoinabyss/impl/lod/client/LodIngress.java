package com.altnoir.mementoinabyss.impl.lod.client;

import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodReceiptPayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodTransfer;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** Count- and byte-bounded network mailbox. No Minecraft access or feedback sends on the network thread. */
final class LodIngress {
    private final int capacity;
    private final int byteCapacity, retainedCapacity;
    private final ArrayDeque<Entry> packets = new ArrayDeque<>();
    private final Map<Long, LodTransfer> rejected = new LinkedHashMap<>();
    private int bytes, retainedBytes;
    private long epoch;
    private boolean reset;

    LodIngress(int capacity, int byteCapacity, int retainedCapacity) {
        if (capacity <= 0 || byteCapacity <= 0 || retainedCapacity <= 0)
            throw new IllegalArgumentException("Invalid LOD mailbox capacity");
        this.capacity = capacity;
        this.byteCapacity = byteCapacity;
        this.retainedCapacity = retainedCapacity;
    }

    synchronized boolean begin(long next) {
        if (next < epoch) return false;
        if (next > epoch) {
            packets.clear();
            bytes = retainedBytes = 0;
            rejected.clear();
            epoch = next;
            reset = true;
        }
        return true;
    }

    synchronized void offer(LodBatchPayload payload, boolean local) {
        var transfer = payload.transfer();
        if (!begin(transfer.streamEpoch())) return;
        int size = payload.encodedSize();
        int retained = payload.retainedBytes();
        // Local packets bypass serialization. Keep both packet count and heap bounds.
        if (packets.size() >= capacity
                || (!local && size > byteCapacity - bytes)
                || retained > retainedCapacity - retainedBytes) {
            if (rejected.size() < 64) rejected.put(transfer.transferId(), transfer);
            return; // Server ACK timeout is the safety net if the overflow mailbox also fills.
        }
        packets.addLast(new Entry(payload, size, retained));
        bytes += size;
        retainedBytes += retained;
    }

    synchronized boolean takeReset() {
        boolean value = reset;
        reset = false;
        return value;
    }

    synchronized Poll poll() {
        Entry entry = packets.pollFirst();
        if (entry != null) {
            bytes -= entry.bytes;
            retainedBytes -= entry.retainedBytes;
        }
        Poll result = new Poll(reset, entry == null ? null : entry.payload);
        reset = false;
        return result;
    }

    synchronized @Nullable LodReceiptPayload pollRejected() {
        var iterator = rejected.values().iterator();
        if (!iterator.hasNext()) return null;
        var transfer = iterator.next();
        iterator.remove();
        return LodReceiptPayload.of(transfer, LodReceiptPayload.RESYNC);
    }

    synchronized int size() {
        return packets.size();
    }

    synchronized int bytes() {
        return bytes;
    }

    synchronized int retainedBytes() {
        return retainedBytes;
    }

    synchronized void clear() {
        packets.clear();
        bytes = retainedBytes = 0;
        rejected.clear();
        epoch = 0;
        reset = false;
    }

    private record Entry(LodBatchPayload payload, int bytes, int retainedBytes) {}

    record Poll(boolean reset, @Nullable LodBatchPayload payload) {}
}
