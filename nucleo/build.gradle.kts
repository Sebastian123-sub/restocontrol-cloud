plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    `java-library`
}

val ktor = "3.2.3"
val exposed = "0.61.0"

dependencies {
    api("io.ktor:ktor-server-core-jvm:$ktor")
    api("io.ktor:ktor-server-content-negotiation-jvm:$ktor")
    api("io.ktor:ktor-serialization-kotlinx-json-jvm:$ktor")
    api("io.ktor:ktor-server-auth-jvm:$ktor")
    api("io.ktor:ktor-server-auth-jwt-jvm:$ktor")
    api("io.ktor:ktor-server-status-pages-jvm:$ktor")
    api("io.ktor:ktor-server-call-logging-jvm:$ktor")

    api("org.jetbrains.exposed:exposed-core:$exposed")
    api("org.jetbrains.exposed:exposed-jdbc:$exposed")
    api("org.jetbrains.exposed:exposed-java-time:$exposed")
    api("org.postgresql:postgresql:42.7.7")
    api("com.zaxxer:HikariCP:6.3.0")
    api("org.flywaydb:flyway-core:11.10.0")
    api("org.flywaydb:flyway-database-postgresql:11.10.0")
    api("at.favre.lib:bcrypt:0.10.2")
    api("ch.qos.logback:logback-classic:1.5.18")

    testImplementation(kotlin("test"))
    testImplementation("com.h2database:h2:2.3.232")
}

kotlin { jvmToolchain(17) }
tasks.test { useJUnitPlatform() }

// Tarea Gradle para generar claves RS256 o emitir tokens JWT de prueba sin usar Python
tasks.register<JavaExec>("emitirToken") {
    group = "restocontrol"
    description = "Genera claves RS256 ('claves') o emite un JWT ('token')"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("co.resto.nucleo.tools.EmitirTokenCliKt")
}
