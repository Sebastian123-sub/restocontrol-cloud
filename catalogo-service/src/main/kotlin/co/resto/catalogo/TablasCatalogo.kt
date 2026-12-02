package co.resto.catalogo

import org.jetbrains.exposed.dao.id.LongIdTable

object Usuarios : LongIdTable("usuarios") {
    val nombre = varchar("nombre", 100)
    val usuario = varchar("usuario", 50).uniqueIndex()
    val claveHash = varchar("clave_hash", 100)
    val rol = varchar("rol", 10)
    val activo = bool("activo").default(true)
}

object Productos : LongIdTable("productos") {
    val nombre = varchar("nombre", 100)
    val categoria = varchar("categoria", 50)
    val precio = decimal("precio", 10, 2)
    val disponible = bool("disponible").default(true)
}

object Mesas : LongIdTable("mesas") {
    val numero = integer("numero").uniqueIndex()
    val capacidad = integer("capacidad")
    val estado = varchar("estado", 10).default("LIBRE")
}
