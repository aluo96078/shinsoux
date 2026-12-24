package dev.shinsou.kmp.sync.v3

import app.cash.sqldelight.Query
import app.cash.sqldelight.driver.jdbc.JdbcDriver
import java.sql.Connection
import java.sql.DriverManager
import java.util.Properties

/**
 * File-backed SQLite driver for the sync tests, set up as the desktop app's driver is
 * (composeApp's DesktopSqliteDriver): one connection per thread, every transaction started with
 * `BEGIN IMMEDIATE`, and a long busy timeout.
 *
 * A test device writes from more than one thread (the test itself, the dirty observer, background
 * cycles). With SQLDelight's plain `JdbcSqliteDriver`, a deferred transaction that read and then
 * writes after another connection wrote fails at once with SQLITE_BUSY, which no busy timeout
 * helps, so tests failed now and then for a reason the app does not have.
 *
 * Unlike the app's, nothing waits for the disk and the rollback journal stays in memory: the file is thrown away
 * after the test, and a "crash" in these tests stops the service, not the machine. Waiting for the disk at every
 * small write took the suite over an hour on Windows CI.
 */
internal class TestFileSqliteDriver(private val url: String) : JdbcDriver() {
    private val properties = Properties().apply {
        put("busy_timeout", BUSY_TIMEOUT_MILLIS.toString())
        put("foreign_keys", "true")
        put("synchronous", "OFF")
        put("journal_mode", "MEMORY")
    }
    private val connections = ThreadLocal<Connection>()
    private val listeners = linkedMapOf<String, MutableSet<Query.Listener>>()

    /**
     * Makes a write fail, for a test of what a failure half way leaves behind: asked with the text of every
     * statement that changes something, it throws (an I/O error, as a full disk would) when it says so.
     */
    @Volatile var failWrite: ((sql: String) -> Boolean)? = null

    /** Makes a read fail: asked with the text of every query, it throws (an I/O error) when it says so. */
    @Volatile var failRead: ((sql: String) -> Boolean)? = null

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (app.cash.sqldelight.db.SqlCursor) -> app.cash.sqldelight.db.QueryResult<R>,
        parameters: Int,
        binders: (app.cash.sqldelight.db.SqlPreparedStatement.() -> Unit)?,
    ): app.cash.sqldelight.db.QueryResult<R> {
        if (failRead?.invoke(sql) == true) throw java.io.IOException("the disk cannot be read (injected)")
        return super.executeQuery(identifier, sql, mapper, parameters, binders)
    }

    override fun execute(
        identifier: Int?,
        sql: String,
        parameters: Int,
        binders: (app.cash.sqldelight.db.SqlPreparedStatement.() -> Unit)?,
    ): app.cash.sqldelight.db.QueryResult<Long> {
        if (failWrite?.invoke(sql) == true) throw java.io.IOException("the disk is full (injected)")
        return super.execute(identifier, sql, parameters, binders)
    }

    override fun getConnection(): Connection =
        connections.get() ?: DriverManager.getConnection(url, properties).also(connections::set)

    override fun closeConnection(connection: Connection) {
        check(connections.get() == connection) { "Connections must be closed on the thread that opened them" }
        if (transaction == null) {
            connection.close()
            connections.remove()
        }
    }

    override fun Connection.beginTransaction() {
        prepareStatement("BEGIN IMMEDIATE").use { it.execute() }
    }

    override fun Connection.endTransaction() {
        prepareStatement("COMMIT").use { it.execute() }
    }

    override fun Connection.rollbackTransaction() {
        prepareStatement("ROLLBACK").use { it.execute() }
    }

    override fun addListener(vararg queryKeys: String, listener: Query.Listener) {
        synchronized(listeners) { queryKeys.forEach { listeners.getOrPut(it, ::linkedSetOf).add(listener) } }
    }

    override fun removeListener(vararg queryKeys: String, listener: Query.Listener) {
        synchronized(listeners) { queryKeys.forEach { listeners[it]?.remove(listener) } }
    }

    override fun notifyListeners(vararg queryKeys: String) {
        val notify = linkedSetOf<Query.Listener>()
        synchronized(listeners) { queryKeys.forEach { listeners[it]?.let(notify::addAll) } }
        notify.forEach(Query.Listener::queryResultsChanged)
    }

    private companion object {
        const val BUSY_TIMEOUT_MILLIS = 10_000
    }
}
