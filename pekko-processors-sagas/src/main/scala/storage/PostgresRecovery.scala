package storage

import actors.CborSerializable
import config.StorageConfig
import org.slf4j.LoggerFactory

import java.sql.{Connection, DriverManager, PreparedStatement, SQLException}
import scala.collection.mutable
import scala.util.Using

class PostgresRecovery(config: StorageConfig.Postgres) extends Recovery {
  private val logger = LoggerFactory.getLogger(getClass)

  // The table name is the only value written into SQL text; everything else is a statement parameter.
  require(
    config.table.matches("^[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)?$"),
    s"Postgres recovery table must be a plain identifier, optionally schema-qualified: ${config.table}"
  )
  private val table = config.table

  // Every actor builds its own PostgresRecovery, so they share one connection per database instead of one each.
  private val database = PostgresRecovery.databaseFor(config)

  database.synchronized {
    if (!database.createdTables.contains(table)) {
      createTable()
      database.createdTables += table
    }
  }

  private def createTable(): Unit = {
    val columns = "seq BIGSERIAL PRIMARY KEY, actor_id TEXT NOT NULL, payload BYTEA NOT NULL"
    val index   = s"${table.replace('.', '_')}_actor_id_idx"
    List(
      s"CREATE TABLE IF NOT EXISTS $table ($columns)",
      s"CREATE INDEX IF NOT EXISTS $index ON $table (actor_id, seq)"
    ).foreach { ddl =>
      try {
        Using.resource(database.connection.createStatement())(_.execute(ddl))
      } catch {
        // Processes starting together race on IF NOT EXISTS: the loser gets duplicate_table or unique_violation.
        case e: SQLException if e.getSQLState == "42P07" || e.getSQLState == "23505" =>
          logger.debug(s"[PostgresRecovery] $table was created concurrently: ${e.getMessage}")
      }
    }
  }

  private def withStatement[A](sql: String, actorId: String)(use: PreparedStatement => A): A =
    database.synchronized {
      Using.resource(database.connection.prepareStatement(sql)) { statement =>
        statement.setString(1, actorId)
        use(statement)
      }
    }

  override def recover(actorId: String): List[CborSerializable] = {
    logger.info(s"[PostgresRecovery] Recovering events for actorId: $actorId from table: $table")
    val events = withStatement(s"SELECT payload FROM $table WHERE actor_id = ? ORDER BY seq", actorId) { statement =>
      Using.resource(statement.executeQuery()) { rs =>
        Iterator.continually(rs).takeWhile(_.next()).map(r => EventSerialization.fromBytes(r.getBytes(1))).toList
      }
    }
    if (events.isEmpty) logger.info(s"[PostgresRecovery] No recovery events found for actorId: $actorId")
    else logger.info(s"[PostgresRecovery] Found ${events.size} recovery events for actorId: $actorId")
    events
  }

  override def save(actorId: String, event: CborSerializable): Unit = {
    logger.info(s"[PostgresRecovery] Saving event for actorId: $actorId to table: $table")
    withStatement(s"INSERT INTO $table (actor_id, payload) VALUES (?, ?)", actorId) { statement =>
      statement.setBytes(2, EventSerialization.toBytes(event))
      statement.executeUpdate()
    }
  }

  override def delete(actorId: String): Unit = {
    logger.info(s"[PostgresRecovery] Deleting all recovery events for actorId: $actorId from table: $table")
    withStatement(s"DELETE FROM $table WHERE actor_id = ?", actorId)(_.executeUpdate())
  }

  override def doesFileExists(actorId: String): Boolean =
    withStatement(s"SELECT EXISTS (SELECT 1 FROM $table WHERE actor_id = ?)", actorId) { statement =>
      Using.resource(statement.executeQuery())(rs => rs.next() && rs.getBoolean(1))
    }
}

object PostgresRecovery {
  private val logger = LoggerFactory.getLogger(getClass)

  /** One connection per database for the whole JVM; its users lock on it, and it remembers the tables it created.
    *
    * A connection that has died (server restart, failover, idle drop) is replaced the next time it is used.
    */
  private final class Database(config: StorageConfig.Postgres) {
    val createdTables: mutable.Set[String] = mutable.Set.empty
    private var current: Connection        = open()

    private def open(): Connection = {
      logger.info(s"[PostgresRecovery] Connecting to Postgres at ${config.url}")
      DriverManager.getConnection(config.url, config.user, config.password)
    }

    def connection: Connection = {
      if (current.isClosed || !current.isValid(2)) current = open()
      current
    }
  }

  private val databases = mutable.Map.empty[(String, String, String), Database]

  private def databaseFor(config: StorageConfig.Postgres): Database = synchronized {
    databases.getOrElseUpdate((config.url, config.user, config.password), Database(config))
  }
}
