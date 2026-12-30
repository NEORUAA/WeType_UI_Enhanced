pluginManagement {
    repositories {
        google {
            content { includeGroupByRegex("com[.]android(\\..*)?|androidx[.].*|com[.]google[.]testing[.].*") }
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
        maven("https://api.xposed.info/")
    }
}

rootProject.name = "MIUI IME"
include(":app")
