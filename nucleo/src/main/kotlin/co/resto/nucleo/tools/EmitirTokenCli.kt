package co.resto.nucleo.tools

import co.resto.nucleo.dominio.Rol
import co.resto.nucleo.seguridad.RsaKeys
import co.resto.nucleo.seguridad.generarTokenRS256
import co.resto.nucleo.seguridad.scopesPorRol
import java.io.File
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.time.Instant

/**
 * Herramienta CLI equivalente a emitir_token.py pero escrita 100% en Kotlin/Java:
 *
 * Uso 1 (generar par RSA-2048 en .claves/):
 *   ./gradlew :nucleo:emitirToken --args="claves"
 *
 * Uso 2 (emitir token RS256 para pruebas con curl):
 *   ./gradlew :nucleo:emitirToken --args="token --uid 1 --nombre Ana --rol MESERO --minutos 60"
 *
 * Uso 3 (emitir token de entrega con fecha fija hasta 31/12/2026):
 *   ./gradlew :nucleo:emitirToken --args="token --uid 4 --nombre Admin --rol ADMIN --hasta 2026-12-31T23:59:59Z"
 */
fun main(args: Array<String>) {
    if (args.isEmpty()) {
        println("Uso: claves | token [--uid 1] [--nombre Ana] [--rol MESERO] [--minutos 60] [--hasta 2026-12-31T23:59:59Z]")
        return
    }
    when (args[0].lowercase()) {
        "claves" -> generarClaves()
        "token" -> emitirToken(args.drop(1))
        else -> error("Subcomando desconocido: ${args[0]}")
    }
}

private fun generarClaves() {
    val gen = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
    val par = gen.generateKeyPair()
    val priv = par.private as RSAPrivateKey
    val pub = par.public as RSAPublicKey

    val dir = File(".claves").apply { mkdirs() }
    val privFile = File(dir, "privada.pem")
    val pubFile = File(dir, "publica.pem")

    privFile.writeText(RsaKeys.toMultiLinePem("PRIVATE KEY", priv.encoded))
    pubFile.writeText(RsaKeys.toMultiLinePem("PUBLIC KEY", pub.encoded))

    val singleLinePub = RsaKeys.toSingleLinePem("PUBLIC KEY", pub.encoded)
    val singleLinePriv = RsaKeys.toSingleLinePem("PRIVATE KEY", priv.encoded)

    println("=== CLAVES RS256 GENERADAS ===")
    println("Privada guardada en: ${privFile.absolutePath} (NO subir a Git)")
    println("Pública guardada en: ${pubFile.absolutePath}")
    println()
    println("Copia esta línea EXACTA en RC_JWT_PUBLIC_KEY de rc-catalogo, rc-pedidos y rc-bff en Render:")
    println(singleLinePub)
    println()
    println("(Opcional: si usas POST /auth/login en Render, pega esta en RC_JWT_PRIVATE_KEY solo de rc-catalogo):")
    println(singleLinePriv)
}

private fun emitirToken(opts: List<String>) {
    fun arg(nombre: String, defecto: String): String {
        val i = opts.indexOf(nombre)
        return if (i >= 0 && i + 1 < opts.size) opts[i + 1] else defecto
    }

    val privFile = File(".claves/privada.pem")
    if (!privFile.exists()) error("No existe ${privFile.path}. Ejecuta primero: claves")

    val priv = RsaKeys.parsePrivateKey(privFile.readText())
    val uid = arg("--uid", "1").toLong()
    val nombre = arg("--nombre", "Ana Mesera")
    val rol = Rol.valueOf(arg("--rol", "MESERO").uppercase())
    val scopeArg = arg("--scope", "")
    val scopes = if (scopeArg.isBlank()) scopesPorRol(rol) else scopeArg.split(" ").filter { it.isNotBlank() }
    val minutos = arg("--minutos", "60").toLong()
    val hasta = arg("--hasta", "").takeIf { it.isNotBlank() }?.let { Instant.parse(it) }
    val aud = arg("--aud", RsaKeys.audiencia())

    val token = generarTokenRS256(
        privateKey = priv,
        usuarioId = uid,
        nombre = nombre,
        rol = rol,
        scopes = scopes,
        expiracionSegundos = minutos * 60,
        audiencia = aud,
        expiresAt = hasta
    )
    println(token)
}
