package co.resto.catalogo

import co.resto.nucleo.*
import co.resto.nucleo.db.NeonDb
import co.resto.nucleo.dominio.Rol
import co.resto.nucleo.dominio.SolicitudInvalidaException
import co.resto.nucleo.observabilidad.Telemetria
import co.resto.nucleo.observabilidad.configurarComun
import co.resto.nucleo.observabilidad.instrumentar
import co.resto.nucleo.seguridad.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.auth.jwt.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import java.io.File
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.util.UUID
import javax.sql.DataSource

private const val SERVICIO = "rc-catalogo"

fun main() {
    Telemetria.configurarLogs(SERVICIO)
    val puerto = System.getenv("PORT")?.toIntOrNull() ?: 8081
    embeddedServer(Netty, port = puerto, host = "0.0.0.0", module = Application::moduloCatalogo).start(wait = true)
}

private fun ApplicationCall.yo() = principal<JWTPrincipal>()!!
private fun ApplicationCall.id(nombre: String = "id") =
    parameters[nombre]?.toLongOrNull() ?: throw SolicitudInvalidaException("Identificador inválido")

fun Application.moduloCatalogo(
    dataSourceOverride: DataSource? = null,
    publicKeyOverride: RSAPublicKey? = null,
    privateKeyOverride: RSAPrivateKey? = null
) {
    val ds = dataSourceOverride ?: NeonDb.init(
        migrationLocation = "classpath:db/catalogo",
        seedBlock = { CatalogoService.sembrar() }
    )
    val privateKey: RSAPrivateKey? = privateKeyOverride
        ?: System.getenv("RC_JWT_PRIVATE_KEY")?.takeIf { it.isNotBlank() }?.let { RsaKeys.parsePrivateKey(it) }
        ?: File(".claves/privada.pem").takeIf { it.exists() }?.let { RsaKeys.parsePrivateKey(it.readText()) }

    instrumentar(SERVICIO)
    configurarComun()
    configurarSeguridadRS256(publicKeyOverride)
    rutasCatalogo(ds, privateKey)
}

fun Application.rutasCatalogo(ds: DataSource, privateKey: RSAPrivateKey?) {
    routing {
        get("/salud") { call.respond(SaludDto("ok", SERVICIO)) }
        get("/health/live") { call.respond(SaludDto("ok", SERVICIO)) }
        get("/health/ready") {
            if (NeonDb.isReady(ds)) {
                call.respond(HttpStatusCode.OK, SaludDto("ready", SERVICIO))
            } else {
                call.respond(HttpStatusCode.ServiceUnavailable, SaludDto("not_ready", SERVICIO, "Base de datos no disponible"))
            }
        }

        post("/auth/login") {
            if (privateKey == null) {
                return@post call.respond(
                    HttpStatusCode.ServiceUnavailable,
                    mapOf("error" to "Firma de login deshabilitada en servidor; use token emitido por CLI")
                )
            }
            val r = call.receive<LoginReq>()
            val u = transaction { Usuarios.selectAll().where { Usuarios.usuario eq r.usuario }.singleOrNull() }
            val hash = u?.get(Usuarios.claveHash) ?: DUMMY_HASH
            val ok = verificarClave(r.clave, hash) && u != null && u[Usuarios.activo]
            if (!ok) return@post call.respond(HttpStatusCode.Unauthorized, mapOf("error" to "Usuario o clave incorrectos"))
            val rol = Rol.valueOf(u!![Usuarios.rol])
            val token = generarTokenRS256(
                privateKey = privateKey,
                usuarioId = u[Usuarios.id].value,
                nombre = u[Usuarios.nombre],
                rol = rol
            )
            call.respond(LoginRes(token, u[Usuarios.id].value, u[Usuarios.nombre], rol.name))
        }

        authenticate("auth-jwt") {
            // ---- Catálogo de Productos
            get("/productos") {
                call.yo().requerirScope("productos:leer")
                call.respond(CatalogoService.productos())
            }
            get("/productos/{id}") {
                call.yo().requerirScope("productos:leer")
                call.respond(CatalogoService.productoPorId(call.id()))
            }
            post("/productos") {
                val y = call.yo()
                y.requerirRol(Rol.ADMIN)
                y.requerirScope("productos:escribir")
                call.respond(HttpStatusCode.Created, CatalogoService.crearProducto(call.receive()))
            }
            put("/productos/{id}") {
                val y = call.yo()
                y.requerirRol(Rol.ADMIN)
                y.requerirScope("productos:escribir")
                call.respond(CatalogoService.editarProducto(call.id(), call.receive()))
            }
            patch("/productos/{id}/disponibilidad") {
                val y = call.yo()
                y.requerirRol(Rol.ADMIN)
                y.requerirScope("productos:escribir")
                call.respond(CatalogoService.cambiarDisponibilidad(call.id(), call.receive<DisponibleReq>().disponible))
            }

            // ---- Usuarios
            get("/usuarios") {
                val y = call.yo()
                y.requerirRol(Rol.ADMIN)
                y.requerirScope("usuarios:admin")
                call.respond(CatalogoService.usuarios())
            }
            post("/usuarios") {
                val y = call.yo()
                y.requerirRol(Rol.ADMIN)
                y.requerirScope("usuarios:admin")
                call.respond(HttpStatusCode.Created, CatalogoService.crearUsuario(call.receive()))
            }

            // ---- Mesas
            get("/mesas") {
                val y = call.yo()
                y.requerirRol(Rol.MESERO, Rol.CAJERO, Rol.ADMIN)
                y.requerirScope("mesas:leer")
                call.respond(CatalogoService.mesas())
            }
            get("/mesas/{id}") {
                val y = call.yo()
                y.requerirRol(Rol.MESERO, Rol.CAJERO, Rol.ADMIN)
                y.requerirScope("mesas:leer")
                call.respond(CatalogoService.mesaPorId(call.id()))
            }
            patch("/mesas/{id}/estado") {
                val y = call.yo()
                y.requerirRol(Rol.MESERO, Rol.CAJERO, Rol.ADMIN)
                y.requerirAlgunScope("mesas:escribir", "pedidos:escribir", "caja:cobrar")
                val req = call.receive<MesaEstadoReq>()
                call.respond(CatalogoService.cambiarEstadoMesa(call.id(), req.estado))
            }
        }
    }
}

private val DUMMY_HASH = hashearClave(UUID.randomUUID().toString())
