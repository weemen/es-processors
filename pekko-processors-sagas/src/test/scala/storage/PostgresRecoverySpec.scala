package storage

import actors.CborSerializable
import config.StorageConfig
import org.scalatest.wordspec.AnyWordSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.BeforeAndAfterEach

import java.sql.{Connection, DriverManager}
import scala.compiletime.uninitialized

case class PostgresRecoveryTestEvent(id: Int, name: String) extends CborSerializable

class PostgresRecoverySpec extends AnyWordSpec with Matchers with BeforeAndAfterEach {

  private val postgresConfig: StorageConfig.Postgres = StorageConfig.Postgres(
    url = "jdbc:postgresql://localhost:5432/es-processors-sagas",
    user = "es-processors-sagas",
    password = "es-processors-sagas",
    table = "recovery_events_spec"
  )
  private var recovery: PostgresRecovery             = uninitialized
  private var connection: Connection                 = uninitialized

  private lazy val postgresAvailable: Boolean =
    scala.util
      .Using(new java.net.Socket())(_.connect(new java.net.InetSocketAddress("localhost", 5432), 500))
      .isSuccess

  // Cancels instead of failing without a Postgres; beforeEach runs before this, so it skips its setup then too.
  override def withFixture(test: NoArgTest) =
    if postgresAvailable then super.withFixture(test)
    else org.scalatest.Canceled("Postgres is not reachable on localhost:5432")

  override def beforeEach(): Unit = if postgresAvailable then {
    // Creates the table when it does not exist yet.
    recovery = new PostgresRecovery(postgresConfig)
    connection = DriverManager.getConnection(postgresConfig.url, postgresConfig.user, postgresConfig.password)
    scala.util.Using.resource(connection.createStatement())(_.execute(s"TRUNCATE ${postgresConfig.table}"))
  }

  override def afterEach(): Unit = {
    if (connection != null) {
      connection.close()
    }
  }

  "PostgresRecovery" should {

    "successfully save and recover an event" in {
      val actorId = "actor-1"
      val event   = PostgresRecoveryTestEvent(1, "test-event")

      recovery.save(actorId, event)

      recovery.doesFileExists(actorId) shouldBe true

      val recoveredEvents = recovery.recover(actorId)
      recoveredEvents should have size 1
      recoveredEvents.head shouldBe event
    }

    // More than ten events, so an ordering that sorts ids as text would show.
    "recover events in the order they were saved" in {
      val actorId = "actor-2"
      val events  = (1 to 12).map(i => PostgresRecoveryTestEvent(i, s"event-$i")).toList

      events.foreach(recovery.save(actorId, _))

      recovery.recover(actorId) shouldBe events
    }

    "delete all events of one actor and leave other actors alone" in {
      val actorId = "actor-3"
      val other   = "actor-4"
      val kept    = PostgresRecoveryTestEvent(9, "kept")

      recovery.save(actorId, PostgresRecoveryTestEvent(1, "first"))
      recovery.save(actorId, PostgresRecoveryTestEvent(2, "second"))
      recovery.save(other, kept)

      recovery.doesFileExists(actorId) shouldBe true

      recovery.delete(actorId)

      recovery.doesFileExists(actorId) shouldBe false
      recovery.recover(actorId) shouldBe empty
      recovery.recover(other) shouldBe List(kept)
    }

    "return false for doesFileExists if no events are saved" in {
      recovery.doesFileExists("non-existent-actor") shouldBe false
    }

    "return empty list for recover if no events are saved" in {
      recovery.recover("non-existent-actor") shouldBe empty
    }

    "recover the saved events with a new instance, as after a restart" in {
      val actorId = "actor-5"
      val events  = List(
        PostgresRecoveryTestEvent(1, "first"),
        PostgresRecoveryTestEvent(2, "second"),
        PostgresRecoveryTestEvent(3, "third")
      )

      events.foreach(recovery.save(actorId, _))

      new PostgresRecovery(postgresConfig).recover(actorId) shouldBe events
    }

    "share one connection between instances, as every actor builds its own" in {
      def connections(): Int =
        scala.util.Using.resource(connection.createStatement()) { statement =>
          scala.util.Using.resource(
            statement.executeQuery("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database()")
          ) { rs =>
            rs.next()
            rs.getInt(1)
          }
        }

      val before = connections()
      (1 to 20).foreach(i =>
        new PostgresRecovery(postgresConfig).save(s"actor-many-$i", PostgresRecoveryTestEvent(i, "x"))
      )

      connections() shouldBe before
    }

    "reconnect when the shared connection was ended by the server" in {
      val actorId = "actor-reconnect"
      val event   = PostgresRecoveryTestEvent(1, "after-reconnect")

      scala.util.Using.resource(connection.createStatement())(
        _.execute(
          "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = current_database() AND pid <> pg_backend_pid()"
        )
      )

      val recovery = new PostgresRecovery(postgresConfig)
      recovery.save(actorId, event)
      recovery.recover(actorId) shouldBe List(event)
    }

    "reject a table name that is not a plain identifier" in {
      an[IllegalArgumentException] should be thrownBy new PostgresRecovery(postgresConfig.copy(table = "bad;name"))
    }
  }
}
