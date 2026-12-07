package actors

import org.apache.pekko.Done
import org.apache.pekko.actor.typed.receptionist.{Receptionist, ServiceKey}
import org.apache.pekko.actor.typed.scaladsl.{AbstractBehavior, ActorContext, Behaviors, TimerScheduler}
import org.apache.pekko.actor.typed.{ActorRef, Behavior, PostStop, Signal}
import processors.BaseProcessor
import storage.Recovery

import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success, Try}

/** Retry policy for a failed [[BaseProcessor.processAsync]]: wait `retryBackoff * attempt`, at most `maxRetries` times.
  */
final case class ProcessingSettings(retryBackoff: FiniteDuration = 5.seconds, maxRetries: Int = 5)

object ProcessingSettings:
  def fromConfig(config: com.typesafe.config.Config): ProcessingSettings =
    val c = config.getConfig("es-processors-sagas.processing")
    ProcessingSettings(c.getDuration("retry-backoff").toMillis.millis, c.getInt("max-retries"))

object ProcessingActor {

  /** An event sent by the [[ProcessorManagerActor]]; `replyTo` gets Done once the event is stored. Local only. */
  final case class Deliver(event: Any, replyTo: Option[ActorRef[Done]])

  /** Sent by the manager after the actor reported it finished. */
  case object Stop

  private final case class ProcessCompleted(result: Try[Option[Done]])
  private final case class TimeoutCompleted(result: Try[Option[Done]])
  private case object Retry
  private case object TimeoutReached
  private case object RetryKey
  private case object TimeoutKey

  def apply(actorId: String, processorType: BaseProcessor): Behavior[Any] =
    apply(actorId, processorType, None, None)

  /** @param recovery
    *   storage shared by all actors; built from config when None
    * @param manager
    *   told [[ProcessorManagerActor.ChildFinished]] when the process finishes; without one the actor stops itself
    */
  def apply(
      actorId: String,
      processorType: BaseProcessor,
      recovery: Option[Recovery],
      manager: Option[ActorRef[Any]],
      settings: Option[ProcessingSettings] = None
  ): Behavior[Any] =
    Behaviors.setup[Any] { context =>
      Behaviors.withTimers { timers =>
        val serviceKey = ServiceKey[Any](s"worker-$actorId")
        context.system.receptionist ! Receptionist.Register(serviceKey, context.self)
        val config     = context.system.settings.config
        new ProcessingActor(
          actorId,
          processorType,
          recovery.getOrElse(Recovery.fromConfig(config)),
          manager,
          settings.getOrElse(ProcessingSettings.fromConfig(config)),
          timers
        )(using context)
      }
    }
}

class ProcessingActor(
    actorId: String,
    processorType: BaseProcessor,
    recovery: Recovery,
    manager: Option[ActorRef[Any]],
    settings: ProcessingSettings,
    timers: TimerScheduler[Any]
)(using context: ActorContext[Any])
    extends AbstractBehavior[Any](context) {
  import ProcessingActor.*

  private given ExecutionContext = context.executionContext

  private var inFlight       = false // a processAsync or onTimeout future is running
  private var rerun          = false // an event arrived while processAsync was running
  private var timeoutPending = false // the timeout passed while processAsync was running
  private var attempts       = 0
  private var finished       = false

  context.log.info(s"ProcessorActor for ${processorType.getClass.getSimpleName} started with actorId: $actorId")

  // Events stored before a restart of the service; they are registered without being stored again.
  private val recoveredCount = recovery.recover(actorId).count(event => processorType.registerEvent(event))
  processorType.timeout.foreach(timers.startSingleTimer(TimeoutKey, TimeoutReached, _))
  if (recoveredCount > 0) {
    context.log.info(s"Recovered $recoveredCount events for actorId: $actorId")
    runProcess()
  }

  override def onMessage(msg: Any): Behavior[Any] =
    msg match {
      case Deliver(event, replyTo)  =>
        handleEvent(event)
        replyTo.foreach(_ ! Done)
        this
      case Stop                     => Behaviors.stopped
      case ProcessCompleted(result) => onProcessCompleted(result)
      case Retry                    =>
        runProcess()
        this
      case TimeoutReached           =>
        if (finished) this
        else if (inFlight) {
          timeoutPending = true
          this
        } else runTimeout()
      case TimeoutCompleted(result) =>
        inFlight = false
        result match {
          case Success(outcome) =>
            context.log.info(s"Process $actorId timed out; onTimeout returned $outcome")
            recovery.delete(actorId = actorId)
          case Failure(ex)      =>
            context.log.error(s"Process $actorId timed out and onTimeout failed; its events stay stored", ex)
        }
        finish()
      case event: CborSerializable  =>
        handleEvent(event) // sent directly, without the manager's Deliver
        this
      case _                        =>
        context.log.debug(s"Received message that is not CborSerializable: $msg")
        this
    }

  private def handleEvent(event: Any): Unit =
    if (finished) context.log.debug(s"Process $actorId already finished, ignoring ${event.getClass.getSimpleName}")
    else {
      if (processorType.registerEvent(event)) event match {
        case stored: CborSerializable => recovery.save(actorId = actorId, event = stored)
        case _                        => ()
      }
      runProcess()
    }

  private def runProcess(): Unit =
    if (inFlight) rerun = true
    else {
      inFlight = true
      rerun = false
      context.pipeToSelf(Future.delegate(processorType.processAsync()))(ProcessCompleted(_))
    }

  private def runTimeout(): Behavior[Any] = {
    inFlight = true
    context.pipeToSelf(Future.delegate(processorType.onTimeout()))(TimeoutCompleted(_))
    this
  }

  private def onProcessCompleted(result: Try[Option[Done]]): Behavior[Any] = {
    inFlight = false
    result match {
      case Success(Some(event)) =>
        context.log.info(s"Process $actorId finished: $event")
        recovery.delete(actorId = actorId)
        finish()
      case Success(None)        =>
        attempts = 0
        context.log.debug(s"Process $actorId is not finished yet")
        if (timeoutPending) runTimeout()
        else {
          if (rerun) runProcess()
          this
        }
      case Failure(ex)          =>
        attempts += 1
        if (timeoutPending) runTimeout()
        else if (attempts <= settings.maxRetries) {
          val delay = settings.retryBackoff * attempts
          context.log.warn(
            s"Process $actorId failed (attempt $attempts/${settings.maxRetries}), retrying in $delay",
            ex
          )
          timers.startSingleTimer(RetryKey, Retry, delay)
          this
        } else {
          context.log.error(
            s"Process $actorId failed ${settings.maxRetries + 1} times; giving up, its events stay stored",
            ex
          )
          finish()
        }
    }
  }

  /** Stops processing; with a manager the actor waits for its Stop, so events the manager sent meanwhile are not lost.
    */
  private def finish(): Behavior[Any] = {
    finished = true
    timers.cancelAll()
    manager match {
      case Some(ref) =>
        ref ! ProcessorManagerActor.ChildFinished(actorId, context.self)
        this
      case None      => Behaviors.stopped
    }
  }

  override def onSignal: PartialFunction[Signal, Behavior[Any]] = { case PostStop =>
    context.log.info(s"ProcessorActor with actorId: ${actorId} stopped")
    this
  }
}
