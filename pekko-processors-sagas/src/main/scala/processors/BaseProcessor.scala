package processors
import actors.CborSerializable
import org.apache.pekko.Done

import scala.collection.mutable.ListBuffer
import scala.concurrent.{ExecutionContext, Future}
import scala.reflect.ClassTag
import scala.util.Try

abstract class BaseProcessor(val listOfEvents: List[Any]) extends CborSerializable:
  protected val registeredEvents: ListBuffer[Any] = ListBuffer.empty

  private def getClassName(obj: Any): String =
    val name = obj match {
      case c: Class[_] => c.getSimpleName
      case _           => obj.getClass.getSimpleName
    }
    if (name.endsWith("$")) name.init else name

  def registerEvent[A](event: A): Unit =
    val eventName          = event.getClass.getSimpleName
    val requiredEventNames = listOfEvents.map(getClassName)
    if (requiredEventNames.contains(eventName) && !registeredEvents.exists(_.getClass.getSimpleName == eventName)) {
      registeredEvents += event
    }

  def getEventByType[T](using ct: ClassTag[T]): Option[T] =
    registeredEvents.collectFirst { case e: T => e }

  /** Some(Done) once the process is finished. Override this or [[processAsync]]. */
  def process(): Option[Done] = None

  /** Override instead of [[process]] when finishing the process needs I/O, such as a gRPC call. */
  def processAsync()(using ExecutionContext): Future[Option[Done]] = Future.fromTry(Try(process()))
