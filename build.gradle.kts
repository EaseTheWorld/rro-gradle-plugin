plugins {
    `kotlin-dsl`
    `maven-publish`
}

group = "io.github.easetheworld"
version = "0.1.0"

val agpVersion = "9.3.1"

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
}

val functionalTestPluginClasspath by configurations.creating

dependencies {
    // Public AGP API only (no internal AGP classes) for forward compatibility across AGP 9.x
    compileOnly("com.android.tools.build:gradle-api:$agpVersion")
    functionalTestPluginClasspath("com.android.tools.build:gradle:$agpVersion")

    testImplementation("junit:junit:4.13.2")
    testImplementation(gradleTestKit())
}

tasks.pluginUnderTestMetadata {
    pluginClasspath.from(functionalTestPluginClasspath)
}

gradlePlugin {
    website.set("https://github.com/EaseTheWorld/rro-gradle-plugin")
    vcsUrl.set("https://github.com/EaseTheWorld/rro-gradle-plugin.git")

    plugins {
        register("rroOverlay") {
            id = "io.github.easetheworld.rro-overlay"
            implementationClass = "io.github.easetheworld.rro.RroOverlayPlugin"
            displayName = "Conditional Static RRO Overlay Plugin"
            description = "Builds layered, conditional static Android Runtime Resource Overlay (RRO) APKs from a single module with type-safe Kotlin Enum DSL, group/_or_ merging, build-time verification, and OverlayConfig generation."
        }
    }
}

publishing {
    publications.withType<MavenPublication>().configureEach {
        pom {
            name.set("rro-gradle-plugin")
            description.set("Single-module layered conditional static RRO Gradle plugin for Android (AGP 9+)")
            url.set("https://github.com/EaseTheWorld/rro-gradle-plugin")
            licenses {
                license {
                    name.set("The Apache License, Version 2.0")
                    url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                }
            }
            developers {
                developer {
                    id.set("EaseTheWorld")
                    name.set("EaseTheWorld")
                }
            }
            scm {
                connection.set("scm:git:git://github.com/EaseTheWorld/rro-gradle-plugin.git")
                developerConnection.set("scm:git:ssh://github.com/EaseTheWorld/rro-gradle-plugin.git")
                url.set("https://github.com/EaseTheWorld/rro-gradle-plugin")
            }
        }
    }
}

tasks.withType<Test>().configureEach {
    systemProperty("rro.test.agpVersion", agpVersion)
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = false
    }
}
