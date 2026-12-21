import me.modmuss50.mpp.PublishOptions

plugins {
    id("java-library")
    id("me.modmuss50.mod-publish-plugin") version "2.2.1"
}

allprojects {
    group = "dev.rdh"
    version = "0.3.1"
    repositories {
        mavenCentral()
        maven("https://maven.fabricmc.net/")
    }
}

java {
    toolchain.languageVersion = JavaLanguageVersion.of(21)
    withSourcesJar()
}

tasks.compileJava {
    options.release = 17
}

dependencies {
    compileOnly(platform("org.lwjgl:lwjgl-bom:3.4.1"))
    compileOnly("org.lwjgl:lwjgl")
    compileOnly("org.lwjgl:lwjgl-opengl")
    compileOnly("org.lwjgl:lwjgl-vulkan")
    compileOnly("org.lwjgl:lwjgl-glfw")
    compileOnly("org.lwjgl:lwjgl-sdl:3.4.3") { isTransitive = false }
}

val lwjgl33: Configuration by configurations.creating
dependencies {
    lwjgl33(platform("org.lwjgl:lwjgl-bom:3.3.1"))
    for (module in listOf("lwjgl", "lwjgl-opengl", "lwjgl-glfw")) lwjgl33("org.lwjgl:$module")
    lwjgl33("org.lwjgl:lwjgl-vulkan:3.4.1")
}
val checkLwjgl33 = tasks.register<JavaCompile>("checkLwjgl33") {
    source = sourceSets.main.get().java.matching { exclude("**/Lwjgl34.java") }
    classpath = lwjgl33 + files(tasks.compileJava.flatMap { it.destinationDirectory })
    destinationDirectory = layout.buildDirectory.dir("lwjgl33")
    options.release = 17
}
tasks.classes { dependsOn(checkLwjgl33) }

publishMods {
    changelog.set(providers.gradleProperty("changelog"))
    type.set(STABLE)
    dryRun.set(providers.gradleProperty("publishDryRun").map(String::toBoolean).orElse(false))

    val modrinthOptions = modrinthOptions {
        projectId.set("XDGYMuZ6")
        accessToken.set(providers.environmentVariable("MODRINTH_PAT"))
        environment.set(CLIENT_ONLY)
    }
    val curseforgeOptions = curseforgeOptions {
        projectId.set("1739902")
        accessToken.set(providers.environmentVariable("CURSEFORGE_TOKEN"))
        client.set(true)
    }

    gradle.projectsEvaluated {
        val builds = project(":b3d").subprojects + project(":ornithe") + project(":forge1710")
        fun jarOf(p: Project) = when (p.name) {
            "ornithe" -> p.tasks.named<AbstractArchiveTask>("remapJar")
            "forge1710" -> p.tasks.named<AbstractArchiveTask>("reobfJar")
            else -> p.jarOutputTask
        }
        for (build in builds) {
            val ornithe = build.name == "ornithe"
            val minecraft = when (build.name) {
                "ornithe" -> providers.gradleProperty("ornithe_minecraft").getOrElse("1.8.9")
                "forge1710" -> "1.7.10"
                else -> build.prop("minecraft_version")
            }
            val loader = when (build.name) {
                "ornithe" -> "ornithe"
                "forge1710" -> "forge"
                else -> build.prop("platform")
            }
            val jar = jarOf(build)
            val (minimum, maximum) = when {
                ornithe -> "1.6.4" to "1.12.2"
                loader == "forge" -> minecraft to minecraft
                build.unobfuscated -> "26.1" to "latestRelease"
                minecraft == "1.21.11" -> "1.21.5" to "1.21.11"
                loader == "neoforge" -> "1.21" to "1.21.4"
                else -> "1.19" to "1.21.4"
            }

            val config = Action<PublishOptions> {
                file.set(jar.flatMap { it.archiveFile })
                version.set("${project.version}-${minecraft}-${loader}")
                displayName.set("Slipstream ${project.version} ($minecraft, $loader)")
                modLoaders.add(loader)
            }

            modrinth("modrinth-${minecraft}-${loader}") {
                from(modrinthOptions)
                config.execute(this)
                minecraftVersionRange {
                    start = minimum
                    end = maximum
                    includeSnapshots = true
                }
            }
            if (!ornithe) {
                curseforge("curseforge-${minecraft}-${loader}") {
                    from(curseforgeOptions)
                    config.execute(this)
                    minecraftVersionRange {
                        start = minimum
                        end = maximum
                    }
                }
            }
        }

        github {
            accessToken.set(providers.environmentVariable("GITHUB_TOKEN"))
            repository.set("rhysdh540/Slipstream")
            commitish.set(providers.environmentVariable("GITHUB_SHA").orElse("main"))
            tagName.set("v${project.version}")
            displayName.set(project.version.toString())
            file.set(jarOf(builds.first()).flatMap { it.archiveFile })
            builds.drop(1).forEach { additionalFiles.from(jarOf(it).flatMap { it.archiveFile }) }
        }
    }
}
