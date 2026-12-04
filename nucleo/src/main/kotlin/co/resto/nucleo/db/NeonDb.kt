package co.resto.nucleo.db

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.sql.Database
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import javax.sql.DataSource

data class ParsedJdbcUrl(
    val jdbcUrl: String,
    val username: String?,
    val password: String?
)

object NeonDb {
    private val log = LoggerFactory.getLogger(NeonDb::class.java)

    /**
     * Adapta cadenas de conexión estilo Neon (postgres:// o postgresql://) a JDBC PostgreSQL
     * con sslmode=require y soporte para H2/JDBC directo en pruebas locales.
     */
    fun parseDatabaseUrl(rawUrl: String): ParsedJdbcUrl {
        val trimmed = rawUrl.trim()
        if (trimmed.startsWith("jdbc:")) {
            return ParsedJdbcUrl(
                jdbcUrl = trimmed,
                username = System.getenv("DB_USER"),
                password = System.getenv("DB_PASSWORD")
            )
        }
        // Convierte alias antiguo postgres:// a postgresql://
        val normalized = if (trimmed.startsWith("postgres://")) {
            "postgresql://" + trimmed.removePrefix("postgres://")
        } else {
            trimmed
        }
        val uri = URI(normalized)
        val userInfo = uri.userInfo?.split(":", limit = 2)
        val user = userInfo?.getOrNull(0)?.let { URLDecoder.decode(it, StandardCharsets.UTF_8) }
        val pass = userInfo?.getOrNull(1)?.let { URLDecoder.decode(it, StandardCharsets.UTF_8) }

        val host = uri.host ?: error("Host inválido en RC_DATABASE_URL")
        val port = if (uri.port > 0) ":${uri.port}" else ""
        val path = uri.rawPath.ifBlank { "/neondb" }
        val query = uri.rawQuery
        val finalQuery = when {
            query.isNullOrBlank() -> "sslmode=require"
            !query.contains("sslmode=") -> "$query&sslmode=require"
            else -> query
        }
        return ParsedJdbcUrl(
            jdbcUrl = "jdbc:postgresql://$host$port$path?$finalQuery",
            username = user,
            password = pass
        )
    }

    fun init(
        migrationLocation: String,
        databaseUrlOverride: String? = null,
        seedBlock: (() -> Unit)? = null
    ): DataSource {
        val rawUrl = databaseUrlOverride
            ?: System.getenv("RC_DATABASE_URL")?.takeIf { it.isNotBlank() }
            ?: System.getenv("DB_URL")?.takeIf { it.isNotBlank() }
            ?: error("Falta la variable RC_DATABASE_URL (cadena de conexión de Neon)")

        val parsed = parseDatabaseUrl(rawUrl)
        val cfg = HikariConfig().apply {
            jdbcUrl = parsed.jdbcUrl
            parsed.username?.let { username = it }
            parsed.password?.let { password = it }
            maximumPoolSize = 5
            minimumIdle = 1
            connectionTimeout = 10_000
            validationTimeout = 3_000
            keepaliveTime = 60_000
            maxLifetime = 240_000
            connectionTestQuery = "SELECT 1"
        }
        val ds = HikariDataSource(cfg)

        // Reintento breve para tolerar el despertar en frío (cold start) de Neon
        var lastErr: Throwable? = null
        for (intento in 1..3) {
            try {
                Flyway.configure()
                    .dataSource(ds)
                    .locations(migrationLocation)
                    .load()
                    .migrate()
                lastErr = null
                break
            } catch (e: Throwable) {
                lastErr = e
                log.warn("Intento $intento de migración Flyway falló (esperando despertar de BD): ${e.message}")
                Thread.sleep(1500L * intento)
            }
        }
        if (lastErr != null) {
            log.error("No se pudieron aplicar las migraciones Flyway al inicio", lastErr)
            throw lastErr
        }

        Database.connect(ds)
        if (System.getenv("SEED_DEMO") == "true") {
            seedBlock?.invoke()
        }
        return ds
    }

    /** Verifica conectividad real con SELECT 1 para la sonda /health/ready (devuelve false -> HTTP 503 si falla). */
    fun isReady(dataSource: DataSource?): Boolean {
        if (dataSource == null) return false
        return try {
            dataSource.connection.use { conn ->
                conn.createStatement().use { st ->
                    st.queryTimeout = 3
                    st.execute("SELECT 1")
                }
            }
            true
        } catch (e: Exception) {
            log.warn("Sonda de salud BD falló: ${e.message}")
            false
        }
    }
}
