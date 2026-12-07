package storage

import actors.CborSerializable
import config.StorageConfig
import org.slf4j.LoggerFactory
import redis.clients.jedis.{DefaultJedisClientConfig, HostAndPort, JedisPooled}

import java.io.*
import java.util.Base64
import scala.jdk.CollectionConverters.*

/** Keeps the events of each actor in one Redis list, `recovery:<actorId>`, in arrival order.
  *
  * One instance is meant to be shared by all ProcessingActors: it holds a connection pool, which is thread-safe.
  */
class RedisRecovery(config: StorageConfig.Redis) extends Recovery {
  private val logger = LoggerFactory.getLogger(getClass)

  private val jedis: JedisPooled = {
    logger.info(s"[RedisRecovery] Connecting to Redis at ${config.host}:${config.port}")
    val clientConfig = DefaultJedisClientConfig.builder()
    if (config.password.nonEmpty) {
      clientConfig.password(config.password)
      if (config.username.nonEmpty && config.username != "default") clientConfig.user(config.username)
    }
    new JedisPooled(new HostAndPort(config.host, config.port), clientConfig.build())
  }

  private def key(actorId: String): String = s"recovery:$actorId"

  private def serialize(event: CborSerializable): String = {
    val baos = new ByteArrayOutputStream()
    val oos  = new ObjectOutputStream(baos)
    oos.writeObject(event)
    oos.close()
    Base64.getEncoder.encodeToString(baos.toByteArray)
  }

  private def deserialize(base64: String): CborSerializable = {
    val data = Base64.getDecoder.decode(base64)
    val ois  = new ObjectInputStream(new ByteArrayInputStream(data))
    val obj  = ois.readObject().asInstanceOf[CborSerializable]
    ois.close()
    obj
  }

  override def recover(actorId: String): List[CborSerializable] = {
    val events = jedis.lrange(key(actorId), 0, -1).asScala.toList.map(deserialize)
    logger.info(s"[RedisRecovery] Recovered ${events.size} events for actorId: $actorId")
    events
  }

  override def save(actorId: String, event: CborSerializable): Unit = {
    logger.debug(s"[RedisRecovery] Saving event for actorId: $actorId")
    jedis.rpush(key(actorId), serialize(event))
  }

  override def delete(actorId: String): Unit = {
    logger.debug(s"[RedisRecovery] Deleting recovery events for actorId: $actorId")
    jedis.del(key(actorId))
  }

  override def doesFileExists(actorId: String): Boolean = jedis.exists(key(actorId))
}
