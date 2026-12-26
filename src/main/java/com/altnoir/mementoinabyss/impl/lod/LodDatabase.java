package com.altnoir.mementoinabyss.impl.lod;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload.Section;
import com.google.common.hash.Hashing;
import io.netty.buffer.Unpooled;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.*;
import lombok.Getter;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.block.Block;
import org.jspecify.annotations.Nullable;
import org.sqlite.JDBC;

/** One connection per dimension. Run all statements on io, including transaction boundaries. */
public final class LodDatabase implements AutoCloseable {
    private static final int FORMAT_VERSION = 9;
    private final Deflater deflater = new Deflater(Deflater.BEST_SPEED);
    private final Inflater inflater = new Inflater();
    private final byte[] scratch = new byte[32 * 1024];

    @Getter
    private final ExecutorService io =
            Executors.newSingleThreadExecutor(
                    Thread.ofPlatform().name("MIA LOD cache").daemon().factory());

    private final int minSection, count;
    private final String dimension;
    private final boolean client;
    private Connection db;
    private PreparedStatement select, upsert, delete;
    private int saved;
    @Getter private volatile boolean disabled;

    public LodDatabase(
            Path root,
            String address,
            UUID world,
            RegistryAccess registries,
            String dimension,
            int minY,
            int height,
            boolean client) {
        this.minSection = minY >> 4;
        this.count = height >> 4;
        this.dimension = dimension;
        this.client = client;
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
                                    "CREATE TABLE IF NOT EXISTS sections(pos INTEGER PRIMARY KEY,"
                                        + " size INTEGER NOT NULL, hash INTEGER NOT NULL, data BLOB"
                                        + " NOT NULL, updated INTEGER NOT NULL)");
                            if (client)
                                sql.execute("CREATE INDEX IF NOT EXISTS age ON sections(updated)");
                            else
                                sql.execute(
                                        "CREATE TABLE IF NOT EXISTS dirty(pos INTEGER PRIMARY"
                                                + " KEY)");
                        }
                        select =
                                db.prepareStatement(
                                        "SELECT size,hash,data FROM sections WHERE pos=?");
                        upsert =
                                db.prepareStatement(
                                        "INSERT OR REPLACE INTO sections VALUES"
                                                + " (?,?,?,?,unixepoch())");
                        delete = db.prepareStatement("DELETE FROM sections WHERE pos=?");
                        db.setAutoCommit(false);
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
                        .putUnencodedChars(dimension)
                        .putInt(minSection)
                        .putInt(count);
        for (var state : Block.BLOCK_STATE_REGISTRY)
            hash.putInt(Block.getId(state)).putUnencodedChars(state.toString());
        var biomes = registries.lookupOrThrow(Registries.BIOME);
        for (var biome : biomes)
            hash.putInt(biomes.getId(biome))
                    .putUnencodedChars(String.valueOf(biomes.getKey(biome)));
        return hash.hash().toString();
    }

    public @Nullable Section load(long key) throws SQLException {
        if (disabled) return null;
        try {
            return decode(key);
        } catch (DataFormatException | RuntimeException invalid) {
            // A damaged entry is a miss. Let the producer regenerate it.
            remove(key);
            return null;
        }
    }

    public long[] unfinished() throws SQLException {
        if (disabled) return new long[0];
        var keys = new it.unimi.dsi.fastutil.longs.LongArrayList();
        try (var statement = db.createStatement();
                var rows = statement.executeQuery("SELECT pos FROM dirty")) {
            while (rows.next()) keys.add(rows.getLong(1));
        }
        return keys.toLongArray();
    }

    public void dirty(long[] keys, boolean invalidate) throws SQLException {
        if (disabled || keys.length == 0) return;
        try (var statement =
                db.prepareStatement(
                        invalidate
                                ? "INSERT OR IGNORE INTO dirty VALUES (?)"
                                : "DELETE FROM dirty WHERE pos=?")) {
            for (long key : keys) {
                statement.setLong(1, key);
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private void remove(long key) throws SQLException {
        if (disabled) return;
        delete.setLong(1, key);
        delete.executeUpdate();
    }

    public void put(Section section) throws SQLException {
        if (disabled) return;
        var buf =
                new FriendlyByteBuf(Unpooled.buffer(section.encodedSize(), section.encodedSize()));
        try {
            section.write(buf);
            int size = buf.readableBytes();
            byte[] bytes = new byte[size];
            buf.readBytes(bytes);
            if (size > 256) {
                deflater.reset();
                deflater.setInput(bytes);
                deflater.finish();
                int compressed = deflater.deflate(scratch, 0, size);
                if (deflater.finished() && compressed < size)
                    bytes = Arrays.copyOf(scratch, compressed);
            }
            upsert.setLong(1, section.key());
            upsert.setInt(2, size);
            upsert.setLong(3, section.contentHash());
            upsert.setBytes(4, bytes);
            upsert.executeUpdate();
            saved++;
        } finally {
            buf.release();
        }
    }

    public void commit() throws SQLException {
        if (disabled) return;
        if (client && saved >= 16384) {
            saved = 0;
            try (var sql = db.createStatement()) {
                sql.executeUpdate(
                        "DELETE FROM sections WHERE pos IN (SELECT pos FROM"
                                + " sections ORDER BY updated DESC LIMIT -1 OFFSET"
                                + " 1000000)");
            }
        }
        db.commit();
    }

    private @Nullable Section decode(long key) throws SQLException, DataFormatException {
        select.setLong(1, key);
        try (var row = select.executeQuery()) {
            if (!row.next()) return null;
            int size = row.getInt(1);
            if (size < 1 || size > scratch.length) throw new DataFormatException();
            byte[] bytes = row.getBytes(3);
            if (bytes.length < size) {
                inflater.reset();
                inflater.setInput(bytes);
                if (inflater.inflate(scratch, 0, size) != size || !inflater.finished())
                    throw new DataFormatException();
                bytes = scratch;
            }
            var buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(bytes, 0, size));
            try {
                var section = Section.read(buf);
                if (buf.isReadable()
                        || section.key() != key
                        || !section.validFor(minSection, count)
                        || section.contentHash() != row.getLong(2)) throw new DataFormatException();
                return section;
            } finally {
                buf.release();
            }
        }
    }

    public void disable(Throwable failure) {
        if (!disabled)
            MementoInAbyss.LOGGER.warn("LOD cache unavailable for {}", dimension, failure);
        disabled = true;
        if (db != null)
            try {
                if (!db.isClosed() && !db.getAutoCommit()) db.rollback();
                db.close();
            } catch (SQLException ignored) {
            }
    }

    @Override
    public void close() {
        io.execute(
                () -> {
                    deflater.end();
                    inflater.end();
                    try (var connection = db) {
                        if (delete != null) delete.close();
                        if (select != null) select.close();
                        if (upsert != null) upsert.close();
                    } catch (SQLException failure) {
                        disable(failure);
                    }
                });
        io.shutdown();
        if (!client) io.close();
    }
}
