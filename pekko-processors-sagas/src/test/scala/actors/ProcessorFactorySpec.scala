package actors

import config.StorageConfig
import org.apache.pekko.Done
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.scalatest.concurrent.Eventually
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpecLike
import processors.{AsyncProcessor, TestEventA, TestEventB}
import storage.LocalRecovery

import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters.*

/** Records every finished process; `failures` makes the first n attempts fail. */
class RecordingProcessor(
    finished: ConcurrentLinkedQueue[(String, Int)],
    timedOut: ConcurrentLinkedQueue[Option[String]],
    failures: AtomicInteger = AtomicInteger(0),
    override val timeout: Option[FiniteDuration] = None
) extends AsyncProcessor(List(TestEventA, TestEventB)) {
  override def processAsync()(using ExecutionContext): Future[Option[Done]] =
    (for {
      a <- getEventByType[TestEventA]
      b <- getEventByType[TestEventB]
    } yield (a, b)) match {
      case Some(_) if failures.getAndDecrement() > 0 => Future.failed(new RuntimeException("boom"))
      case Some((a, b))                              =>
        Future {
          finished.add((a.value, b.value))
          Some(Done)
        }
      case None                                      => Future.successful(None)
    }

  override def onTimeout()(using ExecutionContext): Future[Option[Done]] = {
    timedOut.add(getEventByType[TestEventA].map(_.value))
    Future.successful(None)
  }
}

class ProcessorFactorySpec extends ScalaTestWithActorTestKit with AnyWordSpecLike with Matchers with Eventually {

  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = 5.seconds, interval = 50.millis)

  private def recovery() = LocalRecovery(StorageConfig.Local(Files.createTempDirectory("factory-spec").toString))

  "ProcessorManagerActor with a processor factory" should {

    "keep the events of each identifier apart" in {
      val finished = ConcurrentLinkedQueue[(String, Int)]()
      val manager  = spawn(ProcessorManagerActor("factory-1", Some(recovery())))
      manager ! RegisterProcessorFactory(
        "recording",
        List(TestEventA, TestEventB),
        () => RecordingProcessor(finished, ConcurrentLinkedQueue())
      )

      manager ! ProcessEvent(TestEventA("first"), "id-1")
      manager ! ProcessEvent(TestEventA("second"), "id-2")
      manager ! ProcessEvent(TestEventB(2), "id-2")
      manager ! ProcessEvent(TestEventB(1), "id-1")

      eventually {
        finished.asScala.toSet shouldBe Set(("first", 1), ("second", 2))
      }
    }

    "acknowledge an event once it is stored" in {
      val store   = recovery()
      val manager = spawn(ProcessorManagerActor("factory-2", Some(store)))
      manager ! RegisterProcessorFactory(
        "recording",
        List(TestEventA, TestEventB),
        () => RecordingProcessor(ConcurrentLinkedQueue(), ConcurrentLinkedQueue())
      )
      val probe   = createTestProbe[Done]()

      manager ! ProcessEvent(TestEventA("stored"), "id-ack", Some(probe.ref))

      probe.expectMessage(Done)
      store.recover("recording:id-ack") shouldBe List(TestEventA("stored"))
    }

    "acknowledge an event that no processor wants" in {
      val manager = spawn(ProcessorManagerActor("factory-3", Some(recovery())))
      val probe   = createTestProbe[Done]()

      manager ! ProcessEvent(TestEventA("nobody"), "id-none", Some(probe.ref))

      probe.expectMessage(Done)
    }

    "remove the stored events and start over once a process finished" in {
      val finished = ConcurrentLinkedQueue[(String, Int)]()
      val store    = recovery()
      val manager  = spawn(ProcessorManagerActor("factory-4", Some(store)))
      manager ! RegisterProcessorFactory(
        "recording",
        List(TestEventA, TestEventB),
        () => RecordingProcessor(finished, ConcurrentLinkedQueue())
      )

      manager ! ProcessEvent(TestEventA("run-1"), "id-again")
      manager ! ProcessEvent(TestEventB(1), "id-again")
      eventually(finished.asScala.toList shouldBe List(("run-1", 1)))
      eventually(store.doesFileExists("recording:id-again") shouldBe false)

      manager ! ProcessEvent(TestEventA("run-2"), "id-again")
      manager ! ProcessEvent(TestEventB(2), "id-again")
      eventually(finished.asScala.toList shouldBe List(("run-1", 1), ("run-2", 2)))
    }

    "retry a process that failed" in {
      val finished = ConcurrentLinkedQueue[(String, Int)]()
      val failures = AtomicInteger(2)
      val actor    = spawn(
        ProcessingActor(
          "retry",
          RecordingProcessor(finished, ConcurrentLinkedQueue(), failures),
          Some(recovery()),
          None,
          Some(ProcessingSettings(retryBackoff = 50.millis, maxRetries = 3))
        )
      )

      actor ! TestEventA("retried")
      actor ! TestEventB(3)

      eventually(finished.asScala.toList shouldBe List(("retried", 3)))
    }

    "call onTimeout when the remaining events do not arrive in time" in {
      val timedOut = ConcurrentLinkedQueue[Option[String]]()
      val store    = recovery()
      val actor    = spawn(
        ProcessingActor(
          "timeout",
          RecordingProcessor(ConcurrentLinkedQueue(), timedOut, timeout = Some(200.millis)),
          Some(store),
          None
        )
      )
      val probe    = createTestProbe[Done]()

      actor ! ProcessingActor.Deliver(TestEventA("alone"), Some(probe.ref))
      probe.expectMessage(Done)

      eventually(timedOut.asScala.toList shouldBe List(Some("alone")))
      eventually(store.doesFileExists("timeout") shouldBe false)
      probe.expectTerminated(actor)
    }

    "finish a process with events stored before a restart" in {
      val finished = ConcurrentLinkedQueue[(String, Int)]()
      val store    = recovery()
      store.save("recording:id-restart", TestEventA("before-restart"))

      val manager = spawn(ProcessorManagerActor("factory-5", Some(store)))
      manager ! RegisterProcessorFactory(
        "recording",
        List(TestEventA, TestEventB),
        () => RecordingProcessor(finished, ConcurrentLinkedQueue())
      )
      manager ! ProcessEvent(TestEventB(5), "id-restart")

      eventually(finished.asScala.toList shouldBe List(("before-restart", 5)))
    }
  }
}
