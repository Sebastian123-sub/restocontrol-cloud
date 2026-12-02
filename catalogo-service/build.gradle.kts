plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    application
}

val ktor = "3.2.3"

dependencies {
    implementation(project(":nucleo"))
    implementation("io.ktor:ktor-server-netty-jvm:$ktor")

    testImplementation(kotlin("test"))
    testImplementation("io.ktor:ktor-server-test-host-jvm:$ktor")
    testImplementation("io.ktor:ktor-client-content-negotiation-jvm:$ktor")
    testImplementation("com.h2database:h2:2.3.232")
}

kotlin { jvmToolchain(17) }
application { mainClass.set("co.resto.catalogo.CatalogoAppKt") }
tasks.test { useJUnitPlatform() }
