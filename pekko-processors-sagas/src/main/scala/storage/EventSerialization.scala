package storage

import actors.CborSerializable

import java.io.{ByteArrayInputStream, ByteArrayOutputStream, ObjectInputStream, ObjectOutputStream}
import scala.util.Using

/** The one format every recovery strategy stores an event in: Java serialization of the event. */
private[storage] object EventSerialization {

  def toBytes(event: CborSerializable): Array[Byte] = {
    val baos = new ByteArrayOutputStream()
    Using.resource(new ObjectOutputStream(baos))(_.writeObject(event))
    baos.toByteArray
  }

  def fromBytes(bytes: Array[Byte]): CborSerializable =
    Using.resource(new ObjectInputStream(new ByteArrayInputStream(bytes))) { in =>
      in.readObject().asInstanceOf[CborSerializable]
    }
}
