package pwf.xenova.storage;

import pwf.xenova.PowerFly;

import java.io.File;
import java.sql.*;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

public class SQLStorage implements StorageInterface {

    private static final String DB_URL = "jdbc:sqlite:%s";
    private static final String TABLE_NAME = "powerfly_players";

    private static final String CREATE_TABLE =
            "CREATE TABLE IF NOT EXISTS " + TABLE_NAME + " (" +
                    "uuid TEXT PRIMARY KEY," +
                    "name TEXT," +
                    "time INTEGER DEFAULT 0," +
                    "cooldown INTEGER DEFAULT 0" +
                    ");";

    private static final String QUERY_GET_TIME = "SELECT time FROM " + TABLE_NAME + " WHERE uuid = ?;";
    private static final String QUERY_GET_COOLDOWN = "SELECT cooldown FROM " + TABLE_NAME + " WHERE uuid = ?;";
    private static final String QUERY_GET_NAME = "SELECT name FROM " + TABLE_NAME + " WHERE uuid = ?;";
    private static final String QUERY_UPDATE_NAME = "UPDATE " + TABLE_NAME + " SET name = ? WHERE uuid = ?;";
    private static final String QUERY_LOAD_ALL = "SELECT uuid, time FROM " + TABLE_NAME + ";";
    private static final String QUERY_LOAD_ALL_COOLDOWNS =
            "SELECT uuid, cooldown FROM " + TABLE_NAME + " WHERE cooldown > 0 OR cooldown = -1;";
    private static final String QUERY_INSERT_IGNORE =
            "INSERT OR IGNORE INTO " + TABLE_NAME + " (uuid, name, time, cooldown) VALUES (?, ?, ?, 0);";
    private static final String QUERY_DELETE = "DELETE FROM " + TABLE_NAME + " WHERE uuid = ?;";
    private static final String QUERY_SET_TIME =
            "INSERT INTO " + TABLE_NAME + " (uuid, name, time, cooldown) VALUES (?, ?, ?, 0) " +
                    "ON CONFLICT(uuid) DO UPDATE SET name = excluded.name, time = excluded.time;";
    private static final String QUERY_SET_COOLDOWN =
            "INSERT INTO " + TABLE_NAME + " (uuid, name, time, cooldown) VALUES (?, ?, 0, ?) " +
                    "ON CONFLICT(uuid) DO UPDATE SET name = excluded.name, cooldown = excluded.cooldown;";
    private static final String QUERY_ADD_TIME = "UPDATE " + TABLE_NAME + " SET time = time + ? WHERE uuid = ?;";
    private static final String QUERY_DEL_TIME = "UPDATE " + TABLE_NAME + " SET time = MAX(time - ?, 0) WHERE uuid = ?;";
    private static final String QUERY_REMOVE_COOLDOWN = "UPDATE " + TABLE_NAME + " SET cooldown = 0 WHERE uuid = ?;";

    private final PowerFly plugin;
    private final ReentrantLock connectionLock = new ReentrantLock();
    private final ExecutorService dbExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "PowerFly-DB");
        thread.setDaemon(true);
        return thread;
    });

    private final Map<UUID, String> nameCache = new ConcurrentHashMap<>();
    private Connection connection;
    private final AtomicBoolean shutdownStarted = new AtomicBoolean();
    private volatile boolean shuttingDown;
    private volatile boolean closed;

    @FunctionalInterface
    private interface StatementBinder {
        void bind(PreparedStatement statement) throws SQLException;
    }

    @FunctionalInterface
    private interface ResultReader<T> {
        T read(ResultSet resultSet) throws SQLException;
    }

    public SQLStorage(PowerFly plugin) {
        this.plugin = plugin;
        initializeSync();
    }

    private void initializeSync() {
        connectionLock.lock();
        try {
            if (shuttingDown || closed) return;

            Connection newConnection = null;
            try {
                File databaseFile = new File(plugin.getDataFolder(), "database.db");
                newConnection = DriverManager.getConnection(
                        String.format(DB_URL, databaseFile.getAbsolutePath())
                );

                try (Statement statement = newConnection.createStatement()) {
                    statement.execute("PRAGMA journal_mode=WAL;");
                    statement.execute("PRAGMA synchronous=NORMAL;");
                }

                try (Statement statement = newConnection.createStatement()) {
                    statement.execute(CREATE_TABLE);
                } catch (SQLException e) {
                    plugin.getLogger().severe("Failed to create tables: " + e.getMessage());
                }

                connection = newConnection;
                newConnection = null;
                plugin.getLogger().info("Connected to SQL database.");
            } catch (Exception e) {
                if (newConnection != null) {
                    try {
                        newConnection.close();
                    } catch (SQLException closeException) {
                        e.addSuppressed(closeException);
                    }
                }

                connection = null;
                plugin.getLogger().severe("Failed to connect to SQL: " + e.getMessage());
            }
        } finally {
            connectionLock.unlock();
        }
    }

    private Connection getConnection() throws SQLException {
        connectionLock.lock();
        try {
            if (closed) {
                throw new SQLException("SQL storage is closed.");
            }

            if (connection != null && !connection.isClosed()) {
                return connection;
            }

            if (shuttingDown) {
                throw new SQLException("SQL storage is shutting down; reconnect skipped.");
            }

            plugin.getLogger().warning("SQL connection was closed — reconnecting...");
            initializeSync();

            if (closed || connection == null || connection.isClosed()) {
                throw new SQLException("Failed to reconnect to the database.");
            }
            return connection;
        } finally {
            connectionLock.unlock();
        }
    }

    private void asyncUpdate(String operation, String query, StatementBinder binder) {
        try {
            dbExecutor.execute(() -> {
                connectionLock.lock();
                try {
                    try (PreparedStatement statement = getConnection().prepareStatement(query)) {
                        binder.bind(statement);
                        statement.executeUpdate();
                    } catch (Exception e) {
                        if (!shuttingDown) {
                            plugin.getLogger().severe(operation + " failed: " + e.getMessage());
                        }
                    }
                } finally {
                    connectionLock.unlock();
                }
            });
        } catch (RejectedExecutionException e) {
            plugin.getLogger().warning(operation + " skipped because the database executor is closed.");
        }
    }

    private <T> T queryOne(String operation, String query, UUID uuid, ResultReader<T> reader, T fallback) {
        connectionLock.lock();
        try {
            try (PreparedStatement statement = getConnection().prepareStatement(query)) {
                statement.setString(1, uuid.toString());

                try (ResultSet resultSet = statement.executeQuery()) {
                    return resultSet.next() ? reader.read(resultSet) : fallback;
                }
            } catch (SQLException e) {
                plugin.getLogger().severe(operation + " failed: " + e.getMessage());
                return fallback;
            }
        } finally {
            connectionLock.unlock();
        }
    }

    private <T> Map<UUID, T> loadAll(String operation, String query, ResultReader<T> reader) {
        Map<UUID, T> result = new HashMap<>();

        connectionLock.lock();
        try {
            try (Statement statement = getConnection().createStatement();
                 ResultSet resultSet = statement.executeQuery(query)) {
                while (resultSet.next()) {
                    String rawUuid = resultSet.getString("uuid");

                    try {
                        result.put(UUID.fromString(rawUuid), reader.read(resultSet));
                    } catch (IllegalArgumentException e) {
                        plugin.getLogger().warning(
                                "Invalid UUID while loading " + operation + ", skipping: " + rawUuid
                        );
                    }
                }
            } catch (SQLException e) {
                plugin.getLogger().severe("loadAll" + operation + " failed: " + e.getMessage());
            }
        } finally {
            connectionLock.unlock();
        }

        return result;
    }

    public int getFlyTime(UUID uuid) {
        return queryOne("getFlyTime for " + uuid, QUERY_GET_TIME, uuid,
                resultSet -> resultSet.getInt("time"), 0);
    }

    public void setFlyTime(UUID uuid, int time) {
        asyncUpdate("setFlyTime for " + uuid, QUERY_SET_TIME, statement -> {
            statement.setString(1, uuid.toString());
            statement.setString(2, getPlayerName(uuid));
            statement.setInt(3, time);
        });
    }

    public void addFlyTime(UUID uuid, int seconds) {
        if (seconds == -1) {
            setFlyTime(uuid, -1);
            return;
        }

        asyncUpdate("addFlyTime for " + uuid, QUERY_ADD_TIME, statement -> {
            statement.setInt(1, seconds);
            statement.setString(2, uuid.toString());
        });
    }

    public void delFlyTime(UUID uuid, int seconds) {
        asyncUpdate("delFlyTime for " + uuid, QUERY_DEL_TIME, statement -> {
            statement.setInt(1, seconds);
            statement.setString(2, uuid.toString());
        });
    }

    public long getCooldown(UUID uuid) {
        return queryOne("getCooldown for " + uuid, QUERY_GET_COOLDOWN, uuid,
                resultSet -> resultSet.getLong("cooldown"), 0L);
    }

    public void setCooldown(UUID uuid, long cooldownUntil) {
        asyncUpdate("setCooldown for " + uuid, QUERY_SET_COOLDOWN, statement -> {
            statement.setString(1, uuid.toString());
            statement.setString(2, getPlayerName(uuid));
            statement.setLong(3, cooldownUntil);
        });
    }

    public void removeCooldown(UUID uuid) {
        asyncUpdate("removeCooldown for " + uuid, QUERY_REMOVE_COOLDOWN, statement ->
                statement.setString(1, uuid.toString()));
    }

    public void updatePlayerName(UUID uuid, String name) {
        nameCache.put(uuid, name);
        asyncUpdate("updatePlayerName for " + uuid, QUERY_UPDATE_NAME, statement -> {
            statement.setString(1, name);
            statement.setString(2, uuid.toString());
        });
    }

    public void createPlayerIfNotExists(UUID uuid, String name, int flyTime) {
        nameCache.put(uuid, name);
        asyncUpdate("createPlayerIfNotExists for " + uuid, QUERY_INSERT_IGNORE, statement -> {
            statement.setString(1, uuid.toString());
            statement.setString(2, name);
            statement.setInt(3, flyTime);
        });
    }

    public void removePlayer(UUID uuid) {
        nameCache.remove(uuid);
        asyncUpdate("removePlayer for " + uuid, QUERY_DELETE, statement ->
                statement.setString(1, uuid.toString()));
    }

    public Map<UUID, Integer> loadAllFlyTimes() {
        return loadAll("FlyTimes", QUERY_LOAD_ALL, resultSet -> resultSet.getInt("time"));
    }

    public Map<UUID, Long> loadAllCooldowns() {
        return loadAll("Cooldowns", QUERY_LOAD_ALL_COOLDOWNS, resultSet -> resultSet.getLong("cooldown"));
    }

    public void close() {
        if (!shutdownStarted.compareAndSet(false, true)) return;

        shuttingDown = true;
        dbExecutor.shutdown();

        boolean interrupted = false;
        boolean terminated = false;

        try {
            terminated = dbExecutor.awaitTermination(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            interrupted = true;
        }

        if (!terminated) {
            int pendingTasks = dbExecutor.shutdownNow().size();
            plugin.getLogger().warning(
                    "DB executor did not finish in time — interrupted it and cancelled " +
                            pendingTasks + " pending operation(s)."
            );

            try {
                if (!dbExecutor.awaitTermination(1, TimeUnit.SECONDS)) {
                    plugin.getLogger().warning(
                            "DB executor is still running after interruption; " +
                                    "connection cleanup will wait for the active operation."
                    );
                }
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }

        boolean lockAcquired = false;
        try {
            lockAcquired = connectionLock.tryLock(1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            interrupted = true;
        }

        if (lockAcquired) {
            try {
                closeConnectionLocked();
            } finally {
                connectionLock.unlock();
            }
        } else {
            plugin.getLogger().warning(
                    "A database operation is still using the connection. " +
                            "SQL connection cleanup will run when it releases the lock."
            );
            closeConnectionWhenAvailable();
        }

        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void closeConnectionWhenAvailable() {
        Thread cleanupThread = new Thread(() -> {
            connectionLock.lock();
            try {
                closeConnectionLocked();
            } finally {
                connectionLock.unlock();
            }
        }, "PowerFly-DB-Cleanup");

        cleanupThread.setDaemon(true);
        cleanupThread.start();
    }

    private void closeConnectionLocked() {
        closed = true;
        nameCache.clear();

        try {
            if (connection != null && !connection.isClosed()) {
                connection.close();
                plugin.getLogger().info("SQL connection closed.");
            }
        } catch (SQLException e) {
            plugin.getLogger().severe("Failed to close SQL connection: " + e.getMessage());
        }
    }

    private String getPlayerName(UUID uuid) {
        String cached = nameCache.get(uuid);
        if (cached != null) {
            return cached;
        }

        connectionLock.lock();
        try {
            cached = nameCache.get(uuid);
            if (cached != null) {
                return cached;
            }

            try (PreparedStatement statement = getConnection().prepareStatement(QUERY_GET_NAME)) {
                statement.setString(1, uuid.toString());

                try (ResultSet resultSet = statement.executeQuery()) {
                    if (resultSet.next()) {
                        String name = resultSet.getString("name");
                        if (name != null) {
                            nameCache.put(uuid, name);
                            return name;
                        }
                    }
                }
            } catch (SQLException e) {
                plugin.getLogger().warning("getPlayerName failed for " + uuid + ": " + e.getMessage());
            }
        } finally {
            connectionLock.unlock();
        }

        return "Unknown";
    }
}
