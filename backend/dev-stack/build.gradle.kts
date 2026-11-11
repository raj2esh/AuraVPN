plugins { kotlin("jvm"); kotlin("plugin.serialization"); application }
kotlin { jvmToolchain(21) }
application { mainClass.set("app.auravpn.dev.DevStackKt") }
dependencies {
    implementation(project(":shared")); implementation(project(":control-plane"))
    val ktor = "3.6.1"
    implementation("io.ktor:ktor-server-core:$ktor"); implementation("io.ktor:ktor-server-netty:$ktor")
    implementation("io.ktor:ktor-server-content-negotiation:$ktor"); implementation("io.ktor:ktor-serialization-kotlinx-json:$ktor")
    implementation("io.ktor:ktor-server-status-pages:$ktor"); implementation("io.ktor:ktor-client-core:$ktor"); implementation("io.ktor:ktor-client-cio:$ktor")
    implementation("org.postgresql:postgresql:42.7.14"); implementation("com.zaxxer:HikariCP:7.1.0")
    implementation("org.flywaydb:flyway-core:13.12.1"); implementation("org.flywaydb:flyway-database-postgresql:13.12.1")
    implementation("io.zonky.test:embedded-postgres:2.2.2")
    implementation("ch.qos.logback:logback-classic:1.6.6")
}
