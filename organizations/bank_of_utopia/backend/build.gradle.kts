plugins {
    id("java-library")
    id("org.jetbrains.kotlin.jvm")
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.ktor)
}

application {
    mainClass.set("org.multipaz.utopia.organizations.bankofutopia.server.Main")
}

val adminPassword = providers.gradleProperty("adminPassword").getOrElse("multipaz")

tasks.named<JavaExec>("run") {
    args("-param", "admin_password=$adminPassword")
}

kotlin {
    jvmToolchain(21)

    compilerOptions {
        allWarningsAsErrors = true
        optIn.add("kotlin.time.ExperimentalTime")
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

dependencies {
    ksp(libs.multipaz.cbor.rpc)

    implementation(project(":shared:issuer"))

    implementation(libs.multipaz)
    implementation(project(":legacy:multipaz-server"))
    implementation(libs.multipaz.doctypes)
    implementation(libs.multipaz.utopia)
    implementation(project(":legacy:multipaz-openid4vci"))

    implementation(libs.kotlinx.datetime)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.io.bytestring)
    implementation(libs.zxing.core)
    implementation(libs.hsqldb)
    implementation(libs.mysql)
    implementation(libs.postgresql)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.java)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.logging)
    implementation(libs.ktor.server.double.receive)
    implementation(libs.logback.classic)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.ktor.server.test.host)
}

ktor {
}

// to inject the utopia stylesheets and chrome script (see shared/theme/README)
tasks.named<ProcessResources>("processResources") {
    from(rootProject.file("shared/theme/common"))
    from(rootProject.file("shared/theme/openid4vci"))
}