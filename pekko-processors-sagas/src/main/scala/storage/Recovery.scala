package storage

import actors.CborSerializable
import com.typesafe.config.Config
import config.StorageConfig

trait Recovery {

  def recover(actorId: String): List[CborSerializable]
  def save(actorId: String, event: CborSerializable): Unit
  def delete(actorId: String): Unit
  def doesFileExists(actorId: String): Boolean
}

object Recovery {

  /** Builds the recovery storage named by `es-processors-sagas.recovery.strategy.type`. */
  def fromConfig(config: Config): Recovery = {
    val strategyConfig = config.getConfig("es-processors-sagas.recovery.strategy")
    strategyConfig.getString("type") match {
      case "local" =>
        LocalRecovery(StorageConfig.Local(strategyConfig.getConfig("local").getString("storage_path")))
      case "redis" =>
        val redisConfig = strategyConfig.getConfig("redis")
        RedisRecovery(
          StorageConfig.Redis(
            username = redisConfig.getString("username"),
            password = redisConfig.getString("password"),
            host = redisConfig.getString("host"),
            port = redisConfig.getInt("port")
          )
        )
      case other   => throw new IllegalArgumentException(s"Recovery strategy '$other' is not supported")
    }
  }
}
