pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
val localProps = java.util.Properties().also { props ->
    rootDir.resolve("local.properties").takeIf { it.exists() }
        ?.inputStream()?.use { props.load(it) }
}
val gradleUserProps = java.util.Properties().also { props ->
    File(gradle.gradleUserHomeDir, "gradle.properties").takeIf { it.exists() }
        ?.inputStream()?.use { props.load(it) }
}

fun gprUser() = localProps["gpr.user"] as String?
    ?: gradleUserProps["gpr.user"] as String?
    ?: System.getenv("GPR_USER")
    ?: ""

fun gprKey() = localProps["gpr.key"] as String?
    ?: gradleUserProps["gpr.key"] as String?
    ?: System.getenv("GPR_TOKEN")
    ?: ""

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        mavenLocal { content { includeGroup("com.github.anpaiss") } }
        maven {
            // KarooSwitches (GitHub Packages of the private repo anpaiss/KarooSwitches, same credentials)
            url = uri("https://maven.pkg.github.com/anpaiss/KarooSwitches")
            content { includeGroup("com.github.anpaiss") }   // asked only for our library: a 401 here must not break karoo-ext
            credentials {
                username = gprUser()
                password = gprKey()
            }
        }
        maven {
            url = uri("https://maven.pkg.github.com/hammerheadnav/karoo-ext")
            credentials {
                username = gprUser()
                password = gprKey()
            }
        }
    }
}

rootProject.name = "AutoLoop"
include(":app")
 