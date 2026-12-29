package actors

import com.typesafe.config.ConfigFactory
import config.StorageConfig
import org.apache.pekko.actor.typed.{Behavior, PostStop, PreRestart, Signal}
import org.apache.pekko.actor.typed.receptionist.{Receptionist, ServiceKey}
import org.apache.pekko.actor.typed.scaladsl.{AbstractBehavior, ActorContext, Behaviors}
import processors.BaseProcessor
import storage.{LocalRecovery, PostgresRecovery, RedisRecovery, Recovery}

import scala.concurrent.ExecutionContext
import scala.util.{Failure, Success, Try}

object ProcessingActor {
  private final case class Processed(result: Try[Option[Any]])

  def apply(actorId: String, processorType: BaseProcessor): Behavior[Any] =
    Behaviors.setup[Any] { context =>
      val serviceKey = ServiceKey[Any](s"worker-$actorId")
      context.system.receptionist ! Receptionist.Register(serviceKey, context.self)

      // the config needs to be here.
      val config   = ConfigFactory.load()
      val strategy = config.getConfig("es-processors-sagas.recovery.strategy").getString("type")

      val recovery = strategy match {
        case "local"    =>
          LocalRecovery(
            StorageConfig.Local(
              config.getConfig("es-processors-sagas.recovery.strategy.local").getString("storage_path")
            )
          )
        case "redis"    =>
          val redisConfig = config.getConfig("es-processors-sagas.recovery.strategy.redis")
          RedisRecovery(
            StorageConfig.Redis(
              username = redisConfig.getString("username"),
              password = redisConfig.getString("password"),
              host = redisConfig.getString("host"),
              port = redisConfig.getInt("port")
            )
          )
        case "postgres" =>
          val postgresConfig = config.getConfig("es-processors-sagas.recovery.strategy.postgres")
          PostgresRecovery(
            StorageConfig.Postgres(
              url = postgresConfig.getString("url"),
              user = postgresConfig.getString("user"),
              password = postgresConfig.getString("password"),
              table = postgresConfig.getString("table")
            )
          )
        case _          => throw new Exception("Strategy not supported")
      }
      new ProcessingActor(actorId, processorType, recovery: Recovery)(using context)
    }
}

class ProcessingActor(actorId: String, processorType: BaseProcessor, recovery: Recovery)(using
    context: ActorContext[Any]
) extends AbstractBehavior[Any](context) {
  context.log.info(s"ProcessorActor for ${processorType.getClass.getSimpleName} (re)started with actorId: $actorId")

  private given ExecutionContext = context.executionContext
  private var processing         = false
  private var rerun              = false // an event arrived while processing

  private def startProcessing(): Unit = {
    processing = true
    rerun = false
    context.pipeToSelf(processorType.processAsync())(ProcessingActor.Processed(_))
  }

  override def onMessage(msg: Any): Behavior[Any] = {
    msg match {
      case event: CborSerializable                         =>
        recovery.save(actorId = actorId, event = event)
        processorType.registerEvent(msg)
        if (processing) rerun = true else startProcessing()
        this
      case ProcessingActor.Processed(Success(None))        =>
        context.log.info(s"No event yielded")
        if (rerun) startProcessing() else processing = false
        this
      case ProcessingActor.Processed(Success(Some(event))) =>
        context.log.info(s"Yielded event: $event")
        recovery.delete(actorId = actorId)
        Behaviors.stopped
      case ProcessingActor.Processed(Failure(ex))          =>
        context.log.error(s"Processing failed for actorId: $actorId, giving up", ex)
        recovery.delete(actorId = actorId)
        Behaviors.stopped
      case _                                               =>
        context.log.debug(s"Received message that is not CborSerializable: $msg")
        this
    }
  }

  override def onSignal: PartialFunction[Signal, Behavior[Any]] = {
    case PostStop   =>
      context.log.info(s"ProcessorActor with actorId: ${actorId} stopped")
      this
    case PreRestart =>
      // reload events from recovery storage
      recovery.recover(actorId = actorId).foreach(event => onMessage(event))
      context.log.info(s"ProcessorActor with actorId: ${actorId} is about to restart")
      this
  }
}
