plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    application
}

val ktor = "3.2.3"

dependencies {
    implementation(project(":nucleo"))
    implementation("io.ktor:ktor-server-netty-jvm:$ktor")
    implementation("io.ktor:ktor-client-core-jvm:$ktor")
    implementation("io.ktor:ktor-client-cio-jvm:$ktor")
    implementation("io.ktor:ktor-client-content-negotiation-jvm:$ktor")

    testImplementation(kotlin("test"))
    testImplementation(project(":catalogo-service"))
    testImplementation(project(":pedidos-service"))
    testImplementation("io.ktor:ktor-server-test-host-jvm:$ktor")
    testImplementation("io.ktor:ktor-client-mock-jvm:$ktor")
    testImplementation("com.h2database:h2:2.3.232")
}

kotlin { jvmToolchain(17) }
application { mainClass.set("co.resto.bff.BffAppKt") }
tasks.test { useJUnitPlatform() }
