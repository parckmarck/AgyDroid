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

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        exclusiveContent {
            forRepository {
                maven {
                    url = uri("https://jitpack.io")
                }
            }
            filter {
                includeGroup("com.github.termux.termux-app")
                includeGroup("com.termux.termux-app")
            }
        }
    }
}

rootProject.name = "AgyDroid"

include(
    ":app",
    ":core:designsystem",
    ":core:runtime",
    ":core:acp",
    ":core:mcp-host",
    ":core:device-control",
    ":feature:onboarding",
    ":feature:chat",
    ":feature:terminal",
    ":feature:settings",
)
