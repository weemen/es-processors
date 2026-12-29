# Simple Processors for Eventsourcing with Scala
This repository contains helpers to create simple processors designed for event sourcing applications using Scala. 
The processors are designed to be lightweight, flexible, and easy to integrate into existing event sourcing systems.

## Sample usage:
```scala
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem, Props, SpawnProtocol}
import org.apache.pekko.actor.typed.scaladsl.AskPattern.*
import org.apache.pekko.Done
import org.apache.pekko.util.Timeout
import processors.BaseProcessor
import actors.{ProcessorManagerActor, RegisterProcessor, ProcessEvent, CborSerializable}

import java.util.UUID
import scala.concurrent.Await
import scala.concurrent.duration.DurationInt

final case class DomainEventA(myPropertyA: String, myPropertyB: Int) extends CborSerializable
final case class DomainEventB(myPropertyX: String, myPropertyY: Int) extends CborSerializable
final case class DomainEventC(myPropertyC: String, myPropertyD: Int) extends CborSerializable

class SomeProcessorType(listOfEvents: List[Any]) extends BaseProcessor(listOfEvents):

  override def process(): Option[Done] =
    for
      eventA <- getEventByType[DomainEventA]
      eventB <- getEventByType[DomainEventB]
      // Do something with eventA and eventB here
    yield Done

@main
def main(): Unit = {
  val system: ActorSystem[SpawnProtocol.Command] = ActorSystem(SpawnProtocol(), "TaggedActorsTyped")

  val field_to_match_1 = UUID.randomUUID().toString
  val field_to_match_2 = UUID.randomUUID().toString

  val eventA = DomainEventA(field_to_match_1, 1)
  val eventB = DomainEventB(field_to_match_1, 2)
  val eventC = DomainEventC(field_to_match_2, 2)

  val processor = new SomeProcessorType(listOfEvents = List(classOf[DomainEventA], classOf[DomainEventB]))

  implicit val timeout: Timeout = 3.seconds
  implicit val scheduler = system.scheduler



  val managerActorFuture = system.ask[ActorRef[Any]](replyTo =>
    SpawnProtocol.Spawn(ProcessorManagerActor("processorManager"), "processorManager", Props.empty, replyTo)
  )
  val managerActor = Await.result(managerActorFuture, timeout.duration)
  println("Manager actor spawned")
  managerActor ! RegisterProcessor(processor)
  managerActor ! ProcessEvent(eventA, field_to_match_1)
  managerActor ! ProcessEvent(eventB, field_to_match_1) // Use same ID as event
  Thread.sleep(1000) // let the processing actor finish before shutting down
  system.terminate()
}
```
## One processor per identifier
`RegisterProcessor(processor)` shares one processor instance, and so its events, between every identifier. Register a
factory to get a fresh processor per identifier; its actor stops once the process returned `Some(Done)`:

```scala
managerActor ! RegisterProcessorFactory(
  name = "some-process", // the actor is named "some-process-<identifier>"
  listOfEvents = List(classOf[DomainEventA], classOf[DomainEventB]),
  create = () => new SomeProcessorType(List(classOf[DomainEventA], classOf[DomainEventB]))
)
```

## Recovery storage
Every processing actor saves the events it receives and replays them when it restarts. Where they are kept is chosen by
`es-processors-sagas.recovery.strategy.type`: `"local"` (files, the default), `"redis"` or `"postgres"`. Each strategy
reads its own block next to it:

```hocon
es-processors-sagas.recovery.strategy {
  type = "postgres"
  local {
    storage_path = "pekko-processors-sagas/src/main/resources/recovery"
  }
  redis {
    host = localhost
    port = 6379
    username = "es-processors-sagas"
    password = "es-processors-sagas"
  }
  postgres {
    url = "jdbc:postgresql://localhost:5432/es-processors-sagas"
    user = "es-processors-sagas"
    password = "es-processors-sagas"
    table = "recovery_events"
  }
}
```

The Postgres table and its index are created on first use, so there is nothing to set up by hand:

```sql
CREATE TABLE IF NOT EXISTS recovery_events (seq BIGSERIAL PRIMARY KEY, actor_id TEXT NOT NULL, payload BYTEA NOT NULL);
CREATE INDEX IF NOT EXISTS recovery_events_actor_id_idx ON recovery_events (actor_id, seq);
```

All processing actors in one JVM share a single connection per database (`url`, `user`, `password`), so the number
of in-flight processes does not count against the server's `max_connections`. When that connection has died (a server
restart or failover), it is reopened the next time an event is saved or recovered.

`table` may be schema-qualified (`my_schema.recovery_events`, the schema must exist) and must be a plain identifier.
`make postgres-start` and `make redis-build redis-start` run local containers with the credentials above, which the
recovery specs use as well.

## Asynchronous processors
Override `processAsync(): Future[Option[Done]]` instead of `process()` when finishing a process needs I/O. A failed
future is logged and the process is given up.
