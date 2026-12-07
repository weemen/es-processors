package processors
import actors.CborSerializable
import org.apache.pekko.Done

import scala.collection.mutable.ListBuffer
import scala.concurrent.duration.FiniteDuration
import scala.concurrent.{ExecutionContext, Future}
import scala.reflect.ClassTag
import scala.util.Try

object BaseProcessor:
  /** The simple name of an event or event class, without the trailing `$` of a companion object. */
  def eventName(obj: Any): String =
    val name = obj match {
      case c: Class[_] => c.getSimpleName
      case _           => obj.getClass.getSimpleName
    }
    if (name.endsWith("$")) name.init else name

  /** Whether an event's type is one of `listOfEvents`. */
  def accepts(listOfEvents: List[Any], event: Any): Boolean =
    listOfEvents.map(eventName).contains(eventName(event))

abstract class BaseProcessor(val listOfEvents: List[Any]) extends CborSerializable:
  protected val registeredEvents: ListBuffer[Any] = ListBuffer.empty

  /** Whether this processor wants events of this type at all. */
  def accepts(event: Any): Boolean = BaseProcessor.accepts(listOfEvents, event)

  /** Registers the event if it is wanted and no event of its type is registered yet.
    *
    * @return
    *   true when the event was registered, false when it was ignored (an unwanted type or a duplicate).
    */
  def registerEvent[A](event: A): Boolean =
    val eventName = BaseProcessor.eventName(event)
    if (accepts(event) && !registeredEvents.exists(BaseProcessor.eventName(_) == eventName)) {
      registeredEvents += event
      true
    } else false

  def getEventByType[T](using ct: ClassTag[T]): Option[T] =
    registeredEvents.collectFirst { case e: T => e }

  /** Runs after every event the ProcessingActor receives. Some(Done) means the process is finished. */
  def process(): Option[Done]

  /** The asynchronous form of [[process]], which the ProcessingActor calls. Override it (or extend [[AsyncProcessor]])
    * when finishing the process needs I/O, such as a gRPC call. A failed future is retried by the ProcessingActor, so
    * the work must be safe to repeat.
    */
  def processAsync()(using ExecutionContext): Future[Option[Done]] = Future.fromTry(Try(process()))

  /** How long a process may wait for its remaining events, counted from the moment its actor starts. None waits
    * forever.
    */
  def timeout: Option[FiniteDuration] = None

  /** Runs once when [[timeout]] passes before the process finished. It may finish the process with the events it has.
    * When it completes, successfully or not, the process stops; its stored events are removed unless it failed.
    */
  def onTimeout()(using ExecutionContext): Future[Option[Done]] = Future.successful(None)

/** A processor whose work is asynchronous: implement [[processAsync]] instead of [[process]]. */
abstract class AsyncProcessor(listOfEvents: List[Any]) extends BaseProcessor(listOfEvents):
  final override def process(): Option[Done] = None

  override def processAsync()(using ExecutionContext): Future[Option[Done]]
