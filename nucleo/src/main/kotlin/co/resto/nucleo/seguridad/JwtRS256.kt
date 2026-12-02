package co.resto.nucleo.seguridad

import at.favre.lib.crypto.bcrypt.BCrypt
import co.resto.nucleo.dominio.ProhibidoException
import co.resto.nucleo.dominio.Rol
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.auth.jwt.*
import java.security.KeyFactory
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.util.Base64
import java.util.Date

const val EMISOR = "restocontrol"

object RsaKeys {
    fun audiencia(): String = System.getenv("RC_JWT_AUDIENCE")?.takeIf { it.isNotBlank() } ?: "restocontrol-api"

    fun parsePublicKey(pem: String): RSAPublicKey {
        val clean = pem.replace("\\n", "\n")
            .replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("-----END PUBLIC KEY-----", "")
            .replace("\\s".toRegex(), "")
        val bytes = Base64.getDecoder().decode(clean)
        return KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(bytes)) as RSAPublicKey
    }

    fun parsePrivateKey(pem: String): RSAPrivateKey {
        val clean = pem.replace("\\n", "\n")
            .replace("-----BEGIN PRIVATE KEY-----", "")
            .replace("-----END PRIVATE KEY-----", "")
            .replace("\\s".toRegex(), "")
        val bytes = Base64.getDecoder().decode(clean)
        return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(bytes)) as RSAPrivateKey
    }

    fun toSingleLinePem(header: String, encoded: ByteArray): String {
        val b64 = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(encoded)
        val full = "-----BEGIN $header-----\n$b64\n-----END $header-----"
        return full.replace("\n", "\\n")
    }

    fun toMultiLinePem(header: String, encoded: ByteArray): String {
        val b64 = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(encoded)
        return "-----BEGIN $header-----\n$b64\n-----END $header-----\n"
    }
}

fun Application.configurarSeguridadRS256(publicKeyOverride: RSAPublicKey? = null) {
    val publicKey = publicKeyOverride ?: run {
        val pem = System.getenv("RC_JWT_PUBLIC_KEY")?.takeIf { it.isNotBlank() }
            ?: error("Falta la variable de entorno RC_JWT_PUBLIC_KEY (clave pública RSA en PEM)")
        RsaKeys.parsePublicKey(pem)
    }
    val aud = RsaKeys.audiencia()

    // Fija estrictamente RS256: rechaza alg=none, HS256 o firmas con otra clave.
    val verifier = JWT.require(Algorithm.RSA256(publicKey, null))
        .withIssuer(EMISOR)
        .withAudience(aud)
        .acceptLeeway(30) // Tolerancia de 30s para expiración
        .build()

    install(Authentication) {
        jwt("auth-jwt") {
            verifier(verifier)
            validate { cred ->
                val exp = cred.payload.expiresAt
                val rol = cred.payload.getClaim("rol").asString()
                if (exp != null && rol != null && runCatching { Rol.valueOf(rol) }.isSuccess) {
                    JWTPrincipal(cred.payload)
                } else {
                    null
                }
            }
        }
    }
}

fun generarTokenRS256(
    privateKey: RSAPrivateKey,
    usuarioId: Long,
    nombre: String,
    rol: Rol,
    scopes: List<String> = scopesPorRol(rol),
    expiracionSegundos: Long = 8 * 3600,
    audiencia: String = RsaKeys.audiencia(),
    expiresAt: Instant? = null
): String {
    val exp = expiresAt ?: Instant.now().plusSeconds(expiracionSegundos)
    return JWT.create()
        .withIssuer(EMISOR)
        .withAudience(audiencia)
        .withSubject(usuarioId.toString())
        .withClaim("uid", usuarioId)
        .withClaim("nombre", nombre)
        .withClaim("rol", rol.name)
        .withClaim("scope", scopes.joinToString(" "))
        .withIssuedAt(Date())
        .withExpiresAt(Date.from(exp))
        .sign(Algorithm.RSA256(null, privateKey))
}

fun scopesPorRol(rol: Rol): List<String> = when (rol) {
    Rol.MESERO -> listOf("mesas:leer", "productos:leer", "pedidos:leer", "pedidos:escribir")
    Rol.COCINERO -> listOf("productos:leer", "cocina:leer", "cocina:escribir")
    Rol.CAJERO -> listOf("mesas:leer", "productos:leer", "pedidos:leer", "caja:cobrar", "reportes:leer")
    Rol.ADMIN -> listOf(
        "mesas:leer", "mesas:escribir", "productos:leer", "productos:escribir",
        "pedidos:leer", "pedidos:escribir", "cocina:leer", "cocina:escribir",
        "caja:cobrar", "reportes:leer", "usuarios:admin"
    )
}

fun JWTPrincipal.usuarioId(): Long = payload.getClaim("uid").asLong()
fun JWTPrincipal.usuarioNombre(): String = payload.getClaim("nombre").asString() ?: "Usuario#${usuarioId()}"
fun JWTPrincipal.rol(): Rol = Rol.valueOf(payload.getClaim("rol").asString())
fun JWTPrincipal.scopes(): Set<String> =
    (payload.getClaim("scope").asString() ?: "").split(" ").filter { it.isNotBlank() }.toSet()

fun JWTPrincipal.requerirRol(vararg permitidos: Rol) {
    if (rol() !in permitidos) throw ProhibidoException()
}

fun JWTPrincipal.requerirScope(scope: String) {
    if (scope !in scopes()) throw ProhibidoException("Falta el permiso requerido: $scope")
}

fun JWTPrincipal.requerirAlgunScope(vararg permitidos: String) {
    val actuales = scopes()
    if (permitidos.none { it in actuales }) {
        throw ProhibidoException("Falta alguno de los permisos requeridos: ${permitidos.joinToString(", ")}")
    }
}

fun hashearClave(clave: String): String = BCrypt.withDefaults().hashToString(12, clave.toCharArray())
fun verificarClave(clave: String, hash: String): Boolean = BCrypt.verifyer().verify(clave.toCharArray(), hash).verified
