package actors

import org.apache.pekko.Done
import org.apache.pekko.actor.typed.receptionist.{Receptionist, ServiceKey}
import org.apache.pekko.actor.typed.scaladsl.AskPattern.*
import org.apache.pekko.actor.typed.scaladsl.{AbstractBehavior, ActorContext, Behaviors}
import org.apache.pekko.actor.typed.{ActorRef, ActorSystem, Behavior, PostStop, Signal}
import org.apache.pekko.util.Timeout
import processors.BaseProcessor
import storage.Recovery

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import scala.collection.mutable
import scala.concurrent.Await
import scala.concurrent.duration.*

trait CborSerializable

/** Registers one processor instance that is shared by every identifier.
  *
  * @deprecated
  *   the instance keeps the events of all identifiers together; use [[RegisterProcessorFactory]].
  */
final case class RegisterProcessor(processor: BaseProcessor) extends CborSerializable

/** Registers a processor type: `create` builds a fresh instance for every identifier. Local only.
  *
  * @param name
  *   unique per manager; it is part of the actor and recovery ids, so keep it stable between deployments
  */
final case class RegisterProcessorFactory(name: String, listOfEvents: List[Any], create: () => BaseProcessor)

/** Routes `event` to the processes of `identifier`. With a `replyTo`, Done is sent once every process stored it. */
final case class ProcessEvent[A](event: A, identifier: String, replyTo: Option[ActorRef[Done]] = None)
    extends CborSerializable

object ProcessorManagerActor {

  /** Sent by a ProcessingActor whose process finished. */
  final case class ChildFinished(actorId: String, ref: ActorRef[Any])

  private final case class ChildTerminated(actorId: String, ref: ActorRef[Any])

  private enum Registration:
    case Shared(processor: BaseProcessor)
    case Factory(name: String, listOfEvents: List[Any], create: () => BaseProcessor)

    def accepts(event: Any): Boolean = this match
      case Shared(processor)           => processor.accepts(event)
      case Factory(_, listOfEvents, _) => BaseProcessor.accepts(listOfEvents, event)

    def label: String = this match
      case Shared(processor)   => processor.getClass.getSimpleName
      case Factory(name, _, _) => name

  /** @param recovery
    *   storage shared by all ProcessingActors; built from config when None
    */
  def apply(actorId: String, recovery: Option[Recovery] = None): Behavior[Any] =
    Behaviors.setup[Any] { context =>
      val serviceKey = ServiceKey[Any](s"manager-$actorId")
      context.system.receptionist ! Receptionist.Register(serviceKey, context.self)
      val config     = context.system.settings.config
      new ProcessorManagerActor(
        actorId,
        recovery.getOrElse(Recovery.fromConfig(config)),
        ProcessingSettings.fromConfig(config)
      )(using context)
    }
}

class ProcessorManagerActor(actorId: String, recovery: Recovery, settings: ProcessingSettings)(using
    context: ActorContext[Any]
) extends AbstractBehavior[Any](context) {
  import ProcessorManagerActor.*

  implicit val timeout: Timeout                                  = 3.seconds
  implicit val scheduler: org.apache.pekko.actor.typed.Scheduler = context.system.scheduler

  private val registrations = mutable.ListBuffer.empty[Registration]
  private val children      = mutable.Map.empty[String, ActorRef[Any]] // process actorId -> its actor
  private var spawnCounter  = 0L

  override def onMessage(msg: Any): Behavior[Any] = {
    msg match {
      case RegisterProcessor(processor)                         =>
        context.log.info(s"[ProcessorManagerActor] Registering processor: ${processor.getClass.getSimpleName}")
        registrations += Registration.Shared(processor)
      case RegisterProcessorFactory(name, listOfEvents, create) =>
        context.log.info(s"[ProcessorManagerActor] Registering processor factory: $name")
        registrations += Registration.Factory(name, listOfEvents, create)
      case ProcessEvent(event, identifier, replyTo)             =>
        broadcastEvent(event, identifier, replyTo)
      case ChildFinished(processId, ref)                        =>
        if (children.get(processId).contains(ref)) children.remove(processId)
        ref ! ProcessingActor.Stop
      case ChildTerminated(processId, ref)                      =>
        if (children.get(processId).contains(ref)) children.remove(processId)
      case _                                                    =>
        context.log.info(s"[ProcessorManagerActor] I cannot handler this message: ${msg.toString}")
    }
    this
  }

  override def onSignal: PartialFunction[Signal, Behavior[Any]] = { case PostStop =>
    context.log.info(s"ProcessorManagerActor with actorId: ${actorId} stopped")
    this
  }

  private def broadcastEvent(event: Any, identifier: String, replyTo: Option[ActorRef[Done]]): Unit = {
    val targets = registrations.filter(_.accepts(event)).toList
    if (targets.isEmpty) {
      context.log.info(s"Event ${event.getClass.getSimpleName} is not wanted by any registered processor")
      replyTo.foreach(_ ! Done)
    } else {
      val ack = replyTo.map(ackAfter(targets.size, _))
      targets.foreach { registration =>
        processActor(registration, identifier) match {
          case Left(remote) =>
            remote ! event // a ProcessingActor on another node: it cannot acknowledge
            ack.foreach(_ ! Done)
          case Right(local) =>
            local ! ProcessingActor.Deliver(event, ack)
        }
      }
    }
  }

  /** Replies Done to `replyTo` once `count` Dones arrived. */
  private def ackAfter(count: Int, replyTo: ActorRef[Done]): ActorRef[Done] =
    if (count == 1) replyTo
    else
      context.spawnAnonymous(Behaviors.setup[Done] { _ =>
        var remaining = count
        Behaviors.receiveMessage { _ =>
          remaining -= 1
          if (remaining == 0) {
            replyTo ! Done
            Behaviors.stopped
          } else Behaviors.same
        }
      })

  /** The actor of one process: Right for a local child (existing or new), Left for one found on another node. */
  private def processActor(registration: Registration, identifier: String): Either[ActorRef[Any], ActorRef[Any]] =
    registration match {
      case Registration.Shared(processor)        =>
        children.get(identifier) match {
          case Some(ref) => Right(ref)
          case None      =>
            getActorByActorId(context.system, identifier) match {
              case Some(remote) => Left(remote)
              case None         => Right(spawnProcess(identifier, processor))
            }
        }
      case Registration.Factory(name, _, create) =>
        val processId = s"$name:$identifier"
        Right(children.getOrElse(processId, spawnProcess(processId, create())))
    }

  private def spawnProcess(processId: String, processor: BaseProcessor): ActorRef[Any] = {
    context.log.info(s"Actor with ID: $processId not found, spawning new one.")
    spawnCounter += 1
    // Names stay unique: a finished actor may still be stopping when the next event of its id arrives.
    val name = s"${URLEncoder.encode(processId, StandardCharsets.UTF_8)}-$spawnCounter"
    val ref  = context.spawn(
      ProcessingActor(processId, processor, Some(recovery), Some(context.self), Some(settings)),
      name
    )
    context.watchWith(ref, ChildTerminated(processId, ref))
    children.update(processId, ref)
    ref
  }

  /** Finds a ProcessingActor registered under `worker-<actorId>`, possibly on another cluster node. Blocks the manager
    * for up to the ask timeout; only shared processors ([[RegisterProcessor]]) use it.
    */
  def getActorByActorId(system: ActorSystem[?], actorId: String)(implicit
      timeout: Timeout,
      scheduler: org.apache.pekko.actor.typed.Scheduler
  ): Option[ActorRef[Any]] = {
    val serviceKey = ServiceKey[Any](s"worker-$actorId")
    val future     = system.receptionist.ask[Receptionist.Listing](replyTo => Receptionist.Find(serviceKey, replyTo))
    val listing    = Await.result(future, timeout.duration)
    listing.serviceInstances(serviceKey).headOption
  }
}
