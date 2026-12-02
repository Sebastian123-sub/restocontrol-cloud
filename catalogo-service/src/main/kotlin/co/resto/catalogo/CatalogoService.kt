package co.resto.catalogo

import co.resto.nucleo.*
import co.resto.nucleo.dominio.*
import co.resto.nucleo.seguridad.hashearClave
import org.jetbrains.exposed.exceptions.ExposedSQLException
import org.jetbrains.exposed.sql.*
import org.jetbrains.exposed.sql.transactions.transaction
import java.math.BigDecimal

object CatalogoService {
    private val ESTADOS_MESA = setOf("LIBRE", "OCUPADA", "RESERVADA")

    private fun ResultRow.aProductoDto() = ProductoDto(
        id = this[Productos.id].value,
        nombre = this[Productos.nombre],
        categoria = this[Productos.categoria],
        precio = this[Productos.precio].toDouble(),
        disponible = this[Productos.disponible]
    )

    private fun ResultRow.aMesaDto() = MesaDto(
        id = this[Mesas.id].value,
        numero = this[Mesas.numero],
        capacidad = this[Mesas.capacidad],
        estado = this[Mesas.estado]
    )

    private fun validar(r: ProductoReq) {
        if (r.nombre.isBlank() || r.nombre.length > 100) throw SolicitudInvalidaException("Nombre inválido")
        if (r.categoria.isBlank() || r.categoria.length > 50) throw SolicitudInvalidaException("Categoría inválida")
        if (r.precio < 0 || r.precio > 10_000_000) throw SolicitudInvalidaException("Precio inválido")
    }

    fun productos(): List<ProductoDto> = transaction {
        Productos.selectAll().orderBy(Productos.categoria to SortOrder.ASC, Productos.nombre to SortOrder.ASC).map { it.aProductoDto() }
    }

    fun productoPorId(id: Long): ProductoDto = transaction {
        Productos.selectAll().where { Productos.id eq id }.singleOrNull()?.aProductoDto()
            ?: throw NoEncontradoException("Producto no encontrado")
    }

    fun crearProducto(r: ProductoReq): ProductoDto {
        validar(r)
        return transaction {
            val id = Productos.insertAndGetId {
                it[nombre] = r.nombre.trim()
                it[categoria] = r.categoria.trim()
                it[precio] = BigDecimal.valueOf(r.precio)
                it[disponible] = r.disponible
            }.value
            Productos.selectAll().where { Productos.id eq id }.single().aProductoDto()
        }
    }

    fun editarProducto(id: Long, r: ProductoReq): ProductoDto {
        validar(r)
        return transaction {
            val n = Productos.update({ Productos.id eq id }) {
                it[nombre] = r.nombre.trim()
                it[categoria] = r.categoria.trim()
                it[precio] = BigDecimal.valueOf(r.precio)
                it[disponible] = r.disponible
            }
            if (n == 0) throw NoEncontradoException("Producto no encontrado")
            Productos.selectAll().where { Productos.id eq id }.single().aProductoDto()
        }
    }

    /** No se borra: se desactiva para conservar el historial de ventas. */
    fun cambiarDisponibilidad(id: Long, d: Boolean): ProductoDto = transaction {
        if (Productos.update({ Productos.id eq id }) { it[disponible] = d } == 0) throw NoEncontradoException("Producto no encontrado")
        Productos.selectAll().where { Productos.id eq id }.single().aProductoDto()
    }

    fun mesas(): List<MesaDto> = transaction {
        Mesas.selectAll().orderBy(Mesas.numero).map { it.aMesaDto() }
    }

    fun mesaPorId(id: Long): MesaDto = transaction {
        Mesas.selectAll().where { Mesas.id eq id }.singleOrNull()?.aMesaDto()
            ?: throw NoEncontradoException("Mesa no encontrada")
    }

    fun cambiarEstadoMesa(id: Long, nuevoEstado: String): MesaDto = transaction {
        val est = nuevoEstado.trim().uppercase()
        if (est !in ESTADOS_MESA) throw SolicitudInvalidaException("Estado de mesa inválido: $est")
        val n = Mesas.update({ Mesas.id eq id }) { it[estado] = est }
        if (n == 0) throw NoEncontradoException("Mesa no encontrada")
        Mesas.selectAll().where { Mesas.id eq id }.single().aMesaDto()
    }

    fun usuarios(): List<UsuarioDto> = transaction {
        Usuarios.selectAll().orderBy(Usuarios.id).map {
            UsuarioDto(it[Usuarios.id].value, it[Usuarios.nombre], it[Usuarios.usuario], it[Usuarios.rol], it[Usuarios.activo])
        }
    }

    fun crearUsuario(r: UsuarioReq): UsuarioDto {
        if (runCatching { Rol.valueOf(r.rol) }.isFailure) throw SolicitudInvalidaException("Rol inválido")
        if (r.usuario.length !in 3..50 || r.nombre.isBlank()) throw SolicitudInvalidaException("Datos inválidos")
        if (r.clave.length < 8) throw SolicitudInvalidaException("La clave debe tener al menos 8 caracteres")
        return try {
            transaction {
                val id = Usuarios.insertAndGetId {
                    it[nombre] = r.nombre.trim()
                    it[usuario] = r.usuario.trim()
                    it[claveHash] = hashearClave(r.clave)
                    it[rol] = r.rol
                }.value
                UsuarioDto(id, r.nombre.trim(), r.usuario.trim(), r.rol, true)
            }
        } catch (e: ExposedSQLException) {
            throw ConflictoException("Ese usuario ya existe")
        }
    }

    /**
     * Datos iniciales de demostración (siempre idempotente).
     * Exige que la clave sea provista explícitamente vía SEED_CLAVE (mínimo 8 caracteres),
     * sin ningún valor por defecto embebido en el código fuente.
     */
    fun sembrar(claveOverride: String? = null) = transaction {
        val clave = (claveOverride ?: System.getenv("SEED_CLAVE"))
            ?.trim()
            ?.takeIf { it.length >= 8 }
            ?: error("SEED_DEMO=true requiere definir la variable de entorno SEED_CLAVE con al menos 8 caracteres")
        val demo = listOf(
            Triple("Ana Mesera", "ana", "MESERO"),
            Triple("Luis Cocinero", "luis", "COCINERO"),
            Triple("Carla Cajera", "caja", "CAJERO"),
            Triple("Admin", "admin", "ADMIN")
        )
        if (Usuarios.selectAll().count() > 0) {
            val nuevoHash = hashearClave(clave)
            demo.forEach { (_, u, _) ->
                Usuarios.update({ Usuarios.usuario eq u }) { it[claveHash] = nuevoHash }
            }
            return@transaction
        }
        demo.forEach { (n, u, r) ->
            Usuarios.insert { it[nombre] = n; it[usuario] = u; it[claveHash] = hashearClave(clave); it[rol] = r }
        }
        (1..10).forEach { n ->
            Mesas.insert {
                it[numero] = n
                it[capacidad] = if (n % 3 == 0) 6 else if (n % 2 == 0) 4 else 2
                it[estado] = if (n == 10) "RESERVADA" else "LIBRE"
            }
        }
        listOf(
            Triple("Empanadas x3", "Entradas", 9000),
            Triple("Patacones con hogao", "Entradas", 12000),
            Triple("Bandeja paisa", "Platos fuertes", 32000),
            Triple("Sancocho de gallina", "Platos fuertes", 28000),
            Triple("Trucha al ajillo", "Platos fuertes", 35000),
            Triple("Churrasco", "Platos fuertes", 38000),
            Triple("Jugo de mora", "Bebidas", 8000),
            Triple("Limonada de coco", "Bebidas", 9500),
            Triple("Gaseosa", "Bebidas", 5000),
            Triple("Tres leches", "Postres", 11000),
            Triple("Brownie con helado", "Postres", 12000),
            Triple("Arroz con leche", "Postres", 7000)
        ).forEachIndexed { i, (n, c, p) ->
            Productos.insert {
                it[nombre] = n
                it[categoria] = c
                it[precio] = BigDecimal(p)
                it[disponible] = i != 9
            }
        }
    }
}
