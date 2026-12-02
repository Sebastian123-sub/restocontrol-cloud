package co.resto.pedidos

import co.resto.nucleo.*
import co.resto.nucleo.db.NeonDb
import co.resto.nucleo.dominio.Rol
import co.resto.nucleo.dominio.SolicitudInvalidaException
import co.resto.nucleo.observabilidad.Telemetria
import co.resto.nucleo.observabilidad.configurarComun
import co.resto.nucleo.observabilidad.instrumentar
import co.resto.nucleo.observabilidad.traceparentSaliente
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
import java.security.interfaces.RSAPublicKey
import java.time.LocalDate
import java.time.ZoneId
import javax.sql.DataSource

private const val SERVICIO = "rc-pedidos"

fun main() {
    Telemetria.configurarLogs(SERVICIO)
    val puerto = System.getenv("PORT")?.toIntOrNull() ?: 8082
    embeddedServer(Netty, port = puerto, host = "0.0.0.0", module = Application::moduloPedidos).start(wait = true)
}

private fun ApplicationCall.yo() = principal<JWTPrincipal>()!!
private fun ApplicationCall.authHeader() = request.header(HttpHeaders.Authorization) ?: ""
private fun ApplicationCall.id(nombre: String = "id") =
    parameters[nombre]?.toLongOrNull() ?: throw SolicitudInvalidaException("Identificador inválido")
private fun ApplicationCall.fecha(nombre: String, defecto: LocalDate) =
    parameters[nombre]?.let { runCatching { LocalDate.parse(it) }.getOrNull() ?: throw SolicitudInvalidaException("Fecha inválida (use AAAA-MM-DD)") } ?: defecto
private val HOY get() = LocalDate.now(ZoneId.of("America/Bogota"))

fun Application.moduloPedidos(
    dataSourceOverride: DataSource? = null,
    publicKeyOverride: RSAPublicKey? = null,
    catalogoClienteOverride: CatalogoCliente? = null
) {
    val ds = dataSourceOverride ?: NeonDb.init(migrationLocation = "classpath:db/pedidos")
    val catalogoCliente = catalogoClienteOverride ?: run {
        val url = System.getenv("RC_URL_CATALOGO")?.takeIf { it.isNotBlank() }
            ?: error("Falta la variable de entorno RC_URL_CATALOGO")
        CatalogoHttpCliente(url)
    }
    val pedidoService = PedidoService(catalogoCliente)
    val cajaService = CajaService(pedidoService, catalogoCliente)
    val reporteService = ReporteService(ds)

    instrumentar(SERVICIO)
    configurarComun()
    configurarSeguridadRS256(publicKeyOverride)
    rutasPedidos(ds, pedidoService, cajaService, reporteService)
}

fun Application.rutasPedidos(
    ds: DataSource,
    pedidoService: PedidoService,
    cajaService: CajaService,
    reporteService: ReporteService
) {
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

        authenticate("auth-jwt") {
            // ---- Pedidos (rutas estáticas antes que /{id})
            get("/pedidos/activos") {
                val y = call.yo()
                y.requerirRol(Rol.MESERO, Rol.CAJERO, Rol.ADMIN)
                y.requerirScope("pedidos:leer")
                call.respond(pedidoService.activosResumen())
            }
            get("/mesas/{id}/pedido-activo") {
                val y = call.yo()
                y.requerirRol(Rol.MESERO, Rol.CAJERO, Rol.ADMIN)
                y.requerirScope("pedidos:leer")
                call.respond(pedidoService.activoDeMesa(call.id(), y.usuarioId(), y.rol()))
            }

            post("/pedidos") {
                val y = call.yo()
                y.requerirRol(Rol.MESERO, Rol.ADMIN)
                y.requerirScope("pedidos:escribir")
                val req = call.receive<AbrirPedidoReq>()
                call.respond(
                    HttpStatusCode.Created,
                    pedidoService.abrir(req.mesaId, y.usuarioId(), y.usuarioNombre(), call.authHeader(), call.traceparentSaliente())
                )
            }
            get("/pedidos/cocina") {
                val y = call.yo()
                y.requerirRol(Rol.COCINERO, Rol.ADMIN)
                y.requerirScope("cocina:leer")
                call.respond(pedidoService.cocina())
            }
            get("/pedidos/listos") {
                val y = call.yo()
                y.requerirRol(Rol.MESERO, Rol.ADMIN)
                y.requerirScope("pedidos:leer")
                call.respond(pedidoService.listosDe(y.usuarioId()))
            }
            get("/pedidos/{id}") {
                val y = call.yo()
                y.requerirRol(Rol.MESERO, Rol.CAJERO, Rol.ADMIN)
                y.requerirScope("pedidos:leer")
                call.respond(pedidoService.obtener(call.id(), y.usuarioId(), y.rol()))
            }

            post("/pedidos/{id}/lineas") {
                val y = call.yo()
                y.requerirRol(Rol.MESERO, Rol.ADMIN)
                y.requerirScope("pedidos:escribir")
                call.respond(
                    HttpStatusCode.Created,
                    pedidoService.agregarLinea(call.id(), call.receive(), y.usuarioId(), y.rol(), call.authHeader(), call.traceparentSaliente())
                )
            }
            patch("/pedidos/{id}/lineas/{lineaId}") {
                val y = call.yo()
                y.requerirRol(Rol.MESERO, Rol.ADMIN)
                y.requerirScope("pedidos:escribir")
                call.respond(pedidoService.cambiarLinea(call.id(), call.id("lineaId"), call.receive(), y.usuarioId(), y.rol()))
            }
            delete("/pedidos/{id}/lineas/{lineaId}") {
                val y = call.yo()
                y.requerirRol(Rol.MESERO, Rol.ADMIN)
                y.requerirScope("pedidos:escribir")
                call.respond(pedidoService.quitarLinea(call.id(), call.id("lineaId"), y.usuarioId(), y.rol()))
            }
            post("/pedidos/{id}/enviar") {
                val y = call.yo()
                y.requerirRol(Rol.MESERO, Rol.ADMIN)
                y.requerirScope("pedidos:escribir")
                call.respond(pedidoService.enviar(call.id(), y.usuarioId(), y.rol()))
            }
            post("/pedidos/{id}/entregar") {
                val y = call.yo()
                y.requerirRol(Rol.MESERO, Rol.ADMIN)
                y.requerirScope("pedidos:escribir")
                call.respond(pedidoService.entregar(call.id(), y.usuarioId(), y.rol()))
            }
            post("/pedidos/{id}/cancelar") {
                val y = call.yo()
                y.requerirRol(Rol.MESERO, Rol.ADMIN)
                y.requerirScope("pedidos:escribir")
                call.respond(pedidoService.cancelar(call.id(), y.usuarioId(), y.rol(), call.authHeader(), call.traceparentSaliente()))
            }
            post("/pedidos/{id}/listo") {
                val y = call.yo()
                y.requerirRol(Rol.COCINERO, Rol.ADMIN)
                y.requerirScope("cocina:escribir")
                call.respond(pedidoService.listo(call.id(), y.usuarioId(), y.rol()))
            }

            // ---- Caja y Pagos
            get("/pedidos/{id}/cuenta") {
                val y = call.yo()
                y.requerirRol(Rol.CAJERO, Rol.ADMIN)
                y.requerirScope("caja:cobrar")
                val pct = call.parameters["propina"]?.toDoubleOrNull() ?: 0.10
                val n = call.parameters["personas"]?.toIntOrNull() ?: 1
                call.respond(cajaService.cuenta(call.id(), pct, n))
            }
            post("/pedidos/{id}/pago") {
                val y = call.yo()
                y.requerirRol(Rol.CAJERO, Rol.ADMIN)
                y.requerirScope("caja:cobrar")
                call.respond(
                    HttpStatusCode.Created,
                    cajaService.pagar(call.id(), call.receive(), call.authHeader(), call.traceparentSaliente())
                )
            }
            get("/pedidos/{id}/recibo.pdf") {
                val y = call.yo()
                y.requerirRol(Rol.CAJERO, Rol.ADMIN)
                y.requerirScope("caja:cobrar")
                call.respondBytes(cajaService.reciboPdf(call.id()), ContentType.Application.Pdf)
            }

            // ---- Reportes
            route("/reportes") {
                get("/resumen") {
                    val y = call.yo()
                    y.requerirRol(Rol.CAJERO, Rol.ADMIN)
                    y.requerirScope("reportes:leer")
                    call.respond(reporteService.resumen(call.fecha("desde", HOY), call.fecha("hasta", HOY)))
                }
                get("/mas-vendidos") {
                    val y = call.yo()
                    y.requerirRol(Rol.CAJERO, Rol.ADMIN)
                    y.requerirScope("reportes:leer")
                    call.respond(reporteService.masVendidos(call.fecha("desde", HOY), call.fecha("hasta", HOY)))
                }
                get("/por-mesero") {
                    val y = call.yo()
                    y.requerirRol(Rol.CAJERO, Rol.ADMIN)
                    y.requerirScope("reportes:leer")
                    call.respond(reporteService.porMesero(call.fecha("desde", HOY), call.fecha("hasta", HOY)))
                }
                get("/cierre-caja") {
                    val y = call.yo()
                    y.requerirRol(Rol.CAJERO, Rol.ADMIN)
                    y.requerirScope("reportes:leer")
                    call.respond(reporteService.cierreCaja(call.fecha("fecha", HOY)))
                }
                get("/exportar") {
                    val y = call.yo()
                    y.requerirRol(Rol.CAJERO, Rol.ADMIN)
                    y.requerirScope("reportes:leer")
                    val d = call.fecha("desde", HOY)
                    val h = call.fecha("hasta", HOY)
                    when (call.parameters["formato"]) {
                        "csv" -> call.respondText(reporteService.csv(d, h), ContentType.Text.CSV)
                        "pdf" -> call.respondBytes(reporteService.pdf(d, h), ContentType.Application.Pdf)
                        else -> throw SolicitudInvalidaException("formato debe ser csv o pdf")
                    }
                }
            }
        }
    }
}
