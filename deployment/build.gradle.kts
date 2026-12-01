import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

// multipaz-server-deployment/build.gradle.kts
// Tasks for building Docker images and deployment bundles

val serverProjects = listOf(
    "organizations:registry:backend",
    "organizations:upay:backend",
    "organizations:dmv:backend",
    "organizations:id:backend",
    "organizations:bank_of_utopia:backend",
    "organizations:marketplace:backend"
)

val serverLibs = listOf(
    "multipaz-verifier",
    "multipaz-openid4vci",
    "multipaz-records",
)

tasks.register("collectDependencies") {
    description = "Collect thin server JARs and shared dependency JARs into a staging directory"
    group = "deployment"

    val serverJars = serverProjects.associate { name ->
        val baseName = name.removeSuffix(":backend")
        val shortName = baseName.substring(baseName.lastIndexOf(':') + 1)
        shortName to project(":${name}").tasks.named<Jar>("jar").flatMap { it.archiveFile }
    }
    val runtimeClasspaths = serverProjects.map { name ->
        project(":${name}").configurations.getByName("runtimeClasspath")
    }

    val stagingDir = layout.buildDirectory.dir("docker-staging")

    inputs.files(serverJars.values).withPropertyName("serverJars")
    inputs.files(runtimeClasspaths).withPropertyName("runtimeClasspaths")
    outputs.dir(stagingDir)

    doLast {
        val jarsDir = stagingDir.get().dir("jars").asFile
        val libsDir = stagingDir.get().dir("libs").asFile

        jarsDir.deleteRecursively()
        libsDir.deleteRecursively()
        jarsDir.mkdirs()
        libsDir.mkdirs()

        // Copy the thin server JARs
        for ((shortName, jarFile) in serverJars) {
            jarFile.get().asFile.copyTo(File(jarsDir, "${shortName}.jar"), overwrite = true)
        }

        // Collect all unique dependency JARs from all server projects
        val seenLibs = mutableSetOf<String>()
        for (runtimeCp in runtimeClasspaths) {
            // Copy dependency JARs (deduplicated by filename)
            for (dep in runtimeCp.resolve()) {
                if (dep.name.endsWith(".jar") && seenLibs.add(dep.name)) {
                    var serverLib: String? = null
                    for (s in serverLibs) {
                        if (dep.name == "$s.jar" || dep.name.startsWith("$s-")) {
                            serverLib = s
                            break
                        }
                    }
                    if (serverLib != null) {
                        dep.copyTo(File(jarsDir, "$serverLib.jar"), overwrite = true)
                    } else {
                        dep.copyTo(File(libsDir, dep.name), overwrite = true)
                    }
                }
            }
        }

        val libCount = libsDir.listFiles()?.size ?: 0
        println("Collected ${serverProjects.size} server JARs and $libCount shared dependency JARs")
    }
}

tasks.register("buildMcp") {
    description = "Build the MCP storefront bundle the Docker image copies in"
    group = "deployment"

    dependsOn(":organizations:marketplace:mcp:bundle")
}

tasks.register("buildAll") {
    description = "Build all server JARs and the MCP storefront"
    group = "deployment"

    dependsOn("collectDependencies", "buildMcp")
}

// Helper function to get container tool (podman or docker). You can select one
// explicitly with -PcontainerTool parameter
fun getContainerTool(): String {
    val requestedTool = providers.gradleProperty("containerTool").orNull
    if (requestedTool != null) {
        require(requestedTool == "docker" || requestedTool == "podman") {
            "containerTool must be either docker or podman, not '$requestedTool'"
        }
        return requestedTool
    }

    return if (file("/usr/bin/podman").exists() ||
        file("/usr/local/bin/podman").exists() ||
        file("/opt/homebrew/bin/podman").exists() ||
        file("${System.getProperty("user.home")}/homebrew/bin/podman").exists()) {
        "podman"
    } else {
        "docker"
    }
}

fun getVersionTag(): String {
    val current = LocalDateTime.now()!!
    val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd-HH_mm_ss")!!
    return current.format(formatter)!!
}

tasks.register<Exec>("buildDockerImage") {
    description = "Build Docker image for native architecture"
    group = "deployment"

    dependsOn("buildAll")

    workingDir = rootProject.projectDir

    val containerTool = getContainerTool()
    val versionTag = getVersionTag()

    // Detect native architecture
    val arch = System.getProperty("os.arch")
    val platform = when {
        arch == "aarch64" || arch == "arm64" -> "linux/arm64"
        else -> "linux/amd64"
    }

    commandLine(
        containerTool, "build",
        "--platform", platform,
        "-f", "deployment/docker/Dockerfile",
        "-t", "multipaz-utopia/server-bundle:${versionTag}",
        "-t", "multipaz-utopia/server-bundle:latest",
        "."
    )
}

tasks.register<Exec>("buildDockerImageAmd64") {
    description = "Build Docker image for amd64 (x86_64) architecture"
    group = "deployment"

    dependsOn("buildAll")

    workingDir = rootProject.projectDir

    val containerTool = getContainerTool()
    val versionTag = getVersionTag()

    commandLine(
        containerTool, "build",
        "--platform", "linux/amd64",
        "-f", "deployment/docker/Dockerfile",
        "-t", "multipaz-utopia/server-bundle:${versionTag}-amd64",
        "-t", "multipaz-utopia/server-bundle:latest-amd64",
        "."
    )
}

tasks.register<Exec>("buildDockerImageArm64") {
    description = "Build Docker image for arm64 (Apple Silicon, AWS Graviton) architecture"
    group = "deployment"

    dependsOn("buildAll")

    workingDir = rootProject.projectDir

    val containerTool = getContainerTool()
    val versionTag = getVersionTag()

    commandLine(
        containerTool, "build",
        "--platform", "linux/arm64",
        "-f", "deployment/docker/Dockerfile",
        "-t", "multipaz-utopia/server-bundle:${versionTag}-arm64",
        "-t", "multipaz-utopia/server-bundle:latest-arm64",
        "."
    )
}

tasks.register<Exec>("runDockerImage") {
    description = "Run the Docker image locally"
    group = "deployment"

    val containerTool = getContainerTool()

    commandLine(
        containerTool, "run",
        "--rm",
        "-p", "8000-8010:8000-8010",
        "-p", "8017:8017",
        "multipaz-utopia/server-bundle:latest"
    )
}
