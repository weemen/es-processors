package actors

import org.apache.pekko.Done
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.scalatest.wordspec.AnyWordSpecLike
import org.scalatest.matchers.should.Matchers
import org.scalatest.concurrent.Eventually
import processors.{BaseProcessor, TestEventA, TestEventB}

import java.util.concurrent.ConcurrentLinkedQueue
import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters.*
import org.apache.pekko.actor.typed.{Behavior, SpawnProtocol}
import org.apache.pekko.actor.typed.scaladsl.Behaviors

class DummyProcessor(val name: String, listOfEvents: List[Any]) extends BaseProcessor(listOfEvents) {
  var lastRegisteredEvent: Option[Any]          = None
  override def registerEvent[A](event: A): Unit = {
    lastRegisteredEvent = Some(event)
    super.registerEvent(event)
  }
  override def process(): Option[Done]          = None
  override def toString: String                 = s"MockManagerProcessor($name)"
}

/** Finishes once it has both events, asynchronously. */
class PairProcessor(finished: ConcurrentLinkedQueue[String]) extends BaseProcessor(List(TestEventA, TestEventB)) {
  override def processAsync()(using ExecutionContext): Future[Option[Done]] =
    (for {
      a <- getEventByType[TestEventA]
      b <- getEventByType[TestEventB]
    } yield Future { finished.add(s"${a.value}-${b.value}"); Done }) match {
      case Some(work) => work.map(Some(_))
      case None       => Future.successful(None)
    }
}

class ProcessorManagerActorSpec extends ScalaTestWithActorTestKit with AnyWordSpecLike with Matchers with Eventually {

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = 3.seconds, interval = 100.millis)

  "ProcessorManagerActor" should {

    "register a processor" in {
      val manager   = spawn(ProcessorManagerActor("manager-1"))
      val processor = new DummyProcessor("p1", List(TestEventA))

      manager ! RegisterProcessor(processor)
    }

    "broadcast events to registered processors" in {
      val manager   = spawn(ProcessorManagerActor("manager-2"))
      val processor = new DummyProcessor("p2", List(TestEventA))

      manager ! RegisterProcessor(processor)

      val eventA = TestEventA("test-broadcast")
      manager ! ProcessEvent(eventA, "identifier-1")

      eventually {
        processor.lastRegisteredEvent shouldBe Some(eventA)
      }
    }

    "not broadcast events to processors that don't need them" in {
      val manager   = spawn(ProcessorManagerActor("manager-3"))
      val processor = new DummyProcessor("p3", List(TestEventA))

      manager ! RegisterProcessor(processor)

      val eventB = TestEventB(42)
      manager ! ProcessEvent(eventB, "identifier-2")

      // Give it some time to ensure it wasn't registered
      Thread.sleep(500)
      processor.lastRegisteredEvent shouldBe None
    }

    "handle multiple processors" in {
      val manager    = spawn(Behaviors.setup[Any] { ctx =>
        ctx.log.info("Starting isolated manager for multi-processor test")
        ProcessorManagerActor("manager-4")
      })
      val processor1 = new DummyProcessor("multi-p1", List(TestEventA))
      val processor2 = new DummyProcessor("multi-p2", List(TestEventB))

      manager ! RegisterProcessor(processor1)
      manager ! RegisterProcessor(processor2)

      val eventA = TestEventA("A")
      val eventB = TestEventB(2)

      manager ! ProcessEvent(eventA, "id-A")
      manager ! ProcessEvent(eventB, "id-B")

      eventually {
        processor1.lastRegisteredEvent shouldBe Some(eventA)
        processor2.lastRegisteredEvent shouldBe Some(eventB)
      }
    }

    "give every identifier its own processor when registered as a factory" in {
      val manager  = spawn(ProcessorManagerActor("manager-5"))
      val finished = new ConcurrentLinkedQueue[String]()
      manager ! RegisterProcessorFactory("pair", List(TestEventA, TestEventB), () => new PairProcessor(finished))

      manager ! ProcessEvent(TestEventA("x"), "factory-1")
      manager ! ProcessEvent(TestEventA("y"), "factory-2")
      manager ! ProcessEvent(TestEventB(2), "factory-2")
      manager ! ProcessEvent(TestEventB(1), "factory-1")

      eventually {
        finished.asScala.toSet shouldBe Set("x-1", "y-2")
      }
    }
  }
}
