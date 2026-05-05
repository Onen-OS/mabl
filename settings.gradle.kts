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
        maven {
            url = uri("/var/www/onenos/lifeboat/local-maven")
        }
        maven {
            url = uri("https://jitpack.io")
        }
        google()
        mavenCentral()
        mavenLocal()
    }
}

rootProject.name = "MABL"
include(":mabl")
include(":sdk")
include(":plugins:demo")
include(":plugins:aeris-tts")
include(":plugins:openai")
include(":plugins:aipinsystem")
include(":plugins:system")
include(":plugins:searxng")
include(":plugins:googlesearch")
