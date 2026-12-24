package com.altnoir.mementoinabyss.impl.lod.client;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.impl.lod.LodLink;
import com.altnoir.mementoinabyss.impl.lod.LodSection;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload.Section;
import com.altnoir.mementoinabyss.impl.lod.network.LodCachePayload;
import com.altnoir.mementoinabyss.impl.lod.network.LodTransfer;
import com.google.common.hash.Hashing;
import io.netty.buffer.Unpooled;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.*;
import net.minecraft.client.Minecraft;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.neoforged.neoforge.client.network.ClientPacketDistributor;
import org.jspecify.annotations.Nullable;
import org.sqlite.JDBC;

/** One SQLite connection per link. All IO, palette decoding and fingerprinting stay on its worker. */
final class LodCache implements AutoCloseable {
    private static final int FORMAT_VERSION = 1;
    private static final int MAX_BYTES = 4 << 20;
    private static final long[] MISS = new long[0];
    private final ExecutorService io =
            Executors.newSingleThreadExecutor(
                    Thread.ofPlatform().name("MIA LOD cache").daemon().factory());
    private final AtomicInteger writes = new AtomicInteger();
    private final Queue<Read> ready = new ConcurrentLinkedQueue<>();
    private final LodLink link;
    private final int count;
    private Connection db;
    private PreparedStatement select, upsert;
    private int saved, outstanding;
    private volatile boolean closed;
    private boolean disabled;

    private record Read(
            LodCachePayload batch,
            @Nullable LodTransfer transfer,
            List<Section> sections,
            long[] hashes) {}

    private List<long[]> reply = new ArrayList<>();

    LodCache(LodLink link, UUID world, Minecraft client) {
        this.link = link;
        count = link.sourceHeight().height() / 16;
        var server = client.getCurrentServer();
        String address = server == null ? "local" : "remote/" + server.ip;
        var registries = Objects.requireNonNull(client.level).registryAccess();
        Path root = client.gameDirectory.toPath().resolve("cache/mementoinabyss/lod");
        io.execute(
                () -> {
                    try {
                        Files.createDirectories(root);
                        String key = namespace(address, world, registries);
                        db =
                                JDBC.createConnection(
                                        "jdbc:sqlite:" + root.resolve(key + ".db").toAbsolutePath(),
                                        new Properties());
                        try (var sql = db.createStatement()) {
                            sql.execute("PRAGMA journal_mode=WAL");
                            sql.execute("PRAGMA synchronous=NORMAL");
                            sql.execute(
                                    "CREATE TABLE IF NOT EXISTS columns (pos INTEGER PRIMARY KEY,"
                                            + " data BLOB NOT NULL, updated INTEGER NOT NULL)");
                        }
                        select = db.prepareStatement("SELECT data FROM columns WHERE pos=?");
                        upsert =
                                db.prepareStatement(
                                        "INSERT OR REPLACE INTO columns VALUES (?, ?,"
                                                + " unixepoch())");
                    } catch (Exception | LinkageError failure) {
                        disable(failure);
                    }
                });
    }

    // State and biome IDs are numeric on the wire. Never interpret them under a different mapping.
    private String namespace(String address, UUID world, RegistryAccess registries) {
        var hash =
                Hashing.sha256()
                        .newHasher()
                        .putInt(FORMAT_VERSION)
                        .putUnencodedChars(address)
                        .putLong(world.getMostSignificantBits())
                        .putLong(world.getLeastSignificantBits())
                        .putUnencodedChars(link.source().toString())
                        .putInt(link.sourceHeight().minY())
                        .putInt(count);
        for (var state : Block.BLOCK_STATE_REGISTRY)
            hash.putInt(Block.getId(state)).putUnencodedChars(state.toString());
        var biomes = registries.lookupOrThrow(Registries.BIOME);
        for (var biome : biomes)
            hash.putInt(biomes.getId(biome))
                    .putUnencodedChars(String.valueOf(biomes.getKey(biome)));
        return hash.hash().toString();
    }

    void request(LodCachePayload batch) {
        if (outstanding >= 16) return;
        for (var request : batch.requests()) if (request.cells().size() != count) return;
        outstanding++;
        io.execute(
                () -> {
                    for (var request : batch.requests()) {
                        if (closed) return;
                        try {
                            var column = load(request.key());
                            if (column != null) {
                                var result = prepare(batch, request, column);
                                if (result != null) {
                                    ready.add(result);
                                    continue;
                                }
                            }
                        } catch (SQLException failure) {
                            disable(failure);
                        } catch (IOException | RuntimeException invalid) {
                            // Bad rows are misses. A validated full update will replace the row.
                        }
                        ready.add(new Read(batch, null, List.of(), MISS));
                    }
                });
    }

    private @Nullable Read prepare(
            LodCachePayload batch, LodCachePayload.Request request, Section[] column) {
        var cells = new ArrayList<Integer>(Collections.nCopies(count, 0));
        var sections = new ArrayList<Section>();
        var hashes = new long[count];
        for (int y = 0; y < count; y++) {
            int cell = request.cells().get(y);
            Section section = column[y];
            if (cell == 0 || section == null) continue;
            while (section.cellSize() < cell) section = LodSection.coarser(section);
            if (section.cellSize() == cell) hashes[y] = section.contentHash();
            cells.set(y, section.cellSize());
            sections.add(section);
        }
        if (sections.isEmpty()) return null;
        var transfer =
                new LodTransfer(
                        batch.linkId(),
                        link.displayYOffset(),
                        batch.radius(),
                        batch.epoch(),
                        batch.id(),
                        0,
                        1,
                        ChunkPos.getX(request.key()),
                        ChunkPos.getZ(request.key()),
                        link.sourceHeight().minY(),
                        cells,
                        sections.size());
        return new Read(batch, transfer, sections, hashes);
    }

    // The server may use this batch ID as the base of a patch only after publication.
    boolean publish(LodRenderContext context) {
        var read = ready.poll();
        if (read == null) return false;
        var batch = read.batch;
        reply.add(
                read.transfer != null && context.seed(read.transfer, read.sections)
                        ? read.hashes
                        : MISS);
        if (reply.size() == batch.requests().size()) {
            ClientPacketDistributor.sendToServer(
                    new LodCachePayload.Reply(batch.linkId(), batch.epoch(), batch.id(), reply));
            reply = new ArrayList<>();
            outstanding--;
        }
        return true;
    }

    void store(long key, List<Section> updates) {
        if (writes.get() >= 256) return;
        writes.incrementAndGet();
        io.execute(
                () -> {
                    try {
                        if (disabled) return;
                        Section[] column;
                        try {
                            column = load(key);
                        } catch (IOException | RuntimeException invalid) {
                            column = null;
                        }
                        if (column == null) column = new Section[count];
                        for (var update : updates) {
                            int y = update.sectionY();
                            var old = column[y];
                            if (old != null && old.cellSize() < update.cellSize()) {
                                while (old.cellSize() < update.cellSize())
                                    old = LodSection.coarser(old);
                                if (old.contentHash() == update.contentHash()) continue;
                            }
                            column[y] = update;
                        }
                        upsert.setLong(1, key);
                        upsert.setBytes(2, encode(column));
                        upsert.executeUpdate();
                        if (++saved % 1024 == 0) {
                            try (var sql = db.createStatement()) {
                                sql.executeUpdate(
                                        "DELETE FROM columns WHERE pos IN (SELECT pos FROM columns"
                                                + " ORDER BY updated DESC LIMIT -1 OFFSET 65536)");
                            }
                        }
                    } catch (Exception failure) {
                        disable(failure);
                    } finally {
                        writes.decrementAndGet();
                    }
                });
    }

    private @Nullable Section[] load(long key) throws SQLException, IOException {
        if (disabled) return null;
        select.setLong(1, key);
        byte[] compressed;
        try (var result = select.executeQuery()) {
            if (!result.next()) return null;
            compressed = result.getBytes(1);
        }
        try (var input = new InflaterInputStream(new ByteArrayInputStream(compressed))) {
            var data = input.readNBytes(MAX_BYTES + 1);
            if (data.length > MAX_BYTES) throw new IOException("Oversized LOD cache row");
            var buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(data));
            try {
                var cells = LodTransfer.readCells(buf);
                if (cells.size() != count) throw new IOException("Wrong LOD column height");
                var column = new Section[count];
                for (int y = 0; y < count; y++) {
                    if (cells.get(y) == 0) continue;
                    var section = Section.read(buf, cells);
                    if (section.sectionY() != y) throw new IOException("Unexpected section order");
                    column[y] = section;
                }
                if (buf.isReadable()) throw new IOException("Trailing LOD data");
                return column;
            } finally {
                buf.release();
            }
        }
    }

    private byte[] encode(Section[] column) throws IOException {
        var buf = new FriendlyByteBuf(Unpooled.buffer(4096, MAX_BYTES));
        try {
            buf.writeVarInt(count);
            for (var section : column) buf.writeByte(section == null ? 0 : section.cellSize());
            for (var section : column) if (section != null) section.write(buf);
            var bytes = new ByteArrayOutputStream();
            try (var deflater = new Deflater(Deflater.BEST_SPEED);
                    var out = new DeflaterOutputStream(bytes, deflater)) {
                buf.readBytes(out, buf.readableBytes());
            }
            return bytes.toByteArray();
        } finally {
            buf.release();
        }
    }

    private void disable(Throwable failure) {
        if (!disabled)
            MementoInAbyss.LOGGER.warn("LOD cache unavailable for {}", link.id(), failure);
        disabled = true;
    }

    @Override
    public void close() {
        closed = true;
        io.execute(
                () -> {
                    try (var connection = db) {
                        if (select != null) select.close();
                        if (upsert != null) upsert.close();
                    } catch (SQLException failure) {
                        disable(failure);
                    }
                });
        io.shutdown();
    }
}
